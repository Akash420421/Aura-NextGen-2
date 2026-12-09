package com.example.gemini.data.live

import android.util.Log
import com.example.gemini.domain.model.MessageRole
import com.example.gemini.ui.browser.BrowserSessionManager
import com.example.gemini.ui.browser.FloatingBrowserState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * Coordinates Tier-2 Voice -> `"Browser Control"` Chat handoff:
 * 1. Reuses a single dedicated `"Browser Control"` conversation (unless reset requested).
 * 2. Surfaces the live WebView inside the clean Floating Small Window (or Fullscreen if requested).
 * 3. Streams deduplicated tool/CAPTCHA/confirmation milestones back to Voice via [AuraAgentEventBus].
 */
object BrowserControlOrchestrator {

    private const val TAG = "BrowserControlOrch"
    const val BROWSER_CONTROL_TITLE = "Browser Control"

    @Volatile
    var activeConversationId: String? = null
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile
    private var monitorJob: Job? = null

    suspend fun delegateTask(
        instruction: String,
        windowMode: String = "floating",
        resetSession: Boolean = false
    ): String = withContext(Dispatchers.Main) {
        val vm = ChatContextBridge.viewModel
            ?: return@withContext "Error: App chat is not connected."
        val cleanInstruction = instruction.trim()
        if (cleanInstruction.isBlank()) {
            return@withContext "Error: Browser task instruction cannot be empty."
        }

        val sessionManager = BrowserSessionManager.instance
        val activeTab = sessionManager.getActiveTab()
        val tabId = activeTab?.id ?: "active"
        val tabUrl = activeTab?.url?.takeIf { it.isNotBlank() } ?: "about:blank"
        val tabTitle = activeTab?.title?.takeIf { it.isNotBlank() } ?: "Current Tab"
        val allTabsSummary = sessionManager.tabs.take(5).joinToString("; ") { t ->
            "${t.id.take(8)}: '${t.title.take(30)}' (${t.url.take(60)})"
        }

        applyRequestedWindowMode(windowMode, activeTab?.id)

        val reuseId = if (!resetSession) {
            activeConversationId?.takeIf { id ->
                vm.allConversations.value.any { it.id == id && !it.isArchived }
            }
        } else null

        if (reuseId != null) {
            if (vm.currentConversation.value?.id != reuseId) {
                ChatContextBridge.openChatById(reuseId)
                delay(220L)
            }
        } else {
            ChatContextBridge.isNewChatDraft = false
            AuraAgentEventBus.resetQuestionDedupe()
            vm.startNewChat()
            delay(250L)
            vm.currentConversation.value?.let { conv ->
                activeConversationId = conv.id
                ChatContextBridge.explicitlySelectedChatId = conv.id
                ChatContextBridge.persistConversationMetadata(
                    sessionId = conv.id,
                    title = BROWSER_CONTROL_TITLE,
                    summary = cleanInstruction.take(180)
                )
            }
        }

        val targetConvId = vm.currentConversation.value?.id ?: activeConversationId.orEmpty()
        if (vm.isStreaming.value) {
            return@withContext "Browser Control chat abhi ek step run kar rahi hai. Thoda ruk kar phir bolein ya stop bolein."
        }

        val taskPrompt = buildString {
            append("[BROWSER CONTROL AGENT — ACCURATE BUILT-IN BROWSER WORKFLOW]\n")
            append("Active Tab ID: $tabId | Title: \"$tabTitle\" | URL: $tabUrl\n")
            if (allTabsSummary.isNotBlank()) {
                append("Open Tabs: $allTabsSummary\n")
            }
            append("Window Display Mode Requested: ${windowMode.ifBlank { "floating" }}\n")
            append("Mandatory Rules:\n")
            append("1. Act ONLY inside Aura's built-in browser using `browser_mcp` (`browser_read_page`, `browser_find`, `browser_form_input`, `browser_computer`, `browser_eval_js`, `browser_window`). NEVER open external Chrome and NEVER start Website Discovery.\n")
            append("2. Keep UI visibility synced: use `browser_window(action='open_floating')` or `open_fullscreen` whenever opening/switching tabs or when the user asks to see the page.\n")
            append("3. Form fields, navigation, and clear math CAPTCHAs can be filled directly with DOM verification. PAUSE and ask the user explicitly before clicking Final Form Submit, Payment, Password Change, or uncertain Exam MCQs.\n\n")
            append("User Instruction: $cleanInstruction")
        }

        val initialMsgCount = vm.messages.value.size
        vm.sendMessage(taskPrompt)
        startMonitoring(vm, targetConvId, initialMsgCount)

        // Wait briefly in case a fast single-step lookup/fill completes within 3.5s
        val waitStart = System.currentTimeMillis()
        while (System.currentTimeMillis() - waitStart < 3_500L) {
            val msgs = vm.messages.value
            val lastMsg = msgs.lastOrNull()
            if (msgs.size > initialMsgCount &&
                lastMsg?.role == MessageRole.ASSISTANT &&
                lastMsg.content.isNotBlank() &&
                !vm.isStreaming.value
            ) {
                return@withContext lastMsg.content
            }
            delay(200L)
        }

        return@withContext "Browser Control chat ko task de diya hai aur ${windowMode.lowercase(Locale.ROOT)} browser window open hai. Main live progress, CAPTCHA, aur results voice mein batata rahunga."
    }

