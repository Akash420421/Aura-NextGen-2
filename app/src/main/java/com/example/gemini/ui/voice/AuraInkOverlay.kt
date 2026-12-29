package com.example.gemini.ui.voice

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.PixelFormat
import android.graphics.RectF
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.TextPaint
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.PathInterpolator
import com.example.gemini.data.live.NormCoord
import com.example.gemini.data.live.VoiceDiagnostics
import com.example.gemini.data.live.VoiceFeatureFlags
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/** Fixed named palette for model-drawn ink (PRD FR-8). Arbitrary ARGB strings are rejected. */
enum class InkColor(val key: String, val argb: Int, val darkTextOnCard: Boolean = false) {
    RED("red", 0xFFEF4444.toInt()),
    GREEN("green", 0xFF22C55E.toInt()),
    BLUE("blue", 0xFF3B82F6.toInt()),
    YELLOW("yellow", 0xFFFACC15.toInt(), darkTextOnCard = true),
    WHITE("white", 0xFFFFFFFF.toInt(), darkTextOnCard = true),
    BLACK("black", 0xFF111827.toInt()),
    ORANGE("orange", 0xFFF97316.toInt()),
    CYAN("cyan", 0xFF06B6D4.toInt());

    companion object {
        fun fromName(raw: String?): InkColor {
            val clean = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()
            return values().firstOrNull { it.key == clean } ?: YELLOW
        }
    }
}

enum class InkSize(val key: String, val textSp: Float, val strokeDp: Float, val arrowHeadDp: Float) {
    S("S", 14f, 3f, 11f),
    M("M", 18f, 4f, 14f),
    L("L", 24f, 6f, 18f);

    companion object {
        fun fromName(raw: String?): InkSize {
            val clean = raw?.trim()?.uppercase(Locale.ROOT).orEmpty()
            return values().firstOrNull { it.key == clean } ?: M
        }
    }
}

enum class InkKind {
    TEXT,
    BOX,
    HIGHLIGHT,
    ARROW
}

data class InkMark(
    val id: Long,
    val kind: InkKind,
    val text: String? = null,
    val boxNorm: List<Int>,
    val color: InkColor = InkColor.YELLOW,
    val size: InkSize = InkSize.M,
    val createdAtElapsedMs: Long,
    var expiresAtElapsedMs: Long,
    val epoch: Long
)

/**
 * Pure JVM-testable store for ink marks (PRD FR-8 / FR-8A).
 * - Max 12 marks with FIFO eviction
 * - Sliding 60s expiry (each draw refreshes all live marks)
 * - Epoch-based clearing (follow-up user speech alone does NOT clear marks)
 * - Monotonic generation counter for barge-in cancellation
 */
