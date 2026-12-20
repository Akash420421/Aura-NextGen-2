package com.example.gemini.data.agent.zcode

import com.example.gemini.data.agent.opencode.bool
import com.example.gemini.data.agent.opencode.long
import com.example.gemini.data.agent.opencode.o
import com.example.gemini.data.agent.opencode.obj
import com.example.gemini.data.agent.opencode.str
import com.example.gemini.data.preferences.AuthPreferences
import com.example.gemini.data.remote.AgyBridgeService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit

val ZcodeJson = Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = true; isLenient = true }

class ZcodeUnavailableException(message: String, val disabled: Boolean = false, val outdated: Boolean = false) : Exception(message)

class ZcodeRpcException(message: String, val code: Int? = null, val unavailable: Boolean = false) : Exception(message)

@Serializable
data class ZcodeUser(
    val user_id: String? = null,
    val email: String? = null,
    val name: String? = null,
    val avatar: String? = null
)

@Serializable
data class ZcodeStatus(
    val success: Boolean = false,
    val installed: Boolean = false,
    val node_missing: Boolean = false,
    val running: Boolean = false,
    val starting: Boolean = false,
    val binary: String? = null,
    val node_binary: String? = null,
    val node_version: String? = null,
    val version: String? = null,
    val error: String? = null,
    val logs: List<String>? = null,
    val uptime_seconds: Long? = null,
    val signed_in: Boolean = false,
    val active_provider: String? = null,
    val user: ZcodeUser? = null,
    val credential_secret_ready: Boolean = false,
    val web_url: String? = null,
    val console_url: String? = null,
    val workspace_dir: String? = null
)

@Serializable
data class ZcodeCliJob(
    val kind: String = "",
    val running: Boolean = false,
    val exit_code: Int? = null,
    val log: String = ""
)

@Serializable
data class ZcodeAuthLoginState(
    val success: Boolean = false,
    val signed_in: Boolean = false,
    val verified: Boolean = false,
    val flow_id: String = "",
    val provider: String = "",
    val status: String = "idle", // "idle" | "pending" | "ready" | "error"
    val url: String? = null,
    val model: String? = null,
    val user: ZcodeUser? = null,
    val error: String? = null,
    val start_plan_active: Boolean = false,
    val active_plan: String? = null
)

@Serializable
data class ZcodePublicProvider(
    val provider_id: String = "",
    val template_id: String = "",
    val name: String = "",
    val enabled: Boolean = true,
    val api_type: String = "anthropic-messages",
    val access_type: String = "api-key",
    val base_url: String = "",
    val api_key_hint: String = "",
    val has_key: Boolean = false,
    val models: List<String> = emptyList()
)

@Serializable
data class ZcodeBuiltinTemplate(
    val template_id: String = "",
    val name: String = "",
    val api_type: String = "",
    val access_type: String = "",
    val base_url: String = "",
    val models: List<String> = emptyList(),
    val docs_url: String = ""
)

@Serializable
data class ZcodeDefaultSelection(
    val providerId: String = "",
    val modelId: String = ""
)

@Serializable
data class ZcodeProvidersResponse(
    val success: Boolean = false,
    val providers: List<ZcodePublicProvider> = emptyList(),
    val default_selection: ZcodeDefaultSelection? = null,
    val templates: List<ZcodeBuiltinTemplate> = emptyList(),
    val error: String? = null
)

@Serializable
data class ZcodeProviderTestResponse(
    val success: Boolean = false,
    val ok: Boolean = false,
    val status: Int = 0,
    val latency_ms: Long = 0,
    val url: String = "",
    val error: String = ""
)

@Serializable
private data class CliJobEnvelope(val success: Boolean = false, val error: String? = null, val job: ZcodeCliJob? = null)

@Serializable
private data class SimpleEnvelope(val success: Boolean = false, val error: String? = null)

sealed class ZcodeSocketEvent {
    data object Opened : ZcodeSocketEvent()
    data class Frame(val frame: JsonObject) : ZcodeSocketEvent()
    data class Closed(val error: String?, val disabled: Boolean = false, val outdated: Boolean = false) : ZcodeSocketEvent()
}

