package com.example.gemini.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Compact, sleek segmented pill toggle between Chat and Voice modes.
 * Features a smoothly sliding white indicator thumb with spring physics.
 */
@Composable
fun AuraModeToggle(
    currentMode: String, // "chat" or "voice"
    onModeSelected: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val isChat = currentMode == "chat"
    val isDark = com.example.gemini.theme.isAppInDarkTheme()
    val glassAlpha = com.example.gemini.theme.AuraVisualPrefs.glassSurfaceAlpha(isDark)
    val containerBg = if (isDark) Color(0xFF1F1F23).copy(alpha = glassAlpha) else Color(0xFFECEEF2).copy(alpha = glassAlpha)
    val thumbBg = if (isDark) Color(0xFF34343B) else Color(0xFFFFFFFF)
    val activeTextColor = if (isDark) Color(0xFFFFFFFF) else Color(0xFF0F172A)
    val inactiveTextColor = if (isDark) Color(0xFFA1A1AA) else Color(0xFF64748B)
    val trackBorder = if (isDark) Color(0x24FFFFFF) else Color(0xFFE0E3E8)

    BoxWithConstraints(
        modifier = modifier
            .width(136.dp)
            .height(34.dp)
            .shadow(elevation = if (isDark) 0.dp else 2.dp, shape = RoundedCornerShape(50), spotColor = Color(0x1A000000))
            .clip(RoundedCornerShape(50))
            .background(containerBg)
            .border(BorderStroke(0.6.dp, trackBorder), RoundedCornerShape(50))
            .padding(3.dp)
    ) {
        val tabWidth = maxWidth / 2
        val tabWidthPx = with(LocalDensity.current) { tabWidth.toPx() }
        val thumbFraction by animateFloatAsState(
            targetValue = if (isChat) 0f else 1f,
            animationSpec = spring(
                dampingRatio = Spring.DampingRatioNoBouncy,
                stiffness = Spring.StiffnessMediumLow
            ),
            label = "mode_toggle_thumb_fraction"
        )

        // Sliding white thumb (GPU-composited translationX avoids per-frame relayout)
        Box(
            modifier = Modifier
                .graphicsLayer { translationX = thumbFraction * tabWidthPx }
                .width(tabWidth)
                .fillMaxHeight()
                .shadow(elevation = 4.dp, shape = RoundedCornerShape(50), spotColor = Color(0x33000000))
                .clip(RoundedCornerShape(50))
                .background(thumbBg)
        )

        // Clickable Labels Row
        Row(
            modifier = Modifier.fillMaxSize(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Chat Tab
            val chatTextColor by animateColorAsState(
                targetValue = if (isChat) activeTextColor else inactiveTextColor,
                animationSpec = tween(durationMillis = 180),
                label = "chat_text_color"
            )
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(50))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) { onModeSelected("chat") },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "Chat",
                    fontSize = 13.sp,
                    fontWeight = if (isChat) FontWeight.SemiBold else FontWeight.Medium,
                    color = chatTextColor
                )
            }

            // Voice Tab
            val voiceTextColor by animateColorAsState(
                targetValue = if (!isChat) activeTextColor else inactiveTextColor,
                animationSpec = tween(durationMillis = 180),
                label = "voice_text_color"
            )
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(50))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) { onModeSelected("voice") },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "Voice",
                    fontSize = 13.sp,
                    fontWeight = if (!isChat) FontWeight.SemiBold else FontWeight.Medium,
                    color = voiceTextColor
                )
            }
        }
    }
}
