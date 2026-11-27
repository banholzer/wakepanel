// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.motion

/**
 * Drops frames so that at most [fps] frames per second reach the detector.
 *
 * Camera sensors rarely run below 5-15 fps, so the camera delivers more frames
 * than we want to analyse. A small tolerance keeps the rate stable when the
 * sensor interval does not divide the target interval evenly.
 */
class FrameThrottler(fps: Double) {
    private var intervalNanos = toInterval(fps)
    private var lastAccepted = Long.MIN_VALUE

    var fps: Double = fps
        set(value) {
            field = value
            intervalNanos = toInterval(value)
        }

    fun accept(timestampNanos: Long): Boolean {
        if (lastAccepted != Long.MIN_VALUE && timestampNanos - lastAccepted < intervalNanos * 9 / 10) {
            return false
        }
        lastAccepted = timestampNanos
        return true
    }

    fun reset() {
        lastAccepted = Long.MIN_VALUE
    }

    private fun toInterval(fps: Double): Long {
        require(fps > 0.0) { "fps must be positive" }
        return (1e9 / fps).toLong()
    }
}
