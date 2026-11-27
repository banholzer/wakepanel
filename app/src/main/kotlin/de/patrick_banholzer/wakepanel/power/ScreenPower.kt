// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.power

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.util.Log
import de.patrick_banholzer.wakepanel.kiosk.AdminReceiver
import de.patrick_banholzer.wakepanel.settings.ScreenOffMethod
import de.patrick_banholzer.wakepanel.ui.KioskActivity

/**
 * Switches the physical display. Dimming is done by [KioskActivity] itself (it
 * observes the display state); this class handles what needs system APIs:
 * turning the screen really off (device admin) and back on (wake lock).
 */
class ScreenPower(private val context: Context) {
    private val pm = context.getSystemService(PowerManager::class.java)
    private val dpm = context.getSystemService(DevicePolicyManager::class.java)

    val isInteractive: Boolean get() = pm.isInteractive

    fun isAdminActive(): Boolean = dpm.isAdminActive(AdminReceiver.component(context))

    fun isDeviceOwner(): Boolean = dpm.isDeviceOwnerApp(context.packageName)

    /** The method that will actually be used for [requested]. */
    fun effectiveMethod(requested: ScreenOffMethod): ScreenOffMethod = when (requested) {
        ScreenOffMethod.AUTO, ScreenOffMethod.DEVICE_ADMIN ->
            if (isAdminActive()) ScreenOffMethod.DEVICE_ADMIN else ScreenOffMethod.DIM
        ScreenOffMethod.DIM -> ScreenOffMethod.DIM
    }

    /** Returns the method used. With DIM there is nothing to do here: the activity dims itself. */
    fun sleep(requested: ScreenOffMethod): ScreenOffMethod {
        val method = effectiveMethod(requested)
        if (method == ScreenOffMethod.DEVICE_ADMIN) {
            try {
                dpm.lockNow()
            } catch (e: SecurityException) {
                Log.w(TAG, "lockNow refused, falling back to dimming", e)
                return ScreenOffMethod.DIM
            }
        }
        return method
    }

    /**
     * Turns the screen on if it is off and brings the panel to the front.
     * The wake lock flag ACQUIRE_CAUSES_WAKEUP is deprecated but remains the only
     * way for a normal app to switch the screen on from a service.
     */
    fun wake() {
        if (!pm.isInteractive) {
            @Suppress("DEPRECATION")
            val flags = PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                PowerManager.ACQUIRE_CAUSES_WAKEUP or
                PowerManager.ON_AFTER_RELEASE
            val lock = pm.newWakeLock(flags, "wakepanel:wake")
            lock.acquire(WAKE_HOLD_MS)
        }
        bringToFront()
    }

    private fun bringToFront() {
        try {
            context.startActivity(
                Intent(context, KioskActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
            )
        } catch (e: RuntimeException) {
            // Background activity starts may be blocked; the activity is usually on top anyway.
            Log.i(TAG, "could not bring panel to front: ${e.message}")
        }
    }

    companion object {
        private const val TAG = "WakePanel/Screen"
        private const val WAKE_HOLD_MS = 3_000L
    }
}
