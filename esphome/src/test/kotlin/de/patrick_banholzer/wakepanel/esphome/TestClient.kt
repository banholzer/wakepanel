// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.esphome

import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.security.SecureRandom

/** The initiator's side of Noise_NNpsk0_25519_ChaChaPoly_SHA256 (what aioesphomeapi does), for tests. */
class NoiseInitiator(psk: ByteArray, prologue: ByteArray, random: SecureRandom = SecureRandom()) {
    private var h = NoiseResponder.sha256(NoiseResponder.PROTOCOL_NAME.toByteArray())
    private var ck = h.copyOf()
    private var cs: CipherState? = null
    private val psk = psk.copyOf()
    private val e = X25519PrivateKeyParameters(random)

    init {
        mixHash(prologue)
    }

    val handshakeHash: ByteArray get() = h.copyOf()

    fun writeMessage(payload: ByteArray = ByteArray(0)): ByteArray {
        mixKeyAndHash(psk)
        val pub = e.generatePublicKey().encoded
        mixHash(pub)
        mixKey(pub)
        val c = cs!!.encrypt(payload, h)
        mixHash(c)
        return pub + c
    }

    fun readMessage(message: ByteArray): ByteArray {
        val re = message.copyOfRange(0, 32)
        mixHash(re)
        mixKey(re)
        val shared = ByteArray(32)
        X25519Agreement().apply { init(e) }.calculateAgreement(X25519PublicKeyParameters(re, 0), shared, 0)
        mixKey(shared)
        val c = message.copyOfRange(32, message.size)
        val p = cs!!.decrypt(c, h)
        mixHash(c)
        return p
    }

    /** (send to the responder, receive from it) */
    fun split(): Pair<CipherState, CipherState> {
        val (k1, k2) = NoiseResponder.hkdf(ck, ByteArray(0), 2)
        return CipherState(k1) to CipherState(k2)
    }

    private fun mixHash(data: ByteArray) {
        h = NoiseResponder.sha256(h + data)
    }

    private fun mixKey(ikm: ByteArray) {
        val (newCk, k) = NoiseResponder.hkdf(ck, ikm, 2)
        ck = newCk
        cs = CipherState(k)
    }

    private fun mixKeyAndHash(ikm: ByteArray) {
        val out = NoiseResponder.hkdf(ck, ikm, 3)
        ck = out[0]
        mixHash(out[1])
        cs = CipherState(out[2])
    }
}

/** A SecureRandom that returns fixed bytes: the test vectors' ephemeral keys. */
class FixedRandom(private val bytes: ByteArray) : SecureRandom() {
    override fun nextBytes(out: ByteArray) {
        bytes.copyInto(out, 0, 0, out.size)
    }
}

fun hex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

/**
 * Home Assistant's side of the ESPHome API, as far as the tests need it:
 * plaintext or Noise (with [psk]), messages as [Packet]s.
 */
class TestClient(port: Int, private val psk: ByteArray?) : AutoCloseable {
    private val socket = Socket("127.0.0.1", port).apply { soTimeout = 5000 }
    private val input: InputStream = BufferedInputStream(socket.getInputStream())
    private val output: OutputStream = socket.getOutputStream()
    private var send: CipherState? = null
    private var receive: CipherState? = null

    /** The server hello: (name, mac), for Noise. */
    var serverHello: Pair<String, String>? = null
        private set

    /** Runs the Noise handshake (when a key was given); throws when the device refuses. */
    fun connect(): TestClient {
        val key = psk ?: return this
        // client hello: an empty frame, then the handshake frame
        val initiator = NoiseInitiator(key, "NoiseAPIInit".toByteArray() + byteArrayOf(0, 0))
        val msg = byteArrayOf(0) + initiator.writeMessage()
        output.write(byteArrayOf(1, 0, 0) + byteArrayOf(1, (msg.size ushr 8).toByte(), msg.size.toByte()) + msg)
        output.flush()
        val hello = readFrame()
        require(hello[0] == 1.toByte()) { "server chose protocol ${hello[0]}" }
        val parts = String(hello, 1, hello.size - 1).split('\u0000')
        serverHello = parts[0] to parts[1]
        val answer = readFrame()
        if (answer[0] != 0.toByte()) throw IOException("rejected: " + String(answer, 1, answer.size - 1))
        initiator.readMessage(answer.copyOfRange(1, answer.size))
        val (s, r) = initiator.split()
        send = s
        receive = r
        return this
    }

    fun write(type: Int, w: ProtoWriter = ProtoWriter()) {
        val data = w.toByteArray()
        val s = send
        if (s == null) {
            val out = ByteArrayOutputStream()
            out.write(0)
            Transport.writeVarint(out, data.size)
            Transport.writeVarint(out, type)
            out.write(data)
            output.write(out.toByteArray())
        } else {
            val plain = byteArrayOf((type ushr 8).toByte(), type.toByte(), (data.size ushr 8).toByte(), data.size.toByte()) + data
            val c = s.encrypt(plain)
            output.write(byteArrayOf(1, (c.size ushr 8).toByte(), c.size.toByte()) + c)
        }
        output.flush()
    }

    fun read(): Packet {
        val r = receive
        if (r == null) {
            val indicator = input.read()
            if (indicator < 0) throw IOException("closed")
            if (indicator == 1) throw RequiresEncryptionSeen()
            val size = Transport.readVarint(input)
            val type = Transport.readVarint(input)
            return Packet(type, Transport.readExactly(input, size))
        }
        val m = r.decrypt(readFrame())
        val type = ((m[0].toInt() and 0xFF) shl 8) or (m[1].toInt() and 0xFF)
        val len = ((m[2].toInt() and 0xFF) shl 8) or (m[3].toInt() and 0xFF)
        return Packet(type, m.copyOfRange(4, 4 + len))
    }

    /** Reads until a message of [type] arrives. */
    fun expect(type: Int): ProtoMessage {
        while (true) {
            val p = read()
            if (p.type == type) return ProtoMessage.parse(p.data)
        }
    }

    /** True when the device closed the connection. */
    fun closedByDevice(): Boolean = try {
        input.read() < 0
    } catch (e: IOException) {
        true
    }

    private fun readFrame(): ByteArray {
        val indicator = input.read()
        if (indicator != 1) throw IOException("bad indicator $indicator")
        val size = (input.read() shl 8) or input.read()
        return Transport.readExactly(input, size)
    }

    override fun close() {
        socket.close()
    }

    class RequiresEncryptionSeen : IOException("device requires encryption")
}
