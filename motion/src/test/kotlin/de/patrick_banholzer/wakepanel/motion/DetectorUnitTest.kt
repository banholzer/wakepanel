// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.motion

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DetectorUnitTest {

    @Test
    fun blockGridAveragesBlocks() {
        val w = 8
        val h = 4
        val data = ByteArray(w * h) { i -> if (i % w < 4) 10 else 200.toByte() }
        val out = BlockGrid(2, 1).downsample(LumaFrame(w, h, data, 0L))
        assertArrayEquals(floatArrayOf(10f, 200f), out, 0.001f)
    }

    @Test
    fun blockGridHonoursRowStrideAndPixelStride() {
        // 4x2 image, each pixel stored twice (pixelStride 2), rows padded to 12 bytes.
        val w = 4
        val h = 2
        val rowStride = 12
        val data = ByteArray(rowStride * h) { 99 }
        for (y in 0 until h) for (x in 0 until w) data[y * rowStride + x * 2] = (x * 10).toByte()
        val frame = LumaFrame(w, h, data, 0L, rowStride = rowStride, pixelStride = 2)
        val out = BlockGrid(2, 1).downsample(frame)
        assertArrayEquals(floatArrayOf(5f, 25f), out, 0.001f)
    }

    @Test
    fun throttlerLimitsRate() {
        val t = FrameThrottler(3.0)
        // Camera at 15 fps for 2 seconds.
        val accepted = (0 until 30).count { t.accept(it * 66_666_667L) }
        assertEquals(6, accepted)
    }

    @Test
    fun throttlerToleratesJitter() {
        val t = FrameThrottler(2.0)
        assertTrue(t.accept(0L))
        assertFalse(t.accept(300_000_000L))
        assertTrue(t.accept(480_000_000L)) // within 10 % of 500 ms
    }

    @Test
    fun sensitivityMapsMonotonically() {
        val values = (0..100 step 10).map { MotionConfig.triggerFractionForSensitivity(it) }
        assertTrue(values.zipWithNext().all { (a, b) -> b < a })
        assertEquals(0.2f, values.first(), 1e-4f)
        assertEquals(0.005f, values.last(), 1e-4f)
        assertEquals(MotionConfig().triggerFraction, MotionConfig.triggerFractionForSensitivity(50), 0.003f)
    }

    @Test
    fun sceneBrightnessCancelsExposure() {
        // Same luma at double exposure means the scene is one EV darker.
        val a = MotionDetector.sceneBrightness(100.0, Exposure(10_000_000, 100), 2.2f)
        val b = MotionDetector.sceneBrightness(100.0, Exposure(20_000_000, 100), 2.2f)
        assertEquals(-1.0, b - a, 1e-9)
    }

    @Test
    fun luxDetectorReportsSwitchesAndIgnoresDrift() {
        val d = LuxLightDetector()
        var t = 0L
        fun feed(lux: Float) = d.onLux(lux, t).also { t += 200_000_000L }
        assertNull(feed(5f))
        // Slow drift 5 -> 15 lux over a minute: nothing.
        repeat(300) { assertNull(feed(5f + it / 30f)) }
        assertEquals(DetectionEvent.LIGHT_ON, feed(300f))
        // Settling: readings right after are ignored.
        assertNull(feed(310f))
        t += 3_000_000_000L
        assertNull(feed(305f))
        assertEquals(DetectionEvent.LIGHT_OFF, feed(4f))
    }

    @Test
    fun luxDetectorIgnoresTinyAbsoluteChangesInTheDark() {
        val d = LuxLightDetector()
        assertNull(d.onLux(0.5f, 0L))
        assertNull(d.onLux(6f, 200_000_000L)) // 3.5x but only +5.5 lux
    }

    @Test
    fun luxDetectorSuppressionSwallowsDisplayLight() {
        val d = LuxLightDetector()
        assertNull(d.onLux(2f, 0L))
        d.suppressUntil(2_000_000_000L)
        assertNull(d.onLux(40f, 1_000_000_000L))
        assertNull(d.onLux(40f, 2_500_000_000L))
    }
}
