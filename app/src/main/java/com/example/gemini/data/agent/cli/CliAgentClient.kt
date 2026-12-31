package com.example.gemini.data.agent.cli

import com.example.gemini.data.preferences.AuthPreferences
import com.example.gemini.data.remote.AgyBridgeService
import com.example.gemini.domain.model.AgentKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit

val CliAgentJson = Json {
    ignoreUnknownKeys = true
    coerceInputValues = true
    explicitNulls = false
    encodeDefaults = true
    isLenient = true
}

class CliAgentUnavailableException(
    message: String,
    val disabled: Boolean = false,
    val outdated: Boolean = false
) : Exception(message)

@Serializable
data class CliAgentModelInfo(
    val id: String = "",
    val display_name: String = "",
    val description: String = "",
    val free: Boolean = false
)

@Serializable
data class CliAgentModeInfo(
    val id: String = "",
    val name: String = "",
    val description: String = ""
)

@Serializable
data class CliAgentProviderPreset(
    val id: String = "",
    val name: String = "",
    val base_url: String = "",
    val default_model: String = "",
    val models: List<String> = emptyList(),
    val needs_key: Boolean = true,
    val free_note: String = "",
    val docs_url: String = ""
)

@Serializable
data class CliAgentAuthState(
    val success: Boolean = false,
    val signed_in: Boolean = false,
    val status: String = "idle", // idle | pending | ready | error
    val method: String = "",
    val provider: String = "",
    val model: String = "",
    val url: String = "",
    val code: String = "",
    val detail: String = "",
    val user: String = "",
    val error: String = "",
    val needs_setup: Boolean = false
)

@Serializable
data class CliAgentStatus(
    val success: Boolean = false,
    val agent: String = "",
    val display_name: String = "",
    val installed: Boolean = false,
    val running: Boolean = false,
    val starting: Boolean = false,
    val binary: String = "",
    val version: String = "",
    val signed_in: Boolean = false,
    val auth_required: Boolean = false,
    val auth_detail: String = "",
    val active_provider: String = "",
    val user: String = "",
    val needs_setup: Boolean = false,
    val supports_oauth: Boolean = false,
    val allow_anonymous: Boolean = false,
    val login_hint: String = "",
    val workspace_dir: String = "",
    val model: String = "",
    val mode: String = "",
    val models: List<CliAgentModelInfo> = emptyList(),
    val modes: List<CliAgentModeInfo> = emptyList(),
    val provider_presets: List<CliAgentProviderPreset> = emptyList(),
    val error: String = "",
    val logs: List<String> = emptyList(),
    val uptime_seconds: Long = 0,
    val pending_requests: Int = 0,
    val mcp_count: Int = 0
)

@Serializable
data class CliAgentSession(
    val id: String = "",
    val title: String = "",
    val workspace_dir: String = "",
    val model_id: String = "",
    val mode_id: String = "",
    val created_at: Long = 0,
    val updated_at: Long = 0,
    val running: Boolean = false
)

@Serializable
data class CliAgentTool(
    val id: String = "",
    val name: String = "",
    val title: String = "",
    val kind: String = "",
    val status: String = "RUNNING",
    val output: String = ""
)

@Serializable
data class CliAgentMessage(
    val id: String = "",
    val role: String = "assistant",
    val content: String = "",
    val thought: String = "",
    val tools: List<CliAgentTool> = emptyList(),
    val error: String = "",
    val model_id: String = "",
    val created_at: Long = 0,
    val streaming: Boolean = false
)

@Serializable
private data class SessionsEnvelope(
    val success: Boolean = false,
    val sessions: List<CliAgentSession> = emptyList(),
    val error: String? = null
)

@Serializable
private data class SessionNewEnvelope(
    val success: Boolean = false,
    val session: CliAgentSession? = null,
    val models: List<CliAgentModelInfo> = emptyList(),
    val modes: List<CliAgentModeInfo> = emptyList(),
    val model: String = "",
    val mode: String = "",
    val error: String? = null
)

@Serializable
private data class SessionReadEnvelope(
    val success: Boolean = false,
    val running: Boolean = false,
    val session: CliAgentSession? = null,
    val messages: List<CliAgentMessage> = emptyList(),
    val error: String? = null
)

@Serializable
private data class PromptEnvelope(
    val success: Boolean = false,
    val session_id: String = "",
    val turn_id: String = "",
    val error: String? = null
)

@Serializable
private data class SimpleEnvelope(
    val success: Boolean = false,
    val error: String? = null
)

