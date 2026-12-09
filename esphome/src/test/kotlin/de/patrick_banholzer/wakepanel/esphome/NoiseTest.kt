// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.esphome

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class NoiseTest {
    /** The Noise_NNpsk0_25519_ChaChaPoly_SHA256 vector from cacophony (public domain). */
    private val vector = JSONObject(javaClass.getResource("/noise_nnpsk0_vector.json")!!.readText())

    @Test
    fun responderMatchesTheNoiseTestVector() {
        val messages = vector.getJSONArray("messages")
        fun payload(i: Int) = hex(messages.getJSONObject(i).getString("payload"))
        fun ciphertext(i: Int) = hex(messages.getJSONObject(i).getString("ciphertext"))

        val responder = NoiseResponder(
            psk = hex(vector.getJSONArray("resp_psks").getString(0)),
            prologue = hex(vector.getString("resp_prologue")),
            random = FixedRandom(hex(vector.getString("resp_ephemeral"))),
        )
        assertArrayEquals(payload(0), responder.readMessage(ciphertext(0)))
        assertArrayEquals(ciphertext(1), responder.writeMessage(payload(1)))
        assertArrayEquals(hex(vector.getString("handshake_hash")), responder.handshakeHash)

        // Transport messages alternate: initiator first.
        val (receive, send) = responder.split()
        for (i in 2 until messages.length()) {
            if (i % 2 == 0) {
                assertArrayEquals("message $i", payload(i), receive.decrypt(ciphertext(i)))
            } else {
                assertArrayEquals("message $i", ciphertext(i), send.encrypt(payload(i)))
            }
        }
    }

    @Test
    fun testInitiatorMatchesTheVectorToo() {
        val messages = vector.getJSONArray("messages")
        val initiator = NoiseInitiator(
            psk = hex(vector.getJSONArray("init_psks").getString(0)),
            prologue = hex(vector.getString("init_prologue")),
            random = FixedRandom(hex(vector.getString("init_ephemeral"))),
        )
        assertArrayEquals(
            hex(messages.getJSONObject(0).getString("ciphertext")),
            initiator.writeMessage(hex(messages.getJSONObject(0).getString("payload"))),
        )
        initiator.readMessage(hex(messages.getJSONObject(1).getString("ciphertext")))
        assertArrayEquals(hex(vector.getString("handshake_hash")), initiator.handshakeHash)
    }

    @Test
    fun wrongKeyFailsTheFirstMessage() {
        val prologue = "NoiseAPIInit".toByteArray() + byteArrayOf(0, 0)
        val initiator = NoiseInitiator(ByteArray(32) { 1 }, prologue)
        val responder = NoiseResponder(ByteArray(32) { 2 }, prologue)
        val msg = initiator.writeMessage()
        assertThrows(NoiseException::class.java) { responder.readMessage(msg) }
    }

    @Test
    fun aTamperedTransportMessageIsRefused() {
        val prologue = "NoiseAPIInit".toByteArray() + byteArrayOf(0, 0)
        val key = ByteArray(32) { 7 }
        val initiator = NoiseInitiator(key, prologue)
        val responder = NoiseResponder(key, prologue)
        responder.readMessage(initiator.writeMessage())
        initiator.readMessage(responder.writeMessage())
        val (send, _) = initiator.split()
        val (receive, _) = responder.split()
        val c = send.encrypt("hello".toByteArray())
        c[0] = (c[0].toInt() xor 1).toByte()
        assertThrows(NoiseException::class.java) { receive.decrypt(c) }
    }
}
