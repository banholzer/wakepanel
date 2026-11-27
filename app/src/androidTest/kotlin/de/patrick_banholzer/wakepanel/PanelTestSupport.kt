// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel

import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import de.patrick_banholzer.wakepanel.settings.FrameSourceKind
import de.patrick_banholzer.wakepanel.settings.LightOffAction
import de.patrick_banholzer.wakepanel.settings.PanelSettings
import de.patrick_banholzer.wakepanel.settings.ScreenOffMethod
import kotlinx.coroutines.runBlocking
import org.junit.Assert.fail

/** Shared helpers for instrumented tests. Tests drive the real app singletons. */
object PanelTestSupport {
    val app: WakePanelApp get() = ApplicationProvider.getApplicationContext()

    /** Settings every test starts from: simulated camera, short idle, no network needed. */
    fun baseSettings() = PanelSettings(
        startUrl = "about:blank",
        idleTimeoutSec = 3,
        screenOffMethod = ScreenOffMethod.DIM,
        cameraWake = true,
        useLightSensor = false,
        lightOffAction = LightOffAction.IGNORE,
        frameSource = FrameSourceKind.SYNTHETIC,
        startOnBoot = false,
    )

    fun applySettings(settings: PanelSettings) = runBlocking {
        app.settingsRepository.update { settings }
    }

    fun shell(command: String): String {
        val pfd = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(pfd).bufferedReader().readText()
    }

    fun waitUntil(what: String, timeoutMs: Long = 10_000, condition: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < end) {
            if (condition()) return
            SystemClock.sleep(100)
        }
        fail("timed out after $timeoutMs ms waiting for: $what\n${app.hub.dump()}")
    }

    /** Asserts [condition] stays true for [durationMs]. */
    fun holds(what: String, durationMs: Long, condition: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + durationMs
        while (SystemClock.elapsedRealtime() < end) {
            if (!condition()) fail("no longer true: $what\n${app.hub.dump()}")
            SystemClock.sleep(100)
        }
    }
}
