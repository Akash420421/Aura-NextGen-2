package com.example.gemini.data.agent.apikey

import android.app.Application
import android.util.Log
import com.example.gemini.data.agent.AgentChatBackend
import com.example.gemini.data.agent.ChatSessionStore
import com.example.gemini.data.remote.PromptExpansionCodec
import com.example.gemini.domain.model.AgentKind
import com.example.gemini.domain.model.AiModel
import com.example.gemini.domain.model.ChatAttachment
import com.example.gemini.domain.model.ChatMessage
import com.example.gemini.domain.model.Conversation
import com.example.gemini.domain.model.MessageRole
import com.example.gemini.domain.model.ThinkingLevel
import com.example.gemini.domain.model.ThinkingPreference
import com.example.gemini.domain.model.TokenUsage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Standalone `API Key` chat backend (`AgentKind.API_KEY`).
 * Connects directly from the phone via HTTPS SSE to OpenAI, SuperGrok (xAI), Anthropic,
 * OpenRouter, Google Gemini, or user-added custom endpoints without any bridge process.
 */
class DirectApiChatBackend(
    private val application: Application,
    private val backendScope: CoroutineScope,
    private val store: ChatSessionStore,
    val prefs: DirectApiPreferences
) : AgentChatBackend {

    override val kind = AgentKind.API_KEY

    private val chatStore = DirectApiChatStore(application)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private val _conversations = MutableStateFlow<List<Conversation>>(emptyList())
    override val conversations: StateFlow<List<Conversation>> = _conversations.asStateFlow()

    override val currentConversation: StateFlow<Conversation?> = store.currentConversation.asStateFlow()

    private val _messages = MutableStateFlow<List<ChatMessage>>(emptyList())
    override val messages: StateFlow<List<ChatMessage>> = _messages.asStateFlow()

    private val _isStreaming = MutableStateFlow(false)
    override val isStreaming: StateFlow<Boolean> = _isStreaming.asStateFlow()

    private val _isLoadingConversation = MutableStateFlow(false)
    override val isLoadingConversation: StateFlow<Boolean> = _isLoadingConversation.asStateFlow()

    private val _conversationError = MutableStateFlow<String?>(null)
    override val conversationError: StateFlow<String?> = _conversationError.asStateFlow()

    override fun clearTransientNetworkError() {
        val err = _conversationError.value.orEmpty()
        if (err.isNotBlank() && com.example.gemini.domain.chat.NetworkErrorPolicy.isTransientNetworkError(message = err, currentlyOnline = false)) {
            _conversationError.value = null
        }
    }

    val availableModels: StateFlow<List<AiModel>> = prefs.availableModels
    val selectedModelId: StateFlow<String> = prefs.selectedModelId

    private val _isFetchingModels = MutableStateFlow<Set<String>>(emptySet())
    val isFetchingModels: StateFlow<Set<String>> = _isFetchingModels.asStateFlow()

    private val _modelsError = MutableStateFlow<String?>(null)
    val modelsError: StateFlow<String?> = _modelsError.asStateFlow()

    private val _isCatalogRefreshing = MutableStateFlow(false)
    val isCatalogRefreshing: StateFlow<Boolean> = _isCatalogRefreshing.asStateFlow()

    private val _catalogError = MutableStateFlow<String?>(null)
    val catalogError: StateFlow<String?> = _catalogError.asStateFlow()

    @Volatile
    var thinkingPreference: ThinkingPreference = ThinkingPreference()

    @Volatile
    private var activeCall: Call? = null
    private var activeJob: Job? = null

    init {
        refreshSessions()
    }

    fun start() {
        prefs.reloadAll()
        refreshSessions()
    }

    fun stop() {
        stopStreaming()
    }

    fun selectModel(fullModelId: String) {
        val clean = fullModelId.trim()
        if (clean.isEmpty()) return
        prefs.setSelectedModel(clean)
        val cur = store.currentConversation.value
        if (cur != null && cur.agent == AgentKind.API_KEY) {
            val updated = cur.copy(modelId = clean)
            store.currentConversation.value = updated
            if (_messages.value.isNotEmpty()) {
                chatStore.saveConversation(updated, _messages.value)
                refreshSessions()
            }
        }
    }

    fun setWorkspaceOfNewChat(path: String) {
        val conv = store.currentConversation.value ?: return
        if (conv.agent != AgentKind.API_KEY || _messages.value.isNotEmpty() || path.isBlank()) return
        val uri = if (path.startsWith("file://")) path else "file://$path"
        val updated = conv.copy(workspaceUri = uri)
        store.currentConversation.value = updated
    }

    override fun startNewChat() {
        cancelActiveStream()
        val id = UUID.randomUUID().toString()
        val modelId = prefs.selectedModelId.value
        val conv = Conversation(
            id = id,
            title = "New Chat",
            modelId = modelId,
            sessionId = id,
            workspaceUri = defaultWorkspaceUri(),
            agent = AgentKind.API_KEY
        )
        _messages.value = emptyList()
        _conversationError.value = null
        _isLoadingConversation.value = false
        _isStreaming.value = false
        store.currentConversation.value = conv
    }

    override fun selectConversation(id: String) {
        cancelActiveStream()
        val existing = _conversations.value.find { it.id == id }
            ?: Conversation(id = id, title = "API Key Chat", sessionId = id, agent = AgentKind.API_KEY)
        store.currentConversation.value = existing
        _conversationError.value = null
        _isLoadingConversation.value = true
        backendScope.launch {
            val loaded = withContext(Dispatchers.IO) { chatStore.loadMessages(id) }
            if (store.currentConversation.value?.id == id) {
                _messages.value = loaded
                _isLoadingConversation.value = false
                if (existing.modelId.isNotBlank()) prefs.setSelectedModel(existing.modelId)
            }
        }
    }

    override fun sendMessage(content: String) {
        val atts = store.attachments.value
        if (content.isBlank() && atts.isEmpty()) return
        val current = store.currentConversation.value
        val conv = if (current != null && current.agent == AgentKind.API_KEY) {
            current
        } else {
            val id = UUID.randomUUID().toString()
            Conversation(
                id = id,
                title = "New Chat",
                modelId = prefs.selectedModelId.value,
                sessionId = id,
                workspaceUri = defaultWorkspaceUri(),
                agent = AgentKind.API_KEY
            )
        }
        if (conv.agent != AgentKind.API_KEY) return
        store.attachments.value = emptyList()
        sendPrompt(conv, content.trim(), atts)
    }

    fun regenerate(messageId: String) {
        val current = store.currentConversation.value ?: return
        if (current.agent != AgentKind.API_KEY || _isStreaming.value) return
        val list = _messages.value
        val targetIndex = list.indexOfFirst { it.id == messageId }
        if (targetIndex < 0) return

        // Find the last user turn at or before the target message and replay from it cleanly.
        val userIndex = if (list[targetIndex].role == MessageRole.USER) {
            targetIndex
        } else {
            (targetIndex downTo 0).firstOrNull { list[it].role == MessageRole.USER } ?: -1
        }
        if (userIndex < 0) return
        val userMsg = list[userIndex]
        val historyBeforeUser = list.take(userIndex)
        launchCompletion(
            conv = current,
            userMsg = userMsg,
            priorHistory = historyBeforeUser,
            baseList = list.take(userIndex + 1)
        )
    }

    override fun stopStreaming() {
        cancelActiveStream()
    }

    fun detach() {
        cancelActiveStream()
        store.currentConversation.value = null
        _messages.value = emptyList()
        _conversationError.value = null
        _isLoadingConversation.value = false
    }

    override fun deleteConversation(id: String) {
        if (store.currentConversation.value?.id == id) cancelActiveStream()
        _conversations.value = _conversations.value.filterNot { it.id == id }
        backendScope.launch(Dispatchers.IO) { chatStore.deleteConversation(id) }
        if (store.currentConversation.value?.id == id) startNewChat()
    }

    override fun forkConversation(id: String) {
        val source = _conversations.value.find { it.id == id } ?: return
        val title = "${source.title} (fork)"
        backendScope.launch {
            val forked = withContext(Dispatchers.IO) {
                chatStore.forkConversation(sourceId = id, title = title)
            } ?: return@launch
            refreshSessions()
            selectConversation(forked.id)
        }
    }

    override fun retryConnections() {
        prefs.reloadAll()
        refreshSessions()
        _conversationError.value = null
    }

    override fun onAppForegrounded() {
        prefs.reloadAll()
        refreshSessions()
    }

    fun renameConversation(id: String, newTitle: String) {
        val clean = PromptExpansionCodec.cleanTitle(newTitle)
        if (clean.isEmpty()) return
        _conversations.value = _conversations.value.map { if (it.id == id) it.copy(title = clean) else it }
        store.currentConversation.value?.let {
            if (it.id == id) store.currentConversation.value = it.copy(title = clean)
        }
        backendScope.launch(Dispatchers.IO) {
            chatStore.renameConversation(id, clean)
            refreshSessions()
        }
    }

    fun setArchived(id: String, archived: Boolean) {
        _conversations.value = _conversations.value.map { if (it.id == id) it.copy(archived = archived) else it }
        store.currentConversation.value?.let {
            if (it.id == id) store.currentConversation.value = it.copy(archived = archived)
        }
        backendScope.launch(Dispatchers.IO) {
            chatStore.setArchived(id, archived)
            refreshSessions()
        }
    }

    suspend fun loadMessages(conversationId: String): List<ChatMessage> =
        withContext(Dispatchers.IO) { chatStore.loadMessages(conversationId) }

    suspend fun ensureCatalogLoaded() {
        if (prefs.catalogProviders.value.isNotEmpty()) return
        withContext(Dispatchers.IO) {
            prefs.loadCachedOrBundledCatalog()
        }
    }

    suspend fun refreshModelsDevCatalog(): Result<Int> {
        if (_isCatalogRefreshing.value) return Result.success(prefs.catalogProviders.value.size)
        _isCatalogRefreshing.value = true
        _catalogError.value = null
        return try {
            withContext(Dispatchers.IO) {
                val request = Request.Builder()
                    .url(ModelsDevCatalogParser.CATALOG_URL)
                    .header("Accept", "application/json")
                    .header("User-Agent", "Aura-AI-Android")
                    .get()
                    .build()
                httpClient.newCall(request).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        val msg = "HTTP ${resp.code} fetching models.dev catalog"
                        _catalogError.value = msg
                        return@withContext Result.failure(IOException(msg))
                    }
                    val parsed = ModelsDevCatalogParser.parse(body)
                    if (parsed.isEmpty()) {
                        val msg = "models.dev returned 0 providers"
                        _catalogError.value = msg
                        return@withContext Result.failure(IOException(msg))
                    }
                    prefs.saveCatalogSnapshot(parsed)
                    Result.success(parsed.size)
                }
            }
        } catch (t: Throwable) {
            val msg = t.message ?: "Failed to refresh catalog"
            _catalogError.value = msg
            Result.failure(t)
        } finally {
            _isCatalogRefreshing.value = false
        }
    }

    suspend fun fetchModels(providerId: String): Result<List<String>> {
        val provider = prefs.providers.value.find { it.id == providerId }
            ?: return Result.failure(IllegalArgumentException("Unknown provider"))
        val apiKey = prefs.getApiKey(providerId)
            ?: return Result.failure(IllegalStateException("Save an API key for ${provider.name} first"))
        val baseUrl = DirectApiPresets.normalizeBaseUrl(provider.baseUrl)
        if (baseUrl.isBlank()) {
            return Result.failure(IllegalArgumentException("Base URL is empty"))
        }

        _isFetchingModels.value = _isFetchingModels.value + providerId
        _modelsError.value = null
        return try {
            withContext(Dispatchers.IO) {
                val request = Request.Builder()
                    .url("$baseUrl/models")
                    .applyProviderHeaders(provider, apiKey, acceptSse = false)
                    .get()
                    .build()
                httpClient.newCall(request).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        val msg = DirectApiSseParser.extractHttpErrorMessage(resp.code, body)
                        _modelsError.value = msg
                        return@withContext Result.failure(IOException("HTTP ${resp.code}: $msg"))
                    }
                    val parsed = DirectApiSseParser.parseModelsCatalog(body, provider.dialect)
                    if (parsed.isEmpty()) {
                        return@withContext Result.failure(IOException("Endpoint returned 0 models"))
                    }
                    prefs.setProviderModels(providerId, parsed)
                    Result.success(parsed)
                }
            }
        } catch (t: Throwable) {
            val msg = t.message ?: "Failed to fetch models"
            _modelsError.value = msg
            Result.failure(t)
        } finally {
            _isFetchingModels.value = _isFetchingModels.value - providerId
        }
    }

    suspend fun testConnection(providerId: String): Result<String> {
        val provider = prefs.providers.value.find { it.id == providerId }
            ?: return Result.failure(IllegalArgumentException("Unknown provider"))
        val apiKey = prefs.getApiKey(providerId)
            ?: return Result.failure(IllegalStateException("Save an API key first"))

        // Prefer `/models` check since it costs zero tokens; fall back to minimal probe only on 404/405.
        val modelsRes = fetchModels(providerId)
        if (modelsRes.isSuccess) {
            val count = modelsRes.getOrNull()?.size ?: 0
            val okMsg = "Connected · $count models loaded"
            prefs.setTestStatus(providerId, ok = true, message = okMsg)
            return Result.success(okMsg)
        }

        val err = modelsRes.exceptionOrNull()?.message.orEmpty()
        if (!err.contains("HTTP 404") && !err.contains("HTTP 405")) {
            val failMsg = err.ifBlank { "Connection failed" }
            prefs.setTestStatus(providerId, ok = false, message = failMsg)
            return Result.failure(IOException(failMsg))
        }

        val probeModel = prefs.modelsForProvider(providerId).firstOrNull()
            ?: run {
                val failMsg = "No model ID configured to test endpoint"
                prefs.setTestStatus(providerId, ok = false, message = failMsg)
                return Result.failure(IllegalStateException(failMsg))
            }

        return withContext(Dispatchers.IO) {
            runCatching {
                val request = buildProbeRequest(provider, apiKey, probeModel)
                httpClient.newCall(request).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        val msg = DirectApiSseParser.extractHttpErrorMessage(resp.code, body)
                        prefs.setTestStatus(providerId, ok = false, message = msg)
                        throw IOException("HTTP ${resp.code}: $msg")
                    }
                    val okMsg = "Connected ($probeModel)"
                    prefs.setTestStatus(providerId, ok = true, message = okMsg)
                    okMsg
                }
            }.onFailure { t ->
                prefs.setTestStatus(providerId, ok = false, message = t.message ?: "Probe failed")
            }
        }
    }

    private fun sendPrompt(conv: Conversation, text: String, atts: List<ChatAttachment>) {
        val displayText = text.ifBlank { if (atts.any { it.isImage }) "Image" else "Attachment" }
        val title = if (conv.title == "New Chat" || conv.title.isBlank()) {
            val firstLine = PromptExpansionCodec.collapse(displayText)
                .lines()
                .firstOrNull { it.isNotBlank() }
                ?: "Chat"
            val clean = PromptExpansionCodec.cleanTitle(firstLine)
            clean.take(40) + if (clean.length > 40) "..." else ""
        } else {
            conv.title
        }

        val effectiveModelId = conv.modelId.takeIf { it.isNotBlank() } ?: prefs.selectedModelId.value
        val updatedConv = conv.copy(
            title = title,
            updatedAt = System.currentTimeMillis(),
            modelId = effectiveModelId
        )
        val userMsg = ChatMessage(
            id = UUID.randomUUID().toString(),
            conversationId = updatedConv.id,
            role = MessageRole.USER,
            content = text,
            rawContent = text,
            attachments = atts,
            createdAt = System.currentTimeMillis()
        )
        val priorHistory = _messages.value
        val newList = priorHistory + userMsg
        launchCompletion(updatedConv, userMsg, priorHistory, newList)
    }

    private fun launchCompletion(
        conv: Conversation,
        userMsg: ChatMessage,
        priorHistory: List<ChatMessage>,
        baseList: List<ChatMessage>
    ) {
        cancelActiveStream()
        store.currentConversation.value = conv
        _conversationError.value = null
        _isStreaming.value = true

        val assistantId = UUID.randomUUID().toString()
        val resolution = resolveTarget(conv.modelId.ifBlank { prefs.selectedModelId.value })
        if (resolution == null) {
            val errBlock = DirectApiSseParser.buildStructuredErrorBlock(
                providerName = "API Key",
                statusCode = null,
                rawError = "No API key is configured. Add one in Settings → API Keys."
            )
            val errAssistant = ChatMessage(
                id = assistantId,
                conversationId = conv.id,
                role = MessageRole.ASSISTANT,
                content = errBlock,
                isStreaming = false,
                createdAt = System.currentTimeMillis()
            )
            val finished = baseList + errAssistant
            _messages.value = finished
            _isStreaming.value = false
            saveChatAsync(conv, finished)
            return
        }

        val (provider, rawModel, apiKey) = resolution
        val fullModelId = DirectApiPresets.makeFullModelId(provider.id, rawModel)
        val convWithModel = conv.copy(modelId = fullModelId, updatedAt = System.currentTimeMillis())
        store.currentConversation.value = convWithModel

        val placeholder = ChatMessage(
            id = assistantId,
            conversationId = convWithModel.id,
            role = MessageRole.ASSISTANT,
            content = "",
            isStreaming = true,
            modelId = rawModel,
            createdAt = System.currentTimeMillis()
        )
        _messages.value = baseList + placeholder
        saveChatAsync(convWithModel, baseList)

        activeJob = backendScope.launch(Dispatchers.IO) {
            val startedMs = System.currentTimeMillis()
            val thoughtBuf = StringBuilder()
            val answerBuf = StringBuilder()
            var thoughtEndedAtMs: Long? = null
            var latestUsage: TokenUsage? = null
            var reportedModel: String? = rawModel
            var errorBlock: String? = null
            var lastEmitMs = 0L

            fun emitSnapshot(streaming: Boolean, force: Boolean = false) {
                val now = System.currentTimeMillis()
                if (!force && streaming && now - lastEmitMs < EMIT_THROTTLE_MS) return
                lastEmitMs = now
                val thinkingActive = streaming && thoughtBuf.isNotEmpty() && answerBuf.isEmpty()
                val formatted = DirectApiSseParser.formatAssistantContent(
                    thoughtText = thoughtBuf.toString(),
                    answerText = answerBuf.toString(),
                    streamingThought = thinkingActive,
                    errorBlock = errorBlock
                )
                val thoughtDuration = if (thoughtBuf.isNotEmpty()) {
                    (thoughtEndedAtMs ?: now) - startedMs
                } else null
                val msg = ChatMessage(
                    id = assistantId,
                    conversationId = convWithModel.id,
                    role = MessageRole.ASSISTANT,
                    content = formatted,
                    thoughtText = thoughtBuf.toString().trim().takeIf { it.isNotEmpty() },
                    thoughtDurationMs = thoughtDuration,
                    isStreaming = streaming,
                    tokenUsage = if (streaming) null else latestUsage?.copy(
                        durationMs = now - startedMs,
                        model = reportedModel
                    ),
                    modelId = reportedModel,
                    createdAt = startedMs
                )
                if (store.currentConversation.value?.id == convWithModel.id) {
                    _messages.value = baseList + msg
                }
            }

            try {
                val thinkingPref = thinkingPreference
                val request = buildChatRequest(
                    provider = provider,
                    apiKey = apiKey,
                    rawModel = rawModel,
                    priorHistory = priorHistory,
                    userMsg = userMsg,
                    thinkingPref = thinkingPref
                )
                val call = httpClient.newCall(request)
                activeCall = call
                call.execute().use { resp ->
                    if (!resp.isSuccessful) {
                        val body = resp.body?.string()
                        val msg = DirectApiSseParser.extractHttpErrorMessage(resp.code, body)
                        errorBlock = DirectApiSseParser.buildStructuredErrorBlock(provider.name, resp.code, msg)
                        return@use
                    }
                    val source = resp.body?.source() ?: throw IOException("Empty response stream")
                    var currentEvent = ""
                    while (true) {
                        val line = source.readUtf8Line() ?: break
                        if (line.isEmpty()) {
                            currentEvent = ""
                            continue
                        }
                        if (line.startsWith(":")) continue
                        if (line.startsWith("event:")) {
                            currentEvent = line.removePrefix("event:").trim()
                            continue
                        }
                        if (!line.startsWith("data:")) continue

                        val data = line.removePrefix("data:").trimStart()
                        val delta = when (provider.dialect) {
                            ApiDialect.OPENAI_COMPAT -> DirectApiSseParser.parseOpenAiSseData(data)
                            ApiDialect.ANTHROPIC -> DirectApiSseParser.parseAnthropicSseEvent(currentEvent, data)
                        } ?: continue

                        if (!delta.reportedModel.isNullOrBlank()) reportedModel = delta.reportedModel
                        if (delta.usage != null) latestUsage = mergeUsage(latestUsage, delta.usage)
                        if (!delta.errorMessage.isNullOrBlank()) {
                            errorBlock = DirectApiSseParser.buildStructuredErrorBlock(provider.name, null, delta.errorMessage)
                            break
                        }
                        if (delta.reasoningDelta.isNotEmpty()) {
                            thoughtBuf.append(delta.reasoningDelta)
                        }
                        if (delta.contentDelta.isNotEmpty()) {
                            if (thoughtEndedAtMs == null && thoughtBuf.isNotEmpty()) {
                                thoughtEndedAtMs = System.currentTimeMillis()
                            }
                            answerBuf.append(delta.contentDelta)
                        }
                        emitSnapshot(streaming = true)
                        if (delta.done) break
                    }
                }
            } catch (_: CancellationException) {
                // Stopped by user; partial content is preserved below.
            } catch (ioe: IOException) {
                if (activeCall?.isCanceled() != true) {
                    errorBlock = DirectApiSseParser.buildStructuredErrorBlock(
                        providerName = provider.name,
                        statusCode = null,
                        rawError = ioe.message ?: "Network error"
                    )
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Stream error: ${t.message}", t)
                errorBlock = DirectApiSseParser.buildStructuredErrorBlock(
                    providerName = provider.name,
                    statusCode = null,
                    rawError = t.message ?: "Unexpected error"
                )
            } finally {
                activeCall = null
                _isStreaming.value = false
                if (thoughtEndedAtMs == null && thoughtBuf.isNotEmpty()) {
                    thoughtEndedAtMs = System.currentTimeMillis()
                }
                emitSnapshot(streaming = false, force = true)
                val finalMsgs = if (store.currentConversation.value?.id == convWithModel.id) {
                    _messages.value
                } else {
                    baseList
                }
                val doneConv = convWithModel.copy(updatedAt = System.currentTimeMillis())
                if (store.currentConversation.value?.id == doneConv.id) {
                    store.currentConversation.value = doneConv
                }
                chatStore.saveConversation(doneConv, finalMsgs)
                refreshSessionsSync()
            }
        }
    }

    private fun resolveTarget(preferredModelId: String): Triple<ApiProviderConfig, String, String>? {
        val providers = prefs.providers.value
        val parsed = DirectApiPresets.parseFullModelId(preferredModelId)
        if (parsed != null) {
            val (pid, rawModel) = parsed
            val provider = providers.find { it.id == pid }
            val key = provider?.let { prefs.getApiKey(it.id) }
            if (provider != null && !key.isNullOrBlank()) {
                return Triple(provider, rawModel, key)
            }
        }
        for (provider in providers) {
            val key = prefs.getApiKey(provider.id)
            if (!key.isNullOrBlank()) {
                val model = prefs.modelsForProvider(provider.id).firstOrNull() ?: continue
                return Triple(provider, model, key)
            }
        }
        return null
    }

    private fun buildChatRequest(
        provider: ApiProviderConfig,
        apiKey: String,
        rawModel: String,
        priorHistory: List<ChatMessage>,
        userMsg: ChatMessage,
        thinkingPref: ThinkingPreference
    ): Request {
        val baseUrl = DirectApiPresets.normalizeBaseUrl(provider.baseUrl)
        val systemPrompt = provider.systemPrompt.trim()
        return when (provider.dialect) {
            ApiDialect.OPENAI_COMPAT -> {
                val payload = buildJsonObject {
                    put("model", rawModel)
                    put("stream", true)
                    if (provider.id in STREAM_OPTIONS_PROVIDERS) {
                        put("stream_options", buildJsonObject { put("include_usage", true) })
                    }
                    put("messages", buildOpenAiMessages(systemPrompt, priorHistory, userMsg))
                }
                Request.Builder()
                    .url("$baseUrl/chat/completions")
                    .applyProviderHeaders(provider, apiKey, acceptSse = true)
                    .post(json.encodeToString(payload).toRequestBody(JSON_MEDIA))
                    .build()
            }
            ApiDialect.ANTHROPIC -> {
                val useThinking = thinkingPref.isEnabled &&
                    thinkingPref.activeTokens >= 1024 &&
                    supportsAnthropicThinking(rawModel)
                val budget = if (useThinking) thinkingPref.activeTokens else 0
                val maxTokens = if (useThinking) (budget + 4096).coerceAtLeast(8192) else 8192
                val payload = buildJsonObject {
                    put("model", rawModel)
                    put("max_tokens", maxTokens)
                    put("stream", true)
                    if (systemPrompt.isNotBlank()) put("system", systemPrompt)
                    if (useThinking) {
                        put("thinking", buildJsonObject {
                            put("type", "enabled")
                            put("budget_tokens", budget)
                        })
                    }
                    put("messages", buildAnthropicMessages(priorHistory, userMsg))
                }
                Request.Builder()
                    .url("$baseUrl/messages")
                    .applyProviderHeaders(provider, apiKey, acceptSse = true)
                    .post(json.encodeToString(payload).toRequestBody(JSON_MEDIA))
                    .build()
            }
        }
    }

    private fun buildProbeRequest(provider: ApiProviderConfig, apiKey: String, rawModel: String): Request {
        val baseUrl = DirectApiPresets.normalizeBaseUrl(provider.baseUrl)
        return when (provider.dialect) {
            ApiDialect.OPENAI_COMPAT -> {
                val payload = buildJsonObject {
                    put("model", rawModel)
                    put("max_tokens", 1)
                    put("messages", buildJsonArray {
                        add(buildJsonObject {
                            put("role", "user")
                            put("content", "hi")
                        })
                    })
                }
                Request.Builder()
                    .url("$baseUrl/chat/completions")
                    .applyProviderHeaders(provider, apiKey, acceptSse = false)
                    .post(json.encodeToString(payload).toRequestBody(JSON_MEDIA))
                    .build()
            }
            ApiDialect.ANTHROPIC -> {
                val payload = buildJsonObject {
                    put("model", rawModel)
                    put("max_tokens", 1)
                    put("messages", buildJsonArray {
                        add(buildJsonObject {
                            put("role", "user")
                            put("content", "hi")
                        })
                    })
                }
                Request.Builder()
                    .url("$baseUrl/messages")
                    .applyProviderHeaders(provider, apiKey, acceptSse = false)
                    .post(json.encodeToString(payload).toRequestBody(JSON_MEDIA))
                    .build()
            }
        }
    }

    private fun buildOpenAiMessages(
        systemPrompt: String,
        priorHistory: List<ChatMessage>,
        userMsg: ChatMessage
    ): JsonArray = buildJsonArray {
        if (systemPrompt.isNotBlank()) {
            add(buildJsonObject {
                put("role", "system")
                put("content", systemPrompt)
            })
        }
        for (msg in priorHistory) {
            when (msg.role) {
                MessageRole.USER -> {
                    val txt = (msg.rawContent ?: msg.content).trim()
                    if (txt.isNotEmpty()) {
                        add(buildJsonObject {
                            put("role", "user")
                            put("content", txt)
                        })
                    }
                }
                MessageRole.ASSISTANT -> {
                    val clean = DirectApiSseParser.stripAssistantMetaForHistory(msg.content)
                    if (clean.isNotEmpty()) {
                        add(buildJsonObject {
                            put("role", "assistant")
                            put("content", clean)
                        })
                    }
                }
                else -> Unit
            }
        }
        add(buildOpenAiUserMessage(userMsg))
    }

    private fun buildOpenAiUserMessage(userMsg: ChatMessage): JsonObject {
        val text = (userMsg.rawContent ?: userMsg.content).trim()
        val atts = userMsg.attachments
        if (atts.isEmpty()) {
            return buildJsonObject {
                put("role", "user")
                put("content", text.ifBlank { " " })
            }
        }
        val notes = mutableListOf<String>()
        val imageDataUrls = mutableListOf<String>()
        for (att in atts) {
            val b64 = att.base64
            val mime = att.mimeType?.lowercase().orEmpty()
            if (!b64.isNullOrBlank() && mime in IMAGE_TYPES && b64.length * 3L / 4 <= INLINE_IMAGE_BYTES) {
                imageDataUrls += "data:$mime;base64,$b64"
            } else if (!att.reference && b64.isNullOrBlank()) {
                notes += "[Attachment ${att.name} could not be read]"
            }
        }
        val combinedText = (notes + listOf(text)).filter { it.isNotBlank() }.joinToString("\n\n").ifBlank { " " }
        if (imageDataUrls.isEmpty()) {
            return buildJsonObject {
                put("role", "user")
                put("content", combinedText)
            }
        }
        return buildJsonObject {
            put("role", "user")
            put("content", buildJsonArray {
                add(buildJsonObject {
                    put("type", "text")
                    put("text", combinedText)
                })
                for (url in imageDataUrls) {
                    add(buildJsonObject {
                        put("type", "image_url")
                        put("image_url", buildJsonObject { put("url", url) })
                    })
                }
            })
        }
    }

    private fun buildAnthropicMessages(
        priorHistory: List<ChatMessage>,
        userMsg: ChatMessage
    ): JsonArray = buildJsonArray {
        for (msg in priorHistory) {
            when (msg.role) {
                MessageRole.USER -> {
                    val txt = (msg.rawContent ?: msg.content).trim()
                    if (txt.isNotEmpty()) {
                        add(buildJsonObject {
                            put("role", "user")
                            put("content", txt)
                        })
                    }
                }
                MessageRole.ASSISTANT -> {
                    val clean = DirectApiSseParser.stripAssistantMetaForHistory(msg.content)
                    if (clean.isNotEmpty()) {
                        add(buildJsonObject {
                            put("role", "assistant")
                            put("content", clean)
                        })
                    }
                }
                else -> Unit
            }
        }
        val text = (userMsg.rawContent ?: userMsg.content).trim()
        val atts = userMsg.attachments
        if (atts.isEmpty()) {
            add(buildJsonObject {
                put("role", "user")
                put("content", text.ifBlank { " " })
            })
        } else {
            val notes = mutableListOf<String>()
            val imageParts = mutableListOf<JsonObject>()
            for (att in atts) {
                val b64 = att.base64
                val mime = att.mimeType?.lowercase().orEmpty()
                if (!b64.isNullOrBlank() && mime in IMAGE_TYPES && b64.length * 3L / 4 <= INLINE_IMAGE_BYTES) {
                    imageParts += buildJsonObject {
                        put("type", "image")
                        put("source", buildJsonObject {
                            put("type", "base64")
                            put("media_type", mime)
                            put("data", b64)
                        })
                    }
                } else if (!att.reference && b64.isNullOrBlank()) {
                    notes += "[Attachment ${att.name} could not be read]"
                }
            }
            val combinedText = (notes + listOf(text)).filter { it.isNotBlank() }.joinToString("\n\n").ifBlank { " " }
            add(buildJsonObject {
                put("role", "user")
                put("content", buildJsonArray {
                    for (img in imageParts) add(img)
                    add(buildJsonObject {
                        put("type", "text")
                        put("text", combinedText)
                    })
                })
            })
        }
    }

    private fun Request.Builder.applyProviderHeaders(
        provider: ApiProviderConfig,
        apiKey: String,
        acceptSse: Boolean
    ): Request.Builder {
        if (acceptSse) header("Accept", "text/event-stream")
        when (provider.dialect) {
            ApiDialect.OPENAI_COMPAT -> {
                header("Authorization", "Bearer $apiKey")
                if (provider.id == "openrouter") {
                    header("HTTP-Referer", "https://aura.ai")
                    header("X-Title", "Aura AI")
                }
            }
            ApiDialect.ANTHROPIC -> {
                header("x-api-key", apiKey)
                header("anthropic-version", ANTHROPIC_VERSION)
            }
        }
        return this
    }

    private fun mergeUsage(prev: TokenUsage?, delta: TokenUsage): TokenUsage {
        if (prev == null) return delta
        val prompt = if (delta.promptTokens > 0) delta.promptTokens else prev.promptTokens
        val output = if (delta.outputTokens > 0) delta.outputTokens else prev.outputTokens
        val cached = if (delta.cachedTokens > 0) delta.cachedTokens else prev.cachedTokens
        val cacheCreated = if (delta.cacheCreationTokens > 0) delta.cacheCreationTokens else prev.cacheCreationTokens
        val total = if (delta.totalTokens > 0 && delta.totalTokens >= output) delta.totalTokens else (prompt + output)
        return TokenUsage(
            promptTokens = prompt,
            outputTokens = output,
            cachedTokens = cached,
            cacheCreationTokens = cacheCreated,
            totalTokens = total,
            costUsd = delta.costUsd ?: prev.costUsd,
            model = delta.model ?: prev.model
        )
    }

    private fun supportsAnthropicThinking(model: String): Boolean {
        val m = model.lowercase()
        return m.contains("3-7") || m.contains("3.7") || m.contains("sonnet-4") || m.contains("opus-4") || m.contains("claude-4")
    }

    private fun saveChatAsync(conv: Conversation, msgs: List<ChatMessage>) {
        backendScope.launch(Dispatchers.IO) {
            chatStore.saveConversation(conv, msgs)
            refreshSessionsSync()
        }
    }

    private fun refreshSessions() {
        backendScope.launch(Dispatchers.IO) { refreshSessionsSync() }
    }

    private fun refreshSessionsSync() {
        _conversations.value = chatStore.listConversations()
    }

    private fun cancelActiveStream() {
        activeCall?.cancel()
        activeCall = null
        activeJob?.cancel()
        activeJob = null
        _isStreaming.value = false
    }

    private fun defaultWorkspaceUri(): String =
        application.getSharedPreferences("antigem_prefs", android.content.Context.MODE_PRIVATE)
            .getString("selected_workspace_uri", null)
            ?: "file://${application.filesDir.absolutePath}"

    companion object {
        private const val TAG = "DirectApiChatBackend"
        private const val ANTHROPIC_VERSION = "2023-06-01"
        private const val EMIT_THROTTLE_MS = 45L
        private const val INLINE_IMAGE_BYTES = 3_500_000L
        private val IMAGE_TYPES = setOf("image/jpeg", "image/png", "image/gif", "image/webp")
        private val STREAM_OPTIONS_PROVIDERS = setOf("openai", "xai", "openrouter", "google")
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    }
}
