// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.motion.sim

/**
 * The standard scenario library. Each one names a real situation at a wall
 * tablet; tests assert the expected detector outcome for each.
 */
object Scenarios {
    private fun at(sec: Double, action: SyntheticScene.(Scenario.Detector) -> Unit) = sec to action

    const val DIM_ROOM = 0.06
    const val DARK_ROOM = 0.01

    fun emptyRoom(durationSec: Double = 600.0, seed: Long = 1L) =
        Scenario("empty-room", durationSec, seed = seed)

    fun emptyDarkRoom(durationSec: Double = 300.0, seed: Long = 2L) =
        Scenario("empty-dark-room", durationSec, seed = seed, setup = { roomLight = DARK_ROOM })

    fun personWalksIn(atSec: Double = 10.0, light: Double = 1.0, seed: Long = 3L) =
        Scenario(
            "person-walks-in" + if (light < 1.0) "-light-$light" else "",
            atSec + 10.0,
            seed = seed,
            setup = { roomLight = light; walk(atSec) },
        )

    fun personStandsStill(atSec: Double = 10.0, seed: Long = 4L) =
        Scenario(
            "person-stands-still",
            180.0,
            seed = seed,
            setup = { walk(atSec, durationSec = 2.0, fromX = -0.25, toX = 0.4, stay = true) },
        )

    fun closeOcclusion(atSec: Double = 10.0, seed: Long = 5L) =
        Scenario(
            "close-occlusion",
            atSec + 10.0,
            seed = seed,
            setup = {
                walk(atSec, durationSec = 1.5, fromX = -0.6, toX = 0.5, widthFraction = 0.9,
                    heightFraction = 1.2, reflectance = 0.05f, stay = true)
            },
        )

    fun lightOn(atSec: Double = 10.0, exposure: Boolean = true, seed: Long = 6L) =
        Scenario(
            "light-on" + if (!exposure) "-no-exposure-metadata" else "",
            atSec + 15.0,
            seed = seed,
            setup = { roomLight = DARK_ROOM; reportExposure = exposure },
            actions = listOf(at(atSec) { roomLight = 1.0 }),
        )

    fun lightOff(atSec: Double = 10.0, exposure: Boolean = true, seed: Long = 7L) =
        Scenario(
            "light-off" + if (!exposure) "-no-exposure-metadata" else "",
            atSec + 15.0,
            seed = seed,
            setup = { reportExposure = exposure },
            actions = listOf(at(atSec) { roomLight = DARK_ROOM }),
        )

    fun dimmerToHalf(atSec: Double = 10.0, seed: Long = 8L) =
        Scenario(
            "dimmer-to-half",
            atSec + 15.0,
            seed = seed,
            actions = listOf(at(atSec) { roomLight = 0.6 }),
        )

    /** Daylight ramping up fourfold over ten minutes. */
    fun slowDaylight(seed: Long = 9L): Scenario {
        val steps = (0..600 step 2).map { s -> at(s.toDouble()) { roomLight = 1.0 + 3.0 * s / 600.0 } }
        return Scenario("slow-daylight", 600.0, seed = seed, actions = steps)
    }

    fun singleFrameGlitches(seed: Long = 10L) =
        Scenario(
            "single-frame-glitches",
            60.0,
            seed = seed,
            actions = listOf(10.0, 20.0, 30.0, 40.0).map { t -> at(t) { glitchNextFrame() } },
        )

    fun flickerBands(seed: Long = 11L) =
        Scenario("flicker-bands", 120.0, seed = seed, setup = { bandingAmplitude = 0.03 })

    fun smallObject(seed: Long = 12L) =
        Scenario("small-object", 120.0, seed = seed, setup = { smallObject(10.0, 0.3) })

    /**
     * Dark room lit mostly by the tablet's own screen; the screen turns off at [atSec].
     * With [suppress], the app tells the detector to ignore the next 2.5 s, as it does in production.
     */
    fun displayTurnsOff(atSec: Double = 10.0, suppress: Boolean = true, seed: Long = 13L) =
        Scenario(
            "display-turns-off" + if (!suppress) "-unsuppressed" else "",
            atSec + 15.0,
            seed = seed,
            setup = { roomLight = 0.02; displayGlow = 0.05 },
            actions = listOf(
                at(atSec) { d ->
                    displayGlow = 0.0
                    if (suppress) d.suppressUntil(((atSec + 2.5) * 1e9).toLong())
                },
            ),
        )

    fun all(): List<Scenario> = listOf(
        emptyRoom(),
        emptyDarkRoom(),
        personWalksIn(),
        personWalksIn(light = DIM_ROOM),
        personWalksIn(light = DARK_ROOM),
        personStandsStill(),
        closeOcclusion(),
        lightOn(),
        lightOn(exposure = false),
        lightOff(),
        lightOff(exposure = false),
        dimmerToHalf(),
        slowDaylight(),
        singleFrameGlitches(),
        flickerBands(),
        smallObject(),
        displayTurnsOff(),
        displayTurnsOff(suppress = false),
    )
}
