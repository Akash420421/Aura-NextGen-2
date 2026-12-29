package com.example.gemini.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentKindSwitcherTest {

    @Test
    fun fromStoredName_rejectsRemovedSearchAndAiStudio() {
        assertNull(AgentKind.fromStoredName("SEARCH"))
        assertNull(AgentKind.fromStoredName("search"))
        assertNull(AgentKind.fromStoredName("AI_STUDIO"))
        assertNull(AgentKind.fromStoredName("aistudio"))
        assertNull(AgentKind.fromStoredName(""))
        assertEquals(AgentKind.AGY, AgentKind.fromStoredName("AGY"))
    }

    @Test
    fun switcherOptions_hidesUncheckedAgents() {
        val enabled = setOf(AgentKind.AGY, AgentKind.CODEX)
        val options = AgentKind.switcherOptions(
            current = AgentKind.AGY,
            showLegacy = false,
            enabled = enabled
        )
        assertEquals(listOf(AgentKind.AGY, AgentKind.CODEX), options)
        assertFalse(AgentKind.OPENCODE in options)
        assertFalse(AgentKind.DSH in options)
        assertFalse(AgentKind.ZCODE in options)
        assertFalse(AgentKind.API_KEY in options)
        assertFalse(AgentKind.CLAUDE in options)
    }

    @Test
    fun switcherOptions_allEnabled_returnsPreferredOrder() {
        val enabled = AgentKind.entries.toSet()
        val options = AgentKind.switcherOptions(
            current = AgentKind.AGY,
            showLegacy = false,
            enabled = enabled
        )
        assertEquals(
            listOf(
                AgentKind.AGY, AgentKind.CODEX, AgentKind.OPENCODE,
                AgentKind.FREEBUFF, AgentKind.QWEN, AgentKind.KILO, AgentKind.GOOSE,
                AgentKind.DSH, AgentKind.API_KEY
            ),
            options
        )
        assertTrue(options.all { it != AgentKind.CLAUDE && it != AgentKind.ZCODE })
    }

    @Test
    fun switcherOptions_nullOrEmptyEnabled_fallsBackToAllVisible() {
        val options = AgentKind.switcherOptions(
            current = AgentKind.AGY,
            showLegacy = false,
            enabled = emptySet()
        )
        assertEquals(9, options.size)
    }
}