sealed class CliAgentSocketEvent {
    data object Opened : CliAgentSocketEvent()
    data class Frame(val frame: JsonObject) : CliAgentSocketEvent()
    data class Closed(
        val error: String?,
        val disabled: Boolean = false,
        val outdated: Boolean = false
    ) : CliAgentSocketEvent()
}

/**
 * Shared HTTP + WebSocket client for all normalized CLI agents (`freebuff`, `kilo`, `goose`).
 */
class CliAgentClient(
    val agentId: String,
    private val bridge: AgyBridgeService = AgyBridgeService.instance
) {
    private val jsonType = "application/json".toMediaType()

    private fun url(path: String) =
        AuthPreferences.currentBridgeHttpUrl.trimEnd('/') + "/api/$agentId" + path

    private suspend fun getText(path: String): Pair<Int, String> = withContext(Dispatchers.IO) {
        val req = Request.Builder().url(url(path)).get().build()
        bridge.client.newCall(req).execute().use { resp ->
            resp.code to resp.body?.string().orEmpty()
        }
    }

    private suspend fun postJson(
        path: String,
        body: JsonObject = buildJsonObject {},
        timeoutSec: Long = 150
    ): Pair<Int, String> = withContext(Dispatchers.IO) {
        val client = bridge.client.newBuilder()
            .readTimeout(timeoutSec, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
        val req = Request.Builder()
            .url(url(path))
            .post(body.toString().toRequestBody(jsonType))
            .build()
        client.newCall(req).execute().use { resp ->
            resp.code to resp.body?.string().orEmpty()
        }
    }

    private fun checkHttp(code: Int, text: String) {
        if (code == 503) throw CliAgentUnavailableException("$agentId is turned off on the server", disabled = true)
        if (code == 404) throw CliAgentUnavailableException("Server update needed for $agentId", outdated = true)
        if (code !in 200..299) throw Exception("HTTP $code: ${text.take(200)}")
    }

    suspend fun status(): CliAgentStatus {
        val (code, text) = getText("/status")
        checkHttp(code, text)
        return CliAgentJson.decodeFromString(CliAgentStatus.serializer(), text)
    }

    suspend fun start(): Result<Unit> = runCatching {
        val (code, text) = postJson("/start", timeoutSec = 130)
        checkHttp(code, text)
        val env = CliAgentJson.decodeFromString(SimpleEnvelope.serializer(), text)
        if (!env.success) error(env.error ?: "Failed to start $agentId")
    }

    suspend fun restart(): Result<Unit> = runCatching {
        val (code, text) = postJson("/restart", timeoutSec = 130)
        checkHttp(code, text)
        val env = CliAgentJson.decodeFromString(SimpleEnvelope.serializer(), text)
        if (!env.success) error(env.error ?: "Failed to restart $agentId")
    }

    suspend fun stop(): Result<Unit> = runCatching {
        postJson("/stop", timeoutSec = 15)
    }

    suspend fun authStatus(): CliAgentAuthState {
        val (code, text) = getText("/auth/status")
        checkHttp(code, text)
        return CliAgentJson.decodeFromString(CliAgentAuthState.serializer(), text)
    }

    suspend fun startLogin(
        method: String = "",
        provider: String = "",
        model: String = "",
        apiKey: String = "",
        baseUrl: String = ""
    ): CliAgentAuthState {
        val body = buildJsonObject {
            if (method.isNotBlank()) put("method", method)
            if (provider.isNotBlank()) put("provider", provider)
            if (model.isNotBlank()) put("model", model)
            if (apiKey.isNotBlank()) put("api_key", apiKey)
            if (baseUrl.isNotBlank()) put("base_url", baseUrl)
        }
        val (code, text) = postJson("/auth/login", body, timeoutSec = 140)
        checkHttp(code, text)
        return CliAgentJson.decodeFromString(CliAgentAuthState.serializer(), text)
    }

    suspend fun pollLoginStatus(): CliAgentAuthState {
        val (code, text) = getText("/auth/login/status")
        checkHttp(code, text)
        return CliAgentJson.decodeFromString(CliAgentAuthState.serializer(), text)
    }

    suspend fun logout() {
        postJson("/auth/logout", timeoutSec = 20)
    }

    suspend fun setModel(sessionId: String?, modelId: String) {
        postJson(
            "/model",
            buildJsonObject {
                if (!sessionId.isNullOrBlank()) put("session_id", sessionId)
                put("model_id", modelId)
            },
            timeoutSec = 25
        )
    }

    suspend fun setMode(sessionId: String?, modeId: String) {
        postJson(
            "/mode",
            buildJsonObject {
                if (!sessionId.isNullOrBlank()) put("session_id", sessionId)
                put("mode_id", modeId)
            },
            timeoutSec = 25
        )
    }

    suspend fun listSessions(): List<CliAgentSession> {
        val (code, text) = getText("/sessions")
        checkHttp(code, text)
        return CliAgentJson.decodeFromString(SessionsEnvelope.serializer(), text).sessions
    }

    suspend fun newSession(workspaceDir: String, modelId: String, modeId: String): CliAgentSession {
        val (code, text) = postJson(
            "/session/new",
            buildJsonObject {
                if (workspaceDir.isNotBlank()) put("workspace_dir", workspaceDir)
                if (modelId.isNotBlank()) put("model_id", modelId)
                if (modeId.isNotBlank()) put("mode_id", modeId)
            },
            timeoutSec = 150
        )
        checkHttp(code, text)
        val env = CliAgentJson.decodeFromString(SessionNewEnvelope.serializer(), text)
        if (!env.success || env.session == null) error(env.error ?: "Failed creating $agentId session")
        return env.session
    }

    suspend fun readSession(sessionId: String): List<CliAgentMessage> =
        readSessionState(sessionId).first

    suspend fun readSessionState(sessionId: String): Pair<List<CliAgentMessage>, Boolean> {
        val (code, text) = postJson("/session/read", buildJsonObject { put("session_id", sessionId) }, timeoutSec = 30)
        checkHttp(code, text)
        val env = CliAgentJson.decodeFromString(SessionReadEnvelope.serializer(), text)
        val isRunning = env.running || env.session?.running == true || env.messages.any { it.streaming }
        return env.messages to isRunning
    }

    suspend fun sendPrompt(
        sessionId: String,
        text: String,
        workspaceDir: String,
        modelId: String,
        modeId: String
    ): String {
        val (code, bodyText) = postJson(
            "/session/prompt",
            buildJsonObject {
                put("session_id", sessionId)
                put("text", text)
                if (workspaceDir.isNotBlank()) put("workspace_dir", workspaceDir)
                if (modelId.isNotBlank()) put("model_id", modelId)
                if (modeId.isNotBlank()) put("mode_id", modeId)
            },
            timeoutSec = 160
        )
        checkHttp(code, bodyText)
        val env = CliAgentJson.decodeFromString(PromptEnvelope.serializer(), bodyText)
        if (!env.success) error(env.error ?: "Failed sending prompt")
        return env.session_id.ifBlank { sessionId }
    }

    suspend fun cancel(sessionId: String) {
        postJson("/session/cancel", buildJsonObject { put("session_id", sessionId) }, timeoutSec = 15)
    }

    suspend fun deleteSession(sessionId: String) {
        postJson("/session/delete", buildJsonObject { put("session_id", sessionId) }, timeoutSec = 15)
    }

    suspend fun replyPermission(key: String, outcome: String, optionId: String = "") {
        postJson(
            "/requests/$key/reply",
            buildJsonObject {
                put("outcome", outcome)
                if (optionId.isNotBlank()) put("optionId", optionId)
            },
            timeoutSec = 15
        )
    }

    fun events(since: Long? = null): Flow<CliAgentSocketEvent> = callbackFlow {
        val base = AuthPreferences.currentBridgeWsUrl.trimEnd('/')
        val wsUrl = "$base/api/$agentId/ws" + if (since != null && since >= 0L) "?since=$since" else ""
        val req = Request.Builder().url(wsUrl).build()
        val socket = bridge.client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                trySend(CliAgentSocketEvent.Opened)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val obj = runCatching { CliAgentJson.parseToJsonElement(text).jsonObject }.getOrNull() ?: return
                trySend(CliAgentSocketEvent.Frame(obj))
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                trySend(CliAgentSocketEvent.Closed(reason.ifBlank { null }))
                close()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val rc = response?.code
                trySend(
                    CliAgentSocketEvent.Closed(
                        error = t.message ?: "WebSocket failure ($rc)",
                        disabled = rc == 503,
                        outdated = rc == 404
                    )
                )
                close()
            }
        })
        awaitClose { runCatching { socket.cancel() } }
    }.buffer(Channel.UNLIMITED)

    companion object {
        fun bridgeIdOf(kind: AgentKind): String = when (kind) {
            AgentKind.FREEBUFF -> "freebuff"
            AgentKind.KILO -> "kilo"
            AgentKind.GOOSE -> "goose"
            else -> kind.name.lowercase()
        }
    }
}
