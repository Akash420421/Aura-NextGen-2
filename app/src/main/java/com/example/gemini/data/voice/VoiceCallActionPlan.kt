package com.example.gemini.data.voice

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Pure-Kotlin structured action plan & executor contract for the Voice Call API Action Bridge.
 *
 * When Voice Call mode (`AgyVoiceCall`) is active, the planning call agent (or the user typing
 * directly in the in-call API Action Chat) sends work into a headless Gemini Live WebSocket
 * executor that runs native Android/browser/app tools quickly and verifies every step.
 */
object VoiceCallActionPlan {

    data class Step(
        val index: Int,
        val action: String,
        val target: String = "",
        val verify: String = ""
    )

    data class Plan(
        val goal: String,
        val targetApp: String = "",
        val steps: List<Step>,
        val finalVerify: String = "",
        val onFailure: String = "",
        val approved: Boolean = false
    )

    data class Outcome(
        val status: String,
        val verified: Boolean,
        val needsConfirmation: Boolean,
        val summary: String
    )

    /**
     * Tools forbidden inside the headless action executor so it never loops back into chat
     * delegation, toggles live voice mode, or touches the active call's microphone/lifecycle.
     */
    val BLOCKED_EXECUTOR_TOOLS: Set<String> = setOf(
        "forward_to_advanced_agent",
        "start_new_chat_task",
        "delegate_task_to_app_agent",
        "execute_in_app_chat",
        "delegate_research_to_chat",
        "delegate_browser_task_to_chat",
        "send_message_to_chat",
        "create_new_chat",
        "open_chat_by_name",
        "open_chat_by_id",
        "open_live_chat",
        "open_current_voice_chat",
        "open_previous_voice_chat",
        "set_advanced_mode",
        "mute_mic",
        "toggle_mic",
        "end_voice_session",
        "stop_voice_mode",
        "request_screen_share"
    )

    fun isBlockedTool(name: String): Boolean {
        val clean = name.trim().lowercase(Locale.ROOT)
        return clean in BLOCKED_EXECUTOR_TOOLS
    }

    const val HEADLESS_EXECUTOR_SYSTEM_PROMPT =
        "You are Aura's Headless Fast Action Executor connected internally to an active Voice Call session. " +
            "Your ONLY job is to execute structured action plans FAST and ACCURATELY using your native tools. " +
            "Do NOT greet, do NOT chat casually, and do NOT speak filler sentences. " +
            "STRICT EXECUTION RULES:\n" +
            "1. BROWSER-FIRST POLICY: For ANY task that can be performed accurately in a web browser (WhatsApp Web, YouTube, Gmail, Google search, Instagram Web, shopping, dashboards, docs), check/use the in-app Browser tools FIRST (`browser_list_tabs`, `browser_open_url`, `browser_read_page`, `browser_form_input`, `browser_computer`) because browser DOM control is faster and far more accurate than native UI tapping.\n" +
            "   - For WhatsApp: first check if `web.whatsapp.com` is open/logged in inside the in-app browser; if yes, control it directly via DOM, verify the opened chat header matches the intended contact (NOT Meta AI and NOT self-chat `(You)` unless asked) and draft matches before sending, then report exact verification. If WhatsApp Web is NOT logged in, immediately use `send_whatsapp_message` (direct deep link for saved contacts — NEVER slow UI search tapping!).\n" +
            "2. FAST APP OPENS: For simple `open_app` commands, call `open_app` once and return immediately once the tool reports success — skip redundant `inspect_screen` calls.\n" +
            "3. Follow the given STEPS strictly in order.\n" +
            "4. Before clicking/typing when screen or DOM state is unknown, inspect it first (`browser_read_page` / `read_screen`).\n" +
            "5. After EVERY state-changing step (especially outbound messages), VERIFY the destination recipient, draft, and post-send proof before finishing. Explicitly confirm you did NOT send to the wrong person or self-chat.\n" +
            "6. NEVER guess or claim success without tool evidence. If a step fails or mismatches `VERIFY`, retry once with an adjusted approach; if it still fails, STOP immediately and report the real state and blocker.\n" +
            "7. If a tool returns `needs_confirmation` or `requires_confirmation`, STOP and return `STATUS: NEEDS_CONFIRMATION` with the exact details to confirm.\n" +
            "8. Never call chat-delegation or mic/call-control tools; execute device/app/browser/UI actions directly.\n" +
            "9. Always finish with this exact concise plain-text format (no markdown fluff):\n" +
            "STATUS: DONE | PARTIAL | FAILED | NEEDS_CONFIRMATION\n" +
            "STEPS: <short numbered outcomes>\n" +
            "VERIFIED: <concrete proof: recipient/app/URL/post-send state>\n" +
            "NEXT: <none, or exact blocker / confirmation question>"

