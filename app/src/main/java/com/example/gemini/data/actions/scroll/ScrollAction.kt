package com.example.gemini.data.actions.scroll

import android.content.Context
import com.example.gemini.data.automation.AutomationAccessibilityService
import com.example.gemini.data.live.ChatContextBridge
import com.example.gemini.data.permissions.AuraPermissionGate
import com.example.gemini.data.router.ActionResult
import com.example.gemini.data.router.VoiceAction
import com.example.gemini.data.voice.VoiceIntent
import com.example.gemini.data.voice.VoiceIntentParams
import com.example.gemini.ui.browser.BrowserSessionManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Deterministic Universal Scroll executor supporting normal feeds, lists, WebViews,
 * and pager-style short-video feeds (Instagram Reels / YouTube Shorts / TikTok).
 *
 * Priority order:
 * 1) In-Built Browser DOM / video API when active
 * 2) [AccessibilityNodeInfo] scroll actions via [ScrollNodeFinder]
 * 3) Inset-safe [dispatchGesture] via [ScrollGestureBuilder]
 */
class ScrollAction(
    private val direction: String // "up" | "down"
) : VoiceAction {

    override val actionName: String =
        if (direction.equals("up", ignoreCase = true)) VoiceIntent.ACTION_SCROLL_UP else VoiceIntent.ACTION_SCROLL_DOWN

    override suspend fun execute(context: Context, params: VoiceIntentParams): ActionResult =
        withContext(Dispatchers.IO) {
            val repeatCount = params.repeatCount.coerceIn(1, 10)
            val intensity = params.intensity ?: "normal"
            val dirDown = direction.equals("down", ignoreCase = true)

            if (ChatContextBridge.isInBuiltBrowserActive()) {
                return@withContext executeInBuiltBrowserScroll(dirDown, intensity, repeatCount, params.pagerBehavior)
            }

            val service = AutomationAccessibilityService.instance
            if (service == null) {
                AuraPermissionGate.requestAccessibility(context, "Screen scrolling")
                return@withContext ActionResult.NeedsPermission(
                    permissionName = "ACCESSIBILITY",
                    message = "Accessibility Service band hai. Screen par Allow popup dikha diya hai."
                )
            }

            val isShortFeed = params.pagerBehavior || service.isCurrentlyShortVideoFeed()
            var completedCount = 0

            for (step in 1..repeatCount) {
                val ok = if (isShortFeed) {
                    val upwardSwipe = dirDown // "scroll down" / "next reel" moves finger UP to advance to next reel
                    service.performReelSwipeAndAwait(upward = upwardSwipe, attempt = 1) ||
                        service.performReelAccessibilityScroll(upward = upwardSwipe)
                } else {
                    service.performSmartScrollAndAwait(direction = direction, distance = intensity)
                }
                if (ok) {
                    completedCount++
                } else {
                    break
                }
                if (step < repeatCount) {
                    delay(if (isShortFeed) 380L else 220L)
                }
            }

            if (completedCount == 0) {
                return@withContext ActionResult.Failure(
                    reason = "Screen scroll nahi ho paaya ($direction).",
                    retryable = true
                )
            }

            val msg = when {
                isShortFeed && dirDown -> if (completedCount > 1) "$completedCount reels aage swipe kar diye." else "Agli reel/video par swipe kar diya."
                isShortFeed -> if (completedCount > 1) "$completedCount reels peeche swipe kar diye." else "Pichli reel/video par swipe kar diya."
                dirDown -> if (completedCount > 1) "$completedCount baar neeche scroll kar diya." else "Neeche scroll kar diya."
                else -> if (completedCount > 1) "$completedCount baar upar scroll kar diya." else "Upar scroll kar diya."
            }

            ActionResult.Success(
                message = msg,
                verified = true,
                data = mapOf(
                    "direction" to direction,
                    "intensity" to intensity,
                    "completed_count" to completedCount,
                    "pager" to isShortFeed
                )
            )
        }

    private suspend fun executeInBuiltBrowserScroll(
        dirDown: Boolean,
        intensity: String,
        repeatCount: Int,
        pagerBehavior: Boolean
    ): ActionResult {
        val activeUrl = withContext(Dispatchers.Main) {
            BrowserSessionManager.instance.getActiveTab()?.let { it.webView?.url ?: it.url }.orEmpty().lowercase()
        }
        if (pagerBehavior || activeUrl.contains("/shorts") || activeUrl.contains("/reel")) {
            val act = if (dirDown) "next" else "previous"
            var lastMsg = ""
            repeat(repeatCount) { idx ->
                lastMsg = BrowserSessionManager.instance.controlWebVideo(act)
                if (idx < repeatCount - 1) delay(300L)
            }
            val ok = !lastMsg.startsWith("Failed", true) && !lastMsg.startsWith("No ", true)
            return if (ok) ActionResult.Success(lastMsg, verified = true) else ActionResult.Failure(lastMsg)
        }

        val tab = withContext(Dispatchers.Main) { BrowserSessionManager.instance.getActiveTab() }
            ?: return ActionResult.Failure("No active browser tab.")
        val webView = withContext(Dispatchers.Main) { tab.webView }
            ?: return ActionResult.Failure("Browser WebView not ready.")
        val factor = when (intensity.lowercase()) {
            "low", "small" -> 0.40
            "high", "large" -> 0.85
            else -> 0.65
        } * (if (dirDown) 1.0 else -1.0) * repeatCount
        withContext(Dispatchers.Main) {
            webView.evaluateJavascript(
                "window.scrollBy({top: Math.round(window.innerHeight * $factor), behavior: 'smooth'});",
                null
            )
        }
        return ActionResult.Success(
            message = if (dirDown) "Browser neeche scroll kar diya." else "Browser upar scroll kar diya.",
            verified = true
        )
    }
}
