package com.example.gemini.data.agent.cli

import android.app.Application
import android.content.Context
import android.util.Log
import com.example.gemini.data.agent.AgentChatBackend
import com.example.gemini.data.agent.AgentSystemPrompts
import com.example.gemini.data.agent.ChatSessionStore
import com.example.gemini.data.agent.opencode.a
import com.example.gemini.data.agent.opencode.long
import com.example.gemini.data.agent.opencode.o
import com.example.gemini.data.agent.opencode.obj
import com.example.gemini.data.agent.opencode.str
import com.example.gemini.data.local.LocalEnvironmentManager
import com.example.gemini.domain.model.AgentKind
import com.example.gemini.domain.model.AiModel
import com.example.gemini.domain.model.ChatMessage
import com.example.gemini.domain.model.Conversation
import com.example.gemini.domain.model.MessageRole
import com.example.gemini.domain.model.ModelFamily
import com.example.gemini.domain.model.ToolCall
import com.example.gemini.domain.model.ToolType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import java.util.UUID

enum class CliAgentState(val label: String) {
    CHECKING("Checking…"),
    READY("Ready"),
    SIGNED_OUT("Setup needed"),
    NOT_INSTALLED("Not installed"),
    DISABLED("Turned off on server"),
    OUTDATED("Server update needed"),
    OFFLINE("Server offline"),
    ERROR("Error");

    val isBlocking: Boolean
        get() = this == NOT_INSTALLED || this == DISABLED || this == OUTDATED || this == OFFLINE
}

data class CliAgentPermissionOption(
    val optionId: String,
    val name: String,
    val kind: String
)

data class CliAgentPendingRequest(
    val key: String,
    val sessionId: String,
    val toolName: String,
    val reason: String,
    val options: List<CliAgentPermissionOption>
)

/**
 * Shared [AgentChatBackend] for Freebuff, Kilo, and Goose.
 */