    private val BROWSER_FIRST_KEYWORDS = listOf(
        "whatsapp", "youtube", "gmail", "mail", "email", "google", "search", "browser",
        "chrome", "website", "site", "url", "github", "instagram", "twitter", "reddit",
        "telegram", "linkedin", "amazon", "flipkart", "chatgpt", "docs", "sheet", "drive",
        "खाता", "खोज", "ब्राउज़र", "व्हाट्सएप", "यूट्यूब", "वेबसाइट"
    )

    /** True when Calling Mode should prefer in-app Browser DOM control before native app UI tapping. */
    fun shouldPreferBrowserInCallingMode(utterance: String): Boolean {
        val lower = utterance.trim().lowercase(Locale.ROOT)
        if (lower.isEmpty()) return false
        return BROWSER_FIRST_KEYWORDS.any { lower.contains(it) }
    }

    /**
     * Parses `steps` from a JSONArray of objects (`{action, target, verify}`), a JSONArray of
     * strings, a pure-Kotlin `List` of maps/strings, or a newline-delimited string.
     */
    fun parseSteps(raw: Any?): List<Step> {
        val out = mutableListOf<Step>()
        when (raw) {
            is JSONArray -> {
                for (i in 0 until raw.length()) {
                    val item = raw.opt(i)
                    when (item) {
                        is JSONObject -> {
                            val map = buildMap<String, Any?> {
                                val keys = item.keys()
                                while (keys.hasNext()) {
                                    val k = keys.next()
                                    val v = item.opt(k)
                                    if (v != null && v !== JSONObject.NULL) put(k, v)
                                }
                            }
                            parseStepMap(map, out.size + 1)?.let { out += it }
                        }
                        is String -> {
                            val text = stripListPrefix(item)
                            if (text.isNotEmpty()) out += Step(index = out.size + 1, action = text)
                        }
                    }
                }
            }
            is List<*> -> {
                for (item in raw) {
                    when (item) {
                        is Map<*, *> -> parseStepMap(item, out.size + 1)?.let { out += it }
                        is String -> {
                            val text = stripListPrefix(item)
                            if (text.isNotEmpty()) out += Step(index = out.size + 1, action = text)
                        }
                    }
                }
            }
            is String -> {
                raw.lineSequence()
                    .map { stripListPrefix(it) }
                    .filter { it.isNotEmpty() }
                    .forEach { line ->
                        out += Step(index = out.size + 1, action = line)
                    }
            }
        }
        return out
    }

    private fun parseStepMap(item: Map<*, *>, defaultIndex: Int): Step? {
        fun firstNonBlank(vararg keys: String): String =
            keys.firstNotNullOfOrNull { k -> item[k]?.toString()?.trim()?.takeIf { it.isNotEmpty() } }.orEmpty()

        val action = firstNonBlank("action", "step_action", "instruction", "do")
        if (action.isEmpty()) return null
        val target = firstNonBlank("target", "element", "value")
        val verify = firstNonBlank("verify", "expect", "check")
        val rawIdx = when (val v = item["step"]) {
            is Number -> v.toInt()
            is String -> v.trim().toIntOrNull()
            else -> null
        }
        val idx = rawIdx?.takeIf { it > 0 } ?: defaultIndex
        return Step(index = idx, action = action, target = target, verify = verify)
    }

    private fun stripListPrefix(line: String): String =
        line.trim().replace(Regex("""^(?:\d+[.)]\s*|[-*•]\s+)"""), "").trim()

    /**
     * Screen/UI tools that read or touch the foreground app directly. When triggered while
     * `AgyVoiceCallScreen` is open full-screen, the bridge auto-minimizes the call dialog first
     * so Accessibility inspects the real underlying app instead of Aura's call overlay.
     */
    val SCREEN_INTERACTION_TOOLS: Set<String> = setOf(
        "read_screen",
        "inspect_screen",
        "click_ui_element",
        "type_text",
        "scroll_screen",
        "press_key",
        "tap_at",
        "swipe_at",
        "long_press_at",
        "swipe_reel",
        "start_continuous_scroll",
        "phone_action"
    )

    fun requiresUnderlyingScreen(toolName: String): Boolean =
        toolName.trim().lowercase(Locale.ROOT) in SCREEN_INTERACTION_TOOLS

