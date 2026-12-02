// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel

import de.patrick_banholzer.wakepanel.voice.VoicePeers
import de.patrick_banholzer.wakepanel.voice.WyomingCodec
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException

class WyomingTest {
    @Test
    fun eventsRoundTripWithDataAndPayload() {
        val audio = ByteArray(2048) { (it % 251).toByte() }
        val bytes = WyomingCodec.encode("audio-chunk", WyomingCodec.audioFormat(16000, 2, 1, 64), audio) +
            WyomingCodec.encode("played")
        val input = ByteArrayInputStream(bytes)
        val chunk = WyomingCodec.read(input)
        assertEquals("audio-chunk", chunk.type)
        assertEquals(16000, chunk.data.getInt("rate"))
        assertEquals(64, chunk.data.getInt("timestamp"))
        assertArrayEquals(audio, chunk.payload)
        val played = WyomingCodec.read(input)
        assertEquals("played", played.type)
        assertNull(played.payload)
        assertEquals(0, played.data.length())
        try {
            WyomingCodec.read(input)
            throw AssertionError("expected end of stream")
        } catch (e: EOFException) {
            // the peer closed the connection
        }
    }

    @Test
    fun headerCarriesLengthsLikeThePythonLibrary() {
        val bytes = WyomingCodec.encode("transcript", mapOf("text" to "Gute Nacht"))
        val line = String(bytes).substringBefore('\n')
        val header = JSONObject(line)
        assertEquals("transcript", header.getString("type"))
        assertEquals("{\"text\":\"Gute Nacht\"}".toByteArray().size, header.getInt("data_length"))
        assertFalse(header.has("payload_length"))
    }

    @Test
    fun inlineDataFromOlderPeersIsMerged() {
        val raw = "{\"type\":\"synthesize\",\"data\":{\"text\":\"Hallo\"}}\n"
        val e = WyomingCodec.read(ByteArrayInputStream(raw.toByteArray()))
        assertEquals("Hallo", e.data.getString("text"))
    }

    @Test
    fun infoDescribesAnInstalledSatellite() {
        val info = JSONObject(String(WyomingCodec.encode("info", WyomingCodec.info("WakePanel Küche", "0.1.0"))).substringAfter('\n'))
        val sat = info.getJSONObject("satellite")
        assertEquals("WakePanel Küche", sat.getString("name"))
        assertTrue(sat.getBoolean("installed"))
        assertFalse(sat.getBoolean("has_vad"))
        assertEquals(0, info.getJSONArray("asr").length())
    }

    @Test
    fun hugeDataLengthIsRefusedBeforeReading() {
        // Would allocate 2 GB up front: one line from anyone on the network ended the app.
        val raw = "{\"type\":\"x\",\"data_length\":2000000000}\n"
        try {
            WyomingCodec.read(ByteArrayInputStream(raw.toByteArray()))
            throw AssertionError("expected the event to be refused")
        } catch (e: EOFException) {
            throw AssertionError("read instead of refused", e)
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("refused"))
        }
    }

    @Test
    fun peersUnpairedAllowsEveryone() {
        assertTrue(VoicePeers.allowed(InetAddress.getByName("10.0.0.7"), ""))
    }

    @Test
    fun peersOnlyTheAllowedAddress() {
        val ha = InetAddress.getByName("10.93.10.5")
        assertTrue(VoicePeers.allowed(ha, "10.93.10.5"))
        assertTrue(VoicePeers.allowed(ha, " 10.93.10.5 "))
        assertFalse(VoicePeers.allowed(InetAddress.getByName("10.93.10.6"), "10.93.10.5"))
    }

    @Test
    fun peersIpv4MappedMatchesIpv4() {
        // An IPv4 client on a dual-stack socket: ::ffff:10.93.10.5
        val bytes = ByteArray(16).also { it[10] = -1; it[11] = -1; it[12] = 10; it[13] = 93; it[14] = 10; it[15] = 5 }
        val mapped = java.net.Inet6Address.getByAddress(null, bytes, null)
        assertTrue(VoicePeers.allowed(mapped, "10.93.10.5"))
    }

    @Test
    fun peersHostNameIsLookedUpAndAnUnknownNameAllowsNoOne() {
        val ha = InetAddress.getByName("10.93.10.5")
        val lookup = { name: String ->
            if (name == "homeassistant") arrayOf(InetAddress.getByName("10.93.10.5")) else throw UnknownHostException(name)
        }
        assertTrue(VoicePeers.allowed(ha, "homeassistant", lookup))
        assertFalse(VoicePeers.allowed(ha, "elsewhere", lookup))
    }
}
