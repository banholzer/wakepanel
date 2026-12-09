// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.PrimaryScrollableTabRow
import androidx.compose.material3.Tab
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import de.patrick_banholzer.wakepanel.R
import de.patrick_banholzer.wakepanel.integration.BridgeStatus
import de.patrick_banholzer.wakepanel.motion.FrameAnalysis
import de.patrick_banholzer.wakepanel.power.Diagnostics
import de.patrick_banholzer.wakepanel.sensing.SimulationControl
import de.patrick_banholzer.wakepanel.settings.CameraFacing
import de.patrick_banholzer.wakepanel.settings.FrameSourceKind
import de.patrick_banholzer.wakepanel.settings.LightOffAction
import de.patrick_banholzer.wakepanel.settings.PanelSettings
import de.patrick_banholzer.wakepanel.settings.Pin
import de.patrick_banholzer.wakepanel.settings.ScreenOffMethod
import de.patrick_banholzer.wakepanel.update.UpdatePolicy
import de.patrick_banholzer.wakepanel.update.UpdateState
import de.patrick_banholzer.wakepanel.voice.VoicePhase
import de.patrick_banholzer.wakepanel.voice.VoiceUi
import java.text.DateFormat
import java.util.Date
import kotlin.math.roundToInt

data class SettingsStatus(
    val cameraGranted: Boolean,
    val adminActive: Boolean,
    val deviceOwner: Boolean,
    val batteryUnrestricted: Boolean,
    val overlayAllowed: Boolean,
    val installAllowed: Boolean,
    val webViewVersion: String,
    val appVersion: String,
    val provisionCommand: String,
    val debugBuild: Boolean,
    val selfUpdate: Boolean,
    val versionCode: Long,
    val update: UpdateState,
    val installer: String?,
    val ha: BridgeStatus,
    val mqttPasswordSet: Boolean,
    val streamPassword: String?,
    val ipAddress: String?,
    val micGranted: Boolean,
    val voice: VoiceUi,
)

class SettingsActions(
    val update: ((PanelSettings) -> PanelSettings) -> Unit,
    val setPin: (String) -> Unit,
    val requestCamera: () -> Unit,
    val requestAdmin: () -> Unit,
    val removeAdmin: () -> Unit,
    val releaseOwner: () -> Unit,
    val requestBattery: () -> Unit,
    val requestOverlay: () -> Unit,
    val requestInstall: () -> Unit,
    val testSleep: () -> Unit,
    val reload: () -> Unit,
    val back: () -> Unit,
    val exit: () -> Unit,
    val checkUpdate: () -> Unit,
    /** Null clears it. */
    val setMqttPassword: (String?) -> Unit,
    val newStreamPassword: () -> Unit,
    val requestMic: () -> Unit,
    /** Forgets the voice encryption key: Home Assistant must add the panel again. */
    val forgetVoicePairing: () -> Unit,
)

/** The settings, grouped by what someone wants to do; each tab fits a landscape tablet. */
enum class SettingsTab(val title: Int) {
    DISPLAY(R.string.tab_display),
    WAKE(R.string.tab_wake),
    LIVE(R.string.tab_live),
    HOME_ASSISTANT(R.string.tab_home_assistant),
    VOICE(R.string.tab_voice),
    KIOSK(R.string.tab_kiosk),
    SYSTEM(R.string.tab_system),
}

@Composable
fun SettingsScreen(
    settings: PanelSettings,
    diagnostics: Diagnostics,
    status: SettingsStatus,
    actions: SettingsActions,
    initialTab: SettingsTab = SettingsTab.DISPLAY,
) {
    var tab by rememberSaveable { mutableStateOf(initialTab) }
    // A wall tablet's system font is often set large to read the dashboard from afar; the
    // settings are used up close and would no longer fit, so they grow at most to 130 %.
    val density = LocalDensity.current
    CompositionLocalProvider(LocalDensity provides Density(density.density, density.fontScale.coerceAtMost(MAX_FONT_SCALE))) {
        SettingsContent(settings, diagnostics, status, actions, tab) { tab = it }
    }
}

