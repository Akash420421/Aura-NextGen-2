package com.example.gemini.ui.visi

import kotlin.math.PI
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.random.Random

/**
 * Pure Kotlin (zero Android imports, JVM-testable) catalog, feeling classifier,
 * visibility policy, and smooth 60 FPS roaming physics for the Visi companion.
 *
 * Verified directly against `app/src/main/assets/visi/visi-face.js` (`56/56` pairs allowed).
 */
object VisiCompanionLogic {

    data class VisiFigure(val id: String, val label: String, val head: String, val body: String)
    data class VisiPart(val id: String, val label: String)
    data class PadPoint(val pleasure: Float, val arousal: Float, val dominance: Float)
    data class FeelingResult(val name: String, val pad: PadPoint)

    const val DEFAULT_HEAD = "capsule"
    const val DEFAULT_BODY = "slight"
    const val DEFAULT_SIZE_DP = 104

    val FIGURES: List<VisiFigure> = listOf(
        VisiFigure("visitor", "Visitor", "capsule", "slight"),
        VisiFigure("keeper", "Keeper", "small", "mountain"),
        VisiFigure("sprout", "Sprout", "big", "slight"),
        VisiFigure("sentinel", "Sentinel", "block", "square"),
        VisiFigure("lantern", "Lantern", "pebble", "column"),
        VisiFigure("flame", "Flame", "drop", "taper"),
        VisiFigure("warden", "Warden", "dome", "square"),
    )

    val HEADS: List<VisiPart> = listOf(
        VisiPart("small", "Small"),
        VisiPart("capsule", "Capsule"),
        VisiPart("big", "Big"),
        VisiPart("block", "Block"),
        VisiPart("pebble", "Pebble"),
        VisiPart("drop", "Drop"),
        VisiPart("dome", "Dome"),
        VisiPart("loaf", "Loaf"),
    )

    val BODIES: List<VisiPart> = listOf(
        VisiPart("mountain", "Mountain"),
        VisiPart("column", "Column"),
        VisiPart("square", "Square"),
        VisiPart("longneck", "Long neck"),
        VisiPart("slight", "Slight"),
        VisiPart("shrug", "Shrug"),
        VisiPart("taper", "Taper"),
    )

    private val HEAD_IDS = HEADS.map { it.id }.toSet()
    private val BODY_IDS = BODIES.map { it.id }.toSet()

    fun normalizeHead(raw: String?): String =
        raw?.lowercase()?.takeIf { it in HEAD_IDS } ?: DEFAULT_HEAD

    fun normalizeBody(raw: String?): String =
        raw?.lowercase()?.takeIf { it in BODY_IDS } ?: DEFAULT_BODY

    fun figureFor(head: String, body: String): VisiFigure? =
        FIGURES.firstOrNull { it.head == head && it.body == body }

    fun resolveDisplayLabel(head: String, body: String): String {
        figureFor(head, body)?.let { return it.label }
        val hLabel = HEADS.firstOrNull { it.id == head }?.label ?: head
        val bLabel = BODIES.firstOrNull { it.id == body }?.label ?: body
        return "$hLabel · $bLabel"
    }

    /** Exact visibility table so the Visi companion appears ONLY on Chat page or when app is backgrounded. */
    enum class SurfaceTarget { NONE, IN_APP_CHAT, BACKGROUND_OVERLAY }

    fun decideSurface(
        enabled: Boolean,
        appVisible: Boolean,
        onChatScreen: Boolean,
        voiceTabActive: Boolean,
        voiceLiveActive: Boolean,
        voiceCallActive: Boolean,
        drawerOpen: Boolean,
        settingsOpen: Boolean,
        canDrawOverlays: Boolean
    ): SurfaceTarget {
        if (!enabled) return SurfaceTarget.NONE
        if (voiceLiveActive || voiceCallActive) return SurfaceTarget.NONE
        return if (!appVisible) {
            if (canDrawOverlays) SurfaceTarget.BACKGROUND_OVERLAY else SurfaceTarget.NONE
        } else {
            if (onChatScreen && !voiceTabActive && !drawerOpen && !settingsOpen) {
                SurfaceTarget.IN_APP_CHAT
            } else {
                SurfaceTarget.NONE
            }
        }
    }

