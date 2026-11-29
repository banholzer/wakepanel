// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel

import de.patrick_banholzer.wakepanel.update.UpdateManifest
import de.patrick_banholzer.wakepanel.update.UpdatePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateManifestTest {
    private val sha = "a".repeat(64)
    private fun text(apk: String = "wakepanel-480123.apk", code: String = "480123", hash: String = sha) = """
        # written by tools/updates.sh
        packageName=de.patrick_banholzer.wakepanel
        versionCode=$code
        versionName=0.1.0+202611281200
        apk=$apk
        sha256=$hash
    """.trimIndent()

    @Test
    fun parsesAManifest() {
        val m = UpdateManifest.parse(text())
        assertEquals("de.patrick_banholzer.wakepanel", m.packageName)
        assertEquals(480123L, m.versionCode)
        assertEquals("0.1.0+202611281200", m.versionName)
        assertEquals(sha, m.sha256)
    }

    @Test
    fun resolvesTheApkNextToTheManifest() {
        val url = UpdateManifest.manifestUrl("http://10.0.0.5:8765/release")
        assertEquals("http://10.0.0.5:8765/release/version.properties", url)
        assertEquals("http://10.0.0.5:8765/release/version.properties", UpdateManifest.manifestUrl("http://10.0.0.5:8765/release/"))
        assertEquals("http://10.0.0.5:8765/release/wakepanel-480123.apk", UpdateManifest.parse(text()).apkUrl(url))
    }

    @Test
    fun automaticChecksInstallOnlyWhenAllowedAndSilent() {
        fun act(manual: Boolean, auto: Boolean, silent: Boolean) = UpdatePolicy.actionWhenFound(manual, auto, silent)
        assertEquals(UpdatePolicy.FoundAction.INSTALL, act(manual = false, auto = true, silent = true))
        assertEquals(UpdatePolicy.FoundAction.ASK, act(manual = false, auto = true, silent = false))
        assertEquals(UpdatePolicy.FoundAction.ASK, act(manual = false, auto = false, silent = true))
        // "Check and install now" always installs, with Android's dialog if needed.
        assertEquals(UpdatePolicy.FoundAction.INSTALL, act(manual = true, auto = false, silent = false))
    }

    @Test
    fun aManifestCanMoveTheSource() {
        assertEquals(null, UpdateManifest.parse(text()).movedFrom("http://10.0.0.5:8765/debug/"))
        val moved = UpdateManifest.parse(text() + "\nupdateUrl=https://example.org/wp/debug/")
        assertEquals("https://example.org/wp/debug/", moved.movedFrom("http://10.0.0.5:8765/debug/"))
        // Already there, with or without the trailing slash: nothing to do.
        assertEquals(null, moved.movedFrom("https://example.org/wp/debug"))
        assertThrows(IllegalArgumentException::class.java) { UpdateManifest.parse(text() + "\nupdateUrl=file:///sdcard/") }
    }

    @Test
    fun rejectsBrokenManifests() {
        assertThrows(IllegalArgumentException::class.java) { UpdateManifest.parse("versionCode=3") }
        assertThrows(IllegalArgumentException::class.java) { UpdateManifest.parse(text(code = "abc")) }
        assertThrows(IllegalArgumentException::class.java) { UpdateManifest.parse(text(hash = "1234")) }
        assertThrows(IllegalArgumentException::class.java) { UpdateManifest.parse(text(apk = "../other.apk")) }
        assertThrows(IllegalArgumentException::class.java) { UpdateManifest.parse(text(apk = "http://evil/x.apk")) }
    }

    @Test
    fun onlyNewerVersionsOfTheSamePackageAreUpdates() {
        val m = UpdateManifest.parse(text())
        assertTrue(m.isUpdateFor("de.patrick_banholzer.wakepanel", 480122))
        assertFalse(m.isUpdateFor("de.patrick_banholzer.wakepanel", 480123))
        assertFalse(m.isUpdateFor("de.patrick_banholzer.wakepanel", 490000))
        assertFalse(m.isUpdateFor("de.patrick_banholzer.wakepanel.debug", 1))
    }

    @Test
    fun automaticChecksOnlyWhileDarkAndNotTooOften() {
        val h = 60 * 60 * 1000L
        fun due(now: Long, last: Long?, asleep: Boolean, awakeToo: Boolean = false, enabled: Boolean = true) =
            UpdatePolicy.automaticCheckDue(now, last, intervalMs = 6 * h, displayAsleep = asleep, whileAwake = awakeToo, enabled = enabled)
        assertTrue(due(0, null, asleep = true))
        assertFalse(due(0, null, asleep = false))
        assertTrue(due(0, null, asleep = false, awakeToo = true))
        assertFalse(due(0, null, asleep = true, enabled = false))
        assertFalse(due(5 * h, 0, asleep = true))
        assertTrue(due(6 * h, 0, asleep = true))
    }
}
