package com.example.gemini.ui.visi

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject
import kotlin.math.abs

/**
 * Shared WebView controller for Visi full-body companion (`file:///android_asset/visi/face.html?mode=full`).
 * Handles deduplicated state sync, throttled gaze updates (~20 Hz), clean pause/resume, and safe destruction.
 */
class VisiCompanionWebView(
    context: Context,
    initialHead: String,
    initialBody: String,
    private val onReady: () -> Unit = {},
    private val onMetricsHeightPx: (Int) -> Unit = {},
    private val onError: (String) -> Unit = {}
) {
    private val tag = "VisiCompanionWebView"
    private val mainHandler = Handler(Looper.getMainLooper())
    private var ready = false
    private var paused = false
    private var destroyed = false

    private var lastHead = initialHead
    private var lastBody = initialBody
    private var lastActivity = "idle"
    private var lastFeelingName = ""
    private var lastGazeX = 0f
    private var lastGazeY = 0f
    private var lastGazeSentAtMs = 0L

    private var pendingHead = initialHead
    private var pendingBody = initialBody
    private var pendingActivity = "idle"
    private var pendingFeeling: VisiCompanionLogic.FeelingResult =
        VisiCompanionLogic.classifyFeeling(null, isStreaming = false, isWorking = false)

    @SuppressLint("SetJavaScriptEnabled")
    val webView: WebView = WebView(context).apply {
        layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        setBackgroundColor(Color.TRANSPARENT)
        setLayerType(WebView.LAYER_TYPE_NONE, null)
        isVerticalScrollBarEnabled = false
        isHorizontalScrollBarEnabled = false
        overScrollMode = View.OVER_SCROLL_NEVER
        isFocusable = false
        isFocusableInTouchMode = false
        isClickable = false
        isLongClickable = false
        settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            cacheMode = WebSettings.LOAD_NO_CACHE
        }
        addJavascriptInterface(Bridge(), "AndroidBridge")
        webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (!destroyed && ready) {
                    pushPendingState(force = true)
                }
            }
        }
        loadUrl(
            "file:///android_asset/visi/face.html?mode=full&head=${VisiCompanionLogic.normalizeHead(initialHead)}&body=${VisiCompanionLogic.normalizeBody(initialBody)}"
        )
    }

    fun applyState(
        head: String,
        body: String,
        activity: String,
        feeling: VisiCompanionLogic.FeelingResult
    ) {
        if (destroyed) return
        pendingHead = VisiCompanionLogic.normalizeHead(head)
        pendingBody = VisiCompanionLogic.normalizeBody(body)
        pendingActivity = activity
        pendingFeeling = feeling
        if (ready) {
            pushPendingState(force = false)
        }
    }

    private fun pushPendingState(force: Boolean) {
        if (destroyed || !ready) return
        val changed = force ||
            pendingHead != lastHead ||
            pendingBody != lastBody ||
            pendingActivity != lastActivity ||
            pendingFeeling.name != lastFeelingName
        if (!changed) return

        lastHead = pendingHead
        lastBody = pendingBody
        lastActivity = pendingActivity
        lastFeelingName = pendingFeeling.name
        val p = pendingFeeling.pad
        val js = "if (window.AuraFace) window.AuraFace.apply({" +
            "head:'$lastHead',body:'$lastBody',activity:'$lastActivity'," +
            "feeling:{pleasure:${p.pleasure},arousal:${p.arousal},dominance:${p.dominance}}" +
            "});"
        eval(js)
    }

    fun updateGaze(x: Float, y: Float) {
        if (destroyed || !ready || paused) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastGazeSentAtMs < 55L) return
        val cx = x.coerceIn(-1f, 1f)
        val cy = y.coerceIn(-1f, 1f)
        if (abs(cx - lastGazeX) < 0.04f && abs(cy - lastGazeY) < 0.04f) return
        lastGazeSentAtMs = now
        lastGazeX = cx
        lastGazeY = cy
        eval("if (window.AuraFace) window.AuraFace.target({x:$cx,y:$cy});")
    }

    fun accent(kind: String) {
        if (destroyed || !ready) return
        val safe = when (kind) {
            "soft-nod", "hard-nod", "shake", "tilt", "glance" -> kind
            else -> return
        }
        eval("if (window.AuraFace) window.AuraFace.accent('$safe');")
    }

    fun pause() {
        if (destroyed || paused) return
        paused = true
        eval("if (window.AuraFace) window.AuraFace.pause();")
        runCatching { webView.onPause() }
    }

    fun resume() {
        if (destroyed || !paused) return
        paused = false
        runCatching { webView.onResume() }
        eval("if (window.AuraFace) window.AuraFace.resume();")
    }

    fun destroy() {
        if (destroyed) return
        destroyed = true
        ready = false
        runCatching {
            webView.evaluateJavascript("if (window.AuraFace) window.AuraFace.pause();", null)
            webView.onPause()
            (webView.parent as? ViewGroup)?.removeView(webView)
            webView.removeJavascriptInterface("AndroidBridge")
            webView.destroy()
        }.onFailure {
            Log.w(tag, "destroy error: ${it.message}")
        }
    }

    private fun eval(js: String) {
        if (destroyed) return
        runOnMain {
            if (!destroyed) {
                runCatching { webView.evaluateJavascript(js, null) }
            }
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block()
        else mainHandler.post(block)
    }

    private inner class Bridge {
        @JavascriptInterface
        fun ready() {
            mainHandler.post {
                if (destroyed) return@post
                ready = true
                pushPendingState(force = true)
                onReady()
            }
        }

        @JavascriptInterface
        fun metrics(json: String) {
            mainHandler.post {
                if (destroyed) return@post
                val h = runCatching { JSONObject(json).optInt("h", 0) }.getOrDefault(0)
                if (h > 40) {
                    val density = webView.resources.displayMetrics.density
                    onMetricsHeightPx((h * density).toInt().coerceAtLeast(80))
                }
            }
        }

        @JavascriptInterface
        fun error(message: String) {
            mainHandler.post {
                Log.w(tag, "AuraFace JS error: $message")
                onError(message)
            }
        }
    }
}
