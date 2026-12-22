package com.example.gemini.data.agent.aistudio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AiStudioPageScriptTest {

    @Test
    fun parseModelsJsonParsesValidArray() {
        val models = AiStudioPageScript.parseModelsJson(
            """[{"id":"gemini-helium","label":"Gemini Helium (default)"}]"""
        )
        assertEquals(1, models.size)
        assertEquals("gemini-helium", models[0].id)
        assertEquals("Gemini Helium (default)", models[0].label)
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
        assertNull(delta?.error)
    }

    @Test
    fun mapDeltaPayloadParsesErrorEvent() {
        val delta = AiStudioPageScript.mapDeltaPayload(
            """{"text":"","done":true,"error":"The task was canceled."}"""
        )
        assertNotNull(delta)
        assertTrue(delta?.done == true)
        assertEquals("The task was canceled.", delta?.error)
    }

    @Test
    fun mapDeltaPayloadReturnsNullForInvalidPayload() {
        assertNull(AiStudioPageScript.mapDeltaPayload(""))
        assertNull(AiStudioPageScript.mapDeltaPayload("{bad"))
        assertNull(AiStudioPageScript.mapDeltaPayload("[]"))
    }

    @Test
    fun parseEventBatchReadsDeltasAndErrors() {
        val raw = "[\"{\\\"text\\\":\\\"Hi\\\",\\\"done\\\":false}\",\"{\\\"text\\\":\\\"\\\",\\\"done\\\":true,\\\"error\\\":\\\"Canceled\\\"}\"]"
        val events = AiStudioPageScript.parseEventBatch(raw)
        assertEquals(2, events.size)
        assertEquals("Hi", events[0].text)
        assertEquals("Canceled", events[1].error)
        assertTrue(events[1].done)
    }

    @Test
    fun sendScriptTargetsContentEditableBuildComposer() {
        val js = AiStudioPageScript.sendScript("hello \"world\"\nline2")
        assertTrue(js.contains("prompt-textarea"))
        assertTrue(js.contains("contenteditable"))
        assertTrue(js.contains("execCommand"))
        assertTrue(js.contains("hello \\\"world\\\"\\nline2"))
        assertTrue(js.contains("__auraAiStudioCaptureArm"))
    }

    @Test
    fun submitScriptClicksEnabledSendButton() {
        val js = AiStudioPageScript.submitScript()
        assertTrue(js.contains("button.send-button"))
        assertTrue(js.contains("button.build-button"))
        assertTrue(js.contains("aria-disabled"))
    }

    @Test
    fun captureScriptHooksAuraBridgeErrorAndMutationObserver() {
        val js = AiStudioPageScript.captureScript()
        assertTrue(js.contains("MutationObserver"))
        assertTrue(js.contains("__auraBridge"))
        assertTrue(js.contains("onDelta"))
        assertTrue(js.contains("onDone"))
        assertTrue(js.contains("onError"))
        assertTrue(js.contains("ms-chat-turn-error"))
        assertTrue(js.contains("ms-console-assistant-response"))
        assertTrue(js.contains("__auraAiStudioCaptureArm"))
    }

    @Test
    fun importScriptsUseLandingAttachmentMenuAndGitHubTile() {
        val open = AiStudioPageScript.openImportMenuScript()
        assertTrue(open.contains("add-menu-trigger"))
        assertTrue(open.contains("Add attachment"))
        val click = AiStudioPageScript.clickImportFromGitHubScript()
        assertTrue(click.contains("data-import-id=\"github\""))
        assertTrue(click.contains("Import from GitHub"))
    }

    @Test
    fun staticModelsUseCurrentAiStudioNameList() {
        val ids = AiStudioPageScript.staticModels.map { it.id }
        assertEquals("gemini-helium", ids.first())
        assertEquals("gemini-neon", ids[1])
        assertTrue(ids.contains("gemini-3.5-flash-lite"))
        assertFalse(ids.any { it.contains("gemini-2.5") || it == "gemini-3-flash" })
    }

    @Test
    fun modelsAndSetModelAndPlanScriptsAreSelfContained() {
        assertTrue(AiStudioPageScript.modelsScript().contains("JSON.stringify"))
        assertTrue(AiStudioPageScript.modelsScript().contains("model-name-text"))
        assertTrue(AiStudioPageScript.setModelScript("gemini-helium").contains("gemini-helium"))
        assertTrue(AiStudioPageScript.readPlanScript().contains("JSON.stringify"))
    }

    @Test
    fun parseScriptResultReadsPendingAndBusyFlags() {
        val pending = AiStudioPageScript.parseScriptResult("""{"ok":false,"pending":true,"error":"wait"}""")
        assertFalse(pending.ok)
        assertTrue(pending.pending)
        assertEquals("wait", pending.error)
        val busy = AiStudioPageScript.parseScriptResult("""{"ok":false,"busy":true}""")
        assertTrue(busy.busy)
    }
}
