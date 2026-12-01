// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel

import de.patrick_banholzer.wakepanel.voice.WyomingCodec
import de.patrick_banholzer.wakepanel.voice.wake.MicroFrontend
import de.patrick_banholzer.wakepanel.voice.wake.WakeDecision
import de.patrick_banholzer.wakepanel.voice.wake.WakeWordSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class WakeWordTest {
    private fun resource(name: String) = javaClass.getResourceAsStream("/wake/$name")!!.readBytes()

    private fun pcm(name: String): ShortArray {
        val b = ByteBuffer.wrap(resource(name)).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        return ShortArray(b.remaining()).also { b.get(it) }
    }

    /**
     * The frontend matches the C original (as packaged by pymicro-features) value for value
     * on audio with silence, a chirp, quiet noise and a clipped loud part.
     */
    @Test
    fun frontendMatchesTheReferenceImplementation() {
        val expected = String(resource("frontend_expected.txt")).lines()
            .filter { it.isNotBlank() && !it.startsWith("#") }
            .map { line -> line.trim().split(" ").map(String::toInt) }
        val audio = pcm("frontend_input.pcm")
        val frontend = MicroFrontend()
        val got = mutableListOf<List<Int>>()
        var i = 0
        while (i + frontend.stepSamples <= audio.size) {
            // fed in 10 ms chunks, as the microphone loop does
            var used = 0
            while (used < frontend.stepSamples) {
                used += frontend.process(audio, i + used, frontend.stepSamples - used) { got += it.toList() }
            }
            i += frontend.stepSamples
        }
        assertEquals(expected.size, got.size)
        for (n in expected.indices) assertEquals("feature row $n", expected[n], got[n])
    }

    @Test
    fun decisionNeedsAWarmUpAndAveragesAWindow() {
        val d = WakeDecision(cutoff = 0.97f, window = 5, cooldown = 10)
        // high probabilities right after the start do not count
        repeat(5) { assertFalse(d.add(0.99f)) }
        repeat(10) { assertFalse(d.add(0.0f)) }
        // one high value is not enough: the mean of 5 must exceed the cutoff
        assertFalse(d.add(0.99f))
        repeat(3) { assertFalse(d.add(0.99f)) }
        assertTrue(d.add(0.99f))
        // and then not again until the cool-down has passed
        repeat(20) { assertFalse(d.add(0.99f)) }
        repeat(10) { assertFalse(d.add(0.1f)) }
        repeat(4) { d.add(0.99f) }
        assertTrue(d.add(0.99f))
    }

    @Test
    fun infoNamesTheWakeWordWhenItIsOn() {
        val spec = WakeWordSpec("hey_jarvis", "Hey Jarvis", listOf("en"), "Kevin Ahrendt", "https://example.org", 0.97f, 5, "wake/hey_jarvis.tflite")
        val on = org.json.JSONObject(de.patrick_banholzer.wakepanel.integration.Json.write(WyomingCodec.info("Panel", "1", spec)))
        val model = on.getJSONArray("wake").getJSONObject(0).getJSONArray("models").getJSONObject(0)
        assertEquals("hey_jarvis", model.getString("name"))
        assertEquals("Hey Jarvis", model.getString("phrase"))
        assertEquals("hey_jarvis", on.getJSONObject("satellite").getJSONArray("active_wake_words").getString(0))
        val off = org.json.JSONObject(de.patrick_banholzer.wakepanel.integration.Json.write(WyomingCodec.info("Panel", "1")))
        assertEquals(0, off.getJSONArray("wake").length())
        assertEquals(0, off.getJSONObject("satellite").getInt("max_active_wake_words"))
    }
}
