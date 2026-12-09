package com.example.gemini.ui.onboarding

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.gemini.R
import com.example.gemini.theme.isAppInDarkTheme
import com.example.gemini.theme.onboardingPalette
import com.example.gemini.ui.components.AuraBackdrop
import com.example.gemini.ui.components.isReducedMotionEnabled
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// Tweaking constants for the first-launch typewriter intro (~5.5s total duration)
internal object IntroSplashTiming {
    const val LINE1_CHAR_DELAY_MS = 75L
    const val PAUSE_BETWEEN_LINES_MS = 300L
    const val LINE2_CHAR_DELAY_MS = 120L
    const val PAUSE_BEFORE_LOADER_MS = 450L
    const val LOADER_FADE_IN_MS = 400
    const val LOADER_FILL_DURATION_MS = 2400
    const val POST_LOAD_HOLD_MS = 400L
    const val EXIT_FADE_OUT_MS = 500
    const val CURSOR_BLINK_HALF_PERIOD_MS = 500
    const val REDUCED_MOTION_LOADER_DURATION_MS = 800
}

private val INTRO_OPTICAL_CENTER_OFFSET_Y = (-40).dp
private val LINE1_FONT_SIZE = 18.sp
private val LINE1_LINE_HEIGHT = 26.sp
private val LINE2_MAX_FONT_SIZE = 46.sp
private val LINE2_MIN_FONT_SIZE = 36.sp
private val LINE2_LINE_HEIGHT = 56.sp
private val LINE2_LETTER_SPACING = (-0.5).sp
private val LOADER_WIDTH = 120.dp
private val LOADER_HEIGHT = 3.dp
private val CURSOR_WIDTH = 2.dp
private val CURSOR_LEFT_MARGIN = 3.dp

/**
 * First-launch typewriter intro screen ("Welcome to / Aura AI") with a blinking overlay cursor,
 * minimum-time linear loading bar, and crossfade handover to Permissions.
 */
