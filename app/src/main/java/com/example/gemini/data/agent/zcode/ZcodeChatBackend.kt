package com.example.gemini.data.agent.zcode

import android.app.Application
import android.util.Log
import com.example.gemini.data.agent.AgentChatBackend
import com.example.gemini.data.agent.AgentSystemPrompts
import com.example.gemini.data.agent.ChatSessionStore
import com.example.gemini.data.agent.opencode.a
import com.example.gemini.data.agent.opencode.bool
import com.example.gemini.data.agent.opencode.long
import com.example.gemini.data.agent.opencode.o
import com.example.gemini.data.agent.opencode.obj
import com.example.gemini.data.agent.opencode.str
import com.example.gemini.data.local.LocalEnvironmentManager
import com.example.gemini.domain.model.AgentKind
import com.example.gemini.domain.model.AiModel
import com.example.gemini.domain.model.ChatMessage
import com.example.gemini.domain.model.Conversation
import com.example.gemini.domain.model.ModelFamily
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID

enum class ZcodeState(val label: String) {
    CHECKING("Checking…"),
    READY("Ready"),
    SIGNED_OUT("Not signed in"),
    NOT_INSTALLED("Not installed"),
    NODE_MISSING("Node.js 24+ needed"),
    DISABLED("Turned off on server"),
    OUTDATED("Server update needed"),
    OFFLINE("Server offline"),
    ERROR("Error");

    val isBlocking: Boolean
        get() = this == NOT_INSTALLED || this == NODE_MISSING || this == DISABLED || this == OUTDATED || this == OFFLINE
}

data class ZcodePendingRequest(
    val key: String,
    val method: String,
    val sessionId: String,
    val toolName: String,
    val summary: String,
    val reason: String,
    val options: List<JsonObject>
)

/**
 * ZCode coding agent backend (`AgentKind.ZCODE`), backed by `agy_ide_bridge/pkg/zcode/` (`/api/zcode/`).
 */
