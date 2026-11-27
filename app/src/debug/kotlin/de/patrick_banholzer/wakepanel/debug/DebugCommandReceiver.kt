// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import de.patrick_banholzer.wakepanel.WakePanelApp
import de.patrick_banholzer.wakepanel.power.DisplayState
import de.patrick_banholzer.wakepanel.sensing.SimulationControl
import de.patrick_banholzer.wakepanel.settings.FrameSourceKind
import de.patrick_banholzer.wakepanel.settings.LightOffAction
import de.patrick_banholzer.wakepanel.settings.PanelSettings
import de.patrick_banholzer.wakepanel.settings.Pin
import de.patrick_banholzer.wakepanel.settings.ScreenOffMethod
import kotlinx.coroutines.launch

/**
 * adb control for emulator tests (debug builds only). Extras, all optional:
 *   --es sim walk|stay|clear|light_on|light_off|dim|glitch|noise_high|noise_normal
 *   --es display on|off
 *   --es url <url>              --ei idle <seconds>
 *   --es method AUTO|DIM|DEVICE_ADMIN
 *   --es source CAMERA|SYNTHETIC
 *   --es lightoff IGNORE|WAKE|SLEEP
 *   --ez camerawake <bool>      --ez lightsensor <bool>
 *   --ez kiosk <bool>           --ez home <bool>
 *   --es pin <digits or empty>
 * The result data (shown by `am broadcast`) is the hub's state dump.
 */
class DebugCommandReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as WakePanelApp
        val result = StringBuilder()
        intent.getStringExtra("sim")?.let { result.appendLine("sim $it: ${SimulationControl.perform(it)}") }
        intent.getStringExtra("display")?.let {
            app.hub.command(if (it == "off") DisplayState.ASLEEP else DisplayState.AWAKE)
        }
        val changes = mutableListOf<(PanelSettings) -> PanelSettings>()
        intent.getStringExtra("url")?.let { v -> changes += { it.copy(startUrl = v) } }
        if (intent.hasExtra("idle")) intent.getIntExtra("idle", 120).let { v -> changes += { it.copy(idleTimeoutSec = v) } }
        intent.getStringExtra("method")?.let { v -> changes += { it.copy(screenOffMethod = ScreenOffMethod.valueOf(v)) } }
        intent.getStringExtra("source")?.let { v -> changes += { it.copy(frameSource = FrameSourceKind.valueOf(v)) } }
        intent.getStringExtra("lightoff")?.let { v -> changes += { it.copy(lightOffAction = LightOffAction.valueOf(v)) } }
        if (intent.hasExtra("camerawake")) intent.getBooleanExtra("camerawake", true).let { v -> changes += { it.copy(cameraWake = v) } }
        if (intent.hasExtra("lightsensor")) intent.getBooleanExtra("lightsensor", true).let { v -> changes += { it.copy(useLightSensor = v) } }
        if (intent.hasExtra("kiosk")) intent.getBooleanExtra("kiosk", false).let { v -> changes += { it.copy(kioskLock = v) } }
        if (intent.hasExtra("home")) intent.getBooleanExtra("home", false).let { v -> changes += { it.copy(homeScreen = v) } }
        intent.getStringExtra("pin")?.let { v -> changes += { it.copy(pin = if (v.isEmpty()) "" else Pin.hash(v)) } }

        result.append(app.hub.dump())
        if (changes.isEmpty()) {
            setResultData(result.toString())
            return
        }
        val pending = goAsync()
        app.scope.launch {
            app.settingsRepository.update { s -> changes.fold(s) { acc, f -> f(acc) } }
            pending.setResultData(result.append("settings updated\n").toString())
            pending.finish()
        }
    }
}
