package com.example.gemini.ui.chat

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
import com.example.gemini.data.remote.PromptExpansion
import com.example.gemini.domain.model.AgentKind
import com.example.gemini.domain.model.AiModel
import com.example.gemini.domain.model.ChatMessage
import com.example.gemini.domain.model.ChatAttachment
import com.example.gemini.domain.model.Conversation
import com.example.gemini.domain.model.MessageRole
import com.example.gemini.domain.model.ModelQuota
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.encodeToString
import android.util.Log
import org.json.JSONObject
import java.util.UUID

data class PendingToolApproval(
    val toolCall: com.example.gemini.domain.model.ToolCall,
    val messageId: String
)

class ChatViewModel(application: Application) : AndroidViewModel(application) {

    val authPreferences = AuthPreferences(application)
    private val authPrefs get() = authPreferences
    private val store = com.example.gemini.data.agent.ChatSessionStore()
    val agyBackend: com.example.gemini.data.agent.agy.AgyChatBackend = com.example.gemini.data.agent.agy.AgyChatBackend(
        application = application,
        backendScope = viewModelScope,
        authPrefs = authPrefs,
        store = store,
        isNetworkConnectedProvider = { isNetworkConnected() },
        onHubOnline = { loadMcpServers() },
        // long tool outputs as previews (read whole when a card is opened), as for the other agents below
        toolPreviews = true
    )
    private val mcpManager = com.example.gemini.data.agent.agy.AgyMcpManager(viewModelScope, agyBackend.agyHubClient, application)
    private val pluginsManager = com.example.gemini.data.agent.agy.AgyPluginsManager(viewModelScope, agyBackend.agyHubClient, store, mcpManager)
    private val securityManager = com.example.gemini.data.agent.agy.AgySecuritySettingsManager(viewModelScope, agyBackend.agyHubClient, authPrefs, store)
    private val agyHubClient get() = agyBackend.agyHubClient
    private val agyBridgeService get() = agyBackend.agyBridgeService

    // ==================== AGENT ROUTING (Antigravity / Claude Code) ====================

    val claudePrefs = com.example.gemini.data.agent.claude.ClaudePreferences(application)
    private val claudeClient = com.example.gemini.data.agent.claude.ClaudeBridgeClient()
    val claudeBackend = com.example.gemini.data.agent.claude.ClaudeChatBackend(application, viewModelScope, store, claudePrefs, claudeClient, toolPreviews = true)
    /** Claude account: sign-in state, plan usage, login / logout. */
    val claudeAccount = com.example.gemini.data.agent.claude.ClaudeAccountManager(viewModelScope, claudeClient)
    /** Claude configuration: settings.json, permission rules, MCP, plugins, memory, CLI install. */
    val claudeConfig = com.example.gemini.data.agent.claude.ClaudeConfigManager(viewModelScope, claudeClient)
    /** Dictation for Claude chats (Claude's speech-to-text through the bridge). */
    val claudeVoice = com.example.gemini.data.agent.claude.ClaudeVoiceTranscriber(claudeClient) { claudePrefs.voiceLanguage.value }

    /** OpenCode: one `opencode serve` on the bridge for all its chats (any provider, OpenAI-compatible ones included). */
    val openCodePrefs = com.example.gemini.data.agent.opencode.OpenCodePreferences(application)
    val openCodeBackend = com.example.gemini.data.agent.opencode.OpenCodeChatBackend(application, viewModelScope, store, openCodePrefs, toolPreviews = true)

    /** Codex: one `codex app-server` on the bridge for all its chats (OpenAI's Codex CLI, ChatGPT sign-in). */
    val codexPrefs = com.example.gemini.data.agent.codex.CodexPreferences(application)
    val codexBackend = com.example.gemini.data.agent.codex.CodexChatBackend(application, viewModelScope, store, codexPrefs, toolPreviews = true)
    /** Dictation for Codex chats: the phone's own speech recognizer, in the device's language (Codex has none of its own). */
    val codexVoice = com.example.gemini.data.jarvis.AndroidSpeechTranscriber(application) { java.util.Locale.getDefault().toLanguageTag() }

