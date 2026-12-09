package com.example.gemini.data.live

import com.example.gemini.domain.model.ChatMessage
import com.example.gemini.domain.model.MessageRole
import com.example.gemini.domain.model.ToolCall
import com.example.gemini.domain.model.ToolType
import java.util.Locale

/**
 * Pure JVM-testable tracker that turns streaming `"Browser Control"` chat updates into
 * deduplicated, rate-limited voice milestones, pending CAPTCHA/submit questions, and errors.
 */
class BrowserControlMonitorState(
    private val baselineMessageCount: Int,
    private val minMilestoneIntervalMs: Long = 3_500L
) {
    sealed class MilestoneUpdate {
        data class ToolProgress(val toolName: String, val summary: String) : MilestoneUpdate()
        data class QuestionPending(
            val questionKey: String,
            val promptSummary: String,
            val options: List<String>
        ) : MilestoneUpdate()
        data class BlockerError(val toolName: String, val errorMessage: String) : MilestoneUpdate()
        data class Completed(val messageId: String, val finalSummary: String) : MilestoneUpdate()
    }

    private val seenQuestionKeys = mutableSetOf<String>()
    private val seenErrorIds = mutableSetOf<String>()
    private val seenToolSignatures = mutableSetOf<String>()
    private val completedMessageIds = mutableSetOf<String>()
    private var lastToolEmitAtMs: Long = 0L

    fun evaluate(
        messages: List<ChatMessage>,
        isStreaming: Boolean,
        nowMs: Long
    ): List<MilestoneUpdate> {
        if (messages.size <= baselineMessageCount) return emptyList()
        val recentSlice = messages.subList(baselineMessageCount.coerceAtLeast(0), messages.size)
        val latestAssistant = recentSlice.lastOrNull { it.role == MessageRole.ASSISTANT } ?: return emptyList()

        val updates = mutableListOf<MilestoneUpdate>()

        val pendingTool = latestAssistant.toolCalls.lastOrNull { tc ->
            tc.questionnaire != null && (
                tc.status.contains("WAITING", ignoreCase = true) ||
                    tc.status.contains("PENDING", ignoreCase = true) ||
                    tc.status.contains("AWAITING", ignoreCase = true) ||
                    tc.status.contains("CONFIRM", ignoreCase = true) ||
                    tc.status.equals("RUNNING", ignoreCase = true)
                )
        }
        val qn = pendingTool?.questionnaire
        if (pendingTool != null && qn != null) {
            val qKey = "${latestAssistant.id}:${pendingTool.id}:${qn.title}"
            if (seenQuestionKeys.add(qKey)) {
                val firstPrompt = qn.questions.firstOrNull()?.prompt?.ifBlank { qn.title } ?: qn.title
                val opts = qn.questions.firstOrNull()?.options?.map { it.label }.orEmpty()
                updates += MilestoneUpdate.QuestionPending(
                    questionKey = qKey,
                    promptSummary = firstPrompt.take(240),
                    options = opts
                )
            }
        }

        val failedTool = latestAssistant.toolCalls.lastOrNull { tc ->
            (tc.status.equals("ERROR", ignoreCase = true) || tc.status.equals("FAILED", ignoreCase = true)) &&
                tc.output.isNotBlank() &&
                !tc.output.contains("Stopped", ignoreCase = true) &&
                !tc.output.contains("cancel", ignoreCase = true)
        }
        if (failedTool != null && seenErrorIds.add("${latestAssistant.id}:${failedTool.id}")) {
            updates += MilestoneUpdate.BlockerError(
                toolName = failedTool.name,
                errorMessage = failedTool.output.take(300)
            )
        }

        val browserTool = latestAssistant.toolCalls.lastOrNull { isBrowserRelatedTool(it) }
        if (browserTool != null && isStreaming) {
            val sig = "${latestAssistant.id}:${browserTool.id}:${browserTool.status}"
            if (sig !in seenToolSignatures && (nowMs - lastToolEmitAtMs >= minMilestoneIntervalMs)) {
                seenToolSignatures.add(sig)
                lastToolEmitAtMs = nowMs
                updates += MilestoneUpdate.ToolProgress(
                    toolName = browserTool.name,
                    summary = describeToolStep(browserTool)
                )
            }
        }

        if (!isStreaming &&
            latestAssistant.content.isNotBlank() &&
            completedMessageIds.add(latestAssistant.id)
        ) {
            updates += MilestoneUpdate.Completed(
                messageId = latestAssistant.id,
                finalSummary = latestAssistant.content.trim().take(400)
            )
        }

        return updates
    }

    private fun isBrowserRelatedTool(tc: ToolCall): Boolean {
        val nameLower = tc.name.lowercase(Locale.ROOT)
        val cmdLower = tc.command.lowercase(Locale.ROOT)
        return nameLower.startsWith("browser_") ||
            (tc.toolType == ToolType.BASH && cmdLower.contains("browser_"))
    }

    private fun describeToolStep(tc: ToolCall): String {
        val n = tc.name.lowercase(Locale.ROOT)
        val c = tc.command.lowercase(Locale.ROOT)
        val done = !tc.status.equals("RUNNING", ignoreCase = true)
        return when {
            n.contains("open_url") || c.contains("browser_open_url") ->
                if (done) "Browser page load ho gaya hai" else "Browser mein website open kar raha hoon"
            n.contains("form_input") || c.contains("browser_form_input") || c.contains("\"type\"") ->
                if (done) "Form fields bhar diye hain" else "Page par form details fill kar raha hoon"
            n.contains("read_page") || n.contains("find") || c.contains("browser_read_page") || c.contains("browser_find") ->
                if (done) "Page ke elements read kar liye hain" else "Page inspect karke inputs aur buttons dhoondh raha hoon"
            n.contains("window") || c.contains("browser_window") ->
                "Browser window screen par update kar raha hoon"
            n.contains("computer") || n.contains("eval_js") || c.contains("browser_computer") ->
                if (done) "Browser step complete ho gaya" else "Browser par action run aur verify kar raha hoon"
            else -> if (done) "${tc.name} step complete hua" else "${tc.name} run ho raha hai"
        }
    }
}