class CliAgentChatBackend(
    private val application: Application,
    private val backendScope: CoroutineScope,
    private val store: ChatSessionStore,
    override val kind: AgentKind,
    val displayName: String,
    private val client: CliAgentClient = CliAgentClient(CliAgentClient.bridgeIdOf(kind))
) : AgentChatBackend {

    private val prefs = application.getSharedPreferences("cli_agent_${client.agentId}", Context.MODE_PRIVATE)
    private val draftPrefix = "${client.agentId}_draft_"

    private val _conversations = MutableStateFlow<List<Conversation>>(emptyList())
    override val conversations: StateFlow<List<Conversation>> = _conversations.asStateFlow()
    override val currentConversation: StateFlow<Conversation?> = store.currentConversation.asStateFlow()

    private val _messages = MutableStateFlow<List<ChatMessage>>(emptyList())
    override val messages: StateFlow<List<ChatMessage>> = _messages.asStateFlow()

    private val _isStreaming = MutableStateFlow(false)
    override val isStreaming: StateFlow<Boolean> = _isStreaming.asStateFlow()
    val isCurrentChatActivelyRunning: StateFlow<Boolean> = _isStreaming.asStateFlow()

    private val _isLoadingConversation = MutableStateFlow(false)
    override val isLoadingConversation: StateFlow<Boolean> = _isLoadingConversation.asStateFlow()

    private val _conversationError = MutableStateFlow<String?>(null)
    override val conversationError: StateFlow<String?> = _conversationError.asStateFlow()

    private val _state = MutableStateFlow(CliAgentState.CHECKING)
    val state: StateFlow<CliAgentState> = _state.asStateFlow()

    private val _status = MutableStateFlow<CliAgentStatus?>(null)
    val status: StateFlow<CliAgentStatus?> = _status.asStateFlow()

    private val _authState = MutableStateFlow(CliAgentAuthState())
    val authState: StateFlow<CliAgentAuthState> = _authState.asStateFlow()

    private val _loginFlow = MutableStateFlow<CliAgentAuthState?>(null)
    val loginFlow: StateFlow<CliAgentAuthState?> = _loginFlow.asStateFlow()

    private val _availableModels = MutableStateFlow<List<AiModel>>(emptyList())
    val availableModels: StateFlow<List<AiModel>> = _availableModels.asStateFlow()

    private val _isRefreshingModels = MutableStateFlow(false)
    val isRefreshingModels: StateFlow<Boolean> = _isRefreshingModels.asStateFlow()

    private val _selectedModelId = MutableStateFlow(prefs.getString("model", "").orEmpty())
    val selectedModelId: StateFlow<String> = _selectedModelId.asStateFlow()

    private val _availableModes = MutableStateFlow<List<CliAgentModeInfo>>(emptyList())
    val availableModes: StateFlow<List<CliAgentModeInfo>> = _availableModes.asStateFlow()

    private val _selectedModeId = MutableStateFlow(prefs.getString("mode", "").orEmpty())
    val selectedModeId: StateFlow<String> = _selectedModeId.asStateFlow()

    private val _pendingApprovals = MutableStateFlow<List<CliAgentPendingRequest>>(emptyList())
    val pendingApprovals: StateFlow<List<CliAgentPendingRequest>> = _pendingApprovals.asStateFlow()

    private val _isWorkingAuth = MutableStateFlow(false)
    val isWorkingAuth: StateFlow<Boolean> = _isWorkingAuth.asStateFlow()

    private var workspaceDir: String = ""
    private var started = false
    private var wsJob: Job? = null
    private var statusJob: Job? = null
    private var loginPollJob: Job? = null
    private var lastSeq: Long = -1L

    private val liveMessages = mutableListOf<ChatMessage>()

    fun setWorkspaceOfNewChat(path: String) {
        workspaceDir = path.trim()
    }

    fun start() {
        if (started) return
        started = true
        refreshStatus(showProgress = true)
        startSocketLoop()
    }

    fun stop() {
        started = false
        wsJob?.cancel()
        statusJob?.cancel()
        loginPollJob?.cancel()
    }

    fun detach() {
        if (store.currentConversation.value?.agent == kind) {
            _messages.value = emptyList()
            _isStreaming.value = false
        }
    }

    override fun retryConnections() {
        refreshStatus(showProgress = false)
        if (wsJob?.isActive != true && started) {
            startSocketLoop()
        }
    }

    override fun onAppForegrounded() {
        if (!started) return
        refreshStatus(showProgress = false)
        if (wsJob?.isActive != true) {
            startSocketLoop()
        }
        val sid = store.currentConversation.value?.id?.takeIf { !it.startsWith(draftPrefix) }
        if (sid != null) {
            resyncOpenSession(sid)
        }
    }

    private fun resyncOpenSession(sid: String) {
        if (sid.startsWith(draftPrefix)) return
        backendScope.launch(Dispatchers.IO) {
            val (raw, running) = runCatching { client.readSessionState(sid) }.getOrNull() ?: return@launch
            if (store.currentConversation.value?.id != sid) return@launch
            val loaded = mapMessages(sid, raw)
            if (loaded.isEmpty()) return@launch
            synchronized(liveMessages) {
                liveMessages.clear()
                liveMessages.addAll(loaded)
                _messages.value = liveMessages.toList()
            }
            _isStreaming.value = running
        }
    }

    fun refreshStatus(showProgress: Boolean = false) {
        statusJob?.cancel()
        statusJob = backendScope.launch(Dispatchers.IO) {
            if (showProgress) _state.value = CliAgentState.CHECKING
            val st = try {
                client.status()
            } catch (e: CliAgentUnavailableException) {
                _state.value = if (e.disabled) CliAgentState.DISABLED else CliAgentState.OUTDATED
                return@launch
            } catch (e: Throwable) {
                _status.value = CliAgentStatus(agent = client.agentId, display_name = displayName, error = e.message.orEmpty())
                _state.value = CliAgentState.OFFLINE
                return@launch
            }
            _status.value = st
            val auth = runCatching { client.authStatus() }.getOrDefault(CliAgentAuthState(signed_in = st.signed_in))
            _authState.value = auth
            applyCatalog(st)

            _state.value = when {
                !st.installed -> CliAgentState.NOT_INSTALLED
                st.auth_required && !st.allow_anonymous && !auth.signed_in -> CliAgentState.SIGNED_OUT
                !auth.signed_in && st.needs_setup && !st.allow_anonymous -> CliAgentState.SIGNED_OUT
                else -> CliAgentState.READY
            }
            if (_state.value == CliAgentState.READY || st.installed) {
                refreshConversations()
            }
        }
    }

    private fun applyCatalog(st: CliAgentStatus) {
        if (st.models.isNotEmpty()) {
            val mapped = st.models.map { m ->
                AiModel(
                    id = m.id,
                    displayName = m.display_name.ifBlank { m.id },
                    family = ModelFamily.OTHER,
                    supportsThinking = false,
                    description = buildString {
                        append(m.description.ifBlank { displayName })
                        if (m.free && !m.description.contains("free", ignoreCase = true)) append(" · Free")
                    },
                    key = m.id
                )
            }
            _availableModels.value = mapped
            if (_selectedModelId.value.isBlank() || mapped.none { it.id == _selectedModelId.value }) {
                val validServerModel = st.model.takeIf { id -> id.isNotBlank() && mapped.any { it.id == id } }
                val firstFree = st.models.firstOrNull { it.free }?.id
                val next = validServerModel ?: firstFree ?: mapped.first().id
                _selectedModelId.value = next
                prefs.edit().putString("model", next).apply()
            }
        }
        if (st.modes.isNotEmpty()) {
            _availableModes.value = st.modes
            if (_selectedModeId.value.isBlank() || st.modes.none { it.id == _selectedModeId.value }) {
                val next = st.mode.takeIf { it.isNotBlank() } ?: st.modes.first().id
                _selectedModeId.value = next
                prefs.edit().putString("mode", next).apply()
            }
        }
    }

    fun startOAuthLogin(method: String = "") {
        _isWorkingAuth.value = true
        backendScope.launch(Dispatchers.IO) {
            try {
                val res = client.startLogin(method = method)
                _loginFlow.value = res
                if (res.status == "ready" && res.signed_in) {
                    _loginFlow.value = null
                    refreshStatus(showProgress = false)
                } else if (res.status == "pending") {
                    pollLoginLoop()
                }
            } catch (e: Throwable) {
                _loginFlow.value = CliAgentAuthState(status = "error", error = e.message ?: "Login failed")
            } finally {
                _isWorkingAuth.value = false
            }
        }
    }

    fun saveProviderConfig(
        provider: String,
        model: String,
        apiKey: String,
        baseUrl: String,
        onDone: (Result<CliAgentAuthState>) -> Unit = {}
    ) {
        _isWorkingAuth.value = true
        backendScope.launch(Dispatchers.IO) {
            val res = runCatching {
                client.startLogin(
                    method = "provider",
                    provider = provider,
                    model = model,
                    apiKey = apiKey,
                    baseUrl = baseUrl
                )
            }
            _isWorkingAuth.value = false
            res.onSuccess { st ->
                _loginFlow.value = if (st.status == "ready") null else st
                if (st.model.isNotBlank()) {
                    _selectedModelId.value = st.model
                    prefs.edit().putString("model", st.model).apply()
                }
                refreshStatus(showProgress = false)
            }.onFailure { err ->
                _loginFlow.value = CliAgentAuthState(status = "error", error = err.message ?: "Failed saving provider")
            }
            onDone(res)
        }
    }

    private fun pollLoginLoop() {
        loginPollJob?.cancel()
        loginPollJob = backendScope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(1500)
                val st = runCatching { client.pollLoginStatus() }.getOrNull() ?: continue
                _loginFlow.value = st
                if (st.status == "ready" || st.signed_in) {
                    _loginFlow.value = null
                    refreshStatus(showProgress = false)
                    break
                }
                if (st.status == "error" || st.status == "idle") {
                    break
                }
            }
        }
    }

    fun dismissLoginFlow() {
        loginPollJob?.cancel()
        _loginFlow.value = null
    }

    fun checkLoginNow() {
        backendScope.launch(Dispatchers.IO) {
            val st = runCatching { client.pollLoginStatus() }.getOrNull() ?: return@launch
            _loginFlow.value = st
            if (st.status == "ready" || st.signed_in) {
                _loginFlow.value = null
                refreshStatus(showProgress = false)
            }
        }
    }

    fun logout() {
        _isWorkingAuth.value = true
        loginPollJob?.cancel()
        backendScope.launch(Dispatchers.IO) {
            runCatching { client.logout() }
            _loginFlow.value = null
            _authState.value = CliAgentAuthState(signed_in = false, status = "idle")
            _isWorkingAuth.value = false
            refreshStatus(showProgress = false)
        }
    }

    fun restartServer() {
        backendScope.launch(Dispatchers.IO) {
            _state.value = CliAgentState.CHECKING
            client.restart()
            refreshStatus(showProgress = false)
        }
    }

    fun refreshModels() {
        _isRefreshingModels.value = true
        backendScope.launch(Dispatchers.IO) {
            refreshStatus(showProgress = false)
            delay(400)
            _isRefreshingModels.value = false
        }
    }

    fun refreshConversations() {
        backendScope.launch(Dispatchers.IO) {
            val sessions = runCatching { client.listSessions() }.getOrElse {
                Log.w(TAG, "${client.agentId} listSessions: ${it.message}")
                return@launch
            }
            _conversations.value = sessions.map { s ->
                Conversation(
                    id = s.id,
                    title = s.title.ifBlank { "$displayName Chat" },
                    modelId = s.model_id.ifBlank { _selectedModelId.value },
                    sessionId = s.id,
                    createdAt = s.created_at.takeIf { it > 0 } ?: System.currentTimeMillis(),
                    updatedAt = s.updated_at.takeIf { it > 0 } ?: System.currentTimeMillis(),
                    isRunning = s.running,
                    workspaceUri = s.workspace_dir,
                    agent = kind
                )
            }.sortedByDescending { it.updatedAt }
        }
    }

    override fun startNewChat() {
        val draftId = "$draftPrefix${UUID.randomUUID()}"
        synchronized(liveMessages) { liveMessages.clear() }
        val draft = Conversation(
            id = draftId,
            title = "New $displayName Chat",
            modelId = _selectedModelId.value,
            sessionId = draftId,
            workspaceUri = effectiveWorkspace(),
            agent = kind
        )
        store.currentConversation.value = draft
        _messages.value = emptyList()
        _conversationError.value = null
        _isStreaming.value = false
        _pendingApprovals.value = emptyList()
    }

    override fun selectConversation(id: String) {
        val currentId = store.currentConversation.value?.id
        if (id == currentId && _isStreaming.value && !id.startsWith(draftPrefix)) {
            return
        }
        val existing = _conversations.value.find { it.id == id }
        val conv = existing ?: Conversation(
            id = id,
            title = "$displayName Chat",
            modelId = _selectedModelId.value,
            sessionId = id,
            workspaceUri = effectiveWorkspace(),
            agent = kind
        )
        store.currentConversation.value = conv
        _conversationError.value = null
        if (id.startsWith(draftPrefix)) {
            synchronized(liveMessages) { liveMessages.clear() }
            _messages.value = emptyList()
            _isStreaming.value = false
            return
        }
        backendScope.launch(Dispatchers.IO) {
            _isLoadingConversation.value = true
            try {
                val loaded = loadMessages(id)
                synchronized(liveMessages) {
                    liveMessages.clear()
                    liveMessages.addAll(loaded)
                }
                if (store.currentConversation.value?.id == id) {
                    _messages.value = loaded
                    _isStreaming.value = loaded.any { it.isStreaming }
                }
            } catch (e: Throwable) {
                _conversationError.value = e.message ?: "Failed loading $displayName chat"
            } finally {
                _isLoadingConversation.value = false
            }
        }
    }

    suspend fun loadMessages(conversationId: String): List<ChatMessage> {
        if (conversationId.startsWith(draftPrefix)) return emptyList()
        return withContext(Dispatchers.IO) {
            val raw = runCatching { client.readSession(conversationId) }.getOrDefault(emptyList())
            mapMessages(conversationId, raw)
        }
    }

    private fun mapMessages(conversationId: String, raw: List<CliAgentMessage>): List<ChatMessage> =
        raw.map { m ->
            ChatMessage(
                id = m.id.ifBlank { UUID.randomUUID().toString() },
                conversationId = conversationId,
                role = if (m.role == "user") MessageRole.USER else MessageRole.ASSISTANT,
                content = buildString {
                    append(m.content)
                    if (m.error.isNotBlank()) {
                        if (isNotEmpty()) append("\n\n")
                        append("Error: ").append(m.error)
                    }
                },
                thoughtText = m.thought.ifBlank { null },
                toolCalls = m.tools.mapIndexed { idx, t ->
                    ToolCall(
                        id = t.id.ifBlank { "tool_$idx" },
                        name = t.title.ifBlank { t.name },
                        toolType = mapToolType(t.kind.ifBlank { t.name }),
                        command = t.title.ifBlank { t.name },
                        status = t.status,
                        output = t.output,
                        stepIndex = idx
                    )
                },
                isStreaming = m.streaming,
                createdAt = m.created_at.takeIf { it > 0 } ?: System.currentTimeMillis(),
                modelId = m.model_id.ifBlank { _selectedModelId.value }
            )
        }

    override fun sendMessage(content: String) {
        val trimmed = content.trim()
        if (trimmed.isEmpty()) return
        val cur = store.currentConversation.value ?: run {
            startNewChat()
            store.currentConversation.value!!
        }
        _conversationError.value = null
        val isFirst = cur.id.startsWith(draftPrefix) || _messages.value.none { it.role == MessageRole.USER }
        val wireText = AgentSystemPrompts.applyToMessage(kind, trimmed, isFirst)
        val now = System.currentTimeMillis()
        val uMsg = ChatMessage(
            id = "u_${UUID.randomUUID()}",
            conversationId = cur.id,
            role = MessageRole.USER,
            content = trimmed,
            createdAt = now,
            modelId = _selectedModelId.value
        )
        val aMsg = ChatMessage(
            id = "a_${UUID.randomUUID()}",
            conversationId = cur.id,
            role = MessageRole.ASSISTANT,
            content = "",
            isStreaming = true,
            createdAt = now + 1,
            modelId = _selectedModelId.value
        )
        synchronized(liveMessages) {
            // Close any prior streaming assistant bubble so rapid re-sends never show two spinners.
            for (i in liveMessages.indices) {
                val prev = liveMessages[i]
                if (prev.role == MessageRole.ASSISTANT && prev.isStreaming) {
                    val settledTools = prev.toolCalls.map {
                        if (it.status == "RUNNING") it.copy(status = "FAILED") else it
                    }
                    liveMessages[i] = prev.copy(isStreaming = false, toolCalls = settledTools)
                }
            }
            liveMessages.add(uMsg)
            liveMessages.add(aMsg)
            _messages.value = liveMessages.toList()
        }
        _isStreaming.value = true

        backendScope.launch(Dispatchers.IO) {
            try {
                var sid = cur.id
                val ws = cur.workspaceUri.ifBlank { effectiveWorkspace() }
                if (sid.startsWith(draftPrefix)) {
                    val created = client.newSession(ws, _selectedModelId.value, _selectedModeId.value)
                    sid = created.id
                    val newConv = cur.copy(
                        id = sid,
                        sessionId = sid,
                        title = trimmed.take(48),
                        updatedAt = now
                    )
                    _conversations.value = listOf(newConv) + _conversations.value.filterNot { it.id == sid }
                    val stillOnDraft = store.currentConversation.value?.id == cur.id
                    if (stillOnDraft) {
                        synchronized(liveMessages) {
                            for (i in liveMessages.indices) {
                                if (liveMessages[i].conversationId == cur.id) {
                                    liveMessages[i] = liveMessages[i].copy(conversationId = sid)
                                }
                            }
                            _messages.value = liveMessages.toList()
                        }
                        withContext(Dispatchers.Main.immediate) {
                            if (store.currentConversation.value?.id == cur.id) {
                                store.currentConversation.value = newConv
                            }
                        }
                    }
                }
                client.sendPrompt(sid, wireText, ws, _selectedModelId.value, _selectedModeId.value)
            } catch (e: Throwable) {
                Log.e(TAG, "${client.agentId} sendMessage failed: ${e.message}", e)
                _conversationError.value = e.message ?: "Failed sending message to $displayName"
                _isStreaming.value = false
                synchronized(liveMessages) {
                    val lastIdx = liveMessages.indexOfLast { it.role == MessageRole.ASSISTANT && it.isStreaming }
                    if (lastIdx >= 0) {
                        val old = liveMessages[lastIdx]
                        liveMessages[lastIdx] = old.copy(
                            isStreaming = false,
                            content = if (old.content.isBlank()) "Error: ${e.message}" else old.content + "\n\nError: ${e.message}"
                        )
                        _messages.value = liveMessages.toList()
                    }
                }
            }
        }
    }

    override fun stopStreaming() {
        val sid = store.currentConversation.value?.id?.takeIf { !it.startsWith(draftPrefix) } ?: return
        backendScope.launch(Dispatchers.IO) {
            runCatching { client.cancel(sid) }
            _isStreaming.value = false
            synchronized(liveMessages) {
                val idx = liveMessages.indexOfLast { it.role == MessageRole.ASSISTANT && it.isStreaming }
                if (idx >= 0) {
                    liveMessages[idx] = liveMessages[idx].copy(isStreaming = false)
                    _messages.value = liveMessages.toList()
                }
            }
        }
    }

    override fun deleteConversation(id: String) {
        if (id.startsWith(draftPrefix)) {
            if (store.currentConversation.value?.id == id) startNewChat()
            return
        }
        backendScope.launch(Dispatchers.IO) {
            runCatching { client.deleteSession(id) }
            _conversations.value = _conversations.value.filterNot { it.id == id }
            if (store.currentConversation.value?.id == id) startNewChat()
        }
    }

    override fun forkConversation(id: String) {
        startNewChat()
    }

    fun renameConversation(id: String, title: String) {
        val clean = title.trim()
        if (clean.isEmpty()) return
        _conversations.value = _conversations.value.map { if (it.id == id) it.copy(title = clean) else it }
        if (store.currentConversation.value?.id == id) {
            store.currentConversation.value = store.currentConversation.value?.copy(title = clean)
        }
    }

    fun setArchived(id: String, archived: Boolean) {
        _conversations.value = _conversations.value.map { if (it.id == id) it.copy(archived = archived) else it }
    }

    fun regenerate(@Suppress("UNUSED_PARAMETER") messageId: String) {
        val lastUser = _messages.value.lastOrNull { it.role == MessageRole.USER }?.content
        if (!lastUser.isNullOrBlank()) sendMessage(lastUser)
    }

    fun selectModel(modelId: String) {
        val clean = modelId.trim()
        if (clean.isEmpty()) return
        _selectedModelId.value = clean
        prefs.edit().putString("model", clean).apply()
        val sid = store.currentConversation.value?.id?.takeIf { !it.startsWith(draftPrefix) }
        backendScope.launch(Dispatchers.IO) {
            runCatching { client.setModel(sid, clean) }
        }
    }

    fun selectMode(modeId: String) {
        val clean = modeId.trim()
        if (clean.isEmpty()) return
        _selectedModeId.value = clean
        prefs.edit().putString("mode", clean).apply()
        val sid = store.currentConversation.value?.id?.takeIf { !it.startsWith(draftPrefix) }
        backendScope.launch(Dispatchers.IO) {
            runCatching { client.setMode(sid, clean) }
        }
    }

    fun approveRequest(req: CliAgentPendingRequest, allowAlways: Boolean = false) {
        val targetKind = if (allowAlways) "allow_always" else "allow_once"
        val opt = req.options.firstOrNull { it.kind == targetKind } ?: req.options.firstOrNull()
        _pendingApprovals.value = _pendingApprovals.value.filterNot { it.key == req.key }
        backendScope.launch(Dispatchers.IO) {
            runCatching { client.replyPermission(req.key, "selected", opt?.optionId.orEmpty()) }
        }
    }

    fun denyRequest(req: CliAgentPendingRequest) {
        val opt = req.options.firstOrNull { it.kind == "reject_once" }
        _pendingApprovals.value = _pendingApprovals.value.filterNot { it.key == req.key }
        backendScope.launch(Dispatchers.IO) {
            runCatching {
                client.replyPermission(req.key, if (opt != null) "selected" else "cancelled", opt?.optionId.orEmpty())
            }
        }
    }

    private fun startSocketLoop() {
        wsJob?.cancel()
        wsJob = backendScope.launch(Dispatchers.IO) {
            var backoffMs = 1000L
            while (isActive && started) {
                var cleanClose = false
                try {
                    client.events(since = if (lastSeq >= 0) lastSeq + 1L else null).collect { ev ->
                        when (ev) {
                            is CliAgentSocketEvent.Opened -> backoffMs = 1000L
                            is CliAgentSocketEvent.Frame -> handleWsFrame(ev.frame)
                            is CliAgentSocketEvent.Closed -> {
                                cleanClose = true
                                if (ev.disabled) _state.value = CliAgentState.DISABLED
                                else if (ev.outdated) _state.value = CliAgentState.OUTDATED
                            }
                        }
                    }
                } catch (_: Throwable) {
                }
                if (!isActive || !started) break
                delay(if (cleanClose) 2000L else backoffMs)
                backoffMs = (backoffMs * 2).coerceAtMost(15_000L)
            }
        }
    }

    private fun handleWsFrame(frame: JsonObject) {
        val type = frame.str("type")
        if (type == "bridge_state") {
            frame.o("state")?.long("next_seq")?.let { if (lastSeq < 0) lastSeq = it - 1L }
            val sid = store.currentConversation.value?.id?.takeIf { !it.startsWith(draftPrefix) }
            if (sid != null && _isStreaming.value) {
                resyncOpenSession(sid)
            }
            return
        }
        if (type != "bridge_line") return
        frame.long("seq")?.let { if (it > lastSeq) lastSeq = it }
        val key = frame.str("key").orEmpty()
        val data = frame.o("data") ?: return
        val method = data.str("method") ?: return
        val params = data.o("params") ?: JsonObject(emptyMap())

        if (method == "interaction/requestPermission") {
            val sid = params.str("sessionId").orEmpty()
            if (sid.isNotBlank() && sid == store.currentConversation.value?.id && key.isNotBlank()) {
                val opts = params.a("options").orEmpty().mapNotNull { el ->
                    val o = el.obj() ?: return@mapNotNull null
                    CliAgentPermissionOption(
                        optionId = o.str("optionId").orEmpty(),
                        name = o.str("name").orEmpty(),
                        kind = o.str("kind").orEmpty()
                    )
                }
                val req = CliAgentPendingRequest(
                    key = key,
                    sessionId = sid,
                    toolName = params.str("toolName") ?: "tool",
                    reason = params.str("reason").orEmpty(),
                    options = opts
                )
                _pendingApprovals.value = _pendingApprovals.value.filterNot { it.key == key } + req
            }
            return
        }

        if (method != "session/event") return
        val sid = params.str("sessionId").orEmpty()
        val evType = params.str("type").orEmpty()
        val payload = params.o("payload") ?: JsonObject(emptyMap())

        if (evType == "permission.resolved") {
            _pendingApprovals.value = _pendingApprovals.value.filterNot { it.sessionId == sid }
            return
        }
        if (sid != store.currentConversation.value?.id) return

        synchronized(liveMessages) {
            fun ensureAssistant(): Int {
                val idx = liveMessages.indexOfLast { it.role == MessageRole.ASSISTANT && it.isStreaming }
                if (idx >= 0) return idx
                val msg = ChatMessage(
                    id = "a_${UUID.randomUUID()}",
                    conversationId = sid,
                    role = MessageRole.ASSISTANT,
                    content = "",
                    isStreaming = true,
                    createdAt = System.currentTimeMillis(),
                    modelId = _selectedModelId.value
                )
                liveMessages.add(msg)
                return liveMessages.lastIndex
            }
            when (evType) {
                "turn.started" -> {
                    _isStreaming.value = true
                    payload.str("title")?.takeIf { it.isNotBlank() }?.let { t ->
                        _conversations.value = _conversations.value.map { if (it.id == sid) it.copy(title = t, isRunning = true) else it }
                        store.currentConversation.value?.let { if (it.id == sid) store.currentConversation.value = it.copy(title = t) }
                    }
                }
                "text.delta" -> {
                    val delta = payload.str("delta").orEmpty()
                    if (delta.isNotEmpty()) {
                        val idx = ensureAssistant()
                        liveMessages[idx] = liveMessages[idx].copy(content = liveMessages[idx].content + delta)
                        _messages.value = liveMessages.toList()
                    }
                }
                "text.replace" -> {
                    val txt = payload.str("text").orEmpty()
                    val idx = ensureAssistant()
                    liveMessages[idx] = liveMessages[idx].copy(content = txt)
                    _messages.value = liveMessages.toList()
                }
                "thought.delta" -> {
                    val delta = payload.str("delta").orEmpty()
                    if (delta.isNotEmpty()) {
                        val idx = ensureAssistant()
                        val curThought = liveMessages[idx].thoughtText.orEmpty() + delta
                        liveMessages[idx] = liveMessages[idx].copy(thoughtText = curThought)
                        _messages.value = liveMessages.toList()
                    }
                }
                "thought.replace" -> {
                    val txt = payload.str("text").orEmpty()
                    val idx = ensureAssistant()
                    liveMessages[idx] = liveMessages[idx].copy(thoughtText = txt.ifBlank { null })
                    _messages.value = liveMessages.toList()
                }
                "tool.update" -> {
                    val callId = payload.str("toolCallId").orEmpty()
                    if (callId.isNotEmpty()) {
                        val idx = ensureAssistant()
                        val title = payload.str("title").orEmpty().ifBlank { "tool" }
                        val kindStr = payload.str("kind").orEmpty()
                        val status = payload.str("status").orEmpty().ifBlank { "RUNNING" }
                        val out = payload.str("output").orEmpty()
                        val tools = liveMessages[idx].toolCalls.toMutableList()
                        val existing = tools.indexOfFirst { it.id == callId }
                        val updated = ToolCall(
                            id = callId,
                            name = title,
                            toolType = mapToolType(kindStr.ifBlank { title }),
                            command = title,
                            status = status,
                            output = out,
                            stepIndex = if (existing >= 0) tools[existing].stepIndex else tools.size
                        )
                        if (existing >= 0) tools[existing] = updated else tools.add(updated)
                        liveMessages[idx] = liveMessages[idx].copy(toolCalls = tools)
                        _messages.value = liveMessages.toList()
                    }
                }
                "turn.completed" -> {
                    val idx = liveMessages.indexOfLast { it.role == MessageRole.ASSISTANT }
                    if (idx >= 0) {
                        val resp = payload.str("response").orEmpty()
                        val thought = payload.str("thought").orEmpty()
                        val resultType = payload.str("resultType").orEmpty()
                        val errText = payload.str("error").orEmpty()
                        val finalToolStatus = if (resultType == "cancelled") "FAILED" else "SUCCESS"
                        val cur = liveMessages[idx]
                        val nextContent = when {
                            resp.isNotBlank() -> resp
                            cur.content.isNotBlank() -> cur.content
                            errText.isNotBlank() -> "Error: $errText"
                            else -> cur.content
                        }
                        val nextTools = cur.toolCalls.map {
                            if (it.status == "RUNNING") it.copy(status = finalToolStatus) else it
                        }
                        liveMessages[idx] = cur.copy(
                            content = nextContent,
                            thoughtText = if (thought.isNotBlank()) thought else cur.thoughtText,
                            toolCalls = nextTools,
                            isStreaming = false
                        )
                        _messages.value = liveMessages.toList()
                    }
                    _isStreaming.value = false
                    _conversations.value = _conversations.value.map { if (it.id == sid) it.copy(isRunning = false) else it }
                }
                "turn.failed" -> {
                    val err = payload.str("error").orEmpty().ifBlank { "Turn failed" }
                    val idx = ensureAssistant()
                    val cur = liveMessages[idx]
                    liveMessages[idx] = cur.copy(
                        content = if (cur.content.isBlank()) "Error: $err" else cur.content + "\n\nError: $err",
                        isStreaming = false
                    )
                    _messages.value = liveMessages.toList()
                    _conversationError.value = err
                    _isStreaming.value = false
                    _conversations.value = _conversations.value.map { if (it.id == sid) it.copy(isRunning = false) else it }
                }
            }
        }
    }

    private fun effectiveWorkspace(): String =
        workspaceDir.ifBlank { LocalEnvironmentManager.getProjectsDir(application).absolutePath }

    companion object {
        private const val TAG = "CliAgentChatBackend"

        private fun mapToolType(name: String): ToolType = when (name.lowercase()) {
            "execute", "command", "bash", "shell" -> ToolType.BASH
            "read", "view_file" -> ToolType.VIEW_FILE
            "edit", "write", "delete" -> ToolType.EDIT_FILE
            "search", "grep" -> ToolType.GREP_SEARCH
            "fetch", "web" -> ToolType.READ_URL
            else -> ToolType.MCP
        }
    }
}