@Composable
fun IntroSplashScreen(
    isStartupWorkReady: () -> Boolean = { true },
    showBackdrop: Boolean = true,
    isDark: Boolean = isAppInDarkTheme(),
    onFinished: () -> Unit
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val palette = onboardingPalette(isDark)
    val reducedMotion = remember(context) { isReducedMotionEnabled(context) }

    val line1Full = stringResource(R.string.intro_welcome_eyebrow)
    val line2Full = stringResource(R.string.intro_brand_title)
    val talkbackWelcome = stringResource(R.string.intro_talkback_welcome)

    // System back button does nothing on first-launch intro
    BackHandler(enabled = true) {}

    var line1VisibleCount by remember { mutableIntStateOf(if (reducedMotion) line1Full.length else 0) }
    var line2VisibleCount by remember { mutableIntStateOf(if (reducedMotion) line2Full.length else 0) }
    var activeCursorLine by remember { mutableIntStateOf(if (reducedMotion) 0 else 1) }
    var cursorVisible by remember { mutableStateOf(!reducedMotion) }

    val loaderAlpha = remember { Animatable(if (reducedMotion) 1f else 0f) }
    val loaderProgress = remember { Animatable(0f) }
    val contentAlpha = remember { Animatable(1f) }

    // Hard 500ms on/off blink via infinite transition (no fade)
    val blinkPhaseState = if (!reducedMotion) {
        rememberInfiniteTransition(label = "introCursorBlink").animateFloat(
            initialValue = 0f,
            targetValue = 2f,
            animationSpec = infiniteRepeatable(
                animation = tween(
                    durationMillis = IntroSplashTiming.CURSOR_BLINK_HALF_PERIOD_MS * 2,
                    easing = LinearEasing
                ),
                repeatMode = RepeatMode.Restart
            ),
            label = "cursorBlinkPhase"
        )
    } else {
        null
    }

    LaunchedEffect(reducedMotion) {
        if (reducedMotion) {
            line1VisibleCount = line1Full.length
            line2VisibleCount = line2Full.length
            cursorVisible = false
            activeCursorLine = 0
            loaderAlpha.snapTo(1f)
            coroutineScope {
                val fillJob = async {
                    loaderProgress.animateTo(
                        targetValue = 1f,
                        animationSpec = tween(
                            durationMillis = IntroSplashTiming.REDUCED_MOTION_LOADER_DURATION_MS,
                            easing = LinearEasing
                        )
                    )
                }
                while (!isStartupWorkReady()) {
                    delay(16L)
                }
                fillJob.await()
            }
            onFinished()
            return@LaunchedEffect
        }

        // Normal typewriter sequence (~5.5s total)
        line1VisibleCount = 0
        line2VisibleCount = 0
        activeCursorLine = 1
        cursorVisible = true

        for (count in 1..line1Full.length) {
            delay(IntroSplashTiming.LINE1_CHAR_DELAY_MS)
            line1VisibleCount = count
        }

        delay(IntroSplashTiming.PAUSE_BETWEEN_LINES_MS)
        activeCursorLine = 2

        for (count in 1..line2Full.length) {
            delay(IntroSplashTiming.LINE2_CHAR_DELAY_MS)
            line2VisibleCount = count
        }

        delay(IntroSplashTiming.PAUSE_BEFORE_LOADER_MS)

        coroutineScope {
            launch {
                loaderAlpha.animateTo(
                    targetValue = 1f,
                    animationSpec = tween(durationMillis = IntroSplashTiming.LOADER_FADE_IN_MS)
                )
            }
            val fillJob = async {
                loaderProgress.animateTo(
                    targetValue = 1f,
                    animationSpec = tween(
                        durationMillis = IntroSplashTiming.LOADER_FILL_DURATION_MS,
                        easing = LinearEasing
                    )
                )
            }
            while (!isStartupWorkReady()) {
                delay(16L)
            }
            fillJob.await()
        }

        delay(IntroSplashTiming.POST_LOAD_HOLD_MS)
        cursorVisible = false
        contentAlpha.animateTo(
            targetValue = 0f,
            animationSpec = tween(durationMillis = IntroSplashTiming.EXIT_FADE_OUT_MS)
        )
        onFinished()
    }

    val line1Text = line1Full.take(line1VisibleCount)
    val line2Text = line2Full.take(line2VisibleCount)
    var line1Layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    var line2Layout by remember { mutableStateOf<TextLayoutResult?>(null) }

    val line1MinHeightDp = with(density) { LINE1_LINE_HEIGHT.toDp() }
    val line2MinHeightDp = with(density) { LINE2_LINE_HEIGHT.toDp() }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .then(if (showBackdrop) Modifier.background(palette.surface) else Modifier),
        contentAlignment = Alignment.Center
    ) {
        if (showBackdrop) {
            AuraBackdrop(isDark = isDark)
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .offset(y = INTRO_OPTICAL_CENTER_OFFSET_Y)
                .graphicsLayer { alpha = contentAlpha.value },
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics(mergeDescendants = false) {
                        contentDescription = talkbackWelcome
                    },
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = line1MinHeightDp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = line1Text,
                        color = palette.textSecondary,
                        fontSize = LINE1_FONT_SIZE,
                        fontWeight = FontWeight.Normal,
                        lineHeight = LINE1_LINE_HEIGHT,
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .clearAndSetSemantics {}
                            .drawCursorOverlay(
                                enabled = cursorVisible && activeCursorLine == 1,
                                blinkPhase = blinkPhaseState?.value ?: 0f,
                                layout = line1Layout,
                                visibleText = line1Text,
                                fallbackFontSizePx = with(density) { LINE1_FONT_SIZE.toPx() },
                                cursorColor = palette.textPrimary
                            ),
                        onTextLayout = { line1Layout = it }
                    )
                }

                Spacer(modifier = Modifier.height(6.dp))

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = line2MinHeightDp),
                    contentAlignment = Alignment.Center
                ) {
                    AutoShrinkSingleLineText(
                        text = line2Text,
                        measureText = line2Full,
                        color = palette.textPrimary,
                        maxFontSize = LINE2_MAX_FONT_SIZE,
                        minFontSize = LINE2_MIN_FONT_SIZE,
                        fontWeight = FontWeight.Medium,
                        explicitLineHeight = LINE2_LINE_HEIGHT,
                        letterSpacing = LINE2_LETTER_SPACING,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                        textModifier = Modifier
                            .clearAndSetSemantics {}
                            .drawCursorOverlay(
                                enabled = cursorVisible && activeCursorLine == 2,
                                blinkPhase = blinkPhaseState?.value ?: 0f,
                                layout = line2Layout,
                                visibleText = line2Text,
                                fallbackFontSizePx = with(density) {
                                    (line2Layout?.layoutInput?.style?.fontSize ?: LINE2_MAX_FONT_SIZE).toPx()
                                },
                                cursorColor = palette.textPrimary
                            ),
                        onTextLayout = { line2Layout = it }
                    )
                }
            }

            Spacer(modifier = Modifier.height(40.dp))

            // Non-clickable thin linear progress line
            Box(
                modifier = Modifier
                    .width(LOADER_WIDTH)
                    .height(LOADER_HEIGHT)
                    .graphicsLayer { alpha = loaderAlpha.value }
                    .clip(CircleShape)
                    .background(palette.borderStrong)
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxHeight()
                        .fillMaxWidth(fraction = loaderProgress.value.coerceIn(0f, 1f))
                        .clip(CircleShape)
                        .background(palette.textPrimary)
                )
            }
        }
    }
}

/**
 * Draws the typewriter cursor in draw phase outside the text's layout width so centered lines
 * never shift horizontally while characters appear or when the cursor moves between lines.
 */
private fun Modifier.drawCursorOverlay(
    enabled: Boolean,
    blinkPhase: Float,
    layout: TextLayoutResult?,
    visibleText: String,
    fallbackFontSizePx: Float,
    cursorColor: Color
): Modifier = drawWithContent {
    drawContent()
    if (!enabled) return@drawWithContent
    // Hard step on/off every 500ms: phase < 1f is ON, phase >= 1f is OFF
    if (blinkPhase >= 1f) return@drawWithContent

    val lineLayout = layout
    val fontSizePx = lineLayout?.layoutInput?.style?.fontSize?.toPx() ?: fallbackFontSizePx
    val cursorHeight = fontSizePx * 0.95f
    val baselineY = if (lineLayout != null && lineLayout.lineCount > 0) {
        lineLayout.getLineBaseline(0)
    } else {
        (size.height + cursorHeight * 0.72f) / 2f
    }
    val textRightX = if (visibleText.isEmpty() || lineLayout == null || lineLayout.lineCount == 0) {
        0f
    } else {
        lineLayout.getLineRight(0)
    }

    val topY = (baselineY + fontSizePx * 0.06f) - cursorHeight
    drawRect(
        color = cursorColor,
        topLeft = Offset(x = textRightX + CURSOR_LEFT_MARGIN.toPx(), y = topY),
        size = Size(width = CURSOR_WIDTH.toPx(), height = cursorHeight)
    )
}
