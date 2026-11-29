// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel

import android.app.Application
import de.patrick_banholzer.wakepanel.integration.BridgeStatus
import de.patrick_banholzer.wakepanel.integration.SecretStore
import de.patrick_banholzer.wakepanel.kiosk.KioskPolicy
import de.patrick_banholzer.wakepanel.power.PanelHub
import de.patrick_banholzer.wakepanel.settings.SettingsRepository
import de.patrick_banholzer.wakepanel.update.Updater
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.MutableStateFlow

/** Holds the app-wide singletons. Small enough that no DI framework is needed. */
class WakePanelApp : Application() {
    val scope: CoroutineScope = MainScope()
    lateinit var settingsRepository: SettingsRepository
        private set
    lateinit var hub: PanelHub
        private set
    lateinit var kiosk: KioskPolicy
        private set
    lateinit var updater: Updater
        private set
    lateinit var secrets: SecretStore
        private set

    /** Home Assistant connection, written by the bridge in the sensor service. */
    val haStatus = MutableStateFlow<BridgeStatus>(BridgeStatus.Off)

    override fun onCreate() {
        super.onCreate()
        settingsRepository = SettingsRepository(this, scope)
        hub = PanelHub(this, settingsRepository, scope)
        kiosk = KioskPolicy(this)
        secrets = SecretStore(this)
        updater = Updater(this, settingsRepository, hub, scope).also { it.start() }
    }
}
