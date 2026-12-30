package com.example.gemini.ui.voice

import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.example.gemini.data.automation.AutomationAccessibilityService

/**
 * Floating translucent visual explainer overlay (`TYPE_APPLICATION_OVERLAY`).
 * - Supports 6 interactive explanation modes (Concept, Flow, Compare, Key Facts, Screen Tour, Quiz).
 * - Syncs `SCREEN_TOUR` callouts directly onto `AuraInkOverlay` over the real app on screen.
 * - Drag anywhere, step Prev/Next, reveal quiz answers, or Pin click-through with a guaranteed Unlock pill.
 */
object VisualExplainerOverlay : LifecycleOwner, SavedStateRegistryOwner {
    private const val TAG = "VisualExplainerOverlay"

    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedStateController = SavedStateRegistryController.create(this)
    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val savedStateRegistry: SavedStateRegistry get() = savedStateController.savedStateRegistry

    private val mainHandler = Handler(Looper.getMainLooper())
    private var wm: WindowManager? = null
    private var cardView: ComposeView? = null
    private var cardParams: WindowManager.LayoutParams? = null
    private var unlockPillView: ComposeView? = null
    private var initialized = false
    private var appCtx: Context? = null

    private fun overlayType(): Int = if (Build.VERSION.SDK_INT >= 26) {
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
    } else {
        @Suppress("DEPRECATION")
        WindowManager.LayoutParams.TYPE_PHONE
    }

    private fun ensureInit(context: Context) {
        val app = context.applicationContext
        appCtx = app
        if (wm == null) wm = app.getSystemService(WindowManager::class.java)
        if (!initialized) {
            savedStateController.performRestore(null)
            lifecycleRegistry.currentState = Lifecycle.State.CREATED
            initialized = true
        }
    }

    fun showDeck(context: Context, deck: VisualExplainerModels.Deck): Boolean {
        if (!Settings.canDrawOverlays(context.applicationContext)) return false
        mainHandler.post {
            ensureInit(context)
            val app = appCtx ?: return@post
            val windowManager = wm ?: return@post
            lifecycleRegistry.currentState = Lifecycle.State.RESUMED
            syncInkForActiveStep(app, deck)
            if (cardView == null) {
                attachCard(app, windowManager)
            }
            updatePassThroughWindow(deck.passThrough)
        }
        return true
    }

    fun syncInkForCurrent(context: Context) {
        val deck = VisualExplainerState.deck.value ?: run {
            AuraInkOverlay.clearInk("explainer_closed")
            return
        }
        mainHandler.post { syncInkForActiveStep(context.applicationContext, deck) }
    }

    private fun syncInkForActiveStep(context: Context, deck: VisualExplainerModels.Deck) {
        val step = deck.activeStep ?: return
        val box = step.boxNorm
        if (deck.mode != VisualExplainerModels.Mode.SCREEN_TOUR && box == null) return
        val fgPkg = AutomationAccessibilityService.instance?.foregroundPackage.orEmpty()
        AuraInkOverlay.clearInk("explainer_step")
        if (box != null && box.size == 4) {
            AuraInkOverlay.drawBox(
                context = context,
                x1 = box[0], y1 = box[1], x2 = box[2], y2 = box[3],
                colorName = step.colorName,
                sizeName = "M",
                epoch = System.currentTimeMillis(),
                foregroundPkg = fgPkg
            )
            step.arrowFromNorm?.let { (fx, fy) ->
                val tx = (box[0] + box[2]) / 2
                val ty = (box[1] + box[3]) / 2
                AuraInkOverlay.drawArrow(
                    context = context,
                    x1 = fx, y1 = fy, x2 = tx, y2 = ty,
                    colorName = step.colorName,
                    sizeName = "M",
                    epoch = System.currentTimeMillis(),
                    foregroundPkg = fgPkg
                )
            }
        }
    }