class InkMarkStore(
    private val clockElapsedMs: () -> Long = { SystemClock.elapsedRealtime() }
) {
    companion object {
        const val MAX_MARKS = 12
        const val TTL_MS = 60_000L
        const val TEXT_MAX_CHARS = 240
        const val EXCLUSION_MIN_X = 840
        const val EXCLUSION_MIN_Y = 740
    }

    data class AddResult(
        val mark: InkMark,
        val evictedCount: Int,
        val clearedPriorEpoch: Boolean,
        val generation: Long
    )

    private val lock = Any()
    private val marks = ArrayDeque<InkMark>(MAX_MARKS)
    private val nextId = AtomicLong(0L)
    val generation = AtomicLong(0L)

    @Volatile
    var foregroundPkgAtDraw: String = ""
        private set

    fun add(
        kind: InkKind,
        boxNorm: List<Int>,
        text: String? = null,
        color: InkColor = InkColor.YELLOW,
        size: InkSize = InkSize.M,
        currentEpoch: Long,
        foregroundPkg: String = ""
    ): AddResult = synchronized(lock) {
        val now = clockElapsedMs()
        sweepExpiredLocked(now)

        var clearedPriorEpoch = false
        if (foregroundPkg.isNotBlank() && foregroundPkgAtDraw.isNotBlank() && foregroundPkg != foregroundPkgAtDraw) {
            marks.clear()
            clearedPriorEpoch = true
            generation.incrementAndGet()
        } else if (marks.isNotEmpty() && marks.any { it.epoch < currentEpoch }) {
            marks.clear()
            clearedPriorEpoch = true
            generation.incrementAndGet()
        }
        if (foregroundPkg.isNotBlank()) {
            foregroundPkgAtDraw = foregroundPkg
        }

        // Sliding 60s TTL: refresh every live mark on each new draw
        val nextExpiry = now + TTL_MS
        for (existing in marks) {
            existing.expiresAtElapsedMs = nextExpiry
        }

        var evicted = 0
        while (marks.size >= MAX_MARKS) {
            marks.removeFirst()
            evicted++
        }

        val mark = InkMark(
            id = nextId.incrementAndGet(),
            kind = kind,
            text = text?.take(TEXT_MAX_CHARS),
            boxNorm = boxNorm,
            color = color,
            size = size,
            createdAtElapsedMs = now,
            expiresAtElapsedMs = nextExpiry,
            epoch = currentEpoch
        )
        marks.addLast(mark)
        AddResult(mark, evicted, clearedPriorEpoch, generation.get())
    }

    fun sweepExpired(nowMs: Long = clockElapsedMs()): Int = synchronized(lock) {
        sweepExpiredLocked(nowMs)
    }

    private fun sweepExpiredLocked(nowMs: Long): Int {
        var removed = 0
        while (marks.isNotEmpty() && marks.first().expiresAtElapsedMs <= nowMs) {
            marks.removeFirst()
            removed++
        }
        if (removed == 0 && marks.isNotEmpty()) {
            val it = marks.iterator()
            while (it.hasNext()) {
                if (it.next().expiresAtElapsedMs <= nowMs) {
                    it.remove()
                    removed++
                }
            }
        }
        if (marks.isEmpty()) foregroundPkgAtDraw = ""
        return removed
    }

    fun earliestExpiryMs(): Long? = synchronized(lock) {
        marks.minOfOrNull { it.expiresAtElapsedMs }
    }

    fun snapshot(): List<InkMark> = synchronized(lock) { marks.toList() }

    fun isEmpty(): Boolean = synchronized(lock) { marks.isEmpty() }

    fun clear(): Int = synchronized(lock) {
        val count = marks.size
        marks.clear()
        foregroundPkgAtDraw = ""
        generation.incrementAndGet()
        count
    }

    fun bumpGeneration(): Long = generation.incrementAndGet()
}

/**
 * Fullscreen non-touchable Canvas ink overlay (PRD FR-8 & FR-8A).
 *
 * Uses the `AgyVoiceBubble` `TYPE_APPLICATION_OVERLAY` window pattern without Compose per-stroke.
 * Capture suppression stays enabled by default because `ScreenCaptureManager` uses
 * `VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR` without `FLAG_OWN_CONTENT_ONLY`.
 */
object AuraInkOverlay {
    private const val TAG = "AuraInkOverlay"

    /** Flip to false only after Phase 1b device verification proves ink is absent from frames. */
    const val INK_CAPTURE_SUPPRESSION_NEEDED: Boolean = true

    data class DrawOutcome(
        val ok: Boolean,
        val code: String,
        val message: String,
        val markId: Long? = null,
        val truncated: Boolean = false
    )

    val store = InkMarkStore()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var windowManager: WindowManager? = null
    private var overlayView: InkCanvasView? = null
    private var temporarilyHidden = false
    private var sweepRunnable: Runnable? = null

    fun isOverlayVisible(): Boolean {
        val view = overlayView ?: return false
        return view.windowToken != null && view.visibility == View.VISIBLE && !temporarilyHidden && !store.isEmpty()
    }

    fun isAnyOverlayVisible(): Boolean = isOverlayVisible() || PetCompanionOverlay.isVisible()

    fun setVisibleForCapture(visible: Boolean) {
        runOnMain {
            temporarilyHidden = !visible
            overlayView?.visibility = if (visible && !store.isEmpty()) View.VISIBLE else View.INVISIBLE
        }
        PetCompanionOverlay.setVisibleForCapture(visible)
    }

