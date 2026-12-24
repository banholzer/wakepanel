// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel

import de.patrick_banholzer.wakepanel.motion.DetectionEvent
import de.patrick_banholzer.wakepanel.power.DisplayState
import de.patrick_banholzer.wakepanel.power.DisplayState.ASLEEP
import de.patrick_banholzer.wakepanel.power.DisplayState.AWAKE
import de.patrick_banholzer.wakepanel.power.Reason
import de.patrick_banholzer.wakepanel.power.WakeController
import de.patrick_banholzer.wakepanel.settings.LightOffAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WakeControllerTest {
    private var now = 0L
    private val changes = mutableListOf<Pair<DisplayState, Reason>>()

    private fun controller(config: WakeController.Config = WakeController.Config(idleTimeoutMs = 10_000)) =
        WakeController({ now }, config) { s, r -> changes += s to r }

    private fun WakeController.advance(ms: Long) {
        val end = now + ms
        while (now < end) {
            now += 500
            tick()
        }
    }

    @Test
    fun goesToSleepAfterIdleTimeout() {
        val c = controller()
        c.advance(9_500)
        assertEquals(AWAKE, c.state)
        c.advance(500)
        assertEquals(ASLEEP, c.state)
        assertEquals(listOf(ASLEEP to Reason.IDLE), changes)
    }

    @Test
    fun touchRestartsIdleTimer() {
        val c = controller()
        c.advance(8_000)
        c.userActivity()
        c.advance(8_000)
        assertEquals(AWAKE, c.state)
        c.advance(2_000)
        assertEquals(ASLEEP, c.state)
    }

    @Test
    fun motionWakesAndKeepsAwake() {
        val c = controller()
        c.advance(10_000)
        c.detection(DetectionEvent.MOTION)
        assertEquals(AWAKE, c.state)
        assertEquals(ASLEEP to Reason.IDLE, changes[0])
        assertEquals(AWAKE to Reason.MOTION, changes[1])
        // Ongoing motion keeps it on.
        repeat(5) {
            c.advance(8_000)
            c.detection(DetectionEvent.MOTION)
        }
        assertEquals(AWAKE, c.state)
    }

    @Test
    fun motionIgnoredWhenCameraWakeDisabled() {
        val c = controller(WakeController.Config(idleTimeoutMs = 10_000, wakeOnMotion = false))
        c.advance(10_000)
        c.detection(DetectionEvent.MOTION)
        assertEquals(ASLEEP, c.state)
    }

    @Test
    fun lightOnWakesUnlessDisabled() {
        val c = controller()
        c.advance(10_000)
        c.detection(DetectionEvent.LIGHT_ON)
        assertEquals(AWAKE, c.state)
        val d = controller(WakeController.Config(idleTimeoutMs = 10_000, wakeOnLightOn = false))
        d.advance(10_000)
        d.detection(DetectionEvent.LIGHT_ON)
        assertEquals(ASLEEP, d.state)
    }

    @Test
    fun lightOffActions() {
        for ((action, expectedFromSleep, expectedFromAwake) in listOf(
            Triple(LightOffAction.IGNORE, ASLEEP, AWAKE),
            Triple(LightOffAction.WAKE, AWAKE, AWAKE),
            Triple(LightOffAction.SLEEP, ASLEEP, ASLEEP),
        )) {
            val asleep = controller(WakeController.Config(idleTimeoutMs = 10_000, lightOffAction = action))
            asleep.advance(10_000)
            asleep.detection(DetectionEvent.LIGHT_OFF)
            assertEquals("$action from asleep", expectedFromSleep, asleep.state)
            val awake = controller(WakeController.Config(idleTimeoutMs = 10_000, lightOffAction = action))
            awake.detection(DetectionEvent.LIGHT_OFF)
            assertEquals("$action from awake", expectedFromAwake, awake.state)
        }
    }

    @Test
    fun neverIdleWhenTimeoutZero() {
        val c = controller(WakeController.Config(idleTimeoutMs = 0))
        c.advance(3_600_000)
        assertEquals(AWAKE, c.state)
        assertNull(c.remainingMs())
    }

    @Test
    fun holdSuspendsTheIdleTimeoutWhichThenStartsAnew() {
        val c = controller()
        c.hold = true
        c.advance(60_000)
        assertEquals(AWAKE, c.state)
        assertNull(c.remainingMs())
        c.hold = false
        assertEquals(10_000L, c.remainingMs())
        c.advance(9_500)
        assertEquals(AWAKE, c.state)
        c.advance(500)
        assertEquals(ASLEEP, c.state)
    }

    @Test
    fun holdDoesNotKeepTheDisplayOnAgainstACommand() {
        val c = controller()
        c.hold = true
        c.command(ASLEEP)
        assertEquals(ASLEEP, c.state)
    }

    @Test
    fun externalScreenEventsAreTrackedNotFought() {
        val c = controller()
        c.screenOffExternally()
        assertEquals(ASLEEP, c.state)
        c.screenOnExternally()
        assertEquals(AWAKE, c.state)
        assertEquals(listOf(ASLEEP to Reason.EXTERNAL, AWAKE to Reason.EXTERNAL), changes)
    }

    @Test
    fun repeatedInputsDoNotEmitDuplicateTransitions() {
        val c = controller()
        c.userActivity()
        c.detection(DetectionEvent.MOTION)
        c.command(AWAKE)
        assertEquals(emptyList<Pair<DisplayState, Reason>>(), changes)
    }

    @Test
    fun configChangeRestartsTimer() {
        val c = controller()
        c.advance(9_000)
        c.config = WakeController.Config(idleTimeoutMs = 5_000)
        c.advance(4_500)
        assertEquals(AWAKE, c.state)
        c.advance(500)
        assertEquals(ASLEEP, c.state)
    }
}
