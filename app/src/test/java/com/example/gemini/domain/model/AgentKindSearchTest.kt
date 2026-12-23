package com.example.gemini.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentKindSearchTest {

    @Test
    fun switcherOptions_containsSearchInsteadOfAiStudio() {
        val options = AgentKind.switcherOptions(AgentKind.AGY)
        assertTrue(options.contains(AgentKind.SEARCH))
        assertEquals("Search", AgentKind.SEARCH.tierTitle)
    }

    @Test
    fun fromStoredName_migratesLegacyAiStudioToSearch() {
        assertEquals(AgentKind.SEARCH, AgentKind.fromStoredName("AI_STUDIO"))
        assertEquals(AgentKind.SEARCH, AgentKind.fromStoredName("ai_studio"))
        assertEquals(AgentKind.SEARCH, AgentKind.fromStoredName("aistudio"))
        assertEquals(AgentKind.SEARCH, AgentKind.fromStoredName("SEARCH"))
        assertEquals(AgentKind.AGY, AgentKind.fromStoredName("AGY"))
        assertFalse(AgentKind.fromStoredName("") != null)
    }
}
