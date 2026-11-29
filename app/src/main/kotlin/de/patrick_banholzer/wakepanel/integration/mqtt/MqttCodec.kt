// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.integration.mqtt

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream

/** A message to or from the broker. */
class MqttMessage(val topic: String, val payload: ByteArray, val retain: Boolean = false) {
    val text: String get() = payload.toString(Charsets.UTF_8)
}

/** A packet as read from the wire: the fixed header's type and flags, and the rest. */
class MqttPacket(val type: Int, val flags: Int, val body: ByteArray)

/**
 * The part of MQTT 3.1.1 a panel needs: connect with a last will, publish and
 * subscribe at QoS 0 (incoming QoS 1 is acknowledged), ping, disconnect.
 */
object MqttCodec {
    const val CONNECT = 1
    const val CONNACK = 2
    const val PUBLISH = 3
    const val PUBACK = 4
    const val SUBSCRIBE = 8
    const val SUBACK = 9
    const val PINGREQ = 12
    const val PINGRESP = 13
    const val DISCONNECT = 14

    /** Larger packets are refused: a panel only receives short commands. */
    const val MAX_INCOMING = 256 * 1024

    fun connect(
        clientId: String,
        keepAliveSec: Int,
        username: String?,
        password: String?,
        will: MqttMessage?,
    ): ByteArray {
        val body = ByteArrayOutputStream()
        body.writeString("MQTT")
        body.write(4) // protocol level 3.1.1
        var flags = 0x02 // clean session
        if (will != null) flags = flags or 0x04 or (if (will.retain) 0x20 else 0)
        if (!password.isNullOrEmpty()) flags = flags or 0x40
        if (!username.isNullOrEmpty()) flags = flags or 0x80
        body.write(flags)
        body.writeShort(keepAliveSec)
        body.writeString(clientId)
        if (will != null) {
            body.writeString(will.topic)
            body.writeBinary(will.payload)
        }
        if (!username.isNullOrEmpty()) body.writeString(username)
        if (!password.isNullOrEmpty()) body.writeBinary(password.toByteArray(Charsets.UTF_8))
        return packet(CONNECT shl 4, body.toByteArray())
    }

    fun publish(message: MqttMessage): ByteArray {
        val body = ByteArrayOutputStream()
        body.writeString(message.topic)
        body.write(message.payload)
        return packet((PUBLISH shl 4) or (if (message.retain) 1 else 0), body.toByteArray())
    }

    fun subscribe(packetId: Int, topics: List<String>): ByteArray {
        val body = ByteArrayOutputStream()
        body.writeShort(packetId)
        topics.forEach {
            body.writeString(it)
            body.write(0) // QoS 0
        }
        return packet((SUBSCRIBE shl 4) or 0x02, body.toByteArray())
    }

    fun puback(packetId: Int): ByteArray = packet(PUBACK shl 4, byteArrayOf((packetId shr 8).toByte(), packetId.toByte()))

    val pingreq: ByteArray get() = byteArrayOf((PINGREQ shl 4).toByte(), 0)
    val disconnect: ByteArray get() = byteArrayOf((DISCONNECT shl 4).toByte(), 0)

    /** Reads one packet; blocks until it is complete. */
    fun read(input: InputStream): MqttPacket {
        val first = input.read()
        if (first < 0) throw EOFException("connection closed")
        var length = 0
        var multiplier = 1
        var digits = 0
        while (true) {
            val b = input.read()
            if (b < 0) throw EOFException("connection closed")
            length += (b and 0x7F) * multiplier
            if (b and 0x80 == 0) break
            multiplier *= 128
            if (++digits >= 4) throw IOException("malformed remaining length")
        }
        if (length > MAX_INCOMING) throw IOException("packet of $length bytes refused")
        val body = ByteArray(length)
        var read = 0
        while (read < length) {
            val n = input.read(body, read, length - read)
            if (n < 0) throw EOFException("connection closed")
            read += n
        }
        return MqttPacket(first ushr 4, first and 0x0F, body)
    }

    /** Return code of a CONNACK; 0 means accepted. */
    fun connackCode(p: MqttPacket): Int {
        require(p.type == CONNACK && p.body.size >= 2) { "not a CONNACK" }
        return p.body[1].toInt() and 0xFF
    }

    /** An incoming PUBLISH, and its packet id when it needs a PUBACK (QoS 1). */
    fun parsePublish(p: MqttPacket): Pair<MqttMessage, Int?> {
        require(p.type == PUBLISH) { "not a PUBLISH" }
        val qos = (p.flags shr 1) and 0x03
        val b = p.body
        val topicLen = ((b[0].toInt() and 0xFF) shl 8) or (b[1].toInt() and 0xFF)
        val topic = String(b, 2, topicLen, Charsets.UTF_8)
        var pos = 2 + topicLen
        var id: Int? = null
        if (qos > 0) {
            id = ((b[pos].toInt() and 0xFF) shl 8) or (b[pos + 1].toInt() and 0xFF)
            pos += 2
        }
        return MqttMessage(topic, b.copyOfRange(pos, b.size), retain = p.flags and 1 == 1) to id.takeIf { qos == 1 }
    }

    fun connackReason(code: Int): String = when (code) {
        1 -> "protocol version refused"
        2 -> "client id refused"
        3 -> "broker unavailable"
        4 -> "wrong user name or password"
        5 -> "not authorised"
        else -> "refused ($code)"
    }

    private fun packet(header: Int, body: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(body.size + 5)
        out.write(header)
        var n = body.size
        do {
            var digit = n % 128
            n /= 128
            if (n > 0) digit = digit or 0x80
            out.write(digit)
        } while (n > 0)
        out.write(body)
        return out.toByteArray()
    }

    private fun ByteArrayOutputStream.writeShort(v: Int) {
        write((v shr 8) and 0xFF)
        write(v and 0xFF)
    }

    private fun ByteArrayOutputStream.writeBinary(bytes: ByteArray) {
        require(bytes.size <= 0xFFFF) { "field too long" }
        writeShort(bytes.size)
        write(bytes)
    }

    private fun ByteArrayOutputStream.writeString(s: String) = writeBinary(s.toByteArray(Charsets.UTF_8))
}