private const val MAX_FONT_SCALE = 1.3f

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsContent(
    settings: PanelSettings,
    diagnostics: Diagnostics,
    status: SettingsStatus,
    actions: SettingsActions,
    tab: SettingsTab,
    onTab: (SettingsTab) -> Unit,
) {
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.windowInsetsPadding(WindowInsets.safeDrawing)) {
            // Title and buttons in one line on a tablet; on a phone the buttons go below the title.
            BoxWithConstraints(Modifier.padding(start = 24.dp, end = 24.dp, top = 12.dp, bottom = 4.dp)) {
                val title = @Composable { modifier: Modifier ->
                    Text(stringResource(R.string.settings_title), style = MaterialTheme.typography.headlineSmall, modifier = modifier)
                }
                val buttons = @Composable {
                    ConfirmButton(stringResource(R.string.action_exit), stringResource(R.string.confirm_exit), actions.exit)
                    Button(onClick = actions.back) { Text(stringResource(R.string.action_back)) }
                }
                if (maxWidth >= 600.dp) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        title(Modifier.weight(1f))
                        buttons()
                    }
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        title(Modifier)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { buttons() }
                    }
                }
            }
            PrimaryScrollableTabRow(selectedTabIndex = tab.ordinal, edgePadding = 16.dp) {
                SettingsTab.entries.forEach { t ->
                    Tab(
                        selected = t == tab,
                        onClick = { onTab(t) },
                        text = { Text(stringResource(t.title)) },
                        modifier = Modifier.testTag("tab:${t.name}"),
                    )
                }
            }
            // Laid out to fit without scrolling on a landscape tablet; scrolls where it cannot.
            Column(
                Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                when (tab) {
                    SettingsTab.DISPLAY -> DisplayTab(settings, diagnostics, status, actions)
                    SettingsTab.WAKE -> WakeTab(settings, status, actions)
                    SettingsTab.LIVE -> LiveTab(settings, diagnostics, status, actions)
                    SettingsTab.HOME_ASSISTANT -> TwoColumns(
                        { Section(stringResource(R.string.section_mqtt)); HomeAssistant(settings, status, actions) },
                        {
                            if (settings.mqttEnabled) {
                                Section(stringResource(R.string.section_ha_device)); HaDevice(settings, actions)
                                Spacer(Modifier.height(8.dp))
                            }
                            Section(stringResource(R.string.camera_pictures)); CameraPictures(settings, status, actions)
                        },
                    )
                    SettingsTab.VOICE -> TwoColumns(
                        { Section(stringResource(R.string.voice_section)); VoiceAssistant(settings, status, actions) },
                        { Section(stringResource(R.string.voice_howto_title)); Hint(stringResource(R.string.voice_howto)) },
                    )
                    SettingsTab.KIOSK -> KioskTab(settings, status, actions)
                    SettingsTab.SYSTEM -> SystemTab(settings, status, actions)
                }
            }
        }
    }
}

/** Two columns side by side where there is room (landscape tablet), else one below the other. */
@Composable
private fun TwoColumns(left: @Composable ColumnScope.() -> Unit, right: @Composable ColumnScope.() -> Unit) {
    BoxWithConstraints {
        if (maxWidth >= 840.dp) {
            Row(horizontalArrangement = Arrangement.spacedBy(40.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp), content = left)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp), content = right)
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                left()
                right()
            }
        }
    }
}

@Composable
private fun DisplayTab(s: PanelSettings, d: Diagnostics, status: SettingsStatus, actions: SettingsActions) {
    val up = actions.update
    TwoColumns(
        {
            Section(stringResource(R.string.section_dashboard))
            UrlField(s.startUrl, R.string.start_url, "http://homeassistant.local:8123/lovelace/0") { url -> up { it.copy(startUrl = url) } }
            SwitchRow(stringResource(R.string.insecure_tls), stringResource(R.string.insecure_tls_hint), s.allowInsecureTlsForStartHost) { v ->
                up { it.copy(allowInsecureTlsForStartHost = v) }
            }
            SwitchRow(stringResource(R.string.pull_to_refresh), stringResource(R.string.pull_to_refresh_hint), s.pullToRefresh) { v ->
                up { it.copy(pullToRefresh = v) }
            }
            OutlinedButton(onClick = actions.reload) { Text(stringResource(R.string.action_reload)) }
        },
        {
            Section(stringResource(R.string.section_display))
            Label(stringResource(R.string.idle_timeout))
            Chips(PanelSettings.IDLE_PRESETS_SEC, s.idleTimeoutSec, ::formatIdle) { v -> up { it.copy(idleTimeoutSec = v) } }
            Label(stringResource(R.string.screen_off_method))
            Chips(ScreenOffMethod.entries, s.screenOffMethod, { screenOffLabel(it) }) { v -> up { it.copy(screenOffMethod = v) } }
            Hint(stringResource(R.string.screen_off_effective, screenOffLabelRaw(d.effectiveScreenOff)))
            if (!status.deviceOwner) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    StatusRow(stringResource(R.string.status_admin), status.adminActive, Modifier.weight(1f))
                    if (!status.adminActive) Button(onClick = actions.requestAdmin) { Text(stringResource(R.string.action_enable_admin)) }
                    if (status.adminActive) OutlinedButton(onClick = actions.removeAdmin) { Text(stringResource(R.string.action_disable_admin)) }
                }
            }
            BrightnessRow(s.brightnessPercent) { v -> up { it.copy(brightnessPercent = v) } }
            OutlinedButton(onClick = actions.testSleep) { Text(stringResource(R.string.action_test_sleep)) }
        },
    )
}

