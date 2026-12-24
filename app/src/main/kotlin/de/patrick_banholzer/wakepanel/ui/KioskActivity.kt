// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.webkit.PermissionRequest
import android.graphics.drawable.GradientDrawable
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.isVisible
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import de.patrick_banholzer.wakepanel.R
import de.patrick_banholzer.wakepanel.WakePanelApp
import de.patrick_banholzer.wakepanel.power.DisplayState
import de.patrick_banholzer.wakepanel.power.EventSource
import de.patrick_banholzer.wakepanel.power.PanelCommand
import de.patrick_banholzer.wakepanel.power.Popup
import de.patrick_banholzer.wakepanel.power.ScreenPower
import de.patrick_banholzer.wakepanel.kiosk.AdminReceiver
import de.patrick_banholzer.wakepanel.settings.ScreenOffMethod
import android.app.admin.DevicePolicyManager
import de.patrick_banholzer.wakepanel.sensing.SensorService
import de.patrick_banholzer.wakepanel.settings.PanelSettings
import de.patrick_banholzer.wakepanel.update.UpdateState
import de.patrick_banholzer.wakepanel.voice.Voice
import de.patrick_banholzer.wakepanel.voice.VoicePhase
import de.patrick_banholzer.wakepanel.voice.VoiceUi
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch

/**
 * The panel: a full-screen web view of the dashboard, a black overlay for the
 * dimmed state, the hidden corner gesture into the settings, and pull to
 * refresh (a second pull soon after also clears the cache). When an update
 * waits for a confirmation, the panel asks while its display is on.
 *
 * The window keeps the screen on while visible, so Android never times out or
 * dims it on its own; the idle timer in [de.patrick_banholzer.wakepanel.power.WakeController]
 * decides instead.
 */
class KioskActivity : ComponentActivity() {
    private val app get() = application as WakePanelApp
    private lateinit var root: FrameLayout
    private lateinit var web: PanelWebView
    private lateinit var swipe: SwipeRefreshLayout
    private var lastPullMs = 0L
    private val stopSpinner = Runnable { swipe.isRefreshing = false }
    private lateinit var overlay: View
    private lateinit var message: TextView
    private val cornerTaps = CornerTapDetector()
    private var loadedUrl: String? = null
    private var settingsLaunchedForSetup = false
    private var updatePrompt: AlertDialog? = null
    /** The update version someone answered "Later" to; asked again for the next one. */
    private var updatePostponedFor = 0L

    private lateinit var micButton: ImageView
    private lateinit var voiceBubble: TextView
    private val hideBubble = Runnable { voiceBubble.visibility = View.GONE }

