// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.integration

import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.webkit.WebViewCompat
import de.patrick_banholzer.wakepanel.BuildConfig
import de.patrick_banholzer.wakepanel.R
import de.patrick_banholzer.wakepanel.WakePanelApp
import de.patrick_banholzer.wakepanel.integration.mqtt.MqttMessage
import de.patrick_banholzer.wakepanel.integration.mqtt.MqttOptions
import de.patrick_banholzer.wakepanel.integration.mqtt.MqttSession
import de.patrick_banholzer.wakepanel.motion.DetectionEvent
import de.patrick_banholzer.wakepanel.power.DisplayState
import de.patrick_banholzer.wakepanel.power.EventSource
import de.patrick_banholzer.wakepanel.power.PanelCommand
import de.patrick_banholzer.wakepanel.sensing.CameraTap
import de.patrick_banholzer.wakepanel.settings.PanelSettings
import de.patrick_banholzer.wakepanel.settings.ScreenOffMethod
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean

/** Connection state, for the settings screen. */
sealed interface BridgeStatus {
    data object Off : BridgeStatus
    data class Connecting(val host: String) : BridgeStatus
    data class Connected(val host: String) : BridgeStatus
    data class Failed(val reason: String) : BridgeStatus
}

/**
 * The panel as a Home Assistant device over MQTT: discovery, states, commands.
 * Runs in [scope] (the sensor service) while MQTT is switched on; reconnects
 * with backoff. States are published when they change, at most about once a
 * second; occupancy and light events right away.
 */
class HaBridge(private val app: WakePanelApp, private val scope: CoroutineScope) {
    private val stats = DeviceStats(app)
    private val presence = Presence(60_000)
    private val hasLightSensor = app.getSystemService(SensorManager::class.java).getDefaultSensor(Sensor.TYPE_LIGHT) != null

    /** Wakes the publisher before its next tick. */
    private val kick = Channel<Unit>(Channel.CONFLATED)
    private val roomLightEvents = Channel<String>(16)
    private val resendAll = AtomicBoolean(true)

    private data class Connection(
        val host: String,
        val port: Int,
        val tls: Boolean,
        val user: String,
        val deviceId: String,
        val deviceName: String,
        val snapshots: Boolean,
    )

    fun start() {
        scope.launch {
            app.hub.events.collect { e ->
                if (e.source == EventSource.TOUCH || e.detection == DetectionEvent.MOTION) presence.seen(SystemClock.elapsedRealtime())
                when (e.detection) {
                    DetectionEvent.LIGHT_ON -> roomLightEvents.trySend(Keys.EVENT_LIGHT_ON)
                    DetectionEvent.LIGHT_OFF -> roomLightEvents.trySend(Keys.EVENT_LIGHT_OFF)
                    else -> Unit
                }
                kick.trySend(Unit)
            }
        }
        scope.launch { app.hub.popup.collect { kick.trySend(Unit) } }
        scope.launch {
            val settings = app.settingsRepository.settings.filterNotNull()
            launch { settings.collect { presence.clearAfterMs = it.presenceClearSec * 1000L } }
            combine(settings.map(::connectionOf).distinctUntilChanged(), app.secrets.mqttPassword) { c, pw -> c to pw }
                .collectLatest { (c, pw) ->
                    when {
                        c == null -> app.haStatus.value = BridgeStatus.Off
                        c.deviceId.isEmpty() -> app.settingsRepository.update { it.copy(haDeviceId = newDeviceId()) }
                        else -> stayConnected(c, pw)
                    }
                }
        }
    }

    private fun connectionOf(s: PanelSettings): Connection? {
        if (!s.mqttEnabled || s.mqttHost.isBlank()) return null
        val name = s.haDeviceName.ifBlank { "WakePanel ${Build.MODEL}" }
        return Connection(s.mqttHost.trim(), s.mqttPort, s.mqttTls, s.mqttUser.trim(), s.haDeviceId, name, s.motionSnapshot)
    }