    /** Lightweight offline Hinglish + English feeling classifier returning PAD coordinates for Visi. */
    private val PAD_MAP: Map<String, PadPoint> = mapOf(
        "calm" to PadPoint(0.25f, -0.35f, 0.25f),
        "warm" to PadPoint(0.55f, 0.05f, 0.2f),
        "curious" to PadPoint(0.30f, 0.40f, 0.10f),
        "unsure" to PadPoint(-0.25f, 0.15f, -0.45f),
        "delighted" to PadPoint(0.85f, 0.65f, 0.35f),
        "startled" to PadPoint(-0.15f, 0.85f, -0.35f),
        "angry" to PadPoint(-0.75f, 0.70f, 0.40f),
        "deflated" to PadPoint(-0.65f, -0.45f, -0.55f),
        "neutral" to PadPoint(0.0f, 0.0f, 0.0f),
    )

    private val DELIGHT_TERMS = listOf(
        "awesome", "great", "perfect", "done!", "passed", "shipped", "success", "congrats",
        "amazing", "yay", "woohoo", "love it", "fixed!", "badhiya", "zabardast", "mast",
        "shandaar", "badiya", "ho gaya", "ban gaya", "mil gaya"
    )
    private val ERROR_TERMS = listOf(
        "error", "failed", "exception", "crash", "broken", "unable to", "cannot", "denied",
        "timeout", "nahi hua", "galat", "fail ho", "bug", "stuck"
    )
    private val ANGRY_TERMS = listOf(
        "furious", "angry", "terrible", "hate", "worst", "bakwas", "gussa", "frustrat"
    )
    private val STARTLED_TERMS = listOf(
        "whoa", "wait!", "warning", "caution", "careful", "critical", "arey", "arre", "omg", "oh!"
    )
    private val UNSURE_TERMS = listOf(
        "maybe", "perhaps", "not sure", "unclear", "ambiguous", "might", "could be",
        "shayad", "pakka nahi", "confused", "doubt"
    )
    private val CURIOUS_TERMS = listOf(
        "how ", "why ", "what ", "which ", "let's check", "let me check", "checking",
        "kaise", "kyu", "kya ", "dekhte", "check kar", "analyze", "investigat"
    )
    private val CALM_TERMS = listOf(
        "sure", "no problem", "okay", "alright", "relax", "summary", "here is", "here's",
        "theek hai", "haan", "simple", "ready"
    )

    fun classifyFeeling(
        text: String?,
        isStreaming: Boolean,
        isWorking: Boolean
    ): FeelingResult {
        val sample = text?.trim()?.takeLast(320)?.lowercase().orEmpty()
        if (isWorking) {
            return FeelingResult("curious", PAD_MAP.getValue("curious"))
        }
        if (sample.isNotEmpty()) {
            val matched = when {
                ANGRY_TERMS.any { sample.contains(it) } -> "angry"
                ERROR_TERMS.any { sample.contains(it) } -> "deflated"
                STARTLED_TERMS.any { sample.contains(it) } -> "startled"
                DELIGHT_TERMS.any { sample.contains(it) } -> "delighted"
                UNSURE_TERMS.any { sample.contains(it) } -> "unsure"
                CURIOUS_TERMS.any { sample.contains(it) } || sample.endsWith("?") -> "curious"
                CALM_TERMS.any { sample.contains(it) } -> "calm"
                else -> if (isStreaming) "curious" else "warm"
            }
            return FeelingResult(matched, PAD_MAP.getValue(matched))
        }
        val fallback = if (isStreaming) "curious" else "warm"
        return FeelingResult(fallback, PAD_MAP.getValue(fallback))
    }