    fun drawText(
        context: Context,
        text: String,
        xNorm: Int,
        yNorm: Int,
        colorName: String?,
        sizeName: String?,
        epoch: Long,
        foregroundPkg: String
    ): DrawOutcome {
        val clean = text.trim()
        if (clean.isBlank()) {
            return DrawOutcome(false, "execution_failed", "draw_text requires non-blank text.")
        }
        if (!NormCoord.isValid(xNorm, yNorm)) {
            return DrawOutcome(false, "execution_failed", "draw_text requires x,y in 0..1000.")
        }
        val truncated = clean.length > InkMarkStore.TEXT_MAX_CHARS
        return drawInternal(
            context = context,
            kind = InkKind.TEXT,
            boxNorm = listOf(xNorm, yNorm),
            text = clean,
            color = InkColor.fromName(colorName),
            size = InkSize.fromName(sizeName),
            epoch = epoch,
            foregroundPkg = foregroundPkg,
            truncated = truncated
        )
    }

    fun drawBox(
        context: Context,
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        colorName: String?,
        sizeName: String?,
        epoch: Long,
        foregroundPkg: String
    ): DrawOutcome {
        if (!NormCoord.isValid(x1, y1) || !NormCoord.isValid(x2, y2)) {
            return DrawOutcome(false, "execution_failed", "draw_box requires x1,y1,x2,y2 in 0..1000.")
        }
        return drawInternal(
            context = context,
            kind = InkKind.BOX,
            boxNorm = listOf(minOf(x1, x2), minOf(y1, y2), maxOf(x1, x2), maxOf(y2, y1)),
            text = null,
            color = InkColor.fromName(colorName),
            size = InkSize.fromName(sizeName),
            epoch = epoch,
            foregroundPkg = foregroundPkg
        )
    }

    fun drawArrow(
        context: Context,
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        colorName: String?,
        sizeName: String?,
        epoch: Long,
        foregroundPkg: String
    ): DrawOutcome {
        if (!NormCoord.isValid(x1, y1) || !NormCoord.isValid(x2, y2)) {
            return DrawOutcome(false, "execution_failed", "draw_arrow requires x1,y1,x2,y2 in 0..1000.")
        }
        return drawInternal(
            context = context,
            kind = InkKind.ARROW,
            boxNorm = listOf(x1, y1, x2, y2),
            text = null,
            color = InkColor.fromName(colorName),
            size = InkSize.fromName(sizeName),
            epoch = epoch,
            foregroundPkg = foregroundPkg
        )
    }

    fun drawHighlight(
        context: Context,
        xNorm: Int,
        yNorm: Int,
        wNorm: Int?,
        hNorm: Int?,
        colorName: String?,
        epoch: Long,
        foregroundPkg: String
    ): DrawOutcome {
        if (!NormCoord.isValid(xNorm, yNorm)) {
            return DrawOutcome(false, "execution_failed", "draw_highlight requires x,y in 0..1000.")
        }
        val rx = ((wNorm ?: 110).coerceIn(20, 600)) / 2
        val ry = ((hNorm ?: 68).coerceIn(20, 600)) / 2
        return drawInternal(
            context = context,
            kind = InkKind.HIGHLIGHT,
            boxNorm = listOf(xNorm, yNorm, rx, ry),
            text = null,
            color = InkColor.fromName(colorName),
            size = InkSize.M,
            epoch = epoch,
            foregroundPkg = foregroundPkg
        )
    }

    fun clearInk(reason: String = "tool") {
        val cleared = store.clear()
        if (cleared > 0) VoiceDiagnostics.incCounter("ink_cleared")
        VoiceDiagnostics.logActionEvent("ink", "clear", "reason=$reason count=$cleared")
        runOnMain {
            cancelSweep()
            overlayView?.cancelAnimations(countAsCancelled = reason.contains("barge"))
            overlayView?.visibility = View.INVISIBLE
            overlayView?.invalidate()
        }
    }

