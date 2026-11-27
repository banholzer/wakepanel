// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.ui

/**
 * The hidden way into the settings: [taps] taps in the bottom-right corner within
 * [windowMs]. Taps still reach the web page; a corner is chosen because Home
 * Assistant rarely has controls exactly there.
 */
class CornerTapDetector(
    private val taps: Int = 5,
    private val windowMs: Long = 3_000,
) {
    private val times = ArrayDeque<Long>()

    /** Returns true when this tap completes the sequence. */
    fun onTap(x: Float, y: Float, width: Int, height: Int, cornerPx: Float, timeMs: Long): Boolean {
        val inCorner = x >= width - cornerPx && y >= height - cornerPx
        if (!inCorner) {
            times.clear()
            return false
        }
        times.addLast(timeMs)
        while (times.isNotEmpty() && timeMs - times.first() > windowMs) times.removeFirst()
        if (times.size >= taps) {
            times.clear()
            return true
        }
        return false
    }
}
