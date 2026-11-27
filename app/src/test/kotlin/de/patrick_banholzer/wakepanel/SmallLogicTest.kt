// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel

import de.patrick_banholzer.wakepanel.settings.PanelSettings
import de.patrick_banholzer.wakepanel.settings.Pin
import de.patrick_banholzer.wakepanel.ui.CornerTapDetector
import de.patrick_banholzer.wakepanel.ui.normaliseUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SmallLogicTest {
    private val w = 1000
    private val h = 800
    private val corner = 100f

    @Test
    fun fiveCornerTapsOpenSettings() {
        val d = CornerTapDetector()
        val results = (0 until 5).map { d.onTap(950f, 750f, w, h, corner, it * 300L) }
        assertEquals(listOf(false, false, false, false, true), results)
    }

    @Test
    fun tapOutsideCornerResetsSequence() {
        val d = CornerTapDetector()
        repeat(4) { d.onTap(950f, 750f, w, h, corner, it * 300L) }
        assertFalse(d.onTap(500f, 400f, w, h, corner, 1300L))
        assertFalse(d.onTap(950f, 750f, w, h, corner, 1600L))
    }

    @Test
    fun slowTapsDoNotCount() {
        val d = CornerTapDetector()
        val results = (0 until 5).map { d.onTap(950f, 750f, w, h, corner, it * 1000L) }
        assertFalse(results.last())
    }

    @Test
    fun pinRoundTrip() {
        val stored = Pin.hash("1234")
        assertTrue(Pin.verify("1234", stored))
        assertFalse(Pin.verify("4321", stored))
        assertNotEquals("salted", Pin.hash("1234"), stored)
        assertTrue("no pin set", Pin.verify("anything", ""))
        assertFalse("corrupt", Pin.verify("1234", "garbage"))
    }

    @Test
    fun pinRules() {
        assertTrue(Pin.isValid("1234"))
        assertFalse(Pin.isValid("123"))
        assertFalse(Pin.isValid("12a4"))
    }

    @Test
    fun urlGetsSchemeWhenMissing() {
        assertEquals("http://homeassistant.local:8123", normaliseUrl(" homeassistant.local:8123 "))
        assertEquals("https://ha.example", normaliseUrl("https://ha.example"))
    }

    @Test
    fun settingsMapToDetectorConfig() {
        val c = PanelSettings(sensitivity = 100, requiredFrames = 3, windowMs = 1500).motionConfig()
        assertEquals(0.005f, c.triggerFraction, 1e-4f)
        assertEquals(3, c.requiredFrames)
        assertEquals(1_500_000_000L, c.windowNanos)
    }
}
