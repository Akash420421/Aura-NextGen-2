package com.example.gemini.data.live

/**
 * Pure normalized 0..1000 coordinate conversion (PRD FR-3).
 *
 * Normalized coordinates originate from the capture bitmap the model actually saw
 * (already oriented in the frame's rotation). Rotation mismatch is handled by
 * `FrameFreshness.decide`, not inside this helper.
 */
object NormCoord {
    const val MAX_NORM = 1000

    fun isValid(nx: Int?, ny: Int?): Boolean =
        nx != null && ny != null && nx in 0..MAX_NORM && ny in 0..MAX_NORM

    fun toPixels(nx: Int, ny: Int, displayW: Int, displayH: Int): Pair<Float, Float> {
        if (displayW <= 0 || displayH <= 0) return 0f to 0f
        val maxX = (displayW - 1).coerceAtLeast(0).toFloat()
        val maxY = (displayH - 1).coerceAtLeast(0).toFloat()
        val px = ((nx / 1000f) * displayW).coerceIn(0f, maxX)
        val py = ((ny / 1000f) * displayH).coerceIn(0f, maxY)
        return px to py
    }

    fun toNormBounds(
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        displayW: Int,
        displayH: Int
    ): List<Int>? {
        if (displayW <= 0 || displayH <= 0) return null
        fun normX(v: Int): Int = ((v.toFloat() / displayW.toFloat()) * 1000f).toInt().coerceIn(0, MAX_NORM)
        fun normY(v: Int): Int = ((v.toFloat() / displayH.toFloat()) * 1000f).toInt().coerceIn(0, MAX_NORM)
        return listOf(normX(left), normY(top), normX(right), normY(bottom))
    }
}
