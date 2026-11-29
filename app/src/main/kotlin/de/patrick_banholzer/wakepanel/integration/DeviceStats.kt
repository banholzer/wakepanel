// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.integration

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import android.os.SystemClock
import android.provider.Settings
import java.net.Inet4Address
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlin.math.roundToInt

/** Values about the tablet itself, read when asked (all cheap, no permissions). */
class DeviceStats(private val context: Context) {
    private val power = context.getSystemService(PowerManager::class.java)
    private val activity = context.getSystemService(ActivityManager::class.java)
    private val audio = context.getSystemService(AudioManager::class.java)
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)

    /** Battery and power, keyed like [Keys]. */
    fun battery(): Map<String, String> {
        val i: Intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return emptyMap()
        val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        val status = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        val plugged = when (i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)) {
            BatteryManager.BATTERY_PLUGGED_AC -> "ac"
            BatteryManager.BATTERY_PLUGGED_USB -> "usb"
            BatteryManager.BATTERY_PLUGGED_WIRELESS -> "wireless"
            8 -> "dock" // BATTERY_PLUGGED_DOCK, API 33
            else -> "none"
        }
        val health = when (i.getIntExtra(BatteryManager.EXTRA_HEALTH, BatteryManager.BATTERY_HEALTH_UNKNOWN)) {
            BatteryManager.BATTERY_HEALTH_GOOD -> "good"
            BatteryManager.BATTERY_HEALTH_OVERHEAT -> "overheat"
            BatteryManager.BATTERY_HEALTH_DEAD -> "dead"
            BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "over_voltage"
            BatteryManager.BATTERY_HEALTH_COLD -> "cold"
            BatteryManager.BATTERY_HEALTH_UNSPECIFIED_FAILURE -> "failure"
            else -> "unknown"
        }
        val millivolts = i.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1)
        return buildMap {
            if (level >= 0 && scale > 0) put(Keys.BATTERY, (level * 100 / scale).toString())
            put(Keys.CHARGING, onOff(charging))
            put(Keys.POWER_SOURCE, plugged)
            put(Keys.BATTERY_HEALTH, health)
            if (millivolts > 0) put(Keys.BATTERY_VOLTAGE, "%.3f".format(java.util.Locale.ROOT, millivolts / 1000.0))
            put(Keys.POWER_SAVE, onOff(power.isPowerSaveMode))
        }
    }

    /** Storage, memory, network: slow-changing values. */
    fun system(): Map<String, String> = buildMap {
        val fs = StatFs(Environment.getDataDirectory().path)
        put(Keys.STORAGE_FREE, "%.2f".format(java.util.Locale.ROOT, fs.availableBytes / 1e9))
        val mem = ActivityManager.MemoryInfo().also { activity.getMemoryInfo(it) }
        put(Keys.MEMORY_FREE, (mem.availMem / 1_000_000).toString())
        wifiRssi()?.let { put(Keys.WIFI_SIGNAL, it.toString()) }
        ipAddress()?.let { put(Keys.IP_ADDRESS, it) }
        val boot = Instant.now().minusMillis(SystemClock.elapsedRealtime()).truncatedTo(ChronoUnit.MINUTES)
        put(Keys.BOOT_TIME, boot.toString())
    }

    /** Media volume in percent of the maximum. */
    fun volumePercent(): Int {
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        return (audio.getStreamVolume(AudioManager.STREAM_MUSIC) * 100f / max).roundToInt()
    }

    fun setVolumePercent(percent: Int) {
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, (percent.coerceIn(0, 100) * max / 100f).roundToInt(), 0)
    }

    /** The system's own display brightness (0..100), used when the panel sets none. */
    fun systemBrightnessPercent(): Int? = runCatching {
        (Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS) * 100f / 255).roundToInt()
    }.getOrNull()

    private fun wifiRssi(): Int? {
        val caps = connectivity.getNetworkCapabilities(connectivity.activeNetwork) ?: return null
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return null
        val rssi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            (caps.transportInfo as? WifiInfo)?.rssi
        } else {
            @Suppress("DEPRECATION")
            context.applicationContext.getSystemService(WifiManager::class.java).connectionInfo?.rssi
        }
        // -127 is "no signal" in WifiInfo.
        return rssi?.takeIf { it in -126..0 }
    }

    private fun ipAddress(): String? =
        connectivity.getLinkProperties(connectivity.activeNetwork)?.linkAddresses
            ?.map { it.address }
            ?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
            ?.hostAddress

    companion object {
        fun onOff(b: Boolean) = if (b) "ON" else "OFF"
    }
}
