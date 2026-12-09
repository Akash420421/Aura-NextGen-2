package com.example.gemini.data.live

import android.app.KeyguardManager
import android.app.Notification
import android.app.Person
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.service.notification.StatusBarNotification
import com.example.gemini.R
import com.example.gemini.data.automation.AccessibilityGestureMath
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

data class NotificationItem(
    val key: String,
    val packageName: String,
    val appName: String,
    val sender: String,
    val conversationTitle: String? = null,
    val title: String = "",
    val text: String = "",
    val bigText: String? = null,
    val messagingLines: List<String> = emptyList(),
    val timestampMs: Long = System.currentTimeMillis(),
    val otpCode: String? = null,
    val category: String? = null,
    val isOngoing: Boolean = false,
    val isGroupSummary: Boolean = false,
    val isGroupConversation: Boolean = false
) {
    fun resolvedBody(): String {
        val cleanMsgLines = messagingLines.map { it.trim() }.filter { it.isNotBlank() }
        if (cleanMsgLines.isNotEmpty()) {
            return cleanMsgLines.last()
        }
        val cleanBig = bigText?.trim().orEmpty()
        val cleanText = text.trim()
        val isGenericCollapsed = cleanText.contains("new messages", ignoreCase = true) ||
            cleanText.contains("messages from", ignoreCase = true)
        return when {
            cleanBig.isNotBlank() -> cleanBig
            cleanText.isNotBlank() && !isGenericCollapsed -> cleanText
            cleanText.isNotBlank() -> cleanText
            else -> ""
        }
    }

    fun resolvedSender(): String {
        val s = sender.trim()
        if (s.isNotBlank()) return s
        val t = title.trim()
        if (t.isNotBlank()) return t
        return appName.ifBlank { packageName }
    }

    fun contentHash(): Int = "${resolvedSender().lowercase(Locale.ROOT)}|${resolvedBody().lowercase(Locale.ROOT)}".hashCode()
}

data class NotificationTemplateStrings(
    val singleTemplate: String = "%1\$s par %2\$s ka message: %3\$s",
    val singleLockedTemplate: String = "%1\$s par %2\$s ka naya message aaya hai. Screen unlock karke poora padh sakta hoon.",
    val otpSuffixTemplate: String = " OTP code hai %1\$s.",
    val truncatedSuffix: String = " aur bhi hai, poora padhun?",
    val summaryTemplate: String = "%1\$d naye notifications: %2\$s. Padhun?"
) {
    companion object {
        fun fromContext(context: Context): NotificationTemplateStrings = runCatching {
            NotificationTemplateStrings(
                singleTemplate = context.getString(R.string.notif_readout_single),
                singleLockedTemplate = context.getString(R.string.notif_readout_single_locked),
                otpSuffixTemplate = context.getString(R.string.notif_readout_otp_suffix),
                truncatedSuffix = context.getString(R.string.notif_readout_truncated_suffix),
                summaryTemplate = context.getString(R.string.notif_readout_summary)
            )
        }.getOrDefault(NotificationTemplateStrings())
    }
}

enum class NotificationIngestStatus {
    BATCHED,
    FILTERED,
    DEDUPED
}

data class NotificationIngestResult(
    val status: NotificationIngestStatus,
    val reason: String
)

/**
 * Complete notification pipeline implementing Section 8:
 * extract -> filter -> dedupe/replace updates -> 1500ms/4000ms debounce batch ->
 * single-item (1..3) or summary (4+) FIFO VoiceNotificationSpeechTask generation,
 * 250-char continuation prompt, and lock-screen privacy protection.
 */
