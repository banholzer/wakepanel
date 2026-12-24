// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.integration

/** Who the panel is, for Home Assistant's device registry. */
data class DeviceInfo(
    /** Stable id, also the topic level: letters, digits, underscore. */
    val id: String,
    val name: String,
    val manufacturer: String,
    val model: String,
    val swVersion: String,
    val hasLightSensor: Boolean,
    /** Pictures on motion are switched on (the camera entity). */
    val hasCamera: Boolean = false,
)

/** Topics of one panel below `wakepanel/<id>`. */
class PanelTopics(val deviceId: String) {
    val base = "$ROOT/$deviceId"
    val availability = "$base/availability"
    fun state(key: String) = "$base/$key"
    fun command(key: String) = "$base/$key/set"
    val discovery = "$DISCOVERY_PREFIX/device/$deviceId/config"

    /** All command topics, for one subscription. */
    val commands = "$base/+/set"

    /** The entity key of a command topic, or null. */
    fun commandKey(topic: String): String? =
        topic.removePrefix("$base/").takeIf { it != topic && it.endsWith("/set") }?.removeSuffix("/set")?.takeIf { '/' !in it }

    companion object {
        const val ROOT = "wakepanel"
        const val DISCOVERY_PREFIX = "homeassistant"
        const val HA_STATUS = "$DISCOVERY_PREFIX/status"
        const val ONLINE = "online"
        const val OFFLINE = "offline"
    }
}

/** Entity keys: state topics, command topics and unique ids derive from them. */
object Keys {
    const val OCCUPANCY = "occupancy"
    const val ROOM_LIGHT = "room_light"
    const val ILLUMINANCE = "illuminance"
    const val DISPLAY = "display"
    const val BRIGHTNESS = "brightness"
    const val BATTERY = "battery"
    const val CHARGING = "charging"
    const val POWER_SOURCE = "power_source"
    const val BATTERY_HEALTH = "battery_health"
    const val BATTERY_VOLTAGE = "battery_voltage"
    const val POWER_SAVE = "power_save"
    const val STORAGE_FREE = "storage_free"
    const val MEMORY_FREE = "memory_free"
    const val WIFI_SIGNAL = "wifi_signal"
    const val IP_ADDRESS = "ip_address"
    const val BOOT_TIME = "boot_time"
    const val WEBVIEW = "webview_version"
    const val RELOAD = "reload"
    const val URL = "url"
    const val IDLE_TIMEOUT = "idle_timeout"
    const val CAMERA_WAKE = "camera_wake"
    const val VOLUME = "volume"
    const val CAMERA = "camera"
    const val SCREEN_OFF = "screen_off"
    const val POPUP = "popup"
    const val POPUP_DURATION = "popup_duration"

    /** State of [POPUP] while no camera is shown; as a command it closes the popup. */
    const val POPUP_NONE = "none"
    val POPUP_SECONDS = 10..600

    /** States of [SCREEN_OFF]: really off (device admin), or only dark (overlay). */
    val SCREEN_OFF_STATES = listOf("display_off", "dimmed")

    /** Event types of [ROOM_LIGHT]. */
    const val EVENT_LIGHT_ON = "light_on"
    const val EVENT_LIGHT_OFF = "light_off"

    val POWER_SOURCES = listOf("ac", "usb", "wireless", "dock", "none")
    val HEALTH = listOf("good", "overheat", "dead", "over_voltage", "cold", "failure", "unknown")
}

/**
 * The device discovery message (one config topic for all entities, Home
 * Assistant 2024.12 and later). Names come from the app's translations.
 */
