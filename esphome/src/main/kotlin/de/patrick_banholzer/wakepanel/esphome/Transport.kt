// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.esphome

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** One API message: its type id (see [Msg]) and the protobuf payload. */
class Packet(val type: Int, val data: ByteArray)

/**
 * The framing of one connection, after the first byte chose it: plaintext
 * (indicator 0x00, varint length and type) or Noise (indicator 0x01, 16-bit
 * length, encrypted type, length and payload). [write] may be called from any
 * thread; frames go out whole and in order.
 */
sealed class Transport(protected val input: InputStream, protected val output: OutputStream) {
    /** True when the peer proved it knows the device's key (Noise with the real key). */
    abstract val authenticated: Boolean

    abstract fun read(): Packet

    abstract fun write(type: Int, data: ByteArray)

    class Plaintext internal constructor(input: InputStream, output: OutputStream) : Transport(input, output) {
        override val authenticated = false

        override fun read(): Packet {
            // The indicator of the first frame was read by accept().
            if (!firstFrame) {
                val indicator = input.read()
                if (indicator < 0) throw EOFException("connection closed")
                if (indicator != 0x00) throw IOException("bad indicator $indicator")
            }
            firstFrame = false
            val size = readVarint(input)
            val type = readVarint(input)
            if (size > MAX_PLAINTEXT) throw IOException("message of $size bytes refused")
            return Packet(type, readExactly(input, size))
        }

        private var firstFrame = true

        override fun write(type: Int, data: ByteArray) {
            val out = ByteArrayOutputStream(data.size + 8)
            out.write(0x00)
            writeVarint(out, data.size)
            writeVarint(out, type)
            out.write(data)
            synchronized(output) {
                output.write(out.toByteArray())
                output.flush()
            }
        }
    }

    class Noise internal constructor(
        input: InputStream,
        output: OutputStream,
        private val receive: CipherState,
        private val send: CipherState,
        override val authenticated: Boolean,
    ) : Transport(input, output) {
        override fun read(): Packet {
            val frame = readFrame(input, MAX_FRAME)
            val msg = receive.decrypt(frame)
            if (msg.size < 4) throw IOException("decrypted message too short")
            val type = ((msg[0].toInt() and 0xFF) shl 8) or (msg[1].toInt() and 0xFF)
            val len = ((msg[2].toInt() and 0xFF) shl 8) or (msg[3].toInt() and 0xFF)
            if (len > msg.size - 4) throw IOException("bad message length")
            return Packet(type, msg.copyOfRange(4, 4 + len))
        }

        override fun write(type: Int, data: ByteArray) {
            require(data.size <= MAX_FRAME - 4 - NoiseResponder.TAG_LEN) { "message too large" }
            val plain = ByteArray(4 + data.size)
            plain[0] = (type ushr 8).toByte()
            plain[1] = type.toByte()
            plain[2] = (data.size ushr 8).toByte()
            plain[3] = data.size.toByte()
            data.copyInto(plain, 4)
            // Encrypt and write under one lock: the nonces must reach the peer in order.
            synchronized(output) {
                writeFrame(output, send.encrypt(plain))
                output.flush()
            }
        }
    }

