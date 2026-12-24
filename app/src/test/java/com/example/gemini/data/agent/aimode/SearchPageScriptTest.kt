package com.example.gemini.data.agent.aimode

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchPageScriptTest {

    @Test
    fun isCaptchaOrSorryUrl_detectsGoogleSorryOnly() {
        assertTrue(SearchPageScript.isCaptchaOrSorryUrl("https://www.google.com/sorry/index?continue=https://www.google.com/search"))
        assertTrue(SearchPageScript.isCaptchaOrSorryUrl("https://google.com/sorry?q=abc"))
        assertFalse(SearchPageScript.isCaptchaOrSorryUrl("https://www.google.com/search?udm=50&hl=en&gl=us"))
        assertFalse(SearchPageScript.isCaptchaOrSorryUrl("https://example.com/sorry/page"))
        assertFalse(SearchPageScript.isCaptchaOrSorryUrl("https://example.com/sorry/index"))
        assertFalse(SearchPageScript.isCaptchaOrSorryUrl(null))
    }

    @Test
    fun isGoogleSearchHost_blocksAttackersAccountsSorryAndNonGoogleTlds() {
        assertTrue(SearchPageScript.isGoogleSearchHost("https://www.google.com/search?udm=50&hl=en&gl=us"))
        assertTrue(SearchPageScript.isGoogleSearchHost("https://www.google.co.in/search?udm=50"))
        assertTrue(SearchPageScript.isGoogleSearchHost("https://google.com/search?udm=50"))
        assertFalse(SearchPageScript.isGoogleSearchHost("https://evil.com/?q=google.com"))
        assertFalse(SearchPageScript.isGoogleSearchHost("https://notgoogle.com/search"))
        assertFalse(SearchPageScript.isGoogleSearchHost("https://google.attacker.com/search"))
        assertFalse(SearchPageScript.isGoogleSearchHost("https://google.xyz/search"))
        assertFalse(SearchPageScript.isGoogleSearchHost("https://accounts.google.com/ServiceLogin"))
        assertFalse(SearchPageScript.isGoogleSearchHost("https://www.google.com/sorry/index"))
        assertFalse(SearchPageScript.isGoogleSearchHost("javascript:alert(1)//google.com"))
        assertFalse(SearchPageScript.isGoogleSearchHost(null))
    }

    @Test
    fun buildSearchUrl_encodesLanguageAndRegion() {
        val url = SearchPreferences.buildSearchUrl("en&x=1", "us east")
        assertTrue(url.contains("hl=en%26x%3D1"))
        assertTrue(url.contains("gl=us+east"))
        assertTrue(SearchPreferences.isValidGoogleSearchUrl(url))
    }

    @Test
    fun parseModelsJson_parsesValidAndIgnoresGarbage() {
        val parsed = SearchPageScript.parseModelsJson("""[{"id":"hydrogen","label":"Hydrogen • Default","subtitle":"All-around"}]""")
        assertEquals(1, parsed.size)
        assertEquals("hydrogen", parsed[0].id)
        assertEquals("Hydrogen • Default", parsed[0].label)
        assertTrue(SearchPageScript.parseModelsJson("").isEmpty())
        assertTrue(SearchPageScript.parseModelsJson("not-json").isEmpty())
    }

    @Test
    fun parseEventBatch_handlesDeltaReplaceThoughtSourcesImagesCaptchaAndDone() {
        val raw = """[
            {"type":"thought","text":"Searching web...","done":false},
            {"type":"delta","text":"Hello ","replace":false},
            {"type":"delta","text":"Revised full answer","replace":true},
            {"type":"sources","items":[{"title":"Example","url":"https://example.com"}]},
            {"type":"images","items":[{"url":"https://example.com/a.png","alt":"Sunset"}]},
            {"type":"error","message":"CAPTCHA required","captcha":true},
            {"type":"done"}
        ]"""
        val events = SearchPageScript.parseEventBatch(raw)
        assertEquals(7, events.size)
        assertTrue(events[0] is SearchBridgeEvent.Thought)
        val d1 = (events[1] as SearchBridgeEvent.Delta).delta
        assertEquals("Hello ", d1.text)
        assertFalse(d1.replace)
        val d2 = (events[2] as SearchBridgeEvent.Delta).delta
        assertEquals("Revised full answer", d2.text)
        assertTrue(d2.replace)
        assertEquals("https://example.com", (events[3] as SearchBridgeEvent.Sources).items[0].url)
        assertEquals("https://example.com/a.png", (events[4] as SearchBridgeEvent.Images).items[0].url)
        assertTrue((events[5] as SearchBridgeEvent.Error).captcha)
        assertTrue(events[6] is SearchBridgeEvent.Done)
    }

    @Test
    fun sendScript_targetsAiModeTextareaEscapesAndGuardsCaptcha() {
        val js = SearchPageScript.sendScript("best \"phones\"\n2026\\test")
        assertTrue(js.contains("textarea.ITIRGe"))
        assertTrue(js.contains("best \\\"phones\\\"\\n2026\\\\test"))
        assertTrue(js.contains("\\/sorry\\/"))
        assertTrue(js.contains("baselineTurns"))
        assertTrue(js.contains("window.__auraSearchEvents = []"))
        assertTrue(js.contains("function isElementVisible(el)"))
        assertTrue(js.contains("if (isElementVisible(stopBtn))"))
        assertFalse(js.contains("if (document.querySelector('button[aria-label=\"Stop\"]'))"))
    }

    @Test
    fun submitScript_choosesVisibleEnabledSendButtonWithEnterFallback() {
        val js = SearchPageScript.submitScript()
        assertTrue(js.contains("document.querySelectorAll('button[aria-label=\"Send\"], button[type=\"submit\"]')"))
        assertTrue(js.contains("isElementVisible(candidate)"))
        assertTrue(js.contains("candidate.getAttribute('aria-disabled') !== 'true'"))
        assertTrue(js.contains("KeyboardEvent('keydown'"))
    }

    @Test
    fun captureScript_handlesRevisedTextAndTreeWalk() {
        val js = SearchPageScript.captureScript()
        assertTrue(js.contains("extractCleanText"))
        assertTrue(js.contains("turns.length > (st.baselineTurns || 0)"))
        assertTrue(js.contains("iframe[src*=\"recaptcha\"]"))
        assertTrue(js.contains("onDelta(delta, replace)"))
        assertTrue(js.contains("isDifferentAfterReload"))
        assertTrue(js.contains("function isElementVisible(el)"))
        assertTrue(js.contains("var isBusy = isElementVisible(stopBtn)"))
        assertTrue(js.contains("unwrapSourceHref"))
        assertTrue(js.contains("aim-aside-initial-corroboration-container"))
        assertTrue(js.contains("querySelectorAll('a[href]')"))
        assertTrue(js.contains("[style*=\"background-image\"]"))
        assertTrue(js.contains("finishingAt"))
        assertFalse(js.contains("href^=\"http\""))
        assertFalse(js.contains("offsetParent"))
    }

    @Test
    fun menuAndControlScripts_skipHiddenElements() {
        assertTrue(SearchPageScript.stopScript().contains("isElementVisible(btn)"))
        assertTrue(SearchPageScript.newThreadScript().contains("findVisible('button[aria-label=\"New thread\"]"))
        assertTrue(SearchPageScript.openToolsMenuScript().contains("findVisible('button[aria-label=\"Add files, tools, and select a model\"]"))
        assertTrue(SearchPageScript.modelsScript().contains("if (!isElementVisible(nodes[i])) continue;"))
        assertTrue(SearchPageScript.setModelScript("neon").contains("if (!isElementVisible(nodes[i])) continue;"))
        assertTrue(SearchPageScript.toggleToolScript(SearchTool.NONE).contains("if (!isElementVisible(chips[c])) continue;"))
        assertTrue(SearchPageScript.toggleToolScript(SearchTool.CREATE_IMAGES).contains("if (!isElementVisible(nodes[i])) continue;"))
    }

    @Test
    fun formatSourcesForToolCard_sanitizesBracketsNewlinesAndParentheses() {
        val out = SearchPageScript.formatSourcesForToolCard(
            listOf(
                SearchSource("Docs [v2]\nGuide", "https://example.com/a_(b)"),
                SearchSource("  ", "https://www.example.org/page")
            )
        )
        assertEquals("[Docs v2 Guide](https://example.com/a_%28b%29)\n[example.org](https://www.example.org/page)", out)
    }

    @Test
    fun toggleToolScript_noneOnlyTargetsKnownToolChips() {
        val js = SearchPageScript.toggleToolScript(SearchTool.NONE)
        assertTrue(js.contains("knownTools"))
        assertTrue(js.contains("create images"))
        assertTrue(js.contains("canvas"))
        assertTrue(js.contains("task agent"))
    }

    @Test
    fun parseSendBaseline_andRearmScript_preservePreSubmitState() {
        val (turns, prev) = SearchPageScript.parseSendBaseline("""{"ok":true,"baselineTurns":2,"prevLastText":"OLD REPLY"}""")
        assertEquals(2, turns)
        assertEquals("OLD REPLY", prev)
        val js = SearchPageScript.rearmCaptureScript(turns, prev)
        assertTrue(js.contains("baselineTurns: 2"))
        assertTrue(js.contains("rearmed: true"))
        assertTrue(js.contains("OLD REPLY"))
    }
}