object Discovery {
    fun payload(device: DeviceInfo, names: (String) -> String): String {
        val t = PanelTopics(device.id)
        fun entity(key: String, platform: String, vararg options: Pair<String, Any?>): Pair<String, Map<String, Any?>> =
            key to linkedMapOf<String, Any?>(
                "platform" to platform,
                "unique_id" to "${device.id}_$key",
                "name" to names(key),
            ).apply { putAll(options) }

        val diagnostic = "entity_category" to "diagnostic"
        val config = "entity_category" to "config"
        val components = listOfNotNull(
            if (device.hasCamera) entity(Keys.CAMERA, "camera", "topic" to t.state(Keys.CAMERA)) else null,
            entity(Keys.OCCUPANCY, "binary_sensor", "device_class" to "occupancy", "state_topic" to t.state(Keys.OCCUPANCY)),
            entity(
                Keys.ROOM_LIGHT, "event",
                "event_types" to listOf(Keys.EVENT_LIGHT_ON, Keys.EVENT_LIGHT_OFF),
                "state_topic" to t.state(Keys.ROOM_LIGHT),
            ),
            if (device.hasLightSensor) {
                entity(
                    Keys.ILLUMINANCE, "sensor", "device_class" to "illuminance", "unit_of_measurement" to "lx",
                    "state_class" to "measurement", "state_topic" to t.state(Keys.ILLUMINANCE),
                )
            } else {
                null
            },
            entity(
                Keys.DISPLAY, "light",
                "command_topic" to t.command(Keys.DISPLAY), "state_topic" to t.state(Keys.DISPLAY),
                "brightness_command_topic" to t.command(Keys.BRIGHTNESS), "brightness_state_topic" to t.state(Keys.BRIGHTNESS),
                "brightness_scale" to 100, "icon" to "mdi:tablet",
            ),
            entity(
                Keys.BATTERY, "sensor", "device_class" to "battery", "unit_of_measurement" to "%",
                "state_class" to "measurement", "state_topic" to t.state(Keys.BATTERY),
            ),
            entity(Keys.CHARGING, "binary_sensor", "device_class" to "battery_charging", "state_topic" to t.state(Keys.CHARGING)),
            entity(Keys.POWER_SOURCE, "sensor", "device_class" to "enum", "options" to Keys.POWER_SOURCES, "state_topic" to t.state(Keys.POWER_SOURCE), diagnostic),
            entity(Keys.BATTERY_HEALTH, "sensor", "device_class" to "enum", "options" to Keys.HEALTH, "state_topic" to t.state(Keys.BATTERY_HEALTH), diagnostic),
            entity(
                Keys.BATTERY_VOLTAGE, "sensor", "device_class" to "voltage", "unit_of_measurement" to "V",
                "state_class" to "measurement", "suggested_display_precision" to 2, "state_topic" to t.state(Keys.BATTERY_VOLTAGE), diagnostic,
            ),
            entity(
                Keys.SCREEN_OFF, "sensor", "device_class" to "enum", "options" to Keys.SCREEN_OFF_STATES,
                "state_topic" to t.state(Keys.SCREEN_OFF), "icon" to "mdi:monitor-off", diagnostic,
            ),
            entity(Keys.POWER_SAVE, "binary_sensor", "state_topic" to t.state(Keys.POWER_SAVE), "icon" to "mdi:battery-heart-variant", diagnostic),
            entity(
                Keys.STORAGE_FREE, "sensor", "device_class" to "data_size", "unit_of_measurement" to "GB",
                "suggested_display_precision" to 1, "state_topic" to t.state(Keys.STORAGE_FREE), diagnostic,
            ),
            entity(
                Keys.MEMORY_FREE, "sensor", "device_class" to "data_size", "unit_of_measurement" to "MB",
                "state_class" to "measurement", "state_topic" to t.state(Keys.MEMORY_FREE), diagnostic,
            ),
            entity(
                Keys.WIFI_SIGNAL, "sensor", "device_class" to "signal_strength", "unit_of_measurement" to "dBm",
                "state_class" to "measurement", "state_topic" to t.state(Keys.WIFI_SIGNAL), diagnostic,
            ),
            entity(Keys.IP_ADDRESS, "sensor", "state_topic" to t.state(Keys.IP_ADDRESS), "icon" to "mdi:ip-network", diagnostic),
            entity(Keys.BOOT_TIME, "sensor", "device_class" to "timestamp", "state_topic" to t.state(Keys.BOOT_TIME), diagnostic),
            entity(Keys.WEBVIEW, "sensor", "state_topic" to t.state(Keys.WEBVIEW), "icon" to "mdi:web", diagnostic),
            entity(Keys.RELOAD, "button", "command_topic" to t.command(Keys.RELOAD), "icon" to "mdi:reload"),
            entity(
                Keys.URL, "text", "command_topic" to t.command(Keys.URL), "state_topic" to t.state(Keys.URL),
                "max" to 255, "icon" to "mdi:link", config,
            ),
            entity(
                Keys.IDLE_TIMEOUT, "number", "command_topic" to t.command(Keys.IDLE_TIMEOUT), "state_topic" to t.state(Keys.IDLE_TIMEOUT),
                "min" to 0, "max" to 3600, "step" to 15, "mode" to "box", "unit_of_measurement" to "s",
                "device_class" to "duration", "icon" to "mdi:timer-outline", config,
            ),
            entity(
                Keys.CAMERA_WAKE, "switch", "command_topic" to t.command(Keys.CAMERA_WAKE), "state_topic" to t.state(Keys.CAMERA_WAKE),
                "icon" to "mdi:motion-sensor", config,
            ),
            entity(
                Keys.VOLUME, "number", "command_topic" to t.command(Keys.VOLUME), "state_topic" to t.state(Keys.VOLUME),
                "min" to 0, "max" to 100, "step" to 1, "mode" to "slider", "unit_of_measurement" to "%", "icon" to "mdi:volume-high",
            ),
            entity(
                Keys.POPUP, "text", "command_topic" to t.command(Keys.POPUP), "state_topic" to t.state(Keys.POPUP),
                "max" to 255, "pattern" to "^(${Keys.POPUP_NONE}|camera\\.[a-z0-9_]+)?$", "icon" to "mdi:cctv",
            ),
            entity(
                Keys.POPUP_DURATION, "number", "command_topic" to t.command(Keys.POPUP_DURATION), "state_topic" to t.state(Keys.POPUP_DURATION),
                "min" to Keys.POPUP_SECONDS.first, "max" to Keys.POPUP_SECONDS.last, "step" to 5, "mode" to "box", "unit_of_measurement" to "s",
                "device_class" to "duration", "icon" to "mdi:timer-outline", config,
            ),
        ).toMap(linkedMapOf())

        return Json.write(
            linkedMapOf(
                "device" to linkedMapOf(
                    "identifiers" to listOf(device.id),
                    "name" to device.name,
                    "manufacturer" to device.manufacturer,
                    "model" to device.model,
                    "sw_version" to device.swVersion,
                ),
                "origin" to linkedMapOf("name" to "WakePanel", "sw_version" to device.swVersion),
                "availability_topic" to t.availability,
                "components" to components,
            ),
        )
    }
}
