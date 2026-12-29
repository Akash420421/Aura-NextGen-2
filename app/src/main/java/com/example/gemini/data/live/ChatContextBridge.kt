package com.example.gemini.data.live

import android.content.Context
import android.util.Log
import com.example.gemini.domain.model.ChatMessage
import com.example.gemini.domain.model.Conversation
import com.example.gemini.domain.model.MessageRole
import com.example.gemini.ui.chat.ChatViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * ChatContextBridge: Connects active text chat session to Gemini Live Voice session.
 * 1. Feeds active conversation history to Gemini Live's system prompt.
 * 2. Persists real-time speech turns (User & Assistant) into the active chat so transcripts are saved!
 * 3. Records executed tools in chat history.
 */
object ChatContextBridge {
    private const val TAG = "ChatContextBridge"
    private const val MAX_MESSAGES_IN_CONTEXT = 16

    var viewModel: ChatViewModel? = null
    @Volatile var currentViewMode: String = "CHAT"
        private set
    @Volatile var previousNonBrowserMode: String = "CHAT"
        private set

    fun requestViewMode(mode: String) {
        val upper = mode.trim().uppercase(Locale.ROOT)
        syncViewModeFromUi(upper)
        viewModel?.requestViewMode(upper)
    }

    fun syncViewModeFromUi(mode: String) {
        val upper = mode.trim().uppercase(Locale.ROOT)
        if (upper != "BROWSER") {
            previousNonBrowserMode = upper
        }
        currentViewMode = upper
    }