@Composable
private fun WakeTab(s: PanelSettings, status: SettingsStatus, actions: SettingsActions) {
    val up = actions.update
    TwoColumns(
        {
            Section(stringResource(R.string.section_camera))
            SwitchRow(stringResource(R.string.camera_wake), stringResource(R.string.camera_wake_hint), s.cameraWake) { v ->
                up { it.copy(cameraWake = v) }
            }
            if (!status.cameraGranted) {
                Button(onClick = actions.requestCamera) { Text(stringResource(R.string.action_grant_camera)) }
            }
            BoxWithConstraints {
                val labelWidth = if (maxWidth < NARROW) 120.dp else 220.dp
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.camera), Modifier.width(labelWidth))
                    Chips(CameraFacing.entries, s.camera, { if (it == CameraFacing.FRONT) R.string.camera_front.str() else R.string.camera_back.str() }) { v ->
                        up { it.copy(camera = v) }
                    }
                }
            }
            IntSlider(stringResource(R.string.sensitivity), s.sensitivity, 0..100, { "$it %" }) { v -> up { it.copy(sensitivity = v) } }
            IntSlider(stringResource(R.string.required_frames), s.requiredFrames, 1..5, { "$it" }) { v -> up { it.copy(requiredFrames = v) } }
            IntSlider(stringResource(R.string.window), s.windowMs, 500..3000, { "%.1f s".format(it / 1000f) }, step = 250) { v ->
                up { it.copy(windowMs = v) }
            }
            IntSlider(stringResource(R.string.analysis_fps), s.analysisFps, 1..5, { "$it fps" }) { v -> up { it.copy(analysisFps = v) } }
            Hint(stringResource(R.string.wake_tuning_hint))
        },
        {
            Section(stringResource(R.string.section_light))
            SwitchRow(stringResource(R.string.light_sensor), stringResource(R.string.light_sensor_hint), s.useLightSensor) { v ->
                up { it.copy(useLightSensor = v) }
            }
            SwitchRow(stringResource(R.string.light_on_wakes), null, s.lightOnWakes) { v -> up { it.copy(lightOnWakes = v) } }
            Label(stringResource(R.string.light_off_action))
            Chips(LightOffAction.entries, s.lightOffAction, { lightOffLabel(it) }) { v -> up { it.copy(lightOffAction = v) } }
        },
    )
}

@Composable
private fun LiveTab(s: PanelSettings, d: Diagnostics, status: SettingsStatus, actions: SettingsActions) {
    TwoColumns(
        {
            Section(stringResource(R.string.section_calibration))
            Calibration(d, s)
            if (status.debugBuild) {
                Label(stringResource(R.string.frame_source))
                Chips(FrameSourceKind.entries, s.frameSource, { it.name.lowercase() }) { v -> actions.update { it.copy(frameSource = v) } }
                if (s.frameSource == FrameSourceKind.SYNTHETIC) {
                    @OptIn(ExperimentalLayoutApi::class)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SimulationControl.actions.forEach { a ->
                            OutlinedButton(onClick = { SimulationControl.perform(a) }) { Text(a) }
                        }
                    }
                }
            }
        },
        {
            Section(stringResource(R.string.event_log))
            EventLog(d, lines = 24)
        },
    )
}

