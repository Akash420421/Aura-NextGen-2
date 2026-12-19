package com.example.gemini.ui.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserP0AndFeaturesTest {

    @Test
    fun `SharedWindowLockTracker preserves baseline across overlapping tabs`() {
        val tracker = SharedWindowLockTracker()
        val windowKey = 101

        // Tab A acquires first lock and captures original softInputMode / altFocusable=false
        val firstAcquire = tracker.acquire(
            windowKey = windowKey,
            tabId = "tabA",
            currentSoftInputMode = 16,
            currentAltFocusableIm = false
        )
        assertTrue(firstAcquire)
        assertEquals(1, tracker.activeTabCount(windowKey))

        // Tab B acquires on same window while Tab A holds it (already dirty window state = 48 / true)
        val secondAcquire = tracker.acquire(
            windowKey = windowKey,
            tabId = "tabB",
            currentSoftInputMode = 48,
            currentAltFocusableIm = true
        )
        assertFalse(secondAcquire)
        assertEquals(2, tracker.activeTabCount(windowKey))

        // Releasing Tab A must NOT emit baseline yet because Tab B still holds the window lock
        assertNull(tracker.release(windowKey, "tabA"))
        assertEquals(1, tracker.activeTabCount(windowKey))

        // Releasing final Tab B restores Tab A's clean pre-lock baseline (16 / false)
        val restored = tracker.release(windowKey, "tabB")
        assertEquals(WindowLockBaseline(softInputMode = 16, altFocusableIm = false), restored)
        assertEquals(0, tracker.activeTabCount(windowKey))
    }

    @Test
    fun `SharedWindowLockTracker releaseTabEverywhere cleans closed tab safely`() {
        val tracker = SharedWindowLockTracker()
        tracker.acquire(1, "tab1", currentSoftInputMode = 32, currentAltFocusableIm = false)
        tracker.acquire(2, "tab1", currentSoftInputMode = 16, currentAltFocusableIm = false)
        tracker.acquire(2, "tab2", currentSoftInputMode = 48, currentAltFocusableIm = true)

        val restored = tracker.releaseTabEverywhere("tab1")
        // Window 1 only had tab1 so baseline is returned; Window 2 still has tab2
        assertEquals(1, restored.size)
        assertEquals(WindowLockBaseline(32, false), restored[1])
        assertNull(restored[2])
        assertEquals(0, tracker.activeTabCount(1))
        assertEquals(1, tracker.activeTabCount(2))
    }

    @Test
    fun `BrowserFeatureHelpers manages zoom clamping bookmarks history and find label`() {
        // Text zoom clamp + stepping
        assertEquals(50, BrowserFeatureHelpers.clampTextZoom(10))
        assertEquals(200, BrowserFeatureHelpers.clampTextZoom(250))
        assertEquals(115, BrowserFeatureHelpers.stepTextZoom(100, +1))
        assertEquals(85, BrowserFeatureHelpers.stepTextZoom(100, -1))
        assertEquals(200, BrowserFeatureHelpers.stepTextZoom(195, +1))

        // Bookmarks toggle + normalization
        val initial = emptyList<BrowserBookmark>()
        val (afterAdd, added) = BrowserFeatureHelpers.toggleBookmarkInList(
            initial,
            url = "https://example.com/docs#",
            title = "Example Docs",
            nowMs = 1000L
        )
        assertTrue(added)
        assertTrue(BrowserFeatureHelpers.isUrlBookmarked(afterAdd, "https://example.com/docs"))
        val (afterRemove, stillAdded) = BrowserFeatureHelpers.toggleBookmarkInList(
            afterAdd,
            url = "https://example.com/docs",
            title = "Example Docs",
            nowMs = 2000L
        )
        assertFalse(stillAdded)
        assertTrue(afterRemove.isEmpty())

        // Visited history skips blank / about:blank and deduplicates http/https
        assertFalse(BrowserFeatureHelpers.shouldRecordVisitedUrl("about:blank"))
        assertFalse(BrowserFeatureHelpers.shouldRecordVisitedUrl("file:///sdcard/test.html"))
        assertTrue(BrowserFeatureHelpers.shouldRecordVisitedUrl("https://kotlinlang.org"))

        val h1 = BrowserFeatureHelpers.upsertVisitedHistory(emptyList(), "https://kotlinlang.org", "Kotlin", 10L)
        val h2 = BrowserFeatureHelpers.upsertVisitedHistory(h1, "https://developer.android.com", "Android", 20L)
        val h3 = BrowserFeatureHelpers.upsertVisitedHistory(h2, "https://kotlinlang.org", "Kotlin Docs", 30L)
        assertEquals(2, h3.size)
        assertEquals("https://kotlinlang.org", h3.first().url)
        assertEquals("Kotlin Docs", h3.first().title)

        // Find-in-page counter formatting
        assertEquals("0/0", BrowserFeatureHelpers.buildFindStatusLabel(1, 0))
        assertEquals("2/7", BrowserFeatureHelpers.buildFindStatusLabel(2, 7))
        assertEquals("7/7", BrowserFeatureHelpers.buildFindStatusLabel(10, 7))
    }
}
