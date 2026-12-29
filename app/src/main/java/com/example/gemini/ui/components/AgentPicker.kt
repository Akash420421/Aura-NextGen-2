package com.example.gemini.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.gemini.domain.model.AgentKind

val ClaudeAccent = Color(0xFFD97757)

/** Antigravity's color across the app (same blue as its settings group). */
val AgyAccent = Color(0xFF3B82F6)

/** OpenCode's color across the app. */
val OpenCodeAccent = Color(0xFF10B981)

/** Codex's color across the app. */
val CodexAccent = Color(0xFF8B5CF6)

/** Open Aura IDE's color across the app. */
val DshAccent = Color(0xFF4D6BFE)

/** ZCode's color across the app. */
val ZcodeAccent = Color(0xFF0891B2)

/** API Key's color across the app. */
val DirectApiAccent = Color(0xFFEA580C)

/** Freebuff's color across the app. */
val FreebuffAccent = Color(0xFF16A34A)

/** Qwen Code's color across the app. */
val QwenAccent = Color(0xFF6366F1)

/** Kilo's color across the app. */
val KiloAccent = Color(0xFFF59E0B)

/** Goose's color across the app. */
val GooseAccent = Color(0xFF0EA5E9)

fun AgentKind.label(): String = when (this) {
    AgentKind.AGY -> "Expert"
    AgentKind.CLAUDE -> "Claude"
    AgentKind.OPENCODE -> "Aura Free"
    AgentKind.CODEX -> "Intelligent"
    AgentKind.DSH -> "API IDE"
    AgentKind.ZCODE -> "Open Aura IDE"
    AgentKind.API_KEY -> "API key"
    AgentKind.FREEBUFF -> "Freebuff"
    AgentKind.QWEN -> "Qwen"
    AgentKind.KILO -> "Kilo"
    AgentKind.GOOSE -> "Goose"
}

fun AgentKind.accent(): Color = when (this) {
    AgentKind.AGY -> AgyAccent
    AgentKind.CLAUDE -> ClaudeAccent
    AgentKind.OPENCODE -> OpenCodeAccent
    AgentKind.CODEX -> CodexAccent
    AgentKind.DSH -> DshAccent
    AgentKind.ZCODE -> ZcodeAccent
    AgentKind.API_KEY -> DirectApiAccent
    AgentKind.FREEBUFF -> FreebuffAccent
    AgentKind.QWEN -> QwenAccent
    AgentKind.KILO -> KiloAccent
    AgentKind.GOOSE -> GooseAccent
}

/**
 * Segmented picker for the agent of a new chat. Shows only [agents] (the enabled ones) and nothing when there is
 * a single one; [statusColors] adds each agent's status dot.
 */
@Composable
fun AgentPicker(
    selected: AgentKind,
    onSelect: (AgentKind) -> Unit,
    modifier: Modifier = Modifier,
    agents: Collection<AgentKind> = AgentKind.entries,
    statusColors: Map<AgentKind, Color> = emptyMap()
) {
    val visibleAgents = remember(agents) { agents.filter { it != AgentKind.ZCODE } }
    if (visibleAgents.size < 2) return
    val shape = RoundedCornerShape(20.dp)
    Row(
        modifier = modifier
            .clip(shape)
            .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.3f), shape)
            .horizontalScroll(rememberScrollState())
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        AgentKind.entries.filter { it in visibleAgents }.forEach { agent ->
            val isSelected = agent == selected
            val accent = agent.accent()
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(17.dp))
                    .background(if (isSelected) accent.copy(alpha = 0.16f) else Color.Transparent)
                    .clickable { onSelect(agent) }
                    .padding(horizontal = 14.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                statusColors[agent]?.let { dot ->
                    Box(Modifier.size(7.dp).clip(CircleShape).background(dot))
                    Spacer(Modifier.width(7.dp))
                }
                Text(
                    text = agent.label(),
                    fontSize = 13.sp,
                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (isSelected) accent else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1
                )
            }
        }
    }
}

/** Small badge marking a Claude Code conversation in lists. */
@Composable
fun ClaudeBadge(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(4.dp))
            .background(ClaudeAccent.copy(alpha = 0.16f))
            .padding(horizontal = 5.dp, vertical = 1.dp)
    ) {
        Text(text = "Claude", fontSize = 9.5.sp, fontWeight = FontWeight.SemiBold, color = ClaudeAccent)
    }
}
