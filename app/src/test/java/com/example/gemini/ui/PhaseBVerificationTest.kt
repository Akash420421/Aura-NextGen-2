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
import com.example.gemini.ui.chat.StepGroups
import com.example.gemini.ui.components.MarkdownBlock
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
    fun `step groups unify bash, file reads and turn thought into one group while preserving pending approvals`() {
        StepGroups.clearAll()
        val msg = ChatMessage(
            id = "m1",
            conversationId = "c1",
            role = MessageRole.ASSISTANT,
            content = "",
            createdAt = 1000L
        )
        val thought = ChatFeedItem.AssistantBlock(
            messageId = "m1", blockIndex = 0, isFirst = true, isLast = false,
            block = MarkdownBlock.AgentThought(thought = "Checking project structure", durationMs = 4200L, isStreaming = false)
        )
        val b1 = ChatFeedItem.AssistantBlock(
            messageId = "m1", blockIndex = 1, isFirst = false, isLast = false,
            block = MarkdownBlock.AgentTool(ToolCall(id = "t1", name = "bash", command = "ls", status = "COMPLETED", toolType = ToolType.BASH))
        )
        val readTool = ChatFeedItem.AssistantBlock(
            messageId = "m1", blockIndex = 2, isFirst = false, isLast = false,
            block = MarkdownBlock.AgentTool(ToolCall(id = "t2", name = "view_file", command = "Main.kt", status = "COMPLETED", toolType = ToolType.VIEW_FILE))
        )
        val b2 = ChatFeedItem.AssistantBlock(
            messageId = "m1", blockIndex = 3, isFirst = false, isLast = false,
            block = MarkdownBlock.AgentTool(ToolCall(id = "t3", name = "bash", command = "pwd", status = "COMPLETED", toolType = ToolType.BASH))
        )
        val pendingTool = ChatFeedItem.AssistantBlock(
            messageId = "m1", blockIndex = 4, isFirst = false, isLast = true,
            block = MarkdownBlock.AgentTool(ToolCall(id = "t4", name = "bash", command = "rm -rf build", status = "PENDING_APPROVAL", toolType = ToolType.BASH))
        )

        val grouped = StepGroups.apply(
            items = listOf(thought, b1, readTool, b2, pendingTool),
            enabled = true,
            minSteps = 2,
            expandedKeys = emptySet(),
            messages = listOf(msg)
        )
        assertEquals(2, grouped.size)
        val group = grouped[0] as ChatFeedItem.StepGroup
        assertEquals(3, group.steps.size)
        assertEquals(thought, group.thought)
        assertEquals(pendingTool, grouped[1])
    }
}
