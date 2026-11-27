// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.motion.sim

import de.patrick_banholzer.wakepanel.motion.DetectionEvent
import de.patrick_banholzer.wakepanel.motion.FrameAnalysis
import de.patrick_banholzer.wakepanel.motion.LumaFrame
import de.patrick_banholzer.wakepanel.motion.MotionDetector

/**
 * Scene time starts at 0 s; actions and [SyntheticScene.walk] use the same clock.
 *
 * A scripted run of a [SyntheticScene]: actions at given times, frames rendered
 * at the analysis rate and fed to a detector. Used by tests and the simulation report.
 */
class Scenario(
    val name: String,
    val durationSec: Double,
    val fps: Double = 3.0,
    val seed: Long = 1L,
    val width: Int = 160,
    val height: Int = 120,
    private val setup: SyntheticScene.() -> Unit = {},
    private val actions: List<Pair<Double, SyntheticScene.(Detector) -> Unit>> = emptyList(),
) {
    /** What the scenario can do to the detector besides feeding it frames. */
    fun interface Detector {
        fun suppressUntil(nanos: Long)
    }

    data class Recorded(val frame: LumaFrame, val analysis: FrameAnalysis)

    class Result(val name: String, val frames: List<Recorded>) {
        val events: List<Pair<Double, DetectionEvent>> =
            frames.mapNotNull { r -> r.analysis.event?.let { r.frame.timestampNanos / 1e9 to it } }

        fun eventsOf(type: DetectionEvent) = events.filter { it.second == type }.map { it.first }

        fun firstAfter(type: DetectionEvent, sec: Double) = eventsOf(type).firstOrNull { it >= sec }
    }

    fun run(detector: MotionDetector = MotionDetector(), keepFrames: Boolean = false): Result {
        val scene = SyntheticScene(width, height, seed)
        scene.setup()
        scene.settleExposure()
        val pending = actions.sortedBy { it.first }.toMutableList()
        val handle = Detector { detector.suppressUntil(it) }
        val out = ArrayList<Recorded>()
        val frameCount = (durationSec * fps).toInt()
        for (k in 0..frameCount) {
            val tNanos = (k * 1e9 / fps).toLong()
            val tSec = tNanos / 1e9
            while (pending.isNotEmpty() && pending.first().first <= tSec) {
                pending.removeAt(0).second.invoke(scene, handle)
            }
            val frame = scene.render(tNanos)
            val analysis = detector.process(frame)
            out += Recorded(if (keepFrames) frame else LumaFrame(1, 1, ByteArray(1), tNanos), analysis)
        }
        return Result(name, out)
    }
}