    private val micPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            // Restart so the service also runs as microphone-type foreground service.
            SensorService.stop(this)
            SensorService.start(this)
        }
    }

    /** The page's request for the microphone while Android asks the user. */
    private var pendingMicRequest: PermissionRequest? = null
    private val popupMicPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        pendingMicRequest?.let(::answerMicrophoneRequest)
        pendingMicRequest = null
    }

    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            // Restart so the service runs as camera-type foreground service.
            SensorService.stop(this)
            SensorService.start(this)
        }
    }

    // The overlay swallows touches on purpose (see below); it has no click to perform.
    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        root = FrameLayout(this)
        web = PanelWebView(
            this,
            onError = { showMessage(it); stopRefreshing() },
            onLoaded = { hideMessage(); stopRefreshing() },
            onCamera = ::onCamera,
            onMicrophoneRequest = ::onMicrophoneRequest,
        )
        // The web view sits in its own holder: it is replaced there when its renderer
        // dies, and SwipeRefreshLayout keeps a reference to its one child.
        val webHolder = FrameLayout(this)
        webHolder.addView(web.view, FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        swipe = SwipeRefreshLayout(this).apply {
            addView(webHolder, FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
            setOnChildScrollUpCallback { _, _ -> web.pageTakesPullDown() }
            setOnRefreshListener(::onPull)
        }
        root.addView(swipe, FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        message = TextView(this).apply {
            setTextColor(Color.WHITE)
            setBackgroundColor(0xCC000000.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setPadding(48, 32, 48, 32)
            visibility = View.GONE
        }
        root.addView(message, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER,
        ))
        voiceBubble = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setPadding(dp(24), dp(14), dp(24), dp(14))
            background = GradientDrawable().apply {
                cornerRadius = dp(28).toFloat()
                setColor(0xE0202020.toInt())
            }
            maxWidth = dp(720)
            visibility = View.GONE
        }
        root.addView(voiceBubble, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
        ).apply { bottomMargin = dp(32) })
        micButton = ImageView(this).apply {
            setImageResource(R.drawable.ic_mic)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(16), dp(16), dp(16), dp(16))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(MIC_IDLE)
            }
            contentDescription = getString(R.string.voice_talk)
            visibility = View.GONE
            setOnClickListener { Voice.satellite?.talk() }
        }
        root.addView(micButton, FrameLayout.LayoutParams(dp(72), dp(72), Gravity.BOTTOM or Gravity.START).apply {
            leftMargin = dp(24)
            bottomMargin = dp(24)
        })
        overlay = View(this).apply {
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
            contentDescription = getString(R.string.overlay_description)
            // Swallow the waking touch so it does not press a button on the dashboard.
            setOnTouchListener { _, _ -> true }
        }
        root.addView(overlay, FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        setContentView(root)
        hideSystemBars()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (web.canGoBack()) {
                    web.goBack()
                } else if (!app.settingsRepository.current.kioskLock) {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                    isEnabled = true
                }
            }
        })

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(app.settingsRepository.settings.filterNotNull(), app.hub.displayState) { s, d -> s to d }
                    .collect { (s, d) -> render(s, d) }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(Voice.ui, app.settingsRepository.settings.filterNotNull()) { v, s -> v to s }
                    .collect { (v, s) -> renderVoice(v, s) }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(app.updater.state, app.hub.displayState) { u, d -> u to d }
                    .collect { (u, d) -> renderUpdatePrompt(u, d) }
            }
        }
        lifecycleScope.launch {
            // Only while visible: the display is on first, then the camera connects.
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                app.hub.popup.collect(::renderPopup)
            }
        }
        lifecycleScope.launch {
            app.settingsRepository.settings.filterNotNull().collect {
                // Leave lock task before the allowlist is cleared: Android ends a locked
                // task whose package loses its allowlisting, and the panel would close.
                if (!it.kioskLock) app.kiosk.leave(this@KioskActivity)
                app.kiosk.apply(it)
            }
        }
        lifecycleScope.launch {
            // Also while stopped (display off by device admin): the reload shows when it wakes.
            app.hub.commands.collect(::onCommand)
        }
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        when (intent?.action) {
            ACTION_EXIT -> {
                // The activity is exported (launcher): another app could send this action.
                // Only the settings, in this process, know the token.
                if (intent.getStringExtra(EXTRA_EXIT_TOKEN) != exitToken) {
                    app.hub.log(EventSource.SYSTEM, "exit refused: request from outside the app")
                    return
                }
                app.kiosk.suspend(this, app.settingsRepository.current)
                SensorService.stop(this)
                finishAndRemoveTask()
            }
            ACTION_RELOAD -> reloadDashboard()
        }
    }

    private fun reloadDashboard() {
        loadedUrl = null
        app.settingsRepository.settings.value?.let { render(it, app.hub.displayState.value) }
    }

    private fun onCommand(command: PanelCommand) {
        when (command) {
            PanelCommand.RELOAD -> reloadDashboard()
        }
    }

    override fun onStart() {
        super.onStart()
        if (isFinishing) return
        SensorService.start(this)
        val s = app.settingsRepository.current
        if (s.cameraWanted && ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            cameraPermission.launch(Manifest.permission.CAMERA)
        } else if (s.voiceEnabled && ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    override fun onResume() {
        super.onResume()
        maybeAskForDeviceAdmin()
        hideSystemBars()
        app.settingsRepository.settings.value?.let { app.kiosk.enterIfWanted(this, it) }
    }

    override fun onStop() {
        super.onStop()
        dismissUpdatePrompt()
        web.persistCookies()
        // The web view keeps running: no onPause(), so the dashboard stays live while dark.
    }

    override fun onDestroy() {
        web.destroy()
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            // A gesture that starts on the dark panel only wakes it; it must not reach the
            // dashboard (it would switch a light). Decide before waking: waking hides the
            // overlay synchronously.
            swallowGesture = app.hub.displayState.value == DisplayState.ASLEEP
            app.hub.onUserActivity()
            val corner = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, CORNER_DP, resources.displayMetrics)
            if (cornerTaps.onTap(ev.x, ev.y, root.width, root.height, corner, SystemClock.elapsedRealtime())) {
                startActivity(Intent(this, SettingsActivity::class.java))
            }
        }
        if (swallowGesture) {
            if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) swallowGesture = false
            return true
        }
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) return web.dispatchTouchDown { super.dispatchTouchEvent(ev) }
        return super.dispatchTouchEvent(ev)
    }

    private var swallowGesture = false

    private fun render(s: PanelSettings, display: DisplayState) {
        if (s.startUrl.isBlank()) {
            if (!settingsLaunchedForSetup) {
                settingsLaunchedForSetup = true
                startActivity(Intent(this, SettingsActivity::class.java))
            }
        } else if (s.startUrl != loadedUrl) {
            loadedUrl = s.startUrl
            web.load(s.startUrl, s.allowInsecureTlsForStartHost)
        } else {
            web.allowInsecureTls = s.allowInsecureTlsForStartHost
        }

        swipe.isEnabled = s.pullToRefresh

        val asleep = display == DisplayState.ASLEEP
        overlay.visibility = if (asleep) View.VISIBLE else View.GONE
        val lp = window.attributes
        lp.screenBrightness = when {
            asleep -> WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_OFF
            s.brightnessPercent in 1..100 -> s.brightnessPercent / 100f
            else -> WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        }
        window.attributes = lp
    }

    private fun renderVoice(v: VoiceUi, s: PanelSettings) {
        val connected = v.phase != VoicePhase.OFFLINE
        micButton.visibility = if (s.voiceEnabled && s.voiceButton && connected) View.VISIBLE else View.GONE
        (micButton.background as GradientDrawable).setColor(if (v.phase == VoicePhase.LISTENING) MIC_LISTENING else MIC_IDLE)
        val text = when {
            v.error != null && v.phase == VoicePhase.READY -> voiceError(v.error)
            v.phase == VoicePhase.LISTENING -> getString(R.string.voice_listening)
            v.phase == VoicePhase.THINKING -> v.heard?.let { "„$it“" } ?: getString(R.string.voice_thinking)
            v.phase == VoicePhase.SPEAKING -> v.answer ?: v.heard?.let { "„$it“" }
            v.phase == VoicePhase.READY -> v.answer
            else -> null
        }
        voiceBubble.removeCallbacks(hideBubble)
        if (!s.voiceEnabled || text.isNullOrBlank()) {
            voiceBubble.visibility = View.GONE
            return
        }
        voiceBubble.text = text
        voiceBubble.visibility = View.VISIBLE
        // The answer stays a moment after it was spoken, then the dashboard is clear again.
        if (v.phase == VoicePhase.READY) voiceBubble.postDelayed(hideBubble, BUBBLE_AFTER_MS)
    }

    /** The popup the web view was last told about. */
    private var shownPopup: Popup? = null

    private fun renderPopup(popup: Popup?) {
        if (popup?.id == shownPopup?.id) return
        shownPopup = popup
        if (popup != null) web.openCamera(popup) else web.closeCamera()
    }

    private fun onCamera(id: Int, result: PanelWebView.CameraResult) {
        val problem = when (result) {
            PanelWebView.CameraResult.OPENED -> return
            PanelWebView.CameraResult.CLOSED -> null
            PanelWebView.CameraResult.NO_PAGE -> "the page is not a connected Home Assistant"
            PanelWebView.CameraResult.NO_ENTITY -> "Home Assistant has no such entity"
        }
        problem?.let { app.hub.log(EventSource.SYSTEM, "popup: cannot show the camera, $it") }
        app.hub.closePopup(id)
    }

    /** The talk button in the camera dialog. Without a popup the page never gets the microphone. */
    private fun onMicrophoneRequest(request: PermissionRequest) {
        if (app.hub.popup.value != null && !hasMicPermission()) {
            pendingMicRequest?.deny()
            pendingMicRequest = request
            popupMicPermission.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            answerMicrophoneRequest(request)
        }
    }

    private fun answerMicrophoneRequest(request: PermissionRequest) {
        if (app.hub.popup.value == null || !hasMicPermission()) {
            app.hub.log(EventSource.SYSTEM, "popup: microphone refused")
            request.deny()
            return
        }
        app.hub.onPopupMicrophone()
        request.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
    }

    private fun hasMicPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun voiceError(code: String): String = when (code) {
        "offline" -> getString(R.string.voice_offline)
        "pipeline" -> getString(R.string.voice_pipeline_failed)
        "microphone" -> getString(R.string.voice_no_microphone)
        else -> getString(R.string.voice_error, code)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun renderUpdatePrompt(u: UpdateState, display: DisplayState) {
        val offer = u as? UpdateState.Available
        when {
            // Gone dark, or the update went on (installing, failed): stop asking. A check
            // repeating in the background (Checking) leaves an open question open.
            display == DisplayState.ASLEEP || (offer == null && u !is UpdateState.Checking) -> dismissUpdatePrompt()
            offer != null && offer.versionCode != updatePostponedFor && updatePrompt == null -> showUpdatePrompt(offer)
        }
    }

    /**
     * "Automatic" turns the display really off only with device admin; without it the
     * panel just goes dark, which is easy to miss. Ask once per start, while awake.
     */
    private fun maybeAskForDeviceAdmin() {
        val s = app.settingsRepository.settings.value ?: return
        if (adminAsked || s.screenOffMethod != ScreenOffMethod.AUTO || ScreenPower(this).isAdminActive()) return
        if (app.hub.displayState.value != DisplayState.AWAKE || updatePrompt != null) return
        adminAsked = true
        AlertDialog.Builder(this)
            .setTitle(R.string.admin_prompt_title)
            .setMessage(R.string.admin_prompt_message)
            .setPositiveButton(R.string.action_enable_admin) { _, _ ->
                startActivity(
                    Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN)
                        .putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, AdminReceiver.component(this))
                        .putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION, getString(R.string.admin_description)),
                )
            }
            .setNeutralButton(R.string.action_only_dim) { _, _ ->
                lifecycleScope.launch { app.settingsRepository.update { it.copy(screenOffMethod = ScreenOffMethod.DIM) } }
            }
            .setNegativeButton(R.string.action_later, null)
            .show()
        app.hub.onUserActivity()
    }

    private fun showUpdatePrompt(offer: UpdateState.Available) {
        val updater = app.updater
        // Ask about permissions only where automatic installs are wanted but cannot work.
        val missingPermissions = app.settingsRepository.current.autoInstall &&
            !(updater.canInstallSilently && updater.canRelaunchAfterUpdate)
        val text = getString(R.string.update_prompt_message, offer.versionName) +
            if (missingPermissions) "\n\n" + getString(R.string.update_prompt_permissions) else ""
        val postpone = { updatePostponedFor = offer.versionCode }
        updatePrompt = AlertDialog.Builder(this)
            .setTitle(R.string.update_prompt_title)
            .setMessage(text)
            .setPositiveButton(R.string.action_install_now) { _, _ -> updater.installPending() }
            .setNegativeButton(R.string.action_later) { _, _ -> postpone() }
            .apply {
                if (missingPermissions) {
                    setNeutralButton(R.string.action_open_settings) { _, _ ->
                        startActivity(
                            Intent(this@KioskActivity, SettingsActivity::class.java)
                                .putExtra(SettingsActivity.EXTRA_TAB, SettingsTab.SYSTEM.name),
                        )
                    }
                }
            }
            .setOnCancelListener { postpone() }
            .setOnDismissListener { updatePrompt = null }
            .show()
        // Touches on the dialog do not pass the panel's idle timer; give the reader time.
        app.hub.onUserActivity()
    }

    private fun dismissUpdatePrompt() {
        updatePrompt?.dismiss()
        updatePrompt = null
    }

    private fun onPull() {
        val now = SystemClock.elapsedRealtime()
        val clearCache = lastPullMs != 0L && now - lastPullMs < HARD_RELOAD_WINDOW_MS
        // A third pull starts over with a plain reload.
        lastPullMs = if (clearCache) 0L else now
        if (clearCache) Toast.makeText(this, R.string.cache_cleared, Toast.LENGTH_SHORT).show()
        swipe.removeCallbacks(stopSpinner)
        swipe.postDelayed(stopSpinner, SPINNER_MAX_MS)
        web.reload(clearCache)
    }

    private fun stopRefreshing() {
        swipe.removeCallbacks(stopSpinner)
        swipe.isRefreshing = false
    }

    private fun showMessage(text: String) {
        message.text = text
        message.visibility = View.VISIBLE
    }

    private fun hideMessage() {
        message.visibility = View.GONE
    }

    private fun hideSystemBars() {
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    /** Test and debug hook: whether the black overlay is showing. */
    val isDimmed: Boolean get() = overlay.isVisible

    companion object {
        /** Asked about device admin in this process already. */
        private var adminAsked = false
        private const val ACTION_EXIT = "de.patrick_banholzer.wakepanel.EXIT"
        private const val EXTRA_EXIT_TOKEN = "exit_token"

        /** Made up per process; an exit request without it is ignored (see [handleIntent]). */
        private val exitToken: String = java.util.UUID.randomUUID().toString()

        /** Leaves the kiosk and closes the panel; for the settings' exit button (behind the PIN). */
        fun exitIntent(context: Context): Intent =
            Intent(context, KioskActivity::class.java)
                .setAction(ACTION_EXIT)
                .putExtra(EXTRA_EXIT_TOKEN, exitToken)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
        const val ACTION_RELOAD = "de.patrick_banholzer.wakepanel.RELOAD"
        private const val CORNER_DP = 72f
        private const val HARD_RELOAD_WINDOW_MS = 10_000L
        private const val SPINNER_MAX_MS = 20_000L
        private const val BUBBLE_AFTER_MS = 6_000L
        private const val MIC_IDLE = 0xB0303030.toInt()
        private const val MIC_LISTENING = 0xF0D0342C.toInt()
    }
}
