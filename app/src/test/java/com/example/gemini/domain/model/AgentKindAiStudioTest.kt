package com.example.gemini.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentKindAiStudioTest {

    @Test
    fun switcherOptionsContainsAiStudioWithExpectedTitle() {
        val options = AgentKind.switcherOptions(AgentKind.AGY)
        assertTrue("Expected AI_STUDIO in switcherOptions()", options.contains(AgentKind.AI_STUDIO))
        assertEquals("AI Studio", AgentKind.AI_STUDIO.tierTitle)
    }

    @Test
    fun aiStudioAppearsAfterZcodeInSwitcherOrder() {
        val options = AgentKind.switcherOptions(AgentKind.AGY)
        val zcodeIndex = options.indexOf(AgentKind.ZCODE)
        val aiStudioIndex = options.indexOf(AgentKind.AI_STUDIO)
        assertTrue(zcodeIndex >= 0 && aiStudioIndex == zcodeIndex + 1)
    }
}
