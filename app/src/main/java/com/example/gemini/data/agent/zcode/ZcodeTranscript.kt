package com.example.gemini.data.agent.zcode

import com.example.gemini.data.agent.opencode.a
import com.example.gemini.data.agent.opencode.bool
import com.example.gemini.data.agent.opencode.long
import com.example.gemini.data.agent.opencode.o
import com.example.gemini.data.agent.opencode.obj
import com.example.gemini.data.agent.opencode.str
import com.example.gemini.domain.model.ChatMessage
import com.example.gemini.domain.model.MessageRole
import com.example.gemini.domain.model.TokenUsage
import com.example.gemini.domain.model.ToolCall
import com.example.gemini.domain.model.ToolType
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * In-memory transcript state for one ZCode session, built from `session/read`
 * (history recovery, skipping hidden `semantics.uiVisibility == "hidden"` messages)
 * and live `session/event` notifications (`turn.started`, `model.streaming`,
 * `tool.updated`, `turn.completed`, `turn.failed`).
 */
class ZcodeTranscript(var sessionId: String = "") {

    private class TurnState(val id: String) {
        var userText: String? = null
        val assistantText = StringBuilder()
        val thoughtText = StringBuilder()
        val tools = LinkedHashMap<String, ToolState>()
        var modelId: String? = null
        var status = "inProgress" // "inProgress" | "completed" | "failed" | "cancelled"
        var error: String? = null
        var createdAt: Long = System.currentTimeMillis()
        var durationMs: Long? = null
        var usage: TokenUsage? = null
    }

    private class ToolState(
        val id: String,
        var name: String,
        var command: String = "",
        var status: String = "RUNNING",
        var output: String = "",
        var filePath: String? = null
    )

    private val turns = LinkedHashMap<String, TurnState>()
    private var optimisticUserText: String? = null
    private var optimisticUserTs: Long = 0L

    var isStreaming: Boolean = false
        private set

    fun reset(id: String) {
        sessionId = id
        turns.clear()
        optimisticUserText = null
        isStreaming = false
    }

    fun addOptimisticUserPrompt(text: String) {
        optimisticUserText = text
        optimisticUserTs = System.currentTimeMillis()
        isStreaming = true
    }

    fun clearOptimisticIfMatched(userText: String) {
        if (optimisticUserText == userText) {
            optimisticUserText = null
        }
    }