    fun stop(): String {
        monitorJob?.cancel()
        monitorJob = null
        val vm = ChatContextBridge.viewModel
        vm?.stopStreaming()
        return "Browser Control task rok diya hai."
    }

    private fun applyRequestedWindowMode(windowMode: String, activeTabId: String?) {
        when (windowMode.trim().lowercase(Locale.ROOT)) {
            "fullscreen", "full_screen", "full" -> {
                FloatingBrowserState.onEnteredFullScreenBrowser()
                ChatContextBridge.requestViewMode("BROWSER")
            }
            "background", "hidden" -> Unit
            else -> {
                if (ChatContextBridge.currentViewMode.equals("BROWSER", ignoreCase = true)) {
                    ChatContextBridge.requestViewMode("CHAT")
                }
                FloatingBrowserState.openFloating(tabId = activeTabId, autoOpenedByAgent = false)
            }
        }
    }

    private fun startMonitoring(
        vm: com.example.gemini.ui.chat.ChatViewModel,
        targetConvId: String,
        baselineMsgCount: Int
    ) {
        monitorJob?.cancel()
        monitorJob = scope.launch {
            val tracker = BrowserControlMonitorState(baselineMessageCount = baselineMsgCount)
            val deadline = System.currentTimeMillis() + 10 * 60_000L
            while (isActive && System.currentTimeMillis() < deadline) {
                delay(400L)
                val snapshot = withContext(Dispatchers.Main) {
                    val curConvId = vm.currentConversation.value?.id
                    if (targetConvId.isNotBlank() && curConvId != targetConvId) {
                        null
                    } else {
                        vm.messages.value.toList() to vm.isStreaming.value
                    }
                } ?: break

                val (msgs, streaming) = snapshot
                val events = tracker.evaluate(msgs, streaming, System.currentTimeMillis())
                for (ev in events) {
                    when (ev) {
                        is BrowserControlMonitorState.MilestoneUpdate.ToolProgress -> {
                            AuraAgentEventBus.emit(
                                AuraAgentEvent.StepMilestone(
                                    conversationId = targetConvId,
                                    summary = ev.summary
                                )
                            )
                        }
                        is BrowserControlMonitorState.MilestoneUpdate.QuestionPending -> {
                            AuraAgentEventBus.emit(
                                AuraAgentEvent.QuestionAsked(
                                    conversationId = targetConvId,
                                    questionKey = ev.questionKey,
                                    promptSummary = ev.promptSummary,
                                    options = ev.options
                                )
                            )
                        }
                        is BrowserControlMonitorState.MilestoneUpdate.BlockerError -> {
                            AuraAgentEventBus.emit(
                                AuraAgentEvent.RealError(
                                    conversationId = targetConvId,
                                    errorTitle = ev.toolName,
                                    errorMessage = ev.errorMessage
                                )
                            )
                        }
                        is BrowserControlMonitorState.MilestoneUpdate.Completed -> {
                            // ChatCompletionMonitor handles full completion readout; stop milestone polling cleanly.
                            Log.d(TAG, "Browser Control turn completed cleanly (${ev.messageId})")
                            return@launch
                        }
                    }
                }
            }
        }
    }
}
