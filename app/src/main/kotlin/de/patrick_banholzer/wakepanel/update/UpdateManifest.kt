// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.update

import java.io.StringReader
import java.net.URI
import java.util.Properties

/**
 * What an update source offers: a `version.properties` file next to the APK.
 *
 * ```
 * packageName=de.patrick_banholzer.wakepanel
 * versionCode=480123
 * versionName=0.1.0
 * apk=wakepanel-480123.apk
 * sha256=<hex>
 * updateUrl=https://example.org/wakepanel/debug/   (optional)
 * ```
 *
 * `updateUrl` is where the source lives from now on: a panel that finds a
 * different URL there switches its update source to it, so a source can move
 * (for example from a LAN machine to GitHub Pages) without touching the panels.
 *
 * The SHA-256 only guards against truncated or mixed-up downloads. What protects
 * the panel from a foreign APK is Android itself: an update installs only when it
 * is signed with the same key as the installed app.
 */
data class UpdateManifest(
    val packageName: String,
    val versionCode: Long,
    val versionName: String,
    val apk: String,
    val sha256: String,
    val updateUrl: String? = null,
) {
    /** The APK's URL, relative to the manifest's [manifestUrl]. */
    fun apkUrl(manifestUrl: String): String = URI(manifestUrl).resolve(apk).toString()

    /** True when this is an update for the installed app. */
    fun isUpdateFor(installedPackage: String, installedVersionCode: Long): Boolean =
        packageName == installedPackage && versionCode > installedVersionCode

    /** The source to switch to, or null when the panel already uses it (or none is named). */
    fun movedFrom(currentSource: String): String? =
        updateUrl?.takeIf { normalize(it) != normalize(currentSource) }

    companion object {
        const val FILE_NAME = "version.properties"

        /** The manifest URL for an update source: the base URL plus [FILE_NAME]. */
        fun manifestUrl(sourceUrl: String): String = normalize(sourceUrl) + FILE_NAME

        private fun normalize(sourceUrl: String): String =
            sourceUrl.trim().let { if (it.endsWith("/")) it else "$it/" }

        /** Parses a manifest; throws [IllegalArgumentException] when a field is missing or invalid. */
        fun parse(text: String): UpdateManifest {
            val p = Properties().apply { load(StringReader(text)) }
            fun field(name: String): String =
                p.getProperty(name)?.trim()?.takeIf { it.isNotEmpty() }
                    ?: throw IllegalArgumentException("$FILE_NAME: missing $name")
            val code = field("versionCode").toLongOrNull()?.takeIf { it > 0 }
                ?: throw IllegalArgumentException("$FILE_NAME: invalid versionCode")
            val apk = field("apk")
            require(!apk.contains('/') && !apk.contains('\\') && apk != "." && apk != "..") { "$FILE_NAME: apk must be a file next to it" }
            val sha = field("sha256").lowercase()
            require(sha.length == 64 && sha.all { it in '0'..'9' || it in 'a'..'f' }) { "$FILE_NAME: invalid sha256" }
            val moved = p.getProperty("updateUrl")?.trim()?.takeIf { it.isNotEmpty() }
            require(moved == null || moved.startsWith("https://") || moved.startsWith("http://")) { "$FILE_NAME: invalid updateUrl" }
            return UpdateManifest(field("packageName"), code, field("versionName"), apk, sha, moved)
        }
    }
}

/** When the panel looks for updates on its own. */
object UpdatePolicy {
    /** Choices for the check interval, in minutes. */
    val INTERVALS_MIN = listOf(5, 15, 60, 360)

    /**
     * Automatic checks happen while the display is off, so the restart after an
     * update does not interrupt anyone ([whileAwake] lifts that, for development);
     * at most every [intervalMs], and right away after the app starts
     * ([lastCheckMs] null).
     */
    fun automaticCheckDue(
        nowMs: Long,
        lastCheckMs: Long?,
        intervalMs: Long,
        displayAsleep: Boolean,
        whileAwake: Boolean,
        enabled: Boolean,
    ): Boolean =
        enabled && (displayAsleep || whileAwake) && (lastCheckMs == null || nowMs - lastCheckMs >= intervalMs)

    enum class FoundAction { INSTALL, ASK }

    /**
     * What to do with an update a check found: "Check and install now" installs
     * (with Android's dialog if it wants one); an automatic check installs only when
     * automatic installs are on and Android lets it install silently. Otherwise the
     * panel asks.
     */
    fun actionWhenFound(manual: Boolean, autoInstall: Boolean, silentPossible: Boolean): FoundAction =
        if (manual || (autoInstall && silentPossible)) FoundAction.INSTALL else FoundAction.ASK
}
