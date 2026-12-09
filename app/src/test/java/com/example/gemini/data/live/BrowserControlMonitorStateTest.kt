package com.example.gemini.data.live

import com.example.gemini.domain.model.ChatMessage
import com.example.gemini.domain.model.ChoiceOption
import com.example.gemini.domain.model.ChoiceQuestion
import com.example.gemini.domain.model.ChoiceQuestionnaire
import com.example.gemini.domain.model.MessageRole
import com.example.gemini.domain.model.ToolCall
import com.example.gemini.domain.model.ToolType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserControlMonitorStateTest {

    @Test
    fun `throttles tool milestones and immediately surfaces pending questions and errors`() {
        val monitor = BrowserControlMonitorState(baselineMessageCount = 1, minMilestoneIntervalMs = 3_500L)
        val userMsg = ChatMessage(id = "u1", conversationId = "bc1", role = MessageRole.USER, content = "DU SOL login karo")

        val step1Tool = ToolCall(
            id = "t1",
            name = "browser_open_url",
            toolType = ToolType.MCP,
            command = "https://sol.du.ac.in",
            status = "RUNNING"
        )
        val assistantMsg1 = ChatMessage(
            id = "a1",
            conversationId = "bc1",
            role = MessageRole.ASSISTANT,
            content = "",
            toolCalls = listOf(step1Tool)
        )

        // First milestone at t = 4000ms emits ToolProgress
        val ev1 = monitor.evaluate(listOf(userMsg, assistantMsg1), isStreaming = true, nowMs = 4_000L)
        assertEquals(1, ev1.size)
        assertTrue(ev1[0] is BrowserControlMonitorState.MilestoneUpdate.ToolProgress)

        // Too soon (t = 5000ms) -> rapid intermediate click is throttled
        val step2Tool = ToolCall(
            id = "t2",
            name = "browser_form_input",
            toolType = ToolType.MCP,
            command = "ref_5",
            status = "RUNNING"
        )
        val evThrottled = monitor.evaluate(
            listOf(userMsg, assistantMsg1.copy(toolCalls = listOf(step1Tool, step2Tool))),
            isStreaming = true,
            nowMs = 5_000L
        )
        assertTrue(evThrottled.isEmpty())

        // After interval (t = 8000ms) -> new step milestone emits cleanly
        val ev2 = monitor.evaluate(
            listOf(userMsg, assistantMsg1.copy(toolCalls = listOf(step1Tool, step2Tool))),
            isStreaming = true,
            nowMs = 8_000L
        )
        assertEquals(1, ev2.size)
        assertTrue(ev2[0] is BrowserControlMonitorState.MilestoneUpdate.ToolProgress)

        // Pending CAPTCHA / submit confirmation questionnaire bypasses throttle immediately
        val qTool = ToolCall(
            id = "t3",
            name = "AskUserQuestion",
            toolType = ToolType.MCP,
            command = "Final Submit",
            status = "WAITING",
            questionnaire = ChoiceQuestionnaire(
                title = "Confirm Submit",
                questions = listOf(
                    ChoiceQuestion(
                        id = "1",
                        prompt = "CAPTCHA check: submit DU SOL login?",
                        options = listOf(ChoiceOption(label = "Yes, Submit"), ChoiceOption(label = "Wait"))
                    )
                )
            )
        )
        val evQuestion = monitor.evaluate(
            listOf(userMsg, assistantMsg1.copy(toolCalls = listOf(step1Tool, step2Tool, qTool))),
            isStreaming = false,
            nowMs = 8_100L
        )
        assertTrue(evQuestion.any { it is BrowserControlMonitorState.MilestoneUpdate.QuestionPending })
    }
}
