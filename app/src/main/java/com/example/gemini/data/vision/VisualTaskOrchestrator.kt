package com.example.gemini.data.vision

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Rect
import android.os.Build
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import com.example.gemini.AntiGemApplication
import com.example.gemini.data.actions.whatsapp.WhatsAppChatVerifier
import com.example.gemini.data.actions.whatsapp.WhatsAppSendStrategy
import com.example.gemini.data.automation.AutomationAccessibilityService
import com.example.gemini.data.automation.PhoneControlKernel
import com.example.gemini.data.automation.agent.*
import com.example.gemini.data.automation.agent.SerializedActionExecutor
import com.example.gemini.data.live.AuraLiveVoiceManager
import com.example.gemini.data.permissions.AuraPermissionGate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs

data class TaskActionResult(
    val success: Boolean,
    val message: String,
    val currentStateSummary: String = "",
    val requiresUserConfirmation: Boolean = false,
    val verified: Boolean? = null,
    val matchedLabel: String? = null,
    val matchedBoundsNorm: List<Int>? = null,
    val confidenceBasis: String? = null,
    val code: String? = null
) {
    fun toJsonObject(): JSONObject {
        return JSONObject().apply {
            put("success", success)
            put("message", message)
            if (currentStateSummary.isNotBlank()) {
                put("current_state", currentStateSummary)
            }
            if (requiresUserConfirmation) {
                put("requires_confirmation", true)
            }
            verified?.let { put("verified", it) }
            matchedLabel?.let { put("matched_label", it) }
            matchedBoundsNorm?.let { put("matched_bounds_norm", org.json.JSONArray(it)) }
            confidenceBasis?.let { put("confidence_basis", it) }
            code?.let { put("code", it) }
        }
    }
}

data class UiWaitResult(
    val ready: Boolean,
    val root: AccessibilityNodeInfo?,
    val elements: List<UiElementInfo>,
    val signature: ScreenSignature?,
    val changedFromPrevious: Boolean,
    val reason: String
)

/**
 * Visual Task Orchestrator.
 * Connects Gemini Live's visual tool calls to the Dual-Anchor Grounding Engine
 * and executes precise, closed-loop verified actions on the Android OS.
 */
