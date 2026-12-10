package com.example.gemini.ui.components

import android.animation.ValueAnimator
import android.content.Context
import android.provider.Settings
import androidx.compose.animation.core.EaseInOut
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.StartOffset
import androidx.compose.animation.core.StartOffsetType
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import com.example.gemini.theme.isAppInDarkTheme
import com.example.gemini.theme.onboardingPalette
import kotlin.math.max

/**
 * Pure geometry and motion constants for [AuraBackdrop].
 * Keeping math helpers here allows deterministic JVM testing alongside Compose rendering.
 */
object AuraBackdropSpec {
    const val DESIGN_WIDTH = 380f
    const val DESIGN_HEIGHT = 820f

    const val DASH_ON_DP = 3f
    const val DASH_OFF_DP = 9f
    const val DASH_CYCLE_DP = DASH_ON_DP + DASH_OFF_DP
    const val DASH_FLOW_UNITS_DP = 240f

    const val RING_INNER_DIAMETER_DP = 130f
    const val RING_OUTER_DIAMETER_DP = 210f
    const val RING_TOP_RIGHT_Y_DP = 60f
    const val RING_BOTTOM_LEFT_BOTTOM_OFFSET_DP = 120f

    const val RING_ANIM_DURATION_MS = 8000
    const val RING_OFFSET_OUTER_MS = 4000
    const val RING_OFFSET_TR_INNER_MS = 2000
    const val RING_OFFSET_BL_INNER_MS = 5000

    const val FLOW_DURATION_L1_L5_MS = 26000
    const val FLOW_DURATION_L2_L4_MS = 38000
    const val FLOW_DURATION_L3_MS = 31000

    const val SWAY_GROUP_A_DURATION_MS = 11000
    const val SWAY_GROUP_B_DURATION_MS = 15000

    val RING_TR_INNER_COLOR = Color(0xFF6366F1).copy(alpha = 0.50f)
    val RING_TR_OUTER_COLOR = Color(0xFF8B5CF6).copy(alpha = 0.30f)
    val RING_BL_INNER_COLOR = Color(0xFF22A878).copy(alpha = 0.50f)
    val RING_BL_OUTER_COLOR = Color(0xFF3B82F6).copy(alpha = 0.30f)

    val LINE_COLOR_L1 = Color(0xFF3B82F6).copy(alpha = 0.50f)
    val LINE_COLOR_L2 = Color(0xFF8B5CF6).copy(alpha = 0.50f)
    val LINE_COLOR_L3 = Color(0xFF22A878).copy(alpha = 0.50f)
    val LINE_COLOR_L4 = Color(0xFFEC4899).copy(alpha = 0.50f)
    val LINE_COLOR_L5 = Color(0xFF6366F1).copy(alpha = 0.50f)

    @Immutable
    data class SliceTransform(
        val scale: Float,
        val offsetX: Float,
        val offsetY: Float
    ) {
        fun mapX(x: Float): Float = x * scale + offsetX
        fun mapY(y: Float): Float = y * scale + offsetY
    }

    fun computeSliceTransform(width: Float, height: Float): SliceTransform {
        val scale = max(width / DESIGN_WIDTH, height / DESIGN_HEIGHT)
        val offsetX = (width - DESIGN_WIDTH * scale) / 2f
        val offsetY = (height - DESIGN_HEIGHT * scale) / 2f
        return SliceTransform(scale = scale, offsetX = offsetX, offsetY = offsetY)
    }
}

/**
 * Returns true when system animator duration scale is disabled (0x) or platform animators are off.
 */
fun isReducedMotionEnabled(context: Context): Boolean {
    val scale = runCatching {
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
    }.getOrDefault(1f)
    if (scale == 0f) return true
    return if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
        !ValueAnimator.areAnimatorsEnabled()
    } else {
        false
    }
}

@Stable
class AuraBackdropState internal constructor(
    internal val reducedMotion: Boolean,
    internal val outerRingProgress: State<Float>,
    internal val topRightInnerRingProgress: State<Float>,
    internal val bottomLeftInnerRingProgress: State<Float>,
    internal val dashFlow15: State<Float>,
    internal val dashFlow24: State<Float>,
    internal val dashFlow3: State<Float>,
    internal val swayGroupA: State<Float>,
    internal val swayGroupB: State<Float>
)

