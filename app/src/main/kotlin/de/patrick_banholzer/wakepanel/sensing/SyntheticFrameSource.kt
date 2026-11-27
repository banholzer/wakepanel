// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.sensing

import android.os.SystemClock
import de.patrick_banholzer.wakepanel.motion.FrameThrottler
import de.patrick_banholzer.wakepanel.motion.LumaFrame
import de.patrick_banholzer.wakepanel.motion.sim.SyntheticScene

/**
 * A simulated front camera: renders [SyntheticScene] in real time. The scene is
 * reachable through [SimulationControl] so tests and adb can walk a person
 * through the room or switch the light. The tablet's own screen adds light
 * while awake, as on a real wall panel in a dark room.
 */
class SyntheticFrameSource : FrameSource {
    override val info: String = "synthetic 160x120"
    private var thread: Thread? = null

    @Volatile
    private var running = false
    private val scene = SyntheticScene(seed = SystemClock.elapsedRealtime())

    override fun start(fps: Double, onFrame: (LumaFrame) -> Unit) {
        SimulationControl.scene = scene
        scene.displayGlow = SCREEN_GLOW
        scene.settleExposure()
        running = true
        val throttler = FrameThrottler(fps)
        thread = Thread({
            while (running) {
                val ts = SystemClock.elapsedRealtimeNanos()
                if (throttler.accept(ts)) onFrame(scene.render(ts))
                try {
                    Thread.sleep(SENSOR_INTERVAL_MS)
                } catch (_: InterruptedException) {
                    return@Thread
                }
            }
        }, "wakepanel-synthetic").apply { start() }
    }

    override fun stop() {
        running = false
        thread?.interrupt()
        thread = null
        if (SimulationControl.scene === scene) SimulationControl.scene = null
    }

    override fun onDisplayAwake(awake: Boolean) {
        scene.displayGlow = if (awake) SCREEN_GLOW else 0.0
    }

    companion object {
        /** Simulated sensor runs at 10 fps; the throttler picks the analysis rate. */
        private const val SENSOR_INTERVAL_MS = 100L
        private const val SCREEN_GLOW = 0.05
    }
}
