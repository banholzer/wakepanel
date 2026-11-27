// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.motion

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max

/**
 * Detects lights switching on or off from the ambient light sensor.
 *
 * Nearly every tablet has one, it needs next to no power, and unlike the camera
 * it has no auto exposure to fight. A jump of [evThreshold] (log2 of lux)
 * against a slow reference is a switch; slow drifts (daylight) are absorbed.
 */
class LuxLightDetector(
    var evThreshold: Float = 1f,
    /** Also require this absolute change, so 0.5 -> 1.5 lux in the dark is not "light on". */
    var minDeltaLux: Float = 10f,
    private val referenceTauNanos: Long = 5_000_000_000L,
    private val settleNanos: Long = 2_000_000_000L,
) {
    private var reference = Float.NaN
    private var lastTs = Long.MIN_VALUE
    private var settleUntil = Long.MIN_VALUE
    private var suppressUntil = Long.MIN_VALUE

    fun reset() {
        reference = Float.NaN
        lastTs = Long.MIN_VALUE
        settleUntil = Long.MIN_VALUE
        suppressUntil = Long.MIN_VALUE
    }

    fun suppressUntil(untilNanos: Long) {
        suppressUntil = max(suppressUntil, untilNanos)
    }

    /** Feed one reading; returns LIGHT_ON / LIGHT_OFF on a switch, else null. */
    fun onLux(lux: Float, timestampNanos: Long): DetectionEvent? {
        val value = lux.coerceAtLeast(0f)
        val dt = if (lastTs == Long.MIN_VALUE) 0L else (timestampNanos - lastTs).coerceAtLeast(0L)
        lastTs = timestampNanos
        if (reference.isNaN() || timestampNanos < suppressUntil || timestampNanos < settleUntil) {
            reference = value
            return null
        }
        val ev = log2((value + 1f) / (reference + 1f))
        if (abs(ev) >= evThreshold && abs(value - reference) >= minDeltaLux) {
            reference = value
            settleUntil = timestampNanos + settleNanos
            return if (ev > 0) DetectionEvent.LIGHT_ON else DetectionEvent.LIGHT_OFF
        }
        reference += MotionDetector.alphaFor(dt, referenceTauNanos) * (value - reference)
        return null
    }

    private fun log2(x: Float) = (ln(x.toDouble()) / ln(2.0)).toFloat()
}
