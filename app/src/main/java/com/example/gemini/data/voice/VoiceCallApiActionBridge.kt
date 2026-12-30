package com.example.gemini.data.voice

import android.content.Context
import android.util.Log
import com.example.gemini.data.jarvis.JarvisPreferences
import com.example.gemini.data.live.AuraLiveVoiceManager
import com.example.gemini.data.live.GeminiConstants
import com.example.gemini.data.live.GeminiLiveWebSocket
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Headless Gemini Live API action executor that lives strictly while `AgyVoiceCall` is active.
 *
 * - Opens NO AudioRecord and plays NO AudioTrack (zero mic/speaker conflict with Voice Call).
 * - Does NOT flip `AuraLiveVoiceManager.phase` / `isLive()`.
 * - Accepts both structured plans from the Voice Call agent (`jarvis_fast_action` MCP tool)
 *   and direct typed commands from the in-call Action API Chat panel.
 * - Executes tool calls through `AuraLiveVoiceManager.executeToolForVoiceCallBridge(...)`.
 */
object VoiceCallApiActionBridge : GeminiLiveWebSocket.Listener {
    private const val TAG = "VoiceCallApiAction"
    private const val MAX_MESSAGES = 80
    private const val READY_WAIT_MS = 10_000L
    private const val PENDING_CONFIRM_TTL_MS = 120_000L
    private val CONFIRMABLE_HIGH_RISK_TOOLS = setOf(
        "send_whatsapp_message",
        "send_telegram_message",
        "delete_last_whatsapp_message"
    )

    enum class ConnectionState { OFF, NO_API_KEY, CONNECTING, READY, ERROR }
    enum class EntryRole { CALL_PLAN, USER_TEXT, TOOL, EXECUTOR, SYSTEM }

    data class ChatEntry(
        val id: Long,
        val role: EntryRole,
        val title: String,
        val text: String,
        val status: String = "",
        val timestampMs: Long = System.currentTimeMillis()
    )

    data class PendingConfirmation(
        val toolName: String,
        val argsJson: String,
        val recipient: String = "",
        val message: String = "",
        val summary: String,
        val createdAtMs: Long = System.currentTimeMillis()
    )

    data class State(
        val active: Boolean = false,
        val connection: ConnectionState = ConnectionState.OFF,
        val modelLabel: String = "",
        val busy: Boolean = false,
        val statusText: String = "Inactive",
        val error: String? = null,
        val messages: List<ChatEntry> = emptyList(),
        val pendingConfirmation: PendingConfirmation? = null
    )

    data class ExecutionReport(
        val success: Boolean,
        val status: String,
        val verified: Boolean,
        val needsConfirmation: Boolean,
        val goal: String,
        val reply: String,
        val durationMs: Long,
        val tools: List<ToolLog>,
        val error: String? = null
    )

    data class ToolLog(
        val name: String,
        val status: String,
        val message: String,
        val durationMs: Long
    )

    private class ActiveRun(
        val goal: String,
        val generation: Long,
        val startMs: Long = System.currentTimeMillis(),
        val approvedHighRisk: Boolean = false,
        val textBuffer: StringBuilder = StringBuilder(),
        val tools: CopyOnWriteArrayList<ToolLog> = CopyOnWriteArrayList(),
        @Volatile var hadToolError: Boolean = false,
        @Volatile var needsConfirmation: Boolean = false,
        @Volatile var cancelled: Boolean = false,
        val pendingToolCalls: AtomicInteger = AtomicInteger(0),
        val completion: CompletableDeferred<String> = CompletableDeferred()
    )

    private val entrySeq = AtomicLong(0L)
    private val runMutex = Mutex()
    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    @Volatile private var appContext: Context? = null
    @Volatile private var bridgeScope: CoroutineScope? = null
    @Volatile private var webSocket: GeminiLiveWebSocket? = null
    @Volatile private var activeRun: ActiveRun? = null
    @Volatile private var readyWaiter: CompletableDeferred<Boolean>? = null
    @Volatile private var sessionGeneration: Long = 0L

