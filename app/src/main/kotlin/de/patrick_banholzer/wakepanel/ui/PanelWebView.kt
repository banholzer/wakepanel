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
 */
class PanelWebView(
    private val context: Context,
    private val onError: (String) -> Unit,
    private val onLoaded: () -> Unit,
) {
    var view: WebView = create()
        private set

    var allowInsecureTls = false
    private var url: String? = null
    private val handler = Handler(Looper.getMainLooper())
    private var retryDelayMs = RETRY_MIN_MS
    private val retry = Runnable { url?.let { view.loadUrl(it) } }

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
        }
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

    private inner class Client : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            // Stay inside the panel for web links; ignore everything else (intent:, tel:, ...).
            val scheme = request.url.scheme
            return scheme != "http" && scheme != "https"
        }

        private var failed = false

        override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
            failed = false
        }

        override fun onPageFinished(view: WebView, url: String) {
            // Also called after a failed load; only a clean load clears the error.
            if (failed) return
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
    }
}
