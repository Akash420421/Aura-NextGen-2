package com.example.gemini.data.automation

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.provider.AlarmClock
import android.provider.Settings
import com.example.gemini.data.jarvis.JarvisPreferences
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * Unified Android Control Kernel synthesizing the strongest production patterns from all 6 repos:
 * 1. Sanna: AccessibilityHintStore (per-app learned UI hints, zero volatile IDs) & ActionHistoryTracker
 *    (consecutive failure breaker).
 * 2. Phone-MCP: SnapshotGuard (monotonic snapshotId validation to reject stale element clicks),
 *    explicit TextEditMode (REPLACE | APPEND | CLEAR).
 * 3. FoneClaw: 5-tier RiskPolicyGate + runtime Quiz Read-Only Lock ('click mat kar').
 * 4. DeVA: Android IntentRegistry catalog + direct system/intent helpers to avoid brittle UI clicks.
 * 5. AdbPhoneAgent: UI-snapshot stability waiting + ADB text injection fallback hook.
 * 6. Phone-for-AI-Agent: Bounded node tree limits (`MAX_BOUNDED_UI_NODES = 300`).
 */
object PhoneControlKernel {

    const val MAX_BOUNDED_UI_NODES = 300

    enum class TextEditMode {
        REPLACE,
        APPEND,
        CLEAR;

        companion object {
            fun fromArg(raw: String?, clearExistingFallback: Boolean = true): TextEditMode {
                return when (raw?.trim()?.lowercase(Locale.ROOT)) {
                    "append", "insert" -> APPEND
                    "clear" -> CLEAR
                    "replace" -> REPLACE
                    else -> if (clearExistingFallback) REPLACE else APPEND
                }
            }
        }
    }

    enum class RiskTier {
        LOW,
        SENSITIVE_READ,
        DEVICE_CONTROL,
        EXTERNAL_EFFECT,
        DESTRUCTIVE
    }

    // ------------------------------------------------------------------
    // 1. Phone-MCP SnapshotGuard (prevents clicking stale UI snapshots)
    // ------------------------------------------------------------------
    data class SnapshotRecord(
        val snapshotId: Long,
        val packageName: String,
        val elementCount: Int,
        val signatureHash: Int,
        val capturedAtMs: Long
    )

    object SnapshotGuard {
        private val seq = AtomicLong(0L)
        @Volatile
        private var latest: SnapshotRecord? = null

        fun recordTree(packageName: String, elementCount: Int, signatureHash: Int): Long {
            val id = seq.incrementAndGet()
            latest = SnapshotRecord(
                snapshotId = id,
                packageName = packageName.trim(),
                elementCount = elementCount,
                signatureHash = signatureHash,
                capturedAtMs = System.currentTimeMillis()
            )
            return id
        }

        fun latestSnapshotId(): Long = latest?.snapshotId ?: 0L

        fun validateForMutation(
            expectedSnapshotId: Long?,
            currentPkg: String,
            maxAgeMs: Long = 20_000L
        ): String? {
            val cur = latest ?: return null
            if (expectedSnapshotId != null && expectedSnapshotId > 0L && expectedSnapshotId != cur.snapshotId) {
                return "Stale UI snapshot ($expectedSnapshotId != current ${cur.snapshotId}). Re-read the screen before clicking."
            }
            if (cur.packageName.isNotBlank() && currentPkg.isNotBlank() &&
                !cur.packageName.equals(currentPkg, ignoreCase = true)
            ) {
                return "Foreground app changed (${cur.packageName} -> $currentPkg). Inspect screen again before interacting."
            }
            if (System.currentTimeMillis() - cur.capturedAtMs > maxAgeMs) {
                return "UI snapshot is older than ${maxAgeMs / 1000}s. Refresh screen state first."
            }
            return null
        }

        fun resetForTests() {
            latest = null
            seq.set(0L)
        }
    }

