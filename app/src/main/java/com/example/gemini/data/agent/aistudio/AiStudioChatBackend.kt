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
    private val sessionStore: ChatSessionStore? = null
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

    private val _isRefreshingModels = MutableStateFlow(false)
    val isRefreshingModels: StateFlow<Boolean> = _isRefreshingModels.asStateFlow()

    val isCurrentChatActivelyRunning: StateFlow<Boolean> = _isStreaming.asStateFlow()

    val bridgeState: StateFlow<AiStudioBridgeState> = bridge.state

    @Volatile
    private var activeAssistantMessageId: String? = null

    init {
        loadFromDisk()
        scope.launch {
            bridge.state.collect { st ->
                _availableModels.value = toAiModels(st.models)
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
                        if (_conversationError.value?.contains("Sign in", ignoreCase = true) == true ||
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
            bridge.deltas.collect { chunk ->
                if (chunk.isEmpty()) return@collect
                appendAssistantDelta(chunk)
            }
        }
        scope.launch {
            bridge.done.collect {
                finishActiveAssistant()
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
        stopStreaming()
        _currentConversation.value = null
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

    fun setPageUrl(url: String) {
        val normalized = AiStudioPreferences.normalizeUrl(url)
        prefs.setPageUrl(normalized)
        scope.launch { bridge.ensurePage(normalized) }
    }

    fun loadMessages(conversationId: String): List<ChatMessage> {
        return if (conversationId == _currentConversation.value?.id) _messages.value else emptyList()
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
        setActiveConversation(conv)
        _messages.value = emptyList()
        _conversationError.value = null
        _isLoadingConversation.value = false
        persistToDisk()
    }

    override fun selectConversation(id: String) {
        val conv = ensureConversation(syncStore = true)
        setActiveConversation(conv)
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
        val trimmed = content.trim()
        if (trimmed.isEmpty()) return

        val conv = ensureConversation()
        val now = System.currentTimeMillis()
        val userMsg = ChatMessage(
            id = UUID.randomUUID().toString(),
            conversationId = conv.id,
            role = MessageRole.USER,
            content = trimmed,
            createdAt = now
        )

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
            isStreaming = true,
            modelId = prefs.selectedModelId.value,
            createdAt = now + 1L
        )
        activeAssistantMessageId = assistantId
        _conversationError.value = null
        _messages.value = _messages.value + userMsg + assistantMsg
        _isStreaming.value = true
        touchConversation(conv, now, isRunning = true)
        persistToDisk()
        bridge.send(trimmed)
    }

    override fun stopStreaming() {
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

    override fun clearTransientNetworkError() {
        val err = _conversationError.value.orEmpty()
        if (err.contains("timed out", ignoreCase = true) || err.contains("offline", ignoreCase = true)) {
            _conversationError.value = null
        }
    }

    private fun ensureConversation(syncStore: Boolean = true): Conversation {
        val existing = _currentConversation.value ?: _conversations.value.firstOrNull()
        if (existing != null) {
            if (_currentConversation.value == null && syncStore) {
                setActiveConversation(existing)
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
            setActiveConversation(created)
        } else {
            _conversations.value = listOf(created)
        }
        return created
    }

    private fun setActiveConversation(conv: Conversation) {
        _currentConversation.value = conv
        replaceConversationInList(conv)
        if (sessionStore != null) {
            sessionStore.currentConversation.value = conv
        }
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

        if (idx >= 0) {
            val current = list[idx]
            val updated = current.copy(content = current.content + chunk, isStreaming = true)
            _messages.value = list.toMutableList().also { it[idx] = updated }
        } else {
            val newId = UUID.randomUUID().toString()
            activeAssistantMessageId = newId
            val assistantMsg = ChatMessage(
                id = newId,
                conversationId = conv.id,
                role = MessageRole.ASSISTANT,
                content = chunk,
                isStreaming = true,
                modelId = prefs.selectedModelId.value,
                createdAt = System.currentTimeMillis()
            )
            _messages.value = list + assistantMsg
        }
        _isStreaming.value = true
    }

    private fun finishActiveAssistant() {
        val targetId = activeAssistantMessageId
        activeAssistantMessageId = null
        val list = _messages.value
        var changed = false
        val updated = list.mapNotNull { msg ->
            val isTarget = (targetId != null && msg.id == targetId) || (msg.role == MessageRole.ASSISTANT && msg.isStreaming)
            if (!isTarget) {
                msg
            } else {
                changed = true
                if (msg.content.isEmpty() && _conversationError.value != null) {
                    null
                } else {
                    msg.copy(isStreaming = false)
                }
            }
        }
        if (changed) {
            _messages.value = updated
        }
        _isStreaming.value = false
        _currentConversation.value?.let { touchConversation(it, System.currentTimeMillis(), isRunning = false) }
        persistToDisk()
    }

    private fun abortActiveAssistant(errorMessage: String, dropEmptyAssistant: Boolean) {
        val targetId = activeAssistantMessageId
        activeAssistantMessageId = null
        _conversationError.value = errorMessage
        val list = _messages.value
        _messages.value = list.mapNotNull { msg ->
            val isTarget = (targetId != null && msg.id == targetId) || (msg.role == MessageRole.ASSISTANT && msg.isStreaming)
            if (!isTarget) {
                msg
            } else if (dropEmptyAssistant && msg.content.isEmpty()) {
                null
            } else {
                msg.copy(isStreaming = false)
            }
        }
        _isStreaming.value = false
        _currentConversation.value?.let { touchConversation(it, System.currentTimeMillis(), isRunning = false) }
        persistToDisk()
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
