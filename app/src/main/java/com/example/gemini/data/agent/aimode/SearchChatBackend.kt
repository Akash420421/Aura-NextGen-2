package com.example.gemini.data.agent.aimode

import com.example.gemini.data.agent.AgentChatBackend
import com.example.gemini.data.agent.ChatSessionStore
import com.example.gemini.domain.model.AgentKind
import com.example.gemini.domain.model.AiModel
import com.example.gemini.domain.model.ChatAttachment
import com.example.gemini.domain.model.ChatMessage
import com.example.gemini.domain.model.Conversation
import com.example.gemini.domain.model.MessageRole
import com.example.gemini.domain.model.ModelFamily
import com.example.gemini.domain.model.ToolCall
import com.example.gemini.domain.model.ToolType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.util.UUID

/**
 * `AgentChatBackend` backed by Google Search AI Mode (`udm=50`) inside a hidden desktop WebView.
 * Reuses Aura's native message pipeline:
 * - `thoughtText` / `thoughtDurationMs` → `ThinkingAccordion`
 * - `ToolCall(toolType = SEARCH_WEB)` → `AgentToolCallCard` + `WebSourceChip`
 * - `ToolCall(toolType = GENERATE_IMAGE)` + `ChatAttachment(isImage = true)` → native image cards
 */
