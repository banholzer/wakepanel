// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.update

import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.core.content.edit
import androidx.core.content.pm.PackageInfoCompat
import de.patrick_banholzer.wakepanel.BuildConfig
import de.patrick_banholzer.wakepanel.power.DisplayState
import de.patrick_banholzer.wakepanel.power.EventSource
import de.patrick_banholzer.wakepanel.power.PanelHub
import de.patrick_banholzer.wakepanel.settings.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** What the updater is doing, for the settings screen. */
sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data class UpToDate(val versionName: String) : UpdateState

    /**
     * Found and downloaded, but not installed automatically: automatic installs are off,
     * or Android would ask. The panel asks whoever is in front of it ([Updater.installPending]).
     */
    data class Available(val versionName: String, val versionCode: Long) : UpdateState
    data class Installing(val versionName: String) : UpdateState

    /** Without device owner rights Android asks the user to confirm the install. */
    data class WaitingForConfirmation(val versionName: String) : UpdateState
    data class Failed(val reason: String) : UpdateState
}

/**
 * Self-update from an update source the user sets (a directory with
 * `version.properties` and the APK, see [UpdateManifest]). As device owner the
 * install is silent; otherwise Android shows its confirmation dialog.
 *
 * After the install Android restarts nothing by itself: the process is killed,
 * and [de.patrick_banholzer.wakepanel.kiosk.BootReceiver] brings the panel back on
 * MY_PACKAGE_REPLACED.
 */
