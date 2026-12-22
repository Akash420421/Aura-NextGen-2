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
        assertEquals("Gemini Helium", models[0].label)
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

    @Test
    fun mapDeltaPayloadParsesThoughtUpdates() {
        val delta = AiStudioPageScript.mapDeltaPayload(
            """{"text":"","done":false,"thought":"Created index.html\nUpdated styles.css","thoughtDone":true}"""
        )
        assertNotNull(delta)
        assertEquals("Created index.html\nUpdated styles.css", delta?.thought)
        assertTrue(delta?.thoughtDone == true)
        assertFalse(delta?.done == true)
    }

    @Test
    fun captureScriptIncludesThoughtHookAndCommentSanitizer() {
        val js = AiStudioPageScript.captureScript()
        assertTrue(js.contains("onThought"))
        assertTrue(js.contains("readNodeThought"))
        assertTrue(js.contains("sanitizeThoughtLine"))
        assertTrue(js.contains("ms-thought-chunk"))
    }

    @Test
    fun sanitizePlanAndParsePlanJsonDropEmptyGoogleAccountPlaceholder() {
        assertNull(AiStudioPageScript.sanitizePlan("Google Account: ()"))
        assertNull(AiStudioPageScript.sanitizePlan("Google Account:"))
        assertNull(AiStudioPageScript.parsePlanJson("""{"plan":"Google Account: ()"}"""))
        assertEquals(
            "user@example.com · PRO TRIAL",
            AiStudioPageScript.parsePlanJson("""{"plan":"Google Account: () · user@example.com · PRO TRIAL"}""")
        )
    }

    @Test
    fun setModeScriptMapsBuildToDefaultAndSupportsPlan() {
        val buildJs = AiStudioPageScript.setModeScript("build")
        assertTrue(buildJs.contains("\"default\""))
        assertFalse(buildJs.contains("Max mode is locked"))
        val planJs = AiStudioPageScript.setModeScript("plan")
        assertTrue(planJs.contains("\"plan\""))
    }

    @Test
    fun parseGitHubReposVersionsInstructionsIntegrationsAndZipMeta() {
        val (needsAuth, repos) = AiStudioPageScript.parseGitHubReposJson(
            """{"ok":true,"needsAuth":false,"repos":[{"name":"Akash/site","branch":"main","index":0}]}"""
        )
        assertFalse(needsAuth)
        assertEquals(1, repos.size)
        assertEquals("Akash/site", repos[0].name)
        assertEquals("main", repos[0].branch)

        val versions = AiStudioPageScript.parseVersionsJson(
            """{"ok":true,"items":[{"label":"v2","subtitle":"2m ago","index":0}]}"""
        )
        assertEquals(1, versions.size)
        assertEquals("v2", versions[0].label)

        val instr = AiStudioPageScript.parseInstructionsJson("""{"ok":true,"text":"Use clean responsive CSS"}""")
        assertEquals("Use clean responsive CSS", instr)

        val integrations = AiStudioPageScript.parseIntegrationsJson(
            """{"ok":true,"items":[{"name":"Google Drive","description":"Files","connected":true,"index":0}]}"""
        )
        assertEquals(1, integrations.size)
        assertTrue(integrations[0].connected)

        val meta = AiStudioPageScript.parseZipMetaJson(
            """{"status":"ready","fileName":"my-site.zip","size":1024,"url":"","error":""}"""
        )
        assertEquals("ready", meta.status)
        assertEquals("my-site.zip", meta.fileName)
        assertEquals(1024, meta.size)
    }

    @Test
    fun attachFileAndZipExportScriptsContainRequiredHooks() {
        val attachJs = AiStudioPageScript.attachFileScript("design.png", "image/png", "YWJj")
        assertTrue(attachJs.contains("DataTransfer"))
        assertTrue(attachJs.contains("design.png"))
        assertTrue(attachJs.contains("input[type=\"file\"]"))

        val armJs = AiStudioPageScript.armZipExportScript()
        assertTrue(armJs.contains("URL.createObjectURL"))
        assertTrue(armJs.contains("FileReader"))
        assertTrue(armJs.contains("__auraZipExport"))
    }

    @Test
    fun phase3And4ScriptsGuardCodeTabOverlayZipAndAcceptMatching() {
        val attachJs = AiStudioPageScript.attachFileScript("style.css", "text/css", "Ym9keXt9")
        assertTrue(attachJs.contains("matchesAccept"))
        assertTrue(attachJs.contains("getAttribute('accept')"))

        val tabJs = AiStudioPageScript.openProjectTabScript("code")
        assertTrue(tabJs.contains("txt === target || aria === target"))
        assertTrue(tabJs.contains("import|copy|download|export|github"))

        val exportJs = AiStudioPageScript.clickExportZipScript()
        assertTrue(exportJs.contains(".cdk-overlay-pane [role=\"menuitem\"]"))
        assertTrue(exportJs.contains("export-menu-button"))
        assertTrue(exportJs.contains("openedMenu: true"))
        assertTrue(exportJs.contains("ms-console-assistant-response"))

        val panelJs = AiStudioPageScript.openSettingsPanelScript("instructions")
        assertTrue(panelJs.contains("ms-sliding-right-panel-dialog"))
        assertTrue(panelJs.contains("View or modify system instructions"))

        val intJs = AiStudioPageScript.readIntegrationsScript()
        assertTrue(intJs.contains("ms-integration-card"))

        val capJs = AiStudioPageScript.captureScript()
        assertTrue(capJs.contains("activity-summary-toggle"))
        assertTrue(capJs.contains("ms-activity-trace-list"))
        assertTrue(capJs.contains("formatBubbleMarkdown"))

        val reposJs = AiStudioPageScript.readGitHubReposScript("")
        assertTrue(reposJs.contains("github-import-dialog-panel"))
        assertTrue(reposJs.contains(".repo-item"))
        assertTrue(reposJs.contains(".repo-name"))

        val modeJs = AiStudioPageScript.setModeScript("plan")
        assertTrue(modeJs.contains("mode-selector-button"))
        assertTrue(modeJs.contains("mode-stop"))

        val planJs = AiStudioPageScript.readPlanScript()
        assertTrue(planJs.contains(".account-switcher-text"))
        assertTrue(planJs.contains(".navbar-badge"))
        assertTrue(planJs.contains(".using-key-badge"))
    }
}