    fun bumpGenerationForBargeIn() {
        store.clear()
        runOnMain {
            cancelSweep()
            overlayView?.cancelAnimations(countAsCancelled = true)
            overlayView?.visibility = View.INVISIBLE
            overlayView?.invalidate()
        }
    }

    fun removeOverlay() {
        store.clear()
        temporarilyHidden = false
        runOnMain {
            cancelSweep()
            val v = overlayView ?: return@runOnMain
            v.cancelAnimations(countAsCancelled = false)
            runCatching { windowManager?.removeView(v) }
                .onFailure { Log.w(TAG, "removeView failed: ${it.message}") }
            overlayView = null
        }
    }

    private fun drawInternal(
        context: Context,
        kind: InkKind,
        boxNorm: List<Int>,
        text: String?,
        color: InkColor,
        size: InkSize,
        epoch: Long,
        foregroundPkg: String,
        truncated: Boolean = false
    ): DrawOutcome {
        val app = context.applicationContext
        if (!Settings.canDrawOverlays(app)) {
            return DrawOutcome(
                ok = false,
                code = "overlay_permission_required",
                message = "Overlay permission is required to draw ink on screen."
            )
        }
        val added = store.add(
            kind = kind,
            boxNorm = boxNorm,
            text = text,
            color = color,
            size = size,
            currentEpoch = epoch,
            foregroundPkg = foregroundPkg
        )
        VoiceDiagnostics.incCounter("ink_marks_drawn")
        if (added.evictedCount > 0) {
            VoiceDiagnostics.incCounter("ink_marks_evicted", added.evictedCount.toLong())
        }
        var attachError: String? = null
        val animate = VoiceFeatureFlags.animatedInk.value
        val gen = added.generation
        runOnMainSync {
            val view = ensureAttached(app)
            if (view == null) {
                attachError = "Could not attach ink overlay window."
                return@runOnMainSync
            }
            if (added.clearedPriorEpoch) {
                view.cancelAnimations(countAsCancelled = false)
            }
            if (!temporarilyHidden) view.visibility = View.VISIBLE
            if (animate) {
                view.startAnimation(added.mark, gen)
            } else {
                view.invalidate()
            }
            scheduleNextSweep()
        }
        attachError?.let {
            return DrawOutcome(false, "execution_failed", it)
        }
        val msg = buildString {
            append("Drew ${kind.name.lowercase(Locale.ROOT)} mark #${added.mark.id} (${color.key}).")
            if (truncated) append(" Text was truncated to ${InkMarkStore.TEXT_MAX_CHARS} chars.")
        }
        return DrawOutcome(true, "success", msg, markId = added.mark.id, truncated = truncated)
    }