/**
 * Hoistable backdrop animation clock/state. Hoisting above onboarding crossfades ensures the
 * corner rings and wavy dotted paths stay visually continuous without resetting or jumping.
 */
@Composable
fun rememberAuraBackdropState(
    reducedMotion: Boolean = isReducedMotionEnabled(LocalContext.current)
): AuraBackdropState {
    if (reducedMotion) {
        val staticOne = remember { mutableFloatStateOf(0.5f) }
        val staticZero = remember { mutableFloatStateOf(0f) }
        return remember(reducedMotion) {
            AuraBackdropState(
                reducedMotion = true,
                outerRingProgress = staticOne,
                topRightInnerRingProgress = staticOne,
                bottomLeftInnerRingProgress = staticOne,
                dashFlow15 = staticZero,
                dashFlow24 = staticZero,
                dashFlow3 = staticZero,
                swayGroupA = staticZero,
                swayGroupB = staticZero
            )
        }
    }

    val transition = rememberInfiniteTransition(label = "auraBackdropTransition")

    val outerRing = transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = AuraBackdropSpec.RING_ANIM_DURATION_MS, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
            initialStartOffset = StartOffset(AuraBackdropSpec.RING_OFFSET_OUTER_MS, StartOffsetType.FastForward)
        ),
        label = "outerRing"
    )
    val topRightInner = transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = AuraBackdropSpec.RING_ANIM_DURATION_MS, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
            initialStartOffset = StartOffset(AuraBackdropSpec.RING_OFFSET_TR_INNER_MS, StartOffsetType.FastForward)
        ),
        label = "topRightInner"
    )
    val bottomLeftInner = transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = AuraBackdropSpec.RING_ANIM_DURATION_MS, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
            initialStartOffset = StartOffset(AuraBackdropSpec.RING_OFFSET_BL_INNER_MS, StartOffsetType.FastForward)
        ),
        label = "bottomLeftInner"
    )

    val dashFlow15 = transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = AuraBackdropSpec.FLOW_DURATION_L1_L5_MS, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "dashFlow15"
    )
    val dashFlow24 = transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = AuraBackdropSpec.FLOW_DURATION_L2_L4_MS, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "dashFlow24"
    )
    val dashFlow3 = transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = AuraBackdropSpec.FLOW_DURATION_L3_MS, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "dashFlow3"
    )

    val swayA = transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = AuraBackdropSpec.SWAY_GROUP_A_DURATION_MS, easing = EaseInOut),
            repeatMode = RepeatMode.Reverse
        ),
        label = "swayGroupA"
    )
    val swayB = transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = AuraBackdropSpec.SWAY_GROUP_B_DURATION_MS, easing = EaseInOut),
            repeatMode = RepeatMode.Reverse
        ),
        label = "swayGroupB"
    )

    return remember(reducedMotion) {
        AuraBackdropState(
            reducedMotion = false,
            outerRingProgress = outerRing,
            topRightInnerRingProgress = topRightInner,
            bottomLeftInnerRingProgress = bottomLeftInner,
            dashFlow15 = dashFlow15,
            dashFlow24 = dashFlow24,
            dashFlow3 = dashFlow3,
            swayGroupA = swayA,
            swayGroupB = swayB
        )
    }
}

private class CachedBackdropPaths {
    var lastSize: Size = Size.Unspecified
    val l1 = Path()
    val l2 = Path()
    val l3 = Path()
    val l4 = Path()
    val l5 = Path()

