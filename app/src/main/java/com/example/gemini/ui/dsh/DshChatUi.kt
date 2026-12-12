package com.example.gemini.ui.dsh

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.EditNote
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.PanTool
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material.icons.outlined.Checklist
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.DataUsage
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Lightbulb
import androidx.compose.material.icons.outlined.OpenInBrowser
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.gemini.data.agent.dsh.DshApprovals
import com.example.gemini.data.agent.dsh.DshChatBackend
import com.example.gemini.data.agent.dsh.DshPending
import com.example.gemini.data.agent.dsh.DshPreferences
import com.example.gemini.data.agent.dsh.DshState
import com.example.gemini.data.agent.dsh.DshTranscript
import com.example.gemini.data.agent.opencode.str
import com.example.gemini.domain.model.AgentKind
import com.example.gemini.domain.model.AiModel
import com.example.gemini.domain.model.ChatMessage
import com.example.gemini.ui.agents.AgentSheetHeader
import com.example.gemini.ui.agents.ApprovalChoice
import com.example.gemini.ui.agents.ApprovalItem
import com.example.gemini.ui.claude.ControlChip
import com.example.gemini.ui.components.DshAccent
import kotlinx.coroutines.launch

/**
 * dsh's approval requests as approval-panel items: allow once, or deny with an optional note dsh gets right away.
 * (Rare on Android: dsh runs with full access there, see Settings → DeepSeek Harness → Permissions.)
 */
fun dshApprovalItems(pending: List<DshPending>, backend: DshChatBackend, messages: List<ChatMessage>): List<ApprovalItem> =
    pending.map { p ->
        // dsh's plan review: the plan as markdown, approve or keep planning (with a note for the model)
        p.planReview?.let { review ->
            return@map ApprovalItem(
                key = p.key,
                agent = AgentKind.DSH,
                icon = Icons.Outlined.Lightbulb,
                title = "Review the plan",
                subtitle = review.str("question"),
                markdown = review.str("detail"),
                primary = ApprovalChoice("Approve") { backend.approve(p.key) },
                denyLabel = "Keep planning",
                denyPlaceholder = "What should change in the plan?",
                onDeny = { backend.deny(p.key, it) }
            )
        }
        val tool = p.callId?.let { DshTranscript.safeId(it) }?.let { id ->
            messages.asReversed().firstNotNullOfOrNull { m -> m.toolCalls.firstOrNull { it.id == id } }
        }
        val name = p.toolName.ifBlank { tool?.name.orEmpty() }
        val (icon, title) = dshApprovalTitle(name)
        val shell = name == "bash" || name == "pwsh"
        ApprovalItem(
            key = p.key,
            agent = AgentKind.DSH,
            icon = icon,
            title = title,
            subtitle = name.takeIf { it.isNotBlank() }?.let { if (it.startsWith("mcp__")) it.removePrefix("mcp__").replace("__", " · ") else it },
            target = tool?.filePath,
            preview = when {
                shell -> tool?.command?.takeIf { it.isNotBlank() }?.let { "$ $it" }
                tool?.toolType == com.example.gemini.domain.model.ToolType.EDIT_FILE -> tool.output.takeIf { it.isNotBlank() }?.lines()?.take(40)?.joinToString("\n")
                else -> tool?.command?.takeIf { it.isNotBlank() && it != tool.filePath }
            },
            // (the reason is AntiGem's own approval mode: the chip shows it)
            reason = p.reason?.takeIf { !it.startsWith("Ask first") && !it.startsWith("Auto-accept edits") },
            primary = ApprovalChoice("Allow once") { backend.approve(p.key) },
            always = if (name.isBlank()) emptyList() else listOf(ApprovalChoice("Always allow ${dshToolLabel(name)} in this chat", "It asks again in other chats.") { backend.allowAlways(p.key) }),
            denyPlaceholder = "Tell DeepSeek Harness what to do instead",
            onDeny = { backend.deny(p.key, it) }
        )
    }