class SearchChatBackend(
    private val bridge: SearchClient,
    val prefs: SearchSettingsStore,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val storageFile: File? = null,
    private val sessionStore: ChatSessionStore? = null,
    private val attentionReporter: (state: String, started: Long, ended: Long, finalText: String, error: String) -> Unit = { _, _, _, _, _ -> }
) : AgentChatBackend {

    override val kind: AgentKind = AgentKind.SEARCH

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val ioLock = Any()

    val bridgeState: StateFlow<SearchBridgeState> = bridge.state
    val selectedModelId: StateFlow<String> = prefs.selectedModelId
    val selectedTool: StateFlow<SearchTool> = prefs.selectedTool
    val pageUrl: StateFlow<String> = prefs.pageUrl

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

    private val _isRefreshingModels = MutableStateFlow(false)
    val isRefreshingModels: StateFlow<Boolean> = _isRefreshingModels.asStateFlow()

    private val _isCurrentChatActivelyRunning = MutableStateFlow(false)
    val isCurrentChatActivelyRunning: StateFlow<Boolean> = _isCurrentChatActivelyRunning.asStateFlow()

    @Volatile private var activeAssistantId: String? = null
    @Volatile private var activeTurnId: Long = 0L
    @Volatile private var turnStartedMs: Long = 0L
    @Volatile private var lastPersistMs: Long = 0L

    init {
        loadFromDisk()
        scope.launch {
            bridge.state.collect { st ->
                _availableModels.value = toAiModels(st.models)
            }
        }
        scope.launch {
            bridge.deltas.collect { delta ->
                if (delta.turnId == 0L || delta.turnId == activeTurnId) {
                    appendAssistantDelta(delta)
                }
            }
        }
        scope.launch {
            bridge.thoughts.collect { upd ->
                if (upd.turnId == 0L || upd.turnId == activeTurnId) {
                    updateAssistantThought(upd)
                }
            }
        }
        scope.launch {
            bridge.sources.collect { ev ->
                if (ev.turnId == 0L || ev.turnId == activeTurnId) {
                    updateAssistantSources(ev.items)
                }
            }
        }
        scope.launch {
            bridge.images.collect { ev ->
                if (ev.turnId == 0L || ev.turnId == activeTurnId) {
                    updateAssistantImages(ev.items)
                }
            }
        }
        scope.launch {
            bridge.done.collect { tid ->
                if (tid == 0L || tid == activeTurnId) {
                    finishTurn()
                }
            }
        }
    }

    fun start() {
        ensureConversation()
        scope.launch {
            bridge.ensurePage(prefs.pageUrl.value)
        }
    }

    fun stop() {
        stopStreaming()
    }

    fun detach() {
        val store = sessionStore ?: return
        if (store.currentConversation.value?.agent == AgentKind.SEARCH) {
            store.currentConversation.value = null
        }
        _currentConversation.value = null
    }

    override fun startNewChat() {
        val conv = ensureConversation()
        _currentConversation.value = conv
        sessionStore?.currentConversation?.value = conv
        _messages.value = emptyList()
        _conversationError.value = null
        activeAssistantId = null
        activeTurnId = 0L
        _isStreaming.value = false
        _isCurrentChatActivelyRunning.value = false
        persistToDisk(force = true)
        scope.launch { bridge.newThread() }
    }

    override fun selectConversation(id: String) {
        val conv = ensureConversation()
        _currentConversation.value = conv
        sessionStore?.currentConversation?.value = conv
        _conversationError.value = null
    }

    fun loadMessages(id: String): List<ChatMessage> =
        if (id == CONVERSATION_ID) _messages.value else emptyList()

    override fun sendMessage(content: String) {
        val clean = content.trim()
        if (clean.isEmpty()) return
        val conv = ensureConversation()
        _currentConversation.value = conv
        sessionStore?.currentConversation?.value = conv
        _conversationError.value = null
        bridge.clearTurnError()

        // Finalize any overlapping previous assistant turn before starting a new one
        activeAssistantId?.let { prevId ->
            val endMs = System.currentTimeMillis()
            _messages.update { list ->
                list.map { m ->
                    if (m.id == prevId) m.copy(
                        isStreaming = false,
                        thoughtDurationMs = m.thoughtDurationMs ?: (endMs - turnStartedMs).coerceAtLeast(0L),
                        toolCalls = m.toolCalls.map { tc -> if (tc.status == "RUNNING") tc.copy(status = "TERMINATED") else tc }
                    ) else m
                }
            }
            activeAssistantId = null
            activeTurnId = 0L
            _isStreaming.value = false
            _isCurrentChatActivelyRunning.value = false
        }

        val st = bridge.state.value
        val userMsg = ChatMessage(
            id = UUID.randomUUID().toString(),
            conversationId = conv.id,
            role = MessageRole.USER,
            content = clean
        )
        if (st.status == SearchStatus.NEEDS_SIGNIN) {
            _messages.update { it + userMsg }
            _conversationError.value = st.error ?: "Sign in to Google to use Search AI Mode."
            persistToDisk(force = true)
            return
        }
        if (st.status == SearchStatus.NEEDS_VERIFY) {
            _messages.update { it + userMsg }
            _conversationError.value = st.error ?: "Google verification (CAPTCHA) required — tap Verify to complete in browser."
            persistToDisk(force = true)
            return
        }

        val tool = prefs.selectedTool.value
        val initialTools = when (tool) {
            SearchTool.CREATE_IMAGES -> listOf(
                ToolCall(name = "Create images", toolType = ToolType.GENERATE_IMAGE, command = clean, status = "RUNNING")
            )
            else -> listOf(
                ToolCall(name = "Google Search", toolType = ToolType.SEARCH_WEB, command = clean, status = "RUNNING")
            )
        }
        val assistantMsg = ChatMessage(
            id = UUID.randomUUID().toString(),
            conversationId = conv.id,
            role = MessageRole.ASSISTANT,
            content = "",
            thoughtText = if (tool == SearchTool.CREATE_IMAGES) "Generating image in Google AI Mode…" else "Searching in Google AI Mode…",
            toolCalls = initialTools,
            isStreaming = true,
            modelId = prefs.selectedModelId.value
        )
        activeAssistantId = assistantMsg.id
        turnStartedMs = System.currentTimeMillis()
        _messages.update { it + userMsg + assistantMsg }
        _isStreaming.value = true
        _isCurrentChatActivelyRunning.value = true
        attentionReporter("working", turnStartedMs, 0L, "", "")
        persistToDisk(force = true)

        activeTurnId = bridge.send(clean) { tid -> activeTurnId = tid }
    }

    override fun stopStreaming() {
        val id = activeAssistantId
        scope.launch { bridge.cancelActiveTurn() }
        if (id != null) {
            val now = System.currentTimeMillis()
            _messages.update { list ->
                list.map { m ->
                    if (m.id == id) m.copy(
                        content = appendImageMarkdown(m.content, m.attachments),
                        isStreaming = false,
                        thoughtDurationMs = m.thoughtDurationMs ?: (now - turnStartedMs).coerceAtLeast(0L),
                        toolCalls = m.toolCalls.map { tc -> if (tc.status == "RUNNING") tc.copy(status = "TERMINATED") else tc }
                    ) else m
                }
            }
        }
        activeAssistantId = null
        activeTurnId = 0L
        _isStreaming.value = false
        _isCurrentChatActivelyRunning.value = false
        attentionReporter("stopped", turnStartedMs, System.currentTimeMillis(), "", "")
        persistToDisk(force = true)
    }

    override fun deleteConversation(id: String) = startNewChat()
    override fun forkConversation(id: String) = selectConversation(id)
    fun renameConversation(id: String, title: String) {
        val clean = title.trim()
        if (clean.isEmpty()) return
        val updated = ensureConversation().copy(title = clean, hasCustomTitle = true)
        _conversations.value = listOf(updated)
        _currentConversation.value = updated
        persistToDisk(force = true)
    }
    fun setArchived(id: String, archived: Boolean) {}
    fun setWorkspaceOfNewChat(path: String) {}

    fun selectModel(modelId: String) {
        val clean = modelId.trim()
        if (clean.isEmpty()) return
        prefs.setSelectedModelId(clean)
        _currentConversation.value?.let { conv ->
            val updated = conv.copy(modelId = clean)
            _currentConversation.value = updated
            _conversations.value = listOf(updated)
        }
        scope.launch { bridge.setModel(clean) }
    }

    fun selectTool(tool: SearchTool) {
        prefs.setSelectedTool(tool)
        scope.launch { bridge.setTool(tool) }
    }

    fun refreshModels() {
        if (_isRefreshingModels.value) return
        scope.launch {
            _isRefreshingModels.value = true
            try {
                bridge.refreshModels()
            } finally {
                _isRefreshingModels.value = false
            }
        }
    }

    fun setPageUrl(url: String) {
        val normalized = SearchPreferences.normalizeUrl(url)
        if (!SearchPreferences.isValidGoogleSearchUrl(normalized)) {
            _conversationError.value = "Enter a valid Google Search URL (e.g. https://www.google.com/search?udm=50)."
            return
        }
        _conversationError.value = null
        prefs.setPageUrl(normalized)
        scope.launch { bridge.ensurePage(normalized) }
    }

    fun openInBrowser(url: String? = null) = bridge.openInBrowser(url)
    fun signOut() = bridge.signOut()
    fun dispose() = bridge.dispose()

    override fun retryConnections() {
        _conversationError.value = null
        bridge.clearTurnError()
        scope.launch { bridge.ensurePage(prefs.pageUrl.value) }
    }

    override fun clearTransientNetworkError() {
        _conversationError.value = null
        bridge.clearTurnError()
    }

    override fun onAppForegrounded() {
        if (bridge.state.value.status == SearchStatus.IDLE) {
            scope.launch { bridge.ensurePage(prefs.pageUrl.value) }
        }
    }

    override fun onAppBackgrounded() {
        persistToDisk(force = true)
    }

    private fun appendAssistantDelta(delta: SearchDelta) {
        val id = activeAssistantId ?: return
        if (delta.text.isEmpty()) return
        val now = System.currentTimeMillis()
        _messages.update { list ->
            list.map { m ->
                if (m.id == id) {
                    val dur = m.thoughtDurationMs ?: (now - turnStartedMs).coerceAtLeast(0L)
                    val nextText = if (delta.replace) delta.text else m.content + delta.text
                    m.copy(content = nextText, thoughtDurationMs = dur)
                } else m
            }
        }
        persistToDisk(force = false)
    }

    private fun updateAssistantThought(upd: SearchThoughtUpdate) {
        val id = activeAssistantId ?: return
        val now = System.currentTimeMillis()
        _messages.update { list ->
            list.map { m ->
                if (m.id == id) m.copy(
                    thoughtText = upd.text,
                    thoughtDurationMs = if (upd.done) (now - turnStartedMs).coerceAtLeast(0L) else m.thoughtDurationMs
                ) else m
            }
        }
    }

    private fun updateAssistantSources(sources: List<SearchSource>) {
        val id = activeAssistantId ?: return
        val formatted = SearchPageScript.formatSourcesForToolCard(sources)
        _messages.update { list ->
            list.map { m ->
                if (m.id == id) {
                    val existingIdx = m.toolCalls.indexOfFirst { it.toolType == ToolType.SEARCH_WEB }
                    val updatedTools = if (existingIdx >= 0) {
                        m.toolCalls.toMutableList().apply {
                            this[existingIdx] = this[existingIdx].copy(output = formatted, status = "SUCCESS")
                        }
                    } else {
                        val queryLabel = m.toolCalls.firstOrNull { it.command.isNotBlank() }?.command?.take(80) ?: "Google Search"
                        m.toolCalls + ToolCall(name = "Google Search", toolType = ToolType.SEARCH_WEB, command = queryLabel, status = "SUCCESS", output = formatted)
                    }
                    m.copy(toolCalls = updatedTools)
                } else m
            }
        }
    }

    private fun updateAssistantImages(images: List<SearchImage>) {
        val id = activeAssistantId ?: return
        val atts = images.mapIndexed { idx, img ->
            ChatAttachment(
                id = "${id}_img_$idx",
                name = img.alt.ifBlank { "ai_mode_image_${idx + 1}.png" },
                path = img.url,
                isImage = true,
                url = img.url
            )
        }
        _messages.update { list ->
            list.map { m ->
                if (m.id == id) {
                    val existingIdx = m.toolCalls.indexOfFirst { it.toolType == ToolType.GENERATE_IMAGE }
                    val updatedTools = if (existingIdx >= 0) {
                        m.toolCalls.toMutableList().apply {
                            this[existingIdx] = this[existingIdx].copy(images = atts, status = "SUCCESS")
                        }
                    } else {
                        m.toolCalls + ToolCall(name = "Create images", toolType = ToolType.GENERATE_IMAGE, command = "Generated images", status = "SUCCESS", images = atts)
                    }
                    m.copy(toolCalls = updatedTools, attachments = atts)
                } else m
            }
        }
    }

    private fun finishTurn() {
        val id = activeAssistantId
        val st = bridge.state.value
        val err = st.turnError ?: if (st.status == SearchStatus.NEEDS_VERIFY || st.status == SearchStatus.NEEDS_SIGNIN) st.error else null
        val endMs = System.currentTimeMillis()
        var finalText = ""

        if (id != null) {
            _messages.update { currentList ->
                val target = currentList.find { it.id == id }
                if (target != null && target.content.isBlank() && target.attachments.isEmpty() && !err.isNullOrBlank()) {
                    currentList.filterNot { it.id == id }
                } else {
                    currentList.map { m ->
                        if (m.id == id) {
                            val finalContent = appendImageMarkdown(m.content, m.attachments)
                            finalText = finalContent
                            m.copy(
                                content = finalContent,
                                isStreaming = false,
                                thoughtDurationMs = m.thoughtDurationMs ?: (endMs - turnStartedMs).coerceAtLeast(0L),
                                toolCalls = m.toolCalls.map { tc ->
                                    if (tc.status == "RUNNING") tc.copy(status = if (err != null) "FAILED" else "SUCCESS") else tc
                                }
                            )
                        } else m
                    }
                }
            }
        }
        if (!err.isNullOrBlank()) {
            _conversationError.value = err
            attentionReporter("error", turnStartedMs, endMs, "", err)
        } else {
            attentionReporter("done", turnStartedMs, endMs, finalText, "")
        }
        activeAssistantId = null
        activeTurnId = 0L
        _isStreaming.value = false
        _isCurrentChatActivelyRunning.value = false
        persistToDisk(force = true)
    }

    /** Appends AI Mode generated images as markdown blocks so the normal chat feed renders them as images. */
    private fun appendImageMarkdown(content: String, attachments: List<ChatAttachment>): String {
        val blocks = attachments.asSequence()
            .filter { it.isImage }
            .mapNotNull { att ->
                val rawUrl = (att.url?.takeIf { it.isNotBlank() } ?: att.path).trim()
                if (!rawUrl.startsWith("http://") && !rawUrl.startsWith("https://")) return@mapNotNull null
                val url = rawUrl.replace(" ", "%20").replace("(", "%28").replace(")", "%29")
                if (content.contains(url) || content.contains(rawUrl)) return@mapNotNull null
                val alt = att.name.replace(Regex("[\\[\\]\\r\\n]+"), " ").trim().ifBlank { "Image" }
                "![$alt]($url)"
            }
            .distinct()
            .toList()
        if (blocks.isEmpty()) return content
        val base = content.trimEnd()
        val appended = blocks.joinToString("\n\n")
        return if (base.isEmpty()) appended else base + "\n\n" + appended
    }

    private fun ensureConversation(): Conversation {
        val existing = _conversations.value.firstOrNull()
        if (existing != null) return existing
        val created = Conversation(
            id = CONVERSATION_ID,
            title = DEFAULT_TITLE,
            modelId = prefs.selectedModelId.value,
            sessionId = CONVERSATION_ID,
            agent = AgentKind.SEARCH
        )
        _conversations.value = listOf(created)
        return created
    }

    private fun loadFromDisk() {
        val file = storageFile ?: run { ensureConversation(); return }
        val sourceFile = when {
            file.exists() -> file
            else -> File(file.parentFile, "aistudio_chat.json").takeIf { it.exists() }
        }
        if (sourceFile == null) { ensureConversation(); return }
        val loaded = runCatching {
            val raw = sourceFile.readText(Charsets.UTF_8)
            val root = json.parseToJsonElement(raw).jsonObject
            val normalizedRoot = root["conversation"]?.let { convEl ->
                val convObj = convEl.jsonObject
                val rawAgent = convObj["agent"]?.jsonPrimitive?.contentOrNull
                val migratedAgent = AgentKind.fromStoredName(rawAgent)?.name ?: AgentKind.SEARCH.name
                val patchedConv = JsonObject(convObj + ("agent" to JsonPrimitive(migratedAgent)))
                JsonObject(root + ("conversation" to patchedConv))
            } ?: root
            json.decodeFromJsonElement<StoredSearchChat>(normalizedRoot)
        }.getOrNull()
        if (loaded != null) {
            val isLegacy = sourceFile.name == "aistudio_chat.json"
            val conv = loaded.conversation.copy(
                id = if (isLegacy) CONVERSATION_ID else loaded.conversation.id,
                sessionId = if (isLegacy) CONVERSATION_ID else loaded.conversation.sessionId,
                agent = AgentKind.SEARCH,
                isRunning = false
            )
            _conversations.value = listOf(conv)
            _messages.value = loaded.messages.map {
                it.copy(
                    conversationId = if (isLegacy) CONVERSATION_ID else it.conversationId,
                    isStreaming = false
                )
            }
            if (isLegacy) {
                persistToDisk(force = true)
            }
        } else {
            ensureConversation()
        }
    }

    private fun persistToDisk(force: Boolean) {
        val file = storageFile ?: return
        val now = System.currentTimeMillis()
        if (!force && now - lastPersistMs < 500L) return
        lastPersistMs = now
        val conv = _currentConversation.value ?: _conversations.value.firstOrNull() ?: return
        val snapshot = StoredSearchChat(conversation = conv.copy(isRunning = false), messages = _messages.value)
        synchronized(ioLock) {
            runCatching {
                file.parentFile?.mkdirs()
                val tmp = File(file.parentFile, "${file.name}.tmp")
                val encoded = json.encodeToString(snapshot)
                tmp.writeText(encoded, Charsets.UTF_8)
                if (!tmp.renameTo(file)) {
                    file.writeText(encoded, Charsets.UTF_8)
                    tmp.delete()
                }
            }
        }
    }

    private fun toAiModels(models: List<SearchModel>): List<AiModel> {
        val source = models.ifEmpty { SearchPageScript.staticModels }
        return source.mapIndexed { idx, m ->
            AiModel(
                id = m.id,
                displayName = m.label,
                family = ModelFamily.GEMINI,
                description = m.subtitle.ifBlank { "Google Search AI Mode via bridge" },
                isDefault = idx == 0
            )
        }
    }

    @Serializable
    private data class StoredSearchChat(
        val conversation: Conversation,
        val messages: List<ChatMessage>
    )

    companion object {
        const val CONVERSATION_ID = "search-main"
        const val DEFAULT_TITLE = "Search"
    }
}
