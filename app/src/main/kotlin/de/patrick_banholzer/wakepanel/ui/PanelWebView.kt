// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.net.http.SslError
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.core.net.toUri
import de.patrick_banholzer.wakepanel.BuildConfig
import de.patrick_banholzer.wakepanel.R

/**
 * The dashboard web view, set up for a long-running wall panel:
 * persistent storage (Home Assistant keeps its tokens in localStorage),
 * automatic retry when the server is unreachable, and recovery when the
 * renderer process dies, which happens on low-memory tablets over days.
 *
 * Text is not scaled with the system font size: Home Assistant lays out its
 * cards in CSS pixels, and only the text grew, so it overflowed its boxes.
 */
class PanelWebView(
    private val context: Context,
    private val onError: (String) -> Unit,
    private val onLoaded: () -> Unit,
) {
    private val handler = Handler(Looper.getMainLooper())

    /**
     * Touch state reported by [PULL_SCRIPT]: a pull to refresh must not start when the
     * touch is inside content scrolled down (Home Assistant scrolls inner elements, not
     * the page) or on a control that takes vertical drags itself (sliders).
     * Declared before [view]: create() registers it with the web view.
     */
    private val touch = TouchBridge()

    var view: WebView = create()
        private set

    var allowInsecureTls = false
    private var url: String? = null
    private var retryDelayMs = RETRY_MIN_MS
    private val retry = Runnable { url?.let { view.loadUrl(it) } }

    /** Whether the last page load failed (the error page shows, not the dashboard). */
    private var failed = false


    init {
        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)
    }

    fun load(url: String, allowInsecureTls: Boolean) {
        this.url = url
        this.allowInsecureTls = allowInsecureTls
        handler.removeCallbacks(retry)
        retryDelayMs = RETRY_MIN_MS
        view.loadUrl(url)
    }

    /**
     * Wrap the dispatch of every ACTION_DOWN: [pageTakesPullDown] then answers from the
     * native scroll state only. SwipeRefreshLayout records the gesture start on the down
     * event only when it is told the page does not take it; the page's own answer
     * (from [PULL_SCRIPT]) arrives a moment later and counts for the moves after it.
     */
    fun dispatchTouchDown(dispatch: () -> Boolean): Boolean {
        touch.pending = true
        touchDown = true
        try {
            return dispatch()
        } finally {
            touchDown = false
        }
    }

    private var touchDown = false

    /** True while a downward drag belongs to the page, not to pull to refresh. */
    fun pageTakesPullDown(): Boolean = when {
        view.canScrollVertically(-1) -> true
        touchDown || !touch.scriptActive -> false
        else -> touch.pending || touch.blocked
    }

    /**
     * Reloads the page. With [clearCache] also drops the HTTP cache and the service
     * worker caches (Home Assistant's frontend files); cookies and localStorage,
     * where the login lives, are kept.
     */
    fun reload(clearCache: Boolean) {
        Log.i(TAG, "reload (clear cache: $clearCache)")
        handler.removeCallbacks(retry)
        handler.removeCallbacks(reloadPage)
        retryDelayMs = RETRY_MIN_MS
        if (!clearCache) {
            reloadPage.run()
            return
        }
        view.clearCache(true)
        touch.awaitingCacheClear = true
        // The script reports back when the caches are gone; reload anyway if it never does.
        handler.postDelayed(reloadPage, CACHE_CLEAR_TIMEOUT_MS)
        view.evaluateJavascript(CLEAR_CACHES_SCRIPT, null)
    }

    private val reloadPage = object : Runnable {
        override fun run() {
            handler.removeCallbacks(this)
            touch.awaitingCacheClear = false
            val current = view.url
            if (failed || current.isNullOrEmpty() || current == "about:blank") url?.let { view.loadUrl(it) } else view.reload()
        }
    }

    fun canGoBack() = view.canGoBack()

    fun goBack() = view.goBack()

    fun persistCookies() = CookieManager.getInstance().flush()

    fun destroy() {
        handler.removeCallbacks(retry)
        view.destroy()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun create(): WebView = WebView(context).apply {
        setBackgroundColor(Color.BLACK)
        settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            allowFileAccess = false
            textZoom = 100
        }
        addJavascriptInterface(touch, BRIDGE)
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
        webViewClient = Client()
    }

    private fun scheduleRetry(reason: String) {
        onError(context.getString(R.string.load_error, url ?: "", reason, retryDelayMs / 1000))
        handler.removeCallbacks(retry)
        handler.postDelayed(retry, retryDelayMs)
        retryDelayMs = (retryDelayMs * 2).coerceAtMost(RETRY_MAX_MS)
    }

    /** Called from page JavaScript on a binder thread; only plain flags cross over. */
    private inner class TouchBridge {
        @Volatile var scriptActive = false
        @Volatile var pending = false
        @Volatile var blocked = false
        @Volatile var awaitingCacheClear = false

        @JavascriptInterface
        fun touchStart(blocked: Boolean) {
            this.blocked = blocked
            pending = false
            scriptActive = true
        }

        @JavascriptInterface
        fun cachesCleared() {
            if (awaitingCacheClear) handler.post(reloadPage)
        }
    }

    private inner class Client : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            // Stay inside the panel for web links; ignore everything else (intent:, tel:, ...).
            val scheme = request.url.scheme
            return scheme != "http" && scheme != "https"
        }

        override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
            failed = false
            touch.scriptActive = false
        }

        override fun onPageFinished(view: WebView, url: String) {
            // Also called after a failed load; only a clean load clears the error.
            if (failed) return
            view.evaluateJavascript(PULL_SCRIPT, null)
            retryDelayMs = RETRY_MIN_MS
            onLoaded()
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (request.isForMainFrame) {
                failed = true
                scheduleRetry(error.description.toString())
            }
        }

        @SuppressLint("WebViewClientOnReceivedSslError")
        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
            val startHost = url?.toUri()?.host
            val errorHost = error.url.toUri().host
            if (allowInsecureTls && startHost != null && startHost == errorHost) {
                handler.proceed()
            } else {
                handler.cancel()
                failed = true
                scheduleRetry(context.getString(R.string.tls_error))
            }
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            Log.w(TAG, "renderer gone (crash=${detail.didCrash()}), recreating web view")
            val parent = view.parent as? ViewGroup
            val index = parent?.indexOfChild(view) ?: -1
            parent?.removeView(view)
            view.destroy()
            this@PanelWebView.view = create()
            if (parent != null) parent.addView(this@PanelWebView.view, index, ViewGroup.LayoutParams(-1, -1))
            url?.let { this@PanelWebView.view.loadUrl(it) }
            return true
        }
    }

    companion object {
        private const val TAG = "WakePanel/Web"
        private const val RETRY_MIN_MS = 5_000L
        private const val RETRY_MAX_MS = 60_000L
        private const val CACHE_CLEAR_TIMEOUT_MS = 3_000L
        private const val BRIDGE = "WakePanelTouch"

        /**
         * Reports on each touch start whether a downward drag belongs to the page:
         * an element on the touch path is scrolled down, or does not allow vertical
         * panning (touch-action), as Home Assistant's sliders do.
         */
        private val PULL_SCRIPT = """
            (function () {
              if (window.__wakepanelPull) return;
              window.__wakepanelPull = true;
              function blocked(e) {
                var path = e.composedPath ? e.composedPath() : [];
                for (var i = 0; i < path.length; i++) {
                  var el = path[i];
                  if (!(el instanceof Element)) continue;
                  if (el.scrollTop > 0) return true;
                  var ta = getComputedStyle(el).touchAction;
                  if (ta && ta !== 'auto' && ta !== 'manipulation' && ta.indexOf('pan-y') < 0 && ta.indexOf('pan-down') < 0) return true;
                }
                var s = document.scrollingElement;
                return !!(s && s.scrollTop > 0);
              }
              window.addEventListener('touchstart', function (e) {
                $BRIDGE.touchStart(blocked(e));
              }, { capture: true, passive: true });
            })();
        """.trimIndent()

        private val CLEAR_CACHES_SCRIPT = """
            (async function () {
              try {
                if (window.caches) for (const k of await caches.keys()) await caches.delete(k);
                if (navigator.serviceWorker) for (const r of await navigator.serviceWorker.getRegistrations()) await r.unregister();
              } catch (e) {}
              $BRIDGE.cachesCleared();
            })();
        """.trimIndent()
    }
}
