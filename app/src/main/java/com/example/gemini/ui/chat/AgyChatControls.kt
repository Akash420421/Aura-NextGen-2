package com.example.gemini.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.DataUsage
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.gemini.data.remote.AgyHubClient
import com.example.gemini.domain.model.AgentKind
import com.example.gemini.domain.model.AiModel
import com.example.gemini.theme.AppColors
import com.example.gemini.theme.QuotaGreen
import com.example.gemini.ui.claude.ClaudePickerSheet
import com.example.gemini.ui.claude.ControlChip
import com.example.gemini.ui.claude.PickerOption
import com.example.gemini.ui.claude.UsageBar
import com.example.gemini.ui.claude.usageColor
import com.example.gemini.ui.components.AgyAccent
import exa.language_server_pb.ContextWindowUsage

/** Antigravity's command permission presets, as Settings -> Commands & Permissions sets them. */
private enum class AgyPreset { DEFAULT, FULL_MACHINE, TURBO, CUSTOM }

private fun presetOf(s: AgyHubClient.GlobalUserSettings): AgyPreset {
    val exec = s.autoExecutionPolicy
    val files = s.nonWorkspaceFileAccessPolicy
    return when {
        exec.contains("OFF", ignoreCase = true) && files.contains("ASK", ignoreCase = true) -> AgyPreset.DEFAULT
        exec.contains("OFF", ignoreCase = true) && files.contains("ALLOW", ignoreCase = true) -> AgyPreset.FULL_MACHINE
        exec.contains("EAGER", ignoreCase = true) && files.contains("ALLOW", ignoreCase = true) -> AgyPreset.TURBO
        else -> AgyPreset.CUSTOM
    }
}

private fun presetLabel(p: AgyPreset): String = when (p) {
    AgyPreset.DEFAULT -> "Default"
    AgyPreset.FULL_MACHINE -> "Full machine"
    AgyPreset.TURBO -> "Turbo"
    AgyPreset.CUSTOM -> "Custom"
}

private fun presetDescription(p: AgyPreset): String = when (p) {
    AgyPreset.DEFAULT -> "Terminal commands require confirmation; files outside workspace require approval"
    AgyPreset.FULL_MACHINE -> "Terminal commands require confirmation; full file access allowed"
    AgyPreset.TURBO -> "Full auto-run: terminal commands execute automatically with full file access"
    AgyPreset.CUSTOM -> "Configure terminal command execution and workspace file access policies"
}

private fun presetIcon(p: AgyPreset): ImageVector = when (p) {
    AgyPreset.DEFAULT -> Icons.Outlined.Shield
    AgyPreset.FULL_MACHINE -> Icons.Outlined.FolderOpen
    AgyPreset.TURBO -> Icons.Outlined.Bolt
    AgyPreset.CUSTOM -> Icons.Outlined.Tune
}

// the colours of the presets' badges in Settings
private fun presetColor(p: AgyPreset): Color = when (p) {
    AgyPreset.DEFAULT -> AppColors.accentTeal
    AgyPreset.FULL_MACHINE -> AppColors.warning
    AgyPreset.TURBO -> QuotaGreen
    AgyPreset.CUSTOM -> AppColors.accentAlt
}

/** (auto-execution policy, file access policy) of a preset, the values Settings writes. */
private fun presetValues(p: AgyPreset): Pair<String, String>? = when (p) {
    AgyPreset.DEFAULT -> "CASCADE_COMMANDS_AUTO_EXECUTION_OFF" to "AGENT_SETTING_POLICY_ASK"
    AgyPreset.FULL_MACHINE -> "CASCADE_COMMANDS_AUTO_EXECUTION_OFF" to "AGENT_SETTING_POLICY_ALLOW"
    AgyPreset.TURBO -> "CASCADE_COMMANDS_AUTO_EXECUTION_EAGER" to "AGENT_SETTING_POLICY_ALLOW"
    AgyPreset.CUSTOM -> null
}

// thinking levels low to high; one the app doesn't know goes last
private fun levelRank(m: AiModel): Int = when (m.levelKey.lowercase()) {
    "minimal" -> 0
    "low" -> 1
    "medium", "med" -> 2
    "high" -> 3
    "xhigh" -> 4
    "max" -> 5
    else -> 6
}

private fun tokens(n: Int): String = when {
    n >= 1_000_000 -> String.format(java.util.Locale.US, "%.1fM", n / 1_000_000.0)
    n >= 1000 -> "${n / 1000}k"
    else -> n.toString()
}

