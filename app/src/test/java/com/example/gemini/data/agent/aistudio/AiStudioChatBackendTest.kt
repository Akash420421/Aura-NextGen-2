package com.example.gemini.data.agent.aistudio

import com.example.gemini.data.agent.ChatSessionStore
import com.example.gemini.domain.model.AgentKind
import com.example.gemini.domain.model.Conversation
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
        initialModel: String = AiStudioPreferences.DEFAULT_MODEL_ID,
        initialMode: AiStudioMode = AiStudioMode.BUILD,
        initialPlan: String = ""
    ) : AiStudioSettingsStore {
        private val _pageUrl = MutableStateFlow(initialUrl)
        override val pageUrl: StateFlow<String> = _pageUrl.asStateFlow()

        private val _selectedModelId = MutableStateFlow(initialModel)
        override val selectedModelId: StateFlow<String> = _selectedModelId.asStateFlow()

        private val _selectedMode = MutableStateFlow(initialMode)
        override val selectedMode: StateFlow<AiStudioMode> = _selectedMode.asStateFlow()

        private val _cachedPlan = MutableStateFlow(initialPlan)
        override val cachedPlan: StateFlow<String> = _cachedPlan.asStateFlow()

        private val _customInstructions = MutableStateFlow("")
        override val customInstructions: StateFlow<String> = _customInstructions.asStateFlow()

        override fun setPageUrl(url: String) {
            _pageUrl.value = AiStudioPreferences.normalizeUrl(url)
        }

        override fun setSelectedModelId(modelId: String) {
            _selectedModelId.value = modelId.trim()
        }

        override fun setSelectedMode(mode: AiStudioMode) {
            _selectedMode.value = mode
        }

        override fun setCachedPlan(plan: String) {
            _cachedPlan.value = plan.trim()
        }

        override fun setCustomInstructions(text: String) {
            _customInstructions.value = text
        }
    }

    private class FakeAiStudioClient(
        initialState: AiStudioBridgeState = AiStudioBridgeState(status = Status.READY)
    ) : AiStudioClient {
        val mutableState = MutableStateFlow(initialState)
        override val state: StateFlow<AiStudioBridgeState> = mutableState.asStateFlow()

        private val _deltas = MutableSharedFlow<String>(extraBufferCapacity = 32)
        override val deltas: SharedFlow<String> = _deltas.asSharedFlow()

        private val _thoughts = MutableSharedFlow<AiStudioThoughtUpdate>(extraBufferCapacity = 32)
        override val thoughts: SharedFlow<AiStudioThoughtUpdate> = _thoughts.asSharedFlow()

        private val _done = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        override val done: SharedFlow<Unit> = _done.asSharedFlow()

        val sentPrompts = mutableListOf<String>()
        var ensureCalls = 0
        var cancelCalls = 0
        var signOutCalls = 0
        var selectedModel: String? = null
        var selectedMode: AiStudioMode? = null
        var onSend: ((String) -> Unit)? = null
        val attachedFiles = mutableListOf<AiStudioFilePayload>()
        var zipToExport: java.io.File? = null

        suspend fun emitDelta(chunk: String) {
            _deltas.emit(chunk)
        }

        suspend fun emitThought(text: String, done: Boolean = false) {
            _thoughts.emit(AiStudioThoughtUpdate(text = text, done = done))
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

        override fun setMode(mode: AiStudioMode) {
            selectedMode = mode
        }

        override suspend fun refreshPlan(): String? = mutableState.value.plan

        override suspend fun signOut() {
            signOutCalls++
            mutableState.value = mutableState.value.copy(status = Status.NEEDS_SIGNIN, plan = null)
        }

        override suspend fun attachFiles(files: List<AiStudioFilePayload>): Result<Int> {
            attachedFiles.addAll(files)
            return Result.success(files.size)
        }

        override suspend fun exportProjectZip(targetDir: java.io.File): Result<java.io.File> {
            val z = zipToExport ?: return Result.failure(IllegalStateException("No zip configured"))
            return Result.success(z)
        }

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

    @Test
    fun selectMode_switchesBetweenBuildAndPlanAndMigratesLegacyIds() = runTest {
        val testScope = TestScope(UnconfinedTestDispatcher(testScheduler))
        val client = FakeAiStudioClient(AiStudioBridgeState(status = Status.READY))
        val prefs = FakeSettingsStore()
        val backend = AiStudioChatBackend(client, prefs, testScope.backgroundScope)

        assertEquals(AiStudioMode.BUILD, backend.selectedMode.value)
        assertEquals(AiStudioMode.BUILD, AiStudioMode.fromId("default"))
        assertEquals(AiStudioMode.BUILD, AiStudioMode.fromId("max"))
        assertEquals(listOf(AiStudioMode.BUILD, AiStudioMode.PLAN), AiStudioMode.entries)

        backend.selectMode(AiStudioMode.PLAN)
        assertEquals(AiStudioMode.PLAN, backend.selectedMode.value)
        assertEquals(AiStudioMode.PLAN, client.selectedMode)

        backend.selectMode(AiStudioMode.BUILD)
        assertEquals(AiStudioMode.BUILD, backend.selectedMode.value)
        assertEquals(AiStudioMode.BUILD, client.selectedMode)
    }

    @Test
    fun thoughtsAndReplies_persistMidStreamAndReloadAfterRestart() = runTest {
        val testScope = TestScope(UnconfinedTestDispatcher(testScheduler))
        val file = java.io.File.createTempFile("aistudio_persist_", ".json")
        try {
            val client = FakeAiStudioClient(AiStudioBridgeState(status = Status.READY))
            val prefs = FakeSettingsStore()
            val backend = AiStudioChatBackend(client, prefs, testScope.backgroundScope, storageFile = file)

            backend.sendMessage("Create a landing page website")
            client.emitThought("Planning layout\nCreated index.html", done = false)
            client.emitDelta("Draft reply")
            backend.onAppBackgrounded()

            // Simulate process restart reading the persisted JSON file.
            val reloaded = AiStudioChatBackend(
                FakeAiStudioClient(AiStudioBridgeState(status = Status.READY)),
                FakeSettingsStore(),
                testScope.backgroundScope,
                storageFile = file
            )
            assertEquals(2, reloaded.messages.value.size)
            assertEquals("Planning layout\nCreated index.html", reloaded.messages.value[1].thoughtText)
            assertEquals("Draft reply", reloaded.messages.value[1].content)
            assertFalse(reloaded.messages.value[1].isStreaming)
        } finally {
            file.delete()
        }
    }

    @Test
    fun attentionReporter_emitsWorkingDoneErrorAndStoppedTransitions() = runTest {
        val testScope = TestScope(UnconfinedTestDispatcher(testScheduler))
        val events = mutableListOf<String>()
        val client = FakeAiStudioClient(AiStudioBridgeState(status = Status.READY))
        val prefs = FakeSettingsStore()
        val backend = AiStudioChatBackend(
            bridge = client,
            prefs = prefs,
            scope = testScope.backgroundScope,
            attentionReporter = { state, _, _, _, _ -> events.add(state) }
        )

        backend.sendMessage("Build a simple website")
        client.emitDelta("Done HTML")
        client.emitDone()
        assertEquals(listOf("working", "done"), events)

        backend.sendMessage("Make another website")
        backend.stopStreaming()
        assertEquals(listOf("working", "done", "working", "stopped"), events)

        backend.sendMessage("Third website")
        client.mutableState.value = client.mutableState.value.copy(turnError = "Generation failed")
        client.emitDone()
        assertEquals(listOf("working", "done", "working", "stopped", "working", "error"), events)
    }

    @Test
    fun signOut_callsBridgeSignOutAndSwitchesStatusToNeedsSignIn() = runTest {
        val testScope = TestScope(UnconfinedTestDispatcher(testScheduler))
        val client = FakeAiStudioClient(AiStudioBridgeState(status = Status.READY, plan = "user@example.com · PRO"))
        val prefs = FakeSettingsStore(initialPlan = "user@example.com · PRO")
        val backend = AiStudioChatBackend(client, prefs, testScope.backgroundScope)

        backend.signOut()

        assertEquals(1, client.signOutCalls)
        assertEquals(Status.NEEDS_SIGNIN, backend.bridgeState.value.status)
        assertNull(backend.bridgeState.value.plan)
    }

    @Test
    fun intentRouter_distinguishesLocalPreviewSourceExportAndNormalBuild() {
        assertEquals(AiStudioIntent.LOCAL_PREVIEW, AiStudioIntentRouter.classify("isko localhost par run karke dikhao"))
        assertEquals(AiStudioIntent.LOCAL_PREVIEW, AiStudioIntentRouter.classify("is site ko local pe chala do"))
        assertEquals(AiStudioIntent.LOCAL_PREVIEW, AiStudioIntentRouter.classify("open in browser"))
        assertEquals(AiStudioIntent.LOCAL_PREVIEW, AiStudioIntentRouter.classify("show live preview on localhost"))
        assertEquals(AiStudioIntent.LOCAL_PREVIEW, AiStudioIntentRouter.classify("preview dikhao chrome pe"))
        assertEquals(AiStudioIntent.SOURCE_EXPORT, AiStudioIntentRouter.classify("mujhe is puri website ka source code do"))
        assertEquals(AiStudioIntent.SOURCE_EXPORT, AiStudioIntentRouter.classify("iska code de"))
        assertEquals(AiStudioIntent.SOURCE_EXPORT, AiStudioIntentRouter.classify("kya Jo code Hai uska Ek zip banaa kar mujhe uski file de do na"))
        assertEquals(AiStudioIntent.SOURCE_EXPORT, AiStudioIntentRouter.classify("download zip file"))
        assertEquals(AiStudioIntent.NORMAL, AiStudioIntentRouter.classify("build a portfolio website with React"))
        assertEquals(AiStudioIntent.NORMAL, AiStudioIntentRouter.classify("tik tiko game bana jaldi"))
        assertEquals(AiStudioIntent.NORMAL, AiStudioIntentRouter.classify("ek simple hello world HTML website banao"))
    }

    @Test
    fun downloadProjectZip_writesVisibleErrorContentWhenExportFails() = runTest {
        val tmpRoot = java.nio.file.Files.createTempDirectory("aistudio_zip_fail").toFile()
        try {
            val testScope = TestScope(UnconfinedTestDispatcher(testScheduler))
            val worker = object : AiStudioLocalWorker {
                override fun projectsDir() = java.io.File(tmpRoot, "projects")
                override fun exportsDir() = java.io.File(tmpRoot, "exports")
                override suspend fun runPreview(projectDir: String, openInBrowser: Boolean) =
                    AiStudioPreviewOutcome(false, message = "unused")
            }
            val client = FakeAiStudioClient(AiStudioBridgeState(status = Status.READY, hasExportableProject = true))
            val backend = AiStudioChatBackend(client, FakeSettingsStore(), testScope.backgroundScope, localWorker = worker)

            backend.downloadProjectZip()

            val assistant = backend.messages.value.last()
            assertTrue("Failure message must be visible in assistant content", assistant.content.contains("Could not export"))
            assertFalse(backend.isExportingZip.value)
            assertFalse(backend.isStreaming.value)
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    @Test
    fun zipExtractor_unwrapsSingleRootAndBlocksZipSlip() {
        val tmpRoot = java.nio.file.Files.createTempDirectory("aistudio_zip_test").toFile()
        try {
            val validZip = java.io.File(tmpRoot, "site.zip")
            java.util.zip.ZipOutputStream(validZip.outputStream()).use { zos ->
                zos.putNextEntry(java.util.zip.ZipEntry("my-site/index.html"))
                zos.write("<h1>Hello</h1>".toByteArray())
                zos.closeEntry()
            }
            val (root, files) = AiStudioZipExtractor.extractSafely(validZip, java.io.File(tmpRoot, "out"))
            assertEquals("my-site", root.name)
            assertEquals(listOf("index.html"), files)
            assertTrue(java.io.File(root, "index.html").exists())

            val badZip = java.io.File(tmpRoot, "evil.zip")
            java.util.zip.ZipOutputStream(badZip.outputStream()).use { zos ->
                zos.putNextEntry(java.util.zip.ZipEntry("../escape.txt"))
                zos.write("nope".toByteArray())
                zos.closeEntry()
            }
            var blocked = false
            try {
                AiStudioZipExtractor.extractSafely(badZip, java.io.File(tmpRoot, "badout"))
            } catch (_: SecurityException) {
                blocked = true
            }
            assertTrue("Zip-slip entry must be blocked", blocked)
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    @Test
    fun sendMessage_localPreviewDelegatesWithoutSendingToAiStudio() = runTest {
        val tmpRoot = java.nio.file.Files.createTempDirectory("aistudio_delegation").toFile()
        try {
            val testScope = TestScope(UnconfinedTestDispatcher(testScheduler))
            val zip = java.io.File(tmpRoot, "demo.zip")
            java.util.zip.ZipOutputStream(zip.outputStream()).use { zos ->
                zos.putNextEntry(java.util.zip.ZipEntry("demo/index.html"))
                zos.write("<h1>Demo</h1>".toByteArray())
                zos.closeEntry()
            }
            val worker = object : AiStudioLocalWorker {
                override fun projectsDir() = java.io.File(tmpRoot, "projects")
                override fun exportsDir() = java.io.File(tmpRoot, "exports")
                override suspend fun runPreview(projectDir: String, openInBrowser: Boolean) =
                    AiStudioPreviewOutcome(true, "http://localhost:3000", 3000, projectDir, "Static HTTP server", "OK")
            }
            val events = mutableListOf<String>()
            val client = FakeAiStudioClient(AiStudioBridgeState(status = Status.READY)).apply { zipToExport = zip }
            val backend = AiStudioChatBackend(
                bridge = client,
                prefs = FakeSettingsStore(),
                scope = testScope.backgroundScope,
                attentionReporter = { state, _, _, _, _ -> events.add(state) },
                localWorker = worker
            )

            backend.sendMessage("isko localhost par run karke dikhao")

            assertTrue("Delegated prompt must not go to AI Studio", client.sentPrompts.isEmpty())
            assertEquals(listOf("working", "done"), events)
            assertTrue(backend.messages.value[1].content.contains("http://localhost:3000"))
            assertTrue(backend.messages.value[1].thoughtText.orEmpty().contains("Exported demo.zip"))
            assertFalse(backend.isStreaming.value)
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    @Test
    fun sendMessage_withAttachmentsForwardsFilesBeforePrompt() = runTest {
        val testScope = TestScope(UnconfinedTestDispatcher(testScheduler))
        val client = FakeAiStudioClient(AiStudioBridgeState(status = Status.READY))
        val backend = AiStudioChatBackend(client, FakeSettingsStore(), testScope.backgroundScope)

        val file = AiStudioFilePayload("style.css", "text/css", "Ym9keXt9", 6L)
        backend.sendMessage("update my website style", listOf(file))

        assertEquals(1, client.attachedFiles.size)
        assertEquals("style.css", client.attachedFiles[0].name)
        assertEquals(listOf("update my website style"), client.sentPrompts)
    }

    @Test
    fun detach_keepsActiveTurnRunningWithoutHijackingOtherChat() = runTest {
        val testScope = TestScope(UnconfinedTestDispatcher(testScheduler))
        val events = mutableListOf<String>()
        val store = ChatSessionStore()
        val client = FakeAiStudioClient(AiStudioBridgeState(status = Status.READY))
        val backend = AiStudioChatBackend(
            bridge = client,
            prefs = FakeSettingsStore(),
            scope = testScope.backgroundScope,
            sessionStore = store,
            attentionReporter = { state, _, _, _, _ -> events.add(state) }
        )

        backend.selectConversation(AiStudioChatBackend.CONVERSATION_ID)
        backend.sendMessage("build a portfolio website")
        assertTrue(backend.isStreaming.value)

        // Simulate switching to another agent chat mid-turn.
        backend.detach()
        val otherConv = Conversation(
            id = "other-chat",
            title = "Other",
            modelId = "agy",
            sessionId = "other-chat",
            agent = AgentKind.AGY
        )
        store.currentConversation.value = otherConv

        // Background deltas and completion must still update AI Studio and NOT hijack store.currentConversation.
        client.emitDelta("Ready HTML")
        client.emitDone()

        assertEquals("other-chat", store.currentConversation.value?.id)
        assertEquals(AgentKind.AGY, store.currentConversation.value?.agent)
        assertEquals(listOf("working", "done"), events)
        assertFalse(backend.isStreaming.value)
        assertEquals("Ready HTML", backend.loadMessages(AiStudioChatBackend.CONVERSATION_ID)[1].content)
    }
}
