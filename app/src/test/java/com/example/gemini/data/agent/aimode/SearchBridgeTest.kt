package com.example.gemini.data.agent.aimode

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SearchBridgeTest {

    private class FakePrefs : SearchSettingsStore {
        private val _pageUrl = MutableStateFlow(SearchPreferences.DEFAULT_URL)
        override val pageUrl: StateFlow<String> = _pageUrl.asStateFlow()
        private val _selectedModelId = MutableStateFlow(SearchPreferences.DEFAULT_MODEL_ID)
        override val selectedModelId: StateFlow<String> = _selectedModelId.asStateFlow()
        private val _selectedTool = MutableStateFlow(SearchTool.NONE)
        override val selectedTool: StateFlow<SearchTool> = _selectedTool.asStateFlow()
        private val _language = MutableStateFlow("en")
        override val language: StateFlow<String> = _language.asStateFlow()
        private val _region = MutableStateFlow("us")
        override val region: StateFlow<String> = _region.asStateFlow()
        override fun setPageUrl(url: String) { _pageUrl.value = url }
        override fun setSelectedModelId(modelId: String) { _selectedModelId.value = modelId }
        override fun setSelectedTool(tool: SearchTool) { _selectedTool.value = tool }
        override fun setLanguage(lang: String) { _language.value = lang }
        override fun setRegion(region: String) { _region.value = region }
    }

    private class FakeDriver : SearchPageDriver {
        var tabUrl: String? = null
        var loading = false
        var tabError: String? = null
        var closedTabs = mutableListOf<String>()
        var presentedTabs = mutableListOf<String>()
        var scripts = mutableListOf<String>()
        var evalHandler: (String) -> Result<String> = { Result.success("ok") }

        override fun openHiddenTab(url: String): String {
            if (tabUrl == null) tabUrl = url
            return "tab-1"
        }
        override fun closeTab(tabId: String) { closedTabs.add(tabId); tabUrl = null }
        override fun getTabUrl(tabId: String): String? = if (tabId == "tab-1") tabUrl else null
        override fun isTabLoading(tabId: String): Boolean = loading
        override fun getTabError(tabId: String): String? = tabError
        override fun isGoogleSignInUrl(url: String?): Boolean =
            url?.contains("accounts.google.", ignoreCase = true) == true
        override fun navigateTab(tabId: String, url: String): Boolean {
            tabUrl = url
            return true
        }
        override fun presentTab(tabId: String): Boolean {
            presentedTabs.add(tabId)
            return true
        }
        override suspend fun evaluateJs(tabId: String, script: String): Result<String> {
            scripts.add(script)
            return evalHandler(script)
        }
    }

    @Test
    fun ensurePage_detectsSignInCaptchaAndTimeoutFallback() = runTest {
        val scope = TestScope(UnconfinedTestDispatcher(testScheduler))
        val driver = FakeDriver()
        val bridge = SearchBridge(scope.backgroundScope, FakePrefs(), driver)

        driver.loading = true
        driver.tabUrl = "https://accounts.google.com/ServiceLogin"
        assertFalse(bridge.ensurePage())
        assertEquals(SearchStatus.NEEDS_SIGNIN, bridge.state.value.status)

        driver.tabUrl = "https://www.google.com/sorry/index?continue=x"
        assertFalse(bridge.ensurePage())
        assertEquals(SearchStatus.NEEDS_VERIFY, bridge.state.value.status)

        // Timeout fallback must stay NEEDS_SIGNIN when stuck on accounts.google.com
        driver.tabUrl = "https://accounts.google.com/signin/v2"
        driver.loading = true
        assertFalse(bridge.ensurePage())
        assertEquals(SearchStatus.NEEDS_SIGNIN, bridge.state.value.status)
    }

    @Test
    fun send_recordsBaselineBeforeCapture_andReappliesNonDefaultModel() = runTest {
        val scope = TestScope(UnconfinedTestDispatcher(testScheduler))
        val prefs = FakePrefs().apply { setSelectedModelId("neon") }
        val driver = FakeDriver().apply {
            loading = false
            tabUrl = SearchPreferences.DEFAULT_URL
            evalHandler = { script ->
                when {
                    script.contains("window.__auraSearchEvents = []") -> Result.success("""{"ok":true,"baselineTurns":1,"prevLastText":"OLD TURN"}""")
                    script.contains("setModelScript") || script.contains("Model not available") -> Result.success("""{"ok":true}""")
                    script.contains("aria-label=\"Send\"") -> Result.success("""{"ok":true}""")
                    script.contains("captureAliveScript") || script.contains("st.armed) ? '1' : '0'") -> Result.success("1")
                    script.contains("q.splice") -> Result.success("""[{"type":"delta","text":"Hi","replace":true},{"type":"done"}]""")
                    else -> Result.success("ok")
                }
            }
        }
        val bridge = SearchBridge(scope.backgroundScope, prefs, driver)
        assertTrue(bridge.ensurePage())
        driver.scripts.clear()

        bridge.send("hello")
        advanceTimeBy(1500L)
        runCurrent()

        val sendIdx = driver.scripts.indexOfFirst { it.contains("baselineTurns") && it.contains("textarea.ITIRGe") }
        val capIdx = driver.scripts.indexOfFirst { it.contains("MutationObserver") }
        val subIdx = driver.scripts.indexOfFirst { it.contains("button[aria-label=\"Send\"]") }
        val modelIdx = driver.scripts.indexOfFirst { it.contains("Model not available") }

        assertTrue("Expected model apply before send", modelIdx >= 0 && modelIdx < sendIdx)
        assertTrue("Expected sendScript before captureScript", sendIdx >= 0 && capIdx > sendIdx)
        assertTrue("Expected captureScript before submitScript", subIdx > capIdx)

        bridge.dispose()
        assertEquals(listOf("tab-1"), driver.closedTabs)
    }

    @Test
    fun pollForEvents_recoversWhenCaptureLostAfterNavigation() = runTest {
        val scope = TestScope(UnconfinedTestDispatcher(testScheduler))
        val driver = FakeDriver().apply {
            loading = false
            tabUrl = SearchPreferences.DEFAULT_URL
            var aliveCalls = 0
            evalHandler = { script ->
                when {
                    script.contains("window.__auraSearchEvents = []") -> Result.success("""{"ok":true,"baselineTurns":1,"prevLastText":"OLD TURN"}""")
                    script.contains("aria-label=\"Send\"") -> Result.success("""{"ok":true}""")
                    script.contains("st.armed) ? '1' : '0'") -> {
                        aliveCalls++
                        Result.success(if (aliveCalls <= 2) "0" else "1")
                    }
                    script.contains("q.splice") -> {
                        if (aliveCalls >= 3) Result.success("""[{"type":"done"}]""") else Result.success("[]")
                    }
                    else -> Result.success("ok")
                }
            }
        }
        val bridge = SearchBridge(scope.backgroundScope, FakePrefs(), driver)
        assertTrue(bridge.ensurePage())
        driver.scripts.clear()

        bridge.send("nav reload")
        advanceTimeBy(5000L)
        runCurrent()

        assertTrue(driver.scripts.any { it.contains("baselineTurns: 1") && it.contains("OLD TURN") })
    }
}
