package com.example.gemini.ui.voice

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.PixelFormat
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.WindowManager
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.BatteryStd
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.example.gemini.data.live.AuraLiveVoiceManager
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Full-screen OLED Pocket / Touch Protection overlay (`TYPE_APPLICATION_OVERLAY`).
 * - Blocks 100% of accidental pocket taps while keeping Aura AI & audio alive.
 * - Manually dismissed only by a deliberate horizontal Slide-to-Unlock gesture (≥ 86% travel).
 */
object TouchProtectionOverlay : LifecycleOwner, SavedStateRegistryOwner {
    private const val TAG = "TouchProtectionOverlay"

    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedStateController = SavedStateRegistryController.create(this)
    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val savedStateRegistry: SavedStateRegistry get() = savedStateController.savedStateRegistry

    private val mainHandler = Handler(Looper.getMainLooper())
    private var wm: WindowManager? = null
    private var overlayView: ComposeView? = null
    private var initialized = false

    private val _active = MutableStateFlow(false)
    val active: StateFlow<Boolean> = _active.asStateFlow()

    fun isActive(): Boolean = _active.value

    fun enable(context: Context): Boolean {
        val app = context.applicationContext
        if (!Settings.canDrawOverlays(app)) return false
        mainHandler.post {
            if (overlayView != null) {
                _active.value = true
                return@post
            }
            if (wm == null) wm = app.getSystemService(WindowManager::class.java)
            if (!initialized) {
                savedStateController.performRestore(null)
                lifecycleRegistry.currentState = Lifecycle.State.CREATED
                initialized = true
            }
            lifecycleRegistry.currentState = Lifecycle.State.RESUMED

            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                screenBrightness = 0.08f
            }

            val cv = ComposeView(app).apply {
                setViewTreeLifecycleOwner(this@TouchProtectionOverlay)
                setViewTreeSavedStateRegistryOwner(this@TouchProtectionOverlay)
                setContent {
                    MaterialTheme {
                        TouchProtectionScreen(
                            context = app,
                            onUnlock = { disable() }
                        )
                    }
                }
            }

            runCatching {
                wm?.addView(cv, lp)
                overlayView = cv
                _active.value = true
            }.onFailure {
                Log.w(TAG, "Failed to attach touch protection overlay: ${it.message}")
                lifecycleRegistry.currentState = Lifecycle.State.CREATED
            }
        }
        return true
    }

    fun disable() {
        mainHandler.post {
            overlayView?.let { v ->
                runCatching { wm?.removeView(v) }
            }
            overlayView = null
            _active.value = false
            if (initialized) lifecycleRegistry.currentState = Lifecycle.State.CREATED
        }
    }
}

private fun readBatteryPct(context: Context): Int {
    val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return -1
    val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
    val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
    return if (level >= 0 && scale > 0) ((level * 100f) / scale).roundToInt() else -1
}

