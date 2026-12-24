// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel

import de.patrick_banholzer.wakepanel.integration.Commands
import de.patrick_banholzer.wakepanel.integration.DeviceInfo
import de.patrick_banholzer.wakepanel.integration.Discovery
import de.patrick_banholzer.wakepanel.integration.HaValues
import de.patrick_banholzer.wakepanel.integration.Json
import de.patrick_banholzer.wakepanel.integration.Keys
import de.patrick_banholzer.wakepanel.integration.PanelAction
import de.patrick_banholzer.wakepanel.integration.PanelTopics
import de.patrick_banholzer.wakepanel.integration.Presence
import de.patrick_banholzer.wakepanel.integration.mqtt.MqttCodec
import de.patrick_banholzer.wakepanel.integration.mqtt.MqttMessage
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class HomeAssistantTest {
    private val device = DeviceInfo("wp_0a1b2c3d", "WakePanel Flur", "Samsung", "SM-P610", "0.1.0", hasLightSensor = true)

    @Test
    fun discoveryDescribesEveryEntityOnce() {
        val json = JSONObject(Discovery.payload(device) { "name of $it" })
        assertEquals(listOf("wp_0a1b2c3d"), json.getJSONObject("device").getJSONArray("identifiers").toList())
        assertEquals("wakepanel/wp_0a1b2c3d/availability", json.getString("availability_topic"))
        val components = json.getJSONObject("components")
        val uniqueIds = components.keys().asSequence().toList().map { components.getJSONObject(it).getString("unique_id") }
        assertEquals(uniqueIds.size, uniqueIds.toSet().size)
        uniqueIds.forEach { assertTrue(it, it.startsWith("wp_0a1b2c3d_")) }

        val display = components.getJSONObject(Keys.DISPLAY)
        assertEquals("light", display.getString("platform"))
        assertEquals("wakepanel/wp_0a1b2c3d/display/set", display.getString("command_topic"))
        assertEquals("name of display", display.getString("name"))
        assertEquals("occupancy", components.getJSONObject(Keys.OCCUPANCY).getString("device_class"))
        // Every command topic is one the bridge understands.
        for (key in components.keys().asSequence().toList()) {
            val c = components.getJSONObject(key)
            for (field in listOf("command_topic", "brightness_command_topic")) {
                if (!c.has(field)) continue
                val commandKey = PanelTopics(device.id).commandKey(c.getString(field))
                assertTrue("$key $field", commandKey != null)
            }
        }
    }

    @Test
    fun noIlluminanceWithoutALightSensor() {
        val json = JSONObject(Discovery.payload(device.copy(hasLightSensor = false)) { it })
        assertFalse(json.getJSONObject("components").has(Keys.ILLUMINANCE))
    }

    @Test
    fun commandTopicsMapToKeys() {
        val t = PanelTopics("wp_1")
        assertEquals("display", t.commandKey("wakepanel/wp_1/display/set"))
        assertNull(t.commandKey("wakepanel/wp_1/display"))
        assertNull(t.commandKey("wakepanel/wp_2/display/set"))
        assertNull(t.commandKey("wakepanel/wp_1/a/b/set"))
    }

    @Test
    fun commandsAreParsedStrictly() {
        assertEquals(PanelAction.Display(true), Commands.parse(Keys.DISPLAY, "ON"))
        assertEquals(PanelAction.Display(false), Commands.parse(Keys.DISPLAY, "OFF"))
        assertNull(Commands.parse(Keys.DISPLAY, "maybe"))
        assertEquals(PanelAction.Brightness(55), Commands.parse(Keys.BRIGHTNESS, "55.0"))
        assertEquals(PanelAction.Brightness(1), Commands.parse(Keys.BRIGHTNESS, "0"))
        assertEquals(PanelAction.Reload, Commands.parse(Keys.RELOAD, "PRESS"))
        assertEquals(PanelAction.Url("https://ha.example/lovelace/1"), Commands.parse(Keys.URL, "https://ha.example/lovelace/1"))
        assertNull(Commands.parse(Keys.URL, "javascript:alert(1)"))
        assertEquals(PanelAction.IdleTimeout(300), Commands.parse(Keys.IDLE_TIMEOUT, "300"))
        assertNull(Commands.parse(Keys.IDLE_TIMEOUT, "-5"))
        assertEquals(PanelAction.Volume(100), Commands.parse(Keys.VOLUME, "250"))
        assertNull(Commands.parse("unknown", "ON"))
    }

    @Test
    fun popupTakesOnlyCameraEntities() {
        assertEquals(PanelAction.Popup("camera.haustuer_2"), Commands.parse(Keys.POPUP, "camera.haustuer_2"))
        assertEquals(PanelAction.Popup(null), Commands.parse(Keys.POPUP, "none"))
        assertEquals(PanelAction.Popup(null), Commands.parse(Keys.POPUP, ""))
        for (bad in listOf("light.kitchen", "camera.", "camera.a\");alert(1);(\"", "camera.a camera.b", "Camera.Door", "https://ha.example/")) {
            assertNull(bad, Commands.parse(Keys.POPUP, bad))
        }
        assertEquals(PanelAction.PopupDuration(90), Commands.parse(Keys.POPUP_DURATION, "90.0"))
        assertNull(Commands.parse(Keys.POPUP_DURATION, "5"))
        assertNull(Commands.parse(Keys.POPUP_DURATION, "601"))
    }

    @Test
    fun popupPatternMatchesWhatThePanelAccepts() {
        val popup = JSONObject(Discovery.payload(device) { it }).getJSONObject("components").getJSONObject(Keys.POPUP)
        assertEquals("text", popup.getString("platform"))
        val pattern = Regex(popup.getString("pattern"))
        for (value in listOf("camera.door", "none", "", "light.kitchen", "camera.", "Camera.Door")) {
            assertEquals(value, Commands.parse(Keys.POPUP, value) != null, pattern.matches(value))
        }
    }

    @Test
    fun presenceEndsAfterTheClearTime() {
        val p = Presence(60_000)
        assertFalse(p.occupied(0))
        p.seen(1_000)
        assertTrue(p.occupied(60_999))
        assertFalse(p.occupied(61_000))
        p.clearAfterMs = 120_000
        assertTrue(p.occupied(61_000))
    }

    @Test
    fun luxHasTwoSignificantDigits() {
        assertEquals("0", HaValues.lux(0f))
        assertEquals("0.34", HaValues.lux(0.342f))
        assertEquals("3.5", HaValues.lux(3.46f))
        assertEquals("47", HaValues.lux(47.4f))
        assertEquals("350", HaValues.lux(347f))
        assertEquals("12000", HaValues.lux(12345f))
    }

    @Test
    fun jsonEscapesStrings() {
        assertEquals("""{"a":"x\"y\\z\n","n":3,"f":0.5,"l":[true,null]}""", Json.write(linkedMapOf("a" to "x\"y\\z\n", "n" to 3.0, "f" to 0.5, "l" to listOf(true, null), "skip" to null)))
    }

    @Test
    fun publishRoundTrips() {
        val big = ByteArray(300) { it.toByte() } // remaining length needs two bytes
        val bytes = MqttCodec.publish(MqttMessage("wakepanel/wp_1/battery", big, retain = true))
        val packet = MqttCodec.read(ByteArrayInputStream(bytes))
        assertEquals(MqttCodec.PUBLISH, packet.type)
        val (message, ackId) = MqttCodec.parsePublish(packet)
        assertEquals("wakepanel/wp_1/battery", message.topic)
        assertArrayEquals(big, message.payload)
        assertTrue(message.retain)
        assertNull(ackId)
    }

    @Test
    fun connectCarriesWillAndCredentials() {
        val will = MqttMessage("t/availability", "offline".toByteArray(), retain = true)
        val bytes = MqttCodec.connect("wakepanel-wp_1", 30, "panel", "secret", will)
        assertEquals(0x10, bytes[0].toInt())
        val body = MqttCodec.read(ByteArrayInputStream(bytes)).body
        // "MQTT", level 4, flags: user, password, will retain, will, clean session.
        assertArrayEquals(byteArrayOf(0, 4, 'M'.code.toByte(), 'Q'.code.toByte(), 'T'.code.toByte(), 'T'.code.toByte(), 4), body.copyOfRange(0, 7))
        assertEquals(0x80 or 0x40 or 0x20 or 0x04 or 0x02, body[7].toInt() and 0xFF)
        assertEquals(30, body[9].toInt())
    }

    @Test
    fun incomingQos1IsAcknowledged() {
        // PUBLISH, QoS 1, topic "a/set", packet id 7, payload "ON".
        val body = byteArrayOf(0, 5) + "a/set".toByteArray() + byteArrayOf(0, 7) + "ON".toByteArray()
        val packet = MqttCodec.read(ByteArrayInputStream(byteArrayOf(0x32, body.size.toByte()) + body))
        val (message, ackId) = MqttCodec.parsePublish(packet)
        assertEquals("ON", message.text)
        assertEquals(7, ackId)
        assertArrayEquals(byteArrayOf(0x40, 2, 0, 7), MqttCodec.puback(7))
    }

    private fun org.json.JSONArray.toList(): List<Any> = (0 until length()).map { get(it) }
}
