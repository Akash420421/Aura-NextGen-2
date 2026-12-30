package com.example.gemini.ui.visi

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Choreographer
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.WindowManager
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.example.gemini.data.live.AuraLiveVoiceManager
import com.example.gemini.data.voice.AgyVoiceCall
import com.example.gemini.data.voice.VoiceCallLauncher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Background TYPE_APPLICATION_OVERLAY Visi Companion:
 * - Shows over the launcher home screen and all other apps whenever Aura is backgrounded (`!appVisible`).
 * - Completely destroyed when Aura returns to foreground (the in-app Chat layer takes over cleanly),
 *   or whenever Voice Live / AgyVoiceCall is active (preserving Voice orb untouched).
 * - Smooth 60 FPS roaming driven by `Choreographer` with drag-to-move and tap-to-open character picker
 *   right over any app.
 */
object VisiCompanionOverlay : LifecycleOwner, SavedStateRegistryOwner {
    private const val TAG = "VisiCompanionOverlay"

    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedStateController = SavedStateRegistryController.create(this)
    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val savedStateRegistry: SavedStateRegistry get() = savedStateController.savedStateRegistry

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var appContext: Context? = null
    private var wm: WindowManager? = null
    private var watchJob: Job? = null
    private var stateJob: Job? = null
    private var accentJob: Job? = null

    private var container: VisiTouchInterceptFrame? = null
    private var controller: VisiCompanionWebView? = null
    private var windowParams: WindowManager.LayoutParams? = null
    private var pickerView: ComposeView? = null

