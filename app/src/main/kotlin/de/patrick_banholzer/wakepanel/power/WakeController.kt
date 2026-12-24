// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.power

import de.patrick_banholzer.wakepanel.motion.DetectionEvent
import de.patrick_banholzer.wakepanel.settings.LightOffAction

enum class DisplayState { AWAKE, ASLEEP }

/** Why the display state changed; shown in the event log and the calibration screen. */
enum class Reason { TOUCH, MOTION, LIGHT_ON, LIGHT_OFF, IDLE, EXTERNAL, COMMAND, START }

/**
 * The display power policy as a plain state machine: no Android, no threads.
 * Feed it inputs, call [tick] regularly, and it reports transitions through
 * [onChange]. Callers must serialise calls (the hub uses the main thread).
 */
class WakeController(
    private val clockMs: () -> Long,
    config: Config,
    private val onChange: (DisplayState, Reason) -> Unit,
) {
    data class Config(
        /** 0 = never go idle. */
        val idleTimeoutMs: Long = 120_000,
        val wakeOnMotion: Boolean = true,
        val wakeOnLightOn: Boolean = true,
        val lightOffAction: LightOffAction = LightOffAction.IGNORE,
        /** Motion while awake restarts the idle timer (someone is in front of the panel). */
        val motionKeepsAwake: Boolean = true,
    )

    var config: Config = config
        set(value) {
            field = value
            lastActivityMs = clockMs()
        }

    var state: DisplayState = DisplayState.AWAKE
        private set

    private var lastActivityMs = clockMs()

    /** While set, the idle timeout does not fire (a popup is open); it starts anew afterwards. */
    var hold: Boolean = false
        set(value) {
            if (field && !value) lastActivityMs = clockMs()
            field = value
        }

    /** Milliseconds until the idle timeout fires, or null when asleep, held or never idle. */
    fun remainingMs(): Long? {
        if (state != DisplayState.AWAKE || hold || config.idleTimeoutMs <= 0) return null
        return (config.idleTimeoutMs - (clockMs() - lastActivityMs)).coerceAtLeast(0)
    }

    fun userActivity() {
        lastActivityMs = clockMs()
        transition(DisplayState.AWAKE, Reason.TOUCH)
    }

    fun detection(event: DetectionEvent) {
        when (event) {
            DetectionEvent.MOTION -> when {
                state == DisplayState.ASLEEP && config.wakeOnMotion -> wake(Reason.MOTION)
                state == DisplayState.AWAKE && config.motionKeepsAwake && config.wakeOnMotion -> lastActivityMs = clockMs()
            }
            DetectionEvent.LIGHT_ON -> if (config.wakeOnLightOn) wake(Reason.LIGHT_ON)
            DetectionEvent.LIGHT_OFF -> when (config.lightOffAction) {
                LightOffAction.IGNORE -> Unit
                LightOffAction.WAKE -> wake(Reason.LIGHT_OFF)
                LightOffAction.SLEEP -> transition(DisplayState.ASLEEP, Reason.LIGHT_OFF)
            }
        }
    }

    /** The screen went off without us (power button, system). Track it, do not fight it. */
    fun screenOffExternally() {
        if (state == DisplayState.AWAKE) {
            state = DisplayState.ASLEEP
            onChange(state, Reason.EXTERNAL)
        }
    }

    /** The screen came on without us (power button). Treat as user activity. */
    fun screenOnExternally() {
        lastActivityMs = clockMs()
        if (state == DisplayState.ASLEEP) {
            state = DisplayState.AWAKE
            onChange(state, Reason.EXTERNAL)
        }
    }

    fun command(target: DisplayState) {
        if (target == DisplayState.AWAKE) wake(Reason.COMMAND) else transition(DisplayState.ASLEEP, Reason.COMMAND)
    }

    fun tick() {
        val timeout = config.idleTimeoutMs
        if (state == DisplayState.AWAKE && !hold && timeout > 0 && clockMs() - lastActivityMs >= timeout) {
            transition(DisplayState.ASLEEP, Reason.IDLE)
        }
    }

    private fun wake(reason: Reason) {
        lastActivityMs = clockMs()
        transition(DisplayState.AWAKE, reason)
    }

    private fun transition(target: DisplayState, reason: Reason) {
        if (state == target) return
        state = target
        onChange(target, reason)
    }
}