class ZcodeChatBackend(
    private val application: Application,
    private val backendScope: CoroutineScope,
    private val store: ChatSessionStore,
    val prefs: ZcodePreferences,
    private val client: ZcodeBridgeClient = ZcodeBridgeClient(),
    private val rememberChoices: Boolean = true,
    private val skipQuestions: Boolean = false
) : AgentChatBackend {

    override val kind: AgentKind = AgentKind.ZCODE
    fun apiClient(): ZcodeBridgeClient = client

    private val _conversations = MutableStateFlow<List<Conversation>>(emptyList())
    override val conversations: StateFlow<List<Conversation>> = _conversations.asStateFlow()
    override val currentConversation: StateFlow<Conversation?> = store.currentConversation.asStateFlow()

    private val _messages = MutableStateFlow<List<ChatMessage>>(emptyList())
    override val messages: StateFlow<List<ChatMessage>> = _messages.asStateFlow()

    private val _conversationError = MutableStateFlow<String?>(null)
    override val conversationError: StateFlow<String?> = _conversationError.asStateFlow()

    private val _isStreaming = MutableStateFlow(false)
    override val isStreaming: StateFlow<Boolean> = _isStreaming.asStateFlow()
    val isCurrentChatActivelyRunning: StateFlow<Boolean> = _isStreaming.asStateFlow()

    private val _isLoadingConversation = MutableStateFlow(false)
    override val isLoadingConversation: StateFlow<Boolean> = _isLoadingConversation.asStateFlow()

    private val _state = MutableStateFlow(ZcodeState.CHECKING)
    val state: StateFlow<ZcodeState> = _state.asStateFlow()

    private val _status = MutableStateFlow<ZcodeStatus?>(null)
    val status: StateFlow<ZcodeStatus?> = _status.asStateFlow()

    private val _authState = MutableStateFlow(ZcodeAuthLoginState())
    val authState: StateFlow<ZcodeAuthLoginState> = _authState.asStateFlow()

    private val _loginFlow = MutableStateFlow<ZcodeAuthLoginState?>(null)
    val loginFlow: StateFlow<ZcodeAuthLoginState?> = _loginFlow.asStateFlow()

    private val _providersResp = MutableStateFlow(ZcodeProvidersResponse())
    val providersResp: StateFlow<ZcodeProvidersResponse> = _providersResp.asStateFlow()

    val chatState: StateFlow<ZcodeState> = combine(_state, _providersResp) { st, pr ->
        if (st == ZcodeState.SIGNED_OUT && pr.providers.any { it.enabled && it.models.isNotEmpty() }) {
            ZcodeState.READY
        } else st
    }.stateIn(backendScope, SharingStarted.Eagerly, ZcodeState.CHECKING)

    private val _availableModels = MutableStateFlow<List<AiModel>>(defaultFallbackCatalog())
    val availableModels: StateFlow<List<AiModel>> = _availableModels.asStateFlow()

    private val _slashCommands = MutableStateFlow(DEFAULT_SLASH_COMMANDS)
    val slashCommands: StateFlow<List<com.example.gemini.data.remote.SlashCommandItem>> = _slashCommands.asStateFlow()

    private val _isRefreshingModels = MutableStateFlow(false)
    val isRefreshingModels: StateFlow<Boolean> = _isRefreshingModels.asStateFlow()

    private val _selectedModelId = MutableStateFlow(prefs.model.value)
    val selectedModelId: StateFlow<String> = _selectedModelId.asStateFlow()

    private val _thoughtLevel = MutableStateFlow(prefs.thoughtLevel.value)
    val thoughtLevel: StateFlow<String> = _thoughtLevel.asStateFlow()

    private val _supportedThoughtLevels = MutableStateFlow(listOf("disabled", "enabled"))
    val supportedThoughtLevels: StateFlow<List<String>> = _supportedThoughtLevels.asStateFlow()

    val permissionMode: StateFlow<String> = prefs.permissionMode

    private val _pendingApprovals = MutableStateFlow<List<ZcodePendingRequest>>(emptyList())
    val pendingApprovals: StateFlow<List<ZcodePendingRequest>> = _pendingApprovals.asStateFlow()

    private val _installJob = MutableStateFlow<ZcodeCliJob?>(null)
    val installJob: StateFlow<ZcodeCliJob?> = _installJob.asStateFlow()

    private val _isSigningOut = MutableStateFlow(false)
    val isSigningOut: StateFlow<Boolean> = _isSigningOut.asStateFlow()

    private val _isRefreshingAuth = MutableStateFlow(false)
    val isRefreshingAuth: StateFlow<Boolean> = _isRefreshingAuth.asStateFlow()

    private var workspaceDir: String = ""
    private var started = false
    private var wsJob: Job? = null
    private var statusJob: Job? = null
    private var refreshAuthJob: Job? = null
    private var loginPollJob: Job? = null
    private var installPollJob: Job? = null
    private var lastSeq: Long = -1L

    private val transcript = ZcodeTranscript()
    private val modelReasoningMap = mutableMapOf<String, List<String>>()
    private var hasLiveSessionModels = false
    private var cachedLiveSessionModels: List<AiModel> = emptyList()
    private var cachedProviderModels: List<AiModel> = emptyList()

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
        refreshAuthJob?.cancel()
        loginPollJob?.cancel()
        installPollJob?.cancel()
    }

    fun detach() {
        if (store.currentConversation.value?.agent == AgentKind.ZCODE) {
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
    }

    fun refreshStatus(showProgress: Boolean = false) {
        statusJob?.cancel()
        statusJob = backendScope.launch(Dispatchers.IO) {
            if (showProgress) _state.value = ZcodeState.CHECKING
            runCatching {
                LocalEnvironmentManager.extractZcodeRuntimeAsset(application)
            }
            val st = try {
                client.status()
            } catch (e: ZcodeUnavailableException) {
                _state.value = if (e.disabled) ZcodeState.DISABLED else ZcodeState.OUTDATED
                return@launch
            } catch (e: Throwable) {
                _status.value = ZcodeStatus(error = e.message)
                _state.value = ZcodeState.OFFLINE
                return@launch
            }
            _status.value = st
            val auth = runCatching { client.authStatus() }.getOrDefault(ZcodeAuthLoginState())
            _authState.value = auth
            if (auth.verified && st.signed_in && _loginFlow.value?.status == "error") {
                _loginFlow.value = null
            }
            val provs = runCatching { client.providers() }.getOrDefault(ZcodeProvidersResponse())
            _providersResp.value = provs
            if (!st.signed_in && provs.providers.none { it.enabled && it.models.isNotEmpty() }) {
                hasLiveSessionModels = false
            }
            rebuildCatalogFromProviders(provs)

            _state.value = when {
                st.node_missing -> ZcodeState.NODE_MISSING
                !st.installed -> ZcodeState.NOT_INSTALLED
                !st.signed_in && provs.providers.none { it.enabled && it.models.isNotEmpty() } -> ZcodeState.SIGNED_OUT
                else -> ZcodeState.READY
            }
            if (_state.value == ZcodeState.READY) {
                refreshConversations()
            }
        }
    }

    fun installOrRepairRuntime() {
        backendScope.launch(Dispatchers.IO) {
            runCatching { LocalEnvironmentManager.extractZcodeRuntimeAsset(application) }
            try {
                val job = client.startCliInstall()
                _installJob.value = job
                installPollJob?.cancel()
                installPollJob = backendScope.launch(Dispatchers.IO) {
                    while (isActive) {
                        delay(1000)
                        val cur = client.cliJob()
                        _installJob.value = cur
                        if (cur == null || !cur.running) {
                            refreshStatus(showProgress = false)
                            break
                        }
                    }
                }
            } catch (e: Throwable) {
                _installJob.value = ZcodeCliJob(
                    kind = "install",
                    running = false,
                    exit_code = 1,
                    log = e.message ?: "Install failed"
                )
            }
        }
    }

    fun startOAuthLogin(provider: String) {
        backendScope.launch(Dispatchers.IO) {
            runCatching { LocalEnvironmentManager.extractZcodeRuntimeAsset(application) }
            try {
                val startedLogin = client.startOAuthLogin(provider)
                _loginFlow.value = startedLogin
                loginPollJob?.cancel()
                loginPollJob = backendScope.launch(Dispatchers.IO) {
                    while (isActive) {
                        delay(1500)
                        val st = client.pollOAuthLogin()
                        _loginFlow.value = st
                        if (st.status == "ready" || st.status == "error" || st.status == "idle") {
                            if (st.status == "ready") {
                                _loginFlow.value = null
                            }
                            refreshStatus(showProgress = false)
                            break
                        }
                    }
                }
            } catch (e: Throwable) {
                _loginFlow.value = ZcodeAuthLoginState(
                    provider = provider,
                    status = "error",
                    error = e.message ?: "Failed starting login"
                )
            }
        }
    }

    fun dismissLoginFlow() {
        _loginFlow.value = null
        loginPollJob?.cancel()
    }

    fun logout() {
        if (_isSigningOut.value) return
        statusJob?.cancel()
        refreshAuthJob?.cancel()
        _isRefreshingAuth.value = false
        loginPollJob?.cancel()
        _isSigningOut.value = true
        // Optimistic clear so UI never flickers back to "Connected" while logout runs
        _status.value = _status.value?.copy(signed_in = false, user = null)
        _authState.value = ZcodeAuthLoginState(signed_in = false, verified = false)
        _loginFlow.value = null
        hasLiveSessionModels = false
        backendScope.launch(Dispatchers.IO) {
            try {
                runCatching { client.logout() }
            } finally {
                _isSigningOut.value = false
                refreshStatus(showProgress = false)
            }
        }
    }

    fun refreshAccountStatus() {
        if (_isRefreshingAuth.value || _isSigningOut.value) return
        _isRefreshingAuth.value = true
        refreshAuthJob?.cancel()
        refreshAuthJob = backendScope.launch(Dispatchers.IO) {
            try {
                val st = runCatching { client.status() }.getOrNull()
                if (_isSigningOut.value) return@launch
                if (st != null) _status.value = st
                val auth = runCatching { client.authStatus(refresh = true) }.getOrNull()
                if (_isSigningOut.value) return@launch
                if (auth != null) {
                    _authState.value = auth
                    if (auth.verified && auth.signed_in && _loginFlow.value?.status == "error") {
                        _loginFlow.value = null
                    }
                }
                val provs = runCatching { client.providers() }.getOrNull()
                if (_isSigningOut.value) return@launch
                if (provs != null) {
                    _providersResp.value = provs
                    rebuildCatalogFromProviders(provs)
                }
                val effSt = _status.value
                val effProvs = _providersResp.value
                if (effSt != null) {
                    _state.value = when {
                        effSt.node_missing -> ZcodeState.NODE_MISSING
                        !effSt.installed -> ZcodeState.NOT_INSTALLED
                        !effSt.signed_in && effProvs.providers.none { it.enabled && it.models.isNotEmpty() } -> ZcodeState.SIGNED_OUT
                        else -> ZcodeState.READY
                    }
                }
            } finally {
                _isRefreshingAuth.value = false
            }
        }
    }

    fun saveProvider(
        providerId: String,
        templateId: String,
        name: String,
        baseUrl: String,
        apiType: String,
        accessType: String,
        apiKey: String,
        models: List<String>,
        setDefault: Boolean,
        onDone: (Result<Unit>) -> Unit = {}
    ) {
        backendScope.launch(Dispatchers.IO) {
            val res = runCatching {
                val payload = buildJsonObject {
                    put("provider_id", providerId)
                    put("template_id", templateId)
                    put("name", name)
                    put("base_url", baseUrl)
                    put("api_type", apiType)
                    put("access_type", accessType)
                    put("api_key", apiKey)
                    put("models", buildJsonArray { models.forEach { add(JsonPrimitive(it)) } })
                    put("set_default", setDefault)
                }
                client.saveProvider(payload)
                hasLiveSessionModels = false
                refreshStatus(showProgress = false)
            }
            onDone(res)
        }
    }

    fun deleteProvider(providerId: String, onDone: (Result<Unit>) -> Unit = {}) {
        backendScope.launch(Dispatchers.IO) {
            val res = runCatching {
                client.deleteProvider(providerId)
                hasLiveSessionModels = false
                refreshStatus(showProgress = false)
            }
            onDone(res)
        }
    }

    fun testProvider(
        providerId: String,
        baseUrl: String,
        apiType: String,
        apiKey: String,
        model: String,
        onDone: (ZcodeProviderTestResponse) -> Unit
    ) {
        backendScope.launch(Dispatchers.IO) {
            val resp = client.testProvider(buildJsonObject {
                put("provider_id", providerId)
                put("base_url", baseUrl)
                put("api_type", apiType)
                put("api_key", apiKey)
                put("model", model)
            })
            onDone(resp)
        }
    }

    suspend fun refreshSessions() {
        val dir = effectiveWorkspace()
        val res = client.rpc(
            "session/list",
            buildJsonObject {
                if (dir.isNotBlank()) {
                    put("workspace", buildJsonObject {
                        put("workspacePath", dir)
                        put("workspaceKey", dir)
                    })
                }
                put("limit", 40)
            }
        ).obj() ?: return
        val sessions = res.a("sessions").orEmpty()
        val mapped = sessions.mapNotNull { el ->
            val s = el.obj() ?: return@mapNotNull null
            val sid = s.str("sessionId") ?: s.str("id") ?: return@mapNotNull null
            val ws = s.o("workspace")?.str("workspacePath").orEmpty()
            val title = s.str("title")?.takeIf { it.isNotBlank() } ?: "ZCode Chat"
            Conversation(
                id = sid,
                title = title,
                modelId = _selectedModelId.value,
                sessionId = sid,
                createdAt = s.long("createdAt") ?: System.currentTimeMillis(),
                updatedAt = s.long("updatedAt") ?: System.currentTimeMillis(),
                isRunning = s.str("status") == "running",
                workspaceUri = ws,
                agent = AgentKind.ZCODE
            )
        }.sortedByDescending { it.updatedAt }
        _conversations.value = mapped
    }

    fun refreshConversations() {
        backendScope.launch(Dispatchers.IO) {
            try {
                refreshSessions()
            } catch (e: Throwable) {
                Log.w(TAG, "refreshConversations: ${e.message}")
            }
        }
    }

    suspend fun createChatNow(projectPath: String? = null, modelId: String? = null): String {
        startNewChat()
        projectPath?.takeIf { it.isNotBlank() }?.let { setWorkspaceOfNewChat(it) }
        modelId?.takeIf { it.isNotBlank() }?.let { selectModel(it) }
        val cur = store.currentConversation.value ?: error("Could not create ZCode chat")
        val ws = cur.workspaceUri.ifBlank { effectiveWorkspace() }
        return withContext(Dispatchers.IO) {
            val createParams = buildJsonObject {
                if (ws.isNotBlank()) {
                    put("workspace", buildJsonObject {
                        put("workspacePath", ws)
                        put("workspaceKey", ws)
                    })
                }
                put("mode", prefs.permissionMode.value)
                put("titleGenerationEnabled", true)
            }
            val created = client.rpc("session/create", createParams).obj()
                ?: throw ZcodeRpcException("Empty session/create response")
            val realSid = created.o("session")?.str("sessionId")
                ?: throw ZcodeRpcException("Missing sessionId from ZCode")
            runCatching {
                client.rpc(
                    "session/subscribe",
                    buildJsonObject {
                        put("sessionId", realSid)
                        put("deliveryKind", "desktop-continuous")
                        put("includeSnapshot", true)
                    }
                )
            }
            applySettingsFromResult(created)
            val selectedRef = ZcodePreferences.splitModelRef(_selectedModelId.value)
            if (selectedRef != null) {
                val setRes = sendSetModelRpc(realSid, selectedRef.first, selectedRef.second, _thoughtLevel.value)
                if (setRes.isFailure) {
                    val availModels = created.o("settings")?.o("model")?.a("available").orEmpty()
                    val msg = if (availModels.isEmpty()) {
                        "No ZCode model is available for this session. Sign in again under ZCode → Account or add an API key provider under ZCode → Providers."
                    } else {
                        setRes.exceptionOrNull()?.message ?: "Failed to select ZCode model"
                    }
                    throw ZcodeRpcException(msg)
                }
            }
            transcript.sessionId = realSid
            val newConv = cur.copy(id = realSid, sessionId = realSid, title = "ZCode Chat")
            store.currentConversation.value = newConv
            _conversations.value = listOf(newConv) + _conversations.value.filterNot { it.id == realSid }
            realSid
        }
    }

    suspend fun interrupt(sessionId: String): Result<Unit> = runCatching {
        withContext(Dispatchers.IO) {
            client.rpc("session/stop", buildJsonObject { put("sessionId", sessionId) })
        }
        Unit
    }

    fun effortsOf(modelId: String): List<String> = modelReasoningMap[modelId].orEmpty()

    fun defaultEffortOf(modelId: String): String? = effortsOf(modelId).lastOrNull()

    suspend fun switchModelOf(sessionId: String, modelId: String, effort: String? = null): Result<Unit> {
        val ref = ZcodePreferences.splitModelRef(modelId)
            ?: return Result.failure(IllegalArgumentException("Pick a model as provider/model"))
        return withContext(Dispatchers.IO) {
            sendSetModelRpc(sessionId, ref.first, ref.second, effort ?: _thoughtLevel.value)
        }
    }

    override fun startNewChat() {
        val draftId = "zcode_draft_${UUID.randomUUID()}"
        transcript.reset(draftId)
        val draft = Conversation(
            id = draftId,
            title = "New ZCode Chat",
            modelId = _selectedModelId.value,
            sessionId = draftId,
            workspaceUri = effectiveWorkspace(),
            agent = AgentKind.ZCODE
        )
        store.currentConversation.value = draft
        _messages.value = emptyList()
        _conversationError.value = null
        _isStreaming.value = false
        _pendingApprovals.value = emptyList()
    }

    override fun selectConversation(id: String) {
        val existing = _conversations.value.find { it.id == id }
        val conv = existing ?: Conversation(
            id = id,
            title = "ZCode Chat",
            modelId = _selectedModelId.value,
            sessionId = id,
            workspaceUri = effectiveWorkspace(),
            agent = AgentKind.ZCODE
        )
        store.currentConversation.value = conv
        _conversationError.value = null
        if (id.startsWith("zcode_draft_")) {
            transcript.reset(id)
            _messages.value = emptyList()
            _isStreaming.value = false
            return
        }
        backendScope.launch(Dispatchers.IO) {
            _isLoadingConversation.value = true
            try {
                transcript.reset(id)
                val ws = conv.workspaceUri.ifBlank { effectiveWorkspace() }
                val res = client.rpc(
                    "session/resume",
                    buildJsonObject {
                        put("sessionId", id)
                        if (ws.isNotBlank()) {
                            put("workspace", buildJsonObject {
                                put("workspacePath", ws)
                                put("workspaceKey", ws)
                            })
                        }
                    }
                ).obj()
                runCatching {
                    client.rpc(
                        "session/subscribe",
                        buildJsonObject {
                            put("sessionId", id)
                            put("deliveryKind", "desktop-continuous")
                            put("includeSnapshot", true)
                        }
                    )
                }
                val readRes = client.rpc("session/read", buildJsonObject { put("sessionId", id) }).obj() ?: res
                readRes?.let { applySessionMetadataAndMessages(id, it) }
            } catch (e: Throwable) {
                _conversationError.value = e.message ?: "Failed to load ZCode session"
            } finally {
                _isLoadingConversation.value = false
            }
        }
    }

    override fun sendMessage(content: String) {
        val trimmed = content.trim()
        if (trimmed.isEmpty()) return
        val cur = store.currentConversation.value ?: run {
            startNewChat()
            store.currentConversation.value!!
        }
        _conversationError.value = null
        val isFirstUserTurn = !trimmed.startsWith("/") && (
            cur.id.startsWith("zcode_draft_") ||
                _messages.value.count { it.role == com.example.gemini.domain.model.MessageRole.USER } == 0
            )
        transcript.addOptimisticUserPrompt(trimmed)
        _messages.value = transcript.toChatMessages(cur.id)
        _isStreaming.value = true
        val wireContent = AgentSystemPrompts.applyToMessage(AgentKind.ZCODE, trimmed, isFirstUserTurn)

        backendScope.launch(Dispatchers.IO) {
            try {
                var realSid = cur.id
                if (realSid.startsWith("zcode_draft_")) {
                    val ws = cur.workspaceUri.ifBlank { effectiveWorkspace() }
                    val createParams = buildJsonObject {
                        if (ws.isNotBlank()) {
                            put("workspace", buildJsonObject {
                                put("workspacePath", ws)
                                put("workspaceKey", ws)
                            })
                        }
                        put("mode", prefs.permissionMode.value)
                        put("titleGenerationEnabled", true)
                    }
                    val created = client.rpc("session/create", createParams).obj()
                        ?: throw ZcodeRpcException("Empty session/create response")
                    val sessObj = created.o("session")
                    realSid = sessObj?.str("sessionId")
                        ?: throw ZcodeRpcException("Missing sessionId from ZCode")

                    runCatching {
                        client.rpc(
                            "session/subscribe",
                            buildJsonObject {
                                put("sessionId", realSid)
                                put("deliveryKind", "desktop-continuous")
                                put("includeSnapshot", true)
                            }
                        )
                    }
                    applySettingsFromResult(created)

                    val selectedRef = ZcodePreferences.splitModelRef(_selectedModelId.value)
                    if (selectedRef != null) {
                        val setRes = sendSetModelRpc(realSid, selectedRef.first, selectedRef.second, _thoughtLevel.value)
                        if (setRes.isFailure) {
                            val availModels = created.o("settings")?.o("model")?.a("available").orEmpty()
                            val msg = if (availModels.isEmpty()) {
                                "No ZCode model is available for this session. Sign in again under ZCode → Account or add an API key provider under ZCode → Providers."
                            } else {
                                setRes.exceptionOrNull()?.message ?: "Failed to select ZCode model"
                            }
                            transcript.reset(cur.id)
                            _messages.value = emptyList()
                            throw ZcodeRpcException(msg)
                        }
                    }

                    transcript.sessionId = realSid
                    val newConv = cur.copy(
                        id = realSid,
                        sessionId = realSid,
                        title = trimmed.take(48)
                    )
                    store.currentConversation.value = newConv
                    _conversations.value = listOf(newConv) + _conversations.value.filterNot { it.id == realSid }
                }

                client.rpc(
                    "session/send",
                    buildJsonObject {
                        put("sessionId", realSid)
                        put("content", wireContent)
                    },
                    timeoutMs = 180_000
                )
            } catch (e: Throwable) {
                Log.e(TAG, "sendMessage failed: ${e.message}", e)
                _conversationError.value = e.message ?: "Failed sending ZCode message"
                _isStreaming.value = false
            }
        }
    }

    override fun stopStreaming() {
        val sid = store.currentConversation.value?.id?.takeIf { !it.startsWith("zcode_draft_") } ?: return
        backendScope.launch(Dispatchers.IO) {
            runCatching {
                client.rpc("session/stop", buildJsonObject { put("sessionId", sid) })
            }
            _isStreaming.value = false
        }
    }

    override fun deleteConversation(id: String) {
        if (id.startsWith("zcode_draft_")) {
            if (store.currentConversation.value?.id == id) startNewChat()
            return
        }
        backendScope.launch(Dispatchers.IO) {
            runCatching { client.rpc("session/close", buildJsonObject { put("sessionId", id) }) }
            _conversations.value = _conversations.value.filterNot { it.id == id }
            if (store.currentConversation.value?.id == id) startNewChat()
        }
    }

    fun refreshModels() {
        refreshStatus(showProgress = false)
    }

    fun refreshSkills() {
        backendScope.launch(Dispatchers.IO) {
            val skills = com.example.gemini.data.skills.AgentSkillsClient.list(AgentKind.ZCODE).getOrNull()?.skills.orEmpty()
                .filter { it.enabled && it.kind == "skill" }
                .map { sk ->
                    com.example.gemini.data.remote.SlashCommandItem(
                        name = sk.name,
                        command = "/${sk.name}",
                        description = sk.description.orEmpty(),
                        type = "skill"
                    )
                }
            _slashCommands.value = DEFAULT_SLASH_COMMANDS + skills
        }
    }

    suspend fun loadMessages(conversationId: String): List<ChatMessage> {
        if (conversationId.startsWith("zcode_draft_")) return emptyList()
        return runCatching {
            val res = client.rpc("session/read", buildJsonObject { put("sessionId", conversationId) }).obj()
                ?: return emptyList()
            val msgs = res.a("messages") ?: return emptyList()
            ZcodeTranscript(conversationId).apply { applyHistory(msgs) }.toChatMessages(conversationId)
        }.getOrDefault(emptyList())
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
        val lastUser = _messages.value.lastOrNull { it.role == com.example.gemini.domain.model.MessageRole.USER }?.content
        if (!lastUser.isNullOrBlank()) sendMessage(lastUser)
    }

    override fun forkConversation(id: String) {
        // Not natively supported across ZCode drafts yet; open a fresh chat cleanly
        startNewChat()
    }

    fun selectModel(compositeId: String) {
        val clean = compositeId.trim()
        if (clean.isEmpty()) return
        _selectedModelId.value = clean
        if (rememberChoices) prefs.setModel(clean)
        val levels = modelReasoningMap[clean]
        if (!levels.isNullOrEmpty()) {
            _supportedThoughtLevels.value = levels
            if (_thoughtLevel.value !in levels) {
                _thoughtLevel.value = levels.last()
                if (rememberChoices) prefs.setThoughtLevel(_thoughtLevel.value)
            }
        }
        val sid = store.currentConversation.value?.id?.takeIf { !it.startsWith("zcode_draft_") } ?: return
        val ref = ZcodePreferences.splitModelRef(clean) ?: return
        backendScope.launch(Dispatchers.IO) {
            val res = sendSetModelRpc(sid, ref.first, ref.second, _thoughtLevel.value)
            if (res.isFailure) {
                _conversationError.value = res.exceptionOrNull()?.message ?: "Failed to switch ZCode model"
            }
        }
    }

    fun selectThoughtLevel(level: String) {
        val clean = level.trim()
        _thoughtLevel.value = clean
        if (rememberChoices) prefs.setThoughtLevel(clean)
        val sid = store.currentConversation.value?.id?.takeIf { !it.startsWith("zcode_draft_") } ?: return
        backendScope.launch(Dispatchers.IO) {
            runCatching {
                client.rpc(
                    "session/setThoughtLevel",
                    buildJsonObject {
                        put("sessionId", sid)
                        put("thoughtLevel", clean)
                    }
                )
            }
        }
    }

    fun selectPermissionMode(mode: String) {
        if (rememberChoices) prefs.setPermissionMode(mode)
        val sid = store.currentConversation.value?.id?.takeIf { !it.startsWith("zcode_draft_") } ?: return
        backendScope.launch(Dispatchers.IO) {
            runCatching {
                client.rpc(
                    "session/setMode",
                    buildJsonObject {
                        put("sessionId", sid)
                        put("mode", mode)
                    }
                )
            }
        }
    }

    fun approveRequest(req: ZcodePendingRequest, allowAlways: Boolean = false) {
        val desiredDecision = "allow"
        val picked = if (allowAlways) {
            req.options.firstOrNull { it.str("kind") == "allow_always" }?.o("response")
        } else {
            req.options.firstOrNull { it.str("kind") == "allow_once" }?.o("response")
        } ?: buildJsonObject {
            put("decision", desiredDecision)
            put("reason", if (allowAlways) "Always allowed" else "Approved once")
        }
        _pendingApprovals.value = _pendingApprovals.value.filterNot { it.key == req.key }
        backendScope.launch(Dispatchers.IO) {
            runCatching { client.reply(req.key, picked) }
        }
    }

    fun denyRequest(req: ZcodePendingRequest) {
        val denied = req.options.firstOrNull { it.str("kind") == "deny" }?.o("response")
            ?: buildJsonObject {
                put("decision", "deny")
                put("reason", "Denied by user")
            }
        _pendingApprovals.value = _pendingApprovals.value.filterNot { it.key == req.key }
        backendScope.launch(Dispatchers.IO) {
            runCatching { client.reply(req.key, denied) }
        }
    }

    private suspend fun sendSetModelRpc(sid: String, providerId: String, modelId: String, reasoningLevel: String): Result<Unit> {
        val refId = "$providerId/$modelId"
        val supported = modelReasoningMap[refId]
        val chosenReasoning = when {
            supported.isNullOrEmpty() -> reasoningLevel
            reasoningLevel in supported -> reasoningLevel
            else -> supported.last()
        }
        val params = buildJsonObject {
            put("sessionId", sid)
            put("model", buildJsonObject {
                put("providerId", providerId)
                put("modelId", modelId)
                put("options", buildJsonObject {
                    put("reasoningLevel", chosenReasoning)
                })
            })
        }
        val r = runCatching { client.rpc("session/setModel", params) }
        if (r.isSuccess) return Result.success(Unit)
        // Retry without options for models that declare zero reasoning levels
        val retry = runCatching {
            client.rpc(
                "session/setModel",
                buildJsonObject {
                    put("sessionId", sid)
                    put("model", buildJsonObject {
                        put("providerId", providerId)
                        put("modelId", modelId)
                    })
                }
            )
        }
        return if (retry.isSuccess) Result.success(Unit)
        else Result.failure(retry.exceptionOrNull() ?: r.exceptionOrNull() ?: ZcodeRpcException("Failed to select model"))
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
                            is ZcodeSocketEvent.Opened -> backoffMs = 1000L
                            is ZcodeSocketEvent.Frame -> handleWsFrame(ev.frame)
                            is ZcodeSocketEvent.Closed -> {
                                cleanClose = true
                                if (ev.disabled) _state.value = ZcodeState.DISABLED
                                else if (ev.outdated) _state.value = ZcodeState.OUTDATED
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
        val frameType = frame.str("type")
        if (frameType == "bridge_state") {
            val st = frame.o("state")
            st?.long("next_seq")?.let { if (lastSeq < 0) lastSeq = it - 1L }
            return
        }
        if (frameType != "bridge_line") return
        frame.long("seq")?.let { if (it > lastSeq) lastSeq = it }
        val key = frame.str("key").orEmpty()
        val data = frame.o("data") ?: return
        val method = data.str("method") ?: return
        val params = data.o("params") ?: JsonObject(emptyMap())

        if (method == "interaction/requestUserInput" && skipQuestions && key.isNotBlank()) {
            backendScope.launch(Dispatchers.IO) {
                runCatching {
                    client.reply(key, buildJsonObject {
                        put("cancelled", true)
                        put("decision", "deny")
                    })
                }
            }
            return
        }

        if (method == "interaction/requestPermission") {
            val sid = params.str("sessionId").orEmpty()
            val curId = store.currentConversation.value?.id
            if (sid.isNotBlank() && sid == curId && key.isNotBlank()) {
                val inp = params.o("input")
                val cmd = ZcodeTranscript.extractToolCommand(params.str("toolName") ?: "tool", inp)
                val req = ZcodePendingRequest(
                    key = key,
                    method = method,
                    sessionId = sid,
                    toolName = params.str("toolName") ?: "tool",
                    summary = cmd,
                    reason = params.str("reason") ?: "Permission required",
                    options = params.a("options").orEmpty().mapNotNull { it.obj() }
                )
                _pendingApprovals.value = _pendingApprovals.value.filterNot { it.key == key } + req
            }
            return
        }

        if (method == "session/event") {
            val sid = params.str("sessionId").orEmpty()
            val evType = params.str("type").orEmpty()
            if (evType == "session.titleUpdated") {
                val newTitle = params.o("payload")?.str("title")
                if (!newTitle.isNullOrBlank()) {
                    _conversations.value = _conversations.value.map { c ->
                        if (c.id == sid) c.copy(title = newTitle) else c
                    }
                    if (store.currentConversation.value?.id == sid) {
                        store.currentConversation.value = store.currentConversation.value?.copy(title = newTitle)
                    }
                }
            }
            if (evType == "permission.resolved") {
                _pendingApprovals.value = _pendingApprovals.value.filterNot { it.sessionId == sid }
            }
            if (evType == "turn.failed") {
                val errText = params.o("payload")?.toString().orEmpty()
                if (errText.contains("1005") || errText.contains("Insufficient Start Plan", ignoreCase = true)) {
                    hasLiveSessionModels = false
                    cachedLiveSessionModels = emptyList()
                    _conversationError.value = "Insufficient Start Plan balance. Tap the model selector to switch to another ZCode model or provider."
                    backendScope.launch(Dispatchers.IO) {
                        runCatching { refreshStatus(showProgress = false) }
                    }
                }
            }
            if (sid.isNotBlank() && sid == store.currentConversation.value?.id) {
                if (transcript.applyEvent(params)) {
                    _messages.value = transcript.toChatMessages(sid)
                    _isStreaming.value = transcript.isStreaming
                }
            }
        }
    }

    private fun applySessionMetadataAndMessages(sid: String, res: JsonObject) {
        applySettingsFromResult(res)
        val msgs = res.a("messages")
        if (msgs != null) {
            transcript.applyHistory(msgs)
            _messages.value = transcript.toChatMessages(sid)
            _isStreaming.value = transcript.isStreaming
        }
    }

    private fun applySettingsFromResult(res: JsonObject) {
        val settings = res.o("settings") ?: return
        val avail = settings.o("model")?.a("available").orEmpty()
        if (avail.isNotEmpty()) {
            val models = mutableListOf<AiModel>()
            for (el in avail) {
                val m = el.obj() ?: continue
                val ref = m.o("ref") ?: continue
                val pid = ref.str("providerId") ?: continue
                val mid = ref.str("modelId") ?: continue
                val composite = "$pid/$mid"
                val label = m.str("label") ?: mid
                val pLabel = m.str("providerLabel") ?: pid
                val levels = m.o("reasoning")?.a("levels").orEmpty().mapNotNull { it.obj()?.str("value") }
                if (levels.isNotEmpty()) modelReasoningMap[composite] = levels
                models.add(
                    AiModel(
                        id = composite,
                        displayName = label,
                        family = ModelFamily.OTHER,
                        supportsThinking = levels.size > 1 || "enabled" in levels,
                        description = pLabel,
                        key = composite,
                        supportsImages = m.o("properties")?.o("inputFormat")?.bool("supportsImage"),
                        contextLimit = m.long("contextWindow")?.toInt() ?: 0
                    )
                )
            }
            if (models.isNotEmpty()) {
                val sortedModels = models.sortedBy { if (it.id.contains("-start-plan/")) 0 else 1 }
                hasLiveSessionModels = true
                cachedLiveSessionModels = sortedModels
                val merged = (sortedModels + cachedProviderModels).distinctBy { it.id }
                _availableModels.value = merged
                if (_selectedModelId.value.isBlank() || merged.none { it.id == _selectedModelId.value }) {
                    val curObj = settings.o("model")?.o("current")
                    val curRef = if (curObj != null) {
                        val p = curObj.str("providerId")
                        val m = curObj.str("modelId")
                        if (!p.isNullOrBlank() && !m.isNullOrBlank()) "$p/$m" else null
                    } else null
                    val startFirst = merged.firstOrNull { it.id.contains("-start-plan/") }?.id
                    val nextId = if (startFirst != null && _authState.value.start_plan_active && (curRef == null || curRef.contains("-individual-coding-plan/"))) {
                        startFirst
                    } else {
                        curRef ?: merged.first().id
                    }
                    _selectedModelId.value = nextId
                    if (rememberChoices) prefs.setModel(nextId)
                }
            }
        }
        settings.o("thoughtLevel")?.let { tl ->
            val availLevels = tl.a("available").orEmpty().mapNotNull { it.obj()?.str("value") }
            if (availLevels.isNotEmpty()) _supportedThoughtLevels.value = availLevels
            tl.str("current")?.takeIf { it.isNotBlank() }?.let { _thoughtLevel.value = it }
        }
    }

    private fun rebuildCatalogFromProviders(provs: ZcodeProvidersResponse) {
        val list = mutableListOf<AiModel>()
        val auth = _authState.value
        val activeProv = _status.value?.active_provider?.takeIf { it.isNotBlank() } ?: auth.provider
        val isSignedIn = _status.value?.signed_in == true || auth.signed_in || auth.status == "ready"
        if (isSignedIn) {
            // Free Start Plan takes first priority ahead of paid Coding Plan.
            val startPid = if (activeProv == "bigmodel") "account:bigmodel-start-plan"
            else "account:zai-start-plan"
            val startLabel = if (activeProv == "bigmodel") "BigModel Start Plan (Free)" else "Z.ai Start Plan (Free)"
            listOf("GLM-5.4", "GLM-5.3-Flash", "GLM-5.2", "GLM-5-Turbo").forEach { mid ->
                val cid = "$startPid/$mid"
                modelReasoningMap[cid] = listOf("disabled", "enabled")
                list.add(
                    AiModel(
                        id = cid,
                        displayName = mid,
                        family = ModelFamily.OTHER,
                        supportsThinking = true,
                        description = startLabel,
                        key = cid
                    )
                )
            }
            val pid = if (activeProv == "bigmodel") "account:bigmodel-individual-coding-plan"
            else "account:zai-individual-coding-plan"
            val pLabel = if (activeProv == "bigmodel") "BigModel Coding Plan" else "Z.ai Coding Plan"
            listOf("GLM-5.4", "GLM-5.3", "GLM-5.3-Flash").forEach { mid ->
                val cid = "$pid/$mid"
                modelReasoningMap[cid] = listOf("disabled", "enabled")
                list.add(
                    AiModel(
                        id = cid,
                        displayName = mid,
                        family = ModelFamily.OTHER,
                        supportsThinking = true,
                        description = pLabel,
                        key = cid
                    )
                )
            }
        }
        provs.providers.filter { it.enabled }.forEach { p ->
            p.models.forEach { mid ->
                val cid = "${p.provider_id}/$mid"
                modelReasoningMap[cid] = listOf("disabled", "enabled")
                list.add(
                    AiModel(
                        id = cid,
                        displayName = mid,
                        family = ModelFamily.OTHER,
                        supportsThinking = true,
                        description = p.name.ifBlank { p.provider_id },
                        key = cid
                    )
                )
            }
        }
        cachedProviderModels = list
        val merged = (cachedLiveSessionModels + list).distinctBy { it.id }
        if (merged.isNotEmpty()) {
            _availableModels.value = merged
            val def = provs.default_selection
            val defComposite = if (def != null && def.providerId.isNotBlank() && def.modelId.isNotBlank()) {
                // Prioritize Free Start Plan ahead of paid Coding Plan defaults when Start Plan is active.
                val candidate = "${def.providerId}/${def.modelId}"
                val startFirst = merged.firstOrNull { it.id.contains("-start-plan/") }?.id
                if (startFirst != null && auth.start_plan_active && candidate.contains("-individual-coding-plan/")) startFirst else candidate
            } else merged.first().id
            if (_selectedModelId.value.isBlank() || merged.none { it.id == _selectedModelId.value }) {
                _selectedModelId.value = defComposite
                if (rememberChoices) prefs.setModel(defComposite)
            }
        }
    }

    private fun effectiveWorkspace(): String =
        workspaceDir.ifBlank { LocalEnvironmentManager.getProjectsDir(application).absolutePath }

    companion object {
        private const val TAG = "ZcodeChatBackend"

        private val DEFAULT_SLASH_COMMANDS = listOf(
            com.example.gemini.data.remote.SlashCommandItem(name = "compact", command = "/compact", description = "Compact current conversation context", type = "command"),
            com.example.gemini.data.remote.SlashCommandItem(name = "new", command = "/new", description = "Start a new ZCode session", type = "command"),
            com.example.gemini.data.remote.SlashCommandItem(name = "mode", command = "/mode", description = "Switch permission mode", type = "command"),
            com.example.gemini.data.remote.SlashCommandItem(name = "model", command = "/model", description = "Switch ZCode model", type = "command"),
            com.example.gemini.data.remote.SlashCommandItem(name = "help", command = "/help", description = "Show ZCode commands", type = "command")
        )

        fun defaultFallbackCatalog(): List<AiModel> = listOf(
            AiModel(
                id = "account:zai-start-plan/GLM-5.4",
                displayName = "GLM-5.4",
                family = ModelFamily.OTHER,
                supportsThinking = true,
                description = "Z.ai Start Plan (Free)",
                key = "account:zai-start-plan/GLM-5.4"
            ),
            AiModel(
                id = "account:zai-start-plan/GLM-5.3-Flash",
                displayName = "GLM-5.3-Flash",
                family = ModelFamily.OTHER,
                supportsThinking = true,
                description = "Z.ai Start Plan (Free)",
                key = "account:zai-start-plan/GLM-5.3-Flash"
            ),
            AiModel(
                id = "account:zai-individual-coding-plan/GLM-5.4",
                displayName = "GLM-5.4",
                family = ModelFamily.OTHER,
                supportsThinking = true,
                description = "Z.ai Coding Plan",
                key = "account:zai-individual-coding-plan/GLM-5.4"
            )
        )
    }
}
