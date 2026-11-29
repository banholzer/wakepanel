// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel

import android.app.ActivityManager
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import de.patrick_banholzer.wakepanel.PanelTestSupport.app
import de.patrick_banholzer.wakepanel.PanelTestSupport.applySettings
import de.patrick_banholzer.wakepanel.PanelTestSupport.baseSettings
import de.patrick_banholzer.wakepanel.PanelTestSupport.found
import de.patrick_banholzer.wakepanel.PanelTestSupport.shell
import de.patrick_banholzer.wakepanel.PanelTestSupport.waitUntil
import de.patrick_banholzer.wakepanel.settings.Pin
import de.patrick_banholzer.wakepanel.ui.KioskActivity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Kiosk lock with device owner rights: the panel cannot be left with home or
 * recents, and the only way out is the hidden corner gesture plus PIN.
 * Needs a device provisioned with `adb shell dpm set-device-owner` (see README);
 * skipped otherwise.
 */
@RunWith(AndroidJUnit4::class)
class KioskTest {
    private val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
    private val am = app.getSystemService(ActivityManager::class.java)
    private val pkg = app.packageName
    private lateinit var scenario: ActivityScenario<KioskActivity>
    private var activityLeftByTest = false

    @Before
    fun setUp() {
        assumeTrue("device owner required", app.kiosk.isDeviceOwner)
        shell("input keyevent KEYCODE_WAKEUP")
        app.kiosk.resume()
        applySettings(baseSettings().copy(idleTimeoutSec = 0, kioskLock = true, pin = Pin.hash("2468")))
        scenario = ActivityScenario.launch(KioskActivity::class.java)
        waitUntil("lock task active") { am.lockTaskModeState == ActivityManager.LOCK_TASK_MODE_LOCKED }
    }

    @After
    fun tearDown() {
        if (!::scenario.isInitialized) return
        applySettings(baseSettings())
        if (activityLeftByTest) {
            // The exit test finished the activity itself. ActivityScenario may have lost
            // track of it then ("Current state was null unexpectedly"), so close() can throw.
            runCatching { scenario.close() }
            return
        }
        runCatching { scenario.onActivity { app.kiosk.leave(it) } }
        scenario.close()
    }

    @Test
    fun homeAndRecentsDoNotLeaveThePanel() {
        device.pressHome()
        device.waitForIdle()
        assertEquals(pkg, device.currentPackageName)
        device.pressRecentApps()
        device.waitForIdle()
        assertEquals(pkg, device.currentPackageName)
        assertEquals(ActivityManager.LOCK_TASK_MODE_LOCKED, am.lockTaskModeState)
    }

    @Test
    fun cornerGestureWithPinLeavesKiosk() {
        val w = device.displayWidth
        val h = device.displayHeight
        repeat(5) { device.click(w - 20, h - 20) }
        val pinField = device.wait(Until.findObject(By.clazz("android.widget.EditText")), 5_000)
        found("PIN screen shown", pinField)
        // A wrong PIN keeps the settings closed.
        pinField.text = "1111"
        device.waitForIdle()
        device.findObject(By.text("Unlock")).click()
        found("wrong PIN rejected", device.wait(Until.findObject(By.text("Wrong PIN")), 3_000))
        device.findObject(By.clazz("android.widget.EditText")).text = "2468"
        device.waitForIdle()
        device.findObject(By.text("Unlock")).click()
        found("settings open", device.wait(Until.findObject(By.text("WakePanel settings")), 15_000))

        // Scroll step by step: scrollUntil gives up early on long Compose pages.
        var exit = device.findObject(By.text("Exit WakePanel"))
        var attempts = 0
        while (exit == null && attempts++ < 20) {
            device.findObject(By.scrollable(true)).scroll(Direction.DOWN, 0.8f)
            exit = device.findObject(By.text("Exit WakePanel"))
        }
        found("exit button", exit)
        // A tap during the scroll fling only stops the fling: let the list settle first.
        Thread.sleep(1_000)
        device.waitForIdle()
        val exitButton = By.clickable(true).hasDescendant(By.text("Exit WakePanel"))
        device.findObject(exitButton).click()
        // The confirmation dialog is its own window; its confirm button repeats the label.
        found("confirmation dialog", device.wait(Until.findObject(By.textStartsWith("Exit the panel")), 5_000))
        activityLeftByTest = true
        device.findObject(By.clickable(true).hasDescendant(By.text("Exit WakePanel"))).click()
        waitUntil("lock task ended") { am.lockTaskModeState == ActivityManager.LOCK_TASK_MODE_NONE }
    }
}
