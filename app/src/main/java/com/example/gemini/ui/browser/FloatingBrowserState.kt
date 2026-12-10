package com.example.gemini.ui.browser

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Shared coordinator for the clean Floating "Small Window" browser overlay.
 *
 * Keeps a single source of truth so [BrowserScreen] and [FloatingBrowserOverlay] never both
 * try to host the same `WebView` instance at the same time (zero reload on expand/collapse).
 */
object FloatingBrowserState {

    enum class Mode {
        HIDDEN,
        FLOATING_EXPANDED,
        FLOATING_MINIMIZED
    }

    data class UiState(
        val mode: Mode = Mode.HIDDEN,
        val tabId: String? = null,
        val widthFraction: Float = 0.78f,
        val heightFraction: Float = 0.40f,
        val xFraction: Float = 0.11f,
        val yFraction: Float = 0.42f,
        val bubbleXFraction: Float = 0.84f,
        val bubbleYFraction: Float = 0.72f,
        val autoOpenedByAgent: Boolean = false
    )

    const val MIN_WIDTH_FRACTION = 0.46f
    const val MAX_WIDTH_FRACTION = 0.95f
    const val MIN_HEIGHT_FRACTION = 0.25f
    const val MAX_HEIGHT_FRACTION = 0.78f

    @Volatile
    var autoOpenOnAgentActivity: Boolean = true

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    fun openFloating(tabId: String? = null, autoOpenedByAgent: Boolean = false) {
        if (!autoOpenedByAgent) {
            com.example.gemini.ui.browser.mcp.BrowserAgentIndicator.clearAll()
        }
        _state.update { cur ->
            cur.copy(
                mode = Mode.FLOATING_EXPANDED,
                tabId = tabId?.takeIf { it.isNotBlank() } ?: cur.tabId,
                autoOpenedByAgent = autoOpenedByAgent
            )
        }
    }

    fun minimize() {
        _state.update { cur ->
            if (cur.mode == Mode.HIDDEN) cur else cur.copy(mode = Mode.FLOATING_MINIMIZED)
        }
    }

    fun restoreFromMinimized() {
        _state.update { cur ->
            if (cur.mode == Mode.FLOATING_MINIMIZED) cur.copy(mode = Mode.FLOATING_EXPANDED) else cur
        }
    }

    fun close() {
        _state.update { cur ->
            cur.copy(
                mode = Mode.HIDDEN,
                autoOpenedByAgent = false
            )
        }
    }

    fun onEnteredFullScreenBrowser() {
        _state.update { cur ->
            if (cur.mode != Mode.HIDDEN) {
                cur.copy(mode = Mode.HIDDEN, autoOpenedByAgent = false)
            } else {
                cur
            }
        }
    }

    fun updateNormalizedOffset(xFraction: Float, yFraction: Float) {
        _state.update { cur ->
            cur.copy(
                xFraction = xFraction.coerceIn(0f, (1f - cur.widthFraction).coerceAtLeast(0f)),
                yFraction = yFraction.coerceIn(0f, (1f - cur.heightFraction).coerceAtLeast(0f))
            )
        }
    }

    fun updateBubbleOffset(
        xFraction: Float,
        yFraction: Float,
        bubbleWidthFraction: Float,
        bubbleHeightFraction: Float
    ) {
        _state.update { cur ->
            val maxX = (1f - bubbleWidthFraction).coerceAtLeast(0f)
            val maxY = (1f - bubbleHeightFraction).coerceAtLeast(0f)
            cur.copy(
                bubbleXFraction = xFraction.coerceIn(0f, maxX),
                bubbleYFraction = yFraction.coerceIn(0f, maxY)
            )
        }
    }

    fun updateNormalizedSize(widthFraction: Float, heightFraction: Float) {
        _state.update { cur ->
            val w = widthFraction.coerceIn(MIN_WIDTH_FRACTION, MAX_WIDTH_FRACTION)
            val h = heightFraction.coerceIn(MIN_HEIGHT_FRACTION, MAX_HEIGHT_FRACTION)
            cur.copy(
                widthFraction = w,
                heightFraction = h,
                xFraction = cur.xFraction.coerceIn(0f, (1f - w).coerceAtLeast(0f)),
                yFraction = cur.yFraction.coerceIn(0f, (1f - h).coerceAtLeast(0f))
            )
        }
    }