class ZcodeBridgeClient(private val bridge: AgyBridgeService = AgyBridgeService.instance) {
    private val jsonType = "application/json".toMediaType()

    private fun url(path: String) = AuthPreferences.currentBridgeHttpUrl.trimEnd('/') + "/api/zcode" + path

    private fun authed(req: Request.Builder): Request.Builder = req

    private suspend fun getText(path: String): Pair<Int, String> = withContext(Dispatchers.IO) {
        val req = authed(Request.Builder().url(url(path)).get()).build()
        bridge.client.newCall(req).execute().use { resp ->
            resp.code to resp.body?.string().orEmpty()
        }
    }

    private suspend fun postJson(path: String, body: JsonObject, timeoutSec: Long = 120): Pair<Int, String> = withContext(Dispatchers.IO) {
        val client = if (timeoutSec == 120L) bridge.client else bridge.client.newBuilder()
            .readTimeout(timeoutSec, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
        val req = authed(
            Request.Builder()
                .url(url(path))
                .post(body.toString().toRequestBody(jsonType))
        ).build()
        client.newCall(req).execute().use { resp ->
            resp.code to resp.body?.string().orEmpty()
        }
    }

    private suspend fun deletePath(path: String): Pair<Int, String> = withContext(Dispatchers.IO) {
        val req = authed(Request.Builder().url(url(path)).delete()).build()
        bridge.client.newCall(req).execute().use { resp ->
            resp.code to resp.body?.string().orEmpty()
        }
    }

    suspend fun status(): ZcodeStatus {
        val (code, text) = getText("/status")
        if (code == 503) throw ZcodeUnavailableException("ZCode is disabled on the bridge", disabled = true)
        if (code == 404) throw ZcodeUnavailableException("Bridge does not support ZCode yet", outdated = true)
        if (code !in 200..299) throw ZcodeRpcException("Status failed (HTTP $code): $text", unavailable = true)
        return ZcodeJson.decodeFromString(ZcodeStatus.serializer(), text)
    }

    suspend fun startServer() {
        val (code, text) = postJson("/start", buildJsonObject {}, timeoutSec = 60)
        if (code == 503) throw ZcodeUnavailableException("ZCode is disabled on the bridge", disabled = true)
        if (code == 404) throw ZcodeUnavailableException("Bridge does not support ZCode yet", outdated = true)
        val env = runCatching { ZcodeJson.decodeFromString(SimpleEnvelope.serializer(), text) }.getOrNull()
        if (code !in 200..299 || env?.success == false) {
            throw ZcodeRpcException(env?.error ?: "ZCode failed to start ($code)", unavailable = true)
        }
    }

    suspend fun restartServer() {
        val (code, text) = postJson("/restart", buildJsonObject {}, timeoutSec = 60)
        val env = runCatching { ZcodeJson.decodeFromString(SimpleEnvelope.serializer(), text) }.getOrNull()
        if (code !in 200..299 || env?.success == false) {
            throw ZcodeRpcException(env?.error ?: "ZCode restart failed ($code)", unavailable = true)
        }
    }

    suspend fun rpc(method: String, params: JsonObject = buildJsonObject {}, timeoutMs: Int = 90_000): JsonElement {
        val body = buildJsonObject {
            put("method", method)
            put("params", params)
            put("timeout_ms", timeoutMs)
        }
        val (code, text) = postJson("/rpc", body, timeoutSec = (timeoutMs / 1000L + 15L).coerceAtLeast(30L))
        if (code == 503) throw ZcodeUnavailableException("ZCode is disabled on the bridge", disabled = true)
        if (code == 404) throw ZcodeUnavailableException("Bridge does not support ZCode yet", outdated = true)
        val obj = runCatching { ZcodeJson.parseToJsonElement(text).obj() }.getOrNull()
            ?: throw ZcodeRpcException("Invalid ZCode RPC response (HTTP $code): ${text.take(200)}", unavailable = true)
        if (obj.bool("success") != true) {
            val err = obj.str("error") ?: "ZCode RPC $method failed"
            val rpcCode = obj.long("code")?.toInt()
            val unavail = obj.bool("zcode_unavailable") == true
            throw ZcodeRpcException(err, code = rpcCode, unavailable = unavail)
        }
        return obj["result"] ?: JsonNull
    }

    suspend fun reply(key: String, result: JsonObject) {
        val (code, text) = postJson("/requests/$key/reply", buildJsonObject { put("result", result) })
        val env = runCatching { ZcodeJson.decodeFromString(SimpleEnvelope.serializer(), text) }.getOrNull()
        if (code !in 200..299 || env?.success == false) {
            throw ZcodeRpcException(env?.error ?: "Reply failed ($code)")
        }
    }

    suspend fun startCliInstall(): ZcodeCliJob? {
        val (code, text) = postJson("/cli/install", buildJsonObject {})
        val env = runCatching { ZcodeJson.decodeFromString(CliJobEnvelope.serializer(), text) }.getOrNull()
        if (code !in 200..299 || env?.success == false) {
            throw ZcodeRpcException(env?.error ?: "Failed to start ZCode install ($code)")
        }
        return env?.job
    }

    suspend fun startCliUpdate(): ZcodeCliJob? {
        val (code, text) = postJson("/cli/update", buildJsonObject {})
        val env = runCatching { ZcodeJson.decodeFromString(CliJobEnvelope.serializer(), text) }.getOrNull()
        if (code !in 200..299 || env?.success == false) {
            throw ZcodeRpcException(env?.error ?: "Failed to start ZCode update ($code)")
        }
        return env?.job
    }

    suspend fun startCliRemove(deleteSettings: Boolean = false): ZcodeCliJob? {
        val (code, text) = postJson("/cli/remove", buildJsonObject { put("delete_settings", deleteSettings) })
        val env = runCatching { ZcodeJson.decodeFromString(CliJobEnvelope.serializer(), text) }.getOrNull()
        if (code !in 200..299 || env?.success == false) {
            throw ZcodeRpcException(env?.error ?: "Failed to start ZCode removal ($code)")
        }
        return env?.job
    }

    suspend fun getJsonObj(path: String): JsonObject {
        val (code, text) = getText(path)
        val obj = runCatching { ZcodeJson.parseToJsonElement(text).obj() }.getOrNull()
            ?: throw ZcodeRpcException("Invalid response ($code) from $path")
        if (code !in 200..299 || obj.bool("success") == false) {
            throw ZcodeRpcException(obj.str("error") ?: "Request failed ($code)")
        }
        return obj
    }

    suspend fun postJsonObj(path: String, body: JsonObject, timeoutSec: Long = 120): JsonObject {
        val (code, text) = postJson(path, body, timeoutSec = timeoutSec)
        val obj = runCatching { ZcodeJson.parseToJsonElement(text).obj() }.getOrNull()
            ?: throw ZcodeRpcException("Invalid response ($code) from $path")
        if (code !in 200..299 || obj.bool("success") == false) {
            throw ZcodeRpcException(obj.str("error") ?: "Request failed ($code)")
        }
        return obj
    }

    suspend fun deleteJsonObj(path: String): JsonObject {
        val (code, text) = deletePath(path)
        val obj = runCatching { ZcodeJson.parseToJsonElement(text).obj() }.getOrNull()
            ?: throw ZcodeRpcException("Invalid response ($code) from $path")
        if (code !in 200..299 || obj.bool("success") == false) {
            throw ZcodeRpcException(obj.str("error") ?: "Delete failed ($code)")
        }
        return obj
    }

    suspend fun cliJob(): ZcodeCliJob? {
        val (_, text) = getText("/cli/job")
        return runCatching { ZcodeJson.decodeFromString(CliJobEnvelope.serializer(), text).job }.getOrNull()
    }

    suspend fun authStatus(refresh: Boolean = false): ZcodeAuthLoginState {
        val path = if (refresh) "/auth/status?refresh=1" else "/auth/status"
        val (_, text) = getText(path)
        return runCatching { ZcodeJson.decodeFromString(ZcodeAuthLoginState.serializer(), text) }
            .getOrElse { ZcodeAuthLoginState() }
    }

    suspend fun startOAuthLogin(provider: String): ZcodeAuthLoginState {
        val (code, text) = postJson("/auth/login", buildJsonObject { put("provider", provider) }, timeoutSec = 25)
        val parsed = runCatching { ZcodeJson.decodeFromString(ZcodeAuthLoginState.serializer(), text) }.getOrNull()
        if (code !in 200..299 || parsed?.success == false) {
            throw ZcodeRpcException(parsed?.error ?: "Failed to start ZCode login ($code)")
        }
        return parsed ?: ZcodeAuthLoginState()
    }

    suspend fun pollOAuthLogin(): ZcodeAuthLoginState {
        val (_, text) = getText("/auth/login/status")
        return runCatching { ZcodeJson.decodeFromString(ZcodeAuthLoginState.serializer(), text) }
            .getOrElse { ZcodeAuthLoginState() }
    }

    suspend fun logout() {
        postJson("/auth/logout", buildJsonObject {})
    }

    suspend fun providers(): ZcodeProvidersResponse {
        val (_, text) = getText("/providers")
        return runCatching { ZcodeJson.decodeFromString(ZcodeProvidersResponse.serializer(), text) }
            .getOrElse { ZcodeProvidersResponse(success = false, error = it.message) }
    }

    suspend fun saveProvider(payload: JsonObject) {
        val (code, text) = postJson("/providers", payload)
        val env = runCatching { ZcodeJson.decodeFromString(SimpleEnvelope.serializer(), text) }.getOrNull()
        if (code !in 200..299 || env?.success == false) {
            throw ZcodeRpcException(env?.error ?: "Failed saving provider ($code)")
        }
    }

    suspend fun setDefaultSelection(providerId: String, modelId: String) {
        val (code, text) = postJson(
            "/providers/default",
            buildJsonObject {
                put("provider_id", providerId)
                put("model_id", modelId)
            }
        )
        val env = runCatching { ZcodeJson.decodeFromString(SimpleEnvelope.serializer(), text) }.getOrNull()
        if (code !in 200..299 || env?.success == false) {
            throw ZcodeRpcException(env?.error ?: "Failed setting default model ($code)")
        }
    }

    suspend fun deleteProvider(providerId: String) {
        val (code, text) = deletePath("/providers/$providerId")
        val env = runCatching { ZcodeJson.decodeFromString(SimpleEnvelope.serializer(), text) }.getOrNull()
        if (code !in 200..299 || env?.success == false) {
            throw ZcodeRpcException(env?.error ?: "Failed removing provider ($code)")
        }
    }

    suspend fun testProvider(payload: JsonObject): ZcodeProviderTestResponse {
        val (_, text) = postJson("/providers/test", payload, timeoutSec = 25)
        return runCatching { ZcodeJson.decodeFromString(ZcodeProviderTestResponse.serializer(), text) }
            .getOrElse { ZcodeProviderTestResponse(success = false, error = it.message.orEmpty()) }
    }

    fun events(since: Long? = null): Flow<ZcodeSocketEvent> = callbackFlow {
        val base = AuthPreferences.currentBridgeWsUrl.trimEnd('/')
        val wsUrl = "$base/api/zcode/ws" + if (since != null && since >= 0L) "?since=$since" else ""
        val req = authed(Request.Builder().url(wsUrl)).build()
        val socket = bridge.client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                trySend(ZcodeSocketEvent.Opened)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val obj = runCatching { ZcodeJson.parseToJsonElement(text).obj() }.getOrNull() ?: return
                trySend(ZcodeSocketEvent.Frame(obj))
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                trySend(ZcodeSocketEvent.Closed(reason.ifBlank { null }))
                close()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val rc = response?.code
                trySend(
                    ZcodeSocketEvent.Closed(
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
}