    /** Replaces history cleanly from `session/read` (`messages` array). */
    fun applyHistory(messages: JsonArray) {
        turns.clear()
        var currentTurn: TurnState? = null
        var synthIdx = 0

        for (el in messages) {
            val obj = el.obj() ?: continue
            val info = obj.o("info") ?: continue
            val semantics = info.o("semantics")
            if (semantics?.str("uiVisibility") == "hidden") continue

            val role = info.str("role").orEmpty()
            val msgId = info.str("messageId") ?: "h_${synthIdx++}"
            val parentId = info.str("parentMessageId")
            val modelObj = info.o("model")
            val modelStr = listOfNotNull(modelObj?.str("providerId"), modelObj?.str("modelId"))
                .takeIf { it.size == 2 }?.joinToString("/")
            val created = info.o("time")?.long("created") ?: System.currentTimeMillis()
            val completed = info.o("time")?.long("completed")
            val parts = obj.a("parts").orEmpty()

            if (role == "user") {
                val text = parts.mapNotNull { it.obj() }.filter { it.str("type") == "text" }
                    .joinToString("\n") { it.str("text").orEmpty() }.trim()
                val t = TurnState(id = msgId).apply {
                    userText = text
                    this.createdAt = created
                    status = "completed"
                    if (modelStr != null) modelId = modelStr
                }
                turns[msgId] = t
                currentTurn = t
                clearOptimisticIfMatched(text)
            } else if (role == "assistant") {
                val turnKey = parentId?.takeIf { turns.containsKey(it) } ?: msgId
                val turn = turns.getOrPut(turnKey) {
                    TurnState(id = turnKey).apply {
                        this.createdAt = created
                        this.status = "completed"
                    }
                }
                currentTurn = turn
                if (modelStr != null) turn.modelId = modelStr
                if (completed != null && completed >= created) {
                    turn.durationMs = completed - created
                }
                info.o("tokens")?.let { tok ->
                    val input = tok.long("input")?.toInt() ?: 0
                    val output = tok.long("output")?.toInt() ?: 0
                    val total = tok.long("total")?.toInt() ?: (input + output)
                    val cacheRead = tok.o("cache")?.long("read")?.toInt() ?: 0
                    val reasoning = tok.long("reasoning")?.toInt() ?: 0
                    turn.usage = TokenUsage(
                        promptTokens = input,
                        outputTokens = output,
                        cachedTokens = cacheRead,
                        totalTokens = total,
                        reasoningTokens = reasoning,
                        durationMs = turn.durationMs ?: 0L,
                        model = turn.modelId
                    )
                }

                for (pEl in parts) {
                    val p = pEl.obj() ?: continue
                    when (p.str("type")) {
                        "text" -> {
                            val txt = p.str("text").orEmpty()
                            if (txt.isNotEmpty()) {
                                if (turn.assistantText.isNotEmpty()) turn.assistantText.append("\n")
                                turn.assistantText.append(txt)
                            }
                        }
                        "reasoning", "thinking" -> {
                            val txt = p.str("text") ?: p.str("reasoning").orEmpty()
                            if (txt.isNotEmpty()) {
                                if (turn.thoughtText.isNotEmpty()) turn.thoughtText.append("\n")
                                turn.thoughtText.append(txt)
                            }
                        }
                        "tool" -> {
                            val callId = p.str("callId") ?: continue
                            val toolName = p.str("tool") ?: "tool"
                            val stObj = p.o("state")
                            val inpObj = stObj?.o("input")
                            val rawStatus = stObj?.str("status").orEmpty().lowercase()
                            val mappedStatus = when {
                                rawStatus == "completed" || rawStatus == "success" -> "SUCCESS"
                                rawStatus == "error" || rawStatus == "failed" || rawStatus == "denied" -> "FAILED"
                                rawStatus == "running" || rawStatus == "pending" -> "RUNNING"
                                stObj?.containsKey("output") == true -> "SUCCESS"
                                else -> "SUCCESS"
                            }
                            val cmd = extractToolCommand(toolName, inpObj)
                            val outStr = stObj?.str("output") ?: extractErrorText(stObj, "error").orEmpty()
                            turn.tools[callId] = ToolState(
                                id = callId,
                                name = toolName,
                                command = cmd,
                                status = mappedStatus,
                                output = outStr,
                                filePath = inpObj?.str("file_path") ?: inpObj?.str("path")
                            )
                        }
                    }
                }
                if (info.str("finish").isNullOrBlank() && turn.status != "completed") {
                    turn.status = "inProgress"
                }
            }
        }
        isStreaming = turns.values.any { it.status == "inProgress" }
    }