    fun resetForTest() {
        _state.value = UiState()
        autoOpenOnAgentActivity = true
    }

    /**
     * True while the floating popup window is actively hosting [candidateTabId]'s live WebView.
     * [BrowserScreen] checks this so it detaches/yields the Android View cleanly during popup view.
     */
    fun isShowingTabInFloatingWindow(candidateTabId: String, activeTabId: String?): Boolean {
        val s = _state.value
        if (s.mode != Mode.FLOATING_EXPANDED) return false
        val effectiveTarget = s.tabId ?: activeTabId
        return effectiveTarget == candidateTabId
    }

    /**
     * Executes explicit window visibility commands (`browser_window`) cleanly across
     * `open_floating`, `open_fullscreen`, `minimize`, `close`, and `status`.
     */
    fun applyWindowAction(
        action: String,
        tabId: String?,
        currentViewMode: String,
        onEnterFullscreen: () -> Unit,
        onLeaveFullscreenToChat: () -> Unit
    ): String {
        val normalized = action.trim().lowercase().ifBlank { "status" }
        return when (normalized) {
            "open_floating", "floating", "window", "popup", "show" -> {
                if (currentViewMode.equals("BROWSER", ignoreCase = true)) {
                    onLeaveFullscreenToChat()
                }
                openFloating(tabId = tabId, autoOpenedByAgent = false)
                "Browser window is now open in floating small-window mode${tabId?.let { " (tab $it)" }.orEmpty()}."
            }
            "open_fullscreen", "fullscreen", "full_screen", "full" -> {
                onEnteredFullScreenBrowser()
                onEnterFullscreen()
                "Switched to fullscreen in-app browser${tabId?.let { " (tab $it)" }.orEmpty()}."
            }
            "minimize", "collapse" -> {
                if (_state.value.mode == Mode.HIDDEN) {
                    openFloating(tabId = tabId, autoOpenedByAgent = false)
                }
                minimize()
                "Minimized floating browser window to corner bubble."
            }
            "close", "hide", "dismiss" -> {
                close()
                "Closed floating browser window (tabs remain active in background)."
            }
            "status" -> {
                val cur = _state.value
                val effective = when {
                    currentViewMode.equals("BROWSER", ignoreCase = true) -> "FULLSCREEN"
                    else -> cur.mode.name
                }
                "Browser window mode: $effective (tab=${cur.tabId ?: "active"})."
            }
            else -> "Unknown browser window action '$action'. Use open_floating, open_fullscreen, minimize, close, or status."
        }
    }

    /**
     * Automatically surfaces the live tab inside the clean Floating Window when a Chat/Voice
     * agent interacts with a page from outside the full-screen Browser view.
     */
    fun maybeRevealForAgentAction(
        displayArg: String,
        tabId: String,
        currentViewMode: String,
        isBrowserInteractionTool: Boolean,
        onEnterFullscreen: () -> Unit,
        onLeaveFullscreenToChat: () -> Unit
    ) {
        val display = displayArg.trim().lowercase()
        when (display) {
            "background", "hidden", "silent" -> return
            "fullscreen", "full_screen" -> {
                onEnteredFullScreenBrowser()
                onEnterFullscreen()
                return
            }
            "floating", "window" -> {
                if (currentViewMode.equals("BROWSER", ignoreCase = true)) {
                    onLeaveFullscreenToChat()
                }
                openFloating(tabId = tabId, autoOpenedByAgent = false)
                return
            }
        }
        if (!isBrowserInteractionTool) return
        if (currentViewMode.equals("BROWSER", ignoreCase = true)) return
        if (!autoOpenOnAgentActivity) return
        if (_state.value.mode == Mode.HIDDEN) {
            openFloating(tabId = tabId, autoOpenedByAgent = true)
        }
    }
}
