// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.sensing

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import de.patrick_banholzer.wakepanel.BuildConfig
import de.patrick_banholzer.wakepanel.R
import de.patrick_banholzer.wakepanel.WakePanelApp
import de.patrick_banholzer.wakepanel.integration.HaBridge
import de.patrick_banholzer.wakepanel.integration.PanelHttpServer
import de.patrick_banholzer.wakepanel.esphome.KeyStore
import de.patrick_banholzer.wakepanel.voice.VoiceIdentity
import de.patrick_banholzer.wakepanel.voice.VoiceSatellite
import de.patrick_banholzer.wakepanel.power.DisplayState
import de.patrick_banholzer.wakepanel.power.EventSource
import de.patrick_banholzer.wakepanel.settings.FrameSourceKind
import de.patrick_banholzer.wakepanel.settings.PanelSettings
import de.patrick_banholzer.wakepanel.ui.KioskActivity
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.io.FileDescriptor
import java.io.PrintWriter

/**
 * Foreground service that keeps detection running while the display is off, and
 * the Home Assistant connection with it.
 *
 * Android only allows camera access from the foreground; a foreground service of
 * type "camera", started while the panel is visible, keeps that access when the
 * screen goes off. A partial wake lock keeps the CPU awake meanwhile (wall panels
 * are on a charger; without it the device may suspend and stop analysing).
 */
