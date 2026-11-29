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
import kotlinx.coroutines.delay

/**
 * Folded agent steps pill: "Working 12s · 5 tool calls · 2 running" / "Worked 40s · 5 tool calls · 1 thought".
 */
@Composable
fun StepGroupPill(group: ChatFeedItem.StepGroup, onToggle: () -> Unit, modifier: Modifier = Modifier) {
    val summary = remember(group.steps) { summarize(group.steps) }
    val accent = ClaudeTerracotta
    val danger = AppColors.danger
    val onSurface = MaterialTheme.colorScheme.onSurface
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val worked = !group.live && group.startedAt > 0 && group.endedAt > group.startedAt
    val hasClock = group.live || worked
    val counts = remember(summary, hasClock, accent, danger) {
        buildAnnotatedString {
            val parts = mutableListOf<Pair<String, Color?>>()
            if (summary.tools > 0) parts += plural(summary.tools, "tool call", "tool calls") to null
            if (summary.thoughts > 0) parts += plural(summary.thoughts, "thought", "thoughts") to null
            if (summary.running > 0) parts += "${summary.running} running" to accent
            else if (summary.thinking) parts += "thinking" to accent
            if (summary.failed > 0) parts += "${summary.failed} failed" to danger
            parts.forEachIndexed { i, (text, color) ->
                if (i > 0 || hasClock) append(" · ")
                if (color != null) withStyle(SpanStyle(color = color)) { append(text) } else append(text)
            }
        }
    }
    val titleStyle = remember(onSurface) {
        TextStyle(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = onSurface, fontFeatureSettings = "tnum")
    }

    val rotation by animateFloatAsState(
        targetValue = if (group.expanded) 90f else 0f,
        animationSpec = tween(durationMillis = 180),
        label = "step_group_chevron"
    )

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = onSurface.copy(alpha = 0.04f),
        border = BorderStroke(1.dp, onSurface.copy(alpha = 0.08f)),
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp)
    ) {
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(10.dp))
                .clickable(
                    onClickLabel = if (group.expanded) "Hide steps" else "Show steps",
                    role = Role.Button,
                    onClick = onToggle
                )
                .semantics { stateDescription = if (group.expanded) "Expanded" else "Collapsed" }
                .padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(modifier = Modifier.size(14.dp), contentAlignment = Alignment.Center) {
                when {
                    group.live -> Icon(Icons.Default.Bolt, contentDescription = null, tint = accent, modifier = Modifier.size(14.dp))
                    summary.failed > 0 -> Icon(Icons.Default.Warning, contentDescription = null, tint = danger, modifier = Modifier.size(14.dp))
                    else -> Icon(Icons.Default.DoneAll, contentDescription = null, tint = muted, modifier = Modifier.size(14.dp))
                }
            }
            Spacer(modifier = Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    when {
                        group.live && group.startedAt > 0 -> WorkingClock(group.startedAt, titleStyle)
                        group.live -> Text("Working", style = titleStyle, maxLines = 1)
                        worked -> Text("Worked ${elapsed(group.endedAt - group.startedAt)}", style = titleStyle, maxLines = 1)
                    }
                    Text(
                        text = counts,
                        style = titleStyle,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                }
                Text(
                    text = summary.latest,
                    fontSize = 11.sp,
                    color = muted.copy(alpha = 0.8f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(modifier = Modifier.width(6.dp))
            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = muted.copy(alpha = 0.7f),
                modifier = Modifier
                    .size(18.dp)
                    .rotate(rotation)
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
                else -> if (runningNow) "Running" else "Ran"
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
