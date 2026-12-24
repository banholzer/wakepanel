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
 *   --es popup <camera entity|none>       (show a camera over the dashboard, as Home Assistant does)
 *   --ei popupsec <seconds>
 *   --es url <url>              --ei idle <seconds>
 *   --es method AUTO|DIM|DEVICE_ADMIN
 *   --es source CAMERA|SYNTHETIC
 *   --es lightoff IGNORE|WAKE|SLEEP
 *   --ez camerawake <bool>      --ez lightsensor <bool>
 *   --ez kiosk <bool>           --ez home <bool>
 *   --ez pull <bool>            (pull to refresh)
 *   --es pin <digits or empty>
 *   --es updateurl <url>        --ez autoupdate <bool>      --ez autoinstall <bool>
 *   --ei updateinterval <min>   --ez updateawake <bool>
 *   --ez mqtt <bool>            --es mqtthost <host>        --ei mqttport <port>
 *   --es mqttuser <name>        --es mqttpass <password>    (emulator brokers only)
 *   --ez stream <bool>          --ei streamport <port>      --es streampass <password>
 *   --ez snapshot <bool>        (picture to Home Assistant on motion)
 *   --ez voice <bool>           --es voicecmd talk          (the microphone button)
 *   --ez wakeword <bool>        --ez radiovoice <bool>
 *   --es voicecmd forget        (forget the pairing with Home Assistant)
 *   --es voicecmd wake          (as if the first active wake word was heard)
 *   --es wakewords <ids>        (comma-separated, as Home Assistant sets them; "" for none)
 *   --ez releaseowner true      give up device owner (to test without it)
 *   --es update check           check the update source now and install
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
        intent.getStringExtra("popup")?.let { if (it == "none") app.hub.closePopup() else app.hub.openPopup(it) }
        val changes = mutableListOf<(PanelSettings) -> PanelSettings>()
        intent.getStringExtra("url")?.let { v -> changes += { it.copy(startUrl = v) } }
        if (intent.hasExtra("idle")) intent.getIntExtra("idle", 120).let { v -> changes += { it.copy(idleTimeoutSec = v) } }
        if (intent.hasExtra("popupsec")) intent.getIntExtra("popupsec", 60).let { v -> changes += { it.copy(popupDurationSec = v) } }
        intent.getStringExtra("method")?.let { v -> changes += { it.copy(screenOffMethod = ScreenOffMethod.valueOf(v)) } }
        intent.getStringExtra("source")?.let { v -> changes += { it.copy(frameSource = FrameSourceKind.valueOf(v)) } }
        intent.getStringExtra("lightoff")?.let { v -> changes += { it.copy(lightOffAction = LightOffAction.valueOf(v)) } }
        if (intent.hasExtra("camerawake")) intent.getBooleanExtra("camerawake", true).let { v -> changes += { it.copy(cameraWake = v) } }
        if (intent.hasExtra("lightsensor")) intent.getBooleanExtra("lightsensor", true).let { v -> changes += { it.copy(useLightSensor = v) } }
        if (intent.hasExtra("kiosk")) intent.getBooleanExtra("kiosk", false).let { v -> changes += { it.copy(kioskLock = v) } }
        if (intent.hasExtra("home")) intent.getBooleanExtra("home", false).let { v -> changes += { it.copy(homeScreen = v) } }
        intent.getStringExtra("updateurl")?.let { v -> changes += { it.copy(updateUrl = v) } }
        if (intent.hasExtra("updateinterval")) intent.getIntExtra("updateinterval", 360).let { v -> changes += { it.copy(updateIntervalMin = v) } }
        if (intent.hasExtra("pull")) intent.getBooleanExtra("pull", true).let { v -> changes += { it.copy(pullToRefresh = v) } }
        if (intent.hasExtra("updateawake")) intent.getBooleanExtra("updateawake", false).let { v -> changes += { it.copy(updateWhileAwake = v) } }
        if (intent.hasExtra("autoupdate")) intent.getBooleanExtra("autoupdate", true).let { v -> changes += { it.copy(autoUpdate = v) } }
        if (intent.hasExtra("autoinstall")) intent.getBooleanExtra("autoinstall", true).let { v -> changes += { it.copy(autoInstall = v) } }
        if (intent.hasExtra("mqtt")) intent.getBooleanExtra("mqtt", false).let { v -> changes += { it.copy(mqttEnabled = v) } }
        intent.getStringExtra("mqtthost")?.let { v -> changes += { it.copy(mqttHost = v) } }
        if (intent.hasExtra("mqttport")) intent.getIntExtra("mqttport", 1883).let { v -> changes += { it.copy(mqttPort = v) } }
        intent.getStringExtra("mqttuser")?.let { v -> changes += { it.copy(mqttUser = v) } }
        intent.getStringExtra("mqttpass")?.let { app.secrets.setMqttPassword(it) }
        if (intent.hasExtra("stream")) intent.getBooleanExtra("stream", false).let { v -> changes += { it.copy(cameraStream = v) } }
        if (intent.hasExtra("streamport")) intent.getIntExtra("streamport", 8081).let { v -> changes += { it.copy(streamPort = v) } }
        intent.getStringExtra("streampass")?.let { app.secrets.setStreamPassword(it) }
        if (intent.hasExtra("voice")) intent.getBooleanExtra("voice", false).let { v -> changes += { it.copy(voiceEnabled = v) } }
        if (intent.hasExtra("wakeword")) intent.getBooleanExtra("wakeword", false).let { v -> changes += { it.copy(wakeWord = v) } }
        intent.getStringExtra("wakewords")?.let { v -> changes += { it.copy(activeWakeWords = v.split(',').filter(String::isNotEmpty)) } }
        if (intent.hasExtra("radiovoice")) intent.getBooleanExtra("radiovoice", false).let { v -> changes += { it.copy(radioVoice = v) } }
        when (intent.getStringExtra("voicecmd")) {
            "talk" -> de.patrick_banholzer.wakepanel.voice.Voice.satellite?.talk()
            "forget" -> de.patrick_banholzer.wakepanel.voice.Voice.satellite?.forgetKey()
            "wake" -> result.appendLine("simulated wake word: ${de.patrick_banholzer.wakepanel.voice.Voice.satellite?.simulateWakeWord()}")
        }
        if (intent.hasExtra("snapshot")) intent.getBooleanExtra("snapshot", false).let { v -> changes += { it.copy(motionSnapshot = v) } }
        intent.getStringExtra("pin")?.let { v -> changes += { it.copy(pin = if (v.isEmpty()) "" else Pin.hash(v)) } }

        if (intent.getBooleanExtra("releaseowner", false)) {
            app.kiosk.releaseDeviceOwner(null, app.settingsRepository.current)
            result.appendLine("device owner released")
        }
        // Runs after the settings changes below, so updateurl and check can come together.
        val checkUpdate = intent.getStringExtra("update") == "check"
        if (checkUpdate) result.appendLine("update check started (installed versionCode ${app.updater.installedVersionCode})")
        result.appendLine("update state: ${app.updater.state.value}")
        result.appendLine("home assistant: ${app.haStatus.value}")
        result.appendLine("voice: ${de.patrick_banholzer.wakepanel.voice.Voice.ui.value}")
        result.append(app.hub.dump())
        if (changes.isEmpty()) {
            if (checkUpdate) app.updater.checkNow()
            setResultData(result.toString())
            return
        }
        val pending = goAsync()
        app.scope.launch {
            app.settingsRepository.update { s -> changes.fold(s) { acc, f -> f(acc) } }
            if (checkUpdate) app.updater.checkNow()
            pending.setResultData(result.append("settings updated\n").toString())
            pending.finish()
        }
    }
}
