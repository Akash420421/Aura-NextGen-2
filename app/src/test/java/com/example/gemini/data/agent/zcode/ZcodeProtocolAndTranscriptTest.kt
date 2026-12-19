package com.example.gemini.data.agent.zcode

import com.example.gemini.domain.model.MessageRole
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ZcodeProtocolAndTranscriptTest {

    @Test
    fun `splitModelRef parses provider and model cleanly`() {
        assertEquals(
            "account:zai-individual-coding-plan" to "GLM-5.4",
            ZcodePreferences.splitModelRef("account:zai-individual-coding-plan/GLM-5.4")
        )
        assertEquals(
            "openrouter" to "anthropic/claude-sonnet-4",
            ZcodePreferences.splitModelRef("openrouter/anthropic/claude-sonnet-4")
        )
        assertNull(ZcodePreferences.splitModelRef(""))
        assertNull(ZcodePreferences.splitModelRef("no-slash"))
        assertNull(ZcodePreferences.splitModelRef("/leading-slash"))
        assertNull(ZcodePreferences.splitModelRef("trailing-slash/"))
    }

    @Test
    fun `defaultFallbackCatalog models have valid composite refs and prioritize start plan`() {
        val models = ZcodeChatBackend.defaultFallbackCatalog()
        assertTrue(models.isNotEmpty())
        assertTrue(
            "Expected Free Start Plan model first, got ${models.first().id}",
            models.first().id.startsWith("account:zai-start-plan/")
        )
        models.forEach { m ->
            assertNotNull("Expected valid composite id for ${m.id}", ZcodePreferences.splitModelRef(m.id))
        }
    }

    @Test
    fun `applyHistory filters hidden internal messages and keeps assistant tools and usage`() {
        val transcript = ZcodeTranscript("sess-1")
        val history = buildJsonArray {
            add(buildJsonObject {
                put("info", buildJsonObject {
                    put("messageId", "m-hidden")
                    put("role", "user")
                    put("semantics", buildJsonObject { put("uiVisibility", "hidden") })
                })
                put("parts", buildJsonArray {
                    add(buildJsonObject { put("type", "text"); put("text", "internal bootstrap") })
                })
            })
            add(buildJsonObject {
                put("info", buildJsonObject {
                    put("messageId", "u1")
                    put("role", "user")
                    put("time", buildJsonObject { put("created", 1000L) })
                })
                put("parts", buildJsonArray {
                    add(buildJsonObject { put("type", "text"); put("text", "List files") })
                })
            })
            add(buildJsonObject {
                put("info", buildJsonObject {
                    put("messageId", "a1")
                    put("role", "assistant")
                    put("parentMessageId", "u1")
                    put("finish", "stop")
                    put("model", buildJsonObject {
                        put("providerId", "account:zai-individual-coding-plan")
                        put("modelId", "GLM-5.4")
                    })
                    put("time", buildJsonObject { put("created", 1100L); put("completed", 1500L) })
                    put("tokens", buildJsonObject {
                        put("input", 100L)
                        put("output", 50L)
                    })
                })
                put("parts", buildJsonArray {
                    add(buildJsonObject { put("type", "reasoning"); put("text", "Checking cwd...") })
                    add(buildJsonObject { put("type", "text"); put("text", "Found README.md") })
                })
            })
        }

        transcript.applyHistory(history)
        assertFalse(transcript.isStreaming)
        val msgs = transcript.toChatMessages("sess-1")
        assertEquals(2, msgs.size)
        assertEquals(MessageRole.USER, msgs[0].role)
        assertEquals("List files", msgs[0].content)
        assertEquals(MessageRole.ASSISTANT, msgs[1].role)
        assertEquals("Found README.md", msgs[1].content)
        assertEquals("Checking cwd...", msgs[1].thoughtText)
        assertEquals(150, msgs[1].tokenUsage?.totalTokens)
    }

    @Test
    fun `applyEvent handles live streaming tool updates and turn completion`() {
        val transcript = ZcodeTranscript("sess-2")
        transcript.addOptimisticUserPrompt("Run tests")
        assertTrue(transcript.isStreaming)

        assertTrue(transcript.applyEvent(buildJsonObject {
            put("type", "turn.started")
            put("turnId", "t1")
            put("timestamp", 2000L)
            put("payload", buildJsonObject { put("input", "Run tests") })
        }))
        assertTrue(transcript.applyEvent(buildJsonObject {
            put("type", "model.streaming")
            put("turnId", "t1")
            put("payload", buildJsonObject {
                put("kind", "reasoning_delta")
                put("delta", "Running suite")
            })
        }))
        assertTrue(transcript.applyEvent(buildJsonObject {
            put("type", "model.streaming")
            put("turnId", "t1")
            put("payload", buildJsonObject {
                put("kind", "tool_call")
                put("toolCallId", "call-1")
                put("toolName", "bash")
                put("input", buildJsonObject { put("command", "./gradlew test") })
            })
        }))
        assertTrue(transcript.applyEvent(buildJsonObject {
            put("type", "tool.updated")
            put("turnId", "t1")
            put("payload", buildJsonObject {
                put("kind", "result")
                put("toolCallId", "call-1")
                put("toolName", "bash")
                put("result", buildJsonObject {
                    put("success", true)
                    put("content", "BUILD SUCCESSFUL")
                })
            })
        }))
        assertTrue(transcript.applyEvent(buildJsonObject {
            put("type", "turn.completed")
            put("turnId", "t1")
            put("payload", buildJsonObject {
                put("resultType", "completed")
                put("response", "All unit tests passed.")
                put("duration", 420L)
            })
        }))

        assertFalse(transcript.isStreaming)
        val msgs = transcript.toChatMessages("sess-2")
        assertEquals(2, msgs.size)
        assertEquals("Run tests", msgs[0].content)
        assertEquals("All unit tests passed.", msgs[1].content)
        assertEquals("Running suite", msgs[1].thoughtText)
        assertEquals(1, msgs[1].toolCalls.size)
        assertEquals("SUCCESS", msgs[1].toolCalls[0].status)
        assertEquals("./gradlew test", msgs[1].toolCalls[0].command)
    }

    @Test
    fun `turn failed extracts real message from structured error object`() {
        val transcript = ZcodeTranscript("sess-err")
        transcript.addOptimisticUserPrompt("hi")

        assertTrue(transcript.applyEvent(buildJsonObject {
            put("type", "turn.failed")
            put("turnId", "t-err")
            put("timestamp", 3000L)
            put("payload", buildJsonObject {
                put("turnPhase", "model_creation")
                put("error", buildJsonObject {
                    put("type", "unknown_error")
                    put("code", "CONFIGURATION_ERROR")
                    put("message", "Select a model before continuing")
                    put("detail", "Model creation failed")
                    put("underlyingErrorMessage", "Select a model before continuing")
                })
            })
        }))

        assertFalse(transcript.isStreaming)
        val msgs = transcript.toChatMessages("sess-err")
        assertTrue(msgs.any { it.content.contains("Select a model before continuing (Model creation failed)") })
    }

    @Test
    fun `tool updated extracts structured error object`() {
        val transcript = ZcodeTranscript("sess-tool-err")
        assertTrue(transcript.applyEvent(buildJsonObject {
            put("type", "tool.updated")
            put("turnId", "t1")
            put("payload", buildJsonObject {
                put("kind", "result")
                put("toolCallId", "c1")
                put("toolName", "bash")
                put("result", buildJsonObject {
                    put("success", false)
                    put("error", buildJsonObject {
                        put("code", "EACCES")
                        put("message", "Permission denied")
                    })
                })
            })
        }))
        val msgs = transcript.toChatMessages("sess-tool-err")
        assertEquals("FAILED", msgs.single().toolCalls.single().status)
        assertEquals("Permission denied", msgs.single().toolCalls.single().output)
    }
}