class SensorService : LifecycleService() {
    private val app get() = application as WakePanelApp
    private var pipeline: DetectionPipeline? = null
    private var pipelineKey: List<Any>? = null
    private var http: PanelHttpServer? = null
    private var httpPort = 0
    private var voice: VoiceSatellite? = null
    private var voiceKey: List<Any>? = null
    private var light: AmbientLightMonitor? = null
    private var cpuLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        goForeground()
        cpuLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "wakepanel:detection")
            .apply { setReferenceCounted(false) }

        lifecycleScope.launch {
            app.settingsRepository.settings.filterNotNull().collect { configure(it) }
        }
        lifecycleScope.launch {
            app.hub.popup.map { it?.microphone == true }.distinctUntilChanged().collect { voice?.pauseWakeWord(it) }
        }
        // Home Assistant: lives as long as the panel's service, so the panel's
        // availability there goes offline when the panel stops.
        HaBridge(app, lifecycleScope).start()
        lifecycleScope.launch {
            // Skip the current value: only real transitions should suppress detection.
            app.hub.displayState.drop(1).distinctUntilChanged().collect { state ->
                val awake = state == DisplayState.AWAKE
                pipeline?.onDisplayChanged(awake)
                light?.suppressUntil(app.hub.lastDisplayChangeNanos + SUPPRESS_NANOS)
                if (awake) cpuLock?.release() else cpuLock?.acquire(CPU_LOCK_MAX_MS)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        return START_STICKY
    }

    override fun onDestroy() {
        pipeline?.stop()
        light?.stop()
        http?.stop()
        voice?.stop()
        cpuLock?.release()
        super.onDestroy()
    }

    private fun configure(s: PanelSettings) {
        // Camera pipeline: restart only when source, camera or rate changed.
        val wantCamera = s.cameraWanted && (s.frameSource == FrameSourceKind.SYNTHETIC || hasCameraPermission())
        val source = if (BuildConfig.DEBUG) s.frameSource else FrameSourceKind.CAMERA
        val pictures = s.cameraStream || s.motionSnapshot
        val key = listOf(source, s.camera, s.analysisFps, pictures)
        if (!wantCamera) {
            pipeline?.stop()
            pipeline = null
            pipelineKey = null
        } else if (key != pipelineKey) {
            pipeline?.stop()
            val frameSource = when (source) {
                FrameSourceKind.SYNTHETIC -> SyntheticFrameSource()
                FrameSourceKind.CAMERA -> CameraFrameSource(
                    this, this, s.camera,
                    if (pictures) CameraFrameSource.PICTURE_SIZE else CameraFrameSource.DETECTION_SIZE,
                )
            }
            pipeline = DetectionPipeline(app.hub, frameSource).also {
                it.start(s.analysisFps.coerceIn(1, 10).toDouble(), s.motionConfig())
            }
            pipelineKey = key
            app.hub.log(EventSource.SYSTEM, "detection started: $source")
        } else {
            pipeline?.updateConfig(s.motionConfig())
        }

        // Camera pictures over HTTP.
        if (!s.cameraStream || s.streamPort != httpPort) {
            http?.stop()
            http = null
            httpPort = 0
        }
        if (s.cameraStream && http == null) {
            val password = app.secrets.streamPasswordOrNew()
            http = try {
                PanelHttpServer(s.streamPort, PanelSettings.STREAM_USER, { app.secrets.streamPassword.value ?: password }, lifecycleScope) {
                    app.hub.log(EventSource.SYSTEM, it)
                }.also { it.start() }
            } catch (e: java.io.IOException) {
                app.hub.log(EventSource.SYSTEM, "stream: port ${s.streamPort} unavailable (${e.message})")
                null
            }
            httpPort = if (http != null) s.streamPort else 0
        }

        // Assist satellite (ESPHome API).
        if (s.voiceEnabled && s.voiceMac.isEmpty()) {
            // Home Assistant's id for the device: made up once, kept with the settings.
            // (configure() runs again with it).
            app.scope.launch { app.settingsRepository.update { it.copy(voiceMac = it.voiceMac.ifEmpty { VoiceIdentity.newMac() }) } }
        }
        val wantedVoiceKey = if (s.voiceEnabled && s.voiceMac.isNotEmpty()) listOf(s.voicePort, voiceName(s), s.voiceMac) else null
        if (wantedVoiceKey != voiceKey) {
            voice?.stop()
            voice = null
            voiceKey = null
            if (wantedVoiceKey != null) {
                voice = try {
                    VoiceSatellite(
                        context = this,
                        scope = lifecycleScope,
                        port = s.voicePort,
                        identity = VoiceIdentity.of(s.voiceMac, voiceName(s), BuildConfig.VERSION_NAME),
                        keyStore = object : KeyStore {
                            override fun load() = app.secrets.voiceKey

                            override fun save(key: ByteArray?) {
                                app.secrets.voiceKey = key
                            }
                        },
                        activeWakeWords = s.activeWakeWords,
                        saveActiveWakeWords = { ids -> app.scope.launch { app.settingsRepository.update { it.copy(activeWakeWords = ids) } } },
                        onActivity = app.hub::onUserActivity,
                        logger = { app.hub.log(EventSource.SYSTEM, it) },
                    ).also { it.start() }
                } catch (e: java.io.IOException) {
                    app.hub.log(EventSource.SYSTEM, "voice: port ${s.voicePort} unavailable (${e.message})")
                    null
                }
                voiceKey = if (voice != null) wantedVoiceKey else null
                // The microphone needs its foreground service type while the screen is off.
                goForeground()
            }
        }
        voice?.pauseWakeWord(app.hub.popup.value?.microphone == true)
        voice?.setActiveWakeWords(s.activeWakeWords)
        voice?.setWakeWord(s.wakeWord)
        voice?.setRadioVoice(s.radioVoice)

        // Ambient light sensor.
        if (s.useLightSensor && light == null) {
            light = AmbientLightMonitor(
                this,
                onLux = app.hub::publishLux,
                onEvent = { app.hub.onDetection(it, EventSource.LIGHT_SENSOR) },
            ).also { it.start() }
        } else if (!s.useLightSensor && light != null) {
            light?.stop()
            light = null
        }
    }

    private fun voiceName(s: PanelSettings) = s.haDeviceName.ifBlank { "WakePanel ${Build.MODEL}" }

    private fun hasMicPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun hasCameraPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun goForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.notification_channel), NotificationManager.IMPORTANCE_MIN),
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, KioskActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(getString(R.string.notification_text))
            .setContentIntent(open)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .build()
        val type = when {
            Build.VERSION.SDK_INT < Build.VERSION_CODES.R -> 0
            hasCameraPermission() -> ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            else -> 0
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && hasMicPermission() && app.settingsRepository.current.voiceEnabled) {
            // Android allows the microphone type only while the panel is visible; started
            // from the background (boot), the service runs without it until the next start.
            try {
                ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
                return
            } catch (e: RuntimeException) {
                app.hub.log(EventSource.SYSTEM, "voice: no microphone in the background yet (${e.javaClass.simpleName})")
            }
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
    }

    override fun dump(fd: FileDescriptor?, writer: PrintWriter, args: Array<out String>?) {
        writer.print(app.hub.dump())
    }

    companion object {
        private const val CHANNEL = "detection"
        private const val NOTIFICATION_ID = 1
        private const val SUPPRESS_NANOS = 2_500_000_000L
        private const val CPU_LOCK_MAX_MS = 24 * 60 * 60 * 1000L

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, SensorService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, SensorService::class.java))
        }
    }
}
