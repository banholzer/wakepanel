// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import androidx.core.content.IntentCompat
import de.patrick_banholzer.wakepanel.WakePanelApp

/** Receives the result of a self-update install session (not exported). */
class UpdateResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as WakePanelApp
        app.updater.onInstallResult(
            status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE),
            message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE),
            versionName = intent.getStringExtra(EXTRA_VERSION_NAME) ?: "?",
            confirm = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java),
            automatic = intent.getBooleanExtra(EXTRA_AUTOMATIC, false),
            sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1),
        )
    }

    companion object {
        const val EXTRA_VERSION_NAME = "de.patrick_banholzer.wakepanel.update.VERSION_NAME"
        const val EXTRA_AUTOMATIC = "de.patrick_banholzer.wakepanel.update.AUTOMATIC"
    }
}
