package com.example.gemini.ui.visi

import android.view.View
import android.widget.FrameLayout
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.gemini.data.live.AuraLiveVoiceManager
import com.example.gemini.data.voice.AgyVoiceCall
import com.example.gemini.data.voice.VoiceCallLauncher
import kotlinx.coroutines.isActive

/**
 * Wrapper that intercepts touch events so dragging/tapping the companion works smoothly
 * without Chromium WebView swallowing touches or triggering selection handles.
 */
internal class VisiTouchInterceptFrame(context: android.content.Context) : FrameLayout(context) {
    override fun onInterceptTouchEvent(ev: android.view.MotionEvent?): Boolean = true
}

/**
 * In-app Chat page Visi Companion layer:
 * - Renders ONLY when `decideSurface() == IN_APP_CHAT` (never on Voice tab/call, Settings, Drawer, IDE, Browser, etc.).
 * - Roams smoothly at 60 FPS via `withFrameNanos` + `graphicsLayer` (zero recomposition per frame).
 * - Drag moves it freely; tap opens `VisiCharacterPickerSheet`.
 * - Respects IME keyboard height so it stays visible above the keyboard while typing.
 */
@Composable
fun VisiChatCompanionLayer(
    isOnChatViewMode: Boolean,
    isStreaming: Boolean,
    isWorking: Boolean,
    latestAssistantText: String?,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val density = LocalDensity.current

    val enabled by VisiCompanionPrefs.enabled.collectAsState()
    val roamEnabled by VisiCompanionPrefs.roamEnabled.collectAsState()
    val head by VisiCompanionPrefs.head.collectAsState()
    val body by VisiCompanionPrefs.body.collectAsState()
    val sizeDp by VisiCompanionPrefs.sizeDp.collectAsState()

    val appVisible by VoiceCallLauncher.appVisible.collectAsState()
    val voicePhase by AuraLiveVoiceManager.phase.collectAsState()
    val voiceCall by AgyVoiceCall.state.collectAsState()
    val voiceTabActive by VisiCompanionState.voiceTabActive.collectAsState()
    val drawerOpen by VisiCompanionState.drawerOpen.collectAsState()
    val settingsOpen by VisiCompanionState.settingsOpen.collectAsState()
    val pickerVisible by VisiCompanionState.pickerVisible.collectAsState()
    val accentPair by VisiCompanionState.accentSeq.collectAsState()

    // Compute live mood/activity from chat streaming + text content and share with background overlay too.
    val computedFeeling = remember(latestAssistantText, isStreaming, isWorking) {
        VisiCompanionLogic.classifyFeeling(latestAssistantText, isStreaming, isWorking)
    }
    val computedActivity = when {
        isWorking -> "working"
        isStreaming -> "speaking"
        else -> "idle"
    }
    LaunchedEffect(computedActivity, computedFeeling) {
        VisiCompanionState.updateMood(computedActivity, computedFeeling)
    }
    // Play subtle nod when a response starts or completes.
    var prevStreaming by remember { mutableStateOf(false) }
    LaunchedEffect(isStreaming) {
        if (!prevStreaming && isStreaming) {
            VisiCompanionState.triggerAccent("glance")
        } else if (prevStreaming && !isStreaming) {
            VisiCompanionState.triggerAccent("soft-nod")
        }
        prevStreaming = isStreaming
    }

    val surfaceTarget = VisiCompanionLogic.decideSurface(
        enabled = enabled,
        appVisible = appVisible,
        onChatScreen = isOnChatViewMode,
        voiceTabActive = voiceTabActive,
        voiceLiveActive = voicePhase != AuraLiveVoiceManager.Phase.IDLE,
        voiceCallActive = voiceCall.active,
        drawerOpen = drawerOpen,
        settingsOpen = settingsOpen,
        canDrawOverlays = false // In-app layer handles Chat; background overlay owns !appVisible.
    )
    var webGlFailedInSession by remember { mutableStateOf(false) }
    val shouldShow = surfaceTarget == VisiCompanionLogic.SurfaceTarget.IN_APP_CHAT && !webGlFailedInSession

    if (pickerVisible) {
        VisiCharacterPickerSheet(onDismiss = { VisiCompanionState.hidePicker() })
    }

    if (!shouldShow) return

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val widthPx = with(density) { maxWidth.toPx() }
        val heightPx = with(density) { maxHeight.toPx() }
        val petWidthDp = sizeDp.dp
        val petHeightDp = (sizeDp * 1.32f).dp
        val petWPx = with(density) { petWidthDp.toPx() }
        val petHPx = with(density) { petHeightDp.toPx() }

        val topInsetPx = WindowInsets.statusBars.getTop(density).toFloat() + with(density) { 58.dp.toPx() }
        val navInsetPx = WindowInsets.navigationBars.getBottom(density).toFloat()
        val imeInsetPx = WindowInsets.ime.getBottom(density).toFloat()
        val composerReservePx = with(density) { 86.dp.toPx() }
        val bottomInsetPx = maxOf(navInsetPx, imeInsetPx) + composerReservePx
        val marginXPx = with(density) { 6.dp.toPx() }

        val bounds = VisiCompanionLogic.RoamBounds(
            minX = marginXPx,
            maxX = (widthPx - petWPx - marginXPx).coerceAtLeast(marginXPx),
            minY = topInsetPx,
            maxY = (heightPx - petHPx - bottomInsetPx).coerceAtLeast(topInsetPx)
        )
        val latestBounds by rememberUpdatedState(bounds)
        val latestRoam by rememberUpdatedState(roamEnabled)

        val planner = remember { VisiCompanionLogic.VisiRoamPlanner() }
        var renderX by remember { mutableFloatStateOf(bounds.maxX - 8f) }
        var renderY by remember { mutableFloatStateOf(bounds.maxY - 12f) }
        var renderTilt by remember { mutableFloatStateOf(0f) }
        var dragging by remember { mutableStateOf(false) }

        val controllerRef = remember { mutableStateOf<VisiCompanionWebView?>(null) }

        // Keep WebView state synced with preferences & chat mood.
        LaunchedEffect(head, body, computedActivity, computedFeeling, controllerRef.value) {
            controllerRef.value?.applyState(head, body, computedActivity, computedFeeling)
        }
        LaunchedEffect(accentPair, controllerRef.value) {
            if (accentPair.first > 0L && accentPair.second.isNotBlank()) {
                controllerRef.value?.accent(accentPair.second)
            }
        }

        // True 60 FPS frame loop updating graphicsLayer directly (zero Compose tree recomposition).
        LaunchedEffect(Unit) {
            var lastNanos = 0L
            while (isActive) {
                withFrameNanos { nanos ->
                    if (lastNanos == 0L) {
                        lastNanos = nanos
                        return@withFrameNanos
                    }
                    val dt = ((nanos - lastNanos) / 1_000_000_000.0).toFloat()
                    lastNanos = nanos
                    if (!dragging) {
                        val f = planner.step(dt, latestBounds, latestRoam)
                        renderX = f.x
                        renderY = f.y
                        renderTilt = f.tiltDeg
                        controllerRef.value?.updateGaze(f.gazeX, f.gazeY)
                    }
                }
            }
        }

        DisposableEffect(Unit) {
            onDispose {
                controllerRef.value?.destroy()
                controllerRef.value = null
            }
        }

        AndroidView(
            modifier = Modifier
                .size(petWidthDp, petHeightDp)
                .graphicsLayer {
                    translationX = renderX
                    translationY = renderY
                    rotationZ = renderTilt
                }
                .pointerInput(Unit) {
                    detectTapGestures(
                        onTap = {
                            VisiCompanionState.triggerAccent("soft-nod")
                            VisiCompanionState.showPicker()
                        },
                        onLongPress = {
                            VisiCompanionState.triggerAccent("tilt")
                            VisiCompanionState.showPicker()
                        }
                    )
                }
                .pointerInput(Unit) {
                    detectDragGestures(
                        onDragStart = { dragging = true },
                        onDragEnd = {
                            dragging = false
                            planner.onUserDragged(renderX, renderY, latestBounds)
                        },
                        onDragCancel = {
                            dragging = false
                            planner.onUserDragged(renderX, renderY, latestBounds)
                        },
                        onDrag = { change, dragAmount ->
                            change.consume()
                            renderX = latestBounds.clampX(renderX + dragAmount.x)
                            renderY = latestBounds.clampY(renderY + dragAmount.y)
                            renderTilt = (dragAmount.x * 0.45f).coerceIn(-10f, 10f)
                        }
                    )
                },
            factory = { ctx ->
                val wrapper = VisiTouchInterceptFrame(ctx).apply {
                    isClickable = false
                    isFocusable = false
                }
                val ctrl = VisiCompanionWebView(
                    context = ctx,
                    initialHead = head,
                    initialBody = body,
                    onError = { webGlFailedInSession = true }
                )
                ctrl.webView.visibility = View.VISIBLE
                wrapper.addView(ctrl.webView)
                controllerRef.value = ctrl
                wrapper
            }
        )
    }
}
