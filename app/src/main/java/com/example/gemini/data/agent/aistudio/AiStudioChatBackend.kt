package com.example.gemini.data.agent.aistudio

import com.example.gemini.data.agent.AgentChatBackend
import com.example.gemini.data.agent.ChatSessionStore
import com.example.gemini.domain.model.AgentKind
import com.example.gemini.domain.model.AiModel
import com.example.gemini.domain.model.ChatMessage
import com.example.gemini.domain.model.Conversation
import com.example.gemini.domain.model.MessageRole
import com.example.gemini.domain.model.ModelFamily
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

/** AI Studio Build works reliably for website/web-app projects only. */
object AiStudioProjectPolicy {
    private val websiteSignals = Regex(
        "\\b(?:website|web\\s*site|web\\s*app|webapp|web\\s*page|landing\\s*page|portfolio|blog|html|css|javascript|typescript|react|next\\.?js|vue|angular|tailwind|frontend|e-?commerce\\s*site|web\\s*project)\\b",
        RegexOption.IGNORE_CASE
    )
    private val androidSignals = Regex(
        "(\\b(?:android|apk|aab|kotlin|gradle|jetpack|android\\s*studio|play\\s*store|react\\s*native|flutter|firebase\\s*android)\\b|एंड्रॉइड|एंडरॉइड)",
        RegexOption.IGNORE_CASE
    )

    fun isAndroidProjectRequest(text: String): Boolean {
        val clean = text.trim()
        if (clean.isEmpty()) return false
        if (websiteSignals.containsMatchIn(clean)) return false
        return androidSignals.containsMatchIn(clean)
    }

    const val ANDROID_BLOCK_MESSAGE =
        "AI Studio in Aura is for website projects only. Android app projects (Kotlin/Gradle/APK) load very slowly or not at all in Google AI Studio. Start a new chat with Expert (Antigravity), Claude, or Codex to build Android apps."
}

/**
 * `AgentChatBackend` implementation backed by the hidden Google AI Studio Build-page bridge.
 *
 * v1 keeps a single persistent `"AI Studio"` conversation stored as JSON in `storageFile`
 * (when provided), surfacing streamed DOM deltas cleanly in the native chat list.
 */
