package com.example.gemini.data.agent

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Persistent ECC-inspired Instinct & Mistake-Avoidance Memory.
 *
 * Captures:
 * 1) Failed UI/tool executions (package/domain, action, mistake summary, avoid rule)
 * 2) Direct user corrections ("bhejo mat", "screen dekho pehle", "sirf likho", etc.)
 *
 * Rules persist across sessions so Aura automatically avoids repeating earlier mistakes
 * in that app/task context and respects learned user habits.
 */
object AgentHabitAndMistakeStore {

    private const val PREFS_NAME = "aura_learned_mistakes_v1"
    private const val KEY_RULES_JSON = "rules_json"
    private const val MAX_STORED_RULES = 40

    data class LearnedMistakeRule(
        val id: String,
        val contextKey: String,
        val mistakePattern: String,
        val avoidRule: String,
        val source: String, // "execution_failure" | "user_correction" | "manual"
        val hits: Int,
        val updatedAtMs: Long
    )

    private var sp: SharedPreferences? = null
    private val lock = Any()

    private val _rules = MutableStateFlow<List<LearnedMistakeRule>>(emptyList())
    val rules: StateFlow<List<LearnedMistakeRule>> = _rules.asStateFlow()

    private const val OLD_WHATSAPP_SEARCH_RULE =
        "Search exact sender/group name in WhatsApp Search, tap first verified matching row, and verify toolbar header matches sender before typing."
    private const val NEW_WHATSAPP_DIRECT_RULE =
        "First open saved contact chat directly using phone-number deep link (https://wa.me/<digits> / api.whatsapp.com/send?phone=<digits>); only use WhatsApp Search as fallback when no saved number exists, and verify toolbar header matches sender before typing."

    @Synchronized
    fun init(context: Context) {
        if (sp != null) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        sp = prefs
        val raw = prefs.getString(KEY_RULES_JSON, null)
        if (!raw.isNullOrBlank()) {
            val loaded = deserialize(raw)
            var migrated = false
            val fixed = loaded.map { rule ->
                if (rule.contextKey == "whatsapp" &&
                    rule.avoidRule.trim().equals(OLD_WHATSAPP_SEARCH_RULE, ignoreCase = true)
                ) {
                    migrated = true
                    rule.copy(avoidRule = NEW_WHATSAPP_DIRECT_RULE)
                } else {
                    rule
                }
            }
            _rules.value = fixed
            if (migrated) persist(fixed)
        }
    }

    fun normalizeContextKey(rawContext: String?): String {
        val clean = rawContext?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (clean.isBlank()) return "global"
        return when {
            clean.contains("whatsapp") -> "whatsapp"
            clean.contains("instagram") -> "instagram"
            clean.contains("youtube") -> "youtube"
            clean.contains("chrome") || clean.contains("browser") -> "browser"
            clean.contains("voice") || clean.contains("mic") || clean.contains("asr") -> "voice"
            else -> clean.replace(Regex("[^a-z0-9_]+"), "_").trim('_').ifBlank { "global" }
        }
    }

    fun recordMistake(
        context: String,
        mistakePattern: String,
        avoidRule: String,
        source: String = "execution_failure"
    ): LearnedMistakeRule {
        val ctxKey = normalizeContextKey(context)
        val cleanMistake = mistakePattern.replace(Regex("\\s+"), " ").trim().take(160)
        val cleanAvoid = avoidRule.replace(Regex("\\s+"), " ").trim().take(220)
        if (cleanAvoid.length < 6) {
            return LearnedMistakeRule(
                id = "noop",
                contextKey = ctxKey,
                mistakePattern = cleanMistake,
                avoidRule = cleanAvoid,
                source = source,
                hits = 0,
                updatedAtMs = System.currentTimeMillis()
            )
        }
        val now = System.currentTimeMillis()
        synchronized(lock) {
            val current = _rules.value.toMutableList()
            val idx = current.indexOfFirst {
                it.contextKey == ctxKey &&
                    (it.avoidRule.equals(cleanAvoid, ignoreCase = true) ||
                        it.mistakePattern.equals(cleanMistake, ignoreCase = true))
            }
            val updated = if (idx >= 0) {
                val prev = current[idx]
                val merged = prev.copy(
                    mistakePattern = cleanMistake.ifBlank { prev.mistakePattern },
                    avoidRule = cleanAvoid,
                    source = source,
                    hits = prev.hits + 1,
                    updatedAtMs = now
                )
                current[idx] = merged
                merged
            } else {
                val created = LearnedMistakeRule(
                    id = "${ctxKey}_${now}_${current.size}",
                    contextKey = ctxKey,
                    mistakePattern = cleanMistake,
                    avoidRule = cleanAvoid,
                    source = source,
                    hits = 1,
                    updatedAtMs = now
                )
                current.add(created)
                created
            }
            val trimmed = current
                .sortedByDescending { it.updatedAtMs }
                .take(MAX_STORED_RULES)
            _rules.value = trimmed
            persist(trimmed)
            return updated
        }
    }