    /** Applies a single `session/event` notification params object. Returns true if state changed. */
    fun applyEvent(params: JsonObject): Boolean {
        val type = params.str("type") ?: return false
        val turnId = params.str("turnId") ?: "live_turn"
        val payload = params.o("payload") ?: JsonObject(emptyMap())
        val ts = params.long("timestamp") ?: System.currentTimeMillis()

        when (type) {
            "turn.started" -> {
                val inputText = payload.str("input").orEmpty()
                val t = turns.getOrPut(turnId) {
                    TurnState(id = turnId).apply {
                        userText = inputText.ifBlank { optimisticUserText }
                        createdAt = ts
                    }
                }
                if (inputText.isNotBlank()) t.userText = inputText
                optimisticUserText = null
                t.status = "inProgress"
                isStreaming = true
                return true
            }
            "session.updated" -> {
                val t = turns[turnId] ?: turns.values.lastOrNull() ?: return false
                val pId = payload.str("providerId")
                val mId = payload.str("modelId")
                if (!pId.isNullOrBlank() && !mId.isNullOrBlank()) {
                    t.modelId = "$pId/$mId"
                }
                return false
            }
            "model.streaming" -> {
                val t = turns.getOrPut(turnId) { TurnState(id = turnId).apply { createdAt = ts } }
                val kind = payload.str("kind").orEmpty()
                val delta = payload.str("delta").orEmpty()
                when (kind) {
                    "text_delta" -> {
                        if (delta.isNotEmpty()) t.assistantText.append(delta)
                        return true
                    }
                    "reasoning_delta", "thinking_delta" -> {
                        if (delta.isNotEmpty()) t.thoughtText.append(delta)
                        return true
                    }
                    "tool_call" -> {
                        val callId = payload.str("toolCallId") ?: return false
                        val name = payload.str("toolName") ?: "tool"
                        val inputObj = payload.o("input")
                        val tool = t.tools.getOrPut(callId) { ToolState(id = callId, name = name) }
                        tool.name = name
                        tool.command = extractToolCommand(name, inputObj)
                        tool.filePath = inputObj?.str("file_path") ?: inputObj?.str("path")
                        return true
                    }
                    else -> return false
                }
            }
            "tool.updated" -> {
                val t = turns.getOrPut(turnId) { TurnState(id = turnId).apply { createdAt = ts } }
                val kind = payload.str("kind").orEmpty()
                val callId = payload.str("toolCallId") ?: return false
                val toolName = payload.str("toolName") ?: "tool"
                val tool = t.tools.getOrPut(callId) { ToolState(id = callId, name = toolName) }
                when (kind) {
                    "scheduled", "started" -> {
                        tool.status = "RUNNING"
                        return true
                    }
                    "result" -> {
                        val res = payload.o("result")
                        val ok = res?.bool("success") != false
                        tool.status = if (ok) "SUCCESS" else "FAILED"
                        tool.output = res?.str("content") ?: extractErrorText(res, "error").orEmpty()
                        return true
                    }
                    else -> return false
                }
            }
            "turn.completed" -> {
                val t = turns.getOrPut(turnId) { TurnState(id = turnId).apply { createdAt = ts } }
                val resultType = payload.str("resultType").orEmpty()
                val respText = payload.str("response").orEmpty()
                if (respText.isNotEmpty() && t.assistantText.isEmpty()) {
                    t.assistantText.append(respText)
                }
                t.durationMs = payload.long("duration")
                payload.o("usage")?.let { u ->
                    val input = u.long("inputTokens")?.toInt() ?: 0
                    val output = u.long("outputTokens")?.toInt() ?: 0
                    val total = u.long("totalTokens")?.toInt() ?: (input + output)
                    val cacheRead = u.long("cacheReadTokens")?.toInt() ?: 0
                    val reasoning = u.long("reasoningTokens")?.toInt() ?: 0
                    t.usage = TokenUsage(
                        promptTokens = input,
                        outputTokens = output,
                        cachedTokens = cacheRead,
                        totalTokens = total,
                        reasoningTokens = reasoning,
                        durationMs = t.durationMs ?: 0L,
                        model = t.modelId
                    )
                }
                t.status = if (resultType == "cancelled") "cancelled" else "completed"
                t.tools.values.forEach { if (it.status == "RUNNING") it.status = if (resultType == "cancelled") "TERMINATED" else "SUCCESS" }
                isStreaming = false
                return true
            }
            "turn.failed" -> {
                val t = turns.getOrPut(turnId) { TurnState(id = turnId).apply { createdAt = ts } }
                t.error = extractErrorText(payload, "error") ?: payload.str("message") ?: "Turn failed"
                t.status = "failed"
                t.tools.values.forEach { if (it.status == "RUNNING") it.status = "FAILED" }
                isStreaming = false
                return true
            }
        }
        return false
    }