    fun ensureBuilt(size: Size) {
        if (lastSize == size) return
        lastSize = size
        val t = AuraBackdropSpec.computeSliceTransform(size.width, size.height)

        // L1: M(-20,270) C(70,225)(110,300)(190,255) S(320,150)(410,175) -> S c1=(270,210)
        l1.reset()
        l1.moveTo(t.mapX(-20f), t.mapY(270f))
        l1.cubicTo(t.mapX(70f), t.mapY(225f), t.mapX(110f), t.mapY(300f), t.mapX(190f), t.mapY(255f))
        l1.cubicTo(t.mapX(270f), t.mapY(210f), t.mapX(320f), t.mapY(150f), t.mapX(410f), t.mapY(175f))

        // L2: M(130,-10) C(165,55)(95,105)(150,185)
        l2.reset()
        l2.moveTo(t.mapX(130f), t.mapY(-10f))
        l2.cubicTo(t.mapX(165f), t.mapY(55f), t.mapX(95f), t.mapY(105f), t.mapX(150f), t.mapY(185f))

        // L3: M(-30,585) C(40,625)(125,540)(205,590) S(330,665)(410,610) -> S c1=(285,640)
        l3.reset()
        l3.moveTo(t.mapX(-30f), t.mapY(585f))
        l3.cubicTo(t.mapX(40f), t.mapY(625f), t.mapX(125f), t.mapY(540f), t.mapX(205f), t.mapY(590f))
        l3.cubicTo(t.mapX(285f), t.mapY(640f), t.mapX(330f), t.mapY(665f), t.mapX(410f), t.mapY(610f))

        // L4: M(290,840) C(255,780)(330,735)(292,670)
        l4.reset()
        l4.moveTo(t.mapX(290f), t.mapY(840f))
        l4.cubicTo(t.mapX(255f), t.mapY(780f), t.mapX(330f), t.mapY(735f), t.mapX(292f), t.mapY(670f))

        // L5: M(-10,715) C(90,670)(160,760)(260,705) S(360,640)(410,665) -> S c1=(360,650)
        l5.reset()
        l5.moveTo(t.mapX(-10f), t.mapY(715f))
        l5.cubicTo(t.mapX(90f), t.mapY(670f), t.mapX(160f), t.mapY(760f), t.mapX(260f), t.mapY(705f))
        l5.cubicTo(t.mapX(360f), t.mapY(650f), t.mapX(360f), t.mapY(640f), t.mapX(410f), t.mapY(665f))
    }
}

/**
 * Shared decorative backdrop for Aura AI onboarding screens.
 * Uses draw-phase state reads only inside [drawBehind] to maintain 60fps without frame recomposition.
 */