    /** Activates and pre-warms the headless API executor for the running Voice Call. */
    fun onCallStarted(context: Context) {
        val app = context.applicationContext
        appContext = app
        if (_state.value.active && bridgeScope != null) {
            ensureSocketConnectedLocked(app)
            return
        }
        sessionGeneration++
        val newScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        bridgeScope = newScope
        val apiKey = resolveApiKey()
        val model = resolveModel()
        _state.value = State(
            active = true,
            connection = if (apiKey.isBlank()) ConnectionState.NO_API_KEY else ConnectionState.CONNECTING,
            modelLabel = shortModelLabel(model),
            busy = false,
            statusText = if (apiKey.isBlank()) "Gemini API key missing" else "Connecting API executor…",
            error = if (apiKey.isBlank()) "Set Gemini API Key in Settings → Aura Voice & Speech → Gemini Live API." else null,
            messages = emptyList()
        )
        if (apiKey.isNotBlank()) {
            connectSocket(apiKey, model, newScope)
        } else {
            appendEntry(
                role = EntryRole.SYSTEM,
                title = "API key needed",
                text = "Add your Gemini API Key in Settings → Aura Voice & Speech → Gemini Live API to run fast actions during calls.",
                status = "OFF"
            )
        }
    }

    /** Tears down the headless executor cleanly as soon as the Voice Call ends. */
    fun onCallEnded() {
        sessionGeneration++
        val run = activeRun
        activeRun = null
        if (run != null) {
            run.cancelled = true
            run.completion.complete("CANCELLED: Voice Call ended.")
        }
        readyWaiter?.complete(false)
        readyWaiter = null
        val ws = webSocket
        webSocket = null
        runCatching { ws?.disconnect() }
        val scope = bridgeScope
        bridgeScope = null
        scope?.cancel()
        _state.value = State()
    }

    fun clearHistory() {
        _state.update { it.copy(messages = emptyList()) }
    }

    fun cancelCurrentRun() {
        val pending = currentPendingConfirmation()
        if (pending != null) {
            _state.update { it.copy(pendingConfirmation = null) }
            appendEntry(
                EntryRole.SYSTEM,
                "Cancelled",
                "Pending action cancel kar diya: ${pending.summary}",
                status = "CANCELLED"
            )
        }
        val run = activeRun ?: return
        run.cancelled = true
        activeRun = null
        run.completion.complete("CANCELLED: Stopped by user.")
        appendEntry(EntryRole.SYSTEM, "Stopped", "Cancelled running action: ${run.goal}", status = "CANCELLED")
        _state.update { it.copy(busy = false, pendingConfirmation = null, statusText = "Resetting executor…") }
        // Reset the socket so any in-flight server generation/audio/tool calls are discarded cleanly.
        val app = appContext
        val scope = bridgeScope
        sessionGeneration++
        readyWaiter?.complete(false)
        readyWaiter = null
        val oldWs = webSocket
        webSocket = null
        runCatching { oldWs?.disconnect() }
        if (_state.value.active && app != null && scope != null) {
            val apiKey = resolveApiKey()
            if (apiKey.isNotBlank()) {
                connectSocket(apiKey, resolveModel(), scope)
            } else {
                _state.update { it.copy(connection = ConnectionState.NO_API_KEY, statusText = "Gemini API key missing") }
            }
        }
    }

    /**
     * Shared MCP entry point used by both `jarvis_fast_action` (`/jarvis`) and
     * `android_fast_action` (`/android`). Defaults to 28s so 30s MCP HTTP clients
     * always receive a clean structured JSON report instead of dropping the connection.
     */
    suspend fun executeFromMcp(args: JSONObject): JSONObject {
        fun errJson(message: String) = JSONObject().apply {
            put("isError", true)
            put("content", JSONArray().put(JSONObject().put("type", "text").put("text", message)))
        }
        if (!AgyVoiceCall.state.value.inCall) {
            return errJson("Fast action executor is only active while Voice Call mode is ON.")
        }
        val goal = args.optString("goal").trim()
        val steps = VoiceCallActionPlan.parseSteps(args.opt("steps"))
        if (goal.isBlank() || steps.isEmpty()) {
            return errJson("Provide a non-empty 'goal' and at least one structured step in 'steps'.")
        }
        val plan = VoiceCallActionPlan.Plan(
            goal = goal,
            targetApp = args.optString("target_app").trim(),
            steps = steps,
            finalVerify = args.optString("final_verify").trim(),
            onFailure = args.optString("on_failure").trim(),
            approved = args.optBoolean("approved", false)
        )
        val timeoutMs = (args.optInt("timeout_seconds", 28).coerceIn(10, 60)) * 1000L
        val report = executeStructuredPlan(plan, timeoutMs)
        val toolsArr = JSONArray()
        for (t in report.tools) {
            toolsArr.put(JSONObject().apply {
                put("name", t.name)
                put("status", t.status)
                put("message", t.message)
                put("duration_ms", t.durationMs)
            })
        }
        val out = JSONObject().apply {
            put("status", report.status)
            put("success", report.success)
            put("verified", report.verified)
            put("needs_confirmation", report.needsConfirmation)
            put("goal", report.goal)
            put("executor_reply", report.reply)
            put("duration_ms", report.durationMs)
            put("steps_planned", steps.size)
            put("tools_run", toolsArr)
            report.error?.let { put("error", it) }
        }
        return JSONObject().apply {
            put("content", JSONArray().put(JSONObject().put("type", "text").put("text", out.toString(2))))
        }
    }