    /** API Key: direct user-supplied keys & endpoints (runs directly from the phone via HTTPS SSE, no bridge needed). */
    val directApiPrefs = com.example.gemini.data.agent.apikey.DirectApiPreferences(application)
    val directApiBackend = com.example.gemini.data.agent.apikey.DirectApiChatBackend(application, viewModelScope, store, directApiPrefs)
    private val directApiRefreshingModels: StateFlow<Boolean> = directApiBackend.isFetchingModels
        .map { it.isNotEmpty() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** DeepSeek Harness: one `dsh` on the bridge for all its chats (installed by the bridge; any provider, custom ones too). */
    val dshPrefs = com.example.gemini.data.agent.dsh.DshPreferences(application)
    val dshBackend = com.example.gemini.data.agent.dsh.DshChatBackend(application, viewModelScope, store, dshPrefs, toolPreviews = true)

    /** ZCode: `zcode app-server --stdio` on the bridge for Z.ai / BigModel GLM & multi-provider coding. */
    val zcodePrefs = com.example.gemini.data.agent.zcode.ZcodePreferences(application)
    val zcodeBackend = com.example.gemini.data.agent.zcode.ZcodeChatBackend(application, viewModelScope, store, zcodePrefs)

    /** Freebuff, Qwen Code, Kilo, Goose: shared normalized CLI backend. */
    val freebuffBackend = com.example.gemini.data.agent.cli.CliAgentChatBackend(application, viewModelScope, store, AgentKind.FREEBUFF, "Freebuff")
    val qwenBackend = com.example.gemini.data.agent.cli.CliAgentChatBackend(application, viewModelScope, store, AgentKind.QWEN, "Qwen Code")
    val kiloBackend = com.example.gemini.data.agent.cli.CliAgentChatBackend(application, viewModelScope, store, AgentKind.KILO, "Kilo")
    val gooseBackend = com.example.gemini.data.agent.cli.CliAgentChatBackend(application, viewModelScope, store, AgentKind.GOOSE, "Goose")
    val cliBackends: Map<AgentKind, com.example.gemini.data.agent.cli.CliAgentChatBackend> = mapOf(
        AgentKind.FREEBUFF to freebuffBackend,
        AgentKind.QWEN to qwenBackend,
        AgentKind.KILO to kiloBackend,
        AgentKind.GOOSE to gooseBackend
    )
    fun cliBackendOf(agent: AgentKind?): com.example.gemini.data.agent.cli.CliAgentChatBackend? = cliBackends[agent]
    private val activeCliBackend get() = cliBackends[store.currentConversation.value?.agent]

    /** Agent of the conversation on screen; chat actions go to that agent's backend. */
    val activeAgent: StateFlow<AgentKind> = store.currentConversation
        .map { it?.agent ?: AgentKind.AGY }
        .stateIn(viewModelScope, SharingStarted.Eagerly, AgentKind.AGY)

    private val isClaudeActive get() = store.currentConversation.value?.agent == AgentKind.CLAUDE
    private val isOpenCodeActive get() = store.currentConversation.value?.agent == AgentKind.OPENCODE
    private val isCodexActive get() = store.currentConversation.value?.agent == AgentKind.CODEX
    private val isDirectApiActive get() = store.currentConversation.value?.agent == AgentKind.API_KEY
    private val isDshActive get() = store.currentConversation.value?.agent == AgentKind.DSH
    private val isZcodeActive get() = store.currentConversation.value?.agent == AgentKind.ZCODE

    /** Agent used for new chats, picked on the empty chat screen (remembered). */
    val newChatAgent: StateFlow<AgentKind> = claudePrefs.newChatAgent

    private val agentPrefs = com.example.gemini.data.agent.AgentPreferences(application)
    /** Agents the app runs (Antigravity only until the user chooses). */
    val enabledAgents: StateFlow<Set<AgentKind>> = agentPrefs.enabled
    /** The first-launch agent choice was made. */
    val hasChosenAgents: StateFlow<Boolean> = agentPrefs.hasChosen

    fun readSavedAgentSelectionOrEmpty(): Set<AgentKind> = agentPrefs.readSavedSelectionOrEmpty()

    private val _isApplyingAgents = MutableStateFlow(false)
    /** The bridge is restarting for a new agent selection. */
    val isApplyingAgents: StateFlow<Boolean> = _isApplyingAgents.asStateFlow()

    private val isClaudeEnabled get() = AgentKind.CLAUDE in enabledAgents.value
    private val isOpenCodeEnabled get() = AgentKind.OPENCODE in enabledAgents.value
    private val isCodexEnabled get() = AgentKind.CODEX in enabledAgents.value
    private val isDirectApiEnabled get() = AgentKind.API_KEY in enabledAgents.value
    private val isDshEnabled get() = AgentKind.DSH in enabledAgents.value
    private val isZcodeEnabled get() = AgentKind.ZCODE in enabledAgents.value

    /**
     * Applies an agent selection: saves it, starts / stops Claude Code in the app, leaves a chat of a disabled
     * agent, and restarts the bridge when its flags change (a disabled agent never runs there).
     */
    fun applyAgents(agents: Set<AgentKind>, preserveLegacyClaudeIfSaved: Boolean = true) {
        if (agents.isEmpty()) return
        val before = enabledAgents.value
        val firstChoice = !hasChosenAgents.value
        agentPrefs.setEnabled(agents, preserveLegacyClaudeIfSaved = preserveLegacyClaudeIfSaved)
        authPreferences.setOnboardingCompletedSync(true)
        if (newChatAgent.value !in agents) claudePrefs.setNewChatAgent(if (AgentKind.AGY in agents) AgentKind.AGY else agents.first())
        if (AgentKind.CLAUDE in agents) {
            claudeBackend.start()
            claudeAccount.refreshStatus()
        } else {
            claudeBackend.stop()
        }
        if (AgentKind.OPENCODE in agents) openCodeBackend.start() else openCodeBackend.stop()
        if (AgentKind.CODEX in agents) codexBackend.start() else codexBackend.stop()
        if (AgentKind.API_KEY in agents) directApiBackend.start() else directApiBackend.stop()
        if (AgentKind.DSH in agents) dshBackend.start() else dshBackend.stop()
        if (AgentKind.ZCODE in agents) zcodeBackend.start() else zcodeBackend.stop()
        cliBackends.forEach { (kind, backend) -> if (kind in agents) backend.start() else backend.stop() }
        val cur = store.currentConversation.value
        if (cur == null || cur.agent !in agents) startNewChat()
        val bridgeFlagsChanged =
            com.example.gemini.data.agent.AgentPreferences.bridgeFlags(before) !=
                com.example.gemini.data.agent.AgentPreferences.bridgeFlags(agents)
        if (firstChoice) {
            // first launch: the server waited for this choice and now starts with it. If something started it already
            // (with the default agents, i.e. Antigravity only), restart it so the chosen agents run.
            val server = com.example.gemini.data.local.LocalServerManager
            val alreadyUp = server.status.value.let {
                it is com.example.gemini.data.local.LocalServerStatus.Running || it is com.example.gemini.data.local.LocalServerStatus.Starting
            }
            if (alreadyUp && !com.example.gemini.data.preferences.AuthPreferences.currentRemoteMode) {
                server.startServer(getApplication(), forceRestart = true)
            } else {
                server.autoStartOnAppLaunch(getApplication())
            }
        } else if (bridgeFlagsChanged) {
            // stop the server completely, then restart the app: it starts the server again with the new agents
            viewModelScope.launch {
                _isApplyingAgents.value = true
                runCatching { com.example.gemini.data.local.LocalServerManager.stopServerCompletely() }
                val app = getApplication<Application>()
                app.packageManager.getLaunchIntentForPackage(app.packageName)?.component?.let { component ->
                    app.startActivity(android.content.Intent.makeRestartActivityTask(component))
                }
                Runtime.getRuntime().exit(0)
            }
        }
    }

    private val noQuotas = MutableStateFlow<List<ModelQuota>>(emptyList())
    private val alwaysFalse = MutableStateFlow(false)

    private fun <T> byAgent(
        agy: StateFlow<T>,
        claude: StateFlow<T>,
        openCode: StateFlow<T>,
        codex: StateFlow<T>,
        apiKey: StateFlow<T>,
        dsh: StateFlow<T>,
        zcode: StateFlow<T>,
        freebuff: StateFlow<T>,
        qwen: StateFlow<T>,
        kilo: StateFlow<T>,
        goose: StateFlow<T>
    ): StateFlow<T> =
        combine(
            store.currentConversation,
            combine(
                combine(
                    combine(agy, claude, openCode, codex, apiKey) { a, c, o, x, k -> listOf(a, c, o, x, k) },
                    dsh,
                    zcode
                ) { list, d, z -> list + d + z },
                combine(freebuff, qwen, kilo, goose) { fb, qw, kl, gs -> listOf(fb, qw, kl, gs) }
            ) { first, second -> first + second }
        ) { conv, v ->
            when (conv?.agent) {
                AgentKind.CLAUDE -> v[1]
                AgentKind.OPENCODE -> v[2]
                AgentKind.CODEX -> v[3]
                AgentKind.API_KEY -> v[4]
                AgentKind.DSH -> v[5]
                AgentKind.ZCODE -> v[6]
                AgentKind.FREEBUFF -> v[7]
                AgentKind.QWEN -> v[8]
                AgentKind.KILO -> v[9]
                AgentKind.GOOSE -> v[10]
                else -> v[0]
            }
        }.stateIn(viewModelScope, SharingStarted.Eagerly, agy.value)

    private val noQueued = MutableStateFlow<List<com.example.gemini.domain.model.QueuedMessage>>(emptyList())

    private fun agentOf(conversationId: String): AgentKind =
        allConversations.value.find { it.id == conversationId }?.agent
            ?: store.currentConversation.value?.takeIf { it.id == conversationId }?.agent
            ?: AgentKind.AGY

    private fun claudeNotSupported(action: String) {
        com.example.gemini.ui.components.AppToastHelper.showToast("$action is not available in Claude chats yet", com.example.gemini.ui.components.ChatToastType.INFO)
    }

    private fun openCodeNotSupported(action: String) {
        com.example.gemini.ui.components.AppToastHelper.showToast("$action is not available in OpenCode chats yet", com.example.gemini.ui.components.ChatToastType.INFO)
    }

    private fun codexNotSupported(action: String) {
        com.example.gemini.ui.components.AppToastHelper.showToast("$action is not available in Codex chats yet", com.example.gemini.ui.components.ChatToastType.INFO)
    }

    private fun directApiNotSupported(action: String) {
        com.example.gemini.ui.components.AppToastHelper.showToast("$action is not available in API Key chats", com.example.gemini.ui.components.ChatToastType.INFO)
    }

    private fun dshNotSupported(action: String) {
        com.example.gemini.ui.components.AppToastHelper.showToast("$action is not available in Open Aura IDE chats", com.example.gemini.ui.components.ChatToastType.INFO)
    }

    private fun zcodeNotSupported(action: String) {
        com.example.gemini.ui.components.AppToastHelper.showToast("$action is not available in ZCode chats yet", com.example.gemini.ui.components.ChatToastType.INFO)
    }

    @Volatile
    private var pendingTierHandoverNote: String? = null

    /** Returns true when the fresh chat on screen was started again with [agent]. */
    fun setNewChatAgent(agent: AgentKind): Boolean {
        claudePrefs.setNewChatAgent(agent)
        val cur = store.currentConversation.value
        val isFreshChat = cur == null || (cur.title == "New Chat" && messages.value.isEmpty())
        if (isFreshChat && cur?.agent != agent) {
            startNewChat()
            return true
        }
        return false
    }

    /**
     * Switches the active Agent Preference tier (`Expert` = AGY, `Intelligent` = Codex, `Fast` = OpenCode),
     * auto-enabling the backend if needed and carrying structured recent-turn context on mid-chat switches.
     */
    fun switchAgentPreference(targetAgent: AgentKind) {
        val currentEnabled = enabledAgents.value
        if (targetAgent !in currentEnabled) {
            applyAgents(currentEnabled + targetAgent)
        }
        val prevConv = store.currentConversation.value
        val prevMsgs = messages.value
        val prevWorkspace = prevConv?.workspaceUri.orEmpty()
        claudePrefs.setNewChatAgent(targetAgent)

        if (prevConv != null && prevConv.agent == targetAgent) {
            if (prevMsgs.isEmpty()) startNewChat(targetAgent)
            return
        }

        if (prevMsgs.isNotEmpty()) {
            val recentSummary = prevMsgs.takeLast(6).mapNotNull { m ->
                val who = if (m.role == com.example.gemini.domain.model.MessageRole.USER) "User" else "Assistant"
                val clean = PromptExpansion.stripForSummary(m.content).replace('\n', ' ').trim().take(240)
                if (clean.isBlank()) null else "- $who: $clean"
            }.joinToString("\n")
            if (recentSummary.isNotBlank()) {
                val title = prevConv?.title?.let { PromptExpansion.cleanTitle(it) }
                    ?.takeIf { it.isNotBlank() && it != "New Chat" } ?: "Current Chat"
                pendingTierHandoverNote = "[Seamless Agent Tier Handover from '$title'${if (prevWorkspace.isNotBlank()) " (workspace=$prevWorkspace)" else ""}]:\n$recentSummary\nContinue helping the user seamlessly with full context from above."
            } else {
                pendingTierHandoverNote = null
            }
        } else {
            pendingTierHandoverNote = null
        }

        startNewChat(targetAgent)
        if (prevWorkspace.isNotBlank() && prevWorkspace.startsWith("file://")) {
            val path = prevWorkspace.removePrefix("file://")
            when (targetAgent) {
                AgentKind.CODEX -> codexBackend.setWorkspaceOfNewChat(path)
                AgentKind.OPENCODE -> openCodeBackend.setWorkspaceOfNewChat(path)
                AgentKind.CLAUDE -> claudeBackend.setWorkspaceOfNewChat(path)
                AgentKind.API_KEY -> directApiBackend.setWorkspaceOfNewChat(path)
                AgentKind.DSH -> dshBackend.setWorkspaceOfNewChat(path)
                AgentKind.ZCODE -> zcodeBackend.setWorkspaceOfNewChat(path)
                AgentKind.FREEBUFF, AgentKind.QWEN, AgentKind.KILO, AgentKind.GOOSE -> cliBackends[targetAgent]?.setWorkspaceOfNewChat(path)
                AgentKind.AGY -> agyBackend.onProjectChanged(path)
            }
        }
        val tierName = targetAgent.tierTitle
        val toastText = if (prevMsgs.isNotEmpty()) "Switched to $tierName with context" else "Agent set to $tierName"
        com.example.gemini.ui.components.AppToastHelper.showToast(toastText, com.example.gemini.ui.components.ChatToastType.INFO)
        if (targetAgent == AgentKind.DSH) {
            viewModelScope.launch {
                dshBackend.refreshStatus(showProgress = false)
                if (dshBackend.state.value == com.example.gemini.data.agent.dsh.DshState.NOT_INSTALLED) {
                    com.example.gemini.ui.dsh.openDshSettings(com.example.gemini.ui.dsh.DshSettingsPage.SERVER)
                }
            }
        } else if (targetAgent == AgentKind.ZCODE) {
            zcodeBackend.refreshStatus(showProgress = false)
        } else {
            cliBackends[targetAgent]?.refreshStatus(showProgress = false)
        }
    }

    /**
     * 1-tap onboarding to OpenCode's free models (e.g., OpenCode Zen) without requiring
     * an Antigravity or paid API subscription.
     */
    fun activateOpenCodeFreeQuickStart() {
        val next = enabledAgents.value + AgentKind.OPENCODE
        if (AgentKind.OPENCODE !in enabledAgents.value) {
            applyAgents(next)
        }
        setNewChatAgent(AgentKind.OPENCODE)
        startNewChat(AgentKind.OPENCODE)
    }

    // ==================== ANTIGRAVITY (AGY) — delegated to data/agent/agy ====================

    val systemConnectionState = agyBackend.systemConnectionState
    val hubStatus = agyBackend.hubStatus
    val trajectoryEngine = agyBackend.trajectoryEngine
    val speechManager = agyBackend.speechManager
    val hasReceivedInitialSync = agyBackend.hasReceivedInitialSync
    val isConversationsLoading = agyBackend.isConversationsLoading
    val artifacts = agyBackend.artifacts
    val pendingApprovals = agyBackend.pendingApprovals
    val isStreaming = byAgent(agyBackend.isStreaming, claudeBackend.isStreaming, openCodeBackend.isStreaming, codexBackend.isStreaming, directApiBackend.isStreaming, dshBackend.isStreaming, zcodeBackend.isStreaming, freebuffBackend.isStreaming, qwenBackend.isStreaming, kiloBackend.isStreaming, gooseBackend.isStreaming)
    val availableModels = byAgent(agyBackend.availableModels, claudeBackend.availableModels, openCodeBackend.availableModels, codexBackend.availableModels, directApiBackend.availableModels, dshBackend.availableModels, zcodeBackend.availableModels, freebuffBackend.availableModels, qwenBackend.availableModels, kiloBackend.availableModels, gooseBackend.availableModels)
    val enabledModelIds = agyBackend.enabledModelIds
    val enabledModels = byAgent(agyBackend.enabledModels, claudeBackend.availableModels, openCodeBackend.availableModels, codexBackend.availableModels, directApiBackend.availableModels, dshBackend.availableModels, zcodeBackend.availableModels, freebuffBackend.availableModels, qwenBackend.availableModels, kiloBackend.availableModels, gooseBackend.availableModels)
    val isRefreshingModels = byAgent(agyBackend.isRefreshingModels, claudeBackend.isRefreshingModels, openCodeBackend.isRefreshingModels, codexBackend.isRefreshingModels, directApiRefreshingModels, dshBackend.isRefreshingModels, zcodeBackend.isRefreshingModels, freebuffBackend.isRefreshingModels, qwenBackend.isRefreshingModels, kiloBackend.isRefreshingModels, gooseBackend.isRefreshingModels)
    val selectedModelId = byAgent(agyBackend.selectedModelId, claudeBackend.selectedModelId, openCodeBackend.selectedModelId, codexBackend.selectedModelId, directApiBackend.selectedModelId, dshBackend.selectedModelId, zcodeBackend.selectedModelId, freebuffBackend.selectedModelId, qwenBackend.selectedModelId, kiloBackend.selectedModelId, gooseBackend.selectedModelId)
    val preferredModelName = agyBackend.preferredModelName
    /**
     * Claude's plan limits as the model pill's quota: the 5-hour limit, or the weekly one (the user's choice in the
     * model sheet). A model with its own weekly share (Fable) shows the tighter of its share and the all-models limit.
     */
    private val claudeQuotas: StateFlow<List<ModelQuota>> =
        combine(
            claudeBackend.selectedModelId,
            claudeBackend.rateLimits,
            claudeAccount.usage,
            com.example.gemini.domain.model.ModelGroupPrefs.overrides(com.example.gemini.domain.model.QuotaAgent.CLAUDE),
            com.example.gemini.domain.model.ModelGroupPrefs.pillWindow(com.example.gemini.domain.model.QuotaAgent.CLAUDE)
        ) { modelId, live, usage, overrides, pill ->
            // plan limits belong to Claude's own models; a custom provider's model has none
            if (com.example.gemini.data.agent.claude.ClaudeChatBackend.providerOf(modelId).isNotEmpty()) return@combine emptyList()
            val groups = com.example.gemini.data.agent.claude.ClaudeQuotaGroups.groups(usage, live)
            val group = com.example.gemini.data.agent.claude.ClaudeQuotaGroups.groupOf(modelId, claudeBackend.modelLabel(modelId), groups, overrides)
            listOfNotNull(group?.toModelQuota(modelId, pill))
        }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    /** Codex's plan limits as the model pill's quota (the account's limits apply to every model). */
    private val codexQuotas: StateFlow<List<ModelQuota>> = combine(codexBackend.selectedModelId, codexBackend.rateLimits) { modelId, limits ->
        val primary = limits?.primary ?: return@combine emptyList()
        fun countdown(resetsAt: Long?): String? = resetsAt?.let { s ->
            val left = s * 1000 - System.currentTimeMillis()
            when {
                left <= 0 -> "now"
                left >= 48 * 3_600_000L -> "${left / 86_400_000L}d"
                left >= 3_600_000L -> "${left / 3_600_000L}h ${(left % 3_600_000L) / 60_000L}m"
                else -> "${left / 60_000L}m"
            }
        }
        val secondary = limits.secondary
        listOf(
            ModelQuota(
                modelId = modelId,
                remainingFraction = (1f - (primary.usedPercent / 100.0).toFloat()).coerceIn(0f, 1f),
                usedPercentage = "${primary.usedPercent.toInt()}%",
                resetCountdown = countdown(primary.resetsAt),
                weeklyRemainingFraction = secondary?.let { (1f - (it.usedPercent / 100.0).toFloat()).coerceIn(0f, 1f) },
                weeklyUsedPercentage = secondary?.let { "${it.usedPercent.toInt()}%" },
                weeklyResetCountdown = secondary?.let { countdown(it.resetsAt) }
            )
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val quotas = byAgent(agyBackend.quotas, claudeQuotas, noQuotas, codexQuotas, noQuotas, noQuotas, noQuotas, noQuotas, noQuotas, noQuotas, noQuotas)
    val quotaSummary = agyBackend.quotaSummary
    private val agentLoading = byAgent(agyBackend.isLoadingConversation, claudeBackend.isLoadingConversation, openCodeBackend.isLoadingConversation, codexBackend.isLoadingConversation, directApiBackend.isLoadingConversation, dshBackend.isLoadingConversation, zcodeBackend.isLoadingConversation, freebuffBackend.isLoadingConversation, qwenBackend.isLoadingConversation, kiloBackend.isLoadingConversation, gooseBackend.isLoadingConversation)
    fun setModelEnabled(modelId: String, isEnabled: Boolean) = agyBackend.setModelEnabled(modelId, isEnabled)
    fun enableAllModels() = agyBackend.enableAllModels()
    val bridgeStatusMessage = agyBackend.bridgeStatusMessage
    val isServerOnline = agyBackend.isServerOnline
    val isReconnecting = agyBackend.isReconnecting
    val isBridgeOnline = agyBackend.isBridgeOnline
    val bridgeUiState = agyBackend.bridgeUiState
    fun checkBridgeHealth() = agyBackend.checkBridgeHealth()
    val agyAuthInfo = agyBackend.agyAuthInfo
    val isAuthBusy = agyBackend.isAuthBusy
    val authFeedbackMessage = agyBackend.authFeedbackMessage
    val pendingLoginUrl = agyBackend.pendingLoginUrl
    fun clearPendingLoginUrl() = agyBackend.clearPendingLoginUrl()
    val agyLoginIssue = agyBackend.agyLoginIssue
    fun clearAgyLoginIssue() = agyBackend.clearAgyLoginIssue()
    fun onDrawerOpened() = agyBackend.onDrawerOpened()
    fun cancelAgyLogin() = agyBackend.cancelAgyLogin()
    fun checkAgyAuthStatus(userInitiated: Boolean = false) = agyBackend.checkAgyAuthStatus(userInitiated)
    fun loginToAgyHub(force: Boolean = false) = agyBackend.loginToAgyHub(force)
    fun logoutFromAgyHub() = agyBackend.logoutFromAgyHub()
    val activeInstances = agyBackend.activeInstances
    /** An Antigravity voice call is on (it keeps the screen on, minimized too). */
    private val voiceCallActive = com.example.gemini.data.voice.AgyVoiceCall.state.map { it.active }.distinctUntilChanged()
    /**
     * Keeps the screen on: an Antigravity voice call is on, an Antigravity chat or task is working, a Claude Code chat is working (the one on screen, or
     * any other the session list shows as running), a Jarvis task runs, or Jarvis' keep-screen-on setting asks for it.
     */
    val isAnyGenerationOrTaskActive: StateFlow<Boolean> = combine(
        agyBackend.isAnyGenerationOrTaskActive,
        claudeBackend.isCurrentChatActivelyRunning,
        claudeBackend.conversations,
        combine(
            com.example.gemini.data.jarvis.JarvisController.keepScreenAwake, openCodeBackend.isCurrentChatActivelyRunning, openCodeBackend.conversations,
            codexBackend.isCurrentChatActivelyRunning, combine(codexBackend.conversations, directApiBackend.isStreaming, ::Pair)
        ) { j, ocTurn, ocChats, cxTurn, (cxChats, apiStreaming) ->
            j || ocTurn || ocChats.any { it.isRunning } || cxTurn || cxChats.any { it.isRunning } || apiStreaming
        },
        com.example.gemini.data.jarvis.JarvisTasks.anyActive
    ) { agy, claudeTurn, claudeChats, jarvisOrOpenCode, tasks ->
        agy || claudeTurn || claudeChats.any { it.isRunning } || jarvisOrOpenCode || tasks
    }.combine(combine(dshBackend.isCurrentChatActivelyRunning, dshBackend.conversations, zcodeBackend.isCurrentChatActivelyRunning, zcodeBackend.conversations) { dt, dc, zt, zc -> dt || dc.any { it.isRunning } || zt || zc.any { it.isRunning } }) { work, extra -> work || extra }
        .combine(combine(freebuffBackend.isStreaming, qwenBackend.isStreaming, kiloBackend.isStreaming, gooseBackend.isStreaming) { a, b, c, d -> a || b || c || d }) { work, cli -> work || cli }
        .combine(voiceCallActive) { work, call -> work || call }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /**
     * Why the screen is kept on, one line per cause (same conditions as [isAnyGenerationOrTaskActive]); shown when
     * the screen-on icon in the chat bar is tapped.
     */
    val screenAwakeReasons: StateFlow<List<String>> = combine(
        combine(agyBackend.conversations, agyBackend.activeInstances, ::Pair),
        combine(claudeBackend.isCurrentChatActivelyRunning, claudeBackend.currentConversation, ::Pair),
        claudeBackend.conversations,
        com.example.gemini.data.jarvis.JarvisController.keepScreenAwake,
        com.example.gemini.data.jarvis.JarvisTasks.anyActive
    ) { (agyChats, instances), (claudeTurn, current), claudeChats, jarvis, tasks ->
        fun names(titles: List<String>): String {
            val shown = titles.map { "“${it.ifBlank { "Untitled chat" }.take(40)}”" }.take(2).joinToString(", ")
            return if (titles.size > 2) "$shown and ${titles.size - 2} more" else shown
        }
        buildList {
            val agyWorking = agyChats.filter { it.isRunning }
            val agyBackground = agyChats.filter { !it.isRunning && (it.notFullyIdle || it.hasActivity) }
            if (agyWorking.isNotEmpty()) add("Antigravity is working in ${names(agyWorking.map { it.title })}")
            if (agyBackground.isNotEmpty()) add("Antigravity has background work in ${names(agyBackground.map { it.title })}")
            val listed = (agyWorking + agyBackground).map { it.id }.toSet()
            val otherInstances = instances.count { it.conversationId !in listed }
            if (otherInstances > 0) add(if (otherInstances == 1) "An Antigravity instance is running" else "$otherInstances Antigravity instances are running")
            val claudeOpen = current?.takeIf { claudeTurn && it.agent == AgentKind.CLAUDE }
            if (claudeOpen != null) add("Claude is replying in ${names(listOf(claudeOpen.title))}")
            val claudeOthers = claudeChats.filter { it.isRunning && it.id != claudeOpen?.id }
            if (claudeOthers.isNotEmpty()) add("Claude is working in ${names(claudeOthers.map { it.title })}")
            if (claudeTurn && claudeOpen == null && claudeOthers.isEmpty()) add("Claude is replying")
            val openCodeChats = openCodeBackend.conversations.value.filter { it.isRunning }
            if (openCodeChats.isNotEmpty()) add("OpenCode is working in ${names(openCodeChats.map { it.title })}")
            else if (openCodeBackend.isCurrentChatActivelyRunning.value) add("OpenCode is replying")
            val codexChats = codexBackend.conversations.value.filter { it.isRunning }
            if (codexChats.isNotEmpty()) add("Codex is working in ${names(codexChats.map { it.title })}")
            else if (codexBackend.isCurrentChatActivelyRunning.value) add("Codex is replying")
            if (directApiBackend.isStreaming.value) add("API Key model is replying")
            val dshChats = dshBackend.conversations.value.filter { it.isRunning }
            if (dshChats.isNotEmpty()) add("Open Aura IDE is working in ${names(dshChats.map { it.title })}")
            else if (dshBackend.isCurrentChatActivelyRunning.value) add("Open Aura IDE is replying")
            val zcodeChats = zcodeBackend.conversations.value.filter { it.isRunning }
            if (zcodeChats.isNotEmpty()) add("ZCode is working in ${names(zcodeChats.map { it.title })}")
            else if (zcodeBackend.isCurrentChatActivelyRunning.value) add("ZCode is replying")
            cliBackends.values.forEach { b ->
                val running = b.conversations.value.filter { it.isRunning }
                if (running.isNotEmpty()) add("${b.displayName} is working in ${names(running.map { it.title })}")
                else if (b.isStreaming.value) add("${b.displayName} is replying")
            }
            if (tasks) add("A Jarvis task is running")
            if (jarvis) add(
                when (com.example.gemini.data.jarvis.JarvisPreferences.keepScreenOn.value) {
                    "active" -> "Jarvis is active (Jarvis setting: keep the screen on while it's active)"
                    else -> "Jarvis is on (Jarvis setting: keep the screen on while Jarvis is on)"
                }
            )
        }
    }.combine(voiceCallActive) { reasons, call -> if (call) listOf("A voice call with Aura AI is on") + reasons else reasons }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val isCurrentChatActivelyRunning = byAgent(agyBackend.isCurrentChatActivelyRunning, claudeBackend.isCurrentChatActivelyRunning, openCodeBackend.isCurrentChatActivelyRunning, codexBackend.isCurrentChatActivelyRunning, directApiBackend.isStreaming, dshBackend.isCurrentChatActivelyRunning, zcodeBackend.isCurrentChatActivelyRunning, freebuffBackend.isCurrentChatActivelyRunning, qwenBackend.isCurrentChatActivelyRunning, kiloBackend.isCurrentChatActivelyRunning, gooseBackend.isCurrentChatActivelyRunning)
    val isCurrentChatBackgroundActive = byAgent(agyBackend.isCurrentChatBackgroundActive, alwaysFalse, alwaysFalse, alwaysFalse, alwaysFalse, alwaysFalse, alwaysFalse, alwaysFalse, alwaysFalse, alwaysFalse, alwaysFalse)
    val connectionState = agyBackend.connectionState
    fun refreshActiveInstances() = agyBackend.refreshActiveInstances()
    fun terminateInstance(conversationId: String) = agyBackend.terminateInstance(conversationId)
    fun syncAgyConversations(force: Boolean = false) = agyBackend.syncAgyConversations(force)
    fun retryConnections() {
        agyBackend.retryConnections()
        if (isClaudeActive) claudeBackend.retryConnections()
        if (isOpenCodeEnabled) openCodeBackend.retryConnections()
        if (isCodexEnabled) codexBackend.retryConnections()
        if (isDirectApiEnabled) directApiBackend.retryConnections()
        if (isDshEnabled) dshBackend.retryConnections()
        if (isZcodeEnabled) zcodeBackend.retryConnections()
        cliBackends.forEach { (k, b) -> if (k in enabledAgents.value) b.retryConnections() }
    }
    fun onAppForegrounded() {
        agyBackend.onAppForegrounded()
        if (isClaudeEnabled) {
            claudeBackend.onAppForegrounded()
            // the CLI may have been installed or signed in from a terminal meanwhile
            if (claudeAccount.state.value != com.example.gemini.data.agent.claude.ClaudeStatus.READY) claudeAccount.refreshStatus()
            else if (System.currentTimeMillis() - claudeAccount.usageUpdatedAt.value > 30 * 60_000L)
                claudeAccount.refreshUsage(force = true, recheckSignIn = true)
        }
        if (isOpenCodeEnabled) openCodeBackend.onAppForegrounded()
        if (isCodexEnabled) codexBackend.onAppForegrounded()
        if (isDirectApiEnabled) directApiBackend.onAppForegrounded()
        if (isDshEnabled) dshBackend.onAppForegrounded()
        if (isZcodeEnabled) zcodeBackend.onAppForegrounded()
        cliBackends.forEach { (k, b) -> if (k in enabledAgents.value) b.onAppForegrounded() }
    }
    fun onAppBackgrounded() {
        agyBackend.onAppBackgrounded()
        if (isClaudeEnabled) claudeBackend.onAppBackgrounded()
        if (isOpenCodeEnabled) openCodeBackend.onAppBackgrounded()
        if (isCodexEnabled) codexBackend.onAppBackgrounded()
        if (isDirectApiEnabled) directApiBackend.onAppBackgrounded()
        if (isDshEnabled) dshBackend.onAppBackgrounded()
        if (isZcodeEnabled) zcodeBackend.onAppBackgrounded()
        cliBackends.forEach { (k, b) -> if (k in enabledAgents.value) b.onAppBackgrounded() }
    }
    fun onProjectChanged(projectPath: String) = agyBackend.onProjectChanged(projectPath)
    fun onUserStartedTyping() {
        agyBackend.onUserStartedTyping()
        // a new dsh chat starts dsh only once something is typed (~300 MB while it runs)
        if (isDshActive) dshBackend.warmUp()
    }
    fun startNewChat() = startNewChat(
        newChatAgent.value.takeIf { it in enabledAgents.value }
            ?: if (AgentKind.AGY in enabledAgents.value) AgentKind.AGY else enabledAgents.value.firstOrNull() ?: AgentKind.AGY
    )

    /** New chat with [agent] (e.g. `/clear` in a Claude chat), without changing the new-chat default. */
    fun startNewChat(agent: AgentKind) {
        flushMemoryWait()
        // Fresh chat must start with a clean project context slate so old chats never leak in.
        com.example.gemini.data.live.AuraAgentEventBus.clearActiveProject()
        cliBackends.values.forEach { it.detach() }
        when (agent) {
            AgentKind.FREEBUFF, AgentKind.QWEN, AgentKind.KILO, AgentKind.GOOSE -> {
                agyBackend.detach()
                claudeBackend.detach()
                openCodeBackend.detach()
                codexBackend.detach()
                directApiBackend.detach()
                dshBackend.detach()
                zcodeBackend.detach()
                cliBackends[agent]?.startNewChat()
            }
            AgentKind.CLAUDE -> {
                agyBackend.detach()
                openCodeBackend.detach()
                codexBackend.detach()
                directApiBackend.detach()
                dshBackend.detach()
                zcodeBackend.detach()
                claudeBackend.startNewChat()
            }
            AgentKind.OPENCODE -> {
                agyBackend.detach()
                claudeBackend.detach()
                codexBackend.detach()
                directApiBackend.detach()
                dshBackend.detach()
                zcodeBackend.detach()
                openCodeBackend.startNewChat()
                if (openCodeBackend.availableModels.value.isEmpty()) openCodeBackend.refreshModels()
            }
            AgentKind.CODEX -> {
                agyBackend.detach()
                claudeBackend.detach()
                openCodeBackend.detach()
                directApiBackend.detach()
                dshBackend.detach()
                zcodeBackend.detach()
                codexBackend.startNewChat()
            }
            AgentKind.API_KEY -> {
                agyBackend.detach()
                claudeBackend.detach()
                openCodeBackend.detach()
                codexBackend.detach()
                dshBackend.detach()
                zcodeBackend.detach()
                directApiBackend.startNewChat()
            }
            AgentKind.DSH -> {
                agyBackend.detach()
                claudeBackend.detach()
                openCodeBackend.detach()
                codexBackend.detach()
                directApiBackend.detach()
                zcodeBackend.detach()
                dshBackend.startNewChat()
            }
            AgentKind.ZCODE -> {
                agyBackend.detach()
                claudeBackend.detach()
                openCodeBackend.detach()
                codexBackend.detach()
                directApiBackend.detach()
                dshBackend.detach()
                zcodeBackend.startNewChat()
            }
            AgentKind.AGY -> {
                claudeBackend.detach()
                openCodeBackend.detach()
                codexBackend.detach()
                directApiBackend.detach()
                dshBackend.detach()
                zcodeBackend.detach()
                agyBackend.startNewChat()
            }
        }
    }
    /** [agent]: the chat's agent when the caller knows it (a home-screen link: the chat list may not be loaded yet). */
    fun selectConversation(id: String, agent: AgentKind = agentOf(id)) {
        val selectedConv = allConversations.value.find { it.id == id }
            ?: store.currentConversation.value?.takeIf { it.id == id }
        val isVoice = selectedConv?.let {
            com.example.gemini.domain.model.SessionClassification.isVoiceConversation(
                conv = it,
                knownVoiceSessionIds = com.example.gemini.data.live.VoiceSessionStore.sessionIds(),
                activeVoiceConvId = com.example.gemini.data.live.ChatContextBridge.activeVoiceConvId
            )
        } ?: com.example.gemini.data.live.VoiceSessionStore.hasSession(id)
        val targetAgent = if (isVoice) "VOICE" else agent.name
        ChatPerf.tap(id, targetAgent)
        flushMemoryWait()
        com.example.gemini.data.live.AuraAgentEventBus.clearActiveProjectIfDifferentSession(id)
        if (isVoice) {
            com.example.gemini.data.live.AuraAgentEventBus.clearActiveProject()
            agyBackend.detach()
            claudeBackend.detach()
            openCodeBackend.detach()
            codexBackend.detach()
            directApiBackend.detach()
            dshBackend.detach()
            zcodeBackend.detach()
            cliBackends.values.forEach { it.detach() }
            val session = com.example.gemini.data.live.VoiceSessionStore.getSession(id)
            if (session != null) {
                store.currentConversation.value = session.conversation
                store.messages.value = session.messages
                return
            }
        }
        cliBackends.values.forEach { it.detach() }
        when (agent) {
            AgentKind.FREEBUFF, AgentKind.QWEN, AgentKind.KILO, AgentKind.GOOSE -> {
                agyBackend.detach()
                claudeBackend.detach()
                openCodeBackend.detach()
                codexBackend.detach()
                directApiBackend.detach()
                dshBackend.detach()
                zcodeBackend.detach()
                cliBackends[agent]?.selectConversation(id)
            }
            AgentKind.CLAUDE -> {
                agyBackend.detach()
                openCodeBackend.detach()
                codexBackend.detach()
                directApiBackend.detach()
                dshBackend.detach()
                zcodeBackend.detach()
                claudeBackend.selectConversation(id)
            }
            AgentKind.OPENCODE -> {
                agyBackend.detach()
                claudeBackend.detach()
                codexBackend.detach()
                directApiBackend.detach()
                dshBackend.detach()
                zcodeBackend.detach()
                openCodeBackend.selectConversation(id)
                if (openCodeBackend.availableModels.value.isEmpty()) openCodeBackend.refreshModels()
            }
            AgentKind.CODEX -> {
                agyBackend.detach()
                claudeBackend.detach()
                openCodeBackend.detach()
                directApiBackend.detach()
                dshBackend.detach()
                zcodeBackend.detach()
                codexBackend.selectConversation(id)
            }
            AgentKind.API_KEY -> {
                agyBackend.detach()
                claudeBackend.detach()
                openCodeBackend.detach()
                codexBackend.detach()
                dshBackend.detach()
                zcodeBackend.detach()
                directApiBackend.selectConversation(id)
            }
            AgentKind.DSH -> {
                agyBackend.detach()
                claudeBackend.detach()
                openCodeBackend.detach()
                codexBackend.detach()
                directApiBackend.detach()
                zcodeBackend.detach()
                dshBackend.selectConversation(id)
            }
            AgentKind.ZCODE -> {
                agyBackend.detach()
                claudeBackend.detach()
                openCodeBackend.detach()
                codexBackend.detach()
                directApiBackend.detach()
                dshBackend.detach()
                zcodeBackend.selectConversation(id)
            }
            AgentKind.AGY -> {
                claudeBackend.detach()
                openCodeBackend.detach()
                codexBackend.detach()
                directApiBackend.detach()
                dshBackend.detach()
                zcodeBackend.detach()
                agyBackend.selectConversation(id)
            }
        }
    }
    private var outsideOpenJob: Job? = null

    fun openChatFromOutside(id: String, agent: AgentKind) {
        if (agent !in enabledAgents.value) {
            com.example.gemini.ui.components.AppToastHelper.showToast(
                "${com.example.gemini.data.homescreen.HomeIcons.agentLabel(agent)} is turned off: turn it on in Settings → Agents",
                com.example.gemini.ui.components.ChatToastType.INFO
            )
            return
        }
        outsideOpenJob?.cancel()
        outsideOpenJob = viewModelScope.launch {
            if (currentConversation.value?.id == id) return@launch
            val list = when (agent) {
                AgentKind.AGY -> _conversations
                AgentKind.CLAUDE -> claudeBackend.conversations
                AgentKind.OPENCODE -> openCodeBackend.conversations
                AgentKind.CODEX -> codexBackend.conversations
                AgentKind.API_KEY -> directApiBackend.conversations
                AgentKind.DSH -> dshBackend.conversations
                AgentKind.ZCODE -> zcodeBackend.conversations
                AgentKind.FREEBUFF, AgentKind.QWEN, AgentKind.KILO, AgentKind.GOOSE -> cliBackends[agent]!!.conversations
            }
            withTimeoutOrNull(if (agent == AgentKind.AGY) 20_000L else 8_000L) { list.first { it.isNotEmpty() } }
            if (currentConversation.value?.id != id) selectConversation(id, agent)
        }
    }

    fun startNewChatFromOutside(agent: AgentKind?) {
        outsideOpenJob?.cancel()
        outsideOpenJob = viewModelScope.launch {
            withTimeoutOrNull(4_000L) { currentConversation.first { it != null } }
            val usable = agent?.takeIf { it in enabledAgents.value }
            if (agent != null && usable == null) {
                com.example.gemini.ui.components.AppToastHelper.showToast(
                    "${com.example.gemini.data.homescreen.HomeIcons.agentLabel(agent)} is turned off: starting a chat with your default agent",
                    com.example.gemini.ui.components.ChatToastType.INFO
                )
            }
            if (usable == null) startNewChat() else startNewChat(usable)
        }
    }

    suspend fun openLastCallChat(): String? {
        val target = findLastCallChat()
        withContext(Dispatchers.Main) {
            when {
                target == null -> startNewChat(AgentKind.AGY)
                currentConversation.value?.id != target.id -> selectConversation(target.id)
            }
        }
        return withTimeoutOrNull(15_000) {
            agyBackend.currentConversation.first { c -> c != null && c.agent == AgentKind.AGY && (target == null || c.id == target.id) }
        }?.id
    }

    suspend fun prepareVoiceCallInLastCallChat(): Pair<String, Int> {
        openLastCallChat()
        agyBackend.currentConversation.value?.title?.takeIf { it.isNotBlank() && it != "New Chat" }
            ?.let { com.example.gemini.data.voice.AgyVoiceCall.retitle(it) }
        return agyBackend.prepareVoiceCall()
    }

    private suspend fun findLastCallChat(): Conversation? {
        val hub = AuthPreferences.currentHubUrl.trimEnd('/')
        val all = agyBackend.conversations.value.ifEmpty {
            withTimeoutOrNull(8_000) { agyBackend.conversations.first { it.isNotEmpty() } } ?: emptyList()
        }
        val local = all.filter { it.agent == AgentKind.AGY && !it.isCloud }
        com.example.gemini.data.voice.AgyVoicePreferences.callChats(hub)
            .firstNotNullOfOrNull { id -> local.firstOrNull { it.id == id } }
            ?.let { return it }
        val recent = local.sortedByDescending { it.updatedAt }.take(20)
        val lastCallAt = coroutineScope {
            recent.map { c ->
                async { c to com.example.gemini.data.voice.AgyVoiceChats.fetch(c.id)?.maxOfOrNull { it.startedAtMs ?: 0L } }
            }.awaitAll()
        }
        val found = lastCallAt.mapNotNull { (c, at) -> at?.let { c to it } }.maxByOrNull { it.second }?.first ?: return null
        com.example.gemini.data.voice.AgyVoicePreferences.rememberCallChat(hub, found.id)
        return found
    }
    fun startPersistentStream(conversationId: String) = agyBackend.startPersistentStream(conversationId)
    fun deleteConversation(id: String) {
        if (com.example.gemini.data.live.VoiceSessionStore.hasSession(id)) {
            com.example.gemini.data.live.VoiceSessionStore.deleteSession(id)
        }
        when (agentOf(id)) {
            AgentKind.CLAUDE -> claudeBackend.deleteConversation(id)
            AgentKind.OPENCODE -> openCodeBackend.deleteConversation(id)
            AgentKind.CODEX -> codexBackend.deleteConversation(id)
            AgentKind.API_KEY -> directApiBackend.deleteConversation(id)
            AgentKind.DSH -> dshBackend.deleteConversation(id)
            AgentKind.ZCODE -> zcodeBackend.deleteConversation(id)
            AgentKind.FREEBUFF, AgentKind.QWEN, AgentKind.KILO, AgentKind.GOOSE -> cliBackends[agentOf(id)]?.deleteConversation(id)
            AgentKind.AGY -> agyBackend.deleteConversation(id)
        }
        // files the app copied for this chat go with it (never the user's own files picked in Files)
        val copies = com.example.gemini.data.files.AttachedFiles.takeCopiesOf(getApplication(), id)
        if (copies.isNotEmpty()) viewModelScope.launch(Dispatchers.IO) { com.example.gemini.data.files.FileExplorerApi.delete(copies) }
        // Jarvis forgets it too: a deleted Jarvis chat is replaced by a new one on the next message
        com.example.gemini.data.jarvis.JarvisController.onChatDeleted(id)
        // Agent memory: its history file goes too (memories it saved stay)
        com.example.gemini.data.memory.MemorySync.onChatDeleted(id)
        // its home-screen shortcut is greyed out, and it leaves the app icon's menu
        com.example.gemini.data.homescreen.HomeShortcuts.onChatDeleted(getApplication(), id)
        // its kept newest part (shown while a chat opened before loads) goes too, in memory and on disk
        ChatTails.forget(id)
    }
    fun forkConversationToAgent(
        id: String,
        title: String,
        fromAgent: AgentKind,
        targetAgent: AgentKind
    ) {
        if (fromAgent == targetAgent) {
            forkConversation(id)
            return
        }
        flushMemoryWait()
        val sourceConv = allConversations.value.find { it.id == id }
            ?: store.currentConversation.value?.takeIf { it.id == id }
        val prevWorkspace = sourceConv?.workspaceUri.orEmpty()
        viewModelScope.launch {
            val sourceMsgs = runCatching {
                if (store.currentConversation.value?.id == id && messages.value.isNotEmpty()) {
                    messages.value
                } else {
                    when (fromAgent) {
                        AgentKind.CLAUDE -> loadClaudeMessages(id)
                        AgentKind.OPENCODE -> loadOpenCodeMessages(id)
                        AgentKind.CODEX -> loadCodexMessages(id)
                        AgentKind.API_KEY -> loadDirectApiMessages(id)
                        AgentKind.DSH -> loadDshMessages(id)
                        AgentKind.ZCODE -> loadZcodeMessages(id)
                        AgentKind.FREEBUFF, AgentKind.QWEN, AgentKind.KILO, AgentKind.GOOSE -> cliBackends[fromAgent]?.loadMessages(id).orEmpty()
                        AgentKind.AGY -> {
                            val steps = agyHubClient.getCascadeTrajectorySteps(id).getOrNull().orEmpty()
                            com.example.gemini.domain.chat.TrajectoryEngine().ingestStepsDirect(steps, id)
                        }
                    }
                }
            }.getOrDefault(emptyList())

            val recentLines = sourceMsgs
                .filter { it.role != MessageRole.SYSTEM && it.content.isNotBlank() }
                .takeLast(20)
                .mapNotNull { m ->
                    val who = if (m.role == MessageRole.USER) "User" else "Assistant"
                    val clean = PromptExpansion.stripForSummary(m.content).replace('\n', ' ').trim().take(600)
                    if (clean.isBlank()) null else "- $who: $clean"
                }
                .joinToString("\n")

            val cleanTitle = PromptExpansion.cleanTitle(title).ifBlank { "Previous Chat" }
            pendingTierHandoverNote = if (recentLines.isNotBlank()) {
                "[Cross-Agent Fork from '${cleanTitle}' (${fromAgent.tierTitle} → ${targetAgent.tierTitle})" +
                    "${if (prevWorkspace.isNotBlank()) " · workspace=$prevWorkspace" else ""}]:\n" +
                    "$recentLines\n" +
                    "Continue this exact session seamlessly from where the previous agent left off."
            } else null

            claudePrefs.setNewChatAgent(targetAgent)
            startNewChat(targetAgent)
            if (prevWorkspace.isNotBlank() && prevWorkspace.startsWith("file://")) {
                val path = prevWorkspace.removePrefix("file://")
                when (targetAgent) {
                    AgentKind.CODEX -> codexBackend.setWorkspaceOfNewChat(path)
                    AgentKind.OPENCODE -> openCodeBackend.setWorkspaceOfNewChat(path)
                    AgentKind.CLAUDE -> claudeBackend.setWorkspaceOfNewChat(path)
                    AgentKind.API_KEY -> directApiBackend.setWorkspaceOfNewChat(path)
                    AgentKind.DSH -> dshBackend.setWorkspaceOfNewChat(path)
                    AgentKind.ZCODE -> zcodeBackend.setWorkspaceOfNewChat(path)
                    AgentKind.FREEBUFF, AgentKind.QWEN, AgentKind.KILO, AgentKind.GOOSE -> cliBackends[targetAgent]?.setWorkspaceOfNewChat(path)
                    AgentKind.AGY -> agyBackend.onProjectChanged(path)
                }
            }
            com.example.gemini.ui.components.AppToastHelper.showToast(
                "Forked '$cleanTitle' to ${targetAgent.tierTitle} with session context",
                com.example.gemini.ui.components.ChatToastType.SUCCESS
            )
        }
    }

    fun forkConversation(id: String) {
        flushMemoryWait()
        if (agentOf(id) == AgentKind.ZCODE) {
            zcodeBackend.forkConversation(id)
        } else if (agentOf(id) == AgentKind.DSH) {
            dshBackend.forkConversation(id)
        } else if (agentOf(id) == AgentKind.CODEX) {
            agyBackend.detach()
            claudeBackend.detach()
            openCodeBackend.detach()
            directApiBackend.detach()
            dshBackend.detach()
            codexBackend.forkConversation(id)
        } else if (agentOf(id) == AgentKind.OPENCODE) {
            agyBackend.detach()
            claudeBackend.detach()
            directApiBackend.detach()
            dshBackend.detach()
            openCodeBackend.forkConversation(id)
        } else if (agentOf(id) == AgentKind.API_KEY) {
            agyBackend.detach()
            claudeBackend.detach()
            openCodeBackend.detach()
            codexBackend.detach()
            dshBackend.detach()
            directApiBackend.forkConversation(id)
        } else if (agentOf(id) == AgentKind.CLAUDE) {
            agyBackend.detach()
            directApiBackend.detach()
            dshBackend.detach()
            claudeBackend.forkConversation(id)
        } else {
            directApiBackend.detach()
            dshBackend.detach()
            agyBackend.forkConversation(id)
        }
    }
    fun selectModel(modelId: String) = when {
        activeCliBackend != null -> activeCliBackend!!.selectModel(modelId)
        isClaudeActive -> claudeBackend.selectModel(modelId)
        isOpenCodeActive -> openCodeBackend.selectModel(modelId)
        isCodexActive -> codexBackend.selectModel(modelId)
        isDirectApiActive -> directApiBackend.selectModel(modelId)
        isDshActive -> dshBackend.selectModel(modelId)
        isZcodeActive -> zcodeBackend.selectModel(modelId)
        else -> agyBackend.selectModel(modelId)
    }
    /**
     * `/plu:` plugin skills and custom slash commands are expanded here, for every agent. Attached files go along as a
     * hidden list of their paths at the end (the agent opens them in place). Sends once copies still running are done.
     */
    fun sendMessage(content: String) {
        val pending = uploadJobs.values.toList()
        if (pending.isEmpty() && !_isUploadingAttachment.value) {
            sendNow(content)
            return
        }
        viewModelScope.launch {
            for (job in pending) job.join()
            _isUploadingAttachment.first { !it }
            sendNow(content)
        }
    }

    private fun sendNow(content: String) {
        val refs = com.example.gemini.data.files.AttachedFiles.refsOf(_attachments.value)
        val listed = if (currentConversation.value?.isCloud == true) emptyList() else refs
        val typed = PromptExpansion.expand(content)
        val handover = pendingTierHandoverNote?.takeIf { it.isNotBlank() }?.also { pendingTierHandoverNote = null }
        val typedWithHandover = if (handover != null) PromptExpansion.hidden(handover) + typed else typed
        val expanded = if (listed.isEmpty()) typedWithHandover
            else listOf(typedWithHandover, com.example.gemini.data.files.AttachedFiles.block(listed)).filter { it.isNotBlank() }.joinToString("\n\n")
        val volNote = if (refs.isEmpty() && content.isNotBlank()) {
            com.example.gemini.data.automation.VolumeController(getApplication())
                .executeNaturalCommand(content, silentFeedback = false)
                ?.let { res ->
                    PromptExpansion.hidden(
                        "[System Control / VolumeController already executed locally: \"${res.message}\" " +
                            "(verified=${res.verified}, actual_percent=${res.actualPercent}%). " +
                            "Do NOT change volume again or use ADB keys; confirm this result concisely to the user.]\n"
                    )
                }
        } else null
        val withVol = if (volNote != null) volNote + expanded else expanded
        // a Jarvis chat on screen: its message carries Jarvis' hidden note (or goes to the voice Jarvis chat as a typed turn)
        val jarvis = com.example.gemini.data.jarvis.JarvisController
        val chatId = currentConversation.value?.id
        // Website discovery gate: only for coding agents handed off from Voice mode (never API-key chat).
        val websiteNote = if (isDirectApiActive) null
            else com.example.gemini.data.website.WebsiteDiscoverySession.directiveFor(chatId, content, messages.value)
        val withWebsite = if (websiteNote != null && !withVol.contains("[WEBSITE DISCOVERY MODE]")) {
            "$websiteNote\n\n$withVol"
        } else withVol
        val jarvisIntercepted = (if (jarvis.isAttached) jarvis.interceptScreenMessage(chatId, withWebsite) else withWebsite) ?: return
        val intercepted = (if (jarvisIntercepted === withWebsite) com.example.gemini.data.teams.TeamCore.interceptScreenMessage(chatId, withWebsite) else jarvisIntercepted)
            ?: run { _attachments.value = emptyList(); return }
        val normal = intercepted === withWebsite
        rememberCopies(chatId, refs)
        val placement = if (normal) hiddenPlacement(typed) else HiddenPlacement.FRONT
        if (content.isNotBlank() && com.example.gemini.data.memory.AuraMemoryV2.enabled.value) {
            runCatching {
                com.example.gemini.data.memory.AuraMemoryV2.learnFromConversation(content)
            }
            com.example.gemini.data.memory.AuraMemoryV2.learnExplicitIdentityAsync(getApplication(), content)
        }
        val send: (String?) -> Unit = { memory ->
            val prompt = when {
                !normal -> intercepted
                placement == HiddenPlacement.HOLD -> withWebsite
                else -> withGlobalContext(chatId, withWebsite, after = placement == HiddenPlacement.AFTER)
            }
            val finalPrompt = when {
                memory == null -> prompt
                placement == HiddenPlacement.AFTER -> prompt + "\n\n" + PromptExpansion.hidden(memory)
                else -> PromptExpansion.hidden(memory) + prompt
            }
            dispatchPrompt(finalPrompt)
        }
        memoryWait?.let { w -> w.queue += send; return }
        val conv = currentConversation.value
        val hasEarlier = messages.value.any { m -> m.role == MessageRole.USER }
        if (!normal || conv == null || conv.cloudProjectId != null || !com.example.gemini.data.memory.AgentMemory.wants(conv.agent, chatId, hasEarlier)) {
            send(null)
            return
        }
        if (placement == HiddenPlacement.HOLD) {
            resendMemoryLater(chatId)
            send(null)
            return
        }
        val wait = MemoryWait(chatId).also { it.queue += send }
        memoryWait = wait
        wait.job = viewModelScope.launch {
            val memory = withTimeoutOrNull(com.example.gemini.data.memory.AgentMemory.waitMs() + 500) {
                com.example.gemini.data.memory.AgentMemory.contextFor(conv.agent, conv.workspaceUri, content)
            }
            finishMemoryWait(wait, memory)
        }
    }

    private fun dispatchPrompt(prompt: String) {
        when {
            activeCliBackend != null -> activeCliBackend!!.sendMessage(prompt)
            isClaudeActive -> claudeBackend.sendMessage(prompt)
            isOpenCodeActive -> openCodeBackend.sendMessage(prompt)
            isCodexActive -> codexBackend.sendMessage(prompt)
            isDirectApiActive -> directApiBackend.sendMessage(prompt)
            isDshActive -> dshBackend.sendMessage(prompt)
            isZcodeActive -> zcodeBackend.sendMessage(prompt)
            else -> agyBackend.sendMessage(prompt)
        }
    }

    private class MemoryWait(val chatId: String?) {
        val queue = mutableListOf<(String?) -> Unit>()
        var job: Job? = null
    }

    private var memoryWait: MemoryWait? = null

    private fun finishMemoryWait(wait: MemoryWait, memory: String?) {
        if (memoryWait !== wait) return
        memoryWait = null
        wait.queue.forEachIndexed { i, send -> send(if (i == 0) memory else null) }
        if (memory != null) com.example.gemini.data.memory.AgentMemory.markSent(wait.chatId ?: currentConversation.value?.id)
    }

    private fun flushMemoryWait() {
        val wait = memoryWait ?: return
        wait.job?.cancel()
        finishMemoryWait(wait, null)
    }

    /** The copies a sent message uses are kept under its chat (a new chat once it has its id), so deleting the chat deletes them. */
    private fun rememberCopies(chatId: String?, refs: List<com.example.gemini.data.files.AttachedFiles.Ref>) {
        // sent: these copies now belong to the chat, not to chips that could still be removed
        uploadFolders.keys.removeAll(_attachments.value.map { it.id }.toSet())
        if (refs.none { com.example.gemini.data.files.AttachedFiles.isUploadCopy(it.path) }) return
        val app = getApplication<Application>()
        if (!chatId.isNullOrBlank()) {
            com.example.gemini.data.files.AttachedFiles.rememberCopies(app, chatId, refs)
            return
        }
        viewModelScope.launch {
            withTimeoutOrNull(120_000) { currentConversation.first { !it?.id.isNullOrBlank() } }
                ?.id?.let { com.example.gemini.data.files.AttachedFiles.rememberCopies(app, it, refs) }
        }
    }
    private enum class HiddenPlacement { FRONT, AFTER, HOLD }
    private val LEADING_COMMAND = Regex("^/([A-Za-z0-9][A-Za-z0-9_.:-]*)(?=\\s|$)")

    private fun hiddenPlacement(typed: String): HiddenPlacement {
        val text = typed.trimStart()
        if (!text.startsWith("/")) return HiddenPlacement.FRONT
        val name = LEADING_COMMAND.find(text)?.groupValues?.get(1) ?: return HiddenPlacement.FRONT
        fun hold(list: List<com.example.gemini.data.remote.SlashCommandItem>, commandsOnly: Boolean) =
            if (list.any { it.name.equals(name, ignoreCase = true) && (!commandsOnly || it.type == "command") }) HiddenPlacement.HOLD else HiddenPlacement.FRONT
        return when {
            isClaudeActive -> hold(claudeBackend.slashCommands.value, commandsOnly = false)
            isCodexActive -> hold(codexBackend.slashCommands.value, commandsOnly = false)
            isOpenCodeActive -> hold(openCodeBackend.slashCommands.value, commandsOnly = true)
            isDshActive -> hold(dshBackend.slashCommands.value, commandsOnly = false)
            isZcodeActive -> hold(zcodeBackend.slashCommands.value, commandsOnly = true)
            else -> {
                val (commands, rest) = com.example.gemini.data.remote.SlashCommandsCache.leadingCommands(text) ?: return HiddenPlacement.FRONT
                when {
                    commands.any { it.name.equals(com.example.gemini.data.remote.SlashCommandsCache.COMPACT, ignoreCase = true) } -> HiddenPlacement.HOLD
                    rest.isBlank() -> HiddenPlacement.HOLD
                    else -> HiddenPlacement.AFTER
                }
            }
        }
    }

    private fun resendMemoryLater(chatId: String?) {
        if (!chatId.isNullOrBlank()) {
            com.example.gemini.data.memory.AgentMemory.forget(chatId)
            return
        }
        viewModelScope.launch {
            withTimeoutOrNull(120_000) { currentConversation.first { !it?.id.isNullOrBlank() } }
                ?.id?.let { com.example.gemini.data.memory.AgentMemory.forget(it) }
        }
    }

    /** Settings → Agents → Global context, hidden in front of the message ([after]: behind it); a new chat is remembered once it has its id. */
    private fun withGlobalContext(chatId: String?, text: String, after: Boolean = false): String {
        val hasEarlier = messages.value.any { m -> m.role == MessageRole.USER }
        val (prompt, fingerprint) = com.example.gemini.data.context.GlobalContext.wrap(
            chatId = chatId,
            hasEarlierMessages = hasEarlier,
            text = text,
            after = after,
            isDirectApi = isDirectApiActive
        )
        if (fingerprint != null && chatId.isNullOrBlank()) {
            viewModelScope.launch {
                kotlinx.coroutines.withTimeoutOrNull(120_000) { currentConversation.first { !it?.id.isNullOrBlank() } }
                    ?.id?.let { com.example.gemini.data.context.GlobalContext.markSent(it, fingerprint) }
            }
        }
        return prompt
    }

    /** Undoing a chat's first prompt makes the chat start over; returns what to run once the undo worked. */
    private fun restartIfFirst(targetId: String): (() -> Unit)? {
        val firstUser = messages.value.firstOrNull { it.role == MessageRole.USER } ?: return null
        if (firstUser.id != targetId) return null
        val chatId = currentConversation.value?.id?.takeIf { it.isNotBlank() } ?: return null
        return {
            com.example.gemini.data.context.GlobalContext.restart(chatId)
            com.example.gemini.data.memory.AgentMemory.forget(chatId)
        }
    }

    val isTranscribingAudio = agyBackend.isTranscribingAudio
    fun transcribeAudioFile(file: java.io.File, onDone: (String) -> Unit, onError: (String) -> Unit) = agyBackend.transcribeAudioFile(file, onDone, onError)
    fun retryMessage(messageId: String) = when {
        activeCliBackend != null -> activeCliBackend!!.regenerate(messageId)
        isClaudeActive -> claudeBackend.regenerate(messageId)
        isOpenCodeActive -> openCodeBackend.regenerate(messageId)
        isCodexActive -> codexBackend.regenerate(messageId)
        isDirectApiActive -> directApiBackend.regenerate(messageId)
        isDshActive -> dshBackend.regenerate(messageId)
        isZcodeActive -> zcodeBackend.regenerate(messageId)
        else -> agyBackend.retryMessage(messageId)
    }
    fun prepareEditMessage(messageId: String): String? {
        if (isDirectApiActive) {
            directApiNotSupported("Editing a sent message")
            return null
        }
        if (isDshActive) {
            dshNotSupported("Editing a sent message")
            return null
        }
        if (isZcodeActive) {
            zcodeNotSupported("Editing a sent message")
            return null
        }
        if (isCodexActive) {
            codexNotSupported("Editing a sent message")
            return null
        }
        if (isOpenCodeActive) {
            openCodeNotSupported("Editing a sent message")
            return null
        }
        if (isClaudeActive) {
            claudeNotSupported("Editing a sent message")
            return null
        }
        return agyBackend.prepareEditMessage(messageId)?.let { restoreAttachedFiles(it); editableText(it) }
    }
    fun revertAndEditLastUserMessage(targetMsg: ChatMessage, onRestored: (String) -> Unit) {
        val restart = restartIfFirst(targetMsg.id)
        var restoredText: String? = null
        val restored: (String) -> Unit = {
            restart?.invoke()
            restoreAttachedFiles(it)
            val text = editableText(it)
            restoredText = text
            onRestored(text)
        }
        if (isDirectApiActive) directApiNotSupported("Editing a sent message")
        else if (isDshActive) dshNotSupported("Editing a sent message")
        else if (isZcodeActive) zcodeNotSupported("Editing a sent message")
        else if (isCodexActive) codexBackend.editMessage(targetMsg.id, restored)
        else if (isOpenCodeActive) openCodeBackend.editMessage(targetMsg.id, restoreFiles = false, restored)
        else if (isClaudeActive) claudeBackend.editMessage(targetMsg.id, restoreCode = false, restored)
        else {
            val before = currentConversation.value?.id
            agyBackend.revertAndEditLastUserMessage(targetMsg, restored)
            val after = currentConversation.value?.id
            val text = restoredText
            if (after != null && after != before && !text.isNullOrEmpty()) {
                setDraft(after, androidx.compose.ui.text.input.TextFieldValue(text, androidx.compose.ui.text.TextRange(text.length)))
            }
        }
    }

    /** Claude: edit a sent prompt in a copy of the chat that ends before it; optionally restore the files changed since. */
    fun editClaudeMessage(targetMsg: ChatMessage, restoreCode: Boolean, onRestored: (String) -> Unit) {
        val restart = restartIfFirst(targetMsg.id)
        val restored: (String) -> Unit = { restart?.invoke(); restoreAttachedFiles(it); onRestored(editableText(it)) }
        if (isDshActive) dshNotSupported("Editing a sent message")
        else if (isZcodeActive) zcodeNotSupported("Editing a sent message")
        else if (isCodexActive) codexBackend.editMessage(targetMsg.id, restored)
        else if (isOpenCodeActive) openCodeBackend.editMessage(targetMsg.id, restoreCode, restored)
        else claudeBackend.editMessage(targetMsg.id, restoreCode, restored)
    }

    /** Sidebar export / share of a Claude chat that is not open. */
    suspend fun loadClaudeMessages(conversationId: String): List<ChatMessage> = claudeBackend.loadMessages(conversationId)

    /** Sidebar export / share of an OpenCode chat that is not open. */
    suspend fun loadOpenCodeMessages(conversationId: String): List<ChatMessage> = openCodeBackend.loadMessages(conversationId)

    /** Sidebar export / share of a Codex chat that is not open. */
    suspend fun loadCodexMessages(conversationId: String): List<ChatMessage> = codexBackend.loadMessages(conversationId)

    /** Sidebar export / share of an API Key chat that is not open. */
    suspend fun loadDirectApiMessages(conversationId: String): List<ChatMessage> = directApiBackend.loadMessages(conversationId)

    /** Sidebar export / share of a DeepSeek Harness chat that is not open. */
    suspend fun loadDshMessages(conversationId: String): List<ChatMessage> = dshBackend.loadMessages(conversationId)

    /** Sidebar export / share of a ZCode chat that is not open. */
    suspend fun loadZcodeMessages(conversationId: String): List<ChatMessage> = zcodeBackend.loadMessages(conversationId)

    fun renameConversation(id: String, title: String) {
        when (agentOf(id)) {
            AgentKind.CLAUDE -> claudeBackend.renameConversation(id, title)
            AgentKind.OPENCODE -> openCodeBackend.renameConversation(id, title)
            AgentKind.CODEX -> codexBackend.renameConversation(id, title)
            AgentKind.API_KEY -> directApiBackend.renameConversation(id, title)
            AgentKind.DSH -> dshBackend.renameConversation(id, title)
            AgentKind.ZCODE -> zcodeBackend.renameConversation(id, title)
            AgentKind.FREEBUFF, AgentKind.QWEN, AgentKind.KILO, AgentKind.GOOSE -> cliBackends[agentOf(id)]?.renameConversation(id, title)
            AgentKind.AGY -> agyBackend.renameConversation(id, title)
        }
    }

    /** Archives / unarchives a chat, each agent the way it stores it (AGY annotations, OpenCode session, Claude bridge list). */
    fun setConversationArchived(id: String, archived: Boolean) {
        when (agentOf(id)) {
            AgentKind.CLAUDE -> claudeBackend.setArchived(id, archived)
            AgentKind.OPENCODE -> openCodeBackend.setArchived(id, archived)
            AgentKind.CODEX -> codexBackend.setArchived(id, archived)
            AgentKind.API_KEY -> directApiBackend.setArchived(id, archived)
            AgentKind.DSH -> dshBackend.setArchived(id, archived)
            AgentKind.ZCODE -> zcodeBackend.setArchived(id, archived)
            AgentKind.FREEBUFF, AgentKind.QWEN, AgentKind.KILO, AgentKind.GOOSE -> cliBackends[agentOf(id)]?.setArchived(id, archived)
            AgentKind.AGY -> agyBackend.setArchived(id, archived)
        }
    }

    /** Sidebar archive view (archived chats only). Kept in memory only: the app always starts on the normal list. */
    private val _showArchivedChats = MutableStateFlow(false)
    val showArchivedChats: StateFlow<Boolean> = _showArchivedChats.asStateFlow()
    fun setShowArchivedChats(on: Boolean) { _showArchivedChats.value = on }
    fun stopStreaming() {
        com.example.gemini.data.live.ChatContextBridge.clearPromptCache()
        when {
            activeCliBackend != null -> activeCliBackend!!.stopStreaming()
            isClaudeActive -> claudeBackend.stopStreaming()
            isOpenCodeActive -> openCodeBackend.stopStreaming()
            isCodexActive -> codexBackend.stopStreaming()
            isDirectApiActive -> directApiBackend.stopStreaming()
            isDshActive -> dshBackend.stopStreaming()
            isZcodeActive -> zcodeBackend.stopStreaming()
            else -> agyBackend.stopStreaming()
        }
    }

    /** Messages sent while the agent was working, waiting to be delivered (queued-messages card). */
    val queuedMessages = byAgent(agyBackend.queuedMessages, claudeBackend.queuedMessages, noQueued, codexBackend.queuedMessages, noQueued, dshBackend.queuedMessages, noQueued, noQueued, noQueued, noQueued, noQueued)
    fun sendQueuedNow(id: String) { if (isDshActive) dshBackend.sendQueuedNow(id) else if (isCodexActive) codexBackend.sendQueuedNow(id) else if (isClaudeActive) claudeBackend.sendQueuedNow(id) else if (!isOpenCodeActive && !isDirectApiActive) agyBackend.sendQueuedNow(id) }
    fun deleteQueued(id: String) { if (isDshActive) dshBackend.deleteQueued(id) else if (isCodexActive) codexBackend.deleteQueued(id) else if (!isClaudeActive && !isOpenCodeActive && !isDirectApiActive) agyBackend.deleteQueued(id) }
    fun applyQuotaSummary(summary: com.example.gemini.domain.model.QuotaSummaryResponse) = agyBackend.applyQuotaSummary(summary)
    fun refreshQuotas(force: Boolean = true, showToastFeedback: Boolean = false) {
        if (isDirectApiActive) {
            directApiBackend.retryConnections()
        } else if (isDshActive) {
            dshBackend.refreshModels()
        } else if (activeCliBackend != null) {
            activeCliBackend!!.refreshModels()
        } else if (isZcodeActive) {
            zcodeBackend.refreshModels()
        } else if (isCodexActive) {
            codexBackend.refreshModels()
            viewModelScope.launch { codexBackend.refreshRateLimits() }
        } else if (isOpenCodeActive) {
            openCodeBackend.refreshModels()
        } else if (isClaudeActive) {
            claudeBackend.refreshInfo(force)
            agyBackend.refreshQuotas(force, showToastFeedback = false)
        } else {
            agyBackend.refreshQuotas(force, showToastFeedback)
        }
    }
    fun approveAndExecuteTerminalTool(toolCall: com.example.gemini.domain.model.ToolCall, messageId: String, scope: String? = null) = if (isDshActive) dshBackend.approveTool(toolCall) else if (isCodexActive) codexBackend.approveTool(toolCall) else if (isOpenCodeActive) openCodeBackend.approveTool(toolCall) else if (isClaudeActive) claudeBackend.approveTool(toolCall) else agyBackend.approveAndExecuteTerminalTool(toolCall, messageId, scope)
    fun rejectTerminalTool(toolCall: com.example.gemini.domain.model.ToolCall, messageId: String, reason: String? = null) = if (isDshActive) dshBackend.rejectTool(toolCall, reason) else if (isCodexActive) codexBackend.rejectTool(toolCall, reason) else if (isOpenCodeActive) openCodeBackend.rejectTool(toolCall, reason) else if (isClaudeActive) claudeBackend.rejectTool(toolCall, reason) else agyBackend.rejectTerminalTool(toolCall, messageId, reason)
    fun approveAllPendingTools(list: List<PendingToolApproval>) = if (isDshActive) list.forEach { dshBackend.approveTool(it.toolCall) } else if (isCodexActive) list.forEach { codexBackend.approveTool(it.toolCall) } else if (isOpenCodeActive) list.forEach { openCodeBackend.approveTool(it.toolCall) } else if (isClaudeActive) list.forEach { claudeBackend.approveTool(it.toolCall) } else agyBackend.approveAllPendingTools(list)
    fun rejectAllPendingTools(list: List<PendingToolApproval>, reason: String? = null) = if (isDshActive) list.forEach { dshBackend.rejectTool(it.toolCall, reason) } else if (isCodexActive) list.forEach { codexBackend.rejectTool(it.toolCall, reason) } else if (isOpenCodeActive) list.forEach { openCodeBackend.rejectTool(it.toolCall, reason) } else if (isClaudeActive) list.forEach { claudeBackend.rejectTool(it.toolCall, reason) } else agyBackend.rejectAllPendingTools(list, reason)
    fun terminateRunningTerminalTool(toolCall: com.example.gemini.domain.model.ToolCall, messageId: String) = if (isDshActive) dshBackend.stopStreaming() else if (isCodexActive) codexBackend.stopStreaming() else if (isOpenCodeActive) openCodeBackend.stopStreaming() else if (isClaudeActive) claudeBackend.stopStreaming() else agyBackend.terminateRunningTerminalTool(toolCall, messageId)
    fun proceedAfterTermination(toolCall: com.example.gemini.domain.model.ToolCall, messageId: String, userInstructions: String?) {
        if (isClaudeActive || isOpenCodeActive || isCodexActive || isDirectApiActive || isDshActive || isZcodeActive) {
            store.terminatedToolDialog.value = null
            return
        }
        agyBackend.proceedAfterTermination(toolCall, messageId, userInstructions)
    }
    fun submitUserChoices(toolCall: com.example.gemini.domain.model.ToolCall, messageId: String, responses: List<com.example.gemini.data.remote.dto.AskQuestionResponseItemDto>, summaryDisplay: String) = if (isDshActive) dshBackend.submitChoices(toolCall, responses) else if (isCodexActive) codexBackend.submitChoices(toolCall, responses) else if (isOpenCodeActive) openCodeBackend.submitChoices(toolCall, responses) else if (isClaudeActive) claudeBackend.submitChoices(toolCall, responses, summaryDisplay) else agyBackend.submitUserChoices(toolCall, messageId, responses, summaryDisplay)
    fun skipUserChoices(toolCall: com.example.gemini.domain.model.ToolCall, messageId: String, responses: List<com.example.gemini.data.remote.dto.AskQuestionResponseItemDto> = emptyList()) = if (isDshActive) dshBackend.cancelChoices(toolCall) else if (isCodexActive) codexBackend.cancelChoices(toolCall) else if (isOpenCodeActive) openCodeBackend.cancelChoices(toolCall) else if (isClaudeActive) claudeBackend.skipChoices(toolCall) else agyBackend.skipUserChoices(toolCall, messageId, responses)
    fun cancelUserChoices(toolCall: com.example.gemini.domain.model.ToolCall, messageId: String) = if (isDshActive) dshBackend.cancelChoices(toolCall) else if (isCodexActive) codexBackend.cancelChoices(toolCall) else if (isOpenCodeActive) openCodeBackend.cancelChoices(toolCall) else if (isClaudeActive) claudeBackend.cancelChoices(toolCall) else agyBackend.cancelUserChoices(toolCall, messageId)

    val mcpServers = mcpManager.mcpServers
    val isMcpLoading = mcpManager.isMcpLoading
    val isMcpRefreshing = mcpManager.isMcpRefreshing
    val refreshingMcpServer = mcpManager.refreshingMcpServer
    val mcpErrorMessage = mcpManager.mcpErrorMessage
    val mcpStatusMessage = mcpManager.mcpStatusMessage
    fun clearMcpStatus() = mcpManager.clearMcpStatus()
    val availableCascadePlugins = mcpManager.availableCascadePlugins
    val isCascadePluginsLoading = mcpManager.isCascadePluginsLoading
    val installingCascadePluginId = mcpManager.installingCascadePluginId
    fun loadMcpServers() = mcpManager.loadMcpServers()
    fun refreshMcpServers(targetServer: String? = null) = mcpManager.refreshMcpServers(targetServer)
    fun toggleMcpServer(serverName: String, enabled: Boolean) = mcpManager.toggleMcpServer(serverName, enabled)
    fun saveMcpServer(spec: com.example.gemini.domain.model.McpServerSpec, rawJsonString: String? = null) = mcpManager.saveMcpServer(spec, rawJsonString)
    fun deleteMcpServer(serverName: String) = mcpManager.deleteMcpServer(serverName)
    fun loadAvailableCascadePlugins(query: String = "") = mcpManager.loadAvailableCascadePlugins(query)
    fun installCascadeMcpPlugin(plugin: com.example.gemini.data.remote.dto.AvailableCascadePluginDto) = mcpManager.installCascadeMcpPlugin(plugin)

    val allSkills = pluginsManager.allSkills
    val isSkillsLoading = pluginsManager.isSkillsLoading
    val skillsFilterScope = pluginsManager.skillsFilterScope
    val installedPlugins = pluginsManager.installedPlugins
    val isInstalledPluginsLoading = pluginsManager.isInstalledPluginsLoading
    val googlePluginsCatalog = pluginsManager.googlePluginsCatalog
    val isGooglePluginsLoading = pluginsManager.isGooglePluginsLoading
    val installingGooglePluginId = pluginsManager.installingGooglePluginId
    val deletingPluginId = pluginsManager.deletingPluginId
    val pluginActionStatusMessage = pluginsManager.pluginActionStatusMessage
    val pluginActionErrorMessage = pluginsManager.pluginActionErrorMessage
    fun clearPluginActionStatus() = pluginsManager.clearPluginActionStatus()
    fun setSkillsFilterScope(scope: String) = pluginsManager.setSkillsFilterScope(scope)
    fun loadAllSkills(scope: String = skillsFilterScope.value) = pluginsManager.loadAllSkills(scope)
    fun loadAllInstalledPlugins() = pluginsManager.loadAllInstalledPlugins()
    fun loadGooglePluginsCatalog() = pluginsManager.loadGooglePluginsCatalog()
    fun installGooglePlugin(pluginId: String, pluginName: String = pluginId) = pluginsManager.installGooglePlugin(pluginId, pluginName)
    fun deleteInstalledPlugin(pluginId: String, pluginName: String = pluginId) = pluginsManager.deleteInstalledPlugin(pluginId, pluginName)

    val globalSecuritySettings = securityManager.globalSecuritySettings
    val globalSettingsError = securityManager.globalSettingsError
    val isGlobalSettingsLoading = securityManager.isGlobalSettingsLoading
    val projectsList = securityManager.projectsList
    val isProjectsLoading = securityManager.isProjectsLoading
    fun loadSecurityAndProjectSettings() = securityManager.loadSecurityAndProjectSettings()
    fun addGlobalPermissionGrant(action: String, pattern: String, decision: String) = securityManager.addGlobalPermissionGrant(action, pattern, decision)
    fun removeGlobalPermissionGrant(rawRule: String) = securityManager.removeGlobalPermissionGrant(rawRule)
    fun changeGlobalPermissionGrantDecision(rawRule: String, newDecision: String) = securityManager.changeGlobalPermissionGrantDecision(rawRule, newDecision)
    fun updateGlobalArtifactReviewMode(mode: String) = securityManager.updateGlobalArtifactReviewMode(mode)
    fun updateGlobalSecurityPreset(autoExec: String, fileAccess: String) = securityManager.updateGlobalSecurityPreset(autoExec, fileAccess)
    fun updateGlobalCustomTerminalPolicy(policy: String) = securityManager.updateGlobalCustomTerminalPolicy(policy)
    fun updateGlobalCustomFileAccessPolicy(policy: String) = securityManager.updateGlobalCustomFileAccessPolicy(policy)
    fun updateGlobalTerminalSandbox(enabled: Boolean) = securityManager.updateGlobalTerminalSandbox(enabled)
    fun setProjectInheritGlobal(project: com.example.gemini.data.remote.AgyHubClient.ProjectItem) = securityManager.setProjectInheritGlobal(project)
    fun updateProjectPreset(project: com.example.gemini.data.remote.AgyHubClient.ProjectItem, autoExec: String, fileAccess: String, artifactReview: String? = null) = securityManager.updateProjectPreset(project, autoExec, fileAccess, artifactReview)
    fun setCommandAutoExecutionPolicy(policy: String) = securityManager.setCommandAutoExecutionPolicy(policy)
    fun setCommandSandboxEnabled(enabled: Boolean) = securityManager.setCommandSandboxEnabled(enabled)

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val _conversations = store.conversations
    /** Every conversation of the enabled agents, Jarvis' own chats, and persisted voice sessions included. */
    val allConversations: StateFlow<List<Conversation>> = combine(
        combine(
            _conversations,
            claudeBackend.conversations,
            openCodeBackend.conversations,
            codexBackend.conversations,
            combine(
                combine(directApiBackend.conversations, dshBackend.conversations, zcodeBackend.conversations) { a, b, c -> listOf(a, b, c) },
                enabledAgents,
                ::Pair
            )
        ) { agy, claude, openCode, codex, extraPair ->
            val (extraLists, enabled) = extraPair
            val directApi = extraLists[0]
            val dsh = extraLists[1]
            val zcode = extraLists[2]
            // a disabled agent's chats stay on disk but are not listed
            ((if (AgentKind.AGY in enabled) agy else emptyList()) + (if (AgentKind.CLAUDE in enabled) claude else emptyList()) +
                (if (AgentKind.OPENCODE in enabled) openCode else emptyList()) + (if (AgentKind.CODEX in enabled) codex else emptyList()) +
                (if (AgentKind.API_KEY in enabled) directApi else emptyList()) + (if (AgentKind.DSH in enabled) dsh else emptyList()) +
                (if (AgentKind.ZCODE in enabled) zcode else emptyList()))
        },
        combine(
            combine(freebuffBackend.conversations, qwenBackend.conversations, kiloBackend.conversations, gooseBackend.conversations) { a, b, c, d ->
                listOf(AgentKind.FREEBUFF to a, AgentKind.QWEN to b, AgentKind.KILO to c, AgentKind.GOOSE to d)
            },
            enabledAgents
        ) { cliLists, enabled -> cliLists.flatMap { (k, list) -> if (k in enabled) list else emptyList() } },
        com.example.gemini.data.live.VoiceSessionStore.conversations
    ) { agentConvs, cliConvs, voiceConvs ->
        (agentConvs + cliConvs + voiceConvs).distinctBy { it.id }.sortedByDescending { it.updatedAt }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /**
     * Sidebar list: every agent's conversations together, newest first. Jarvis' chats are listed under Jarvis; they also
     * show here when the user chose so (Settings → Jarvis: none, their own Jarvis text chats, or all Jarvis chats).
     */
    val conversations: StateFlow<List<Conversation>> = combine(
        combine(allConversations, com.example.gemini.data.agent.HiddenChats.hiddenFromList) { all, hidden ->
            if (hidden.isEmpty()) all else all.filter { it.id !in hidden }
        },
        com.example.gemini.data.jarvis.JarvisPreferences.chatIds,
        com.example.gemini.data.jarvis.JarvisPreferences.jarvisInAll.state, com.example.gemini.data.jarvis.JarvisManagers.managers
    ) { all, jarvisIds, inAll, managers ->
        all.filter { conv ->
            !InternalChatFilter.shouldHideFromMainHistory(
                conversation = conv,
                jarvisIds = jarvisIds,
                jarvisInAll = inAll,
                managerIds = managers.keys
            )
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** The Jarvis filter in the sidebar: the chats Jarvis opened (excluding automated bootstrap/internal chats). */
    val jarvisConversations: StateFlow<List<Conversation>> = combine(
        allConversations, com.example.gemini.data.jarvis.JarvisPreferences.chatIds, com.example.gemini.data.jarvis.JarvisPreferences.enabled.state
    ) { all, jarvisIds, jarvisOn ->
        if (!jarvisOn) emptyList() else all.filter { it.id in jarvisIds && !InternalChatFilter.isInternalTitle(it.title) }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private val _currentConversation = store.currentConversation
    val currentConversation: StateFlow<Conversation?> = _currentConversation.asStateFlow()

    private val _sharedConversationPreview = MutableStateFlow<com.example.gemini.ui.components.SharedConversationData?>(null)
    val sharedConversationPreview: StateFlow<com.example.gemini.ui.components.SharedConversationData?> = _sharedConversationPreview.asStateFlow()

    private val _isSharedConversationLoading = MutableStateFlow(false)
    val isSharedConversationLoading: StateFlow<Boolean> = _isSharedConversationLoading.asStateFlow()

    private val _incomingMarkdownPreview = MutableStateFlow<Pair<String, String>?>(null)
    val incomingMarkdownPreview: StateFlow<Pair<String, String>?> = _incomingMarkdownPreview.asStateFlow()

    val requestedViewMode = MutableStateFlow<String?>(null)

    fun requestViewMode(mode: String) {
        requestedViewMode.value = mode
    }

    fun consumeRequestedViewMode() {
        requestedViewMode.value = null
    }

    /** A settings page another screen wants shown (a SettingsSection name, e.g. the terminal drawer's gear); ChatScreen opens it. */
    val requestedSettingsSection = MutableStateFlow<String?>(null)

    fun requestSettingsSection(section: String) {
        requestedSettingsSection.value = section
    }

    fun consumeRequestedSettingsSection() {
        requestedSettingsSection.value = null
    }

    /** Antigravity's chat state (shared store); Claude Code keeps its own, see [messages]. */
    private val _messages = store.messages
    private val agentMessages = byAgent(_messages, claudeBackend.messages, openCodeBackend.messages, codexBackend.messages, directApiBackend.messages, dshBackend.messages, zcodeBackend.messages, freebuffBackend.messages, qwenBackend.messages, kiloBackend.messages, gooseBackend.messages)

    /**
     * What the chat screen shows, made in one step: its messages and whether it is still loading. Separately, the agent's
     * "done loading" could reach the screen before its messages (two updates), and the chat flashed empty in between.
     */
    class ScreenFeed(val messages: List<ChatMessage>, val loading: Boolean)

    val screenFeed: StateFlow<ScreenFeed> =
        combine(store.currentConversation, agentMessages, agentLoading, ChatTails.version) { conv, msgs, loading, _ ->
            val isVoice = com.example.gemini.domain.model.SessionClassification.isVoiceConversation(
                conv = conv,
                knownVoiceSessionIds = com.example.gemini.data.live.VoiceSessionStore.sessionIds(),
                activeVoiceConvId = com.example.gemini.data.live.ChatContextBridge.activeVoiceConvId
            )
            if (isVoice) {
                ScreenFeed(msgs, loading)
            } else {
                val out = ChatTails.pick(conv?.id, conv?.agent, msgs, loading)
                val shownLoading = loading || ChatTails.awaitingAgent(conv?.id)
                ScreenFeed(out, shownLoading)
            }
        }.stateIn(viewModelScope, SharingStarted.Eagerly, ScreenFeed(agentMessages.value, agentLoading.value))

    /** Messages of the chat on screen (see [screenFeed]). */
    val messages: StateFlow<List<ChatMessage>> =
        screenFeed.map { it.messages }.stateIn(viewModelScope, SharingStarted.Eagerly, screenFeed.value.messages)

    /** The chat on screen is loading (see [screenFeed]). */
    val isLoadingConversation: StateFlow<Boolean> =
        screenFeed.map { it.loading }.stateIn(viewModelScope, SharingStarted.Eagerly, screenFeed.value.loading)

    /** The open chat [id] has older messages its agent did not load, or shows only its kept tail while loading. */
    fun hasOlderMessages(id: String): Boolean = id.isNotBlank() && (ChatTails.isShowing(id) || backendOf(openAgentOf(id)).hasOlderHistory(id))

    /** The open chat's agent holds older messages it can load now (not while still showing its kept tail). */
    fun hasOlderToLoad(id: String): Boolean = id.isNotBlank() && !ChatTails.isShowing(id) && backendOf(openAgentOf(id)).hasOlderHistory(id)

    /** Asks the open chat's agent for its older messages. */
    fun loadOlderMessages(id: String) {
        if (id.isNotBlank() && !ChatTails.isShowing(id)) backendOf(openAgentOf(id)).loadOlder()
    }

    /** The open chat [id] goes back to its newest part when its agent holds much more. */
    fun trimOpenChat(id: String) {
        if (id.isNotBlank() && store.currentConversation.value?.id == id) backendOf(openAgentOf(id)).trimToNewest()
    }

    private fun openAgentOf(id: String): AgentKind = store.currentConversation.value?.takeIf { it.id == id }?.agent ?: agentOf(id)

    private fun backendOf(agent: AgentKind?): com.example.gemini.data.agent.AgentChatBackend = when (agent) {
        AgentKind.CLAUDE -> claudeBackend
        AgentKind.OPENCODE -> openCodeBackend
        AgentKind.CODEX -> codexBackend
        AgentKind.API_KEY -> directApiBackend
        AgentKind.DSH -> dshBackend
        AgentKind.ZCODE -> zcodeBackend
        AgentKind.FREEBUFF, AgentKind.QWEN, AgentKind.KILO, AgentKind.GOOSE -> cliBackends[agent]!!
        else -> agyBackend
    }

    /** Project checkpoints of the open chat's messages, by message id (empty while checkpoints are off). */
    val messageCheckpoints: StateFlow<Map<String, com.example.gemini.data.checkpoint.CheckpointSummary>> =
        combine(store.currentConversation, messages, com.example.gemini.data.checkpoint.ProjectCheckpoints.byKey) { conv, msgs, byKey ->
            if (conv == null || byKey.isEmpty()) emptyMap()
            else {
                val backend = backendOf(conv.agent)
                buildMap {
                    for (m in msgs) {
                        if (m.role != MessageRole.USER) continue
                        val cp = backend.checkpointKey(m)?.let { byKey[it] } ?: continue
                        put(m.id, cp)
                    }
                }
            }
        }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    /** Other chats (any agent) still running in the project at [path]. */
    fun runningChatsInProject(path: String): Int {
        val open = store.currentConversation.value?.id
        return allConversations.value.count {
            it.id != open && (it.isRunning || it.notFullyIdle) && com.example.gemini.data.checkpoint.ProjectCheckpoints.pathOf(it.workspaceUri) == path
        }
    }

    init {
        viewModelScope.launch(Dispatchers.Default) {
            com.example.gemini.data.checkpoint.ProjectCheckpoints.refreshSettings()
            combine(
                store.currentConversation, messages,
                com.example.gemini.data.checkpoint.ProjectCheckpoints.settings,
                com.example.gemini.data.checkpoint.ProjectCheckpoints.changes
            ) { conv, msgs, settings, changes ->
                if (conv == null || conv.isCloud || settings?.isOn != true) null
                else {
                    val backend = backendOf(conv.agent)
                    Triple(conv.workspaceUri, msgs.mapNotNullTo(LinkedHashSet()) { m -> m.takeIf { it.role == MessageRole.USER }?.let { backend.checkpointKey(it) } }, changes)
                }
            }.distinctUntilChanged().collectLatest { req ->
                if (req == null) return@collectLatest
                delay(300)
                com.example.gemini.data.checkpoint.ProjectCheckpoints.warm(req.first)
                if (req.second.isNotEmpty()) com.example.gemini.data.checkpoint.ProjectCheckpoints.lookup(req.first, req.second)
            }
        }
    }

    private val _thinkingPreference = MutableStateFlow(com.example.gemini.domain.model.ThinkingPreference())
    val thinkingPreference: StateFlow<com.example.gemini.domain.model.ThinkingPreference> = _thinkingPreference.asStateFlow()

    private val _userEmail = store.userEmail
    val userEmail: StateFlow<String?> = _userEmail.asStateFlow()

    private val _projectId = MutableStateFlow("rising-fact-p41fc")
    val projectId: StateFlow<String> = _projectId.asStateFlow()

    private val _tier = MutableStateFlow("pro")
    val tier: StateFlow<String> = _tier.asStateFlow()

    private val _contextWindowLimit = MutableStateFlow(10)
    val contextWindowLimit: StateFlow<Int> = _contextWindowLimit.asStateFlow()

    private val _summaryModelIdPref = MutableStateFlow("always_ask")
    val summaryModelIdPref: StateFlow<String> = _summaryModelIdPref.asStateFlow()

    private val _isSummarizing = MutableStateFlow(false)
    val isSummarizing: StateFlow<Boolean> = _isSummarizing.asStateFlow()

    private val _summarizingModelName = MutableStateFlow("")
    val summarizingModelName: StateFlow<String> = _summarizingModelName.asStateFlow()

    private val _summaryError = MutableStateFlow<String?>(null)
    val summaryError: StateFlow<String?> = _summaryError.asStateFlow()

    private val _pendingQueuedUserMessage = MutableStateFlow<String?>(null)
    val pendingQueuedUserMessage: StateFlow<String?> = _pendingQueuedUserMessage.asStateFlow()

    private val _postponedThreshold = MutableStateFlow<Int?>(null)
    val postponedThreshold: StateFlow<Int?> = _postponedThreshold.asStateFlow()

    private val _attachments = store.attachments
    val attachments: StateFlow<List<com.example.gemini.domain.model.ChatAttachment>> = _attachments.asStateFlow()

    private val _isUploadingAttachment = MutableStateFlow(false)
    /** True while picked images are being prepared (shrunk); sending waits for it. */
    val isUploadingAttachment: StateFlow<Boolean> = _isUploadingAttachment.asStateFlow()

    /** Files being copied to the bridge machine: attachment id → 0..1, shown on their chips. Sending waits for them. */
    private val _attachmentProgress = MutableStateFlow<Map<String, Float>>(emptyMap())
    val attachmentProgress: StateFlow<Map<String, Float>> = _attachmentProgress.asStateFlow()
    private val uploadJobs = java.util.concurrent.ConcurrentHashMap<String, Job>()
    /** The copy folder made for each attachment picked here (deleted if the chip is removed before sending). */
    private val uploadFolders = java.util.concurrent.ConcurrentHashMap<String, String>()

    /**
     * Android's picker. An image becomes a shrunk copy the model sees directly; any other file is streamed (never read
     * into memory) to the bridge machine and the agent gets its path there.
     */
    fun addAttachmentsFromUris(uris: List<android.net.Uri>, context: android.content.Context) {
        if (uris.isEmpty()) return
        val appContext = context.applicationContext
        viewModelScope.launch {
            _isUploadingAttachment.value = true
            try {
                for (uri in uris) {
                    addFromUri(uri, appContext)
                }
            } finally {
                _isUploadingAttachment.value = false
            }
        }
    }

    fun addAttachmentFromUri(uri: android.net.Uri, context: android.content.Context) {
        addAttachmentsFromUris(listOf(uri), context)
    }

    private fun newAttachmentId() = "att_${System.currentTimeMillis()}_${(0..999).random()}"

    private fun tooLargeForCloud(fileName: String, size: Long): Boolean {
        if (size <= com.example.gemini.data.agent.agy.AgyCloud.MAX_FILE_BYTES || currentConversation.value?.isCloud != true) return false
        com.example.gemini.ui.components.AppToastHelper.showToast(
            "$fileName is too large: cloud agents take files up to 20 MB", com.example.gemini.ui.components.ChatToastType.ERROR
        )
        return true
    }

    private suspend fun addFromUri(uri: android.net.Uri, context: android.content.Context) {
        var fileName = "attachment_${System.currentTimeMillis()}"
        try {
            val contentResolver = context.contentResolver
            var fileSize = 0L
            withContext(Dispatchers.IO) {
                contentResolver.query(uri, null, null, null, null)?.use {
                    if (it.moveToFirst()) {
                        val nameIndex = it.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                        val sizeIndex = it.getColumnIndex(android.provider.OpenableColumns.SIZE)
                        if (nameIndex >= 0) fileName = it.getString(nameIndex) ?: fileName
                        if (sizeIndex >= 0 && !it.isNull(sizeIndex)) fileSize = it.getLong(sizeIndex)
                    }
                }
            }

            val ext = fileName.substringAfterLast('.', "").lowercase()
            val mimeType = contentResolver.getType(uri)
                ?: android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
                ?: "application/octet-stream"

            if (mimeType.startsWith("image/")) {
                val shrunk = withContext(Dispatchers.IO) { com.example.gemini.data.files.ImageShrinker.fromUri(context, uri, mimeType, fileSize) }
                if (shrunk != null) {
                    _attachments.value = _attachments.value + ChatAttachment(
                        id = newAttachmentId(),
                        name = com.example.gemini.data.files.ImageShrinker.nameFor(fileName, shrunk),
                        path = "",
                        isImage = true,
                        localUri = uri.toString(),
                        size = shrunk.bytes.size.toLong(),
                        mimeType = shrunk.mimeType,
                        base64 = android.util.Base64.encodeToString(shrunk.bytes, android.util.Base64.NO_WRAP)
                    )
                    return
                }
                // an image Android cannot decode (e.g. TIFF) goes to the agent as a file
            }
            if (tooLargeForCloud(fileName, fileSize)) return
            startCopy(uri, context, fileName, fileSize, mimeType)
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            Log.e("ChatViewModel", "Failed to add attachment from uri $uri: ${t.message}")
            com.example.gemini.ui.components.AppToastHelper.showToast(
                "Could not attach $fileName: ${t.message ?: t.javaClass.simpleName}",
                com.example.gemini.ui.components.ChatToastType.ERROR
            )
        }
    }

    /** Streams a picked file to [AttachedFiles.UPLOADS_DIR] on the bridge machine; its chip shows the progress. */
    private fun startCopy(uri: android.net.Uri, context: android.content.Context, fileName: String, fileSize: Long, mimeType: String) {
        val id = newAttachmentId()
        val folder = "${com.example.gemini.data.files.AttachedFiles.UPLOADS_DIR}/${UUID.randomUUID().toString().replace("-", "").take(16)}"
        val safeName = fileName.replace('/', '_').replace('\u0000', '_').trim().ifBlank { "attachment" }.take(200)
        _attachments.value = _attachments.value + ChatAttachment(
            id = id,
            name = fileName,
            path = "",
            localUri = uri.toString(),
            size = fileSize,
            mimeType = mimeType,
            reference = true
        )
        uploadFolders[id] = folder
        _attachmentProgress.update { it + (id to 0f) }
        val job = viewModelScope.launch {
            var sentTotal = 0L
            var lastPercent = -1
            val result = com.example.gemini.data.files.FileExplorerApi.upload(
                input = { context.contentResolver.openInputStream(uri) ?: throw java.io.IOException("the file cannot be read") },
                length = -1,
                targetPath = "$folder/$safeName"
            ) { sent ->
                sentTotal = sent
                if (fileSize > 0) {
                    val percent = (sent * 100 / fileSize).toInt().coerceIn(0, 100)
                    if (percent != lastPercent) {
                        lastPercent = percent
                        _attachmentProgress.update { m -> if (id in m) m + (id to percent / 100f) else m }
                    }
                }
            }
            val path = result.path
            if (result.ok && !path.isNullOrBlank()) {
                val size = if (fileSize > 0) fileSize else sentTotal
                _attachments.update { list -> list.map { if (it.id == id) it.copy(path = path, size = size) else it } }
            } else if (isActive) {
                _attachments.update { list -> list.filter { it.id != id } }
                uploadFolders.remove(id)?.let { com.example.gemini.data.files.FileExplorerApi.delete(listOf(it)) }
                com.example.gemini.ui.components.AppToastHelper.showToast(
                    "Could not copy $fileName to the agent's machine: ${result.error ?: "unknown error"}",
                    com.example.gemini.ui.components.ChatToastType.ERROR
                )
            }
        }
        uploadJobs[id] = job
        job.invokeOnCompletion {
            uploadJobs.remove(id)
            _attachmentProgress.update { it - id }
        }
    }

    /**
     * Files picked in the app's Files screen: they are already on the agent's machine, so nothing is copied and the
     * agent opens the originals. An image also goes to the model as a shrunk copy, so the model sees it right away.
     */
    fun addExplorerFiles(entries: List<com.example.gemini.data.files.ExplorerEntry>) {
        val files = entries.filter { !it.isDir }
        if (files.isEmpty()) return
        viewModelScope.launch {
            _isUploadingAttachment.value = true
            try {
                for (e in files) {
                    if (_attachments.value.any { it.reference && it.path == e.path }) continue
                    val mime = com.example.gemini.data.files.AttachedFiles.mimeOf(e.name)
                    var att = ChatAttachment(
                        id = newAttachmentId(),
                        name = e.name,
                        path = e.path,
                        size = e.size,
                        mimeType = mime,
                        url = com.example.gemini.data.files.FileExplorerApi.rawUrl(e.path),
                        reference = true
                    )
                    if (mime.startsWith("image/")) {
                        val shrunk = try {
                            shrinkBridgeImage(e, mime)
                        } catch (t: Throwable) {
                            if (t is kotlinx.coroutines.CancellationException) throw t
                            Log.w("ChatViewModel", "Could not prepare ${e.path} as an image: ${t.message}")
                            null
                        }
                        if (shrunk != null) {
                            att = att.copy(isImage = true, mimeType = shrunk.mimeType, base64 = android.util.Base64.encodeToString(shrunk.bytes, android.util.Base64.NO_WRAP))
                        }
                    }
                    // (an image goes to a cloud chat as its shrunk copy, any size)
                    if (att.base64.isNullOrBlank() && tooLargeForCloud(e.name, e.size)) continue
                    _attachments.value = _attachments.value + att
                }
            } finally {
                _isUploadingAttachment.value = false
            }
        }
    }

    /** The shrunk copy of an image on the bridge machine: read in place when this phone can, else downloaded (streamed) first. */
    private suspend fun shrinkBridgeImage(e: com.example.gemini.data.files.ExplorerEntry, mime: String): com.example.gemini.data.files.ImageShrinker.Shrunk? =
        withContext(Dispatchers.IO) {
            val api = com.example.gemini.data.files.FileExplorerApi
            if (api.isLocallyReadable(e.path)) return@withContext com.example.gemini.data.files.ImageShrinker.fromFile(java.io.File(e.path), mime)
            if (e.size > MAX_IMAGE_DOWNLOAD_BYTES) return@withContext null
            val dir = java.io.File(getApplication<Application>().cacheDir, "attach-images").apply { mkdirs() }
            val tmp = java.io.File(dir, UUID.randomUUID().toString())
            try {
                if (!api.download(e.path, tmp).ok) null else com.example.gemini.data.files.ImageShrinker.fromFile(tmp, mime)
            } finally {
                tmp.delete()
            }
        }

    /** Editing a sent message puts its files back as chips. */
    private fun restoreAttachedFiles(raw: String) {
        val refs = com.example.gemini.data.files.AttachedFiles.parse(raw)
        if (refs.isEmpty()) return
        addExplorerFiles(refs.map { com.example.gemini.data.files.ExplorerEntry(name = it.path.trimEnd('/').substringAfterLast('/'), path = it.path, isDir = false, size = it.size) })
    }

    /** The text of a sent message as the user typed it (no hidden instructions, no file list). */
    private fun editableText(raw: String): String =
        PromptExpansion.collapse(com.example.gemini.data.files.AttachedFiles.extract(raw, "edit").first)

    fun addProjectFileAttachment(filePath: String, fileName: String) {
        viewModelScope.launch {
            val file = java.io.File(filePath)
            val ext = fileName.substringAfterLast('.', "").lowercase()
            val mimeType = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
            val isImg = mimeType.startsWith("image/")
            val isAud = mimeType.startsWith("audio/")
            val b64 = if (file.exists()) {
                android.util.Base64.encodeToString(file.readBytes(), android.util.Base64.NO_WRAP)
            } else ""

            val att = com.example.gemini.domain.model.ChatAttachment(
                id = "att_${System.currentTimeMillis()}_${(0..999).random()}",
                name = fileName,
                path = filePath,
                isImage = isImg,
                isAudio = isAud,
                size = file.length(),
                mimeType = mimeType,
                base64 = b64.ifBlank { null }
            )
            _attachments.value = _attachments.value + att
        }
    }

    fun removeAttachment(attachmentId: String) {
        val target = _attachments.value.find { it.id == attachmentId }
        _attachments.value = _attachments.value.filter { it.id != attachmentId }
        if (target != null) discardAttachment(target)
    }

    fun clearAttachments() {
        val atts = _attachments.value
        _attachments.value = emptyList()
        atts.forEach { discardAttachment(it) }
    }

    /**
     * An attachment removed before it was sent: its copy stops and what the app made for it is deleted. A file the user
     * picked in Files is their own and is never touched.
     */
    private fun discardAttachment(target: ChatAttachment) {
        val job = uploadJobs.remove(target.id)
        job?.cancel()
        if (target.reference) {
            val folder = uploadFolders.remove(target.id) ?: return
            val delete: () -> Unit = { viewModelScope.launch(Dispatchers.IO) { com.example.gemini.data.files.FileExplorerApi.delete(listOf(folder)) } }
            // a running copy is removed once it has stopped (the bridge drops the partial file itself)
            if (job != null) job.invokeOnCompletion { delete() } else delete()
            return
        }
        if (target.path.isNotBlank() && !target.path.startsWith("content://") && !target.path.startsWith("/data/")) {
            viewModelScope.launch(Dispatchers.IO) {
                agyHubClient.deleteMediaArtifact(target.path)
            }
        }
    }

    private val _isDevModeEnabled = MutableStateFlow(false)
    val isDevModeEnabled: StateFlow<Boolean> = _isDevModeEnabled.asStateFlow()

    private val _terminatedToolDialog = store.terminatedToolDialog
    val terminatedToolDialog: StateFlow<Pair<com.example.gemini.domain.model.ToolCall, String>?> = _terminatedToolDialog.asStateFlow()

    fun dismissTerminatedToolDialog() {
        _terminatedToolDialog.value = null
    }

    fun setDevModeEnabled(enabled: Boolean) {
        viewModelScope.launch {
            authPrefs.setDevModeEnabled(enabled)
        }
    }

    fun updateCustomSystemPrompt(prompt: String?) {
        val conv = _currentConversation.value ?: return
        val updated = conv.copy(customSystemPrompt = if (prompt.isNullOrBlank()) null else prompt.trim())
        _currentConversation.value = updated
        _conversations.value = _conversations.value.map { if (it.id == updated.id) updated else it }
    }

    val chatFontScale = authPrefs.chatFontScale
    val themeMode: StateFlow<String> = authPrefs.themeMode
        .stateIn(viewModelScope, SharingStarted.Eagerly, authPreferences.getThemeModeSync())
    val agyHubUrl = authPrefs.agyHubUrl
    val agyBridgeHttpUrl = authPrefs.agyBridgeHttpUrl
    val terminalFontSize = authPrefs.terminalFontSize
    val terminalCursorStyle = authPrefs.terminalCursorStyle
    val terminalBufferSize = authPrefs.terminalBufferSize
    val terminalTheme = authPrefs.terminalTheme

    val useSshTerminal = authPrefs.useSshTerminal
    val termuxSshHost = authPrefs.termuxSshHost
    val termuxSshPort = authPrefs.termuxSshPort
    val termuxSshUser = authPrefs.termuxSshUser
    val termuxSshPass = authPrefs.termuxSshPass
    val isLocalToolsEnabled = authPrefs.isLocalToolsEnabled
    val isLocalToolsInstalled = authPrefs.isLocalToolsInstalled

    val commandAutoExecutionPolicy = authPrefs.commandAutoExecutionPolicy
    val commandSandboxEnabled = authPrefs.commandSandboxEnabled
    val requireApprovalForFileEdits = authPrefs.requireApprovalForFileEdits
    val defaultApprovalScope = authPrefs.defaultApprovalScope
    val groupChatsByWorkspace: StateFlow<Boolean> = authPrefs.groupChatsByWorkspace
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    /** Fold runs of agent steps into pills: see [com.example.gemini.ui.chat.StepGroups]. */
    val groupAgentSteps: StateFlow<Boolean> = authPrefs.groupAgentSteps
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), authPrefs.getGroupAgentStepsSync())

    fun setGroupAgentSteps(enabled: Boolean) {
        viewModelScope.launch { authPrefs.saveGroupAgentSteps(enabled) }
    }

    /** How many steps in a row fold into a pill (Group Agent Steps -> Fold after). */
    val groupStepsMin: StateFlow<Int> = authPrefs.groupStepsMin
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), authPrefs.getGroupStepsMinSync())

    fun setGroupStepsMin(steps: Int) {
        viewModelScope.launch { authPrefs.saveGroupStepsMin(steps) }
    }

    val showMessageStats: StateFlow<Boolean> = authPrefs.showMessageStats
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), authPrefs.getShowMessageStatsSync())

    fun setShowMessageStats(show: Boolean) {
        viewModelScope.launch { authPrefs.saveShowMessageStats(show) }
    }

    val isFloatingBubbleEnabled: StateFlow<Boolean> = authPrefs.isFloatingBubbleEnabled
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), authPrefs.getFloatingBubbleEnabledSync())

    val autoShowFloatingBubbleOnMinimize: StateFlow<Boolean> = authPrefs.autoShowFloatingBubbleOnMinimize
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), authPrefs.getAutoShowFloatingBubbleOnMinimizeSync())

    val isFloatingSwitcherEnabled: StateFlow<Boolean> = authPrefs.isFloatingSwitcherEnabled
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), authPrefs.getFloatingSwitcherEnabledSync())

    val floatingSwitcherOrientation: StateFlow<String> = authPrefs.floatingSwitcherOrientation
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), authPrefs.getFloatingSwitcherOrientationSync())

    val floatingSwitcherItems: StateFlow<List<String>> = authPrefs.floatingSwitcherItems
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), authPrefs.getFloatingSwitcherItemsSync())

    val chatHeaderItems: StateFlow<List<String>> = authPrefs.chatHeaderItems
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), authPrefs.getChatHeaderItemsSync())

    val floatingSwitcherAutoCollapseSec: StateFlow<Int> = authPrefs.floatingSwitcherAutoCollapseSec
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), authPrefs.getFloatingSwitcherAutoCollapseSecSync())

    val floatingSwitcherPosX: StateFlow<Float> = authPrefs.floatingSwitcherPosX
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), authPrefs.getFloatingSwitcherPositionSync().first)

    val floatingSwitcherPosY: StateFlow<Float> = authPrefs.floatingSwitcherPosY
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), authPrefs.getFloatingSwitcherPositionSync().second)

    fun setFloatingSwitcherEnabled(enabled: Boolean) {
        viewModelScope.launch {
            authPrefs.saveFloatingSwitcherEnabled(enabled)
        }
    }

    fun setFloatingSwitcherOrientation(orientation: String) {
        viewModelScope.launch {
            authPrefs.saveFloatingSwitcherOrientation(orientation)
        }
    }

    fun setFloatingSwitcherItems(items: List<String>) {
        viewModelScope.launch {
            authPrefs.saveFloatingSwitcherItems(items)
        }
    }

    fun setChatHeaderItems(items: List<String>) {
        viewModelScope.launch {
            authPrefs.saveChatHeaderItems(items)
        }
    }

    fun setFloatingSwitcherAutoCollapseSec(sec: Int) {
        viewModelScope.launch {
            authPrefs.saveFloatingSwitcherAutoCollapseSec(sec)
        }
    }

    private var saveFloatingSwitcherJob: kotlinx.coroutines.Job? = null

    fun saveFloatingSwitcherPosition(x: Float, y: Float) {
        saveFloatingSwitcherJob?.cancel()
        saveFloatingSwitcherJob = viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            kotlinx.coroutines.delay(250)
            authPrefs.saveFloatingSwitcherPosition(x, y)
        }
    }

    fun resetFloatingSwitcherPosition() {
        saveFloatingSwitcherJob?.cancel()
        viewModelScope.launch {
            authPrefs.saveFloatingSwitcherPosition(0.95f, 0.50f)
        }
    }

    fun setGroupChatsByWorkspace(enabled: Boolean) {
        viewModelScope.launch {
            authPrefs.saveGroupChatsByWorkspace(enabled)
        }
    }

    fun setFloatingBubbleEnabled(enabled: Boolean) {
        viewModelScope.launch {
            authPrefs.saveFloatingBubbleEnabled(enabled)
        }
    }

    fun setAutoShowFloatingBubbleOnMinimize(enabled: Boolean) {
        viewModelScope.launch {
            authPrefs.saveAutoShowFloatingBubbleOnMinimize(enabled)
        }
    }

    val isFloatingDiagnosticsEnabled: StateFlow<Boolean> = authPrefs.isFloatingDiagnosticsEnabled
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), authPrefs.getFloatingDiagnosticsEnabledSync())

    fun setFloatingDiagnosticsEnabled(enabled: Boolean) {
        viewModelScope.launch {
            authPrefs.saveFloatingDiagnosticsEnabled(enabled)
        }
    }

    val isNetworkInspectorEnabled: StateFlow<Boolean> = authPrefs.isNetworkInspectorEnabled
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), authPrefs.getNetworkInspectorEnabledSync())

    fun setNetworkInspectorEnabled(enabled: Boolean) {
        viewModelScope.launch {
            authPrefs.saveNetworkInspectorEnabled(enabled)
        }
    }

    val isFloatingNetworkInspectorEnabled: StateFlow<Boolean> = authPrefs.isFloatingNetworkInspectorEnabled
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), authPrefs.getFloatingNetworkInspectorEnabledSync())

    fun setFloatingNetworkInspectorEnabled(enabled: Boolean) {
        viewModelScope.launch {
            authPrefs.saveFloatingNetworkInspectorEnabled(enabled)
        }
    }


    fun setRequireApprovalForFileEdits(enabled: Boolean) {
        viewModelScope.launch {
            authPrefs.setRequireApprovalForFileEdits(enabled)
        }
    }

    fun setDefaultApprovalScope(scope: String) {
        viewModelScope.launch {
            authPrefs.setDefaultApprovalScope(scope)
        }
    }

    fun setThemeMode(mode: String) {
        viewModelScope.launch {
            authPrefs.saveThemeMode(mode)
        }
    }

    /** Remote hub sign-in: hands the pasted localhost redirect address to the server (see AgyBridgeService.forwardLoginCallback). */
    fun forwardLoginCallback(url: String, onResult: (Result<String>) -> Unit) {
        viewModelScope.launch {
            val result = com.example.gemini.data.remote.AgyBridgeService.instance.forwardLoginCallback(url)
            if (result.isSuccess) agyBackend.onLoginCallbackForwarded()
            onResult(result)
        }
    }

    fun saveServerUrls(hubUrl: String, bridgeUrl: String) {
        viewModelScope.launch {
            if (hubUrl.isNotBlank()) {
                authPrefs.saveAgyHubUrl(hubUrl.trim())
                agyHubClient.clearCsrfToken()
            }
            if (bridgeUrl.isNotBlank()) {
                authPrefs.saveAgyBridgeHttpUrl(bridgeUrl.trim())
            }
        }
    }

    fun saveTerminalPreferences(fontSize: Int, cursorStyle: String, bufferSize: Int, theme: String) {
        viewModelScope.launch {
            authPrefs.saveTerminalPreferences(fontSize, cursorStyle, bufferSize, theme)
        }
    }

    fun setUseSshTerminal(enabled: Boolean) {
        viewModelScope.launch {
            authPrefs.setUseSshTerminal(enabled)
            if (enabled) {
                authPrefs.setTerminalToolEnabled(true)
            }
        }
    }

    fun saveSshSettings(host: String, port: Int, user: String, pass: String) {
        viewModelScope.launch {
            authPrefs.saveSshSettings(host, port, user, pass)
        }
    }

    fun setLocalToolsEnabled(enabled: Boolean) {
        viewModelScope.launch {
            authPrefs.setLocalToolsEnabled(enabled)
            if (enabled) {
                authPrefs.setTerminalToolEnabled(true)
            }
        }
    }

    fun setChatFontScale(scale: Float) {
        viewModelScope.launch {
            authPrefs.saveChatFontScale(scale)
        }
    }

    /** Settings → Appearance → App text size; the caller restarts the activity right after (AppFontScale.restart). */
    fun setAppFontScale(scale: Float) {
        val v = scale.coerceIn(com.example.gemini.theme.AppFontScale.MIN, com.example.gemini.theme.AppFontScale.MAX)
        authPrefs.saveAppFontScaleSync(v)
        viewModelScope.launch {
            authPrefs.saveAppFontScale(v)
        }
    }

    fun setContextWindowLimit(limit: Int) {
        viewModelScope.launch {
            authPrefs.setContextWindowLimit(limit)
        }
    }

    fun setSummaryModelId(modelId: String) {
        viewModelScope.launch {
            authPrefs.setSummaryModelId(modelId)
        }
    }

    fun postponeSummarization(extraCount: Int) {
        val currentCount = _messages.value.size
        _postponedThreshold.value = currentCount + extraCount
    }

    fun updateSummaryMessage(messageId: String, newSummary: String) {
        val conv = _currentConversation.value ?: return
        val updated = _messages.value.map {
            if (it.id == messageId) it.copy(content = newSummary) else it
        }
        _messages.value = updated
        val lastSummary = updated.filter { it.role == MessageRole.SUMMARY }.lastOrNull()?.content
        val updatedConv = conv.copy(summary = lastSummary)
        _currentConversation.value = updatedConv
        _conversations.value = _conversations.value.map { if (it.id == updatedConv.id) updatedConv else it }
    }

    fun deleteSummaryMessage(messageId: String) {
        val conv = _currentConversation.value ?: return
        val updated = _messages.value.filterNot { it.id == messageId }
        _messages.value = updated
        val lastSummary = updated.filter { it.role == MessageRole.SUMMARY }.lastOrNull()?.content
        val updatedConv = conv.copy(summary = lastSummary)
        _currentConversation.value = updatedConv
        _postponedThreshold.value = null
        _conversations.value = _conversations.value.map { if (it.id == updatedConv.id) updatedConv else it }
    }

    fun updateSummary(newSummary: String) {
        val latestSummaryMsg = _messages.value.filter { it.role == MessageRole.SUMMARY }.lastOrNull()
        if (latestSummaryMsg != null) {
            updateSummaryMessage(latestSummaryMsg.id, newSummary)
        } else {
            val conv = _currentConversation.value ?: return
            val updated = conv.copy(summary = if (newSummary.isBlank()) null else newSummary)
            _currentConversation.value = updated
            _conversations.value = _conversations.value.map { if (it.id == updated.id) updated else it }
        }
    }

    fun deleteSummary() {
        val latestSummaryMsg = _messages.value.filter { it.role == MessageRole.SUMMARY }.lastOrNull()
        if (latestSummaryMsg != null) {
            deleteSummaryMessage(latestSummaryMsg.id)
        } else {
            val conv = _currentConversation.value ?: return
            val updated = conv.copy(summary = null)
            _currentConversation.value = updated
            _postponedThreshold.value = null
            _conversations.value = _conversations.value.map { if (it.id == updated.id) updated else it }
        }
    }

    fun setThinkingPreference(pref: com.example.gemini.domain.model.ThinkingPreference) {
        _thinkingPreference.value = pref
        directApiBackend.thinkingPreference = pref
    }


    private val _isNetworkConnectedState = MutableStateFlow(isNetworkConnected().also {
        com.example.gemini.domain.chat.NetworkErrorPolicy.setOnline(it)
    })
    val isNetworkConnectedState: StateFlow<Boolean> = _isNetworkConnectedState.asStateFlow()

    private fun handleNetworkStateChanged(online: Boolean) {
        val wasOnline = _isNetworkConnectedState.value
        _isNetworkConnectedState.value = online
        com.example.gemini.domain.chat.NetworkErrorPolicy.setOnline(online)
        if (online && !wasOnline) {
            listOf(agyBackend, claudeBackend, openCodeBackend, codexBackend, directApiBackend, dshBackend, zcodeBackend, freebuffBackend, qwenBackend, kiloBackend, gooseBackend)
                .forEach { it.clearTransientNetworkError() }
        }
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            handleNetworkStateChanged(true)
        }
        override fun onLost(network: Network) {
            handleNetworkStateChanged(isNetworkConnected())
        }
        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            val hasInternet = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            handleNetworkStateChanged(hasInternet)
        }
    }

    fun isNetworkConnected(): Boolean {
        return try {
            val cm = getApplication<Application>().getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val net = cm?.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        } catch (e: Exception) {
            android.util.Log.e("ChatViewModel", "Error checking network connectivity: ${e.message}", e)
            false
        }
    }

    private val _conversationError = store.conversationError
    private val _rawConversationError: StateFlow<String?> = byAgent(_conversationError, claudeBackend.conversationError, openCodeBackend.conversationError, codexBackend.conversationError, directApiBackend.conversationError, dshBackend.conversationError, zcodeBackend.conversationError, freebuffBackend.conversationError, qwenBackend.conversationError, kiloBackend.conversationError, gooseBackend.conversationError)
    val conversationError: StateFlow<String?> = kotlinx.coroutines.flow.combine(
        _rawConversationError,
        _isNetworkConnectedState
    ) { err, online ->
        when {
            err.isNullOrBlank() -> null
            com.example.gemini.domain.chat.NetworkErrorPolicy.isTransientNetworkError(message = err, currentlyOnline = online) ->
                if (online) null else "Connection lost"
            else -> err
        }
    }.stateIn(viewModelScope, kotlinx.coroutines.flow.SharingStarted.Eagerly, null)


    private val _conversationDrafts = mutableMapOf<String, androidx.compose.ui.text.input.TextFieldValue>()

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _isSearchingConversations = MutableStateFlow(false)
    val isSearchingConversations: StateFlow<Boolean> = _isSearchingConversations.asStateFlow()

    init {
        ChatTails.init(application)
        com.example.gemini.domain.model.ToolDetailRequests.handler = { tc -> backendOf(store.currentConversation.value?.agent).requestToolDetail(tc) }
        try {
            com.example.gemini.data.live.VoiceSessionStore.init(getApplication())
        } catch (_: Exception) {}
        try {
            val cm = getApplication<Application>().getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            cm?.registerDefaultNetworkCallback(networkCallback)
        } catch (e: Exception) {
            android.util.Log.w("ChatViewModel", "Could not register network callback: ${e.message}")
        }

        agyBackend.start()
        com.example.gemini.data.memory.MemorySync.start(this)
        if (isClaudeEnabled) claudeBackend.start()
        if (isOpenCodeEnabled) openCodeBackend.start()
        if (isCodexEnabled) codexBackend.start()
        if (isDirectApiEnabled) directApiBackend.start()
        if (isDshEnabled) dshBackend.start()
        if (isZcodeEnabled) zcodeBackend.start()
        cliBackends.forEach { (k, b) -> if (k in enabledAgents.value) b.start() }
        viewModelScope.launch(Dispatchers.IO) {
            val app = getApplication<Application>()
            com.example.gemini.data.agent.AgentPreferences.clearRemovedAgents(app)
            val filesDir = app.filesDir
            listOf(
                "search_chat.json",
                "aistudio_chat.json",
                "datastore/search_prefs.preferences_pb",
                "datastore/search_prefs.preferences_pb.bak",
                "datastore/search_prefs.preferences_pb.tmp",
                "datastore/aistudio_prefs.preferences_pb",
                "datastore/aistudio_prefs.preferences_pb.bak",
                "datastore/aistudio_prefs.preferences_pb.tmp"
            ).forEach { rel ->
                runCatching { java.io.File(filesDir, rel).delete() }
            }
            listOf("chat_tails/search", "chat_tails/ai_studio").forEach { rel ->
                runCatching { java.io.File(filesDir, rel).deleteRecursively() }
            }
            ChatTails.forget("search-main")
            ChatTails.forget("aistudio-main")
        }
        // the first chat follows the new-chat agent (Antigravity's own start-up chat only fills in when it is AGY)
        if ((isClaudeEnabled || isOpenCodeEnabled || isCodexEnabled || isDirectApiEnabled || isDshEnabled || isZcodeEnabled) && (newChatAgent.value != AgentKind.AGY || AgentKind.AGY !in enabledAgents.value)) startNewChat()
        claudeAccount.onAccountChanged = {
            claudeBackend.resetAccountCaches()
            viewModelScope.launch { claudeBackend.refreshSessions() }
        }
        claudeBackend.onTurnFinished = { claudeAccount.refreshUsage(force = false) }
        claudeAccount.onFreshUsage = { claudeBackend.dropLiveRateLimits() }
        claudeConfig.onSettingsChanged = {
            claudeBackend.refreshInfo(force = true)
            claudeBackend.loadChatDefaults()
        }
        claudeConfig.onPluginsChanged = { claudeBackend.refreshInfo(force = true) }
        viewModelScope.launch {
            com.example.gemini.data.skills.AgentSkillsClient.changes.collect { agent ->
                when (agent) {
                    AgentKind.CLAUDE -> {
                        claudeBackend.refreshInfo(force = true)
                        claudeConfig.loadSettings()
                    }
                    AgentKind.CODEX -> codexBackend.refreshSkills()
                    AgentKind.AGY -> {
                        val active = store.currentConversation.value
                        val isVoice = com.example.gemini.domain.model.SessionClassification.isVoiceConversation(
                            conv = active,
                            knownVoiceSessionIds = com.example.gemini.data.live.VoiceSessionStore.sessionIds(),
                            activeVoiceConvId = com.example.gemini.data.live.ChatContextBridge.activeVoiceConvId
                        )
                        if (!isVoice) com.example.gemini.data.remote.SlashCommandsCache.refresh()
                    }
                    AgentKind.OPENCODE -> openCodeBackend.refreshSlashCommands()
                    AgentKind.API_KEY -> {}
                    AgentKind.DSH -> dshBackend.refreshSkills()
                    AgentKind.ZCODE -> zcodeBackend.refreshSkills()
                    AgentKind.FREEBUFF, AgentKind.QWEN, AgentKind.KILO, AgentKind.GOOSE -> {}
                }
            }
        }
        claudeConfig.onCliChanged = {
            claudeAccount.refreshStatus()
            claudeBackend.refreshInfo(force = true)
        }
        if (isClaudeEnabled) claudeAccount.refreshStatus()
        // Claude goes through the same bridge as AGY: follow the bridge coming and going
        viewModelScope.launch {
            var wasOnline: Boolean? = null
            systemConnectionState.map { it.isBridgeOnline }.distinctUntilChanged().collect { online ->
                if (isOpenCodeEnabled && online && wasOnline == false) openCodeBackend.retryConnections()
                if (isCodexEnabled && online && wasOnline == false) codexBackend.retryConnections()
                if (isDshEnabled && online && wasOnline == false) dshBackend.retryConnections()
                if (isZcodeEnabled && online && wasOnline == false) zcodeBackend.retryConnections()
                if (online && wasOnline == false) cliBackends.forEach { (k, b) -> if (k in enabledAgents.value) b.retryConnections() }
                if (isClaudeEnabled) {
                    if (online && wasOnline == false) {
                        claudeAccount.refreshStatus()
                        claudeBackend.retryConnections()
                    }
                    if (!online && wasOnline == true) claudeAccount.onBridgeOffline()
                }
                wasOnline = online
            }
        }
        // a chat hit "not logged in": the cached status is stale
        viewModelScope.launch {
            claudeBackend.needsLogin.filter { it }.collect { claudeAccount.refreshStatus() }
        }
        // models and slash commands could not load before Claude was reachable and signed in
        viewModelScope.launch {
            claudeAccount.state.map { it == com.example.gemini.data.agent.claude.ClaudeStatus.READY }.distinctUntilChanged().filter { it }
                .collect { claudeBackend.refreshInfo(force = false) }
        }

        viewModelScope.launch {
            authPrefs.userEmail.collect { _userEmail.value = it }
        }

        viewModelScope.launch {
            authPrefs.projectId.collect { it?.let { p -> _projectId.value = p } }
        }

        viewModelScope.launch {
            authPrefs.subscriptionTier.collect { it?.let { t -> _tier.value = t } }
        }

        viewModelScope.launch {
            authPrefs.contextWindowLimit.collect { _contextWindowLimit.value = it }
        }

        viewModelScope.launch {
            authPrefs.summaryModelId.collect { _summaryModelIdPref.value = it }
        }

        viewModelScope.launch {
            authPrefs.isDevModeEnabled.collect { _isDevModeEnabled.value = it }
        }

    }

    fun getDraft(conversationId: String): androidx.compose.ui.text.input.TextFieldValue {
        return _conversationDrafts[conversationId] ?: androidx.compose.ui.text.input.TextFieldValue("")
    }

    fun setDraft(conversationId: String, value: androidx.compose.ui.text.input.TextFieldValue) {
        if (value.text.isEmpty()) {
            _conversationDrafts.remove(conversationId)
        } else {
            _conversationDrafts[conversationId] = value
        }
    }

    fun clearDraft(conversationId: String) {
        _conversationDrafts.remove(conversationId)
    }

    fun searchConversations(query: String) {
        _searchQuery.value = query
    }

    fun addAttachment(attachment: ChatAttachment) {
        _attachments.value = _attachments.value + attachment
    }


    fun login() {
        loginToAgyHub()
    }

    fun logout() {
        logoutFromAgyHub()
        viewModelScope.launch {
            authPrefs.clearAuth()
        }
        _userEmail.value = null
        _projectId.value = "rising-fact-p41fc"
        _tier.value = "pro"
        agyBackend.resetQuotaState()
    }


    private var sharedConversationLoadJob: Job? = null

    fun loadSharedConversationFromUri(context: Context, uri: Uri, name: String? = null) {
        sharedConversationLoadJob?.cancel()
        _isSharedConversationLoading.value = true
        sharedConversationLoadJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                if (bytes != null && bytes.isNotEmpty()) {
                    val shownTitle = sharedArchiveTitle(bytes) ?: name ?: "chat"
                    val notImported = suspend {
                        withContext(Dispatchers.Main) {
                            com.example.gemini.ui.components.AppToastHelper.showToast("The chat was not imported.", com.example.gemini.ui.components.ChatToastType.INFO)
                        }
                    }
                    if (!com.example.gemini.data.security.UserConfirm.ask(
                            context,
                            "Import this chat?",
                            "“$shownTitle” was opened in Aura AI from another app. A chat can hold instructions that an agent follows when you continue it: import only chats you trust.",
                            "Import"
                        )
                    ) {
                        notImported()
                        return@launch
                    }
                    // The restore is done by the local server (bridge) alone, but at app launch it may not be up yet:
                    // retry while it is unreachable. An HTTP answer (e.g. not an archive) is final.
                    var restoreRes = agyBridgeService.restoreConversationArchive(bytes)
                    val giveUpAt = System.currentTimeMillis() + 60_000
                    var told = false
                    while (restoreRes.isFailure && restoreRes.exceptionOrNull()?.message?.startsWith("HTTP ") != true &&
                        System.currentTimeMillis() < giveUpAt && isActive
                    ) {
                        if (!told) {
                            told = true
                            withContext(Dispatchers.Main) {
                                com.example.gemini.ui.components.AppToastHelper.showToast("Waiting for the local server to restore the chat…", com.example.gemini.ui.components.ChatToastType.INFO)
                            }
                        }
                        delay(1_500)
                        restoreRes = agyBridgeService.restoreConversationArchive(bytes)
                    }
                    // the chat is here already: replace it only when the user says so
                    if (restoreRes.exceptionOrNull()?.message?.startsWith("HTTP 409") == true) {
                        if (!com.example.gemini.data.security.UserConfirm.ask(
                                context,
                                "Replace the existing chat?",
                                "This chat (“$shownTitle”) is already in Aura AI. Replace it with the imported copy? The current one is lost.",
                                "Replace"
                            )
                        ) {
                            notImported()
                            return@launch
                        }
                        restoreRes = agyBridgeService.restoreConversationArchive(bytes, replace = true)
                    }
                    if (restoreRes.isSuccess) {
                        val restored = restoreRes.getOrThrow()
                        if (!isActive) return@launch
                        val newConv = com.example.gemini.domain.model.Conversation(
                            id = restored.id,
                            title = restored.title,
                            updatedAt = System.currentTimeMillis(),
                            createdAt = System.currentTimeMillis(),
                            stepCount = restored.stepsCount
                        )
                        _conversations.value = listOf(newConv) + _conversations.value.filter { it.id != restored.id }
                        val hubReady = systemConnectionState.value.isReady
                        withContext(Dispatchers.Main) {
                            com.example.gemini.ui.components.AppToastHelper.showToast(
                                if (hubReady) "Chat restored: ${restored.title}"
                                else "Chat restored: ${restored.title}. It opens once Antigravity has started.",
                                com.example.gemini.ui.components.ChatToastType.SUCCESS
                            )
                        }
                        _isSharedConversationLoading.value = false
                        openRestoredWhenAgyReady(restored.id)
                        return@launch
                    }

                    val parsed = com.example.gemini.ui.components.ConversationShareHelper.parseSharedConversation(bytes.inputStream())
                    if (!isActive) return@launch
                    _sharedConversationPreview.value = parsed
                    withContext(Dispatchers.Main) {
                        com.example.gemini.ui.components.AppToastHelper.showToast("Loaded shared chat: ${parsed.title}", com.example.gemini.ui.components.ChatToastType.SUCCESS)
                    }
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) return@launch
                Log.e("ChatViewModel", "Failed to load shared conversation from uri $uri: ${e.message}", e)
                withContext(Dispatchers.Main) {
                    com.example.gemini.ui.components.AppToastHelper.showToast("Failed to load shared chat file", com.example.gemini.ui.components.ChatToastType.ERROR)
                }
            } finally {
                _isSharedConversationLoading.value = false
            }
        }
    }

    private fun sharedArchiveTitle(bytes: ByteArray): String? = runCatching {
        java.util.zip.ZipInputStream(bytes.inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.name == "manifest.json") {
                    return@runCatching org.json.JSONObject(zip.readBytes().toString(Charsets.UTF_8)).optString("title").trim().take(80).ifBlank { null }
                }
            }
            null
        }
    }.getOrNull()

    /**
     * A restored Antigravity chat can only be shown once the hub is up (its steps come from the hub): open it then.
     * Not if the user opened another existing chat meanwhile (it stays in the list).
     */
    private suspend fun openRestoredWhenAgyReady(id: String) {
        val before = store.currentConversation.value?.id
        val ready = withTimeoutOrNull(180_000) { systemConnectionState.first { it.isReady } } != null
        if (!ready) {
            withContext(Dispatchers.Main) {
                com.example.gemini.ui.components.AppToastHelper.showToast("Antigravity has not started yet: the restored chat is in the chat list.", com.example.gemini.ui.components.ChatToastType.INFO)
            }
            return
        }
        val now = store.currentConversation.value
        val userMovedOn = now != null && now.id != before && now.title != "New Chat"
        if (userMovedOn) return
        withContext(Dispatchers.Main) { selectConversation(id) }
    }

    fun cancelSharedConversationLoading() {
        sharedConversationLoadJob?.cancel()
        sharedConversationLoadJob = null
        _isSharedConversationLoading.value = false
        _sharedConversationPreview.value = null
    }

    fun dismissSharedConversation() {
        _sharedConversationPreview.value = null
    }

    fun dismissIncomingMarkdownPreview() {
        _incomingMarkdownPreview.value = null
    }

    fun loadMarkdownFromUri(context: Context, uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                var fileName: String? = null
                if (uri.scheme == "content") {
                    try {
                        context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                            if (cursor.moveToFirst()) {
                                val nameIdx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                                if (nameIdx != -1) {
                                    fileName = cursor.getString(nameIdx)
                                }
                            }
                        }
                    } catch (_: Exception) {}
                }
                val resolvedName = fileName ?: uri.lastPathSegment?.substringAfterLast('/') ?: "document.md"
                val content = context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
                _incomingMarkdownPreview.value = resolvedName to content
                withContext(Dispatchers.Main) {
                    com.example.gemini.ui.components.AppToastHelper.showToast("Opened $resolvedName", com.example.gemini.ui.components.ChatToastType.SUCCESS)
                }
            } catch (e: Exception) {
                Log.e("ChatViewModel", "Failed to load markdown from URI $uri: ${e.message}", e)
                withContext(Dispatchers.Main) {
                    com.example.gemini.ui.components.AppToastHelper.showToast("Failed to load markdown file", com.example.gemini.ui.components.ChatToastType.ERROR)
                }
            }
        }
    }

    fun openFileInIdeDirectly(context: Context, uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                var fileName: String? = null
                if (uri.scheme == "content") {
                    try {
                        context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                            if (cursor.moveToFirst()) {
                                val nameIdx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                                if (nameIdx != -1) {
                                    fileName = cursor.getString(nameIdx)
                                }
                            }
                        }
                    } catch (_: Exception) {}
                }
                val resolvedName = fileName ?: uri.lastPathSegment?.substringAfterLast('/') ?: "file.txt"
                val resolvedPath = if (uri.scheme == "file") uri.path ?: resolvedName else uri.toString()
                val content = context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""

                com.example.gemini.data.daemon.TermuxDaemonManager.openOrSelectTab(
                    path = resolvedPath,
                    name = resolvedName,
                    content = content,
                    isExternal = true
                )
                requestViewMode("IDE")
                withContext(Dispatchers.Main) {
                    com.example.gemini.ui.components.AppToastHelper.showToast("Opened $resolvedName in IDE", com.example.gemini.ui.components.ChatToastType.SUCCESS)
                }
            } catch (e: Exception) {
                Log.e("ChatViewModel", "Failed to open file in IDE from URI $uri: ${e.message}", e)
                withContext(Dispatchers.Main) {
                    com.example.gemini.ui.components.AppToastHelper.showToast("Failed to open file in IDE", com.example.gemini.ui.components.ChatToastType.ERROR)
                }
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        try {
            val cm = getApplication<Application>().getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            cm?.unregisterNetworkCallback(networkCallback)
        } catch (_: Exception) {}
        agyBackend.dispose()
    }

    private companion object {
        /** An image picked in Files on a remote bridge is downloaded to be shrunk only up to this size (else: path only). */
        const val MAX_IMAGE_DOWNLOAD_BYTES = 50L * 1024 * 1024
    }
}

private data class ExecutedToolResult(
    val output: String,
    val exitCode: Int,
    val durationMs: Long,
    val status: String
)
