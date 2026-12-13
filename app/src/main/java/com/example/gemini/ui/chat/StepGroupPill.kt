package com.example.gemini.ui.chat

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.DoneAll
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.gemini.domain.model.ToolCall
import com.example.gemini.domain.model.ToolType
import com.example.gemini.theme.AppColors
import com.example.gemini.theme.ClaudeTerracotta
import com.example.gemini.ui.components.MarkdownBlock
import com.example.gemini.ui.components.ThinkingAccordionBody
import com.example.gemini.ui.components.ThinkingTrigger
import kotlinx.coroutines.delay

/**
 * Minimal collapsible row placing `> Thought for Xs` (when present) and `> Execute` on the same horizontal line.
 */
@Composable
fun StepGroupPill(
    group: ChatFeedItem.StepGroup,
    onToggle: () -> Unit,
    onToggleThought: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val summary = remember(group.steps) { summarize(group.steps) }
    val accent = ClaudeTerracotta
    val danger = AppColors.danger
    val onSurface = MaterialTheme.colorScheme.onSurface

    val rotation by animateFloatAsState(
        targetValue = if (group.expanded) 90f else 0f,
        animationSpec = tween(durationMillis = 180),
        label = "step_group_chevron"
    )

    val label = remember(group.live, summary, onSurface) {
        buildAnnotatedString {
            if (group.live) {
                withStyle(SpanStyle(color = accent, fontWeight = FontWeight.Medium)) {
                    append("Executing...")
                }
            } else {
                withStyle(SpanStyle(color = onSurface.copy(alpha = 0.65f), fontWeight = FontWeight.Medium)) {
                    append("Execute")
                }
            }
            withStyle(SpanStyle(color = onSurface.copy(alpha = 0.42f), fontWeight = FontWeight.Normal)) {
                append(" · ${summary.tools}")
            }
            if (summary.failed > 0) {
                withStyle(SpanStyle(color = danger, fontWeight = FontWeight.Medium)) {
                    append(" · ${summary.failed} failed")
                }
            }
        }
    }

    val thoughtBlock = group.thought?.block as? MarkdownBlock.AgentThought

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 1.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (thoughtBlock != null) {
                ThinkingTrigger(
                    durationMs = thoughtBlock.durationMs,
                    isStreaming = thoughtBlock.isStreaming,
                    isExpanded = group.thoughtExpanded,
                    onToggle = onToggleThought,
                    modifier = Modifier.weight(1f, fill = false)
                )
                Spacer(modifier = Modifier.width(12.dp))
            }

            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable(
                        onClickLabel = if (group.expanded) "Hide commands" else "Show commands",
                        role = Role.Button,
                        onClick = onToggle
                    )
                    .semantics { stateDescription = if (group.expanded) "Expanded" else "Collapsed" }
                    .padding(horizontal = 4.dp, vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = if (group.expanded) "Collapse" else "Expand",
                    tint = if (group.live) accent else onSurface.copy(alpha = 0.45f),
                    modifier = Modifier
                        .size(15.dp)
                        .rotate(rotation)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = label,
                    fontSize = 12.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        if (thoughtBlock != null) {
            ThinkingAccordionBody(
                thoughtText = thoughtBlock.thought,
                attachedTools = thoughtBlock.attachedTools,
                visible = group.thoughtExpanded
            )
        }
    }
}

@Composable
private fun WorkingClock(startedAt: Long, style: TextStyle) {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(startedAt) {
        while (true) {
            now = System.currentTimeMillis()
            delay(1_000L - (now - startedAt).mod(1_000L))
        }
    }
    Text("Working ${elapsed(now - startedAt)}", style = style, maxLines = 1)
}

@Immutable
private data class StepSummary(
    val tools: Int,
    val thoughts: Int,
    val running: Int,
    val thinking: Boolean,
    val failed: Int,
    val latest: String
)

private fun summarize(steps: List<ChatFeedItem.AssistantBlock>): StepSummary {
    var tools = 0
    var thoughts = 0
    var running = 0
    var thinking = false
    var failed = 0
    for (step in steps) {
        when (val block = step.block) {
            is MarkdownBlock.AgentTool -> {
                tools++
                if (block.toolCall.status == "RUNNING") running++
                if (failed(block.toolCall)) failed++
            }
            is MarkdownBlock.AgentThought -> {
                thoughts++
                if (block.isStreaming) thinking = true
            }
            else -> {}
        }
    }
    return StepSummary(tools, thoughts, running, thinking, failed, steps.lastOrNull()?.let { stepLabel(it) }.orEmpty())
}

private fun plural(n: Int, one: String, many: String) = if (n == 1) "1 $one" else "$n $many"

private fun elapsed(ms: Long): String {
    val s = (ms.coerceAtLeast(0) / 1000)
    return when {
        s < 60 -> "${s}s"
        s < 3600 -> String.format(java.util.Locale.US, "%dm %02ds", s / 60, s % 60)
        else -> String.format(java.util.Locale.US, "%dh %02dm", s / 3600, (s % 3600) / 60)
    }
}

private fun failed(t: ToolCall): Boolean =
    t.status == "FAILED" || t.status == "TERMINATED" ||
        (t.exitCode != null && t.exitCode != 0 && t.status != "REJECTED" && t.status != "RUNNING")

private fun stepLabel(step: ChatFeedItem.AssistantBlock): String? = when (val block = step.block) {
    is MarkdownBlock.AgentThought -> if (block.isStreaming) "Thinking…" else firstLine(block.thought)?.let { "Thought: $it" }
    is MarkdownBlock.AgentTool -> {
        val t = block.toolCall
        val runningNow = t.status == "RUNNING"
        val verb = when {
            failed(t) -> "Failed"
            t.status == "REJECTED" -> "Rejected"
            else -> when (t.toolType) {
                ToolType.VIEW_FILE -> if (runningNow) "Reading" else "Read"
                ToolType.EDIT_FILE -> if (runningNow) "Editing" else "Edited"
                ToolType.LIST_DIR -> if (runningNow) "Listing" else "Listed"
                ToolType.GREP_SEARCH, ToolType.FIND -> if (runningNow) "Searching" else "Searched"
                ToolType.SEARCH_WEB -> if (runningNow) "Searching web" else "Searched web"
                ToolType.READ_URL -> if (runningNow) "Fetching" else "Fetched"
                ToolType.MATH -> if (runningNow) "Evaluating" else "Evaluated"
                ToolType.MCP -> if (runningNow) "Running MCP" else "MCP"
                ToolType.BASH -> if (runningNow) "Executing" else "Executed"
                else -> if (runningNow) "Running" else "Executed"
            }
        }
        val target = firstLine(t.command)
        if (target != null) "$verb: $target" else verb
    }
    else -> null
}

private fun firstLine(text: String): String? =
    text.lineSequence()
        .map { it.trim().trimStart('#', '*', '-', '>', ' ').trimEnd('*', ' ') }
        .firstOrNull { it.isNotBlank() }
        ?.take(200)