    // ------------------------------------------------------------------
    // 2. Sanna AccessibilityHintStore (learned per-app quirks, NO IDs)
    // ------------------------------------------------------------------
    object AccessibilityHintStore {
        private const val PREFS_NAME = "aura_accessibility_hints"
        private const val MAX_HINTS_PER_APP = 6
        private var sp: SharedPreferences? = null
        private val inMem = linkedMapOf<String, MutableList<String>>()
        private val ID_STRIP_REGEX = Regex("""\b(?:ref_\d+|e\d+|#\d+)\b""")

        fun init(context: Context) {
            if (sp != null) return
            sp = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        }

        private fun normalizePkg(pkg: String): String =
            pkg.trim().lowercase(Locale.ROOT).replace(".", "_")

        /** Built-in baseline hints + learned per-app hints stripped of ephemeral node IDs. */
        fun getHints(pkg: String): List<String> {
            val key = normalizePkg(pkg)
            if (key.isBlank()) return emptyList()
            val stored = sp?.getString("hint_$key", null)
                ?.lines()?.map { it.trim() }?.filter { it.isNotBlank() }
                ?: inMem[key]?.toList().orEmpty()
            val defaults = defaultHintsFor(pkg)
            return (defaults + stored).distinct().take(MAX_HINTS_PER_APP)
        }

        fun recordHint(pkg: String, rawHint: String) {
            val key = normalizePkg(pkg)
            if (key.isBlank()) return
            val sanitized = rawHint.replace(ID_STRIP_REGEX, "").replace(Regex("\\s+"), " ").trim().take(160)
            if (sanitized.length < 10) return
            val list = inMem.getOrPut(key) { mutableListOf() }
            if (sanitized !in list) {
                list.add(sanitized)
                while (list.size > MAX_HINTS_PER_APP) list.removeAt(0)
                sp?.edit()?.putString("hint_$key", list.joinToString("\n"))?.apply()
            }
        }

        fun formatPromptBlock(pkg: String): String {
            val hints = getHints(pkg)
            if (hints.isEmpty()) return ""
            return buildString {
                append("## Learned App Hints ($pkg)\n")
                hints.forEach { append("- ").append(it).append('\n') }
            }.trimEnd()
        }

        private fun defaultHintsFor(pkg: String): List<String> {
            val p = pkg.lowercase(Locale.ROOT)
            return when {
                p.contains("instagram") -> listOf(
                    "Inside Instagram Reels, use vertical swipe only; never send horizontal pager scrolls that jump to DM or Explore.",
                    "Search input and DM message composer are separate fields; never type DM messages into Meta AI Search."
                )
                p.contains("whatsapp") -> listOf(
                    "Search bar ('Search') and chat composer ('Message') are distinct; verify you are inside the intended contact chat before typing.",
                    "Tap chat rows on the right/center area to avoid opening the left profile photo popup."
                )
                p.contains("youtube") -> listOf(
                    "Use YouTube Shorts vertical swipe on the center-left feed or direct Shorts buttons."
                )
                p.contains("chrome") || p.contains("browser") -> listOf(
                    "Respect Quiz Read-Only Lock when active; verify fresh question text before answering."
                )
                else -> emptyList()
            }
        }

        fun clearForTests() {
            inMem.clear()
        }
    }

    // ------------------------------------------------------------------
    // 3. Sanna ActionHistoryTracker (consecutive failure breaker)
    // ------------------------------------------------------------------
    data class ActionHistoryEntry(
        val step: Int,
        val action: String,
        val target: String,
        val packageName: String,
        val success: Boolean,
        val error: String?,
        val timestampMs: Long
    )

    object ActionHistoryTracker {
        private const val MAX_ENTRIES = 12
        private val history = ArrayDeque<ActionHistoryEntry>()
        private var stepCounter = 0

