package com.example.gemini.ui.voice

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.example.gemini.data.live.AuraLiveVoiceManager
import com.example.gemini.data.live.VoiceDiagnostics
import com.example.gemini.data.live.VoiceFeatureFlags
import org.json.JSONObject
import kotlin.math.hypot

/**
 * Pure JVM-testable mapper from normalized ink coordinates (0..1000, top-left origin)
 * to visi gaze targets (-1..1, +x viewer's right, +y up).
 */
object PetGazeMapper {
    const val DEFAULT_PET_CX_NORM = 900f
    const val DEFAULT_PET_CY_NORM = 920f

    data class GazePoint(val x: Float, val y: Float)

    fun mapInkToGaze(
        inkXNorm: Float?,
        inkYNorm: Float?,
        petCxNorm: Float = DEFAULT_PET_CX_NORM,
        petCyNorm: Float = DEFAULT_PET_CY_NORM
    ): GazePoint? {
        if (inkXNorm == null || inkYNorm == null) return null
        val dx = inkXNorm - petCxNorm
        // Screen Y grows downward; visi +Y looks upward.
        val dy = -(inkYNorm - petCyNorm)
        val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()
        if (dist < 1e-3f) return GazePoint(0f, 0f)
        val scale = (dist / 650f).coerceIn(0.25f, 1.0f)
        val nx = ((dx / dist) * scale).coerceIn(-1f, 1f)
        val ny = ((dy / dist) * scale).coerceIn(-1f, 1f)
        return GazePoint(nx, ny)
    }

    fun phaseToActivity(phase: AuraLiveVoiceManager.Phase): String = when (phase) {
        AuraLiveVoiceManager.Phase.LISTENING -> "listening"
        AuraLiveVoiceManager.Phase.THINKING -> "thinking"
        AuraLiveVoiceManager.Phase.SPEAKING -> "speaking"
        AuraLiveVoiceManager.Phase.WORKING -> "working"
        else -> "idle"
    }
}

/**
 * Opt-in visi pet companion overlay for Phase 2C (PRD FR-14).
 *
 * Separate small bottom-right non-touchable WebView window modelled on `AuraOrbView`.
 * Default flag `vf_pet_companion` is OFF -> zero WebView allocated, zero JS loaded.
 * Any WebView/WebGL failure removes the window silently and leaves voice + ink unaffected.
 */
object PetCompanionOverlay {
    private const val TAG = "PetCompanionOverlay"
    private const val PET_WIDTH_DP = 120f
    private const val GAZE_RELEASE_DELAY_MS = 1_200L
    private const val VOICE_LEVEL_MIN_GAP_MS = 50L // ~20 Hz max
    private const val DEFAULT_HEAD = "capsule"
    private const val DEFAULT_BODY = "slight"

    private val ALLOWED_ACCENTS = setOf("soft-nod", "hard-nod", "shake", "tilt", "glance")

    private val mainHandler = Handler(Looper.getMainLooper())
    private var windowManager: WindowManager? = null
    private var webView: WebView? = null
    private var windowParams: WindowManager.LayoutParams? = null
    private var pageReady = false
    private var isPaused = false
    private var lastActivity = ""
    private var lastLevelSentAtMs = 0L
    private var releaseGazeRunnable: Runnable? = null

    fun isVisible(): Boolean {
        val wv = webView ?: return false
        return wv.windowToken != null && wv.visibility == View.VISIBLE
    }

