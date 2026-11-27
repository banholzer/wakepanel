// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.settings

import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Settings PIN, stored as salted, iterated SHA-256. It keeps passers-by out of the
 * settings of a wall panel; it is not meant to resist someone with the device in hand.
 */
object Pin {
    private const val ITERATIONS = 20_000

    fun hash(pin: String, salt: String = newSalt()): String = "$salt:${digest(pin, salt)}"

    fun verify(pin: String, stored: String): Boolean {
        if (stored.isEmpty()) return true
        val salt = stored.substringBefore(':', missingDelimiterValue = "")
        val expected = stored.substringAfter(':', missingDelimiterValue = "")
        if (salt.isEmpty() || expected.isEmpty()) return false
        return MessageDigest.isEqual(digest(pin, salt).toByteArray(), expected.toByteArray())
    }

    fun isValid(pin: String) = pin.length in 4..12 && pin.all { it.isDigit() }

    private fun newSalt(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        return bytes.toHex()
    }

    private fun digest(pin: String, salt: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        var data = (salt + pin).toByteArray()
        repeat(ITERATIONS) { data = md.digest(data) }
        return data.toHex()
    }

    private fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }
}
