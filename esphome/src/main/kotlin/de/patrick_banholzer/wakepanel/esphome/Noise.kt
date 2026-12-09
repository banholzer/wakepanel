// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.esphome

import org.bouncycastle.crypto.InvalidCipherTextException
import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * One direction of a Noise transport: ChaCha20-Poly1305 with the nonce as
 * Noise defines it for ChaChaPoly (four zero bytes, then the counter as a
 * little-endian 64-bit number), no associated data on transport messages.
 */
class CipherState(private val key: ByteArray) {
    private var nonce = 0L

    fun encrypt(plaintext: ByteArray, ad: ByteArray = EMPTY): ByteArray = run(true, plaintext, ad)

    /** Throws [NoiseException] when the tag does not match (wrong key, or tampered). */
    fun decrypt(ciphertext: ByteArray, ad: ByteArray = EMPTY): ByteArray = run(false, ciphertext, ad)

    private fun run(encrypt: Boolean, input: ByteArray, ad: ByteArray): ByteArray {
        if (nonce == -1L) throw NoiseException("nonce exhausted")
        val cipher = ChaCha20Poly1305()
        cipher.init(encrypt, AEADParameters(KeyParameter(key), 128, nonceBytes(nonce), ad))
        val out = ByteArray(cipher.getOutputSize(input.size))
        var n = cipher.processBytes(input, 0, input.size, out, 0)
        try {
            n += cipher.doFinal(out, n)
        } catch (e: InvalidCipherTextException) {
            throw NoiseException("authentication failed")
        }
        nonce++
        return if (n == out.size) out else out.copyOf(n)
    }

    private fun nonceBytes(n: Long) = ByteArray(12).also { b -> for (i in 0 until 8) b[4 + i] = (n ushr (8 * i)).toByte() }

    companion object {
        val EMPTY = ByteArray(0)
    }
}

class NoiseException(message: String) : java.io.IOException(message)

/**
 * The responder's side of Noise_NNpsk0_25519_ChaChaPoly_SHA256, the handshake
 * of the ESPHome API (two messages):
 *
 * ```
 * -> psk, e
 * <- e, ee
 * ```
 *
 * The initiator (Home Assistant) proves it knows the pre-shared key with its
 * first message; a wrong key fails [readMessage]. Payloads are empty in both
 * directions. After [writeMessage], [split] gives the transport ciphers.
 */
class NoiseResponder(psk: ByteArray, prologue: ByteArray, private val random: SecureRandom = SecureRandom()) {
    private var ck: ByteArray
    private var h: ByteArray
    /** The handshake's cipher state: replaced by every MixKey, with its own nonce. */
    private var cs: CipherState? = null
    private val psk = psk.copyOf()
    private var remoteEphemeral: ByteArray? = null
    private var localEphemeral: X25519PrivateKeyParameters? = null

    init {
        require(psk.size == 32) { "the key must be 32 bytes" }
        // The protocol name is longer than 32 bytes: h starts as its hash.
        h = sha256(PROTOCOL_NAME.toByteArray(Charsets.US_ASCII))
        ck = h.copyOf()
        mixHash(prologue)
    }

    /** The initiator's message: psk, e, and a payload (empty in the ESPHome API), which it returns. */
    fun readMessage(message: ByteArray): ByteArray {
        if (message.size < DH_LEN + TAG_LEN) throw NoiseException("handshake message too short")
        mixKeyAndHash(psk)
        val re = message.copyOfRange(0, DH_LEN)
        remoteEphemeral = re
        mixHash(re)
        mixKey(re) // psk handshakes mix the ephemeral key in as well
        return decryptAndHash(message.copyOfRange(DH_LEN, message.size))
    }

    /** The answer: e, ee, and [payload] (empty in the ESPHome API). */
    fun writeMessage(payload: ByteArray = ByteArray(0)): ByteArray {
        val re = remoteEphemeral ?: throw NoiseException("no initiator message yet")
        val e = X25519PrivateKeyParameters(random)
        localEphemeral = e
        val pub = e.generatePublicKey().encoded
        mixHash(pub)
        mixKey(pub)
        mixKey(dh(e, re))
        return pub + encryptAndHash(payload)
    }

    /** The hash of the whole handshake (for tests against the Noise test vectors). */
    val handshakeHash: ByteArray get() = h.copyOf()

    /** The transport ciphers: (receive from the initiator, send to the initiator). */
    fun split(): Pair<CipherState, CipherState> {
        val (k1, k2) = hkdf(ck, ByteArray(0), 2)
        psk.fill(0)
        return CipherState(k1) to CipherState(k2)
    }

    private fun dh(private: X25519PrivateKeyParameters, public: ByteArray): ByteArray {
        val out = ByteArray(DH_LEN)
        try {
            X25519Agreement().apply { init(private) }.calculateAgreement(X25519PublicKeyParameters(public, 0), out, 0)
        } catch (e: IllegalStateException) {
            throw NoiseException("bad public key") // a low-order point gives all zeros
        }
        return out
    }

    private fun mixHash(data: ByteArray) {
        h = sha256(h + data)
    }

    private fun mixKey(ikm: ByteArray) {
        val (newCk, tempK) = hkdf(ck, ikm, 2)
        ck = newCk
        cs = CipherState(tempK)
    }

    private fun mixKeyAndHash(ikm: ByteArray) {
        val out = hkdf(ck, ikm, 3)
        ck = out[0]
        mixHash(out[1])
        cs = CipherState(out[2])
    }

    private fun encryptAndHash(plaintext: ByteArray): ByteArray {
        val c = (cs ?: throw NoiseException("no key")).encrypt(plaintext, h)
        mixHash(c)
        return c
    }

    private fun decryptAndHash(ciphertext: ByteArray): ByteArray {
        val p = (cs ?: throw NoiseException("no key")).decrypt(ciphertext, h)
        mixHash(ciphertext)
        return p
    }

    companion object {
        const val PROTOCOL_NAME = "Noise_NNpsk0_25519_ChaChaPoly_SHA256"
        const val DH_LEN = 32
        const val TAG_LEN = 16

        fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

        private fun hmac(key: ByteArray, data: ByteArray): ByteArray =
            Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(data)

        /** Noise's HKDF: [count] outputs of 32 bytes from chaining key [ck] and [ikm]. */
        fun hkdf(ck: ByteArray, ikm: ByteArray, count: Int): List<ByteArray> {
            val temp = hmac(ck, ikm)
            val out = ArrayList<ByteArray>(count)
            var prev = ByteArray(0)
            for (i in 1..count) {
                prev = hmac(temp, prev + byteArrayOf(i.toByte()))
                out += prev
            }
            return out
        }
    }
}