    fun setVisibleForCapture(visible: Boolean) {
        runOnMain {
            webView?.visibility = if (visible) View.VISIBLE else View.INVISIBLE
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun syncVisibility(
        context: Context,
        sharingActive: Boolean,
        sessionLive: Boolean,
        highRiskConfirmActive: Boolean,
        auraChatForeground: Boolean
    ) {
        val shouldShow = VoiceFeatureFlags.petCompanion.value &&
            sessionLive &&
            sharingActive &&
            !highRiskConfirmActive &&
            !auraChatForeground &&
            Settings.canDrawOverlays(context.applicationContext)

        if (!shouldShow) {
            hideAndDestroy()
            return
        }
        val app = context.applicationContext
        runOnMain {
            if (webView == null) {
                createAndAttach(app)
            }
        }
    }

    fun syncPhase(phase: AuraLiveVoiceManager.Phase) {
        if (!VoiceFeatureFlags.petCompanion.value) return
        val activity = PetGazeMapper.phaseToActivity(phase)
        runOnMain {
            val wv = webView ?: return@runOnMain
            if (activity != lastActivity) {
                lastActivity = activity
                if (pageReady) {
                    wv.evaluateJavascript(
                        "if (window.AuraFace) window.AuraFace.apply({ activity: '$activity' });",
                        null
                    )
                }
            }
            val shouldPause = (activity == "idle")
            if (shouldPause && !isPaused) {
                isPaused = true
                wv.evaluateJavascript("if (window.AuraFace) window.AuraFace.pause();", null)
                wv.onPause()
            } else if (!shouldPause && isPaused) {
                isPaused = false
                wv.onResume()
                wv.evaluateJavascript("if (window.AuraFace) window.AuraFace.resume();", null)
            }
        }
    }

    fun syncVoiceLevel(level: Float, phase: AuraLiveVoiceManager.Phase) {
        if (!VoiceFeatureFlags.petCompanion.value || !pageReady) return
        val now = SystemClock.elapsedRealtime()
        if (phase != AuraLiveVoiceManager.Phase.SPEAKING) {
            if (now - lastLevelSentAtMs < 200L) return
            lastLevelSentAtMs = now
            runOnMain {
                webView?.evaluateJavascript("if (window.AuraFace) window.AuraFace.voice(null);", null)
            }
            return
        }
        if (now - lastLevelSentAtMs < VOICE_LEVEL_MIN_GAP_MS) return
        lastLevelSentAtMs = now
        val clamped = level.coerceIn(0f, 1f)
        runOnMain {
            webView?.evaluateJavascript("if (window.AuraFace) window.AuraFace.voice($clamped);", null)
        }
    }

    fun accent(kind: String) {
        if (!VoiceFeatureFlags.petCompanion.value || !pageReady) return
        if (kind !in ALLOWED_ACCENTS) return
        runOnMain {
            webView?.evaluateJavascript("if (window.AuraFace) window.AuraFace.accent('$kind');", null)
        }
    }

    fun lookAtInk(inkXNorm: Float, inkYNorm: Float) {
        if (!VoiceFeatureFlags.petCompanion.value || !pageReady) return
        val gaze = PetGazeMapper.mapInkToGaze(inkXNorm, inkYNorm) ?: return
        VoiceDiagnostics.incCounter("pet_gaze_updates")
        runOnMain {
            cancelReleaseGaze()
            webView?.evaluateJavascript(
                "if (window.AuraFace) { window.AuraFace.accent('glance'); window.AuraFace.target({ x: ${gaze.x}, y: ${gaze.y} }); }",
                null
            )
            val r = Runnable { releaseGaze() }
            releaseGazeRunnable = r
            mainHandler.postDelayed(r, GAZE_RELEASE_DELAY_MS)
        }
    }

    fun releaseGaze() {
        runOnMain {
            cancelReleaseGaze()
            if (!pageReady) return@runOnMain
            webView?.evaluateJavascript("if (window.AuraFace) window.AuraFace.target(null);", null)
        }
    }

    fun hideAndDestroy() {
        runOnMain {
            cancelReleaseGaze()
            pageReady = false
            isPaused = false
            lastActivity = ""
            val wv = webView ?: return@runOnMain
            runCatching {
                wv.evaluateJavascript("if (window.AuraFace) window.AuraFace.pause();", null)
                wv.onPause()
                windowManager?.removeView(wv)
                wv.destroy()
            }.onFailure {
                Log.w(TAG, "Pet overlay destroy error: ${it.message}")
            }
            webView = null
            windowParams = null
        }
    }

    private fun createAndAttach(app: Context) {
        val wm = (windowManager ?: (app.getSystemService(Context.WINDOW_SERVICE) as? WindowManager))
            ?.also { windowManager = it } ?: return
        val density = app.resources.displayMetrics.density
        val widthPx = (PET_WIDTH_DP * density).toInt().coerceAtLeast(160)
        val initialHeightPx = (widthPx * 1.1f).toInt()
        val type = if (Build.VERSION.SDK_INT >= 26) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val params = WindowManager.LayoutParams(
            widthPx,
            initialHeightPx,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.END
            x = (8f * density).toInt()
            y = 0
        }

        val wv = runCatching {
            WebView(app).apply {
                setBackgroundColor(Color.TRANSPARENT)
                setLayerType(WebView.LAYER_TYPE_NONE, null)
                isVerticalScrollBarEnabled = false
                isHorizontalScrollBarEnabled = false
                overScrollMode = View.OVER_SCROLL_NEVER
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
                        syncPhase(AuraLiveVoiceManager.phase.value)
                    }
                }
                loadUrl("file:///android_asset/visi/face.html?head=$DEFAULT_HEAD&body=$DEFAULT_BODY")
            }
        }.getOrElse { e ->
            Log.w(TAG, "WebView init failed for pet companion: ${e.message}")
            VoiceDiagnostics.incCounter("pet_companion_errors")
            return
        }

        val added = runCatching { wm.addView(wv, params) }
        if (added.isFailure) {
            Log.w(TAG, "Failed to attach pet companion overlay: ${added.exceptionOrNull()?.message}")
            VoiceDiagnostics.incCounter("pet_companion_errors")
            runCatching { wv.destroy() }
            return
        }
        webView = wv
        windowParams = params
        VoiceDiagnostics.incCounter("pet_companion_shown")
    }

    private class Bridge {
        @JavascriptInterface
        fun ready() {
            mainHandler.post {
                pageReady = true
                syncPhase(AuraLiveVoiceManager.phase.value)
            }
        }

        @JavascriptInterface
        fun metrics(json: String) {
            mainHandler.post {
                val h = runCatching { JSONObject(json).optInt("h", 0) }.getOrDefault(0)
                val wv = webView ?: return@post
                val lp = windowParams ?: return@post
                if (h > 40) {
                    val density = wv.resources.displayMetrics.density
                    lp.height = (h * density).toInt().coerceAtLeast(80)
                    runCatching { windowManager?.updateViewLayout(wv, lp) }
                }
            }
        }

        @JavascriptInterface
        fun error(message: String) {
            Log.w(TAG, "AuraFace JS error: $message")
            VoiceDiagnostics.incCounter("pet_companion_errors")
            hideAndDestroy()
        }
    }

    private fun cancelReleaseGaze() {
        releaseGazeRunnable?.let { mainHandler.removeCallbacks(it) }
        releaseGazeRunnable = null
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block()
        else mainHandler.post(block)
    }
}