    private val planner = VisiCompanionLogic.VisiRoamPlanner()
    private var lastFrameNanos = 0L
    private var choreoRunning = false
    private var dragging = false
    private var currentSizeDp = VisiCompanionLogic.DEFAULT_SIZE_DP
    private var currentPetW = 0
    private var currentPetH = 0

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!choreoRunning) return
            val wv = container ?: run {
                choreoRunning = false
                return
            }
            val lp = windowParams ?: run {
                choreoRunning = false
                return
            }
            if (lastFrameNanos == 0L) {
                lastFrameNanos = frameTimeNanos
                Choreographer.getInstance().postFrameCallback(this)
                return
            }
            val dt = ((frameTimeNanos - lastFrameNanos) / 1_000_000_000.0).toFloat()
            lastFrameNanos = frameTimeNanos
            if (!dragging) {
                val bounds = computeBounds()
                val f = planner.step(dt, bounds, VisiCompanionPrefs.roamEnabled.value)
                val nx = f.x.toInt()
                val ny = f.y.toInt()
                if (lp.x != nx || lp.y != ny) {
                    lp.x = nx
                    lp.y = ny
                    runCatching { wm?.updateViewLayout(wv, lp) }
                }
                controller?.webView?.rotation = f.tiltDeg
                controller?.updateGaze(f.gazeX, f.gazeY)
            }
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    fun attach(context: Context) {
        if (watchJob != null) return
        val app = context.applicationContext
        appContext = app
        wm = app.getSystemService(WindowManager::class.java)
        VisiCompanionPrefs.init(app)
        savedStateController.performRestore(null)
        lifecycleRegistry.currentState = Lifecycle.State.CREATED

        watchJob = scope.launch {
            combine(
                VisiCompanionPrefs.enabled,
                VoiceCallLauncher.appVisible,
                AuraLiveVoiceManager.phase,
                AgyVoiceCall.state,
                VisiCompanionPrefs.sizeDp
            ) { enabled, appVisible, voicePhase, callState, sizeDp ->
                Pair(
                    VisiCompanionLogic.decideSurface(
                        enabled = enabled,
                        appVisible = appVisible,
                        onChatScreen = false,
                        voiceTabActive = false,
                        voiceLiveActive = voicePhase != AuraLiveVoiceManager.Phase.IDLE,
                        voiceCallActive = callState.active,
                        drawerOpen = false,
                        settingsOpen = false,
                        canDrawOverlays = Settings.canDrawOverlays(app)
                    ),
                    sizeDp
                )
            }.collect { (target, sizeDp) ->
                val sizeChanged = sizeDp != currentSizeDp
                currentSizeDp = sizeDp
                if (target == VisiCompanionLogic.SurfaceTarget.BACKGROUND_OVERLAY) {
                    if (container == null) {
                        showOverlay()
                    } else if (sizeChanged) {
                        resizeOverlay(sizeDp)
                    }
                } else {
                    hideAndDestroy()
                }
            }
        }

        stateJob = scope.launch {
            combine(
                VisiCompanionPrefs.head,
                VisiCompanionPrefs.body,
                VisiCompanionState.activity,
                VisiCompanionState.feeling
            ) { head, body, activity, feeling ->
                Quad(head, body, activity, feeling)
            }.collect { (head, body, activity, feeling) ->
                controller?.applyState(head, body, activity, feeling)
            }
        }

        accentJob = scope.launch {
            VisiCompanionState.accentSeq.collect { (seq, kind) ->
                if (seq > 0L && kind.isNotBlank()) {
                    controller?.accent(kind)
                }
            }
        }
    }

    private fun overlayType(): Int = if (Build.VERSION.SDK_INT >= 26) {
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
    } else {
        @Suppress("DEPRECATION")
        WindowManager.LayoutParams.TYPE_PHONE
    }

    private fun computeBounds(): VisiCompanionLogic.RoamBounds {
        val ctx = appContext ?: return VisiCompanionLogic.RoamBounds(0f, 0f, 0f, 0f)
        val dm = ctx.resources.displayMetrics
        val d = dm.density
        val marginX = 6f * d
        val topSafe = 32f * d
        val bottomSafe = 52f * d
        val maxX = (dm.widthPixels - currentPetW - marginX).coerceAtLeast(marginX)
        val maxY = (dm.heightPixels - currentPetH - bottomSafe).coerceAtLeast(topSafe)
        return VisiCompanionLogic.RoamBounds(marginX, maxX, topSafe, maxY)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun showOverlay() {
        val app = appContext ?: return
        val windowManager = wm ?: return
        if (container != null) return
        if (!Settings.canDrawOverlays(app)) return

        val density = app.resources.displayMetrics.density
        currentPetW = (currentSizeDp * density).toInt().coerceAtLeast(140)
        currentPetH = (currentPetW * 1.32f).toInt()
        val bounds = computeBounds()
        planner.resetPosition(bounds.maxX - 8f, bounds.maxY - 24f, bounds, dwellSec = 1.6f)

        val lp = WindowManager.LayoutParams(
            currentPetW,
            currentPetH,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = planner.curX.toInt()
            y = planner.curY.toInt()
        }

        val wrapper = VisiTouchInterceptFrame(app).apply {
            setBackgroundColor(Color.TRANSPARENT)
        }
        val touchSlop = ViewConfiguration.get(app).scaledTouchSlop
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var moved = false

        wrapper.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragging = true
                    moved = false
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    startX = lp.x
                    startY = lp.y
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downRawX
                    val dy = ev.rawY - downRawY
                    if (!moved && hypot(dx.toDouble(), dy.toDouble()) > touchSlop) {
                        moved = true
                    }
                    if (moved) {
                        val b = computeBounds()
                        lp.x = b.clampX(startX + dx).toInt()
                        lp.y = b.clampY(startY + dy).toInt()
                        runCatching { windowManager.updateViewLayout(wrapper, lp) }
                        controller?.webView?.rotation = (dx * 0.08f).coerceIn(-10f, 10f)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    dragging = false
                    val b = computeBounds()
                    if (!moved && ev.actionMasked == MotionEvent.ACTION_UP) {
                        VisiCompanionState.triggerAccent("soft-nod")
                        mainHandler.post { showOverlayPicker() }
                    } else {
                        planner.onUserDragged(lp.x.toFloat(), lp.y.toFloat(), b)
                    }
                    true
                }
                else -> false
            }
        }

        val ctrl = runCatching {
            VisiCompanionWebView(
                context = app,
                initialHead = VisiCompanionPrefs.head.value,
                initialBody = VisiCompanionPrefs.body.value,
                onError = {
                    Log.w(TAG, "Visi overlay disabled after JS error: $it")
                    hideAndDestroy()
                }
            )
        }.getOrElse { e ->
            Log.w(TAG, "Failed to create Visi overlay WebView: ${e.message}")
            return
        }
        ctrl.applyState(
            VisiCompanionPrefs.head.value,
            VisiCompanionPrefs.body.value,
            VisiCompanionState.activity.value,
            VisiCompanionState.feeling.value
        )
        wrapper.addView(ctrl.webView)

        val added = runCatching { windowManager.addView(wrapper, lp) }
        if (added.isFailure) {
            Log.w(TAG, "Failed to attach Visi overlay: ${added.exceptionOrNull()?.message}")
            ctrl.destroy()
            return
        }

        container = wrapper
        controller = ctrl
        windowParams = lp
        startChoreographer()
    }

    private fun resizeOverlay(sizeDp: Int) {
        val app = appContext ?: return
        val wv = container ?: return
        val lp = windowParams ?: return
        val density = app.resources.displayMetrics.density
        currentPetW = (sizeDp * density).toInt().coerceAtLeast(140)
        currentPetH = (currentPetW * 1.32f).toInt()
        lp.width = currentPetW
        lp.height = currentPetH
        val b = computeBounds()
        lp.x = b.clampX(lp.x.toFloat()).toInt()
        lp.y = b.clampY(lp.y.toFloat()).toInt()
        runCatching { wm?.updateViewLayout(wv, lp) }
    }

    private fun showOverlayPicker() {
        val app = appContext ?: return
        val windowManager = wm ?: return
        if (pickerView != null || !Settings.canDrawOverlays(app)) return
        lifecycleRegistry.currentState = Lifecycle.State.RESUMED

        val cv = ComposeView(app).apply {
            setViewTreeLifecycleOwner(this@VisiCompanionOverlay)
            setViewTreeSavedStateRegistryOwner(this@VisiCompanionOverlay)
            setContent {
                androidx.compose.material3.MaterialTheme {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(androidx.compose.ui.graphics.Color(0x55000000))
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClick = { mainHandler.post { hideOverlayPicker() } }
                            ),
                        contentAlignment = Alignment.BottomCenter
                    ) {
                        Surface(
                            shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
                            color = androidx.compose.ui.graphics.Color.White,
                            border = BorderStroke(0.6.dp, androidx.compose.ui.graphics.Color(0x18000000)),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 520.dp)
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                    onClick = {}
                                )
                        ) {
                            VisiCharacterPickerContent(
                                showHeaderClose = true,
                                onDismiss = { mainHandler.post { hideOverlayPicker() } },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 20.dp, vertical = 18.dp)
                            )
                        }
                    }
                }
            }
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        )
        runCatching {
            windowManager.addView(cv, lp)
            pickerView = cv
        }.onFailure {
            Log.w(TAG, "Picker overlay add failed: ${it.message}")
            lifecycleRegistry.currentState = Lifecycle.State.CREATED
        }
    }

    private fun hideOverlayPicker() {
        val pv = pickerView ?: return
        pickerView = null
        runCatching { wm?.removeView(pv) }
        lifecycleRegistry.currentState = Lifecycle.State.CREATED
    }

    private fun startChoreographer() {
        if (choreoRunning) return
        choreoRunning = true
        lastFrameNanos = 0L
        Choreographer.getInstance().postFrameCallback(frameCallback)
    }

    private fun stopChoreographer() {
        choreoRunning = false
        lastFrameNanos = 0L
        Choreographer.getInstance().removeFrameCallback(frameCallback)
    }

    fun hideAndDestroy() {
        mainHandler.post {
            stopChoreographer()
            hideOverlayPicker()
            dragging = false
            controller?.destroy()
            controller = null
            container?.let { v ->
                runCatching { wm?.removeView(v) }
            }
            container = null
            windowParams = null
        }
    }

    private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)
}
