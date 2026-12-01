// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.patrick_banholzer.wakepanel.voice.wake.MicroFrontend
import de.patrick_banholzer.wakepanel.voice.wake.WakeWordDetector
import de.patrick_banholzer.wakepanel.voice.wake.WakeWordSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.random.Random

/**
 * The wake word model on LiteRT against pymicro-wakeword (the reference Home Assistant uses),
 * on synthesised speech: "Hey Jarvis" in an American voice (detected), in a German voice
 * (close, but below the cutoff) and ordinary German sentences (nothing).
 */
@RunWith(AndroidJUnit4::class)
class WakeWordDeviceTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val testAssets = InstrumentationRegistry.getInstrumentation().context.assets

    private fun pcm(name: String): ShortArray {
        val b = ByteBuffer.wrap(testAssets.open("wake/$name.pcm").readBytes()).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        return ShortArray(b.remaining()).also { b.get(it) }
    }

    private fun reference(name: String) = testAssets.open("wake/$name.txt").bufferedReader().readLines()
        .filter { it.isNotBlank() && !it.startsWith("#") }.map { it.toFloat() }

    /** Feeds audio in 10 ms steps; returns the probabilities and whether the wake word fired. */
    private fun run(detector: WakeWordDetector, frontend: MicroFrontend, audio: ShortArray): Pair<List<Float>, Boolean> {
        val probs = mutableListOf<Float>()
        var detected = false
        var i = 0
        while (i + frontend.stepSamples <= audio.size) {
            frontend.process(audio, i, frontend.stepSamples) { f ->
                detector.feed(f)?.let { probs += it; if (detector.detected) detected = true }
            }
            i += frontend.stepSamples
        }
        return probs to detected
    }

    private fun check(name: String, shouldDetect: Boolean) {
        val spec = WakeWordSpec.load(app)
        assertEquals("Hey Jarvis", spec.phrase)
        WakeWordDetector(app, spec).use { detector ->
            val (probs, _) = run(detector, MicroFrontend(), pcm(name))
            val expected = reference(name)
            assertEquals("inferences", expected.size, probs.size)
            val worst = probs.indices.maxOf { abs(probs[it] - expected[it]) }
            // Same features, same model, reference kernels: at most one output step (1/256) apart.
            assertTrue("largest difference to the reference: $worst", worst <= 0.0040f)

            // The decision needs 3 s of warm-up after a start: some room noise first.
            detector.reset()
            val rnd = Random(1)
            val noise = ShortArray(16_000 * 4) { (rnd.nextFloat() * 60 - 30).toInt().toShort() }
            val frontend = MicroFrontend()
            assertFalse("noise alone", run(detector, frontend, noise).second)
            assertEquals(name, shouldDetect, run(detector, frontend, pcm(name)).second)
        }
    }

    @Test
    fun americanHeyJarvisIsDetected() = check("pos_lessac", shouldDetect = true)

    @Test
    fun germanVoiceHeyJarvisMatchesTheReference() = check("pos_thorsten", shouldDetect = false)

    @Test
    fun germanSentencesAreNotDetected() = check("neg_thorsten", shouldDetect = false)
}
