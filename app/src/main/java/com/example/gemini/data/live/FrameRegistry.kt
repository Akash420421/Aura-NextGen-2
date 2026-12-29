package com.example.gemini.data.live

import com.example.gemini.data.automation.agent.ScreenSignature
import java.util.concurrent.atomic.AtomicLong

enum class FrameSource {
    STREAMING,
    SNAPSHOT
}

enum class Freshness {
    FRESH,
    STALE,
    UNKNOWN
}

data class FrameRecord(
    val frameId: Long,
    val sentAtElapsedMs: Long,
    val frameHash: Long,
    val a11yRevision: Long,
    val a11yTimestampMs: Long,
    val foregroundPkg: String,
    val captureWidthPx: Int,
    val captureHeightPx: Int,
    val rotation: Int,
    val source: FrameSource,
    val subSource: String,
    val signature: ScreenSignature? = null
)

/**
 * Ring buffer of the last 16 frames actually sent to Gemini Live (PRD FR-1).
 * Thread-safe and exception-safe so metadata tracking can never disrupt media streaming.
 */
object FrameRegistry {
    const val CAPACITY = 16
    const val SNAPSHOT_MAX_AGE_MS = 20_000L

    private val nextId = AtomicLong(0L)
    private val lock = Any()
    private val ring = ArrayDeque<FrameRecord>(CAPACITY)

    fun record(
        sentAtElapsedMs: Long,
        frameHash: Long,
        a11yRevision: Long,
        a11yTimestampMs: Long,
        foregroundPkg: String,
        captureWidthPx: Int,
        captureHeightPx: Int,
        rotation: Int,
        source: FrameSource,
        subSource: String = source.name,
        signature: ScreenSignature? = null
    ): FrameRecord? = runCatching {
        val rec = FrameRecord(
            frameId = nextId.incrementAndGet(),
            sentAtElapsedMs = sentAtElapsedMs,
            frameHash = frameHash,
            a11yRevision = a11yRevision,
            a11yTimestampMs = a11yTimestampMs,
            foregroundPkg = foregroundPkg,
            captureWidthPx = captureWidthPx,
            captureHeightPx = captureHeightPx,
            rotation = rotation,
            source = source,
            subSource = subSource,
            signature = signature
        )
        synchronized(lock) {
            if (ring.size >= CAPACITY) ring.removeFirst()
            ring.addLast(rec)
        }
        rec
    }.getOrNull()

    fun latest(): FrameRecord? = synchronized(lock) { ring.lastOrNull() }

    fun snapshot(): List<FrameRecord> = synchronized(lock) { ring.toList() }

    fun clear() {
        synchronized(lock) { ring.clear() }
    }

    internal fun resetForTests() {
        synchronized(lock) { ring.clear() }
        nextId.set(0L)
    }
}

/**
 * Pure freshness decision table (PRD FR-2).
 *
 * Revision alone never rejects a tap: clock ticks and harmless redraws stay FRESH when
 * `ScreenSignature.isEquivalentTo` agrees (clock strings are normalized to `<T>`).
 */
object FrameFreshness {
    fun decide(
        reg: FrameRecord?,
        nowRev: Long,
        nowPkg: String,
        nowSig: ScreenSignature?,
        nowRotation: Int,
        nowCaptureWidthPx: Int = reg?.captureWidthPx ?: 0,
        nowCaptureHeightPx: Int = reg?.captureHeightPx ?: 0,
        screenAvailable: Boolean = true,
        stabilityPassed: Boolean = true,
        nowElapsedMs: Long = 0L
    ): Freshness {
        if (!stabilityPassed) return Freshness.UNKNOWN
        // Row 1: no sent frame record
        if (reg == null) return Freshness.UNKNOWN
        // Row 2: accessibility root unavailable
        if (!screenAvailable) return Freshness.UNKNOWN
        // Row 3: foreground package changed
        if (nowPkg.isNotBlank() && reg.foregroundPkg.isNotBlank() && nowPkg != reg.foregroundPkg) {
            return Freshness.STALE
        }
        // Row 4: rotation or capture dimensions changed or unavailable
        if (reg.captureWidthPx <= 0 || reg.captureHeightPx <= 0) return Freshness.UNKNOWN
        if (nowRotation != reg.rotation) return Freshness.UNKNOWN
        if (nowCaptureWidthPx > 0 && nowCaptureHeightPx > 0 &&
            (nowCaptureWidthPx != reg.captureWidthPx || nowCaptureHeightPx != reg.captureHeightPx)
        ) {
            return Freshness.UNKNOWN
        }
        // Rows 5 & 6: both signatures present -> semantic equivalence decides (ignores clock churn & raw rev delta)
        if (reg.signature != null && nowSig != null) {
            return if (reg.signature.isEquivalentTo(nowSig)) Freshness.FRESH else Freshness.STALE
        }
        // Row 7: no signature, revision unchanged -> still fresh
        if (nowRev == reg.a11yRevision) return Freshness.FRESH
        // Rows 8 & 9: no signature and revision moved (or aged past SnapshotGuard 20s precedent) -> unknown
        if (nowElapsedMs > 0L && (nowElapsedMs - reg.sentAtElapsedMs) > FrameRegistry.SNAPSHOT_MAX_AGE_MS) {
            return Freshness.UNKNOWN
        }
        return Freshness.UNKNOWN
    }
}