        @Synchronized
        fun record(action: String, target: String, packageName: String, success: Boolean, error: String? = null) {
            stepCounter++
            history.addLast(
                ActionHistoryEntry(
                    step = stepCounter,
                    action = action.trim(),
                    target = target.trim().take(60),
                    packageName = packageName.trim(),
                    success = success,
                    error = error?.take(120),
                    timestampMs = System.currentTimeMillis()
                )
            )
            while (history.size > MAX_ENTRIES) history.removeFirst()
            if (!success && !error.isNullOrBlank()) {
                AccessibilityHintStore.recordHint(packageName, "Avoid failing action '$action' on '$target': $error")
                com.example.gemini.data.agent.AgentHabitAndMistakeStore.recordMistake(
                    context = packageName,
                    mistakePattern = "$action($target): $error",
                    avoidRule = "Action '$action' on '$target' failed ($error); verify fresh screen elements before retrying with alternate strategy.",
                    source = "execution_failure"
                )
            }
        }

        @Synchronized
        fun hasConsecutiveFailures(
            threshold: Int = 2,
            sameAction: String? = null,
            withinMs: Long = 18_000L
        ): Boolean {
            if (history.size < threshold) return false
            val now = System.currentTimeMillis()
            val tail = history.toList().takeLast(threshold)
            return tail.size >= threshold && tail.all { entry ->
                !entry.success &&
                    (now - entry.timestampMs) <= withinMs &&
                    (sameAction.isNullOrBlank() || entry.action.equals(sameAction, ignoreCase = true))
            }
        }

        @Synchronized
        fun detectRepeatedSameTargetToggle(
            action: String,
            target: String,
            maxRepeats: Int = 3,
            withinMs: Long = 15_000L
        ): Boolean {
            if (target.isBlank()) return false
            val now = System.currentTimeMillis()
            val recentSame = history.count {
                (now - it.timestampMs) <= withinMs &&
                    it.action.equals(action, ignoreCase = true) &&
                    it.target.equals(target, ignoreCase = true)
            }
            return recentSame >= maxRepeats
        }

        @Synchronized
        fun formatRecentHistory(limit: Int = 5): String {
            if (history.isEmpty()) return ""
            return buildString {
                append("## Recent Automation Steps\n")
                history.toList().takeLast(limit).forEach { e ->
                    val mark = if (e.success) "OK" else "FAIL"
                    val err = e.error?.let { " ($it)" }.orEmpty()
                    append("- Step ${e.step} [$mark] ${e.action} '${e.target}'$err\n")
                }
            }.trimEnd()
        }

        @Synchronized
        fun clear() {
            history.clear()
            stepCounter = 0
        }
    }

    // ------------------------------------------------------------------
    // 4. FoneClaw RiskPolicyGate + Quiz Read-Only Controller ('click mat kar')
    // ------------------------------------------------------------------
    object RiskPolicyGate {
        @Volatile
        private var inMemQuizReadOnly: Boolean = false

        private val QUIZ_LOCK_REGEX = Regex(
            """(?iu)(?:\bclick\s+mat\s+kar(?:o|na)?\b|\btouch\s+mat\s+kar(?:o|na)?\b|\btap\s+mat\s+kar(?:o|na)?\b|\bsirf\s+(?:question|sawal|answer|jawab)\s+(?:padh|bata|explain)\b|\banswer\s+(?:aur|or|and)\s+reason\s+bata\b|\bmain\s+khud\s+(?:click|tick|next)\s+karunga\b|\bkhud\s+click\s+karunga\b|\bdon'?t\s+click\b|\bdo\s+not\s+click\b|\bread\s*[- ]?only\b|\bonly\s+tell\s+(?:the\s+)?answer\b)"""
        )
        private val QUIZ_UNLOCK_REGEX = Regex(
            """(?iu)(?:\bauto[- ]?click\s+(?:on|chalu|enable|start)\b|\btum\s+(?:click|tick|next)\s+kar\s*(?:do|dena)?\b|\bclick\s+kar\s*(?:do|sakte)\b|\boption\s+[a-d1-4]\s+(?:tick|select|click|laga|dabao)\b|\bnext\s+(?:button|par)\s+click\b|\byou\s+can\s+click\b)"""
        )