class VisualTaskOrchestrator(
    private val groundingEngine: UiGroundingEngine = UiGroundingEngine()
) {
    companion object {
        private const val TAG = "VisualTaskOrchestrator"
        private val NAMED_SYNONYM_HINTS = listOf(
            "heart" to listOf("like", "double tap to like", "like_button"),
            "dil" to listOf("like", "double tap to like", "like_button"),
            "like icon" to listOf("like", "like_button"),
            "dm" to listOf("direct", "message", "inbox"),
            "inbox" to listOf("direct", "message", "inbox"),
            "setting" to listOf("settings", "preferences", "menu_item_settings"),
            "close" to listOf("close", "dismiss", "cancel"),
            "skip" to listOf("skip"),
            "incognito" to listOf("incognito", "private"),
            "overflow" to listOf("menu_button", "more options", "overflow"),
            "dot" to listOf("menu_button", "more options", "overflow")
        )
        private val NAMED_SPATIAL_TERMS = listOf(
            "top-left", "top left", "top-center", "top center", "top-right", "top right",
            "mid-left", "mid left", "mid-center", "mid center", "mid-right", "mid right",
            "bottom-left", "bottom left", "bottom-center", "bottom center", "bottom-right", "bottom right"
        )

        @Volatile
        private var instance: VisualTaskOrchestrator? = null

        fun getInstance(): VisualTaskOrchestrator {
            return instance ?: synchronized(this) {
                instance ?: VisualTaskOrchestrator().also { instance = it }
            }
        }
    }

    private val screenCaptureManager = ScreenCaptureManager.getInstance()
    private val retryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inspectSequence = java.util.concurrent.atomic.AtomicLong(0L)
    private var consecutiveScrollCount = 0
    private var lastScreenSignature = ""
    private var duplicateSignatureCount = 0
    private var lastClickTimestamp = 0L
    private var lastClickPhysicalX = -1f
    private var lastClickPhysicalY = -1f
    private var lastUnverifiedClickTarget = ""
    private var lastUnverifiedClickScreen: ScreenSignature? = null

    private suspend fun mutateUi(name: String, operation: suspend () -> Boolean): Boolean =
        AgentTaskEngine.executeUiMutation(name) { operation() }

    private fun recordObservation(service: AutomationAccessibilityService, summary: String? = null) {
        val root = service.getActiveRootNode()
        AgentTaskEngine.observe(
            ScreenSignatureCalculator.computeSignature(root),
            root?.packageName?.toString(), summary
        )
    }

    private fun requestAccessibilityPopup(
        actionDescription: String,
        onRetry: (suspend () -> Unit)? = null
    ): Boolean {
        val ctx = AntiGemApplication.appContext ?: return false
        val syncRetry: (() -> Unit)? = onRetry?.let { block ->
            {
                retryScope.launch {
                    delay(450L)
                    runCatching { block() }
                }
            }
        }
        return AuraPermissionGate.requestAccessibility(ctx, actionDescription, onRetry = syncRetry)
    }

    private fun realDisplayMetrics(service: AutomationAccessibilityService): DisplayMetrics {
        val dm = DisplayMetrics()
        val wm = service.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        @Suppress("DEPRECATION")
        wm?.defaultDisplay?.getRealMetrics(dm)
        if (dm.widthPixels <= 0 || dm.heightPixels <= 0) {
            dm.setTo(service.resources.displayMetrics)
        }
        return dm
    }

    /** Matches an editable field overlapping, inline beside, or directly underneath a form label. */
    private fun findNearbyEditableForLabel(
        elements: List<UiElementInfo>,
        editable: List<UiElementInfo>,
        targetInputName: String
    ): UiElementInfo? {
        val label = groundingEngine.findTargetElement(elements, targetInputName) ?: return null
        return editable
            .mapNotNull { input ->
                val overlapsHorizontally = minOf(input.bounds.right, label.bounds.right) > maxOf(input.bounds.left, label.bounds.left)
                val sameLine = abs(input.bounds.centerY() - label.bounds.centerY()) <= 150
                val verticalGap = input.bounds.top - label.bounds.bottom
                val stackedBelow = verticalGap in -24..220 &&
                    (overlapsHorizontally || abs(input.bounds.left - label.bounds.left) <= 240)
                val intersects = Rect.intersects(input.bounds, label.bounds)
                val score = when {
                    intersects -> 0L
                    sameLine -> abs(input.bounds.centerY() - label.bounds.centerY()).toLong()
                    stackedBelow -> 200L + verticalGap.coerceAtLeast(0).toLong() +
                        abs(input.bounds.left - label.bounds.left).toLong() / 4L
                    else -> return@mapNotNull null
                }
                input to score
            }
            .minByOrNull { it.second }
            ?.first
    }

    /** Runs Spotify's search-and-play path locally so the model need not request each step. */
    suspend fun runSpotifySmartSearch(goal: String): TaskActionResult = withContext(Dispatchers.IO) {
        val service = AutomationAccessibilityService.instance
        if (service == null) {
            requestAccessibilityPopup("Spotify search & playback")
            return@withContext TaskActionResult(false, "Accessibility Service is not running. Permission popup shown to the user.", verified = false)
        }
        val root = service.getActiveRootNode()
        if (root?.packageName?.toString()?.contains("spotify", true) != true) {
            return@withContext TaskActionResult(false, "Spotify is not the foreground app.", verified = false)
        }
        val query = goal
            .replace(Regex("(?i)\\b(jarvis|spotify|please|find|search|look for|play|song|track|music|playlist|bajao|chalao|karo|kar do|do|dhundo|dhoondho|dhoondh|talaash|gaana|gana|meri|mera|par|mein|ko|the|a|an|on|in|my)\\b"), " ")
            .replace(Regex("\\s+"), " ").trim(' ', ',', '.', '!', '?', '"', '\'')
        if (query.length < 2) {
            return@withContext TaskActionResult(false, "Could not identify a song title in the request.", verified = false)
        }
        val task = AgentTaskEngine.begin(goal, "spotify-smart-search")
        AgentTaskEngine.replacePlan(listOf("Understand goal", "Open Spotify", "Search for the requested track", "Select one unique match", "Verify playback"))
        AgentTaskEngine.completeStepByTitle("Open Spotify", "Spotify is confirmed in the foreground", verified = true)
        AgentTaskEngine.setState(AgentTaskEngine.State.OBSERVING)

        var elements = groundingEngine.scanScreen(root)
        if (elements.none { it.isEditable }) {
            val search = elements.filter { it.isClickable && !it.isEditable &&
                it.primaryLabel.contains("search", ignoreCase = true) }
            if (search.size != 1) {
                AgentTaskEngine.recordAction("resolve Spotify Search", "Search control is ambiguous or unavailable", false)
                return@withContext TaskActionResult(false, "Spotify Search is not uniquely visible; stopped without guessing.", groundingEngine.formatElementsSummary(elements, root), verified = false)
            }
            val opened = handleClick(search.single().primaryLabel, taskGoal = goal)
            if (!opened.success) return@withContext opened
            delay(500)
            elements = groundingEngine.scanScreen(service.getActiveRootNode())
        }
        val editable = elements.filter { it.isEditable || it.className.contains("EditText", true) }
        if (editable.size != 1) {
            AgentTaskEngine.recordAction("resolve Spotify search field", "Expected one editable search field; found ${editable.size}", false)
            return@withContext TaskActionResult(false, "Spotify search field is ambiguous; no text was entered.", groundingEngine.formatElementsSummary(elements, service.getActiveRootNode()), verified = false)
        }

        AgentTaskEngine.setState(AgentTaskEngine.State.ACTING)
        val typed = handleType(query, editable.single().primaryLabel.takeIf { it.isNotBlank() }, submit = true)
        if (!typed.success) return@withContext typed
        val currentRoot = service.getActiveRootNode()
        recordObservation(service, groundingEngine.formatElementsSummary(groundingEngine.scanScreen(currentRoot), currentRoot))
        AgentTaskEngine.recordAction("search Spotify: $query", "Search text entered and read back", typed.verified == true)
        val afterSearchWait = waitForUiState(
            ScreenSignatureCalculator.computeSignature(currentRoot),
            expectedPackage = "spotify",
            timeoutMs = 8_000L
        )
        if (!afterSearchWait.ready) {
            return@withContext TaskActionResult(false, "Spotify search results did not become stable before the wait limit.", groundingEngine.formatElementsSummary(afterSearchWait.elements, afterSearchWait.root), verified = false)
        }

        var selected: UiElementInfo? = null
        var searchFailure: TaskActionResult? = null
        var previous: ScreenSignature? = null
        var noProgress = 0
        val searchLoop = AgentTaskEngine.runAutonomousLoop(7) { attempt, _ ->
            if (AgentTaskEngine.isCancelled()) {
                searchFailure = TaskActionResult(false, "Spotify search was cancelled.", verified = false)
                return@runAutonomousLoop false
            }
            val freshRoot = service.getActiveRootNode()
            if (freshRoot?.packageName?.toString()?.contains("spotify", true) != true) {
                searchFailure = TaskActionResult(false, "Spotify left the foreground during search; stopped without selecting a result.", verified = false)
                AgentTaskEngine.failCurrentStep("Spotify is no longer the foreground app.", blocked = true)
                return@runAutonomousLoop false
            }
            val fresh = groundingEngine.scanScreen(freshRoot)
            val tokens = query.lowercase(Locale.ROOT).split(Regex("[^\\p{L}\\p{N}]+"))
                .filter { it.length >= 2 }.toSet()
            val candidates = fresh.filter { it.hasTextOrDesc && !it.isEditable && it.isClickable }
                .filter { candidate ->
                    val label = candidate.primaryLabel.lowercase(Locale.ROOT)
                    tokens.isNotEmpty() && tokens.all(label::contains) &&
                        !label.contains("search results") && !label.contains("see all")
                }
            val ranked = candidates.map { candidate ->
                val label = candidate.primaryLabel.trim().lowercase(Locale.ROOT)
                candidate to when {
                    label == query.lowercase(Locale.ROOT) -> 3
                    label.startsWith(query.lowercase(Locale.ROOT)) -> 2
                    else -> 1
                }
            }
            val bestScore = ranked.maxOfOrNull { it.second } ?: 0
            val best = ranked.filter { it.second == bestScore }.distinctBy { it.first.primaryLabel.lowercase(Locale.ROOT) }
            if (bestScore >= 2 && best.size == 1) {
                selected = best.single().first
                return@runAutonomousLoop false
            }
            if (best.size > 1 && bestScore >= 2) {
                AgentTaskEngine.setState(AgentTaskEngine.State.RECOVERING)
                searchFailure = TaskActionResult(false, "Spotify shows multiple similarly named matches for '$query'; stopped without selecting one.", groundingEngine.formatElementsSummary(fresh, freshRoot), verified = false)
                return@runAutonomousLoop false
            }
            if (attempt == 6) return@runAutonomousLoop false
            val signature = ScreenSignatureCalculator.computeSignature(freshRoot)
            if (signature.isEquivalentTo(previous)) noProgress++ else noProgress = 0
            if (noProgress >= 2) return@runAutonomousLoop false
            previous = signature
            if (!handleScroll("down", "medium").success) {
                searchFailure = TaskActionResult(false, "Spotify results could not be scrolled safely.", groundingEngine.formatElementsSummary(fresh, freshRoot), verified = false)
                return@runAutonomousLoop false
            }
            val scrollWait = waitForUiState(signature, expectedPackage = "spotify", timeoutMs = 6_000L)
            if (!scrollWait.ready) {
                searchFailure = TaskActionResult(false, "Spotify results did not settle after scrolling.", groundingEngine.formatElementsSummary(scrollWait.elements, scrollWait.root), verified = false)
                return@runAutonomousLoop false
            }
            true
        }
        if (searchFailure != null) return@withContext searchFailure!!
        val match = selected ?: run {
            AgentTaskEngine.recordCompletionEvidence(AgentTaskEngine.CompletionEvidence.TARGET_NOT_FOUND, "No unique Spotify title match was found after bounded scrolling")
            AgentTaskEngine.failCurrentStep(
                if (searchLoop.reachedLimit) "Spotify search reached its bounded scroll limit without a unique match."
                else "No unique Spotify match was found in the observed search results.",
                blocked = true
            )
            return@withContext TaskActionResult(false, "Could not find a unique matching Spotify result after searching and scrolling.", groundingEngine.formatElementsSummary(groundingEngine.scanScreen(service.getActiveRootNode()), service.getActiveRootNode()), verified = false)
        }
        AgentTaskEngine.completeStepByTitle("Search for the requested track", "Searched '$query' and found one unique title match", verified = true)
        AgentTaskEngine.setState(AgentTaskEngine.State.RESOLVING_TARGET)
        val clicked = handleClick(match.primaryLabel, taskGoal = goal)
        if (!clicked.success) return@withContext clicked
        val playbackWait = waitForUiState(
            ScreenSignatureCalculator.computeSignature(service.getActiveRootNode()),
            expectedPackage = "spotify",
            timeoutMs = 8_000L
        )
        val playbackRoot = playbackWait.root ?: service.getActiveRootNode()
        val playbackElements = playbackWait.elements.ifEmpty { groundingEngine.scanScreen(playbackRoot) }
        val requestedTokens = query.lowercase(Locale.ROOT).split(Regex("[^\\p{L}\\p{N}]+"))
            .filter { it.length >= 2 }
        val trackVisible = playbackElements.any { item ->
            !item.isEditable && item.hasTextOrDesc && requestedTokens.all { item.primaryLabel.contains(it, true) }
        }
        val isAdPlaying = isSpotifyAdvertisementActive(playbackElements)
        val isPlaying = !isAdPlaying && playbackElements.any { item ->
            val label = item.primaryLabel.lowercase(Locale.ROOT)
            label == "pause" || label.contains("pause playback") || label.contains("now playing") || label.contains("currently playing")
        }
        val verified = trackVisible && isPlaying
        AgentTaskEngine.recordCompletionEvidence(
            if (verified) AgentTaskEngine.CompletionEvidence.VERIFIED_GOAL else AgentTaskEngine.CompletionEvidence.AMBIGUOUS,
            when {
                verified -> "Requested song and active playback controls are visible"
                isAdPlaying -> "Spotify is currently playing an advertisement, not the requested track"
                else -> "Playback state or requested song title is not visible after selection"
            }
        )
        AgentTaskEngine.recordAction("play ${match.primaryLabel}", "trackVisible=$trackVisible, activePlayback=$isPlaying, ad=$isAdPlaying", verified)
        AgentTaskEngine.completeStepByTitle("Select one unique match", "Selected '${match.primaryLabel}'", clicked.verified == true)
        AgentTaskEngine.completeStepByTitle("Verify playback", "trackVisible=$trackVisible; activePlayback=$isPlaying; ad=$isAdPlaying", verified)
        AgentTaskEngine.setState(if (verified) AgentTaskEngine.State.COMPLETED else AgentTaskEngine.State.RECOVERING)
        TaskActionResult(
            verified,
            when {
                verified -> "Verified Spotify is playing '${match.primaryLabel}'."
                isAdPlaying -> "Spotify is playing an Advertisement right now, NOT '${match.primaryLabel}' yet."
                else -> "Selected '${match.primaryLabel}', but active playback is NOT verified yet."
            },
            groundingEngine.formatElementsSummary(playbackElements, playbackRoot),
            verified = verified
        )
    }

    /** Processes an Instagram liked-items list only when each visible Unlike control can be verified. */
    suspend fun runInstagramBulkUnlike(goal: String): TaskActionResult = withContext(Dispatchers.IO) {
        val service = AutomationAccessibilityService.instance
        if (service == null) {
            requestAccessibilityPopup("Instagram automation")
            return@withContext TaskActionResult(false, "Accessibility Service is not running. Permission popup shown to the user.", verified = false)
        }
        val task = AgentTaskEngine.begin(goal, "instagram-bulk-unlike")
        if (task.taskScope != AgentTaskEngine.TaskScope.ALL_MATCHING ||
            !goal.contains("instagram", true) || !goal.contains("unlike", true)) {
            return@withContext TaskActionResult(false, "This is not an Instagram bulk unlike task.", verified = false)
        }
        val requestedType = when {
            goal.contains("reel", true) -> "reel"
            goal.contains("post", true) -> "post"
            else -> null
        }
        val initialRoot = service.getActiveRootNode()
        if (initialRoot?.packageName?.toString()?.contains("instagram", true) != true) {
            return@withContext TaskActionResult(false, "Instagram is not the foreground app.", verified = false)
        }
        val initialElements = groundingEngine.scanScreen(initialRoot)
        val onLikedItemsList = initialElements.any { element ->
            val label = element.primaryLabel.lowercase(Locale.ROOT)
            label.contains("posts you've liked") || label.contains("posts you liked") ||
                label.contains("liked posts") || label.contains("liked reels") || label == "likes"
        }
        if (!onLikedItemsList) {
            return@withContext TaskActionResult(false, "Stopped safely: the current Instagram screen is not identifiable as the liked-items list.", groundingEngine.formatElementsSummary(initialElements, initialRoot), verified = false)
        }
        AgentTaskEngine.completeStepByTitle("Open Instagram", "Instagram is confirmed in the foreground", verified = true)
        AgentTaskEngine.completeStepByTitle("Navigate to liked content", "An identifiable liked-items list is visible", verified = true)
        if (initialElements.none { it.isClickable && it.primaryLabel.trim().startsWith("Unlike", true) }) {
            return@withContext TaskActionResult(false, "No explicit accessible Unlike controls are visible yet; continue to the Instagram liked-items list and inspect again.", groundingEngine.formatElementsSummary(initialElements, initialRoot), verified = false)
        }
        var unchangedScrolls = 0
        var processedThisRun = 0
        var terminalResult: TaskActionResult? = null
        AgentTaskEngine.setState(AgentTaskEngine.State.PLANNING)
        AgentTaskEngine.replacePlan(listOf("Understand goal", "Open Instagram", "Navigate to liked content", "Observe and process matching items", "Scroll and wait for more items", "Verify list end and results"))
        val loopOutcome = AgentTaskEngine.runAutonomousLoop(400) { _, _ ->
            if (AgentTaskEngine.isCancelled()) {
                terminalResult = TaskActionResult(false, "Instagram bulk unlike was cancelled after $processedThisRun verified item(s).", verified = false)
                return@runAutonomousLoop false
            }
            val root = service.getActiveRootNode()
            if (root?.packageName?.toString()?.contains("instagram", true) != true) {
                AgentTaskEngine.recordCompletionEvidence(AgentTaskEngine.CompletionEvidence.AMBIGUOUS, "Foreground app changed during bulk processing")
                AgentTaskEngine.failCurrentStep("Instagram is no longer the foreground app.", blocked = true)
                terminalResult = TaskActionResult(false, "Stopped: Instagram is no longer the foreground app.", verified = false)
                return@runAutonomousLoop false
            }
            var elements = groundingEngine.scanScreen(root)
            if (elements.none { element ->
                    val label = element.primaryLabel.lowercase(Locale.ROOT)
                    label.contains("posts you've liked") || label.contains("posts you liked") ||
                        label.contains("liked posts") || label.contains("liked reels") || label == "likes"
                }) {
                AgentTaskEngine.failCurrentStep("Liked-items list is no longer identifiable on a fresh observation.", blocked = true)
                terminalResult = TaskActionResult(false, "Stopped safely: the liked-items list is no longer identifiable on the fresh screen.", groundingEngine.formatElementsSummary(elements, root), verified = false)
                return@runAutonomousLoop false
            }
            val signature = ScreenSignatureCalculator.computeSignature(root)
            val summary = groundingEngine.formatElementsSummary(elements, root)
            AgentTaskEngine.observe(signature, root.packageName?.toString(), summary)
            AgentTaskEngine.setState(AgentTaskEngine.State.OBSERVING)
            val controls = elements.filter { element ->
                element.isClickable && Regex("^unlike(?:\\b|\\s)", RegexOption.IGNORE_CASE)
                    .containsMatchIn(element.primaryLabel.trim())
            }.sortedBy { it.bounds.top }

            val target = controls.firstOrNull()
            if (target != null) {
                val nearby = elements.filter { element ->
                    !element.isEditable && element.bounds != target.bounds &&
                        abs(element.bounds.centerY() - target.bounds.centerY()) <= 110 &&
                        element.hasTextOrDesc &&
                        !element.primaryLabel.contains("unlike", true) &&
                        !element.primaryLabel.equals("like", true) &&
                        !element.primaryLabel.contains("comment", true)
                }.map { it.primaryLabel.trim() }.filter { it.length >= 3 }.distinct()
                if (nearby.isEmpty()) {
                    AgentTaskEngine.recordAction("resolve Instagram item", "Unlike control has no accessible item identity", false)
                    AgentTaskEngine.failCurrentStep("Unlike control has no unique accessible item identity.", blocked = true)
                    terminalResult = TaskActionResult(false, "Stopped safely: Instagram exposes an Unlike button but not enough nearby item text to identify which item it belongs to.", summary, verified = false)
                    return@runAutonomousLoop false
                }
                val identity = nearby.joinToString("|").lowercase(Locale.ROOT)
                if (requestedType != null && nearby.none { it.contains(requestedType, true) ||
                        (requestedType == "reel" && it.contains("video", true)) ||
                        (requestedType == "post" && it.contains("photo", true)) }) {
                    AgentTaskEngine.failCurrentStep("Visible item type cannot be verified as $requestedType.", blocked = true)
                    terminalResult = TaskActionResult(false, "Stopped safely: the visible liked item cannot be verified as a requested $requestedType.", summary, verified = false)
                    return@runAutonomousLoop false
                }
                if (identity in task.processedItemSignatures) {
                    AgentTaskEngine.recordAction("resolve Instagram item", "Refusing to toggle previously processed item '$identity'", false)
                    AgentTaskEngine.failCurrentStep("A previously processed item identity is still exposed as Unlike.", blocked = true)
                    terminalResult = TaskActionResult(false, "Stopped safely: the same item identity is still exposed as Unlike after an earlier verified action.", summary, verified = false)
                    return@runAutonomousLoop false
                }
                AgentTaskEngine.setState(AgentTaskEngine.State.RESOLVING_TARGET)
                val preCount = controls.size
                AgentTaskEngine.setState(AgentTaskEngine.State.ACTING)
                val dispatched = mutateUi("instagram-unlike:${identity.take(48)}") {
                    service.performClickAtRect(target.bounds)
                }
                if (!dispatched) {
                    AgentTaskEngine.recordAction("unlike:$identity", "UI action was not dispatched", false)
                    AgentTaskEngine.failCurrentStep("Could not dispatch the Unlike action.")
                    terminalResult = TaskActionResult(false, "Could not safely dispatch the Unlike action; stopped.", summary, verified = false)
                    return@runAutonomousLoop false
                }
                val itemWait = waitForUiState(signature, expectedPackage = "instagram", timeoutMs = 6_000L)
                if (!itemWait.ready) {
                    AgentTaskEngine.failCurrentStep("UI did not settle after Unlike action; item result is unverified.", blocked = true)
                    terminalResult = TaskActionResult(false, "Stopped: the Instagram list did not settle after the item action; its result is unverified.", groundingEngine.formatElementsSummary(itemWait.elements, itemWait.root), verified = false)
                    return@runAutonomousLoop false
                }
                val afterRoot = itemWait.root ?: service.getActiveRootNode()
                val afterElements = itemWait.elements
                val afterCount = afterElements.count { it.isClickable &&
                    Regex("^unlike(?:\\b|\\s)", RegexOption.IGNORE_CASE).containsMatchIn(it.primaryLabel.trim()) }
                val sameControlChangedToLike = afterElements.any { element ->
                    element.bounds.centerX().let { abs(it - target.bounds.centerX()) <= 80 } &&
                        abs(element.bounds.centerY() - target.bounds.centerY()) <= 100 &&
                        element.primaryLabel.trim().startsWith("like", true) &&
                        !element.primaryLabel.trim().startsWith("unlike", true)
                }
                val verified = afterCount < preCount || sameControlChangedToLike
                AgentTaskEngine.recordAction("unlike:$identity", "Before=Unlike; afterCount=$afterCount; toggledToLike=$sameControlChangedToLike", verified)
                if (!verified || !AgentTaskEngine.markItemProcessed(identity, true)) {
                    AgentTaskEngine.failCurrentStep("Post-action state could not be verified.", blocked = true)
                    terminalResult = TaskActionResult(false, "Stopped: the item's post-action state could not be verified, so it was not marked processed.", groundingEngine.formatElementsSummary(afterElements, afterRoot), verified = false)
                    return@runAutonomousLoop false
                }
                processedThisRun++
                task.completedSteps.add("Unlike $identity")
                if (task.pendingSteps.isNotEmpty()) task.pendingSteps.removeAt(0)
                AgentTaskEngine.updateActivity("Verified unlike for item $processedThisRun: ${identity.take(90)}", AgentTaskEngine.State.CONTINUING)
                return@runAutonomousLoop true
            }

            // No accessible Unlike action remains on this viewport. Scroll and require
            // fresh, usable observations; repeated unchanged signatures are the only end evidence.
            AgentTaskEngine.setState(AgentTaskEngine.State.ACTING)
            val scrolled = mutateUi("instagram-bulk-scroll") { service.performSmartScroll("down", "large") }
            if (!scrolled) {
                AgentTaskEngine.recordCompletionEvidence(AgentTaskEngine.CompletionEvidence.NO_PROGRESS, "Instagram did not accept a scroll gesture")
                AgentTaskEngine.failCurrentStep("Instagram did not accept a scroll gesture.", blocked = true)
                terminalResult = TaskActionResult(false, "Stopped: Instagram could not scroll the liked-items list; completion is unverified.", summary, verified = false)
                return@runAutonomousLoop false
            }
            val scrollWait = waitForUiState(signature, expectedPackage = "instagram", timeoutMs = 8_000L)
            val afterScrollRoot = scrollWait.root
            elements = scrollWait.elements
            val afterScrollSignature = scrollWait.signature
            if (!scrollWait.ready || afterScrollRoot == null || afterScrollSignature == null || afterScrollSignature.elementCount == 0) {
                AgentTaskEngine.failCurrentStep("Fresh Instagram content did not become ready after scrolling.", blocked = true)
                terminalResult = TaskActionResult(false, "Stopped: the fresh Instagram screen did not become stable after scrolling.", verified = false)
                return@runAutonomousLoop false
            }
            if (signature.isEquivalentTo(afterScrollSignature)) unchangedScrolls++ else unchangedScrolls = 0
            AgentTaskEngine.observe(afterScrollSignature, afterScrollRoot.packageName?.toString(), groundingEngine.formatElementsSummary(elements, afterScrollRoot))
            AgentTaskEngine.current()?.noProgressCount = unchangedScrolls
            if (unchangedScrolls >= 2) {
                if (processedThisRun == 0 && task.processedItemSignatures.isEmpty()) {
                    AgentTaskEngine.recordCompletionEvidence(AgentTaskEngine.CompletionEvidence.AMBIGUOUS, "Reached a stable viewport without verifying any item actions")
                    AgentTaskEngine.failCurrentStep("No item was verifiably unliked before the list stopped progressing.", blocked = true)
                    terminalResult = TaskActionResult(false, "Reached an unchanged viewport, but no item was verifiably unliked; completion is not claimed.", groundingEngine.formatElementsSummary(elements, afterScrollRoot), verified = false)
                    return@runAutonomousLoop false
                }
                val endMarkers = listOf("end of list", "no more posts", "no more reels", "you've seen all", "you have seen all", "you're all caught up", "you are all caught up", "nothing to show")
                val actualEndMarker = elements.any { element -> endMarkers.any(element.primaryLabel.lowercase(Locale.ROOT)::contains) }
                if (!actualEndMarker) {
                    AgentTaskEngine.recordCompletionEvidence(AgentTaskEngine.CompletionEvidence.NO_PROGRESS, "Repeated scroll produced no movement, but the screen exposes no explicit end-of-content marker")
                    AgentTaskEngine.failCurrentStep("Instagram stopped scrolling, but the UI did not prove the end of the liked-items list.", blocked = true)
                    terminalResult = TaskActionResult(false, "Stopped safely after repeated no-progress observations. Instagram did not expose evidence that this is the end of the full liked-items list, so I cannot claim all items were processed.", groundingEngine.formatElementsSummary(elements, afterScrollRoot), verified = false)
                    return@runAutonomousLoop false
                }
                AgentTaskEngine.recordCompletionEvidence(AgentTaskEngine.CompletionEvidence.END_REACHED, "Explicit Instagram end marker visible after two stable post-scroll observations; ${task.processedItemSignatures.size} unique item(s) were individually verified")
                AgentTaskEngine.completeStepByTitle("Observe and process matching items", "${task.processedItemSignatures.size} unique item(s) were verified individually", verified = true)
                AgentTaskEngine.completeStepByTitle("Scroll and wait for more items", "Explicit end marker visible after fresh post-scroll observations", verified = true)
                AgentTaskEngine.completeStepByTitle("Verify list end and results", "End marker and ${task.processedItemSignatures.size} verified item(s)", verified = true)
                AgentTaskEngine.finish(AgentTaskEngine.State.COMPLETED)
                terminalResult = TaskActionResult(true, "Verified Instagram's end-of-list marker after processing ${task.processedItemSignatures.size} item(s).", groundingEngine.formatElementsSummary(elements, afterScrollRoot), verified = true)
                return@runAutonomousLoop false
            }
            true
        }
        terminalResult ?: when {
            loopOutcome.cancelled -> TaskActionResult(false, "Instagram bulk unlike was cancelled after verifying $processedThisRun item(s).", verified = false)
            loopOutcome.reachedLimit -> TaskActionResult(false, "Stopped at the Instagram processing safety limit after verifying $processedThisRun item(s); the list may contain more.", groundingEngine.formatElementsSummary(groundingEngine.scanScreen(service.getActiveRootNode()), service.getActiveRootNode()), verified = false)
            else -> TaskActionResult(false, loopOutcome.error ?: "Instagram processing stopped without verified completion.", groundingEngine.formatElementsSummary(groundingEngine.scanScreen(service.getActiveRootNode()), service.getActiveRootNode()), verified = false)
        }
    }

    private fun resetScrollCount() {
        consecutiveScrollCount = 0
        lastScreenSignature = ""
        duplicateSignatureCount = 0
    }

    private suspend fun dispatchImmediateScreenFrame() {
        try {
            if (screenCaptureManager.isScreenShareActive()) {
                AuraLiveVoiceManager.sendCleanPostActionFrame()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed dispatching immediate frame: ${e.message}")
        }
    }

    private fun observeMultiWindow(
        service: AutomationAccessibilityService,
        forceRefresh: Boolean = true
    ): Triple<AccessibilityNodeInfo?, List<AccessibilityNodeInfo>, List<UiElementInfo>> {
        val allRoots = service.getAllApplicationWindowsRootNodes(forceRefresh = forceRefresh)
            .ifEmpty { listOfNotNull(service.getActiveRootNode(forceRefresh = forceRefresh)) }
        val primaryRoot = allRoots.firstOrNull() ?: service.getActiveRootNode(forceRefresh = forceRefresh)
        val elements = if (allRoots.isNotEmpty()) groundingEngine.scanAllWindows(allRoots) else emptyList()
        return Triple(primaryRoot, allRoots, elements)
    }

    /** Waits for accessibility changes and a stable, non-loading tree; supports instant early exit once [earlySatisfied] holds. */
    suspend fun waitForUiState(
        previousSignature: ScreenSignature? = null,
        expectedPackage: String? = null,
        timeoutMs: Long = 8_000L,
        initialSettleMs: Long = 90L,
        earlySatisfied: ((List<UiElementInfo>) -> Boolean)? = null
    ): UiWaitResult = withContext(Dispatchers.IO) {
        val service = AutomationAccessibilityService.instance
            ?: return@withContext UiWaitResult(false, null, emptyList(), null, false, "Accessibility Service is unavailable")
        val deadline = System.currentTimeMillis() + timeoutMs.coerceIn(400L, 20_000L)
        if (initialSettleMs > 0L) delay(initialSettleMs)
        var lastSignature: ScreenSignature? = null
        var stableSamples = 0
        var latestRoot: AccessibilityNodeInfo? = null
        var latestElements: List<UiElementInfo> = emptyList()
        var latestSignature: ScreenSignature? = null
        AgentTaskEngine.updateActivity("Waiting for the app UI to settle", AgentTaskEngine.State.WAITING_FOR_UI)
        while (System.currentTimeMillis() < deadline) {
            if (AgentTaskEngine.isCancelled()) {
                return@withContext UiWaitResult(false, latestRoot, latestElements, latestSignature, false, "Task was cancelled while waiting for UI")
            }
            val (primaryRoot, allRoots, scannedElements) = observeMultiWindow(service)
            latestRoot = primaryRoot
            latestElements = scannedElements
            latestSignature = ScreenSignatureCalculator.computeCombinedSignature(allRoots)
            val pkg = latestRoot?.packageName?.toString().orEmpty()
            val packageReady = expectedPackage.isNullOrBlank() || pkg.contains(expectedPackage, ignoreCase = true)
            val loading = latestElements.any { element ->
                val label = element.primaryLabel.lowercase(Locale.ROOT)
                listOf("loading", "buffering", "please wait", "working…", "working...").any(label::contains)
            }
            AgentTaskEngine.observe(latestSignature, pkg, groundingEngine.formatElementsSummary(latestElements, latestRoot))
            if (packageReady && !loading && latestRoot != null) {
                if (earlySatisfied != null && earlySatisfied(scannedElements)) {
                    AgentTaskEngine.setState(AgentTaskEngine.State.VERIFYING)
                    return@withContext UiWaitResult(
                        true, latestRoot, latestElements, latestSignature,
                        previousSignature != null && !latestSignature.isEquivalentTo(previousSignature),
                        "Target UI condition verified immediately"
                    )
                }
                if (latestSignature.isEquivalentTo(lastSignature)) stableSamples++ else stableSamples = 0
                if (stableSamples >= 1) {
                    AgentTaskEngine.setState(AgentTaskEngine.State.VERIFYING)
                    return@withContext UiWaitResult(
                        true, latestRoot, latestElements, latestSignature,
                        previousSignature != null && !latestSignature.isEquivalentTo(previousSignature),
                        "UI tree stable across fresh accessibility observations"
                    )
                }
            } else {
                stableSamples = 0
            }
            lastSignature = latestSignature
            val revision = AutomationAccessibilityService.uiChanges.value.revision
            val waitedForEvent = withTimeoutOrNull(140L) {
                AutomationAccessibilityService.uiChanges.first { it.revision > revision }
                true
            } ?: false
            if (!waitedForEvent) delay(60L)
        }
        AgentTaskEngine.updateActivity("UI did not become stable before the wait deadline", AgentTaskEngine.State.RECOVERING)
        UiWaitResult(false, latestRoot, latestElements, latestSignature,
                previousSignature != null && latestSignature != null && !latestSignature.isEquivalentTo(previousSignature),
            "Timed out waiting for a stable non-loading accessibility tree")
    }

    /**
     * Executes a precise visual click on the requested UI element.
     * Snaps to the exact hardware bounding box Rect from the accessibility tree.
     */
    suspend fun handleClick(
        targetName: String,
        elementId: Int? = null,
        description: String? = null,
        isToggle: Boolean = false,
        x: Int? = null,
        y: Int? = null,
        allowChromeMenuForSettings: Boolean = false,
        forbidAddingInstagramLike: Boolean = false,
        taskGoal: String = "",
        expectedResult: String? = null
    ): TaskActionResult = withContext(Dispatchers.IO) {
        if (taskGoal.isNotBlank()) AgentTaskEngine.begin(taskGoal)
        AgentTaskEngine.setState(AgentTaskEngine.State.OBSERVING)
        resetScrollCount()
        val service = AutomationAccessibilityService.instance
        if (service == null) {
            val shown = requestAccessibilityPopup("Tap '$targetName'") {
                handleClick(
                    targetName = targetName,
                    description = description,
                    isToggle = isToggle,
                    x = x,
                    y = y,
                    allowChromeMenuForSettings = allowChromeMenuForSettings,
                    forbidAddingInstagramLike = forbidAddingInstagramLike,
                    taskGoal = taskGoal
                )
            }
            return@withContext TaskActionResult(
                success = false,
                message = if (shown) {
                    "Accessibility Service is not enabled yet. Permission popup shown — once you enable Aura AI Automation, the tap will retry automatically."
                } else {
                    "Accessibility Service is not running. Please enable Aura AI Automation in Accessibility Settings."
                }
            )
        }

        // Apply the same sensitive-action gate to visual taps as named/accessibility taps.
        if (isSensitiveTarget(targetName, description)) {
            return@withContext TaskActionResult(
                success = false,
                message = "Sensitive action detected ('$targetName'). Please ask the user for explicit confirmation before proceeding.",
                requiresUserConfirmation = true
            )
        }

        // A stale or confused model must not send an email just because it found a
        // button labelled Send. Require the active user task to explicitly request it.
        val initialRoot = service.getActiveRootNode()
        val initialPackage = initialRoot?.packageName?.toString().orEmpty().lowercase(Locale.ROOT)
        // #6 & #9: Route internal Aura screens/chats/questionnaires natively instead of Accessibility clicks,
        // EXCEPT when a Settings subscreen or modal dialog (e.g. Add Voice Contact) is open!
        val auraModalOrSettingsOpen = (initialPackage.contains("com.example.gemini") || initialPackage.contains("com.aura.ai")) &&
            com.example.gemini.data.live.ChatContextBridge.isSettingsOrModalActive()
        if ((initialPackage.contains("com.example.gemini") || initialPackage.contains("com.aura.ai")) && !auraModalOrSettingsOpen) {
            val activeQn = com.example.gemini.data.live.ChatContextBridge.getActivePendingQuestionnaire()
            if (activeQn != null &&
                com.example.gemini.data.live.ChatQuestionnaireHelper.isQuestionnaireClickPhrase(targetName, taskGoal, activeQn)
            ) {
                val qnRes = com.example.gemini.data.live.ChatContextBridge.answerActiveChatQuestion(
                    answer = targetName.ifBlank { taskGoal },
                    action = "submit"
                )
                return@withContext TaskActionResult(
                    success = qnRes.success,
                    message = qnRes.message,
                    verified = qnRes.success
                )
            }
            val navInput = when {
                com.example.gemini.data.live.AppNavigationRouter.resolve(targetName) != null -> targetName
                com.example.gemini.data.live.AppNavigationRouter.resolve(taskGoal) != null -> taskGoal
                else -> null
            }
            if (navInput != null) {
                val navRes = com.example.gemini.data.live.ChatContextBridge.navigateToInternalScreen(navInput)
                return@withContext TaskActionResult(
                    success = navRes.success,
                    message = navRes.message,
                    verified = navRes.success
                )
            }
            if (com.example.gemini.data.live.ChatMatcher.isLikelyChatOpenPhrase(targetName) ||
                com.example.gemini.data.live.ChatMatcher.isLikelyChatOpenPhrase(taskGoal)
            ) {
                val chatRes = com.example.gemini.data.live.ChatContextBridge.openChatByName(targetName)
                return@withContext TaskActionResult(
                    success = chatRes.success,
                    message = chatRes.message,
                    verified = chatRes.success
                )
            }
            return@withContext TaskActionResult(
                success = false,
                message = "Accessibility click is disabled on Aura's own UI. Use native Aura tools instead (answer_chat_question, navigate_app_screen, create_new_chat, open_chat_by_id, open_chat_by_name, send_message_to_chat, open_in_app_browser, close_in_app_browser).",
                verified = false
            )
        }
        val normalizedTarget = targetName.lowercase(Locale.ROOT).trim()
        // #16: Instagram DM Inbox guard — refuse to click bottom nav tabs or random feed items when trying to open a DM contact from Home/Explore
        if (initialPackage.contains("instagram") &&
            (taskGoal.contains("dm", ignoreCase = true) || taskGoal.contains("message", ignoreCase = true)) &&
            normalizedTarget !in setOf("messages", "direct", "messenger", "inbox", "search", "reels", "home", "profile", "send", "back", "like", "comment", "share")
        ) {
            val igElements = groundingEngine.scanScreen(initialRoot)
            val isInDirectInbox = igElements.any { el ->
                val v = el.viewId.lowercase(Locale.ROOT)
                val l = el.primaryLabel.lowercase(Locale.ROOT)
                v.contains("direct_inbox") || v.contains("row_inbox") || v.contains("inbox_search") ||
                    v.contains("thread_title") || l == "primary" || l == "requests" || l == "messages"
            }
            val isBottomNavTab = igElements.any { el ->
                val v = el.viewId.lowercase(Locale.ROOT)
                val l = el.primaryLabel.lowercase(Locale.ROOT)
                (v.contains("search_tab") || v.contains("feed_tab") || v.contains("clips_tab") || v.contains("profile_tab")) &&
                    l.contains(normalizedTarget)
            }
            if (!isInDirectInbox && isBottomNavTab) {
                return@withContext TaskActionResult(
                    success = false,
                    message = "FAILED: Currently not in Instagram Direct Messages inbox. Refused to tap bottom navigation tab '$targetName'. Open Direct Messages (top-right Messenger icon) first.",
                    currentStateSummary = groundingEngine.formatElementsSummary(igElements, initialRoot),
                    verified = false
                )
            }
        }
        val isGmailSend = initialPackage.contains("com.google.android.gm") &&
            (normalizedTarget == "send" || normalizedTarget == "send email" || normalizedTarget == "send message")
        if (isGmailSend) {
            val goal = taskGoal.lowercase(Locale.ROOT)
            val explicitEmailRequest = (goal.contains("email") || goal.contains("gmail")) &&
                (goal.contains("send") || goal.contains("email this") || goal.contains("mail this"))
            if (!explicitEmailRequest) {
                return@withContext TaskActionResult(
                    success = false,
                    message = "Blocked Gmail Send: the active user request did not explicitly ask to send an email. No message was sent.",
                    currentStateSummary = captureCurrentStateSummary(service),
                    verified = false
                )
            }
            val gmailElements = groundingEngine.scanScreen(initialRoot)
            if (gmailElements.any { it.primaryLabel.contains("add at least one recipient", ignoreCase = true) }) {
                return@withContext TaskActionResult(
                    success = false,
                    message = "Blocked Gmail Send because Gmail says no recipient is present. Add and verify the intended recipient first.",
                    currentStateSummary = groundingEngine.formatElementsSummary(gmailElements, initialRoot),
                    verified = false
                )
            }
        }

        // CLICK DEBOUNCE / RATE LIMITER: Prevent rapid machine-gun tapping
        val now = System.currentTimeMillis()
        val timeSinceLast = now - lastClickTimestamp
        if (timeSinceLast < 280L) {
            delay(280L - timeSinceLast)
        }

        // DIRECT VISUAL COORDINATE TAP (100% Precision Vision Mode):
        // When Screen Share is active, Gemini can pass normalized coordinates (0-1000)
        // to directly tap any visual button, icon, or element with physical precision!
        if (x != null && y != null && x in 0..1000 && y in 0..1000 && screenCaptureManager.isSharing.value) {
            if (AgentTaskEngine.isCancelled()) {
                return@withContext TaskActionResult(
                    success = false,
                    message = "Tap cancelled before dispatch.",
                    verified = false,
                    code = "cancelled"
                )
            }
            val dm = realDisplayMetrics(service)
            var physicalX = (x / 1000f) * dm.widthPixels
            var physicalY = (y / 1000f) * dm.heightPixels

            val rootBeforeVisualTap = service.getActiveRootNode()
            val elementsBeforeVisualTap = groundingEngine.scanScreen(rootBeforeVisualTap)
            val hitElement = elementsBeforeVisualTap
                .filter { it.isClickable && it.bounds.contains(physicalX.toInt(), physicalY.toInt()) }
                .minByOrNull { it.bounds.width().toLong() * it.bounds.height().toLong() }
            val hitBoundsNorm = hitElement?.let {
                com.example.gemini.data.live.NormCoord.toNormBounds(
                    it.bounds.left, it.bounds.top, it.bounds.right, it.bounds.bottom,
                    dm.widthPixels, dm.heightPixels
                )
            }
            val targetWords = targetName.lowercase(Locale.ROOT)
                .replace("\\b(icon|button|item|the|on|screen)\\b".toRegex(), " ")
                .split(Regex("[^a-z0-9]+"))
                .filter { it.length >= 3 }
            var confidenceBasis = "coordinate_only"
            if (hitElement != null && hitElement.hasTextOrDesc) {
                val hitLabel = hitElement.primaryLabel.lowercase(Locale.ROOT)
                val labelAgrees = targetWords.isEmpty() || targetWords.any { hitLabel.contains(it) } ||
                    targetName.lowercase(Locale.ROOT).contains(hitLabel)
                if (!labelAgrees) {
                    return@withContext TaskActionResult(
                        success = false,
                        message = "The screen point lands on '${hitElement.primaryLabel}', which does not match '$targetName'. No tap was made.",
                        currentStateSummary = captureCurrentStateSummary(service),
                        verified = false,
                        matchedLabel = hitElement.primaryLabel,
                        matchedBoundsNorm = hitBoundsNorm,
                        confidenceBasis = "label_mismatch",
                        code = "target_mismatch_look_again"
                    )
                }
                // Snap to the current clickable target's accessibility bounds rather than the model's estimated point.
                physicalX = hitElement.bounds.exactCenterX()
                physicalY = hitElement.bounds.exactCenterY()
                confidenceBasis = if (targetWords.isEmpty()) "hit_snap" else "label_agreement"
            } else if (targetWords.isNotEmpty() && !groundingEngine.isGoogleFlowSurface(elementsBeforeVisualTap)) {
                // FR-5 rule 3: if point misses (or lands on a blank-label surface) while a matching labeled
                // clickable control exists elsewhere, refuse and return its bounds so Gemini can re-aim.
                val alternate = elementsBeforeVisualTap.firstOrNull { el ->
                    el.isClickable && el.hasTextOrDesc &&
                        targetWords.any { w -> el.primaryLabel.lowercase(Locale.ROOT).contains(w) }
                }
                if (alternate != null) {
                    val altNorm = com.example.gemini.data.live.NormCoord.toNormBounds(
                        alternate.bounds.left, alternate.bounds.top, alternate.bounds.right, alternate.bounds.bottom,
                        dm.widthPixels, dm.heightPixels
                    )
                    return@withContext TaskActionResult(
                        success = false,
                        message = "Point ($x,$y) missed '$targetName'; found matching control '${alternate.primaryLabel}' at a different position. Inspect/re-aim before tapping.",
                        currentStateSummary = captureCurrentStateSummary(service),
                        verified = false,
                        matchedLabel = alternate.primaryLabel,
                        matchedBoundsNorm = altNorm,
                        confidenceBasis = "label_mismatch",
                        code = "target_mismatch_look_again"
                    )
                }
            }

            val rootPkg = service.getActiveRootNode()?.packageName?.toString() ?: ""
            val isBrowser = rootPkg.contains("chrome", ignoreCase = true) || rootPkg.contains("browser", ignoreCase = true)
            val targetLower = targetName.lowercase(Locale.ROOT)

            if (isBrowser && groundingEngine.isGoogleFlowSurface(elementsBeforeVisualTap)) {
                // Block accidental clicks on settings tags in Google Flow (e.g. Video • 720p • 8s • x1)
                val isSubmit = targetLower.contains("generate") || targetLower.contains("submit") ||
                        targetLower.contains("arrow") || targetLower.contains("create") || targetLower.contains("enter") || targetLower.contains("send")
                if (!isSubmit && (targetLower.contains("video") || targetLower.contains("720p") || targetLower.contains("8s") || targetLower.contains("x1") || targetLower.contains("frames") || targetLower.contains("omni") || targetLower.contains("ingredients"))) {
                    Log.w(TAG, "Blocked accidental tap on Google Flow settings chip: '$targetName' at ($x, $y)")
                    return@withContext TaskActionResult(
                        success = false,
                        message = "Refusing to click video settings chip. The prompt is ready; click the Generate arrow [→] on the right to start.",
                        verified = false,
                        code = "target_mismatch_look_again"
                    )
                }
            }

            // Suppress rapid duplicate clicks on identical coordinates within 1.8s (refused, never success-shaped no-op)
            if (Math.abs(physicalX - lastClickPhysicalX) < 30f && Math.abs(physicalY - lastClickPhysicalY) < 30f && (now - lastClickTimestamp) < 1800L) {
                Log.w(TAG, "Suppressed rapid duplicate click at ($physicalX, $physicalY)")
                return@withContext TaskActionResult(
                    success = false,
                    message = "Already tapped at this location. Waiting for UI update.",
                    verified = false,
                    matchedLabel = hitElement?.primaryLabel?.takeIf { it.isNotBlank() },
                    matchedBoundsNorm = hitBoundsNorm,
                    confidenceBasis = confidenceBasis,
                    code = "duplicate_suppressed"
                )
            }

            val isSubmitIntent = targetLower.contains("generate") || targetLower.contains("submit") ||
                    targetLower.contains("arrow") || targetLower.contains("create") || targetLower.contains("enter") || targetLower.contains("send")

            // Inside Google Flow specifically, if visual hit missed an accessibility node, try resolving
            // the visible submit/generate node rather than hardcoding static coordinates across all sites.
            if (isBrowser && isSubmitIntent && hitElement == null && !service.isKeyboardVisible() &&
                groundingEngine.isGoogleFlowSurface(elementsBeforeVisualTap)) {
                val flowSubmit = groundingEngine.findTargetElement(elementsBeforeVisualTap, targetName)
                if (flowSubmit != null && flowSubmit.isClickable) {
                    physicalX = flowSubmit.bounds.exactCenterX()
                    physicalY = flowSubmit.bounds.exactCenterY()
                }
            }

            lastClickTimestamp = System.currentTimeMillis()
            lastClickPhysicalX = physicalX
            lastClickPhysicalY = physicalY

            Log.i(TAG, "Direct visual tap at normalized ($x, $y) -> physical ($physicalX, $physicalY)")
            val preTapSignature = ScreenSignatureCalculator.computeSignature(rootBeforeVisualTap)
            AgentTaskEngine.setState(AgentTaskEngine.State.ACTING)
            val clicked = mutateUi("visual-click:$targetName") { service.clickAt(physicalX, physicalY) }
            val tapDelay = if (isBrowser) 800L else 400L
            delay(tapDelay)
            if (AgentTaskEngine.isCancelled()) {
                return@withContext TaskActionResult(
                    success = clicked,
                    message = if (clicked) "Tap dispatched, cancelled before post-tap frame." else "Tap cancelled.",
                    verified = false,
                    matchedLabel = hitElement?.primaryLabel?.takeIf { it.isNotBlank() },
                    matchedBoundsNorm = hitBoundsNorm,
                    confidenceBasis = confidenceBasis,
                    code = "cancelled"
                )
            }
            dispatchImmediateScreenFrame()
            val rootAfterVisualTap = service.getActiveRootNode()
            val elementsAfterVisualTap = groundingEngine.scanScreen(rootAfterVisualTap)
            val postTapSignature = ScreenSignatureCalculator.computeSignature(rootAfterVisualTap)
            val signatureChanged = !postTapSignature.isEquivalentTo(preTapSignature)
            val cleanExpected = expectedResult?.trim()?.takeIf { it.isNotBlank() }
            val expectedMatched = cleanExpected?.let { exp ->
                elementsAfterVisualTap.any {
                    it.primaryLabel.contains(exp, ignoreCase = true) ||
                        it.contentDescription.contains(exp, ignoreCase = true)
                }
            }
            val verifiedNow = clicked && if (cleanExpected != null) {
                expectedMatched == true
            } else {
                signatureChanged
            }
            return@withContext TaskActionResult(
                success = clicked,
                message = if (!clicked) {
                    "Tap could not be dispatched for '$targetName'. No action was completed."
                } else if (verifiedNow && cleanExpected != null) {
                    "Tapped '$targetName' and verified expected result '$cleanExpected' on screen."
                } else if (verifiedNow) {
                    "Tapped '$targetName' and observed a screen change. Inspect if you need to confirm a specific item."
                } else if (cleanExpected != null) {
                    "Tap was dispatched for '$targetName', but expected result '$cleanExpected' was not observed yet. Inspect the screen before claiming success."
                } else {
                    "Tap was dispatched for '$targetName', but a screen change was not detected. Do not claim it succeeded; inspect the screen before deciding what to do next."
                },
                currentStateSummary = groundingEngine.formatElementsSummary(elementsAfterVisualTap, rootAfterVisualTap),
                verified = verifiedNow,
                matchedLabel = hitElement?.primaryLabel?.takeIf { it.isNotBlank() },
                matchedBoundsNorm = hitBoundsNorm,
                confidenceBasis = confidenceBasis,
                code = when {
                    !clicked -> "execution_failed"
                    verifiedNow -> "success"
                    else -> "executed_unverified"
                }
            )
        }
        // Anti-Clear-Search Guard: prevent AI from reflexively clicking "Clear search" in the middle of a search task
        if (isClearSearchButton(targetName, description)) {
            return@withContext TaskActionResult(
                success = false,
                message = "Refusing to click '$targetName'. Do not clear or erase the search input! Instead, click a matching result/folder from the list below, or submit.",
                currentStateSummary = captureCurrentStateSummary(service)
            )
        }

        // GOOGLE FLOW / VIDEO SETTINGS PANEL GUARD:
        // Block clicks on video quality, duration, multiplier, and settings-panel elements.
        // These are NEVER valid targets during content creation — the user wants to type a prompt!
        val settingsBlocklistExact = setOf(
            "16:9", "9:16", "360p", "480p", "720p", "1080p",
            "4s", "6s", "8s", "10s", "12s", "15s",
            "x1", "x2", "x3", "x4", "x5",
            "frames", "ingredients", "omni 1.1 flash", "omni", "veo 2"
        )
        val rawTargetLower = targetName.trim().lowercase()
        if (settingsBlocklistExact.contains(rawTargetLower) ||
            // Also block if it's ONLY a number+unit pattern like "8s" "720p" "x2"
            rawTargetLower.matches(Regex("\\d+[sp]|x\\d+|\\d+[sS]ec?"))) {
            return@withContext TaskActionResult(
                success = false,
                message = "BLOCKED: '$targetName' is a Google Flow video settings control (quality/duration/multiplier). Do NOT click these. The ONLY thing you should do is: call type_text(text='<your prompt>', target_input_name='What do you want to create') to type the video description into the prompt box. THEN call inspect_screen() to find the arrow/generate button ID and click it.",
                currentStateSummary = captureCurrentStateSummary(service)
            )
        }


        // Anti-Search-Loop on Web Search Pages: prevent model from re-tapping search bar when results are visible
        if (isBrowserSearchScreen(service) && (targetName.equals("search", ignoreCase = true) || targetName.contains("search bar", ignoreCase = true) || targetName.contains("url_bar", ignoreCase = true))) {
            val root = service.getActiveRootNode()
            val elements = groundingEngine.scanScreen(root)
            val resultLinks = elements.filter { it.isClickable && !it.isEditable && it.bounds.top > 250 && it.text.isNotBlank() }
            if (resultLinks.isNotEmpty()) {
                val bestLink = resultLinks.first()
                Log.i(TAG, "Re-routing search bar click on search results page to top result link: '${bestLink.primaryLabel}'")
                val clicked = mutateUi("click-search-result") { service.performClickAtRect(bestLink.bounds) }
                delay(700)
                dispatchImmediateScreenFrame()
                val rootAfter = service.getActiveRootNode()
                val elementsAfter = groundingEngine.scanScreen(rootAfter)
                return@withContext TaskActionResult(
                    success = clicked,
                    message = "Navigating to website: automatically clicked search result link '${bestLink.primaryLabel}'. Wait for page to load and locate generation prompt input.",
                    currentStateSummary = groundingEngine.formatElementsSummary(elementsAfter, rootAfter)
                )
            }
        }

        val initialObs = observeMultiWindow(service)
        var rootBefore = initialObs.first
        val allRootsBefore = initialObs.second
        var elementsBefore = initialObs.third
        val rootPkgBefore = rootBefore?.packageName?.toString() ?: ""

        // Quiz Read-Only Lock & Consecutive Toggle Breaker (FoneClaw + Sanna + Phone-MCP)
        val quizStatePre = McqGrounder.detectQuizState(elementsBefore)
        PhoneControlKernel.RiskPolicyGate.checkExecutionBlocked(
            toolName = "click_ui_element",
            targetName = targetName,
            foregroundPkg = rootPkgBefore,
            hasMcqContext = quizStatePre.isMcqScreen
        )?.let { blockedReason ->
            return@withContext TaskActionResult(
                success = false,
                message = blockedReason,
                currentStateSummary = groundingEngine.formatElementsSummary(elementsBefore, rootBefore),
                verified = false
            )
        }
        if (PhoneControlKernel.ActionHistoryTracker.detectRepeatedSameTargetToggle("click", targetName, maxRepeats = 3)) {
            return@withContext TaskActionResult(
                success = false,
                message = "ActionHistoryTracker blocked repeated identical click on '$targetName'. Re-inspect screen state before choosing another action.",
                currentStateSummary = groundingEngine.formatElementsSummary(elementsBefore, rootBefore),
                verified = false
            )
        }
        if (rootPkgBefore.contains("com.example.gemini")) {
            val lower = targetName.lowercase(Locale.ROOT).trim()
            if (lower.contains("new chat") || lower.contains("nayi chat") || lower.contains("start a new chat") || lower.contains("fresh chat")) {
                com.example.gemini.data.live.ChatContextBridge.createNewChat()
                return@withContext TaskActionResult(
                    success = true,
                    message = "Opened new chat natively inside Aura.",
                    verified = true
                )
            }
        }
        val preTapSignature = ScreenSignatureCalculator.computeCombinedSignature(allRootsBefore)
        val repeatedTarget = targetName.lowercase(Locale.ROOT).trim()
        if (repeatedTarget.isNotBlank() && repeatedTarget == lastUnverifiedClickTarget &&
            lastUnverifiedClickScreen?.isEquivalentTo(preTapSignature) == true) {
            return@withContext TaskActionResult(
                success = false,
                message = "Refusing to repeat '$targetName': the previous tap did not change this screen. No second tap was made; inspect the current screen or choose a different target.",
                currentStateSummary = groundingEngine.formatElementsSummary(elementsBefore, rootBefore),
                verified = false
            )
        }
        val onInstagram = rootBefore?.packageName?.toString()?.contains("instagram", ignoreCase = true) == true
        val asksToLike = Regex("\\blike\\b", RegexOption.IGNORE_CASE).containsMatchIn("$targetName ${description.orEmpty()}") &&
            !"$targetName ${description.orEmpty()}".contains("unlike", ignoreCase = true)
        if (forbidAddingInstagramLike && onInstagram && asksToLike) {
            return@withContext TaskActionResult(
                success = false,
                message = "Blocked a Like action during an Instagram bulk unlike task. Use the Likes screen's Select mode and its Unlike action; do not open a Reel or add likes.",
                currentStateSummary = groundingEngine.formatElementsSummary(elementsBefore, rootBefore),
                verified = false
            )
        }
        val isFlowScreen = groundingEngine.isGoogleFlowSurface(elementsBefore)

        val initialTarget = groundingEngine.findTargetElement(
            elements = elementsBefore,
            targetName = targetName,
            isToggleIntent = isToggle || isTogglePhrase(targetName) || isTogglePhrase(description ?: ""),
            elementId = elementId
        )

        // Search-Result Loop Guard:
        // If on a browser search page and the target resolved was an editable search bar,
        // NEVER re-tap the search bar when search result links are visible below!
        var groundedTarget = if (isBrowserSearchScreen(service) && (initialTarget?.isEditable == true || initialTarget?.viewId?.contains("search", ignoreCase = true) == true || initialTarget?.viewId?.contains("url_bar", ignoreCase = true) == true) && elementId == null) {
            val resultLinks = elementsBefore.filter { !it.isEditable && it.bounds.top > 250 && (it.isClickable || it.bounds.top > 280) && (it.text.isNotBlank() || it.contentDescription.isNotBlank()) }
            if (resultLinks.isNotEmpty()) {
                val qTokens = targetName.lowercase(Locale.ROOT).split("\\s+".toRegex()).filter { it.length > 2 }
                val bestResult = resultLinks.filter { el ->
                    qTokens.any { t -> el.primaryLabel.lowercase(Locale.ROOT).contains(t) }
                }.firstOrNull() ?: resultLinks.first()
                Log.i(TAG, "Prevented search bar re-tap: re-routing target from search bar to search result '${bestResult.primaryLabel}' (id=${bestResult.id})")
                bestResult
            } else {
                initialTarget
            }
        } else {
            initialTarget
        }

        // Video 2/3 Fix: fallback matching for Instagram DM shared reel cards & play icons
        if (groundedTarget == null && onInstagram && (
                normalizedTarget.contains("reel") || normalizedTarget.contains("video") ||
                    normalizedTarget.contains("play") || normalizedTarget.contains("chalao") ||
                    normalizedTarget.contains("shared")
                )
        ) {
            groundedTarget = elementsBefore.firstOrNull { el ->
                val hay = "${el.primaryLabel} ${el.contentDescription} ${el.viewId}".lowercase(Locale.ROOT)
                el.isClickable && (
                    hay.contains("reel") || hay.contains("clip") ||
                        hay.contains("video") || hay.contains("shared") ||
                        hay.contains("thumbnail") || hay.contains("play")
                    )
            } ?: elementsBefore.firstOrNull { el ->
                val v = el.viewId.lowercase(Locale.ROOT)
                el.isClickable && (v.contains("message_content") || v.contains("media")) && el.bounds.height() > 140
            }
        }

        val isChrome = (rootBefore?.packageName?.toString() ?: "").contains("chrome", ignoreCase = true)
        val wantsChromeSettings = isChrome && targetName.contains("settings", ignoreCase = true)
        val wantsChromeIncognito = isChrome && Regex("\\b(incognito|inkinido|in cognito|cognition|private tab|private mode)\\b")
            .containsMatchIn(normalizedTarget)
        val alreadyOnIncognitoTarget = groundedTarget != null &&
            !isBrowserOverflowMenu(groundedTarget) &&
            groundedTarget.primaryLabel.contains("incognito", ignoreCase = true)

        if (wantsChromeSettings && (groundedTarget == null || isBrowserOverflowMenu(groundedTarget))) {
            return@withContext openChromeMenuAndSelect(
                service = service,
                itemQuery = "Settings",
                fallbackQueries = listOf("Settings", "menu_item_settings"),
                verifyOpened = { els ->
                    els.any { it.primaryLabel.contains("settings", ignoreCase = true) || it.viewId.contains("settings", ignoreCase = true) }
                },
                successMsg = "Chrome Settings opened and screen change verified.",
                failMsg = "Tapped Chrome Settings, but could not verify the Settings screen. Inspect the current screen."
            )
        }

        if (wantsChromeIncognito && !alreadyOnIncognitoTarget) {
            return@withContext openChromeMenuAndSelect(
                service = service,
                itemQuery = "New Incognito tab",
                fallbackQueries = listOf("New Incognito tab", "Incognito tab", "Incognito", "New private tab"),
                verifyOpened = { els -> isChromeIncognitoScreen(els) },
                successMsg = "Chrome Incognito tab opened and verified.",
                failMsg = "Tapped Chrome Incognito option, inspect current screen to confirm Incognito tab."
            )
        }

        if (groundedTarget != null) {
            // FR-5 rule 5: refuse weak spatial/generic_image fallbacks when query names a specific non-media control.
            val namedBasis = computeNamedConfidenceBasis(groundedTarget, targetName, elementId)
            val queryLowerNamed = targetName.trim().lowercase(Locale.ROOT)
            val isGenericMediaQuery = queryLowerNamed in setOf(
                "image", "photo", "thumbnail", "picture", "first photo", "first image"
            )
            val qTokens = queryLowerNamed.split(Regex("[^a-z0-9]+")).filter { it.length >= 3 }
            val matchedHay = "${groundedTarget.primaryLabel} ${groundedTarget.contentDescription} ${groundedTarget.viewId.substringAfterLast('/')}"
                .lowercase(Locale.ROOT)
            if ((namedBasis == "spatial" || namedBasis == "generic_image") &&
                qTokens.isNotEmpty() &&
                !isGenericMediaQuery &&
                qTokens.none { matchedHay.contains(it) }
            ) {
                val dmNamed = realDisplayMetrics(service)
                return@withContext TaskActionResult(
                    success = false,
                    message = "Grounding only found '${groundedTarget.primaryLabel}' via $namedBasis fallback, which does not match '$targetName'. No tap was made; inspect_screen and pass element_id or exact label.",
                    currentStateSummary = captureCurrentStateSummary(service),
                    verified = false,
                    matchedLabel = groundedTarget.primaryLabel,
                    matchedBoundsNorm = com.example.gemini.data.live.NormCoord.toNormBounds(
                        groundedTarget.bounds.left, groundedTarget.bounds.top,
                        groundedTarget.bounds.right, groundedTarget.bounds.bottom,
                        dmNamed.widthPixels, dmNamed.heightPixels
                    ),
                    confidenceBasis = namedBasis,
                    code = "target_mismatch_look_again"
                )
            }
        }

        if (groundedTarget == null) {
            if (isFlowScreen) {
                return@withContext TaskActionResult(
                    success = false,
                    message = "Could not find '$targetName' as an actionable control on Google Flow. No tap or scroll was made; inspect the current screen and choose a visible Flow control.",
                    currentStateSummary = captureCurrentStateSummary(service),
                    verified = false
                )
            }

            // Never run a 20-scroll search when a popup menu/dialog overlay is open OR when targeting
            // toolbar/menu controls like "3 dots", "incognito", "menu", "settings", "close", etc.
            val popupOpen = allRootsBefore.size > 1
            val isToolbarOrMenuTarget = Regex("\\b(dot|dots|line|lines|menu|more options|incognito|inkinido|private|new tab|tab|toolbar|back|close|settings|share|search)\\b")
                .containsMatchIn(normalizedTarget)
            if (popupOpen || isToolbarOrMenuTarget) {
                // In Chrome/browsers, if toolbar auto-hid from prior scroll, swipe gently up once to reveal toolbar & re-check
                if (isChrome && !popupOpen) {
                    mutateUi("reveal-chrome-toolbar") { service.performSmartScrollAndAwait("up", "short") }
                    delay(450)
                    val (revealedRoot, _, revealedElements) = observeMultiWindow(service)
                    val foundInToolbar = groundingEngine.findTargetElement(
                        elements = revealedElements,
                        targetName = targetName,
                        isToggleIntent = isToggle,
                        elementId = elementId
                    )
                    if (foundInToolbar != null) {
                        val clicked = mutateUi("click-revealed:${foundInToolbar.primaryLabel}") {
                            service.performClickAtRectAndAwait(foundInToolbar.bounds)
                        }
                        delay(450)
                        val (postRoot, _, postEls) = observeMultiWindow(service)
                        return@withContext TaskActionResult(
                            success = clicked,
                            message = if (clicked) "Clicked '${foundInToolbar.primaryLabel}' after revealing toolbar. Inspect current elements before next action." else "Failed to click '${foundInToolbar.primaryLabel}'.",
                            currentStateSummary = groundingEngine.formatElementsSummary(postEls, postRoot),
                            verified = clicked
                        )
                    }
                }
                val (pkg, title) = groundingEngine.extractScreenContext(rootBefore, elementsBefore)
                return@withContext TaskActionResult(
                    success = false,
                    message = "Could not find '$targetName' on current screen ('$title' in $pkg). Scrolled search skipped so open menus/toolbars aren't dismissed.",
                    currentStateSummary = groundingEngine.formatElementsSummary(elementsBefore, rootBefore),
                    verified = false
                )
            }

            // Jiwa OCR label fallback: the Accessibility tree had no match on this
            // screen (games/canvas/WebViews). Read on-screen text once and tap the
            // matching label's center; fall through to bounded scroll search if OCR misses.
            val ocrCenter = OcrGroundingEngine.findTextCenterOnLatestFrame(targetName)
            if (ocrCenter != null) {
                // OCR fractions are relative to the downscaled (768px) capture
                // frame; taps need physical display pixels.
                val dm = realDisplayMetrics(service)
                val ocrX = ocrCenter.first.coerceIn(0f, 1f) * dm.widthPixels
                val ocrY = ocrCenter.second.coerceIn(0f, 1f) * dm.heightPixels
                val clicked = mutateUi("ocr-click:$targetName") { service.clickAt(ocrX, ocrY) }
                delay(450)
                dispatchImmediateScreenFrame()
                val (ocrPostRoot, _, ocrPostEls) = observeMultiWindow(service)
                return@withContext TaskActionResult(
                    success = clicked,
                    message = if (clicked) {
                        "Clicked '$targetName' via OCR screen-text grounding (Accessibility tree had no match). Inspect the new screen before the next action."
                    } else {
                        "OCR found '$targetName' on screen but the tap did not register. Inspect the screen and choose another way."
                    },
                    currentStateSummary = groundingEngine.formatElementsSummary(ocrPostEls, ocrPostRoot),
                    verified = clicked
                )
            }

            // Bounded scroll search across lists (#16: cap YouTube scroll retries to 2 instead of scrolling endlessly)
            val isYouTubeFeed = (rootBefore?.packageName?.toString() ?: "").contains("youtube", ignoreCase = true)
            val maxSearchScrolls = if (isYouTubeFeed) 2 else 6
            Log.d(TAG, "Target '$targetName' not visible on current screen. Running bounded auto-scroll search (max=$maxSearchScrolls)...")
            var foundTarget: UiElementInfo? = null
            var prevSig: ScreenSignature? = null
            var noProgressCount = 0

            for (scrollStep in 1..maxSearchScrolls) {
                AgentTaskEngine.setState(AgentTaskEngine.State.ACTING)
                val scrolled = mutateUi("auto-scroll-search:$targetName") { service.performSmartScrollAndAwait("down", "medium") }
                AgentTaskEngine.current()?.scrollCount = (AgentTaskEngine.current()?.scrollCount ?: 0) + 1
                if (AgentTaskEngine.isCancelled()) break
                if (!scrolled) break
                delay(280)
                val (scrolledRoot, scrolledRoots, elementsAfterScroll) = observeMultiWindow(service)
                val currentSig = ScreenSignatureCalculator.computeCombinedSignature(scrolledRoots)
                if (prevSig != null && currentSig.isEquivalentTo(prevSig)) {
                    noProgressCount++
                    if (noProgressCount >= 2) {
                        Log.i(TAG, "Stopping target search after $noProgressCount consecutive unchanged screen signatures.")
                        break
                    }
                } else {
                    noProgressCount = 0
                }
                prevSig = currentSig

                val targetAfterScroll = groundingEngine.findTargetElement(
                    elements = elementsAfterScroll,
                    targetName = targetName,
                    isToggleIntent = isToggle,
                    elementId = elementId
                )
                if (targetAfterScroll != null) {
                    foundTarget = targetAfterScroll
                    rootBefore = scrolledRoot
                    elementsBefore = elementsAfterScroll
                    Log.i(TAG, "Found target '$targetName' after $scrollStep scroll(s)!")
                    break
                }
            }

            if (foundTarget == null && isYouTubeFeed &&
                Regex("""\b(play|song|gaana|gana|music|video|chalao|bajao|lagao|first|pehla)\b""")
                    .containsMatchIn(normalizedTarget)
            ) {
                val tappedFallback = service.clickFirstYouTubeVideoNow()
                if (tappedFallback) {
                    delay(550)
                    val (ytRoot, _, ytEls) = observeMultiWindow(service)
                    return@withContext TaskActionResult(
                        success = true,
                        message = "Tapped visible playable YouTube video directly instead of scrolling endlessly.",
                        currentStateSummary = groundingEngine.formatElementsSummary(ytEls, ytRoot),
                        verified = true
                    )
                }
            }

            if (foundTarget == null) {
                val (pkg, title) = groundingEngine.extractScreenContext(rootBefore, elementsBefore)
                return@withContext TaskActionResult(
                    success = false,
                    message = if (isYouTubeFeed) {
                        "Could not find '$targetName' on YouTube screen after brief scroll. Call search_and_play_youtube(query=\"$targetName\") to play it directly without scrolling."
                    } else {
                        "Could not find element '$targetName' on current screen ('$title' in $pkg). Check screen title or navigate to the correct section."
                    },
                    currentStateSummary = captureCurrentStateSummary(service),
                    verified = false
                )
            }
            groundedTarget = foundTarget
        }

        val target = groundedTarget!!

        val rootPkg = rootBefore?.packageName?.toString() ?: ""
        val quizBefore = McqGrounder.detectQuizState(elementsBefore)
        val isNextNavClick = quizBefore.isMcqScreen && McqGrounder.isNextNavigationTarget(targetName)
        val isPrevNavClick = quizBefore.isMcqScreen && McqGrounder.isPreviousNavigationTarget(targetName)

        // HARD ANTI-SKIP GUARD FOR CHROME MCQ EXAMS:
        // Never allow tapping 'Next' unless an option is already genuinely checked (or user explicitly asked to skip).
        if (isNextNavClick && !McqGrounder.isExplicitSkipGoal(taskGoal, description)) {
            if (!target.isEnabled || !quizBefore.isNextEnabled || quizBefore.checkedOption == null) {
                val summary = groundingEngine.formatElementsSummary(elementsBefore, rootBefore)
                return@withContext TaskActionResult(
                    success = false,
                    message = "BLOCKED 'Next' to prevent skipping this question: NO MCQ option is currently checked/selected on screen. Select an option (a/b/c/d) and confirm ✓ CHECKED first.",
                    currentStateSummary = summary,
                    verified = false
                )
            }
        }

        val matchedMcqOpt = if (quizBefore.isMcqScreen && !isNextNavClick && !isPrevNavClick) {
            quizBefore.options.firstOrNull { opt ->
                opt.element == target || opt.radioElement == target || Rect.intersects(opt.rowRect, target.bounds)
            } ?: McqGrounder.findMatchingOption(quizBefore, targetName)
        } else null
        val isRadioOrToggleTarget = target.isSwitchOrToggle() || matchedMcqOpt != null
        val primaryTapRect = matchedMcqOpt?.tapRect ?: target.descendantRadioBounds ?: target.bounds

        val initialCheckedState = matchedMcqOpt?.isChecked ?: target.isEffectivelyChecked()
        AgentTaskEngine.setState(AgentTaskEngine.State.ACTING)
        val screenW = realDisplayMetrics(service).widthPixels.toFloat().coerceAtLeast(1f)
        val isWhatsAppChatRow = rootPkg.contains("whatsapp", ignoreCase = true) &&
            target.bounds.width() > (screenW * 0.40f) &&
            target.bounds.top > 180 &&
            !target.viewId.contains("send", ignoreCase = true) &&
            !target.viewId.contains("menuitem", ignoreCase = true) &&
            !target.viewId.contains("search", ignoreCase = true)
        val clickOk = mutateUi("click:${target.primaryLabel}") {
            if (isWhatsAppChatRow) {
                // #18: Strictly tap right-center (60% width) to avoid WhatsApp's left circular profile avatar!
                val safeX = (target.bounds.left + target.bounds.width() * 0.60f)
                    .coerceAtLeast(screenW * 0.30f)
                    .coerceAtMost(screenW * 0.85f)
                service.clickAt(safeX, target.bounds.exactCenterY(), 80L)
            } else {
                service.performClickAtRectAndAwait(primaryTapRect)
            }
        }

        if (!clickOk) {
            return@withContext TaskActionResult(
                success = false,
                message = "Failed to tap coordinates for '${target.primaryLabel}'.",
                currentStateSummary = captureCurrentStateSummary(service),
                verified = false
            )
        }

        // Closed-loop verification with snappy early exit for MCQ radio ticks and navigation
        val isWebOrLink = target.isClickable && !isRadioOrToggleTarget && !isNextNavClick && !isPrevNavClick && (
                target.primaryLabel.contains("http", ignoreCase = true) ||
                target.primaryLabel.contains(".com", ignoreCase = true) ||
                target.primaryLabel.contains("www.", ignoreCase = true) ||
                target.primaryLabel.contains("search", ignoreCase = true) ||
                target.primaryLabel.contains("flow", ignoreCase = true))
        val maxWatchMs = when {
            isRadioOrToggleTarget -> 1_600L
            isNextNavClick || isPrevNavClick -> 2_800L
            isWebOrLink -> 7_500L
            else -> 4_500L
        }
        dispatchImmediateScreenFrame()
        val preSig = ScreenSignatureCalculator.computeSignature(rootBefore)
        val waitStartedAt = System.currentTimeMillis()
        val uiWait = waitForUiState(
            previousSignature = preSig,
            expectedPackage = rootPkg,
            timeoutMs = maxWatchMs,
            initialSettleMs = if (isRadioOrToggleTarget) 110L else 120L,
            earlySatisfied = { scanned ->
                when {
                    matchedMcqOpt != null -> {
                        val qAfter = McqGrounder.detectQuizState(scanned)
                        qAfter.options.firstOrNull { opt ->
                            opt.letter == matchedMcqOpt.letter ||
                                opt.label.equals(matchedMcqOpt.label, ignoreCase = true) ||
                                abs(opt.rowRect.centerY() - matchedMcqOpt.rowRect.centerY()) <= 42
                        }?.isChecked == true
                    }
                    target.isSwitchOrToggle() -> {
                        findMatchingElementAfterClick(scanned, target)?.isEffectivelyChecked()?.let { it != initialCheckedState } == true
                    }
                    isNextNavClick || isPrevNavClick -> {
                        val qAfter = McqGrounder.detectQuizState(scanned)
                        !qAfter.warningBanner.isNullOrBlank() ||
                            (quizBefore.questionText.isNotBlank() && qAfter.questionText.isNotBlank() && qAfter.questionText != quizBefore.questionText) ||
                            (quizBefore.questionHeader.isNotBlank() && qAfter.questionHeader.isNotBlank() && qAfter.questionHeader != quizBefore.questionHeader)
                    }
                    else -> false
                }
            }
        )
        val afterWaitObs = observeMultiWindow(service, forceRefresh = true)
        var rootAfter = afterWaitObs.first ?: uiWait.root ?: service.getActiveRootNode()
        var allRootsAfter = afterWaitObs.second
        var elementsAfter = if (afterWaitObs.third.isNotEmpty()) afterWaitObs.third else uiWait.elements.ifEmpty { groundingEngine.scanScreen(rootAfter) }
        val postSig = ScreenSignatureCalculator.computeCombinedSignature(allRootsAfter)
        val stateChanged = !postSig.isEquivalentTo(preTapSignature)
        val watchedMs = System.currentTimeMillis() - waitStartedAt

        // #15: Post-click verification when tapping Chrome Incognito tab or Chrome 3-dot overflow menu
        if (isChrome && alreadyOnIncognitoTarget) {
            delay(350)
            val (incRoot, _, incEls) = observeMultiWindow(service, forceRefresh = true)
            val incVerified = isChromeIncognitoScreen(incEls)
            return@withContext TaskActionResult(
                success = incVerified || stateChanged,
                message = if (incVerified) "Opened Chrome Incognito tab and verified Incognito mode is active."
                else "Tapped '${target.primaryLabel}'. Inspect current screen to confirm Incognito tab.",
                currentStateSummary = groundingEngine.formatElementsSummary(incEls, incRoot),
                verified = incVerified
            )
        }
        if (isChrome && isBrowserOverflowMenu(target)) {
            delay(280)
            val (menuRoot, menuAllRoots, menuEls) = observeMultiWindow(service, forceRefresh = true)
            val menuOpened = menuAllRoots.size > 1 || menuEls.any {
                val l = it.primaryLabel.lowercase(Locale.ROOT)
                l.contains("new incognito") || l.contains("new tab") || l.contains("bookmarks") || l.contains("history")
            }
            return@withContext TaskActionResult(
                success = menuOpened || stateChanged,
                message = if (menuOpened) "Opened Chrome 3-dot menu cleanly; menu items (including 'New Incognito tab') are now visible."
                else "Tapped Chrome 3-dot menu button.",
                currentStateSummary = groundingEngine.formatElementsSummary(menuEls, menuRoot),
                verified = menuOpened
            )
        }

        // #15: Post-click verification when opening Instagram Reels tab
        val isInstagramReelsClick = rootPkg.contains("instagram", ignoreCase = true) &&
            (normalizedTarget == "reels" || normalizedTarget == "reel" || normalizedTarget.contains("reels tab"))
        if (isInstagramReelsClick) {
            delay(500)
            val (igRoot, _, igElems) = observeMultiWindow(service)
            rootAfter = igRoot
            elementsAfter = igElems
            val reelsViewerActive = elementsAfter.any { el ->
                val vId = el.viewId.lowercase(Locale.ROOT)
                val lbl = el.primaryLabel.lowercase(Locale.ROOT)
                vId.contains("clips_viewer") || vId.contains("clips_video") || vId.contains("clips_media") ||
                    vId.contains("reel") || lbl.contains("reels camera") || lbl.contains("audio")
            } || (elementsAfter.any { it.primaryLabel.equals("Like", true) } &&
                elementsAfter.any { it.primaryLabel.equals("Comment", true) } &&
                elementsAfter.any { it.primaryLabel.equals("Share", true) })
            val reelSummary = groundingEngine.formatElementsSummary(elementsAfter, rootAfter)
            return@withContext TaskActionResult(
                success = reelsViewerActive,
                message = if (reelsViewerActive) "Opened Instagram Reels viewer and verified active playback controls."
                          else "FAILED: Tapped '${target.primaryLabel}', but Instagram Reels viewer did not open. Inspect screen before retrying.",
                currentStateSummary = reelSummary,
                verified = reelsViewerActive
            )
        }

        // #18: WhatsApp / Messaging Profile Picture Popup Recovery
        val isMessagingApp = rootPkg.contains("whatsapp", ignoreCase = true) || rootPkg.contains("telegram", ignoreCase = true)
        if (isMessagingApp) {
            delay(450)
            rootAfter = service.getActiveRootNode()
            elementsAfter = groundingEngine.scanScreen(rootAfter)
            val hasProfilePopup = elementsAfter.any { el ->
                val vId = el.viewId.lowercase(Locale.ROOT)
                val label = el.primaryLabel.lowercase(Locale.ROOT)
                vId.contains("profile_dialog") || vId.contains("quick_contact") || vId.contains("badge") ||
                vId.contains("picture_animation") ||
                label == "view contact" || label == "message info" || label == "group info" || label == "info"
            }
            val hasChatComposer = elementsAfter.any { el ->
                val vId = el.viewId.lowercase(Locale.ROOT)
                val lbl = el.primaryLabel.lowercase(Locale.ROOT)
                vId.contains("entry") || vId.contains("composer") || vId.contains("message_box") ||
                    (el.isEditable && lbl.contains("message"))
            }
            if ((hasProfilePopup || isWhatsAppChatRow) && !hasChatComposer) {
                Log.w(TAG, "Profile/Info popup detected instead of chat thread in $rootPkg. Pressing BACK and retrying right-center tap once...")
                service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                delay(350)
                val refreshedRoot = service.getActiveRootNode()
                val refreshedElements = groundingEngine.scanScreen(refreshedRoot)
                val nonAvatarMatches = refreshedElements.filter { el ->
                    val vId = el.viewId.lowercase(Locale.ROOT)
                    val lbl = el.primaryLabel.lowercase(Locale.ROOT)
                    !vId.contains("contact_photo") && !vId.contains("avatar") && !vId.contains("profile_pic") &&
                        !lbl.contains("profile photo") && !lbl.contains("profile picture")
                }
                val contactNode = nonAvatarMatches.firstOrNull {
                    it.viewId.contains("conversations_row_contact_name", ignoreCase = true) &&
                        it.primaryLabel.contains(targetName, ignoreCase = true)
                } ?: groundingEngine.findTargetElement(nonAvatarMatches, targetName)
                if (contactNode != null) {
                    val contactScreenW = realDisplayMetrics(service).widthPixels.toFloat().coerceAtLeast(1f)
                    val rightCenterX = (contactNode.bounds.left + contactNode.bounds.width() * 0.62f)
                        .coerceAtLeast(contactScreenW * 0.30f)
                        .coerceAtMost(contactScreenW * 0.85f)
                    val centerY = contactNode.bounds.exactCenterY()
                    service.clickAt(rightCenterX, centerY, 80L)
                    delay(500)
                    rootAfter = service.getActiveRootNode()
                    elementsAfter = groundingEngine.scanScreen(rootAfter)
                }
            }
        }

        // Verify if toggle / MCQ radio option state changed (with 1-shot surgical retry on radio/card if unchecked)
        var toggleVerified = false
        var radioFailedVerification = false
        if (isRadioOrToggleTarget) {
            fun isMcqOrToggleSatisfied(els: List<UiElementInfo>): Boolean {
                if (matchedMcqOpt != null) {
                    val qState = McqGrounder.detectQuizState(els)
                    val updatedOpt = qState.options.firstOrNull { opt ->
                        opt.letter == matchedMcqOpt.letter ||
                            opt.label.equals(matchedMcqOpt.label, ignoreCase = true) ||
                            abs(opt.rowRect.centerY() - matchedMcqOpt.rowRect.centerY()) <= 42
                    }
                    if (updatedOpt?.isChecked == true) return true
                }
                val updatedTarget = findMatchingElementAfterClick(els, target)
                val nowChecked = updatedTarget?.isEffectivelyChecked()
                if (nowChecked == null) return false
                val isRadioLike = target.className.contains("RadioButton", ignoreCase = true) ||
                    target.hasCheckableDescendant || matchedMcqOpt != null
                return if (isRadioLike) nowChecked else (nowChecked != initialCheckedState)
            }

            toggleVerified = isMcqOrToggleSatisfied(elementsAfter)
            if (!toggleVerified) {
                val fallbackRect = if (matchedMcqOpt != null && primaryTapRect != matchedMcqOpt.rowRect) {
                    matchedMcqOpt.rowRect
                } else {
                    target.bounds
                }
                Log.w(TAG, "Radio/Toggle '${target.primaryLabel}' still unchecked after initial tap; trying targeted accessibility + card retry...")
                val a11yOk = mutateUi("retry-radio-a11y:${target.primaryLabel}") {
                    service.performAccessibilityCheckableClick(matchedMcqOpt?.tapRect ?: target.bounds) ||
                        service.performClickAtRectAndAwait(fallbackRect)
                }
                if (a11yOk) {
                    delay(220L)
                    rootAfter = service.getActiveRootNode()
                    elementsAfter = groundingEngine.scanScreen(rootAfter)
                    toggleVerified = isMcqOrToggleSatisfied(elementsAfter)
                }
            }
            if (!toggleVerified) {
                radioFailedVerification = true
            }
            Log.i(TAG, "Radio/Toggle verified: initial=$initialCheckedState, toggleVerified=$toggleVerified, failed=$radioFailedVerification")
        }

        // Verify MCQ Next / Previous actually transitioned to another question
        var mcqNavVerified = false
        var mcqNavBlockedMessage: String? = null
        if ((isNextNavClick || isPrevNavClick) && quizBefore.isMcqScreen) {
            val quizAfter = McqGrounder.detectQuizState(elementsAfter)
            when {
                !quizAfter.warningBanner.isNullOrBlank() -> {
                    mcqNavBlockedMessage = "Navigation rejected by page warning: '${quizAfter.warningBanner}'. Select an option first!"
                }
                quizBefore.questionText.isNotBlank() && quizAfter.isMcqScreen &&
                    quizAfter.questionText == quizBefore.questionText &&
                    quizAfter.questionHeader == quizBefore.questionHeader -> {
                    mcqNavBlockedMessage = "Tapped '${target.primaryLabel}', but the question stayed identical (${quizAfter.questionHeader.ifBlank { "same question" }}). Verify option tick before continuing."
                }
                else -> {
                    mcqNavVerified = true
                }
            }
        }

        // (Removed the automatic second tap: it undid toggles such as menus/drawers and reported "verified".)
        if ((!stateChanged || radioFailedVerification || mcqNavBlockedMessage != null) && !toggleVerified) {
            Log.w(TAG, "Click unverified after ${watchedMs}ms for '${target.primaryLabel}' (stateChanged=$stateChanged, radioFail=$radioFailedVerification).")
            lastUnverifiedClickTarget = repeatedTarget
            lastUnverifiedClickScreen = postSig
        } else {
            lastUnverifiedClickTarget = ""
            lastUnverifiedClickScreen = null
        }

        val otpNotice = buildRelevantOtpNotice(elementsAfter)
        val clickedLabelLower = target.primaryLabel.lowercase(Locale.ROOT)
        val isInstallOrDownload = clickedLabelLower == "install" || clickedLabelLower.contains("install") || clickedLabelLower == "download" || clickedLabelLower.contains("download")
        val isPlayStore = rootPkg.contains("vending", ignoreCase = true)

        val normalizedGoal = taskGoal.lowercase(Locale.ROOT)
        val targetLabel = target.primaryLabel.lowercase(Locale.ROOT)
        val visibleTargetLabels = elementsAfter.filterNot { it.isEditable }
            .map { it.primaryLabel.lowercase(Locale.ROOT) }
        val isAdPlaying = isSpotifyAdvertisementActive(elementsAfter)
        val playbackExpected = listOf("play", "play it", "play karo", "bajao", "chalao").any(normalizedGoal::contains)
        val requestedTrackTokens = normalizedGoal.split(Regex("[^\\p{L}\\p{N}]+"))
            .filter { it.length >= 3 }
            .filterNot { it in setOf("please", "spotify", "youtube", "playlist", "meri", "mera", "par", "mein", "song", "track", "find", "search", "play", "karo", "kar", "do", "dhundo", "dhoondh", "aur", "the", "for", "and", "with", "chalao") }
        val playbackVerified = !isAdPlaying && playbackExpected && requestedTrackTokens.isNotEmpty() &&
            requestedTrackTokens.all(targetLabel::contains) &&
            visibleTargetLabels.any { it.contains(targetLabel) } &&
            visibleTargetLabels.any { it.contains("pause") || it.contains("now playing") || it.contains("currently playing") }
        val intendedResultVerified = toggleVerified || playbackVerified || mcqNavVerified
        val returnMessage = when {
            isPlayStore && isInstallOrDownload ->
                "Tapped Install on Google Play Store. The app is downloading and installing. NEXT ACTION: Wait for installation to complete and inspect screen for the 'Open' button, then tap 'Open' to launch and set up the app. DO NOT stop the task!"
            radioFailedVerification ->
                "FAILED: Tapped '${matchedMcqOpt?.label ?: target.primaryLabel}', but its radio/checkbox tick is STILL UNCHECKED ○! Question is NOT answered — do NOT click Next yet."
            mcqNavBlockedMessage != null ->
                "FAILED: $mcqNavBlockedMessage"
            toggleVerified ->
                "Tick VERIFIED ✓: '${matchedMcqOpt?.label ?: target.primaryLabel}' is now CHECKED/SELECTED."
            mcqNavVerified ->
                "Moved to next MCQ question cleanly. Read the updated [MCQ / QUIZ STATE] below."
            isAdPlaying && playbackExpected ->
                "Spotify is currently playing an Advertisement instead of your requested music; do NOT claim the playlist has started yet."
            playbackVerified ->
                "Clicked '${target.primaryLabel}'; the requested track is visible and the player exposes an active playback state."
            stateChanged ->
                "Clicked '${target.primaryLabel}' and observed a UI change, but the requested result is unverified. Inspect the fresh screen before claiming success or taking a dependent action."
            else ->
                "Tapped '${target.primaryLabel}' once, but no screen change appeared after ${watchedMs / 1000.0}s. Do NOT tap it again blindly (it may be a toggle that already worked): call inspect_screen and look at the screen first."
        }

        val summary = groundingEngine.formatElementsSummary(elementsAfter, rootAfter) + otpNotice
        recordObservation(service, summary)
        AgentTaskEngine.recordAction("click:${target.primaryLabel}", returnMessage, intendedResultVerified)
        AgentTaskEngine.setState(if (intendedResultVerified) AgentTaskEngine.State.CONTINUING else AgentTaskEngine.State.RECOVERING)
        val overallSuccess = when {
            radioFailedVerification -> false
            mcqNavBlockedMessage != null -> false
            else -> stateChanged || toggleVerified || mcqNavVerified
        }
        return@withContext TaskActionResult(
            success = overallSuccess,
            message = returnMessage,
            currentStateSummary = summary,
            verified = intendedResultVerified
        )
    }

    /**
     * Atomic, zero-hesitation Chrome/WebView MCQ handler:
     * 1) Finds option by letter ('a'..'e', 'option 2', 'dusra') OR text (Hindi/English), scrolling once if below fold.
     * 2) Taps it cleanly and verifies radio/checkbox is genuinely CHECKED (retrying inner radio once if needed).
     * 3) ONLY if tick is VERIFIED AND [clickNext] is true, taps 'Next' and waits for the new question to appear.
     */
    suspend fun handleAnswerMcqQuestion(
        optionTarget: String,
        clickNext: Boolean = false,
        taskGoal: String = ""
    ): TaskActionResult = withContext(Dispatchers.IO) {
        val service = AutomationAccessibilityService.instance
        if (service == null) {
            requestAccessibilityPopup("MCQ option selection")
            return@withContext TaskActionResult(false, "Accessibility Service is not enabled. Permission popup shown to the user.", verified = false)
        }

        val currentPkg = service.getActiveRootNode()?.packageName?.toString().orEmpty()
        PhoneControlKernel.RiskPolicyGate.checkExecutionBlocked(
            toolName = "answer_quiz_question",
            targetName = optionTarget,
            foregroundPkg = currentPkg,
            hasMcqContext = true
        )?.let { blockedMsg ->
            return@withContext TaskActionResult(
                success = false,
                message = blockedMsg,
                currentStateSummary = captureCurrentStateSummary(service),
                verified = false
            )
        }

        val selectResult = executeVerifiedMcqOptionSelection(service, optionTarget, taskGoal)
        if (!selectResult.success || selectResult.verified != true) {
            return@withContext selectResult
        }

        if (!clickNext) {
            return@withContext selectResult
        }

        // Scroll slightly down once if Next button is below fold
        val (rootMid, _, elsMid) = observeMultiWindow(service)
        val quizMid = McqGrounder.detectQuizState(elsMid)
        if (quizMid.nextButton == null) {
            mutateUi("scroll-find-mcq-next") { service.performSmartScrollAndAwait("down", "small") }
            delay(220L)
        }

        val nextClick = handleClick(
            targetName = "Next",
            description = "Advance after verified MCQ option '$optionTarget'",
            taskGoal = taskGoal.ifBlank { "select mcq option $optionTarget and next" }
        )
        return@withContext if (nextClick.success) {
            nextClick.copy(
                message = "Option '$optionTarget' ticked & verified ✓, then advanced to next question cleanly."
            )
        } else {
            nextClick.copy(
                message = "Option '$optionTarget' is ticked ✓, but could not advance Next: ${nextClick.message}"
            )
        }
    }

    private suspend fun executeVerifiedMcqOptionSelection(
        service: AutomationAccessibilityService,
        optionTarget: String,
        taskGoal: String
    ): TaskActionResult {
        var (root, _, els) = observeMultiWindow(service)
        var quiz = McqGrounder.detectQuizState(els)
        var matchedOpt = McqGrounder.findMatchingOption(quiz, optionTarget)

        // If option C/D is below the viewport fold, scroll down once cleanly instead of saying "option nahi dikh raha"
        if (matchedOpt == null) {
            mutateUi("scroll-reveal-mcq-option") { service.performSmartScrollAndAwait("down", "small") }
            delay(260L)
            val obs = observeMultiWindow(service)
            root = obs.first
            els = obs.third
            quiz = McqGrounder.detectQuizState(els)
            matchedOpt = McqGrounder.findMatchingOption(quiz, optionTarget)
        }

        val resolvedElement = matchedOpt?.let { it.radioElement ?: it.element }
            ?: groundingEngine.findTargetElement(els, optionTarget, isToggleIntent = true)

        if (resolvedElement == null) {
            return TaskActionResult(
                success = false,
                message = "Could not find MCQ option '$optionTarget' on screen even after scrolling.",
                currentStateSummary = groundingEngine.formatElementsSummary(els, root),
                verified = false
            )
        }

        return handleClick(
            targetName = matchedOpt?.label ?: optionTarget,
            elementId = resolvedElement.id,
            isToggle = true,
            taskGoal = taskGoal.ifBlank { "select mcq option $optionTarget" }
        )
    }

    private fun findMatchingElementAfterClick(elementsAfter: List<UiElementInfo>, target: UiElementInfo): UiElementInfo? {
        return elementsAfter.firstOrNull { el ->
            el.bounds == target.bounds
        } ?: elementsAfter.firstOrNull { el ->
            (el.isCheckable || el.hasCheckableDescendant || el.className.contains("RadioButton", true)) &&
                abs(el.bounds.centerY() - target.bounds.centerY()) <= 38 &&
                (target.primaryLabel.length < 3 || el.primaryLabel.equals(target.primaryLabel, true) || el.primaryLabel.contains(target.primaryLabel.take(12), true))
        } ?: elementsAfter.firstOrNull { it.id == target.id && abs(it.bounds.centerY() - target.bounds.centerY()) <= 60 }
    }

    /**
     * Types text into a search bar or input field with zero typos.
     */
    suspend fun handleType(
        text: String,
        targetInputName: String? = null,
        submit: Boolean = false,
        clearExisting: Boolean = true,
        x: Int? = null,
        y: Int? = null
    ): TaskActionResult = withContext(Dispatchers.IO) {
        resetScrollCount()
        val service = AutomationAccessibilityService.instance
        if (service == null) {
            requestAccessibilityPopup("Chrome / app form typing")
            return@withContext TaskActionResult(false, "Accessibility Service is not running. Permission popup shown to the user.")
        }

        // Resolve target input element
        var targetRect: Rect? = null
        val rootForTyping = service.getAppRootNode() ?: service.getActiveRootNode()
        val currentTypingPkg = rootForTyping?.packageName?.toString() ?: ""
        // #6: Zero Accessibility on Aura AI's chat UI, EXCEPT when a Settings dialog/modal (like Add Voice Contact) is open!
        val isAuraFg = currentTypingPkg.contains("com.example.gemini") || currentTypingPkg.contains("com.aura.ai")
        if (isAuraFg && !com.example.gemini.data.live.ChatContextBridge.isSettingsOrModalActive()) {
            com.example.gemini.data.live.ChatContextBridge.sendMessageToChat(text, target = "CURRENT", autoSend = submit)
            return@withContext TaskActionResult(
                success = true,
                message = "Dispatched text directly into Aura chat via native engine.",
                verified = true
            )
        }
        // #19: NEVER type phone numbers into Phone/Dialer/Contacts search bar — route directly to native ACTION_DIAL!
        val isPhoneOrContactsApp = currentTypingPkg.contains("dialer", ignoreCase = true) ||
            currentTypingPkg.contains("contacts", ignoreCase = true) ||
            currentTypingPkg.contains("telecom", ignoreCase = true) ||
            currentTypingPkg.contains("incallui", ignoreCase = true)
        val rawDigits = text.replace(Regex("[^0-9+*#]"), "")
        val pureDigitCount = rawDigits.count { it.isDigit() }
        if (isPhoneOrContactsApp && pureDigitCount in 7..15 && text.trim().matches(Regex("^[+0-9\\s\\-()*#]+$"))) {
            val dialRes = com.example.gemini.data.automation.PhoneControlManager(service)
                .dialNumber(service, rawDigits, autoCall = false)
            return@withContext dialRes.fold(
                onSuccess = { dialed ->
                    TaskActionResult(
                        success = true,
                        message = "Redirected phone number to native ACTION_DIAL dialpad with '$dialed' (blocked search-bar injection).",
                        verified = true
                    )
                },
                onFailure = { err ->
                    TaskActionResult(
                        success = false,
                        message = "FAILED: Blocked typing phone number into search bar and native dialer failed: ${err.message}",
                        verified = false
                    )
                }
            )
        }
        val elementsForTyping = if (rootForTyping != null) observeMultiWindow(service).third else emptyList()
        val visibleUiText = elementsForTyping.joinToString(" ") {
            "${it.text} ${it.contentDescription} ${it.viewId}"
        }.lowercase(Locale.ROOT)
        val browserPackage = (rootForTyping?.packageName?.toString() ?: "").let {
            it.contains("chrome", ignoreCase = true) || it.contains("browser", ignoreCase = true)
        }
        val isGoogleFlowPage = groundingEngine.isGoogleFlowSurface(elementsForTyping) ||
            visibleUiText.contains("flow.google") || visibleUiText.contains("labs.google/fx/tools/flow")
        val isGoogleAiStudioPage = visibleUiText.contains("aistudio.google") || visibleUiText.contains("google ai studio")
        val flowSettingsLabels = listOf("720p", "360p", "ingredients", "frames", "omni 1.1", "4s", "8s", "10s")
        val flowSettingsOverlayVisible = isGoogleFlowPage &&
            flowSettingsLabels.count { visibleUiText.contains(it) } >= 5 &&
            visibleUiText.contains("frames") && visibleUiText.contains("ingredients")

        // Flow's expanded generation settings sheet covers the composer. Dismiss it and
        // force a fresh screen read before typing so stale coordinates cannot hit a setting.
        if (flowSettingsOverlayVisible) {
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            delay(450)
            dispatchImmediateScreenFrame()
            val refreshed = inspectScreen(waitForContent = true)
            return@withContext TaskActionResult(
                success = false,
                message = "Google Flow's settings panel was open, so no text was typed. I closed the panel; inspect the refreshed screen and target the prompt field before retrying.",
                currentStateSummary = refreshed,
                verified = false
            )
        }

        // Support multi-box segmented code inputs (e.g., WhatsApp 8-char 'Enter code' linking boxes or OTP pin grids)
        trySegmentedBoxTypeIfApplicable(service, elementsForTyping, text, targetInputName)?.let { return@withContext it }

        // PREFER the input's REAL accessibility bounds over model-estimated coordinates.
        // (The model was copying example numbers like x=500,y=895 instead of reading the screen.)
        val realInputRect: Rect? = try {
            val found = if (isGoogleFlowPage || isGoogleAiStudioPage) {
                elementsForTyping.firstOrNull { element ->
                    val label = element.primaryLabel.lowercase(Locale.ROOT)
                    !element.viewId.contains("url_bar", ignoreCase = true) &&
                        !element.viewId.contains("omnibox", ignoreCase = true) &&
                        (label.contains("what do you want to create") || label.contains("ask gemini") ||
                            label.contains("enter a prompt") || label.contains("write a prompt") ||
                            ((label.contains("prompt") || label.contains("describe")) &&
                                (element.isEditable || element.className.contains("EditText", ignoreCase = true))))
                }
            } else if (!targetInputName.isNullOrBlank()) {
                val editable = elementsForTyping.filter {
                    (it.isEditable || it.className.contains("EditText", ignoreCase = true)) &&
                        !it.viewId.contains("url_bar", ignoreCase = true) &&
                        !it.viewId.contains("omnibox", ignoreCase = true)
                }
                val requested = targetInputName.lowercase(Locale.ROOT).trim()
                val requestTokens = requested.split(Regex("[^\\p{L}\\p{N}]+"))
                    .filter { it.length >= 2 }
                val matchingEditable = editable.filter { element ->
                    val labelTokens = "${element.primaryLabel} ${element.viewId}"
                        .lowercase(Locale.ROOT).split(Regex("[^\\p{L}\\p{N}]+"))
                    (requestTokens.isNotEmpty() && requestTokens.all { it in labelTokens }) ||
                        "${element.primaryLabel} ${element.viewId}".equals(targetInputName, ignoreCase = true)
                }
                when {
                    matchingEditable.size == 1 -> matchingEditable.single()
                    matchingEditable.size > 1 -> null
                    editable.size == 1 -> editable.single()
                    else -> findNearbyEditableForLabel(elementsForTyping, editable, targetInputName)
                }
            } else null
            found?.takeIf {
                (it.isEditable || it.className.contains("EditText", ignoreCase = true)) &&
                    !it.viewId.contains("url_bar", ignoreCase = true) &&
                    !it.viewId.contains("omnibox", ignoreCase = true)
            }?.bounds
        } catch (e: Exception) {
            null
        }

        // A fresh frame can take a moment after Android grants MediaProjection; wait briefly
        // before reporting that visual targeting is unavailable.
        if (isGoogleFlowPage && screenCaptureManager.isScreenShareActive() && !screenCaptureManager.hasRecentFrame()) {
            for (attempt in 0 until 20) {
                if (screenCaptureManager.hasRecentFrame()) break
                delay(100L)
            }
        }

        // DIRECT VISUAL COORDINATE FOCUS (fallback only when the real input could not be resolved):
        if (realInputRect != null) {
            targetRect = realInputRect
            Log.i(TAG, "Using real input bounds $realInputRect (ignoring model coordinates x=$x y=$y)")
        } else if (x != null && y != null && x in 0..1000 && y in 0..1000 &&
            (!(isGoogleFlowPage || isGoogleAiStudioPage) || screenCaptureManager.hasRecentFrame())) {
            if (com.example.gemini.data.live.VoiceFeatureFlags.freshnessGate.value) {
                val reg = com.example.gemini.data.live.FrameRegistry.latest()
                val wm = service.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
                @Suppress("DEPRECATION")
                val rotation = runCatching { wm?.defaultDisplay?.rotation ?: 0 }.getOrDefault(0)
                val meta = screenCaptureManager.latestFrameMetadata()
                val sigNow = runCatching { ScreenSignatureCalculator.computeSignature(service.getActiveRootNode()) }.getOrNull()
                val freshness = com.example.gemini.data.live.FrameFreshness.decide(
                    reg = reg,
                    nowRev = AutomationAccessibilityService.uiChanges.value.revision,
                    nowPkg = runCatching { service.resolveForegroundPackage() }.getOrDefault("").ifBlank { service.foregroundPackage.orEmpty() },
                    nowSig = sigNow,
                    nowRotation = rotation,
                    nowCaptureWidthPx = meta.captureWidthPx,
                    nowCaptureHeightPx = meta.captureHeightPx,
                    screenAvailable = service.getActiveRootNode() != null,
                    stabilityPassed = true,
                    nowElapsedMs = android.os.SystemClock.elapsedRealtime()
                )
                if (freshness == com.example.gemini.data.live.Freshness.STALE) {
                    return@withContext TaskActionResult(
                        success = false,
                        message = "The screen changed since the last frame; coordinate fallback refused. Inspect the screen before typing.",
                        verified = false,
                        code = "screen_changed_look_again"
                    )
                }
                if (freshness == com.example.gemini.data.live.Freshness.UNKNOWN) {
                    return@withContext TaskActionResult(
                        success = false,
                        message = "Cannot confirm the screen still matches the last frame; coordinate fallback refused. Inspect the screen before typing.",
                        verified = false,
                        code = "frame_state_unknown"
                    )
                }
            }
            val dm = realDisplayMetrics(service)
            val physicalX = (x / 1000f) * dm.widthPixels
            val physicalY = (y / 1000f) * dm.heightPixels
            targetRect = Rect((physicalX - 40).toInt(), (physicalY - 30).toInt(), (physicalX + 40).toInt(), (physicalY + 30).toInt())
            Log.i(TAG, "Direct visual focus at normalized ($x, $y) -> targetRect $targetRect")
        } else if (isGoogleFlowPage || isGoogleAiStudioPage) {
            val product = if (isGoogleAiStudioPage) "Google AI Studio" else "Google Flow"
            val reason = if (!screenCaptureManager.hasRecentFrame()) {
                if (screenCaptureManager.isScreenShareActive()) {
                    "$product's prompt field is not exposed to accessibility. Screen Share is enabled, but Android has not delivered a fresh frame yet; wait for the preview to update and retry once."
                } else {
                    "$product's prompt field is not exposed to accessibility and no visual frame is available. Enable Screen Share once, then JARVIS can target the visible prompt field."
                }
            } else {
                "$product's prompt field could not be identified from the current frame. Keep the editor/composer visible and inspect the screen before retrying."
            }
            return@withContext TaskActionResult(false, reason, groundingEngine.formatElementsSummary(elementsForTyping, rootForTyping), verified = false)
        } else {
            val elements = elementsForTyping

            if (!targetInputName.isNullOrBlank()) {
                val editable = elements.filter {
                    (it.isEditable || it.className.contains("EditText", ignoreCase = true)) &&
                        !it.viewId.contains("url_bar", ignoreCase = true) &&
                        !it.viewId.contains("omnibox", ignoreCase = true)
                }
                val requestedTokens = targetInputName.lowercase(Locale.ROOT)
                    .split(Regex("[^\\p{L}\\p{N}]+"))
                    .filter { it.length >= 2 }
                if (editable.isEmpty()) {
                    // Placeholder button / fake search bar (e.g. YouTube, Play Store, Amazon, Swiggy)
                    targetRect = null
                } else if (editable.size > 1 && editable.none { element ->
                        val label = "${element.primaryLabel} ${element.viewId}".lowercase(Locale.ROOT)
                        label.contains(targetInputName.lowercase(Locale.ROOT))
                    }) {
                    val nearby = findNearbyEditableForLabel(elements, editable, targetInputName)
                    if (nearby == null) {
                        return@withContext TaskActionResult(
                            success = false,
                            message = "Could not uniquely identify the '$targetInputName' input. No text was entered; inspect the current screen and name the exact field.",
                            currentStateSummary = groundingEngine.formatElementsSummary(elements, rootForTyping),
                            verified = false
                        )
                    }
                    targetRect = nearby.bounds
                } else {
                    val named = editable.filter { element ->
                        val labelTokens = "${element.primaryLabel} ${element.viewId}"
                            .lowercase(Locale.ROOT).split(Regex("[^\\p{L}\\p{N}]+"))
                        requestedTokens.isNotEmpty() && requestedTokens.all { it in labelTokens }
                    }
                    val wantsSearchField = requestedTokens.any { it in setOf("search", "find", "query", "filter") }
                    val singleFallback = editable.singleOrNull()?.takeUnless { el ->
                        val vid = el.viewId.lowercase(Locale.ROOT)
                        val lbl = el.primaryLabel.lowercase(Locale.ROOT)
                        wantsSearchField && (vid.contains("entry") || vid.contains("composer") || lbl == "message" || lbl.startsWith("message"))
                    }
                    targetRect = (named.singleOrNull() ?: singleFallback)?.bounds
                    if (targetRect == null) {
                        return@withContext TaskActionResult(
                            success = false,
                            message = "Could not uniquely identify the '$targetInputName' input. No text was entered.",
                            currentStateSummary = groundingEngine.formatElementsSummary(elements, rootForTyping),
                            verified = false
                        )
                    }
                }
            } else {
                // Pick the best candidate input field (prefer web prompt placeholders or non-URL-bar inputs)
                val webPromptInput = elements.firstOrNull {
                    val label = it.primaryLabel.lowercase(Locale.ROOT)
                    (label.contains("what do you want to create") || label.contains("describe your") || label.contains("ask gemini") ||
                        (label.contains("prompt") && (it.isEditable || it.className.contains("EditText", ignoreCase = true)))) &&
                    !it.viewId.contains("url_bar", ignoreCase = true)
                }
                val nonUrlInputs = elements.filter { (it.isEditable || it.className.contains("EditText", ignoreCase = true)) && !it.viewId.contains("url_bar", ignoreCase = true) && !it.viewId.contains("omnibox", ignoreCase = true) }
                val inputElement = webPromptInput ?: nonUrlInputs.firstOrNull() ?: elements.firstOrNull { it.isEditable && !it.viewId.contains("url_bar", ignoreCase = true) && !it.viewId.contains("omnibox", ignoreCase = true) }
                targetRect = inputElement?.bounds
            }
        }

        val browserBeforeTyping = browserPackage || isGoogleFlowPage
        // In a browser, submitting is a deliberate, separate step (tap the real Generate arrow after SEEING the text).
        val composeField = targetInputName?.lowercase(Locale.ROOT)?.let { name ->
            listOf("recipient", "email", "message", "compose", "subject", "body", "to").any(name::contains)
        } == true

        var typingElementsNow = elementsForTyping
        val isInstagramPkg = currentTypingPkg.contains("instagram", ignoreCase = true)
        val goalLower = AgentTaskEngine.current()?.originalGoal?.lowercase(Locale.ROOT) ?: ""
        val inputNameLower = (targetInputName ?: "").lowercase(Locale.ROOT)
        val isInstagramCommentSheet = isInstagramPkg && (
            inputNameLower.contains("comment") || inputNameLower.contains("join the conversation") ||
                inputNameLower.contains("what do you think") || goalLower.contains("comment") ||
                typingElementsNow.any { el ->
                    val l = el.primaryLabel.lowercase(Locale.ROOT)
                    val v = el.viewId.lowercase(Locale.ROOT)
                    l.contains("join the conversation") || l.contains("what do you think") ||
                        l.contains("add a comment") || v.contains("comment_composer") ||
                        v.contains("layout_comment_thread")
                }
            )
        // Instagram Reels Comment Flow: if bottom "Join the conversation..." trigger bar is closed, tap it first
        // so the keyboard + active "What do you think of this?" EditText appear before direct injection.
        if (isInstagramCommentSheet) {
            val activeCommentEditBefore = typingElementsNow.firstOrNull { el ->
                (el.isEditable || el.className.contains("EditText", ignoreCase = true)) &&
                    !el.viewId.contains("url_bar", ignoreCase = true) &&
                    !el.viewId.contains("search", ignoreCase = true)
            }
            if (activeCommentEditBefore == null) {
                val joinBar = typingElementsNow.firstOrNull { el ->
                    val l = el.primaryLabel.lowercase(Locale.ROOT)
                    val d = el.contentDescription.lowercase(Locale.ROOT)
                    val v = el.viewId.lowercase(Locale.ROOT)
                    !v.contains("like") && !l.contains("like") && (
                        l.contains("join the conversation") || d.contains("join the conversation") ||
                            l.contains("add a comment") || d.contains("add a comment") ||
                            l.contains("what do you think") || d.contains("what do you think") ||
                            v.contains("comment_composer")
                        )
                }
                if (joinBar != null) {
                    Log.i(TAG, "Instagram comment sheet: tapping bottom bar '${joinBar.primaryLabel}' to activate input...")
                    service.clickAt(joinBar.bounds.exactCenterX(), joinBar.bounds.exactCenterY(), 70L)
                    delay(420L)
                    val refreshedObs = observeMultiWindow(service, forceRefresh = true)
                    if (refreshedObs.third.isNotEmpty()) {
                        typingElementsNow = refreshedObs.third
                    }
                    val focusedEditNow = typingElementsNow.firstOrNull { el ->
                        (el.isEditable || el.className.contains("EditText", ignoreCase = true)) &&
                            !el.viewId.contains("search", ignoreCase = true)
                    }
                    if (focusedEditNow != null) {
                        targetRect = focusedEditNow.bounds
                    }
                }
            } else {
                targetRect = activeCommentEditBefore.bounds
            }
        }

        // #16: Guard against injecting chat/DM message body into a Search bar (never block Instagram comment sheets!)
        val explicitlyWantsMessageComposer = inputNameLower.contains("message") || inputNameLower.contains("composer") || inputNameLower.contains("chat box") || inputNameLower.contains("write a message")
        val explicitlyWantsSearch = inputNameLower.contains("search") || inputNameLower.contains("find") || inputNameLower.contains("contact") || inputNameLower.contains("query")
        val isTargetInSearchBar = targetRect?.let { r ->
            typingElementsNow.any { el ->
                (el.bounds == r || el.bounds.contains(r.centerX(), r.centerY())) &&
                (el.viewId.contains("search", ignoreCase = true) ||
                    el.viewId.contains("action_bar_search_edit_text", ignoreCase = true) ||
                    el.primaryLabel.contains("search", ignoreCase = true) ||
                    el.primaryLabel.contains("ask meta ai", ignoreCase = true))
            }
        } ?: false
        val hasRealInstagramDmComposer = typingElementsNow.any { el ->
            val v = el.viewId.lowercase(Locale.ROOT)
            val l = el.primaryLabel.lowercase(Locale.ROOT)
            v.contains("row_thread_composer_edittext") || v.contains("thread_composer") ||
                (el.isEditable && (l == "message..." || l == "message" || l.startsWith("message")))
        }
        val isInstagramDmIntent = isInstagramPkg && !isInstagramCommentSheet && !explicitlyWantsSearch &&
            (explicitlyWantsMessageComposer || goalLower.contains("dm") || goalLower.contains("message"))

        if ((explicitlyWantsMessageComposer && !explicitlyWantsSearch && isTargetInSearchBar) ||
            (isInstagramDmIntent && (isTargetInSearchBar || !hasRealInstagramDmComposer))
        ) {
            Log.w(TAG, "Blocked injecting DM/message into Search bar! pkg='$currentTypingPkg', Target='$targetInputName', hasIgComposer=$hasRealInstagramDmComposer")
            return@withContext TaskActionResult(
                success = false,
                message = "FAILED: Screen is showing a Search bar rather than an open DM message composer (row_thread_composer_edittext). Refused to type message into Search. Open the contact's DM thread first.",
                currentStateSummary = groundingEngine.formatElementsSummary(typingElementsNow, rootForTyping),
                verified = false
            )
        }
        val isCaptionScreen = currentTypingPkg.contains("whatsapp", ignoreCase = true) && isWhatsAppMediaCaptionScreen(elementsForTyping)
        val effectiveSubmit = if (isCaptionScreen && !goalLower.contains("bhej") && !goalLower.contains("send")) {
            false
        } else {
            submit
        }

        AgentTaskEngine.setState(AgentTaskEngine.State.ACTING)
        val injectionResult = SerializedActionExecutor.execute(
            "type:${targetInputName ?: "focused-field"}",
            expectedGeneration = AgentTaskEngine.current()?.actionGeneration
        ) {
            service.directInjectText(
                textToType = text,
                targetRect = targetRect,
                targetInputName = targetInputName,
                submit = effectiveSubmit,
                clearExisting = clearExisting
            )
        } ?: AutomationAccessibilityService.DirectInjectionResult(
            status = "FAILED",
            method = "NONE",
            submitted = false,
            reason = "Direct injection execution failed"
        )
        val success = injectionResult.isSuccess
        val rootPkg = service.getActiveRootNode()?.packageName?.toString() ?: ""
        val isBrowser = browserBeforeTyping || rootPkg.contains("chrome", ignoreCase = true) || rootPkg.contains("browser", ignoreCase = true)
        val verifiedSuccess: Boolean
        val responseMessage: String
        val stateSummary: String

        if (success && isBrowser) {
            delay(300)
        }

        delay(400)
        dispatchImmediateScreenFrame()
        val rootAfter = service.getAppRootNode() ?: service.getActiveRootNode()
        val elementsAfter = if (rootAfter != null) groundingEngine.scanScreen(rootAfter) else emptyList()

        val isVerified = if (isBrowser) {
            success && (service.lastTypeVerified || injectionResult.isSuccess)
        } else {
            val verification = ActionVerifier.verifyTyping(
                service = service,
                targetRect = targetRect,
                expectedText = text
            )
            verification.isVerified || service.lastTypeVerified || injectionResult.isSuccess
        }

        verifiedSuccess = success && isVerified
        recordObservation(service, groundingEngine.formatElementsSummary(elementsAfter, rootAfter))
        AgentTaskEngine.recordAction("type:${targetInputName ?: "input"}", if (verifiedSuccess) "direct injection verified" else "direct injection unverified", verifiedSuccess)
        AgentTaskEngine.setState(if (verifiedSuccess) AgentTaskEngine.State.CONTINUING else AgentTaskEngine.State.RECOVERING)
        responseMessage = if (verifiedSuccess) {
            "Direct text injection succeeded via ${injectionResult.method}${if (injectionResult.submitted) " and submitted" else ""}. Inspect fresh screen."
        } else if (success && !isVerified && isBrowser) {
            "NOT CONFIRMED: the text was sent but is NOT visible in the page input. Look at screen frame and retry if needed."
        } else if (success && !isVerified) {
            "FAILED: Text input was attempted, but could NOT be verified in the input field. Reason: ${injectionResult.reason}."
        } else {
            "FAILED: Direct text injection failed. Reason: ${injectionResult.reason}."
        }
        stateSummary = groundingEngine.formatElementsSummary(elementsAfter, rootAfter)

        return@withContext TaskActionResult(
            success = verifiedSuccess,
            message = responseMessage,
            currentStateSummary = stateSummary,
            verified = verifiedSuccess
        )
    }

    private fun verifyTextInTree(service: AutomationAccessibilityService, snippet: String): Boolean {
        val root = service.getAppRootNode() ?: service.getActiveRootNode()
        if (root != null && verifyTextInNode(root, snippet)) return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            for (window in service.windows) {
                val wRoot = window.root ?: continue
                if (verifyTextInNode(wRoot, snippet)) return true
            }
        }
        return false
    }

    private fun verifyTextInNode(node: AccessibilityNodeInfo, snippet: String): Boolean {
        if (node.isEditable) return false
        val vid = node.viewIdResourceName?.lowercase(Locale.ROOT).orEmpty()
        val text = node.text?.toString()?.lowercase() ?: ""
        val desc = node.contentDescription?.toString()?.lowercase() ?: ""
        if (!vid.contains("entry") && !vid.contains("composer") &&
            (text.contains(snippet) || desc.contains(snippet))
        ) {
            return true
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            if (verifyTextInNode(child, snippet)) return true
        }
        return false
    }

    /**
     * Executes a dedicated short-video swipe (Instagram Reels, YouTube Shorts, TikTok) with
     * awaited gesture completion and post-swipe metadata verification.
     */
    suspend fun handleSwipeReel(direction: String = "up", repeatCount: Int = 1): TaskActionResult = withContext(Dispatchers.IO) {
        AgentTaskEngine.setState(AgentTaskEngine.State.OBSERVING)
        val service = AutomationAccessibilityService.instance
        if (service == null) {
            val shown = requestAccessibilityPopup("Short-video swipe ($direction)") {
                handleSwipeReel(direction = direction, repeatCount = repeatCount)
            }
            return@withContext TaskActionResult(
                success = false,
                message = if (shown) {
                    "Accessibility Service is not enabled yet. Permission popup/Settings opened — once you enable Aura AI Automation, the reel swipe will auto-retry."
                } else {
                    "Accessibility Service is not running. Open Settings → Accessibility → Aura AI Automation to enable."
                }
            )
        }

        val dirLower = direction.trim().lowercase(Locale.ROOT)
        // Standard swipe_reel contract: "up" / "next" moves to NEXT reel (finger swipes upward),
        // "down" / "prev" moves to PREVIOUS reel (finger swipes downward).
        val upward = dirLower !in setOf("down", "prev", "previous", "back")
        val clampedRepeats = repeatCount.coerceIn(1, 10)
        if (clampedRepeats > 1) {
            var completed = 0
            for (step in 1..clampedRepeats) {
                val ok = service.performReelSwipeAndAwait(upward, attempt = 1) ||
                    service.performReelAccessibilityScroll(upward)
                if (!ok) break
                completed++
                if (step < clampedRepeats) delay(380L)
            }
            val (rootAfter, _, elementsAfter) = observeMultiWindow(service)
            return@withContext TaskActionResult(
                success = completed > 0,
                message = if (completed > 0) {
                    "Swiped $completed ${if (upward) "next" else "previous"} short videos."
                } else {
                    "FAILED: Short-video swipe gesture was cancelled."
                },
                currentStateSummary = groundingEngine.formatElementsSummary(elementsAfter, rootAfter),
                verified = completed > 0
            )
        }

        val (rootBefore, allRootsBefore, preElements) = observeMultiWindow(service)
        val preSignature = ScreenSignatureCalculator.computeCombinedSignature(allRootsBefore)
        val pkg = rootBefore?.packageName?.toString().orEmpty()
        val preReelMeta = preElements
            .mapNotNull { it.primaryLabel.trim().takeIf { lbl -> lbl.length >= 2 } }
            .distinct()
            .take(15)
            .joinToString("|")

        AgentTaskEngine.setState(AgentTaskEngine.State.ACTING)
        var dispatched = service.performReelSwipeAndAwait(upward, attempt = 1)
        if (!dispatched) {
            dispatched = service.performReelAccessibilityScroll(upward)
        }
        if (!dispatched) {
            return@withContext TaskActionResult(
                success = false,
                message = "FAILED: Short-video swipe gesture was cancelled or rejected by Android.",
                currentStateSummary = groundingEngine.formatElementsSummary(preElements, rootBefore),
                verified = false
            )
        }

        var uiWait = waitForUiState(preSignature, expectedPackage = pkg, timeoutMs = 1_200L)
        var (rootAfterReel, allRootsAfter, elementsAfterReel) = observeMultiWindow(service)
        if (uiWait.elements.isNotEmpty() && elementsAfterReel.isEmpty()) {
            elementsAfterReel = uiWait.elements
            rootAfterReel = uiWait.root ?: rootAfterReel
        }
        var postSignatureReel = uiWait.signature ?: ScreenSignatureCalculator.computeCombinedSignature(allRootsAfter)
        var postReelMeta = elementsAfterReel
            .mapNotNull { it.primaryLabel.trim().takeIf { lbl -> lbl.length >= 2 } }
            .distinct()
            .take(15)
            .joinToString("|")
        var reelChanged = !postSignatureReel.isEquivalentTo(preSignature) ||
            (preReelMeta.isNotBlank() && postReelMeta.isNotBlank() && preReelMeta != postReelMeta)

        // If first flick appeared to snap back (unchanged tree), retry once via pager scroll or stronger flick
        if (!reelChanged) {
            val retryOk = service.performReelAccessibilityScroll(upward) ||
                service.performReelSwipeAndAwait(upward, attempt = 2)
            if (retryOk) {
                uiWait = waitForUiState(preSignature, expectedPackage = pkg, timeoutMs = 1_000L)
                val retryObs = observeMultiWindow(service)
                rootAfterReel = retryObs.first ?: uiWait.root ?: rootAfterReel
                allRootsAfter = retryObs.second
                if (retryObs.third.isNotEmpty()) {
                    elementsAfterReel = retryObs.third
                } else if (uiWait.elements.isNotEmpty()) {
                    elementsAfterReel = uiWait.elements
                }
                postSignatureReel = ScreenSignatureCalculator.computeCombinedSignature(allRootsAfter)
                postReelMeta = elementsAfterReel
                    .mapNotNull { it.primaryLabel.trim().takeIf { lbl -> lbl.length >= 2 } }
                    .distinct()
                    .take(15)
                    .joinToString("|")
                reelChanged = !postSignatureReel.isEquivalentTo(preSignature) ||
                    (preReelMeta.isNotBlank() && postReelMeta.isNotBlank() && preReelMeta != postReelMeta)
            }
        }

        var autoSkippedAdNote = ""
        if (reelChanged && upward && com.example.gemini.data.jarvis.JarvisPreferences.autoSkipAdReels.value) {
            val isSponsoredReel = AdReelDetector.isSponsoredOrAdReel(
                elementsAfterReel.map { AdReelDetector.ReelNodeText(it.text, it.contentDescription, it.viewId) }
            )
            if (isSponsoredReel) {
                val skipOk = service.performReelSwipeAndAwait(true, attempt = 1) ||
                    service.performReelAccessibilityScroll(true)
                if (skipOk) {
                    delay(450L)
                    val obs = observeMultiWindow(service)
                    rootAfterReel = obs.first ?: rootAfterReel
                    elementsAfterReel = obs.third
                    autoSkippedAdNote = " (auto-skipped Sponsored reel)"
                }
            }
        }

        PhoneControlKernel.ActionHistoryTracker.record(
            action = "swipe_reel_${if (upward) "up" else "down"}",
            target = pkg.ifBlank { "short_video" },
            packageName = pkg,
            success = reelChanged,
            error = if (reelChanged) null else "Screen content stayed identical after swipe"
        )
        return@withContext TaskActionResult(
            success = reelChanged,
            message = if (reelChanged) {
                "Swiped ${if (upward) "to next" else "to previous"} short video (verified)$autoSkippedAdNote."
            } else {
                "Short-video swipe did NOT advance the visible reel/short on screen."
            },
            currentStateSummary = groundingEngine.formatElementsSummary(elementsAfterReel, rootAfterReel),
            verified = reelChanged
        )
    }

    /**
     * Performs a directional scroll with loop guard.
     */
    // #17: Default scroll distance is "medium" (~65% screen height) instead of "small"
    suspend fun handleScroll(
        direction: String,
        distance: String = "medium",
        repeatCount: Int = 1
    ): TaskActionResult = withContext(Dispatchers.IO) {
        AgentTaskEngine.setState(AgentTaskEngine.State.OBSERVING)
        val service = AutomationAccessibilityService.instance
        if (service == null) {
            val shown = requestAccessibilityPopup("Screen scrolling ($direction)") {
                handleScroll(direction = direction, distance = distance, repeatCount = repeatCount)
            }
            return@withContext TaskActionResult(
                success = false,
                message = if (shown) {
                    "Accessibility Service is not enabled yet. Permission popup/Settings opened — once you enable Aura AI Automation, scrolling will auto-retry."
                } else {
                    "Accessibility Service is not running. Open Settings → Accessibility → Aura AI Automation to enable."
                }
            )
        }

        val clampedRepeats = repeatCount.coerceIn(1, 10)
        consecutiveScrollCount++
        if (consecutiveScrollCount > 15) {
            resetScrollCount()
            val (root, _, elements) = observeMultiWindow(service)
            val (pkg, title) = groundingEngine.extractScreenContext(root, elements)
            return@withContext TaskActionResult(
                success = false,
                message = "Scrolled 15 times in a row without finding target. You are currently in app '$pkg' on screen '$title'. If the item is not here, try navigating to another section or folder.",
                currentStateSummary = groundingEngine.formatElementsSummary(elements, root)
            )
        }

        val (rootNode, allRootsBefore, preElements) = observeMultiWindow(service)
        val preSignature = ScreenSignatureCalculator.computeCombinedSignature(allRootsBefore)
        val pkg = rootNode?.packageName?.toString() ?: ""

        val dirNorm = when (direction.trim().lowercase(Locale.ROOT).replace("-", "_").replace(" ", "_")) {
            "left_to_right", "left_to_right_swipe", "right_swipe", "swipe_right" -> "right"
            "right_to_left", "right_to_left_swipe", "left_swipe", "swipe_left" -> "left"
            "next", "swipe_up", "up_swipe" -> "down"
            "prev", "previous", "swipe_down", "down_swipe" -> "up"
            else -> direction.trim().lowercase(Locale.ROOT)
        }
        val isHorizontal = dirNorm == "left" || dirNorm == "right"

        val distLower = distance.lowercase(Locale.ROOT)
        val isShortVideoFeed = !isHorizontal && (
            distLower == "reel" || distLower == "short" ||
                service.isCurrentlyShortVideoFeed(rootNode) ||
                com.example.gemini.data.live.DeviceControlHelper.isShortVideoScreen(
                    packageName = pkg,
                    viewIds = preElements.map { it.viewId },
                    labels = preElements.map { it.primaryLabel },
                    descriptions = preElements.map { it.contentDescription }
                )
            )

        if (isShortVideoFeed) {
            // In scroll_screen semantics, "down"/"next"/"swipe_up" advances forward (finger swipes UP),
            // while "up"/"previous"/"swipe_down" goes back (finger swipes DOWN).
            val swipeDir = if (dirNorm == "up") "down" else "up"
            return@withContext handleSwipeReel(swipeDir, repeatCount = clampedRepeats)
        }

        AgentTaskEngine.setState(AgentTaskEngine.State.ACTING)
        var success = false
        for (step in 1..clampedRepeats) {
            val stepOk = service.performSmartScrollAndAwait(dirNorm, distance)
            if (stepOk) {
                success = true
            } else {
                break
            }
            if (step < clampedRepeats) {
                delay(220L)
            }
        }

        AgentTaskEngine.current()?.scrollCount = (AgentTaskEngine.current()?.scrollCount ?: 0) + clampedRepeats
        dispatchImmediateScreenFrame()
        var uiWait = waitForUiState(preSignature, expectedPackage = service.getActiveRootNode()?.packageName?.toString(), timeoutMs = 4_000L)
        var rootAfter = uiWait.root ?: service.getActiveRootNode()
        var postSignature = uiWait.signature ?: ScreenSignatureCalculator.computeSignature(rootAfter)
        // If Accessibility fallback was used and tree didn't shift, force explicit gesture retry once
        if (!isHorizontal && postSignature.isEquivalentTo(preSignature) && service.performSmartScrollGestureOnlyAndAwait(dirNorm, distance)) {
            success = true
            uiWait = waitForUiState(preSignature, expectedPackage = rootAfter?.packageName?.toString(), timeoutMs = 2_500L)
            rootAfter = uiWait.root ?: service.getActiveRootNode()
            postSignature = uiWait.signature ?: ScreenSignatureCalculator.computeSignature(rootAfter)
        }
        if (postSignature.isEquivalentTo(preSignature)) {
            AgentTaskEngine.current()?.noProgressCount = (AgentTaskEngine.current()?.noProgressCount ?: 0) + 1
        } else {
            AgentTaskEngine.current()?.noProgressCount = 0
        }
        recordObservation(service)
        AgentTaskEngine.recordAction("scroll:$direction", if (success) "scroll dispatched" else "scroll not dispatched", success && !postSignature.isEquivalentTo(preSignature))
        AgentTaskEngine.setState(AgentTaskEngine.State.CONTINUING)
        val elementsAfter = groundingEngine.scanScreen(rootAfter)
        val dynamicElements = elementsAfter.filter { it.bounds.top > 350 }
        val currentSignature = if (dynamicElements.isNotEmpty()) {
            dynamicElements.takeLast(6).joinToString("|") { "${it.id}:${it.primaryLabel}@${it.bounds.top}" }
        } else {
            elementsAfter.takeLast(6).joinToString("|") { "${it.id}:${it.primaryLabel}@${it.bounds.top}" }
        }

        val treeUnchanged = postSignature.isEquivalentTo(preSignature)
        if (currentSignature.isNotBlank() && currentSignature == lastScreenSignature && treeUnchanged) {
            duplicateSignatureCount++
            if (duplicateSignatureCount >= 3) {
                resetScrollCount()
                val (pkg, title) = groundingEngine.extractScreenContext(rootAfter, elementsAfter)
                return@withContext TaskActionResult(
                    success = false,
                    message = "Reached end of screen in direction '$direction'. Cannot scroll further in this view. Current screen: '$title' in app '$pkg'.",
                    currentStateSummary = groundingEngine.formatElementsSummary(elementsAfter, rootAfter)
                )
            }
        } else {
            duplicateSignatureCount = 0
        }
        lastScreenSignature = currentSignature

        return@withContext TaskActionResult(
            success = success && (uiWait.ready || !treeUnchanged || isHorizontal),
            message = "Scrolled screen $dirNorm (scroll #$consecutiveScrollCount, distance: $distance).",
            currentStateSummary = groundingEngine.formatElementsSummary(elementsAfter, rootAfter),
            verified = success && (!treeUnchanged || isHorizontal)
        )
    }

    /**
     * Dispatches system navigation keys (back, home, recents).
     */
    suspend fun handleKey(key: String): TaskActionResult = withContext(Dispatchers.IO) {
        resetScrollCount()
        val service = AutomationAccessibilityService.instance
        if (service == null) {
            requestAccessibilityPopup("System navigation key")
            return@withContext TaskActionResult(false, "Accessibility Service is not running. Permission popup shown to the user.")
        }

        var success = service.performSystemGesture(key)
        if (!success) {
            delay(200)
            success = service.performSystemGesture(key)
        }
        delay(400)
        dispatchImmediateScreenFrame()
        return@withContext TaskActionResult(
            success = success,
            message = if (success) "Pressed system key '$key'." else "Failed to dispatch system key '$key'.",
            currentStateSummary = captureCurrentStateSummary(service)
        )
    }

    /**
     * Inspects the current screen state in real time and returns a detailed summary
     * of the active foreground app, screen title, and visible content/elements.
     */
    suspend fun inspectScreen(waitForContent: Boolean = false): String = withContext(Dispatchers.IO) {
        val service = AutomationAccessibilityService.instance
        if (service == null) {
            requestAccessibilityPopup("Screen inspection")
            return@withContext "Screen context unavailable: Accessibility service is not enabled/unavailable. Permission popup shown to the user."
        }

        // If a UI tap/scroll just happened very recently, briefly settle for WebView DOM / window transition
        val sinceMutationMs = System.currentTimeMillis() - service.lastMutationAt
        if (sinceMutationMs in 0L..260L) {
            val revBefore = AutomationAccessibilityService.uiChanges.value.revision
            withTimeoutOrNull(180L) {
                AutomationAccessibilityService.uiChanges.first { it.revision > revBefore }
            }
        }

        var (root, _, elements) = observeMultiWindow(service, forceRefresh = true)

        if (waitForContent) {
            var attempts = 0
            while (attempts < 4 && (
                    elements.none { it.text.isNotBlank() || it.contentDescription.isNotBlank() } ||
                        elements.any { el ->
                            val lbl = el.primaryLabel.lowercase(Locale.ROOT)
                            lbl == "loading..." || lbl == "loading" || lbl == "please wait..."
                        }
                    )
            ) {
                delay(220)
                val obs = observeMultiWindow(service, forceRefresh = true)
                root = obs.first
                elements = obs.third
                attempts++
            }
        }

        // If multi-window app scan produced no elements, check every accessible window as fallback
        if (elements.isEmpty()) {
            val allRoots = service.getAllRootNodes()
            allRoots.forEach { service.refreshNodeHierarchy(it, maxRefreshes = 18) }
            val scanned = groundingEngine.scanAllWindows(allRoots)
            if (scanned.isNotEmpty()) {
                elements = scanned
                root = allRoots.firstOrNull()
            }
        }

        if (root == null && elements.isEmpty()) {
            return@withContext "Screen context unavailable: Screen is blank or inaccessible."
        }

        dispatchImmediateScreenFrame()
        val seq = inspectSequence.incrementAndGet()
        val snapTime = java.text.SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(java.util.Date())
        val pkgName = root?.packageName?.toString() ?: service.foregroundPackage ?: "unknown"
        val otpNotice = buildRelevantOtpNotice(elements)
        val isGenericSettings = com.example.gemini.data.live.DeviceControlHelper.isGenericSettingsDashboard(root)
        val freshStamp = "[LIVE SCREEN SNAPSHOT #$seq @ $snapTime | APP=$pkgName — Treat THIS snapshot as the ONLY current ground truth; ignore any older screen memory!]\n"
        val settingsBanner = if (isGenericSettings) {
            "[SCREEN CHECK: Generic Android Settings dashboard is open, NOT Accessibility or a specific Settings sub-page.]\n"
        } else {
            ""
        }
        val screenSource = if (screenCaptureManager.hasRecentFrame()) {
            "$freshStamp$settingsBanner[Screen share active: visual frame + refreshed multi-window accessibility tree.]\n"
        } else {
            val flowDetected = groundingEngine.isGoogleFlowSurface(elements)
            if (flowDetected) {
                "$freshStamp$settingsBanner[Google Flow detected. Labeled accessibility controls are available. Screen coordinates require Screen Share.]\n"
            } else {
                "$freshStamp$settingsBanner[Refreshed multi-window accessibility tree (including Chrome WebView & popup menus). Target by element_id, exact label, or icon synonym.]\n"
            }
        }
        val chatListBlock = if (com.example.gemini.data.live.VoiceFeatureFlags.dmShaping.value) {
            groundingEngine.formatChatListSummary(elements, root)?.also {
                com.example.gemini.data.live.VoiceDiagnostics.incCounter("dm_rows_shaped")
            }
        } else {
            null
        }
        val ocrFallbackBlock = if (chatListBlock != null &&
            com.example.gemini.data.live.VoiceFeatureFlags.dmOcrFallback.value &&
            screenCaptureManager.isSharing.value &&
            (chatListBlock.contains("unread=unknown") || chatListBlock.contains("preview=\"\""))
        ) {
            val ocrText = runCatching { OcrGroundingEngine.recognizeLatestFrameText(400) }.getOrDefault("")
            if (ocrText.isNotBlank()) {
                com.example.gemini.data.live.VoiceDiagnostics.incCounter("dm_ocr_fallback_used")
                "[OCR_FALLBACK] $ocrText"
            } else {
                null
            }
        } else {
            null
        }
        val baseSummary = screenSource + groundingEngine.formatElementsSummary(elements, root) + otpNotice
        val summary = buildString {
            append(baseSummary)
            if (chatListBlock != null) {
                append("\n\n").append(chatListBlock)
            }
            if (ocrFallbackBlock != null) {
                append("\n").append(ocrFallbackBlock)
            }
        }
        AgentTaskEngine.observe(
            ScreenSignatureCalculator.computeSignature(root),
            pkgName,
            summary
        )
        Log.i(TAG, "Screen inspection #$seq generated ($pkgName)")
        return@withContext summary
    }

    /**
     * Waits up to [timeoutMs] for an app matching [appNameHint] to appear in the foreground window
     * and returns its live accessibility screen summary.
     */
    suspend fun waitForAppInForeground(appNameHint: String, timeoutMs: Long = 3800L): Pair<String, String> = withContext(Dispatchers.IO) {
        val service = AutomationAccessibilityService.instance
            ?: return@withContext ("unknown" to "Accessibility Service is not running.")
        val hintLower = appNameHint.lowercase(Locale.ROOT).trim()
        val expectedToken = when {
            hintLower.contains("whatsapp") -> "whatsapp"
            hintLower.contains("instagram") || hintLower == "insta" -> "instagram"
            hintLower.contains("youtube") || hintLower == "yt" -> "youtube"
            hintLower.contains("telegram") -> "telegram"
            hintLower.contains("chrome") -> "chrome"
            hintLower.contains("phone") || hintLower.contains("dialer") -> "dialer"
            else -> hintLower.split(" ").firstOrNull().orEmpty()
        }
        val start = System.currentTimeMillis()
        var currentPkg = ""
        while (System.currentTimeMillis() - start < timeoutMs) {
            val root = service.getActiveRootNode()
            currentPkg = (root?.packageName?.toString() ?: service.resolveForegroundPackage()).lowercase(Locale.ROOT)
            if (currentPkg.isNotBlank() && !currentPkg.contains("com.example.gemini") && !currentPkg.contains("com.aura.ai") && !currentPkg.contains("com.termux")) {
                if (expectedToken.isBlank() || currentPkg.contains(expectedToken)) {
                    delay(450) // Let initial UI controls settle
                    break
                }
            }
            delay(250)
        }
        val rootAfter = service.getActiveRootNode()
        val finalPkg = rootAfter?.packageName?.toString() ?: service.resolveForegroundPackage().ifBlank { "unknown" }
        val elements = if (rootAfter != null) groundingEngine.scanScreen(rootAfter) else emptyList()
        val summary = if (rootAfter != null) groundingEngine.formatElementsSummary(elements, rootAfter) else "Screen loading..."
        finalPkg to summary
    }

    /** Detects WhatsApp's photo/video caption preview screen ("Add a caption...") before sending. */
    fun isWhatsAppMediaCaptionScreen(elements: List<UiElementInfo>? = null): Boolean {
        val els = elements ?: run {
            val svc = AutomationAccessibilityService.instance ?: return false
            val root = svc.getActiveRootNode(forceRefresh = true) ?: return false
            if (!root.packageName?.toString().orEmpty().contains("whatsapp", ignoreCase = true)) return false
            groundingEngine.scanScreen(root)
        }
        val hasCaptionField = els.any { el ->
            val v = el.viewId.lowercase(Locale.ROOT)
            val l = el.primaryLabel.lowercase(Locale.ROOT)
            (el.isEditable || el.className.contains("EditText", ignoreCase = true)) &&
                (v.contains("caption") || l.contains("add a caption") || l == "caption")
        }
        val hasNormalThreadComposer = els.any { el ->
            val v = el.viewId.lowercase(Locale.ROOT)
            v.contains("entry") && !v.contains("caption")
        }
        return hasCaptionField && !hasNormalThreadComposer
    }

    /**
     * In-App UI Search & Send fallback for WhatsApp when a contact/group is not in Android phone contacts
     * (or Contacts permission is missing / notification quick-reply expired).
     * Flow:
     * 1. Launch exact WhatsApp / WhatsApp Business package if known.
     * 2. Tap Search icon/bar, inject & verify [recipientName].
     * 3. Locate and tap the first verified matching contact/chat row and verify toolbar header.
     * 4. Directly inject [message] into composer, trigger Send (if !openOnly), and dual-verify send.
     */
    suspend fun runWhatsAppInAppSearchAndSend(
        context: android.content.Context,
        recipientName: String,
        message: String,
        appNumber: Int? = null,
        openOnly: Boolean = false,
        preferOpenThread: Boolean = false,
        explicitPackageName: String? = null
    ): TaskActionResult = withContext(Dispatchers.IO) {
        val service = AutomationAccessibilityService.instance
        if (service == null) {
            AuraPermissionGate.requestAccessibility(context, "WhatsApp search & send")
            return@withContext TaskActionResult(false, "Accessibility Service is not running. Permission popup shown to the user.")
        }

        val currentFgPkg = service.resolveForegroundPackage().lowercase(Locale.ROOT)
        val cleanExplicitPkg = explicitPackageName?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.contains("whatsapp") }
        val needsLaunch = if (cleanExplicitPkg != null) {
            currentFgPkg != cleanExplicitPkg
        } else {
            !currentFgPkg.contains("whatsapp")
        }
        if (needsLaunch) {
            val launchedExplicit = if (cleanExplicitPkg != null) {
                runCatching {
                    val launchIntent = context.packageManager.getLaunchIntentForPackage(cleanExplicitPkg)?.apply {
                        addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                    }
                    if (launchIntent != null) {
                        com.example.gemini.data.automation.ActivityLauncherHelper.startActivitySafely(context, launchIntent)
                        true
                    } else false
                }.getOrDefault(false)
            } else false

            val launched = launchedExplicit || com.example.gemini.data.automation.AppLauncher.launchApp(
                context,
                if (cleanExplicitPkg?.contains("w4b") == true) "WhatsApp Business" else "WhatsApp",
                appNumber
            )
            if (!launched) {
                return@withContext TaskActionResult(false, "Could not launch WhatsApp on this device.")
            }
            waitForAppInForeground(cleanExplicitPkg ?: "whatsapp", timeoutMs = 4500L)
            delay(400L)
            // Slow phones can take a moment to bring WhatsApp to foreground; retry once with the resolved package.
            if (!service.resolveForegroundPackage().lowercase(Locale.ROOT).contains("whatsapp")) {
                val retryPkg = cleanExplicitPkg ?: "com.whatsapp"
                runCatching {
                    val retryIntent = context.packageManager.getLaunchIntentForPackage(retryPkg)?.apply {
                        addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                    }
                    if (retryIntent != null) {
                        com.example.gemini.data.automation.ActivityLauncherHelper.startActivitySafely(context, retryIntent)
                    }
                }
                waitForAppInForeground(cleanExplicitPkg ?: "whatsapp", timeoutMs = 3000L)
                delay(450L)
            }
        }
        if (!service.resolveForegroundPackage().lowercase(Locale.ROOT).contains("whatsapp")) {
            return@withContext TaskActionResult(
                success = false,
                message = "WhatsApp screen foreground mein nahi aa rahi (current app: ${service.resolveForegroundPackage().ifBlank { "unknown" }}).",
                currentStateSummary = captureCurrentStateSummary(service),
                verified = false
            )
        }

        val cleanRecipient = recipientName
            .replace(Regex("(?iu)\\b(wala|wali|wale|chat|chats|kholo|khol|open|ko)\\b"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        val isPronoun = com.example.gemini.data.actions.whatsapp.WhatsAppSendStrategy.isPronounReference(recipientName)
        val activeOpenTitle = com.example.gemini.data.actions.whatsapp.WhatsAppSendStrategy.detectActiveWhatsAppChatTitle()
        val effectiveTarget = when {
            (isPronoun || preferOpenThread) && !activeOpenTitle.isNullOrBlank() -> activeOpenTitle
            cleanRecipient.isNotBlank() -> cleanRecipient
            else -> recipientName.trim()
        }
        val queryLower = effectiveTarget.lowercase(Locale.ROOT).trim()
        val queryTokens = queryLower.split(Regex("\\s+")).filter { it.length >= 2 }
        val isDirectPhoneTarget = effectiveTarget.trim().let { raw ->
            val d = raw.filter { it.isDigit() }
            d.length in 7..15 && raw.all { it.isDigit() || it in "+-() ." }
        }
        val directPhoneDigits = if (isDirectPhoneTarget) {
            com.example.gemini.data.automation.AuraContactsManager
                .normalizePhoneDigitsForDeepLink(effectiveTarget)
                .takeIf { it.isNotBlank() }
        } else null
        val phoneSearchDigits = directPhoneDigits?.let {
            if (it.length == 12 && it.startsWith("91")) it.substring(2) else it
        }
        val searchText = phoneSearchDigits ?: effectiveTarget
        fun labelMatchesPhone(label: String, targetDigits: String): Boolean {
            val digits = label.filter { it.isDigit() }
            return digits.length >= 7 && (digits.contains(targetDigits) || targetDigits.contains(digits))
        }
        fun labelMatchesTarget(label: String): Boolean {
            if (phoneSearchDigits != null) return labelMatchesPhone(label, phoneSearchDigits)
            val lbl = label.lowercase(Locale.ROOT)
            return lbl.equals(queryLower, ignoreCase = true) ||
                lbl.contains(queryLower) ||
                (queryTokens.isNotEmpty() && queryTokens.all { lbl.contains(it) })
        }
        val allowSelfTarget = WhatsAppChatVerifier.isSelfReference(recipientName) ||
            WhatsAppChatVerifier.isSelfReference(effectiveTarget)
        val expectedPhoneDigits = directPhoneDigits ?: if (!isPronoun && !allowSelfTarget) {
            runCatching {
                val matches = com.example.gemini.data.automation.ContactCaller.findMatches(context, effectiveTarget)
                if (matches.size == 1) {
                    com.example.gemini.data.automation.AuraContactsManager
                        .normalizePhoneDigitsForDeepLink(matches.first().number)
                        .takeIf { it.isNotBlank() }
                } else null
            }.getOrNull()
        } else null

        // Check if the requested contact chat is ALREADY open on screen (toolbar title matches, or pronoun/preferOpenThread in active composer)
        val initialRoot = service.getActiveRootNode(forceRefresh = true)
        val initialElems = if (initialRoot != null) groundingEngine.scanScreen(initialRoot) else emptyList()
        val initiallyInComposer = initialElems.any { el ->
            val v = el.viewId.lowercase(Locale.ROOT)
            val l = el.primaryLabel.lowercase(Locale.ROOT)
            v.contains("entry") || v.contains("composer") || (el.isEditable && (l == "message" || l.startsWith("message")))
        }
        val activeHeaderIsSelf = WhatsAppChatVerifier.isSelfChatRowLabel(activeOpenTitle)
        val currentChatMatches = initiallyInComposer && (!activeHeaderIsSelf || allowSelfTarget) && (
            isPronoun ||
                preferOpenThread ||
                (!activeOpenTitle.isNullOrBlank() && (
                    if (phoneSearchDigits != null) {
                        labelMatchesPhone(activeOpenTitle, phoneSearchDigits)
                    } else {
                        queryTokens.isNotEmpty() && queryTokens.all { activeOpenTitle.lowercase(Locale.ROOT).contains(it) }
                    }
                )) ||
                initialElems.any { el ->
                    el.bounds.top in 40..280 &&
                        !el.isEditable &&
                        labelMatchesTarget(el.primaryLabel)
                }
            )

        if (!currentChatMatches) {
            if (isPronoun && queryTokens.isEmpty()) {
                return@withContext TaskActionResult(
                    success = false,
                    message = "Koi WhatsApp chat abhi khuli nahi dikh rahi hai jisme message bheja jaye; recipient ka naam bataiye.",
                    currentStateSummary = captureCurrentStateSummary(service),
                    verified = false
                )
            }

            // First check if target row is ALREADY visible on the current WhatsApp Chats screen before pressing Search!
            var visibleMatchRow = initialElems.firstOrNull { el ->
                !el.isEditable &&
                    el.bounds.top > 220 &&
                    (allowSelfTarget || !WhatsAppChatVerifier.isSelfChatRowLabel(el.primaryLabel)) &&
                    (el.viewId.contains("conversations_row_contact_name", true) ||
                        el.viewId.contains("contactpicker_row_name", true) ||
                        (!el.viewId.contains("last_message", true) && !el.viewId.contains("single_msg", true))) &&
                    el.primaryLabel.isNotBlank() && labelMatchesTarget(el.primaryLabel)
            }

            if (!initiallyInComposer && visibleMatchRow != null) {
                val screenW = realDisplayMetrics(service).widthPixels.toFloat().coerceAtLeast(1f)
                val tapX = visibleMatchRow.bounds.exactCenterX().coerceIn(screenW * 0.28f, screenW * 0.85f)
                service.clickAt(tapX, visibleMatchRow.bounds.exactCenterY(), 80L)
                delay(500L)
            } else {
                // Back out of any unrelated chat thread until WhatsApp Chats/Search home screen is active
                for (backAttempt in 0..3) {
                    val root = service.getActiveRootNode(forceRefresh = true)
                    val elems = if (root != null) groundingEngine.scanScreen(root) else emptyList()
                    val inChatThread = elems.any { el ->
                        val v = el.viewId.lowercase(Locale.ROOT)
                        v.contains("entry") || v.contains("composer")
                    }
                    val hasSearchControl = !inChatThread && elems.any {
                        it.primaryLabel.contains("search", ignoreCase = true) ||
                        it.contentDescription.contains("search", ignoreCase = true) ||
                        it.viewId.contains("menuitem_search", ignoreCase = true) ||
                        it.viewId.contains("search", ignoreCase = true)
                    }
                    if (hasSearchControl) break
                    val hasNavigateUp = inChatThread || elems.any {
                        it.contentDescription.equals("Navigate up", ignoreCase = true) ||
                        it.contentDescription.equals("Back", ignoreCase = true)
                    }
                    if (hasNavigateUp) {
                        service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                        delay(480L)
                    } else {
                        break
                    }
                }

                // Step 1: Check visible chat rows on home screen once more, then open Search bar if needed
                var rootNow = service.getActiveRootNode(forceRefresh = true)
                var elemsNow = if (rootNow != null) groundingEngine.scanScreen(rootNow) else emptyList()
                visibleMatchRow = elemsNow.firstOrNull { el ->
                    !el.isEditable &&
                        el.bounds.top > 220 &&
                        (allowSelfTarget || !WhatsAppChatVerifier.isSelfChatRowLabel(el.primaryLabel)) &&
                        (el.viewId.contains("conversations_row_contact_name", true) ||
                            el.viewId.contains("contactpicker_row_name", true)) &&
                        labelMatchesTarget(el.primaryLabel)
                }
                if (visibleMatchRow != null) {
                    val screenW = realDisplayMetrics(service).widthPixels.toFloat().coerceAtLeast(1f)
                    service.clickAt(visibleMatchRow.bounds.exactCenterX().coerceIn(screenW * 0.28f, screenW * 0.85f), visibleMatchRow.bounds.exactCenterY(), 80L)
                    delay(500L)
                } else {
                    fun hasEditableSearchBar(els: List<UiElementInfo>): Boolean = els.any { el ->
                        el.isEditable && (
                            el.primaryLabel.contains("search", ignoreCase = true) ||
                            el.primaryLabel.contains("meta ai", ignoreCase = true) ||
                            el.viewId.contains("search_src_text", ignoreCase = true) ||
                            el.viewId.contains("search", ignoreCase = true)
                        ) && !el.viewId.contains("entry", ignoreCase = true)
                    }
                    if (!hasEditableSearchBar(elemsNow)) {
                        val searchBtn = elemsNow.firstOrNull {
                            it.viewId.contains("menuitem_search", ignoreCase = true)
                        } ?: elemsNow.firstOrNull {
                            it.viewId.contains("search_bar", ignoreCase = true) ||
                                it.viewId.contains("search", ignoreCase = true) ||
                                it.primaryLabel.contains("ask meta ai or search", ignoreCase = true) ||
                                it.contentDescription.contains("search", ignoreCase = true) ||
                                it.primaryLabel.equals("Search", ignoreCase = true)
                        }
                        if (searchBtn != null) {
                            service.performClickAtRect(searchBtn.bounds)
                            for (poll in 0 until 14) {
                                delay(180L)
                                elemsNow = groundingEngine.scanScreen(service.getActiveRootNode(forceRefresh = true))
                                if (hasEditableSearchBar(elemsNow)) break
                            }
                        }
                    }

                    // One more attempt: if search icon wasn't found by view id, try the top search bar row directly.
                    if (!hasEditableSearchBar(elemsNow)) {
                        val dmSearch = realDisplayMetrics(service)
                        val topBar = elemsNow.filter { el ->
                            el.bounds.top in 60..(dmSearch.heightPixels / 5) &&
                                el.bounds.width() > dmSearch.widthPixels / 4 &&
                                !el.isEditable &&
                                (el.primaryLabel.lowercase(Locale.ROOT).contains("search") ||
                                    el.contentDescription.lowercase(Locale.ROOT).contains("search"))
                        }.minByOrNull { it.bounds.top }
                        if (topBar != null) {
                            service.performClickAtRect(topBar.bounds)
                            for (poll in 0 until 12) {
                                delay(180L)
                                elemsNow = groundingEngine.scanScreen(service.getActiveRootNode(forceRefresh = true))
                                if (hasEditableSearchBar(elemsNow)) break
                            }
                        }
                    }

                    if (!hasEditableSearchBar(elemsNow)) {
                        return@withContext TaskActionResult(
                            success = false,
                            message = "WhatsApp Search bar khul nahi paaya; safety ke liye galat chat mein '$effectiveTarget' type nahi kiya gaya.",
                            currentStateSummary = captureCurrentStateSummary(service),
                            verified = false
                        )
                    }

                    // Step 2: Inject ONLY target name (or normalized digits for an unsaved phone number) into verified Search field
                    var searchTypeRes = handleType(
                        text = searchText,
                        targetInputName = "Search",
                        submit = false,
                        clearExisting = true
                    )
                    if (!searchTypeRes.success) {
                        delay(250L)
                        searchTypeRes = handleType(
                            text = searchText,
                            targetInputName = "Ask Meta AI or Search",
                            submit = false,
                            clearExisting = true
                        )
                    }
                    if (!searchTypeRes.success) {
                        com.example.gemini.data.agent.AgentHabitAndMistakeStore.recordMistake(
                            context = "whatsapp",
                            mistakePattern = "Failed to inject search query '$effectiveTarget' in WhatsApp Search",
                            avoidRule = "Verify editable search_src_text is focused before typing contact name in WhatsApp Search.",
                            source = "execution_failure"
                        )
                        return@withContext TaskActionResult(
                            success = false,
                            message = "Opened WhatsApp, but could not type '$effectiveTarget' into the search bar.",
                            currentStateSummary = captureCurrentStateSummary(service),
                            verified = false
                        )
                    }

                    // Step 3: Poll search results (400ms..1200ms) & find first verified matching row below search bar
                    val screenW = realDisplayMetrics(service).widthPixels.toFloat().coerceAtLeast(1f)
                    var candidateRow: UiElementInfo? = null
                    var nonAvatarCandidates: List<UiElementInfo> = emptyList()
                    for (resultPoll in 0 until 9) {
                        delay(if (resultPoll == 0) 600L else 320L)
                        rootNow = service.getActiveRootNode(forceRefresh = true)
                        elemsNow = if (rootNow != null) groundingEngine.scanScreen(rootNow) else emptyList()

                        nonAvatarCandidates = elemsNow.filter { el ->
                            val vId = el.viewId.lowercase(Locale.ROOT)
                            val desc = el.contentDescription.lowercase(Locale.ROOT)
                            val lblLower = el.primaryLabel.lowercase(Locale.ROOT)
                            (allowSelfTarget || !WhatsAppChatVerifier.isSelfChatRowLabel(el.primaryLabel)) &&
                            !el.isEditable &&
                            el.bounds.top > 220 &&
                            !vId.contains("search_src_text") &&
                            !vId.contains("search_input") &&
                            !vId.contains("contact_photo") &&
                            !vId.contains("avatar") &&
                            !vId.contains("profile_pic") &&
                            !vId.contains("conversations_row_contact_photo") &&
                            !desc.contains("profile photo") &&
                            !desc.contains("profile picture") &&
                            lblLower !in setOf("chats", "messages", "contacts", "other contacts", "unread") &&
                            !(el.bounds.right < screenW * 0.24f && el.bounds.width() < screenW * 0.25f)
                        }
                        val strictNamedRows = nonAvatarCandidates.filter { el ->
                            el.viewId.contains("conversations_row_contact_name", ignoreCase = true) ||
                            el.viewId.contains("contactpicker_row_name", ignoreCase = true) ||
                            el.viewId.contains("contact_name", ignoreCase = true) ||
                            el.viewId.contains("row_name", ignoreCase = true)
                        }
                        candidateRow = strictNamedRows.firstOrNull {
                            it.primaryLabel.equals(effectiveTarget, ignoreCase = true)
                        } ?: strictNamedRows.firstOrNull { el ->
                            labelMatchesTarget(el.primaryLabel)
                        } ?: nonAvatarCandidates.firstOrNull { el ->
                            !el.viewId.contains("last_message", ignoreCase = true) &&
                            !el.viewId.contains("single_msg", ignoreCase = true) &&
                            labelMatchesTarget(el.primaryLabel)
                        }
                        if (candidateRow != null) break
                    }

                    if (candidateRow == null) {
                        return@withContext TaskActionResult(
                            success = false,
                            message = "WhatsApp search mein '$effectiveTarget' naam ka koi verified contact/chat nahi mila (random chat par nahi bheja).",
                            currentStateSummary = groundingEngine.formatElementsSummary(elemsNow, rootNow),
                            verified = false
                        )
                    }

                    val tapX = (candidateRow.bounds.left + candidateRow.bounds.width() * 0.62f)
                        .coerceAtLeast(screenW * 0.30f)
                        .coerceAtMost(screenW * 0.85f)
                    val tapY = candidateRow.bounds.exactCenterY()
                    fun chatComposerVisible(els: List<UiElementInfo>): Boolean = els.any { el ->
                        val v = el.viewId.lowercase(Locale.ROOT)
                        val l = el.primaryLabel.lowercase(Locale.ROOT)
                        v.contains("entry") || v.contains("composer") || (el.isEditable && l.contains("message"))
                    }
                    service.clickAt(tapX, tapY, 80L)
                    var postTapElems = groundingEngine.scanScreen(service.getActiveRootNode(forceRefresh = true))
                    var composerVisible = chatComposerVisible(postTapElems)
                    if (!composerVisible) {
                        // Wait for the chat activity animation on slow devices before deciding the tap failed.
                        for (waitPoll in 0 until 8) {
                            delay(220L)
                            postTapElems = groundingEngine.scanScreen(service.getActiveRootNode(forceRefresh = true))
                            if (chatComposerVisible(postTapElems)) {
                                composerVisible = true
                                break
                            }
                        }
                    }
                    if (!composerVisible) {
                        Log.w(TAG, "WhatsApp chat composer not visible after row tap; pressing BACK and retrying right-center tap once...")
                        service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                        delay(350L)
                        service.clickAt((screenW * 0.60f), tapY, 80L)
                        for (waitPoll in 0 until 8) {
                            delay(240L)
                            postTapElems = groundingEngine.scanScreen(service.getActiveRootNode(forceRefresh = true))
                            if (chatComposerVisible(postTapElems)) {
                                composerVisible = true
                                break
                            }
                        }
                    }
                    delay(if (composerVisible) 350L else 250L)
                }
            }
        }

        // Verify post-open header didn't land on an unrelated/self chat like "<Name> (You)".
        val openedHeader = WhatsAppSendStrategy.detectActiveWhatsAppChatTitle()
        val openedHeaderVerified = when {
            openedHeader.isNullOrBlank() -> false
            allowSelfTarget -> true
            isPronoun -> !WhatsAppChatVerifier.isSelfChatTitle(openedHeader)
            else -> WhatsAppChatVerifier.headerMatchesTarget(openedHeader, effectiveTarget, expectedPhoneDigits)
        }
        if (!openedHeaderVerified) {
            return@withContext TaskActionResult(
                success = false,
                message = "Safety guard: '$effectiveTarget' ke liye verified chat header nahi mila (actual: '${openedHeader ?: "unknown"}'), isliye message nahi bheja.",
                currentStateSummary = captureCurrentStateSummary(service),
                verified = false
            )
        }

        if (openOnly || message.isBlank()) {
            return@withContext TaskActionResult(
                success = !openedHeader.isNullOrBlank(),
                message = if (!openedHeader.isNullOrBlank()) "WhatsApp mein '$openedHeader' chat khol di hai."
                          else "WhatsApp mein '$effectiveTarget' chat open karne ki koshish ki.",
                currentStateSummary = captureCurrentStateSummary(service),
                verified = !openedHeader.isNullOrBlank()
            )
        }

        // Step 4: Type into composer without blind submit; awaitWhatsAppAutoSend verifies header + draft before Send.
        val msgTypeRes = handleType(
            text = message,
            targetInputName = "Message",
            submit = false,
            clearExisting = true
        )

        var sentVerified = service.awaitWhatsAppAutoSend(
            timeoutMs = 5500L,
            expectedRecipient = effectiveTarget,
            expectedPhoneDigits = expectedPhoneDigits,
            expectedMessage = message
        )
        val snippetLower = WhatsAppChatVerifier.messageSnippet(message)
        // Step 5 (Dual Verification): verify composer cleared OR message bubble actually rendered in chat!
        if (!sentVerified && msgTypeRes.success) {
            delay(350L)
            var afterElems = groundingEngine.scanScreen(service.getActiveRootNode(forceRefresh = true))
            for (sendRetry in 0 until 3) {
                if (sentVerified) break
                if (afterElems.isEmpty()) {
                    delay(300L)
                    afterElems = groundingEngine.scanScreen(service.getActiveRootNode(forceRefresh = true))
                }
                val composerAfter = afterElems.firstOrNull { el ->
                    val v = el.viewId.lowercase(Locale.ROOT)
                    (el.isEditable || el.className.contains("EditText", ignoreCase = true)) &&
                        (v.contains("entry") || v.contains("composer"))
                }
                val stillInsideComposer = composerAfter != null &&
                    WhatsAppChatVerifier.draftMatchesMessage(composerAfter.text, message)
                // Retry tapping visible Send button if text is in composer but wasn't submitted yet.
                // Prefer verified accessibility node, then a strict bottom-right non-mic clickable fallback.
                val sendBtn = afterElems.firstOrNull { el ->
                    val v = el.viewId.lowercase(Locale.ROOT)
                    val d = el.contentDescription.lowercase(Locale.ROOT)
                    !d.contains("voice") && !d.contains("mic") && !d.contains("record") && !d.contains("attach") &&
                        (v.endsWith(":id/send") || v.contains("send_btn") || v.contains("send_button") ||
                            d == "send" || d == "send message")
                } ?: if (stillInsideComposer) {
                    val dmSend = realDisplayMetrics(service)
                    afterElems.filter { el ->
                        val v = el.viewId.lowercase(Locale.ROOT)
                        val d = el.contentDescription.lowercase(Locale.ROOT)
                        !el.isEditable &&
                            !d.contains("voice") && !d.contains("mic") && !d.contains("record") &&
                            !d.contains("attach") && !d.contains("camera") && !d.contains("emoji") &&
                            !v.contains("voice_note") && !v.contains("mic") && !v.contains("attach") &&
                            el.bounds.exactCenterX() > dmSend.widthPixels * 0.72f &&
                            el.bounds.exactCenterY() > dmSend.heightPixels * 0.55f &&
                            el.bounds.exactCenterY() < dmSend.heightPixels * 0.96f &&
                            el.bounds.width() < dmSend.widthPixels * 0.35f &&
                            el.bounds.height() < dmSend.heightPixels * 0.18f
                    }.maxByOrNull { it.bounds.right }
                } else null
                if (sendBtn != null && stillInsideComposer) {
                    service.performClickAtRect(sendBtn.bounds)
                    delay(500L)
                } else if (stillInsideComposer) {
                    service.awaitWhatsAppAutoSend(
                        timeoutMs = 1800L,
                        expectedRecipient = effectiveTarget,
                        expectedPhoneDigits = expectedPhoneDigits,
                        expectedMessage = message
                    )
                }
                sentVerified = verifyTextInTree(service, snippetLower) || service.awaitWhatsAppAutoSend(
                    timeoutMs = 1800L,
                    expectedRecipient = effectiveTarget,
                    expectedPhoneDigits = expectedPhoneDigits,
                    expectedMessage = message
                )
                if (!sentVerified) {
                    delay(250L)
                    afterElems = groundingEngine.scanScreen(service.getActiveRootNode(forceRefresh = true))
                }
            }
        }
        val finalLabel = openedHeader ?: effectiveTarget
        if (!sentVerified) {
            com.example.gemini.data.agent.AgentHabitAndMistakeStore.recordMistake(
                context = "whatsapp",
                mistakePattern = "Typed WhatsApp message for '$finalLabel' without verified send",
                avoidRule = "After typing in WhatsApp composer, tap visible Send icon and confirm bubble appears before saying Sent.",
                source = "execution_failure"
            )
        }
        return@withContext TaskActionResult(
            success = sentVerified,
            message = if (sentVerified) "WhatsApp chat '$finalLabel' mein message bhej diya (verified): \"$message\"."
                      else "Chat '$finalLabel' khul gaya aur text type bhi hua, lekin Send verify nahi ho paaya — kripya Send button check karein.",
            currentStateSummary = captureCurrentStateSummary(service),
            verified = sentVerified
        )
    }

    /**
     * Deletes the user's most recent outgoing WhatsApp message in the currently open chat ONLY when confirmed=true.
     */
    suspend fun deleteLastOutgoingWhatsAppMessage(confirmed: Boolean = false): TaskActionResult = withContext(Dispatchers.IO) {
        if (!confirmed) {
            return@withContext TaskActionResult(
                success = false,
                message = "Delete karne se pehle confirm karein: kya aakhri bheja gaya WhatsApp message Delete for everyone karna hai?",
                requiresUserConfirmation = true,
                verified = false
            )
        }
        val service = AutomationAccessibilityService.instance
            ?: return@withContext TaskActionResult(false, "Accessibility Service is not running.", verified = false)
        val root = service.getActiveRootNode(forceRefresh = true)
            ?: return@withContext TaskActionResult(false, "No active screen found.", verified = false)
        val pkg = root.packageName?.toString()?.lowercase(Locale.ROOT).orEmpty()
        if (!pkg.contains("whatsapp")) {
            return@withContext TaskActionResult(false, "WhatsApp chat screen khuli nahi hai; delete sirf active chat mein kaam karega.", verified = false)
        }
        val elems = groundingEngine.scanScreen(root)
        val dm = realDisplayMetrics(service)
        // Find the bottom-most outgoing message bubble on the right side above composer
        val candidate = elems.filter { el ->
            !el.isEditable &&
                el.bounds.bottom in 300..(dm.heightPixels - 180) &&
                el.bounds.right >= (dm.widthPixels * 0.65f).toInt() &&
                el.primaryLabel.isNotBlank() &&
                !el.viewId.contains("send", true) &&
                !el.viewId.contains("voice_note", true)
        }.maxByOrNull { it.bounds.bottom }
            ?: return@withContext TaskActionResult(false, "Active chat mein delete karne layak outgoing message nahi mila.", verified = false)

        service.clickAt(candidate.bounds.exactCenterX(), candidate.bounds.exactCenterY(), 700L)
        delay(850L)
        var actionElems = groundingEngine.scanScreen(service.getActiveRootNode(forceRefresh = true))
        val deleteIcon = actionElems.firstOrNull { el ->
            el.viewId.contains("delete", true) ||
                el.contentDescription.equals("Delete", true) ||
                el.primaryLabel.equals("Delete", true)
        } ?: return@withContext TaskActionResult(false, "Delete button nahi mila; kripya WhatsApp mein khud check karein.", verified = false)

        service.performClickAtRect(deleteIcon.bounds)
        delay(450L)
        actionElems = groundingEngine.scanScreen(service.getActiveRootNode(forceRefresh = true))
        val deleteForEveryone = actionElems.firstOrNull { el ->
            el.primaryLabel.contains("delete for everyone", true)
        } ?: actionElems.firstOrNull { el ->
            el.primaryLabel.contains("delete for me", true)
        } ?: return@withContext TaskActionResult(false, "'Delete for everyone' dialog nahi dikha.", verified = false)

        service.performClickAtRect(deleteForEveryone.bounds)
        delay(400L)
        TaskActionResult(
            success = true,
            message = "WhatsApp mein '${deleteForEveryone.primaryLabel}' execute kar diya.",
            currentStateSummary = captureCurrentStateSummary(service),
            verified = true
        )
    }

    private fun captureCurrentStateSummary(service: AutomationAccessibilityService): String {
        val (root, _, elements) = observeMultiWindow(service)
        if (root == null && elements.isEmpty()) return "Screen empty or not accessible."
        val otpNotice = buildRelevantOtpNotice(elements)
        return groundingEngine.formatElementsSummary(elements, root) + otpNotice
    }

    private fun isSpotifyAdvertisementActive(elements: List<UiElementInfo>): Boolean {
        val text = elements.joinToString(" ") { "${it.text} ${it.contentDescription}" }.lowercase(Locale.ROOT)
        return text.contains("advertisement") ||
            text.contains("sponsored audio") ||
            (text.contains("sponsored") && !text.contains("ad-free"))
    }

    private fun buildRelevantOtpNotice(elements: List<UiElementInfo>): String {
        val recentOtp = AutomationAccessibilityService.getRecentOtp() ?: return ""
        val screenText = elements.joinToString(" ") { "${it.text} ${it.contentDescription} ${it.viewId}" }.lowercase(Locale.ROOT)
        // Never leak unrelated SMS/Email OTPs into WhatsApp device linking (8-char alphanumeric link codes).
        if (screenText.contains("link a device") ||
            screenText.contains("link with phone") ||
            screenText.contains("enter code on phone") ||
            screenText.contains("whatsapp web")
        ) {
            return ""
        }
        val expectsOtp = listOf("otp", "verification code", "one-time", "passcode", "security code", "verify your")
            .any { screenText.contains(it) }
        return if (expectsOtp) "\n[SYSTEM NOTICE: Detected incoming SMS/Notification OTP: '$recentOtp' (available for auto-entry)]" else ""
    }

    private suspend fun trySegmentedBoxTypeIfApplicable(
        service: AutomationAccessibilityService,
        elements: List<UiElementInfo>,
        rawText: String,
        targetInputName: String?
    ): TaskActionResult? {
        val cleanCode = rawText.replace(Regex("[\\s-]+"), "").uppercase(Locale.ROOT)
        if (!cleanCode.matches(Regex("^[A-Z0-9]{4,8}$"))) return null
        val editableBoxes = elements.filter {
            (it.isEditable || it.className.contains("EditText", ignoreCase = true)) &&
                !it.viewId.contains("url_bar", ignoreCase = true) &&
                !it.viewId.contains("omnibox", ignoreCase = true)
        }.sortedWith(compareBy({ it.bounds.top / 40 }, { it.bounds.left }))
        if (editableBoxes.size !in 4..8 || editableBoxes.size != cleanCode.length) return null

        val targetL = targetInputName.orEmpty().lowercase(Locale.ROOT)
        val screenText = elements.joinToString(" ") { "${it.text} ${it.contentDescription}" }.lowercase(Locale.ROOT)
        val isCodeContext = targetL.isBlank() ||
            listOf("code", "pin", "otp", "box", "enter", "link").any(targetL::contains) ||
            listOf("enter code", "link", "otp", "verify", "passcode").any(screenText::contains)
        if (!isCodeContext) return null

        var injectedAll = true
        for ((index, box) in editableBoxes.withIndex()) {
            val ch = cleanCode[index].toString()
            val res = SerializedActionExecutor.execute(
                "type:seg-$index",
                expectedGeneration = AgentTaskEngine.current()?.actionGeneration
            ) {
                service.directInjectText(
                    textToType = ch,
                    targetRect = box.bounds,
                    targetInputName = null,
                    submit = false,
                    clearExisting = true
                )
            }
            if (res?.isSuccess != true) {
                injectedAll = false
                break
            }
            delay(45L)
        }
        if (!injectedAll) return null
        delay(350L)
        dispatchImmediateScreenFrame()
        val afterRoot = service.getAppRootNode() ?: service.getActiveRootNode()
        val afterElements = if (afterRoot != null) groundingEngine.scanScreen(afterRoot) else emptyList()
        val summary = groundingEngine.formatElementsSummary(afterElements, afterRoot)
        AgentTaskEngine.recordAction("type:segmented-code", "Filled ${cleanCode.length}-character code '$cleanCode' across ${editableBoxes.size} boxes", true)
        return TaskActionResult(
            success = true,
            message = "Entered ${cleanCode.length}-character code '$cleanCode' across ${editableBoxes.size} segmented boxes.",
            currentStateSummary = summary,
            verified = true
        )
    }

    private fun isTogglePhrase(phrase: String): Boolean {
        val lower = phrase.lowercase(Locale.ROOT)
        return lower.contains("switch") || lower.contains("toggle") ||
                lower.contains("enable") || lower.contains("disable") ||
                lower.contains("turn on") || lower.contains("turn off")
    }

    private fun computeNamedConfidenceBasis(
        el: UiElementInfo,
        targetName: String,
        elementId: Int?
    ): String {
        val q = targetName.trim().lowercase(Locale.ROOT)
        val lbl = el.primaryLabel.trim().lowercase(Locale.ROOT)
        val desc = el.contentDescription.trim().lowercase(Locale.ROOT)
        val vid = el.viewId.substringAfterLast('/').lowercase(Locale.ROOT)
        if (elementId != null && el.id == elementId) return "element_id_label_match"
        if (q.isNotBlank() && (lbl == q || desc == q)) return "exact"
        if (q.isNotBlank() && (lbl.contains(q) || desc.contains(q) || vid.contains(q))) return "substring"
        val qTokens = q.split(Regex("[^a-z0-9]+")).filter { it.length >= 3 }
        if (qTokens.any { lbl.contains(it) || desc.contains(it) || vid.contains(it) }) return "token"
        val synMatch = NAMED_SYNONYM_HINTS.any { (k, vals) ->
            q.contains(k) && vals.any { v -> lbl.contains(v) || desc.contains(v) || vid.contains(v) }
        }
        if (synMatch) return "synonym"
        if (NAMED_SPATIAL_TERMS.any { q.contains(it) }) return "spatial"
        if (el.isImageOrThumbnail) return "generic_image"
        return "token"
    }

    private fun isSensitiveTarget(target: String, desc: String?): Boolean {
        val combined = "$target ${desc ?: ""}".lowercase(Locale.ROOT)
        return combined.contains("pay") || combined.contains("payment") ||
                combined.contains("delete all") || combined.contains("factory reset") ||
                combined.contains("format") || combined.contains("purchase") ||
                combined.contains("transfer money") || combined.contains("send money")
    }

    private fun isClearSearchButton(target: String, desc: String?): Boolean {
        val combined = "$target ${desc ?: ""}".lowercase(Locale.ROOT)
        return combined.contains("clear search") || combined.contains("clear query") ||
                combined.contains("clear text") || combined.contains("clear input")
    }

    private fun isBrowserSearchScreen(service: AutomationAccessibilityService): Boolean {
        val root = service.getAppRootNode() ?: service.getActiveRootNode() ?: return false
        val pkg = root.packageName?.toString() ?: ""
        if (!pkg.contains("chrome", ignoreCase = true) && !pkg.contains("browser", ignoreCase = true)) {
            return false
        }
        val elements = groundingEngine.scanScreen(root)
        return groundingEngine.isGoogleSearchResults(elements)
    }

    private fun isChromeIncognitoScreen(elements: List<UiElementInfo>): Boolean {
        return elements.any { el ->
            val l = el.primaryLabel.lowercase(Locale.ROOT)
            val v = el.viewId.lowercase(Locale.ROOT)
            l.contains("you’ve gone incognito") ||
                l.contains("you've gone incognito") ||
                l.contains("gone incognito") ||
                v.contains("incognito")
        }
    }

    private suspend fun openChromeMenuAndSelect(
        service: AutomationAccessibilityService,
        itemQuery: String,
        fallbackQueries: List<String>,
        verifyOpened: (List<UiElementInfo>) -> Boolean,
        successMsg: String,
        failMsg: String
    ): TaskActionResult {
        var (rootNow, _, elsNow) = observeMultiWindow(service, forceRefresh = true)
        var targetItem = fallbackQueries.firstNotNullOfOrNull { q ->
            groundingEngine.findTargetElement(elsNow, q)
        }

        if (targetItem == null) {
            var menuTarget = groundingEngine.findTargetElement(elsNow, "3 dots")
                ?: groundingEngine.findTargetElement(elsNow, "More options")
                ?: groundingEngine.findTargetElement(elsNow, "Customize and control")
                ?: elsNow.firstOrNull { isBrowserOverflowMenu(it) }

            if (menuTarget == null) {
                mutateUi("reveal-chrome-toolbar") { service.performSmartScrollAndAwait("up", "short") }
                delay(420)
                val revealed = observeMultiWindow(service, forceRefresh = true)
                rootNow = revealed.first
                elsNow = revealed.third
                menuTarget = groundingEngine.findTargetElement(elsNow, "3 dots")
                    ?: groundingEngine.findTargetElement(elsNow, "More options")
                    ?: groundingEngine.findTargetElement(elsNow, "Customize and control")
                    ?: elsNow.firstOrNull { isBrowserOverflowMenu(it) }
            }

            if (menuTarget == null || !mutateUi("open-chrome-menu") { service.performClickAtRectAndAwait(menuTarget.bounds) }) {
                return TaskActionResult(
                    success = false,
                    message = "Chrome's 3-dot menu button was not found; no tap was made.",
                    currentStateSummary = groundingEngine.formatElementsSummary(elsNow, rootNow),
                    verified = false
                )
            }
            delay(460)
            val menuObs = observeMultiWindow(service, forceRefresh = true)
            rootNow = menuObs.first
            elsNow = menuObs.third
            targetItem = fallbackQueries.firstNotNullOfOrNull { q ->
                groundingEngine.findTargetElement(elsNow, q)
            }
        }

        if (targetItem == null) {
            return TaskActionResult(
                success = false,
                message = "Opened Chrome's 3-dot menu, but '$itemQuery' was not visible. Inspect current elements.",
                currentStateSummary = groundingEngine.formatElementsSummary(elsNow, rootNow),
                verified = false
            )
        }

        val beforeAction = ScreenSignatureCalculator.computeCombinedSignature(observeMultiWindow(service).second)
        if (!mutateUi("click-chrome-menu:$itemQuery") { service.performClickAtRectAndAwait(targetItem.bounds) }) {
            return TaskActionResult(
                success = false,
                message = "Could not tap Chrome '$itemQuery'.",
                currentStateSummary = groundingEngine.formatElementsSummary(elsNow, rootNow),
                verified = false
            )
        }
        delay(650)
        val (finalRoot, finalRoots, finalEls) = observeMultiWindow(service, forceRefresh = true)
        val afterAction = ScreenSignatureCalculator.computeCombinedSignature(finalRoots)
        val isChromePkg = finalRoot?.packageName?.toString()?.contains("chrome", ignoreCase = true) == true
        val verified = isChromePkg && (!afterAction.isEquivalentTo(beforeAction) || verifyOpened(finalEls)) && verifyOpened(finalEls)
        return TaskActionResult(
            success = verified,
            message = if (verified) successMsg else failMsg,
            currentStateSummary = groundingEngine.formatElementsSummary(finalEls, finalRoot),
            verified = verified
        )
    }

    private fun isBrowserOverflowMenu(target: UiElementInfo?): Boolean {
        if (target == null) return false
        val text = target.primaryLabel.lowercase(Locale.ROOT)
        val vid = target.viewId.lowercase(Locale.ROOT)
        val desc = target.contentDescription.lowercase(Locale.ROOT)
        return desc.contains("more options") ||
               desc.contains("customize and control") ||
               text.contains("more options") ||
               vid.contains("menu_button") ||
               vid.contains("more_menu") ||
               vid.contains("overflow")
    }
}