    companion object {
        const val MAX_FRAME = 0xFFFF
        private const val MAX_PLAINTEXT = 256 * 1024
        private const val MAX_HANDSHAKE = 128
        private val ZERO = byteArrayOf(0)

        /** The well-known key of a device that has none yet: Home Assistant sets the real one over it. */
        val PROVISIONING_KEY = ByteArray(32)

        /**
         * Reads the first byte and sets up the connection.
         *
         * - With [key] set, only Noise with that key: anything else gets an
         *   explicit rejection (a plaintext client reads it as "requires encryption")
         *   and an [IOException].
         * - Without a key, plaintext (to read the device info) or Noise with
         *   [PROVISIONING_KEY] (to set the key without sending it in the clear).
         *
         * [name] and [mac] (12 lowercase hex digits) go into the Noise server hello.
         */
        fun accept(input: InputStream, output: OutputStream, key: ByteArray?, name: String, mac: String): Transport {
            val indicator = input.read()
            if (indicator < 0) throw EOFException("connection closed")
            return when (indicator) {
                0x00 -> {
                    if (key != null) {
                        reject(output, "Bad indicator byte")
                        throw RequiresEncryption()
                    }
                    Plaintext(input, output)
                }
                0x01 -> noiseHandshake(input, output, key ?: PROVISIONING_KEY, key != null, name, mac)
                else -> throw IOException("bad indicator $indicator")
            }
        }

        private fun noiseHandshake(
            input: InputStream,
            output: OutputStream,
            psk: ByteArray,
            keyed: Boolean,
            name: String,
            mac: String,
        ): Noise {
            // The client hello (empty so far) is part of the prologue: both sides must have seen the same.
            val hello = readFrameBody(input, MAX_HANDSHAKE)
            val prologue = "NoiseAPIInit".toByteArray(Charsets.US_ASCII) +
                byteArrayOf((hello.size ushr 8).toByte(), hello.size.toByte()) + hello
            // Server hello: the chosen protocol (1 = Noise_NNpsk0_25519_ChaChaPoly_SHA256), name, MAC.
            writeFrame(output, byteArrayOf(0x01) + name.toByteArray(Charsets.UTF_8) + ZERO + mac.toByteArray(Charsets.US_ASCII) + ZERO)
            output.flush()

            val handshake = readFrame(input, MAX_HANDSHAKE)
            if (handshake.isEmpty() || handshake[0] != 0.toByte()) {
                reject(output, "Bad handshake error byte")
                throw IOException("bad handshake frame")
            }
            val responder = NoiseResponder(psk, prologue)
            try {
                responder.readMessage(handshake.copyOfRange(1, handshake.size))
            } catch (e: NoiseException) {
                // The wording is what the client turns into "invalid encryption key".
                reject(output, "Handshake MAC failure")
                throw WrongKey()
            }
            writeFrame(output, byteArrayOf(0x00) + responder.writeMessage())
            output.flush()
            val (receive, send) = responder.split()
            return Noise(input, output, receive, send, keyed)
        }

        /** A handshake rejection: status 1 and a reason the client shows. */
        private fun reject(output: OutputStream, reason: String) {
            runCatching {
                writeFrame(output, byteArrayOf(0x01) + reason.toByteArray(Charsets.US_ASCII))
                output.flush()
            }
        }

        private fun readFrame(input: InputStream, max: Int): ByteArray {
            val indicator = input.read()
            if (indicator < 0) throw EOFException("connection closed")
            if (indicator != 0x01) throw IOException("bad indicator $indicator")
            return readFrameBody(input, max)
        }

        /** The 16-bit length and the frame, after the indicator. */
        private fun readFrameBody(input: InputStream, max: Int): ByteArray {
            val hi = input.read()
            val lo = input.read()
            if (hi < 0 || lo < 0) throw EOFException("connection closed")
            val size = (hi shl 8) or lo
            if (size > max) throw IOException("frame of $size bytes refused")
            return readExactly(input, size)
        }

        private fun writeFrame(output: OutputStream, frame: ByteArray) {
            require(frame.size <= MAX_FRAME)
            output.write(byteArrayOf(0x01, (frame.size ushr 8).toByte(), frame.size.toByte()) + frame)
        }

        internal fun readVarint(input: InputStream): Int {
            var result = 0
            var shift = 0
            while (true) {
                val b = input.read()
                if (b < 0) throw EOFException("connection closed")
                result = result or ((b and 0x7F) shl shift)
                if (b and 0x80 == 0) return result
                shift += 7
                if (shift > 28) throw IOException("varint too long")
            }
        }

        internal fun writeVarint(out: OutputStream, value: Int) {
            var v = value
            while (v and 0x7F.inv() != 0) {
                out.write((v and 0x7F) or 0x80)
                v = v ushr 7
            }
            out.write(v)
        }

        internal fun readExactly(input: InputStream, n: Int): ByteArray {
            val bytes = ByteArray(n)
            var read = 0
            while (read < n) {
                val r = input.read(bytes, read, n - read)
                if (r < 0) throw EOFException("connection closed")
                read += r
            }
            return bytes
        }
    }

    /** A plaintext client at a device with a key. */
    class RequiresEncryption : IOException("plaintext refused: the device has a key")

    /** A Noise client with another key (or the provisioning key at a device that has one). */
    class WrongKey : IOException("handshake failed: wrong key")
}