    /**
     * Detects natural Hinglish/English user corrections ("bhejo mat", "screen dekho pehle",
     * "ye mat karo", "galat samjha", "caption sirf likho") and stores durable avoidance rules.
     */
    fun detectAndRecordUserCorrection(
        utterance: String,
        foregroundPackage: String
    ): LearnedMistakeRule? {
        val norm = utterance.trim().lowercase(Locale.ROOT)
        if (norm.length < 6) return null
        val fgLower = foregroundPackage.lowercase(Locale.ROOT)

        return when {
            (norm.contains("bhejo mat") || norm.contains("bhejna mat") || norm.contains("send mat") ||
                norm.contains("mat bhej")) -> {
                recordMistake(
                    context = if (fgLower.contains("whatsapp")) "whatsapp" else foregroundPackage,
                    mistakePattern = "Auto-sent WhatsApp/caption message without send confirmation",
                    avoidRule = "When user says likho/draft/edit (or on media caption screen), ONLY type text and NEVER tap Send unless explicitly told 'bhej do / send karo'.",
                    source = "user_correction"
                )
            }
            (norm.contains("screen dekho") || norm.contains("screen dekh") ||
                norm.contains("pehle screen") || norm.contains("look at screen")) -> {
                recordMistake(
                    context = if (fgLower.contains("chrome") || fgLower.contains("browser")) "browser" else foregroundPackage,
                    mistakePattern = "Answered UI guidance from memory instead of inspecting visible screen",
                    avoidRule = "ALWAYS call inspect_screen/browser_read_page before guiding UI clicks; describe actual visible tabs/tables instead of generic menu steps.",
                    source = "user_correction"
                )
            }
            (norm.contains("galat chat") || norm.contains("wrong chat") || norm.contains("chat nahi")) -> {
                recordMistake(
                    context = "whatsapp",
                    mistakePattern = "Opened or targeted wrong WhatsApp contact/chat",
                    avoidRule = NEW_WHATSAPP_DIRECT_RULE,
                    source = "user_correction"
                )
            }
            (norm.contains("bina puche") || norm.contains("click mat") || norm.contains("mat karo") ||
                norm.contains("ye mat kar")) -> {
                recordMistake(
                    context = foregroundPackage,
                    mistakePattern = "User corrected unwanted autonomous action: ${utterance.take(80)}",
                    avoidRule = "Respect user boundary ('${utterance.take(100)}'); verify target and ask/draft instead of firing unrequested action.",
                    source = "user_correction"
                )
            }
            else -> null
        }
    }

    fun getRulesForContext(context: String?, limit: Int = 8): List<LearnedMistakeRule> {
        val ctxKey = normalizeContextKey(context)
        val all = _rules.value
        val prioritized = all.filter { it.contextKey == ctxKey || it.contextKey == "global" }
        val others = if (prioritized.size < limit) all.filterNot { it in prioritized } else emptyList()
        return (prioritized + others)
            .sortedWith(
                compareByDescending<LearnedMistakeRule> { it.contextKey == ctxKey }
                    .thenByDescending { it.source == "user_correction" }
                    .thenByDescending { it.updatedAtMs }
            )
            .take(limit.coerceIn(1, 20))
    }

    fun formatPromptBlock(context: String?, limit: Int = 6): String {
        val rulesForCtx = getRulesForContext(context, limit)
        if (rulesForCtx.isEmpty()) return ""
        return buildString {
            append("## Learned Mistakes & Rules — DO NOT REPEAT\n")
            for (r in rulesForCtx) {
                append("- [").append(r.contextKey).append("] AVOID: ").append(r.avoidRule)
                if (r.hits > 1) append(" (seen ${r.hits}x)")
                append('\n')
            }
        }.trimEnd()
    }

    fun clearAll() {
        synchronized(lock) {
            _rules.value = emptyList()
            sp?.edit()?.remove(KEY_RULES_JSON)?.apply()
        }
    }

    private fun persist(items: List<LearnedMistakeRule>) {
        val prefs = sp ?: return
        val arr = JSONArray()
        for (item in items) {
            arr.put(JSONObject().apply {
                put("id", item.id)
                put("contextKey", item.contextKey)
                put("mistakePattern", item.mistakePattern)
                put("avoidRule", item.avoidRule)
                put("source", item.source)
                put("hits", item.hits)
                put("updatedAtMs", item.updatedAtMs)
            })
        }
        prefs.edit().putString(KEY_RULES_JSON, arr.toString()).apply()
    }

    private fun deserialize(raw: String): List<LearnedMistakeRule> {
        return runCatching {
            val arr = JSONArray(raw)
            val list = ArrayList<LearnedMistakeRule>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val avoid = o.optString("avoidRule", "").trim()
                if (avoid.isBlank()) continue
                list.add(
                    LearnedMistakeRule(
                        id = o.optString("id", "rule_$i"),
                        contextKey = o.optString("contextKey", "global"),
                        mistakePattern = o.optString("mistakePattern", ""),
                        avoidRule = avoid,
                        source = o.optString("source", "execution_failure"),
                        hits = o.optInt("hits", 1).coerceAtLeast(1),
                        updatedAtMs = o.optLong("updatedAtMs", 0L)
                    )
                )
            }
            list
        }.getOrDefault(emptyList())
    }
}