@Composable
private fun KioskTab(s: PanelSettings, status: SettingsStatus, actions: SettingsActions) {
    val up = actions.update
    TwoColumns(
        {
            Section(stringResource(R.string.section_kiosk))
            SwitchRow(stringResource(R.string.kiosk_lock), stringResource(if (status.deviceOwner) R.string.kiosk_lock_owner else R.string.kiosk_lock_pinning), s.kioskLock) { v ->
                up { it.copy(kioskLock = v) }
            }
            SwitchRow(stringResource(R.string.home_screen), stringResource(R.string.home_screen_hint), s.homeScreen) { v -> up { it.copy(homeScreen = v) } }
            SwitchRow(stringResource(R.string.start_on_boot), null, s.startOnBoot) { v -> up { it.copy(startOnBoot = v) } }
            PinRow(hasPin = s.pin.isNotEmpty(), onSet = actions.setPin)
        },
        {
            Section(stringResource(R.string.section_owner))
            StatusRow(stringResource(R.string.status_owner), status.deviceOwner)
            if (status.deviceOwner) {
                ConfirmButton(stringResource(R.string.action_release_owner), stringResource(R.string.confirm_release_owner), actions.releaseOwner)
            } else {
                Hint(stringResource(R.string.provision_hint))
                Text(status.provisionCommand, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
            }
        },
    )
}

@Composable
private fun SystemTab(s: PanelSettings, status: SettingsStatus, actions: SettingsActions) {
    val up = actions.update
    TwoColumns(
        {
            Section(stringResource(R.string.section_permissions))
            PermissionRow(stringResource(R.string.status_camera), status.cameraGranted, R.string.action_grant_camera, actions.requestCamera)
            PermissionRow(stringResource(R.string.status_mic), status.micGranted, R.string.action_grant_mic, actions.requestMic)
            if (!status.deviceOwner) {
                PermissionRow(stringResource(R.string.status_admin), status.adminActive, R.string.action_enable_admin, actions.requestAdmin)
                PermissionRow(stringResource(R.string.status_overlay), status.overlayAllowed, R.string.action_overlay, actions.requestOverlay)
                Hint(stringResource(R.string.overlay_hint))
            }
            PermissionRow(stringResource(R.string.status_battery), status.batteryUnrestricted, R.string.action_battery, actions.requestBattery)
            if (status.selfUpdate && !status.deviceOwner) {
                PermissionRow(stringResource(R.string.status_install), status.installAllowed, R.string.action_install, actions.requestInstall)
                Hint(stringResource(R.string.install_hint))
            }
            Spacer(Modifier.height(4.dp))
            Hint("WakePanel ${status.appVersion} (${status.versionCode}) · WebView ${status.webViewVersion}")
        },
        {
            if (!status.selfUpdate) return@TwoColumns
            Section(stringResource(R.string.section_updates))
            Hint(stringResource(R.string.update_hint))
            UrlField(s.updateUrl, R.string.update_url, "http://192.168.1.10:8765/release/", allowEmpty = true) { url ->
                up { it.copy(updateUrl = url) }
            }
            SwitchRow(stringResource(R.string.auto_update), stringResource(R.string.auto_update_hint), s.autoUpdate) { v ->
                up { it.copy(autoUpdate = v) }
            }
            if (s.autoUpdate) {
                BoxWithConstraints {
                    val chips = @Composable {
                        Chips(UpdatePolicy.INTERVALS_MIN, s.updateIntervalMin, { if (it < 60) "$it min" else "${it / 60} h" }) { v ->
                            up { it.copy(updateIntervalMin = v) }
                        }
                    }
                    if (maxWidth < NARROW) {
                        Column {
                            Text(stringResource(R.string.update_interval))
                            chips()
                        }
                    } else {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text(stringResource(R.string.update_interval))
                            chips()
                        }
                    }
                }
                SwitchRow(stringResource(R.string.update_while_awake), stringResource(R.string.update_while_awake_hint), s.updateWhileAwake) { v ->
                    up { it.copy(updateWhileAwake = v) }
                }
                SwitchRow(
                    stringResource(R.string.auto_install),
                    stringResource(if (status.deviceOwner) R.string.auto_install_owner else R.string.auto_install_no_owner),
                    s.autoInstall,
                ) { v -> up { it.copy(autoInstall = v) } }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(onClick = actions.checkUpdate, enabled = s.updateUrl.isNotBlank()) {
                    Text(stringResource(R.string.action_check_update))
                }
                Text(updateStateLabel(status.update))
            }
            Hint(stringResource(R.string.update_installer, status.installer ?: "adb"))
        },
    )
}

/** A permission's state, with the button that fixes it while it is missing. */
@Composable
private fun PermissionRow(label: String, ok: Boolean, action: Int, onFix: () -> Unit) {
    Column {
        StatusRow(label, ok)
        if (!ok) OutlinedButton(onClick = onFix) { Text(stringResource(action)) }
    }
}

@Composable
private fun Int.str() = stringResource(this)

