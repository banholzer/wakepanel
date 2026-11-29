// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel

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
}
