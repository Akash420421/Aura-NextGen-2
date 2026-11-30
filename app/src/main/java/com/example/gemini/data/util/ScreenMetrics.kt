package com.example.gemini.data.util

import android.content.Context
import android.os.Build
import android.util.DisplayMetrics
import android.view.WindowInsets
import android.view.WindowManager

/**
 * Reads physical screen metrics including system bar insets (WindowMetrics on API 30+,
 * real DisplayMetrics fallback on older devices) so gesture builders never touch
 * navigation or status bar edge zones.
 */
object ScreenMetrics {

    data class Bounds(
        val widthPx: Int,
        val heightPx: Int,
        val insetTopPx: Int,
        val insetBottomPx: Int,
        val insetLeftPx: Int,
        val insetRightPx: Int
    ) {
        val usableTopPx: Float get() = insetTopPx.coerceAtLeast((heightPx * 0.06f).toInt()).toFloat()
        val usableBottomPx: Float get() = (heightPx - insetBottomPx.coerceAtLeast((heightPx * 0.06f).toInt())).toFloat()
            .coerceAtLeast(usableTopPx + 120f)
        val usableHeightPx: Float get() = (usableBottomPx - usableTopPx).coerceAtLeast(120f)
    }

    fun getBounds(context: Context): Bounds {
        val app = context.applicationContext
        val wm = app.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && wm != null) {
            val metrics = runCatching { wm.currentWindowMetrics }.getOrNull()
            val rect = metrics?.bounds
            if (rect != null && rect.width() > 0 && rect.height() > 0) {
                val insets = runCatching {
                    metrics.windowInsets.getInsetsIgnoringVisibility(
                        WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
                    )
                }.getOrNull()
                return Bounds(
                    widthPx = rect.width(),
                    heightPx = rect.height(),
                    insetTopPx = insets?.top ?: 0,
                    insetBottomPx = insets?.bottom ?: 0,
                    insetLeftPx = insets?.left ?: 0,
                    insetRightPx = insets?.right ?: 0
                )
            }
        }

        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm?.defaultDisplay?.getRealMetrics(dm)
        if (dm.widthPixels <= 0 || dm.heightPixels <= 0) {
            dm.setTo(app.resources.displayMetrics)
        }
        val w = dm.widthPixels.coerceAtLeast(240)
        val h = dm.heightPixels.coerceAtLeast(320)
        return Bounds(
            widthPx = w,
            heightPx = h,
            insetTopPx = (h * 0.05f).toInt(),
            insetBottomPx = (h * 0.07f).toInt(),
            insetLeftPx = 0,
            insetRightPx = 0
        )
    }
}