    /** Clamped viewport bounds for the floating pet window. */
    data class RoamBounds(
        val minX: Float,
        val maxX: Float,
        val minY: Float,
        val maxY: Float
    ) {
        fun clampX(x: Float): Float = if (maxX <= minX) minX else x.coerceIn(minX, maxX)
        fun clampY(y: Float): Float = if (maxY <= minY) minY else y.coerceIn(minY, maxY)
        fun width(): Float = (maxX - minX).coerceAtLeast(0f)
        fun height(): Float = (maxY - minY).coerceAtLeast(0f)
    }

    data class RoamFrame(
        val x: Float,
        val y: Float,
        val tiltDeg: Float,
        val gazeX: Float,
        val gazeY: Float
    )

    /**
     * Smooth 60 FPS roaming state machine:
     * - Glides along cubic-eased paths to random waypoints (sometimes softly peeking near an edge).
     * - Adds gentle floating sine bobbing while dwelling or traveling.
     * - Reports eye gaze target (-1..1) and subtle tilt angle toward motion.
     * - Yields cleanly to user drags and resumes wandering after a brief calm pause.
     */
    class VisiRoamPlanner(private val random: Random = Random.Default) {
        var curX: Float = 0f
            private set
        var curY: Float = 0f
            private set
        private var startX: Float = 0f
        private var startY: Float = 0f
        private var targetX: Float = 0f
        private var targetY: Float = 0f
        private var moving: Boolean = false
        private var elapsedSec: Float = 0f
        private var segmentSec: Float = 2.5f
        private var dwellRemainingSec: Float = 1.6f
        private var bobPhase: Float = 0f
        private var initialized: Boolean = false
        private var idleGazeX: Float = 0f
        private var idleGazeY: Float = 0f

        fun resetPosition(x: Float, y: Float, bounds: RoamBounds, dwellSec: Float = 2.4f) {
            curX = bounds.clampX(x)
            curY = bounds.clampY(y)
            startX = curX
            startY = curY
            targetX = curX
            targetY = curY
            moving = false
            elapsedSec = 0f
            dwellRemainingSec = dwellSec.coerceAtLeast(0.4f)
            initialized = true
        }

        fun onUserDragged(x: Float, y: Float, bounds: RoamBounds) {
            resetPosition(x, y, bounds, dwellSec = 3.6f)
        }

        fun step(dtSecRaw: Float, bounds: RoamBounds, roamEnabled: Boolean): RoamFrame {
            val dt = dtSecRaw.coerceIn(0f, 0.08f)
            if (!initialized) {
                // Default resting start: bottom-right comfortable spot
                resetPosition(bounds.maxX - 8f, bounds.maxY - 24f, bounds, dwellSec = 1.5f)
            } else {
                curX = bounds.clampX(curX)
                curY = bounds.clampY(curY)
            }

            bobPhase = (bobPhase + dt * 2.1f) % (2f * PI.toFloat())
            val bobOffsetY = sin(bobPhase.toDouble()).toFloat() * 5.5f

            if (!roamEnabled) {
                moving = false
                return RoamFrame(
                    x = curX,
                    y = bounds.clampY(curY + bobOffsetY * 0.6f),
                    tiltDeg = sin((bobPhase * 0.5f).toDouble()).toFloat() * 1.4f,
                    gazeX = 0f,
                    gazeY = 0f
                )
            }

            if (!moving) {
                dwellRemainingSec -= dt
                if (dwellRemainingSec <= 0f && (bounds.width() > 24f || bounds.height() > 24f)) {
                    pickNextWaypoint(bounds)
                }
                return RoamFrame(
                    x = curX,
                    y = bounds.clampY(curY + bobOffsetY),
                    tiltDeg = sin((bobPhase * 0.5f).toDouble()).toFloat() * 2.0f,
                    gazeX = idleGazeX,
                    gazeY = idleGazeY
                )
            }

            elapsedSec += dt
            val t = (elapsedSec / segmentSec.coerceAtLeast(0.5f)).coerceIn(0f, 1f)
            val eased = cubicInOut(t)
            val prevX = curX
            val prevY = curY
            curX = bounds.clampX(startX + (targetX - startX) * eased)
            curY = bounds.clampY(startY + (targetY - startY) * eased)

            val vx = if (dt > 1e-4f) (curX - prevX) / dt else 0f
            val vy = if (dt > 1e-4f) (curY - prevY) / dt else 0f
            val speed = hypot(vx.toDouble(), vy.toDouble()).toFloat()
            val tilt = (vx / 260f * 7.5f).coerceIn(-8.5f, 8.5f)
            val gx = if (speed > 8f) (vx / speed * 0.72f).coerceIn(-0.9f, 0.9f) else idleGazeX
            // Screen +Y is downward; Visi +Y looks upward.
            val gy = if (speed > 8f) (-vy / speed * 0.55f).coerceIn(-0.7f, 0.7f) else idleGazeY

            if (t >= 1f) {
                moving = false
                // Occasional longer calm rest; look slightly toward center of screen when near an edge.
                dwellRemainingSec = 2.2f + random.nextFloat() * 2.8f
                val midX = (bounds.minX + bounds.maxX) * 0.5f
                idleGazeX = when {
                    curX < midX - bounds.width() * 0.25f -> 0.35f
                    curX > midX + bounds.width() * 0.25f -> -0.35f
                    else -> (random.nextFloat() - 0.5f) * 0.35f
                }
                idleGazeY = (random.nextFloat() - 0.5f) * 0.2f
            }

            return RoamFrame(
                x = curX,
                y = bounds.clampY(curY + bobOffsetY),
                tiltDeg = tilt,
                gazeX = gx,
                gazeY = gy
            )
        }

