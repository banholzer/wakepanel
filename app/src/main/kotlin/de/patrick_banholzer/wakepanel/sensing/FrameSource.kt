// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.sensing

import de.patrick_banholzer.wakepanel.motion.LumaFrame

/** Something that delivers luma frames at roughly [fps] to a callback on a worker thread. */
interface FrameSource {
    /** Human-readable description for diagnostics (camera id, resolution, fps range). */
    val info: String

    fun start(fps: Double, onFrame: (LumaFrame) -> Unit)

    fun stop()

    /** The display switched; a simulated source uses this to model the screen's own light. */
    fun onDisplayAwake(awake: Boolean) {}
}