class AiStudioChatBackend(
    val bridge: AiStudioClient,
    val prefs: AiStudioSettingsStore,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val storageFile: File? = null,
    private val sessionStore: ChatSessionStore? = null,
    private val attentionReporter: (state: String, started: Long, ended: Long, finalText: String, error: String) -> Unit = { _, _, _, _, _ -> },
    private val localWorker: AiStudioLocalWorker? = null
) : AgentChatBackend {

    override val kind: AgentKind = AgentKind.AI_STUDIO

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val ioLock = Any()

    private val _conversations = MutableStateFlow<List<Conversation>>(emptyList())
    override val conversations: StateFlow<List<Conversation>> = _conversations.asStateFlow()

    private val _currentConversation = MutableStateFlow<Conversation?>(null)
    override val currentConversation: StateFlow<Conversation?> = _currentConversation.asStateFlow()

    private val _messages = MutableStateFlow<List<ChatMessage>>(emptyList())
    override val messages: StateFlow<List<ChatMessage>> = _messages.asStateFlow()

    private val _isStreaming = MutableStateFlow(false)
    override val isStreaming: StateFlow<Boolean> = _isStreaming.asStateFlow()

    private val _isLoadingConversation = MutableStateFlow(false)
    override val isLoadingConversation: StateFlow<Boolean> = _isLoadingConversation.asStateFlow()

    private val _conversationError = MutableStateFlow<String?>(null)
    override val conversationError: StateFlow<String?> = _conversationError.asStateFlow()

    private val _availableModels = MutableStateFlow(toAiModels(bridge.state.value.models))
    val availableModels: StateFlow<List<AiModel>> = _availableModels.asStateFlow()

    val selectedModelId: StateFlow<String> = prefs.selectedModelId

    val selectedMode: StateFlow<AiStudioMode> = prefs.selectedMode

    val cachedPlan: StateFlow<String> = prefs.cachedPlan

    val customInstructions: StateFlow<String> = prefs.customInstructions

    private val _isRefreshingModels = MutableStateFlow(false)
    val isRefreshingModels: StateFlow<Boolean> = _isRefreshingModels.asStateFlow()

    private val _isExportingZip = MutableStateFlow(false)
    val isExportingZip: StateFlow<Boolean> = _isExportingZip.asStateFlow()

    val isCurrentChatActivelyRunning: StateFlow<Boolean> = _isStreaming.asStateFlow()

    val bridgeState: StateFlow<AiStudioBridgeState> = bridge.state

    @Volatile
    private var activeAssistantMessageId: String? = null

    @Volatile
    private var activeTurnStartedAt: Long = 0L

    @Volatile
    private var activeThoughtStartedAt: Long = 0L

    @Volatile
    private var lastPersistAt: Long = 0L

    @Volatile
    private var userCancelledActiveTurn: Boolean = false

    init {
        loadFromDisk()
        normalizeSelectedModel(bridge.state.value.models)
        scope.launch {
            bridge.state.collect { st ->
                _availableModels.value = toAiModels(st.models)
                normalizeSelectedModel(st.models)
                when (st.status) {
                    Status.NEEDS_SIGNIN -> {
                        val msg = st.error ?: "Sign in to Google AI Studio in Settings to continue."
                        if (_isStreaming.value) {
                            abortActiveAssistant(msg, dropEmptyAssistant = true)
                        } else if (_conversationError.value == null && _currentConversation.value != null) {
                            _conversationError.value = msg
                        }
                    }
                    Status.ERROR -> {
                        val msg = st.error ?: "AI Studio page failed to load. Tap Retry to reload."
                        if (_isStreaming.value) {
                            abortActiveAssistant(msg, dropEmptyAssistant = true)
                        } else if (_currentConversation.value != null) {
                            _conversationError.value = msg
                        }
                    }
                    Status.READY -> {
                        val turnErr = st.turnError?.trim()?.takeIf { it.isNotEmpty() }
                        if (turnErr != null) {
                            if (_isStreaming.value) {
                                abortActiveAssistant(turnErr, dropEmptyAssistant = true)
                            } else if (_currentConversation.value != null) {
                                _conversationError.value = turnErr
                            }
                        } else if (_conversationError.value?.contains("Sign in", ignoreCase = true) == true ||
                            _conversationError.value?.contains("failed to load", ignoreCase = true) == true
                        ) {
                            _conversationError.value = null
                        }
                    }
                    Status.IDLE, Status.LOADING -> Unit
                }
            }
        }
        scope.launch {
            bridge.thoughts.collect { update ->
                appendAssistantThought(update.text, update.done)
            }
        }
        scope.launch {
            bridge.deltas.collect { chunk ->
                if (chunk.isEmpty()) return@collect
                appendAssistantDelta(chunk)
            }
        }
        scope.launch {
            bridge.done.collect {
                val st = bridge.state.value
                val doneErr = st.turnError?.trim()?.takeIf { it.isNotEmpty() }
                    ?: when (st.status) {
                        Status.NEEDS_SIGNIN -> st.error?.takeIf { it.isNotBlank() } ?: "Sign in to Google AI Studio to continue."
                        Status.ERROR -> st.error?.takeIf { it.isNotBlank() } ?: "AI Studio page failed to load. Tap Retry to reload."
                        else -> null
                    }
                if (doneErr != null) {
                    if (_isStreaming.value) {
                        abortActiveAssistant(doneErr, dropEmptyAssistant = true)
                    } else if (_conversationError.value == null) {
                        _conversationError.value = doneErr
                    }
                }
                finishActiveAssistant()
            }
        }
        // DataStore loads asynchronously; re-normalize if a retired saved model arrives after init.
        scope.launch {
            prefs.selectedModelId.collect {
                normalizeSelectedModel(bridge.state.value.models)
            }
        }
    }

    fun start() {
        ensureConversation(syncStore = false)
    }

    fun stop() {
        stopStreaming()
    }

    fun detach() {
        // Keep any active AI Studio turn or local preview delegation running in the background so
        // AttentionHub/AgentNotifier can notify on completion and switching back preserves the reply.
        if (sessionStore?.currentConversation?.value?.agent == AgentKind.AI_STUDIO) {
            sessionStore.currentConversation.value = null
        }
    }

    fun selectModel(modelId: String) {
        val clean = modelId.trim()
        if (clean.isEmpty()) return
        bridge.setModel(clean)
        val cur = _currentConversation.value ?: return
        val updated = cur.copy(modelId = clean, updatedAt = System.currentTimeMillis())
        setActiveConversation(updated)
        persistToDisk()
    }

    fun selectMode(mode: AiStudioMode) {
        prefs.setSelectedMode(mode)
        bridge.setMode(mode)
    }

    fun closeOverlays() {
        bridge.closeOverlays()
    }

    /** Directly invokes AI Studio's `Code -> Export -> Download as .zip file` flow from Aura's chat bar button. */
    fun downloadProjectZip() {
        if (_isExportingZip.value) return
        val conv = ensureConversation()
        val now = System.currentTimeMillis()
        if (_isStreaming.value) stopStreaming()
        val userMsg = ChatMessage(
            id = UUID.randomUUID().toString(),
            conversationId = conv.id,
            role = MessageRole.USER,
            content = "Download ZIP",
            createdAt = now
        )
        val assistantId = UUID.randomUUID().toString()
        val assistantMsg = ChatMessage(
            id = assistantId,
            conversationId = conv.id,
            role = MessageRole.ASSISTANT,
            content = "",
            thoughtText = "Opening Code tab and triggering Export → Download as .zip file…",
            isStreaming = true,
            modelId = prefs.selectedModelId.value,
            createdAt = now + 1L
        )
        activeAssistantMessageId = assistantId
        activeTurnStartedAt = now
        activeThoughtStartedAt = now
        userCancelledActiveTurn = false
        _conversationError.value = null
        _messages.value = _messages.value + userMsg + assistantMsg
        _isStreaming.value = true
        _isExportingZip.value = true
        touchConversation(conv, now, isRunning = true)
        persistToDisk()
        attentionReporter("working", now, 0L, "", "")
        scope.launch {
            try {
                runLocalDelegation(AiStudioIntent.SOURCE_EXPORT)
            } finally {
                _isExportingZip.value = false
            }
        }
    }

    fun signOut() {
        stopStreaming()
        _conversationError.value = "Signed out of Google AI Studio. Sign in to continue."
        scope.launch {
            bridge.signOut()
        }
    }

    // ------------------------------------------------------------------ Phase 3: Native In-App Project Sheets

    suspend fun loadGitHubRepos(query: String = ""): Result<Pair<Boolean, List<AiStudioGitHubRepo>>> =
        bridge.loadGitHubRepos(query)

    suspend fun importGitHubRepo(repo: AiStudioGitHubRepo): Result<Unit> =
        bridge.importGitHubRepo(repo)

    fun openGitHubOAuthInBrowser() {
        bridge.openGitHubOAuthInBrowser()
    }

    suspend fun loadVersions(): Result<List<AiStudioVersionItem>> = bridge.loadVersions()

    suspend fun restoreVersion(index: Int): Result<Unit> = bridge.restoreVersion(index)

    suspend fun loadInstructions(): Result<String> = bridge.loadInstructions()

    suspend fun saveInstructions(text: String): Result<Unit> = bridge.saveInstructions(text)

    suspend fun loadIntegrations(): Result<List<AiStudioIntegrationItem>> = bridge.loadIntegrations()

    suspend fun toggleIntegration(index: Int): Result<Unit> = bridge.toggleIntegration(index)

    fun refreshModels() {
        if (_isRefreshingModels.value) return
        _isRefreshingModels.value = true
        scope.launch {
            try {
                val models = bridge.refreshModels()
                _availableModels.value = toAiModels(models)
            } finally {
                _isRefreshingModels.value = false
            }
        }
    }

    fun refreshPlan() {
        scope.launch { bridge.refreshPlan() }
    }

    fun openInBrowser() {
        bridge.openInBrowser()
    }

    fun openImportInBrowser() {
        bridge.openImportInBrowser()
    }

    fun returnToLanding() {
        bridge.returnToLanding()
    }

    fun dismissError() {
        _conversationError.value = null
    }

    fun setPageUrl(url: String) {
        val normalized = AiStudioPreferences.normalizeUrl(url)
        prefs.setPageUrl(normalized)
        scope.launch { bridge.ensurePage(normalized) }
    }

    fun loadMessages(conversationId: String): List<ChatMessage> {
        val activeId = _currentConversation.value?.id ?: _conversations.value.firstOrNull()?.id
        return if (conversationId == activeId) _messages.value else emptyList()
    }

    fun renameConversation(id: String, title: String) {
        val clean = title.trim().ifEmpty { return }
        val cur = _currentConversation.value ?: return
        if (cur.id != id) return
        val updated = cur.copy(title = clean, hasCustomTitle = true, updatedAt = System.currentTimeMillis())
        setActiveConversation(updated)
        persistToDisk()
    }

    fun setArchived(id: String, archived: Boolean) {
        val cur = _currentConversation.value ?: return
        if (cur.id != id) return
        val updated = cur.copy(archived = archived, updatedAt = System.currentTimeMillis())
        setActiveConversation(updated)
        persistToDisk()
    }

    fun setWorkspaceOfNewChat(path: String) {
        val cur = _currentConversation.value ?: return
        if (_messages.value.isNotEmpty() || path.isBlank()) return
        val uri = if (path.startsWith("file://")) path else "file://$path"
        val updated = cur.copy(workspaceUri = uri)
        setActiveConversation(updated)
        persistToDisk()
    }

    override fun startNewChat() {
        stopStreaming()
        val now = System.currentTimeMillis()
        val conv = Conversation(
            id = CONVERSATION_ID,
            title = DEFAULT_TITLE,
            modelId = prefs.selectedModelId.value,
            sessionId = CONVERSATION_ID,
            createdAt = now,
            updatedAt = now,
            agent = AgentKind.AI_STUDIO
        )
        setActiveConversation(conv, forceSyncStore = true)
        _messages.value = emptyList()
        _conversationError.value = null
        _isLoadingConversation.value = false
        persistToDisk()
        when (bridge.state.value.status) {
            Status.IDLE -> scope.launch { bridge.ensurePage(prefs.pageUrl.value) }
            Status.READY -> bridge.returnToLanding()
            else -> Unit
        }
    }

    override fun selectConversation(id: String) {
        val conv = ensureConversation(syncStore = true)
        setActiveConversation(conv, forceSyncStore = true)
        _isLoadingConversation.value = false
        val status = bridge.state.value.status
        _conversationError.value = when (status) {
            Status.NEEDS_SIGNIN -> bridge.state.value.error ?: "Sign in to Google AI Studio in Settings to continue."
            Status.ERROR -> bridge.state.value.error ?: "AI Studio page failed to load. Tap Retry to reload."
            else -> null
        }
        if (status == Status.IDLE) {
            scope.launch { bridge.ensurePage(prefs.pageUrl.value) }
        }
    }

    override fun sendMessage(content: String) {
        sendMessage(content, emptyList())
    }

    fun sendMessage(content: String, attachments: List<AiStudioFilePayload>) {
        val trimmed = content.trim()
        if (trimmed.isEmpty() && attachments.isEmpty()) return

        val conv = ensureConversation()
        val now = System.currentTimeMillis()
        val displayContent = if (attachments.isEmpty()) {
            trimmed
        } else {
            val fileList = attachments.joinToString(", ") { it.name }
            if (trimmed.isNotEmpty()) "$trimmed\n\n[Attached: $fileList]" else "[Attached: $fileList]"
        }
        val userMsg = ChatMessage(
            id = UUID.randomUUID().toString(),
            conversationId = conv.id,
            role = MessageRole.USER,
            content = displayContent,
            createdAt = now
        )

        // Phase 4: silently intercept localhost preview / source-code ZIP requests and run via local worker
        // inside this SAME AI Studio chat thread (prompt is NOT sent to AI Studio).
        val intent = if (attachments.isEmpty()) AiStudioIntentRouter.classify(trimmed) else AiStudioIntent.NORMAL
        if (intent != AiStudioIntent.NORMAL) {
            if (_isStreaming.value) stopStreaming()
            val assistantId = UUID.randomUUID().toString()
            val assistantMsg = ChatMessage(
                id = assistantId,
                conversationId = conv.id,
                role = MessageRole.ASSISTANT,
                content = "",
                thoughtText = "Routing request to local workspace worker…",
                isStreaming = true,
                modelId = prefs.selectedModelId.value,
                createdAt = now + 1L
            )
            activeAssistantMessageId = assistantId
            activeTurnStartedAt = now
            activeThoughtStartedAt = now
            userCancelledActiveTurn = false
            _conversationError.value = null
            _messages.value = _messages.value + userMsg + assistantMsg
            _isStreaming.value = true
            touchConversation(conv, now, isRunning = true)
            persistToDisk()
            attentionReporter("working", now, 0L, "", "")
            scope.launch {
                runLocalDelegation(intent)
            }
            return
        }

        if (AiStudioProjectPolicy.isAndroidProjectRequest(trimmed)) {
            _messages.value = _messages.value + userMsg
            _conversationError.value = AiStudioProjectPolicy.ANDROID_BLOCK_MESSAGE
            touchConversation(conv, now, isRunning = false)
            persistToDisk()
            return
        }

        val status = bridge.state.value.status
        if (status == Status.NEEDS_SIGNIN) {
            _messages.value = _messages.value + userMsg
            _conversationError.value = bridge.state.value.error
                ?: "Sign in to Google AI Studio in Settings before sending."
            touchConversation(conv, now, isRunning = false)
            persistToDisk()
            return
        }
        if (status == Status.ERROR) {
            _messages.value = _messages.value + userMsg
            _conversationError.value = bridge.state.value.error
                ?: "AI Studio page failed to load. Tap Retry to reload."
            touchConversation(conv, now, isRunning = false)
            persistToDisk()
            return
        }

        // Stop any previous turn cleanly before starting a new streamed reply.
        if (_isStreaming.value) {
            stopStreaming()
        }

        val assistantId = UUID.randomUUID().toString()
        val assistantMsg = ChatMessage(
            id = assistantId,
            conversationId = conv.id,
            role = MessageRole.ASSISTANT,
            content = "",
            thoughtText = if (attachments.isNotEmpty()) "Uploading ${attachments.size} attachment${if (attachments.size == 1) "" else "s"} to AI Studio…" else null,
            isStreaming = true,
            modelId = prefs.selectedModelId.value,
            createdAt = now + 1L
        )
        activeAssistantMessageId = assistantId
        activeTurnStartedAt = now
        activeThoughtStartedAt = if (attachments.isNotEmpty()) now else 0L
        userCancelledActiveTurn = false
        _conversationError.value = null
        _messages.value = _messages.value + userMsg + assistantMsg
        _isStreaming.value = true
        touchConversation(conv, now, isRunning = true)
        persistToDisk()
        attentionReporter("working", now, 0L, "", "")
        if (attachments.isNotEmpty()) {
            scope.launch {
                val uploadRes = bridge.attachFiles(attachments)
                if (userCancelledActiveTurn || !_isStreaming.value) {
                    return@launch
                }
                if (uploadRes.isFailure) {
                    val err = uploadRes.exceptionOrNull()?.message ?: "Failed to attach files to AI Studio"
                    abortActiveAssistant(err, dropEmptyAssistant = true)
                    return@launch
                }
                val attachedCount = uploadRes.getOrDefault(0)
                appendAssistantThought(
                    "Attached $attachedCount file${if (attachedCount == 1) "" else "s"} directly in AI Studio.",
                    thoughtDone = true
                )
                val promptToSend = trimmed.ifEmpty { "Analyze the attached file(s) and continue building the website." }
                bridge.send(promptToSend)
            }
        } else {
            bridge.send(trimmed)
        }
    }

    private suspend fun runLocalDelegation(intent: AiStudioIntent) {
        val worker = localWorker
        if (worker == null) {
            appendAssistantDelta("Local preview/export worker is not available on this device.")
            finishActiveAssistant()
            return
        }
        val thoughts = mutableListOf<String>()
        fun logStep(line: String, done: Boolean = false) {
            thoughts.add(line)
            appendAssistantThought(thoughts.joinToString("\n"), thoughtDone = done)
        }
        try {
            val exportsDir = worker.exportsDir().apply { mkdirs() }
            logStep(
                if (intent == AiStudioIntent.LOCAL_PREVIEW)
                    "Delegating live localhost preview to local workspace worker…"
                else
                    "Exporting project archive via AI Studio Code → Export → Download as .zip file…"
            )
            logStep("Opening Code tab and exporting ZIP archive from AI Studio…")
            val zipRes = bridge.exportProjectZip(exportsDir)
            if (zipRes.isFailure) {
                val err = zipRes.exceptionOrNull()?.message ?: "Could not export ZIP from AI Studio"
                logStep("ZIP export failed: $err", done = true)
                val friendly = "Could not export the AI Studio project ZIP automatically ($err). Make sure your built website project is ready in AI Studio and try again."
                appendAssistantDelta(friendly)
                abortActiveAssistant(friendly, dropEmptyAssistant = false)
                return
            }
            val zipFile = zipRes.getOrThrow()
            logStep("Exported ${zipFile.name} (${formatBytes(zipFile.length())}).")

            val slug = zipFile.nameWithoutExtension
                .lowercase()
                .replace(Regex("[^a-z0-9-]+"), "-")
                .trim('-')
                .ifEmpty { "site" }
            val extractTarget = File(worker.projectsDir(), "ai-studio-$slug")
            logStep("Extracting archive safely into ${extractTarget.absolutePath}…")
            val (projectRoot, files) = AiStudioZipExtractor.extractSafely(zipFile, extractTarget)
            logStep("Extracted ${files.size} file${if (files.size == 1) "" else "s"} to ${projectRoot.absolutePath}.")

            val reply = when (intent) {
                AiStudioIntent.LOCAL_PREVIEW -> {
                    logStep("Starting verified local HTTP preview server…")
                    val preview = worker.runPreview(projectRoot.absolutePath, openInBrowser = true)
                    if (!preview.success) {
                        logStep("Preview server failed: ${preview.message}", done = true)
                        buildString {
                            append("Project ZIP export aur extract ho gaya hai, par local preview start nahi hua:\n\n")
                            append("- **Reason:** ${preview.message}\n")
                            append("- **Project folder:** `${projectRoot.absolutePath}`\n")
                            append("- **ZIP archive:** `${zipFile.absolutePath}`")
                        }
                    } else {
                        logStep("Preview verified at ${preview.url} (HTTP 200 OK).", done = true)
                        buildString {
                            append("Live preview ready hai aur in-app browser mein khol diya hai:\n\n")
                            append("- **Preview URL:** ${preview.url}\n")
                            append("- **Server:** ${preview.serverKind}\n")
                            append("- **Project folder:** `${projectRoot.absolutePath}`\n")
                            append("- **ZIP archive:** `${zipFile.absolutePath}`")
                        }
                    }
                }
                AiStudioIntent.SOURCE_EXPORT, AiStudioIntent.NORMAL -> {
                    logStep("Source export ready.", done = true)
                    val sample = files.take(15).joinToString("\n") { "- `$it`" }
                    val more = if (files.size > 15) "\n- …and ${files.size - 15} more file(s)" else ""
                    buildString {
                        append("Website ka full source code export aur extract ho gaya hai:\n\n")
                        append("- **ZIP archive:** `${zipFile.absolutePath}` (${formatBytes(zipFile.length())})\n")
                        append("- **Extracted folder:** `${projectRoot.absolutePath}`\n")
                        append("- **Total files:** ${files.size}\n\n")
                        if (sample.isNotEmpty()) {
                            append("**Files:**\n$sample$more")
                        }
                    }
                }
            }
            appendAssistantDelta(reply)
            finishActiveAssistant()
        } catch (e: Exception) {
            val msg = e.message ?: "Local worker delegation error"
            logStep("Error: $msg", done = true)
            appendAssistantDelta("Local export/preview failed: $msg")
            abortActiveAssistant(msg, dropEmptyAssistant = false)
        }
    }

    private fun formatBytes(bytes: Long): String = when {
        bytes >= 1024L * 1024L -> String.format(java.util.Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
        bytes >= 1024L -> String.format(java.util.Locale.US, "%.1f KB", bytes / 1024.0)
        else -> "$bytes B"
    }

    override fun stopStreaming() {
        val wasStreaming = _isStreaming.value
        if (wasStreaming) {
            userCancelledActiveTurn = true
        }
        bridge.cancelActiveTurn()
        finishActiveAssistant()
    }

    override fun deleteConversation(id: String) {
        if (_currentConversation.value?.id == id) {
            startNewChat()
        }
    }

    override fun forkConversation(id: String) {
        // v1 maintains a single AI Studio bridge conversation.
        selectConversation(id)
    }

    override fun retryConnections() {
        _conversationError.value = null
        scope.launch {
            bridge.ensurePage(prefs.pageUrl.value)
        }
    }

    override fun onAppForegrounded() {
        val status = bridge.state.value.status
        if (status == Status.NEEDS_SIGNIN || status == Status.ERROR) {
            scope.launch { bridge.ensurePage(prefs.pageUrl.value) }
        }
    }

    override fun onAppBackgrounded() {
        persistToDisk()
    }

    override fun clearTransientNetworkError() {
        val err = _conversationError.value.orEmpty()
        if (err.contains("timed out", ignoreCase = true) || err.contains("offline", ignoreCase = true)) {
            _conversationError.value = null
        }
    }

    private fun normalizeSelectedModel(rawModels: List<AiStudioModel>) {
        val models = rawModels.ifEmpty { AiStudioPageScript.staticModels }
        if (models.isEmpty()) return
        val current = prefs.selectedModelId.value.trim()
        val matched = models.firstOrNull { it.id.equals(current, ignoreCase = true) }
            ?: models.firstOrNull { it.label.equals(current, ignoreCase = true) }
        val chosen = matched
            ?: models.firstOrNull { it.label.contains("default", ignoreCase = true) || it.id.contains("helium", ignoreCase = true) }
            ?: models.first()
        if (current != chosen.id) {
            prefs.setSelectedModelId(chosen.id)
        }
        val active = _currentConversation.value
        if (active != null && active.modelId != chosen.id) {
            setActiveConversation(active.copy(modelId = chosen.id, updatedAt = System.currentTimeMillis()))
            persistToDisk()
        } else {
            val stored = _conversations.value.firstOrNull()
            if (stored != null && stored.modelId != chosen.id) {
                _conversations.value = listOf(stored.copy(modelId = chosen.id))
            }
        }
    }

    private fun ensureConversation(syncStore: Boolean = true): Conversation {
        val existing = _currentConversation.value ?: _conversations.value.firstOrNull()
        if (existing != null) {
            if (_currentConversation.value == null && syncStore) {
                setActiveConversation(existing, forceSyncStore = true)
            } else if (_currentConversation.value == null) {
                _currentConversation.value = existing
            }
            if (_conversations.value.isEmpty()) _conversations.value = listOf(existing)
            return existing
        }
        val now = System.currentTimeMillis()
        val created = Conversation(
            id = CONVERSATION_ID,
            title = DEFAULT_TITLE,
            modelId = prefs.selectedModelId.value,
            sessionId = CONVERSATION_ID,
            createdAt = now,
            updatedAt = now,
            agent = AgentKind.AI_STUDIO
        )
        if (syncStore) {
            setActiveConversation(created, forceSyncStore = true)
        } else {
            _conversations.value = listOf(created)
        }
        return created
    }

    private fun setActiveConversation(conv: Conversation, forceSyncStore: Boolean = false) {
        _currentConversation.value = conv
        replaceConversationInList(conv)
        if (sessionStore != null && (forceSyncStore || sessionStore.currentConversation.value?.agent == AgentKind.AI_STUDIO)) {
            sessionStore.currentConversation.value = conv
        }
    }

    private fun appendAssistantThought(thought: String, thoughtDone: Boolean) {
        val clean = thought.trim()
        if (clean.isEmpty() && !thoughtDone) return
        val conv = ensureConversation()
        val list = _messages.value
        val targetId = activeAssistantMessageId
        val idx = if (targetId != null) {
            list.indexOfFirst { it.id == targetId }
        } else {
            list.indexOfLast { it.role == MessageRole.ASSISTANT && it.isStreaming }
        }
        val now = System.currentTimeMillis()
        if (activeThoughtStartedAt <= 0L) {
            activeThoughtStartedAt = if (activeTurnStartedAt > 0L) activeTurnStartedAt else now
        }
        val computedDuration = (now - activeThoughtStartedAt).takeIf { it > 0L }
        var forcePersist = thoughtDone

        if (idx >= 0) {
            val current = list[idx]
            val mergedThought = if (clean.isNotEmpty()) clean else current.thoughtText
            if (current.thoughtText.isNullOrBlank() && !mergedThought.isNullOrBlank()) {
                forcePersist = true
            }
            val nextDuration = when {
                thoughtDone -> computedDuration ?: current.thoughtDurationMs
                else -> current.thoughtDurationMs ?: computedDuration
            }
            val updated = current.copy(
                thoughtText = mergedThought,
                thoughtDurationMs = nextDuration,
                isStreaming = true
            )
            _messages.value = list.toMutableList().also { it[idx] = updated }
        } else if (clean.isNotEmpty()) {
            val newId = UUID.randomUUID().toString()
            activeAssistantMessageId = newId
            if (activeTurnStartedAt <= 0L) activeTurnStartedAt = now
            val assistantMsg = ChatMessage(
                id = newId,
                conversationId = conv.id,
                role = MessageRole.ASSISTANT,
                content = "",
                thoughtText = clean,
                thoughtDurationMs = computedDuration,
                isStreaming = true,
                modelId = prefs.selectedModelId.value,
                createdAt = now
            )
            _messages.value = list + assistantMsg
            forcePersist = true
        }
        _isStreaming.value = true
        if (forcePersist) persistToDisk() else persistToDiskThrottled()
    }

    private fun appendAssistantDelta(chunk: String) {
        val conv = ensureConversation()
        val list = _messages.value
        val targetId = activeAssistantMessageId
        val idx = if (targetId != null) {
            list.indexOfFirst { it.id == targetId }
        } else {
            list.indexOfLast { it.role == MessageRole.ASSISTANT && it.isStreaming }
        }
        val now = System.currentTimeMillis()
        var forcePersist = false

        if (idx >= 0) {
            val current = list[idx]
            if (current.content.isEmpty()) forcePersist = true
            val frozenThoughtDuration = if (!current.thoughtText.isNullOrBlank() && current.content.isEmpty() && activeThoughtStartedAt > 0L) {
                (now - activeThoughtStartedAt).takeIf { it > 0L } ?: current.thoughtDurationMs
            } else {
                current.thoughtDurationMs
            }
            val updated = current.copy(
                content = current.content + chunk,
                thoughtDurationMs = frozenThoughtDuration,
                isStreaming = true
            )
            _messages.value = list.toMutableList().also { it[idx] = updated }
        } else {
            val newId = UUID.randomUUID().toString()
            activeAssistantMessageId = newId
            if (activeTurnStartedAt <= 0L) activeTurnStartedAt = now
            val assistantMsg = ChatMessage(
                id = newId,
                conversationId = conv.id,
                role = MessageRole.ASSISTANT,
                content = chunk,
                isStreaming = true,
                modelId = prefs.selectedModelId.value,
                createdAt = now
            )
            _messages.value = list + assistantMsg
            forcePersist = true
        }
        _isStreaming.value = true
        if (forcePersist) persistToDisk() else persistToDiskThrottled()
    }

    private fun finishActiveAssistant() {
        val wasStreaming = _isStreaming.value
        val targetId = activeAssistantMessageId
        val startedAt = activeTurnStartedAt
        val thoughtStart = activeThoughtStartedAt
        val wasCancelled = userCancelledActiveTurn
        activeAssistantMessageId = null
        activeTurnStartedAt = 0L
        activeThoughtStartedAt = 0L
        userCancelledActiveTurn = false

        val now = System.currentTimeMillis()
        val list = _messages.value
        var changed = false
        var finalSnippet = ""
        val updated = list.mapNotNull { msg ->
            val isTarget = (targetId != null && msg.id == targetId) || (msg.role == MessageRole.ASSISTANT && msg.isStreaming)
            if (!isTarget) {
                msg
            } else {
                changed = true
                val hasBody = msg.content.isNotBlank() || !msg.thoughtText.isNullOrBlank()
                if (!hasBody && _conversationError.value != null) {
                    null
                } else {
                    if (finalSnippet.isEmpty()) finalSnippet = msg.content.trim().take(240)
                    val duration = if (!msg.thoughtText.isNullOrBlank() && thoughtStart > 0L) {
                        msg.thoughtDurationMs ?: (now - thoughtStart).takeIf { it > 0L }
                    } else {
                        msg.thoughtDurationMs
                    }
                    msg.copy(thoughtDurationMs = duration, isStreaming = false)
                }
            }
        }
        if (changed) {
            _messages.value = updated
        }
        _isStreaming.value = false
        _currentConversation.value?.let { touchConversation(it, now, isRunning = false) }
        persistToDisk()
        if (wasStreaming) {
            val err = _conversationError.value?.takeIf { it.isNotBlank() }
            when {
                wasCancelled -> attentionReporter("stopped", startedAt, now, "", "")
                err != null -> attentionReporter("error", startedAt, now, "", err)
                else -> attentionReporter("done", startedAt, now, finalSnippet, "")
            }
        }
    }

    private fun abortActiveAssistant(errorMessage: String, dropEmptyAssistant: Boolean) {
        val targetId = activeAssistantMessageId
        val startedAt = activeTurnStartedAt
        val thoughtStart = activeThoughtStartedAt
        activeAssistantMessageId = null
        activeTurnStartedAt = 0L
        activeThoughtStartedAt = 0L
        userCancelledActiveTurn = false
        val now = System.currentTimeMillis()
        _conversationError.value = errorMessage
        val list = _messages.value
        _messages.value = list.mapNotNull { msg ->
            val isTarget = (targetId != null && msg.id == targetId) || (msg.role == MessageRole.ASSISTANT && msg.isStreaming)
            if (!isTarget) {
                msg
            } else if (dropEmptyAssistant && msg.content.isEmpty() && msg.thoughtText.isNullOrBlank()) {
                null
            } else {
                val duration = if (!msg.thoughtText.isNullOrBlank() && thoughtStart > 0L) {
                    msg.thoughtDurationMs ?: (now - thoughtStart).takeIf { it > 0L }
                } else {
                    msg.thoughtDurationMs
                }
                msg.copy(thoughtDurationMs = duration, isStreaming = false)
            }
        }
        _isStreaming.value = false
        _currentConversation.value?.let { touchConversation(it, now, isRunning = false) }
        persistToDisk()
        attentionReporter("error", startedAt, now, "", errorMessage)
    }

    private fun persistToDiskThrottled(minIntervalMs: Long = 500L) {
        val now = System.currentTimeMillis()
        if (now - lastPersistAt >= minIntervalMs) {
            persistToDisk()
        }
    }

    private fun touchConversation(conv: Conversation, updatedAt: Long, isRunning: Boolean) {
        val updated = conv.copy(updatedAt = updatedAt, isRunning = isRunning, modelId = prefs.selectedModelId.value)
        setActiveConversation(updated)
    }

    private fun replaceConversationInList(conv: Conversation) {
        _conversations.value = listOf(conv)
    }

    private fun loadFromDisk() {
        val file = storageFile ?: return
        val stored = synchronized(ioLock) {
            if (!file.exists()) return@synchronized null
            runCatching {
                json.decodeFromString<StoredAiStudioChat>(file.readText(Charsets.UTF_8))
            }.getOrNull()
        }
        if (stored != null) {
            val conv = stored.conversation.copy(agent = AgentKind.AI_STUDIO, isRunning = false)
            _conversations.value = listOf(conv)
            _messages.value = stored.messages.map { it.copy(isStreaming = false) }
        } else {
            val initial = Conversation(
                id = CONVERSATION_ID,
                title = DEFAULT_TITLE,
                modelId = prefs.selectedModelId.value,
                sessionId = CONVERSATION_ID,
                agent = AgentKind.AI_STUDIO
            )
            _conversations.value = listOf(initial)
        }
    }

    private fun persistToDisk() {
        val file = storageFile ?: return
        val conv = _currentConversation.value ?: _conversations.value.firstOrNull() ?: return
        lastPersistAt = System.currentTimeMillis()
        val snapshot = StoredAiStudioChat(
            conversation = conv.copy(isRunning = false),
            messages = _messages.value
        )
        synchronized(ioLock) {
            runCatching {
                file.parentFile?.mkdirs()
                val tmp = File(file.parentFile, "${file.name}.tmp")
                tmp.writeText(json.encodeToString(snapshot), Charsets.UTF_8)
                if (!tmp.renameTo(file)) {
                    file.writeText(json.encodeToString(snapshot), Charsets.UTF_8)
                    tmp.delete()
                }
            }
        }
    }

    private fun toAiModels(models: List<AiStudioModel>): List<AiModel> {
        val source = models.ifEmpty { AiStudioPageScript.staticModels }
        return source.mapIndexed { idx, m ->
            AiModel(
                id = m.id,
                displayName = m.label,
                family = ModelFamily.GEMINI,
                description = "Google AI Studio via hidden bridge",
                isDefault = idx == 0
            )
        }
    }

    @Serializable
    private data class StoredAiStudioChat(
        val conversation: Conversation,
        val messages: List<ChatMessage>
    )

    companion object {
        const val CONVERSATION_ID = "aistudio-main"
        const val DEFAULT_TITLE = "AI Studio"
    }
}
