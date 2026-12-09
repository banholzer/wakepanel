// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel

import de.patrick_banholzer.wakepanel.voice.PrerollBuffer
import de.patrick_banholzer.wakepanel.voice.VoiceIdentity
import de.patrick_banholzer.wakepanel.voice.VoiceSatellite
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
    fun prerollKeepsTheLastSamplesOldestFirst() {
        val b = PrerollBuffer(4)
        assertEquals(0, b.bytes().size)
        b.add(shortArrayOf(1, 2, 3), 3)
        b.add(shortArrayOf(4, 5, 6, 7), 3) // only n samples count
        val bytes = b.bytes()
        assertEquals(8, bytes.size)
        assertEquals(listOf(3, 4, 5, 6), (0 until 4).map { bytes[2 * it].toInt() })
        b.clear()
        assertEquals(0, b.bytes().size)
    }

    @Test
    fun madeUpMacIsLocallyAdministeredUnicast() {
        repeat(50) {
            val mac = VoiceIdentity.newMac()
            assertEquals(12, mac.length)
            val first = mac.substring(0, 2).toInt(16)
            assertEquals(2, first and 3)
        }
    }

    @Test
    fun everyOfferedWakeWordHasAModel() {
        for (id in VoiceSatellite.WAKE_WORDS) {
            assertTrue(id, java.io.File("src/main/assets/wake/$id.json").exists())
            assertTrue(id, java.io.File("src/main/assets/wake/$id.tflite").exists())
        }
    }
}