/** Icon and title of an approval for dsh's tool [name]. */
private fun dshApprovalTitle(name: String): Pair<androidx.compose.ui.graphics.vector.ImageVector, String> = when {
    name == "bash" || name == "pwsh" || name.startsWith("terminal_") || name == "job_kill" -> Icons.Outlined.Terminal to "Run a command?"
    name == "write" -> Icons.Outlined.EditNote to "Create a file?"
    name == "edit" || name == "apply_patch" || name == "str_replace_editor" -> Icons.Outlined.EditNote to "Change a file?"
    name == "web_fetch" -> Icons.Outlined.Language to "Fetch a web page?"
    name == "web_search" -> Icons.Outlined.Language to "Search the web?"
    name.startsWith("mcp__") -> Icons.Outlined.Hub to "Use an MCP tool"
    name.isBlank() -> Icons.Outlined.Shield to "Allow this?"
    else -> Icons.Outlined.Shield to "Allow ${name}?"
}

/** A tool as "Always allow …" names it ("commands", an MCP tool as server · tool). */
private fun dshToolLabel(name: String): String = when {
    name.startsWith("mcp__") -> name.removePrefix("mcp__").replace("__", " · ")
    else -> name
}

fun dshApprovalLabel(mode: String): String = when (mode) {
    DshApprovals.FULL -> "Full access"
    DshApprovals.EDITS -> "Auto-accept edits"
    else -> "Ask first"
}

fun dshApprovalDescription(mode: String): String = when (mode) {
    DshApprovals.FULL -> "Runs everything without asking. Android has no sandbox for it: it can change any file the app can reach."
    DshApprovals.EDITS -> "File changes run without asking. Commands, web access and MCP tools ask first."
    else -> "Asks before commands, file changes, web access and MCP tools. Reading and searching files run."
}

fun dshApprovalIcon(mode: String): androidx.compose.ui.graphics.vector.ImageVector = when (mode) {
    DshApprovals.FULL -> Icons.Outlined.WarningAmber
    DshApprovals.EDITS -> Icons.Outlined.EditNote
    else -> Icons.Outlined.PanTool
}

@Composable
fun dshApprovalColor(mode: String): Color = when (mode) {
    DshApprovals.FULL -> com.example.gemini.theme.AppColors.danger
    DshApprovals.EDITS -> com.example.gemini.theme.AppColors.success
    else -> DshAccent
}

/** A reasoning effort as the chips and sheets name it. */
fun dshEffortLabel(effort: String): String = when (effort) {
    "" -> "Default"
    "off" -> "Off"
    "xhigh" -> "Extra high"
    else -> effort.replaceFirstChar { it.uppercase() }
}

/** "42K / 1M" */
private fun tokens(n: Long) = DshChatBackend.tokenLabel(n)

/**
 * dsh chat controls above the input: plan mode, reasoning effort, the context meter, the to-do list, browser access
 * and the prompt list.
 */