        fun isQuizReadOnly(): Boolean {
            return try {
                inMemQuizReadOnly || JarvisPreferences.quizReadOnlyMode.value
            } catch (_: Throwable) {
                inMemQuizReadOnly
            }
        }

        fun setQuizReadOnly(enabled: Boolean) {
            inMemQuizReadOnly = enabled
            runCatching { JarvisPreferences.quizReadOnlyMode.set(enabled) }
        }

        /** Updates read-only exam lock deterministically from user's spoken utterance. Returns transition note or null. */
        fun processUtteranceLock(utterance: String): String? {
            val clean = utterance.trim()
            if (clean.isBlank()) return null
            if (QUIZ_LOCK_REGEX.containsMatchIn(clean)) {
                setQuizReadOnly(true)
                return "Quiz Read-Only Lock ENABLED: user asked NOT to click options or Next."
            }
            if (isQuizReadOnly() && QUIZ_UNLOCK_REGEX.containsMatchIn(clean)) {
                setQuizReadOnly(false)
                return "Quiz Read-Only Lock DISABLED by explicit user click instruction."
            }
            return null
        }

        fun classifyRisk(toolName: String): RiskTier = when (toolName.lowercase(Locale.ROOT)) {
            "get_device_status", "get_battery_level", "inspect_screen", "read_screen",
            "browser_read_page", "browser_find", "get_device_health", "device_permission_audit",
            "search_device_files", "list_memories", "recall_memory", "live_data_lookup",
            "builtin_chrome_search" -> RiskTier.LOW

            "read_notifications", "read_sms_messages", "read_call_logs", "open_latest_screenshot" ->
                RiskTier.SENSITIVE_READ

            "set_volume", "set_brightness", "set_flashlight", "set_ringer_mode",
            "set_device_setting", "scroll_screen", "swipe_reel", "swipe_at", "open_app",
            "open_in_app_browser", "manage_calendar" -> RiskTier.DEVICE_CONTROL

            "send_whatsapp_message", "send_whatsapp_images", "reply_whatsapp_notification",
            "call_contact", "dial_number", "click_ui_element", "tap_at", "long_press_at",
            "answer_quiz_question", "type_text", "manage_notifications" -> RiskTier.EXTERNAL_EFFECT

            "close_app", "clear_all_recent_apps", "forget_memory", "android_uninstall_app" ->
                RiskTier.DESTRUCTIVE

            else -> RiskTier.DEVICE_CONTROL
        }

        /**
         * Returns a clear refusal message if Quiz Read-Only Lock blocks a UI click on browser/quiz surfaces,
         * or null when permitted.
         */
        fun checkExecutionBlocked(
            toolName: String,
            targetName: String = "",
            foregroundPkg: String = "",
            hasMcqContext: Boolean = false
        ): String? {
            val toolL = toolName.lowercase(Locale.ROOT)
            val isClickOrMcqTool = toolL in setOf(
                "answer_quiz_question", "click_ui_element", "click", "browser_click",
                "tap_at", "long_press_at"
            )
            if (!isClickOrMcqTool) return null
            if (!isQuizReadOnly()) return null

            val pkgL = foregroundPkg.lowercase(Locale.ROOT)
            val isExamSurface = hasMcqContext ||
                pkgL.contains("chrome") ||
                pkgL.contains("browser") ||
                targetName.contains("option", ignoreCase = true) ||
                targetName.contains("next", ignoreCase = true) ||
                targetName.contains("submit", ignoreCase = true) ||
                targetName.length <= 2

            if (isExamSurface) {
                return "BLOCKED by Quiz Read-Only Lock ('click mat kar'): Do NOT click '${targetName.ifBlank { toolName }}'. Call inspect_screen() to read the question and state only the answer + reason."
            }
            return null
        }
    }

    // ------------------------------------------------------------------
    // 5. DeVA IntentRegistry (Direct Intents preferred over UI clicks)
    // ------------------------------------------------------------------
    object IntentRegistry {

        @Volatile
        var activityStarter: ((Context, Intent) -> Boolean)? = null