    private fun ensureAttached(app: Context): InkCanvasView? {
        overlayView?.let { if (it.windowToken != null) return it }
        val wm = (windowManager ?: (app.getSystemService(Context.WINDOW_SERVICE) as? WindowManager))
            ?.also { windowManager = it } ?: return null
        val view = InkCanvasView(app, store)
        val type = if (Build.VERSION.SDK_INT >= 26) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }
        return try {
            wm.addView(view, params)
            overlayView = view
            view
        } catch (e: Exception) {
            Log.w(TAG, "Failed to add ink overlay window: ${e.message}")
            null
        }
    }

    private fun scheduleNextSweep() {
        cancelSweep()
        val earliest = store.earliestExpiryMs() ?: return
        val delayMs = (earliest - SystemClock.elapsedRealtime()).coerceAtLeast(50L)
        val r = Runnable {
            val expired = store.sweepExpired()
            if (expired > 0) VoiceDiagnostics.incCounter("ink_marks_expired", expired.toLong())
            if (store.isEmpty()) {
                overlayView?.visibility = View.INVISIBLE
            }
            overlayView?.invalidate()
            scheduleNextSweep()
        }
        sweepRunnable = r
        mainHandler.postDelayed(r, delayMs)
    }

    private fun cancelSweep() {
        sweepRunnable?.let { mainHandler.removeCallbacks(it) }
        sweepRunnable = null
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block()
        else mainHandler.post(block)
    }

    private fun runOnMainSync(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
            return
        }
        val latch = java.util.concurrent.CountDownLatch(1)
        mainHandler.post {
            try {
                block()
            } finally {
                latch.countDown()
            }
        }
        runCatching { latch.await(400L, java.util.concurrent.TimeUnit.MILLISECONDS) }
    }

    private class InkCanvasView(
        context: Context,
        private val store: InkMarkStore
    ) : View(context) {
        private val density = resources.displayMetrics.density
        private val scaledDensity = resources.displayMetrics.scaledDensity
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
        private val path = Path()
        private val drawnPath = Path()
        private val pathMeasure = PathMeasure()
        private val rectF = RectF()
        private val animators = mutableMapOf<Long, ValueAnimator>()
        private val progressMap = mutableMapOf<Long, Float>()
        private val genMap = mutableMapOf<Long, Long>()

        fun startAnimation(mark: InkMark, gen: Long) {
            val durationMs = when (mark.kind) {
                InkKind.BOX, InkKind.ARROW -> 520L
                InkKind.HIGHLIGHT -> 660L // 420ms draw + 240ms single pulse
                InkKind.TEXT -> (350L + (mark.text?.length ?: 0) * 6L).coerceIn(350L, 700L)
            }
            progressMap[mark.id] = 0f
            genMap[mark.id] = gen
            animators.remove(mark.id)?.cancel()
            val anim = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = durationMs
                interpolator = PathInterpolator(0.4f, 0f, 0.2f, 1f)
                addUpdateListener { va ->
                    if (genMap[mark.id] != store.generation.get()) {
                        va.cancel()
                        animators.remove(mark.id)
                        progressMap.remove(mark.id)
                        genMap.remove(mark.id)
                        VoiceDiagnostics.incCounter("ink_animations_cancelled")
                        return@addUpdateListener
                    }
                    progressMap[mark.id] = (va.animatedValue as Float).coerceIn(0f, 1f)
                    if (progressMap[mark.id] == 1f) {
                        animators.remove(mark.id)
                        progressMap.remove(mark.id)
                        genMap.remove(mark.id)
                    }
                    invalidate()
                }
            }
            animators[mark.id] = anim
            anim.start()
            invalidate()
        }

        fun cancelAnimations(countAsCancelled: Boolean) {
            if (countAsCancelled && animators.isNotEmpty()) {
                VoiceDiagnostics.incCounter("ink_animations_cancelled", animators.size.toLong())
            }
            animators.values.forEach { it.cancel() }
            animators.clear()
            progressMap.clear()
            genMap.clear()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width
            val h = height
            if (w <= 0 || h <= 0) return
            val marks = store.snapshot()
            for (m in marks) {
                val progress = progressMap[m.id] ?: 1f
                when (m.kind) {
                    InkKind.BOX -> drawBoxMark(canvas, m, w, h, progress)
                    InkKind.ARROW -> drawArrowMark(canvas, m, w, h, progress)
                    InkKind.HIGHLIGHT -> drawHighlightMark(canvas, m, w, h, progress)
                    InkKind.TEXT -> drawTextMark(canvas, m, w, h, progress)
                }
            }
        }

        private fun drawBoxMark(canvas: Canvas, m: InkMark, w: Int, h: Int, progress: Float) {
            if (m.boxNorm.size < 4) return
            val pad = 6f * density
            val (x1, y1) = NormCoord.toPixels(m.boxNorm[0], m.boxNorm[1], w, h)
            val (x2, y2) = NormCoord.toPixels(m.boxNorm[2], m.boxNorm[3], w, h)
            rectF.set(
                (x1 - pad).coerceAtLeast(0f),
                (y1 - pad).coerceAtLeast(0f),
                (x2 + pad).coerceAtMost(w.toFloat()),
                (y2 + pad).coerceAtMost(h.toFloat())
            )
            paint.color = m.color.argb
            paint.strokeWidth = m.size.strokeDp * density
            if (progress >= 1f) {
                canvas.drawRoundRect(rectF, 6f * density, 6f * density, paint)
            } else {
                path.reset()
                path.addRoundRect(rectF, 6f * density, 6f * density, Path.Direction.CW)
                pathMeasure.setPath(path, false)
                drawnPath.reset()
                pathMeasure.getSegment(0f, pathMeasure.length * progress, drawnPath, true)
                canvas.drawPath(drawnPath, paint)
            }
        }

        private fun drawArrowMark(canvas: Canvas, m: InkMark, w: Int, h: Int, progress: Float) {
            if (m.boxNorm.size < 4) return
            val (x1, y1) = NormCoord.toPixels(m.boxNorm[0], m.boxNorm[1], w, h)
            val (x2, y2) = NormCoord.toPixels(m.boxNorm[2], m.boxNorm[3], w, h)
            val angle = atan2((y2 - y1).toDouble(), (x2 - x1).toDouble())
            val headLen = m.size.arrowHeadDp * density
            val leftX = (x2 - headLen * cos(angle - Math.PI / 6.0)).toFloat()
            val leftY = (y2 - headLen * sin(angle - Math.PI / 6.0)).toFloat()
            val rightX = (x2 - headLen * cos(angle + Math.PI / 6.0)).toFloat()
            val rightY = (y2 - headLen * sin(angle + Math.PI / 6.0)).toFloat()

            path.reset()
            path.moveTo(x1, y1)
            path.lineTo(x2, y2)
            path.moveTo(leftX, leftY)
            path.lineTo(x2, y2)
            path.lineTo(rightX, rightY)

            paint.color = m.color.argb
            paint.strokeWidth = m.size.strokeDp * density
            if (progress >= 1f) {
                canvas.drawPath(path, paint)
            } else {
                val pShaft = (progress / 0.72f).coerceIn(0f, 1f)
                val endX = x1 + (x2 - x1) * pShaft
                val endY = y1 + (y2 - y1) * pShaft
                canvas.drawLine(x1, y1, endX, endY, paint)
                if (progress > 0.72f) {
                    val pHead = ((progress - 0.72f) / 0.28f).coerceIn(0f, 1f)
                    canvas.drawLine(x2, y2, x2 + (leftX - x2) * pHead, y2 + (leftY - y2) * pHead, paint)
                    canvas.drawLine(x2, y2, x2 + (rightX - x2) * pHead, y2 + (rightY - y2) * pHead, paint)
                }
            }
        }

        private fun drawHighlightMark(canvas: Canvas, m: InkMark, w: Int, h: Int, progress: Float) {
            if (m.boxNorm.size < 4) return
            val (cx, cy) = NormCoord.toPixels(m.boxNorm[0], m.boxNorm[1], w, h)
            val rx = (m.boxNorm[2] / 1000f) * w
            val ry = (m.boxNorm[3] / 1000f) * h
            rectF.set(cx - rx, cy - ry, cx + rx, cy + ry)

            val baseStroke = 5f * density
            val drawFrac = (progress / 0.64f).coerceIn(0f, 1f)
            val pulseScale = if (progress > 0.64f) {
                val pt = (progress - 0.64f) / 0.36f
                1f + 0.35f * sin(pt * Math.PI).toFloat()
            } else {
                1f
            }
            paint.color = m.color.argb
            paint.strokeWidth = baseStroke * pulseScale
            if (drawFrac >= 1f) {
                canvas.drawOval(rectF, paint)
            } else {
                path.reset()
                path.addOval(rectF, Path.Direction.CW)
                pathMeasure.setPath(path, false)
                drawnPath.reset()
                pathMeasure.getSegment(0f, pathMeasure.length * drawFrac, drawnPath, true)
                canvas.drawPath(drawnPath, paint)
            }
        }

        private fun drawTextMark(canvas: Canvas, m: InkMark, w: Int, h: Int, progress: Float) {
            val fullText = m.text ?: return
            if (m.boxNorm.size < 2) return
            textPaint.textSize = m.size.textSp * scaledDensity
            textPaint.color = if (m.color.darkTextOnCard) Color.BLACK else Color.WHITE

            val pad = 10f * density
            val corner = 12f * density
            val maxCardW = w * 0.72f
            val maxTextW = (maxCardW - 2f * pad).coerceAtLeast(60f)

            val wrapped = wrapLines(fullText, maxTextW, maxLines = 4)
            val lineH = textPaint.fontMetrics.let { it.descent - it.ascent }
            val textW = wrapped.maxOfOrNull { textPaint.measureText(it) } ?: 40f
            val cardW = min(maxCardW, textW + 2f * pad)
            val cardH = wrapped.size * lineH + 2f * pad

            var (anchorX, anchorY) = NormCoord.toPixels(m.boxNorm[0], m.boxNorm[1], w, h)
            // Keep draw_text clear of the bottom-right exclusion zone
            val exX = (InkMarkStore.EXCLUSION_MIN_X / 1000f) * w
            val exY = (InkMarkStore.EXCLUSION_MIN_Y / 1000f) * h
            if (anchorX + cardW > exX && anchorY + cardH > exY) {
                anchorX = (exX - cardW - 6f * density).coerceAtLeast(8f * density)
            }
            val left = anchorX.coerceIn(6f * density, (w - cardW - 6f * density).coerceAtLeast(6f * density))
            val top = anchorY.coerceIn(6f * density, (h - cardH - 6f * density).coerceAtLeast(6f * density))
            rectF.set(left, top, left + cardW, top + cardH)

            val bgAlpha = if (progress < 1f) ((progress / 0.25f).coerceIn(0f, 1f) * 255).toInt() else 255
            bgPaint.color = if (m.color == InkColor.BLACK) 0x8C000000.toInt() else m.color.argb
            if (m.color != InkColor.BLACK) {
                // Soft backdrop so outline/text stays legible on busy screens
                bgPaint.color = Color.argb((bgAlpha * 0.88f).toInt(), Color.red(m.color.argb), Color.green(m.color.argb), Color.blue(m.color.argb))
            } else {
                bgPaint.color = Color.argb((bgAlpha * 0.55f).toInt(), 0, 0, 0)
            }
            canvas.drawRoundRect(rectF, corner, corner, bgPaint)

            val totalChars = wrapped.sumOf { it.length }
            val visibleChars = if (progress >= 1f) totalChars else (totalChars * progress).toInt()
            var remaining = visibleChars
            var y = top + pad - textPaint.fontMetrics.ascent
            for (line in wrapped) {
                if (remaining <= 0) break
                val piece = if (remaining >= line.length) line else line.substring(0, remaining)
                canvas.drawText(piece, left + pad, y, textPaint)
                remaining -= line.length
                y += lineH
            }
        }

        private fun wrapLines(text: String, maxWidth: Float, maxLines: Int): List<String> {
            val out = mutableListOf<String>()
            val words = text.replace('\n', ' ').split(Regex("""\s+""")).filter { it.isNotBlank() }
            if (words.isEmpty()) return listOf(text)
            var current = StringBuilder()
            var idx = 0
            while (idx < words.size) {
                val word = words[idx]
                val candidate = if (current.isEmpty()) word else "$current $word"
                if (textPaint.measureText(candidate) <= maxWidth) {
                    current = StringBuilder(candidate)
                    idx++
                } else if (current.isEmpty()) {
                    val fit = textPaint.breakText(word, true, maxWidth, null).coerceAtLeast(1)
                    out += word.substring(0, fit)
                    if (out.size >= maxLines) break
                    val rest = word.substring(fit)
                    if (rest.isNotEmpty()) current = StringBuilder(rest)
                    idx++
                } else {
                    out += current.toString()
                    current = StringBuilder()
                    if (out.size >= maxLines) break
                }
            }
            if (current.isNotEmpty() && out.size < maxLines) out += current.toString()
            if (idx < words.size && out.isNotEmpty()) {
                val last = out.last()
                val ell = if (last.length > 3) last.dropLast(1).trimEnd() + "…" else "$last…"
                out[out.lastIndex] = ell
            }
            return out.ifEmpty { listOf(text.take(40)) }
        }
    }
}
