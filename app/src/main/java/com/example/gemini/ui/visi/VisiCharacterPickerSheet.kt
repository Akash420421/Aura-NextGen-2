package com.example.gemini.ui.visi

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

/**
 * Pure-white monochrome Aura-style character picker bottom sheet used on Chat page and Settings.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VisiCharacterPickerSheet(onDismiss: () -> Unit) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = Color.White,
        contentColor = Color(0xFF111111),
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
    ) {
        VisiCharacterPickerContent(
            showHeaderClose = false,
            onDismiss = onDismiss,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp)
        )
    }
}

/**
 * Shared picker card content so both in-app ModalBottomSheet and the background WindowManager overlay
 * offer the exact same controls without leaving the user's current app.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun VisiCharacterPickerContent(
    showHeaderClose: Boolean,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val enabled by VisiCompanionPrefs.enabled.collectAsState()
    val roamEnabled by VisiCompanionPrefs.roamEnabled.collectAsState()
    val head by VisiCompanionPrefs.head.collectAsState()
    val body by VisiCompanionPrefs.body.collectAsState()
    val sizeDp by VisiCompanionPrefs.sizeDp.collectAsState()
    val currentLabel = VisiCompanionLogic.resolveDisplayLabel(head, body)

    Column(
        modifier = modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Visi Companion",
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color(0xFF111111)
                )
                Text(
                    text = currentLabel,
                    fontSize = 12.5.sp,
                    color = Color(0xFF6B7280)
                )
            }
            if (showHeaderClose) {
                IconButton(onClick = onDismiss, modifier = Modifier.size(36.dp)) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "Close",
                        tint = Color(0xFF111111)
                    )
                }
            }
        }

        Surface(
            shape = RoundedCornerShape(16.dp),
            color = Color(0xFFF7F7F8),
            border = BorderStroke(0.6.dp, Color(0x14000000))
        ) {
            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp)) {
                PickerSwitchRow(
                    title = "Show companion",
                    subtitle = "Active on Chat and over other apps when Aura is closed",
                    checked = enabled,
                    onCheckedChange = { VisiCompanionPrefs.setEnabled(it) }
                )
                HorizontalDivider(thickness = 0.6.dp, color = Color(0x12000000))
                PickerSwitchRow(
                    title = "Smooth free roam",
                    subtitle = "Glides around the screen at 60 FPS with gentle pauses",
                    checked = roamEnabled,
                    onCheckedChange = { VisiCompanionPrefs.setRoamEnabled(it) }
                )
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Size", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFF111111))
                Text("${sizeDp} dp", fontSize = 12.sp, color = Color(0xFF6B7280))
            }
            Slider(
                value = sizeDp.toFloat(),
                onValueChange = { VisiCompanionPrefs.setSizeDp(it.roundToInt()) },
                valueRange = 72f..148f,
                colors = SliderDefaults.colors(
                    thumbColor = Color(0xFF111111),
                    activeTrackColor = Color(0xFF111111),
                    inactiveTrackColor = Color(0x22000000)
                )
            )
        }

        PickerGroupTitle("Figures (7 presets)")
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            VisiCompanionLogic.FIGURES.forEach { fig ->
                val selected = head == fig.head && body == fig.body
                PickerChip(
                    label = fig.label,
                    selected = selected,
                    onClick = {
                        VisiCompanionPrefs.setFigure(fig)
                        VisiCompanionState.triggerAccent("soft-nod")
                    }
                )
            }
        }

        PickerGroupTitle("Head (${VisiCompanionLogic.HEADS.size})")
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            VisiCompanionLogic.HEADS.forEach { part ->
                PickerChip(
                    label = part.label,
                    selected = head == part.id,
                    onClick = {
                        VisiCompanionPrefs.setCharacter(part.id, body)
                        VisiCompanionState.triggerAccent("glance")
                    }
                )
            }
        }

        PickerGroupTitle("Body (${VisiCompanionLogic.BODIES.size})")
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            VisiCompanionLogic.BODIES.forEach { part ->
                PickerChip(
                    label = part.label,
                    selected = body == part.id,
                    onClick = {
                        VisiCompanionPrefs.setCharacter(head, part.id)
                        VisiCompanionState.triggerAccent("tilt")
                    }
                )
            }
        }

        Spacer(modifier = Modifier.height(2.dp))
    }
}

@Composable
private fun PickerSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = Color(0xFF111111))
            Text(subtitle, fontSize = 11.5.sp, color = Color(0xFF6B7280), lineHeight = 15.sp)
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color.White,
                checkedTrackColor = Color(0xFF111111),
                uncheckedThumbColor = Color.White,
                uncheckedTrackColor = Color(0xFFD1D5DB),
                uncheckedBorderColor = Color.Transparent
            )
        )
    }
}

@Composable
private fun PickerGroupTitle(text: String) {
    Text(
        text = text,
        fontSize = 12.sp,
        fontWeight = FontWeight.SemiBold,
        color = Color(0xFF4B5563),
        modifier = Modifier.padding(top = 2.dp)
    )
}

@Composable
private fun PickerChip(label: String, selected: Boolean, onClick: () -> Unit) {
    val bg = if (selected) Color(0xFF111111) else Color(0xFFF3F4F6)
    val fg = if (selected) Color.White else Color(0xFF111111)
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .background(bg)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            fontSize = 12.5.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            color = fg
        )
    }
}
