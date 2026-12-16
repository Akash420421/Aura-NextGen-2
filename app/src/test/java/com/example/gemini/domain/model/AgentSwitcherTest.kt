package com.example.gemini.domain.model

import com.example.gemini.data.agent.AgentPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentSwitcherTest {
    @Test
    fun switcherOptionsAlwaysIncludeDshAndExcludeLegacyByDefault() {
        val options = AgentKind.switcherOptions(current = AgentKind.AGY, showLegacy = false)
        assertTrue(AgentKind.AGY in options)
        assertTrue(AgentKind.CODEX in options)
        assertTrue(AgentKind.OPENCODE in options)
        assertTrue(AgentKind.DSH in options)
        assertTrue(AgentKind.API_KEY in options)
        assertFalse(AgentKind.CLAUDE in options)
        assertEquals(AgentKind.entries.filter { !it.isLegacy }.toSet(), options.toSet())
    }

    @Test
    fun switcherOptionsIncludeLegacyWhenSelectedOrAllowed() {
        val withCurrentLegacy = AgentKind.switcherOptions(current = AgentKind.CLAUDE, showLegacy = false)
        assertTrue(AgentKind.CLAUDE in withCurrentLegacy)
        val withLegacyEnabled = AgentKind.switcherOptions(current = AgentKind.AGY, showLegacy = true)
        assertEquals(AgentKind.entries.toSet(), withLegacyEnabled.toSet())
    }

    @Test
    fun bridgeFlagsLeaveDshLazyWithoutRestartRequired() {
        val before = setOf(AgentKind.AGY, AgentKind.API_KEY)
        val afterAddingDsh = before + AgentKind.DSH
        assertEquals(AgentPreferences.bridgeFlags(before), AgentPreferences.bridgeFlags(afterAddingDsh))
        assertFalse(AgentPreferences.bridgeFlags(before).contains("--no-dsh"))
    }
}