    private suspend fun stayConnected(c: Connection, password: String?) {
        val topics = PanelTopics(c.deviceId)
        val options = MqttOptions(
            host = c.host,
            port = c.port,
            tls = c.tls,
            username = c.user.ifEmpty { null },
            password = password,
            clientId = "wakepanel-${c.deviceId}",
            will = MqttMessage(topics.availability, PanelTopics.OFFLINE.toByteArray(), retain = true),
        )
        var backoffMs = MIN_BACKOFF_MS
        while (true) {
            app.haStatus.value = BridgeStatus.Connecting(c.host)
            var session: MqttSession? = null
            try {
                session = MqttSession.open(options)
                backoffMs = MIN_BACKOFF_MS
                app.haStatus.value = BridgeStatus.Connected(c.host)
                app.hub.log(EventSource.SYSTEM, "mqtt: connected to ${c.host}")
                serve(session, topics, c)
            } catch (e: CancellationException) {
                session?.let { s ->
                    withContext(NonCancellable) {
                        runCatching {
                            s.publish(MqttMessage(topics.availability, PanelTopics.OFFLINE.toByteArray(), retain = true))
                            s.disconnect()
                        }
                    }
                }
                throw e
            } catch (e: Exception) {
                session?.close()
                val reason = e.message ?: e.javaClass.simpleName
                Log.w(TAG, "mqtt ${c.host}: $reason")
                app.haStatus.value = BridgeStatus.Failed(reason)
                app.hub.log(EventSource.SYSTEM, "mqtt: $reason")
            }
            delay(backoffMs)
            backoffMs = (backoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
        }
    }

    /** Runs until the connection fails (throws). */
    private suspend fun serve(session: MqttSession, topics: PanelTopics, c: Connection) = coroutineScope {
        session.publish(MqttMessage(topics.availability, PanelTopics.ONLINE.toByteArray(), retain = true))
        session.subscribe(listOf(topics.commands, PanelTopics.HA_STATUS))
        resendAll.set(true)
        val publisher = launch { publish(session, topics, c) }
        val pictures = if (c.snapshots) launch { pictures(session, topics) } else null
        try {
            session.run { message -> onMessage(message, topics) }
        } finally {
            publisher.cancel()
            pictures?.cancel()
        }
    }

    private suspend fun publish(session: MqttSession, topics: PanelTopics, c: Connection) {
        val last = HashMap<String, String>()
        var systemAt = 0L
        var batteryAt = 0L
        var system = emptyMap<String, String>()
        var battery = emptyMap<String, String>()
        val webView = WebViewCompat.getCurrentWebViewPackage(app)?.versionName ?: "?"
        while (true) {
            if (resendAll.getAndSet(false)) {
                session.publish(MqttMessage(topics.discovery, discovery(c).toByteArray(), retain = true))
                last.clear()
                // Home Assistant subscribes to the new entities' topics after reading the config.
                delay(DISCOVERY_SETTLE_MS)
            }
            val now = SystemClock.elapsedRealtime()
            if (systemAt == 0L || now - systemAt >= SYSTEM_EVERY_MS) {
                system = withContext(Dispatchers.IO) { stats.system() }
                systemAt = now
            }
            if (batteryAt == 0L || now - batteryAt >= BATTERY_EVERY_MS) {
                battery = stats.battery()
                batteryAt = now
            }
            val values = states(now) + battery + system + (Keys.WEBVIEW to webView)
            for ((key, value) in values) {
                if (last[key] == value) continue
                session.publish(MqttMessage(topics.state(key), value.toByteArray()))
                last[key] = value
            }
            while (true) {
                val type = roomLightEvents.tryReceive().getOrNull() ?: break
                session.publish(MqttMessage(topics.state(Keys.ROOM_LIGHT), Json.write(mapOf("event_type" to type)).toByteArray()))
            }
            withTimeoutOrNull(TICK_MS) { kick.receive() }
        }
    }

    /** A picture right away (so the entity has one), then on motion, at most every [PICTURE_EVERY_MS]. */
    private suspend fun pictures(session: MqttSession, topics: PanelTopics) {
        delay(DISCOVERY_SETTLE_MS * 2)
        var lastMs = 0L
        suspend fun send() {
            val jpeg = CameraTap.snapshot() ?: return
            session.publish(MqttMessage(topics.state(Keys.CAMERA), jpeg.bytes))
            lastMs = SystemClock.elapsedRealtime()
        }
        send()
        app.hub.events.collect { e ->
            if (e.detection == DetectionEvent.MOTION && SystemClock.elapsedRealtime() - lastMs >= PICTURE_EVERY_MS) send()
        }
    }

    private fun states(now: Long): Map<String, String> {
        val s = app.settingsRepository.current
        val d = app.hub.diagnostics.value
        return buildMap {
            put(Keys.OCCUPANCY, DeviceStats.onOff(presence.occupied(now)))
            if (hasLightSensor) d.lux?.let { put(Keys.ILLUMINANCE, HaValues.lux(it)) }
            put(Keys.DISPLAY, DeviceStats.onOff(app.hub.displayState.value == DisplayState.AWAKE))
            put(Keys.SCREEN_OFF, if (d.effectiveScreenOff == ScreenOffMethod.DEVICE_ADMIN) "display_off" else "dimmed")
            (s.brightnessPercent.takeIf { it in 1..100 } ?: stats.systemBrightnessPercent())?.let { put(Keys.BRIGHTNESS, it.toString()) }
            put(Keys.URL, s.startUrl.take(255))
            put(Keys.IDLE_TIMEOUT, s.idleTimeoutSec.toString())
            put(Keys.CAMERA_WAKE, DeviceStats.onOff(s.cameraWake))
            put(Keys.VOLUME, stats.volumePercent().toString())
            put(Keys.POPUP, app.hub.popup.value?.entityId ?: Keys.POPUP_NONE)
            put(Keys.POPUP_DURATION, s.popupDurationSec.toString())
        }
    }

    /** Runs on the session's reading thread. */
    private suspend fun onMessage(message: MqttMessage, topics: PanelTopics) {
        if (message.topic == PanelTopics.HA_STATUS) {
            // Home Assistant (re)started: it needs the config and every state again.
            if (message.text == PanelTopics.ONLINE) {
                resendAll.set(true)
                kick.trySend(Unit)
            }
            return
        }
        val key = topics.commandKey(message.topic) ?: return
        val action = Commands.parse(key, message.text)
        if (action == null) {
            Log.w(TAG, "ignored command $key")
            return
        }
        app.hub.log(EventSource.COMMAND, "ha: $action")
        perform(action)
        kick.trySend(Unit)
    }

    private suspend fun perform(action: PanelAction) {
        when (action) {
            is PanelAction.Display -> app.hub.command(if (action.on) DisplayState.AWAKE else DisplayState.ASLEEP)
            is PanelAction.Brightness -> {
                app.settingsRepository.update { it.copy(brightnessPercent = action.percent) }
                app.hub.command(DisplayState.AWAKE)
            }
            PanelAction.Reload -> app.hub.send(PanelCommand.RELOAD)
            is PanelAction.Url -> app.settingsRepository.update { it.copy(startUrl = action.url) }
            is PanelAction.IdleTimeout -> app.settingsRepository.update { it.copy(idleTimeoutSec = action.seconds) }
            is PanelAction.CameraWake -> app.settingsRepository.update { it.copy(cameraWake = action.on) }
            is PanelAction.Volume -> stats.setVolumePercent(action.percent)
            is PanelAction.Popup -> action.entityId?.let { app.hub.openPopup(it) } ?: app.hub.closePopup()
            is PanelAction.PopupDuration -> app.settingsRepository.update { it.copy(popupDurationSec = action.seconds) }
        }
    }

    private fun discovery(c: Connection): String = Discovery.payload(
        DeviceInfo(
            id = c.deviceId,
            name = c.deviceName,
            manufacturer = Build.MANUFACTURER.replaceFirstChar { it.uppercase() },
            model = Build.MODEL,
            swVersion = BuildConfig.VERSION_NAME,
            hasLightSensor = hasLightSensor,
            hasCamera = c.snapshots,
        ),
    ) { key -> NAMES[key]?.let(app::getString) ?: key }

    companion object {
        private const val TAG = "WakePanel/HA"
        private const val MIN_BACKOFF_MS = 2_000L
        private const val MAX_BACKOFF_MS = 60_000L
        private const val TICK_MS = 1_000L
        private const val BATTERY_EVERY_MS = 10_000L
        private const val SYSTEM_EVERY_MS = 60_000L
        private const val DISCOVERY_SETTLE_MS = 500L
        private const val PICTURE_EVERY_MS = 10_000L

        private val NAMES = mapOf(
            Keys.OCCUPANCY to R.string.ha_occupancy,
            Keys.ROOM_LIGHT to R.string.ha_room_light,
            Keys.ILLUMINANCE to R.string.ha_illuminance,
            Keys.DISPLAY to R.string.ha_display,
            Keys.BATTERY to R.string.ha_battery,
            Keys.CHARGING to R.string.ha_charging,
            Keys.POWER_SOURCE to R.string.ha_power_source,
            Keys.BATTERY_HEALTH to R.string.ha_battery_health,
            Keys.BATTERY_VOLTAGE to R.string.ha_battery_voltage,
            Keys.POWER_SAVE to R.string.ha_power_save,
            Keys.STORAGE_FREE to R.string.ha_storage_free,
            Keys.MEMORY_FREE to R.string.ha_memory_free,
            Keys.WIFI_SIGNAL to R.string.ha_wifi_signal,
            Keys.IP_ADDRESS to R.string.ha_ip_address,
            Keys.BOOT_TIME to R.string.ha_boot_time,
            Keys.WEBVIEW to R.string.ha_webview,
            Keys.RELOAD to R.string.ha_reload,
            Keys.URL to R.string.ha_url,
            Keys.IDLE_TIMEOUT to R.string.ha_idle_timeout,
            Keys.CAMERA_WAKE to R.string.ha_camera_wake,
            Keys.VOLUME to R.string.ha_volume,
            Keys.CAMERA to R.string.ha_camera,
            Keys.SCREEN_OFF to R.string.ha_screen_off,
            Keys.POPUP to R.string.ha_popup,
            Keys.POPUP_DURATION to R.string.ha_popup_duration,
        )

        /** Letters and digits only: it is a topic level and part of entity ids. */
        fun newDeviceId(): String {
            val bytes = ByteArray(4).also { SecureRandom().nextBytes(it) }
            return "wp_" + bytes.joinToString("") { "%02x".format(it) }
        }
    }
}