class NotificationPipeline(
    private val selfPackageProvider: () -> String = { "" },
    private val isDeviceLockedProvider: () -> Boolean = { false },
    private val allowPrivateOnLockScreenProvider: () -> Boolean = { false },
    private val excludedPackagesProvider: () -> Set<String> = { emptySet() },
    private val templatesProvider: () -> NotificationTemplateStrings = { NotificationTemplateStrings() },
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val onTasksReady: (List<VoiceNotificationSpeechTask>) -> Unit = {}
) {
    private val lock = Any()
    private val pendingBatch = mutableListOf<NotificationItem>()
    private val recentFingerprints = LinkedHashMap<String, Pair<Int, Long>>()

    private var batchFirstArrivalAtMs: Long = 0L
    private var batchScheduledFlushAtMs: Long = 0L
    private var debounceJob: Job? = null

    private var awaitingSummaryBatch: List<NotificationItem>? = null
    private var awaitingLongContinuation: Pair<NotificationItem, String>? = null

    fun ingest(item: NotificationItem, scope: CoroutineScope? = null): NotificationIngestResult {
        val now = clockMs()
        val body = item.resolvedBody()
        val sender = item.resolvedSender()
        VoiceDiagnostics.logNotificationEvent(
            "received",
            "key=${item.key} pkg=${item.packageName} app=${item.appName} sender=$sender len=${body.length}"
        )

        filterReason(item, body)?.let { reason ->
            VoiceDiagnostics.logNotificationEvent("filtered", "key=${item.key} pkg=${item.packageName} reason=$reason")
            return NotificationIngestResult(NotificationIngestStatus.FILTERED, reason)
        }

        synchronized(lock) {
            pruneRecentFingerprints(now)
            val hash = item.contentHash()
            val fpKey = "${item.packageName.lowercase(Locale.ROOT)}|${sender.lowercase(Locale.ROOT)}|${body.lowercase(Locale.ROOT)}"
            val existingFp = recentFingerprints[fpKey]
            if (existingFp != null && existingFp.first == hash && now - existingFp.second < 20_000L) {
                VoiceDiagnostics.logNotificationEvent("deduped", "key=${item.key} reason=identical_fingerprint_20s")
                return NotificationIngestResult(NotificationIngestStatus.DEDUPED, "identical_fingerprint")
            }

            // If an unread item with the same notification key is still waiting in batch, update/append delta cleanly
            val idxByKey = pendingBatch.indexOfFirst { it.key == item.key }
            if (idxByKey >= 0) {
                val old = pendingBatch[idxByKey]
                if (old.contentHash() == hash) {
                    VoiceDiagnostics.logNotificationEvent("deduped", "key=${item.key} reason=duplicate_key_same_content")
                    return NotificationIngestResult(NotificationIngestStatus.DEDUPED, "duplicate_in_batch")
                }
                val mergedItem = mergeUpdatedItem(old, item)
                pendingBatch[idxByKey] = mergedItem
                recentFingerprints[fpKey] = hash to now
                VoiceDiagnostics.logNotificationEvent("deduped", "key=${item.key} reason=updated_existing_batch_item")
                rescheduleBatchLocked(now, scope)
                return NotificationIngestResult(NotificationIngestStatus.BATCHED, "updated_existing")
            }

            if (pendingBatch.isEmpty()) {
                batchFirstArrivalAtMs = now
            }
            pendingBatch.add(item)
            recentFingerprints[fpKey] = hash to now
            rescheduleBatchLocked(now, scope)
            return NotificationIngestResult(NotificationIngestStatus.BATCHED, "added_to_batch_${pendingBatch.size}")
        }
    }

    /**
     * Checks whether the debounce or max-wait batch deadline has expired and emits tasks.
     * Safe for direct calls from deterministic JVM tests without delays.
     */
    fun flushDueBatch(nowMs: Long = clockMs()): List<VoiceNotificationSpeechTask> {
        val drained: List<NotificationItem> = synchronized(lock) {
            if (pendingBatch.isEmpty()) return emptyList()
            if (nowMs < batchScheduledFlushAtMs) return emptyList()
            drainBatchLocked()
        }
        val tasks = buildTasksFromBatch(drained)
        if (tasks.isNotEmpty()) {
            onTasksReady(tasks)
        }
        return tasks
    }

    fun forceFlushNow(): List<VoiceNotificationSpeechTask> {
        val drained = synchronized(lock) {
            if (pendingBatch.isEmpty()) return emptyList()
            debounceJob?.cancel()
            debounceJob = null
            drainBatchLocked()
        }
        val tasks = buildTasksFromBatch(drained)
        if (tasks.isNotEmpty()) {
            onTasksReady(tasks)
        }
        return tasks
    }

    /**
     * Handles user yes/no response to either "5 naye notifications... Padhun?"
     * or "...aur bhi hai, poora padhun?".
     */
    fun handleUserConfirmationResponse(normalizedReply: String): List<VoiceNotificationSpeechTask> {
        val clean = normalizedReply.lowercase(Locale.ROOT)
            .replace(Regex("[^\\p{L}\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        val isYes = clean in YES_REPLIES || clean.startsWith("haan ") || clean.startsWith("yes ") ||
            clean.contains("padh") || clean.contains("sunao") || clean.contains("poora") || clean.contains("read")
        val isNo = clean in NO_REPLIES || clean.contains("mat padh") || clean.contains("rehne do") || clean.contains("chhodo")

        synchronized(lock) {
            val cont = awaitingLongContinuation
            if (cont != null) {
                awaitingLongContinuation = null
                if (isYes) {
                    val (item, remainingText) = cont
                    val task = VoiceNotificationSpeechTask(
                        id = "${item.key}_cont",
                        summaryLabel = "${item.appName}/${item.resolvedSender()} (rest)",
                        promptForModel = buildSpeakExactDirective(
                            "Speak ONLY the continuation of ${item.appName} message from ${item.resolvedSender()} accurately: \"$remainingText\""
                        )
                    )
                    return listOf(task)
                }
                if (isNo) {
                    VoiceDiagnostics.logNotificationEvent("skipped", "key=${cont.first.key} reason=user_declined_rest")
                    return emptyList()
                }
            }

            val summaryItems = awaitingSummaryBatch
            if (summaryItems != null) {
                awaitingSummaryBatch = null
                if (isYes) {
                    return summaryItems.sortedBy { it.timestampMs }.map { buildSingleItemTask(it) }
                }
                if (isNo) {
                    VoiceDiagnostics.logNotificationEvent("skipped", "count=${summaryItems.size} reason=user_declined_summary")
                    return emptyList()
                }
            }
        }
        return emptyList()
    }

    fun hasPendingPrompt(): Boolean = synchronized(lock) {
        awaitingSummaryBatch != null || awaitingLongContinuation != null
    }

    fun clearAll() {
        synchronized(lock) {
            debounceJob?.cancel()
            debounceJob = null
            pendingBatch.clear()
            awaitingSummaryBatch = null
            awaitingLongContinuation = null
            batchFirstArrivalAtMs = 0L
            batchScheduledFlushAtMs = 0L
        }
    }

    private fun drainBatchLocked(): List<NotificationItem> {
        val drained = pendingBatch.sortedBy { it.timestampMs }
        pendingBatch.clear()
        batchFirstArrivalAtMs = 0L
        batchScheduledFlushAtMs = 0L
        return drained
    }

    private fun rescheduleBatchLocked(now: Long, scope: CoroutineScope?) {
        val debounceTarget = now + VoiceConfig.NOTIF_BATCH_DEBOUNCE_MS
        val maxCeiling = batchFirstArrivalAtMs + VoiceConfig.NOTIF_BATCH_MAX_WAIT_MS
        batchScheduledFlushAtMs = minOf(debounceTarget, maxCeiling)
        val waitMs = (batchScheduledFlushAtMs - now).coerceAtLeast(20L)
        if (scope != null) {
            debounceJob?.cancel()
            debounceJob = scope.launch {
                delay(waitMs)
                flushDueBatch(clockMs())
            }
        }
    }

    private fun buildTasksFromBatch(items: List<NotificationItem>): List<VoiceNotificationSpeechTask> {
        if (items.isEmpty()) return emptyList()
        if (items.size >= VoiceConfig.NOTIF_SUMMARY_THRESHOLD) {
            synchronized(lock) {
                awaitingSummaryBatch = items
            }
            val tpl = templatesProvider()
            val countsByApp = items.groupingBy { it.appName.ifBlank { it.packageName } }.eachCount()
            val breakdown = countsByApp.entries.joinToString(", ") { "${it.key} se ${it.value}" }
            val spokenSummary = String.format(Locale.US, tpl.summaryTemplate, items.size, breakdown)
            VoiceDiagnostics.logNotificationEvent("queued", "type=summary count=${items.size} text=\"$spokenSummary\"")
            return listOf(
                VoiceNotificationSpeechTask(
                    id = "batch_summary_${items.first().timestampMs}",
                    summaryLabel = "${items.size} notifications summary",
                    promptForModel = buildSpeakExactDirective(
                        "Speak this notification summary verbatim and wait for the user's yes/no: \"$spokenSummary\""
                    ),
                    isSummaryPrompt = true
                )
            )
        }
        return items.map { buildSingleItemTask(it) }
    }

    private fun buildSingleItemTask(item: NotificationItem): VoiceNotificationSpeechTask {
        val tpl = templatesProvider()
        val appName = item.appName.ifBlank { item.packageName }
        val sender = item.resolvedSender()
        val lockedPrivate = isDeviceLockedProvider() && !allowPrivateOnLockScreenProvider()

        if (lockedPrivate) {
            val spoken = String.format(Locale.US, tpl.singleLockedTemplate, appName, sender)
            VoiceDiagnostics.logNotificationEvent("queued", "type=single_locked key=${item.key} app=$appName sender=$sender")
            return VoiceNotificationSpeechTask(
                id = item.key,
                summaryLabel = "$appName/$sender (locked)",
                promptForModel = buildSpeakExactDirective(
                    "Device is locked (private mode). Speak ONLY app and sender using this line without revealing message text or OTP: \"$spoken\""
                )
            )
        }

        val fullBody = item.resolvedBody().replace(Regex("\\s+"), " ").trim()
        val spokenBody: String
        var remainderTail: String? = null
        if (fullBody.length > VoiceConfig.NOTIF_MAX_CHARS) {
            val cutAt = findWordBoundaryCut(fullBody, VoiceConfig.NOTIF_MAX_CHARS)
            spokenBody = fullBody.substring(0, cutAt).trimEnd()
            remainderTail = fullBody.substring(cutAt).trimStart()
            synchronized(lock) {
                awaitingLongContinuation = item to remainderTail
            }
        } else {
            spokenBody = fullBody
        }

        val otpPart = item.otpCode?.takeIf { it.isNotBlank() && remainderTail == null }?.let {
            String.format(Locale.US, tpl.otpSuffixTemplate, it)
        }.orEmpty()

        val mainSentence = String.format(Locale.US, tpl.singleTemplate, appName, sender, spokenBody)
        val suffix = if (remainderTail != null) tpl.truncatedSuffix else ""
        val spokenText = (mainSentence + otpPart + suffix).trim()

        VoiceDiagnostics.logNotificationEvent(
            "queued",
            "type=single key=${item.key} app=$appName sender=$sender chars=${spokenBody.length} truncated=${remainderTail != null}"
        )

        return VoiceNotificationSpeechTask(
            id = item.key,
            summaryLabel = "$appName/$sender",
            promptForModel = buildSpeakExactDirective(
                "Read out this single notification completely and clearly starting with app and sender, without skipping details: \"$spokenText\""
            )
        )
    }

    private fun filterReason(item: NotificationItem, body: String): String? {
        val pkgLower = item.packageName.trim().lowercase(Locale.ROOT)
        val selfLower = selfPackageProvider().trim().lowercase(Locale.ROOT)
        if (pkgLower.isBlank()) return "blank_package"
        if (selfLower.isNotBlank() && pkgLower == selfLower) return "self_package"
        if (pkgLower in excludedPackagesProvider()) return "user_excluded_app"
        if (pkgLower == "android" || pkgLower == "com.android.systemui" ||
            pkgLower.contains("downloadmanager") || pkgLower == "com.android.vending" ||
            pkgLower.contains("barcelona") || pkgLower.contains("threads")
        ) {
            return "system_or_noise_pkg"
        }
        if (item.isGroupSummary) return "group_summary_flag"
        if (item.isOngoing) return "ongoing_flag"
        val catLower = item.category?.lowercase(Locale.ROOT).orEmpty()
        if (catLower in EXCLUDED_CATEGORIES) return "excluded_category_$catLower"
        if (item.title.isBlank() && body.isBlank()) return "empty_content"

        val bodyLower = body.lowercase(Locale.ROOT)
        if (NOISE_SUBSTRINGS.any { bodyLower.contains(it) }) return "system_sync_or_charging_noise"

        return null
    }

    private fun mergeUpdatedItem(old: NotificationItem, incoming: NotificationItem): NotificationItem {
        val oldBody = old.resolvedBody().trim()
        val newBody = incoming.resolvedBody().trim()
        val combinedBody = when {
            newBody.isBlank() -> oldBody
            oldBody.isBlank() -> newBody
            newBody.contains(oldBody, ignoreCase = true) -> newBody
            oldBody.contains(newBody, ignoreCase = true) -> oldBody
            else -> "$oldBody; $newBody"
        }
        return incoming.copy(
            messagingLines = if (combinedBody.isNotBlank()) listOf(combinedBody) else incoming.messagingLines,
            text = combinedBody,
            bigText = combinedBody,
            timestampMs = minOf(old.timestampMs, incoming.timestampMs),
            otpCode = incoming.otpCode ?: old.otpCode
        )
    }

    private fun pruneRecentFingerprints(now: Long) {
        if (recentFingerprints.size <= 80) return
        val cutoff = now - 25_000L
        val it = recentFingerprints.entries.iterator()
        while (it.hasNext()) {
            if (it.next().value.second < cutoff) it.remove()
        }
    }

    private fun findWordBoundaryCut(text: String, maxChars: Int): Int {
        if (text.length <= maxChars) return text.length
        val spaceIdx = text.lastIndexOf(' ', maxChars)
        return if (spaceIdx > (maxChars * 0.6).toInt()) spaceIdx else maxChars
    }

    private fun buildSpeakExactDirective(instruction: String): String =
        "[NOTIFICATION_READOUT_RULE - Do NOT truncate or skip app/sender/details; speak in user's chosen language]: $instruction"

    companion object {
        private val EXCLUDED_CATEGORIES = setOf(
            Notification.CATEGORY_PROGRESS,
            Notification.CATEGORY_SERVICE,
            Notification.CATEGORY_TRANSPORT,
            Notification.CATEGORY_SYSTEM,
            Notification.CATEGORY_PROMO,
            Notification.CATEGORY_RECOMMENDATION
        )

        private val NOISE_SUBSTRINGS = listOf(
            "checking for new messages",
            "backup in progress",
            "downloading",
            "uploading",
            "charging",
            "usb debugging",
            "usb for file transfer",
            "syncing",
            "battery is full",
            "view post",
            "for you"
        )

        private val YES_REPLIES = setOf(
            "haan", "han", "ha", "yes", "yeah", "yep", "ji", "ji haan",
            "padho", "parho", "sunao", "batao", "bolo", "poora padho", "pura padho", "ok", "okay"
        )

        private val NO_REPLIES = setOf("nahi", "na", "no", "nope", "mat", "cancel", "stop")

        fun extractNotificationItem(context: Context, sbn: StatusBarNotification): NotificationItem? {
            val pkg = sbn.packageName ?: return null
            val n = sbn.notification ?: return null
            val extras = n.extras ?: Bundle.EMPTY
            val pm = context.packageManager
            val appName = runCatching {
                val info = pm.getApplicationInfo(pkg, 0)
                pm.getApplicationLabel(info).toString().trim()
            }.getOrNull()?.takeIf { it.isNotBlank() }
                ?: pkg.substringAfterLast('.').replaceFirstChar { it.uppercase() }

            val rawTitle = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
            val convTitle = extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString()?.trim()
            val isGroupConv = extras.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION, false)
            val isGroupSummary = (n.flags and Notification.FLAG_GROUP_SUMMARY) != 0
            val isOngoing = (n.flags and Notification.FLAG_ONGOING_EVENT) != 0

            val extractedLines = mutableListOf<String>()
            var lastSenderFromMsg = ""
            @Suppress("DEPRECATION")
            val msgBundles = extras.getParcelableArray(Notification.EXTRA_MESSAGES)
            if (!msgBundles.isNullOrEmpty()) {
                for (bundleObj in msgBundles) {
                    val b = bundleObj as? Bundle ?: continue
                    val lineText = b.getCharSequence("text")?.toString()?.trim().orEmpty()
                    if (lineText.isBlank()) continue
                    val msgSender = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        @Suppress("DEPRECATION")
                        (b.getParcelable("sender_person") as? Person)?.name?.toString()?.trim()
                            ?: b.getCharSequence("sender")?.toString()?.trim().orEmpty()
                    } else {
                        b.getCharSequence("sender")?.toString()?.trim().orEmpty()
                    }
                    if (msgSender.equals("You", ignoreCase = true) || msgSender.equals("Me", ignoreCase = true)) {
                        continue
                    }
                    if (msgSender.isNotBlank()) lastSenderFromMsg = msgSender
                    extractedLines.add(lineText)
                }
            }

            val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim()
            val stdText = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
            if (extractedLines.isEmpty()) {
                val inboxLines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
                if (!inboxLines.isNullOrEmpty()) {
                    for (cs in inboxLines) {
                        val s = cs?.toString()?.trim().orEmpty()
                        if (s.isNotBlank()) extractedLines.add(s)
                    }
                }
            }

            val resolvedSender = lastSenderFromMsg.ifBlank { rawTitle }.ifBlank { appName }
            val bodySample = extractedLines.lastOrNull() ?: bigText ?: stdText
            val otp = AccessibilityGestureMath.extractOtpCode("$resolvedSender: $bodySample")

            return NotificationItem(
                key = sbn.key ?: "$pkg:$resolvedSender:${sbn.postTime}",
                packageName = pkg,
                appName = appName,
                sender = resolvedSender,
                conversationTitle = convTitle?.takeIf { it.isNotBlank() },
                title = rawTitle,
                text = stdText,
                bigText = bigText,
                messagingLines = extractedLines,
                timestampMs = sbn.postTime,
                otpCode = otp,
                category = n.category,
                isOngoing = isOngoing,
                isGroupSummary = isGroupSummary,
                isGroupConversation = isGroupConv
            )
        }

        fun isKeyguardLocked(context: Context): Boolean = runCatching {
            val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            km?.isKeyguardLocked == true
        }.getOrDefault(false)
    }
}
