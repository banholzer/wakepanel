// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.motion

/** What a detector reports. Consumers decide which of these wake the display. */
enum class DetectionEvent {
    /** Something moved in a part of the image (a person walked in). */
    MOTION,

    /** The scene got clearly brighter as a whole (a light was switched on). */
    LIGHT_ON,

    /** The scene got clearly darker as a whole (a light was switched off). */
    LIGHT_OFF,
}
