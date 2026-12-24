// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.settings

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "settings")

/** Persists [PanelSettings]. [settings] is null until the stored values have been read once. */
class SettingsRepository(context: Context, scope: CoroutineScope) {
    private val store = context.applicationContext.dataStore

    val settings: StateFlow<PanelSettings?> = store.data
        .map { fromPreferences(it) }
        .stateIn(scope, SharingStarted.Eagerly, null)

    /** The current settings, or defaults if not loaded yet. */
    val current: PanelSettings get() = settings.value ?: PanelSettings()

    /** Reads the stored settings, including a write that [settings] has not shown yet. */
    suspend fun load(): PanelSettings = fromPreferences(store.data.first())

    suspend fun update(transform: (PanelSettings) -> PanelSettings) {
        store.edit { prefs ->
            val updated = transform(fromPreferences(prefs))
            write(prefs, updated)
        }
    }

    private object Keys {
        val startUrl = stringPreferencesKey("start_url")
        val insecureTls = booleanPreferencesKey("insecure_tls_start_host")
        val pullToRefresh = booleanPreferencesKey("pull_to_refresh")
        val idleTimeout = intPreferencesKey("idle_timeout_sec")
        val screenOff = stringPreferencesKey("screen_off_method")
        val brightness = intPreferencesKey("brightness_percent")
        val cameraWake = booleanPreferencesKey("camera_wake")
        val camera = stringPreferencesKey("camera")
        val fps = intPreferencesKey("analysis_fps")
        val sensitivity = intPreferencesKey("sensitivity")
        val requiredFrames = intPreferencesKey("required_frames")
        val windowMs = intPreferencesKey("window_ms")
        val lightOnWakes = booleanPreferencesKey("light_on_wakes")
        val lightOffAction = stringPreferencesKey("light_off_action")
        val lightSensor = booleanPreferencesKey("light_sensor")
        val kioskLock = booleanPreferencesKey("kiosk_lock")
        val homeScreen = booleanPreferencesKey("home_screen")
        val startOnBoot = booleanPreferencesKey("start_on_boot")
        val pin = stringPreferencesKey("pin")
        val frameSource = stringPreferencesKey("frame_source")
        val updateUrl = stringPreferencesKey("update_url")
        val autoUpdate = booleanPreferencesKey("auto_update")
        val autoInstall = booleanPreferencesKey("auto_install")
        val updateInterval = intPreferencesKey("update_interval_min")
        val updateWhileAwake = booleanPreferencesKey("update_while_awake")
        val mqttEnabled = booleanPreferencesKey("mqtt_enabled")
        val mqttHost = stringPreferencesKey("mqtt_host")
        val mqttPort = intPreferencesKey("mqtt_port")
        val mqttTls = booleanPreferencesKey("mqtt_tls")
        val mqttUser = stringPreferencesKey("mqtt_user")
        val haDeviceId = stringPreferencesKey("ha_device_id")
        val haDeviceName = stringPreferencesKey("ha_device_name")
        val presenceClear = intPreferencesKey("presence_clear_sec")
        val cameraStream = booleanPreferencesKey("camera_stream")
        val streamPort = intPreferencesKey("stream_port")
        val motionSnapshot = booleanPreferencesKey("motion_snapshot")
        val popupDuration = intPreferencesKey("popup_duration_sec")
        val voiceEnabled = booleanPreferencesKey("voice_enabled")
        // "voice_port" and "voice_allowed_host" belonged to the Wyoming satellite (port 10700).
        val voicePort = intPreferencesKey("voice_api_port")
        val voiceMac = stringPreferencesKey("voice_mac")
        val voiceButton = booleanPreferencesKey("voice_button")
        val wakeWord = booleanPreferencesKey("wake_word")
        val activeWakeWords = stringPreferencesKey("active_wake_words")
        val radioVoice = booleanPreferencesKey("radio_voice")
    }

