// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.kiosk

import android.app.Activity
import android.app.ActivityManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import de.patrick_banholzer.wakepanel.settings.PanelSettings
import de.patrick_banholzer.wakepanel.ui.KioskActivity

/**
 * Kiosk mode. With device owner rights it is a real lock (lock task mode: no
 * home, no recents, no status bar, keyguard off). Without them, lock task falls
 * back to Android's screen pinning, and the home-screen alias keeps the panel
 * in front after the home button.
 */
class KioskPolicy(private val context: Context) {
    private val dpm = context.getSystemService(DevicePolicyManager::class.java)
    private val am = context.getSystemService(ActivityManager::class.java)
    private val admin = AdminReceiver.component(context)

    val isDeviceOwner: Boolean get() = dpm.isDeviceOwnerApp(context.packageName)

    val isLocked: Boolean get() = am.lockTaskModeState != ActivityManager.LOCK_TASK_MODE_NONE

    /**
     * Set by "Exit" in the settings: the kiosk stays off until the app process restarts
     * (reboot). Without this, the device-owner home preference would relaunch and
     * re-lock the panel the moment it closes.
     */
    @Volatile
    var suspended = false
        private set

    fun suspend(activity: Activity, settings: PanelSettings) {
        suspended = true
        apply(settings)
        leave(activity)
    }

    /** Ends a [suspend] without a restart (tests; a future "resume kiosk" action). */
    fun resume() {
        suspended = false
    }

    /** Applies the device-wide policies that match [settings]. Safe to call repeatedly. */
    fun apply(requested: PanelSettings) {
        val settings = if (suspended) requested.copy(kioskLock = false, homeScreen = false) else requested
        setHomeAlias(settings.homeScreen)
        if (!isDeviceOwner) return
        try {
            // Allowlisted only while the kiosk is on: an allowlisted package can be locked
            // without asking, which must not happen when the user turned the kiosk off.
            dpm.setLockTaskPackages(admin, if (settings.kioskLock) arrayOf(context.packageName) else emptyArray())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                dpm.setLockTaskFeatures(admin, DevicePolicyManager.LOCK_TASK_FEATURE_NONE)
            }
            dpm.setKeyguardDisabled(admin, settings.kioskLock)
            dpm.setStatusBarDisabled(admin, settings.kioskLock)
            if (settings.kioskLock) {
                val home = IntentFilter(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_HOME)
                    addCategory(Intent.CATEGORY_DEFAULT)
                }
                dpm.addPersistentPreferredActivity(admin, home, ComponentName(context, KioskActivity::class.java))
            } else {
                dpm.clearPackagePersistentPreferredActivities(admin, context.packageName)
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "device owner policy failed", e)
        }
    }

    /** Call from the kiosk activity's onResume. */
    fun enterIfWanted(activity: Activity, settings: PanelSettings) {
        if (!settings.kioskLock || suspended || isLocked) return
        if (!isDeviceOwner && !dpm.isLockTaskPermitted(context.packageName)) {
            // Screen pinning: Android asks the user once and shows how to unpin.
            Log.i(TAG, "no device owner: using screen pinning")
        }
        try {
            activity.startLockTask()
        } catch (e: RuntimeException) {
            Log.w(TAG, "startLockTask failed", e)
        }
    }

    fun leave(activity: Activity) {
        if (!isLocked) return
        try {
            activity.stopLockTask()
        } catch (e: RuntimeException) {
            Log.w(TAG, "stopLockTask failed", e)
        }
    }

    /** Gives up device owner rights (the way out after adb provisioning). */
    /** [activity]: one in the panel's task, to leave lock task before the allowlist is cleared. */
    fun releaseDeviceOwner(activity: Activity?, settings: PanelSettings) {
        if (!isDeviceOwner) return
        activity?.let { leave(it) }
        apply(settings.copy(kioskLock = false))
        @Suppress("DEPRECATION")
        dpm.clearDeviceOwnerApp(context.packageName)
    }

    private fun setHomeAlias(enabled: Boolean) {
        val alias = ComponentName(context, "de.patrick_banholzer.wakepanel.HomeAlias")
        val state = if (enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        if (context.packageManager.getComponentEnabledSetting(alias) != state) {
            context.packageManager.setComponentEnabledSetting(alias, state, PackageManager.DONT_KILL_APP)
        }
    }

    companion object {
        private const val TAG = "WakePanel/Kiosk"
    }
}