/**
 * Antigravity chat controls above the input, like Claude Code's strip: the command permission preset, the model's
 * thinking level, the context window, and the Prompts chip.
 *
 * [isCloud]: a cloud chat runs in Google's cloud, where the hub's command presets don't apply (no preset chip).
 * [hubOnline]: the hub answers; the presets are read once it does.
 * [onCompact]: sends `/compact` (null when the hub has no such command or the chat is busy).
 */
@Composable
fun AgyControlsStrip(
    viewModel: ChatViewModel,
    isCloud: Boolean,
    hubOnline: Boolean,
    onOpenPermissionSettings: () -> Unit,
    onCompact: (() -> Unit)?,
    modifier: Modifier = Modifier
) {
    val security by viewModel.globalSecuritySettings.collectAsState()
    val projects by viewModel.projectsList.collectAsState()
    val models by viewModel.enabledModels.collectAsState()
    val selectedId by viewModel.selectedModelId.collectAsState()
    val context by viewModel.agyBackend.contextUsage.collectAsState()
    // the presets are the hub's settings: read here once the hub answers (the Settings page reads them again when it
    // opens). A hub that just started can miss the first read, so it is tried a few times.
    LaunchedEffect(hubOnline) {
        if (!hubOnline) return@LaunchedEffect
        repeat(3) {
            if (viewModel.globalSecuritySettings.value != null) return@LaunchedEffect
            viewModel.loadSecurityAndProjectSettings()
            kotlinx.coroutines.delay(10_000)
        }
    }
    var presetSheet by remember { mutableStateOf(false) }
    var levelSheet by remember { mutableStateOf(false) }
    var contextDialog by remember { mutableStateOf(false) }

    val model = models.firstOrNull { it.id == selectedId }
    val levels = remember(models, model?.groupKey) {
        model?.groupKey?.takeIf { it.isNotBlank() }?.let { g -> models.filter { it.groupKey == g }.sortedBy(::levelRank) }.orEmpty()
    }
    val preset = if (isCloud) null else security?.let(::presetOf)
    val usage = context?.usage?.takeIf { it.max_context_tokens > 0 }
    // the chosen model's own limit: switching models changes it at once (the hub's reading follows with the next reply)
    val maxTokens = model?.contextLimit?.takeIf { it > 0 } ?: usage?.max_context_tokens ?: 0
    if (preset == null && (model == null || levels.size < 2) && usage == null && !PromptNav.available) return

    Row(
        modifier = modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        preset?.let { p ->
            ControlChip(
                text = presetLabel(p),
                icon = presetIcon(p),
                color = presetColor(p),
                highlighted = p != AgyPreset.DEFAULT,
                onClick = { presetSheet = true }
            )
        }
        if (model != null && levels.size > 1) {
            ControlChip(
                text = "Thinking: ${model.tier?.ifBlank { null } ?: model.levelKey}",
                icon = Icons.Outlined.Psychology,
                color = AgyAccent,
                highlighted = true,
                onClick = { levelSheet = true }
            )
        }
        usage?.let { u ->
            val fraction = u.estimated_tokens_used.toDouble() / maxTokens
            ControlChip(
                text = "Context ${(fraction * 100).toInt()}%",
                icon = Icons.Outlined.DataUsage,
                color = usageColor(fraction),
                onClick = { contextDialog = true }
            )
        }
        PromptsChip()
    }

    if (presetSheet) {
        val current = preset ?: AgyPreset.DEFAULT
        ClaudePickerSheet("Commands & Permissions", "Commands and files outside the project", { presetSheet = false }, agent = AgentKind.AGY) {
            listOf(AgyPreset.DEFAULT, AgyPreset.FULL_MACHINE, AgyPreset.TURBO, AgyPreset.CUSTOM).forEach { p ->
                PickerOption(
                    title = presetLabel(p),
                    description = presetDescription(p),
                    color = presetColor(p),
                    selected = p == current,
                    icon = presetIcon(p),
                    onClick = {
                        presetSheet = false
                        val values = presetValues(p)
                        if (values != null) viewModel.updateGlobalSecurityPreset(values.first, values.second) else onOpenPermissionSettings()
                    }
                )
            }
            // the presets are the hub's own settings: every Expert chat follows them, a project with its own wins
            val note = if (projects.any { !it.isInheritingGlobal }) "For every Expert chat; projects with custom settings keep their own."
            else "Applies to every Expert chat."
            Row(Modifier.padding(top = 4.dp, start = 4.dp, end = 4.dp), verticalAlignment = Alignment.Top) {
                Icon(Icons.Outlined.Info, null, tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f), modifier = Modifier.size(15.dp))
                Spacer(Modifier.width(6.dp))
                Text(note, fontSize = 11.5.sp, lineHeight = 15.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f))
            }
        }
    }

    if (levelSheet && model != null) {
        ClaudePickerSheet("Thinking", "How long ${model.baseName.ifBlank { model.displayName }} thinks", { levelSheet = false }, agent = AgentKind.AGY) {
            levels.forEachIndexed { index, m ->
                PickerOption(
                    title = m.tier?.ifBlank { null } ?: m.levelKey,
                    description = m.description.ifBlank { m.displayName },
                    color = AgyAccent,
                    selected = m.id == selectedId,
                    leading = { LevelBars(index + 1, levels.size, AgyAccent) },
                    onClick = {
                        levelSheet = false
                        viewModel.selectModel(m.id)
                    }
                )
            }
        }
    }

    if (contextDialog) AgyContextDialog(usage, maxTokens, onCompact) { contextDialog = false }
}