    /** Sends a direct typed command from the in-call Action API Chat UI without blocking the caller. */
    fun submitUserCommand(rawText: String) {
        val clean = rawText.trim()
        if (clean.isEmpty()) return
        val scope = bridgeScope
        if (!_state.value.active || scope == null) {
            appendEntry(EntryRole.SYSTEM, "Inactive", "Action API chat is only active during a Voice Call.", status = "OFF")
            return
        }
        val pending = currentPendingConfirmation()
        if (pending != null) {
            if (VoiceCallActionPlan.isConfirmationReply(clean)) {
                scope.launch { executePendingConfirmation(pending, clean) }
                return
            }
            if (VoiceCallActionPlan.isRejectionReply(clean)) {
                scope.launch { cancelPendingActionInternal(pending, clean) }
                return
            }
            // A brand-new command supersedes the old pending confirmation.
            _state.update { it.copy(pendingConfirmation = null) }
        }
        scope.launch {
            executePrompt(
                goal = clean,
                prompt = VoiceCallActionPlan.formatDirectUserCommand(clean),
                entryRole = EntryRole.USER_TEXT,
                entryTitle = "You",
                entryPreview = clean,
                timeoutMs = 60_000L
            )
        }
    }

    /** Called from the Action API Chat confirmation card. */
    fun confirmPendingAction() {
        val pending = currentPendingConfirmation() ?: return
        val scope = bridgeScope ?: return
        if (!_state.value.active || _state.value.busy) return
        scope.launch { executePendingConfirmation(pending, "Confirm") }
    }

    /** Called from the Action API Chat confirmation card. */
    fun cancelPendingAction() {
        val pending = currentPendingConfirmation() ?: return
        val scope = bridgeScope ?: return
        if (!_state.value.active) return
        scope.launch { cancelPendingActionInternal(pending, "Cancel") }
    }

    private fun currentPendingConfirmation(): PendingConfirmation? {
        val pending = _state.value.pendingConfirmation ?: return null
        if (System.currentTimeMillis() - pending.createdAtMs > PENDING_CONFIRM_TTL_MS) {
            _state.update { it.copy(pendingConfirmation = null) }
            return null
        }
        return pending
    }

    private fun buildPendingConfirmation(
        toolName: String,
        args: JSONObject,
        msg: String
    ): PendingConfirmation? {
        if (toolName !in CONFIRMABLE_HIGH_RISK_TOOLS) return null
        val recipient = args.optString("recipient_name", "")
            .ifBlank { args.optString("contact_name", "") }
            .ifBlank { args.optString("phone_number", "") }
            .trim()
        val body = args.optString("message", "").trim()
        val summary = when {
            toolName == "send_whatsapp_message" && recipient.isNotBlank() && body.isNotBlank() ->
                "WhatsApp par \"$body\" → $recipient bhejna hai?"
            toolName == "send_telegram_message" && recipient.isNotBlank() && body.isNotBlank() ->
                "Telegram par \"$body\" → $recipient bhejna hai?"
            toolName == "delete_last_whatsapp_message" ->
                "Last WhatsApp message ko \"Delete for everyone\" karna hai?"
            else -> msg.ifBlank { "Action '$toolName' confirm karna hai?" }.take(220)
        }
        val cleanArgs = runCatching { JSONObject(args.toString()) }.getOrDefault(JSONObject()).apply {
            remove("__voice_call_bridge_approved")
        }
        return PendingConfirmation(
            toolName = toolName,
            argsJson = cleanArgs.toString(),
            recipient = recipient,
            message = body,
            summary = summary
        )
    }