@Composable
fun DshControlsStrip(backend: DshChatBackend) {
    val efforts by backend.efforts.collectAsState()
    val effort by backend.effort.collectAsState()
    val plan by backend.planMode.collectAsState()
    val approvalMode by backend.approvalMode.collectAsState()
    val todos by backend.todos.collectAsState()
    val context by backend.contextInfo.collectAsState()
    val restartPending by backend.settings.restartPending.collectAsState()
    var modeSheet by remember { mutableStateOf(false) }
    var approvalsSheet by remember { mutableStateOf(false) }
    var effortSheet by remember { mutableStateOf(false) }
    var contextSheet by remember { mutableStateOf(false) }
    var todoSheet by remember { mutableStateOf(false) }
    var browserDialog by remember { mutableStateOf(false) }
    // 4dp like the other agents' rows: the input area keeps its height when switching agents
    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp)) {
        if (restartPending) {
            Row(Modifier.fillMaxWidth().padding(bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.Info, null, tint = DshAccent, modifier = Modifier.size(12.dp))
                Spacer(Modifier.width(6.dp))
                Text("New settings apply when DeepSeek Harness restarts (once no reply is running).", fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f), maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            // Code / Plan: a picker, so the chip always says which one is on
            ControlChip(
                text = if (plan) "Plan" else "Code",
                icon = if (plan) Icons.Outlined.Lightbulb else Icons.Outlined.Code,
                color = if (plan) com.example.gemini.theme.AppColors.accentTeal else DshAccent,
                highlighted = plan,
                onClick = { modeSheet = true }
            )
            ControlChip(
                text = dshApprovalLabel(approvalMode),
                icon = dshApprovalIcon(approvalMode),
                color = if (approvalMode == DshApprovals.FULL) dshApprovalColor(approvalMode) else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f),
                highlighted = approvalMode == DshApprovals.FULL,
                onClick = { approvalsSheet = true }
            )
            if (efforts.isNotEmpty()) ControlChip(
                text = "Reasoning: ${dshEffortLabel(effort)}",
                icon = Icons.Outlined.Psychology,
                color = DshAccent,
                highlighted = effort == "high" || effort == "xhigh" || effort == "max",
                onClick = { effortSheet = true }
            )
            val used = context.tokens
            val window = context.window
            if (used > 0 || window > 0) {
                val share = if (window > 0 && used > 0) (used * 100 / window).toInt() else -1
                ControlChip(
                    text = when {
                        share >= 0 -> "Context ${share}%"
                        used > 0 -> "Context ${tokens(used)}"
                        else -> "Context"
                    },
                    icon = Icons.Outlined.DataUsage,
                    color = if (share >= 80) com.example.gemini.theme.AppColors.warning else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f),
                    highlighted = share >= 80,
                    onClick = { contextSheet = true }
                )
            }
            if (todos.isNotEmpty()) {
                val done = todos.count { it.second == "completed" }
                ControlChip(
                    text = "To-dos $done/${todos.size}",
                    icon = Icons.Outlined.Checklist,
                    color = if (done == todos.size) com.example.gemini.theme.AppColors.success else DshAccent,
                    onClick = { todoSheet = true }
                )
            }
            ControlChip(
                text = "Browser",
                icon = Icons.Outlined.Language,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f),
                onClick = { browserDialog = true }
            )
            com.example.gemini.ui.chat.PromptsChip()
        }
    }
    if (effortSheet) {
        com.example.gemini.ui.claude.ClaudePickerSheet("Reasoning", "How long the model thinks before it answers", { effortSheet = false }, agent = AgentKind.DSH) {
            (listOf("") + efforts).forEach { e ->
                com.example.gemini.ui.claude.PickerOption(
                    title = dshEffortLabel(e),
                    description = when (e) {
                        "" -> "The model's own default"
                        "off", "minimal", "low" -> "Fast answers for simple tasks"
                        "medium" -> "Balanced: the usual choice"
                        "high" -> "Thinks longer on hard problems (more tokens)"
                        else -> "Longest thinking: uses the most tokens"
                    },
                    color = DshAccent,
                    selected = e == effort,
                    icon = Icons.Outlined.Psychology,
                    onClick = { backend.selectEffort(e); effortSheet = false }
                )
            }
            SheetNote("Applies to the chat's next message.")
        }
    }
    if (contextSheet) {
        val streaming by backend.isStreaming.collectAsState()
        DshContextDialog(context, canCompact = !streaming, onCompact = { backend.compact() }) { contextSheet = false }
    }
    if (modeSheet) {
        com.example.gemini.ui.claude.ClaudePickerSheet("Mode", "How DeepSeek Harness works on this chat", { modeSheet = false }, agent = AgentKind.DSH) {
            com.example.gemini.ui.claude.PickerOption(
                title = "Code", description = "Makes changes: edits files and runs commands.", color = DshAccent, selected = !plan,
                icon = Icons.Outlined.Code, onClick = { if (plan) backend.setPlanMode(false); modeSheet = false }
            )
            com.example.gemini.ui.claude.PickerOption(
                title = "Plan", description = "Looks around and writes a plan for you to approve. Changes nothing until you approve it.", color = com.example.gemini.theme.AppColors.accentTeal,
                selected = plan, icon = Icons.Outlined.Lightbulb, onClick = { if (!plan) backend.setPlanMode(true); modeSheet = false }
            )
            SheetNote("Switching applies from the model's next step. You can also type /plan with a task.")
        }
    }
    if (approvalsSheet) {
        com.example.gemini.ui.claude.ClaudePickerSheet("Approvals", "What DeepSeek Harness asks before doing", { approvalsSheet = false }, agent = AgentKind.DSH) {
            DshApprovals.MODES.forEach { m ->
                com.example.gemini.ui.claude.PickerOption(
                    title = dshApprovalLabel(m), description = dshApprovalDescription(m), color = dshApprovalColor(m),
                    selected = m == approvalMode, icon = dshApprovalIcon(m),
                    onClick = { backend.setApprovalMode(m); approvalsSheet = false }
                )
            }
            SheetNote("Applies to this chat right away, also to a reply that is running. New chats start with the one picked last.")
        }
    }
    if (todoSheet) {
        com.example.gemini.ui.claude.ClaudePickerSheet("To-dos", "The list the agent keeps while it works", { todoSheet = false }, agent = AgentKind.DSH) {
            todos.forEach { (text, status) ->
                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp, horizontal = 4.dp), verticalAlignment = Alignment.Top) {
                    Text(when (status) { "completed" -> "☑"; "in_progress" -> "◐"; else -> "☐" }, fontSize = 15.sp, color = DshAccent)
                    Spacer(Modifier.width(8.dp))
                    Text(text, fontSize = 13.5.sp, lineHeight = 18.sp,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (status == "completed") 0.55f else 0.9f))
                }
            }
        }
    }
    if (browserDialog) {
        DshBrowserDialog(backend, backend.currentConversation.value?.id) { browserDialog = false }
    }
}

