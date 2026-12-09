package com.example.gemini.ui.browser

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FloatingBrowserStateTest {

    @After
    fun tearDown() {
        FloatingBrowserState.resetForTest()
    }

    @Test
    fun `window mode lifecycle transitions cleanly and enforces exclusive WebView host`() {
        FloatingBrowserState.resetForTest()
        assertEquals(FloatingBrowserState.Mode.HIDDEN, FloatingBrowserState.state.value.mode)
        assertFalse(FloatingBrowserState.isShowingTabInFloatingWindow("tab1", "tab1"))

        FloatingBrowserState.openFloating("tab1", autoOpenedByAgent = true)
        assertEquals(FloatingBrowserState.Mode.FLOATING_EXPANDED, FloatingBrowserState.state.value.mode)
        assertTrue(FloatingBrowserState.isShowingTabInFloatingWindow("tab1", "tab1"))
        assertFalse(FloatingBrowserState.isShowingTabInFloatingWindow("tab2", "tab1"))

        FloatingBrowserState.minimize()
        assertEquals(FloatingBrowserState.Mode.FLOATING_MINIMIZED, FloatingBrowserState.state.value.mode)
        assertFalse(FloatingBrowserState.isShowingTabInFloatingWindow("tab1", "tab1"))

        FloatingBrowserState.restoreFromMinimized()
        assertEquals(FloatingBrowserState.Mode.FLOATING_EXPANDED, FloatingBrowserState.state.value.mode)
        assertTrue(FloatingBrowserState.isShowingTabInFloatingWindow("tab1", "tab1"))

        FloatingBrowserState.close()
        assertEquals(FloatingBrowserState.Mode.HIDDEN, FloatingBrowserState.state.value.mode)
    }

    @Test
    fun `clamps floating window size and drag bounds safely`() {
        FloatingBrowserState.resetForTest()
        FloatingBrowserState.updateNormalizedSize(widthFraction = 0.10f, heightFraction = 0.99f)
        val clampedSize = FloatingBrowserState.state.value
        assertEquals(FloatingBrowserState.MIN_WIDTH_FRACTION, clampedSize.widthFraction, 0.001f)
        assertEquals(FloatingBrowserState.MAX_HEIGHT_FRACTION, clampedSize.heightFraction, 0.001f)

        FloatingBrowserState.updateNormalizedOffset(xFraction = 0.95f, yFraction = -0.2f)
        val clampedPos = FloatingBrowserState.state.value
        assertTrue(clampedPos.xFraction + clampedPos.widthFraction <= 1.001f)
        assertEquals(0f, clampedPos.yFraction, 0.001f)
    }

    @Test
    fun `applyWindowAction and auto reveal honor explicit and background flags`() {
        FloatingBrowserState.resetForTest()
        var currentMode = "CHAT"

        // Agent opens URL from Chat -> automatically reveals Floating Window
        FloatingBrowserState.maybeRevealForAgentAction(
            displayArg = "",
            tabId = "tabA",
            currentViewMode = currentMode,
            isBrowserInteractionTool = true,
            onEnterFullscreen = { currentMode = "BROWSER" },
            onLeaveFullscreenToChat = { currentMode = "CHAT" }
        )
        assertEquals(FloatingBrowserState.Mode.FLOATING_EXPANDED, FloatingBrowserState.state.value.mode)
        assertEquals("tabA", FloatingBrowserState.state.value.tabId)

        // Explicit close followed by background action must keep window closed
        FloatingBrowserState.close()
        FloatingBrowserState.maybeRevealForAgentAction(
            displayArg = "background",
            tabId = "tabA",
            currentViewMode = currentMode,
            isBrowserInteractionTool = true,
            onEnterFullscreen = { currentMode = "BROWSER" },
            onLeaveFullscreenToChat = { currentMode = "CHAT" }
        )
        assertEquals(FloatingBrowserState.Mode.HIDDEN, FloatingBrowserState.state.value.mode)

        // Explicit browser_window open_fullscreen transitions cleanly & clears floating host
        val fullMsg = FloatingBrowserState.applyWindowAction(
            action = "open_fullscreen",
            tabId = "tabA",
            currentViewMode = currentMode,
            onEnterFullscreen = { currentMode = "BROWSER" },
            onLeaveFullscreenToChat = { currentMode = "CHAT" }
        )
        assertEquals("BROWSER", currentMode)
        assertEquals(FloatingBrowserState.Mode.HIDDEN, FloatingBrowserState.state.value.mode)
        assertTrue(fullMsg.contains("fullscreen"))

        // Explicit open_floating returns to Chat behind clean floating popup
        FloatingBrowserState.applyWindowAction(
            action = "open_floating",
            tabId = "tabA",
            currentViewMode = currentMode,
            onEnterFullscreen = { currentMode = "BROWSER" },
            onLeaveFullscreenToChat = { currentMode = "CHAT" }
        )
        assertEquals("CHAT", currentMode)
        assertEquals(FloatingBrowserState.Mode.FLOATING_EXPANDED, FloatingBrowserState.state.value.mode)
    }
}