@Composable
fun AuraBackdrop(
    modifier: Modifier = Modifier,
    state: AuraBackdropState = rememberAuraBackdropState(),
    isDark: Boolean = isAppInDarkTheme(),
    colorful: Boolean = false
) {
    val palette = onboardingPalette(isDark)
    val cachedPaths = remember { CachedBackdropPaths() }

    Spacer(
        modifier = modifier
            .fillMaxSize()
            .clearAndSetSemantics {}
            .drawBehind {
                if (size.width <= 0f || size.height <= 0f) return@drawBehind
                cachedPaths.ensureBuilt(size)

                val strokePx = 1.dp.toPx()
                val ringStroke = Stroke(width = strokePx)
                val lineStrokePx = if (colorful) 1.2.dp.toPx() else strokePx
                val dashIntervals = floatArrayOf(
                    AuraBackdropSpec.DASH_ON_DP.dp.toPx(),
                    AuraBackdropSpec.DASH_OFF_DP.dp.toPx()
                )
                val dashPeriodPx = AuraBackdropSpec.DASH_FLOW_UNITS_DP.dp.toPx()

                // 1. Two half-visible corner circle groups (top-right and bottom-left only)
                val topRightCenter = Offset(size.width, AuraBackdropSpec.RING_TOP_RIGHT_Y_DP.dp.toPx())
                val bottomLeftCenter = Offset(0f, size.height - AuraBackdropSpec.RING_BOTTOM_LEFT_BOTTOM_OFFSET_DP.dp.toPx())

                val innerRadius = (AuraBackdropSpec.RING_INNER_DIAMETER_DP / 2f).dp.toPx()
                val outerRadius = (AuraBackdropSpec.RING_OUTER_DIAMETER_DP / 2f).dp.toPx()

                drawAnimatedRing(
                    center = topRightCenter,
                    baseRadius = outerRadius,
                    baseColor = if (colorful) AuraBackdropSpec.RING_TR_OUTER_COLOR else palette.ringOuter,
                    stroke = ringStroke,
                    progress = state.outerRingProgress.value,
                    reducedMotion = state.reducedMotion
                )
                drawAnimatedRing(
                    center = topRightCenter,
                    baseRadius = innerRadius,
                    baseColor = if (colorful) AuraBackdropSpec.RING_TR_INNER_COLOR else palette.borderStrong,
                    stroke = ringStroke,
                    progress = state.topRightInnerRingProgress.value,
                    reducedMotion = state.reducedMotion
                )

                drawAnimatedRing(
                    center = bottomLeftCenter,
                    baseRadius = outerRadius,
                    baseColor = if (colorful) AuraBackdropSpec.RING_BL_OUTER_COLOR else palette.ringOuter,
                    stroke = ringStroke,
                    progress = state.outerRingProgress.value,
                    reducedMotion = state.reducedMotion
                )
                drawAnimatedRing(
                    center = bottomLeftCenter,
                    baseRadius = innerRadius,
                    baseColor = if (colorful) AuraBackdropSpec.RING_BL_INNER_COLOR else palette.borderStrong,
                    stroke = ringStroke,
                    progress = state.bottomLeftInnerRingProgress.value,
                    reducedMotion = state.reducedMotion
                )

                // 2. Five tilted, wavy dotted lines with dash flow & two gentle sway groups
                val swayX = 7.dp.toPx()
                val swayY = (-9).dp.toPx()
                val swayDeg = 1.2f

                val pA = state.swayGroupA.value
                val pB = state.swayGroupB.value

                val phase15 = if (state.reducedMotion) 0f else -(state.dashFlow15.value * dashPeriodPx)
                val phase24 = if (state.reducedMotion) 0f else +(state.dashFlow24.value * dashPeriodPx)
                val phase3 = if (state.reducedMotion) 0f else -(state.dashFlow3.value * dashPeriodPx)

                val stroke15 = Stroke(
                    width = lineStrokePx,
                    cap = StrokeCap.Butt,
                    pathEffect = PathEffect.dashPathEffect(dashIntervals, phase15)
                )
                val stroke24 = Stroke(
                    width = lineStrokePx,
                    cap = StrokeCap.Butt,
                    pathEffect = PathEffect.dashPathEffect(dashIntervals, phase24)
                )
                val stroke3 = Stroke(
                    width = lineStrokePx,
                    cap = StrokeCap.Butt,
                    pathEffect = PathEffect.dashPathEffect(dashIntervals, phase3)
                )

                // Group A: L1, L2, L3
                withTransform({
                    if (!state.reducedMotion) {
                        translate(left = swayX * pA, top = swayY * pA)
                        rotate(degrees = swayDeg * pA, pivot = center)
                    }
                }) {
                    drawPath(path = cachedPaths.l1, color = if (colorful) AuraBackdropSpec.LINE_COLOR_L1 else palette.borderStrong, style = stroke15)
                    drawPath(path = cachedPaths.l2, color = if (colorful) AuraBackdropSpec.LINE_COLOR_L2 else palette.borderStrong, style = stroke24)
                    drawPath(path = cachedPaths.l3, color = if (colorful) AuraBackdropSpec.LINE_COLOR_L3 else palette.borderStrong, style = stroke3)
                }

                // Group B: L4, L5 (opposite sway direction)
                withTransform({
                    if (!state.reducedMotion) {
                        translate(left = -swayX * pB, top = -swayY * pB)
                        rotate(degrees = -swayDeg * pB, pivot = center)
                    }
                }) {
                    drawPath(path = cachedPaths.l4, color = if (colorful) AuraBackdropSpec.LINE_COLOR_L4 else palette.borderStrong, style = stroke24)
                    drawPath(path = cachedPaths.l5, color = if (colorful) AuraBackdropSpec.LINE_COLOR_L5 else palette.borderStrong, style = stroke15)
                }
            }
    )
}

private fun DrawScope.drawAnimatedRing(
    center: Offset,
    baseRadius: Float,
    baseColor: androidx.compose.ui.graphics.Color,
    stroke: Stroke,
    progress: Float,
    reducedMotion: Boolean
) {
    val scale = if (reducedMotion) 1f else (0.93f + (1.07f - 0.93f) * progress)
    val alphaFactor = if (reducedMotion) 1f else (0.55f + (1.0f - 0.55f) * progress)
    drawCircle(
        color = baseColor.copy(alpha = baseColor.alpha * alphaFactor),
        radius = baseRadius * scale,
        center = center,
        style = stroke
    )
}
