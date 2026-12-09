package com.example.gemini.ui

import com.example.gemini.data.agent.apikey.ApiDialect
import com.example.gemini.data.agent.apikey.ModelsDevCatalogParser
import com.example.gemini.domain.model.AgentKind
import com.example.gemini.domain.model.ChatMessage
import com.example.gemini.domain.model.Conversation
import com.example.gemini.domain.model.MessageRole
import com.example.gemini.domain.model.ToolCall
import com.example.gemini.domain.model.ToolType
import com.example.gemini.ui.chat.ChatFeedItem
import com.example.gemini.ui.chat.InternalChatFilter
import com.example.gemini.ui.chat.MarkdownBlock
import com.example.gemini.ui.chat.StepGroups
import com.example.gemini.ui.settings.SettingsNavBackStack
import com.example.gemini.ui.settings.SettingsSection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhaseBVerificationTest {

    @Test
    fun `models dev catalog parser handles nested object and compact formats with search filter`() {
        val raw = """
            {
              "anthropic": {
                "id": "anthropic",
                "name": "Anthropic",
                "api": "https://api.anthropic.com/v1",
                "models": {
                  "claude-sonnet-4-20250514": {},
                  "claude-3-5-haiku-latest": {}
                }
              },
              "deepseek": {
                "id": "deepseek",
                "name": "DeepSeek",
                "api": "https://api.deepseek.com",
                "models": ["deepseek-chat", "deepseek-reasoner"]
              }
            }
        """.trimIndent()

        val parsed = ModelsDevCatalogParser.parse(raw)
        assertEquals(2, parsed.size)
        val anthropic = parsed.first { it.id == "anthropic" }
        val deepseek = parsed.first { it.id == "deepseek" }
        assertEquals(ApiDialect.ANTHROPIC, anthropic.dialect)
        assertEquals(ApiDialect.OPENAI_COMPAT, deepseek.dialect)
        assertTrue("claude-sonnet-4-20250514" in anthropic.models)

        val filtered = ModelsDevCatalogParser.filter(parsed, "reasoner")
        assertEquals(listOf("deepseek"), filtered.map { it.id })
    }

    @Test
    fun `internal chat filter hides automated skill bootstrap and Jarvis internal chats`() {
        val bootstrap = Conversation(
            id = "conv-1",
            title = "Adding Two New Skills",
            agent = AgentKind.CLAUDE,
            createdAt = 1000L,
            updatedAt = 1000L
        )
        val normal = Conversation(
            id = "conv-2",
            title = "Fix Gradle build",
            agent = AgentKind.CLAUDE,
            createdAt = 1000L,
            updatedAt = 1000L
        )

        assertTrue(InternalChatFilter.shouldHideFromMainHistory(bootstrap, emptySet(), "all", emptySet()))
        assertFalse(InternalChatFilter.shouldHideFromMainHistory(normal, emptySet(), "all", emptySet()))
    }

    @Test
    fun `settings backstack returns to dynamic caller instead of static parent`() {
        val nav = SettingsNavBackStack(SettingsSection.CLAUDE_PAGE)
        nav.push(SettingsSection.GLOBAL_CONTEXT)
        assertEquals(SettingsSection.GLOBAL_CONTEXT, nav.current)

        assertTrue(nav.pop())
        assertEquals(SettingsSection.CLAUDE_PAGE, nav.current)
        assertTrue(nav.pop())
        assertEquals(SettingsSection.CLAUDE, nav.current)
        assertTrue(nav.pop())
        assertEquals(SettingsSection.MAIN, nav.current)

        var dismissed = false
        nav.popOrDismiss { dismissed = true }
        assertTrue(dismissed)
    }

    @Test
    fun `step groups fold consecutive bash commands and preserve pending or file reads standalone`() {
        StepGroups.clearAll()
        val msg = ChatMessage(
            id = "m1",
            conversationId = "c1",
            role = MessageRole.ASSISTANT,
            content = "",
            createdAt = 1000L
        )
        val b1 = ChatFeedItem.AssistantBlock(
            key = "k1", messageId = "m1", isStreaming = false,
            block = MarkdownBlock.AgentTool(ToolCall(id = "t1", name = "bash", command = "ls", status = "COMPLETED", toolType = ToolType.BASH))
        )
        val b2 = ChatFeedItem.AssistantBlock(
            key = "k2", messageId = "m1", isStreaming = false,
            block = MarkdownBlock.AgentTool(ToolCall(id = "t2", name = "bash", command = "pwd", status = "COMPLETED", toolType = ToolType.BASH))
        )
        val readTool = ChatFeedItem.AssistantBlock(
            key = "k3", messageId = "m1", isStreaming = false,
            block = MarkdownBlock.AgentTool(ToolCall(id = "t3", name = "view_file", command = "Main.kt", status = "COMPLETED", toolType = ToolType.VIEW_FILE))
        )

        val grouped = StepGroups.apply(
            items = listOf(b1, b2, readTool),
            enabled = true,
            minSteps = 2,
            expandedKeys = emptySet(),
            messages = listOf(msg)
        )
        assertEquals(2, grouped.size)
        assertTrue(grouped[0] is ChatFeedItem.StepGroup)
        assertEquals(readTool, grouped[1])
    }
}