    private fun fromPreferences(p: Preferences): PanelSettings {
        val d = PanelSettings()
        return PanelSettings(
            startUrl = p[Keys.startUrl] ?: d.startUrl,
            allowInsecureTlsForStartHost = p[Keys.insecureTls] ?: d.allowInsecureTlsForStartHost,
            pullToRefresh = p[Keys.pullToRefresh] ?: d.pullToRefresh,
            idleTimeoutSec = p[Keys.idleTimeout] ?: d.idleTimeoutSec,
            screenOffMethod = enumOr(p[Keys.screenOff], d.screenOffMethod),
            brightnessPercent = p[Keys.brightness] ?: d.brightnessPercent,
            cameraWake = p[Keys.cameraWake] ?: d.cameraWake,
            camera = enumOr(p[Keys.camera], d.camera),
            analysisFps = p[Keys.fps] ?: d.analysisFps,
            sensitivity = p[Keys.sensitivity] ?: d.sensitivity,
            requiredFrames = p[Keys.requiredFrames] ?: d.requiredFrames,
            windowMs = p[Keys.windowMs] ?: d.windowMs,
            lightOnWakes = p[Keys.lightOnWakes] ?: d.lightOnWakes,
            lightOffAction = enumOr(p[Keys.lightOffAction], d.lightOffAction),
            useLightSensor = p[Keys.lightSensor] ?: d.useLightSensor,
            kioskLock = p[Keys.kioskLock] ?: d.kioskLock,
            homeScreen = p[Keys.homeScreen] ?: d.homeScreen,
            startOnBoot = p[Keys.startOnBoot] ?: d.startOnBoot,
            pin = p[Keys.pin] ?: d.pin,
            frameSource = enumOr(p[Keys.frameSource], d.frameSource),
            updateUrl = p[Keys.updateUrl] ?: d.updateUrl,
            autoUpdate = p[Keys.autoUpdate] ?: d.autoUpdate,
            autoInstall = p[Keys.autoInstall] ?: d.autoInstall,
            updateIntervalMin = p[Keys.updateInterval] ?: d.updateIntervalMin,
            updateWhileAwake = p[Keys.updateWhileAwake] ?: d.updateWhileAwake,
            mqttEnabled = p[Keys.mqttEnabled] ?: d.mqttEnabled,
            mqttHost = p[Keys.mqttHost] ?: d.mqttHost,
            mqttPort = p[Keys.mqttPort] ?: d.mqttPort,
            mqttTls = p[Keys.mqttTls] ?: d.mqttTls,
            mqttUser = p[Keys.mqttUser] ?: d.mqttUser,
            haDeviceId = p[Keys.haDeviceId] ?: d.haDeviceId,
            haDeviceName = p[Keys.haDeviceName] ?: d.haDeviceName,
            presenceClearSec = p[Keys.presenceClear] ?: d.presenceClearSec,
            cameraStream = p[Keys.cameraStream] ?: d.cameraStream,
            streamPort = p[Keys.streamPort] ?: d.streamPort,
            motionSnapshot = p[Keys.motionSnapshot] ?: d.motionSnapshot,
            popupDurationSec = p[Keys.popupDuration] ?: d.popupDurationSec,
            voiceEnabled = p[Keys.voiceEnabled] ?: d.voiceEnabled,
            voicePort = p[Keys.voicePort] ?: d.voicePort,
            voiceMac = p[Keys.voiceMac] ?: d.voiceMac,
            voiceButton = p[Keys.voiceButton] ?: d.voiceButton,
            wakeWord = p[Keys.wakeWord] ?: d.wakeWord,
            activeWakeWords = p[Keys.activeWakeWords]?.split(',')?.filter { it.isNotEmpty() } ?: d.activeWakeWords,
            radioVoice = p[Keys.radioVoice] ?: d.radioVoice,
        )
    }

    private fun write(p: androidx.datastore.preferences.core.MutablePreferences, s: PanelSettings) {
        p[Keys.startUrl] = s.startUrl
        p[Keys.insecureTls] = s.allowInsecureTlsForStartHost
        p[Keys.pullToRefresh] = s.pullToRefresh
        p[Keys.idleTimeout] = s.idleTimeoutSec
        p[Keys.screenOff] = s.screenOffMethod.name
        p[Keys.brightness] = s.brightnessPercent
        p[Keys.cameraWake] = s.cameraWake
        p[Keys.camera] = s.camera.name
        p[Keys.fps] = s.analysisFps
        p[Keys.sensitivity] = s.sensitivity
        p[Keys.requiredFrames] = s.requiredFrames
        p[Keys.windowMs] = s.windowMs
        p[Keys.lightOnWakes] = s.lightOnWakes
        p[Keys.lightOffAction] = s.lightOffAction.name
        p[Keys.lightSensor] = s.useLightSensor
        p[Keys.kioskLock] = s.kioskLock
        p[Keys.homeScreen] = s.homeScreen
        p[Keys.startOnBoot] = s.startOnBoot
        p[Keys.pin] = s.pin
        p[Keys.frameSource] = s.frameSource.name
        p[Keys.updateUrl] = s.updateUrl
        p[Keys.autoUpdate] = s.autoUpdate
        p[Keys.autoInstall] = s.autoInstall
        p[Keys.updateInterval] = s.updateIntervalMin
        p[Keys.updateWhileAwake] = s.updateWhileAwake
        p[Keys.mqttEnabled] = s.mqttEnabled
        p[Keys.mqttHost] = s.mqttHost
        p[Keys.mqttPort] = s.mqttPort
        p[Keys.mqttTls] = s.mqttTls
        p[Keys.mqttUser] = s.mqttUser
        p[Keys.haDeviceId] = s.haDeviceId
        p[Keys.haDeviceName] = s.haDeviceName
        p[Keys.presenceClear] = s.presenceClearSec
        p[Keys.cameraStream] = s.cameraStream
        p[Keys.streamPort] = s.streamPort
        p[Keys.motionSnapshot] = s.motionSnapshot
        p[Keys.popupDuration] = s.popupDurationSec
        p[Keys.voiceEnabled] = s.voiceEnabled
        p[Keys.voicePort] = s.voicePort
        p[Keys.voiceMac] = s.voiceMac
        p.remove(stringPreferencesKey("voice_allowed_host"))
        p.remove(intPreferencesKey("voice_port"))
        p[Keys.voiceButton] = s.voiceButton
        p[Keys.wakeWord] = s.wakeWord
        p[Keys.activeWakeWords] = s.activeWakeWords.joinToString(",")
        p[Keys.radioVoice] = s.radioVoice
    }

    private inline fun <reified E : Enum<E>> enumOr(name: String?, default: E): E =
        name?.let { n -> enumValues<E>().firstOrNull { it.name == n } } ?: default
}
