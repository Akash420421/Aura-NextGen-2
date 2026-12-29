package com.example.gemini.data.live

import kotlinx.coroutines.delay
import java.util.Locale

enum class ActionRiskLevel {
    LOW,
    MEDIUM,
    HIGH
}

enum class PrecheckStatus {
    PASS,
    WRONG_APP,
    TARGET_NOT_FOUND,
    TARGET_DISABLED,
    SCREEN_LOCKED_OR_OFF,
    BLOCKING_OVERLAY,
    UNSTABLE_UI
}

data class VisibleUiNode(
    val text: String = "",
    val contentDescription: String = "",
    val viewId: String = "",
    val className: String = "",
    val enabled: Boolean = true,
    val clickable: Boolean = false,
    val editable: Boolean = false,
    val bounds: String = ""
) {
    fun bestLabel(): String = text.ifBlank { contentDescription }.ifBlank { viewId.substringAfterLast('/') }
}

data class ScreenSnapshot(
    val foregroundPackage: String,
    val windowTitle: String = "",
    val isScreenOn: Boolean = true,
    val isDeviceLocked: Boolean = false,
    val isKeyboardOpen: Boolean = false,
    val hasBlockingOverlay: Boolean = false,
    val blockingReason: String? = null,
    val nodes: List<VisibleUiNode> = emptyList(),
    val timestampMs: Long = System.currentTimeMillis(),
    val treeHash: Int = computeTreeHash(foregroundPackage, windowTitle, nodes)
) {
    companion object {
        fun computeTreeHash(pkg: String, title: String, nodes: List<VisibleUiNode>): Int {
            var h = 17
            h = 31 * h + pkg.hashCode()
            h = 31 * h + title.hashCode()
            for (n in nodes.take(60)) {
                h = 31 * h + n.text.hashCode()
                h = 31 * h + n.contentDescription.hashCode()
                h = 31 * h + n.bounds.hashCode()
                h = 31 * h + (if (n.enabled) 1 else 0)
            }
            return h
        }
    }
}

data class PrecheckResult(
    val status: PrecheckStatus,
    val snapshot: ScreenSnapshot?,
    val reason: String,
    val matchingNode: VisibleUiNode? = null
)

data class PostcheckResult(
    val verified: Boolean,
    val reason: String,
    val beforeHash: Int,
    val afterHash: Int
)

interface ScreenStateSource {
    fun observeSnapshot(maxNodes: Int = VoiceConfig.ACTION_MAX_VISIBLE_NODES): ScreenSnapshot?
    fun lastAccessibilityChangeAtMs(): Long
}

/**
 * Verifies screen state before and after UI/system actions (Section 9):
 * - Screen ON & unlocked
 * - Expected app in foreground
 * - Visible & enabled target node
 * - UI stability (quiet window 300ms, max 2000ms)
 * - Post-action verification (tree hash change / expected text / hardware readback)
 */