    fun toChatMessages(conversationId: String): List<ChatMessage> {
        val out = mutableListOf<ChatMessage>()
        turns.values.forEach { turn ->
            val uText = turn.userText
            if (!uText.isNullOrBlank()) {
                out.add(
                    ChatMessage(
                        id = "${turn.id}_user",
                        conversationId = conversationId,
                        role = MessageRole.USER,
                        content = uText,
                        createdAt = turn.createdAt,
                        modelId = turn.modelId
                    )
                )
            }
            val toolCalls = turn.tools.values.mapIndexed { idx, tool ->
                ToolCall(
                    id = tool.id,
                    name = tool.name,
                    toolType = mapToolType(tool.name),
                    command = tool.command.ifBlank { tool.name },
                    status = tool.status,
                    output = tool.output,
                    stepIndex = idx,
                    filePath = tool.filePath
                )
            }
            val aText = buildString {
                append(turn.assistantText)
                if (!turn.error.isNullOrBlank()) {
                    if (isNotEmpty()) append("\n\n")
                    append("Error: ").append(turn.error)
                }
            }
            val streamingTurn = turn.status == "inProgress"
            if (aText.isNotBlank() || turn.thoughtText.isNotEmpty() || toolCalls.isNotEmpty() || streamingTurn) {
                out.add(
                    ChatMessage(
                        id = "${turn.id}_assistant",
                        conversationId = conversationId,
                        role = MessageRole.ASSISTANT,
                        content = aText,
                        thoughtText = turn.thoughtText.toString().ifBlank { null },
                        thoughtDurationMs = turn.durationMs,
                        toolCalls = toolCalls,
                        isStreaming = streamingTurn,
                        tokenUsage = turn.usage,
                        createdAt = turn.createdAt + 1L,
                        modelId = turn.modelId
                    )
                )
            }
        }
        optimisticUserText?.let { pending ->
            out.add(
                ChatMessage(
                    id = "optimistic_user",
                    conversationId = conversationId,
                    role = MessageRole.USER,
                    content = pending,
                    createdAt = optimisticUserTs
                )
            )
            if (turns.values.none { it.status == "inProgress" }) {
                out.add(
                    ChatMessage(
                        id = "optimistic_assistant",
                        conversationId = conversationId,
                        role = MessageRole.ASSISTANT,
                        content = "",
                        isStreaming = true,
                        createdAt = optimisticUserTs + 1L
                    )
                )
            }
        }
        return out
    }

    companion object {
        internal fun extractErrorText(obj: JsonObject?, key: String = "error"): String? {
            if (obj == null) return null
            val el = obj[key] ?: return null
            if (el is JsonPrimitive && el.isString) {
                return el.content.trim().takeIf { it.isNotEmpty() }
            }
            val errObj = el as? JsonObject ?: return el.toString().trim().takeIf { it.isNotEmpty() && it != "null" }
            val primary = errObj.str("message")?.trim()?.takeIf { it.isNotEmpty() }
                ?: errObj.str("underlyingErrorMessage")?.trim()?.takeIf { it.isNotEmpty() }
                ?: errObj.str("detail")?.trim()?.takeIf { it.isNotEmpty() }
            val detail = errObj.str("detail")?.trim()?.takeIf { it.isNotEmpty() && it != primary }
            val code = errObj.str("code")?.trim()?.takeIf { it.isNotEmpty() }
            return when {
                primary != null && detail != null -> "$primary ($detail)"
                primary != null -> primary
                code != null -> code
                else -> extractErrorText(errObj, "error")
                    ?: errObj.str("type")?.trim()?.takeIf { it.isNotEmpty() }
            }
        }

        fun mapToolType(name: String): ToolType = when (name.lowercase()) {
            "bash", "shell", "run_command" -> ToolType.BASH
            "read", "view_file" -> ToolType.VIEW_FILE
            "edit", "write", "multiedit", "apply_patch" -> ToolType.EDIT_FILE
            "glob", "find" -> ToolType.FIND
            "grep", "search" -> ToolType.GREP_SEARCH
            "webfetch", "read_url" -> ToolType.READ_URL
            "websearch", "search_web" -> ToolType.SEARCH_WEB
            "askuserquestion" -> ToolType.ASK_CHOICE
            else -> ToolType.MCP
        }

        fun extractToolCommand(toolName: String, inp: JsonObject?): String {
            if (inp == null) return toolName
            return inp.str("command")
                ?: inp.str("file_path")
                ?: inp.str("path")
                ?: inp.str("pattern")
                ?: inp.str("query")
                ?: inp.str("url")
                ?: inp.str("description")
                ?: toolName
        }
    }
}
