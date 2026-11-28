// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.kiosk

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import de.patrick_banholzer.wakepanel.WakePanelApp
import de.patrick_banholzer.wakepanel.power.DisplayState
import de.patrick_banholzer.wakepanel.ui.KioskActivity
import de.patrick_banholzer.wakepanel.update.Updater
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Starts the panel after boot (if wanted) and after a self-update (always).
 * Android only lets this activity start succeed for device owners, the default
 * home app, or apps allowed to draw over others; otherwise the home-screen
 * option is the reliable autostart.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val app = context.applicationContext as WakePanelApp
        val pending = goAsync()
        app.scope.launch {
            try {
                val settings = app.settingsRepository.settings.filterNotNull().first()
                // After a self-update the panel always comes back, dark if it was dark.
                val selfUpdate = if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) Updater.consumeRelaunch(context) else null
                if (settings.startUrl.isNotBlank() && (settings.startOnBoot || selfUpdate != null)) {
                    context.startActivity(
                        Intent(context, KioskActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                    if (selfUpdate == true) app.hub.command(DisplayState.ASLEEP)
                }
            } catch (e: RuntimeException) {
                Log.w("WakePanel/Boot", "autostart failed: ${e.message}")
            } finally {
                pending.finish()
            }
        }
    }
}
