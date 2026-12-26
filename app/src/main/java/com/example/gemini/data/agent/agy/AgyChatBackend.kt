package com.example.gemini.data.agent.agy

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.gemini.data.preferences.AuthPreferences
import com.example.gemini.data.remote.AgyHubClient
import com.example.gemini.data.remote.AntigravityBridgeUiState
import com.example.gemini.domain.model.AiModel
import com.example.gemini.domain.model.ChatMessage
import com.example.gemini.domain.model.ChatAttachment
import com.example.gemini.domain.model.Conversation
import com.example.gemini.domain.model.MessageRole
import com.example.gemini.domain.model.ModelQuota
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.encodeToString
import android.util.Log
import org.json.JSONObject
import java.util.UUID
import com.example.gemini.data.agent.AgentChatBackend
import com.example.gemini.domain.model.AgentKind
import com.example.gemini.data.agent.ChatSessionStore
import com.example.gemini.ui.chat.PendingToolApproval
import kotlinx.coroutines.CoroutineScope

/**
 * Antigravity (agy --hub) chat backend: conversation sync, live trajectory stream, prompts, approvals,
 * auth, models and quotas. Moved out of ChatViewModel unchanged; it writes the on-screen chat state into [store].
 */
class AgyChatBackend(
    private val application: Application,
    private val backendScope: CoroutineScope,
    private val authPrefs: AuthPreferences,
    private val store: ChatSessionStore,
    private val isNetworkConnectedProvider: () -> Boolean,
    private val onHubOnline: () -> Unit,
    /** Long outputs of finished tool steps show as previews, read whole when their card is opened. */
    toolPreviews: Boolean = false
) : AgentChatBackend {

    override val kind = AgentKind.AGY

    private val _conversations = store.conversations
    override val conversations: StateFlow<List<Conversation>> = _conversations.asStateFlow()

    private val _currentConversation = store.currentConversation
    override val currentConversation: StateFlow<Conversation?> = _currentConversation.asStateFlow()

    private val _messages = store.messages
    override val messages: StateFlow<List<ChatMessage>> = _messages.asStateFlow()

    private val _conversationError = store.conversationError
    override val conversationError: StateFlow<String?> = _conversationError.asStateFlow()

    override fun clearTransientNetworkError() {
        val err = _conversationError.value.orEmpty()
        if (err.isNotBlank() && com.example.gemini.domain.chat.NetworkErrorPolicy.isTransientNetworkError(message = err, currentlyOnline = false)) {
            _conversationError.value = null
        }
        val bridgeErr = (_bridgeUiState.value as? AntigravityBridgeUiState.Error)?.reason.orEmpty()
        if (bridgeErr.isNotBlank() && com.example.gemini.domain.chat.NetworkErrorPolicy.isTransientNetworkError(message = bridgeErr, currentlyOnline = false)) {
            _bridgeUiState.value = AntigravityBridgeUiState.Connected
        }
    }

    private val _userEmail = store.userEmail
    private val _attachments = store.attachments
    private val _terminatedToolDialog = store.terminatedToolDialog

    private fun isNetworkConnected(): Boolean = isNetworkConnectedProvider()

    val agyBridgeService = com.example.gemini.data.remote.AgyBridgeService.instance
    val systemConnectionState: StateFlow<com.example.gemini.data.remote.SystemConnectionState> = agyBridgeService.systemConnectionState
    val hubStatus: StateFlow<com.example.gemini.data.remote.AgyHubStatus> = agyBridgeService.hubStatus
    val agyHubClient = com.example.gemini.data.remote.AgyHubClient()
    val trajectoryEngine = com.example.gemini.domain.chat.TrajectoryEngine(toolPreviews)
    val speechManager = com.example.gemini.data.audio.AgyAudioTranscriptionManager(agyHubClient) {
        AuthPreferences.currentHubUrl
    }

    private val _hasReceivedInitialSync = MutableStateFlow(false)
    val hasReceivedInitialSync: StateFlow<Boolean> = _hasReceivedInitialSync.asStateFlow()

    private val _isConversationsLoading = MutableStateFlow(true)
    val isConversationsLoading: StateFlow<Boolean> = _isConversationsLoading.asStateFlow()

    val artifacts: StateFlow<List<com.example.gemini.domain.model.ArtifactSnapshot>> = trajectoryEngine.artifacts

    val pendingApprovals: StateFlow<List<PendingToolApproval>> = _messages.map { msgs ->
        msgs.filter { it.role == com.example.gemini.domain.model.MessageRole.ASSISTANT }
            .flatMap { msg ->
                msg.toolCalls.filter { it.status == "PENDING_APPROVAL" && it.toolType != com.example.gemini.domain.model.ToolType.ASK_CHOICE }
                    .distinctBy { it.stepIndex }
                    .map { PendingToolApproval(it, msg.id) }
            }
    }.stateIn(backendScope, SharingStarted.Eagerly, emptyList())

    private val _isStreaming = MutableStateFlow(false)
    override val isStreaming: StateFlow<Boolean> = _isStreaming.asStateFlow()

    private val _availableModels = MutableStateFlow<List<AiModel>>(AiModel.DEFAULT_MODELS)
    val availableModels: StateFlow<List<AiModel>> = _availableModels.asStateFlow()

    init {
        // the usage pill under a reply names its model, as the "Switched to …" divider does
        trajectoryEngine.modelDisplayName = { id ->
            _availableModels.value.firstOrNull { it.id == id || it.key == id }?.displayName?.takeIf { it.isNotBlank() } ?: id
        }
    }

    override fun requestToolDetail(toolCall: com.example.gemini.domain.model.ToolCall) = loadFullStep(toolCall)

    private val _enabledModelIds = MutableStateFlow<Set<String>?>(null)
    val enabledModelIds: StateFlow<Set<String>?> = _enabledModelIds.asStateFlow()

    private val _enabledModels = MutableStateFlow<List<AiModel>>(AiModel.DEFAULT_MODELS)
    val enabledModels: StateFlow<List<AiModel>> = _enabledModels.asStateFlow()

    private val _isRefreshingModels = MutableStateFlow(false)
    val isRefreshingModels: StateFlow<Boolean> = _isRefreshingModels.asStateFlow()

    private val _selectedModelId = MutableStateFlow("")
    val selectedModelId: StateFlow<String> = _selectedModelId.asStateFlow()

    /** The model the user last picked (the saved default); new chats start on it. */
    @Volatile private var pickedModelId = ""

    val preferredModelName: StateFlow<String> = authPrefs.preferredModelName
        .map { it ?: "" }
        .stateIn(backendScope, SharingStarted.Eagerly, "")

    private val _quotas = MutableStateFlow<List<ModelQuota>>(emptyList())
    val quotas: StateFlow<List<ModelQuota>> = _quotas.asStateFlow()

    private val _quotaSummary = MutableStateFlow<com.example.gemini.domain.model.QuotaSummaryResponse?>(null)
    val quotaSummary: StateFlow<com.example.gemini.domain.model.QuotaSummaryResponse?> = _quotaSummary.asStateFlow()

    init {
        // moving a model to another quota group, or switching the pill between 5h and 7d, updates the pill right away
        com.example.gemini.domain.model.ModelGroupPrefs.init(application)
        backendScope.launch {
            combine(
                com.example.gemini.domain.model.ModelGroupPrefs.overrides(com.example.gemini.domain.model.QuotaAgent.AGY),
                com.example.gemini.domain.model.ModelGroupPrefs.pillWindow(com.example.gemini.domain.model.QuotaAgent.AGY)
            ) { _, _ -> }.collect { recomputeQuotas() }
        }
    }

    private val _isLoadingConversation = MutableStateFlow(true)
    override val isLoadingConversation: StateFlow<Boolean> = _isLoadingConversation.asStateFlow()

    fun setModelEnabled(modelId: String, isEnabled: Boolean) {
        val currentIds = _enabledModelIds.value?.toMutableSet() ?: _availableModels.value.map { it.id }.toMutableSet()
        if (isEnabled) {
            currentIds.add(modelId)
        } else {
            if (currentIds.size > 1) { // Don't allow disabling all models
                currentIds.remove(modelId)
            }
        }
        backendScope.launch {
            authPrefs.saveEnabledModelIds(currentIds)
        }
    }

    fun enableAllModels() {
        val allIds = _availableModels.value.map { it.id }.toSet()
        backendScope.launch {
            authPrefs.saveEnabledModelIds(allIds)
        }
    }

    private fun recomputeEnabledModels() {
        val all = _availableModels.value
        val enabledSet = _enabledModelIds.value
        val filtered = if (enabledSet.isNullOrEmpty()) {
            all
        } else {
            all.filter { it.id in enabledSet || it.key in enabledSet }
        }
        _enabledModels.value = if (filtered.isNotEmpty()) filtered else all

        // Only switch if user has an explicit filter AND current selection is not in the filtered enabled list
        val currentSelected = _selectedModelId.value
        if (!enabledSet.isNullOrEmpty() && currentSelected.isNotBlank()) {
            val isCurrentEnabled = _enabledModels.value.any { it.id == currentSelected || it.key == currentSelected }
            if (!isCurrentEnabled) {
                _enabledModels.value.firstOrNull()?.let {
                    selectModel(it.id)
                }
            }
        }
    }

    private val _bridgeStatusMessage = MutableStateFlow<String?>(null)
    val bridgeStatusMessage: StateFlow<String?> = _bridgeStatusMessage.asStateFlow()

    private val knownDaemonCascadeIds = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    private val customTitleBacking: CustomTitleBacking by lazy { SharedPrefsCustomTitleBacking(application) }
    private val chatDb by lazy { com.example.gemini.data.database.ChatDatabase.getInstance(application) }
    private val pendingRenames = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val lastTitleReconcileAtMs = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val lastKnownStepCounts = java.util.concurrent.ConcurrentHashMap<String, Int>()
    @Volatile
    private var isPromptInFlight = false
    @Volatile
    private var hasSeenTurnActivity = false
    @Volatile
    private var hasStartedRunning = false

    private val _isServerOnline = MutableStateFlow<Boolean?>(null)
    val isServerOnline: StateFlow<Boolean?> = _isServerOnline.asStateFlow()

    private val _bridgeUiState = MutableStateFlow<AntigravityBridgeUiState>(AntigravityBridgeUiState.OfflineIdle)
    val bridgeUiState: StateFlow<AntigravityBridgeUiState> = _bridgeUiState.asStateFlow()

    @Volatile
    private var hasEverBeenConnected: Boolean = false

    @Volatile
    var isAppInForeground: Boolean = true

    private val _isReconnecting = MutableStateFlow(false)
    val isReconnecting: StateFlow<Boolean> = _isReconnecting.asStateFlow()

    private val _isBridgeOnline = MutableStateFlow<Boolean?>(null)
    val isBridgeOnline: StateFlow<Boolean?> = _isBridgeOnline.asStateFlow()

    /** The hub's context window reading for a chat (`/context`, the context chip). */
    data class ContextUsage(val conversationId: String, val usage: exa.language_server_pb.ContextWindowUsage)
    private val _contextUsage = MutableStateFlow<ContextUsage?>(null)
    /** The open chat's latest context window reading; null until the hub sent one for it. */
    val contextUsage: StateFlow<ContextUsage?> = combine(_contextUsage, _currentConversation) { u, conv ->
        u?.takeIf { it.conversationId == conv?.id }
    }.stateIn(backendScope, SharingStarted.Eagerly, null)

    // the chat a sent `/compact` runs in, until its checkpoint arrives or the run ends. Only a compaction the user
    // asked for is shown: the hub's context check runs before every reply too, so it can't tell one apart by itself.
    private data class Compacting(val conversationId: String, var sawRunning: Boolean = false)
    private val _compacting = MutableStateFlow<Compacting?>(null)
    /** The open chat is compacting (a `/compact` the user sent is running). */
    val isCompacting: StateFlow<Boolean> = combine(_compacting, _currentConversation) { c, conv ->
        c != null && c.conversationId == conv?.id
    }.stateIn(backendScope, SharingStarted.Eagerly, false)

    init {
        // the "/" menu is read for the chat on screen: the hub's own list for a chat it has, else for the model
        com.example.gemini.data.remote.SlashCommandsCache.requestProvider = {
            val conv = _currentConversation.value
            val voiceIds = com.example.gemini.data.live.VoiceSessionStore.sessionIds()
            val activeVoiceId = com.example.gemini.data.live.ChatContextBridge.activeVoiceConvId
            val isKnownVoice = conv != null && (conv.id in voiceIds || conv.id == activeVoiceId)
            val modelEnum = com.example.gemini.data.remote.AgyHubClient.resolveModelEnum(_selectedModelId.value)
            AgySlashCommandPolicy.buildRequest(
                currentConversation = conv,
                knownDaemonCascadeIds = knownDaemonCascadeIds,
                modelEnum = modelEnum,
                activeVoiceConvId = activeVoiceId,
                isKnownVoiceSession = isKnownVoice
            )
        }
    }

    fun checkBridgeHealth() {
        backendScope.launch(Dispatchers.IO) {
            val bridgeUrl = authPrefs.agyBridgeHttpUrl.firstOrNull() ?: AuthPreferences.currentBridgeHttpUrl
            val reachable = com.example.gemini.data.remote.AgyBridgeService.instance.checkServerHealth(bridgeUrl)
            _isBridgeOnline.value = reachable
        }
    }

    private val _agyAuthInfo = MutableStateFlow(com.example.gemini.data.remote.AgyHubClient.AgyAuthInfo(status = com.example.gemini.data.remote.AgyHubClient.AgyAuthStatus.CHECKING))
    val agyAuthInfo: StateFlow<com.example.gemini.data.remote.AgyHubClient.AgyAuthInfo> = _agyAuthInfo.asStateFlow()

    private val _isAuthBusy = MutableStateFlow(false)
    val isAuthBusy: StateFlow<Boolean> = _isAuthBusy.asStateFlow()

    private val _authFeedbackMessage = MutableSharedFlow<String>(replay = 0, extraBufferCapacity = 1)
    val authFeedbackMessage: SharedFlow<String> = _authFeedbackMessage.asSharedFlow()

    private val _pendingLoginUrl = MutableStateFlow<String?>(null)
    val pendingLoginUrl: StateFlow<String?> = _pendingLoginUrl.asStateFlow()

    fun clearPendingLoginUrl() {
        _pendingLoginUrl.value = null
    }

    /** Why agy refused the account after Google sign-in; [verificationUrl] only when the account can fix it there. */
    data class AgyLoginIssue(val message: String, val verificationUrl: String? = null)

    private val _agyLoginIssue = MutableStateFlow<AgyLoginIssue?>(null)
    val agyLoginIssue: StateFlow<AgyLoginIssue?> = _agyLoginIssue.asStateFlow()

    fun clearAgyLoginIssue() {
        _agyLoginIssue.value = null
    }

    @Volatile
    private var lastShownVerificationKey: String? = null

    private fun maybeShowLiveVerificationDialog(
        conversationId: String,
        update: exa.language_server_pb.AgentStateUpdate,
        historyChunk: Boolean,
        isLiveActive: Boolean
    ) {
        val allowShow = if (historyChunk) _optimisticSend.value?.conversationId == conversationId else isLiveActive
        if (!allowShow && !historyChunk) return
        val err = findLatestValidationError(update) ?: return
        val key = err.error_id.ifBlank { "$conversationId:${err.full_error.hashCode()}" }
        if (!allowShow) {
            lastShownVerificationKey = key
            return
        }
        if (key == lastShownVerificationKey) return
        val issue = parseValidationRequiredIssue(err.full_error) ?: return
        lastShownVerificationKey = key
        _agyLoginIssue.value = issue
    }

    private fun findLatestValidationError(update: exa.language_server_pb.AgentStateUpdate): exa.language_server_pb.CortexErrorDetails? {
        val traj = update.main_trajectory_update ?: return null
        val lastErr = traj.last_step_error
        if (lastErr != null && lastErr.full_error.contains("VALIDATION_REQUIRED")) return lastErr
        val steps = traj.steps_update?.steps ?: return null
        for (i in steps.lastIndex downTo 0) {
            val st = steps[i]
            val err = st.error_message?.error ?: st.error ?: continue
            if (err.full_error.isEmpty()) continue
            return if (err.full_error.contains("VALIDATION_REQUIRED")) err else null
        }
        return null
    }

    private var loginPollJob: Job? = null
    private var lastAuthCheckTimeMs = 0L

    @Volatile private var lastKnownAccountKey: String = ""
    @Volatile private var lastKnownQuotaFingerprint: String = ""
    @Volatile private var loggedOutAwaitingFreshLogin: Boolean = false
    @Volatile private var preLogoutAccountKey: String = ""
    @Volatile private var preLogoutQuotaFingerprint: String = ""
    @Volatile private var restartedDaemonForCurrentLogin: Boolean = false
    @Volatile private var lastRestartedAccountKey: String = ""
    private val accountSwitchMutex = kotlinx.coroutines.sync.Mutex()
    private val pendingAccountSwitch = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun accountKeyOf(info: com.example.gemini.data.remote.AgyHubClient.AgyAuthInfo): String =
        (info.email.ifBlank { info.username }).trim().lowercase(java.util.Locale.ROOT)

    private fun quotaFingerprint(summary: com.example.gemini.domain.model.QuotaSummaryResponse?): String {
        val groups = summary?.groups ?: return ""
        if (groups.isEmpty()) return ""
        return groups.joinToString("|") { g ->
            val f = g.fiveHour?.remainingFraction?.let { String.format(java.util.Locale.US, "%.3f", it) } ?: "null"
            val w = g.weekly?.remainingFraction?.let { String.format(java.util.Locale.US, "%.3f", it) } ?: "null"
            "${g.groupId}:$f/$w"
        }
    }

    private fun hasAnyExhaustedGroup(summary: com.example.gemini.domain.model.QuotaSummaryResponse?): Boolean {
        val groups = summary?.groups ?: return false
        return groups.any { g ->
            (g.fiveHour != null && g.fiveHour.remainingFraction <= 0.01f) ||
                (g.weekly != null && g.weekly.remainingFraction <= 0.01f)
        }
    }

    private val engineLock = Mutex()
    private val messagesVersion = java.util.concurrent.atomic.AtomicLong()
    private var shownMessagesVersion = 0L

    private fun showEngineMessages(msgs: List<ChatMessage>, version: Long) {
        synchronized(engineLock) {
            if (version <= shownMessagesVersion) return
            shownMessagesVersion = version
            _messages.value = msgs
        }
    }

    private fun updateEngineNow(
        conversationId: String,
        prewarm: Boolean = false,
        change: () -> Unit
    ): List<ChatMessage> {
        if (engineLock.tryLock()) {
            val made = try {
                change()
                trajectoryEngine.toChatMessages(conversationId) to messagesVersion.incrementAndGet()
            } finally {
                engineLock.unlock()
            }
            showEngineMessages(made.first, made.second)
            if (prewarm) com.example.gemini.ui.chat.ChatFeedCache.prewarm(made.first)
            return made.first
        }
        backendScope.launch(Dispatchers.Default) {
            val made = engineLock.withLock {
                change()
                trajectoryEngine.toChatMessages(conversationId) to messagesVersion.incrementAndGet()
            }
            if (prewarm) com.example.gemini.ui.chat.ChatFeedCache.prewarm(made.first)
            showEngineMessages(made.first, made.second)
        }
        return _messages.value
    }

    private fun resetEngineNow(id: String = "") {
        val locked = engineLock.tryLock()
        try {
            trajectoryEngine.reset(id, force = true)
        } finally {
            if (locked) engineLock.unlock()
        }
    }

    private fun cancelEngineRunning() {
        val locked = engineLock.tryLock()
        try {
            trajectoryEngine.cancelRunning()
        } finally {
            if (locked) engineLock.unlock()
        }
    }

    private suspend fun applyToEngine(conversationId: String, apply: () -> Boolean) {
        val made = engineLock.withLock {
            if (activeStreamConversationId != conversationId || trajectoryEngine.conversationId != conversationId) return@withLock null
            if (!apply()) return@withLock null
            trajectoryEngine.toChatMessages(conversationId) to messagesVersion.incrementAndGet()
        } ?: return
        withContext(Dispatchers.Main) {
            if (activeStreamConversationId == conversationId) showEngineMessages(made.first, made.second)
        }
    }

    /** Reads the checkpoints' summaries and counts (the live stream leaves them out) and shows them in their rows. */
    private fun loadCheckpointDetails(conversationId: String, stepIndices: List<Int>) {
        backendScope.launch(Dispatchers.IO) {
            for (index in stepIndices) {
                val checkpoint = com.example.gemini.data.remote.services.AgyConversationService.instance.getCheckpoint(conversationId, index) ?: continue
                applyToEngine(conversationId) { trajectoryEngine.applyCheckpointDetails(index, checkpoint); true }
            }
        }
    }

    private fun loadFullStep(toolCall: com.example.gemini.domain.model.ToolCall) {
        val conversationId = activeStreamConversationId ?: return
        val index = toolCall.stepIndex ?: toolCall.id.toIntOrNull() ?: return
        if (trajectoryEngine.conversationId != conversationId || !trajectoryEngine.askFullStep(index)) return
        backendScope.launch(Dispatchers.IO) {
            val candidates = com.example.gemini.data.remote.services.AgyConversationService.instance.getFullStepCandidates(conversationId, index)
            if (candidates.isEmpty()) {
                trajectoryEngine.forgetFullStepAsk(index)
                return@launch
            }
            applyToEngine(conversationId) { trajectoryEngine.applyFullStep(index, candidates) }
        }
    }

    /** A compaction finished in [conversationId]: the app's context and memory text went with the old history. */
    private fun onCompacted(conversationId: String) {
        if (_compacting.value?.conversationId == conversationId) _compacting.value = null
        com.example.gemini.data.context.GlobalContext.forget(conversationId)
        com.example.gemini.data.memory.AgentMemory.forget(conversationId)
    }

    private fun hasAnyHealthyGroup(summary: com.example.gemini.domain.model.QuotaSummaryResponse?): Boolean {
        val groups = summary?.groups ?: return false
        return groups.any { g ->
            (g.fiveHour == null || g.fiveHour.remainingFraction > 0.05f) &&
                (g.weekly == null || g.weekly.remainingFraction > 0.05f)
        }
    }

    private suspend fun clearAccountCachesForSwitch(hubUrl: String, clearCsrf: Boolean = true) {
        resetQuotaState()
        _availableModels.value = emptyList()
        _enabledModels.value = emptyList()
        _selectedModelId.value = ""
        pickedModelId = ""
        chatModels.clear()
        _userEmail.value = ""
        _conversations.value = emptyList()
        _pendingLoginUrl.value = null
        com.example.gemini.data.remote.AgyHubClient.updateModelRegistry(emptyList())
        if (clearCsrf) {
            com.example.gemini.data.remote.core.AgyCsrfManager.instance.clearToken(hubUrl)
            agyBridgeService.recomputeSystemConnectionState()
        }
        com.example.gemini.ui.chat.ChatFeedCache.clear()
        com.example.gemini.ui.chat.FeedWindow.clear()
        com.example.gemini.data.website.WebsiteDiscoverySession.clear()
        runCatching { authPrefs.clearModelSelectionCaches() }
    }

    private suspend fun handleAuthenticatedAccount(
        authed: com.example.gemini.data.remote.AgyHubClient.AgyAuthInfo,
        hubUrl: String,
        feedbackMsg: String?,
        accountChanged: Boolean = false,
        emailBefore: String? = null,
        expectedEmail: String = ""
    ) {
        val newKey = accountKeyOf(authed)
        val prevKey = lastKnownAccountKey.ifBlank { preLogoutAccountKey }
        val prevFp = lastKnownQuotaFingerprint.ifBlank { preLogoutQuotaFingerprint }
        val targetKey = expectedEmail.trim().lowercase(java.util.Locale.ROOT)
        if (prevKey.isNotBlank() && newKey.isNotBlank() && newKey != prevKey) {
            restartedDaemonForCurrentLogin = false
        }
        if (targetKey.isNotBlank() && targetKey != lastRestartedAccountKey) {
            restartedDaemonForCurrentLogin = false
        }
        val accountSwitched = loggedOutAwaitingFreshLogin ||
            accountChanged ||
            (prevKey.isNotBlank() && newKey.isNotBlank() && newKey != prevKey)

        if (accountSwitched) {
            clearAccountCachesForSwitch(hubUrl, clearCsrf = false)
            withContext(Dispatchers.Main) { startNewChat() }
        }

        val emailMismatchWithTarget = targetKey.isNotBlank() &&
            !authed.email.trim().equals(targetKey, ignoreCase = true)

        if (emailMismatchWithTarget) {
            // Keep UI showing the newly chosen account instead of the stale pre-switch displayName/avatar.
            _agyAuthInfo.value = authed.copy(
                fullName = "",
                email = expectedEmail,
                profilePictureUrl = null
            )
            _userEmail.value = expectedEmail
        } else {
            _agyAuthInfo.value = authed
            if (newKey.isNotBlank()) lastKnownAccountKey = newKey
            val emailOrUser = authed.email.ifBlank { authed.username }
            if (emailOrUser.isNotBlank()) _userEmail.value = emailOrUser
        }
        agyBridgeService.updateAuthState(isAuth = true, isChecking = false)
        lastAuthCheckTimeMs = System.currentTimeMillis()
        _isAuthBusy.value = false
        _pendingLoginUrl.value = null
        loginPollJob?.cancel()

        if (!feedbackMsg.isNullOrBlank()) {
            _authFeedbackMessage.tryEmit(feedbackMsg)
        } else if (accountChanged && !emailMismatchWithTarget && authed.email.isNotBlank() && !authed.email.equals(emailBefore, ignoreCase = true)) {
            _authFeedbackMessage.tryEmit("Expert now uses ${authed.email}")
        }

        val syncOk = if (emailMismatchWithTarget) false else refreshQuotasAndModelsSync(
            force = true,
            showToastFeedback = false,
            allowAutoPickHealthy = accountSwitched || _selectedModelId.value.isBlank()
        )

        val curFp = quotaFingerprint(_quotaSummary.value)
        val sameCachedUserAfterLogout = loggedOutAwaitingFreshLogin &&
            preLogoutAccountKey.isNotBlank() &&
            newKey.isNotBlank() &&
            newKey == preLogoutAccountKey &&
            hasAnyExhaustedGroup(_quotaSummary.value)
        val staleSameEmailAfterSwitch = accountChanged &&
            !emailBefore.isNullOrBlank() &&
            newKey.equals(emailBefore.trim().lowercase(java.util.Locale.ROOT), ignoreCase = true) &&
            hasAnyExhaustedGroup(_quotaSummary.value)
        val sameExhaustedQuotas = accountSwitched &&
            prevFp.isNotBlank() &&
            curFp == prevFp &&
            hasAnyExhaustedGroup(_quotaSummary.value)
        val missingFreshQuotas = accountSwitched && (!syncOk || _availableModels.value.isEmpty())

        if ((emailMismatchWithTarget || sameCachedUserAfterLogout || staleSameEmailAfterSwitch || sameExhaustedQuotas || missingFreshQuotas) && !restartedDaemonForCurrentLogin) {
            restartedDaemonForCurrentLogin = true
            lastRestartedAccountKey = targetKey.ifBlank { newKey }
            Log.w("AgyChatBackend", "Restarting only AGY hub for clean account sync (target=$expectedEmail, reported=$newKey)...")
            clearAccountCachesForSwitch(hubUrl)
            withContext(Dispatchers.Main) { startNewChat() }
            val prevCsrf = agyBridgeService.hubStatus.value.csrfToken
            runCatching {
                when (agyBridgeService.restartAgyHub()) {
                    is com.example.gemini.data.remote.AgyBridgeService.HubRestartResult.Unsupported -> {
                        com.example.gemini.data.local.LocalServerManager.restartServerAndWait(application)
                        withTimeoutOrNull(14_000L) {
                            _isServerOnline.first { it == true }
                        }
                    }
                    is com.example.gemini.data.remote.AgyBridgeService.HubRestartResult.Started -> {
                        // AgyHubRestartHandler completes Restart() synchronously; still wait if CSRF/status is settling.
                        withTimeoutOrNull(12_000L) {
                            agyBridgeService.hubStatus.first {
                                it.status == "online" &&
                                    !it.csrfToken.isNullOrBlank() &&
                                    (prevCsrf.isNullOrBlank() || it.csrfToken != prevCsrf || isServerOnline.value == true)
                            }
                        }
                    }
                    is com.example.gemini.data.remote.AgyBridgeService.HubRestartResult.Failed -> {
                        withTimeoutOrNull(8_000L) {
                            agyBridgeService.hubStatus.first {
                                it.status == "online" && !it.csrfToken.isNullOrBlank()
                            }
                        }
                    }
                }
                delay(400L)
                if (com.example.gemini.data.remote.core.AgyCsrfManager.instance.token.isBlank()) {
                    agyBridgeService.fetchServerStatus()?.let { st -> agyBridgeService.updateHubStatus(st) }
                }
                var freshAuth = agyHubClient.fetchDetailedAuthInfo(hubUrl).getOrNull()
                if (expectedEmail.isNotBlank() && freshAuth?.email?.equals(expectedEmail, ignoreCase = true) == false) {
                    delay(600L)
                    freshAuth = agyHubClient.fetchDetailedAuthInfo(hubUrl).getOrNull()
                }
                if (freshAuth != null && freshAuth.isLoggedIn) {
                    val stillMismatched = expectedEmail.isNotBlank() && !freshAuth.email.equals(expectedEmail, ignoreCase = true)
                    _agyAuthInfo.value = if (stillMismatched) {
                        freshAuth.copy(fullName = "", email = expectedEmail, profilePictureUrl = null)
                    } else freshAuth
                    val refreshedKey = accountKeyOf(_agyAuthInfo.value)
                    if (refreshedKey.isNotBlank()) lastKnownAccountKey = refreshedKey
                    val refreshedUser = _agyAuthInfo.value.email.ifBlank { _agyAuthInfo.value.username }
                    if (refreshedUser.isNotBlank()) _userEmail.value = refreshedUser
                }
                refreshQuotasAndModelsSync(force = true, showToastFeedback = false, allowAutoPickHealthy = true)
            }.onFailure { err ->
                Log.w("AgyChatBackend", "Hub restart during account switch failed: ${err.message}")
            }
        }

        if (accountSwitched) {
            syncAgyConversations(force = true)
        }

        loggedOutAwaitingFreshLogin = false
        preLogoutAccountKey = ""
        preLogoutQuotaFingerprint = ""
        lastKnownQuotaFingerprint = quotaFingerprint(_quotaSummary.value)
    }

    fun onDrawerOpened() {
        val now = System.currentTimeMillis()
        val isLoggedIn = _agyAuthInfo.value.isLoggedIn
        val minIntervalMs = if (!isLoggedIn) 60_000L else 120_000L
        if (now - lastAuthCheckTimeMs >= minIntervalMs) {
            lastAuthCheckTimeMs = now
            checkAgyAuthStatus(userInitiated = false)
        }
    }

    fun cancelAgyLogin() {
        loginPollJob?.cancel()
        loginPollJob = null
        _isAuthBusy.value = false
        _pendingLoginUrl.value = null
        checkAgyAuthStatus(userInitiated = false)
    }

    /** [accountChanged]: the agy login was swapped; quotas, models and active chat reset for the new account. */
    fun checkAgyAuthStatus(userInitiated: Boolean = false, accountChanged: Boolean = false) {
        backendScope.launch {
            if (accountChanged) {
                if (accountSwitchMutex.isLocked) {
                    pendingAccountSwitch.set(true)
                    return@launch
                }
                agyBridgeService.setSwitchingAccount(true)
            }
            try {
                if (accountChanged) {
                    accountSwitchMutex.withLock {
                        doCheckAgyAuthStatus(userInitiated = userInitiated, accountChanged = true)
                        while (pendingAccountSwitch.getAndSet(false)) {
                            doCheckAgyAuthStatus(userInitiated = false, accountChanged = true)
                        }
                    }
                } else {
                    doCheckAgyAuthStatus(userInitiated = userInitiated, accountChanged = false)
                }
            } finally {
                if (accountChanged) {
                    agyBridgeService.setSwitchingAccount(false)
                }
            }
        }
    }

    private suspend fun doCheckAgyAuthStatus(userInitiated: Boolean, accountChanged: Boolean) {
            val emailBefore = _agyAuthInfo.value.email.takeIf { _agyAuthInfo.value.isLoggedIn }
            // "Checking sign-in…" only while the sign-in state is unknown (or the user asked). A background re-check of
            // a confirmed sign-in stays silent: the status only changes if the answer differs (signed out).
            val alreadySignedIn = _agyAuthInfo.value.isLoggedIn && !_agyAuthInfo.value.isOffline
            if (userInitiated || (!alreadySignedIn && !accountChanged)) agyBridgeService.updateAuthChecking(true)
            if (!isNetworkConnected()) {
                android.util.Log.d("ChatViewModel", "Skipping auth status check: device is offline.")
                _agyAuthInfo.value = _agyAuthInfo.value.copy(
                    status = com.example.gemini.data.remote.AgyHubClient.AgyAuthStatus.OFFLINE,
                    isOffline = true
                )
                _isAuthBusy.value = false
                agyBridgeService.updateAuthChecking(false)
                if (userInitiated) {
                    _authFeedbackMessage.tryEmit("Cannot check status: device is offline.")
                }
                return
            }

            val diskState = if (accountChanged) {
                com.example.gemini.data.remote.AgyAccounts.fetchFreshState()
                    ?: com.example.gemini.data.remote.AgyAccounts.state.value
            } else {
                com.example.gemini.data.remote.AgyAccounts.state.value
            }
            val expectedEmail = diskState?.let { st ->
                if (!st.current.signedIn) ""
                else st.accounts.firstOrNull { it.active }?.email?.ifBlank { st.current.email } ?: st.current.email
            }.orEmpty()

            if (accountChanged && diskState != null && !diskState.current.signedIn) {
                lastKnownAccountKey = ""
                restartedDaemonForCurrentLogin = false
                lastRestartedAccountKey = ""
                clearAccountCachesForSwitch(AuthPreferences.currentHubUrl)
                withContext(Dispatchers.Main) { startNewChat() }
                _agyAuthInfo.value = com.example.gemini.data.remote.AgyHubClient.AgyAuthInfo(
                    status = com.example.gemini.data.remote.AgyHubClient.AgyAuthStatus.UNAUTHENTICATED,
                    isLoggedIn = false
                )
                agyBridgeService.updateAuthState(isAuth = false, isChecking = false)
                runCatching { agyBridgeService.restartAgyHub() }
                agyBridgeService.fetchServerStatus()?.let { st -> agyBridgeService.updateHubStatus(st) }
                return
            }

            if (accountChanged && expectedEmail.isNotBlank() && !_agyAuthInfo.value.email.equals(expectedEmail, ignoreCase = true)) {
                _agyAuthInfo.value = _agyAuthInfo.value.copy(
                    fullName = "",
                    email = expectedEmail,
                    profilePictureUrl = null
                )
                _userEmail.value = expectedEmail
            }

            val hubUrl = AuthPreferences.currentHubUrl
            var res = agyHubClient.fetchDetailedAuthInfo(hubUrl)

            if (accountChanged && expectedEmail.isNotBlank() && res.getOrNull()?.email?.equals(expectedEmail, ignoreCase = true) == false) {
                // Give agy's internal token watcher a brief window before restarting only the hub process.
                repeat(2) {
                    delay(300)
                    val retry = agyHubClient.fetchDetailedAuthInfo(hubUrl)
                    if (retry.isSuccess) {
                        res = retry
                        if (retry.getOrNull()?.email?.equals(expectedEmail, ignoreCase = true) == true) return@repeat
                    }
                }
            }

            // If failed on non-manual check during startup/connection phase, retry shortly
            if (res.isFailure && !userInitiated) {
                delay(800)
                if (isNetworkConnected()) {
                    res = agyHubClient.fetchDetailedAuthInfo(hubUrl)
                }
                if (res.isFailure) {
                    delay(1500)
                    if (isNetworkConnected()) {
                        res = agyHubClient.fetchDetailedAuthInfo(hubUrl)
                    }
                }
            }

            if (res.isSuccess) {
                val info = res.getOrThrow()
                if (info.isLoggedIn) {
                    handleAuthenticatedAccount(
                        authed = info,
                        hubUrl = hubUrl,
                        feedbackMsg = if (userInitiated) "Signed in as ${info.displayName.ifBlank { info.email }}" else null,
                        accountChanged = accountChanged,
                        emailBefore = emailBefore,
                        expectedEmail = expectedEmail
                    )
                } else {
                    if (accountChanged) {
                        lastKnownAccountKey = ""
                        restartedDaemonForCurrentLogin = false
                        clearAccountCachesForSwitch(hubUrl)
                        withContext(Dispatchers.Main) { startNewChat() }
                    }
                    _agyAuthInfo.value = info
                    agyBridgeService.updateAuthState(isAuth = false, isChecking = false)
                    if (userInitiated) {
                        _authFeedbackMessage.tryEmit("Not signed in.")
                    }
                }
            } else {
                _agyAuthInfo.value = _agyAuthInfo.value.copy(
                    status = com.example.gemini.data.remote.AgyHubClient.AgyAuthStatus.OFFLINE,
                    isOffline = true
                )
                // Retain current auth state; only clear the isChecking flag on network/RPC failure
                agyBridgeService.updateAuthChecking(false)
                if (userInitiated) {
                    _authFeedbackMessage.tryEmit("Unable to reach server.")
                }
            }
    }

    /** Waits for the hub to report a signed-in account; keeps the "Signing in…" state on until it does or time runs out. */
    private fun startLoginPoll(hubUrl: String) {
        _isAuthBusy.value = true
        agyBridgeService.updateAuthChecking(true)
        loginPollJob?.cancel()
        loginPollJob = backendScope.launch {
                val startTime = System.currentTimeMillis()
                // a remote hub needs time for the user to paste the redirect address
                val maxWaitMs = if (AuthPreferences.currentRemoteMode) 420_000L else 120_000L
                while (isActive && System.currentTimeMillis() - startTime < maxWaitMs) {
                    delay(800)

                    if (isNetworkConnected()) {
                        val res = agyHubClient.fetchDetailedAuthInfo(hubUrl)
                        if (res.isSuccess && res.getOrThrow().isLoggedIn) {
                            handleAuthenticatedAccount(
                                authed = res.getOrThrow(),
                                hubUrl = hubUrl,
                                feedbackMsg = "Signed in successfully!"
                            )
                            break
                        }
                    }
                }
                _isAuthBusy.value = false
                agyBridgeService.updateAuthChecking(false)
            }
    }

    /** Remote sign-in: the pasted address reached the server, so the sign-in is finishing: show "Signing in…" until it is done. */
    fun onLoginCallbackForwarded() {
        startLoginPoll(AuthPreferences.currentHubUrl)
    }

    fun loginToAgyHub(force: Boolean = false) {
        if (_isAuthBusy.value && !force) return
        if (!isNetworkConnected()) {
            _authFeedbackMessage.tryEmit("Cannot sign in: no internet connection.")
            return
        }
        _isAuthBusy.value = true
        agyBridgeService.updateAuthChecking(true)
        loginPollJob?.cancel()

        backendScope.launch {
            val hubUrl = AuthPreferences.currentHubUrl

            // Pre-check: if user is already authenticated, finish immediately!
            val preCheck = agyHubClient.fetchDetailedAuthInfo(hubUrl)
            if (preCheck.isSuccess && preCheck.getOrThrow().isLoggedIn) {
                val authed = preCheck.getOrThrow()
                handleAuthenticatedAccount(
                    authed = authed,
                    hubUrl = hubUrl,
                    feedbackMsg = "Already signed in as ${authed.displayName}!"
                )
                return@launch
            }

            _authFeedbackMessage.tryEmit("Initiating sign-in with Expert...")

            // 1. Poll for successful auth completion concurrently every 800ms
            startLoginPoll(hubUrl)

            // 2. Kick off login RPC on daemon (Login RPC opens browser / triggers auth flow)
            launch {
                try {
                    val authResult = agyHubClient.login(hubUrl).getOrNull()
                    if (authResult != null && !authResult.has_valid_auth) {
                        val verificationUrl = authResult.ineligible?.verification_url?.takeIf { it.isNotBlank() }
                            ?: authResult.verification_required?.verification_url?.takeIf { it.isNotBlank() }
                        val reason = authResult.ui_message.takeIf { it.isNotBlank() }
                        if (verificationUrl != null || reason != null) {
                            loginPollJob?.cancel()
                            _isAuthBusy.value = false
                            _pendingLoginUrl.value = null
                            agyBridgeService.updateAuthChecking(false)
                            _agyLoginIssue.value = AgyLoginIssue(
                                message = reason ?: "Your account needs verification before you can sign in.",
                                verificationUrl = verificationUrl
                            )
                        }
                    }
                } catch (e: Exception) {
                    android.util.Log.d("ChatViewModel", "Hub login RPC finished/interrupted: ${e.message}")
                }
            }
        }
    }

    fun logoutFromAgyHub() {
        if (_isAuthBusy.value) return
        _isAuthBusy.value = true
        loginPollJob?.cancel()

        preLogoutAccountKey = lastKnownAccountKey.ifBlank { accountKeyOf(_agyAuthInfo.value) }
        preLogoutQuotaFingerprint = quotaFingerprint(_quotaSummary.value)
        loggedOutAwaitingFreshLogin = true
        restartedDaemonForCurrentLogin = false

        backendScope.launch {
            val hubUrl = AuthPreferences.currentHubUrl
            try {
                agyHubClient.authLogout(hubUrl)
                _agyAuthInfo.value = com.example.gemini.data.remote.AgyHubClient.AgyAuthInfo(
                    status = com.example.gemini.data.remote.AgyHubClient.AgyAuthStatus.UNAUTHENTICATED,
                    isLoggedIn = false
                )
                clearAccountCachesForSwitch(hubUrl)
                agyBridgeService.updateAuthState(isAuth = false, isChecking = false)
                _authFeedbackMessage.tryEmit("Logged out successfully.")
            } catch (e: Exception) {
                _authFeedbackMessage.tryEmit("Logout error: ${e.message}")
            } finally {
                _isAuthBusy.value = false
            }
        }
    }

    private val _activeInstances = MutableStateFlow<List<com.example.gemini.data.remote.AgyActiveInstance>>(emptyList())
    val activeInstances: StateFlow<List<com.example.gemini.data.remote.AgyActiveInstance>> = _activeInstances.asStateFlow()

    val isAnyGenerationOrTaskActive: StateFlow<Boolean> = combine(
        _activeInstances,
        _conversations
    ) { instances, convs ->
        instances.isNotEmpty() || convs.any { it.isRunning || it.notFullyIdle || it.hasActivity }
    }.stateIn(backendScope, SharingStarted.WhileSubscribed(5000), false)

    // Conversation running & background states derived from the sidebar summary stream (_conversations) and the
    // open chat's live stream (StreamAgentStateUpdates). Both use the hub rule (`status == RUNNING`) for running,
    // and `!fullyIdle` / `hasActivity` for background work. Without a stream frame yet, the summary decides.
    private data class StreamRunState(val conversationId: String, val loopRunning: Boolean, val fullyIdle: Boolean)
    private val _streamRun = MutableStateFlow<StreamRunState?>(null)

    private var quotaAfterRunJob: Job? = null

    init {
        // A finished run used quota: when the last running chat (the open one or one in the background) stops,
        // fetch the quota numbers again so the model picker and the chat pill show what is left now.
        backendScope.launch {
            combine(
                _conversations.map { list -> list.any { it.isRunning } },
                _streamRun.map { it?.loopRunning == true }
            ) { anyChat, openChat -> anyChat || openChat }
                .distinctUntilChanged()
                .drop(1)
                .collect { running -> if (!running) refreshQuotaAfterRun() }
        }
    }

    /** Only the quota summary (not the model list, so no spinner); runs ending close together refresh once. */
    private fun refreshQuotaAfterRun() {
        quotaAfterRunJob?.cancel()
        quotaAfterRunJob = backendScope.launch {
            delay(3_000) // the server books a run's usage a moment after it ends
            agyHubClient.retrieveUserQuotaSummary(forceRefresh = true, hubUrl = AuthPreferences.currentHubUrl)
                .onSuccess { applyQuotaSummary(it) }
                .onFailure { Log.w("AgyQuota", "quota refresh after run failed: ${it.message}") }
        }
    }

    // A just-sent (not queued) message shows the chat as running right away, until the stream confirms it
    // (the hub web UI does the same), so the Send button turns into Stop at once.
    private data class OptimisticSend(val conversationId: String, val tag: String)
    private val _optimisticSend = MutableStateFlow<OptimisticSend?>(null)
    private var optimisticTimeoutJob: Job? = null

    val isCurrentChatActivelyRunning: StateFlow<Boolean> = combine(
        _conversations,
        _currentConversation,
        systemConnectionState,
        _streamRun,
        _optimisticSend
    ) { convList, current, conn, stream, optimistic ->
        val curId = current?.id ?: return@combine false
        if (!conn.isHubOnline) return@combine false
        if (optimistic?.conversationId == curId) return@combine true
        stream?.takeIf { it.conversationId == curId }?.loopRunning
            ?: (convList.find { it.id == curId } ?: current).isRunning
    }.distinctUntilChanged()
    .stateIn(backendScope, SharingStarted.Eagerly, false)

    val isCurrentChatBackgroundActive: StateFlow<Boolean> = combine(
        combine(_conversations, _currentConversation, ::Pair),
        systemConnectionState,
        _activeInstances,
        _streamRun,
        isCurrentChatActivelyRunning
    ) { (convList, current), conn, instances, stream, activelyRunning ->
        val curId = current?.id ?: return@combine false
        val conv = convList.find { it.id == curId } ?: current
        val activeInst = instances.find { it.conversationId == curId }
        val streamBusy = stream?.takeIf { it.conversationId == curId }?.let { !it.fullyIdle } == true
        // a summary still RUNNING while the loop is idle is background work (subagents, background tasks)
        conn.isHubOnline && !activelyRunning &&
            (streamBusy || conv.isRunning || conv.notFullyIdle || conv.hasActivity || activeInst != null)
    }.distinctUntilChanged()
    .stateIn(backendScope, SharingStarted.Eagerly, false)

    // ---- queued messages (sent while the agent was working; the daemon delivers them when it is done)
    private val _queuedMessages = MutableStateFlow<List<com.example.gemini.domain.model.QueuedMessage>>(emptyList())
    val queuedMessages: StateFlow<List<com.example.gemini.domain.model.QueuedMessage>> = _queuedMessages.asStateFlow()
    // queued sends from this app the daemon's queue does not list yet: chat id → (client tag → entry)
    private val localQueued = java.util.concurrent.ConcurrentHashMap<String, LinkedHashMap<String, com.example.gemini.domain.model.QueuedMessage>>()
    // server queue entries removed here, hidden until the daemon's queue drops them
    private val hiddenQueuedIds = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    val connectionState: StateFlow<com.example.gemini.data.remote.BridgeConnectionState> = combine(_isServerOnline, isCurrentChatActivelyRunning) { online, streaming ->
        when {
            online == false -> com.example.gemini.data.remote.BridgeConnectionState.OFFLINE_ERROR
            streaming -> com.example.gemini.data.remote.BridgeConnectionState.STREAMING
            online == true -> com.example.gemini.data.remote.BridgeConnectionState.CONNECTED_READY
            else -> com.example.gemini.data.remote.BridgeConnectionState.CONNECTING
        }
    }.stateIn(backendScope, SharingStarted.Eagerly, com.example.gemini.data.remote.BridgeConnectionState.CONNECTING)

    private var currentConvPage = 1
    private var hasMoreConversations = false

    private var lastPrewarmedConvId: String? = null
    private var lastPrewarmedModelId: String? = null
    private var lastPrewarmedProjectPath: String? = null

    private var streamingJob: Job? = null
    private var persistentStreamJob: Job? = null
    @Volatile private var activeStreamConversationId: String? = null
    @Volatile private var currentTurnStartStep: Int = 0
    @Volatile private var totalStepsCount: Int = 0
    @Volatile private var currentAssistantMsgId: String? = null
    @Volatile private var currentTrajectoryId: String = ""

    /** Starts hub monitoring, conversation sync and auth checks (formerly ChatViewModel.init). */
    fun start() {
        // 1. Hub status live monitoring via WebSocket with backoff and foreground awareness
        backendScope.launch {
            var consecutiveFailures = 0
            val backoffDelays = listOf(2000L, 4000L, 8000L, 16000L, 30000L)
            val maxBackoffFailures = 4

            while (currentCoroutineContext().isActive) {
                if (!isAppInForeground) {
                    delay(5000L)
                    continue
                }
                try {
                    val wsUrl = AuthPreferences.currentBridgeWsUrl
                    agyBridgeService.monitorHubStatus(wsUrl).collect { status ->
                        consecutiveFailures = 0
                        // the bridge answers: learn its version (the app warns when it differs from the app's)
                        com.example.gemini.data.remote.BridgeInfo.refreshVersionIfUnknown()
                        when (status.status) {
                            "online" -> {
                                _isServerOnline.value = true
                                _isBridgeOnline.value = true
                                hasEverBeenConnected = true
                                _bridgeUiState.value = AntigravityBridgeUiState.Connected
                                _conversationError.value = null
                                syncAgyConversations(force = true)
                                val curConv = _currentConversation.value
                                val curId = curConv?.id
                                if (!curId.isNullOrBlank() && curId != "new" && curConv.title != "New Chat") {
                                    _conversationError.value = null
                                    _isLoadingConversation.value = true
                                    startPersistentStream(curId)
                                }
                                checkAgyAuthStatus(userInitiated = false)
                                refreshQuotas()
                                onHubOnline()
                            }
                            "starting" -> {
                                _isBridgeOnline.value = true
                                _bridgeUiState.value = AntigravityBridgeUiState.Connecting
                                _conversationError.value = null
                                _isConversationsLoading.value = true
                            }
                            "error" -> {
                                _isServerOnline.value = false
                                _isConversationsLoading.value = false
                                val errMsg = status.error ?: "Check server logs"
                                _conversationError.value = "Antigravity Hub failed to start: $errMsg"
                                if (hasEverBeenConnected) {
                                    _bridgeUiState.value = AntigravityBridgeUiState.Error("Antigravity Hub error: $errMsg")
                                } else {
                                    _bridgeUiState.value = AntigravityBridgeUiState.OfflineIdle
                                }
                            }
                            "stopped" -> {
                                _isServerOnline.value = false
                                _isBridgeOnline.value = true
                                if (hasEverBeenConnected) {
                                    _bridgeUiState.value = AntigravityBridgeUiState.Error("Antigravity Hub stopped.")
                                } else {
                                    _bridgeUiState.value = AntigravityBridgeUiState.OfflineIdle
                                }
                                if (_conversations.value.any { it.isRunning }) {
                                    _conversations.value = _conversations.value.map { if (it.isRunning) it.copy(isRunning = false) else it }
                                }
                                if (_currentConversation.value?.isRunning == true) {
                                    _currentConversation.value = _currentConversation.value?.copy(isRunning = false)
                                }
                            }
                        }
                    }
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) break
                    consecutiveFailures++
                    if (_isServerOnline.value != false) _isServerOnline.value = false
                    if (_isBridgeOnline.value != false) _isBridgeOnline.value = false
                    agyBridgeService.resetState()
                    com.example.gemini.data.remote.BridgeInfo.reset()

                    if (hasEverBeenConnected) {
                        _bridgeUiState.value = AntigravityBridgeUiState.Error("Antigravity connection lost. Server unreachable.")
                    } else {
                        _bridgeUiState.value = AntigravityBridgeUiState.OfflineIdle
                    }

                    if (consecutiveFailures >= maxBackoffFailures) {
                        delay(60_000L)
                    } else {
                        val waitMs = backoffDelays.getOrElse(consecutiveFailures - 1) { 30_000L }
                        delay(waitMs)
                    }
                }
            }
        }

        backendScope.launch {
            agyBridgeService.loginUrlEvents.collect { url ->
                if (url.isNotBlank()) {
                    _pendingLoginUrl.value = url
                    // a sign-in has started (even one the server started): show "Signing in…" until it finishes
                    if (!_isAuthBusy.value && !_agyAuthInfo.value.isLoggedIn) startLoginPoll(AuthPreferences.currentHubUrl)
                }
            }
        }

        com.example.gemini.data.remote.AgyAccounts.ensureAutoRefresh()
        backendScope.launch {
            agyBridgeService.agyAccountEvents.collect {
                checkAgyAuthStatus(userInitiated = false, accountChanged = true)
            }
        }
        com.example.gemini.data.remote.AgyAccounts.replyRunning = {
            _activeInstances.value.isNotEmpty() || _conversations.value.any { it.isRunning }
        }

        backendScope.launch {
            val savedId = authPrefs.preferredModelId.firstOrNull()
            val savedKey = authPrefs.preferredModelKey.firstOrNull()
            val initial = savedId ?: savedKey ?: ""
            if (initial.isNotBlank() && _selectedModelId.value.isBlank()) {
                _selectedModelId.value = initial
            }
            if (initial.isNotBlank() && pickedModelId.isBlank()) pickedModelId = initial
            // the start-up chat: only when nothing is open yet or it is still an empty Antigravity chat (a Claude
            // chat opened meanwhile must not be replaced)
            val cur = _currentConversation.value
            if (cur == null || (cur.agent == AgentKind.AGY && cur.title == "New Chat" && _messages.value.isEmpty())) {
                startNewChat()
            }
        }

        backendScope.launch {
            authPrefs.enabledModelIds.collect { ids ->
                _enabledModelIds.value = ids
                recomputeEnabledModels()
            }
        }

        // Keep active conversation title and summary live-synced when conversation list updates
        backendScope.launch {
            _conversations.collect { convList ->
                val activeId = _currentConversation.value?.id ?: return@collect
                val activeInList = convList.find { it.id == activeId } ?: return@collect
                val curr = _currentConversation.value ?: return@collect
                val titleDecision = AgyTitlePolicy.resolveSyncedTitle(
                    incomingHubTitle = activeInList.title,
                    localTitle = curr.title,
                    storedCustomTitle = customTitleBacking.getCustomTitle(activeId),
                    pendingRenameTitle = pendingRenames[activeId]
                )
                val newTitle = if (titleDecision.title.isNotBlank() &&
                    titleDecision.title != "Conversation" &&
                    titleDecision.title != "New Chat") {
                    titleDecision.title
                } else {
                    curr.title
                }
                val preservedStepCount = AgyTrajectoryPagePlanner.resolveStepCount(
                    lastKnownNonZero = maxOf(lastKnownStepCounts[activeId] ?: 0, curr.stepCount),
                    incomingCount = activeInList.stepCount
                )
                if (newTitle != curr.title ||
                    curr.hasCustomTitle != titleDecision.hasCustomTitle ||
                    preservedStepCount != curr.stepCount) {
                    _currentConversation.value = curr.copy(
                        title = newTitle,
                        hasCustomTitle = titleDecision.hasCustomTitle,
                        stepCount = preservedStepCount,
                        summary = activeInList.summary ?: curr.summary
                    )
                }
            }
        }

        // Periodic auto-reconnect monitor for Hub RPC streams & Bridge (every 20 seconds)
        backendScope.launch {
            delay(20_000)
            while (currentCoroutineContext().isActive) {
                checkBridgeHealth()
                if (agyBridgeService.hubStatus.value.status != "starting") {
                    if (_isServerOnline.value == true && syncJob?.isActive != true) {
                        android.util.Log.d("ChatViewModel", "Periodic check: reconnecting hub streams...")
                        syncAgyConversations(force = false)
                    }
                }
                delay(20_000)
            }
        }

        // Initial auth status check
        checkAgyAuthStatus(userInitiated = false)
    }

    fun refreshActiveInstances() {
        backendScope.launch {
            try {
                val httpUrl = AuthPreferences.currentBridgeHttpUrl
                val res = agyBridgeService.fetchActiveInstances(httpUrl)
                if (res.isSuccess) {
                    _activeInstances.value = res.getOrThrow()
                }
            } catch (e: Exception) {
                android.util.Log.w("GeminiApp", "refreshActiveInstances failed: ${e.message}")
            }
        }
    }

    fun terminateInstance(conversationId: String) {
        backendScope.launch {
            val httpUrl = AuthPreferences.currentBridgeHttpUrl
            val ok = agyBridgeService.terminateInstance(conversationId, httpUrl)
            if (ok) {
                _activeInstances.value = _activeInstances.value.filter { it.conversationId != conversationId }
            }
        }
    }

    private var syncJob: Job? = null
    private var cloudSyncJob: Job? = null
    private val summariesLock = Any()

    /**
     * Keeps the Antigravity cloud chats (Remote Agents) in the chat list, next to the hub's own. Quietly does nothing
     * for an account or hub without cloud agents.
     */
    @Volatile private var cloudSyncHealthy = false

    private fun syncCloudConversations(force: Boolean) {
        // the cloud project list loaded (the hub is ready for cloud calls): restart a cloud list that never got going
        AgyCloud.onAvailable = { if (!cloudSyncHealthy) syncCloudConversations(force = true) }
        // Settings → Antigravity → Cloud agents switched on or off
        AgyCloud.onEnabledChanged = { syncCloudConversations(force = true) }
        if (!AgyCloud.enabled.value) {
            // off: no cloud calls to the hub, and no cloud chats in the list (the open one stays until left)
            cloudSyncJob?.cancel()
            cloudSyncJob = null
            cloudSyncHealthy = false
            val activeId = _currentConversation.value?.id
            synchronized(summariesLock) {
                val all = _conversations.value
                if (all.any { it.isCloud && it.id != activeId }) {
                    _conversations.value = all.filter { !it.isCloud || it.id == activeId }
                }
            }
            return
        }
        if (!force && cloudSyncJob?.isActive == true) return
        cloudSyncJob?.cancel()
        cloudSyncHealthy = false
        cloudSyncJob = backendScope.launch {
            var backoff = 15_000L
            var warmups = 0
            while (currentCoroutineContext().isActive) {
                try {
                    agyHubClient.subscribeToSummaries(AuthPreferences.currentHubUrl, cloud = true).collect { update ->
                        backoff = 15_000L
                        cloudSyncHealthy = true
                        val activeId = _currentConversation.value?.id
                        val byId = synchronized(summariesLock) {
                            val map = _conversations.value.associateBy { it.id }.toMutableMap()
                            for (id in update.removedIds) {
                                if (map[id]?.isCloud == true && (id != activeId || _messages.value.isEmpty())) {
                                    map.remove(id)
                                    knownDaemonCascadeIds.remove(id)
                                }
                            }
                            for (c in update.updated) {
                                map[c.id] = applySummaryConversation(c, map[c.id])
                                knownDaemonCascadeIds.add(c.id)
                            }
                            _conversations.value = map.values.sortedByDescending { it.updatedAt }
                            map
                        }
                        // the open cloud chat follows its title and running state
                        val curr = _currentConversation.value
                        val fresh = activeId?.let { byId[it] }
                        if (curr != null && fresh != null && fresh.isCloud && curr.id == fresh.id) {
                            val titleDecision = AgyTitlePolicy.resolveSyncedTitle(
                                incomingHubTitle = fresh.title,
                                localTitle = curr.title,
                                storedCustomTitle = customTitleBacking.getCustomTitle(curr.id),
                                pendingRenameTitle = pendingRenames[curr.id]
                            )
                            val title = titleDecision.title.takeIf { it.isNotBlank() && it != "Conversation" && it != "New Chat" } ?: curr.title
                            val resolvedSteps = AgyTrajectoryPagePlanner.resolveStepCount(curr.stepCount, fresh.stepCount)
                            if (title != curr.title || curr.hasCustomTitle != titleDecision.hasCustomTitle ||
                                curr.isRunning != fresh.isRunning || curr.notFullyIdle != fresh.notFullyIdle ||
                                resolvedSteps != curr.stepCount) {
                                _currentConversation.value = curr.copy(
                                    title = title, hasCustomTitle = titleDecision.hasCustomTitle,
                                    stepCount = resolvedSteps,
                                    isRunning = fresh.isRunning, notFullyIdle = fresh.notFullyIdle,
                                    hasActivity = fresh.hasActivity, cloudProjectId = curr.cloudProjectId ?: fresh.cloudProjectId
                                )
                            }
                        }
                    }
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) break
                    val msg = e.message.orEmpty()
                    android.util.Log.w("AgyCloud", "cloud chat list: $msg")
                    cloudSyncHealthy = false
                    // no cloud agents for this account / hub: stop asking
                    if (msg.contains("PERMISSION_DENIED", true) || msg.contains("unimplemented", true)) break
                    // the hub is still starting (account switches not loaded): ask again soon
                    if (AgyCloud.isWarmingUp(msg) && warmups < 60) {
                        warmups++
                        delay(3_000L)
                        continue
                    }
                }
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(5 * 60_000L)
            }
        }
    }

    fun syncAgyConversations(force: Boolean = false) {
        syncCloudConversations(force)
        if (!force && syncJob?.isActive == true) return
        syncJob?.cancel()
        syncJob = backendScope.launch {
            _isConversationsLoading.value = true
            while (currentCoroutineContext().isActive) {
                try {
                    val hubUrl = AuthPreferences.currentHubUrl
                    agyHubClient.subscribeToSummaries(hubUrl).collect { update ->
                        val activeId = _currentConversation.value?.id
                        // the cloud chats' list (syncCloudConversations) writes the same list: one at a time
                        val (currentMap, sortedConvs) = synchronized(summariesLock) {
                            val currentMap = _conversations.value.associateBy { it.id }.toMutableMap()

                            // Remove empty, deleted, or abandoned sessions
                            for (delId in update.removedIds) {
                                if (delId != activeId || _messages.value.isEmpty()) {
                                    currentMap.remove(delId)
                                    knownDaemonCascadeIds.remove(delId)
                                }
                            }

                            // Add or update valid conversations
                            for (conv in update.updated) {
                                // a cloud chat the hub lists itself, while cloud agents are off in Settings
                                if (conv.isCloud && !AgyCloud.enabled.value && conv.id != activeId) continue
                                currentMap[conv.id] = applySummaryConversation(conv, currentMap[conv.id])
                                knownDaemonCascadeIds.add(conv.id)
                            }

                            val sortedConvs = currentMap.values.sortedByDescending { it.updatedAt }
                            _conversations.value = sortedConvs
                            currentMap to sortedConvs
                        }
                        // cloud chats run in Google's VM: their folders are not projects on this machine
                        com.example.gemini.data.daemon.TermuxDaemonManager.loadProjects(sortedConvs.filterNot { it.isCloud })

                        // Automatically synchronize active conversation title and metadata from daemon
                        if (activeId != null) {
                            val activeInMap = currentMap[activeId]
                            val curr = _currentConversation.value
                            if (activeInMap != null && curr != null && curr.id == activeId) {
                                val titleDecision = AgyTitlePolicy.resolveSyncedTitle(
                                    incomingHubTitle = activeInMap.title,
                                    localTitle = curr.title,
                                    storedCustomTitle = customTitleBacking.getCustomTitle(activeId),
                                    pendingRenameTitle = pendingRenames[activeId]
                                )
                                if (titleDecision.needsHubReconcile && titleDecision.title.isNotBlank()) {
                                    scheduleTitleReconcile(activeId, titleDecision.title)
                                }
                                val newTitle = if (titleDecision.title.isNotBlank() &&
                                    titleDecision.title != "Conversation" &&
                                    titleDecision.title != "New Chat") {
                                    titleDecision.title
                                } else {
                                    curr.title
                                }
                                val preservedStepCount = AgyTrajectoryPagePlanner.resolveStepCount(
                                    lastKnownNonZero = maxOf(lastKnownStepCounts[activeId] ?: 0, curr.stepCount),
                                    incomingCount = activeInMap.stepCount
                                )
                                if (preservedStepCount > 0) {
                                    lastKnownStepCounts[activeId] = preservedStepCount
                                }
                                val newWorkspaceUri = curr.workspaceUri.ifBlank { activeInMap.workspaceUri }
                                if (newTitle != curr.title ||
                                    curr.hasCustomTitle != titleDecision.hasCustomTitle ||
                                    newWorkspaceUri != curr.workspaceUri ||
                                    curr.isRunning != activeInMap.isRunning ||
                                    curr.notFullyIdle != activeInMap.notFullyIdle ||
                                    curr.hasActivity != activeInMap.hasActivity ||
                                    (preservedStepCount != curr.stepCount)) {
                                    _currentConversation.value = curr.copy(
                                        title = newTitle,
                                        hasCustomTitle = titleDecision.hasCustomTitle,
                                        summary = activeInMap.summary ?: curr.summary,
                                        workspaceUri = newWorkspaceUri,
                                        stepCount = preservedStepCount,
                                        isRunning = activeInMap.isRunning,
                                        notFullyIdle = activeInMap.notFullyIdle,
                                        hasActivity = activeInMap.hasActivity
                                    )
                                }
                            }
                        }
                        _hasReceivedInitialSync.value = true
                        if (systemConnectionState.value.isBridgeOnline) {
                            _isServerOnline.value = true
                            _isBridgeOnline.value = true
                        }
                        _conversationError.value = null
                        _isConversationsLoading.value = false
                        if (!_agyAuthInfo.value.isLoggedIn || _agyAuthInfo.value.status == com.example.gemini.data.remote.AgyHubClient.AgyAuthStatus.OFFLINE || _agyAuthInfo.value.status == com.example.gemini.data.remote.AgyHubClient.AgyAuthStatus.CHECKING) {
                            checkAgyAuthStatus(userInitiated = false)
                        }
                    }
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) {
                        break
                    }
                    android.util.Log.e("ChatViewModel", "subscribeToSummaries failed: ${e.message}")
                    _isServerOnline.value = false
                    if (_conversations.value.any { it.isRunning }) {
                        _conversations.value = _conversations.value.map { if (it.isRunning) it.copy(isRunning = false) else it }
                    }
                    if (_currentConversation.value?.isRunning == true) {
                        _currentConversation.value = _currentConversation.value?.copy(isRunning = false)
                    }
                    val rawErr = e.message ?: "Connection failed"
                    val helpfulMsg = if (rawErr.contains("Connect", ignoreCase = true) || rawErr.contains("Failed to connect", ignoreCase = true)) {
                        "Cannot connect to Antigravity Hub (${AuthPreferences.currentHubUrl}). Make sure 'agy --hub' is running."
                    } else {
                        "Antigravity Hub unreachable: $rawErr"
                    }
                    val isStarting = agyBridgeService.hubStatus.value.status == "starting"
                    if (_conversations.value.isEmpty() && !isStarting) {
                        _conversationError.value = helpfulMsg
                        _isConversationsLoading.value = false
                    } else if (isStarting || _conversations.value.isEmpty()) {
                        _isConversationsLoading.value = true
                    } else {
                        _isConversationsLoading.value = false
                    }
                    delay(20_000) // Auto-retry conversation sync every 20 seconds while offline
                }
            }
        }
    }

    private val isReconnectInProgress = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Retries all connections: both sidebar conversation list and active chat stream
     */
    override fun retryConnections() {
        if (!isReconnectInProgress.compareAndSet(false, true)) {
            android.util.Log.d("AgyChatBackend", "Reconnect already in progress, ignoring duplicate tap")
            return
        }

        backendScope.launch(Dispatchers.IO) {
            _isReconnecting.value = true
            _bridgeUiState.value = AntigravityBridgeUiState.Connecting
            _conversationError.value = null
            val endpointDisplay = AuthPreferences.currentBridgeWsUrl.replace("ws://", "").replace("/ws", "").ifBlank { "127.0.0.1:1234" }

            try {
                val bridgeUrl = authPrefs.agyBridgeHttpUrl.firstOrNull() ?: AuthPreferences.currentBridgeHttpUrl
                val reachable = com.example.gemini.data.remote.AgyBridgeService.instance.checkServerHealth(bridgeUrl)
                _isBridgeOnline.value = reachable
                _isServerOnline.value = reachable

                if (reachable) {
                    hasEverBeenConnected = true
                    _bridgeUiState.value = AntigravityBridgeUiState.Connected
                    syncAgyConversations(force = true)
                    val conv = _currentConversation.value
                    val isExistingConv = conv != null && conv.title != "New Chat" && _conversations.value.any { it.id == conv.id }
                    if (_messages.value.isEmpty() && isExistingConv) {
                        _isLoadingConversation.value = true
                    }
                    val convId = conv?.id
                    if (!convId.isNullOrBlank() && isExistingConv) {
                        startPersistentStream(convId)
                    }
                    refreshQuotas()
                    checkAgyAuthStatus()
                    com.example.gemini.data.daemon.TermuxDaemonManager.checkHealthAndReconnect(isSilent = false)
                } else {
                    _bridgeUiState.value = AntigravityBridgeUiState.Error("Bridge server not running on $endpointDisplay")
                }
            } catch (e: Exception) {
                _bridgeUiState.value = AntigravityBridgeUiState.Error("Failed to reach $endpointDisplay: ${e.message ?: "Unknown error"}")
            } finally {
                _isReconnecting.value = false
                isReconnectInProgress.set(false)
            }
        }
    }

    /**
     * Called when the app comes into focus / foreground.
     * Checks both RPC streams and reconnects if dropped.
     */
    override fun onAppForegrounded() {
        isAppInForeground = true
        android.util.Log.d("ChatViewModel", "App foregrounded: inspecting RPC streams...")
        backendScope.launch {
            val conv = _currentConversation.value
            val isExistingConv = conv != null && conv.title != "New Chat" && _conversations.value.any { it.id == conv.id }
            val isSyncActive = syncJob?.isActive == true
            val isStreamActive = persistentStreamJob?.isActive == true

            if (!isSyncActive || _isServerOnline.value != true) {
                syncAgyConversations(force = true)
            }
            if (conv != null && isExistingConv && (!isStreamActive || _isServerOnline.value != true)) {
                startPersistentStream(conv.id)
            }
            if (loggedOutAwaitingFreshLogin || !_agyAuthInfo.value.isLoggedIn || _agyAuthInfo.value.status == com.example.gemini.data.remote.AgyHubClient.AgyAuthStatus.CHECKING) {
                checkAgyAuthStatus(userInitiated = false)
            } else {
                refreshQuotas()
            }
            com.example.gemini.data.daemon.TermuxDaemonManager.checkHealthAndReconnect(isSilent = true)
        }
    }

    override fun onAppBackgrounded() {
        isAppInForeground = false
        android.util.Log.d("AgyChatBackend", "App backgrounded: pausing bridge retry loops")
    }

    fun onProjectChanged(projectPath: String) {
        _bridgeStatusMessage.value = null
        val conv = _currentConversation.value
        if (conv != null) {
            val uri = if (projectPath.isNotBlank()) {
                if (projectPath.startsWith("file://")) projectPath else "file://$projectPath"
            } else ""
            _currentConversation.value = conv.copy(workspaceUri = uri)
        }
        backendScope.launch {
            val httpUrl = AuthPreferences.currentBridgeHttpUrl
            val model = _selectedModelId.value.ifBlank { _availableModels.value.firstOrNull()?.id ?: "" }
            agyBridgeService.prewarm(
                conversationId = _currentConversation.value?.id,
                model = model,
                workspaceDir = projectPath,
                httpBaseUrl = httpUrl
            )
        }
    }

    fun onUserStartedTyping() {
        // No-op: agy --hub manages models dynamically without prewarm
    }

    private fun checkPrewarmCandidate(conv: Conversation) {
        // Official agy --hub manages models dynamically without prewarm
    }

    override fun startNewChat() {
        attachGen++
        com.example.gemini.data.live.AuraAgentEventBus.clearActiveProject()
        persistentStreamJob?.cancel()
        persistentStreamJob = null
        activeStreamConversationId = null
        currentAssistantMsgId = null
        currentTurnStartStep = 0
        totalStepsCount = 0
        isPromptInFlight = false
        hasStartedRunning = false
        hasSeenTurnActivity = false
        _isStreaming.value = false
        _bridgeStatusMessage.value = null
        clearOptimisticSend()
        _streamRun.value = null
        _queuedMessages.value = emptyList()
        // a new chat starts on the model the user last picked, not on the one an opened chat showed
        _availableModels.value.firstOrNull { it.id == pickedModelId || it.key == pickedModelId }
            ?.let { _selectedModelId.value = it.id }

        val modelToUse = if (_selectedModelId.value.isNotBlank()) {
            com.example.gemini.data.remote.AgyHubClient.resolveModelEnum(_selectedModelId.value)
        } else {
            (_enabledModels.value.firstOrNull()?.id ?: "")
        }
        val defaultProjPath = com.example.gemini.data.daemon.TermuxDaemonManager.activeProject.value?.path ?: ""
        val defaultWorkspaceUri = if (defaultProjPath.isNotBlank()) {
            if (defaultProjPath.startsWith("file://")) defaultProjPath else "file://$defaultProjPath"
        } else ""
        // a cloud project picked in the project chooser: the chat runs in Google's cloud (Remote Agents)
        val cloudProject = AgyCloud.selectedProjectId.value?.takeIf { AgyCloud.enabled.value }
        val newConv = Conversation(
            id = UUID.randomUUID().toString(),
            title = "New Chat",
            modelId = modelToUse,
            sessionId = UUID.randomUUID().toString(),
            workspaceUri = if (cloudProject != null) "" else defaultWorkspaceUri,
            cloudProjectId = cloudProject
        )
        _currentConversation.value = newConv
        resetEngineNow(newConv.id)
        com.example.gemini.ui.components.ToolCallExpansionCache.setChat(newConv.id)
        com.example.gemini.ui.components.CodeBlockExpansionCache.setChat(newConv.id)
        showEngineMessages(emptyList(), messagesVersion.incrementAndGet())
        _isLoadingConversation.value = false
        _conversationError.value = null
    }

    override fun selectConversation(id: String) {
        attachGen++
        if (id != activeStreamConversationId) stepsWanted.remove(id)
        Log.d("CHAT_OPEN_DEBUG", "👉 [ChatViewModel.selectConversation] id=$id, activeStreamId=$activeStreamConversationId, isLoading=${_isLoadingConversation.value}, msgCount=${_messages.value.size}")
        if (id == activeStreamConversationId && !_isLoadingConversation.value && _messages.value.isNotEmpty()) {
            Log.d("CHAT_OPEN_DEBUG", "👉 [ChatViewModel.selectConversation] Skipped: already active conversation with messages")
            return
        }

        persistentStreamJob?.cancel()
        persistentStreamJob = null
        activeStreamConversationId = id
        currentAssistantMsgId = null
        currentTurnStartStep = 0
        totalStepsCount = 0
        isPromptInFlight = false
        hasStartedRunning = false
        hasSeenTurnActivity = false
        resetEngineNow(id)
        com.example.gemini.ui.components.ToolCallExpansionCache.setChat(id)
        com.example.gemini.ui.components.CodeBlockExpansionCache.setChat(id)
        currentTrajectoryId = ""
        _isStreaming.value = false
        _bridgeStatusMessage.value = null
        showEngineMessages(emptyList(), messagesVersion.incrementAndGet())
        _isLoadingConversation.value = true
        clearOptimisticSend()
        _streamRun.value = null
        _queuedMessages.value = emptyList()

        backendScope.launch {
            _conversationError.value = null

            val baseConv = _conversations.value.find { it.id == id }
                ?: Conversation(id = id, title = "Antigravity Chat", sessionId = id)
            val customTitle = pendingRenames[id] ?: customTitleBacking.getCustomTitle(id)
            val restoredStepCount = AgyTrajectoryPagePlanner.resolveStepCount(
                lastKnownNonZero = lastKnownStepCounts[id] ?: 0,
                incomingCount = baseConv.stepCount
            )
            val conv = baseConv.copy(
                title = customTitle ?: baseConv.title,
                hasCustomTitle = customTitle != null || baseConv.hasCustomTitle,
                stepCount = restoredStepCount
            )
            Log.d("CHAT_OPEN_DEBUG", "👉 [ChatViewModel.selectConversation] Launching stream for conv: title='${conv.title}', id=${conv.id}")
            _currentConversation.value = conv
            com.example.gemini.data.live.ChatContextBridge.syncActiveProjectFromConversation(conv)
            // this app's pending queued sends for the chat (the daemon's queue arrives with the first frame)
            refreshQueuedMessages(id)
            chatModels[id]?.let { _selectedModelId.value = it }
            knownDaemonCascadeIds.add(id)

            // Connect persistent stream for real-time live streaming.
            // StreamAgentStateUpdates delivers the complete history in Chunk 0!
            startPersistentStream(id)
        }
    }

    /**
     * The project chooser picked a cloud project ([projectId]) or a local one (null). New chats start there, and the
     * chat on screen moves there too while nothing was sent in it yet.
     */
    fun setNewChatCloudProject(projectId: String?) {
        AgyCloud.select(projectId)
        val conv = _currentConversation.value ?: return
        if (conv.agent != AgentKind.AGY || _messages.value.isNotEmpty() || conv.cloudProjectId == projectId) return
        if (knownDaemonCascadeIds.contains(conv.id)) {
            // nothing sent yet, but the chat already exists on the hub (e.g. a voice call started it) and a hub chat
            // can't move between the cloud and the hub's machine: a fresh chat starts in the picked place instead
            startNewChat()
            return
        }
        _currentConversation.value = conv.copy(cloudProjectId = projectId, workspaceUri = if (projectId != null) "" else conv.workspaceUri)
    }

    /** The `Model` number of the model picked for the chat on screen (0 = not known), for voice calls. */
    fun planModelNumber(): Int = runCatching {
        exa.language_server_pb.Model.valueOf(AgyHubClient.resolveModelEnum(_selectedModelId.value)).value
    }.getOrDefault(0)

    /**
     * Voice call: makes sure the AGY chat on screen exists on the hub (a new chat is started there first) and is
     * streaming, so what the voice agent does in it shows up live. Returns the chat id and [planModelNumber].
     */
    suspend fun prepareVoiceCall(): Pair<String, Int> {
        val onScreen = _currentConversation.value?.takeIf { it.agent == AgentKind.AGY }
        val conv: Conversation = onScreen ?: run {
            withContext(Dispatchers.Main) { startNewChat() }
            _currentConversation.value ?: error("no chat")
        }
        if (conv.cloudProjectId != null) throw com.example.gemini.data.voice.AgyVoiceCall.CallRefused(com.example.gemini.data.voice.AgyVoiceCall.CLOUD_CHAT_NO_VOICE)
        var id = conv.id
        val modelEnum = AgyHubClient.resolveModelEnum(_selectedModelId.value)
        val ws = conv.workspaceUri.takeIf { it.isNotBlank() }?.let { if (it.startsWith("file://")) it else "file://$it" } ?: ""
        // Match upstream AntiGem v3: never call StartCascade on a chat that already exists on the hub,
        // because restarting the hub can reject StartCascade with "database was initialized by another opener".
        // Local Live Voice sessions exist only in the app store, so they still need a hub trajectory;
        // count store membership as "on hub" only for regular chats, not local VOICE sessions.
        val isLocalVoiceSession = com.example.gemini.domain.model.SessionClassification.isVoiceConversation(
            conv = conv,
            knownVoiceSessionIds = com.example.gemini.data.live.VoiceSessionStore.sessionIds(),
            activeVoiceConvId = com.example.gemini.data.live.ChatContextBridge.activeVoiceConvId
        )
        val onDaemon = knownDaemonCascadeIds.contains(id) ||
            (!isLocalVoiceSession && (_conversations.value.any { it.id == id } || _messages.value.isNotEmpty()))
        if (!onDaemon) {
            val startRes = agyHubClient.startCascade(cascadeId = id, modelEnum = modelEnum, workspaceUri = ws, cloudProjectId = conv.cloudProjectId)
            if (startRes.isFailure) {
                val err = startRes.exceptionOrNull()?.message.orEmpty()
                val isAlreadyRegistered = err.contains("already exists", ignoreCase = true) ||
                    err.contains("already registered", ignoreCase = true) ||
                    err.contains("duplicate", ignoreCase = true)
                val isOpenerConflict = err.contains("another opener", ignoreCase = true) ||
                    err.contains("want trajectory ID", ignoreCase = true) ||
                    err.contains("holds cascade ID", ignoreCase = true)
                when {
                    isAlreadyRegistered -> {
                        Log.d("ChatViewModel", "Cascade $id already exists on daemon, adopting for voice call")
                        knownDaemonCascadeIds.add(id)
                    }
                    isOpenerConflict -> {
                        // Brand-new chat hit a stale opener lock on the restarted hub: spin up a clean cascade ID once
                        val freshId = java.util.UUID.randomUUID().toString()
                        Log.w("ChatViewModel", "Fresh chat cascade $id hit opener conflict; retrying with $freshId")
                        agyHubClient.startCascade(cascadeId = freshId, modelEnum = modelEnum, workspaceUri = ws, cloudProjectId = conv.cloudProjectId).getOrThrow()
                        id = freshId
                        knownDaemonCascadeIds.add(id)
                    }
                    else -> startRes.getOrThrow()
                }
            } else {
                knownDaemonCascadeIds.add(id)
            }
        }

        // Tag voice-call chats as VOICE without locking an auto-generated title as custom
        val named = conv.copy(
            id = id,
            title = if (conv.title == "New Chat") "Voice chat" else conv.title,
            workspaceUri = ws,
            sessionType = com.example.gemini.domain.model.SessionClassification.SESSION_TYPE_VOICE
        )
        withContext(Dispatchers.Main) {
            if (_currentConversation.value?.id == conv.id) _currentConversation.value = named
            _conversations.value = _conversations.value.map {
                if (it.id == conv.id || it.id == id) it.copy(sessionType = com.example.gemini.domain.model.SessionClassification.SESSION_TYPE_VOICE) else it
            }
        }
        runCatching {
            chatDb.updateSessionMetadata(
                sessionId = id,
                title = named.title,
                sessionType = com.example.gemini.domain.model.SessionClassification.SESSION_TYPE_VOICE,
                customTitle = if (conv.hasCustomTitle) true else null
            )
        }
        withContext(Dispatchers.Main) { startPersistentStream(id) }
        return id to planModelNumber()
    }

    fun startPersistentStream(conversationId: String) {
        Log.d("CHAT_OPEN_DEBUG", "🌊 [ChatViewModel.startPersistentStream] convId=$conversationId, current activeId=$activeStreamConversationId, jobActive=${persistentStreamJob?.isActive}")
        if (conversationId.isBlank()) return

        // Another agent's chat is on screen: never stream it from the AGY hub
        if (_currentConversation.value?.let { it.id == conversationId && it.agent != AgentKind.AGY } == true) return

        // Brand new unsaved conversation: do not fetch trajectory from backend
        val isNewUnsaved = (_currentConversation.value?.id == conversationId && _currentConversation.value?.title == "New Chat" && _messages.value.isEmpty()) && !_conversations.value.any { it.id == conversationId }
        if (isNewUnsaved) {
            Log.d("CHAT_OPEN_DEBUG", "🌊 [ChatViewModel.startPersistentStream] Skipped: $conversationId is a brand new unsaved chat")
            _isLoadingConversation.value = false
            _conversationError.value = null
            return
        }

        if (activeStreamConversationId == conversationId && persistentStreamJob?.isActive == true) {
            Log.d("CHAT_OPEN_DEBUG", "🌊 [ChatViewModel.startPersistentStream] Already actively running for $conversationId")
            return
        }

        persistentStreamJob?.cancel()
        activeStreamConversationId = conversationId
        currentTurnStartStep = 0
        totalStepsCount = 0

        if (_messages.value.isEmpty()) {
            _isLoadingConversation.value = true
            _conversationError.value = null
        }

        persistentStreamJob = backendScope.launch(Dispatchers.IO) {
            val hubUrl = AuthPreferences.currentHubUrl
            var isFirstChunk = true
            val lastFrameAtMs = java.util.concurrent.atomic.AtomicLong(android.os.SystemClock.elapsedRealtime())
            var lastRehydrateAtMs = 0L

            engineLock.withLock {
                if (trajectoryEngine.conversationId != conversationId || _messages.value.isEmpty()) {
                    trajectoryEngine.reset(conversationId)
                }
            }

            Log.d("CHAT_OPEN_DEBUG", "🌊 [ChatViewModel.startPersistentStream] Starting loop for $conversationId on $hubUrl")
            com.example.gemini.ui.chat.ChatPerf.mark("request", "hub stream", conversationId)
            val tail = com.example.gemini.ui.chat.ChatPerf.probe("agy_tail")?.toIntOrNull() ?: (stepsWanted[conversationId] ?: OPEN_STEPS)
            val savedConvInitial = _conversations.value.find { it.id == conversationId }
            val curConvInitial = _currentConversation.value?.takeIf { it.id == conversationId }
            val isExistingChat = savedConvInitial != null ||
                knownDaemonCascadeIds.contains(conversationId) ||
                (curConvInitial != null && !AgyTitlePolicy.isGenericTitle(curConvInitial.title))

            var stepCount = AgyTrajectoryPagePlanner.resolveStepCount(
                lastKnownNonZero = lastKnownStepCounts[conversationId] ?: 0,
                incomingCount = maxOf(savedConvInitial?.stepCount ?: 0, curConvInitial?.stepCount ?: 0)
            )
            if (isExistingChat && stepCount <= 0) {
                // Wait briefly for summary CascadeTrajectorySummary.step_count before sending an initial bounded page.
                val syncedCount = withTimeoutOrNull(1_500L) {
                    _conversations
                        .map { list -> list.find { it.id == conversationId }?.stepCount ?: 0 }
                        .filter { it > 0 }
                        .firstOrNull()
                } ?: 0
                stepCount = AgyTrajectoryPagePlanner.resolveStepCount(
                    lastKnownNonZero = lastKnownStepCounts[conversationId] ?: 0,
                    incomingCount = syncedCount
                )
            }
            if (stepCount > 0) {
                lastKnownStepCounts[conversationId] = stepCount
            }

            fun toProtoSlice(bounds: AgyTrajectoryPagePlanner.PageBounds?): exa.language_server_pb.Slice? =
                bounds?.let { exa.language_server_pb.Slice(start_index = it.startIndex, end_index_exclusive = it.endIndexExclusive) }

            var stepsPage = toProtoSlice(
                AgyTrajectoryPagePlanner.planInitialPage(
                    totalSteps = stepCount,
                    tail = tail,
                    minOlderSteps = MIN_OLDER_STEPS,
                    pageEndSlack = PAGE_END_SLACK,
                    isExistingChat = isExistingChat
                )
            )
            loadedFrom[conversationId] = stepsPage?.start_index ?: 0
            var mismatchRetried = false
            val probeNoRehydrate = com.example.gemini.ui.chat.ChatPerf.probe("agy_norehydrate") == "1"
            if (stepsPage != null || probeNoRehydrate) {
                com.example.gemini.ui.chat.ChatPerf.note("agy page $conversationId: stepCount=$stepCount page=${stepsPage?.start_index}..${stepsPage?.end_index_exclusive} disable_rehydration=$probeNoRehydrate")
            }

            while (activeStreamConversationId == conversationId) {
                var rehydrateRequested = false
                var streamFailure: Exception? = null
                try {
                    kotlinx.coroutines.coroutineScope {
                        val collectJob = launch {
                            try {
                                agyHubClient.streamAgentStateUpdates(conversationId, hubUrl, stepsPage, probeNoRehydrate).collect { resp ->
                                    if (activeStreamConversationId != conversationId) {
                                        Log.d("CHAT_OPEN_DEBUG", "🌊 [ChatViewModel Stream] Dropping frame for inactive conversation (active=$activeStreamConversationId vs frame=$conversationId)")
                                        return@collect
                                    }

                                    lastFrameAtMs.set(android.os.SystemClock.elapsedRealtime())

                                    val update = resp.update
                                    val statusStr = update?.status?.name ?: ""
                                    val stepsCount = update?.main_trajectory_update?.steps_update?.steps?.size ?: 0
                                    Log.d("CHAT_OPEN_DEBUG", "📥 [ChatViewModel Stream Frame] convId=$conversationId, isFirstChunk=$isFirstChunk, status=$statusStr, stepsCount=$stepsCount")
                                    val historyChunk = isFirstChunk
                                    isFirstChunk = false
                                    val suFirst = update?.main_trajectory_update?.steps_update
                                    val total = suFirst?.total_length ?: 0
                                    if (total > 0) {
                                        lastKnownStepCounts[conversationId] = AgyTrajectoryPagePlanner.resolveStepCount(
                                            lastKnownNonZero = lastKnownStepCounts[conversationId] ?: 0,
                                            incomingCount = total
                                        )
                                    }
                                    if (historyChunk && stepsPage != null) {
                                        val lastIdx = suFirst?.indices?.lastOrNull()
                                        if (total > 0 && AgyTrajectoryPagePlanner.isPageMissingTail(total, lastIdx)) {
                                            if (!mismatchRetried) {
                                                mismatchRetried = true
                                                val corrected = AgyTrajectoryPagePlanner.recomputeOnMismatch(
                                                    serverTotal = total,
                                                    tail = tail,
                                                    pageEndSlack = PAGE_END_SLACK
                                                )
                                                Log.w("CHAT_OPEN_DEBUG", "agy page for $conversationId missed tail (lastIdx=$lastIdx, total=$total): retrying bounded ${corrected.startIndex}..${corrected.endIndexExclusive}")
                                                stepsPage = toProtoSlice(corrected)
                                                loadedFrom[conversationId] = corrected.startIndex
                                                rehydrateRequested = true
                                                throw kotlinx.coroutines.CancellationException("bounded page retry")
                                            } else {
                                                Log.w("CHAT_OPEN_DEBUG", "agy page for $conversationId missed tail after retry (total=$total): keeping bounded page")
                                                suFirst?.indices?.firstOrNull()?.let { loadedFrom[conversationId] = it }
                                            }
                                        } else {
                                            suFirst?.indices?.firstOrNull()?.let { loadedFrom[conversationId] = it }
                                        }
                                    }
                                    if (com.example.gemini.ui.chat.ChatPerf.on) {
                                        val su = update?.main_trajectory_update?.steps_update
                                        val steps = "steps=${su?.steps?.size ?: 0} idx=${su?.indices?.firstOrNull()}..${su?.indices?.lastOrNull()} total=${su?.total_length} bounds=${su?.page_bounds?.start_index}..${su?.page_bounds?.end_index_exclusive}"
                                        if (historyChunk) {
                                            com.example.gemini.ui.chat.ChatPerf.mark("response", "first frame size=${resp.adapter.encodedSize(resp)} $steps", conversationId)
                                        } else if (su != null && su.indices.firstOrNull() == 0 && su.steps.size > 1) {
                                            com.example.gemini.ui.chat.ChatPerf.note("full re-send $conversationId size=${resp.adapter.encodedSize(resp)} $steps")
                                        }
                                    }
                                    val (msgs, msgsVersion) = engineLock.withLock {
                                        if (activeStreamConversationId != conversationId) return@withLock null
                                        if (update != null) trajectoryEngine.ingestAgentStateUpdate(update)
                                        if (historyChunk) com.example.gemini.ui.chat.ChatPerf.mark("history applied", "", conversationId)
                                        com.example.gemini.ui.chat.ChatPerf.emit { trajectoryEngine.toChatMessages(conversationId) } to messagesVersion.incrementAndGet()
                                    } ?: return@collect
                                    trajectoryEngine.contextUsage?.let { u ->
                                        if (_contextUsage.value?.let { it.conversationId == conversationId && it.usage == u } != true) {
                                            _contextUsage.value = ContextUsage(conversationId, u)
                                        }
                                    }
                                    // a compaction finished in this running chat
                                    if (trajectoryEngine.takeLiveCheckpoints() > 0) onCompacted(conversationId)
                                    trajectoryEngine.takeCheckpointsToLoad().takeIf { it.isNotEmpty() }?.let { loadCheckpointDetails(conversationId, it) }
                                    // a sent /compact that ended without one (stopped, failed): not compacting any more
                                    _compacting.value?.takeIf { it.conversationId == conversationId }?.let { c ->
                                        if (trajectoryEngine.isRunning) c.sawRunning = true
                                        else if (c.sawRunning || (trajectoryEngine.fullyIdle && _optimisticSend.value?.conversationId != conversationId)) _compacting.value = null
                                    }
                                    if (update != null) {
                                        val isLiveActive = _isStreaming.value || isPromptInFlight ||
                                            _optimisticSend.value?.conversationId == conversationId ||
                                            _streamRun.value?.let { it.conversationId == conversationId && it.loopRunning } == true
                                        maybeShowLiveVerificationDialog(conversationId, update, historyChunk, isLiveActive)
                                    }


                                    withContext(Dispatchers.Main) {
                                        if (activeStreamConversationId != conversationId) return@withContext
                                        _isServerOnline.value = true
                                        _conversationError.value = null
                                        _isLoadingConversation.value = false
                                        _isReconnecting.value = false

                                        val isRunning = trajectoryEngine.isRunning
                                        val isWaiting = trajectoryEngine.isWaitingInteraction
                                        _isStreaming.value = isRunning && !isWaiting
                                        _streamRun.value = StreamRunState(conversationId, isRunning, trajectoryEngine.fullyIdle)
                                        _optimisticSend.value?.let { o ->
                                            // the sent message started (loop running) or already finished (its step is there)
                                            if (o.conversationId == conversationId && (isRunning || trajectoryEngine.hasSeenClientTag(o.tag))) {
                                                clearOptimisticSend()
                                            }
                                        }
                                        refreshQueuedMessages(conversationId)

                                        Log.d("CHAT_OPEN_DEBUG", "✨ [ChatViewModel State Update] convId=$conversationId, msgsCount=${msgs.size}, isRunning=$isRunning, isWaiting=$isWaiting")

                                        showEngineMessages(msgs, msgsVersion)
                                        if (historyChunk) adoptChatModelFromHistory(conversationId, msgs)
                                        if (msgs.isNotEmpty()) {
                                            // Emit proactive structured events for Voice announcements (#8)
                                            val latestAssistant = msgs.lastOrNull { it.role == MessageRole.ASSISTANT }
                                            val pendingAsk = latestAssistant?.toolCalls?.lastOrNull {
                                                it.toolType == com.example.gemini.domain.model.ToolType.ASK_CHOICE &&
                                                    it.status == "AWAITING_CHOICE"
                                            }
                                            if (pendingAsk != null && !historyChunk) {
                                                val firstQ = pendingAsk.questionnaire?.questions?.firstOrNull()
                                                val qText = firstQ?.prompt?.takeIf { it.isNotBlank() }
                                                    ?: pendingAsk.command.takeIf { it.isNotBlank() }
                                                    ?: pendingAsk.name.ifBlank { "Question" }
                                                val qOpts = firstQ?.options?.map { it.label } ?: emptyList()
                                                val qKey = "${conversationId}:${pendingAsk.stepIndex}:${firstQ?.id ?: qText.hashCode()}"
                                                com.example.gemini.data.live.AuraAgentEventBus.emit(
                                                    com.example.gemini.data.live.AuraAgentEvent.QuestionAsked(
                                                        conversationId = conversationId,
                                                        questionKey = qKey,
                                                        promptSummary = qText,
                                                        options = qOpts
                                                    )
                                                )
                                            }
                                            val failedTool = latestAssistant?.toolCalls?.lastOrNull { tc ->
                                                (tc.status.equals("ERROR", ignoreCase = true) || tc.status.equals("FAILED", ignoreCase = true)) &&
                                                    tc.output.isNotBlank() &&
                                                    !tc.output.contains("Stopped", ignoreCase = true) &&
                                                    !tc.output.contains("cancel", ignoreCase = true) &&
                                                    !tc.output.contains("abort", ignoreCase = true)
                                            }
                                            if (failedTool != null && !historyChunk && !isRunning) {
                                                com.example.gemini.data.live.AuraAgentEventBus.emit(
                                                    com.example.gemini.data.live.AuraAgentEvent.RealError(
                                                        conversationId = conversationId,
                                                        errorTitle = failedTool.name.ifBlank { "Execution Error" },
                                                        errorMessage = failedTool.output
                                                    )
                                                )
                                            }
                                            _currentConversation.value?.let { activeConv ->
                                                val latestText = msgs.lastOrNull { it.content.isNotBlank() }?.content.orEmpty()
                                                com.example.gemini.data.live.ChatContextBridge.syncActiveProjectFromConversation(activeConv, latestText)
                                                if (!isRunning) {
                                                    com.example.gemini.data.live.ChatContextBridge.persistConversationMetadata(activeConv, latestText)
                                                }
                                            }

                                            msgs.flatMap { it.toolCalls }.filter {
                                                it.toolType == com.example.gemini.domain.model.ToolType.GENERATE_IMAGE && it.output.isNotBlank()
                                            }.forEach { tc ->
                                                val resolved = com.example.gemini.data.remote.HubMediaResolver.resolveMediaUri(application, tc.output, agyHubClient, hubUrl)
                                                if (resolved.isNotBlank()) {
                                                    com.example.gemini.data.remote.HubMediaResolver.persistGeneratedImageCopy(application, resolved, tc.command)
                                                }
                                            }
                                            msgs.flatMap { it.attachments }.filter { it.isImage && it.path.isNotBlank() }.forEach { att ->
                                                val rawUri = if (att.path.startsWith("file://") || att.path.startsWith("http")) att.path else "file://${att.path}"
                                                com.example.gemini.data.remote.HubMediaResolver.resolveMediaUri(application, rawUri, agyHubClient, hubUrl)
                                            }
                                        }
                                    }
                                }
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                streamFailure = e
                            }
                        }

                        val watchdogJob = launch {
                            var mismatchSinceMs = 0L
                            while (isActive && collectJob.isActive && activeStreamConversationId == conversationId) {
                                delay(1_000L)
                                val now = android.os.SystemClock.elapsedRealtime()
                                val streamRunning = _streamRun.value?.let { it.conversationId == conversationId && it.loopRunning } == true
                                val optimisticActive = _optimisticSend.value?.conversationId == conversationId
                                val summaryConv = _conversations.value.find { it.id == conversationId }
                                val summaryIdle = summaryConv != null && !summaryConv.isRunning
                                val silentMs = now - lastFrameAtMs.get()
                                if (streamRunning && !optimisticActive && summaryIdle && silentMs >= 5_000L) {
                                    if (mismatchSinceMs == 0L) mismatchSinceMs = now
                                    if (now - mismatchSinceMs >= 4_000L && now - lastRehydrateAtMs >= 10_000L) {
                                        Log.w("CHAT_OPEN_DEBUG", "🔄 [ChatViewModel Stream Watchdog] Stream RUNNING while summary IDLE and silent for ${silentMs}ms (convId=$conversationId); rehydrating")
                                        lastRehydrateAtMs = now
                                        val latestKnownTotal = maxOf(
                                            lastKnownStepCounts[conversationId] ?: 0,
                                            _conversations.value.find { it.id == conversationId }?.stepCount ?: 0
                                        )
                                        if (latestKnownTotal > 0 || stepsPage != null) {
                                            val bounded = AgyTrajectoryPagePlanner.recomputeOnMismatch(
                                                serverTotal = latestKnownTotal,
                                                tail = tail,
                                                pageEndSlack = PAGE_END_SLACK
                                            )
                                            stepsPage = toProtoSlice(bounded)
                                            loadedFrom[conversationId] = bounded.startIndex
                                        }
                                        rehydrateRequested = true
                                        collectJob.cancel()
                                        break
                                    }
                                } else {
                                    mismatchSinceMs = 0L
                                }
                            }
                        }

                        collectJob.join()
                        watchdogJob.cancel()
                    }

                    if (rehydrateRequested && activeStreamConversationId == conversationId) {
                        isFirstChunk = true
                        continue
                    }
                    streamFailure?.let { throw it }

                    if (isFirstChunk) {
                        if (activeStreamConversationId != conversationId) break
                        val isHubOnline = agyBridgeService.hubStatus.value.status == "online"
                        Log.w("CHAT_OPEN_DEBUG", "⚠️ [ChatViewModel Stream Loop] Stream finished without delivering frames: isFirstChunk=true, isHubOnline=$isHubOnline")
                        withContext(Dispatchers.Main) {
                            _isLoadingConversation.value = false
                            _isReconnecting.value = false
                            val isKnownExisting = _conversations.value.any { it.id == conversationId && it.title != "New Chat" }
                            if (activeStreamConversationId == conversationId) {
                                if (isKnownExisting && _messages.value.isEmpty()) {
                                    _conversationError.value = "No messages received from Antigravity. Tap Retry."
                                    _isServerOnline.value = isHubOnline
                                } else {
                                    _conversationError.value = null
                                }
                            }
                        }
                        break
                    } else {
                        // Normal disconnection after receiving data; clean up in-flight states and stop loop so banner stays stable
                        withContext(Dispatchers.Main) {
                            _isServerOnline.value = false
                            _isReconnecting.value = false
                            if (isPromptInFlight || _isStreaming.value) {
                                isPromptInFlight = false
                                _isStreaming.value = false
                                cancelEngineRunning()
                                markLastAssistantMessageDisconnected()
                            }
                        }
                        break
                    }
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) {
                        break
                    }
                    Log.e("CHAT_OPEN_DEBUG", "❌ [ChatViewModel Stream Exception] convId=$conversationId: ${e.message}", e)
                    Log.w("ChatViewModel", "Persistent stream error ($conversationId): ${e.message}")
                    val rawErr = e.localizedMessage ?: e.message ?: e.toString()
                    val helpfulMsg = if (rawErr.contains("Connect", ignoreCase = true) || rawErr.contains("Failed to connect", ignoreCase = true)) {
                        "Cannot connect to Antigravity. Make sure Antigravity is running and tap Retry."
                    } else {
                        "Error loading conversation: $rawErr"
                    }

                    withContext(Dispatchers.Main) {
                        _isServerOnline.value = false
                        _isReconnecting.value = false
                        _isLoadingConversation.value = false
                        if (_messages.value.isEmpty()) {
                            _conversationError.value = helpfulMsg
                        }
                        if (isPromptInFlight || _isStreaming.value) {
                            isPromptInFlight = false
                            _isStreaming.value = false
                            cancelEngineRunning()
                            markLastAssistantMessageDisconnected()
                        }
                    }
                    break
                }
            }
            // no live stream for this chat any more: its sidebar summary decides again
            _streamRun.compareAndSet(_streamRun.value?.takeIf { it.conversationId == conversationId }, null)
        }
    }

    private fun clearOptimisticSend() {
        optimisticTimeoutJob?.cancel()
        optimisticTimeoutJob = null
        _optimisticSend.value = null
    }

    private fun startOptimisticSend(conversationId: String, tag: String) {
        optimisticTimeoutJob?.cancel()
        _optimisticSend.value = OptimisticSend(conversationId, tag)
        // safety net only: the stream normally confirms within a moment
        optimisticTimeoutJob = backendScope.launch {
            delay(30_000)
            if (_optimisticSend.value?.tag == tag) _optimisticSend.value = null
        }
    }

    /** The open chat's queue: the daemon's queued messages plus sends from this app it does not list yet. */
    private fun refreshQueuedMessages(conversationId: String) {
        if (_currentConversation.value?.id != conversationId) return
        val server = trajectoryEngine.queuedMessages()
        val serverIds = server.map { it.id }.toSet()
        synchronized(hiddenQueuedIds) { hiddenQueuedIds.retainAll(serverIds) }
        val serverTags = server.flatMap { it.tags }.toSet()
        val local = localQueued[conversationId]
        val pending = if (local == null) emptyList() else synchronized(local) {
            // listed by the daemon now (or already delivered): no longer pending here
            local.keys.removeAll { it in serverTags || trajectoryEngine.hasSeenClientTag(it) }
            local.values.toList()
        }
        _queuedMessages.value = server.filter { it.id !in hiddenQueuedIds }.map { e ->
            com.example.gemini.domain.model.QueuedMessage(
                id = e.id,
                text = e.text,
                attachmentCount = e.media.size,
                // NEXT_INVOCATION ones are being delivered right now
                canSendNow = e.deliveryStrategy != exa.language_server_pb.MessageDeliveryStrategy.MESSAGE_DELIVERY_STRATEGY_NEXT_INVOCATION,
                canDelete = true
            )
        } + pending
    }

    private fun markLastAssistantMessageDisconnected() {
        val list = _messages.value.toMutableList()
        var updated = false
        for (i in list.indices.reversed()) {
            val msg = list[i]
            if (msg.role == MessageRole.ASSISTANT && msg.isStreaming) {
                val newContent = if (msg.content.isBlank() && msg.toolCalls.isEmpty()) {
                    "⚠️ Connection to Antigravity daemon was interrupted."
                } else {
                    msg.content
                }
                list[i] = msg.copy(content = newContent, isStreaming = false)
                updated = true
            }
        }
        if (updated) {
            _messages.value = list
            com.example.gemini.ui.chat.ChatFeedCache.prewarm(list)
        }
    }

    override fun deleteConversation(id: String) {
        backendScope.launch {
            _conversations.value = _conversations.value.filter { it.id != id }
            knownDaemonCascadeIds.remove(id)
            customTitleBacking.clearCustomTitle(id)
            pendingRenames.remove(id)
            lastKnownStepCounts.remove(id)
            val hubUrl = AuthPreferences.currentHubUrl
            agyHubClient.deleteCascadeTrajectory(id, hubUrl)
            if (_currentConversation.value?.id == id) {
                val remaining = _conversations.value
                if (remaining.isNotEmpty()) {
                    selectConversation(remaining.first().id)
                } else {
                    startNewChat()
                }
            }
        }
    }

    private fun applySummaryConversation(incoming: Conversation, prev: Conversation?): Conversation {
        val preservedSteps = AgyTrajectoryPagePlanner.resolveStepCount(
            lastKnownNonZero = maxOf(lastKnownStepCounts[incoming.id] ?: 0, prev?.stepCount ?: 0),
            incomingCount = incoming.stepCount
        )
        if (preservedSteps > 0) {
            lastKnownStepCounts[incoming.id] = preservedSteps
        }
        val titleDecision = AgyTitlePolicy.resolveSyncedTitle(
            incomingHubTitle = incoming.title,
            localTitle = prev?.title,
            storedCustomTitle = customTitleBacking.getCustomTitle(incoming.id),
            pendingRenameTitle = pendingRenames[incoming.id]
        )
        if (titleDecision.needsHubReconcile && titleDecision.title.isNotBlank()) {
            scheduleTitleReconcile(incoming.id, titleDecision.title)
        }
        val preservedType = if (
            com.example.gemini.domain.model.SessionClassification.isVoiceSessionType(prev?.sessionType)
        ) com.example.gemini.domain.model.SessionClassification.SESSION_TYPE_VOICE
        else incoming.sessionType
        return incoming.copy(
            title = titleDecision.title.ifBlank { incoming.title },
            stepCount = preservedSteps,
            hasCustomTitle = titleDecision.hasCustomTitle,
            sessionType = preservedType
        )
    }

    private fun scheduleTitleReconcile(id: String, customTitle: String) {
        val now = System.currentTimeMillis()
        val prevAt = lastTitleReconcileAtMs[id] ?: 0L
        if (now - prevAt < 15_000L) return
        lastTitleReconcileAtMs[id] = now
        backendScope.launch {
            agyHubClient.updateConversationTitle(id, customTitle, AuthPreferences.currentHubUrl)
                .onFailure { e -> Log.w("AgyChatBackend", "custom title reconcile failed for $id: ${e.message}") }
        }
    }

    /** Renames a chat: durably saves the custom title locally first, then syncs the hub annotation. */
    fun renameConversation(id: String, title: String) {
        val clean = title.trim().ifBlank { return }
        val existingConv = _conversations.value.find { it.id == id }
            ?: _currentConversation.value?.takeIf { it.id == id }
        val oldTitle = existingConv?.title
        val oldCustomTitle = customTitleBacking.getCustomTitle(id)
        val hadCustomFlag = existingConv?.hasCustomTitle == true || oldCustomTitle != null
        val sessionType = existingConv?.sessionType ?: com.example.gemini.domain.model.SessionClassification.SESSION_TYPE_CHAT

        pendingRenames[id] = clean
        customTitleBacking.setCustomTitle(id, clean)
        _conversations.value = _conversations.value.map {
            if (it.id == id) it.copy(title = clean, hasCustomTitle = true) else it
        }
        _currentConversation.value?.let {
            if (it.id == id) _currentConversation.value = it.copy(title = clean, hasCustomTitle = true)
        }
        backendScope.launch {
            runCatching { chatDb.saveCustomTitle(id, clean, sessionType) }
            agyHubClient.updateConversationTitle(id, clean, AuthPreferences.currentHubUrl).onSuccess {
                pendingRenames.remove(id, clean)
            }.onFailure { e ->
                Log.w("AgyChatBackend", "rename failed: ${e.message}")
                if (pendingRenames.remove(id, clean)) {
                    if (oldCustomTitle != null) {
                        customTitleBacking.setCustomTitle(id, oldCustomTitle)
                    } else {
                        customTitleBacking.clearCustomTitle(id)
                    }
                    runCatching { chatDb.revertCustomTitle(id, oldTitle, hadCustomFlag, sessionType) }
                    if (oldTitle != null) {
                        _conversations.value = _conversations.value.map {
                            if (it.id == id && it.title == clean) it.copy(title = oldTitle, hasCustomTitle = hadCustomFlag) else it
                        }
                        _currentConversation.value?.let {
                            if (it.id == id && it.title == clean) _currentConversation.value = it.copy(title = oldTitle, hasCustomTitle = hadCustomFlag)
                        }
                    }
                    com.example.gemini.ui.components.AppToastHelper.showToast(
                        "Could not rename: ${e.message}", com.example.gemini.ui.components.ChatToastType.ERROR
                    )
                }
            }
        }
    }

    /** Archives / unarchives a chat: the daemon stores it in the chat's annotations and the summaries stream pushes it back. */
    fun setArchived(id: String, archived: Boolean) {
        val before = _conversations.value.find { it.id == id }?.archived ?: return
        if (before == archived) return
        _conversations.value = _conversations.value.map { if (it.id == id) it.copy(archived = archived) else it }
        _currentConversation.value?.let { if (it.id == id) _currentConversation.value = it.copy(archived = archived) }
        backendScope.launch {
            agyHubClient.setConversationArchived(id, archived, AuthPreferences.currentHubUrl).onFailure { e ->
                Log.w("AgyChatBackend", "archive failed: ${e.message}")
                _conversations.value = _conversations.value.map { if (it.id == id) it.copy(archived = before) else it }
                _currentConversation.value?.let { if (it.id == id) _currentConversation.value = it.copy(archived = before) }
                com.example.gemini.ui.components.AppToastHelper.showToast(
                    "Could not ${if (archived) "archive" else "unarchive"}: ${e.message}", com.example.gemini.ui.components.ChatToastType.ERROR
                )
            }
        }
    }

    override fun forkConversation(id: String) {
        backendScope.launch {
            _isLoadingConversation.value = true
            _conversationError.value = null
            try {
                val hubUrl = AuthPreferences.currentHubUrl
                val res = agyHubClient.forkConversation(sourceCascadeId = id, forkAtStepIndex = null, hubUrl = hubUrl)
                if (res.isSuccess) {
                    val newCascadeId = res.getOrThrow()
                    if (newCascadeId.isNotBlank()) {
                        selectConversation(newCascadeId)
                    }
                } else {
                    _conversationError.value = "Fork failed: ${res.exceptionOrNull()?.message}"
                }
            } catch (e: Exception) {
                android.util.Log.e("ChatViewModel", "Fork failed: ${e.message}")
                _conversationError.value = "Fork error: ${e.message}"
            } finally {
                _isLoadingConversation.value = false
            }
        }
    }

    /** The model each chat was last given (the picker shows it when the chat is opened). */
    private val chatModels = java.util.concurrent.ConcurrentHashMap<String, String>()

    fun rememberChatModel(chatId: String, modelId: String) {
        if (chatId.isBlank() || modelId.isBlank()) return
        chatModels[chatId] = modelId
        if (_currentConversation.value?.id == chatId) _selectedModelId.value = modelId
    }

    /**
     * On opening a chat whose model was not picked in this session, the picker shows the model of its last reply
     * (as Claude / OpenCode chats do). Only for this chat: the saved default model is left as it is.
     */
    private fun adoptChatModelFromHistory(chatId: String, msgs: List<ChatMessage>) {
        if (chatModels.containsKey(chatId)) return
        val lastModel = msgs.lastOrNull { it.role == MessageRole.ASSISTANT && !it.modelId.isNullOrBlank() }?.modelId ?: return
        val model = _availableModels.value.firstOrNull { it.id == lastModel || it.key == lastModel } ?: return
        rememberChatModel(chatId, model.id)
    }

    /** The model a message to [chatId] should use: the one set for that chat, else the picker's. */
    fun modelOfChat(chatId: String): String = chatModels[chatId] ?: _selectedModelId.value

    fun selectModel(modelId: String) {
        _currentConversation.value?.takeIf { it.agent == AgentKind.AGY }?.let { chatModels[it.id] = modelId }
        _selectedModelId.value = modelId
        pickedModelId = modelId
        _bridgeStatusMessage.value = null
        val conv = _currentConversation.value
        if (conv != null && conv.agent == AgentKind.AGY) {
            val updated = conv.copy(modelId = modelId)
            _currentConversation.value = updated
            _conversations.value = _conversations.value.map { if (it.id == updated.id) updated else it }
        }
        val modelObj = _availableModels.value.find { it.id == modelId || it.key == modelId }
        val modelKey = modelObj?.key ?: ""
        val modelName = modelObj?.displayName ?: ""
        backendScope.launch {
            authPrefs.savePreferredModel(modelId = modelId, modelKey = modelKey, displayName = modelName)
        }
    }


    override fun sendMessage(content: String) {
        if (content.isBlank() && _attachments.value.isEmpty()) return

        val state = systemConnectionState.value
        if (!state.canSend) {
            val reason = when (state.status) {
                com.example.gemini.data.remote.SystemStatus.OFFLINE -> "Server is offline. Please start the server."
                com.example.gemini.data.remote.SystemStatus.STARTING -> "Server is starting up. Please wait..."
                com.example.gemini.data.remote.SystemStatus.ACQUIRING_CSRF -> "Acquiring security token. Please wait..."
                com.example.gemini.data.remote.SystemStatus.CHECKING_AUTH -> "Verifying authentication. Please wait..."
                com.example.gemini.data.remote.SystemStatus.UNAUTHENTICATED -> "Please sign in to send messages."
                com.example.gemini.data.remote.SystemStatus.ERROR -> "Server error. Please check server logs."
                else -> "Cannot send message right now."
            }
            android.widget.Toast.makeText(application, reason, android.widget.Toast.LENGTH_SHORT).show()
            return
        }

        val currentAtts = _attachments.value
        val finalPrompt = content.trim().ifBlank {
            if (currentAtts.any { it.isAudio }) "Voice note" else if (currentAtts.any { it.isImage }) "Image" else "Attachment"
        }
        _attachments.value = emptyList()

        val conv = _currentConversation.value ?: return
        val userMsg = ChatMessage(
            conversationId = conv.id,
            role = MessageRole.USER,
            content = finalPrompt,
            attachments = currentAtts
        )

        var updatedConv = customTitleBacking.getCustomTitle(conv.id)?.let { custom ->
            conv.copy(title = custom, hasCustomTitle = true)
        } ?: conv
        val hasLoadedMessages = _messages.value.isNotEmpty()
        val isKnownDaemon = knownDaemonCascadeIds.contains(conv.id)
        val savedConv = _conversations.value.find { it.id == conv.id }
        val knownSteps = maxOf(
            conv.stepCount,
            savedConv?.stepCount ?: 0,
            lastKnownStepCounts[conv.id] ?: 0
        )
        val shouldAutoTitle = AgyTitlePolicy.shouldAutoTitleOnSend(
            currentTitle = updatedConv.title,
            isKnownDaemonCascade = isKnownDaemon,
            existsInSavedConversations = savedConv != null,
            knownStepCount = knownSteps,
            hasCustomTitleMarker = customTitleBacking.hasCustomTitle(conv.id) || pendingRenames.containsKey(conv.id),
            conversationHasCustomFlag = updatedConv.hasCustomTitle || savedConv?.hasCustomTitle == true,
            hasLoadedMessages = hasLoadedMessages
        )
        if (shouldAutoTitle) {
            val firstLine = com.example.gemini.data.remote.PromptExpansion.collapse(finalPrompt).trim().lines().firstOrNull { it.isNotBlank() } ?: "Chat"
            val cleanTitle = firstLine.take(40) + if (firstLine.length > 40) "..." else ""
            updatedConv = updatedConv.copy(title = cleanTitle)
        }

        updatedConv = updatedConv.copy(updatedAt = System.currentTimeMillis())
        _currentConversation.value = updatedConv
        com.example.gemini.data.live.ChatContextBridge.syncActiveProjectFromConversation(updatedConv, finalPrompt)
        com.example.gemini.data.live.ChatContextBridge.persistConversationMetadata(updatedConv, finalPrompt)

        // Like the hub web UI: a fully idle chat runs the message now; otherwise it is queued and the daemon sends it
        // when the agent is done (it was always WHEN_IDLE before, so a message sent while the chat was "idle" with
        // background work vanished until then)
        val queued = isCurrentChatActivelyRunning.value || isCurrentChatBackgroundActive.value
        val clientMessageId = UUID.randomUUID().toString()
        val clientTag = com.example.gemini.data.remote.services.AgyChatService.clientMsgTag(clientMessageId)
        val updatedList: List<ChatMessage>
        if (queued) {
            val entries = localQueued.getOrPut(conv.id) { LinkedHashMap() }
            synchronized(entries) {
                entries[clientTag] = com.example.gemini.domain.model.QueuedMessage(
                    id = clientTag,
                    text = finalPrompt,
                    attachmentCount = currentAtts.size,
                    canSendNow = false,
                    canDelete = false,
                    isPending = true
                )
            }
            refreshQueuedMessages(conv.id)
            updatedList = _messages.value
        } else {
            startOptimisticSend(conv.id, clientTag)
            updatedList = updateEngineNow(conv.id, prewarm = true) {
                trajectoryEngine.submitUserPrompt(finalPrompt, currentAtts, conv.id)
            }
        }

        backendScope.launch {
            val exists = _conversations.value.any { it.id == updatedConv.id }
            val newConversations = if (exists) {
                _conversations.value.map { if (it.id == updatedConv.id) updatedConv else it }
            } else {
                listOf(updatedConv) + _conversations.value
            }
            _conversations.value = newConversations.sortedByDescending { it.updatedAt }

            // Prepare media payload for all attachments (images, audio, files)
            val mediaList = mutableListOf<com.example.gemini.data.remote.AgyHubClient.AgyMediaItem>()
            val hubUrl = AuthPreferences.currentHubUrl

            for (att in currentAtts) {
                // A file by path is already listed in the message's text. Its own path is never sent as Media.uri:
                // the hub MOVES a file given that way, so only an image's shrunk copy goes (saved as a hub artifact)
                if (att.reference && att.base64.isNullOrBlank()) continue
                var hostPath = if (!att.reference && att.path.isNotBlank() && !att.path.startsWith("/data/") && !att.path.startsWith("content://")) att.path else ""
                val b64 = when {
                    !att.base64.isNullOrBlank() -> att.base64
                    att.path.isNotBlank() && java.io.File(att.path).exists() -> {
                        android.util.Base64.encodeToString(java.io.File(att.path).readBytes(), android.util.Base64.NO_WRAP)
                    }
                    !att.localUri.isNullOrBlank() && java.io.File(android.net.Uri.parse(att.localUri).path ?: "").exists() -> {
                        android.util.Base64.encodeToString(java.io.File(android.net.Uri.parse(att.localUri).path ?: "").readBytes(), android.util.Base64.NO_WRAP)
                    }
                    else -> null
                }

                val ext = (att.name.ifBlank { hostPath }).substringAfterLast('.', "").lowercase()
                val resolvedMime = when {
                    !att.mimeType.isNullOrBlank() -> att.mimeType
                    att.isAudio -> "audio/mp4"
                    att.isImage -> android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "image/jpeg"
                    else -> android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
                }

                if (hostPath.isBlank() && !b64.isNullOrBlank()) {
                    try {
                        val saveRes = agyHubClient.saveMediaAsArtifact(
                            mimeType = resolvedMime,
                            base64Data = b64,
                            description = att.name,
                            thumbnailBase64 = if (att.isImage) b64 else "",
                            hubUrl = hubUrl
                        )
                        if (saveRes.isSuccess) {
                            hostPath = saveRes.getOrThrow()
                        }
                    } catch (e: Exception) {
                        Log.w("ChatViewModel", "SaveMediaAsArtifact failed: ${e.message}")
                    }
                }

                val isImageOrAudio = resolvedMime.startsWith("image/") || resolvedMime.startsWith("audio/")
                if (!b64.isNullOrBlank() || hostPath.isNotBlank()) {
                    mediaList.add(
                        com.example.gemini.data.remote.AgyHubClient.AgyMediaItem(
                            mimeType = resolvedMime,
                            base64 = if (isImageOrAudio) (b64 ?: "") else "",
                            durationSeconds = att.durationSeconds,
                            description = att.name.ifBlank { if (att.isAudio) "Voice note" else if (att.isImage) "Image" else "Attachment" },
                            uri = if (hostPath.isNotBlank()) hostPath else null,
                            thumbnail = if (att.isImage) b64 else null
                        )
                    )
                }
            }

            executeStream(
                updatedConv, updatedList,
                mediaItems = mediaList,
                promptText = finalPrompt,
                queued = queued,
                clientMessageId = clientMessageId
            )
        }
    }

    /**
     * "Send now" on a queued message: it is sent again to run right away (interrupting the current work), then
     * removed from the queue (the hub web UI does the same).
     */
    fun sendQueuedNow(id: String) {
        val conv = _currentConversation.value ?: return
        val entry = trajectoryEngine.queuedMessages().find { it.id == id } ?: return
        val clientMessageId = UUID.randomUUID().toString()
        startOptimisticSend(conv.id, com.example.gemini.data.remote.services.AgyChatService.clientMsgTag(clientMessageId))
        hiddenQueuedIds.add(id)
        refreshQueuedMessages(conv.id)
        backendScope.launch(Dispatchers.IO) {
            val (modelEnum, thinkingBudget, policy) = promptSettings()
            val res = agyHubClient.sendUserPrompt(
                cascadeId = conv.id,
                text = if (entry.commandItems.isEmpty()) entry.text else entry.plainText,
                leadingItems = entry.commandItems,
                modelEnum = modelEnum,
                thinkingBudget = thinkingBudget,
                autoExecutionPolicy = policy,
                deliveryStrategy = exa.language_server_pb.MessageDeliveryStrategy.MESSAGE_DELIVERY_STRATEGY_NEXT_INVOCATION,
                clientMessageId = clientMessageId,
                rawMedia = entry.media,
                cloud = conv.isCloud
            )
            if (res.isSuccess) {
                agyHubClient.deleteAgentMessage(conv.id, id).onFailure { Log.w("ChatViewModel", "deleteAgentMessage: ${it.message}") }
            } else {
                withContext(Dispatchers.Main) {
                    clearOptimisticSend()
                    hiddenQueuedIds.remove(id)
                    refreshQueuedMessages(conv.id)
                    android.widget.Toast.makeText(application, "Couldn't send the queued message: ${res.exceptionOrNull()?.message}", android.widget.Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    /** "Delete" on a queued message: removes it from the daemon's queue. */
    fun deleteQueued(id: String) {
        val conv = _currentConversation.value ?: return
        hiddenQueuedIds.add(id)
        refreshQueuedMessages(conv.id)
        backendScope.launch(Dispatchers.IO) {
            agyHubClient.deleteAgentMessage(conv.id, id).onFailure { e ->
                withContext(Dispatchers.Main) {
                    hiddenQueuedIds.remove(id)
                    refreshQueuedMessages(conv.id)
                    android.widget.Toast.makeText(application, "Couldn't delete the queued message: ${e.message}", android.widget.Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    /** Model, thinking budget and command auto-execution policy a prompt is sent with. */
    private suspend fun promptSettings(): Triple<String, Int, String> {
        val modelEnum = com.example.gemini.data.remote.AgyHubClient.resolveModelEnum(_selectedModelId.value)
        val selectedModel = _enabledModels.value.find { it.id == modelEnum }
        val supportsThinking = selectedModel?.supportsThinking ?: (modelEnum.contains("thinking", ignoreCase = true) || modelEnum.contains("flash", ignoreCase = true) || modelEnum.contains("pro", ignoreCase = true))
        val policy = authPrefs.commandAutoExecutionPolicy.firstOrNull() ?: "CASCADE_COMMANDS_AUTO_EXECUTION_EAGER"
        return Triple(modelEnum, if (supportsThinking) 8192 else 0, policy)
    }

    val isTranscribingAudio = MutableStateFlow(false)

    fun transcribeAudioFile(
        file: java.io.File,
        onDone: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        if (!file.exists() || file.length() == 0L) {
            onError("Audio file empty or not found")
            return
        }
        backendScope.launch {
            isTranscribingAudio.value = true
            try {
                val bytes = file.readBytes()
                val b64 = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
                val hub = AuthPreferences.currentHubUrl
                val res = agyHubClient.getTranscription(audioBase64 = b64, hubUrl = hub)
                if (res.isSuccess) {
                    val text = res.getOrThrow().trim()
                    if (text.isNotBlank()) {
                        onDone(text)
                    } else {
                        onError("No speech recognized in recording")
                    }
                } else {
                    val msg = res.exceptionOrNull()?.message ?: "Transcription failed"
                    onError(msg)
                }
            } catch (e: Exception) {
                Log.e("ChatViewModel", "transcribeAudioFile error: ${e.message}", e)
                onError(e.message ?: "Transcription error")
            } finally {
                isTranscribingAudio.value = false
            }
        }
    }

    fun retryMessage(messageId: String) {
        if (_isStreaming.value) return
        val conv = _currentConversation.value ?: return
        val current = _messages.value
        val index = current.indexOfFirst { it.id == messageId }
        if (index < 0) return

        val targetMsg = current[index]
        if (targetMsg.role == MessageRole.USER) {
            // Truncate following assistant responses and re-stream
            val truncated = current.take(index + 1)
            _messages.value = truncated
            backendScope.launch {
                executeStream(conv, truncated)
            }
        } else {
            // Assistant response retry: truncate this response and re-execute
            val truncated = current.take(index)
            _messages.value = truncated
            backendScope.launch {
                executeStream(conv, truncated)
            }
        }
    }

    fun prepareEditMessage(messageId: String): String? {
        val conv = _currentConversation.value ?: return null
        val current = _messages.value
        val index = current.indexOfFirst { it.id == messageId }
        if (index < 0) return null

        val targetMsg = current[index]
        val truncated = current.take(index)
        _messages.value = truncated
        return targetMsg.content
    }

    /**
     * Reverts a user message: restores prompt text and attachments to the input box,
     * immediately prunes it from the local UI, and sends an undo RPC to the AGY hub daemon.
     */
    fun revertAndEditLastUserMessage(targetMsg: ChatMessage, onRestored: (String) -> Unit) {
        val conv = _currentConversation.value ?: return
        val current = _messages.value
        val index = current.indexOfFirst { it.id == targetMsg.id }
        if (index < 0) return

        persistentStreamJob?.cancel()
        persistentStreamJob = null
        _isStreaming.value = false
        isPromptInFlight = false

        val truncated = current.take(index)
        _messages.value = truncated

        val imageRegex = Regex("""\[Attached Image:\s*([^\]]+)\]\([^\)]+\)""", RegexOption.IGNORE_CASE)
        val fileRegex = Regex("""\[Attached File:\s*([^\]]+)\]\([^\)]+\)""", RegexOption.IGNORE_CASE)
        var cleanText = targetMsg.content
            .replace(imageRegex, "")
            .replace(fileRegex, "")
            .trim()
        if (cleanText == "Voice note" || cleanText == "Voice message") {
            cleanText = ""
        }

        if (targetMsg.attachments.isNotEmpty()) {
            _attachments.value = targetMsg.attachments
        }

        onRestored(cleanText)

        val isFirstUserMsg = index == 0 || current.none { it.role == MessageRole.USER && it.id != targetMsg.id }
        if (isFirstUserMsg) {
            // Optimistically clean up sidebar & switch to fresh new chat right away
            _conversations.value = _conversations.value.filter { it.id != conv.id }
            knownDaemonCascadeIds.remove(conv.id)
            activeStreamConversationId = null
            val modelToUse = if (_selectedModelId.value.isNotBlank()) {
                com.example.gemini.data.remote.AgyHubClient.resolveModelEnum(_selectedModelId.value)
            } else {
                (_enabledModels.value.firstOrNull()?.id ?: "")
            }
            val defaultProjPath = com.example.gemini.data.daemon.TermuxDaemonManager.activeProject.value?.path ?: ""
            val defaultWorkspaceUri = if (defaultProjPath.isNotBlank()) {
                if (defaultProjPath.startsWith("file://")) defaultProjPath else "file://$defaultProjPath"
            } else ""
            _currentConversation.value = Conversation(
                id = UUID.randomUUID().toString(),
                title = "New Chat",
                modelId = modelToUse,
                sessionId = UUID.randomUUID().toString(),
                workspaceUri = defaultWorkspaceUri
            )
        }

        backendScope.launch(Dispatchers.IO) {
            val hubUrl = AuthPreferences.currentHubUrl
            val modelEnum = com.example.gemini.data.remote.AgyHubClient.resolveModelEnum(_selectedModelId.value)
            val res = agyHubClient.revertUserMessage(conv.id, modelEnum, targetMsg.stepIndex, hubUrl)
            if (res.isSuccess) {
                val targetStep = res.getOrThrow()
                if (targetStep < 0) {
                    withContext(Dispatchers.Main) {
                        _conversations.value = _conversations.value.filter { it.id != conv.id }
                        knownDaemonCascadeIds.remove(conv.id)
                        if (_currentConversation.value?.id == conv.id) {
                            startNewChat()
                        }
                    }
                } else {
                    withContext(Dispatchers.Main) {
                        startPersistentStream(conv.id)
                    }
                }
            } else {
                android.util.Log.w("ChatViewModel", "revertUserMessage failed on hub: ${res.exceptionOrNull()?.message}")
                if (!isFirstUserMsg) {
                    withContext(Dispatchers.Main) {
                        startPersistentStream(conv.id)
                    }
                }
            }
        }
    }

    private suspend fun executeStream(
        conv: Conversation, 
        currentHistory: List<ChatMessage>,
        isRetryAfterRefresh: Boolean = false,
        existingAssistantMsgId: String? = null,
        existingToolCalls: List<com.example.gemini.domain.model.ToolCall> = emptyList(),
        priorTextPrefix: String = "",
        mediaItems: List<com.example.gemini.data.remote.AgyHubClient.AgyMediaItem> = emptyList(),
        // the text to send; null = the last user message of [currentHistory]
        promptText: String? = null,
        // queued for after the current work: no reply placeholder, it shows in the queued-messages card
        queued: Boolean = false,
        clientMessageId: String? = null
    ) {
        _bridgeStatusMessage.value = null

        val assistantMsgId = if (queued) (currentAssistantMsgId ?: "") else existingAssistantMsgId ?: UUID.randomUUID().toString()
        if (!queued) currentAssistantMsgId = assistantMsgId
        val clientTag = clientMessageId?.let { com.example.gemini.data.remote.services.AgyChatService.clientMsgTag(it) }

        // a queued message that could not be sent: out of the queue card, and say so
        suspend fun failQueued(err: String) = withContext(Dispatchers.Main) {
            localQueued[conv.id]?.let { synchronized(it) { it.remove(clientTag) } }
            refreshQueuedMessages(conv.id)
            android.widget.Toast.makeText(application, "Couldn't queue the message: $err", android.widget.Toast.LENGTH_SHORT).show()
        }

        if (queued) {
            // nothing to show in the chat yet
        } else if (existingAssistantMsgId == null) {
            val hasStreamingAssistant = _messages.value.any { it.role == MessageRole.ASSISTANT && it.isStreaming }
            if (!hasStreamingAssistant) {
                val assistantMsg = ChatMessage(
                    id = assistantMsgId,
                    conversationId = conv.id,
                    role = MessageRole.ASSISTANT,
                    content = priorTextPrefix,
                    toolCalls = existingToolCalls,
                    isStreaming = true
                )
                _messages.value = _messages.value + assistantMsg
            }
        } else {
            updateAssistantMessage(
                msgId = assistantMsgId,
                content = priorTextPrefix,
                thought = "",
                thoughtDuration = null,
                toolCalls = existingToolCalls,
                isStreaming = true,
                forceImmediate = true
            )
        }

        val hubUrl = AuthPreferences.currentHubUrl
        val userPrompt = promptText ?: currentHistory.lastOrNull { it.role == MessageRole.USER }?.content ?: ""
        // a leading Antigravity command (`/compact`, `/goal …`) goes as its scope item and the rest as text: the hub runs
        // a command only that way (as plain text it is just a prompt)
        val leading = com.example.gemini.data.remote.SlashCommandsCache.leadingCommands(userPrompt)
        val commandItems = leading?.first.orEmpty().map { info ->
            exa.language_server_pb.TextOrScopeItem(
                item = exa.language_server_pb.ContextScopeItem(slash_command = exa.language_server_pb.SlashCommandScopeItem(info = info))
            )
        }
        val promptBody = leading?.second ?: userPrompt
        // a compaction that starts now (a queued one starts later, after the current work)
        if (!queued && leading?.first?.any { it.name.equals(com.example.gemini.data.remote.SlashCommandsCache.COMPACT, ignoreCase = true) } == true) {
            _compacting.value = Compacting(conv.id)
        }
        val deliveryStrategy = if (queued) exa.language_server_pb.MessageDeliveryStrategy.MESSAGE_DELIVERY_STRATEGY_WHEN_IDLE
            else exa.language_server_pb.MessageDeliveryStrategy.MESSAGE_DELIVERY_STRATEGY_NEXT_INVOCATION
        val modelEnum = com.example.gemini.data.remote.AgyHubClient.resolveModelEnum(_selectedModelId.value)
        val selectedModel = _enabledModels.value.find { it.id == modelEnum }
        val supportsThinking = selectedModel?.supportsThinking ?: (modelEnum.contains("thinking", ignoreCase = true) || modelEnum.contains("flash", ignoreCase = true) || modelEnum.contains("pro", ignoreCase = true))
        val thinkingBudget = if (supportsThinking) 8192 else 0

        val convWorkspace = conv.workspaceUri
        val workspaceUri = if (convWorkspace.isNotBlank()) {
            if (convWorkspace.startsWith("file://")) convWorkspace else "file://$convWorkspace"
        } else ""

        val isKnownOnDaemon = knownDaemonCascadeIds.contains(conv.id) ||
                (totalStepsCount > 0 && conv.title != "New Chat" && conv.title != "Antigravity Chat" && conv.title.isNotBlank())
        val wirePromptBody = if (promptBody.isNotBlank()) {
            com.example.gemini.data.agent.AgentSystemPrompts.applyToMessage(
                AgentKind.AGY,
                promptBody,
                isFirstUserTurn = !isKnownOnDaemon
            )
        } else {
            promptBody
        }

        backendScope.launch(Dispatchers.IO) {
            try {
                // If brand new conversation not yet on daemon, call startCascade FIRST and await it!
                if (!isKnownOnDaemon) {
                    val startRes = agyHubClient.startCascade(
                        cascadeId = conv.id,
                        modelEnum = modelEnum,
                        workspaceUri = workspaceUri,
                        hubUrl = hubUrl,
                        cloudProjectId = conv.cloudProjectId
                    )
                    if (startRes.isFailure) {
                        val rawErr = startRes.exceptionOrNull()?.message ?: "Failed to start conversation on daemon"
                        if (rawErr.contains("already exists", ignoreCase = true)) {
                            Log.d("ChatViewModel", "Conversation ${conv.id} already exists on daemon, adopting...")
                            knownDaemonCascadeIds.add(conv.id)
                        } else {
                            val err = if (conv.isCloud) AgyCloud.friendlyError(rawErr) else rawErr
                            Log.e("ChatViewModel", "startCascade error: $rawErr")
                            val formattedErr = formatStructuredErrorMessage(
                                title = if (conv.isCloud) "The cloud agent couldn't start"
                                    else if (err.contains("auth", ignoreCase = true)) "Authentication Required" else "Failed to Start Conversation",
                                userMessage = err,
                                shortError = err
                            )
                            if (queued) {
                                failQueued(err)
                                return@launch
                            }
                            withContext(Dispatchers.Main) {
                                clearOptimisticSend()
                                isPromptInFlight = false
                                _isStreaming.value = false
                                hasSeenTurnActivity = false
                                cancelEngineRunning()
                                updateAssistantMessage(
                                    msgId = assistantMsgId,
                                    content = formattedErr,
                                    isStreaming = false,
                                    forceImmediate = true
                                )
                            }
                            return@launch
                        }
                    }
                    knownDaemonCascadeIds.add(conv.id)
                    if (workspaceUri.isNotBlank()) {
                        val projName = java.io.File(workspaceUri.removePrefix("file://")).name
                        agyHubClient.updateProjectSettings(
                            projectId = "default-cli-project",
                            projectName = projName,
                            folderUris = listOf(workspaceUri),
                            hubUrl = hubUrl
                        )
                    }
                    val updatedWithWs = conv.copy(workspaceUri = workspaceUri)
                    withContext(Dispatchers.Main) {
                        _currentConversation.value = updatedWithWs
                        _conversations.value = _conversations.value.map { if (it.id == updatedWithWs.id) updatedWithWs else it }
                    }
                }

                // Ensure persistent stream is active for this conversation
                if (activeStreamConversationId != conv.id || persistentStreamJob?.isActive != true) {
                    startPersistentStream(conv.id)
                    delay(50)
                }

                // Reset turn boundary and state for this active turn (a queued message does not start one now)
                if (!queued) {
                    currentTurnStartStep = totalStepsCount
                    hasStartedRunning = false
                    hasSeenTurnActivity = false
                }

                val currentAutoExecPolicy = authPrefs.commandAutoExecutionPolicy.firstOrNull() ?: "CASCADE_COMMANDS_AUTO_EXECUTION_EAGER"

                // project checkpoint (when on): the files right before Antigravity gets the message (local projects
                // only: a cloud chat's files are not on the bridge's machine). A queued one never holds anything up.
                if (clientMessageId != null && !conv.isCloud) {
                    val ws = _currentConversation.value?.takeIf { it.id == conv.id }?.workspaceUri?.takeIf { it.isNotBlank() } ?: conv.workspaceUri
                    val title = promptText ?: userPrompt
                    if (queued) com.example.gemini.data.checkpoint.ProjectCheckpoints.beforeTurnInBackground(AgentKind.AGY, conv.id, ws, clientMessageId, title)
                    else com.example.gemini.data.checkpoint.ProjectCheckpoints.beforeTurn(AgentKind.AGY, conv.id, ws, clientMessageId, title)
                }

                var sendRes = agyHubClient.sendUserPrompt(
                    cascadeId = conv.id,
                    text = wirePromptBody,
                    modelEnum = modelEnum,
                    thinkingBudget = thinkingBudget,
                    autoExecutionPolicy = currentAutoExecPolicy,
                    media = mediaItems,
                    hubUrl = hubUrl,
                    deliveryStrategy = deliveryStrategy,
                    clientMessageId = clientMessageId,
                    cloud = conv.isCloud,
                    leadingItems = commandItems
                )

                if (sendRes.isFailure) {
                    val err = sendRes.exceptionOrNull()?.message ?: "Failed to send message"
                    Log.e("ChatViewModel", "sendUserPrompt error: $err")
                    // If trajectory was not found on daemon (e.g. daemon restarted or session expired),
                    // attempt to re-start cascade and retry sending the prompt once!
                    if (err.contains("trajectory not found", ignoreCase = true) || err.contains("not found", ignoreCase = true)) {
                        Log.i("ChatViewModel", "Trajectory not found on daemon. Attempting to restart cascade ${conv.id} and retry...")
                        val restartRes = agyHubClient.startCascade(
                            cascadeId = conv.id,
                            modelEnum = modelEnum,
                            workspaceUri = workspaceUri,
                            hubUrl = hubUrl,
                            cloudProjectId = conv.cloudProjectId
                        )
                        if (restartRes.isSuccess) {
                            knownDaemonCascadeIds.add(conv.id)
                            sendRes = agyHubClient.sendUserPrompt(
                                cascadeId = conv.id,
                                text = wirePromptBody,
                                modelEnum = modelEnum,
                                thinkingBudget = thinkingBudget,
                                autoExecutionPolicy = currentAutoExecPolicy,
                                media = mediaItems,
                                hubUrl = hubUrl,
                                deliveryStrategy = deliveryStrategy,
                                clientMessageId = clientMessageId,
                                cloud = conv.isCloud,
                                leadingItems = commandItems
                            )
                        }
                    }
                }

                if (sendRes.isFailure && _compacting.value?.conversationId == conv.id) _compacting.value = null
                if (sendRes.isSuccess) {
                    isPromptInFlight = false
                } else if (queued) {
                    failQueued(sendRes.exceptionOrNull()?.message ?: "Failed to send message")
                } else {
                    val rawErr = sendRes.exceptionOrNull()?.message ?: "Failed to send message"
                    // a cloud chat: Google's limits (busy, daily VM time, chat limits) in plain words
                    val err = if (conv.isCloud) AgyCloud.friendlyError(rawErr) else rawErr
                    Log.e("ChatViewModel", "sendUserPrompt final error: $rawErr")
                    val formattedErr = formatStructuredErrorMessage(
                        title = when {
                            conv.isCloud -> "Cloud agent"
                            err.contains("auth", ignoreCase = true) -> "Authentication Required"
                            err.contains("quota", ignoreCase = true) || err.contains("credit", ignoreCase = true) || err.contains("429") -> "Quota Limit Exceeded"
                            err.contains("model not found", ignoreCase = true) -> "Model Not Found"
                            err.contains("connect", ignoreCase = true) || err.contains("network", ignoreCase = true) -> "Server Connection Error"
                            else -> "Message Delivery Error"
                        },
                        userMessage = err,
                        shortError = err
                    )
                    withContext(Dispatchers.Main) {
                        clearOptimisticSend()
                        _isServerOnline.value = false
                        isPromptInFlight = false
                        _isStreaming.value = false
                        hasSeenTurnActivity = false
                        cancelEngineRunning()
                        updateAssistantMessage(
                            msgId = assistantMsgId,
                            content = formattedErr,
                            isStreaming = false,
                            forceImmediate = true
                        )
                    }
                }
            } catch (e: Exception) {
                Log.e("ChatViewModel", "sendUserPrompt exception: ${e.message}", e)
                if (queued) {
                    failQueued(e.message ?: "Unknown error")
                    return@launch
                }
                val formattedErr = formatStructuredErrorMessage(
                    title = "Execution Failure",
                    userMessage = e.message ?: "Unknown error",
                    shortError = e.message ?: "",
                    fullError = e.stackTraceToString()
                )
                withContext(Dispatchers.Main) {
                    clearOptimisticSend()
                    _isServerOnline.value = false
                    isPromptInFlight = false
                    _isStreaming.value = false
                    hasSeenTurnActivity = false
                    cancelEngineRunning()
                    updateAssistantMessage(
                        msgId = assistantMsgId,
                        content = formattedErr,
                        isStreaming = false,
                        forceImmediate = true
                    )
                }
            }
        }
    }

    private fun formatStructuredErrorMessage(
        title: String,
        userMessage: String,
        shortError: String = "",
        fullError: String = "",
        errorCode: Int? = null,
        errorId: String = ""
    ): String {
        return try {
            val json = org.json.JSONObject().apply {
                put("title", title)
                put("userMessage", userMessage)
                put("shortError", shortError.ifBlank { userMessage })
                put("fullError", fullError)
                if (errorCode != null) put("errorCode", errorCode)
                if (errorId.isNotBlank()) put("errorId", errorId)
            }.toString()
            "<!-- error -->\n$json\n<!-- /error -->"
        } catch (_: Exception) {
            "⚠️ $title: $userMessage"
        }
    }

    private var lastStreamUpdateTime = 0L

    private fun updateAssistantMessage(
        msgId: String,
        content: String,
        thought: String? = null,
        thoughtDuration: Long? = null,
        toolCalls: List<com.example.gemini.domain.model.ToolCall> = emptyList(),
        isStreaming: Boolean,
        tokenUsage: com.example.gemini.domain.model.TokenUsage? = null,
        rawPayload: String? = null,
        forceImmediate: Boolean = false
    ) {
        val now = System.currentTimeMillis()
        if (!forceImmediate && isStreaming && (now - lastStreamUpdateTime < 30)) {
            return
        }
        lastStreamUpdateTime = now
        // Auto-extract chat title if present (never overwrite a custom/renamed title)
        if (content.contains("<chat_title>", ignoreCase = true)) {
            val titleMatch = Regex("<chat_title>([\\s\\S]*?)</chat_title>", RegexOption.IGNORE_CASE).find(content)
            if (titleMatch != null) {
                val extractedTitle = titleMatch.groupValues[1].trim().replace("\"", "").replace("'", "")
                val conv = _currentConversation.value
                val isProtectedCustom = conv != null && (
                    conv.hasCustomTitle ||
                    customTitleBacking.hasCustomTitle(conv.id) ||
                    pendingRenames.containsKey(conv.id)
                )
                if (conv != null && !isProtectedCustom && AgyTitlePolicy.isGenericTitle(conv.title) &&
                    extractedTitle.isNotBlank() && conv.title != extractedTitle) {
                    val updated = conv.copy(title = extractedTitle)
                    _currentConversation.value = updated
                    _conversations.value = _conversations.value.map { if (it.id == updated.id) updated else it }
                }
            }
        }

        val list = _messages.value.toMutableList()
        val index = list.indexOfFirst { it.id == msgId }
        if (index >= 0) {
            val existing = list[index]
            val finalToolCalls = if (toolCalls.isNotEmpty()) toolCalls else existing.toolCalls
            list[index] = existing.copy(
                content = content,
                thoughtText = thought?.ifEmpty { null } ?: existing.thoughtText,
                thoughtDurationMs = thoughtDuration ?: existing.thoughtDurationMs,
                toolCalls = finalToolCalls,
                isStreaming = isStreaming,
                tokenUsage = tokenUsage ?: existing.tokenUsage,
                rawPayload = rawPayload ?: existing.rawPayload
            )
            _messages.value = list
            android.util.Log.d("PERF_TRACE", "🌊 [Streaming Emit] ID=${msgId.take(8)}, len=${content.length}, isStreaming=$isStreaming")
        } else {
            val conv = _currentConversation.value
            if (conv != null) {
                val newMsg = ChatMessage(
                    id = msgId,
                    conversationId = conv.id,
                    role = MessageRole.ASSISTANT,
                    content = content,
                    toolCalls = toolCalls,
                    isStreaming = isStreaming
                )
                list.add(newMsg)
                _messages.value = list
            }
        }
        if (!isStreaming) {
            com.example.gemini.ui.chat.ChatFeedCache.prewarm(_messages.value)
        }
    }

    override fun stopStreaming() {
        com.example.gemini.data.live.ChatContextBridge.clearPromptCache()
        val conv = _currentConversation.value
        streamingJob?.cancel()
        isPromptInFlight = false
        _isStreaming.value = false
        hasStartedRunning = false
        hasSeenTurnActivity = false
        currentAssistantMsgId = null
        _bridgeStatusMessage.value = null
        cancelEngineRunning()
        clearOptimisticSend()
        if (conv != null && _compacting.value?.conversationId == conv.id) _compacting.value = null

        if (conv != null) {
            backendScope.launch {
                val hubUrl = AuthPreferences.currentHubUrl
                agyHubClient.cancelCascadeInvocation(conv.id, hubUrl)
            }

            val list = _messages.value.map {
                if (it.isStreaming) it.copy(isStreaming = false) else it
            }
            _messages.value = list
        }
    }

    fun applyQuotaSummary(summary: com.example.gemini.domain.model.QuotaSummaryResponse) {
        _quotaSummary.value = summary
        recomputeQuotas()
    }

    /**
     * Each model's quota from its group (the user's choice in the model picker, else the automatic one). A group
     * without a 5-hour limit (Argon) has none here: the pill falls back to its weekly limit, never a made-up 5h.
     */
    private fun recomputeQuotas() {
        val summary = _quotaSummary.value ?: return
        val groups = com.example.gemini.domain.model.AgyQuotaGroups.groups(summary)
        val overrides = com.example.gemini.domain.model.ModelGroupPrefs.overrides(com.example.gemini.domain.model.QuotaAgent.AGY).value
        val pill = com.example.gemini.domain.model.ModelGroupPrefs.pillWindow(com.example.gemini.domain.model.QuotaAgent.AGY).value
        _quotas.value = _availableModels.value.mapNotNull { model ->
            com.example.gemini.domain.model.AgyQuotaGroups.groupOf(model, groups, overrides)?.toModelQuota(model.id, pill)
        }
    }

    private fun pickHealthyModelIfNeeded(
        models: List<AiModel>,
        summary: com.example.gemini.domain.model.QuotaSummaryResponse?,
        currentSelected: String,
        allowAutoPickHealthy: Boolean
    ): AiModel? {
        if (models.isEmpty()) return null
        val groups = com.example.gemini.domain.model.AgyQuotaGroups.groups(summary)
        val overrides = com.example.gemini.domain.model.ModelGroupPrefs.overrides(com.example.gemini.domain.model.QuotaAgent.AGY).value
        val pill = com.example.gemini.domain.model.ModelGroupPrefs.pillWindow(com.example.gemini.domain.model.QuotaAgent.AGY).value

        fun remainingOf(m: AiModel): Float {
            val grp = com.example.gemini.domain.model.AgyQuotaGroups.groupOf(m, groups, overrides)
            return grp?.pillWindow(pill)?.remaining ?: 1f
        }

        val currentObj = currentSelected.takeIf { it.isNotBlank() }?.let { sel ->
            models.find { it.id == sel || it.key == sel }
        }
        val currentRemaining = currentObj?.let(::remainingOf) ?: -1f
        val healthyCandidates = models.filter { remainingOf(it) > 0.05f }

        // Keep current selection if it exists AND (not forcing healthy pick OR it already has > 1% quota OR no healthy alternative exists)
        if (currentObj != null && (!allowAutoPickHealthy || currentRemaining > 0.01f || healthyCandidates.isEmpty())) {
            return currentObj
        }
        if (healthyCandidates.isNotEmpty()) {
            val maxRem = healthyCandidates.maxOf { remainingOf(it) }
            val topPool = healthyCandidates.filter { kotlin.math.abs(remainingOf(it) - maxRem) <= 0.05f }
            return topPool.find { it.key.contains("3.8") || it.key.contains("flash") || it.displayName.contains("flash", ignoreCase = true) }
                ?: topPool.first()
        }
        return models.find { it.key.contains("3.8") || it.key.contains("flash") } ?: models.first()
    }

    fun refreshQuotas(force: Boolean = true, showToastFeedback: Boolean = false) {
        backendScope.launch {
            refreshQuotasAndModelsSync(
                force = force,
                showToastFeedback = showToastFeedback,
                allowAutoPickHealthy = false
            )
        }
    }

    private suspend fun refreshQuotasAndModelsSync(
        force: Boolean = true,
        showToastFeedback: Boolean = false,
        allowAutoPickHealthy: Boolean = false
    ): Boolean {
        _isRefreshingModels.value = true
        var failureError: String? = null
        var gotModelsOrQuotas = false
        var effectiveAutoPickHealthy = allowAutoPickHealthy
        try {
            val hubUrl = AuthPreferences.currentHubUrl
            if (force && !allowAutoPickHealthy) {
                val freshAuth = runCatching { agyHubClient.fetchDetailedAuthInfo(hubUrl).getOrNull() }.getOrNull()
                if (freshAuth != null && freshAuth.isLoggedIn) {
                    val freshKey = accountKeyOf(freshAuth)
                    if (freshKey.isNotBlank() && lastKnownAccountKey.isNotBlank() && freshKey != lastKnownAccountKey) {
                        clearAccountCachesForSwitch(hubUrl)
                        effectiveAutoPickHealthy = true
                    }
                    _agyAuthInfo.value = freshAuth
                    if (freshKey.isNotBlank()) lastKnownAccountKey = freshKey
                    val emailOrUser = freshAuth.email.ifBlank { freshAuth.username }
                    if (emailOrUser.isNotBlank()) _userEmail.value = emailOrUser
                }
            }
            val modelsDeferred = backendScope.async { agyHubClient.getAvailableModels(forceRefresh = force, hubUrl = hubUrl) }
            val quotasDeferred = backendScope.async { agyHubClient.retrieveUserQuotaSummary(forceRefresh = force, hubUrl = hubUrl) }

            val modelsRes = modelsDeferred.await()
            val quotasRes = quotasDeferred.await()

            val loadedSummary = quotasRes.getOrNull()
            if (loadedSummary != null) {
                gotModelsOrQuotas = true
                _quotaSummary.value = loadedSummary
            } else if (quotasRes.isFailure) {
                failureError = quotasRes.exceptionOrNull()?.message
            }

            if (modelsRes.isSuccess) {
                val models = modelsRes.getOrThrow()
                if (models.isNotEmpty()) {
                    gotModelsOrQuotas = true
                    com.example.gemini.data.remote.AgyHubClient.updateModelRegistry(models)
                    _availableModels.value = models

                    val currentSelected = _selectedModelId.value
                    val existingValidModel = if (currentSelected.isNotBlank()) {
                        models.find { it.id == currentSelected || it.key == currentSelected }
                    } else null

                    val targetModel = if (existingValidModel != null && !effectiveAutoPickHealthy) {
                        existingValidModel
                    } else {
                        val savedId = if (!effectiveAutoPickHealthy) authPrefs.preferredModelId.firstOrNull() else null
                        val savedKey = if (!effectiveAutoPickHealthy) authPrefs.preferredModelKey.firstOrNull() else null
                        val savedName = if (!effectiveAutoPickHealthy) authPrefs.preferredModelName.firstOrNull() else null

                        val savedMatch = if (!effectiveAutoPickHealthy) {
                            models.find {
                                (!savedKey.isNullOrBlank() && (it.key.equals(savedKey, ignoreCase = true) || it.id == savedKey)) ||
                                    (!savedName.isNullOrBlank() && it.displayName.equals(savedName, ignoreCase = true)) ||
                                    (!savedId.isNullOrBlank() && (it.id == savedId || it.key == savedId))
                            }
                        } else null

                        savedMatch ?: pickHealthyModelIfNeeded(
                            models = models,
                            summary = _quotaSummary.value,
                            currentSelected = currentSelected,
                            allowAutoPickHealthy = effectiveAutoPickHealthy
                        )
                    }

                    if (targetModel != null) {
                        if (_selectedModelId.value != targetModel.id) {
                            _selectedModelId.value = targetModel.id
                            pickedModelId = targetModel.id
                            _currentConversation.value?.takeIf { it.agent == AgentKind.AGY }?.let { conv ->
                                chatModels[conv.id] = targetModel.id
                                val updated = conv.copy(modelId = targetModel.id)
                                _currentConversation.value = updated
                                _conversations.value = _conversations.value.map { if (it.id == updated.id) updated else it }
                            }
                        }
                        authPrefs.savePreferredModel(
                            modelId = targetModel.id,
                            modelKey = targetModel.key,
                            displayName = targetModel.displayName
                        )
                    }

                    recomputeEnabledModels()
                }
            } else if (failureError == null) {
                failureError = modelsRes.exceptionOrNull()?.message
            }

            if (loadedSummary != null) {
                recomputeQuotas()
            }

            val userRes = agyHubClient.getLocalUserInfo(hubUrl)
            if (userRes.isSuccess) {
                val (username, _) = userRes.getOrThrow()
                if (username.isNotBlank() && _userEmail.value.isNullOrBlank()) {
                    _userEmail.value = username
                }
            }
        } catch (e: Exception) {
            android.util.Log.e("GeminiApp", "Error refreshing models & quotas from hub: ${e.message}")
            failureError = e.message
        } finally {
            _isRefreshingModels.value = false
            if (showToastFeedback) {
                withContext(Dispatchers.Main) {
                    if (failureError != null) {
                        val msg = if (failureError.contains("Connect", ignoreCase = true) || failureError.contains("failed to connect", ignoreCase = true)) {
                            "Failed to refresh: Antigravity Hub (${AuthPreferences.currentHubUrl}) unreachable"
                        } else {
                            "Failed to refresh: $failureError"
                        }
                        android.widget.Toast.makeText(application, msg, android.widget.Toast.LENGTH_LONG).show()
                    } else {
                        android.widget.Toast.makeText(application, "Quotas & models refreshed", android.widget.Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
        return gotModelsOrQuotas && failureError == null
    }

    fun approveAndExecuteTerminalTool(
        toolCall: com.example.gemini.domain.model.ToolCall,
        messageId: String,
        scope: String? = null
    ) {
        val conv = _currentConversation.value ?: return
        val stepIndex = toolCall.stepIndex ?: return
        val trajectoryId = toolCall.trajectoryId?.takeIf { it.isNotBlank() }
            ?: trajectoryEngine.trajectoryId

        updateEngineNow(conv.id) {
            trajectoryEngine.markStepResponded(stepIndex)
            trajectoryEngine.optimisticUpdateStepStatus(stepIndex, com.example.gemini.data.remote.dto.CortexStepStatuses.RUNNING)
        }

        backendScope.launch {
            val hubUrl = AuthPreferences.currentHubUrl
            val resolvedScope = scope ?: authPrefs.defaultApprovalScope.firstOrNull() ?: "PERMISSION_SCOPE_ONCE"
            val resolvedInteractionType = toolCall.interactionType
                ?: if (toolCall.name.startsWith("mcp_") || toolCall.name == "call_mcp_tool" || toolCall.name == "read_resource" || toolCall.name == "list_resources") "mcp" else "permission"
            val res = agyHubClient.handleCascadeUserInteraction(
                cascadeId = conv.id,
                stepIndex = stepIndex,
                trajectoryId = trajectoryId,
                allow = true,
                scope = resolvedScope,
                interactionType = resolvedInteractionType,
                hubUrl = hubUrl
            )
            if (res.isFailure) {
                val err = res.exceptionOrNull()?.message ?: "Failed to approve tool"
                Log.e("ChatViewModel", "handleCascadeUserInteraction (approve) error: $err")
                _conversationError.value = "Approval failed: $err"
                _isStreaming.value = false

                // Roll back optimistic state on failure so UI accurately reflects reality
                updateEngineNow(conv.id) {
                    trajectoryEngine.unmarkStepResponded(stepIndex)
                    trajectoryEngine.optimisticUpdateStepStatus(stepIndex, com.example.gemini.data.remote.dto.CortexStepStatuses.WAITING)
                }
            }
        }
    }

    fun rejectTerminalTool(toolCall: com.example.gemini.domain.model.ToolCall, messageId: String, reason: String? = null) {
        val conv = _currentConversation.value ?: return
        val stepIndex = toolCall.stepIndex ?: return
        val trajectoryId = toolCall.trajectoryId?.takeIf { it.isNotBlank() }
            ?: trajectoryEngine.trajectoryId

        val denyInstruction = reason ?: "User rejected this command."
        updateEngineNow(conv.id) {
            trajectoryEngine.markStepResponded(stepIndex)
            trajectoryEngine.optimisticUpdateStepStatus(stepIndex, com.example.gemini.data.remote.dto.CortexStepStatuses.CANCELED, output = denyInstruction)
        }
        _isStreaming.value = false

        backendScope.launch {
            val hubUrl = AuthPreferences.currentHubUrl
            val resolvedInteractionType = toolCall.interactionType
                ?: if (toolCall.name.startsWith("mcp_") || toolCall.name == "call_mcp_tool" || toolCall.name == "read_resource" || toolCall.name == "list_resources") "mcp" else "permission"
            val res = agyHubClient.handleCascadeUserInteraction(
                cascadeId = conv.id,
                stepIndex = stepIndex,
                trajectoryId = trajectoryId,
                allow = false,
                userDenyInstruction = denyInstruction,
                interactionType = resolvedInteractionType,
                hubUrl = hubUrl
            )
            if (res.isFailure) {
                val err = res.exceptionOrNull()?.message ?: "Failed to reject tool"
                Log.e("ChatViewModel", "handleCascadeUserInteraction (deny) error: $err")
                _conversationError.value = "Rejection failed: $err"

                // Roll back optimistic state on failure so UI accurately reflects reality
                updateEngineNow(conv.id) {
                    trajectoryEngine.unmarkStepResponded(stepIndex)
                    trajectoryEngine.optimisticUpdateStepStatus(stepIndex, com.example.gemini.data.remote.dto.CortexStepStatuses.WAITING)
                }
            }
        }
    }

    fun approveAllPendingTools(list: List<PendingToolApproval>) {
        list.forEach { approval ->
            approveAndExecuteTerminalTool(approval.toolCall, approval.messageId)
        }
    }

    fun rejectAllPendingTools(list: List<PendingToolApproval>, reason: String? = null) {
        list.forEach { approval ->
            rejectTerminalTool(approval.toolCall, approval.messageId, reason)
        }
    }

    fun terminateRunningTerminalTool(toolCall: com.example.gemini.domain.model.ToolCall, messageId: String) {
        val conv = _currentConversation.value ?: return
        val stepIndex = toolCall.stepIndex ?: return

        // Optimistically mark this specific step terminated so UI responds instantaneously
        updateEngineNow(conv.id) {
            trajectoryEngine.optimisticUpdateStepStatus(
                stepIndex = stepIndex,
                status = com.example.gemini.data.remote.dto.CortexStepStatuses.CANCELED,
                output = "Command terminated by user."
            )
        }

        backendScope.launch {
            val hubUrl = AuthPreferences.currentHubUrl
            val res = agyHubClient.cancelCascadeSteps(
                cascadeId = conv.id,
                stepIndices = listOf(stepIndex),
                hubUrl = hubUrl
            )
            if (res.isFailure) {
                val err = res.exceptionOrNull()?.message ?: "Failed to cancel step"
                Log.e("ChatViewModel", "cancelCascadeSteps error for step $stepIndex: $err")
            }
        }
    }

    fun proceedAfterTermination(toolCall: com.example.gemini.domain.model.ToolCall, messageId: String, userInstructions: String?) {
        _terminatedToolDialog.value = null
        val conv = _currentConversation.value ?: return
        val msg = _messages.value.find { it.id == messageId } ?: return

        backendScope.launch {
            val currentHistory = _messages.value.filter { it.id != messageId }
            val promptFeedback = if (!userInstructions.isNullOrBlank()) "\nUser Feedback: $userInstructions" else ""
            val syntheticHistory = currentHistory + listOf(
                ChatMessage(
                    conversationId = conv.id,
                    role = MessageRole.ASSISTANT,
                    content = "<execute_command>${toolCall.command}</execute_command>"
                ),
                ChatMessage(
                    conversationId = conv.id,
                    role = MessageRole.USER,
                    content = "[Terminal Command `${toolCall.command}` was terminated by user]:\n```\n${toolCall.output.ifEmpty { "(No output before termination)" }}\n```$promptFeedback"
                )
            )

            executeStream(
                conv = conv,
                currentHistory = syntheticHistory,
                existingAssistantMsgId = messageId,
                existingToolCalls = msg.toolCalls,
                priorTextPrefix = msg.content
            )
        }
    }

    fun submitUserChoices(
        toolCall: com.example.gemini.domain.model.ToolCall,
        messageId: String,
        responses: List<com.example.gemini.data.remote.dto.AskQuestionResponseItemDto>,
        summaryDisplay: String
    ) {
        val conv = _currentConversation.value ?: return
        val stepIndex = toolCall.stepIndex

        if (stepIndex != null) {
            updateEngineNow(conv.id) {
                trajectoryEngine.markStepResponded(stepIndex)
                trajectoryEngine.optimisticUpdateStepStatus(
                    stepIndex = stepIndex,
                    status = com.example.gemini.data.remote.dto.CortexStepStatuses.DONE,
                    output = summaryDisplay
                )
            }
        }

        val msg = _messages.value.find { it.id == messageId }
        val completedToolCall = toolCall.copy(
            status = "SUCCESS",
            output = summaryDisplay
        )
        if (msg != null) {
            val updatedToolCalls = msg.toolCalls.map { if (it.stepIndex != null && it.stepIndex == toolCall.stepIndex) completedToolCall else it }
            updateAssistantMessage(
                msgId = messageId,
                content = msg.content,
                thought = msg.thoughtText ?: "",
                thoughtDuration = msg.thoughtDurationMs,
                toolCalls = updatedToolCalls,
                isStreaming = true
            )
        }

        backendScope.launch {
            val hubUrl = AuthPreferences.currentHubUrl
            if (stepIndex != null) {
                val res = agyHubClient.handleAskQuestionInteraction(
                    cascadeId = conv.id,
                    stepIndex = stepIndex,
                    trajectoryId = toolCall.trajectoryId ?: "",
                    responses = responses,
                    hubUrl = hubUrl
                )
                if (res.isFailure) {
                    Log.e("ChatViewModel", "handleAskQuestionInteraction failed: ${res.exceptionOrNull()}")
                }
            }
        }
    }

    fun skipUserChoices(
        toolCall: com.example.gemini.domain.model.ToolCall,
        messageId: String,
        responses: List<com.example.gemini.data.remote.dto.AskQuestionResponseItemDto> = emptyList()
    ) {
        val conv = _currentConversation.value ?: return
        val stepIndex = toolCall.stepIndex
        val skipSummary = "Skipped by user"

        if (stepIndex != null) {
            updateEngineNow(conv.id) {
                trajectoryEngine.markStepResponded(stepIndex)
                trajectoryEngine.optimisticUpdateStepStatus(
                    stepIndex = stepIndex,
                    status = com.example.gemini.data.remote.dto.CortexStepStatuses.DONE,
                    output = skipSummary
                )
            }
        }

        val msg = _messages.value.find { it.id == messageId }
        val completedToolCall = toolCall.copy(
            status = "SUCCESS",
            output = skipSummary
        )
        if (msg != null) {
            val updatedToolCalls = msg.toolCalls.map { if (it.stepIndex != null && it.stepIndex == toolCall.stepIndex) completedToolCall else it }
            updateAssistantMessage(
                msgId = messageId,
                content = msg.content,
                thought = msg.thoughtText ?: "",
                thoughtDuration = msg.thoughtDurationMs,
                toolCalls = updatedToolCalls,
                isStreaming = true
            )
        }

        backendScope.launch {
            val hubUrl = AuthPreferences.currentHubUrl
            if (stepIndex != null) {
                val actualResponses = if (responses.isNotEmpty()) {
                    responses
                } else {
                    val questionnaire = toolCall.questionnaire
                    questionnaire?.questions?.map { q ->
                        com.example.gemini.data.remote.dto.AskQuestionResponseItemDto(
                            question = q.prompt,
                            options = q.options.map { com.example.gemini.data.remote.dto.AskQuestionOptionDto(id = it.id, text = it.label) },
                            isMultiSelect = if (q.isMultiSelect) true else null,
                            skipped = true
                        )
                    } ?: emptyList()
                }

                val res = agyHubClient.handleAskQuestionInteraction(
                    cascadeId = conv.id,
                    stepIndex = stepIndex,
                    trajectoryId = toolCall.trajectoryId ?: "",
                    responses = actualResponses,
                    hubUrl = hubUrl
                )
                if (res.isFailure) {
                    Log.e("ChatViewModel", "handleAskQuestionInteraction (skip) failed: ${res.exceptionOrNull()}")
                }
            }
        }
    }

    fun cancelUserChoices(toolCall: com.example.gemini.domain.model.ToolCall, messageId: String) {
        val conv = _currentConversation.value ?: return
        val stepIndex = toolCall.stepIndex
        val hubUrl = AuthPreferences.currentHubUrl

        if (stepIndex != null) {
            updateEngineNow(conv.id) {
                trajectoryEngine.markStepResponded(stepIndex)
                trajectoryEngine.optimisticUpdateStepStatus(
                    stepIndex = stepIndex,
                    status = com.example.gemini.data.remote.dto.CortexStepStatuses.CANCELED,
                    output = "Questionnaire cancelled by user."
                )
            }
        }

        val msg = _messages.value.find { it.id == messageId }
        val canceledToolCall = toolCall.copy(
            status = "CANCELED",
            output = "Cancelled by user."
        )
        if (msg != null) {
            val updatedToolCalls = msg.toolCalls.map { if (it.stepIndex != null && it.stepIndex == toolCall.stepIndex) canceledToolCall else it }
            updateAssistantMessage(
                msgId = messageId,
                content = msg.content,
                thought = msg.thoughtText ?: "",
                thoughtDuration = msg.thoughtDurationMs,
                toolCalls = updatedToolCalls,
                isStreaming = false
            )
        }

        backendScope.launch {
            val res = agyHubClient.cancelCascadeInvocation(conv.id, hubUrl)
            if (res.isFailure) {
                Log.e("ChatViewModel", "cancelCascadeInvocation failed: ${res.exceptionOrNull()}")
            }
        }
    }

    fun resetQuotaState() {
        _quotas.value = emptyList()
        _quotaSummary.value = null
    }

    /** Stops streaming the current AGY chat because another agent's chat is being opened. */
    fun detach() {
        persistentStreamJob?.cancel()
        persistentStreamJob = null
        activeStreamConversationId = null
        currentAssistantMsgId = null
        isPromptInFlight = false
        hasStartedRunning = false
        hasSeenTurnActivity = false
        _isStreaming.value = false
        _isLoadingConversation.value = false
        _bridgeStatusMessage.value = null
        clearOptimisticSend()
        _streamRun.value = null
        _queuedMessages.value = emptyList()
        val gen = ++attachGen
        backendScope.launch(Dispatchers.Default) {
            engineLock.withLock {
                if (attachGen != gen || activeStreamConversationId != null) return@withLock
                trajectoryEngine.reset(force = true)
                showEngineMessages(emptyList(), messagesVersion.incrementAndGet())
            }
        }
    }

    private val stepsWanted = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private val loadedFrom = java.util.concurrent.ConcurrentHashMap<String, Int>()
    @Volatile private var loadingOlder = false
    @Volatile private var attachGen = 0

    override fun hasOlderHistory(id: String): Boolean = (loadedFrom[id] ?: 0) > 0

    override fun loadOlder() {
        val id = activeStreamConversationId ?: return
        if (!hasOlderHistory(id)) return
        restreamPage(id, (stepsWanted[id] ?: OPEN_STEPS) + OLDER_STEPS)
    }

    override fun trimToNewest() {
        val id = activeStreamConversationId ?: return
        if (_messages.value.size <= TRIM_MESSAGES || _isStreaming.value || _streamRun.value?.loopRunning == true) return
        restreamPage(id, OPEN_STEPS)
    }

    private fun restreamPage(id: String, steps: Int) {
        if (loadingOlder || isPromptInFlight || _optimisticSend.value != null) return
        loadingOlder = true
        stepsWanted[id] = steps
        backendScope.launch(Dispatchers.Main) {
            try {
                if (activeStreamConversationId != id) return@launch
                persistentStreamJob?.let { it.cancel(); it.join() }
                persistentStreamJob = null
                if (activeStreamConversationId != id) return@launch
                engineLock.withLock { trajectoryEngine.reset(id, force = true) }
                startPersistentStream(id)
            } finally {
                loadingOlder = false
            }
        }
    }

    fun dispose() {
        com.example.gemini.data.remote.AgyAccounts.replyRunning = { false }
        persistentStreamJob?.cancel()
        streamingJob?.cancel()
    }

    companion object {
        private const val OPEN_STEPS = 120
        private const val OLDER_STEPS = 150
        private const val MIN_OLDER_STEPS = 40
        private const val PAGE_END_SLACK = 100_000
        private const val TRIM_MESSAGES = 80

        internal fun parseValidationRequiredIssue(fullError: String): AgyLoginIssue? {
            val valIdx = fullError.indexOf("VALIDATION_REQUIRED")
            if (valIdx < 0) return null
            val errKeyIdx = fullError.lastIndexOf("\"error\"", valIdx)
            if (errKeyIdx < 0) return null
            val jsonStart = fullError.lastIndexOf('{', errKeyIdx)
            if (jsonStart < 0) return null
            return try {
                val root = org.json.JSONTokener(fullError.substring(jsonStart)).nextValue() as? JSONObject ?: return null
                val errorObj = root.optJSONObject("error") ?: return null
                val details = errorObj.optJSONArray("details") ?: return null
                var validationUrl: String? = null
                var validationMsg: String? = null
                var helpUrl: String? = null
                for (i in 0 until details.length()) {
                    val item = details.optJSONObject(i) ?: continue
                    if (item.optString("reason") == "VALIDATION_REQUIRED") {
                        val meta = item.optJSONObject("metadata")
                        validationUrl = meta?.optString("validation_url")?.takeIf { it.startsWith("https://") }
                        validationMsg = meta?.optString("validation_error_message")?.takeIf { it.isNotBlank() }
                        if (validationUrl != null) break
                    }
                    if (helpUrl == null) {
                        val links = item.optJSONArray("links") ?: continue
                        for (j in 0 until links.length()) {
                            val url = links.optJSONObject(j)?.optString("url") ?: continue
                            if (url.startsWith("https://accounts.google.com/")) {
                                helpUrl = url
                                break
                            }
                        }
                    }
                }
                val url = validationUrl ?: helpUrl ?: return null
                val msg = validationMsg
                    ?: errorObj.optString("message").takeIf { it.isNotBlank() }
                    ?: "Your account needs verification before you can sign in."
                AgyLoginIssue(message = msg, verificationUrl = url)
            } catch (_: Exception) {
                null
            }
        }
    }
}