    private fun attachCard(app: Context, windowManager: WindowManager) {
        val dm = app.resources.displayMetrics
        val lp = WindowManager.LayoutParams(
            (dm.widthPixels * 0.92f).toInt(),
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = (72 * dm.density).toInt()
        }

        val cv = ComposeView(app).apply {
            setViewTreeLifecycleOwner(this@VisualExplainerOverlay)
            setViewTreeSavedStateRegistryOwner(this@VisualExplainerOverlay)
            setContent {
                MaterialTheme {
                    val deck by VisualExplainerState.deck.collectAsState()
                    val current = deck ?: return@MaterialTheme
                    VisualExplainerCard(
                        deck = current,
                        onDrag = { dy ->
                            val params = cardParams ?: return@VisualExplainerCard
                            val maxBottom = (dm.heightPixels * 0.62f).toInt()
                            params.y = (params.y - dy.toInt()).coerceIn(24, maxBottom)
                            runCatching { wm?.updateViewLayout(this, params) }
                        },
                        onPrev = {
                            VisualExplainerState.step(-1)?.let { syncInkForActiveStep(app, it) }
                        },
                        onNext = {
                            VisualExplainerState.step(+1)?.let { syncInkForActiveStep(app, it) }
                        },
                        onRevealAnswer = { VisualExplainerState.toggleAnswer() },
                        onPinPassThrough = {
                            val next = VisualExplainerState.setPassThrough(true) ?: return@VisualExplainerCard
                            mainHandler.post { updatePassThroughWindow(next.passThrough) }
                        },
                        onClose = { hideAndClear() }
                    )
                }
            }
        }

        runCatching {
            windowManager.addView(cv, lp)
            cardView = cv
            cardParams = lp
        }.onFailure {
            Log.w(TAG, "Failed to attach explainer overlay: ${it.message}")
        }
    }

    private fun updatePassThroughWindow(passThrough: Boolean) {
        val app = appCtx ?: return
        val windowManager = wm ?: return
        val cv = cardView ?: return
        val lp = cardParams ?: return
        lp.flags = if (passThrough) {
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        } else {
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        }
        runCatching { windowManager.updateViewLayout(cv, lp) }
        if (passThrough) attachUnlockPill(app, windowManager) else removeUnlockPill()
    }

    private fun attachUnlockPill(app: Context, windowManager: WindowManager) {
        if (unlockPillView != null) return
        val dm = app.resources.displayMetrics
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = (14 * dm.density).toInt()
            y = (52 * dm.density).toInt()
        }
        val pill = ComposeView(app).apply {
            setViewTreeLifecycleOwner(this@VisualExplainerOverlay)
            setViewTreeSavedStateRegistryOwner(this@VisualExplainerOverlay)
            setContent {
                MaterialTheme {
                    Surface(
                        onClick = {
                            VisualExplainerState.setPassThrough(false)
                            mainHandler.post { updatePassThroughWindow(false) }
                        },
                        shape = RoundedCornerShape(999.dp),
                        color = Color(0xE6111318),
                        border = BorderStroke(0.8.dp, Color(0x44FFFFFF)),
                        shadowElevation = 6.dp
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            Icon(Icons.Rounded.LockOpen, "Unlock guide", tint = Color.White, modifier = Modifier.size(14.dp))
                            Text("Unlock card", color = Color.White, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
        }
        runCatching {
            windowManager.addView(pill, lp)
            unlockPillView = pill
        }
    }

    private fun removeUnlockPill() {
        val v = unlockPillView ?: return
        unlockPillView = null
        runCatching { wm?.removeView(v) }
    }

    fun hideAndClear() {
        mainHandler.post {
            VisualExplainerState.dismiss()
            AuraInkOverlay.clearInk("explainer_closed")
            removeUnlockPill()
            cardView?.let { runCatching { wm?.removeView(it) } }
            cardView = null
            cardParams = null
            if (initialized) lifecycleRegistry.currentState = Lifecycle.State.CREATED
        }
    }
}

@Composable
private fun VisualExplainerCard(
    deck: VisualExplainerModels.Deck,
    onDrag: (Float) -> Unit,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onRevealAnswer: () -> Unit,
    onPinPassThrough: () -> Unit,
    onClose: () -> Unit
) {
    val active = deck.activeStep ?: return
    val bgBrush = Brush.verticalGradient(
        colors = listOf(Color(0xEE12151C), Color(0xF50B0D12))
    )
    Surface(
        shape = RoundedCornerShape(24.dp),
        color = Color.Transparent,
        shadowElevation = 14.dp,
        border = BorderStroke(0.8.dp, Color(0x33FFFFFF)),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(24.dp))
            .background(bgBrush)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // Drag handle + Mode badge + Controls
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .pointerInput(Unit) {
                        detectDragGestures { change, drag ->
                            change.consume()
                            onDrag(drag.y)
                        }
                    },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(Color(0x2838BDF8))
                        .padding(horizontal = 9.dp, vertical = 3.dp)
                ) {
                    Text(
                        text = deck.mode.label.uppercase(),
                        color = Color(0xFF7DD3FC),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 0.8.sp
                    )
                }
                Text(
                    text = deck.title,
                    color = Color.White,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = deck.counterLabel(),
                    color = Color(0xFFA1A1AA),
                    fontSize = 11.5.sp,
                    fontFamily = FontFamily.Monospace
                )
                IconButton(onClick = onPinPassThrough, modifier = Modifier.size(28.dp)) {
                    Icon(Icons.Rounded.PushPin, "Pin click-through", tint = Color(0xFFD4D4D8), modifier = Modifier.size(16.dp))
                }
                IconButton(onClick = onClose, modifier = Modifier.size(28.dp)) {
                    Icon(Icons.Rounded.Close, "Close explainer", tint = Color.White, modifier = Modifier.size(17.dp))
                }
            }

            // Progress dots
            Row(horizontalArrangement = Arrangement.spacedBy(5.dp), modifier = Modifier.fillMaxWidth()) {
                deck.steps.forEachIndexed { idx, _ ->
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(3.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .background(if (idx <= deck.activeIndex) Color(0xFF38BDF8) else Color(0x26FFFFFF))
                    )
                }
            }

            AnimatedContent(
                targetState = active to deck.answerRevealed,
                transitionSpec = {
                    (slideInHorizontally(tween(220)) { it / 5 } + fadeIn(tween(180))) togetherWith
                        (slideOutHorizontally(tween(180)) { -it / 5 } + fadeOut(tween(140)))
                },
                label = "visualExplainerStep"
            ) { (step, revealed) ->
                Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(
                            modifier = Modifier
                                .size(26.dp)
                                .clip(CircleShape)
                                .background(Color(0xFF38BDF8)),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(step.badge, color = Color(0xFF0A0C10), fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        }
                        Text(
                            text = step.title,
                            color = Color.White,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    if (step.detail.isNotBlank()) {
                        Text(step.detail, color = Color(0xFFE4E4E7), fontSize = 13.5.sp, lineHeight = 19.sp)
                    }
                    if (deck.mode == VisualExplainerModels.Mode.COMPARE_TABLE &&
                        (step.compareLeft.isNotBlank() || step.compareRight.isNotBlank())
                    ) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            CompareColumn(deck.leftHeader, step.compareLeft, Modifier.weight(1f))
                            CompareColumn(deck.rightHeader, step.compareRight, Modifier.weight(1f))
                        }
                    }
                    if (step.highlight.isNotBlank()) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(Color(0x1F38BDF8))
                                .padding(horizontal = 11.dp, vertical = 7.dp)
                        ) {
                            Text(step.highlight, color = Color(0xFFBAE6FD), fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                    if (step.example.isNotBlank()) {
                        Text("Example: ${step.example}", color = Color(0xFFA1A1AA), fontSize = 12.sp, lineHeight = 17.sp)
                    }
                    if (deck.mode == VisualExplainerModels.Mode.QUIZ_CHECK && step.quizAnswer.isNotBlank()) {
                        Surface(
                            onClick = onRevealAnswer,
                            shape = RoundedCornerShape(12.dp),
                            color = if (revealed) Color(0x2822C55E) else Color(0x1FFFFFFF),
                            border = BorderStroke(0.6.dp, if (revealed) Color(0x6622C55E) else Color(0x33FFFFFF)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = if (revealed) "Answer: ${step.quizAnswer}" else "Tap to reveal answer",
                                color = if (revealed) Color(0xFFBBF7D0) else Color.White,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp)
                            )
                        }
                    }
                }
            }