@Composable
private fun HomeAssistant(s: PanelSettings, status: SettingsStatus, actions: SettingsActions) {
    val up = actions.update
    Hint(stringResource(R.string.mqtt_hint))
    SwitchRow(stringResource(R.string.mqtt_enabled), null, s.mqttEnabled) { v -> up { it.copy(mqttEnabled = v) } }
    if (!s.mqttEnabled) return
    Text(
        when (val h = status.ha) {
            BridgeStatus.Off -> stringResource(R.string.mqtt_status_off)
            is BridgeStatus.Connecting -> stringResource(R.string.mqtt_status_connecting, h.host)
            is BridgeStatus.Connected -> stringResource(R.string.mqtt_status_connected, h.host)
            is BridgeStatus.Failed -> stringResource(R.string.mqtt_status_failed, h.reason)
        },
        color = if (status.ha is BridgeStatus.Connected) Color(0xFF6FCF97) else MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        TextSetting(s.mqttHost, R.string.mqtt_host, "homeassistant.local", KeyboardType.Uri, modifier = Modifier.weight(3f)) { v ->
            up { it.copy(mqttHost = v.trim()) }
        }
        TextSetting(
            s.mqttPort.toString(), R.string.mqtt_port, "1883", KeyboardType.Number,
            valid = { it.toIntOrNull() in 1..65535 }, modifier = Modifier.weight(1f),
        ) { v -> up { it.copy(mqttPort = v.toInt()) } }
    }
    SwitchRow(stringResource(R.string.mqtt_tls), stringResource(R.string.mqtt_tls_hint), s.mqttTls) { v -> up { it.copy(mqttTls = v) } }
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        TextSetting(s.mqttUser, R.string.mqtt_user, "", KeyboardType.Text, allowEmpty = true, modifier = Modifier.weight(1f)) { v ->
            up { it.copy(mqttUser = v.trim()) }
        }
        PasswordSetting(status.mqttPasswordSet, Modifier.weight(1f), actions.setMqttPassword)
    }
}

/** How the panel appears in Home Assistant (shown while MQTT is on). */
@Composable
private fun HaDevice(s: PanelSettings, actions: SettingsActions) {
    val up = actions.update
    TextSetting(s.haDeviceName, R.string.ha_device_name, "WakePanel ${android.os.Build.MODEL}", KeyboardType.Text, allowEmpty = true) { v ->
        up { it.copy(haDeviceName = v.trim()) }
    }
    Label(stringResource(R.string.presence_clear))
    Chips(PanelSettings.PRESENCE_PRESETS_SEC, s.presenceClearSec, { if (it < 60) "$it s" else "${it / 60} min" }) { v ->
        up { it.copy(presenceClearSec = v) }
    }
    if (s.haDeviceId.isNotEmpty()) Hint(stringResource(R.string.ha_device_id, s.haDeviceId))
}

/**
 * A text setting that saves with the tick in the field (or the keyboard's Done key); the tick
 * shows only while there is a valid change. No separate button, so it lines up at any font size.
 */
@Composable
private fun TextSetting(
    current: String,
    label: Int,
    placeholder: String,
    keyboard: KeyboardType,
    allowEmpty: Boolean = false,
    valid: (String) -> Boolean = { true },
    modifier: Modifier = Modifier,
    tag: String = "text:$label",
    transform: (String) -> String = { it },
    onSave: (String) -> Unit,
) {
    var text by remember(current) { mutableStateOf(current) }
    val canSave = text != current && (text.isNotBlank() || allowEmpty) && valid(text)
    val focus = LocalFocusManager.current
    val save = {
        if (canSave) {
            onSave(transform(text))
            focus.clearFocus()
        }
    }
    OutlinedTextField(
        value = text,
        onValueChange = { text = it },
        label = { OneLine(stringResource(label)) },
        placeholder = { OneLine(placeholder) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = keyboard, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { save() }),
        trailingIcon = if (canSave) {
            { FieldIcon(R.drawable.ic_check, R.string.action_save, MaterialTheme.colorScheme.primary, save) }
        } else {
            null
        },
        modifier = modifier.fillMaxWidth().testTag(tag),
    )
}

@Composable
private fun OneLine(text: String) = Text(text, maxLines = 1, overflow = TextOverflow.Ellipsis)

@Composable
private fun FieldIcon(icon: Int, description: Int, tint: Color, onClick: () -> Unit) {
    IconButton(onClick = onClick, modifier = Modifier.testTag("icon:$description")) {
        Icon(painterResource(icon), contentDescription = stringResource(description), tint = tint)
    }
}

