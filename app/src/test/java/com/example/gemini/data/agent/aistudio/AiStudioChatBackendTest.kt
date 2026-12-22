package com.example.gemini.data.agent.aistudio

import com.example.gemini.domain.model.AgentKind
import com.example.gemini.domain.model.MessageRole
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AiStudioChatBackendTest {

    private class FakeSettingsStore(
        initialUrl: String = AiStudioPreferences.DEFAULT_URL,
        initialModel: String = AiStudioPreferences.DEFAULT_MODEL_ID
    ) : AiStudioSettingsStore {
        private val _pageUrl = MutableStateFlow(initialUrl)
        override val pageUrl: StateFlow<String> = _pageUrl.asStateFlow()

        private val _selectedModelId = MutableStateFlow(initialModel)
        override val selectedModelId: StateFlow<String> = _selectedModelId.asStateFlow()

        override fun setPageUrl(url: String) {
            _pageUrl.value = AiStudioPreferences.normalizeUrl(url)
        }

        override fun setSelectedModelId(modelId: String) {
            _selectedModelId.value = modelId.trim()
        }
    }

    private class FakeAiStudioClient(
        initialState: AiStudioBridgeState = AiStudioBridgeState(status = Status.READY)
    ) : AiStudioClient {
        val mutableState = MutableStateFlow(initialState)
        override val state: StateFlow<AiStudioBridgeState> = mutableState.asStateFlow()

        private val _deltas = MutableSharedFlow<String>(extraBufferCapacity = 32)
        override val deltas: SharedFlow<String> = _deltas.asSharedFlow()

        private val _done = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        override val done: SharedFlow<Unit> = _done.asSharedFlow()

        val sentPrompts = mutableListOf<String>()
        var ensureCalls = 0
        var cancelCalls = 0
        var selectedModel: String? = null
        var onSend: ((String) -> Unit)? = null

        suspend fun emitDelta(chunk: String) {
            _deltas.emit(chunk)
        }

        suspend fun emitDone() {
            _done.emit(Unit)
        }

        override suspend fun ensurePage(url: String): Boolean {
            ensureCalls++
            return mutableState.value.status == Status.READY
        }

        override suspend fun navigateTo(url: String): Boolean = ensurePage(url)

        override fun openInBrowser() {}

        override fun send(text: String) {
            sentPrompts.add(text)
            onSend?.invoke(text)
        }

        override fun cancelActiveTurn() {
            cancelCalls++
        }

        override suspend fun refreshModels(): List<AiStudioModel> = mutableState.value.models

        override fun setModel(id: String) {
            selectedModel = id
        }

        override suspend fun refreshPlan(): String? = mutableState.value.plan

        override fun dispose() {}
    }

    @Test
    fun sendMessage_emitsUserMessageAndStreamsAssistantDeltas() = runTest {
        val testScope = TestScope(UnconfinedTestDispatcher(testScheduler))
        val client = FakeAiStudioClient(AiStudioBridgeState(status = Status.READY))
        val prefs = FakeSettingsStore()
        val backend = AiStudioChatBackend(client, prefs, testScope.backgroundScope)

        assertEquals(AgentKind.AI_STUDIO, backend.kind)
        backend.sendMessage("hello")
        client.emitDelta("Hi ")
        client.emitDelta("there")
        client.emitDone()

        assertEquals(listOf("hello"), client.sentPrompts)
        val msgs = backend.messages.value
        assertEquals(2, msgs.size)
        assertEquals(MessageRole.USER, msgs[0].role)
        assertEquals("hello", msgs[0].content)
        assertEquals(MessageRole.ASSISTANT, msgs[1].role)
        assertEquals("Hi there", msgs[1].content)
        assertFalse(msgs[1].isStreaming)
        assertFalse(backend.isStreaming.value)
        assertNull(backend.conversationError.value)
    }

    @Test
    fun sendMessage_whenNeedsSignIn_surfacesErrorWithoutDroppingUserMessage() = runTest {
        val testScope = TestScope(UnconfinedTestDispatcher(testScheduler))
        val client = FakeAiStudioClient(
            AiStudioBridgeState(status = Status.NEEDS_SIGNIN, error = "Google sign-in required")
        )
        val prefs = FakeSettingsStore()
        val backend = AiStudioChatBackend(client, prefs, testScope.backgroundScope)

        backend.sendMessage("important prompt")

        assertTrue(client.sentPrompts.isEmpty())
        assertEquals(1, backend.messages.value.size)
        assertEquals("important prompt", backend.messages.value[0].content)
        assertNotNull(backend.conversationError.value)
        assertTrue(backend.conversationError.value!!.contains("sign-in", ignoreCase = true))
        assertFalse(backend.isStreaming.value)
    }

    @Test
    fun emptyDeltas_doNotCrashOrAppendNoise() = runTest {
        val testScope = TestScope(UnconfinedTestDispatcher(testScheduler))
        val client = FakeAiStudioClient(AiStudioBridgeState(status = Status.READY))
        val prefs = FakeSettingsStore()
        val backend = AiStudioChatBackend(client, prefs, testScope.backgroundScope)

        backend.sendMessage("ping")
        client.emitDelta("")
        client.emitDelta("pong")
        client.emitDelta("")
        client.emitDone()

        assertEquals("pong", backend.messages.value[1].content)
    }

    @Test
    fun retryConnections_reopensPageViaBridge() = runTest {
        val testScope = TestScope(UnconfinedTestDispatcher(testScheduler))
        val client = FakeAiStudioClient(
            AiStudioBridgeState(status = Status.ERROR, error = "offline")
        )
        val prefs = FakeSettingsStore()
        val backend = AiStudioChatBackend(client, prefs, testScope.backgroundScope)

        backend.retryConnections()
        assertTrue(client.ensureCalls >= 1)
    }

    @Test
    fun staleSavedModel_isNormalizedToLiveDefault() = runTest {
        val testScope = TestScope(UnconfinedTestDispatcher(testScheduler))
        val client = FakeAiStudioClient(AiStudioBridgeState(status = Status.READY))
        val prefs = FakeSettingsStore(initialModel = "gemini-3-flash")
        val backend = AiStudioChatBackend(client, prefs, testScope.backgroundScope)

        assertEquals(AiStudioPreferences.DEFAULT_MODEL_ID, backend.selectedModelId.value)
        assertEquals(AiStudioPreferences.DEFAULT_MODEL_ID, prefs.selectedModelId.value)
    }

    @Test
    fun turnError_surfacesInlineErrorAndDropsEmptyAssistant() = runTest {
        val testScope = TestScope(UnconfinedTestDispatcher(testScheduler))
        val client = FakeAiStudioClient(AiStudioBridgeState(status = Status.READY))
        val prefs = FakeSettingsStore()
        val backend = AiStudioChatBackend(client, prefs, testScope.backgroundScope)

        backend.sendMessage("build a portfolio website")
        assertTrue(backend.isStreaming.value)
        client.mutableState.value = client.mutableState.value.copy(turnError = "The task was canceled.")
        client.emitDone()

        assertEquals(1, backend.messages.value.size)
        assertEquals(MessageRole.USER, backend.messages.value[0].role)
        assertFalse(backend.isStreaming.value)
        assertTrue(backend.conversationError.value?.contains("canceled", ignoreCase = true) == true)
    }

    @Test
    fun androidProjectRequest_isBlockedWithWebsiteGuidance() = runTest {
        val testScope = TestScope(UnconfinedTestDispatcher(testScheduler))
        val client = FakeAiStudioClient(AiStudioBridgeState(status = Status.READY))
        val prefs = FakeSettingsStore()
        val backend = AiStudioChatBackend(client, prefs, testScope.backgroundScope)

        backend.sendMessage("Android app banao Kotlin aur Gradle ke saath")

        assertTrue(client.sentPrompts.isEmpty())
        assertEquals(1, backend.messages.value.size)
        assertEquals(MessageRole.USER, backend.messages.value[0].role)
        assertFalse(backend.isStreaming.value)
        assertTrue(backend.conversationError.value?.contains("website projects only", ignoreCase = true) == true)
    }

    @Test
    fun projectPolicy_blocksAndroidButAllowsWebsites() {
        assertTrue(AiStudioProjectPolicy.isAndroidProjectRequest("Build an Android app with Kotlin and Gradle"))
        assertTrue(AiStudioProjectPolicy.isAndroidProjectRequest("Flutter app for Play Store"))
        assertFalse(AiStudioProjectPolicy.isAndroidProjectRequest("Build a portfolio website with React"))
        assertFalse(AiStudioProjectPolicy.isAndroidProjectRequest("Make a website with an Android app style UI"))
        assertFalse(AiStudioProjectPolicy.isAndroidProjectRequest("Create a todo website"))
    }
}
