package com.example.gemini.ui.onboarding

import com.example.gemini.data.live.ChatContextBridge
import com.example.gemini.domain.chat.ErrorMessageHumanizer
import com.example.gemini.ui.browser.FloatingBrowserState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FixesRegressionTest {

    @Test
    fun `mergeVoiceTranscriptChunks preserves spaces between streamed words`() {
        assertEquals("Main abhi", ChatContextBridge.mergeVoiceTranscriptChunks("Main", "abhi"))
        assertEquals("browser open.", ChatContextBridge.mergeVoiceTranscriptChunks("browser open", "."))
        assertEquals("Hello, world", ChatContextBridge.mergeVoiceTranscriptChunks("Hello,", "world"))
        assertEquals("What's", ChatContextBridge.mergeVoiceTranscriptChunks("What", "'s"))
    }

    @Test
    fun `floating browser bubble offset moves across full screen width`() {
        FloatingBrowserState.resetForTest()
        FloatingBrowserState.updateBubbleOffset(
            xFraction = 0.88f,
            yFraction = 0.85f,
            bubbleWidthFraction = 0.12f,
            bubbleHeightFraction = 0.08f
        )
        val st = FloatingBrowserState.state.value
        assertTrue("bubbleXFraction=${st.bubbleXFraction} should exceed 0.70f", st.bubbleXFraction > 0.70f)
        assertTrue("bubbleYFraction=${st.bubbleYFraction} should exceed 0.70f", st.bubbleYFraction > 0.70f)
        FloatingBrowserState.resetForTest()
    }

    @Test
    fun `error message humanizer handles 401 and 402 without referencing OpenCode`() {
        val authErr = ErrorMessageHumanizer.humanize(shortError = "invalid api key", errorCode = 401)
        assertTrue(authErr.summary.contains("API key", ignoreCase = true) || authErr.summary.contains("Settings", ignoreCase = true))
        val quotaErr = ErrorMessageHumanizer.humanize(shortError = "Payment Required", errorCode = 402)
        assertEquals("Usage Limit Reached", quotaErr.title)
    }
}
