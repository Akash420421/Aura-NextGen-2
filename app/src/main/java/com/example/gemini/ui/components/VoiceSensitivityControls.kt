package com.example.gemini.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.gemini.BuildConfig
import com.example.gemini.data.jarvis.JarvisPreferences
import com.example.gemini.data.live.AuraLiveVoiceManager
import com.example.gemini.data.live.VoiceConfig
import com.example.gemini.data.live.VoiceSensitivityGate
import kotlinx.coroutines.launch

/**
 * Reusable Voice & Mic Sensitivity controls shared across Settings -> Jarvis -> Live API,
 * Settings -> Jarvis -> Listening, and the Voice screen quick sheet.
 */
@Composable
fun MicSensitivityControls(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val uiScope = rememberCoroutineScope()

    val dynamicOn by JarvisPreferences.micDynamicSensitivity.state.collectAsState()
    val sensitivity by JarvisPreferences.micSensitivityLevel.state.collectAsState()
    val noiseFilterId by JarvisPreferences.noiseFilterStrength.state.collectAsState()
    val respondOnlyToMe by JarvisPreferences.respondOnlyToMyVoice.state.collectAsState()
    val enrolledEmb by JarvisPreferences.enrolledVoiceEmbedding.state.collectAsState()
    val readPrivateNotifs by JarvisPreferences.readPrivateNotifications.state.collectAsState()
    val offerResume by JarvisPreferences.offerResumeAfterInterrupt.state.collectAsState()
    val autoSkipAds by JarvisPreferences.autoSkipAdReels.state.collectAsState()
    val excludedApps by JarvisPreferences.excludedNotificationApps.state.collectAsState()
    val debugOverlay by JarvisPreferences.showVoiceDebugOverlay.state.collectAsState()

    var enrollStatusMsg by remember { mutableStateOf("") }
    var isRecordingSample by remember { mutableStateOf(false) }

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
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
                onCheckedChange = {
                    JarvisPreferences.micDynamicSensitivity.set(it)
                    AuraLiveVoiceManager.refreshVadSettings()
                }
            )
        }

        Spacer(Modifier.height(10.dp))

        // Fixed horizontal wrapping: weight(1f) on label + single-line ellipsized badge on right
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                if (dynamicOn) "Voice pickup (Auto bias)" else "Mic sensitivity (Manual)",
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(end = 8.dp)
            )
            Text(
                VoiceSensitivityGate.labelFor(sensitivity, dynamicOn),
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.primary
            )
        }
        Slider(
            value = sensitivity.coerceIn(0f, 1f),
            onValueChange = {
                JarvisPreferences.micSensitivityLevel.set(it.coerceIn(0f, 1f))
                AuraLiveVoiceManager.refreshVadSettings()
            },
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

        Spacer(Modifier.height(12.dp))

        // Noise Filter Strength: Normal / Strong
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                Text("Noise filter strength", fontSize = 13.5.sp, fontWeight = FontWeight.Medium)
                Text(
                    "Strong preset filters TV, fan, and background chatter strictly.",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                VoiceConfig.NoiseFilterStrength.entries.forEach { preset ->
                    val selected = noiseFilterId.equals(preset.id, ignoreCase = true)
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
                        border = BorderStroke(
                            1.dp,
                            if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline.copy(alpha = 0.25f)
                        ),
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .clickable {
                                JarvisPreferences.noiseFilterStrength.set(preset.id)
                                AuraLiveVoiceManager.refreshVadSettings()
                            }
                    ) {
                        Text(
                            text = preset.displayName,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(10.dp))

        // Respond only to my voice + quick sample enrollment
        VoiceToggleRow(
            title = "Respond only to my voice",
            subtitle = if (enrolledEmb.isNotBlank()) "Voiceprint enrolled — rejects other voices nearby."
            else "Default OFF. Enroll a short voice sample so Aura prioritizes your voice.",
            checked = respondOnlyToMe,
            onCheckedChange = { JarvisPreferences.respondOnlyToMyVoice.set(it) }
        )

        if (respondOnlyToMe || enrolledEmb.isNotBlank()) {
            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedButton(
                    enabled = !isRecordingSample,
                    onClick = {
                        isRecordingSample = true
                        enrollStatusMsg = "Speak normally for 2 seconds..."
                        uiScope.launch {
                            val (_, msg) = AuraLiveVoiceManager.captureAndEnrollVoiceSample(context)
                            enrollStatusMsg = msg
                            isRecordingSample = false
                        }
                    },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Text(
                        if (isRecordingSample) "Listening (2s)..." else "Record Voice Sample",
                        fontSize = 11.5.sp,
                        maxLines = 1
                    )
                }
                if (enrolledEmb.isNotBlank()) {
                    OutlinedButton(
                        enabled = !isRecordingSample,
                        onClick = {
                            AuraLiveVoiceManager.clearVoiceEnrollment()
                            enrollStatusMsg = "Voice sample cleared."
                        },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Text("Clear", fontSize = 11.5.sp, maxLines = 1)
                    }
                }
            }
            if (enrollStatusMsg.isNotBlank()) {
                Text(
                    text = enrollStatusMsg,
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(top = 4.dp)
                )
            }
        }

        Spacer(Modifier.height(8.dp))

        VoiceToggleRow(
            title = "Read private notifications on lock screen",
            subtitle = "When OFF (safer), announces only app and sender while phone is locked.",
            checked = readPrivateNotifs,
            onCheckedChange = { JarvisPreferences.readPrivateNotifications.set(it) }
        )

        Spacer(Modifier.height(8.dp))

        VoiceToggleRow(
            title = "Offer resume after interruption",
            subtitle = "Asks 'Pichhli baat poori karun?' if you interrupt an informational answer.",
            checked = offerResume,
            onCheckedChange = { JarvisPreferences.offerResumeAfterInterrupt.set(it) }
        )

        Spacer(Modifier.height(8.dp))

        VoiceToggleRow(
            title = "Auto-skip Sponsored Reels",
            subtitle = "Automatically swipes past Sponsored/Ad reels when browsing Reels.",
            checked = autoSkipAds,
            onCheckedChange = { JarvisPreferences.autoSkipAdReels.set(it) }
        )

        Spacer(Modifier.height(10.dp))

        OutlinedTextField(
            value = excludedApps,
            onValueChange = { JarvisPreferences.excludedNotificationApps.set(it) },
            label = { Text("Excluded notification apps (comma-separated)", fontSize = 11.5.sp) },
            placeholder = { Text("com.example.spam, com.zhiliaoapp.musically", fontSize = 11.5.sp) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        if (BuildConfig.DEBUG) {
            Spacer(Modifier.height(8.dp))
            VoiceToggleRow(
                title = "Show VoiceDbg live overlay",
                subtitle = "Shows live VoiceState, VAD probability, noise floor & false barge-in count.",
                checked = debugOverlay,
                onCheckedChange = { JarvisPreferences.showVoiceDebugOverlay.set(it) }
            )
        }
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