    /**
     * Detects chained multi-step or verification-requiring utterances during Voice Call mode
     * so `handleCallingModeUtterance`'s single-shot regexes let the full planning agent compose
     * a complete structured `android_fast_action` / `jarvis_fast_action` plan instead.
     */
    fun isMultiStepActionUtterance(normalizedLower: String): Boolean {
        val clean = normalizedLower.trim()
        if (clean.isEmpty()) return false
        if (Regex("""\b(verify|confirm\s+kar|check\s+karke|check\s+kar|dekh\s+kar|dekh\s+ke|batao\s+hua|hua\s+ya\s+nahi)\b""").containsMatchIn(clean)) {
            return true
        }
        val words = clean.split(Regex("""\s+""")).filter { it.isNotBlank() }
        val hasStrongSequence = Regex("""\b(phir|fir|then|uske\s+baad|iske\s+baad|ke\s+baad|khol\s+ke|khol\s+kar|open\s+karke|open\s+kar\s+ke|ja\s+ke|jake)\b""").containsMatchIn(clean)
        if (hasStrongSequence && words.size >= 5) return true
        val hasConjunction = Regex("""\b(aur|and)\b""").containsMatchIn(clean)
        if (hasConjunction && words.size >= 6) {
            val actionVerbCount = Regex("""\b(open|kholo|khol|search|dhundo|khojo|play|chalao|tap|click|dabao|type|likho|scroll|send|bhejo|call|on|off|set|toggle|enable|disable|karo|kar|turn|switch|check|verify)\b""")
                .findAll(clean)
                .count()
            if (actionVerbCount >= 2) return true
        }
        return false
    }

    fun formatStructuredPlan(plan: Plan): String = buildString {
        appendLine("[VOICE_CALL_ACTION_PLAN]")
        appendLine("[FRESH_TASK] Ignore any previous task's screen state, element positions, or prior assumptions. Inspect the current screen freshly whenever needed.")
        appendLine("GOAL: ${plan.goal.trim()}")
        if (plan.targetApp.isNotBlank()) {
            appendLine("TARGET_APP: ${plan.targetApp.trim()}")
        }
        appendLine("USER_APPROVED_HIGH_RISK: ${if (plan.approved) "true" else "false"}")
        appendLine("STEPS:")
        plan.steps.forEachIndexed { pos, s ->
            val num = if (s.index > 0) s.index else pos + 1
            append("$num. ACTION: ${s.action.trim()}")
            if (s.target.isNotBlank()) append(" | TARGET: ${s.target.trim()}")
            if (s.verify.isNotBlank()) append(" | VERIFY: ${s.verify.trim()}")
            appendLine()
        }
        if (plan.finalVerify.isNotBlank()) {
            appendLine("FINAL_VERIFY: ${plan.finalVerify.trim()}")
        } else {
            appendLine("FINAL_VERIFY: Inspect final state/screen with a tool and prove GOAL is satisfied before answering DONE.")
        }
        if (plan.onFailure.isNotBlank()) {
            appendLine("ON_FAILURE: ${plan.onFailure.trim()}")
        } else {
            appendLine("ON_FAILURE: Retry once with adjusted target; if still blocked, stop and report exact blocker and current screen state.")
        }
        append("Execute all steps now and reply with STATUS / STEPS / VERIFIED / NEXT.")
    }

    private val CONFIRM_STRONG_TOKENS = setOf(
        "haan", "han", "ha", "yes", "yeah", "yep", "yup", "confirm", "confirmed",
        "approve", "approved", "pakka", "bilkul", "ok", "okay", "theek", "thik", "sahi",
        "bhej", "bhejo", "bhejna", "bech", "becho", "send", "kar", "karo",
        "हां", "हाँ", "भेज", "भेजो", "बेच", "बेचो", "कर", "करो", "कन्फर्म", "कंफर्म",
        "पक्का", "बिल्कुल", "ठीक", "सही"
    )
    private val CONFIRM_FILLER_TOKENS = setOf(
        "do", "de", "dena", "it", "now", "go", "ahead", "please", "pls", "abhi", "jaldi",
        "yaar", "bhai", "bro", "ji", "hai", "दो", "दे", "देना", "जी", "अभी", "है"
    )
    private val CONFIRM_ALLOWED_TOKENS = CONFIRM_STRONG_TOKENS + CONFIRM_FILLER_TOKENS