    private suspend fun executePendingConfirmation(pending: PendingConfirmation, userText: String) {
        val ctx = appContext ?: return
        if (!_state.value.active) return
        if (System.currentTimeMillis() - pending.createdAtMs > PENDING_CONFIRM_TTL_MS) {
            _state.update { it.copy(pendingConfirmation = null) }
            appendEntry(EntryRole.SYSTEM, "Confirmation expired", "Pehle wala confirmation expire ho gaya. Command phir se bhejo.", status = "EXPIRED")
            return
        }
        runMutex.withLock {
            if (!_state.value.active) return@withLock
            val latest = _state.value.pendingConfirmation
            if (latest == null || latest.createdAtMs != pending.createdAtMs) return@withLock
            _state.update {
                it.copy(
                    pendingConfirmation = null,
                    busy = true,
                    statusText = "Confirming: ${pending.toolName}"
                )
            }
            appendEntry(EntryRole.USER_TEXT, "You", userText, status = "SENT")
            val t0 = System.currentTimeMillis()
            val args = runCatching { JSONObject(pending.argsJson) }.getOrDefault(JSONObject())
            val res = runCatching {
                withContext(Dispatchers.IO) {
                    AuraLiveVoiceManager.executeToolForVoiceCallBridge(
                        context = ctx,
                        name = pending.toolName,
                        args = args,
                        approvedHighRisk = true
                    )
                }
            }.getOrElse { e ->
                JSONObject().put("status", "error").put("message", e.message ?: "Tool execution failed")
            }
            val dt = System.currentTimeMillis() - t0
            val statusStr = res.optString("status", "error").lowercase(Locale.ROOT)
            val msg = res.optString("message", statusStr).take(400)
            val needsConfAgain = statusStr == "needs_confirmation" || statusStr == "pending_confirmation"
            val verified = res.optBoolean("verified", true)
            val sentOk = res.optBoolean("sent", true)
            val ok = statusStr in setOf("success", "ok", "done", "verified", "executed") &&
                !needsConfAgain && verified && sentOk
            appendEntry(
                role = EntryRole.TOOL,
                title = "${pending.toolName} • ${dt}ms",
                text = msg,
                status = statusStr.uppercase(Locale.ROOT)
            )
            appendEntry(
                role = EntryRole.EXECUTOR,
                title = "Confirmed • ${dt}ms",
                text = when {
                    ok -> "Ho gaya: $msg"
                    needsConfAgain -> "Confirm ke baad bhi action complete nahi hua: $msg"
                    else -> "Action complete nahi hua: $msg"
                },
                status = when {
                    ok -> "DONE"
                    needsConfAgain -> "NEEDS_CONFIRMATION"
                    else -> "FAILED"
                }
            )
            _state.update {
                it.copy(
                    busy = false,
                    statusText = readinessLabel(it.connection)
                )
            }
        }
    }

    private suspend fun cancelPendingActionInternal(pending: PendingConfirmation, userText: String) {
        val latest = _state.value.pendingConfirmation
        if (latest == null || latest.createdAtMs != pending.createdAtMs) return
        _state.update { it.copy(pendingConfirmation = null) }
        appendEntry(EntryRole.USER_TEXT, "You", userText, status = "SENT")
        appendEntry(
            EntryRole.SYSTEM,
            "Cancelled",
            "Pending action cancel kar diya: ${pending.summary}",
            status = "CANCELLED"
        )
    }

