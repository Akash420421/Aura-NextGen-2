package com.example.gemini.data.agent.apikey

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectApiSseParserTest {

    @Test
    fun parsesOpenAiReasoningContentUsageAndDone() {
        val rDelta = DirectApiSseParser.parseOpenAiSseData(
            """{"id":"c1","model":"deepseek-reasoner","choices":[{"index":0,"delta":{"reasoning_content":"Think step 1"}}]}"""
        )
        assertNotNull(rDelta)
        assertEquals("Think step 1", rDelta!!.reasoningDelta)
        assertEquals("deepseek-reasoner", rDelta.reportedModel)

        val cDelta = DirectApiSseParser.parseOpenAiSseData(
            """{"choices":[{"index":0,"delta":{"content":"Final answer"}}],"usage":{"prompt_tokens":15,"completion_tokens":7,"total_tokens":22,"prompt_tokens_details":{"cached_tokens":5}}}"""
        )
        assertNotNull(cDelta)
        assertEquals("Final answer", cDelta!!.contentDelta)
        assertEquals(15, cDelta.usage?.promptTokens)
        assertEquals(7, cDelta.usage?.outputTokens)
        assertEquals(22, cDelta.usage?.totalTokens)
        assertEquals(5, cDelta.usage?.cachedTokens)

        val done = DirectApiSseParser.parseOpenAiSseData("[DONE]")
        assertNotNull(done)
        assertTrue(done!!.done)
    }

    @Test
    fun parsesAnthropicThinkingTextAndUsageEvents() {
        val start = DirectApiSseParser.parseAnthropicSseEvent(
            "message_start",
            """{"type":"message_start","message":{"model":"claude-sonnet-4-20250514","usage":{"input_tokens":40,"cache_read_input_tokens":10,"cache_creation_input_tokens":5}}}"""
        )
        assertEquals("claude-sonnet-4-20250514", start?.reportedModel)
        assertEquals(40, start?.usage?.promptTokens)
        assertEquals(10, start?.usage?.cachedTokens)
        assertEquals(5, start?.usage?.cacheCreationTokens)

        val thinking = DirectApiSseParser.parseAnthropicSseEvent(
            "content_block_delta",
            """{"type":"content_block_delta","delta":{"type":"thinking_delta","thinking":"Analyzing..."}}"""
        )
        assertEquals("Analyzing...", thinking?.reasoningDelta)

        val text = DirectApiSseParser.parseAnthropicSseEvent(
            "content_block_delta",
            """{"type":"content_block_delta","delta":{"type":"text_delta","text":"Hello"}}"""
        )
        assertEquals("Hello", text?.contentDelta)

        val stop = DirectApiSseParser.parseAnthropicSseEvent("message_stop", "")
        assertTrue(stop!!.done)
    }

    @Test
    fun parsesModelsCatalogAndNormalizesBaseUrls() {
        val openAiJson = """{"object":"list","data":[{"id":"gpt-4o"},{"id":"grok-3"},{"id":"gpt-4o"}]}"""
        assertEquals(
            listOf("gpt-4o", "grok-3"),
            DirectApiSseParser.parseModelsCatalog(openAiJson, ApiDialect.OPENAI_COMPAT)
        )

        val geminiJson = """{"models":[{"name":"models/gemini-2.5-pro"},{"name":"models/gemini-2.5-flash"}]}"""
        assertEquals(
            listOf("gemini-2.5-pro", "gemini-2.5-flash"),
            DirectApiSseParser.parseModelsCatalog(geminiJson, ApiDialect.OPENAI_COMPAT)
        )

        assertEquals("https://api.openai.com/v1", DirectApiPresets.normalizeBaseUrl("https://api.openai.com/v1/chat/completions/"))
        assertEquals("https://api.anthropic.com/v1", DirectApiPresets.normalizeBaseUrl("https://api.anthropic.com/v1/messages"))
        assertEquals("xai" to "grok-3", DirectApiPresets.parseFullModelId(DirectApiPresets.makeFullModelId("xai", "grok-3")))
    }

    @Test
    fun errorCardFlagsAuthErrorsWithApiKeySettingsAction() {
        val msg = DirectApiSseParser.extractHttpErrorMessage(401, """{"error":{"message":"Incorrect API key provided","type":"invalid_request_error"}}""")
        assertEquals("Incorrect API key provided", msg)

        val card = DirectApiSseParser.buildStructuredErrorBlock("OpenAI", 401, msg)
        assertTrue(card.contains("API Key Rejected"))
        assertTrue(card.contains("api_key_settings"))

        val historyCleaned = DirectApiSseParser.stripAssistantMetaForHistory(
            "<!-- thought -->\nSecret thought\n<!-- /thought -->\n\nVisible reply\n\n$card"
        )
        assertFalse(historyCleaned.contains("Secret thought"))
        assertFalse(historyCleaned.contains("API Key Rejected"))
        assertEquals("Visible reply", historyCleaned)
    }
}