/**
 * The dsh chat's context window (the context chip), like the other agents' dialog: tokens of the model's last request
 * against its window, what they were, and "Compact now" (after a confirmation: an accidental tap would summarize the
 * chat).
 */
@Composable
fun DshContextDialog(info: DshTranscript.ContextInfo, canCompact: Boolean, onCompact: () -> Unit, onDismiss: () -> Unit) {
    var confirm by remember { mutableStateOf(false) }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("Compact this chat?", fontWeight = FontWeight.Bold) },
            text = { Text("DeepSeek Harness summarizes the conversation so far and continues from the summary. The earlier messages stay on screen.", fontSize = 13.sp) },
            confirmButton = { TextButton(onClick = { onDismiss(); onCompact() }) { Text("Compact") } },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } }
        )
        return
    }
    val muted = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Context window", fontWeight = FontWeight.Bold) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                val used = info.tokens
                if (used <= 0) {
                    Text(if (info.compacted) "The chat was compacted: its size shows after the next reply." else "Context usage shows once this chat has started (send a message first).", fontSize = 13.sp)
                } else {
                    if (info.window > 0) {
                        val fraction = used.toDouble() / info.window
                        Text("${tokens(used)} of ${tokens(info.window)} tokens used (${(fraction * 100).toInt()}%)", fontSize = 13.sp)
                        com.example.gemini.ui.claude.UsageBar("Used", fraction, null)
                    } else Text("${tokens(used)} tokens", fontSize = 13.sp)
                    HorizontalDivider(Modifier.padding(vertical = 4.dp))
                    listOf("New input" to info.input, "Read from the prompt cache" to info.cacheRead,
                        "Written to the prompt cache" to info.cacheWrite, "Reply" to info.output)
                        .filter { it.second > 0 }
                        .forEach { (name, n) ->
                            Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}, horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(name, fontSize = 12.5.sp)
                                Text(tokens(n), fontSize = 12.5.sp, color = muted)
                            }
                        }
                    Text("From the model's last request.", fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f))
                    Text("Send /compact to summarize the conversation and free space.", fontSize = 11.5.sp,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f), modifier = Modifier.padding(top = 4.dp))
                }
            }
        },
        confirmButton = { if (canCompact && info.tokens > 0) TextButton(onClick = { confirm = true }) { Text("Compact now") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Close") } }
    )
}

