package com.example.gemini.data.agent.aistudio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AiStudioPageScriptTest {

    @Test
    fun parseModelsJsonParsesValidArray() {
        val models = AiStudioPageScript.parseModelsJson(
            """[{"id":"gemini-2.5-pro","label":"Gemini 2.5 Pro"}]"""
        )
        assertEquals(1, models.size)
        assertEquals("gemini-2.5-pro", models[0].id)
        assertEquals("Gemini 2.5 Pro", models[0].label)
    }

    @Test
    fun parseModelsJsonReturnsEmptyForBlankOrGarbage() {
        assertTrue(AiStudioPageScript.parseModelsJson("").isEmpty())
        assertTrue(AiStudioPageScript.parseModelsJson("   ").isEmpty())
        assertTrue(AiStudioPageScript.parseModelsJson("not json").isEmpty())
        assertTrue(AiStudioPageScript.parseModelsJson("{}").isEmpty())
    }

    @Test
    fun mapDeltaPayloadParsesTextAndDoneFlag() {
        val delta = AiStudioPageScript.mapDeltaPayload("""{"text":"hi","done":false}""")
        assertNotNull(delta)
        assertEquals("hi", delta?.text)
        assertEquals(false, delta?.done)
    }

    @Test
    fun mapDeltaPayloadReturnsNullForInvalidPayload() {
        assertNull(AiStudioPageScript.mapDeltaPayload(""))
        assertNull(AiStudioPageScript.mapDeltaPayload("{bad"))
        assertNull(AiStudioPageScript.mapDeltaPayload("[]"))
    }

    @Test
    fun sendScriptEscapesUserTextAndDispatchesEvents() {
        val js = AiStudioPageScript.sendScript("hello \"world\"\nline2")
        assertTrue(js.contains("input"))
        assertTrue(js.contains("keydown"))
        assertTrue(js.contains("hello \\\"world\\\"\\nline2"))
    }

    @Test
    fun captureScriptHooksAuraBridgeAndMutationObserver() {
        val js = AiStudioPageScript.captureScript()
        assertTrue(js.contains("MutationObserver"))
        assertTrue(js.contains("__auraBridge"))
        assertTrue(js.contains("onDelta"))
        assertTrue(js.contains("onDone"))
    }

    @Test
    fun modelsAndSetModelAndPlanScriptsAreSelfContained() {
        assertTrue(AiStudioPageScript.modelsScript().contains("JSON.stringify"))
        assertTrue(AiStudioPageScript.setModelScript("gemini-2.5-flash").contains("gemini-2.5-flash"))
        assertTrue(AiStudioPageScript.readPlanScript().contains("JSON.stringify"))
    }
}
