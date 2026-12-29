package com.example.gemini.data.live

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

data class ActionExecutionRequest(
    val actionName: String,
    val expectedApp: String? = null,
    val target: String? = null,
    val expectedResult: String? = null,
    val requireTargetInTree: Boolean = false,
    val allowRetryOnPostcheckFail: Boolean = true,
    val confirmedByUser: Boolean = false,
    val riskOverride: ActionRiskLevel? = null,
    val highRiskRecipient: String? = null,
    val highRiskContent: String? = null,
    val checkUiStability: Boolean = true
)

data class ActionStepResult(
    val executed: Boolean,
    val message: String,
    val skipPostcheckVerification: Boolean = false,
    val alreadyVerifiedByStep: Boolean = false,
    val extraData: Map<String, Any?> = emptyMap()
)

data class ActionExecutionOutcome(
    val success: Boolean,
    val status: String,
    val verified: Boolean,
    val message: String,
    val attempts: Int = 1,
    val requiresConfirmation: Boolean = false,
    val precheckStatus: PrecheckStatus = PrecheckStatus.PASS,
    val snapshot: ScreenSnapshot? = null,
    val extraData: Map<String, Any?> = emptyMap()
)

/**
 * Single verified execution pipeline for UI & device actions (Section 9):
 * Observe -> Precheck -> Risk Gate -> Act -> Wait -> Postcheck -> Bounded Retry (<= 2).
 * Serialized behind one Mutex and cleanly cancellable on voice stop / barge-in.
 */
