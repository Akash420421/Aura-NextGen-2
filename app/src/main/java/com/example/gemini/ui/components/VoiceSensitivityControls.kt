package com.example.gemini.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.gemini.data.jarvis.JarvisPreferences
import com.example.gemini.data.live.AuraLiveVoiceManager
import com.example.gemini.data.live.VoiceSensitivityGate
import kotlin.math.roundToInt

/**
 * Clean, Part 7-style Voice & Mic Sensitivity controls shared across Settings -> Aura Voice,
 * Settings -> Gemini Live API, and Voice Mode sheets.
 */
@Composable
fun MicSensitivityControls(modifier: Modifier = Modifier) {
    val sensitivity by JarvisPreferences.micSensitivityLevel.state.collectAsState()
    val dynamicMode by JarvisPreferences.micDynamicSensitivity.state.collectAsState()

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Voice Pickup Sensitivity", fontSize = 13.5.sp, fontWeight = FontWeight.Medium)
            Text(
                text = VoiceSensitivityGate.labelFor(sensitivity, dynamicMode),
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary
            )
        }
        Slider(
            value = sensitivity.coerceIn(0.15f, 1.0f),
            onValueChange = { raw ->
                val snapped = ((raw * 20f).roundToInt() / 20f).coerceIn(0.15f, 1.0f)
                JarvisPreferences.micSensitivityLevel.set(snapped)
                AuraLiveVoiceManager.refreshVadSettings()
            },
            valueRange = 0.15f..1.0f
        )
        Text(
            "Default 72% picks up quiet & soft voice cleanly (~120 ms onset) while ignoring ambient fan/room noise.",
            fontSize = 11.sp,
            lineHeight = 14.sp,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.62f)
        )

        Spacer(Modifier.height(10.dp))

        VoiceToggleRow(
            title = "Auto Ambient Noise Adaptation",
            subtitle = "Dynamically tracks steady room/fan noise floor while keeping normal & quiet speech responsive.",
            checked = dynamicMode,
            onCheckedChange = { enabled ->
                JarvisPreferences.micDynamicSensitivity.set(enabled)
                AuraLiveVoiceManager.refreshVadSettings()
            }
        )
    }
}

@Composable
private fun VoiceToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
            Text(title, fontSize = 13.5.sp, fontWeight = FontWeight.Medium)
            Text(
                subtitle,
                fontSize = 11.sp,
                lineHeight = 14.sp,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.60f)
            )
        }
        Spacer(Modifier.width(4.dp))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