    /** Executes a structured plan pushed by the active Voice Call agent (`jarvis_fast_action`). */
    suspend fun executeStructuredPlan(
        plan: VoiceCallActionPlan.Plan,
        timeoutMs: Long = 45_000L
    ): ExecutionReport {
        val goal = plan.goal.trim()
        if (!_state.value.active || !AgyVoiceCall.state.value.inCall) {
            return ExecutionReport(
                success = false,
                status = "INACTIVE",
                verified = false,
                needsConfirmation = false,
                goal = goal,
                reply = "Voice Call Action API is only active while Voice Call mode is ON.",
                durationMs = 0L,
                tools = emptyList(),
                error = "voice_call_not_active"
            )
        }
        if (goal.isBlank() || plan.steps.isEmpty()) {
            return ExecutionReport(
                success = false,
                status = "INVALID_PLAN",
                verified = false,
                needsConfirmation = false,
                goal = goal,
                reply = "Plan must include a non-empty goal and at least one step.",
                durationMs = 0L,
                tools = emptyList(),
                error = "invalid_plan"
            )
        }
        val preview = buildString {
            appendLine(goal)
            if (plan.targetApp.isNotBlank()) appendLine("App: ${plan.targetApp}")
            plan.steps.forEachIndexed { i, s ->
                append("${i + 1}. ${s.action}")
                if (s.target.isNotBlank()) append(" → ${s.target}")
                if (s.verify.isNotBlank()) append(" [check: ${s.verify}]")
                appendLine()
            }
            if (plan.finalVerify.isNotBlank()) append("Final verify: ${plan.finalVerify}")
        }.trim()

        return executePrompt(
            goal = goal,
            prompt = VoiceCallActionPlan.formatStructuredPlan(plan),
            entryRole = EntryRole.CALL_PLAN,
            entryTitle = "Call Plan (${plan.steps.size} steps)",
            entryPreview = preview,
            timeoutMs = timeoutMs.coerceIn(10_000L, 90_000L),
            approvedHighRisk = plan.approved
        )
    }

    private suspend fun executePrompt(
        goal: String,
        prompt: String,
        entryRole: EntryRole,
        entryTitle: String,
        entryPreview: String,
        timeoutMs: Long,
        approvedHighRisk: Boolean = false
    ): ExecutionReport = runMutex.withLock {
        val startMs = System.currentTimeMillis()
        val ctx = appContext
        if (!_state.value.active || ctx == null) {
            return@withLock ExecutionReport(
                success = false,
                status = "INACTIVE",
                verified = false,
                needsConfirmation = false,
                goal = goal,
                reply = "Action API executor is inactive (Voice Call is not active).",
                durationMs = 0L,
                tools = emptyList(),
                error = "inactive"
            )
        }

        _state.update { it.copy(pendingConfirmation = null) }
        appendEntry(entryRole, entryTitle, entryPreview, status = "SENT")

        val apiKey = resolveApiKey()
        if (apiKey.isBlank()) {
            val msg = "Gemini API Key missing. Set it in Settings → Aura Voice & Speech → Gemini Live API."
            _state.update { it.copy(connection = ConnectionState.NO_API_KEY, statusText = "Gemini API key missing", error = msg) }
            appendEntry(EntryRole.SYSTEM, "API key missing", msg, status = "ERROR")
            return@withLock ExecutionReport(
                success = false,
                status = "NO_API_KEY",
                verified = false,
                needsConfirmation = false,
                goal = goal,
                reply = msg,
                durationMs = System.currentTimeMillis() - startMs,
                tools = emptyList(),
                error = "api_key_missing"
            )
        }

        ensureSocketConnectedLocked(ctx)
        if (!waitForSocketReady(READY_WAIT_MS)) {
            val err = _state.value.error ?: "Could not connect to Gemini Live API executor in time."
            appendEntry(EntryRole.SYSTEM, "Connection error", err, status = "ERROR")
            return@withLock ExecutionReport(
                success = false,
                status = "CONNECT_FAILED",
                verified = false,
                needsConfirmation = false,
                goal = goal,
                reply = err,
                durationMs = System.currentTimeMillis() - startMs,
                tools = emptyList(),
                error = "connect_failed"
            )
        }

        val ws = webSocket
        if (ws == null || !ws.isSessionReady()) {
            return@withLock ExecutionReport(
                success = false,
                status = "CONNECT_FAILED",
                verified = false,
                needsConfirmation = false,
                goal = goal,
                reply = "Executor socket is not ready.",
                durationMs = System.currentTimeMillis() - startMs,
                tools = emptyList(),
                error = "socket_not_ready"
            )
        }

        val run = ActiveRun(
            goal = goal,
            generation = sessionGeneration,
            startMs = startMs,
            approvedHighRisk = approvedHighRisk
        )
        activeRun = run
        _state.update { it.copy(busy = true, statusText = "Executing: ${goal.take(44)}") }

        val sent = ws.sendUserTextTurn(prompt, turnComplete = true)
        if (!sent) {
            activeRun = null
            _state.update { it.copy(busy = false, statusText = readinessLabel(it.connection)) }
            val err = "Failed to send structured plan to API executor."
            appendEntry(EntryRole.SYSTEM, "Send failed", err, status = "ERROR")
            return@withLock ExecutionReport(
                success = false,
                status = "SEND_FAILED",
                verified = false,
                needsConfirmation = false,
                goal = goal,
                reply = err,
                durationMs = System.currentTimeMillis() - startMs,
                tools = emptyList(),
                error = "send_failed"
            )
        }

        val rawReply = withTimeoutOrNull(timeoutMs) {
            run.completion.await()
        }
        val elapsedMs = System.currentTimeMillis() - startMs
        if (activeRun === run) activeRun = null
        _state.update { it.copy(busy = false, statusText = readinessLabel(it.connection)) }

        if (rawReply == null) {
            run.cancelled = true
            val msg = "Timed out after ${timeoutMs / 1000}s after running ${run.tools.size} tool call(s)."
            appendEntry(EntryRole.EXECUTOR, "Timed out", msg, status = "TIMEOUT")
            return@withLock ExecutionReport(
                success = false,
                status = "TIMEOUT",
                verified = false,
                needsConfirmation = run.needsConfirmation,
                goal = goal,
                reply = msg,
                durationMs = elapsedMs,
                tools = run.tools.toList(),
                error = "timeout"
            )
        }

        if (run.cancelled) {
            return@withLock ExecutionReport(
                success = false,
                status = "CANCELLED",
                verified = false,
                needsConfirmation = false,
                goal = goal,
                reply = rawReply,
                durationMs = elapsedMs,
                tools = run.tools.toList(),
                error = "cancelled"
            )
        }

        val outcome = VoiceCallActionPlan.parseOutcome(
            reply = rawReply,
            anyToolExecuted = run.tools.isNotEmpty(),
            hadToolError = run.hadToolError,
            needsConfirmation = run.needsConfirmation
        )
        appendEntry(
            role = EntryRole.EXECUTOR,
            title = "Executor • ${elapsedMs}ms",
            text = outcome.summary,
            status = outcome.status
        )
        ExecutionReport(
            success = outcome.status == "DONE",
            status = outcome.status,
            verified = outcome.verified,
            needsConfirmation = outcome.needsConfirmation,
            goal = goal,
            reply = outcome.summary,
            durationMs = elapsedMs,
            tools = run.tools.toList(),
            error = if (outcome.status == "FAILED") outcome.summary else null
        )
    }

