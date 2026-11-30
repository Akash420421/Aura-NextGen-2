package com.example.gemini.data.actions.scroll

import android.content.Context
import com.example.gemini.data.automation.AccessibilityGestureMath
import com.example.gemini.data.util.ScreenMetrics
import java.util.Locale

/**
 * Builds inset-safe gesture plans for [dispatchGesture] fallback scrolling using
 * real [ScreenMetrics] dimensions and system bar insets.
 * Defaults match standard touch physics:
 * - Scroll Down (content moves up): ~75% -> 25% usable height, center X, 450ms
 * - Scroll Up (content moves down): ~25% -> 75% usable height, center X, 450ms
 */
object ScrollGestureBuilder {

    fun buildScrollMotion(
        context: Context,
        direction: String,
        intensityOrDistance: String = "normal"
    ): Pair<AccessibilityGestureMath.SwipeMotionPlan, Long> {
        val bounds = ScreenMetrics.getBounds(context)
        val w = bounds.widthPx.toFloat()
        val top = bounds.usableTopPx
        val bottom = bounds.usableBottomPx
        val spanY = bounds.usableHeightPx

        val level = intensityOrDistance.trim().lowercase(Locale.ROOT)
        val (topFrac, bottomFrac, totalDurMs) = when (level) {
            "low", "small", "short" -> Triple(0.36f, 0.64f, 340L)
            "high", "large", "long", "fast" -> Triple(0.16f, 0.84f, 320L)
            else -> Triple(0.24f, 0.76f, 450L)
        }

        val dir = direction.trim().lowercase(Locale.ROOT)
        val (sX, sY, eX, eY) = when (dir) {
            "up" -> listOf(w * 0.50f, top + spanY * topFrac, w * 0.50f, top + spanY * bottomFrac)
            "left" -> listOf(w * 0.82f, top + spanY * 0.50f, w * 0.18f, top + spanY * 0.50f)
            "right" -> listOf(w * 0.18f, top + spanY * 0.50f, w * 0.82f, top + spanY * 0.50f)
            else -> listOf(w * 0.50f, top + spanY * bottomFrac, w * 0.50f, top + spanY * topFrac)
        }

        val startPt = AccessibilityGestureMath.clampPoint(sX, sY, bounds.widthPx, bounds.heightPx, marginPx = 24f)
        val endPt = AccessibilityGestureMath.clampPoint(eX, eY, bounds.widthPx, bounds.heightPx, marginPx = 24f)
        val engagePt = AccessibilityGestureMath.clampPoint(
            startPt.x + (endPt.x - startPt.x) * 0.18f,
            startPt.y + (endPt.y - startPt.y) * 0.18f,
            bounds.widthPx,
            bounds.heightPx,
            marginPx = 24f
        )
        val engageMs = (totalDurMs * 0.25f).toLong().coerceIn(50L, 120L)
        val flingMs = (totalDurMs - engageMs).coerceAtLeast(120L)
        return AccessibilityGestureMath.SwipeMotionPlan(startPt, engagePt, engageMs, endPt, flingMs) to totalDurMs
    }
}
