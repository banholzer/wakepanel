// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.sensing

import de.patrick_banholzer.wakepanel.motion.LumaFrame
import de.patrick_banholzer.wakepanel.motion.MotionConfig
import de.patrick_banholzer.wakepanel.motion.MotionDetector
import de.patrick_banholzer.wakepanel.power.EventSource
import de.patrick_banholzer.wakepanel.power.PanelHub

/**
 * Frames in, events out. Runs the detector on the frame source's worker thread
 * and forwards results to the hub. Configuration and suppression requests from
 * the main thread are handed over through volatile fields.
 */
class DetectionPipeline(private val hub: PanelHub, private val source: FrameSource) {
    private val detector = MotionDetector()

    @Volatile
    private var pendingConfig: MotionConfig? = null

    @Volatile
    private var suppressRequested = false

    private var lastFrameNanos = 0L
    private var fpsWindowStart = 0L
    private var fpsCount = 0
    private var fps = 0f

    fun start(fps: Double, config: MotionConfig) {
        pendingConfig = config
        source.start(fps, ::onFrame)
    }

    fun stop() = source.stop()

    fun updateConfig(config: MotionConfig) {
        pendingConfig = config
    }

    /** The display just switched: ignore what its own light does to the image. */
    fun onDisplayChanged(awake: Boolean) {
        source.onDisplayAwake(awake)
        suppressRequested = true
    }

    private fun onFrame(frame: LumaFrame) {
        pendingConfig?.let {
            pendingConfig = null
            if (it != detector.config) detector.config = it
        }
        if (suppressRequested) {
            suppressRequested = false
            detector.suppressUntil(frame.timestampNanos + PanelHub.DISPLAY_CHANGE_SUPPRESS_NANOS)
        }
        val analysis = detector.process(frame)
        updateFps(frame.timestampNanos)
        val exposure = frame.exposure?.let { "${it.exposureTimeNanos / 1000}us/ISO${it.iso}" } ?: "-"
        hub.publishAnalysis(analysis, fps, source.info, exposure)
        analysis.event?.let { hub.onDetection(it, EventSource.CAMERA) }
    }

    private fun updateFps(ts: Long) {
        if (fpsWindowStart == 0L) fpsWindowStart = ts
        fpsCount++
        val span = ts - fpsWindowStart
        if (span >= 3_000_000_000L) {
            fps = (fpsCount - 1) * 1e9f / span
            fpsWindowStart = ts
            fpsCount = 1
        }
        lastFrameNanos = ts
    }
}
