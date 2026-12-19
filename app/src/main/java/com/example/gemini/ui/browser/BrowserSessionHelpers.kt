package com.example.gemini.ui.browser

/**
 * Pure, JVM-testable data models and helper logic for [BrowserSessionManager]
 * and PC-desktop browser controls (window input lock baseline tracking,
 * bookmarks, visited history, downloads, find-in-page, and text zoom).
 */

data class WindowLockBaseline(
    val softInputMode: Int?,
    val altFocusableIm: Boolean?
)

/**
 * Coordinates Activity-window softInputMode and FLAG_ALT_FOCUSABLE_IM across
 * overlapping tabs that may hold or release automation input locks.
 *
 * Only the FIRST tab locking a window records the pre-lock baseline, and
 * the baseline is ONLY emitted for restoration once the LAST tab holding a lock
 * on that window releases it.
 */
class SharedWindowLockTracker {
    private data class WindowEntry(
        val baseline: WindowLockBaseline,
        val activeTabIds: MutableSet<String> = linkedSetOf()
    )

    private val entries = mutableMapOf<Int, WindowEntry>()

    @Synchronized
    fun acquire(
        windowKey: Int,
        tabId: String,
        currentSoftInputMode: Int?,
        currentAltFocusableIm: Boolean?
    ): Boolean {
        val existing = entries[windowKey]
        if (existing != null) {
            existing.activeTabIds.add(tabId)
            return false
        }
        entries[windowKey] = WindowEntry(
            baseline = WindowLockBaseline(
                softInputMode = currentSoftInputMode,
                altFocusableIm = currentAltFocusableIm
            ),
            activeTabIds = linkedSetOf(tabId)
        )
        return true
    }

    @Synchronized
    fun release(windowKey: Int, tabId: String): WindowLockBaseline? {
        val entry = entries[windowKey] ?: return null
        entry.activeTabIds.remove(tabId)
        if (entry.activeTabIds.isNotEmpty()) {
            return null
        }
        entries.remove(windowKey)
        return entry.baseline
    }

    @Synchronized
    fun releaseTabEverywhere(tabId: String): Map<Int, WindowLockBaseline> {
        val restored = linkedMapOf<Int, WindowLockBaseline>()
        val emptyKeys = mutableListOf<Int>()
        entries.forEach { (key, entry) ->
            if (entry.activeTabIds.remove(tabId) && entry.activeTabIds.isEmpty()) {
                restored[key] = entry.baseline
                emptyKeys.add(key)
            }
        }
        emptyKeys.forEach { entries.remove(it) }
        return restored
    }

    @Synchronized
    fun activeTabCount(windowKey: Int): Int = entries[windowKey]?.activeTabIds?.size ?: 0
}

data class BrowserBookmark(
    val url: String,
    val title: String,
    val createdAtMs: Long = System.currentTimeMillis()
)

data class BrowserVisitedHistoryItem(
    val url: String,
    val title: String,
    val visitedAtMs: Long = System.currentTimeMillis()
)

data class BrowserDownloadItem(
    val id: String,
    val systemDownloadId: Long,
    val fileName: String,
    val url: String,
    val mimeType: String,
    val status: String,
    val startedAtMs: Long = System.currentTimeMillis()
)

object BrowserFeatureHelpers {
    const val MIN_TEXT_ZOOM = 50
    const val MAX_TEXT_ZOOM = 200
    const val DEFAULT_TEXT_ZOOM = 100
    const val TEXT_ZOOM_STEP = 15
    const val MAX_VISITED_HISTORY = 250
    const val MAX_DOWNLOADS = 100

    fun clampTextZoom(percent: Int): Int = percent.coerceIn(MIN_TEXT_ZOOM, MAX_TEXT_ZOOM)

    fun stepTextZoom(currentPercent: Int, deltaSteps: Int): Int =
        clampTextZoom(currentPercent + deltaSteps * TEXT_ZOOM_STEP)

    fun normalizeBookmarkUrl(rawUrl: String?): String {
        val trimmed = rawUrl?.trim().orEmpty()
        if (trimmed.isBlank()) return ""
        return if (trimmed.endsWith("#") && trimmed.length > 1) {
            trimmed.dropLast(1)
        } else {
            trimmed
        }
    }

    fun shouldRecordVisitedUrl(url: String?): Boolean {
        val clean = url?.trim().orEmpty()
        if (clean.isBlank()) return false
        if (clean.equals("about:blank", ignoreCase = true)) return false
        val lower = clean.lowercase()
        return lower.startsWith("http://") || lower.startsWith("https://")
    }

    fun isUrlBookmarked(bookmarks: List<BrowserBookmark>, url: String?): Boolean {
        val target = normalizeBookmarkUrl(url)
        if (target.isEmpty()) return false
        return bookmarks.any { normalizeBookmarkUrl(it.url).equals(target, ignoreCase = true) }
    }

    fun toggleBookmarkInList(
        existing: List<BrowserBookmark>,
        url: String,
        title: String,
        nowMs: Long = System.currentTimeMillis()
    ): Pair<List<BrowserBookmark>, Boolean> {
        val normalized = normalizeBookmarkUrl(url)
        if (normalized.isEmpty()) return existing to false
        val without = existing.filterNot {
            normalizeBookmarkUrl(it.url).equals(normalized, ignoreCase = true)
        }
        if (without.size < existing.size) {
            return without to false
        }
        val cleanTitle = title.trim().ifBlank { deriveReadableTitle(normalized) }
        return (listOf(BrowserBookmark(normalized, cleanTitle, nowMs)) + without) to true
    }

    fun upsertVisitedHistory(
        existing: List<BrowserVisitedHistoryItem>,
        url: String,
        title: String?,
        nowMs: Long = System.currentTimeMillis()
    ): List<BrowserVisitedHistoryItem> {
        if (!shouldRecordVisitedUrl(url)) return existing
        val cleanUrl = url.trim()
        val cleanTitle = title?.trim().takeIf { !it.isNullOrBlank() && it != "about:blank" }
            ?: deriveReadableTitle(cleanUrl)
        val filtered = existing.filterNot { it.url.equals(cleanUrl, ignoreCase = true) }
        return (listOf(BrowserVisitedHistoryItem(cleanUrl, cleanTitle, nowMs)) + filtered)
            .take(MAX_VISITED_HISTORY)
    }

    fun deriveReadableTitle(url: String): String {
        val clean = url.trim()
        val withoutScheme = clean.substringAfter("://", clean)
        val host = withoutScheme.substringBefore('/').substringBefore('?').trim()
        return host.ifBlank { clean.take(40) }
    }

    fun buildFindStatusLabel(activeIndexOneBased: Int, totalMatches: Int): String =
        if (totalMatches <= 0) "0/0" else "${activeIndexOneBased.coerceIn(1, totalMatches)}/$totalMatches"
}
