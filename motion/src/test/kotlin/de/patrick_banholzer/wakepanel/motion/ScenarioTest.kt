// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.motion

import de.patrick_banholzer.wakepanel.motion.DetectionEvent.LIGHT_OFF
import de.patrick_banholzer.wakepanel.motion.DetectionEvent.LIGHT_ON
import de.patrick_banholzer.wakepanel.motion.DetectionEvent.MOTION
import de.patrick_banholzer.wakepanel.motion.sim.Scenario
import de.patrick_banholzer.wakepanel.motion.sim.Scenarios
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** End-to-end detector behaviour on simulated camera streams at 3 fps. */
class ScenarioTest {

    private fun Scenario.Result.describe() = "$name: events=$events"

    private fun assertQuiet(result: Scenario.Result) {
        assertTrue("expected no events, ${result.describe()}", result.events.isEmpty())
    }

    @Test
    fun emptyRoomStaysQuietForTenMinutes() {
        for (seed in 1L..3L) assertQuiet(Scenarios.emptyRoom(seed = seed).run())
    }

    @Test
    fun emptyDarkRoomWithHighGainNoiseStaysQuiet() {
        for (seed in 1L..3L) assertQuiet(Scenarios.emptyDarkRoom(seed = seed).run())
    }

    @Test
    fun personWalkingInTriggersMotionWithinOneSecond() {
        for (seed in 1L..5L) {
            val r = Scenarios.personWalksIn(atSec = 10.0, seed = seed).run()
            val t = r.firstAfter(MOTION, 10.0)
            assertNotNull("no motion, ${r.describe()}", t)
            assertTrue("motion too late at $t, ${r.describe()}", t!! <= 11.0)
            assertTrue("events before entry, ${r.describe()}", r.events.none { it.first < 10.0 })
            assertTrue("light event on walk-in, ${r.describe()}", r.eventsOf(LIGHT_OFF).isEmpty())
        }
    }

    @Test
    fun personWalkingInDimRoomIsDetected() {
        val r = Scenarios.personWalksIn(light = Scenarios.DIM_ROOM).run()
        val t = r.firstAfter(MOTION, 10.0)
        assertNotNull("no motion in dim room, ${r.describe()}", t)
        assertTrue(r.describe(), t!! <= 11.5)
    }

    @Test
    fun personStandingStillIsEventuallyAbsorbed() {
        val r = Scenarios.personStandsStill().run()
        assertNotNull(r.describe(), r.firstAfter(MOTION, 10.0))
        val late = r.eventsOf(MOTION).filter { it > 60.0 }
        assertTrue("still retriggering after 60 s, ${r.describe()}", late.isEmpty())
    }

    @Test
    fun closeDarkOcclusionIsMotionNotLightOff() {
        val r = Scenarios.closeOcclusion().run()
        assertNotNull(r.describe(), r.firstAfter(MOTION, 10.0))
        assertTrue(r.describe(), r.eventsOf(LIGHT_OFF).isEmpty())
    }

    @Test
    fun lightOnIsReportedAsLightOnOnly() {
        for (exposure in listOf(true, false)) {
            val r = Scenarios.lightOn(exposure = exposure).run()
            assertEquals(r.describe(), listOf(LIGHT_ON), r.events.map { it.second })
            assertTrue(r.describe(), r.events.single().first in 10.0..10.7)
        }
    }

    @Test
    fun lightOffIsReportedAsLightOffOnly() {
        for (exposure in listOf(true, false)) {
            val r = Scenarios.lightOff(exposure = exposure).run()
            assertEquals(r.describe(), listOf(LIGHT_OFF), r.events.map { it.second })
            assertTrue(r.describe(), r.events.single().first in 10.0..10.7)
        }
    }

    @Test
    fun dimmingToSixtyPercentIsNotALightSwitch() {
        assertQuiet(Scenarios.dimmerToHalf().run())
    }

    @Test
    fun slowDaylightIsAbsorbed() {
        assertQuiet(Scenarios.slowDaylight().run())
    }

    @Test
    fun singleFrameGlitchesDoNotTrigger() {
        assertQuiet(Scenarios.singleFrameGlitches().run())
    }

    @Test
    fun singleFrameGlitchWouldTriggerWithOneRequiredFrame() {
        // Sanity check that the glitch is a real change and M-of-N is what filters it.
        val r = Scenarios.singleFrameGlitches().run(MotionDetector(MotionConfig(requiredFrames = 1)))
        assertTrue(r.describe(), r.eventsOf(MOTION).size >= 3)
    }

    @Test
    fun mildFlickerBandsDoNotTrigger() {
        assertQuiet(Scenarios.flickerBands().run())
    }

    @Test
    fun smallObjectDoesNotTrigger() {
        assertQuiet(Scenarios.smallObject().run())
    }

    @Test
    fun displayTurningOffIsIgnoredWhenSuppressed() {
        assertQuiet(Scenarios.displayTurnsOff(suppress = true).run())
    }

    @Test
    fun displayTurningOffWithoutSuppressionWouldWakeItself() {
        // Documents the feedback loop that suppression exists for.
        val r = Scenarios.displayTurnsOff(suppress = false).run()
        assertTrue(r.describe(), r.events.isNotEmpty())
    }
}
