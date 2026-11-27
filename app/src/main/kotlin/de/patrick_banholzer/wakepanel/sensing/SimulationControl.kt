// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.sensing

import android.os.SystemClock
import de.patrick_banholzer.wakepanel.motion.sim.SyntheticScene
import de.patrick_banholzer.wakepanel.motion.sim.Scenarios

/**
 * Remote control for the simulated camera (debug builds): used by the settings
 * screen, the adb debug receiver and instrumented tests.
 */
object SimulationControl {
    @Volatile
    var scene: SyntheticScene? = null
        internal set

    private fun nowSec() = SystemClock.elapsedRealtimeNanos() / 1e9

    /** Returns false when no simulated camera is running. */
    fun perform(action: String): Boolean {
        val s = scene ?: return false
        when (action) {
            "walk" -> s.walk(nowSec())
            "stay" -> s.walk(nowSec(), durationSec = 1.5, toX = 0.4, stay = true)
            "clear" -> s.clearObjects()
            "light_on" -> s.roomLight = 1.0
            "light_off" -> s.roomLight = Scenarios.DARK_ROOM
            "dim" -> s.roomLight = Scenarios.DIM_ROOM
            "glitch" -> s.glitchNextFrame()
            "noise_high" -> s.noiseScale = 3.0
            "noise_normal" -> s.noiseScale = 1.0
            else -> return false
        }
        return true
    }

    val actions = listOf("walk", "stay", "clear", "light_on", "light_off", "dim", "glitch", "noise_high", "noise_normal")
}
