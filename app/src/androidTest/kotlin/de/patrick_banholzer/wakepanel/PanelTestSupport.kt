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
        failWithCapture("timed out after $timeoutMs ms waiting for: $what\n${app.hub.dump()}")
    }

    /** Asserts [condition] stays true for [durationMs]. */
    fun holds(what: String, durationMs: Long, condition: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + durationMs
        while (SystemClock.elapsedRealtime() < end) {
            if (!condition()) failWithCapture("no longer true: $what\n${app.hub.dump()}")
            SystemClock.sleep(100)
        }
    }

    /** Asserts [value] is not null; on failure captures the screen first. */
    fun <T> found(what: String, value: T?): T = value ?: failWithCapture("not found: $what")

    /**
     * Saves a screenshot and the log to [CAPTURE_DIR] before failing, while the
     * screen still shows the failure (CI uploads them as an artifact).
     */
    fun failWithCapture(message: String): Nothing {
        val name = Throwable().stackTrace
            .firstOrNull { !it.className.startsWith(PanelTestSupport::class.java.name) }
            ?.let { "${it.className.substringAfterLast('.')}.${it.methodName}" } ?: "unknown"
        shell("mkdir -p $CAPTURE_DIR")
        shell("screencap -p $CAPTURE_DIR/$name.png")
        shell("logcat -d -f $CAPTURE_DIR/$name.logcat.txt")
        fail(message)
        error("unreachable")
    }

    const val CAPTURE_DIR = "/data/local/tmp/wakepanel-test"
}