    private fun resolveApiKey(): String =
        JarvisPreferences.liveApiKey.value.trim().ifBlank {
            JarvisPreferences.ttsApiKey.value.trim()
        }

    private fun resolveModel(): String =
        JarvisPreferences.liveModel.value.trim().ifBlank { GeminiConstants.DEFAULT_MODEL }

    private fun shortModelLabel(model: String): String =
        model.removePrefix("models/")

    private fun readinessLabel(c: ConnectionState): String = when (c) {
        ConnectionState.READY -> "Ready • ${_state.value.modelLabel}"
        ConnectionState.CONNECTING -> "Connecting…"
        ConnectionState.NO_API_KEY -> "API key missing"
        ConnectionState.ERROR -> "Disconnected"
        ConnectionState.OFF -> "Inactive"
    }

    private fun ensureSocketConnectedLocked(context: Context) {
        val scope = bridgeScope ?: return
        val existing = webSocket
        if (existing != null) {
            if (!existing.isSessionReady()) {
                existing.ensureConnectedIfNeeded(scope)
            }
            return
        }
        val apiKey = resolveApiKey()
        if (apiKey.isBlank()) return
        connectSocket(apiKey, resolveModel(), scope)
    }

    private fun connectSocket(apiKey: String, model: String, scope: CoroutineScope) {
        val voice = GeminiConstants.resolveLiveVoice(
            configured = JarvisPreferences.liveVoice.value,
            enforcePermanentMale = JarvisPreferences.permanentMaleVoice.value
        )
        val lang = AgyVoicePreferences.language.value.ifBlank { AgyVoicePreferences.DEFAULT_LANGUAGE }
        _state.update {
            it.copy(
                connection = ConnectionState.CONNECTING,
                modelLabel = shortModelLabel(model),
                statusText = "Connecting API executor…",
                error = null
            )
        }
        val ws = GeminiLiveWebSocket(
            apiKey = apiKey,
            model = model,
            voiceName = voice,
            systemPrompt = VoiceCallActionPlan.HEADLESS_EXECUTOR_SYSTEM_PROMPT,
            listener = this,
            languageCode = lang
        )
        webSocket = ws
        ws.connect(scope)
    }

