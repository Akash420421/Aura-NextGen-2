package com.example.gemini.data.agent.codex

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

data class CodexMcpServer(
    val name: String,
    val config: JsonObject,
    val status: String?,
    val error: String?,
    val toolCount: Int
)

/** Pure Kotlin MCP server snapshot codec and status merger used by [CodexChatBackend] and JVM tests. */
object CodexMcpCache {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    fun decodeSnapshot(raw: String?): List<CodexMcpServer> = runCatching {
        val text = raw?.takeIf { it.isNotBlank() } ?: return@runCatching emptyList()
        val arr = json.parseToJsonElement(text) as? JsonArray ?: return@runCatching emptyList()
        arr.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val name = (o["name"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            CodexMcpServer(
                name = name,
                config = o["config"] as? JsonObject ?: JsonObject(emptyMap()),
                status = (o["status"] as? JsonPrimitive)?.contentOrNull,
                error = (o["error"] as? JsonPrimitive)?.contentOrNull,
                toolCount = (o["toolCount"] as? JsonPrimitive)?.let { it.intOrNull ?: it.longOrNull?.toInt() } ?: 0
            )
        }
    }.getOrDefault(emptyList())

    fun encodeSnapshot(list: List<CodexMcpServer>): String =
        JsonArray(list.map { s ->
            buildJsonObject {
                put("name", s.name)
                put("config", s.config)
                s.status?.let { put("status", it) }
                s.error?.let { put("error", it) }
                put("toolCount", s.toolCount)
            }
        }).toString()

    fun mergeConfigWithPrevious(configObj: JsonObject, previous: List<CodexMcpServer>): List<CodexMcpServer> {
        val previousByName = previous.associateBy { it.name }
        return configObj.keys.sorted().map { name ->
            val prev = previousByName[name]
            val cfg = configObj[name] as? JsonObject ?: JsonObject(emptyMap())
            val cfgDisabled = (cfg["enabled"] as? JsonPrimitive)?.contentOrNull?.equals("false", ignoreCase = true) == true
            val mergedStatus = when {
                cfgDisabled -> "disabled"
                prev?.status == "disabled" -> null
                else -> prev?.status
            }
            CodexMcpServer(
                name = name,
                config = cfg,
                status = mergedStatus,
                error = if (cfgDisabled) null else prev?.error,
                toolCount = if (cfgDisabled) 0 else (prev?.toolCount ?: 0)
            )
        }
    }

    fun mergeLiveStatus(baseList: List<CodexMcpServer>, liveData: List<JsonElement>): List<CodexMcpServer> {
        val liveByName = liveData.mapNotNull { it as? JsonObject }
            .associateBy { (it["name"] as? JsonPrimitive)?.contentOrNull.orEmpty() }
        if (liveByName.isEmpty()) return baseList
        return baseList.map { base ->
            if (base.status == "disabled") return@map base
            val st = liveByName[base.name] ?: return@map base
            val toolsError = (st["toolsError"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            val authStatus = (st["authStatus"] as? JsonPrimitive)?.contentOrNull
            val rawRuntime = (st["runtimeStatus"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            val runtimeStatus = when {
                toolsError != null -> "failed"
                rawRuntime == "cancelled" && base.status == "connected" -> "connected"
                rawRuntime != null -> rawRuntime
                authStatus == "notLoggedIn" -> "authenticationRequired"
                else -> "connected"
            }
            val toolCount = when (val t = st["tools"]) {
                is JsonObject -> t.size
                is JsonArray -> t.size
                else -> base.toolCount
            }
            val mergedError = when {
                toolsError != null -> toolsError
                runtimeStatus == "connected" -> null
                runtimeStatus == "cancelled" && base.status == "connected" -> null
                else -> base.error
            }
            base.copy(status = runtimeStatus, error = mergedError, toolCount = toolCount)
        }
    }
}
