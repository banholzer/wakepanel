// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.voice

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

/**
 * Who may use the satellite. Wyoming has no authentication, and the newest
 * `run-satellite` takes the satellite over: without a check, any machine on the
 * network could receive what the microphone hears after the wake word and play
 * sound on the panel. So only one Home Assistant host may connect: the one in the
 * settings, or, while that is empty, the first that runs the satellite (it is then
 * written to the settings).
 */
object VoicePeers {
    /** IPv4 clients on a dual-stack socket can show up as `::ffff:a.b.c.d`. */
    fun normalize(address: InetAddress): InetAddress {
        if (address !is Inet6Address) return address
        val b = address.address
        val mapped = (0 until 10).all { b[it] == 0.toByte() } && b[10] == 0xFF.toByte() && b[11] == 0xFF.toByte()
        return if (mapped) Inet4Address.getByAddress(b.copyOfRange(12, 16)) else address
    }

    /**
     * Whether [peer] is [allowedHost], an IP address or a host name looked up with
     * [resolve] (blocking). An empty [allowedHost] allows everyone: not paired yet.
     * A name that cannot be looked up allows no one.
     */
    fun allowed(
        peer: InetAddress,
        allowedHost: String,
        resolve: (String) -> Array<InetAddress> = InetAddress::getAllByName,
    ): Boolean {
        val host = allowedHost.trim()
        if (host.isEmpty()) return true
        val addresses = runCatching { resolve(host) }.getOrNull() ?: return false
        val p = normalize(peer)
        return addresses.any { normalize(it) == p }
    }
}
