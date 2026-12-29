package com.example.gemini.ui.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InkMarkStoreTest {

    @Test
    fun evictsFifoAtTwelveAndRefreshesSlidingTtl() {
        var now = 1_000L
        val store = InkMarkStore(clockElapsedMs = { now })

        repeat(InkMarkStore.MAX_MARKS + 3) { i ->
            now += 100L
            store.add(InkKind.BOX, listOf(0, 0, 100, 100), currentEpoch = 1L, foregroundPkg = "com.test")
        }
        val snap = store.snapshot()
        assertEquals(InkMarkStore.MAX_MARKS, snap.size)
        assertEquals(4L, snap.first().id)

        // Advance 50s -> still alive; add a new mark -> slides ALL marks forward +60s
        val lastDrawTime = now
        now = lastDrawTime + 50_000L
        assertEquals(0, store.sweepExpired(now))
        store.add(InkKind.TEXT, listOf(10, 10), text = "Done", currentEpoch = 1L, foregroundPkg = "com.test")
        now = lastDrawTime + 65_000L
        assertEquals(0, store.sweepExpired(now))

        // After another 60s without draws, all expire
        now += 60_000L
        assertEquals(InkMarkStore.MAX_MARKS, store.sweepExpired(now))
        assertTrue(store.isEmpty())
        assertNull(store.earliestExpiryMs())
    }

    @Test
    fun epochAndPackageClearAndColorSizeDefaults() {
        var now = 5_000L
        val store = InkMarkStore(clockElapsedMs = { now })
        store.add(InkKind.TEXT, listOf(10, 10), text = "Hello", currentEpoch = 1L, foregroundPkg = "com.app.a")
        // Same epoch stays
        store.add(InkKind.ARROW, listOf(10, 10, 50, 50), currentEpoch = 1L, foregroundPkg = "com.app.a")
        assertEquals(2, store.snapshot().size)

        // Next epoch clears prior marks on first draw of new epoch
        val next = store.add(InkKind.HIGHLIGHT, listOf(50, 50, 40, 30), currentEpoch = 2L, foregroundPkg = "com.app.a")
        assertTrue(next.clearedPriorEpoch)
        assertEquals(1, store.snapshot().size)

        // Package change clears prior marks
        val pkgChange = store.add(InkKind.BOX, listOf(0, 0, 20, 20), currentEpoch = 2L, foregroundPkg = "com.app.b")
        assertTrue(pkgChange.clearedPriorEpoch)
        assertEquals(1, store.snapshot().size)

        assertEquals(InkColor.YELLOW, InkColor.fromName("unknown-hex-#123456"))
        assertEquals(InkColor.CYAN, InkColor.fromName("CYAN"))
        assertEquals(InkSize.M, InkSize.fromName("XL"))
        assertEquals(14f, InkSize.S.textSp, 0.01f)
        assertEquals(24f, InkSize.L.textSp, 0.01f)
        assertNotNull(store.earliestExpiryMs())
        assertFalse(store.isEmpty())
    }
}
