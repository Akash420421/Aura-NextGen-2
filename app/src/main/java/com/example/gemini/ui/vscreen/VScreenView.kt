package com.example.gemini.ui.vscreen

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import com.example.gemini.data.vscreen.VScreen

/**
 * The live picture of the virtual screen: draws its newest frame (a hardware bitmap, no pixel copy) fitted into the
 * view, at most 30 times a second and only while attached, and passes touches through to the display.
 */
class VScreenView(context: Context) : View(context) {
    private var frame: Bitmap? = null
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val matrix = Matrix()
    private var lastDraw = 0L
    @Volatile private var pending = false

    /** Where the picture sits in the view: logical display pixel = (view - offset) / scale. */
    private var scale = 1f
    private var offX = 0f
    private var offY = 0f
    private var downTime = 0L

    private val onFrame: () -> Unit = {
        if (!pending) {
            pending = true
            postInvalidateOnAnimation()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        VScreen.addFrameListener(onFrame)
        invalidate()
    }

    override fun onDetachedFromWindow() {
        VScreen.removeFrameListener(onFrame)
        frame = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val now = SystemClock.uptimeMillis()
        if (pending && now - lastDraw < 33) {
            // over 30 fps: draw the newest one a bit later
            postInvalidateDelayed(33 - (now - lastDraw))
        } else if (pending || frame == null) {
            pending = false
            lastDraw = now
            VScreen.hardwareFrame()?.let { frame = it }
        }
        val b = frame ?: return
        val s = VScreen.state.value
        if (!s.running) return
        val lw = s.logicalWidth.toFloat()
        val lh = s.logicalHeight.toFloat()
        if (lw <= 0 || lh <= 0) return
        scale = minOf(width / lw, height / lh)
        offX = (width - lw * scale) / 2
        offY = (height - lh * scale) / 2
        matrix.set(VScreen.bufferToLogical(s.rotation, b.width, b.height))
        matrix.postScale(scale, scale)
        matrix.postTranslate(offX, offY)
        if (b.isHardwareAccelerated() && !canvas.isHardwareAccelerated) return
        canvas.drawBitmap(b, matrix, paint)
    }

    private fun Bitmap.isHardwareAccelerated() = config == Bitmap.Config.HARDWARE

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val s = VScreen.state.value
        if (!s.running) return false
        val x = ((event.x - offX) / scale).coerceIn(0f, s.logicalWidth - 1f)
        val y = ((event.y - offY) / scale).coerceIn(0f, s.logicalHeight - 1f)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downTime = SystemClock.uptimeMillis()
                parent?.requestDisallowInterceptTouchEvent(true)
                VScreen.motionAsync(MotionEvent.ACTION_DOWN, x, y, downTime)
            }
            MotionEvent.ACTION_MOVE -> VScreen.motionAsync(MotionEvent.ACTION_MOVE, x, y, downTime)
            MotionEvent.ACTION_UP -> VScreen.motionAsync(MotionEvent.ACTION_UP, x, y, downTime)
            MotionEvent.ACTION_CANCEL -> VScreen.motionAsync(MotionEvent.ACTION_CANCEL, x, y, downTime)
            else -> return true
        }
        return true
    }
}