@Composable
private fun TouchProtectionScreen(
    context: Context,
    onUnlock: () -> Unit
) {
    val view = LocalView.current
    val density = LocalDensity.current
    val voicePhase by AuraLiveVoiceManager.phase.collectAsState()
    var nowText by remember { mutableStateOf("") }
    var dateText by remember { mutableStateOf("") }
    var batteryPct by remember { mutableStateOf(readBatteryPct(context)) }
    var hintPulse by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        val timeFmt = SimpleDateFormat("HH:mm", Locale.getDefault())
        val dateFmt = SimpleDateFormat("EEE, d MMM", Locale.getDefault())
        while (true) {
            val now = Date()
            nowText = timeFmt.format(now)
            dateText = dateFmt.format(now)
            batteryPct = readBatteryPct(context)
            delay(15_000L)
        }
    }

    LaunchedEffect(hintPulse) {
        if (hintPulse) {
            delay(1_400L)
            hintPulse = false
        }
    }

    val hintAlpha by animateFloatAsState(
        targetValue = if (hintPulse) 1f else 0.55f,
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
        label = "pocketHintAlpha"
    )

    // Deep OLED shield consumes 100% of accidental touches anywhere on screen.
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    colors = listOf(Color(0xF5050608), Color(0xFA090B10), Color(0xF8040507))
                )
            )
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = { hintPulse = true }
            )
            .padding(horizontal = 28.dp, vertical = 48.dp)
    ) {
        // Top status pill + battery
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.TopCenter),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = Color(0x18FFFFFF),
                border = BorderStroke(0.6.dp, Color(0x28FFFFFF))
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.GraphicEq,
                        contentDescription = null,
                        tint = if (voicePhase != AuraLiveVoiceManager.Phase.IDLE) Color(0xFF4ADE80) else Color(0xFF9CA3AF),
                        modifier = Modifier.size(14.dp)
                    )
                    Text(
                        text = if (voicePhase != AuraLiveVoiceManager.Phase.IDLE) "Aura Voice Live" else "AI Active",
                        color = Color.White,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }
            if (batteryPct in 0..100) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Icon(Icons.Rounded.BatteryStd, null, tint = Color(0xFFA1A1AA), modifier = Modifier.size(16.dp))
                    Text("$batteryPct%", color = Color(0xFFD4D4D8), fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                }
            }
        }

        // Center clock & shield emblem
        Column(
            modifier = Modifier.align(Alignment.Center),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(72.dp)
                    .clip(CircleShape)
                    .background(
                        Brush.radialGradient(
                            colors = listOf(Color(0x2E38BDF8), Color(0x0A38BDF8))
                        )
                    ),
                contentAlignment = Alignment.Center
            ) {
                Surface(
                    shape = CircleShape,
                    color = Color(0x18FFFFFF),
                    border = BorderStroke(0.9.dp, Color(0x40FFFFFF)),
                    modifier = Modifier.size(54.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Rounded.Shield,
                            contentDescription = "Touch protection active",
                            tint = Color(0xFFBAE6FD),
                            modifier = Modifier.size(26.dp)
                        )
                    }
                }
            }
            Text(
                text = nowText,
                color = Color.White,
                fontSize = 54.sp,
                fontWeight = FontWeight.Light,
                fontFamily = FontFamily.Monospace
            )
            Text(
                text = dateText,
                color = Color(0xFF9CA3AF),
                fontSize = 14.sp
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = "Touch Protection ON",
                color = Color(0xFFE5E7EB),
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = "Pocket-safe · Background actions & audio stay active",
                color = Color(0xFF9CA3AF),
                fontSize = 12.5.sp,
                modifier = Modifier.alpha(hintAlpha)
            )
        }

        // Bottom Slide-to-Unlock anti-pocket control
        var trackWidthPx by remember { mutableFloatStateOf(1f) }
        val knobSizeDp = 54.dp
        val knobSizePx = with(density) { knobSizeDp.toPx() }
        val padPx = with(density) { 5.dp.toPx() }
        var dragPx by remember { mutableFloatStateOf(0f) }
        val maxDragPx = (trackWidthPx - knobSizePx - padPx * 2f).coerceAtLeast(1f)
        val animatedDragPx by animateFloatAsState(
            targetValue = dragPx,
            animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
            label = "unlockSlideOffset"
        )

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.BottomCenter),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = if (hintPulse) "Slide the handle all the way right to unlock" else "Screen protected from pocket touches",
                color = if (hintPulse) Color(0xFFBAE6FD) else Color(0xFF71717A),
                fontSize = 12.sp,
                modifier = Modifier.alpha(hintAlpha)
            )
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(64.dp)
                    .onSizeChanged { trackWidthPx = it.width.toFloat() }
                    .clip(RoundedCornerShape(999.dp))
                    .background(Color(0x1CFFFFFF))
                    .padding(5.dp),
                contentAlignment = Alignment.CenterStart
            ) {
                Text(
                    text = "Slide to unlock",
                    color = Color(0x99FFFFFF),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .alpha((1f - (animatedDragPx / maxDragPx)).coerceIn(0.15f, 1f))
                )
                Box(
                    modifier = Modifier
                        .offset { IntOffset(animatedDragPx.roundToInt(), 0) }
                        .size(knobSizeDp)
                        .clip(CircleShape)
                        .background(Color.White)
                        .pointerInput(maxDragPx) {
                            detectHorizontalDragGestures(
                                onHorizontalDrag = { change, amount ->
                                    change.consume()
                                    dragPx = (dragPx + amount).coerceIn(0f, maxDragPx)
                                },
                                onDragEnd = {
                                    val progress = dragPx / maxDragPx
                                    if (TouchProtectionPolicy.shouldUnlockFromSlide(progress)) {
                                        view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                        onUnlock()
                                    } else {
                                        dragPx = 0f
                                    }
                                },
                                onDragCancel = { dragPx = 0f }
                            )
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowForward,
                        contentDescription = "Slide to unlock touch protection",
                        tint = Color(0xFF111111),
                        modifier = Modifier.size(22.dp)
                    )
                }
            }
            Spacer(Modifier.width(1.dp))
        }
    }
}