class Updater(
    private val context: Context,
    private val settings: SettingsRepository,
    private val hub: PanelHub,
    private val scope: CoroutineScope,
) {
    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state.asStateFlow()
    private val running = Mutex()
    private var lastCheckMs: Long? = null

    /** The last update found and verified but not installed yet. */
    @Volatile private var pending: Pair<UpdateManifest, File>? = null

    /** Sessions this app abandoned itself; their ABORTED result is not a failure. */
    private val abandoned = mutableSetOf<Int>()

    val installedVersionCode: Long = installedPackage().let { PackageInfoCompat.getLongVersionCode(it) }

    /** Starts the automatic checks; does nothing in builds without self-update. */
    fun start() {
        if (!BuildConfig.SELF_UPDATE) return
        scope.launch {
            while (true) {
                delay(POLL_MS)
                val s = settings.current
                val due = UpdatePolicy.automaticCheckDue(
                    nowMs = SystemClock.elapsedRealtime(),
                    lastCheckMs = lastCheckMs,
                    intervalMs = s.updateIntervalMin * 60_000L,
                    displayAsleep = hub.displayState.value == DisplayState.ASLEEP,
                    whileAwake = s.updateWhileAwake,
                    enabled = s.autoUpdate && s.updateUrl.isNotBlank(),
                )
                if (due) check(manual = false)
            }
        }
    }

    /** Checks the update source now and installs a newer version. */
    fun checkNow() {
        if (!BuildConfig.SELF_UPDATE) return
        scope.launch { check(manual = true) }
    }

    /** Installs the update the panel offered ([UpdateState.Available]), with Android's dialog if it wants one. */
    fun installPending() {
        if (!BuildConfig.SELF_UPDATE) return
        scope.launch {
            val p = pending?.takeIf { it.second.isFile }
            if (p == null) check(manual = true) else install(p.first, p.second, automatic = false)
        }
    }

    /** Whether an update can install without Android asking (see [mayInstallSilently]). */
    val canInstallSilently: Boolean get() = mayInstallSilently()

    /** Whether the panel can come back by itself after an update: device owner, or "Display over other apps". */
    val canRelaunchAfterUpdate: Boolean get() = isDeviceOwner() || android.provider.Settings.canDrawOverlays(context)

    private suspend fun check(manual: Boolean) {
        if (!running.tryLock()) return
        try {
            lastCheckMs = SystemClock.elapsedRealtime()
            val source = settings.load().updateUrl
            if (source.isBlank()) {
                _state.value = UpdateState.Failed("no update URL")
                return
            }
            _state.value = UpdateState.Checking
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val manifestUrl = UpdateManifest.manifestUrl(source)
                    val manifest = UpdateManifest.parse(String(download(manifestUrl, MAX_MANIFEST_BYTES), Charsets.UTF_8))
                    manifest.movedFrom(source)?.let { moved ->
                        // Takes effect with the next check; this one finishes from the old source.
                        settings.update { it.copy(updateUrl = moved) }
                        hub.log(EventSource.SYSTEM, "update: source moved to $moved")
                    }
                    verifiedApk(manifest, manifestUrl)?.let { manifest to it }
                }
            }
            result.fold(
                onSuccess = { found ->
                    if (found == null) {
                        pending = null
                        _state.value = UpdateState.UpToDate(BuildConfig.VERSION_NAME)
                        if (manual) hub.log(EventSource.SYSTEM, "update: up to date")
                    } else {
                        pending = found
                        val action = UpdatePolicy.actionWhenFound(
                            manual = manual,
                            autoInstall = settings.current.autoInstall,
                            silentPossible = mayInstallSilently(),
                        )
                        if (action == UpdatePolicy.FoundAction.INSTALL) {
                            install(found.first, found.second, automatic = !manual)
                        } else {
                            _state.value = UpdateState.Available(found.first.versionName, found.first.versionCode)
                            hub.log(EventSource.SYSTEM, "update: ${found.first.versionName} available, asking")
                        }
                    }
                },
                onFailure = { fail(it.message ?: it.javaClass.simpleName) },
            )
        } finally {
            running.unlock()
        }
    }

    /** Downloads and verifies the APK the manifest offers, or returns null when it is not newer. */
    private fun verifiedApk(manifest: UpdateManifest, manifestUrl: String): File? {
        if (!manifest.isUpdateFor(context.packageName, installedVersionCode)) return null
        // Offered already and not installed yet: no need to download it again at every check.
        pending?.let { (m, f) -> if (m == manifest && f.isFile) return f }

        val apk = File(context.cacheDir, "update.apk")
        val digest = MessageDigest.getInstance("SHA-256")
        open(manifest.apkUrl(manifestUrl)).let { conn ->
            try {
                conn.inputStream.use { input ->
                    apk.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        var total = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            total += n
                            if (total > MAX_APK_BYTES) throw IOException("APK larger than ${MAX_APK_BYTES / 1_000_000} MB")
                            digest.update(buf, 0, n)
                            out.write(buf, 0, n)
                        }
                    }
                }
            } finally {
                conn.disconnect()
            }
        }
        val sha = digest.digest().joinToString("") { "%02x".format(it) }
        if (sha != manifest.sha256) {
            apk.delete()
            throw IOException("SHA-256 mismatch")
        }
        // Package name and version are checked again on the file itself; the
        // signature is checked by Android on install.
        @Suppress("DEPRECATION")
        val info: PackageInfo = context.packageManager.getPackageArchiveInfo(apk.path, 0)
            ?: throw IOException("not an APK")
        if (info.packageName != context.packageName) throw IOException("APK is for ${info.packageName}")
        if (PackageInfoCompat.getLongVersionCode(info) != manifest.versionCode) throw IOException("APK version does not match $UPDATE_FILE")
        return apk
    }

    /**
     * Whether an install can go through without a dialog: as device owner, or on
     * Android 12+ through UPDATE_PACKAGES_WITHOUT_USER_ACTION when this app updates
     * itself and may install packages ("Install unknown apps"). Whether Android
     * agrees is only known after trying: an automatic install that would need a
     * dialog is abandoned (see [onInstallResult]).
     */
    private fun mayInstallSilently(): Boolean =
        isDeviceOwner() || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && context.packageManager.canRequestPackageInstalls())

    /** Who installed the running version, for the settings screen. */
    val installerOfRecord: String? get() = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            context.packageManager.getInstallSourceInfo(context.packageName).installingPackageName
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getInstallerPackageName(context.packageName)
        }
    }.getOrNull()

    private fun install(manifest: UpdateManifest, apk: File, automatic: Boolean) {
        _state.value = UpdateState.Installing(manifest.versionName)
        hub.log(EventSource.SYSTEM, "update: installing ${manifest.versionName} (${manifest.versionCode})")
        try {
            val installer = context.packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                setAppPackageName(context.packageName)
                setSize(apk.length())
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                }
            }
            val id = installer.createSession(params)
            // The install kills this process; BootReceiver reads this to bring the panel back.
            rememberRelaunch(context, asleep = hub.displayState.value == DisplayState.ASLEEP)
            installer.openSession(id).use { session ->
                session.openWrite("wakepanel.apk", 0, apk.length()).use { out ->
                    apk.inputStream().use { it.copyTo(out) }
                    session.fsync(out)
                }
                val intent = Intent(context, UpdateResultReceiver::class.java)
                    .putExtra(UpdateResultReceiver.EXTRA_VERSION_NAME, manifest.versionName)
                    .putExtra(UpdateResultReceiver.EXTRA_AUTOMATIC, automatic)
                // Mutable: the installer adds the status extras.
                val pending = PendingIntent.getBroadcast(
                    context, id, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
                )
                session.commit(pending.intentSender)
            }
        } catch (e: IOException) {
            fail("install: ${e.message}")
        } catch (e: SecurityException) {
            fail("install not allowed: ${e.message}")
        }
    }

    /** Called by [UpdateResultReceiver]. */
    internal fun onInstallResult(status: Int, message: String?, versionName: String, confirm: Intent?, automatic: Boolean, sessionId: Int) {
        if (abandoned.remove(sessionId)) return
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> if (automatic) {
                // Nobody asked for a dialog (the panel may be dark): drop the session and
                // report the update; "Check and install now" installs it with the dialog.
                abandoned += sessionId
                runCatching { context.packageManager.packageInstaller.abandonSession(sessionId) }
                consumeRelaunch(context)
                _state.value = UpdateState.Available(versionName, pending?.first?.versionCode ?: 0L)
                hub.log(EventSource.SYSTEM, "update: $versionName needs a confirmation (installer: ${installerOfRecord ?: "adb"})")
            } else {
                _state.value = UpdateState.WaitingForConfirmation(versionName)
                confirm?.let { context.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }
            // On success the process is usually killed before this arrives.
            PackageInstaller.STATUS_SUCCESS -> hub.log(EventSource.SYSTEM, "update: installed $versionName")
            else -> {
                consumeRelaunch(context)
                fail("install failed ($status): ${message ?: "-"}")
            }
        }
    }

    private fun fail(reason: String) {
        Log.w(TAG, "update failed: $reason")
        hub.log(EventSource.SYSTEM, "update failed: $reason")
        _state.value = UpdateState.Failed(reason)
    }

    private fun open(url: String): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = TIMEOUT_MS
        conn.readTimeout = TIMEOUT_MS
        conn.useCaches = false
        val code = conn.responseCode
        if (code != HttpURLConnection.HTTP_OK) {
            conn.disconnect()
            throw IOException("HTTP $code for $url")
        }
        return conn
    }

    private fun download(url: String, maxBytes: Int): ByteArray {
        val conn = open(url)
        try {
            conn.inputStream.use { input ->
                val bytes = input.readNBytesCompat(maxBytes + 1)
                if (bytes.size > maxBytes) throw IOException("$url too large")
                return bytes
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun java.io.InputStream.readNBytesCompat(limit: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(4096)
        while (out.size() < limit) {
            val n = read(buf, 0, minOf(buf.size, limit - out.size()))
            if (n < 0) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun isDeviceOwner(): Boolean =
        context.getSystemService(DevicePolicyManager::class.java).isDeviceOwnerApp(context.packageName)

    private fun installedPackage(): PackageInfo = context.packageManager.getPackageInfo(context.packageName, 0)

    companion object {
        private const val PREFS = "self_update"
        private const val KEY_RELAUNCH_AT = "relaunch_at"
        private const val KEY_ASLEEP = "asleep"
        private const val RELAUNCH_VALID_MS = 10 * 60 * 1000L

        private fun rememberRelaunch(context: Context, asleep: Boolean) {
            // Synchronous: the install kills the process right after.
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit(commit = true) {
                putLong(KEY_RELAUNCH_AT, System.currentTimeMillis())
                putBoolean(KEY_ASLEEP, asleep)
            }
        }

        /**
         * After a self-update: null if this was not one (or too long ago), else whether
         * the display was off, so the panel can come back dark. Clears the note.
         */
        fun consumeRelaunch(context: Context): Boolean? {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val at = prefs.getLong(KEY_RELAUNCH_AT, 0L)
            val asleep = prefs.getBoolean(KEY_ASLEEP, false)
            prefs.edit { clear() }
            return if (at > 0 && System.currentTimeMillis() - at in 0..RELAUNCH_VALID_MS) asleep else null
        }

        private const val TAG = "WakePanel/Update"
        private const val UPDATE_FILE = UpdateManifest.FILE_NAME
        private const val POLL_MS = 60_000L
        private const val TIMEOUT_MS = 15_000
        private const val MAX_MANIFEST_BYTES = 16 * 1024
        private const val MAX_APK_BYTES = 200_000_000L
    }
}
