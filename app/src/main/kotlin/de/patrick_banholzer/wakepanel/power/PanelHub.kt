// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.power

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import de.patrick_banholzer.wakepanel.motion.DetectionEvent
import de.patrick_banholzer.wakepanel.motion.FrameAnalysis
import de.patrick_banholzer.wakepanel.settings.PanelSettings
import de.patrick_banholzer.wakepanel.settings.ScreenOffMethod
import de.patrick_banholzer.wakepanel.settings.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class EventSource { CAMERA, LIGHT_SENSOR, TOUCH, SYSTEM, COMMAND }

data class LoggedEvent(val wallTimeMs: Long, val source: EventSource, val text: String)

/** A detection or a touch, for listeners such as the Home Assistant bridge. */
data class HubEvent(val source: EventSource, val detection: DetectionEvent?)

/** What other parts of the app ask the panel's activity to do. */
enum class PanelCommand { RELOAD }

/** Live numbers for the calibration screen and for dumpsys. */
data class Diagnostics(
    val analysis: FrameAnalysis? = null,
    val framesAnalysed: Long = 0,
    val measuredFps: Float = 0f,
    val lux: Float? = null,
    val sourceInfo: String = "",
    /** Exposure of the last frame as reported by the camera, if any. */
    val exposure: String = "-",
    val effectiveScreenOff: ScreenOffMethod = ScreenOffMethod.DIM,
    val idleRemainingMs: Long? = null,
    val log: List<LoggedEvent> = emptyList(),
)

/**
 * The single place where inputs (touch, detections, system screen events) meet
 * the display policy. Everything runs on the main thread; detections from the
 * analysis thread are posted here.
 */
