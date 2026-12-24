package com.example.gemini.data.agent.aimode

import com.example.gemini.domain.model.AgentKind
import com.example.gemini.domain.model.MessageRole
import com.example.gemini.domain.model.ToolType
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

@OptIn(ExperimentalCoroutinesApi::class)
class SearchChatBackendTest {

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
        override fun setPageUrl(url: String) {
            val norm = SearchPreferences.normalizeUrl(url)
            if (SearchPreferences.isValidGoogleSearchUrl(norm)) _pageUrl.value = norm
        }
        override fun setSelectedModelId(modelId: String) { _selectedModelId.value = modelId }
        override fun setSelectedTool(tool: SearchTool) { _selectedTool.value = tool }
        override fun setLanguage(lang: String) { _language.value = lang }
        override fun setRegion(region: String) { _region.value = region }
    }

    private class FakeSearchClient(initial: SearchBridgeState) : SearchClient {
        val mutableState = MutableStateFlow(initial)
        override val state: StateFlow<SearchBridgeState> = mutableState.asStateFlow()
        val deltaFlow = MutableSharedFlow<SearchDelta>(extraBufferCapacity = 16)
        override val deltas: SharedFlow<SearchDelta> = deltaFlow.asSharedFlow()
        val thoughtFlow = MutableSharedFlow<SearchThoughtUpdate>(extraBufferCapacity = 16)
        override val thoughts: SharedFlow<SearchThoughtUpdate> = thoughtFlow.asSharedFlow()
        val sourceFlow = MutableSharedFlow<SearchSourcesEvent>(extraBufferCapacity = 16)
        override val sources: SharedFlow<SearchSourcesEvent> = sourceFlow.asSharedFlow()
        val imageFlow = MutableSharedFlow<SearchImagesEvent>(extraBufferCapacity = 16)
        override val images: SharedFlow<SearchImagesEvent> = imageFlow.asSharedFlow()
        val doneFlow = MutableSharedFlow<Long>(extraBufferCapacity = 8)
        override val done: SharedFlow<Long> = doneFlow.asSharedFlow()
        val sent = mutableListOf<String>()
        var cancelled = 0
        var disposed = false
        var openedUrl: String? = null
        var nextTurnId = 0L

        override suspend fun ensurePage(url: String?): Boolean = true
        override fun send(text: String, onTurnId: (Long) -> Unit): Long {
            sent.add(text)
            nextTurnId++
            onTurnId(nextTurnId)
            return nextTurnId
        }
        override suspend fun cancelActiveTurn() { cancelled++ }
        override suspend fun newThread(): Boolean = true
        override suspend fun refreshModels(): List<SearchModel> = mutableState.value.models
        override suspend fun setModel(modelId: String): Boolean = true
        override suspend fun setTool(tool: SearchTool): Boolean = true
        override fun openInBrowser(url: String?) { openedUrl = url }
        override fun signOut() {}
        override fun clearTurnError() { mutableState.value = mutableState.value.copy(turnError = null) }
        override fun dispose() { disposed = true }
    }

    @Test
    fun sendMessage_streamsDeltaReplaceThoughtsSourcesImagesAndCompletes() = runTest {
        val scope = TestScope(UnconfinedTestDispatcher(testScheduler))
        val client = FakeSearchClient(SearchBridgeState(status = SearchStatus.READY))
        val backend = SearchChatBackend(client, FakePrefs(), scope.backgroundScope)

        assertEquals(AgentKind.SEARCH, backend.kind)
        backend.sendMessage("latest android release")
        assertEquals(listOf("latest android release"), client.sent)
        assertTrue(backend.isStreaming.value)

        client.thoughtFlow.tryEmit(SearchThoughtUpdate("Searching sources...", done = false, turnId = 1L))
        client.sourceFlow.tryEmit(SearchSourcesEvent(listOf(SearchSource("Android", "https://developer.android.com")), turnId = 1L))
        client.imageFlow.tryEmit(SearchImagesEvent(listOf(SearchImage("https://example.com/a.png", "Android art")), turnId = 1L))
        client.deltaFlow.tryEmit(SearchDelta("Android 16 ", done = false, replace = false, turnId = 1L))
        client.deltaFlow.tryEmit(SearchDelta("is out.", done = false, replace = false, turnId = 1L))
        client.deltaFlow.tryEmit(SearchDelta("Android 16 is officially released.", done = false, replace = true, turnId = 1L))
        client.doneFlow.tryEmit(1L)

        assertEquals(2, backend.messages.value.size)
        assertEquals(MessageRole.USER, backend.messages.value[0].role)
        val assistant = backend.messages.value[1]
        assertEquals("Android 16 is officially released.\n\n![Android art](https://example.com/a.png)", assistant.content)
        assertEquals("Searching sources...", assistant.thoughtText)
        assertEquals(1, assistant.attachments.size)
        assertFalse(assistant.isStreaming)
        assertFalse(backend.isStreaming.value)
        assertEquals(ToolType.SEARCH_WEB, assistant.toolCalls.first().toolType)
        assertTrue(assistant.toolCalls.first().output.contains("developer.android.com"))
    }

    @Test
    fun createImagesTurn_rendersMarkdownImageAndKeepsQueryLabelForSources() = runTest {
        val scope = TestScope(UnconfinedTestDispatcher(testScheduler))
        val client = FakeSearchClient(SearchBridgeState(status = SearchStatus.READY))
        val prefs = FakePrefs().apply { setSelectedTool(SearchTool.CREATE_IMAGES) }
        val backend = SearchChatBackend(client, prefs, scope.backgroundScope)

        backend.sendMessage("draw a sunset over mountains")
        client.sourceFlow.tryEmit(SearchSourcesEvent(listOf(SearchSource("Example", "https://example.com/page")), turnId = 1L))
        client.imageFlow.tryEmit(SearchImagesEvent(listOf(SearchImage("https://example.com/sunset.png", "Sunset")), turnId = 1L))
        client.doneFlow.tryEmit(1L)

        val assistant = backend.messages.value[1]
        assertEquals("![Sunset](https://example.com/sunset.png)", assistant.content)
        assertEquals(2, assistant.toolCalls.size)
        val imageTool = assistant.toolCalls.first { it.toolType == ToolType.GENERATE_IMAGE }
        assertEquals(1, imageTool.images.size)
        val sourceTool = assistant.toolCalls.first { it.toolType == ToolType.SEARCH_WEB }
        assertEquals("draw a sunset over mountains", sourceTool.command)
        assertTrue(sourceTool.output.contains("https://example.com/page"))
        assertFalse(assistant.isStreaming)
    }

    @Test
    fun needsSignInAndVerify_surfaceErrorWithoutSending() = runTest {
        val scope = TestScope(UnconfinedTestDispatcher(testScheduler))
        val verifyClient = FakeSearchClient(SearchBridgeState(status = SearchStatus.NEEDS_VERIFY, error = "CAPTCHA required"))
        val verifyBackend = SearchChatBackend(verifyClient, FakePrefs(), scope.backgroundScope)
        verifyBackend.sendMessage("hi")
        assertTrue(verifyClient.sent.isEmpty())
        assertEquals(1, verifyBackend.messages.value.size)
        assertFalse(verifyBackend.isStreaming.value)
        assertTrue(verifyBackend.conversationError.value?.contains("CAPTCHA") == true)

        val signInClient = FakeSearchClient(SearchBridgeState(status = SearchStatus.NEEDS_SIGNIN, error = "Sign in required"))
        val signInBackend = SearchChatBackend(signInClient, FakePrefs(), scope.backgroundScope)
        signInBackend.sendMessage("hello")
        assertTrue(signInClient.sent.isEmpty())
        assertTrue(signInBackend.conversationError.value?.contains("Sign in") == true)
    }

    @Test
    fun stopStreaming_andOverlappingSend_ignoreStaleDone() = runTest {
        val scope = TestScope(UnconfinedTestDispatcher(testScheduler))
        val client = FakeSearchClient(SearchBridgeState(status = SearchStatus.READY))
        val backend = SearchChatBackend(client, FakePrefs(), scope.backgroundScope)

        backend.sendMessage("first")
        backend.sendMessage("second")
        assertEquals(4, backend.messages.value.size)
        assertFalse(backend.messages.value[1].isStreaming)
        assertEquals("TERMINATED", backend.messages.value[1].toolCalls.first().status)
        assertTrue(backend.messages.value[3].isStreaming)

        // Stale events from turn 1 must NOT affect turn 2
        client.thoughtFlow.tryEmit(SearchThoughtUpdate("Stale thought", done = false, turnId = 1L))
        client.sourceFlow.tryEmit(SearchSourcesEvent(listOf(SearchSource("Stale", "https://stale.example")), turnId = 1L))
        client.imageFlow.tryEmit(SearchImagesEvent(listOf(SearchImage("https://stale.example/i.png", "Stale")), turnId = 1L))
        client.doneFlow.tryEmit(1L)
        assertTrue(backend.isStreaming.value)
        assertTrue(backend.messages.value[3].attachments.isEmpty())
        assertTrue(backend.messages.value[3].toolCalls.first().output.isEmpty())

        client.deltaFlow.tryEmit(SearchDelta("Fresh reply", done = false, replace = true, turnId = 2L))
        backend.stopStreaming()
        assertFalse(backend.isStreaming.value)
        assertEquals(1, client.cancelled)
        assertEquals("TERMINATED", backend.messages.value[3].toolCalls.first().status)
    }

    @Test
    fun loadMessages_honorsId_setPageUrlValidates_andMigratesLegacyFile() = runTest {
        val tmpDir = Files.createTempDirectory("search_backend_test").toFile()
        try {
            val legacy = File(tmpDir, "aistudio_chat.json")
            legacy.writeText(
                """{"conversation":{"id":"aistudio-main","title":"Old AI Studio","modelId":"hydrogen","sessionId":"aistudio-main","agent":"AI_STUDIO"},"messages":[{"id":"m1","conversationId":"aistudio-main","role":"USER","content":"Saved question"}]}"""
            )
            val target = File(tmpDir, "search_chat.json")
            val scope = TestScope(UnconfinedTestDispatcher(testScheduler))
            val client = FakeSearchClient(SearchBridgeState(status = SearchStatus.READY))
            val prefs = FakePrefs()
            val backend = SearchChatBackend(client, prefs, scope.backgroundScope, storageFile = target)

            assertTrue(target.exists())
            assertEquals(1, backend.loadMessages(SearchChatBackend.CONVERSATION_ID).size)
            assertEquals("Saved question", backend.loadMessages(SearchChatBackend.CONVERSATION_ID)[0].content)
            assertTrue(backend.loadMessages("other-id").isEmpty())

            backend.setPageUrl("https://evil.com/?q=google.com")
            assertEquals(SearchPreferences.DEFAULT_URL, prefs.pageUrl.value)
            assertTrue(backend.conversationError.value?.contains("valid Google Search URL") == true)

            backend.openInBrowser("https://www.google.co.in/search?udm=50")
            assertEquals("https://www.google.co.in/search?udm=50", client.openedUrl)

            backend.startNewChat()
            assertTrue(backend.messages.value.isEmpty())
            backend.dispose()
            assertTrue(client.disposed)
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