@Composable
private fun VoiceAssistant(s: PanelSettings, status: SettingsStatus, actions: SettingsActions) {
    val up = actions.update
    Hint(stringResource(R.string.voice_hint))
    SwitchRow(stringResource(R.string.voice_enabled), null, s.voiceEnabled) { v -> up { it.copy(voiceEnabled = v) } }
    if (!s.voiceEnabled) return
    if (!status.micGranted) Button(onClick = actions.requestMic) { Text(stringResource(R.string.action_grant_mic)) }
    SwitchRow(stringResource(R.string.voice_button), stringResource(R.string.voice_button_hint), s.voiceButton) { v ->
        up { it.copy(voiceButton = v) }
    }
    SwitchRow(stringResource(R.string.wake_word), stringResource(R.string.wake_word_hint), s.wakeWord) { v ->
        up { it.copy(wakeWord = v) }
    }
    SwitchRow(stringResource(R.string.radio_voice), stringResource(R.string.radio_voice_hint), s.radioVoice) { v ->
        up { it.copy(radioVoice = v) }
    }
    TextSetting(s.voicePort.toString(), R.string.voice_port, "6053", KeyboardType.Number, valid = { it.toIntOrNull() in 1024..65535 }) { v ->
        up { it.copy(voicePort = v.toInt()) }
    }
    val green = Color(0xFF6FCF97)
    Text(
        stringResource(
            when {
                status.voice.phase != VoicePhase.OFFLINE -> R.string.voice_status_connected
                status.voice.paired -> R.string.voice_status_offline
                else -> R.string.voice_status_unpaired
            },
        ),
        color = if (status.voice.phase == VoicePhase.OFFLINE) MaterialTheme.colorScheme.onSurfaceVariant else green,
    )
    if (status.voice.wakeWords.isNotEmpty()) {
        Text(stringResource(R.string.voice_status_wake, status.voice.wakeWords.joinToString(" · ")), color = green)
    }
    Mono("${status.ipAddress ?: "<tablet>"}:${s.voicePort}")
    if (status.voice.paired) {
        Hint(stringResource(R.string.voice_paired_hint))
        OutlinedButton(onClick = actions.forgetVoicePairing) { Text(stringResource(R.string.voice_forget_pairing)) }
    }
}

@Composable
private fun CameraPictures(s: PanelSettings, status: SettingsStatus, actions: SettingsActions) {
    val up = actions.update
    Hint(stringResource(R.string.camera_pictures_hint))
    SwitchRow(stringResource(R.string.camera_stream), stringResource(R.string.camera_stream_hint), s.cameraStream) { v ->
        up { it.copy(cameraStream = v) }
    }
    if (s.cameraStream) {
        TextSetting(s.streamPort.toString(), R.string.stream_port, "8081", KeyboardType.Number, valid = { it.toIntOrNull() in 1024..65535 }) { v ->
            up { it.copy(streamPort = v.toInt()) }
        }
        val host = status.ipAddress ?: "<tablet>"
        Mono("http://$host:${s.streamPort}/stream.mjpeg")
        Mono("http://$host:${s.streamPort}/snapshot.jpg")
        Mono(stringResource(R.string.stream_login, PanelSettings.STREAM_USER, status.streamPassword ?: "…"))
        OutlinedButton(onClick = actions.newStreamPassword) { Text(stringResource(R.string.action_new_password)) }
    }
    SwitchRow(stringResource(R.string.motion_snapshot), stringResource(R.string.motion_snapshot_hint), s.motionSnapshot) { v ->
        up { it.copy(motionSnapshot = v) }
    }
}

/** The password is never shown again: it can be replaced (tick) or removed (cross). */
@Composable
private fun PasswordSetting(isSet: Boolean, modifier: Modifier = Modifier, onSet: (String?) -> Unit) {
    var text by remember { mutableStateOf("") }
    val focus = LocalFocusManager.current
    val save = {
        if (text.isNotEmpty()) {
            onSet(text)
            text = ""
            focus.clearFocus()
        }
    }
    OutlinedTextField(
        value = text,
        onValueChange = { text = it },
        label = { OneLine(stringResource(R.string.mqtt_password)) },
        placeholder = { OneLine(stringResource(if (isSet) R.string.mqtt_password_set else R.string.mqtt_password_none)) },
        singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { save() }),
        trailingIcon = when {
            text.isNotEmpty() -> { { FieldIcon(R.drawable.ic_check, R.string.action_save, MaterialTheme.colorScheme.primary, save) } }
            isSet -> { { FieldIcon(R.drawable.ic_close, R.string.action_remove, MaterialTheme.colorScheme.onSurfaceVariant) { onSet(null) } } }
            else -> null
        },
        modifier = modifier.fillMaxWidth().testTag("mqtt-password"),
    )
}

@Composable
private fun screenOffLabel(m: ScreenOffMethod) = screenOffLabelRaw(m)

@Composable
private fun screenOffLabelRaw(m: ScreenOffMethod) = when (m) {
    ScreenOffMethod.AUTO -> R.string.screen_off_auto.str()
    ScreenOffMethod.DIM -> R.string.screen_off_dim.str()
    ScreenOffMethod.DEVICE_ADMIN -> R.string.screen_off_admin.str()
}

@Composable
private fun lightOffLabel(a: LightOffAction) = when (a) {
    LightOffAction.IGNORE -> R.string.light_off_ignore.str()
    LightOffAction.WAKE -> R.string.light_off_wake.str()
    LightOffAction.SLEEP -> R.string.light_off_sleep.str()
}

@Composable
private fun formatIdle(sec: Int): String = when {
    sec == 0 -> R.string.never.str()
    sec < 60 -> "$sec s"
    else -> "${sec / 60} min"
}

