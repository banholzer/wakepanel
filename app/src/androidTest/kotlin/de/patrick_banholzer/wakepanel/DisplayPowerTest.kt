// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel

import android.os.PowerManager
import android.view.WindowManager
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.patrick_banholzer.wakepanel.PanelTestSupport.app
import de.patrick_banholzer.wakepanel.PanelTestSupport.applySettings
import de.patrick_banholzer.wakepanel.PanelTestSupport.baseSettings
import de.patrick_banholzer.wakepanel.PanelTestSupport.holds
import de.patrick_banholzer.wakepanel.PanelTestSupport.shell
import de.patrick_banholzer.wakepanel.PanelTestSupport.waitUntil
import de.patrick_banholzer.wakepanel.power.DisplayState
import de.patrick_banholzer.wakepanel.sensing.SimulationControl
import de.patrick_banholzer.wakepanel.settings.LightOffAction
import de.patrick_banholzer.wakepanel.settings.ScreenOffMethod
import de.patrick_banholzer.wakepanel.ui.KioskActivity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The display power loop end to end on a device or emulator, with the simulated
 * camera: idle -> off, person walks in -> on, light switches per settings,
 * and real screen-off through device admin.
 */
@RunWith(AndroidJUnit4::class)
class DisplayPowerTest {
    private lateinit var scenario: ActivityScenario<KioskActivity>
    private val asleep get() = app.hub.displayState.value == DisplayState.ASLEEP
    private val awake get() = app.hub.displayState.value == DisplayState.AWAKE

    @Before
    fun setUp() {
        shell("input keyevent KEYCODE_WAKEUP")
        applySettings(baseSettings())
        scenario = ActivityScenario.launch(KioskActivity::class.java)
        // command() is asynchronous: wait for it, or a test may see the previous test's
        // ASLEEP and only then get woken by this command.
        app.hub.command(DisplayState.AWAKE)
        waitUntil("awake after start") { awake }
        waitUntil("simulated camera running") { SimulationControl.scene != null }
        // Let the detector warm up before the first scenario. The counter carries over
        // from earlier tests, so count frames from here.
        val start = app.hub.diagnostics.value.framesAnalysed
        waitUntil("detector warmed up", 20_000) { app.hub.diagnostics.value.framesAnalysed >= start + 6 }
    }

    @After
    fun tearDown() {
        shell("input keyevent KEYCODE_WAKEUP")
        scenario.close()
    }

    @Test
    fun idleDimsAndMotionWakes() {
        waitUntil("asleep after idle timeout") { asleep }
        scenario.onActivity { a ->
            assertTrue("overlay shown", a.isDimmed)
            assertEquals(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_OFF, a.window.attributes.screenBrightness)
        }
        // Wait past the suppression window that follows a display change.
        Thread.sleep(3_000)
        SimulationControl.perform("walk")
        waitUntil("awake after walk-in", 5_000) { awake }
        scenario.onActivity { a -> assertFalse("overlay hidden", a.isDimmed) }
        assertTrue(app.hub.diagnostics.value.log.any { it.text.contains("AWAKE (MOTION)") })
    }

    @Test
    fun emptyRoomStaysDark() {
        waitUntil("asleep after idle timeout") { asleep }
        holds("stays asleep in an empty room", 10_000) { asleep }
    }

    @Test
    fun lightOffIsIgnoredAndLightOnWakes() {
        applySettings(baseSettings().copy(lightOffAction = LightOffAction.IGNORE))
        waitUntil("asleep after idle timeout") { asleep }
        Thread.sleep(3_000)
        SimulationControl.perform("light_off")
        holds("light off does not wake", 5_000) { asleep }
        SimulationControl.perform("light_on")
        waitUntil("light on wakes", 5_000) { awake }
        assertTrue(app.hub.diagnostics.value.log.any { it.text.contains("AWAKE (LIGHT_ON)") })
    }

    @Test
    fun lightOffWakesWhenConfigured() {
        applySettings(baseSettings().copy(lightOffAction = LightOffAction.WAKE))
        waitUntil("asleep after idle timeout") { asleep }
        Thread.sleep(3_000)
        SimulationControl.perform("light_off")
        waitUntil("light off wakes", 5_000) { awake }
        SimulationControl.perform("light_on")
    }

    @Test
    fun displayOffDoesNotWakeItselfInDarkRoom() {
        // Dark room: the screen's own light is most of the light the camera sees.
        SimulationControl.perform("dim")
        applySettings(baseSettings().copy(lightOffAction = LightOffAction.WAKE))
        Thread.sleep(3_000)
        app.hub.command(DisplayState.AWAKE)
        // command() is asynchronous: without this wait the check below can pass on the
        // old ASLEEP, and the command then wakes the panel during holds().
        waitUntil("awake after command") { awake }
        waitUntil("asleep after idle timeout") { asleep }
        holds("no self-wake from the screen's own light", 8_000) { asleep }
        SimulationControl.perform("light_on")
    }

    @Test
    fun realScreenOffWithDeviceAdminAndMotionWake() {
        val pkg = app.packageName
        val pm = app.getSystemService(PowerManager::class.java)
        if (!app.kiosk.isDeviceOwner) shell("dpm set-active-admin $pkg/de.patrick_banholzer.wakepanel.kiosk.AdminReceiver")
        applySettings(baseSettings().copy(screenOffMethod = ScreenOffMethod.DEVICE_ADMIN, idleTimeoutSec = 600))
        waitUntil("admin active") { app.hub.dump().contains("admin=true") }
        Thread.sleep(1_000)
        app.hub.command(DisplayState.ASLEEP)
        waitUntil("screen really off") { !pm.isInteractive }
        val framesBefore = app.hub.diagnostics.value.framesAnalysed
        Thread.sleep(4_000)
        assertTrue("detection keeps running with the screen off", app.hub.diagnostics.value.framesAnalysed > framesBefore + 5)
        SimulationControl.perform("walk")
        waitUntil("screen on after walk-in", 6_000) { pm.isInteractive && awake }
        waitUntil("panel in front") { shell("dumpsys activity activities").lines().any { "topResumedActivity" in it && pkg in it } }
    }
}