class ScreenVerifier(
    private val stateSource: ScreenStateSource,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val sleepFn: suspend (Long) -> Unit = { delay(it) }
) {
    fun classifyRisk(actionName: String): ActionRiskLevel {
        val norm = actionName.trim().lowercase(Locale.ROOT)
        return when {
            norm in LOW_RISK_ACTIONS -> ActionRiskLevel.LOW
            norm in HIGH_RISK_ACTIONS -> ActionRiskLevel.HIGH
            norm.contains("delete") || norm.contains("uninstall") || norm.contains("pay") ||
                norm.contains("call") || norm.contains("send") -> ActionRiskLevel.HIGH
            else -> ActionRiskLevel.MEDIUM
        }
    }

    fun observe(maxNodes: Int = VoiceConfig.ACTION_MAX_VISIBLE_NODES): ScreenSnapshot? =
        stateSource.observeSnapshot(maxNodes)

    suspend fun awaitUiStability(
        quietMs: Long = VoiceConfig.SCREEN_STABILITY_QUIET_MS,
        maxWaitMs: Long = VoiceConfig.SCREEN_STABILITY_MAX_WAIT_MS
    ): Boolean {
        val started = clockMs()
        while (clockMs() - started < maxWaitMs) {
            val lastChange = stateSource.lastAccessibilityChangeAtMs()
            if (lastChange <= 0L || (clockMs() - lastChange) >= quietMs) {
                return true
            }
            sleepFn(60L)
        }
        return false
    }

    suspend fun precheck(
        actionName: String,
        expectedApp: String? = null,
        target: String? = null,
        requireTargetInTree: Boolean = false,
        checkUiStability: Boolean = true,
        requireUnlockedScreen: Boolean = true
    ): PrecheckResult {
        if (checkUiStability) {
            awaitUiStability()
        }
        val snapshot = stateSource.observeSnapshot()
            ?: return PrecheckResult(
                status = PrecheckStatus.UNSTABLE_UI,
                snapshot = null,
                reason = "Accessibility screen snapshot unavailable."
            )

        if (requireUnlockedScreen && (!snapshot.isScreenOn || snapshot.isDeviceLocked)) {
            return PrecheckResult(
                status = PrecheckStatus.SCREEN_LOCKED_OR_OFF,
                snapshot = snapshot,
                reason = if (!snapshot.isScreenOn) "Screen is OFF." else "Device is locked."
            )
        }

        if (snapshot.hasBlockingOverlay && classifyRisk(actionName) != ActionRiskLevel.LOW) {
            return PrecheckResult(
                status = PrecheckStatus.BLOCKING_OVERLAY,
                snapshot = snapshot,
                reason = "Blocking overlay/spinner visible: ${snapshot.blockingReason}"
            )
        }

        if (!expectedApp.isNullOrBlank() &&
            !actionName.equals("open_app", ignoreCase = true) &&
            !appMatches(snapshot.foregroundPackage, expectedApp)
        ) {
            return PrecheckResult(
                status = PrecheckStatus.WRONG_APP,
                snapshot = snapshot,
                reason = "Expected '$expectedApp' in foreground, but found '${snapshot.foregroundPackage.ifBlank { "unknown" }}'."
            )
        }

        val cleanTarget = target?.trim()?.takeIf { it.isNotBlank() }
        if (cleanTarget != null) {
            val matched = findMatchingNode(snapshot, cleanTarget)
            if (matched != null) {
                if (!matched.enabled) {
                    return PrecheckResult(
                        status = PrecheckStatus.TARGET_DISABLED,
                        snapshot = snapshot,
                        reason = "Target '${matched.bestLabel()}' is visible but currently disabled.",
                        matchingNode = matched
                    )
                }
                return PrecheckResult(
                    status = PrecheckStatus.PASS,
                    snapshot = snapshot,
                    reason = "Precheck passed on '${matched.bestLabel()}'.",
                    matchingNode = matched
                )
            } else if (requireTargetInTree) {
                return PrecheckResult(
                    status = PrecheckStatus.TARGET_NOT_FOUND,
                    snapshot = snapshot,
                    reason = "Target '$cleanTarget' is not visible on the current screen (${snapshot.foregroundPackage})."
                )
            }
        }

        return PrecheckResult(
            status = PrecheckStatus.PASS,
            snapshot = snapshot,
            reason = "Precheck passed (fg=${snapshot.foregroundPackage})."
        )
    }

    suspend fun postcheck(
        before: ScreenSnapshot?,
        expectedResult: String? = null,
        hardwareStateCheck: (() -> Pair<Boolean, String>)? = null,
        waitMs: Long = VoiceConfig.ACTION_POSTCHECK_WAIT_MS,
        isCancelled: () -> Boolean = { false }
    ): PostcheckResult {
        if (hardwareStateCheck != null) {
            sleepFn(120L)
            val (hwOk, hwMsg) = hardwareStateCheck()
            val after = stateSource.observeSnapshot()
            return PostcheckResult(
                verified = hwOk,
                reason = hwMsg,
                beforeHash = before?.treeHash ?: 0,
                afterHash = after?.treeHash ?: 0
            )
        }

        val beforeHash = before?.treeHash ?: 0
        val cleanExpected = expectedResult?.trim()?.takeIf { it.isNotBlank() }
        val start = clockMs()
        var latestAfter: ScreenSnapshot? = null

        while (clockMs() - start <= waitMs) {
            if (isCancelled()) {
                return PostcheckResult(
                    verified = false,
                    reason = "Cancelled during postcheck verification.",
                    beforeHash = beforeHash,
                    afterHash = latestAfter?.treeHash ?: beforeHash
                )
            }
            val snap = stateSource.observeSnapshot()
            latestAfter = snap
            if (snap != null) {
                if (cleanExpected != null && snapshotContainsText(snap, cleanExpected)) {
                    return PostcheckResult(
                        verified = true,
                        reason = "Verified expected result '$cleanExpected' on screen.",
                        beforeHash = beforeHash,
                        afterHash = snap.treeHash
                    )
                }
                if (cleanExpected == null && before != null && snap.treeHash != beforeHash) {
                    return PostcheckResult(
                        verified = true,
                        reason = "Verified UI state transition on ${snap.foregroundPackage}.",
                        beforeHash = beforeHash,
                        afterHash = snap.treeHash
                    )
                }
            }
            sleepFn(VoiceConfig.ACTION_POSTCHECK_POLL_INTERVAL_MS)
        }

        val finalHash = latestAfter?.treeHash ?: beforeHash
        val mismatchReason = if (cleanExpected != null) {
            "Expected '$cleanExpected' did not appear within ${waitMs}ms."
        } else {
            "Screen did not change within ${waitMs}ms (afterHash=$finalHash)."
        }
        return PostcheckResult(
            verified = false,
            reason = mismatchReason,
            beforeHash = beforeHash,
            afterHash = finalHash
        )
    }

    fun findMatchingNode(snapshot: ScreenSnapshot, target: String): VisibleUiNode? {
        val needle = target.trim().lowercase(Locale.ROOT)
        if (needle.isEmpty()) return null

        // 1. Exact label or viewId match
        snapshot.nodes.firstOrNull {
            it.text.equals(target, ignoreCase = true) ||
                it.contentDescription.equals(target, ignoreCase = true)
        }?.let { return it }

        // 2. Partial word/substring match preferring enabled & clickable/editable controls
        val candidates = snapshot.nodes.filter {
            it.text.lowercase(Locale.ROOT).contains(needle) ||
                it.contentDescription.lowercase(Locale.ROOT).contains(needle) ||
                it.viewId.lowercase(Locale.ROOT).contains(needle)
        }
        if (candidates.isNotEmpty()) {
            return candidates.maxByOrNull { scoreNode(it) }
        }

        // 3. Instagram DM shared reel card fallback ("reel", "video", "play", "chalao")
        if (snapshot.foregroundPackage.contains("instagram", ignoreCase = true) &&
            (needle.contains("reel") || needle.contains("video") || needle.contains("play") || needle.contains("chalao"))
        ) {
            snapshot.nodes.firstOrNull { node ->
                val hay = "${node.text} ${node.contentDescription} ${node.viewId}".lowercase(Locale.ROOT)
                node.clickable && (
                    hay.contains("reel") || hay.contains("clip") ||
                        hay.contains("video") || hay.contains("shared") ||
                        hay.contains("thumbnail")
                    )
            }?.let { return it }
        }

        return null
    }

    private fun scoreNode(n: VisibleUiNode): Int {
        var score = 0
        if (n.enabled) score += 10
        if (n.clickable || n.editable) score += 5
        if (n.text.isNotBlank()) score += 2
        return score
    }

    private fun snapshotContainsText(snapshot: ScreenSnapshot, needle: String): Boolean {
        val nLower = needle.lowercase(Locale.ROOT)
        if (snapshot.foregroundPackage.lowercase(Locale.ROOT).contains(nLower)) return true
        if (snapshot.windowTitle.lowercase(Locale.ROOT).contains(nLower)) return true
        return snapshot.nodes.any {
            it.text.lowercase(Locale.ROOT).contains(nLower) ||
                it.contentDescription.lowercase(Locale.ROOT).contains(nLower)
        }
    }

    fun appMatches(foregroundPkg: String, expectedApp: String): Boolean {
        val fg = foregroundPkg.trim().lowercase(Locale.ROOT)
        val exp = expectedApp.trim().lowercase(Locale.ROOT)
        if (exp.isEmpty()) return true
        if (fg.isEmpty()) return false
        if (fg == exp || fg.contains(exp)) return true
        val mapped = APP_PACKAGE_ALIASES[exp] ?: APP_PACKAGE_ALIASES.entries.firstOrNull {
            exp.contains(it.key)
        }?.value
        if (mapped != null) {
            return mapped.any { fg.contains(it) }
        }
        return false
    }

    fun extractHighRiskReadbackDetails(
        snapshot: ScreenSnapshot?,
        recipientHint: String?,
        contentHint: String?
    ): Pair<String, String> {
        val cleanRecipient = recipientHint?.trim()?.takeIf { it.isNotBlank() }
            ?: snapshot?.windowTitle?.takeIf { it.isNotBlank() }
            ?: snapshot?.foregroundPackage.orEmpty().ifBlank { "current recipient" }
        val cleanContent = contentHint?.trim()?.takeIf { it.isNotBlank() }
            ?: snapshot?.nodes?.firstOrNull { it.editable && it.text.isNotBlank() }?.text
            ?: "action"
        return cleanRecipient to cleanContent
    }

    companion object {
        private val LOW_RISK_ACTIONS = setOf(
            "scroll", "scroll_screen", "swipe", "swipe_reel",
            "volume", "set_volume", "brightness", "set_brightness",
            "flashlight", "set_flashlight", "set_ringer_mode",
            "get_device_status", "get_battery_level", "inspect_screen", "read_screen",
            "press_key", "media_playback_control", "youtube_action"
        )

        private val HIGH_RISK_ACTIONS = setOf(
            "send_message", "send_whatsapp_message", "send_whatsapp_images",
            "reply_whatsapp_notification", "call", "call_contact", "whatsapp_call",
            "dial_number", "delete", "delete_last_whatsapp_message",
            "post", "pay", "install", "uninstall", "android_uninstall_app"
        )

        private val APP_PACKAGE_ALIASES = mapOf(
            "whatsapp" to listOf("com.whatsapp"),
            "instagram" to listOf("com.instagram.android"),
            "insta" to listOf("com.instagram.android"),
            "chrome" to listOf("com.android.chrome"),
            "youtube" to listOf("com.google.android.youtube"),
            "spotify" to listOf("com.spotify.music"),
            "telegram" to listOf("org.telegram.messenger", "org.telegram"),
            "gmail" to listOf("com.google.android.gm"),
            "settings" to listOf("com.android.settings"),
            "dialer" to listOf("dialer", "telecom", "incallui"),
            "phone" to listOf("dialer", "telecom", "incallui"),
            "aura" to listOf("com.aura.ai", "com.example.gemini")
        )
    }
}