            if (deck.steps.size > 1) {
                HorizontalDivider(thickness = 0.6.dp, color = Color(0x1FFFFFFF))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    StepNavPill(
                        label = "Prev",
                        enabled = deck.activeIndex > 0,
                        leading = true,
                        onClick = onPrev
                    )
                    Text(
                        text = if (deck.mode == VisualExplainerModels.Mode.SCREEN_TOUR) "Spotlight synced on screen" else "Drag header to move",
                        color = Color(0xFF71717A),
                        fontSize = 11.sp
                    )
                    StepNavPill(
                        label = if (deck.activeIndex < deck.steps.lastIndex) "Next" else "Done",
                        enabled = true,
                        leading = false,
                        onClick = {
                            if (deck.activeIndex < deck.steps.lastIndex) onNext() else onClose()
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun CompareColumn(header: String, value: String, modifier: Modifier) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0x17FFFFFF))
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Text(header, color = Color(0xFF7DD3FC), fontSize = 10.5.sp, fontWeight = FontWeight.Bold)
        Text(value.ifBlank { "—" }, color = Color.White, fontSize = 12.5.sp)
    }
}

@Composable
private fun StepNavPill(label: String, enabled: Boolean, leading: Boolean, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(999.dp),
        color = if (enabled) Color(0x26FFFFFF) else Color(0x0FFFFFFF)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (leading) {
                Icon(Icons.AutoMirrored.Rounded.KeyboardArrowLeft, null, tint = if (enabled) Color.White else Color(0x55FFFFFF), modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(2.dp))
            }
            Text(label, color = if (enabled) Color.White else Color(0x55FFFFFF), fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            if (!leading) {
                Spacer(Modifier.width(2.dp))
                Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = if (enabled) Color.White else Color(0x55FFFFFF), modifier = Modifier.size(16.dp))
            }
        }
    }
}