    private suspend fun waitForSocketReady(timeoutMs: Long): Boolean {
        if (webSocket?.isSessionReady() == true) return true
        val waiter = readyWaiter ?: CompletableDeferred<Boolean>().also { readyWaiter = it }
        return withTimeoutOrNull(timeoutMs) { waiter.await() } == true || webSocket?.isSessionReady() == true
    }

    private fun appendEntry(role: EntryRole, title: String, text: String, status: String = "") {
        val entry = ChatEntry(
            id = entrySeq.incrementAndGet(),
            role = role,
            title = title,
            text = text.trim(),
            status = status
        )
        _state.update { st -> st.copy(messages = (st.messages + entry).takeLast(MAX_MESSAGES)) }
    }

    // ------------------------------------------------------------------ GeminiLiveWebSocket.Listener

    override fun onConnectionStateChanged(status: String) {
        if (!_state.value.active) return
        Log.d(TAG, "Headless executor WS status: $status")
        when {
            status == "LIVE" -> {
                _state.update {
                    it.copy(
                        connection = ConnectionState.READY,
                        statusText = if (it.busy) it.statusText else "Ready • ${it.modelLabel}",
                        error = null
                    )
                }
                readyWaiter?.complete(true)
                readyWaiter = null
            }
            status.contains("INVALID KEY", ignoreCase = true) -> {
                val msg = "Invalid Gemini API key. Check Settings → Aura Voice & Speech → Gemini Live API."
                _state.update { it.copy(connection = ConnectionState.ERROR, statusText = "Invalid API key", error = msg) }
                readyWaiter?.complete(false)
                readyWaiter = null
                activeRun?.let { run ->
                    if (!run.completion.isCompleted) run.completion.complete("FAILED: $msg")
                }
            }
            status == "OFFLINE" -> {
                _state.update { it.copy(connection = ConnectionState.ERROR, statusText = "Disconnected") }
                readyWaiter?.complete(false)
                readyWaiter = null
            }
            else -> {
                _state.update {
                    it.copy(
                        connection = ConnectionState.CONNECTING,
                        statusText = if (it.busy) it.statusText else status
                    )
                }
            }
        }
    }

    override fun onAudioDataReceived(pcmData: ByteArray) {
        // Headless executor: intentionally discard audio so it never competes with AgyVoiceCall.
    }

    override fun onAssistantTextReceived(textChunk: String) {
        val run = activeRun ?: return
        if (run.cancelled || run.generation != sessionGeneration || textChunk.isEmpty()) return
        synchronized(run.textBuffer) {
            run.textBuffer.append(textChunk)
        }
    }

    override fun onUserTextReceived(textChunk: String) {
        // No mic input is sent on this socket.
    }

    override fun onInterrupted() {
        // Headless mode ignores audio barge-in signals.
    }

    override fun onTurnCompleted() {
        val run = activeRun ?: return
        if (run.cancelled || run.generation != sessionGeneration) return
        if (run.pendingToolCalls.get() > 0) {
            Log.d(TAG, "Ignoring intermediate turnComplete while ${run.pendingToolCalls.get()} tool batch(es) are running")
            return
        }
        val fullText = synchronized(run.textBuffer) { run.textBuffer.toString().trim() }
        if (!run.completion.isCompleted) {
            run.completion.complete(fullText)
        }
    }

    override fun onError(message: String, isFatal: Boolean, errorCode: String?) {
        Log.w(TAG, "Headless executor WS error (fatal=$isFatal, code=$errorCode): $message")
        if (!_state.value.active) return
        _state.update {
            it.copy(
                connection = if (isFatal) ConnectionState.ERROR else it.connection,
                error = message,
                statusText = if (isFatal) "API error" else it.statusText
            )
        }
        if (isFatal) {
            readyWaiter?.complete(false)
            readyWaiter = null
            activeRun?.let { run ->
                if (!run.completion.isCompleted) {
                    run.hadToolError = true
                    run.completion.complete("FAILED: $message")
                }
            }
        }
    }