@Composable
private fun Section(title: String) {
    Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
}

@Composable
private fun Label(text: String) = Text(text, style = MaterialTheme.typography.titleSmall)

@Composable
private fun Hint(text: String) =
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun SwitchRow(title: String, hint: String?, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title)
            if (hint != null) Hint(hint)
        }
        Switch(checked = checked, onCheckedChange = onChange, modifier = Modifier.testTag("switch:$title"))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun <T> Chips(options: List<T>, selected: T, label: @Composable (T) -> String, onSelect: (T) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { o ->
            FilterChip(selected = o == selected, onClick = { onSelect(o) }, label = { Text(label(o)) })
        }
    }
}

@Composable
private fun IntSlider(title: String, value: Int, range: IntRange, format: (Int) -> String, step: Int = 1, onChange: (Int) -> Unit) {
    var local by remember(value) { mutableFloatStateOf(value.toFloat()) }
    val slider = @Composable { modifier: Modifier ->
        Slider(
            value = local,
            onValueChange = { local = it },
            onValueChangeFinished = { onChange(((local / step).roundToInt() * step).coerceIn(range)) },
            valueRange = range.first.toFloat()..range.last.toFloat(),
            // Tick marks only for short ranges; long ones (0..100 %) slide continuously.
            steps = ((range.last - range.first) / step - 1).let { if (it in 1..12) it else 0 },
            modifier = modifier,
        )
    }
    val shown = format(((local / step).roundToInt() * step))
    BoxWithConstraints {
        if (maxWidth < NARROW) {
            // Phone: title and value above a full-width slider.
            Column {
                Row {
                    Text(title, Modifier.weight(1f))
                    Text(shown)
                }
                slider(Modifier.fillMaxWidth())
            }
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, Modifier.width(220.dp))
                slider(Modifier.weight(1f))
                Text(shown, Modifier.width(72.dp))
            }
        }
    }
}

/** Below this width (a phone in portrait) labels go above their controls instead of beside them. */
private val NARROW = 400.dp

@Composable
private fun BrightnessRow(percent: Int, onChange: (Int) -> Unit) {
    SwitchRow(stringResource(R.string.fixed_brightness), stringResource(R.string.fixed_brightness_hint), percent > 0) { on ->
        onChange(if (on) 80 else -1)
    }
    if (percent > 0) IntSlider(stringResource(R.string.brightness), percent, 1..100, { "$it %" }, onChange = onChange)
}

@Composable
private fun updateStateLabel(u: UpdateState): String = when (u) {
    UpdateState.Idle -> ""
    UpdateState.Checking -> R.string.update_checking.str()
    is UpdateState.UpToDate -> R.string.update_up_to_date.str()
    is UpdateState.Available -> stringResource(R.string.update_available, u.versionName)
    is UpdateState.Installing -> stringResource(R.string.update_installing, u.versionName)
    is UpdateState.WaitingForConfirmation -> stringResource(R.string.update_confirm, u.versionName)
    is UpdateState.Failed -> stringResource(R.string.update_failed, u.reason)
}

@Composable
private fun UrlField(current: String, label: Int, placeholder: String, allowEmpty: Boolean = false, onSave: (String) -> Unit) =
    TextSetting(
        current, label, placeholder, KeyboardType.Uri, allowEmpty = allowEmpty, tag = "url:$label",
        transform = { if (it.isBlank()) "" else normaliseUrl(it) }, onSave = onSave,
    )

/** Adds http:// when the scheme is missing, the common case for LAN addresses. */
internal fun normaliseUrl(input: String): String {
    val t = input.trim()
    return if (t.contains("://")) t else "http://$t"
}

@Composable
private fun PinRow(hasPin: Boolean, onSet: (String) -> Unit) {
    var dialog by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(if (hasPin) R.string.pin_set else R.string.pin_not_set), Modifier.weight(1f))
        OutlinedButton(onClick = { dialog = true }) { Text(stringResource(R.string.action_set_pin)) }
        if (hasPin) OutlinedButton(onClick = { onSet("") }) { Text(stringResource(R.string.action_clear_pin)) }
    }
    if (dialog) {
        var pin by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { dialog = false },
            title = { Text(stringResource(R.string.action_set_pin)) },
            text = {
                OutlinedTextField(
                    value = pin,
                    onValueChange = { pin = it.filter(Char::isDigit).take(12) },
                    label = { Text(stringResource(R.string.pin_rules)) },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                )
            },
            confirmButton = {
                TextButton(enabled = Pin.isValid(pin), onClick = { onSet(pin); dialog = false }) { Text(stringResource(R.string.action_save)) }
            },
            dismissButton = { TextButton(onClick = { dialog = false }) { Text(stringResource(R.string.action_cancel)) } },
        )
    }
}

