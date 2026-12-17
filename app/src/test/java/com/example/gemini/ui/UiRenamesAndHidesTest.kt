package com.example.gemini.ui

import com.example.gemini.data.homescreen.HomeAction
import com.example.gemini.domain.model.AgentKind
import com.example.gemini.ui.components.label
import com.example.gemini.ui.dsh.DshSettingsPage
import com.example.gemini.ui.settings.SettingsSection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UiRenamesAndHidesTest {

    @Test
    fun `Open Aura IDE naming replaces DeepSeek Harness across tier, label and settings`() {
        assertEquals("Open Aura IDE", AgentKind.DSH.tierTitle)
        assertEquals("Add your API key and build amazing tools", AgentKind.DSH.tierSubtitle)
        assertEquals("Open Aura IDE", AgentKind.DSH.label())
        assertEquals("Open Aura IDE", SettingsSection.DSH.title)
        assertEquals("Open Aura IDE", SettingsSection.DSH_PAGE.title)
        assertFalse(DshSettingsPage.SERVER.subtitle.contains("DeepSeek", ignoreCase = true))
        assertFalse(DshSettingsPage.MCP.subtitle.contains("DeepSeek", ignoreCase = true))
    }

    @Test
    fun `Voice calls home action is hidden across all agent selections`() {
        assertFalse(HomeAction.VOICE_CALL.availableFor(emptySet()))
        assertFalse(HomeAction.VOICE_CALL.availableFor(AgentKind.entries))
        assertTrue(HomeAction.NEW_DSH.availableFor(setOf(AgentKind.DSH)))
        assertEquals("Open Aura IDE chat", HomeAction.NEW_DSH.label)
    }
}
