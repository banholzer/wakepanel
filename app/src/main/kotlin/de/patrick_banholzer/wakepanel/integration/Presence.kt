// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.integration

/**
 * Occupancy for Home Assistant: on with motion or a touch, off after
 * [clearAfterMs] without either. Time is elapsed realtime in ms.
 */
class Presence(var clearAfterMs: Long) {
    private var lastSeenMs: Long? = null

    fun seen(nowMs: Long) {
        lastSeenMs = nowMs
    }

    fun occupied(nowMs: Long): Boolean = lastSeenMs?.let { nowMs - it < clearAfterMs } ?: false
}