@Composable
private fun SheetNote(text: String) {
    Row(Modifier.padding(top = 4.dp, start = 4.dp, end = 4.dp), verticalAlignment = Alignment.Top) {
        Icon(Icons.Outlined.Info, null, tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f), modifier = Modifier.size(15.dp))
        Spacer(Modifier.width(6.dp))
        Text(text, fontSize = 11.5.sp, lineHeight = 15.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f))
    }
}

/**
 * Browser access: dsh's own web UI (the same chats, the same process), opened on this chat through dsh's login link.
 * Off → offer to turn it on; just turned on while a reply runs → offer the restart (it stops the reply).
 */
@Composable
fun DshBrowserDialog(backend: DshChatBackend, sessionId: String?, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var loading by remember { mutableStateOf(true) }
    var link by remember { mutableStateOf<com.example.gemini.data.agent.dsh.DshWebLink?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    // a chat that exists only in the app yet has nothing to open
    val chat = sessionId?.takeIf { id -> backend.conversations.value.any { it.id == id } }
    suspend fun load() {
        loading = true
        error = null
        backend.client.webLink(chat)
            .onSuccess { link = it; if (!it.success && it.web_enabled && !it.restart_required) error = it.error }
            .onFailure { error = it.message }
        loading = false
    }
    LaunchedEffect(Unit) { load() }
    val remote = com.example.gemini.data.preferences.AuthPreferences.currentRemoteMode
    val dshRunning = backend.status.collectAsState().value?.running == true
    val l = link
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Outlined.Language, null, tint = DshAccent) },
        title = { Text("Open in a browser", fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when {
                    // (the button below shows the progress: one spinner only)
                    loading -> Text(if (dshRunning) "Asking DeepSeek Harness for the link… (it starts if it is not running)" else "Starting DeepSeek Harness for its web page (15–30 seconds)…",
                        fontSize = 13.sp, lineHeight = 18.sp)
                    l != null && !l.web_enabled -> Text(
                        "Browser access is off. Turned on, DeepSeek Harness also serves its own web page on this device: the same chats, behind its own login.",
                        fontSize = 13.sp, lineHeight = 18.sp
                    )
                    l != null && l.restart_required -> Text(
                        "DeepSeek Harness has to restart to turn on browser access. It does so by itself once no reply is running; restarting now stops the running reply.",
                        fontSize = 13.sp, lineHeight = 18.sp
                    )
                    l != null && l.success -> {
                        Text(if (chat != null) "dsh's web page opens on this chat. The link signs the browser in (keep it to yourself)." else
                            "dsh's web page opens on its chat list. The link signs the browser in (keep it to yourself).", fontSize = 13.sp, lineHeight = 18.sp)
                        if (remote) Text("The server runs on another machine: the link works in a browser on that machine.", fontSize = 12.sp,
                            color = com.example.gemini.theme.AppColors.warning)
                    }
                }
                error?.let { Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            // while something runs the button says what (the old action stays hidden until it is done)
            val progress = when {
                busy && l != null && !l.web_enabled -> "Turning on…"
                busy -> "Restarting…"
                loading -> "Opening…"
                else -> null
            }
            when {
                progress != null -> Button(onClick = {}, enabled = false) {
                    CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
                    Spacer(Modifier.width(8.dp))
                    Text(progress)
                }
                l != null && !l.web_enabled -> Button(
                    onClick = {
                        busy = true
                        backend.settings.setWeb(true) { err ->
                            busy = false
                            if (err != null) error = err else scope.launch { load() }
                        }
                    },
                    enabled = !busy,
                    colors = ButtonDefaults.buttonColors(containerColor = DshAccent, contentColor = Color.White)
                ) { Text("Turn on") }
                l != null && l.restart_required -> Button(
                    onClick = {
                        busy = true
                        backend.restartServer { err ->
                            busy = false
                            if (err != null) error = err else scope.launch { load() }
                        }
                    },
                    enabled = !busy,
                    colors = ButtonDefaults.buttonColors(containerColor = DshAccent, contentColor = Color.White)
                ) { Text("Restart now") }
                l != null && l.success && l.url.isNotBlank() -> Column(horizontalAlignment = Alignment.End) {
                    Button(
                        onClick = {
                            com.example.gemini.ui.browser.BrowserSessionManager.instance.openUrl(l.url, newTab = true)
                            com.example.gemini.ui.chat.ChatViewModelHolder.peek()?.requestViewMode("BROWSER")
                            onDismiss()
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = DshAccent, contentColor = Color.White)
                    ) {
                        Icon(Icons.Outlined.OpenInBrowser, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("In the app's browser")
                    }
                    TextButton(onClick = {
                        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(l.url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                        onDismiss()
                    }) { Text("In your browser") }
                    TextButton(onClick = {
                        (context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)
                            ?.setPrimaryClip(ClipData.newPlainText("DeepSeek Harness", l.url))
                        com.example.gemini.ui.components.AppToastHelper.showToast("Link copied", com.example.gemini.ui.components.ChatToastType.SUCCESS)
                        onDismiss()
                    }) {
                        Icon(Icons.Outlined.ContentCopy, null, Modifier.size(15.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Copy the link")
                    }
                }
                else -> TextButton(onClick = { scope.launch { load() } }, enabled = !loading) { Text("Try again") }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Close") } }
    )
}

/** dsh's model picker: every model of every provider it has a key for, by provider. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DshModelSheet(backend: DshChatBackend, onOpenSettings: () -> Unit, onDismiss: () -> Unit) {
    val models by backend.availableModels.collectAsState()
    val selected by backend.selectedModelId.collectAsState()
    val refreshing by backend.isRefreshingModels.collectAsState()
    val error by backend.modelsError.collectAsState()
    val live by backend.models.collectAsState()
    var query by remember { mutableStateOf("") }
    // the provider chip last picked ("" = All); a provider that is gone shows All
    var filter by remember { mutableStateOf(backend.prefs.pickerProvider()) }
    // the list comes from the running dsh: read it (starting dsh) when the picker opens without it
    LaunchedEffect(Unit) { if (live.isEmpty()) backend.refreshModels() }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.background,
        tonalElevation = 0.dp,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp).padding(bottom = 16.dp).navigationBarsPadding()) {
            AgentSheetHeader(
                AgentKind.DSH,
                title = "Select model",
                detail = if (models.isNotEmpty()) "${models.size} models" else null,
                refreshing = refreshing,
                onRefresh = { backend.refreshModels() }
            )
            val byProvider = remember(models) { models.groupBy { DshPreferences.providerOf(it.id) } }
            val chips = if (byProvider.size < 2) emptyList() else {
                listOf(com.example.gemini.ui.models.ProviderChip("", "All", models.size)) +
                    byProvider.map { (id, list) -> com.example.gemini.ui.models.ProviderChip(id, list.first().baseName.ifBlank { id }, list.size, list.any { it.id == selected }) }
            }
            val shownProvider = filter.takeIf { f -> chips.any { it.key == f } }.orEmpty()
            val shown = remember(models, query, shownProvider) {
                byProvider.filterKeys { shownProvider.isEmpty() || it == shownProvider }
                    .mapValues { (_, list) ->
                        list.filter { m -> query.isBlank() || m.displayName.contains(query, true) || m.id.contains(query, true) || m.description.contains(query, true) }
                    }.filterValues { it.isNotEmpty() }
            }
            Spacer(Modifier.height(10.dp))
            if (models.size > 8) {
                OutlinedTextField(
                    value = query, onValueChange = { query = it }, singleLine = true,
                    leadingIcon = { Icon(Icons.Outlined.Search, null) }, placeholder = { Text("Search models") },
                    shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(8.dp))
            }
            if (chips.isNotEmpty()) {
                com.example.gemini.ui.models.ProviderFilterRow(chips, shownProvider, DshAccent) {
                    filter = it
                    backend.prefs.setPickerProvider(it)
                }
                Spacer(Modifier.height(8.dp))
            }
            if (live.isEmpty() && refreshing) Text("Starting DeepSeek Harness to list its models…", fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f), modifier = Modifier.padding(vertical = 4.dp))
            error?.let { Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.error, maxLines = 4, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(vertical = 6.dp)) }
            if (models.isEmpty() && !refreshing) Text(
                "No models yet: add a provider's key (or your own endpoint) in Settings → DeepSeek Harness → Providers.",
                fontSize = 13.sp, modifier = Modifier.padding(vertical = 8.dp)
            )
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 520.dp)) {
                shown.forEach { (provider, list) ->
                    if (shown.size > 1 || chips.isEmpty()) item(key = "provider:$provider") {
                        Text(
                            "${list.first().baseName.ifBlank { provider }} · ${list.size}",
                            fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = DshAccent,
                            modifier = Modifier.padding(top = 12.dp, bottom = 4.dp, start = 4.dp)
                        )
                    }
                    items(list, key = { it.id }) { m -> DshModelRow(m, m.id == selected) { backend.selectModel(m.id); onDismiss() } }
                }
            }
            Spacer(Modifier.height(6.dp))
            TextButton(onClick = { onDismiss(); onOpenSettings() }) {
                Icon(Icons.Outlined.Settings, null, Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text("Providers and keys")
            }
        }
    }
}

@Composable
private fun DshModelRow(m: AiModel, isOn: Boolean, onPick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = if (isOn) DshAccent.copy(alpha = 0.1f) else MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, if (isOn) DshAccent.copy(alpha = 0.6f) else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)),
        modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp).clip(RoundedCornerShape(14.dp)).selectable(selected = isOn, role = Role.RadioButton, onClick = onPick)
    ) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(m.displayName, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    listOf(DshPreferences.modelOf(m.id).takeIf { it != m.displayName }, m.description.ifBlank { null }).filterNotNull().joinToString(" · "),
                    fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f), maxLines = 2, overflow = TextOverflow.Ellipsis
                )
            }
            if (m.supportsImages == true) Icon(Icons.Outlined.Image, "Reads images", tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f), modifier = Modifier.size(16.dp))
            if (m.supportsThinking) {
                Spacer(Modifier.width(4.dp))
                Icon(Icons.Outlined.Psychology, "Reasoning", tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f), modifier = Modifier.size(16.dp))
            }
            if (isOn) {
                Spacer(Modifier.width(6.dp))
                Icon(Icons.Outlined.Check, null, tint = DshAccent, modifier = Modifier.size(20.dp))
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------------------------------
// ChatScreen's content lambdas already hold as many values as the JVM allows (255): one more captured local there
// breaks the app at runtime. So ChatScreen reaches DeepSeek Harness through these, which read the app's one
// ChatViewModel (or app-wide state) and capture nothing.

/** What ChatScreen asks of the settings dialog for dsh (the page to open on). */
object DshScreen {
    /** The DeepSeek Harness page Settings opens on next (null: its page list). */
    var settingsPage by mutableStateOf<DshSettingsPage?>(null)
}

/** Opens Settings → DeepSeek Harness ([page]: one of its pages). */
fun openDshSettings(page: DshSettingsPage? = null) {
    DshScreen.settingsPage = page
    com.example.gemini.ui.chat.ChatViewModelHolder.peek()?.requestSettingsSection(
        (if (page != null) com.example.gemini.ui.settings.SettingsSection.DSH_PAGE else com.example.gemini.ui.settings.SettingsSection.DSH).name
    )
}

/** The chat on screen is a DeepSeek Harness chat. */
@Composable
fun isDshChatOnScreen(): Boolean =
    com.example.gemini.ui.chat.ChatViewModelHolder.peek()?.activeAgent?.collectAsState()?.value == AgentKind.DSH

/** The same, outside composition (a click or send handler). */
fun dshChatOnScreenNow(): Boolean =
    com.example.gemini.ui.chat.ChatViewModelHolder.peek()?.currentConversation?.value?.agent == AgentKind.DSH

/** Where DeepSeek Harness stands (installed, server), for the chat screen. */
@Composable
fun dshStateOnScreen(): DshState =
    com.example.gemini.ui.chat.ChatViewModelHolder.peek()?.dshBackend?.state?.collectAsState()?.value ?: DshState.CHECKING

/** The dsh chat's controls strip, for the chat screen (with the question to reinstall an npm install of dsh). */
@Composable
fun DshControlsStripOnScreen() {
    com.example.gemini.ui.chat.ChatViewModelHolder.peek()?.dshBackend?.let {
        DshControlsStrip(it)
        DshReinstallDialog(it)
    }
}

/** dsh's model picker, for the chat screen. */
@Composable
fun DshModelSheetOnScreen(onDismiss: () -> Unit) {
    val b = com.example.gemini.ui.chat.ChatViewModelHolder.peek()?.dshBackend ?: return
    DshModelSheet(b, onOpenSettings = { openDshSettings(DshSettingsPage.PROVIDERS) }, onDismiss = onDismiss)
}

/**
 * A dsh "/" command of the app ("/model", "/settings", "/mcp", "/new") typed or picked in a dsh chat: done here.
 * [openModelPicker] shows the model sheet. False when [text] is not one (or the chat on screen is not dsh's).
 */
fun runDshAppCommand(text: String, openModelPicker: () -> Unit): Boolean {
    if (!dshChatOnScreenNow()) return false
    val vm = com.example.gemini.ui.chat.ChatViewModelHolder.peek() ?: return false
    val cmd = vm.dshBackend.appCommand(text) ?: return false
    when (cmd) {
        DshChatBackend.AppCommand.MODEL_PICKER -> openModelPicker()
        DshChatBackend.AppCommand.SETTINGS -> openDshSettings()
        DshChatBackend.AppCommand.MCP -> openDshSettings(DshSettingsPage.MCP)
        DshChatBackend.AppCommand.NEW_CHAT -> vm.startNewChat(AgentKind.DSH)
    }
    return true
}

/** The setup card a fresh dsh chat shows while dsh can't be used (not installed, server off…). */
@Composable
fun DshSetupPromptOnScreen(entry: com.example.gemini.ui.agents.AgentStatusEntry?, onServerLogs: () -> Unit) {
    val state = dshStateOnScreen()
    com.example.gemini.ui.agents.AgentSetupPrompt(
        agent = AgentKind.DSH,
        title = when (state) {
            DshState.CHECKING -> "Starting DeepSeek Harness…"
            DshState.NOT_INSTALLED -> "DeepSeek Harness is not installed"
            else -> "DeepSeek Harness is unavailable"
        },
        message = if (state == DshState.CHECKING) "Waiting for the server to come up." else entry?.detail ?: state.label,
        statusColor = entry?.color,
        actionLabel = entry?.action?.label,
        onAction = { entry?.action?.onClick?.invoke() },
        secondaryLabel = if (state == DshState.CHECKING) null else "Server logs",
        onSecondary = onServerLogs
    )
}

/** Settings rows that open a dsh page from the chat (install, providers). */
@Composable
fun DshProvidersHint() {
    OutlinedButton(onClick = { openDshSettings(DshSettingsPage.PROVIDERS) }, shape = RoundedCornerShape(12.dp)) { Text("Providers and keys") }
}