        private fun launchSafely(context: Context, intent: Intent): Boolean {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            val custom = activityStarter
            if (custom != null) return custom(context, intent)
            return runCatching {
                context.startActivity(intent)
                true
            }.getOrDefault(false)
        }

        fun compactPromptCatalog(): String = buildString {
            append("## Android Direct Intent Registry (Prefer Over Brittle UI Clicks)\n")
            append("- Phone Dialer: `dial_number` / `call_contact`\n")
            append("- WhatsApp Chat / Media: `send_whatsapp_message`, `send_whatsapp_images`\n")
            append("- SMS / Call Logs / Calendar: `read_sms_messages`, `read_call_logs`, `manage_calendar`\n")
            append("- System Panels (No Root): `set_device_setting(setting='wifi'|'bluetooth'|'auto_rotate'|'location'|'screen_timeout'|'eye_comfort'|'wifi_panel'|'bluetooth_panel')`\n")
            append("- Device Audit & Files: `get_device_health()`, `device_permission_audit()`, `search_device_files(query)`, `open_latest_screenshot(index)`")
        }

        fun launchSettingsIntent(context: Context, key: String): Pair<Boolean, String> {
            val action = when (key.lowercase(Locale.ROOT).trim()) {
                "wifi_panel", "wifi" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Settings.Panel.ACTION_WIFI else Settings.ACTION_WIFI_SETTINGS
                "internet_panel" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Settings.Panel.ACTION_INTERNET_CONNECTIVITY else Settings.ACTION_WIRELESS_SETTINGS
                "bluetooth_panel", "bluetooth" -> Settings.ACTION_BLUETOOTH_SETTINGS
                "location", "gps", "location_settings" -> Settings.ACTION_LOCATION_SOURCE_SETTINGS
                "battery_saver" -> Settings.ACTION_BATTERY_SAVER_SETTINGS
                "display", "eye_comfort", "screen_timeout" -> Settings.ACTION_DISPLAY_SETTINGS
                "date_time" -> Settings.ACTION_DATE_SETTINGS
                "hotspot" -> Settings.ACTION_WIRELESS_SETTINGS
                "accessibility" -> Settings.ACTION_ACCESSIBILITY_SETTINGS
                "volume_panel" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Settings.Panel.ACTION_VOLUME else Settings.ACTION_SOUND_SETTINGS
                else -> return false to "Unknown settings intent '$key'"
            }
            val ok = if (key.equals("accessibility", ignoreCase = true)) {
                com.example.gemini.data.permissions.AuraPermissionGate.openAccessibilitySettingsSafely(context)
            } else {
                launchSafely(context, Intent(action))
            }
            return if (ok) true to "Opened Android settings ($key)." else false to "Could not open Android settings for $key."
        }

        fun launchMapNavigation(context: Context, destination: String): Pair<Boolean, String> {
            val clean = destination.trim()
            if (clean.isBlank()) return false to "Destination cannot be empty."
            val uri = Uri.parse("geo:0,0?q=${Uri.encode(clean)}")
            val intent = Intent(Intent.ACTION_VIEW, uri)
            val ok = launchSafely(context, intent)
            return if (ok) true to "Launched Maps navigation/search for '$clean'." else false to "No maps app handled '$clean'."
        }

        fun launchSmsCompose(context: Context, phoneOrNumber: String, body: String): Pair<Boolean, String> {
            val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${Uri.encode(phoneOrNumber.trim())}")).apply {
                if (body.isNotBlank()) putExtra("sms_body", body)
            }
            val ok = launchSafely(context, intent)
            return if (ok) true to "Opened SMS composer for '$phoneOrNumber'." else false to "Could not open SMS composer."
        }

        fun launchAlarmsScreen(context: Context): Pair<Boolean, String> {
            val intent = Intent(AlarmClock.ACTION_SHOW_ALARMS)
            val ok = launchSafely(context, intent)
            return if (ok) true to "Opened Clock alarms screen." else false to "Could not open Clock alarms."
        }
    }
}
