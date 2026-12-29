package com.example.gemini.data.live

import com.example.gemini.data.automation.agent.ScreenSignature
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class FrameRegistryTest {

    @Before
    fun setUp() {
        FrameRegistry.resetForTests()
    }

    private fun sig(pkg: String = "com.instagram.android", hash: Long = 100L, count: Int = 10, texts: List<String> = listOf("Home")) =
        ScreenSignature(pkg, "Activity", count, hash, texts)

    @Test
    fun monotonicIdsAndRingEviction() {
        repeat(FrameRegistry.CAPACITY + 4) { idx ->
            val rec = FrameRegistry.record(
                sentAtElapsedMs = 1000L + idx,
                frameHash = idx.toLong(),
                a11yRevision = idx.toLong(),
                a11yTimestampMs = 1000L + idx,
                foregroundPkg = "com.test",
                captureWidthPx = 360,
                captureHeightPx = 768,
                rotation = 0,
                source = FrameSource.STREAMING,
                signature = sig("com.test", idx.toLong())
            )
            assertNotNull(rec)
            assertEquals((idx + 1).toLong(), rec!!.frameId)
        }
        val snap = FrameRegistry.snapshot()
        assertEquals(FrameRegistry.CAPACITY, snap.size)
        assertEquals(5L, snap.first().frameId)
        assertEquals((FrameRegistry.CAPACITY + 4).toLong(), FrameRegistry.latest()!!.frameId)
    }

    @Test
    fun freshnessDecisionTableCoversAllRows() {
        val baseSig = sig()
        val reg = FrameRegistry.record(
            sentAtElapsedMs = 10_000L,
            frameHash = 77L,
            a11yRevision = 5L,
            a11yTimestampMs = 10_000L,
            foregroundPkg = "com.instagram.android",
            captureWidthPx = 360,
            captureHeightPx = 768,
            rotation = 0,
            source = FrameSource.SNAPSHOT,
            signature = baseSig
        )!!

        // Row 1: null record -> UNKNOWN
        assertEquals(Freshness.UNKNOWN, FrameFreshness.decide(null, 5L, "com.instagram.android", baseSig, 0))
        // Stability timeout -> UNKNOWN
        assertEquals(Freshness.UNKNOWN, FrameFreshness.decide(reg, 5L, "com.instagram.android", baseSig, 0, stabilityPassed = false))
        // Row 2: screen unavailable -> UNKNOWN
        assertEquals(Freshness.UNKNOWN, FrameFreshness.decide(reg, 5L, "com.instagram.android", baseSig, 0, screenAvailable = false))
        // Row 3: package changed -> STALE
        assertEquals(Freshness.STALE, FrameFreshness.decide(reg, 5L, "com.whatsapp", sig("com.whatsapp"), 0))
        // Row 4: rotation changed -> UNKNOWN
        assertEquals(Freshness.UNKNOWN, FrameFreshness.decide(reg, 5L, "com.instagram.android", baseSig, 1))
        // Row 4: capture dims changed -> UNKNOWN
        assertEquals(Freshness.UNKNOWN, FrameFreshness.decide(reg, 5L, "com.instagram.android", baseSig, 0, nowCaptureWidthPx = 768, nowCaptureHeightPx = 360))
        // Row 5: signature equivalent even with revision delta (e.g. clock tick) -> FRESH
        assertEquals(Freshness.FRESH, FrameFreshness.decide(reg, 99L, "com.instagram.android", baseSig, 0))
        // Row 6: signature changed -> STALE
        val differentSig = sig(hash = 999L, count = 12, texts = listOf("Messages"))
        assertEquals(Freshness.STALE, FrameFreshness.decide(reg, 99L, "com.instagram.android", differentSig, 0))

        // Rows 7 & 8: null signature on record
        val noSigReg = reg.copy(signature = null)
        assertEquals(Freshness.FRESH, FrameFreshness.decide(noSigReg, 5L, "com.instagram.android", null, 0))
        assertEquals(Freshness.UNKNOWN, FrameFreshness.decide(noSigReg, 6L, "com.instagram.android", null, 0))
        // Missing capture dims -> UNKNOWN
        assertEquals(Freshness.UNKNOWN, FrameFreshness.decide(reg.copy(captureWidthPx = 0), 5L, "com.instagram.android", baseSig, 0))

        FrameRegistry.clear()
        assertNull(FrameRegistry.latest())
        assertTrue(FrameRegistry.snapshot().isEmpty())
    }
}
