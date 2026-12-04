package com.example.gemini.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import com.example.gemini.data.live.VoiceSensitivityGate

/**
 * Reusable Voice Mic Sensitivity controls shared across Settings -> Jarvis -> Live API,
 * Settings -> Jarvis -> Listening, and the Voice screen quick sheet.
 */
@Composable
fun MicSensitivityControls(modifier: Modifier = Modifier) {
    val dynamicOn by JarvisPreferences.micDynamicSensitivity.state.collectAsState()
    val sensitivity by JarvisPreferences.micSensitivityLevel.state.collectAsState()

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Dynamic sensitivity (Auto)", fontSize = 14.sp, fontWeight = FontWeight.Medium)
                Text(
                    "Khud room noise ke hisab se sensitivity adjust karta rahega aur door ke shor ko filter karega.",
                    fontSize = 11.5.sp,
                    lineHeight = 15.sp,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.62f)
                )
            }
            Switch(
                checked = dynamicOn,
                onCheckedChange = { JarvisPreferences.micDynamicSensitivity.set(it) }
            )
        }

        Spacer(Modifier.height(10.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                if (dynamicOn) "Voice pickup sensitivity (Auto bias)" else "Mic sensitivity (Manual)",
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Medium
            )
            Text(
                VoiceSensitivityGate.labelFor(sensitivity, dynamicOn),
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary
            )
        }
        Slider(
            value = sensitivity.coerceIn(0f, 1f),
            onValueChange = { JarvisPreferences.micSensitivityLevel.set(it.coerceIn(0f, 1f)) },
            valueRange = 0f..1f,
            modifier = Modifier.fillMaxWidth()
        )
        Text(
            if (dynamicOn) "Badhao to halki aawaz bhi turant sunega; kam karo to sirf tez/paas ki aawaz par respond karega."
            else "Manual mode: sensitivity directly tumhare slider par fixed rahegi.",
            fontSize = 11.sp,
            lineHeight = 15.sp,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f)
        )
    }
}
