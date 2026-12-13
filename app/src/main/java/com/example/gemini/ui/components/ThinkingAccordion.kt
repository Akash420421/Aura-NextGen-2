package com.example.gemini.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.*
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.style.TextOverflow
import com.example.gemini.theme.ClaudeTerracotta

@Composable
fun ThinkingAccordion(
    thoughtText: String,
    durationMs: Long?,
    isStreaming: Boolean,
    modifier: Modifier = Modifier,
    attachedTools: List<com.example.gemini.domain.model.ToolCall> = emptyList()
) {
    var isExpanded by remember { mutableStateOf(false) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 1.dp)
    ) {
        ThinkingTrigger(
            durationMs = durationMs,
            isStreaming = isStreaming,
            isExpanded = isExpanded,
            onToggle = { isExpanded = !isExpanded }
        )

        ThinkingAccordionBody(
            thoughtText = thoughtText,
            attachedTools = attachedTools,
            visible = isExpanded
        )
    }
}

@Composable
fun ThinkingTrigger(
    durationMs: Long?,
    isStreaming: Boolean,
    isExpanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier
) {
    val rotation by animateFloatAsState(
        targetValue = if (isExpanded) 90f else 0f,
        animationSpec = tween(durationMillis = 180),
        label = "thought_chevron_rotation"
    )

    Row(
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))
            .clickable(onClick = onToggle)
            .padding(start = 0.dp, end = 4.dp, top = 3.dp, bottom = 3.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
            contentDescription = if (isExpanded) "Collapse" else "Expand",
            tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f),
            modifier = Modifier
                .size(15.dp)
                .rotate(rotation)
        )

        Spacer(modifier = Modifier.width(6.dp))

        if (isStreaming) {
            val streamingDots by produceState(initialValue = "...") {
                var count = 1
                while (true) {
                    value = ".".repeat(count)
                    kotlinx.coroutines.delay(420L)
                    count = (count % 3) + 1
                }
            }
            Text(
                text = "Thinking$streamingDots",
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Medium,
                color = ClaudeTerracotta,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        } else {
            val title = if (durationMs != null && durationMs > 0) "Thought for ${formatDuration(durationMs)}" else "Thought process"
            Text(
                text = title,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
fun ThinkingAccordionBody(
    thoughtText: String,
    attachedTools: List<com.example.gemini.domain.model.ToolCall> = emptyList(),
    visible: Boolean
) {
    // Clean borderless expandable content with subtle left accent line
    AnimatedVisibility(
        visible = visible,
        enter = expandVertically(),
        exit = shrinkVertically()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 10.dp, top = 4.dp, bottom = 4.dp)
        ) {
            // Subtle vertical left bar
            Box(
                modifier = Modifier
                    .width(2.dp)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(1.dp))
                    .background(ClaudeTerracotta.copy(alpha = 0.35f))
            )

            Spacer(modifier = Modifier.width(10.dp))

            Column(modifier = Modifier.fillMaxWidth()) {
                if (thoughtText.isNotBlank()) {
                    Text(
                        text = thoughtText,
                        fontFamily = FontFamily.SansSerif,
                        fontSize = 12.sp,
                        lineHeight = 17.5.sp,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.72f),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                if (attachedTools.isNotEmpty()) {
                    if (thoughtText.isNotBlank()) {
                        Spacer(modifier = Modifier.height(6.dp))
                    }
                    attachedTools.forEach { tc ->
                        AgentToolCallCard(toolCall = tc)
                    }
                }
            }
        }
    }
}