class ActionExecutor(
    private val verifier: ScreenVerifier,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    private val executionMutex = Mutex()
    private val cancelledFlag = AtomicBoolean(false)

    // Tracks pending high-risk readbacks awaiting explicit user voice confirmation (45s TTL)
    private data class PendingHighRiskConfirm(
        val actionName: String,
        val recipient: String,
        val content: String,
        var createdAtMs: Long,
        var approved: Boolean = false
    )

    private var pendingHighRiskConfirm: PendingHighRiskConfirm? = null

    fun requestCancel(reason: String = "user_cancelled") {
        cancelledFlag.set(true)
        VoiceDiagnostics.logActionEvent("cancelled", "active", "reason=$reason")
    }

    fun clearCancelFlag() {
        cancelledFlag.set(false)
    }

    fun isCancelled(): Boolean = cancelledFlag.get()

    fun hasPendingHighRiskConfirm(): Boolean {
        val pending = pendingHighRiskConfirm ?: return false
        if (clockMs() - pending.createdAtMs > VoiceConfig.ACTION_CONFIRMATION_TIMEOUT_MS) {
            pendingHighRiskConfirm = null
            return false
        }
        return !pending.approved
    }

    fun markHighRiskConfirmationFromUtterance(normalizedUtterance: String) {
        val pending = pendingHighRiskConfirm ?: return
        if (clockMs() - pending.createdAtMs > VoiceConfig.ACTION_CONFIRMATION_TIMEOUT_MS) {
            pendingHighRiskConfirm = null
            return
        }
        val clean = normalizedUtterance.lowercase(Locale.ROOT).trim()
        if (CONFIRM_NO_REGEX.containsMatchIn(clean)) {
            pendingHighRiskConfirm = null
            VoiceDiagnostics.logActionEvent("declined", pending.actionName, "user_declined")
        } else if (CONFIRM_YES_REGEX.containsMatchIn(clean)) {
            pending.approved = true
            // Refresh the timestamp from the actual consent so a slow assistant turn can never
            // re-ask permission after the user already said yes.
            pending.createdAtMs = clockMs()
            VoiceDiagnostics.logActionEvent(
                "confirmed",
                pending.actionName,
                "recipient=${pending.recipient}"
            )
        }
    }

    fun isConfirmedForPendingHighRisk(
        actionName: String,
        recipient: String?,
        content: String?
    ): Boolean {
        val pending = pendingHighRiskConfirm ?: return false
        if (clockMs() - pending.createdAtMs > VoiceConfig.ACTION_CONFIRMATION_TIMEOUT_MS) {
            pendingHighRiskConfirm = null
            return false
        }
        if (!pending.approved) return false
        val sameAction = pending.actionName.equals(actionName, ignoreCase = true)
        val normPendingRec = normalizeConfirmField(pending.recipient)
        val normRec = normalizeConfirmField(recipient)
        val sameRec = normRec.isBlank() || normPendingRec.isBlank() ||
            normPendingRec == normRec ||
            (normRec.length >= 3 && normPendingRec.contains(normRec)) ||
            (normPendingRec.length >= 3 && normRec.contains(normPendingRec))
        val normPendingContent = normalizeConfirmField(pending.content)
        val normContent = normalizeConfirmField(content)
        val sameContent = normContent.isBlank() || normPendingContent.isBlank() ||
            normPendingContent == normContent ||
            (normContent.length >= 4 && normPendingContent.contains(normContent)) ||
            (normPendingContent.length >= 4 && normContent.contains(normPendingContent))
        if (sameAction && sameRec && sameContent) {
            pendingHighRiskConfirm = null
            return true
        }
        return false
    }

    private fun normalizeConfirmField(raw: String?): String =
        raw.orEmpty()
            .lowercase(Locale.ROOT)
            .replace(Regex("""[\"'.,!?]+"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()

    suspend fun execute(
        request: ActionExecutionRequest,
        hardwareStateCheck: (() -> Pair<Boolean, String>)? = null,
        block: suspend (ScreenSnapshot?) -> ActionStepResult
    ): ActionExecutionOutcome = executionMutex.withLock {
        cancelledFlag.set(false)
        val risk = request.riskOverride ?: verifier.classifyRisk(request.actionName)
        val maxAttempts = if (request.allowRetryOnPostcheckFail && risk != ActionRiskLevel.HIGH) {
            1 + VoiceConfig.ACTION_MAX_RETRIES
        } else {
            1
        }

        var attempt = 0
        var lastOutcome: ActionExecutionOutcome? = null

        while (attempt < maxAttempts) {
            if (cancelledFlag.get()) {
                return@withLock ActionExecutionOutcome(
                    success = false,
                    status = "CANCELLED",
                    verified = false,
                    message = "Action '${request.actionName}' cancelled by user.",
                    attempts = attempt
                )
            }

            attempt++
            VoiceDiagnostics.logActionEvent(
                "precheck",
                request.actionName,
                "attempt=$attempt/$maxAttempts risk=$risk expectedApp=${request.expectedApp.orEmpty()} target=${request.target.orEmpty()}"
            )

            val pre = verifier.precheck(
                actionName = request.actionName,
                expectedApp = request.expectedApp,
                target = request.target,
                requireTargetInTree = request.requireTargetInTree,
                checkUiStability = request.checkUiStability
            )

            if (pre.status != PrecheckStatus.PASS) {
                VoiceDiagnostics.logActionEvent("precheck", request.actionName, "FAILED status=${pre.status} reason=${pre.reason}")
                if (pre.status == PrecheckStatus.UNSTABLE_UI && attempt < maxAttempts) {
                    continue
                }
                return@withLock ActionExecutionOutcome(
                    success = false,
                    status = pre.status.name,
                    verified = false,
                    message = pre.reason,
                    attempts = attempt,
                    precheckStatus = pre.status,
                    snapshot = pre.snapshot
                )
            }

            // Risk Gate: HIGH risk requires readback confirmation unless already confirmed
            if (risk == ActionRiskLevel.HIGH) {
                val (rec, body) = verifier.extractHighRiskReadbackDetails(
                    snapshot = pre.snapshot,
                    recipientHint = request.highRiskRecipient ?: request.target,
                    contentHint = request.highRiskContent
                )
                val alreadyConfirmed = request.confirmedByUser ||
                    isConfirmedForPendingHighRisk(request.actionName, rec, body)
                if (!alreadyConfirmed) {
                    pendingHighRiskConfirm = PendingHighRiskConfirm(
                        actionName = request.actionName,
                        recipient = rec,
                        content = body,
                        createdAtMs = clockMs()
                    )
                    VoiceDiagnostics.logActionEvent(
                        "precheck",
                        request.actionName,
                        "NEEDS_CONFIRMATION recipient=$rec"
                    )
                    return@withLock ActionExecutionOutcome(
                        success = false,
                        status = "NEEDS_CONFIRMATION",
                        verified = false,
                        requiresConfirmation = true,
                        message = "Confirm first: target='$rec', content='$body'. Read back to user and ask explicit yes/confirm before executing.",
                        attempts = attempt,
                        precheckStatus = PrecheckStatus.PASS,
                        snapshot = pre.snapshot
                    )
                }
            }

            if (cancelledFlag.get()) {
                return@withLock ActionExecutionOutcome(
                    success = false,
                    status = "CANCELLED",
                    verified = false,
                    message = "Action '${request.actionName}' cancelled before execution.",
                    attempts = attempt
                )
            }

            // ACT
            VoiceDiagnostics.logActionEvent("act", request.actionName, "attempt=$attempt executing")
            val stepResult = block(pre.snapshot)
            if (!stepResult.executed) {
                lastOutcome = ActionExecutionOutcome(
                    success = false,
                    status = "ACT_FAILED",
                    verified = false,
                    message = stepResult.message,
                    attempts = attempt,
                    precheckStatus = PrecheckStatus.PASS,
                    snapshot = pre.snapshot,
                    extraData = stepResult.extraData
                )
                VoiceDiagnostics.logActionEvent("act", request.actionName, "failed reason=${stepResult.message}")
                if (risk == ActionRiskLevel.HIGH || attempt >= maxAttempts) {
                    return@withLock lastOutcome
                }
                continue
            }

            if (stepResult.skipPostcheckVerification) {
                VoiceDiagnostics.logActionEvent(
                    "postcheck",
                    request.actionName,
                    "verified=${stepResult.alreadyVerifiedByStep} delegated=true"
                )
                return@withLock ActionExecutionOutcome(
                    success = true,
                    status = if (stepResult.alreadyVerifiedByStep) "VERIFIED" else "EXECUTED",
                    verified = stepResult.alreadyVerifiedByStep,
                    message = stepResult.message,
                    attempts = attempt,
                    snapshot = pre.snapshot,
                    extraData = stepResult.extraData
                )
            }

            // WAIT & POSTCHECK
            val post = verifier.postcheck(
                before = pre.snapshot,
                expectedResult = request.expectedResult,
                hardwareStateCheck = hardwareStateCheck,
                isCancelled = { cancelledFlag.get() }
            )
            if (cancelledFlag.get()) {
                return@withLock ActionExecutionOutcome(
                    success = false,
                    status = "CANCELLED",
                    verified = false,
                    message = "Action '${request.actionName}' cancelled during verification.",
                    attempts = attempt,
                    snapshot = pre.snapshot,
                    extraData = stepResult.extraData
                )
            }
            VoiceDiagnostics.logActionEvent(
                "postcheck",
                request.actionName,
                "verified=${post.verified} reason=${post.reason}"
            )

            if (post.verified) {
                return@withLock ActionExecutionOutcome(
                    success = true,
                    status = "VERIFIED",
                    verified = true,
                    message = stepResult.message.ifBlank { post.reason },
                    attempts = attempt,
                    snapshot = pre.snapshot,
                    extraData = stepResult.extraData
                )
            }

            lastOutcome = ActionExecutionOutcome(
                success = false,
                status = "POSTCHECK_FAILED",
                verified = false,
                message = "${stepResult.message} (Postcheck unverified: ${post.reason})",
                attempts = attempt,
                snapshot = pre.snapshot,
                extraData = stepResult.extraData
            )
        }

        lastOutcome ?: ActionExecutionOutcome(
            success = false,
            status = "FAILED",
            verified = false,
            message = "Action '${request.actionName}' failed after $attempt attempts.",
            attempts = attempt
        )
    }

    companion object {
        private val CONFIRM_YES_REGEX = Regex(
            """(?iu)(?:\b(?:haan|han|ha|yes|yeah|yep|yup|full\s*confirm|confirm|confirmed|accept|accepted|approve|approved|approval|bilkul|sahi\s*hai|bhej\s*do|bhej\s*de|bhejo|bech\s*do|bech\s*de|kar\s*do|kar\s*de|karo|theek\s*hai|thik\s*hai|ok|okay|go\s*ahead|send\s*it|delete\s*it)\b|हां|हाँ|भेज\s*दो|भेज\s*दे|बेच\s*दो|बेच\s*दे|कन्फर्म|कंफर्म|स्वीकार|अप्रूव|ठीक\s*है|कर\s*दो|बिल्कुल)"""
        )
        private val CONFIRM_NO_REGEX = Regex(
            """(?iu)(?:\b(?:nahi|nahin|no|nope|don't|dont|do\s*not|mat\s*bhejo|mat\s*bhej|mat\s*karo|mat\s*kar|cancel|reject|decline|ruko|stop)\b|नहीं|मत\s*भेजो|मत\s*करो|कैंसल|रद्द|रुको)"""
        )
    }
}
