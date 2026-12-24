// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.power

/** A camera shown over the dashboard because Home Assistant asked for it. */
data class Popup(
    /** Tells one opening from the next, also for the same camera. */
    val id: Int,
    val entityId: String,
    /** The page got the microphone for this popup (two-way audio). */
    val microphone: Boolean = false,
)

/**
 * Which camera popup is open and for how long, as a plain state machine: no
 * Android, no threads. Call [tick] regularly; [onChange] reports every change.
 * Callers must serialise calls (the hub uses the main thread).
 */
class PopupController(
    private val clockMs: () -> Long,
    private val onChange: (Popup?) -> Unit,
) {
    /** How long a popup stays without a touch; counts from the next opening or touch. */
    var durationMs: Long = 60_000

    var current: Popup? = null
        private set

    private var closesAtMs = 0L
    private var lastId = 0

    /** Opens the popup. The camera already shown (it rang again) only stays longer. */
    fun open(entityId: String) {
        if (current?.entityId == entityId) {
            stayFor(durationMs)
            return
        }
        closesAtMs = clockMs() + durationMs
        set(Popup(++lastId, entityId))
    }

    /** A touch: someone is using it. */
    fun activity() {
        if (current != null) stayFor(durationMs)
    }

    /**
     * The page got the microphone. It does not tell when the talking ends, so
     * the popup stays for [TALK_MS] at least instead of cutting it off.
     */
    fun microphone() {
        val popup = current ?: return
        stayFor(TALK_MS)
        if (!popup.microphone) set(popup.copy(microphone = true))
    }

    /** Closes the popup; with [id] only that one (a late answer must not close the next). */
    fun close(id: Int? = null) {
        val popup = current ?: return
        if (id == null || id == popup.id) set(null)
    }

    fun tick() {
        if (current != null && clockMs() >= closesAtMs) set(null)
    }

    /** Never shortens the time left. */
    private fun stayFor(ms: Long) {
        closesAtMs = maxOf(closesAtMs, clockMs() + ms)
    }

    private fun set(popup: Popup?) {
        current = popup
        onChange(popup)
    }

    companion object {
        const val TALK_MS = 5 * 60_000L
    }
}
