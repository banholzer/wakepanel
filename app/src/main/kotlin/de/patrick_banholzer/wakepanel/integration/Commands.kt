// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.integration

import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt

/** What Home Assistant asked for, parsed from a command topic and its payload. */
sealed interface PanelAction {
    data class Display(val on: Boolean) : PanelAction
    data class Brightness(val percent: Int) : PanelAction
    data object Reload : PanelAction
    data class Url(val url: String) : PanelAction
    data class IdleTimeout(val seconds: Int) : PanelAction
    data class CameraWake(val on: Boolean) : PanelAction
    data class Volume(val percent: Int) : PanelAction

    /** Show this camera over the dashboard; null closes the popup. */
    data class Popup(val entityId: String?) : PanelAction
    data class PopupDuration(val seconds: Int) : PanelAction
}

object Commands {
    /** The action for a command, or null when the key is unknown or the payload invalid. */
    fun parse(key: String, payload: String): PanelAction? {
        val p = payload.trim()
        return when (key) {
            Keys.DISPLAY -> onOff(p)?.let { PanelAction.Display(it) }
            Keys.BRIGHTNESS -> number(p)?.let { PanelAction.Brightness(it.coerceIn(1, 100)) }
            Keys.RELOAD -> if (p == "PRESS") PanelAction.Reload else null
            Keys.URL -> p.takeIf { it.startsWith("http://") || it.startsWith("https://") }?.let { PanelAction.Url(it) }
            Keys.IDLE_TIMEOUT -> number(p)?.takeIf { it in 0..86_400 }?.let { PanelAction.IdleTimeout(it) }
            Keys.CAMERA_WAKE -> onOff(p)?.let { PanelAction.CameraWake(it) }
            Keys.VOLUME -> number(p)?.let { PanelAction.Volume(it.coerceIn(0, 100)) }
            Keys.POPUP -> when {
                p.isEmpty() || p == Keys.POPUP_NONE -> PanelAction.Popup(null)
                CAMERA_ENTITY.matches(p) -> PanelAction.Popup(p)
                else -> null
            }
            Keys.POPUP_DURATION -> number(p)?.takeIf { it in Keys.POPUP_SECONDS }?.let { PanelAction.PopupDuration(it) }
            else -> null
        }
    }

    /** Strict: the id ends up in a script for the dashboard page. */
    private val CAMERA_ENTITY = Regex("camera\\.[a-z0-9_]+")

    private fun onOff(p: String): Boolean? = when (p) {
        "ON" -> true
        "OFF" -> false
        else -> null
    }

    /** Home Assistant sends numbers as "30" or "30.0". */
    private fun number(p: String): Int? = p.toDoubleOrNull()?.takeIf { it.isFinite() }?.roundToInt()
}

/** How values are written for Home Assistant. */
object HaValues {
    /**
     * Lux with two significant digits: enough for automations, and the sensor's
     * flicker in the last digit does not become a stream of state changes.
     */
    fun lux(lux: Float): String {
        if (lux <= 0f || !lux.isFinite()) return "0"
        val magnitude = floor(log10(abs(lux.toDouble()))).toInt()
        val factor = 10.0.pow(1 - magnitude)
        val rounded = (lux * factor).roundToInt() / factor
        return if (magnitude >= 1) rounded.roundToInt().toString() else String.format(Locale.ROOT, "%.${1 - magnitude}f", rounded)
    }
}
