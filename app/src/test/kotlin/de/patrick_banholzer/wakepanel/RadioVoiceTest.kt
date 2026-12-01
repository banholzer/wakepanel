// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel

import de.patrick_banholzer.wakepanel.voice.RadioVoice
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

class RadioVoiceTest {
    private fun sine(rate: Int, hz: Double, amplitude: Double, seconds: Double = 0.5): ByteArray {
        val n = (rate * seconds).toInt()
        val b = ByteBuffer.allocate(n * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until n) b.putShort((amplitude * 32767 * sin(2 * PI * hz * i / rate)).toInt().toShort())
        return b.array()
    }

    private fun samples(bytes: ByteArray): ShortArray {
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        return ShortArray(b.remaining()).also { b.get(it) }
    }

    /** RMS of the second half (the filters have settled). */
    private fun rms(bytes: ByteArray): Double {
        val s = samples(bytes).let { it.copyOfRange(it.size / 2, it.size) }
        return sqrt(s.sumOf { it.toDouble() * it } / s.size) / 32768
    }

    private fun through(rate: Int, input: ByteArray) = RadioVoice(rate, 1).process(input)

    @Test
    fun keepsTheVoiceBandAndCutsTheRest() {
        val rate = 44100
        val mid = rms(through(rate, sine(rate, 1000.0, 0.25)))
        val low = rms(through(rate, sine(rate, 50.0, 0.25)))
        val high = rms(through(rate, sine(rate, 15000.0, 0.25)))
        val input = rms(sine(rate, 1000.0, 0.25))
        assertTrue("1 kHz about as loud as before: $mid vs $input", mid in input * 0.6..input * 3.5)
        assertTrue("50 Hz cut: $low vs $mid", low < mid * 0.1)
        assertTrue("15 kHz cut: $high vs $mid", high < mid * 0.1)
    }

    @Test
    fun loudInputIsLimitedInsteadOfWrapping() {
        val rate = 16000
        val out = samples(through(rate, sine(rate, 500.0, 1.0)))
        val peak = out.maxOf { abs(it.toInt()) }
        assertTrue("peak $peak", peak in 26000..32767)
        // a wrapped sample would jump by about 65000
        val jump = (1 until out.size).maxOf { abs(out[it] - out[it - 1]) }
        assertTrue("largest step $jump", jump < 20000)
    }

    @Test
    fun chunkBoundariesDoNotMatter() {
        val rate = 24000
        val input = sine(rate, 440.0, 0.5, 0.2) + sine(rate, 2000.0, 0.5, 0.2)
        val whole = RadioVoice(rate, 2).process(input)
        val fx = RadioVoice(rate, 2)
        var split = ByteArray(0)
        var i = 0
        var size = 1
        while (i < input.size) {
            val end = minOf(input.size, i + size)
            split += fx.process(input.copyOfRange(i, end))
            i = end
            size = size % 37 + 7 // odd and even chunk sizes, samples split across chunks
        }
        assertArrayEquals(whole, split)
    }
}
