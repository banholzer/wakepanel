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
        assertTrue(UpdatePolicy.automaticCheckDue(nowMs = 0, lastCheckMs = null, displayAsleep = true, enabled = true))
        assertFalse(UpdatePolicy.automaticCheckDue(nowMs = 0, lastCheckMs = null, displayAsleep = false, enabled = true))
        assertFalse(UpdatePolicy.automaticCheckDue(nowMs = 0, lastCheckMs = null, displayAsleep = true, enabled = false))
        assertFalse(UpdatePolicy.automaticCheckDue(nowMs = 5 * h, lastCheckMs = 0, displayAsleep = true, enabled = true))
        assertTrue(UpdatePolicy.automaticCheckDue(nowMs = 6 * h, lastCheckMs = 0, displayAsleep = true, enabled = true))
    }
}