    override fun onToolCall(callId: String, name: String, args: JSONObject) {
        onToolCallsBatch(listOf(GeminiLiveWebSocket.ToolCallItem(id = callId, name = name, args = args)))
    }

    override fun onToolCallsBatch(calls: List<GeminiLiveWebSocket.ToolCallItem>) {
        if (calls.isEmpty()) return
        val scope = bridgeScope ?: return
        val ctx = appContext ?: return
        val gen = sessionGeneration
        val run = activeRun
        run?.pendingToolCalls?.incrementAndGet()
        scope.launch {
            try {
                val responses = JSONArray()
                for ((idx, call) in calls.withIndex()) {
                    if (gen != sessionGeneration || run?.cancelled == true) {
                        responses.put(JSONObject().apply {
                            put("id", call.id)
                            put("name", call.name)
                            put("response", JSONObject().put("status", "cancelled").put("message", "Execution cancelled."))
                        })
                        continue
                    }
                    val t0 = System.currentTimeMillis()
                    val res = if (VoiceCallActionPlan.isBlockedTool(call.name)) {
                        JSONObject()
                            .put("status", "refused")
                            .put("message", "Tool '${call.name}' is disabled in headless Voice Call action executor. Use direct device/app/browser/UI tools.")
                    } else {
                        _state.update {
                            it.copy(statusText = "Step ${idx + 1}/${calls.size}: ${call.name}")
                        }
                        if (VoiceCallActionPlan.requiresUnderlyingScreen(call.name) &&
                            AgyVoiceCall.state.value.inCall &&
                            !AgyVoiceCall.state.value.minimized
                        ) {
                            AgyVoiceCall.setMinimized(true)
                            delay(260L)
                        }
                        runCatching {
                            withContext(Dispatchers.IO) {
                                AuraLiveVoiceManager.executeToolForVoiceCallBridge(
                                    context = ctx,
                                    name = call.name,
                                    args = call.args,
                                    approvedHighRisk = run?.approvedHighRisk == true
                                )
                            }
                        }.getOrElse { e ->
                            JSONObject().put("status", "error").put("message", e.message ?: "Tool execution failed")
                        }
                    }
                    val dt = System.currentTimeMillis() - t0
                    val statusStr = res.optString("status", "ok").lowercase(Locale.ROOT)
                    val msg = res.optString("message", statusStr).take(220)
                    val needsConf = statusStr == "needs_confirmation" || res.optBoolean("requires_confirmation", false)
                    val isErr = statusStr in setOf("error", "failed", "refused")
                    if (run != null) {
                        run.tools += ToolLog(name = call.name, status = statusStr, message = msg, durationMs = dt)
                        if (needsConf) run.needsConfirmation = true
                        if (isErr) run.hadToolError = true
                    }
                    appendEntry(
                        role = EntryRole.TOOL,
                        title = "${call.name} • ${dt}ms",
                        text = msg,
                        status = statusStr.uppercase(Locale.ROOT)
                    )
                    val explicitApprovalPending = statusStr == "needs_confirmation" || statusStr == "pending_confirmation"
                    if (needsConf && explicitApprovalPending) {
                        val pending = buildPendingConfirmation(call.name, call.args, msg)
                        if (pending != null) {
                            _state.update { it.copy(pendingConfirmation = pending) }
                            appendEntry(
                                role = EntryRole.SYSTEM,
                                title = "Confirmation chahiye",
                                text = "${pending.summary}\nConfirm dabao, ya 'haan' / 'cancel' type karo.",
                                status = "NEEDS_CONFIRMATION"
                            )
                            res.put(
                                "confirmation_ui",
                                "Confirmation card shown in Action API Chat. STOP now and report STATUS: NEEDS_CONFIRMATION; do not call the tool again."
                            )
                        }
                    }
                    responses.put(JSONObject().apply {
                        put("id", call.id)
                        put("name", call.name)
                        put("response", res)
                    })
                }
                if (gen == sessionGeneration && _state.value.active) {
                    webSocket?.sendToolResponses(responses)
                }
            } finally {
                run?.pendingToolCalls?.decrementAndGet()
            }
        }
    }
}
