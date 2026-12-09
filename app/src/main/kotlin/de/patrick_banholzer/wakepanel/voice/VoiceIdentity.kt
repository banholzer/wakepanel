// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.voice

import android.os.Build
import de.patrick_banholzer.wakepanel.esphome.DeviceIdentity
import java.security.SecureRandom

/** How the panel appears as an ESPHome device in Home Assistant. */
object VoiceIdentity {
    /**
     * A made-up MAC address: apps cannot read the real one. Locally administered
     * and unicast (second-lowest bit of the first byte set, lowest clear), so it
     * cannot clash with a real network card.
     */
    fun newMac(random: SecureRandom = SecureRandom()): String {
        val b = ByteArray(6).also { random.nextBytes(it) }
        b[0] = ((b[0].toInt() and 0xFC) or 0x02).toByte()
        return b.joinToString("") { "%02x".format(it) }
    }

    /** [mac] as made by [newMac]; [friendlyName] is the panel's name in Home Assistant. */
    fun of(mac: String, friendlyName: String, version: String) = DeviceIdentity(
        // Host-name style and stable (Home Assistant checks it on every connection): "wakepanel-" and the MAC's end.
        name = "wakepanel-" + mac.takeLast(6).lowercase(),
        friendlyName = friendlyName,
        mac = mac,
        manufacturer = Build.MANUFACTURER.replaceFirstChar { it.uppercase() },
        model = Build.MODEL,
        projectVersion = version,
    )
}
