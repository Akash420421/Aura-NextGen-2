package com.example.gemini.data.actions.scroll

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Build
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.example.gemini.data.util.ScreenMetrics
import java.util.Locale

/**
 * Traverses active and multi-window Accessibility trees to locate the best visible scrollable
 * container, scoring by visible screen area, vertical vs horizontal orientation (ignoring horizontal
 * carousels during vertical scrolls), focus, and container type, and refreshes nodes before acting.
 */
object ScrollNodeFinder {
    private const val TAG = "ScrollNodeFinder"

    private data class Candidate(
        val score: Long,
        val node: AccessibilityNodeInfo
    )

    fun performAccessibilityScroll(
        service: AccessibilityService,
        direction: String
    ): Boolean {
        val dirLower = direction.trim().lowercase(Locale.ROOT)
        val wantHorizontal = dirLower == "left" || dirLower == "right"
        val bounds = ScreenMetrics.getBounds(service)
        val roots = collectCandidateRoots(service)
        if (roots.isEmpty()) return false

        val rect = Rect()
        val candidates = mutableListOf<Candidate>()

        for (root in roots) {
            val q = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
            q.add(root to 0)
            var scanned = 0
            while (q.isNotEmpty() && scanned < 220) {
                val (node, depth) = q.removeFirst()
                scanned++
                if (node.isVisibleToUser && node.isScrollable) {
                    node.getBoundsInScreen(rect)
                    val visW = rect.width().coerceIn(0, bounds.widthPx)
                    val visH = rect.height().coerceIn(0, bounds.heightPx)
                    val bigEnough = if (wantHorizontal) {
                        visW >= bounds.widthPx * 0.35f && visH >= 80
                    } else {
                        visH >= bounds.heightPx * 0.22f && visW >= bounds.widthPx * 0.35f
                    }
                    if (bigEnough && !shouldSkipForOrientation(node, rect, wantHorizontal)) {
                        val area = visW.toLong() * visH.toLong()
                        var score = area
                        if (node.isFocused || node.isAccessibilityFocused) {
                            score = (score * 1.30).toLong()
                        }
                        val cls = node.className?.toString().orEmpty().lowercase(Locale.ROOT)
                        if (cls.contains("recyclerview") || cls.contains("scrollview") ||
                            cls.contains("listview") || cls.contains("webview") ||
                            cls.contains("viewpager") || cls.contains("compose")
                        ) {
                            score = (score * 1.20).toLong()
                        }
                        // Slightly prefer primary outer container over deeply nested sub-scrollers
                        score = (score * (1.0 - (depth.coerceAtMost(12) * 0.02))).toLong()
                        candidates.add(Candidate(score = score, node = node))
                    }
                }
                val childCount = node.childCount.coerceAtMost(40)
                for (i in 0 until childCount) {
                    node.getChild(i)?.let { q.add(it to (depth + 1)) }
                }
            }
        }

        for (candidate in candidates.sortedByDescending { it.score }) {
            val node = candidate.node
            // Refresh node before acting so we never fire against a stale node
            val refreshed = runCatching { node.refresh() }.getOrDefault(false)
            if (!refreshed || !node.isVisibleToUser) continue

            if (tryPerformScrollOnNode(node, dirLower)) {
                return true
            }
        }
        return false
    }

    private fun tryPerformScrollOnNode(node: AccessibilityNodeInfo, dirLower: String): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val directionalId = when (dirLower) {
                "up" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id
                "left" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id
                "right" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id
                else -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id
            }
            if (node.performAction(directionalId)) {
                Log.i(TAG, "Accessibility scroll($dirLower) succeeded via directional action on ${node.className}")
                return true
            }
        }
        val stdAction = when (dirLower) {
            "up", "left" -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            else -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        }
        if (node.performAction(stdAction)) {
            Log.i(TAG, "Accessibility scroll($dirLower) succeeded via std action ($stdAction) on ${node.className}")
            return true
        }
        return false
    }

    private fun shouldSkipForOrientation(
        node: AccessibilityNodeInfo,
        rect: Rect,
        wantHorizontal: Boolean
    ): Boolean {
        val cls = node.className?.toString().orEmpty().lowercase(Locale.ROOT)
        val viewId = node.viewIdResourceName.orEmpty().lowercase(Locale.ROOT)
        if (!wantHorizontal) {
            if (cls.contains("horizontalscrollview")) return true
            if (viewId.contains("carousel") || viewId.contains("stories_tray") || viewId.contains("chip_bar")) return true
            if (rect.height() > 0 && rect.width() > rect.height() * 1.45f) return true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val actions = runCatching { node.actionList.map { it.id } }.getOrDefault(emptyList())
                val supportsVert = actions.contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id) ||
                    actions.contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id)
                val supportsHoriz = actions.contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id) ||
                    actions.contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id)
                if (supportsHoriz && !supportsVert) return true
            }
            val colInfo = node.collectionInfo
            if (colInfo != null && colInfo.rowCount == 1 && colInfo.columnCount > 1) {
                return true
            }
        }
        return false
    }

    private fun collectCandidateRoots(service: AccessibilityService): List<AccessibilityNodeInfo> {
        val roots = mutableListOf<AccessibilityNodeInfo>()
        val seenWindowIds = HashSet<Int>()
        val myPackage = service.packageName
        service.rootInActiveWindow?.let { active ->
            runCatching { active.refresh() }
            if (active.packageName?.toString() != myPackage) {
                roots.add(active)
                seenWindowIds.add(active.windowId)
            }
        }
        val windows = runCatching { service.windows }.getOrNull().orEmpty()
        for (w in windows) {
            if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val r = runCatching { w.root }.getOrNull() ?: continue
            if (r.packageName?.toString() == myPackage) continue
            if (seenWindowIds.add(r.windowId)) {
                runCatching { r.refresh() }
                roots.add(r)
            }
        }
        // Fallback: if Aura itself has a scrollable settings/content view active
        if (roots.isEmpty()) {
            service.rootInActiveWindow?.let { roots.add(it) }
        }
        return roots
    }
}
