// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.settings

import de.patrick_banholzer.wakepanel.BuildConfig
import de.patrick_banholzer.wakepanel.motion.MotionConfig

/** How the display is switched off when the panel goes idle. */
enum class ScreenOffMethod {
    /** Device admin (real off) when available, otherwise dim overlay. */
    AUTO,

    /** Black overlay and minimum backlight; the display stays technically on. Needs no rights. */
    DIM,

    /** DevicePolicyManager.lockNow(): the display really turns off. Needs device admin. */
    DEVICE_ADMIN,
}

enum class CameraFacing { FRONT, BACK }

/** What happens when the room light goes off. */
enum class LightOffAction { IGNORE, WAKE, SLEEP }

enum class FrameSourceKind {
    CAMERA,

    /** Simulated camera (debug builds): a synthetic room driven by adb or the settings screen. */
    SYNTHETIC,
}

data class PanelSettings(
    val startUrl: String = "",
    /** Proceed past TLS errors, but only for the host of [startUrl]. For self-signed LAN setups. */
    val allowInsecureTlsForStartHost: Boolean = false,
    /** Pull down to reload; a second pull soon after also clears the web cache. */
    val pullToRefresh: Boolean = true,

    /** Idle time before the display goes off; 0 = never. */
    val idleTimeoutSec: Int = 120,
    val screenOffMethod: ScreenOffMethod = ScreenOffMethod.AUTO,
    /** Fixed brightness 1..100 while awake, or -1 to follow the system. */
    val brightnessPercent: Int = -1,

    val cameraWake: Boolean = true,
    val camera: CameraFacing = CameraFacing.FRONT,
    val analysisFps: Int = 3,
    /** 0..100, see [MotionConfig.triggerFractionForSensitivity]. */
    val sensitivity: Int = 50,
    val requiredFrames: Int = 2,
    val windowMs: Int = 1000,
    val lightOnWakes: Boolean = true,
    val lightOffAction: LightOffAction = LightOffAction.IGNORE,
    val useLightSensor: Boolean = true,

    val kioskLock: Boolean = false,
    val homeScreen: Boolean = false,
    val startOnBoot: Boolean = true,
    /** "salt:hash" (see Pin), or empty for no PIN. */
    val pin: String = "",

    val frameSource: FrameSourceKind = FrameSourceKind.CAMERA,

    /** Update source: a directory URL with version.properties and the APK; empty = no updates. */
    val updateUrl: String = BuildConfig.DEFAULT_UPDATE_URL,
    /** Check the update source at [updateIntervalMin], while the display is off. */
    val autoUpdate: Boolean = true,
    /**
     * Install what an automatic check finds without asking, where Android allows it
     * (device owner, or "Install unknown apps" on Android 12+). Otherwise the panel asks.
     */
    val autoInstall: Boolean = true,
    /** Minutes between automatic checks, see [de.patrick_banholzer.wakepanel.update.UpdatePolicy.INTERVALS_MIN]. */
    val updateIntervalMin: Int = if (BuildConfig.DEV_UPDATES) 5 else 360,
    /** Also check and install while the display is on (development: every change arrives quickly). */
    val updateWhileAwake: Boolean = BuildConfig.DEV_UPDATES,

    /** Home Assistant over MQTT (see integration/HaBridge). The password is in SecretStore. */
    val mqttEnabled: Boolean = false,
    val mqttHost: String = "",
    val mqttPort: Int = 1883,
    val mqttTls: Boolean = false,
    val mqttUser: String = "",
    /** Device id in topics and unique ids; generated when MQTT is first switched on. */
    val haDeviceId: String = "",
    /** Device name in Home Assistant; empty: "WakePanel" and the model. */
    val haDeviceName: String = "",
    /** Occupancy goes off this long after the last motion or touch. */
    val presenceClearSec: Int = 60,
    /** MJPEG stream and snapshot over HTTP (basic auth, user [STREAM_USER]). */
    val cameraStream: Boolean = false,
    val streamPort: Int = 8081,
    /** A camera picture to Home Assistant over MQTT on motion. */
    val motionSnapshot: Boolean = false,
    /** A camera popup from Home Assistant closes after this long without a touch. */
    val popupDurationSec: Int = 60,
    /** Assist satellite over the ESPHome API (see voice/VoiceSatellite). The encryption key is in SecretStore. */
    val voiceEnabled: Boolean = false,
    val voicePort: Int = 6053,
    /**
     * The panel's made-up MAC address (12 hex digits, locally administered):
     * Home Assistant's id for the voice device. Generated when voice is first switched on.
     */
    val voiceMac: String = "",
    /** The microphone button on the panel. */
    val voiceButton: Boolean = true,
    /** Listen for wake words on the panel (microphone always open). */
    val wakeWord: Boolean = false,
    /** The wake words listened for (ids of voice/wake models); Home Assistant chooses them. */
    val activeWakeWords: List<String> = listOf("hey_jarvis"),
    /** Answers and announcements sound tinny, as over a telephone (voice/RadioVoice). */
    val radioVoice: Boolean = false,
) {
    /** The camera also runs when only pictures are wanted (detection then runs too). */
    val cameraWanted: Boolean get() = cameraWake || cameraStream || motionSnapshot

    val detectionWanted: Boolean get() = cameraWanted || useLightSensor

    fun motionConfig(): MotionConfig = MotionConfig(
        triggerFraction = MotionConfig.triggerFractionForSensitivity(sensitivity),
        requiredFrames = requiredFrames.coerceIn(1, 10),
        windowNanos = windowMs.coerceIn(200, 10_000) * 1_000_000L,
    )

    companion object {
        val IDLE_PRESETS_SEC = listOf(15, 30, 60, 120, 300, 600, 1800, 0)
        val PRESENCE_PRESETS_SEC = listOf(30, 60, 120, 300, 600)
        const val STREAM_USER = "wakepanel"
    }
}
