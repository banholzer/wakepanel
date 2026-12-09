// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.admin.DevicePolicyManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.lifecycle.lifecycleScope
import androidx.webkit.WebViewCompat
import de.patrick_banholzer.wakepanel.BuildConfig
import de.patrick_banholzer.wakepanel.R
import de.patrick_banholzer.wakepanel.WakePanelApp
import de.patrick_banholzer.wakepanel.integration.BridgeStatus
import de.patrick_banholzer.wakepanel.integration.DeviceStats
import de.patrick_banholzer.wakepanel.integration.SecretStore
import de.patrick_banholzer.wakepanel.kiosk.AdminReceiver
import de.patrick_banholzer.wakepanel.power.DisplayState
import de.patrick_banholzer.wakepanel.power.ScreenPower
import de.patrick_banholzer.wakepanel.sensing.SensorService
import de.patrick_banholzer.wakepanel.settings.PanelSettings
import de.patrick_banholzer.wakepanel.settings.Pin
import de.patrick_banholzer.wakepanel.update.UpdateState
import de.patrick_banholzer.wakepanel.voice.Voice
import de.patrick_banholzer.wakepanel.voice.VoiceUi
import kotlinx.coroutines.launch

/** PIN-gated settings, permissions and the live calibration view. */
class SettingsActivity : ComponentActivity() {
    private val app get() = application as WakePanelApp
    private var permissionTick by mutableIntStateOf(0)

    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            SensorService.stop(this)
            SensorService.start(this)
        }
        permissionTick++
    }

    private val micPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            SensorService.stop(this)
            SensorService.start(this)
        }
        permissionTick++
    }

    private val adminRequest = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        permissionTick++
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                val settings by app.settingsRepository.settings.collectAsState()
                val diagnostics by app.hub.diagnostics.collectAsState()
                val update by app.updater.state.collectAsState()
                val ha by app.haStatus.collectAsState()
                val mqttPassword by app.secrets.mqttPassword.collectAsState()
                val streamPassword by app.secrets.streamPassword.collectAsState()
                val voice by Voice.ui.collectAsState()
                val s = settings ?: return@MaterialTheme
                var unlocked by rememberSaveable { mutableStateOf(false) }
                if (s.pin.isNotEmpty() && !unlocked) {
                    PinScreen(
                        onSubmit = { entered -> Pin.verify(entered, s.pin).also { if (it) unlocked = true } },
                        onCancel = { finish() },
                    )
                } else {
                    @Suppress("UNUSED_EXPRESSION")
                    permissionTick // re-read status after permission dialogs
                    SettingsScreen(
                        settings = s,
                        diagnostics = diagnostics,
                        status = status(update, ha, mqttPassword != null, streamPassword, voice),
                        actions = actions(s),
                        initialTab = intent.getStringExtra(EXTRA_TAB)
                            ?.let { name -> SettingsTab.entries.firstOrNull { it.name == name } }
                            ?: SettingsTab.DISPLAY,
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        permissionTick++
    }

    private fun update(transform: (PanelSettings) -> PanelSettings) {
        lifecycleScope.launch { app.settingsRepository.update(transform) }
    }

    private fun status(update: UpdateState, ha: BridgeStatus, mqttPasswordSet: Boolean, streamPassword: String?, voice: VoiceUi): SettingsStatus {
        val power = ScreenPower(this)
        val pm = getSystemService(PowerManager::class.java)
        return SettingsStatus(
            cameraGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED,
            adminActive = power.isAdminActive(),
            deviceOwner = power.isDeviceOwner(),
            batteryUnrestricted = pm.isIgnoringBatteryOptimizations(packageName),
            overlayAllowed = Settings.canDrawOverlays(this),
            installAllowed = packageManager.canRequestPackageInstalls(),
            webViewVersion = WebViewCompat.getCurrentWebViewPackage(this)?.let { "${it.packageName} ${it.versionName}" } ?: "?",
            appVersion = BuildConfig.VERSION_NAME,
            provisionCommand = "adb shell dpm set-device-owner $packageName/${AdminReceiver::class.java.name}",
            debugBuild = BuildConfig.DEBUG,
            selfUpdate = BuildConfig.SELF_UPDATE,
            versionCode = app.updater.installedVersionCode,
            update = update,
            installer = app.updater.installerOfRecord,
            ha = ha,
            mqttPasswordSet = mqttPasswordSet,
            streamPassword = streamPassword,
            ipAddress = DeviceStats(this).ipAddress(),
            micGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED,
            voice = voice,
        )
    }

    @SuppressLint("BatteryLife")
    private fun actions(s: PanelSettings) = SettingsActions(
        update = ::update,
        setPin = { pin -> update { it.copy(pin = if (pin.isEmpty()) "" else Pin.hash(pin)) } },
        requestCamera = { cameraPermission.launch(Manifest.permission.CAMERA) },
        requestAdmin = {
            adminRequest.launch(
                Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN)
                    .putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, AdminReceiver.component(this))
                    .putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION, getString(R.string.admin_description)),
            )
        },
        removeAdmin = {
            getSystemService(DevicePolicyManager::class.java).removeActiveAdmin(AdminReceiver.component(this))
            permissionTick++
        },
        releaseOwner = {
            app.kiosk.releaseDeviceOwner(this, s)
            permissionTick++
        },
        requestBattery = {
            // The Play build has no REQUEST_IGNORE_BATTERY_OPTIMIZATIONS: it opens the list,
            // where the user picks WakePanel and chooses "Don't optimise".
            startActivity(
                if (BuildConfig.BATTERY_PROMPT) {
                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, "package:$packageName".toUri())
                } else {
                    Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                },
            )
        },
        requestOverlay = {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, "package:$packageName".toUri()))
        },
        requestInstall = {
            startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, "package:$packageName".toUri()))
        },
        testSleep = {
            finish()
            app.hub.command(DisplayState.ASLEEP)
        },
        reload = {
            startActivity(Intent(this, KioskActivity::class.java).setAction(KioskActivity.ACTION_RELOAD))
            finish()
        },
        back = { finish() },
        checkUpdate = { app.updater.checkNow() },
        setMqttPassword = { app.secrets.setMqttPassword(it) },
        newStreamPassword = { app.secrets.setStreamPassword(SecretStore.newPassword()) },
        requestMic = { micPermission.launch(Manifest.permission.RECORD_AUDIO) },
        forgetVoicePairing = { de.patrick_banholzer.wakepanel.voice.Voice.satellite?.forgetKey() },
        exit = {
            startActivity(KioskActivity.exitIntent(this))
            finish()
        },
    )

    companion object {
        /** A [SettingsTab] name to open on. */
        const val EXTRA_TAB = "tab"
    }
}