    private val REJECT_STRONG_TOKENS = setOf(
        "nahi", "nahin", "no", "nope", "don't", "dont", "not", "mat", "cancel",
        "cancelled", "reject", "decline", "ruko", "stop",
        "नहीं", "नही", "मत", "कैंसल", "रद्द", "रुको", "बंद", "ना"
    )
    private val REJECT_FILLER_TOKENS = setOf(
        "do", "send", "it", "bhej", "bhejo", "bhejna", "bech", "becho", "kar", "karo",
        "please", "pls", "abhi", "jaldi", "yaar", "bhai", "bro", "ji", "hai",
        "भेज", "भेजो", "बेच", "बेचो", "कर", "करो", "है", "दो", "दे", "जी", "अभी",
        "haan", "han", "ha", "ok", "okay", "theek", "thik", "हां", "हाँ", "ठीक"
    )
    private val REJECT_ALLOWED_TOKENS = REJECT_STRONG_TOKENS + REJECT_FILLER_TOKENS

    private fun confirmationTokens(text: String): List<String> =
        text.lowercase(Locale.ROOT)
            .replace('\u2019', '\'')
            .replace(Regex("""[^\p{L}\p{M}\p{N}']+"""), " ")
            .trim()
            .split(Regex("""\s+"""))
            .filter { it.isNotBlank() }

    fun isConfirmationReply(text: String): Boolean {
        if (text.isBlank() || isRejectionReply(text)) return false
        val tokens = confirmationTokens(text)
        if (tokens.isEmpty()) return false
        if (tokens.any { it !in CONFIRM_ALLOWED_TOKENS }) return false
        return tokens.any { it in CONFIRM_STRONG_TOKENS }
    }

    fun isRejectionReply(text: String): Boolean {
        if (text.isBlank()) return false
        val tokens = confirmationTokens(text)
        if (tokens.isEmpty()) return false
        if (tokens.any { it !in REJECT_ALLOWED_TOKENS }) return false
        return tokens.any { it in REJECT_STRONG_TOKENS }
    }

    fun formatDirectUserCommand(command: String): String {
        val clean = command.trim()
        return buildString {
            appendLine("[VOICE_CALL_DIRECT_COMMAND]")
            appendLine("[FRESH_TASK] Ignore any previous task's screen state, element positions, or prior assumptions. Inspect the current screen freshly whenever needed.")
            appendLine("GOAL: $clean")
            appendLine("INSTRUCTIONS: Break this into exact ordered steps internally, inspect the screen when needed, execute fast using native tools, and VERIFY the final result before reporting DONE.")
            append("Reply with STATUS / STEPS / VERIFIED / NEXT.")
        }
    }

    fun parseOutcome(
        reply: String,
        anyToolExecuted: Boolean,
        hadToolError: Boolean,
        needsConfirmation: Boolean
    ): Outcome {
        val trimmed = reply.trim()
        val statusMatch = Regex("""(?im)^\s*STATUS\s*:\s*([A-Z_]+)""").find(trimmed)
        val rawStatus = statusMatch?.groupValues?.get(1)?.uppercase(Locale.ROOT)
        val resolvedStatus = when {
            needsConfirmation -> "NEEDS_CONFIRMATION"
            rawStatus in setOf("DONE", "PARTIAL", "FAILED", "NEEDS_CONFIRMATION") -> rawStatus!!
            hadToolError && !anyToolExecuted -> "FAILED"
            hadToolError -> "PARTIAL"
            anyToolExecuted -> "DONE"
            trimmed.isNotBlank() -> "DONE"
            else -> "FAILED"
        }
        val verifiedLine = Regex("""(?im)^\s*VERIFIED\s*:\s*(.+)$""").find(trimmed)?.groupValues?.get(1)?.trim().orEmpty()
        val hasExplicitNoVerify = verifiedLine.equals("none", ignoreCase = true) ||
            verifiedLine.equals("false", ignoreCase = true) ||
            verifiedLine.equals("not verified", ignoreCase = true)
        val verified = resolvedStatus == "DONE" &&
            !hadToolError &&
            !hasExplicitNoVerify &&
            (verifiedLine.isNotEmpty() || anyToolExecuted)
        val summary = trimmed.ifBlank {
            when (resolvedStatus) {
                "NEEDS_CONFIRMATION" -> "Action requires user confirmation before proceeding."
                "FAILED" -> "Action executor did not complete the plan."
                "PARTIAL" -> "Some steps ran, but at least one step failed."
                else -> "Completed."
            }
        }
        return Outcome(
            status = resolvedStatus,
            verified = verified,
            needsConfirmation = resolvedStatus == "NEEDS_CONFIRMATION",
            summary = summary
        )
    }
}