@Composable
private fun ConfirmButton(label: String, question: String, onConfirm: () -> Unit) {
    var ask by remember { mutableStateOf(false) }
    OutlinedButton(onClick = { ask = true }) { Text(label) }
    if (ask) {
        AlertDialog(
            onDismissRequest = { ask = false },
            text = { Text(question) },
            confirmButton = { TextButton(onClick = { ask = false; onConfirm() }) { Text(label) } },
            dismissButton = { TextButton(onClick = { ask = false }) { Text(stringResource(R.string.action_cancel)) } },
        )
    }
}

@Composable
private fun StatusRow(label: String, ok: Boolean, modifier: Modifier = Modifier) {
    Row(modifier) {
        Text(label, Modifier.weight(1f))
        Text(
            stringResource(if (ok) R.string.status_yes else R.string.status_no),
            color = if (ok) Color(0xFF6FCF97) else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
fun PinScreen(onSubmit: (String) -> Boolean, onCancel: () -> Unit) {
    var pin by remember { mutableStateOf("") }
    var wrong by remember { mutableStateOf(false) }
    Surface(Modifier.fillMaxSize()) {
        Column(
            Modifier.windowInsetsPadding(WindowInsets.safeDrawing).padding(48.dp).widthIn(max = 420.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(stringResource(R.string.pin_prompt), style = MaterialTheme.typography.headlineSmall)
            OutlinedTextField(
                value = pin,
                onValueChange = { pin = it.filter(Char::isDigit).take(12); wrong = false },
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                isError = wrong,
                // The row is always there, so the buttons below do not jump when the
                // message comes and goes (a tap aimed at Unlock would miss).
                supportingText = { Text(if (wrong) stringResource(R.string.pin_wrong) else "") },
                singleLine = true,
                modifier = Modifier.testTag("pin"),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { wrong = !onSubmit(pin); if (wrong) pin = "" }) { Text(stringResource(R.string.action_unlock)) }
                OutlinedButton(onClick = onCancel) { Text(stringResource(R.string.action_cancel)) }
            }
        }
    }
}

/** What the camera sees (block means), what changed (red), and the detector's numbers. */
@Composable
private fun Calibration(d: Diagnostics, s: PanelSettings) {
    val a = d.analysis
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Column(Modifier.weight(0.8f)) {
            if (a != null) BlockPreview(a) else Hint(stringResource(R.string.calibration_waiting))
        }
        Column(Modifier.weight(1.2f)) {
            val trigger = s.motionConfig().triggerFraction
            Mono("source   ${d.sourceInfo}")
            Mono("rate     ${"%.1f".format(d.measuredFps)} fps, ${d.framesAnalysed} frames")
            if (a != null) {
                Mono("state    ${a.state}")
                Mono("changed  ${"%.1f".format(a.changedFraction * 100)} %  (trigger ${"%.1f".format(trigger * 100)} %)")
                Mono("light    ${"%+.2f".format(a.brightnessChangeEv)} EV, luma ${a.meanLuma.roundToInt()}, gain ${"%.2f".format(a.gain)}")
                Mono("noise    sigma ${"%.2f".format(a.noiseSigma)}")
            }
            Mono("lux      ${d.lux?.let { "%.0f".format(it) } ?: "-"}")
            Mono("idle in  ${d.idleRemainingMs?.let { "${it / 1000} s" } ?: "-"}")
        }
    }
}

/** The newest events first: detections, display changes, Home Assistant, voice. */
@Composable
private fun EventLog(d: Diagnostics, lines: Int) {
    val fmt = remember { DateFormat.getTimeInstance(DateFormat.MEDIUM) }
    d.log.take(lines).forEach { e -> Mono("${fmt.format(Date(e.wallTimeMs))}  ${e.source.name.lowercase().padEnd(12)} ${e.text}") }
}

@Composable
private fun Mono(text: String) = Text(text, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)

@Composable
private fun BlockPreview(a: FrameAnalysis) {
    Canvas(Modifier.fillMaxWidth().aspectRatio(a.gridCols.toFloat() / a.gridRows)) {
        val bw = size.width / a.gridCols
        val bh = size.height / a.gridRows
        for (i in a.blockMeans.indices) {
            val x = (i % a.gridCols) * bw
            val y = (i / a.gridCols) * bh
            val v = (a.blockMeans[i] / 255f).coerceIn(0f, 1f)
            drawRect(Color(v, v, v), Offset(x, y), Size(bw + 0.5f, bh + 0.5f))
            if (a.changedMask?.get(i) == true) drawRect(Color(1f, 0f, 0f, 0.45f), Offset(x, y), Size(bw + 0.5f, bh + 0.5f))
        }
    }
}