/** Signal-style meter: [filled] of [total] bars (decoration: the option's title names the level). */
@Composable
private fun LevelBars(filled: Int, total: Int, color: Color) {
    Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        for (i in 1..total) {
            Box(
                Modifier.width(3.dp).height((5 + i * 13 / total).dp).clip(RoundedCornerShape(1.dp))
                    .background(if (i <= filled) color else color.copy(alpha = 0.22f))
            )
        }
    }
}

/**
 * The Expert / Antigravity chat's context window (`/context`, the context chip): tokens used of the model's window and
 * what fills it, as the hub last reported. [modelLimit]: the chosen model's window when known (0: the hub's), so a model
 * switch shows its window before its first reply. [onCompact]: a button that sends `/compact`, after a confirmation
 * (an accidental tap would summarize the chat).
 */
@Composable
fun AgyContextDialog(usage: ContextWindowUsage?, modelLimit: Int, onCompact: (() -> Unit)?, onDismiss: () -> Unit) {
    var confirmCompact by remember { mutableStateOf(false) }
    if (confirmCompact && onCompact != null) {
        AlertDialog(
            onDismissRequest = { confirmCompact = false },
            title = { Text("Compact this chat?", fontWeight = FontWeight.Bold) },
            text = { Text("Expert summarizes the conversation so far to free context space for new replies.", fontSize = 13.sp) },
            confirmButton = { TextButton(onClick = { onDismiss(); onCompact() }) { Text("Compact") } },
            dismissButton = { TextButton(onClick = { confirmCompact = false }) { Text("Cancel") } }
        )
        return
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Context window", fontWeight = FontWeight.Bold) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (usage == null || usage.max_context_tokens <= 0) {
                    Text("Context usage shows once this chat has sent a reply.", fontSize = 13.sp)
                } else {
                    val max = modelLimit.takeIf { it > 0 } ?: usage.max_context_tokens
                    val fraction = usage.estimated_tokens_used.toDouble() / max
                    Text(
                        "${tokens(usage.estimated_tokens_used)} of ${tokens(max)} tokens used (${(fraction * 100).toInt()}%)",
                        fontSize = 13.sp
                    )
                    UsageBar("Used", fraction, null)
                    if (usage.estimated_after_compaction) {
                        Text(
                            "Estimated after the last compaction; the exact count updates on the next reply.",
                            fontSize = 11.5.sp,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f)
                        )
                    }
                    HorizontalDivider(Modifier.padding(vertical = 4.dp))
                    usage.token_groups.filter { it.num_tokens > 0 }.sortedByDescending { it.num_tokens }.forEach { g ->
                        TokenRow(g.name, g.num_tokens, nested = false)
                        g.children.filter { it.num_tokens > 0 }.sortedByDescending { it.num_tokens }.forEach { c ->
                            TokenRow(c.name, c.num_tokens, nested = true)
                        }
                    }
                    if (onCompact != null) {
                        Text(
                            "Send /compact to summarize the conversation and free space.",
                            fontSize = 11.5.sp,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f),
                            modifier = Modifier.padding(top = 6.dp)
                        )
                    }
                }
            }
        },
        confirmButton = {
            if (onCompact != null && usage != null) {
                TextButton(onClick = { confirmCompact = true }) { Text("Compact now") }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Close") } }
    )
}

/** One part of the context and its tokens; TalkBack reads the row as one item. */
@Composable
private fun TokenRow(name: String, count: Int, nested: Boolean) {
    Row(
        Modifier.fillMaxWidth().padding(start = if (nested) 12.dp else 0.dp).semantics(mergeDescendants = true) {},
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(name, fontSize = if (nested) 12.sp else 12.5.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (nested) 0.75f else 1f))
        Text(tokens(count), fontSize = 12.5.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
    }
}