        private fun pickNextWaypoint(bounds: RoamBounds) {
            startX = curX
            startY = curY
            val midX = (bounds.minX + bounds.maxX) * 0.5f
            val onLeft = curX < midX
            val roll = random.nextFloat()
            val minDist = (bounds.width() * 0.18f).coerceAtMost(bounds.width() * 0.8f)
            // 35% of the time glide across to the opposite horizontal edge for a playful peeking vibe.
            var nx = when {
                roll < 0.35f -> {
                    if (onLeft) bounds.maxX - random.nextFloat() * (bounds.width() * 0.10f)
                    else bounds.minX + random.nextFloat() * (bounds.width() * 0.10f)
                }
                else -> bounds.minX + random.nextFloat() * bounds.width()
            }
            var ny = bounds.minY + random.nextFloat() * bounds.height()
            // Avoid tiny unnoticeable hops when there is plenty of viewport room.
            if (hypot((nx - startX).toDouble(), (ny - startY).toDouble()).toFloat() < minDist) {
                nx = if (onLeft) bounds.maxX - random.nextFloat() * (bounds.width() * 0.18f)
                else bounds.minX + random.nextFloat() * (bounds.width() * 0.18f)
            }
            targetX = bounds.clampX(nx)
            targetY = bounds.clampY(ny)
            val dist = hypot((targetX - startX).toDouble(), (targetY - startY).toDouble()).toFloat()
            // Calm cruising speed (~115..165 px/sec scaled by distance)
            val speed = 115f + random.nextFloat() * 55f
            segmentSec = (dist / speed).coerceIn(1.3f, 4.2f)
            elapsedSec = 0f
            moving = true
        }

        private fun cubicInOut(t: Float): Float {
            val u = t.coerceIn(0f, 1f)
            return if (u < 0.5f) 4f * u * u * u else 1f - (-2f * u + 2f).let { it * it * it } / 2f
        }
    }

    /** Computes a smooth edge-peeking gentle cosine sway factor when near the viewport edges. */
    fun isNearHorizontalEdge(x: Float, bounds: RoamBounds, thresholdPx: Float = 24f): Boolean =
        (x - bounds.minX) <= thresholdPx || (bounds.maxX - x) <= thresholdPx

    /** Utility used by tests and UI to verify valid head/body combinations. */
    fun allPairCount(): Int = HEADS.size * BODIES.size
}
