// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel

import de.patrick_banholzer.wakepanel.power.Popup
import de.patrick_banholzer.wakepanel.power.PopupController
import de.patrick_banholzer.wakepanel.ui.WebOrigin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PopupControllerTest {
    private var now = 0L
    private val changes = mutableListOf<Popup?>()
    private val popups = PopupController({ now }) { changes += it }.apply { durationMs = 60_000 }

    private fun advance(ms: Long) {
        val end = now + ms
        while (now < end) {
            now += 500
            popups.tick()
        }
    }

    @Test
    fun closesAfterItsDuration() {
        popups.open("camera.door")
        advance(59_500)
        assertEquals("camera.door", popups.current?.entityId)
        advance(500)
        assertNull(popups.current)
        assertEquals(listOf(Popup(1, "camera.door"), null), changes)
    }

    @Test
    fun touchStartsTheDurationAnew() {
        popups.open("camera.door")
        advance(50_000)
        popups.activity()
        advance(59_500)
        assertEquals("camera.door", popups.current?.entityId)
        advance(500)
        assertNull(popups.current)
    }

    @Test
    fun touchWithoutAPopupDoesNothing() {
        popups.activity()
        popups.microphone()
        popups.close()
        assertEquals(emptyList<Popup?>(), changes)
    }

    @Test
    fun sameCameraStaysOpenAnotherReplacesIt() {
        popups.open("camera.door")
        advance(50_000)
        popups.open("camera.door")
        advance(50_000)
        assertEquals(listOf<Popup?>(Popup(1, "camera.door")), changes)
        popups.open("camera.garden")
        assertEquals(Popup(2, "camera.garden"), popups.current)
    }

    @Test
    fun aLateAnswerDoesNotCloseTheNextPopup() {
        popups.open("camera.door")
        popups.open("camera.garden")
        popups.close(1)
        assertEquals(2, popups.current?.id)
        popups.close(2)
        assertNull(popups.current)
    }

    @Test
    fun talkingIsNotCutOffAndEndsWithThePopup() {
        popups.open("camera.door")
        advance(10_000)
        popups.microphone()
        assertTrue(popups.current!!.microphone)
        // A touch must not shorten the time for talking.
        popups.activity()
        advance(PopupController.TALK_MS - 500)
        assertTrue(popups.current!!.microphone)
        advance(500)
        assertNull(popups.current)
        popups.open("camera.door")
        assertFalse(popups.current!!.microphone)
    }

    @Test
    fun microphoneOnlyForTheDashboardsOrigin() {
        val dashboard = "https://ha.example/lovelace/0"
        assertTrue(WebOrigin.same("https://ha.example/", dashboard))
        assertTrue(WebOrigin.same("https://HA.example:443", dashboard))
        assertFalse(WebOrigin.same("http://ha.example/", dashboard))
        assertFalse(WebOrigin.same("https://ha.example:8123/", dashboard))
        assertFalse(WebOrigin.same("https://ha.example.evil.test/", dashboard))
        assertFalse(WebOrigin.same("null", dashboard))
        assertFalse(WebOrigin.same("", ""))
        assertFalse(WebOrigin.same(null, null))
    }
}
