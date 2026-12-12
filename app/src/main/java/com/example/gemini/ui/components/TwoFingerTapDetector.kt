package com.example.gemini.ui.components

import android.view.MotionEvent
import kotlin.math.hypot

/**
 * A quick tap with two fingers anywhere on the screen: the second finger lands soon after the first, neither moves
 * and both are lifted quickly. Fed every touch of the window (Activity.dispatchTouchEvent), before any page sees it.
 * Anything else (a pinch, a scroll, a hold, a third finger) is left alone.
 */
class TwoFingerTapDetector(private val touchSlopPx: Float) {
    private var tracking = false
    private var twoDown = false
    private var downTime = 0L
    private val startX = FloatArray(2)
    private val startY = FloatArray(2)
    private val ids = IntArray(2)

    /** Two fingers are down (or one of them just lifted), neither moved, and it is still quick enough to be a tap. */
    fun isTapCandidate(ev: MotionEvent): Boolean = tracking && twoDown && ev.eventTime - downTime <= TAP_MS

    /** True on the last finger's lift that completes a two-finger tap. */
    fun onTouch(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                tracking = true
                twoDown = false
                downTime = ev.eventTime
                ids[0] = ev.getPointerId(0)
                startX[0] = ev.x
                startY[0] = ev.y
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (!tracking) return false
                if (twoDown || ev.pointerCount != 2 || ev.eventTime - downTime > SECOND_FINGER_MS) {
                    tracking = false
                    return false
                }
                val i = ev.actionIndex
                ids[1] = ev.getPointerId(i)
                startX[1] = ev.getX(i)
                startY[1] = ev.getY(i)
                twoDown = true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!tracking) return false
                for (n in 0 until if (twoDown) 2 else 1) {
                    val i = ev.findPointerIndex(ids[n])
                    if (i < 0) continue
                    if (hypot(ev.getX(i) - startX[n], ev.getY(i) - startY[n]) > touchSlopPx) {
                        tracking = false
                        return false
                    }
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (tracking && !twoDown) tracking = false
            }
            MotionEvent.ACTION_UP -> {
                val tap = tracking && twoDown && ev.eventTime - downTime <= TAP_MS
                tracking = false
                return tap
            }
            MotionEvent.ACTION_CANCEL -> tracking = false
        }
        return false
    }

    private companion object {
        const val SECOND_FINGER_MS = 200L
        const val TAP_MS = 400L
    }
}