class PanelHub(
    private val context: Context,
    val settingsRepository: SettingsRepository,
    private val scope: CoroutineScope,
    private val screenPower: ScreenPower = ScreenPower(context),
) {
    private val _displayState = MutableStateFlow(DisplayState.AWAKE)
    val displayState: StateFlow<DisplayState> = _displayState.asStateFlow()

    private val _events = MutableSharedFlow<HubEvent>(extraBufferCapacity = 32)

    /** Detections and touches as they happen (not replayed). */
    val events: SharedFlow<HubEvent> = _events.asSharedFlow()

    private val _commands = MutableSharedFlow<PanelCommand>(extraBufferCapacity = 8)

    /** Collected by the panel's activity while it exists. */
    val commands: SharedFlow<PanelCommand> = _commands.asSharedFlow()

    fun send(command: PanelCommand) {
        _commands.tryEmit(command)
    }

    private val _diagnostics = MutableStateFlow(Diagnostics())
    val diagnostics: StateFlow<Diagnostics> = _diagnostics.asStateFlow()

    /** Elapsed-realtime of the last display state change; detectors suppress events after it. */
    @Volatile
    var lastDisplayChangeNanos: Long = 0L
        private set

    private val controller = WakeController(
        clockMs = { SystemClock.elapsedRealtime() },
        config = WakeController.Config(),
        onChange = ::onStateChange,
    )

    private val popups = PopupController(clockMs = { SystemClock.elapsedRealtime() }, onChange = ::onPopupChange)

    private val _popup = MutableStateFlow<Popup?>(null)

    /** The camera Home Assistant asked to show, while it is shown. */
    val popup: StateFlow<Popup?> = _popup.asStateFlow()

    private val settings: PanelSettings get() = settingsRepository.current

    init {
        scope.launch {
            settingsRepository.settings.filterNotNull().collect { applySettings(it) }
        }
        scope.launch {
            while (true) {
                delay(TICK_MS)
                popups.tick()
                controller.tick()
                _diagnostics.update { it.copy(idleRemainingMs = controller.remainingMs()) }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        ContextCompat.registerReceiver(
            context,
            object : BroadcastReceiver() {
                override fun onReceive(c: Context, intent: Intent) {
                    when (intent.action) {
                        Intent.ACTION_SCREEN_OFF -> controller.screenOffExternally()
                        Intent.ACTION_SCREEN_ON -> controller.screenOnExternally()
                    }
                }
            },
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    private fun applySettings(s: PanelSettings) {
        controller.config = WakeController.Config(
            idleTimeoutMs = s.idleTimeoutSec * 1000L,
            wakeOnMotion = s.cameraWake,
            wakeOnLightOn = s.lightOnWakes,
            lightOffAction = s.lightOffAction,
        )
        popups.durationMs = s.popupDurationSec * 1000L
        _diagnostics.update { it.copy(effectiveScreenOff = screenPower.effectiveMethod(s.screenOffMethod)) }
    }

    fun onUserActivity() {
        popups.activity()
        controller.userActivity()
        _events.tryEmit(HubEvent(EventSource.TOUCH, null))
    }

    /** Called from any thread. */
    fun onDetection(event: DetectionEvent, source: EventSource) {
        scope.launch(Dispatchers.Main) {
            log(source, event.name)
            controller.detection(event)
            _events.tryEmit(HubEvent(source, event))
        }
    }

    fun command(target: DisplayState) {
        scope.launch(Dispatchers.Main) { controller.command(target) }
    }

    /** Wakes the display and shows [entityId] (a camera) over the dashboard. From any thread. */
    fun openPopup(entityId: String) {
        scope.launch(Dispatchers.Main) {
            popups.open(entityId)
            controller.command(DisplayState.AWAKE)
        }
    }

    /** Closes the popup; with [id] only if it is still that one. From any thread. */
    fun closePopup(id: Int? = null) {
        scope.launch(Dispatchers.Main) { popups.close(id) }
    }

    /** The page is about to get the microphone for the open popup. Main thread. */
    fun onPopupMicrophone() {
        log(EventSource.SYSTEM, "popup: microphone for the page")
        popups.microphone()
    }

    private fun onPopupChange(popup: Popup?) {
        if (popup?.id != _popup.value?.id) log(EventSource.SYSTEM, popup?.let { "popup: ${it.entityId}" } ?: "popup: closed")
        _popup.value = popup
        controller.hold = popup != null
    }

    /** Called from the analysis thread with every analysed frame. */
    fun publishAnalysis(analysis: FrameAnalysis, fps: Float, sourceInfo: String, exposure: String) {
        _diagnostics.update {
            it.copy(
                analysis = analysis,
                framesAnalysed = it.framesAnalysed + 1,
                measuredFps = fps,
                sourceInfo = sourceInfo,
                exposure = exposure,
            )
        }
    }

    fun publishLux(lux: Float) {
        _diagnostics.update { it.copy(lux = lux) }
    }

    fun log(source: EventSource, text: String) {
        Log.i(TAG, "$source: $text")
        _diagnostics.update {
            it.copy(log = (listOf(LoggedEvent(System.currentTimeMillis(), source, text)) + it.log).take(LOG_SIZE))
        }
    }

    private fun onStateChange(state: DisplayState, reason: Reason) {
        lastDisplayChangeNanos = SystemClock.elapsedRealtimeNanos()
        log(EventSource.SYSTEM, "display $state ($reason)")
        _displayState.value = state
        if (state == DisplayState.ASLEEP) popups.close()
        when {
            reason == Reason.EXTERNAL -> Unit // the system already did it
            state == DisplayState.ASLEEP -> {
                val used = screenPower.sleep(settings.screenOffMethod)
                _diagnostics.update { it.copy(effectiveScreenOff = used) }
            }
            else -> screenPower.wake()
        }
    }

    /** Text for `adb shell dumpsys activity service ...SensorService`. */
    fun dump(): String {
        val d = _diagnostics.value
        val a = d.analysis
        return buildString {
            appendLine("display=${_displayState.value} interactive=${screenPower.isInteractive}")
            appendLine("screenOff=${d.effectiveScreenOff} admin=${screenPower.isAdminActive()} owner=${screenPower.isDeviceOwner()}")
            appendLine("idleRemainingMs=${controller.remainingMs()}")
            appendLine("popup=${_popup.value}")
            appendLine("source=${d.sourceInfo} frames=${d.framesAnalysed} fps=${"%.1f".format(d.measuredFps)} lux=${d.lux} exposure=${d.exposure}")
            if (a != null) {
                appendLine(
                    "detector state=${a.state} changed=${"%.3f".format(a.changedFraction)} gain=${"%.2f".format(a.gain)} " +
                        "ev=${"%.2f".format(a.brightnessChangeEv)} luma=${"%.1f".format(a.meanLuma)} sigma=${"%.2f".format(a.noiseSigma)}",
                )
            }
            d.log.take(20).forEach { appendLine("log ${it.wallTimeMs} ${it.source} ${it.text}") }
        }
    }

    companion object {
        private const val TAG = "WakePanel/Hub"
        private const val TICK_MS = 500L
        private const val LOG_SIZE = 50

        /** Detectors ignore events this long after a display change (the screen's own light). */
        const val DISPLAY_CHANGE_SUPPRESS_NANOS = 2_500_000_000L
    }
}