    fun openUrlInExternalChrome(context: android.content.Context, url: String) {
        val uri = android.net.Uri.parse(url)
        val chromeIntent = android.content.Intent(android.content.Intent.ACTION_VIEW, uri).apply {
            addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            setPackage("com.android.chrome")
        }
        try {
            context.startActivity(chromeIntent)
        } catch (_: android.content.ActivityNotFoundException) {
            try {
                val fallbackIntent = android.content.Intent(android.content.Intent.ACTION_VIEW, uri).apply {
                    addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(fallbackIntent)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to open external browser: ${e.message}")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open Chrome: ${e.message}")
        }
    }

    fun openOAuthUrlInApp(url: String, onCallbackDetected: ((String) -> Unit)? = null) {
        val lower = url.lowercase(Locale.ROOT)
        if (lower.contains("accounts.google.com") || lower.contains("google.com/o/oauth")) {
            val appCtx = viewModel?.getApplication<android.app.Application>()
            if (appCtx != null) {
                openUrlInExternalChrome(appCtx, url)
                return
            }
        }
        com.example.gemini.ui.browser.BrowserSessionManager.instance.openOAuthTab(url) { callbackUrl ->
            onCallbackDetected?.invoke(callbackUrl)
            requestViewMode("CHAT")
        }
        requestViewMode("BROWSER")
    }

    @Volatile var isMainActivityResumed: Boolean = false
    @Volatile var isSettingsOpen: Boolean = false
    @Volatile var isModalDialogOpen: Boolean = false

    fun setSettingsOverlayActive(active: Boolean) {
        isSettingsOpen = active
    }

    fun setModalDialogActive(active: Boolean) {
        isModalDialogOpen = active
    }

    fun isSettingsOrModalActive(): Boolean {
        if (isSettingsOpen || isModalDialogOpen) return true
        val svc = com.example.gemini.data.automation.AutomationAccessibilityService.instance ?: return false
        val root = svc.getActiveRootNode() ?: return false
        val pkg = root.packageName?.toString()?.lowercase(Locale.ROOT).orEmpty()
        if (!pkg.contains("com.example.gemini") && !pkg.contains("com.aura.ai")) return false
        // Secondary Accessibility fallback check in case a Compose dialog/modal is visible
        val q = ArrayDeque<android.view.accessibility.AccessibilityNodeInfo>()
        q.add(root)
        var scanned = 0
        while (q.isNotEmpty() && scanned < 90) {
            val n = q.removeFirst()
            scanned++
            val label = "${n.text ?: ""} ${n.contentDescription ?: ""}".lowercase(Locale.ROOT)
            if (label.contains("add voice contact") ||
                label.contains("edit contact") ||
                label.contains("contacts & quick dial") ||
                label.contains("save contact") ||
                label.contains("settings & preferences") ||
                label.contains("add shortcut") ||
                label.contains("remove shortcut")
            ) {
                return true
            }
            for (i in 0 until n.childCount.coerceAtMost(20)) {
                n.getChild(i)?.let { q.add(it) }
            }
        }
        return false
    }

    fun isInBuiltBrowserOpen(): Boolean {
        return currentViewMode == "BROWSER" ||
            runCatching { com.example.gemini.ui.browser.BrowserSessionManager.instance.getActiveTab()?.isOnScreen == true }.getOrDefault(false)
    }

    fun isInBuiltBrowserActive(): Boolean {
        if (!isMainActivityResumed) return false
        if (isSettingsOrModalActive()) return false
        if (isVoiceLandingVisible && currentViewMode != "BROWSER") return false
        if (!isInBuiltBrowserOpen()) return false
        val svc = com.example.gemini.data.automation.AutomationAccessibilityService.instance
        if (svc != null && svc.isExternalAppForeground()) {
            return false
        }
        return true
    }

    private val _lastActiveChatTitle = MutableStateFlow("")
    val lastActiveChatTitle: StateFlow<String> = _lastActiveChatTitle.asStateFlow()

    var activeVoiceConvId: String? = null
    @Volatile var explicitlySelectedChatId: String? = null
    @Volatile var isVoiceLandingVisible: Boolean = false
    val requestSwitchToChatTab = MutableStateFlow(false)
    val requestCloseDrawer = MutableStateFlow(false)
    var isNewChatDraft: Boolean = false

    data class ChatSwitchResult(
        val success: Boolean,
        val message: String,
        val matchedId: String? = null,
        val matchedTitle: String? = null,
        val isPinned: Boolean = false,
        val agent: String? = null
    )

    data class InternalNavCommand(
        val id: Long,
        val target: AppNavigationRouter.NavTarget
    )

    data class InternalNavResult(
        val success: Boolean,
        val message: String,
        val screenLabel: String = ""
    )

    private val navCommandSeq = java.util.concurrent.atomic.AtomicLong(0L)
    val internalNavCommand = MutableStateFlow<InternalNavCommand?>(null)
    val requestedDrawerTab = MutableStateFlow<String?>(null)
    @Volatile var acknowledgedNavCommandId: Long = 0L

    fun acknowledgeNavCommand(id: Long) {
        if (id > acknowledgedNavCommandId) {
            acknowledgedNavCommandId = id
        }
        if (internalNavCommand.value?.id == id) {
            internalNavCommand.value = null
        }
    }

    fun consumeDrawerTabRequest() {
        requestedDrawerTab.value = null
    }

    fun attach(vm: ChatViewModel) {
        viewModel = vm
        try {
            VoiceSessionStore.init(vm.getApplication())
        } catch (_: Exception) {}
        Log.i(TAG, "Attached ChatViewModel to ChatContextBridge")
    }

    /** Pre-flight check before handing the microphone off to AgyVoiceCall. */
    fun canStartBackgroundVoiceCall(context: Context): Pair<Boolean, String> {
        if (viewModel == null) return false to "Aura chat controller is not ready yet."
        val hasMic = androidx.core.content.ContextCompat.checkSelfPermission(
            context, android.Manifest.permission.RECORD_AUDIO
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!hasMic) return false to "Microphone permission is required for voice calling."
        return true to "ready"
    }

    /**
     * Starts AgyVoiceCall (or Codex call when [preferCodex] is true) so Smart Advanced Mode can
     * run the dedicated calling stack with exclusive mic access.
     */
    fun startBackgroundVoiceCallIfPossible(
        context: Context,
        minimized: Boolean = true,
        preferCodex: Boolean = false
    ): Pair<Boolean, String> {
        val (ready, reason) = canStartBackgroundVoiceCall(context)
        if (!ready) return false to reason
        val vm = viewModel ?: return false to "Aura chat controller is not ready yet."
        val cur = com.example.gemini.data.voice.AgyVoiceCall.state.value
        if (cur.inCall) {
            if (!minimized) com.example.gemini.data.voice.AgyVoiceCall.setMinimized(false)
            return true to "Voice call is already active (${cur.voice})."
        }
        val title = vm.currentConversation.value?.title
            ?.takeIf { it.isNotBlank() && it != "New Chat" } ?: "Aura Smart Call"
        if (preferCodex) {
            com.example.gemini.data.voice.AgyVoiceCall.startCodex(context, title) {
                vm.codexBackend.prepareVoiceCall()
            }
            return true to "Started Codex Voice Call ($title)."
        }
        com.example.gemini.data.voice.AgyVoiceCall.start(context, title, minimized = minimized) {
            vm.agyBackend.prepareVoiceCall()
        }
        return true to "Started Aura Voice Call ($title)."
    }

    fun startVoiceSessionConversation(): String {
        isNewChatDraft = false
        explicitlySelectedChatId = null
        val vm = viewModel
        val conv = VoiceSessionStore.createSession(reuseActiveId = activeVoiceConvId)
        activeVoiceConvId = conv.id
        if (vm != null) {
            try {
                val prop = vm.javaClass.getDeclaredField("store")
                prop.isAccessible = true
                val store = prop.get(vm) as? com.example.gemini.data.agent.ChatSessionStore
                store?.let {
                    it.conversations.value = listOf(conv) + it.conversations.value.filter { c -> c.id != conv.id }
                    it.currentConversation.value = conv
                    val existing = VoiceSessionStore.getSession(conv.id)?.messages ?: emptyList()
                    it.messages.value = existing
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to update memory store for voice session: ${e.message}")
            }
            try {
                vm.selectConversation(conv.id)
            } catch (e: Exception) {
                Log.e(TAG, "selectConversation error: ${e.message}")
            }
        }
        return conv.id
    }

    @Volatile private var lastRecordedVoiceUserConvId: String? = null
    @Volatile private var lastRecordedVoiceUserText: String = ""
    @Volatile private var lastRecordedVoiceUserAtMs: Long = 0L

    fun endVoiceSessionConversation() {
        // Voice session is permanently retained in VoiceSessionStore and ChatDatabase
        activeVoiceConvId = null
        explicitlySelectedChatId = null
        isNewChatDraft = false
        lastRecordedVoiceUserConvId = null
        lastRecordedVoiceUserText = ""
        lastRecordedVoiceUserAtMs = 0L
    }

    fun recordVoiceUserTurn(text: String) {
        val cleaned = text.trim()
        if (cleaned.isBlank()) return
        val convId = activeVoiceConvId ?: return
        val now = System.currentTimeMillis()
        if (lastRecordedVoiceUserConvId == convId &&
            lastRecordedVoiceUserText == cleaned &&
            (now - lastRecordedVoiceUserAtMs) < 4000L
        ) {
            return
        }
        lastRecordedVoiceUserConvId = convId
        lastRecordedVoiceUserText = cleaned
        lastRecordedVoiceUserAtMs = now
        val msg = ChatMessage(
            conversationId = convId,
            role = MessageRole.USER,
            content = cleaned,
            viaVoice = true
        )
        VoiceSessionStore.appendMessage(convId, msg)
        viewModel?.let { appendVoiceMessage(it, convId, msg) }
    }

    fun recordVoiceAssistantTurn(textChunk: String) {
        if (HindiAsrNormalizer.isAssistantNoiseLeakChunk(textChunk)) return
        val convId = activeVoiceConvId ?: return
        VoiceSessionStore.appendAssistantText(convId, textChunk)
        val vm = viewModel ?: return
        try {
            val prop = vm.javaClass.getDeclaredField("store")
            prop.isAccessible = true
            val store = prop.get(vm) as? com.example.gemini.data.agent.ChatSessionStore ?: return

            if (store.currentConversation.value?.id == convId) {
                val currentList = store.messages.value.toMutableList()
                val lastMsg = currentList.lastOrNull()
                if (lastMsg != null && lastMsg.role == MessageRole.ASSISTANT && lastMsg.viaVoice) {
                    val merged = mergeVoiceTranscriptChunks(lastMsg.content, textChunk)
                    val sanitized = com.example.gemini.data.prompt.ThoughtLeakFilter.sanitizeVoiceTranscript(merged)
                    if (sanitized.isBlank()) {
                        if (lastMsg.toolCalls.isEmpty()) {
                            currentList.removeAt(currentList.size - 1)
                            store.messages.value = currentList
                        }
                        return
                    }
                    val updated = lastMsg.copy(content = sanitized)
                    currentList[currentList.size - 1] = updated
                    store.messages.value = currentList
                } else {
                    val sanitized = com.example.gemini.data.prompt.ThoughtLeakFilter.sanitizeVoiceTranscript(textChunk)
                    if (sanitized.isBlank()) return
                    val newMsg = ChatMessage(
                        conversationId = convId,
                        role = MessageRole.ASSISTANT,
                        content = sanitized,
                        viaVoice = true
                    )
                    store.messages.value = currentList + newMsg
                }
            }
        } catch (_: Exception) {}
    }

    fun finalizeVoiceAssistantTurn(finalText: String) {
        if (HindiAsrNormalizer.isAssistantNoiseLeakChunk(finalText)) return
        val sanitized = com.example.gemini.data.prompt.ThoughtLeakFilter.sanitizeVoiceTranscript(finalText).trim()
        if (sanitized.isBlank()) return
        val convId = activeVoiceConvId ?: return
        VoiceSessionStore.replaceOrAppendAssistantText(convId, sanitized)
        val vm = viewModel ?: return
        try {
            val prop = vm.javaClass.getDeclaredField("store")
            prop.isAccessible = true
            val store = prop.get(vm) as? com.example.gemini.data.agent.ChatSessionStore ?: return

            if (store.currentConversation.value?.id == convId) {
                val currentList = store.messages.value.toMutableList()
                val lastMsg = currentList.lastOrNull()
                if (lastMsg != null && lastMsg.role == MessageRole.ASSISTANT && lastMsg.viaVoice) {
                    currentList[currentList.size - 1] = lastMsg.copy(content = sanitized)
                    store.messages.value = currentList
                } else {
                    val newMsg = ChatMessage(
                        conversationId = convId,
                        role = MessageRole.ASSISTANT,
                        content = sanitized,
                        viaVoice = true
                    )
                    store.messages.value = currentList + newMsg
                }
            }
        } catch (_: Exception) {}
    }

    private fun appendVoiceMessage(vm: ChatViewModel, convId: String, msg: ChatMessage) {
        try {
            val prop = vm.javaClass.getDeclaredField("store")
            prop.isAccessible = true
            val store = prop.get(vm) as? com.example.gemini.data.agent.ChatSessionStore ?: return
            if (store.currentConversation.value?.id == convId) {
                store.messages.value = store.messages.value + msg
            }
        } catch (_: Exception) {}
    }

    suspend fun recordVoiceGeneratedImage(
        prompt: String,
        filePath: String,
        caption: String = ""
    ): Unit = withContext(Dispatchers.Main) {
        val vm = viewModel
        val targetConvId = activeVoiceConvId
            ?: vm?.currentConversation?.value?.id
            ?: vm?.let { ensureConversationExists(it); vm.currentConversation.value?.id }
            ?: return@withContext

        val safeCaption = caption.ifBlank { prompt }.replace("[", "(").replace("]", ")").take(100)
        val tool = com.example.gemini.domain.model.ToolCall(
            name = "generate_image",
            toolType = com.example.gemini.domain.model.ToolType.GENERATE_IMAGE,
            command = prompt,
            status = "SUCCESS",
            output = filePath
        )
        val msg = ChatMessage(
            conversationId = targetConvId,
            role = MessageRole.ASSISTANT,
            content = "![$safeCaption]($filePath)\n\n${safeCaption}",
            toolCalls = listOf(tool),
            viaVoice = false
        )
        if (VoiceSessionStore.hasSession(targetConvId) || targetConvId == activeVoiceConvId) {
            VoiceSessionStore.appendMessage(targetConvId, msg)
        }
        if (vm != null) {
            appendMessageToStore(vm, msg)
            com.example.gemini.ui.chat.ChatFeedCache.prewarm(vm.messages.value)
        }
        val appCtx = vm?.getApplication<android.app.Application>()
        if (appCtx != null) {
            val summaryTag = "Generated image: ${safeCaption.take(120)}"
            bridgeDbScope.launch {
                runCatching {
                    val db = com.example.gemini.data.database.ChatDatabase.getInstance(appCtx)
                    val existingSummary = db.getSessionMetadata(targetConvId)?.summary.orEmpty()
                    val combinedSummary = if (existingSummary.isBlank()) summaryTag
                    else "$summaryTag | ${existingSummary.take(140)}"
                    db.upsertMessage(msg)
                    db.updateSessionMetadata(sessionId = targetConvId, summary = combinedSummary)
                }
            }
        }
    }

    suspend fun openLiveChat(): String = openCurrentVoiceChat()

    suspend fun openCurrentVoiceChat(): String {
        return openCurrentVoiceChatVerified().message
    }

    suspend fun openCurrentVoiceChatVerified(): ChatSwitchResult {
        val vm = viewModel ?: return ChatSwitchResult(false, "Chat system is not available.")
        val convId = withContext(Dispatchers.Main) {
            activeVoiceConvId
                ?: vm.currentConversation.value?.id
                ?: startVoiceSessionConversation()
        }
        withContext(Dispatchers.Main) {
            isNewChatDraft = false
            explicitlySelectedChatId = convId
            closeOverlaysForChatNavigation()
            internalNavCommand.value = InternalNavCommand(
                id = navCommandSeq.incrementAndGet(),
                target = AppNavigationRouter.NavTarget.Modal("CLOSE_OVERLAYS", "Chat Screen")
            )
            vm.selectConversation(convId)
            requestViewMode("CHAT")
            requestSwitchToChatTab.value = true
        }
        val deadline = System.currentTimeMillis() + 1_600L
        while (System.currentTimeMillis() < deadline) {
            val settled = withContext(Dispatchers.Main) {
                currentViewMode == "CHAT" &&
                    !isVoiceLandingVisible &&
                    !requestSwitchToChatTab.value &&
                    vm.currentConversation.value?.id == convId
            }
            if (settled) {
                return ChatSwitchResult(
                    success = true,
                    message = "Opened your current chat screen.",
                    matchedId = convId,
                    matchedTitle = vm.currentConversation.value?.title
                )
            }
            delay(40L)
        }
        val onChatUi = currentViewMode == "CHAT" && !isVoiceLandingVisible
        return if (onChatUi) {
            ChatSwitchResult(
                success = true,
                message = "Opened your current chat screen.",
                matchedId = convId,
                matchedTitle = vm.currentConversation.value?.title
            )
        } else {
            ChatSwitchResult(
                success = false,
                message = "FAILED: Could not switch Aura screen from Voice/overlay to active Chat view."
            )
        }
    }

    suspend fun openPreviousVoiceChat(): ChatSwitchResult {
        val vm = viewModel ?: return ChatSwitchResult(false, "Chat system is not available.")
        val all = vm.allConversations.value
        val prev = all.filter {
            it.id != activeVoiceConvId &&
                com.example.gemini.domain.model.SessionClassification.isVoiceConversation(
                    conv = it,
                    knownVoiceSessionIds = VoiceSessionStore.sessionIds(),
                    activeVoiceConvId = activeVoiceConvId
                )
        }.sortedByDescending { it.updatedAt }.firstOrNull()
            ?: return ChatSwitchResult(false, "No previous voice conversations found.")

        val pinned = runCatching {
            com.example.gemini.data.preferences.AuraCustomizePreferences
                .getPinnedConversationIds(vm.getApplication())
                .contains(prev.id)
        }.getOrDefault(false)
        return navigateToChatAndVerify(vm, prev, pinned)
    }

    private suspend fun buildConversationDigest(
        vm: ChatViewModel,
        conv: Conversation,
        db: com.example.gemini.data.database.ChatDatabase
    ): Pair<String, Boolean> {
        val parts = mutableListOf<String>()
        var hasGeneratedImage = false
        val msgs: List<com.example.gemini.domain.model.ChatMessage> = when {
            vm.currentConversation.value?.id == conv.id -> withContext(Dispatchers.Main) { vm.messages.value }
            else -> runCatching {
                VoiceSessionStore.getSession(conv.id)?.messages?.takeIf { it.isNotEmpty() }
                    ?: db.getMessages(conv.id).takeIf { it.isNotEmpty() }
                    ?: com.example.gemini.ui.chat.ChatTails.peekMessages(conv.id, conv.agent).takeIf { it.isNotEmpty() }
                    ?: when (conv.agent) {
                        com.example.gemini.domain.model.AgentKind.CLAUDE -> vm.loadClaudeMessages(conv.id)
                        com.example.gemini.domain.model.AgentKind.OPENCODE -> vm.loadOpenCodeMessages(conv.id)
                        com.example.gemini.domain.model.AgentKind.CODEX -> vm.loadCodexMessages(conv.id)
                        com.example.gemini.domain.model.AgentKind.API_KEY -> vm.loadDirectApiMessages(conv.id)
                        com.example.gemini.domain.model.AgentKind.DSH -> vm.loadDshMessages(conv.id)
                        com.example.gemini.domain.model.AgentKind.ZCODE -> vm.loadZcodeMessages(conv.id)
                        com.example.gemini.domain.model.AgentKind.FREEBUFF,
                        com.example.gemini.domain.model.AgentKind.QWEN,
                        com.example.gemini.domain.model.AgentKind.KILO,
                        com.example.gemini.domain.model.AgentKind.GOOSE -> vm.cliBackendOf(conv.agent)?.loadMessages(conv.id).orEmpty()
                        com.example.gemini.domain.model.AgentKind.AGY -> emptyList()
                    }
            }.getOrDefault(emptyList())
        }

        for (m in msgs.takeLast(24)) {
            if (m.content.contains("![") || m.content.contains("data:image/")) {
                hasGeneratedImage = true
            }
            if (m.attachments.any { it.isImage }) {
                hasGeneratedImage = true
                m.attachments.forEach { att ->
                    att.name.takeIf { it.isNotBlank() }?.let { parts += it }
                }
            }
            for (tc in m.toolCalls) {
                if (tc.toolType == com.example.gemini.domain.model.ToolType.GENERATE_IMAGE ||
                    tc.name.contains("image", ignoreCase = true) ||
                    tc.images.isNotEmpty()
                ) {
                    hasGeneratedImage = true
                    parts += "generated image photo"
                }
                if (tc.name.isNotBlank()) parts += tc.name
                if (tc.command.isNotBlank()) parts += tc.command.take(180)
                if (tc.output.isNotBlank() && !tc.output.startsWith("data:image/")) parts += tc.output.take(120)
            }
            val cleanText = m.content
                .replace(Regex("""data:image/[^\s)]+"""), "")
                .replace(Regex("\\s+"), " ")
                .trim()
            if (cleanText.isNotBlank()) {
                parts += cleanText.take(260)
            }
        }
        return parts.joinToString(" | ").take(1800) to hasGeneratedImage
    }

    suspend fun openChatByName(
        chatName: String,
        stayInVoice: Boolean = false,
        agentFilter: String? = null
    ): ChatSwitchResult {
        val vm = viewModel ?: return ChatSwitchResult(false, "Chat system is not available.")
        val query = chatName.trim()
        if (query.isBlank()) return ChatSwitchResult(false, "Please specify a chat name or hint to open.")

        val ctx = vm.getApplication<android.app.Application>()
        val pinnedIds = runCatching {
            com.example.gemini.data.preferences.AuraCustomizePreferences.getPinnedConversationIds(ctx)
        }.getOrDefault(emptySet())

        val topicTokens = ChatMatcher.extractTopicTokens(query)
        val memList = withContext(Dispatchers.Main) { vm.allConversations.value }
        val db = com.example.gemini.data.database.ChatDatabase.getInstance(ctx)
        val hitsById = HashMap<String, Int>()
        val dbList = withContext(Dispatchers.IO) {
            runCatching {
                val exactHits = db.searchSessions(query, 20)
                val tokenPairs = if (topicTokens.isNotEmpty()) db.searchSessionsByTokensWithHits(topicTokens, 25) else emptyList()
                for ((meta, hits) in tokenPairs) {
                    if (hits > (hitsById[meta.id] ?: 0)) {
                        hitsById[meta.id] = hits
                    }
                }
                (exactHits + tokenPairs.map { it.first } + db.searchSessions(null, 120)).distinctBy { it.id }
            }.getOrDefault(emptyList())
        }
        val dbById = dbList.associateBy { it.id }

        val mergedConvs = (memList + dbList.map { it.toConversation() }).distinctBy { it.id }
        if (mergedConvs.isEmpty()) {
            return ChatSwitchResult(false, "No conversations found in the app.")
        }

        val initialCandidates = mergedConvs.map { c ->
            val meta = dbById[c.id]
            val resolvedAgentName = if (memList.any { it.id == c.id }) {
                c.agent.name
            } else {
                meta?.agent?.takeIf { it.isNotBlank() } ?: c.agent.name
            }
            ChatMatcher.ChatCandidate(
                id = c.id,
                title = c.title,
                projectName = meta?.projectName.orEmpty(),
                workspaceUri = c.workspaceUri,
                summary = c.summary?.takeIf { it.isNotBlank() } ?: meta?.summary.orEmpty(),
                updatedAt = c.updatedAt,
                isPinned = c.id in pinnedIds,
                isArchived = c.archived || meta?.archived == true,
                isActiveSession = (c.id == activeVoiceConvId),
                agentName = resolvedAgentName,
                matchHits = hitsById[c.id] ?: 0
            )
        }

        var match = ChatMatcher.findBestMatch(query, initialCandidates, agentFilter = agentFilter)
        // If no strong title/summary match (or query uses memory/topic/image hints), inspect actual message + image digests across recent chats.
        val needsContentScan = match == null || match.score < 760 || topicTokens.isNotEmpty()
        if (needsContentScan) {
            val scanTargets = mergedConvs
                .sortedWith(
                    compareByDescending<Conversation> { hitsById[it.id] ?: 0 }
                        .thenByDescending { it.updatedAt }
                )
                .take(36)
            val digestMap = withContext(Dispatchers.IO) {
                val map = HashMap<String, Pair<String, Boolean>>(scanTargets.size)
                for (c in scanTargets) {
                    val pair = runCatching { buildConversationDigest(vm, c, db) }.getOrNull()
                    if (pair != null && (pair.first.isNotBlank() || pair.second)) {
                        map[c.id] = pair
                    }
                }
                map
            }

            // Optional MemoryBridge history search when daemon is online
            val bridgeHistoryHits: Set<String> = withContext(Dispatchers.IO) {
                val hintQ = topicTokens.joinToString(" ").ifBlank { query }
                runCatching {
                    kotlinx.coroutines.withTimeoutOrNull(1_200L) {
                        com.example.gemini.data.memory.MemoryBridgeClient.search(hintQ)
                            .getOrNull()?.history?.take(8)?.map { it.chatId }?.toSet()
                    } ?: emptySet()
                }.getOrDefault(emptySet())
            }

            val enrichedCandidates = initialCandidates.map { cand ->
                val dPair = digestMap[cand.id]
                val bridgeBoostText = if (cand.id in bridgeHistoryHits) " ${topicTokens.joinToString(" ")}" else ""
                if (dPair != null || bridgeBoostText.isNotBlank()) {
                    cand.copy(
                        digest = ((dPair?.first.orEmpty()) + bridgeBoostText).trim(),
                        hasGeneratedImage = dPair?.second == true || cand.summary.contains("image", ignoreCase = true)
                    )
                } else cand
            }
            val contentMatch = ChatMatcher.findBestMatch(query, enrichedCandidates, agentFilter = agentFilter)
            if (contentMatch != null && (match == null || contentMatch.score >= match.score)) {
                match = contentMatch
            }
        }

        if (match == null) {
            val agentNote = parseAgentKind(agentFilter)?.let { " ${formatAgentLabel(it)}" }.orEmpty()
            val topPinnedTitles = initialCandidates.filter { it.isPinned }.take(3).map { "'${it.title}' (${formatAgentLabel(parseAgentKind(it.agentName) ?: com.example.gemini.domain.model.AgentKind.AGY)}, pinned)" }
            val sampleTitles = (topPinnedTitles + initialCandidates.filterNot { it.isPinned }.take(4).map { "'${it.title}' (${formatAgentLabel(parseAgentKind(it.agentName) ?: com.example.gemini.domain.model.AgentKind.AGY)})" })
                .distinct().take(5).joinToString(", ")
            return ChatSwitchResult(
                false,
                "Could not find a$agentNote chat matching '$query'. Available chats: $sampleTitles."
            )
        }

        val matchedConv = mergedConvs.first { it.id == match!!.candidate.id }
        val resolvedAgent = parseAgentKind(match!!.candidate.agentName) ?: matchedConv.agent
        return navigateToChatAndVerify(
            vm,
            matchedConv.copy(agent = resolvedAgent),
            match!!.candidate.isPinned,
            stayInVoice = stayInVoice
        )
    }

    private suspend fun navigateToChatAndVerify(
        vm: ChatViewModel,
        matched: Conversation,
        isPinned: Boolean,
        stayInVoice: Boolean = false
    ): ChatSwitchResult {
        val targetId = matched.id
        val targetAgent = matched.agent
        val agentLabel = formatAgentLabel(targetAgent)
        val keepVoiceUi = stayInVoice && isVoiceLandingVisible
        withContext(Dispatchers.Main) {
            isNewChatDraft = false
            explicitlySelectedChatId = targetId
            vm.selectConversation(targetId, targetAgent)
            syncActiveProjectFromConversation(matched)
            if (!keepVoiceUi) {
                closeOverlaysForChatNavigation()
                internalNavCommand.value = InternalNavCommand(
                    id = navCommandSeq.incrementAndGet(),
                    target = AppNavigationRouter.NavTarget.Modal("CLOSE_OVERLAYS", "Chat Screen")
                )
                requestViewMode("CHAT")
                requestSwitchToChatTab.value = true
            }
        }

        if (keepVoiceUi) {
            val deadline = System.currentTimeMillis() + 900L
            while (System.currentTimeMillis() < deadline) {
                val curId = withContext(Dispatchers.Main) { vm.currentConversation.value?.id }
                if (curId == targetId) break
                delay(40L)
            }
            return ChatSwitchResult(
                success = true,
                message = "Loaded${if (isPinned) " pinned" else ""} chat '${matched.title}' ($agentLabel) into active context while keeping Voice Mode active.",
                matchedId = matched.id,
                matchedTitle = matched.title,
                isPinned = isPinned,
                agent = targetAgent.name
            )
        }

        // Wait up to 1400ms to confirm ViewModel + Compose ACTUALLY switched onto targetId & left Voice overlay
        val deadline = System.currentTimeMillis() + 1_400L
        var activeConvIdNow: String? = null
        var activeConvTitleNow: String? = null
        while (System.currentTimeMillis() < deadline) {
            val snapshot = withContext(Dispatchers.Main) {
                val c = vm.currentConversation.value
                Triple(c?.id, c?.title, currentViewMode == "CHAT" && !isVoiceLandingVisible && !requestSwitchToChatTab.value)
            }
            activeConvIdNow = snapshot.first
            activeConvTitleNow = snapshot.second
            if (activeConvIdNow == targetId && snapshot.third) {
                return ChatSwitchResult(
                    success = true,
                    message = "Opened${if (isPinned) " pinned" else ""} chat '${matched.title}' ($agentLabel) on screen.",
                    matchedId = matched.id,
                    matchedTitle = matched.title,
                    isPinned = isPinned,
                    agent = targetAgent.name
                )
            }
            delay(50L)
        }

        // Fallback tolerance: if backend bound targetId cleanly into ViewModel even before animation settled
        if (activeConvIdNow == targetId && currentViewMode == "CHAT") {
            return ChatSwitchResult(
                success = true,
                message = "Opened${if (isPinned) " pinned" else ""} chat '${matched.title}' ($agentLabel) on screen.",
                matchedId = matched.id,
                matchedTitle = matched.title,
                isPinned = isPinned,
                agent = targetAgent.name
            )
        }

        explicitlySelectedChatId = null
        return ChatSwitchResult(
            success = false,
            message = "FAILED: Could not switch screen to '${matched.title}'; still showing '${activeConvTitleNow ?: "previous screen"}'."
        )
    }

    /**
     * Opens any internal screen, drawer tab, plugins page, or Settings section inside Aura AI
     * directly via ViewModel & Compose state flows and waits for acknowledgment.
     */
    suspend fun navigateToInternalScreen(rawTarget: String): InternalNavResult {
        val vm = viewModel ?: return InternalNavResult(false, "Aura screen controller is not ready yet.")
        val target = AppNavigationRouter.resolve(rawTarget)
            ?: return InternalNavResult(false, "Could not recognize Aura screen '$rawTarget'.")

        if (target is AppNavigationRouter.NavTarget.ViewMode) {
            withContext(Dispatchers.Main) {
                requestCloseDrawer.value = true
                if (target.mode == "CHAT") {
                    closeOverlaysForChatNavigation()
                    internalNavCommand.value = InternalNavCommand(
                        id = navCommandSeq.incrementAndGet(),
                        target = AppNavigationRouter.NavTarget.Modal("CLOSE_OVERLAYS", "Chat Screen")
                    )
                }
                requestViewMode(target.mode)
            }
            val deadline = System.currentTimeMillis() + 900L
            while (System.currentTimeMillis() < deadline) {
                if (currentViewMode == target.mode) {
                    return InternalNavResult(true, "Opened ${target.label}.", target.label)
                }
                delay(40L)
            }
            return if (currentViewMode == target.mode) {
                InternalNavResult(true, "Opened ${target.label}.", target.label)
            } else {
                InternalNavResult(false, "FAILED: Tried opening ${target.label}, still on $currentViewMode.")
            }
        }

        val cmdId = navCommandSeq.incrementAndGet()
        withContext(Dispatchers.Main) {
            requestViewMode("CHAT")
            internalNavCommand.value = InternalNavCommand(id = cmdId, target = target)
        }

        val deadline = System.currentTimeMillis() + 1_200L
        while (System.currentTimeMillis() < deadline) {
            if (acknowledgedNavCommandId >= cmdId) {
                return InternalNavResult(true, "Opened ${target.label} inside Aura.", target.label)
            }
            delay(40L)
        }
        return InternalNavResult(false, "FAILED: Aura UI did not acknowledge opening '${target.label}'.")
    }

    fun getCurrentConversation(): Conversation? = viewModel?.currentConversation?.value

    fun getCurrentMessages(): List<ChatMessage> = viewModel?.messages?.value ?: emptyList()

    fun clearPromptCache() {
        lastSentPrompt = ""
        lastSentTime = 0L
    }

    /**
     * Strips accidental hardcoded wrapper prefixes (e.g. "Ek new chat create karo aur...") so
     * ONLY the clean user intent reaches the agent.
     */
    fun sanitizeTaskPrompt(raw: String): String {
        var cleaned = raw.trim()
        val stalePrefixPatterns = listOf(
            Regex("""(?i)^\s*(?:ek\s+)?new\s+chat\s+(?:create|shuru|start|open)\s+kar(?:o|ke)\s*(?:aur|and|mein|,|:|-)?\s*"""),
            Regex("""(?i)^\s*(?:ek\s+)?nayi\s+chat\s+(?:banao|banake|shuru\s+karo|shuru\s+karke|open\s+karo)\s*(?:aur|and|mein|,|:|-)?\s*"""),
            Regex("""(?i)^\s*(?:create|start|open)\s+a?\s*new\s+chat\s*(?:and|then|,|:|-)?\s*"""),
            Regex("""(?i)^\s*send\s+(?:this\s+)?to\s+(?:a\s+)?new\s+chat\s*[:,-]?\s*""")
        )
        for (pattern in stalePrefixPatterns) {
            val next = pattern.replaceFirst(cleaned, "").trim()
            if (next.isNotBlank()) cleaned = next
        }
        return cleaned
    }

    /** A website/app build request that has not already been converted to discovery mode. */
    private fun isWebsiteBuildRequest(text: String): Boolean {
        val lower = text.lowercase()
        val site = Regex("(?i)\\b(website|web ?site|web app|landing ?page|portfolio|homepage|blog|e-?commerce|store|site)\\b")
        if (!site.containsMatchIn(lower)) return false
        val build = Regex("(?i)\\b(banao|bana|build|create|karo|kar do|shuru|start|make|likhna|code)\\b")
        return build.containsMatchIn(lower)
    }

    private fun closeOverlaysForChatNavigation() {
        requestCloseDrawer.value = true
        if (currentViewMode == "BROWSER") {
            try {
                com.example.gemini.ui.browser.BrowserSessionManager.instance.closeActiveAndStopMedia()
            } catch (_: Exception) {}
        }
    }

    fun syncActiveProjectFromConversation(conv: Conversation?, fallbackSummary: String = "") {
        conv ?: return
        val wsPath = conv.workspaceUri.removePrefix("file://").trim()
        val wsName = wsPath.trimEnd('/').substringAfterLast('/')
        val isGenericTitle = conv.title.isBlank() ||
            conv.title == "New Chat" ||
            conv.title == "Antigravity Chat" ||
            (conv.isVoiceSession && conv.title.startsWith("Voice Session", true))
        val cleanFallback = com.example.gemini.ui.components.ImageGenUiHelper.stripUiRatioTag(fallbackSummary).trim()
        val hasStoredSummary = !conv.summary.isNullOrBlank()
        val isImageRequest = com.example.gemini.ui.components.ImageGenUiHelper.isLikelyImagePrompt(cleanFallback) ||
            com.example.gemini.ui.components.ImageGenUiHelper.isLikelyImagePrompt(conv.title)
        val prev = AuraAgentEventBus.activeProject.value
        val sameSession = prev.sessionId == conv.id

        // Do not promote an inherited default workspace (e.g. flipkart-clone) into active project
        // context for a fresh New Chat, casual greeting ("hi"), or image-generation chat.
        if (!sameSession) {
            if (isImageRequest) {
                AuraAgentEventBus.clearActiveProject()
                return
            }
            val titleIsCasual = !isGenericTitle && com.example.gemini.data.context.GlobalContext.isCasualNonProjectText(conv.title)
            val fallbackHasSignal = com.example.gemini.data.context.GlobalContext.hasExplicitProjectSignal(cleanFallback, wsName)
            val titleHasSignal = !isGenericTitle && !titleIsCasual &&
                com.example.gemini.data.context.GlobalContext.hasExplicitProjectSignal(conv.title, wsName)
            val isFreshUnbound = isGenericTitle && !hasStoredSummary && !fallbackHasSignal
            if (isFreshUnbound || (titleIsCasual && !hasStoredSummary && !fallbackHasSignal) ||
                (cleanFallback.isNotBlank() && !hasStoredSummary && !fallbackHasSignal && !titleHasSignal)
            ) {
                AuraAgentEventBus.clearActiveProjectIfDifferentSession(conv.id)
                return
            }
        }

        val inferredName = wsName.ifBlank { if (!isGenericTitle) conv.title else "" }
        val summaryText = conv.summary?.takeIf { it.isNotBlank() }
            ?: cleanFallback.takeIf { !com.example.gemini.data.context.GlobalContext.isCasualNonProjectText(it) }?.take(280).orEmpty()
        if (inferredName.isNotBlank() || wsPath.isNotBlank() || summaryText.isNotBlank()) {
            AuraAgentEventBus.updateActiveProject { current ->
                val isSame = current.sessionId == conv.id
                if (isSame) {
                    current.copy(
                        projectName = current.projectName.ifBlank { inferredName },
                        workspaceDir = wsPath.ifBlank { current.workspaceDir },
                        requirementsSummary = summaryText.ifBlank { current.requirementsSummary }
                    )
                } else {
                    ActiveProjectContext(
                        sessionId = conv.id,
                        projectName = inferredName,
                        workspaceDir = wsPath,
                        requirementsSummary = summaryText
                    )
                }
            }
        }
    }

    fun persistConversationMetadata(conv: Conversation, fallbackSummary: String = "") {
        val wsPath = conv.workspaceUri.removePrefix("file://").trim()
        val isVoice = com.example.gemini.domain.model.SessionClassification.isVoiceConversation(
            conv = conv,
            knownVoiceSessionIds = VoiceSessionStore.sessionIds(),
            activeVoiceConvId = activeVoiceConvId
        )
        val sessionType = if (isVoice) {
            com.example.gemini.domain.model.SessionClassification.SESSION_TYPE_VOICE
        } else {
            com.example.gemini.domain.model.SessionClassification.SESSION_TYPE_CHAT
        }
        val inferredName = wsPath.trimEnd('/').substringAfterLast('/').ifBlank {
            if (conv.title != "New Chat" && (!isVoice || !conv.title.startsWith("Voice Session", true))) conv.title else ""
        }
        persistConversationMetadata(
            sessionId = conv.id,
            title = conv.title,
            sessionType = sessionType,
            hasCustomTitle = conv.hasCustomTitle,
            projectName = inferredName.takeIf { it.isNotBlank() },
            projectPath = wsPath.takeIf { it.isNotBlank() },
            summary = (conv.summary?.takeIf { it.isNotBlank() } ?: fallbackSummary.take(200)).takeIf { it.isNotBlank() },
            agent = conv.agent.name
        )
    }

    private val bridgeDbScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)
    @Volatile private var lastPersistedMetaKey: String = ""

    fun persistConversationMetadata(
        sessionId: String,
        title: String,
        sessionType: String? = null,
        hasCustomTitle: Boolean = false,
        projectName: String? = null,
        projectType: String? = null,
        projectPath: String? = null,
        summary: String? = null,
        agent: String? = null
    ) {
        val ctx = viewModel?.getApplication<android.app.Application>() ?: return
        val resolvedType = sessionType ?: if (
            VoiceSessionStore.hasSession(sessionId) || sessionId == activeVoiceConvId
        ) {
            com.example.gemini.domain.model.SessionClassification.SESSION_TYPE_VOICE
        } else {
            com.example.gemini.domain.model.SessionClassification.SESSION_TYPE_CHAT
        }
        val key = "$sessionId|$title|$resolvedType|$hasCustomTitle|${projectName.orEmpty()}|${projectType.orEmpty()}|${projectPath.orEmpty()}|${summary.orEmpty()}|${agent.orEmpty()}"
        if (key == lastPersistedMetaKey) return
        lastPersistedMetaKey = key
        bridgeDbScope.launch {
            runCatching {
                com.example.gemini.data.database.ChatDatabase.getInstance(ctx).updateSessionMetadata(
                    sessionId = sessionId,
                    title = title,
                    sessionType = resolvedType,
                    projectName = projectName,
                    projectType = projectType,
                    projectPath = projectPath,
                    summary = summary,
                    customTitle = if (hasCustomTitle) true else null,
                    agent = agent
                )
            }
        }
    }

    fun getActiveChatPromptContext(): String {
        val vm = viewModel ?: return ""
        val conv = vm.currentConversation.value
        val msgs = vm.messages.value

        val sb = StringBuilder()

        // 0. Active Project Context: ONLY inject when recent (<= 20 min) AND relevant to the active project chat
        // or visual design apps (never inject unrelated GTA/Flipkart projects while user is in Chrome quiz/WhatsApp/YouTube).
        val activeProj = AuraAgentEventBus.activeProject.value
        val fgPkg = runCatching {
            com.example.gemini.data.automation.AutomationAccessibilityService.instance?.foregroundPackage.orEmpty()
        }.getOrDefault("").lowercase(Locale.ROOT)
        val isDistractingExternalApp = fgPkg.contains("chrome") ||
            fgPkg.contains("whatsapp") ||
            fgPkg.contains("youtube") ||
            fgPkg.contains("instagram")
        val matchesCurrentConv = conv != null && activeProj.sessionId.isNotBlank() && activeProj.sessionId == conv.id
        if (activeProj.isRecentlyActive(20 * 60_000L) && (matchesCurrentConv || !isDistractingExternalApp)) {
            val projectBlock = activeProj.toPromptBlock()
            if (projectBlock.isNotBlank()) {
                sb.append("\n").append(projectBlock)
            }
        }

        sb.append("\n## Chat Memory & Cross-Chat Index:\n")
        sb.append("- Check `[RECENT CHATS INDEX]` below before creating a new chat! If the user asks to resume or send a follow-up ('us chat mein jao', 'haan build karo', 'woh website wala chat'), call `open_chat_by_id` or `send_message_to_chat` on the matching existing chat instead of creating a duplicate chat.\n")
        val discoveryChatId = com.example.gemini.data.website.WebsiteDiscoverySession.activeWebsiteChatId()
        val discoveryPhase = com.example.gemini.data.website.WebsiteDiscoverySession.activePhase()
        val recentConvs = vm.allConversations.value
            .filter { !it.archived && it.id != activeVoiceConvId }
            .sortedByDescending { it.updatedAt }
            .take(10)
        if (recentConvs.isNotEmpty()) {
            val nowMs = System.currentTimeMillis()
            sb.append("[RECENT CHATS INDEX]:\n")
            recentConvs.forEachIndexed { idx, c ->
                val tag = if (c.id == discoveryChatId) " [${discoveryPhase.name}]" else ""
                val sum = c.summary?.takeIf { it.isNotBlank() }?.let { " — ${it.take(80)}" }.orEmpty()
                val minsAgo = ((nowMs - c.updatedAt).coerceAtLeast(0L) / 60_000L)
                val ageTag = when {
                    minsAgo < 2L -> "just now"
                    minsAgo < 60L -> "${minsAgo}m ago"
                    minsAgo < 24L * 60L -> "${minsAgo / 60L}h ago"
                    else -> "${minsAgo / (24L * 60L)}d ago"
                }
                sb.append("${idx + 1}. id=\"${c.id}\" title=\"${c.title}\" agent=\"${formatAgentLabel(c.agent)}\" ($ageTag)$tag$sum\n")
            }
        }

        // 1. Active Chat Context on Screen (filtered so stale/tool/hallucinated lines never loop back)
        if (conv != null || msgs.isNotEmpty()) {
            val title = conv?.title?.takeIf { it.isNotBlank() } ?: "Untitled Chat"
            _lastActiveChatTitle.value = title

            sb.append("\n## Current Conversation Context:\n")
            val activeAgentLabel = conv?.agent?.let { formatAgentLabel(it) } ?: "Unknown"
            sb.append("Conversation title: \"$title\" (agent: $activeAgentLabel).\n")

            val recent = msgs
                .filter { it.role == MessageRole.USER || it.role == MessageRole.ASSISTANT }
                .filter { !HindiAsrNormalizer.isNoiseOrForeignHallucination(it.content) }
                .takeLast(MAX_MESSAGES_IN_CONTEXT)
            if (recent.isEmpty()) {
                sb.append("(Fresh conversation.)\n")
            } else {
                sb.append("Recent turns:\n")
                recent.forEach { m ->
                    val roleName = if (m.role == MessageRole.USER) "User" else "Assistant"
                    val clean = m.content.trim()
                    val text = if (clean.length > 320) clean.take(320) + "... [truncated]" else clean
                    sb.append("$roleName: $text\n")
                }
            }
            sb.append("\n")
        }

        val activePending = findActivePendingQuestion(vm)
        if (activePending?.toolCall?.questionnaire != null) {
            sb.append("\n## ACTIVE INTERACTIVE QUESTIONNAIRE CARD ON SCREEN (DO NOT CREATE A NEW CHAT!):\n")
            sb.append(ChatQuestionnaireHelper.formatPendingQuestionnairePrompt(activePending.toolCall.questionnaire))
            sb.append("\n\n")
        }

        return sb.toString()
    }

    suspend fun createNewChat(agent: String? = null): String = startNewChat(agent)

    suspend fun startNewChat(agent: String? = null): String = withContext(Dispatchers.Main) {
        val vm = viewModel ?: return@withContext "Could not access chat system."
        try {
            val requestedAgent = parseAgentKind(agent)
            val resolvedAgent = if (requestedAgent != null) resolveAdvancedAgent(requestedAgent) else null
            isNewChatDraft = true
            explicitlySelectedChatId = null
            closeOverlaysForChatNavigation()
            internalNavCommand.value = InternalNavCommand(
                id = navCommandSeq.incrementAndGet(),
                target = AppNavigationRouter.NavTarget.Modal("CLOSE_OVERLAYS", "Chat Screen")
            )
            if (resolvedAgent != null) {
                vm.startNewChat(resolvedAgent)
            } else {
                vm.startNewChat()
            }
            _lastActiveChatTitle.value = "New Chat"
            requestViewMode("CHAT")
            requestSwitchToChatTab.value = true
            val agentSuffix = resolvedAgent?.let { " with ${formatAgentLabel(it)}" }.orEmpty()
            "A fresh empty chat$agentSuffix has been created on screen with welcome suggestion cards (no prompt was sent)."
        } catch (e: Exception) {
            "Failed to start new chat: ${e.message}"
        }
    }

    /**
     * Detects pure "open new [agent] chat" commands in English/Hinglish/Devanagari
     * so they open a blank chat cleanly instead of getting sent as the first user prompt or title.
     */
    internal fun isPureCreateNewChatCommand(raw: String): Boolean {
        val trimmed = raw.trim()
        if (trimmed.isBlank() || trimmed.contains('\n') || trimmed.contains('?')) return false
        val normalized = HindiAsrNormalizer.normalize(trimmed)
            .lowercase(Locale.ROOT)
            .replace(Regex("""[^\p{L}\p{N}\s_-]+"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
        if (normalized.isBlank()) return false
        val tokens = normalized.split(" ").filter { it.isNotBlank() }
        if (tokens.size > 10) return false
        val newWords = setOf("new", "fresh", "blank", "empty", "naya", "nayi", "naye", "नई", "नया", "नये")
        val chatWords = setOf("chat", "session", "thread", "conversation", "चैट")
        if (tokens.none { it in newWords } || tokens.none { it in chatWords }) return false
        val allowedWords = newWords + chatWords + setOf(
            "open", "create", "start", "make", "launch", "kholo", "khol", "kholdo", "banao", "bana",
            "shuru", "kar", "karo", "karna", "kardo", "karde", "do", "de", "ek", "a", "an", "the",
            "please", "pls", "me", "mein", "pe", "par", "with", "ke", "saath", "sath", "wala", "wali",
            "in", "for", "aura", "app", "खोलो", "खोल", "करो", "कर", "दो", "एक", "बनाओ", "शुरू",
            "antigravity", "agy", "expert", "codex", "intelligent", "opencode", "claude", "zcode",
            "dsh", "api", "key", "apikey", "fast", "z", "code"
        )
        return tokens.all { it in allowedWords }
    }

    internal fun extractAgentFromCreateCommand(raw: String): com.example.gemini.domain.model.AgentKind? {
        val norm = raw.lowercase(Locale.ROOT).replace(Regex("""[^\p{L}\p{N}\s_-]+"""), " ").trim()
        if (norm.contains("open code") || norm.contains("opencode")) return com.example.gemini.domain.model.AgentKind.OPENCODE
        if (norm.contains("z code") || norm.contains("zcode")) return com.example.gemini.domain.model.AgentKind.ZCODE
        if (norm.contains("api key") || norm.contains("apikey")) return com.example.gemini.domain.model.AgentKind.API_KEY
        for (tok in norm.split(Regex("\\s+"))) {
            parseAgentKind(tok)?.let { return it }
        }
        return null
    }

    data class QuestionActionResult(
        val success: Boolean,
        val message: String
    )

    private var lastSentPrompt: String = ""
    private var lastSentTime: Long = 0L
    private val recentTaskRecords = mutableListOf<ChatQuestionnaireHelper.RecentTaskRecord>()

    private fun findActivePendingQuestion(vm: ChatViewModel): com.example.gemini.ui.agents.PendingQuestion? {
        val conv = vm.currentConversation.value
        val direct = com.example.gemini.ui.agents.findPendingQuestion(
            conv?.agent ?: com.example.gemini.domain.model.AgentKind.AGY,
            vm.messages.value
        )
        if (direct != null) return direct
        // Also check AGY backend directly in case active screen was Voice Session
        val agyMsgs = vm.agyBackend.messages.value
        return com.example.gemini.ui.agents.findPendingQuestion(
            com.example.gemini.domain.model.AgentKind.AGY,
            agyMsgs
        )
    }

    fun getActivePendingQuestionnaire(): com.example.gemini.domain.model.ChoiceQuestionnaire? {
        val vm = viewModel ?: return null
        return findActivePendingQuestion(vm)?.toolCall?.questionnaire
    }

    suspend fun answerActiveChatQuestion(
        answer: String,
        action: String = "submit"
    ): QuestionActionResult = withContext(Dispatchers.Main) {
        val vm = viewModel ?: return@withContext QuestionActionResult(false, "App chat is not connected.")
        var pq = findActivePendingQuestion(vm)
        if (pq == null) {
            // If active project chat is in another thread, try switching to it once
            val projSessionId = AuraAgentEventBus.activeProject.value.sessionId
            val currentId = vm.currentConversation.value?.id
            if (projSessionId.isNotBlank() && projSessionId != currentId) {
                vm.selectConversation(projSessionId)
                delay(450L)
                pq = findActivePendingQuestion(vm)
            }
        }
        if (pq == null || pq.toolCall.questionnaire == null) {
            return@withContext QuestionActionResult(false, "No pending Questionnaire card is currently open in the active chat.")
        }
        val qn = pq.toolCall.questionnaire!!
        val actLower = action.trim().lowercase(Locale.ROOT)
        if (actLower == "inspect") {
            return@withContext QuestionActionResult(
                true,
                "Active Questionnaire:\n" + ChatQuestionnaireHelper.formatPendingQuestionnairePrompt(qn)
            )
        }

        val convId = vm.currentConversation.value?.id
        if (convId != null) {
            isNewChatDraft = false
            explicitlySelectedChatId = convId
            closeOverlaysForChatNavigation()
            internalNavCommand.value = InternalNavCommand(
                id = navCommandSeq.incrementAndGet(),
                target = AppNavigationRouter.NavTarget.Modal("CLOSE_OVERLAYS", "Chat Screen")
            )
            requestViewMode("CHAT")
            requestSwitchToChatTab.value = true
        }

        if (actLower == "cancel") {
            vm.cancelUserChoices(pq.toolCall, pq.messageId)
            delay(150L)
            return@withContext QuestionActionResult(true, "Cancelled the questionnaire '${qn.title}'.")
        }

        val built = ChatQuestionnaireHelper.buildSubmission(answer, qn, actLower.ifBlank { "submit" })
        if (!built.success) {
            return@withContext QuestionActionResult(false, built.errorMessage)
        }

        if (built.skipped) {
            vm.skipUserChoices(pq.toolCall, pq.messageId, built.responses)
            delay(150L)
            return@withContext QuestionActionResult(true, "Skipped the questionnaire '${qn.title}' so the agent can proceed.")
        }

        vm.submitUserChoices(pq.toolCall, pq.messageId, built.responses, built.summaryDisplay)
        delay(180L)
        val remaining = findActivePendingQuestion(vm)
        val verifiedCleared = remaining == null || remaining.toolCall.id != pq.toolCall.id
        val labelsStr = built.matchedLabels.joinToString(", ").ifBlank { answer }
        return@withContext if (verifiedCleared) {
            QuestionActionResult(true, "Selected & submitted '$labelsStr' on '${qn.title}'. The agent is continuing now.")
        } else {
            QuestionActionResult(true, "Submitted '$labelsStr' on '${qn.title}'.")
        }
    }

    private fun isPortOpen(port: Int): Boolean {
        return try {
            java.net.Socket().use { socket ->
                socket.connect(java.net.InetSocketAddress("127.0.0.1", port), 200)
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Natively creates a dedicated new chat thread inside Aura and dispatches the task prompt directly.
     * Prevents duplicate execution, prompt looping, or leaking wrapper strings.
     */
    suspend fun startNewChatTask(prompt: String): String = withContext(Dispatchers.Main) {
        val vm = viewModel ?: return@withContext "Error: App chat is not connected. Open the chat screen first."
        val cleanPrompt = sanitizeTaskPrompt(prompt)
        if (cleanPrompt.isBlank()) return@withContext "Error: Task prompt cannot be empty."

        // Never send a pure "open new antigravity chat" command as the first user message or title.
        if (isPureCreateNewChatCommand(cleanPrompt)) {
            val agentHint = extractAgentFromCreateCommand(cleanPrompt)?.name
            Log.i(TAG, "Intercepted pure create-new-chat command in startNewChatTask: '$cleanPrompt' (agent=$agentHint)")
            return@withContext startNewChat(agentHint)
        }

        // Prevent duplicate chats when an existing Website Discovery session awaits confirmation ('haan build karo' / 'build karo')
        val activeDiscoveryId = com.example.gemini.data.website.WebsiteDiscoverySession.activeDiscoveryChatId()
        if (activeDiscoveryId != null &&
            com.example.gemini.data.website.WebsiteDiscoverySession.matchesBuildConfirmation(cleanPrompt, summaryShown = true)
        ) {
            Log.i(TAG, "Routing website build confirmation directly to existing Discovery chat $activeDiscoveryId")
            val switched = openChatById(activeDiscoveryId)
            val confirmReply = if (switched.success) {
                sendMessageToChat(cleanPrompt, target = "CURRENT", autoSend = true)
            } else {
                sendMessageToChat(cleanPrompt, target = activeDiscoveryId, autoSend = true)
            }
            return@withContext "Existing website chat khol kar build confirmation bhej diya hai: $confirmReply"
        }

        val lowerPrompt = cleanPrompt.lowercase()
        val capabilityPhrases = listOf(
            "tum kya kya kar sakte ho", "kya kar sakte ho", "capabilities", "what can you do", "help me understand"
        )
        if (capabilityPhrases.any { lowerPrompt.contains(it) }) {
            Log.w(TAG, "Blocked capability query from executing as code task: $cleanPrompt")
            return@withContext "Ye ek question hai, koi coding task nahi. Kripya aawaz me natural jawab dein."
        }

        val now = System.currentTimeMillis()
        recentTaskRecords.removeAll { (now - it.createdAtMs) > 300_000L }

        val activePending = findActivePendingQuestion(vm)
        when (val decision = ChatQuestionnaireHelper.evaluateTaskCreation(
            cleanPrompt = cleanPrompt,
            activeQuestionnaire = activePending?.toolCall?.questionnaire,
            recentTasks = recentTaskRecords,
            nowMs = now
        )) {
            is ChatQuestionnaireHelper.TaskCreationDecision.AnswerPendingQuestion -> {
                Log.i(TAG, "Intercepted startNewChatTask -> answering active Questionnaire instead: $cleanPrompt")
                return@withContext answerActiveChatQuestion(decision.rawAnswer, "submit").message
            }
            is ChatQuestionnaireHelper.TaskCreationDecision.ReuseExistingTask -> {
                Log.w(TAG, "Duplicate chat task blocked (${decision.reason}): reusing session ${decision.record.sessionId}")
                openChatById(decision.record.sessionId)
                return@withContext if (activePending?.toolCall?.questionnaire != null) {
                    "Ye task pehle se active chat mein chal raha hai aur ek Questionnaire waiting par hai:\n" +
                        ChatQuestionnaireHelper.formatPendingQuestionnairePrompt(activePending.toolCall.questionnaire)
                } else {
                    "Ye task pehle se active chat mein chal raha hai (duplicate chat nahi banayi). Aap 'status kya hai' poochh sakte hain ya 'send_task_update' use kar sakte hain."
                }
            }
            ChatQuestionnaireHelper.TaskCreationDecision.CreateNewTask -> Unit
        }

        if (cleanPrompt == lastSentPrompt && (now - lastSentTime < 25_000L)) {
            Log.w(TAG, "Duplicate prompt blocked by guard: $cleanPrompt")
            return@withContext "Ye task already chal raha hai. Aap 'status kya hai' poochh sakte hain."
        }

        // Guard against queue storm: if currently streaming, don't spam sendMessage into queue
        if (vm.isStreaming.value) {
            Log.w(TAG, "Currently streaming, blocking duplicate task prompt from queueing")
            return@withContext "Abhi ek task actively chal raha hai. Kripya thoda wait karein ya 'status kya hai' poochhein."
        }

        lastSentPrompt = cleanPrompt
        lastSentTime = now

        // Voice only hands off. A website request from voice must enter chat DISCOVERY, not start building.
        val dispatchPrompt = if (!cleanPrompt.startsWith("[WEBSITE DISCOVERY MODE]") &&
            !cleanPrompt.contains("[BUILD MODE APPROVED]") && isWebsiteBuildRequest(cleanPrompt)
        ) {
            com.example.gemini.data.prompt.AuraPromptBuilder.websiteDiscoveryKickoff(cleanPrompt)
        } else cleanPrompt

        try {
            // 1. Natively create a fresh new chat session in Kotlin FIRST (no wrapper text injected)
            isNewChatDraft = false
            closeOverlaysForChatNavigation()
            internalNavCommand.value = InternalNavCommand(
                id = navCommandSeq.incrementAndGet(),
                target = AppNavigationRouter.NavTarget.Modal("CLOSE_OVERLAYS", "Chat Screen")
            )
            AuraAgentEventBus.resetQuestionDedupe()
            vm.startNewChat()
            explicitlySelectedChatId = vm.currentConversation.value?.id ?: "__NEW_CHAT_TASK__"
            requestViewMode("CHAT")
            requestSwitchToChatTab.value = true
            _lastActiveChatTitle.value = "New Chat"

            delay(350L) // Allow new conversation session to bind

            val conv = vm.currentConversation.value
            if (conv != null) {
                explicitlySelectedChatId = conv.id
                if (dispatchPrompt.startsWith("[WEBSITE DISCOVERY MODE]")) {
                    com.example.gemini.data.website.WebsiteDiscoverySession.start(conv.id, dispatchPrompt)
                }
                recentTaskRecords += ChatQuestionnaireHelper.RecentTaskRecord(
                    sessionId = conv.id,
                    prompt = cleanPrompt,
                    tokens = ChatQuestionnaireHelper.tokenizeTaskIntent(cleanPrompt),
                    createdAtMs = now
                )
                while (recentTaskRecords.size > 20) recentTaskRecords.removeAt(0)
            }
            val initialMsgCount = vm.messages.value.size
            Log.i(TAG, "Sending clean task prompt directly to new chat: $cleanPrompt")

            // Update active project context immediately for cross-screen continuity
            if (conv != null) {
                val inferredProj = com.example.gemini.data.website.WebsiteDiscoverySession.extractCleanTitle(cleanPrompt, 48)
                AuraAgentEventBus.updateActiveProject { prev ->
                    prev.copy(
                        sessionId = conv.id,
                        projectName = inferredProj,
                        requirementsSummary = com.example.gemini.data.website.WebsiteDiscoverySession.extractCleanTitle(cleanPrompt, 280),
                        workspaceDir = conv.workspaceUri.removePrefix("file://")
                    )
                }
                persistConversationMetadata(
                    sessionId = conv.id,
                    title = inferredProj,
                    projectName = inferredProj,
                    projectPath = conv.workspaceUri.removePrefix("file://"),
                    summary = com.example.gemini.data.website.WebsiteDiscoverySession.extractCleanTitle(cleanPrompt, 200)
                )
            }

            // 2. Dispatch clean prompt directly to the CA session; do not stall VA polling partial text
            vm.sendMessage(dispatchPrompt)

            // Brief pause only to catch immediate dispatch failures
            val waitStart = System.currentTimeMillis()
            while (System.currentTimeMillis() - waitStart < 750L) {
                val lastMsg = vm.messages.value.lastOrNull()
                if (lastMsg != null &&
                    lastMsg.role == MessageRole.ASSISTANT &&
                    lastMsg.content.isNotBlank() &&
                    vm.messages.value.size > initialMsgCount &&
                    !vm.isStreaming.value
                ) {
                    return@withContext lastMsg.content
                }
                delay(150L)
            }

            val sid = conv?.id ?: "active"
            val title = conv?.title?.ifBlank { "New Chat" } ?: "New Chat"
            return@withContext "[DELEGATED_TO_CA_WAIT] sessionId=$sid chat='$title' — Task started in Chat Agent. Give ONLY 1 crisp acknowledgement sentence ('Chat mein start kar diya hai, result ya sawaal aane par bataunga') and wait for ChatCompletionMonitor."
        } catch (e: Exception) {
            clearPromptCache()
            Log.e(TAG, "Error starting new chat task: ${e.message}", e)
            return@withContext "Error: ${e.message}"
        }
    }

    data class AdvancedDispatchResult(
        val success: Boolean,
        val conversationId: String?,
        val agentLabel: String,
        val immediateReply: String? = null,
        val message: String
    )

    /** Voice/calling-mode: current active model + agent summary. */
    fun getCurrentModelSummary(): String {
        val vm = viewModel ?: return "unknown"
        val models = vm.availableModels.value
        val currentId = vm.selectedModelId.value
        val current = models.firstOrNull { it.id == currentId }
        val agentLabel = vm.currentConversation.value?.agent?.let { formatAgentLabel(it) } ?: "current agent"
        return "${current?.displayName?.takeIf { it.isNotBlank() } ?: currentId.ifBlank { "default" }} ($agentLabel)"
    }

    fun listAvailableModelNames(limit: Int = 12): List<String> =
        viewModel?.availableModels?.value.orEmpty()
            .map { it.displayName.ifBlank { it.id } }
            .filter { it.isNotBlank() }
            .distinct()
            .take(limit)

    /** Voice/calling-mode: fuzzy model switch by spoken name (works even while in call mode). */
    suspend fun selectModelByVoice(query: String): Pair<Boolean, String> = withContext(Dispatchers.Main) {
        val vm = viewModel ?: return@withContext (false to "App chat is not connected yet.")
        val raw = query.trim()
        if (raw.isBlank()) return@withContext (false to "Model ka naam batao.")
        val models = vm.availableModels.value
        if (models.isEmpty()) {
            return@withContext (false to "Abhi model list load nahi hui. Chat screen kholo aur model list load hone do.")
        }
        fun norm(s: String): String = s.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]+"), "")
        val q = norm(raw)
        val exact = models.firstOrNull { norm(it.id) == q || norm(it.displayName) == q }
        val contains = exact ?: models.firstOrNull {
            val idN = norm(it.id)
            val dnN = norm(it.displayName)
            q.isNotBlank() && (idN.contains(q) || dnN.contains(q))
        }
        val tokens = raw.lowercase(Locale.ROOT)
            .split(Regex("[\\s_-]+"))
            .map { norm(it) }
            .filter { it.length >= 2 }
        val tokenMatch = contains ?: models.firstOrNull { m ->
            val hay = norm(m.id + " " + m.displayName)
            tokens.isNotEmpty() && tokens.all { hay.contains(it) }
        }
        val chosen = tokenMatch ?: return@withContext (
            false to ("Model '$raw' nahi mila. Available: " + models.take(8).joinToString(", ") { it.displayName.ifBlank { it.id } })
        )
        return@withContext try {
            vm.selectModel(chosen.id)
            val label = chosen.displayName.ifBlank { chosen.id }
            true to "Model switch ho gaya: $label"
        } catch (e: Exception) {
            false to "Model switch fail: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    /** Voice/calling-mode: switch the active agent/provider by spoken name. */
    suspend fun switchAgentByVoice(rawAgent: String): Pair<Boolean, String> = withContext(Dispatchers.Main) {
        val vm = viewModel ?: return@withContext (false to "App chat is not connected yet.")
        val agent = parseAgentKind(rawAgent) ?: return@withContext (false to "Agent '$rawAgent' samajh nahi aaya. Options: Antigravity, OpenCode, Codex, Claude, ZCode, DSH, API Key.")
        return@withContext try {
            vm.switchAgentPreference(agent)
            true to "Agent switch ho gaya: ${formatAgentLabel(agent)}"
        } catch (e: Exception) {
            false to "Agent switch fail: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    fun parseAgentKind(raw: String?): com.example.gemini.domain.model.AgentKind? {
        val clean = raw?.trim()?.lowercase(Locale.ROOT)?.replace(Regex("[\\s_-]+"), "") ?: return null
        if (clean.isBlank()) return null
        return when (clean) {
            "antigravity", "agy", "expert" -> com.example.gemini.domain.model.AgentKind.AGY
            "claude", "deep", "deepmode" -> com.example.gemini.domain.model.AgentKind.CLAUDE
            "opencode", "fast", "aurafreemodels", "freemodels" -> com.example.gemini.domain.model.AgentKind.OPENCODE
            "codex", "intelligent" -> com.example.gemini.domain.model.AgentKind.CODEX
            "zcode" -> com.example.gemini.domain.model.AgentKind.ZCODE
            "freebuff" -> com.example.gemini.domain.model.AgentKind.FREEBUFF
            "qwen" -> com.example.gemini.domain.model.AgentKind.QWEN
            "kilo" -> com.example.gemini.domain.model.AgentKind.KILO
            "goose" -> com.example.gemini.domain.model.AgentKind.GOOSE
            "dsh", "openauraide" -> com.example.gemini.domain.model.AgentKind.DSH
            "apikey", "api" -> com.example.gemini.domain.model.AgentKind.API_KEY
            else -> com.example.gemini.domain.model.AgentKind.entries.firstOrNull {
                it.name.equals(raw.trim(), ignoreCase = true) ||
                    it.tierTitle.equals(raw.trim(), ignoreCase = true)
            }
        }
    }

    fun listAvailableAgentLabels(): List<String> {
        val enabled = viewModel?.enabledAgents?.value.orEmpty()
        val list = if (enabled.isNotEmpty()) enabled else com.example.gemini.domain.model.AgentKind.entries.filterNot { it.isLegacy }
        return list.map { formatAgentLabel(it) }
    }

    fun isAdvancedAgentStreaming(): Boolean = viewModel?.isStreaming?.value == true

    fun resolveAdvancedAgent(
        preferred: com.example.gemini.domain.model.AgentKind? = null
    ): com.example.gemini.domain.model.AgentKind {
        val vm = viewModel
        val enabled = vm?.enabledAgents?.value.orEmpty()
        return preferred?.takeIf { enabled.isEmpty() || it in enabled }
            ?: com.example.gemini.data.jarvis.JarvisPreferences.agentKind?.takeIf { enabled.isEmpty() || it in enabled }
            ?: vm?.newChatAgent?.value?.takeIf { it in enabled }
            ?: if (com.example.gemini.domain.model.AgentKind.AGY in enabled) com.example.gemini.domain.model.AgentKind.AGY
            else enabled.firstOrNull() ?: com.example.gemini.domain.model.AgentKind.AGY
    }

    fun formatAgentLabel(agent: com.example.gemini.domain.model.AgentKind): String = when (agent) {
        com.example.gemini.domain.model.AgentKind.AGY -> "Antigravity"
        com.example.gemini.domain.model.AgentKind.CLAUDE -> "Claude"
        com.example.gemini.domain.model.AgentKind.OPENCODE -> "OpenCode"
        com.example.gemini.domain.model.AgentKind.CODEX -> "Codex"
        com.example.gemini.domain.model.AgentKind.ZCODE -> "ZCode"
        com.example.gemini.domain.model.AgentKind.FREEBUFF -> "Freebuff"
        com.example.gemini.domain.model.AgentKind.QWEN -> "Qwen Code"
        com.example.gemini.domain.model.AgentKind.KILO -> "Kilo"
        com.example.gemini.domain.model.AgentKind.GOOSE -> "Goose"
        com.example.gemini.domain.model.AgentKind.DSH -> "DSH"
        com.example.gemini.domain.model.AgentKind.API_KEY -> "API Key"
    }

    /**
     * Dispatches a spoken request from Voice Mode's Advanced / Smart Advanced mode directly into a
     * Chat Agent conversation (keeping the user on the Voice screen and keeping ChatCompletionMonitor
     * active so the reply is relayed back in Gemini Live's natural human voice).
     * Supports optional [preferredModelId] and mid-turn [interruptAndMerge].
     */
    suspend fun sendToAdvancedAgentChat(
        prompt: String,
        existingConvId: String? = null,
        preferredAgent: com.example.gemini.domain.model.AgentKind? = null,
        forceNew: Boolean = false,
        preferredModelId: String? = null,
        interruptAndMerge: Boolean = false,
        previousInstruction: String? = null
    ): AdvancedDispatchResult = withContext(Dispatchers.Main) {
        val vm = viewModel ?: return@withContext AdvancedDispatchResult(
            success = false,
            conversationId = existingConvId,
            agentLabel = "Agent",
            message = "Error: App chat is not connected yet."
        )
        val cleanNewPrompt = sanitizeTaskPrompt(prompt)
        if (cleanNewPrompt.isBlank()) {
            return@withContext AdvancedDispatchResult(
                success = false,
                conversationId = existingConvId,
                agentLabel = formatAgentLabel(resolveAdvancedAgent(preferredAgent)),
                message = "Error: Empty task prompt."
            )
        }

        val chosenAgent = resolveAdvancedAgent(preferredAgent)
        val agentLabel = formatAgentLabel(chosenAgent)

        val didInterruptMerge = interruptAndMerge && vm.isStreaming.value
        if (didInterruptMerge) {
            runCatching { vm.stopStreaming() }
            val stopDeadline = System.currentTimeMillis() + 900L
            while (vm.isStreaming.value && System.currentTimeMillis() < stopDeadline) {
                delay(60L)
            }
            clearPromptCache()
        }

        val cleanPrompt = if (didInterruptMerge && !previousInstruction.isNullOrBlank()) {
            val prev = previousInstruction.trim()
            if (prev.equals(cleanNewPrompt, ignoreCase = true)) cleanNewPrompt
            else "$prev\n\n[UPDATED / ADDITIONAL INSTRUCTION]: $cleanNewPrompt"
        } else {
            cleanNewPrompt
        }

        val now = System.currentTimeMillis()
        if (!didInterruptMerge && cleanPrompt == lastSentPrompt && (now - lastSentTime < 8_000L)) {
            return@withContext AdvancedDispatchResult(
                success = true,
                conversationId = existingConvId,
                agentLabel = agentLabel,
                message = "[ADVANCED_MODE_DUPLICATE] Same request was just sent to $agentLabel. Wait silently for the reply."
            )
        }

        if (vm.isStreaming.value) {
            return@withContext AdvancedDispatchResult(
                success = false,
                conversationId = existingConvId,
                agentLabel = agentLabel,
                message = "$agentLabel abhi pichhle task par kaam kar raha hai. Interrupt-merge ke liye interrupt_and_merge=true pass karein."
            )
        }

        // Answer pending questionnaire in the active advanced chat instead of creating a duplicate turn
        val activePending = findActivePendingQuestion(vm)
        if (!didInterruptMerge && activePending?.toolCall?.questionnaire != null && !forceNew &&
            !existingConvId.isNullOrBlank() && vm.currentConversation.value?.id == existingConvId
        ) {
            val ans = answerActiveChatQuestion(cleanPrompt, "submit")
            return@withContext AdvancedDispatchResult(
                success = ans.success,
                conversationId = existingConvId,
                agentLabel = agentLabel,
                message = ans.message
            )
        }

        lastSentPrompt = cleanPrompt
        lastSentTime = now

        try {
            val existingConv = if (!forceNew && !existingConvId.isNullOrBlank() && existingConvId != activeVoiceConvId) {
                vm.allConversations.value.firstOrNull { it.id == existingConvId }
            } else null
            val canReuse = existingConv != null && (preferredAgent == null || existingConv.agent == chosenAgent)

            if (canReuse && existingConv != null) {
                if (vm.currentConversation.value?.id != existingConv.id) {
                    vm.selectConversation(existingConv.id, existingConv.agent)
                    delay(180L)
                }
            } else {
                isNewChatDraft = false
                vm.startNewChat(chosenAgent)
                delay(280L)
            }

            if (!preferredModelId.isNullOrBlank()) {
                val targetQ = preferredModelId.trim().lowercase(Locale.ROOT)
                val models = vm.availableModels.value
                val matchedModel = models.firstOrNull { it.id.equals(preferredModelId.trim(), ignoreCase = true) }
                    ?: models.firstOrNull { it.displayName.equals(preferredModelId.trim(), ignoreCase = true) }
                    ?: models.firstOrNull {
                        it.id.lowercase(Locale.ROOT).contains(targetQ) ||
                            it.displayName.lowercase(Locale.ROOT).contains(targetQ)
                    }
                if (matchedModel != null) {
                    runCatching { vm.selectModel(matchedModel.id) }
                    delay(80L)
                }
            }

            // Do NOT switch away from Voice Mode — user stays in Voice Mode and hears the reply in human voice.
            val beforeConvId = vm.currentConversation.value?.id
            val initialMsgCount = vm.messages.value.size
            val convBefore = vm.currentConversation.value
            val effectiveLabel = convBefore?.agent?.let { formatAgentLabel(it) } ?: agentLabel

            vm.sendMessage(cleanPrompt)

            // Briefly wait for the conversation ID to materialize and catch instant replies/errors.
            var resolvedConvId = beforeConvId
            val waitStart = System.currentTimeMillis()
            while (System.currentTimeMillis() - waitStart < 700L) {
                val cur = vm.currentConversation.value
                if (cur != null && cur.id != activeVoiceConvId) {
                    resolvedConvId = cur.id
                }
                val lastMsg = vm.messages.value.lastOrNull()
                if (lastMsg != null &&
                    lastMsg.role == MessageRole.ASSISTANT &&
                    lastMsg.content.isNotBlank() &&
                    vm.messages.value.size > initialMsgCount &&
                    !vm.isStreaming.value
                ) {
                    return@withContext AdvancedDispatchResult(
                        success = true,
                        conversationId = resolvedConvId,
                        agentLabel = effectiveLabel,
                        immediateReply = lastMsg.content,
                        message = lastMsg.content
                    )
                }
                delay(140L)
            }

            if (resolvedConvId == activeVoiceConvId) resolvedConvId = null
            return@withContext AdvancedDispatchResult(
                success = true,
                conversationId = resolvedConvId,
                agentLabel = effectiveLabel,
                message = "[ADVANCED_MODE_DISPATCHED] agent=$effectiveLabel sessionId=${resolvedConvId ?: "pending"} — Request sent to $effectiveLabel Chat Agent. Do NOT speak any acknowledgement or filler; wait silently for [ADVANCED_AGENT_REPLY]."
            )
        } catch (e: Exception) {
            clearPromptCache()
            Log.e(TAG, "Error in sendToAdvancedAgentChat: ${e.message}", e)
            return@withContext AdvancedDispatchResult(
                success = false,
                conversationId = existingConvId,
                agentLabel = agentLabel,
                message = "Error sending to $agentLabel: ${e.message}"
            )
        }
    }

    /**
     * Natively sends a message to chat without requiring Android accessibility or Screen Share.
     * Can send to the current chat, create a new chat, or target a specific chat by ID or title.
     */
    suspend fun sendMessageToChat(
        message: String,
        target: String = "CURRENT",
        autoSend: Boolean = true
    ): String = withContext(Dispatchers.Main) {
        val vm = viewModel ?: return@withContext "Error: App chat is not connected."
        val text = sanitizeTaskPrompt(message)
        if (text.isBlank()) return@withContext "Error: Message cannot be empty."

        if (isPureCreateNewChatCommand(text)) {
            val agentHint = extractAgentFromCreateCommand(text)?.name
            return@withContext startNewChat(agentHint)
        }

        when (target.trim().uppercase()) {
            "NEW" -> {
                isNewChatDraft = false
                closeOverlaysForChatNavigation()
                internalNavCommand.value = InternalNavCommand(
                    id = navCommandSeq.incrementAndGet(),
                    target = AppNavigationRouter.NavTarget.Modal("CLOSE_OVERLAYS", "Chat Screen")
                )
                AuraAgentEventBus.resetQuestionDedupe()
                vm.startNewChat()
                explicitlySelectedChatId = vm.currentConversation.value?.id ?: "__NEW_CHAT_TASK__"
                requestViewMode("CHAT")
                requestSwitchToChatTab.value = true
                _lastActiveChatTitle.value = "New Chat"
                if (autoSend) {
                    delay(350L)
                    vm.currentConversation.value?.id?.let { explicitlySelectedChatId = it }
                    vm.currentConversation.value?.id?.let { id ->
                        if (text.startsWith("[WEBSITE DISCOVERY MODE]")) {
                            com.example.gemini.data.website.WebsiteDiscoverySession.start(id, text)
                        }
                    }
                    vm.sendMessage(text)
                    clearPromptCache()
                    "Message bhej diya hai."
                } else {
                    vm.currentConversation.value?.id?.let { explicitlySelectedChatId = it }
                    "Nayi chat ready hai."
                }
            }
            "CURRENT", "ACTIVE", "VOICE", "" -> {
                val activePending = findActivePendingQuestion(vm)
                if (activePending?.toolCall?.questionnaire != null &&
                    autoSend &&
                    ChatQuestionnaireHelper.isQuestionnaireClickPhrase(text, text, activePending.toolCall.questionnaire)
                ) {
                    return@withContext answerActiveChatQuestion(text, "submit").message
                }
                isNewChatDraft = false
                closeOverlaysForChatNavigation()
                internalNavCommand.value = InternalNavCommand(
                    id = navCommandSeq.incrementAndGet(),
                    target = AppNavigationRouter.NavTarget.Modal("CLOSE_OVERLAYS", "Chat Screen")
                )
                ensureConversationExists(vm)
                explicitlySelectedChatId = vm.currentConversation.value?.id
                requestViewMode("CHAT")
                requestSwitchToChatTab.value = true
                if (autoSend) {
                    vm.currentConversation.value?.id?.let { id ->
                        if (text.startsWith("[WEBSITE DISCOVERY MODE]")) {
                            com.example.gemini.data.website.WebsiteDiscoverySession.start(id, text)
                        }
                    }
                    vm.sendMessage(text)
                    clearPromptCache()
                    "Message bhej diya hai."
                } else {
                    "Switched to current chat."
                }
            }
            else -> {
                val switchRes = openChatByName(target)
                if (switchRes.success) {
                    if (autoSend) {
                        delay(150L)
                        vm.sendMessage(text)
                        clearPromptCache()
                        "Chat '${switchRes.matchedTitle ?: target}' open karke message bhej diya hai."
                    } else {
                        switchRes.message
                    }
                } else {
                    switchRes.message
                }
            }
        }
    }

    /**
     * Delegates complex In-Built Browser DOM manipulation/automation to the main Chat AI runner
     * (which holds full `browser_mcp` capabilities: `browser_eval_js`, `browser_batch`,
     * `browser_read_page`, `browser_find`, `browser_computer`) while keeping the active
     * browser session intact and avoiding Website Discovery mode.
     */
    suspend fun delegateBrowserTaskToChat(
        instruction: String,
        keepBrowserOpen: Boolean = true,
        windowMode: String? = null,
        resetSession: Boolean = false
    ): String {
        val resolvedMode = when {
            !windowMode.isNullOrBlank() -> windowMode
            keepBrowserOpen -> "floating"
            else -> "background"
        }
        return BrowserControlOrchestrator.delegateTask(
            instruction = instruction,
            windowMode = resolvedMode,
            resetSession = resetSession
        )
    }

    /**
     * Lists recent saved conversations and projects with metadata (ID, title, project name/path, summary)
     * across both live ViewModel sessions and persistent SQLite ChatDatabase (including message content search).
     */
    suspend fun listRecentChats(query: String? = null, limit: Int = 15): String = withContext(Dispatchers.IO) {
        val vm = viewModel ?: return@withContext "Chat system is not available."
        val boundedLimit = limit.coerceIn(1, 30)
        val db = runCatching { com.example.gemini.data.database.ChatDatabase.getInstance(vm.getApplication()) }.getOrNull()
        val dbMatches = runCatching { db?.searchSessions(query, boundedLimit) ?: emptyList() }.getOrDefault(emptyList())
        val dbById = dbMatches.associateBy { it.id }

        val allMem = vm.allConversations.value
        val q = query?.trim()?.lowercase()
        val memMatches = if (!q.isNullOrBlank()) {
            allMem.filter { conv ->
                conv.title.lowercase().contains(q) ||
                conv.summary?.lowercase()?.contains(q) == true ||
                conv.workspaceUri.lowercase().contains(q) ||
                conv.id.lowercase().contains(q)
            }
        } else {
            allMem
        }

        val combinedIds = LinkedHashSet<String>()
        val combinedConvs = mutableListOf<Conversation>()
        for (c in memMatches) {
            if (combinedIds.add(c.id)) combinedConvs.add(c)
        }
        for (meta in dbMatches) {
            if (combinedIds.add(meta.id)) combinedConvs.add(meta.toConversation())
        }

        val results = combinedConvs.sortedByDescending { it.updatedAt }.take(boundedLimit)
        if (results.isEmpty()) {
            return@withContext if (query.isNullOrBlank()) "No conversations found in the app."
            else "No chats found matching '$query'."
        }

        val timeFormat = SimpleDateFormat("MMM d, h:mm a", Locale.getDefault())
        val sb = StringBuilder("Found ${results.size} recent chats:\n")
        results.forEachIndexed { idx, c ->
            val meta = dbById[c.id]
            val dateStr = timeFormat.format(Date(c.updatedAt))
            val resolvedAgent = parseAgentKind(meta?.agent)?.let {
                if (allMem.any { m -> m.id == c.id }) c.agent else it
            } ?: c.agent
            sb.append("${idx + 1}. [${c.id}] \"${c.title}\" [Agent: ${formatAgentLabel(resolvedAgent)}]")
            val projectLabel = meta?.projectName?.takeIf { it.isNotBlank() }
                ?: c.workspaceUri.removePrefix("file://").trimEnd('/').substringAfterLast('/').takeIf { it.isNotBlank() }
            if (!projectLabel.isNullOrBlank()) {
                sb.append(" [Project: $projectLabel]")
            }
            val summaryText = c.summary?.takeIf { it.isNotBlank() } ?: meta?.summary.orEmpty()
            if (summaryText.isNotBlank()) {
                sb.append(" - Summary: ${summaryText.take(90)}")
            }
            sb.append(" ($dateStr)\n")
        }
        sb.toString().trim()
    }

    /**
     * Opens a specific chat on screen by its exact/partial ID, title, project name, or message keyword.
     * Closes the Drawer and In-Built Browser cleanly while keeping Voice active.
     */
    suspend fun openChatById(chatId: String, stayInVoice: Boolean = false): ChatSwitchResult {
        val vm = viewModel ?: return ChatSwitchResult(false, "Chat system is not available.")
        val query = chatId.trim()
        if (query.isBlank()) return ChatSwitchResult(false, "Please specify a chat ID to open.")

        val all = vm.allConversations.value
        var matched = all.firstOrNull { it.id == query || it.id.startsWith(query) }
            ?: all.firstOrNull { it.title.equals(query, ignoreCase = true) }
            ?: all.firstOrNull { it.title.contains(query, ignoreCase = true) || it.workspaceUri.contains(query, ignoreCase = true) }

        if (matched == null) {
            val dbHit = withContext(Dispatchers.IO) {
                runCatching {
                    val db = com.example.gemini.data.database.ChatDatabase.getInstance(vm.getApplication())
                    db.getSessionMetadata(query) ?: db.searchSessions(query, 1).firstOrNull()
                }.getOrNull()
            }
            if (dbHit != null) {
                matched = dbHit.toConversation()
            }
        }

        if (matched == null) {
            return ChatSwitchResult(false, "Could not find a chat matching '$chatId'.")
        }

        val pinned = runCatching {
            com.example.gemini.data.preferences.AuraCustomizePreferences
                .getPinnedConversationIds(vm.getApplication())
                .contains(matched.id)
        }.getOrDefault(false)
        return navigateToChatAndVerify(vm, matched, pinned, stayInVoice = stayInVoice)
    }

    internal fun mergeVoiceTranscriptChunks(prev: String, chunk: String): String {
        if (prev.isBlank()) return chunk
        if (chunk.isBlank()) return prev
        val prevTrimmed = prev.trim()
        val chunkTrimmed = chunk.trim()
        if (prevTrimmed == chunkTrimmed) return prev
        if (prevTrimmed.length >= 3 && chunk.trimStart().startsWith(prevTrimmed)) {
            return chunk.trimStart()
        }
        if (chunkTrimmed.length >= 4 && prevTrimmed.endsWith(chunkTrimmed)) {
            return prev
        }
        val maxOverlap = minOf(prev.length, chunk.length)
        for (overlap in maxOverlap downTo 4) {
            if (prev.endsWith(chunk.substring(0, overlap))) {
                val prevAtWordBoundary = (overlap == prev.length || prev[prev.length - overlap - 1].isWhitespace())
                val chunkContainsSpace = chunk.substring(0, overlap).any { it.isWhitespace() }
                if (prevAtWordBoundary || chunkContainsSpace) {
                    return prev + chunk.substring(overlap)
                }
            }
        }
        val prevLast = prev.last()
        val chunkFirst = chunk.first()
        val needsSpace = !prevLast.isWhitespace() && !chunkFirst.isWhitespace() &&
            chunkFirst !in setOf('.', ',', '!', '?', ':', ';', '\'', ')', ']', '”', '"') &&
            (prevLast.isLetterOrDigit() || prevLast in setOf('.', ',', '!', '?', ':', ';', ')', ']', '"'))
        return if (needsSpace) "$prev $chunk" else "$prev$chunk"
    }

    /**
     * Programmatically closes the In-Built Browser, stops WebView media/timers cleanly,
     * and returns to the previous Aura screen without triggering Android Recents or Accessibility Back.
     */
    fun closeInAppBrowser(): String {
        BrowserControlOrchestrator.stop()
        com.example.gemini.ui.browser.FloatingBrowserState.close()
        try {
            com.example.gemini.ui.browser.BrowserSessionManager.instance.closeActiveAndStopMedia()
        } catch (_: Exception) {}

        val returnMode = if (previousNonBrowserMode.isNotBlank() && previousNonBrowserMode != "BROWSER") {
            previousNonBrowserMode
        } else {
            "CHAT"
        }
        requestViewMode(returnMode)
        return "In-Built Browser closed cleanly."
    }

    /**
     * Checks real-time progress of active background tasks, websites, and apps.
     * Checks localhost web servers (port 3000 first, then 3001, 5173, 8080, 8000) and active chat stream.
     * Zero screen share required.
     */
    suspend fun checkActiveTaskStatus(): String = withContext(Dispatchers.IO) {
        val sb = StringBuilder()

        val activeProj = AuraAgentEventBus.activeProject.value
        if (activeProj.isActive) {
            sb.append("Active project: \"${activeProj.projectName.ifBlank { "Current Project" }}\"")
            if (activeProj.previewUrl.isNotBlank()) sb.append(" (Preview: ${activeProj.previewUrl})")
            sb.append("\n")
        }

        // 1. Check background tasks
        val tasks = com.example.gemini.data.jarvis.JarvisTasks.tasks.value
        val activeTasks = tasks.filter { it.active }
        val recentTasks = if (activeTasks.isNotEmpty()) activeTasks else tasks.take(2)
        if (recentTasks.isNotEmpty()) {
            recentTasks.forEach { t ->
                sb.append("Task: \"${t.title}\" (${t.state.label})")
                if (t.note.isNotBlank()) sb.append(" - Progress: ${t.note}")
                if (t.result.isNotBlank()) sb.append(" - Output: ${t.result.take(150)}")
                sb.append("\n")
            }
        }

        // 2. Check Localhost Servers (port 3000 first)
        val commonPorts = listOf(3000, 3001, 5173, 8080, 8000)
        val openPorts = commonPorts.filter { isPortOpen(it) }
        if (openPorts.isNotEmpty()) {
            sb.append("Localhost servers running: ")
            sb.append(openPorts.joinToString(", ") { "http://localhost:$it" })
            sb.append("\n")
        }

        // 3. Check Chat Stream State & Pending Questionnaire
        val vm = viewModel
        if (vm != null) {
            val activePending = findActivePendingQuestion(vm)
            if (activePending?.toolCall?.questionnaire != null) {
                sb.append("Active Chat Questionnaire waiting for user answer:\n")
                sb.append(ChatQuestionnaireHelper.formatPendingQuestionnairePrompt(activePending.toolCall.questionnaire))
                sb.append("\n")
            }
            val isStreaming = vm.isStreaming.value
            val msgs = vm.messages.value
            val lastMsg = msgs.lastOrNull { it.role == MessageRole.ASSISTANT && it.content.isNotBlank() }
            if (isStreaming) {
                sb.append("Currently generating and updating files right now.\n")
            }
            if (lastMsg != null) {
                val structured = formatMessageForExactVoiceRelay(lastMsg, isRunning = isStreaming)
                if (isStreaming) {
                    sb.append("Latest progress:\n").append(structured).append("\n")
                } else {
                    sb.append("Latest agent response:\n").append(structured).append("\n")
                }
            }
        }

        if (sb.isEmpty()) {
            return@withContext "No active tasks or builds are running currently."
        }
        return@withContext sb.toString().trim()
    }

    /**
     * Sends an update, correction, or new feature request to the running project task.
     */
    suspend fun sendTaskUpdate(instruction: String): String = withContext(Dispatchers.Main) {
        val vm = viewModel ?: return@withContext "Error: App chat is not connected."
        if (instruction.isBlank()) return@withContext "Error: Instruction cannot be empty."

        try {
            // Route follow-ups back into the active delegated CA session instead of any stray active chat
            val activeProjSessionId = AuraAgentEventBus.activeProject.value.sessionId.trim()
            val recentRecordId = recentTaskRecords.lastOrNull()?.sessionId.orEmpty().trim()
            val preferredSessionId = activeProjSessionId
                .ifBlank { recentRecordId }
                .ifBlank { explicitlySelectedChatId ?: "" }
            if (preferredSessionId.isNotBlank() &&
                preferredSessionId != "__NEW_CHAT_TASK__" &&
                vm.currentConversation.value?.id != preferredSessionId
            ) {
                openChatById(preferredSessionId)
                delay(200L)
            } else {
                ensureConversationExists(vm)
            }
            val targetConv = vm.currentConversation.value
            val updateMsg = instruction.trim()
            vm.sendMessage(updateMsg)
            return@withContext "Update active chat '${targetConv?.title ?: "Project"}' (${targetConv?.id ?: "active"}) mein bhej diya gaya hai: $instruction"
        } catch (e: Exception) {
            Log.e(TAG, "Error sending task update: ${e.message}", e)
            return@withContext "Error: ${e.message}"
        }
    }

    /**
     * Inspects the internal state of the whole Aura app (chats, background tasks, open servers, active project).
     */
    suspend fun inspectAppState(): String = withContext(Dispatchers.IO) {
        val sb = StringBuilder()
        val vm = viewModel
        val conv = vm?.currentConversation?.value
        val allConvs = vm?.allConversations?.value ?: emptyList()
        sb.append("Current Chat: \"${conv?.title ?: "None"}\"\n")
        sb.append("Total Chats: ${allConvs.size}\n")
        if (allConvs.isNotEmpty()) {
            sb.append("Recent Chats: ")
            sb.append(allConvs.take(4).joinToString(", ") { "\"${it.title}\"" })
            sb.append("\n")
        }

        // Active Tasks
        val tasks = com.example.gemini.data.jarvis.JarvisTasks.tasks.value
        sb.append("Running Tasks (${tasks.count { it.active }} active):\n")
        tasks.take(3).forEach { t ->
            sb.append("- ${t.title}: ${t.state.label} (${t.note.ifBlank { "working" }})\n")
        }

        // Localhost servers
        val ports = listOf(8080, 3000, 5173, 8000)
        val openPorts = ports.filter { isPortOpen(it) }
        if (openPorts.isNotEmpty()) {
            sb.append("Open Local Servers: ")
            sb.append(openPorts.joinToString(", ") { "http://localhost:$it" })
            sb.append("\n")
        }

        // In-Built Browser live state
        runCatching {
            val bm = com.example.gemini.ui.browser.BrowserSessionManager.instance
            val activeTab = bm.getActiveTab()
            val isOpen = isInBuiltBrowserActive()
            sb.append("In-Built Browser View: ${if (isOpen) "OPEN (on screen)" else "HIDDEN"}\n")
            if (activeTab != null) {
                val curUrl = activeTab.webView?.url ?: activeTab.url
                sb.append("Active Browser Tab [${activeTab.id}]: \"${activeTab.title}\" | URL=${curUrl.ifBlank { "New Tab" }} | loading=${activeTab.isLoading} | totalTabs=${bm.tabs.size}\n")
            }
        }

        return@withContext sb.toString().trim()
    }

    /**
     * Executes a complex user task by injecting it directly into the app's active chat session
     * (triggering Antigravity / Claude / Codex agent with all native tools and bash capabilities).
     * Waits for the agent to finish execution, then returns the assistant's final response text.
     */
    suspend fun executeTaskInChat(prompt: String, timeoutMs: Long = 120_000L): String = withContext(Dispatchers.Main) {
        val vm = viewModel ?: return@withContext "Error: App chat is not connected. Open the chat screen first."
        if (prompt.isBlank()) return@withContext "Error: Prompt cannot be empty."

        try {
            ensureConversationExists(vm)
            val initialMsgCount = vm.messages.value.size
            Log.i(TAG, "Injecting task into app chat (initialMsgCount=$initialMsgCount): $prompt")

            // Send the prompt into the active chat (this triggers Antigravity/Claude agent)
            vm.sendMessage(prompt)

            // 1. Wait for streaming to start (or message count to increase)
            val startWait = System.currentTimeMillis()
            while (System.currentTimeMillis() - startWait < 5000L) {
                if (vm.isStreaming.value || vm.messages.value.size > initialMsgCount) {
                    break
                }
                delay(150L)
            }

            // 2. Wait for completion (isStreaming becomes false AND we have an assistant message)
            val execWait = System.currentTimeMillis()
            var latestAssistantContent = ""
            while (System.currentTimeMillis() - execWait < timeoutMs) {
                val currentMsgs = vm.messages.value
                val lastMsg = currentMsgs.lastOrNull()
                if (lastMsg != null && lastMsg.role == MessageRole.ASSISTANT && lastMsg.content.isNotBlank()) {
                    latestAssistantContent = lastMsg.content
                }

                if (!vm.isStreaming.value && latestAssistantContent.isNotBlank() && currentMsgs.size > initialMsgCount) {
                    delay(400L) // Settle final tokens
                    val finalMsg = vm.messages.value.lastOrNull { it.role == MessageRole.ASSISTANT }?.content ?: latestAssistantContent
                    Log.i(TAG, "Task completed in chat: ${finalMsg.take(120)}...")
                    return@withContext finalMsg
                }
                delay(300L)
            }

            if (latestAssistantContent.isNotBlank()) {
                return@withContext latestAssistantContent
            }
            return@withContext "Task initiated in chat. The agent is working on it."
        } catch (e: Exception) {
            Log.e(TAG, "Error executing task in chat: ${e.message}", e)
            return@withContext "Error executing task: ${e.message}"
        }
    }

    fun recordUserTurn(text: String) {
        val vm = viewModel ?: return
        if (text.isBlank()) return

        try {
            ensureConversationExists(vm)
            val convId = vm.currentConversation.value?.id ?: UUID.randomUUID().toString()
            val msg = ChatMessage(
                conversationId = convId,
                role = MessageRole.USER,
                content = text,
                viaVoice = true
            )
            appendMessageToStore(vm, msg)
        } catch (e: Exception) {
            Log.e(TAG, "Error recording user turn in chat: ${e.message}")
        }
    }

    fun recordAssistantTurn(textChunk: String) {
        val vm = viewModel ?: return
        if (textChunk.isBlank()) return

        try {
            ensureConversationExists(vm)
            val convId = vm.currentConversation.value?.id ?: UUID.randomUUID().toString()
            val currentList = vm.messages.value.toMutableList()

            val lastMsg = currentList.lastOrNull()
            if (lastMsg != null && lastMsg.role == MessageRole.ASSISTANT && lastMsg.viaVoice) {
                // Append chunk to ongoing assistant message
                val updated = lastMsg.copy(content = lastMsg.content + textChunk)
                currentList[currentList.size - 1] = updated
                updateStoreMessages(vm, currentList)
            } else {
                val newMsg = ChatMessage(
                    conversationId = convId,
                    role = MessageRole.ASSISTANT,
                    content = textChunk,
                    viaVoice = true
                )
                appendMessageToStore(vm, newMsg)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error recording assistant turn in chat: ${e.message}")
        }
    }

    fun recordToolExecution(toolName: String, summary: String) {
        val convId = activeVoiceConvId ?: viewModel?.currentConversation?.value?.id
        val targetId = convId ?: UUID.randomUUID().toString()
        val msg = ChatMessage(
            conversationId = targetId,
            role = MessageRole.TOOL,
            content = "⚡ [$toolName]: $summary",
            viaVoice = true
        )
        if (convId != null) {
            VoiceSessionStore.appendMessage(convId, msg)
        }
        val vm = viewModel ?: return
        try {
            ensureConversationExists(vm)
            appendMessageToStore(vm, msg)
        } catch (e: Exception) {
            Log.e(TAG, "Error recording tool execution in chat: ${e.message}")
        }
    }

    private fun ensureConversationExists(vm: ChatViewModel) {
        if (vm.currentConversation.value == null) {
            val timeStr = SimpleDateFormat("hh:mm a", Locale.getDefault()).format(Date())
            val conv = Conversation(
                id = UUID.randomUUID().toString(),
                title = "Voice Session • $timeStr",
                sessionType = com.example.gemini.domain.model.SessionClassification.SESSION_TYPE_VOICE
            )
            try {
                val prop = vm.javaClass.getDeclaredField("store")
                prop.isAccessible = true
                val store = prop.get(vm) as? com.example.gemini.data.agent.ChatSessionStore
                store?.let {
                    it.currentConversation.value = conv
                    it.conversations.value = listOf(conv) + it.conversations.value
                }
            } catch (_: Exception) {}
        }
    }

    private fun appendMessageToStore(vm: ChatViewModel, msg: ChatMessage) {
        try {
            val prop = vm.javaClass.getDeclaredField("store")
            prop.isAccessible = true
            val store = prop.get(vm) as? com.example.gemini.data.agent.ChatSessionStore
            store?.let {
                if (it.currentConversation.value?.id == msg.conversationId) {
                    it.messages.value = it.messages.value + msg
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "appendMessageToStore failed: ${e.message}")
        }
    }

    /**
     * Extracts a structured, faithful summary of an agent chat reply for Voice relay,
     * preserving questions, required confirmations, options, blockers/errors, commands, paths, and next steps.
     */
    suspend fun extractExactAgentReplyForVoice(conversationId: String?, title: String = ""): String = withContext(Dispatchers.Main) {
        val vm = viewModel ?: return@withContext "Agent finished work${if (title.isNotBlank()) " in '$title'" else ""}."
        val curId = vm.currentConversation.value?.id
        val isActiveConv = conversationId.isNullOrBlank() || conversationId == curId

        val parts = mutableListOf<String>()
        if (isActiveConv) {
            findActivePendingQuestion(vm)?.toolCall?.questionnaire?.let { q ->
                parts += "PENDING USER QUESTION / CHOICE (must be asked cleanly to user so chat can proceed):\n" +
                    ChatQuestionnaireHelper.formatPendingQuestionnairePrompt(q)
            }
            val msgs = vm.messages.value
            val latestAssistant = msgs.lastOrNull { it.role == MessageRole.ASSISTANT }
            val waitingPerm = latestAssistant?.toolCalls?.lastOrNull {
                it.status.contains("WAITING", ignoreCase = true) ||
                    it.status.contains("PENDING", ignoreCase = true) ||
                    it.status.contains("CONFIRM", ignoreCase = true)
            }
            if (waitingPerm != null) {
                parts += "APPROVAL / PERMISSION NEEDED: tool '${waitingPerm.name}'${if (waitingPerm.command.isNotBlank()) " (${waitingPerm.command.take(180)})" else ""}"
            }
            val failedTool = latestAssistant?.toolCalls?.lastOrNull { tc ->
                (tc.status.equals("ERROR", ignoreCase = true) || tc.status.equals("FAILED", ignoreCase = true)) &&
                    tc.output.isNotBlank() &&
                    !tc.output.contains("Stopped", ignoreCase = true) &&
                    !tc.output.contains("cancel", ignoreCase = true)
            }
            if (failedTool != null) {
                parts += "BLOCKER / ERROR in '${failedTool.name}': ${failedTool.output.take(400)}"
            }
            if (latestAssistant != null && latestAssistant.content.isNotBlank()) {
                parts += "AGENT MESSAGE:\n" + formatMessageForExactVoiceRelay(latestAssistant, isRunning = vm.isStreaming.value)
            }
        } else if (!conversationId.isNullOrBlank()) {
            // Load background CA session response from the real active agent backend (with Room fallback)
            val bgMsgs = withContext(Dispatchers.IO) {
                runCatching {
                    val controllerMsgs = if (com.example.gemini.data.jarvis.JarvisController.isAttached) {
                        com.example.gemini.data.jarvis.JarvisController.readChat(conversationId)
                    } else {
                        emptyList()
                    }
                    controllerMsgs.ifEmpty {
                        com.example.gemini.data.database.ChatDatabase.getInstance(vm.getApplication())
                            .getMessages(conversationId)
                    }
                }.getOrDefault(emptyList())
            }
            val latestBgAssistant = bgMsgs.lastOrNull { it.role == MessageRole.ASSISTANT }
            latestBgAssistant?.toolCalls?.lastOrNull { tc ->
                tc.questionnaire != null && (
                    tc.status.contains("WAITING", ignoreCase = true) ||
                        tc.status.contains("PENDING", ignoreCase = true) ||
                        tc.status.contains("AWAITING", ignoreCase = true) ||
                        tc.status.contains("CONFIRM", ignoreCase = true)
                    )
            }?.questionnaire?.let { q ->
                    parts += "PENDING USER QUESTION / CHOICE (must be asked cleanly to user so chat can proceed):\n" +
                        ChatQuestionnaireHelper.formatPendingQuestionnairePrompt(q)
                }
            val failedBgTool = latestBgAssistant?.toolCalls?.lastOrNull { tc ->
                (tc.status.equals("ERROR", ignoreCase = true) || tc.status.equals("FAILED", ignoreCase = true)) &&
                    tc.output.isNotBlank() &&
                    !tc.output.contains("Stopped", ignoreCase = true) &&
                    !tc.output.contains("cancel", ignoreCase = true)
            }
            if (failedBgTool != null) {
                parts += "BLOCKER / ERROR in '${failedBgTool.name}': ${failedBgTool.output.take(400)}"
            }
            if (latestBgAssistant != null && latestBgAssistant.content.isNotBlank()) {
                parts += "AGENT MESSAGE:\n" + formatMessageForExactVoiceRelay(latestBgAssistant, isRunning = false)
            }
        }
        if (parts.isEmpty()) {
            val activeStatus = checkActiveTaskStatus()
            if (activeStatus.isNotBlank()) parts += activeStatus
        }
        parts.joinToString("\n\n").ifBlank {
            "Chat${if (title.isNotBlank()) " '$title'" else ""} finished."
        }
    }

    private fun formatMessageForExactVoiceRelay(msg: ChatMessage, isRunning: Boolean): String {
        val raw = msg.content.trim()
        if (raw.isEmpty()) return ""
        val lines = raw.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (raw.length <= 2400) return raw

        // Preserve questions, options, URLs/ports, file paths, commands, errors, and conclusion cleanly
        val criticalLines = lines.filter { line ->
            line.endsWith("?") ||
                line.startsWith("-") ||
                line.startsWith("*") ||
                line.firstOrNull()?.isDigit() == true ||
                line.contains("error", ignoreCase = true) ||
                line.contains("confirm", ignoreCase = true) ||
                line.contains("select", ignoreCase = true) ||
                line.contains("choose", ignoreCase = true) ||
                line.contains("next", ignoreCase = true) ||
                line.contains("http", ignoreCase = true) ||
                line.contains("localhost", ignoreCase = true) ||
                line.contains("127.0.0.1", ignoreCase = true) ||
                line.contains(".kt", ignoreCase = true) ||
                line.contains(".html", ignoreCase = true) ||
                line.contains(".tsx", ignoreCase = true) ||
                line.contains("permission", ignoreCase = true)
        }
        val sb = StringBuilder()
        sb.append(raw.take(650))
        if (criticalLines.isNotEmpty()) {
            sb.append("\n...\nKey points / questions / URLs / paths:\n")
            criticalLines.takeLast(14).forEach { sb.append("- ").append(it.take(220)).append("\n") }
        }
        val tail = raw.takeLast(550)
        if (!sb.contains(tail.take(80))) {
            sb.append("\n...\nEnding:\n").append(tail)
        }
        if (isRunning) sb.append("\n(Agent still streaming)")
        return sb.toString().trim().take(2400)
    }

    private fun updateStoreMessages(vm: ChatViewModel, list: List<ChatMessage>) {
        try {
            val prop = vm.javaClass.getDeclaredField("store")
            prop.isAccessible = true
            val store = prop.get(vm) as? com.example.gemini.data.agent.ChatSessionStore
            store?.let {
                it.messages.value = list
            }
        } catch (e: Exception) {
            Log.e(TAG, "updateStoreMessages failed: ${e.message}")
        }
    }
}
