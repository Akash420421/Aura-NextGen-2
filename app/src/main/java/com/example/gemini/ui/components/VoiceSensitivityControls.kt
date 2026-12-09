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
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.gemini.data.jarvis.JarvisPreferences
import com.example.gemini.data.live.AuraLiveVoiceManager
import com.example.gemini.data.live.OwnerVoiceManager
import com.example.gemini.data.live.VoiceConfig

/**
 * Reusable Voice & Mic Sensitivity controls shared across Settings -> Jarvis -> Live API,
 * Settings -> Jarvis -> Listening, and the Voice screen quick sheet.
 */
@Composable
fun MicSensitivityControls(modifier: Modifier = Modifier) {
    val softBoost by JarvisPreferences.softSpeechBoostEnabled.state.collectAsState()
    val noiseFilterId by JarvisPreferences.noiseFilterStrength.state.collectAsState()
    val respondOnlyToMe by JarvisPreferences.respondOnlyToMyVoice.state.collectAsState()
    val ownerSamplesJson by JarvisPreferences.ownerVoiceSamplesJson.state.collectAsState()
    val enrolledEmb by JarvisPreferences.enrolledVoiceEmbedding.state.collectAsState()
    val ownerThreshold by JarvisPreferences.ownerVoiceThreshold.state.collectAsState()
    val voskWakeOn by JarvisPreferences.voskWakeWordEnabled.state.collectAsState()
    val readPrivateNotifs by JarvisPreferences.readPrivateNotifications.state.collectAsState()
    val offerResume by JarvisPreferences.offerResumeAfterInterrupt.state.collectAsState()
    val autoSkipAds by JarvisPreferences.autoSkipAdReels.state.collectAsState()
    val excludedApps by JarvisPreferences.excludedNotificationApps.state.collectAsState()

    var showEnrollmentDialog by remember { mutableStateOf(false) }
    val isEnrolled = remember(ownerSamplesJson, enrolledEmb) { OwnerVoiceManager.hasEnrolledProfile() }
    val sampleCount = remember(ownerSamplesJson, enrolledEmb) { OwnerVoiceManager.enrolledSampleCount() }
    val activePreset = OwnerVoiceManager.SensitivityPreset.fromThreshold(ownerThreshold)

    if (showEnrollmentDialog) {
        VoiceEnrollmentDialog(onDismiss = { showEnrollmentDialog = false })
    }

    Column(modifier = modifier.fillMaxWidth()) {
        VoiceToggleRow(
            title = "Soft & Quiet Speech Pickup",
            subtitle = "Dheemi awaaz bhi bina chillaye turant sunta hai, aur khansi, chillahat ya bekar shor ignore karta hai.",
            checked = softBoost,
            onCheckedChange = {
                JarvisPreferences.softSpeechBoostEnabled.set(it)
                AuraLiveVoiceManager.refreshVadSettings()
            }
        )

        Spacer(Modifier.height(10.dp))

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

        // Part 7 Owner Voice Match (128-d Biometrics + Strict / Balanced / Relaxed + 3-Step Setup)
        VoiceToggleRow(
            title = "Respond only to my voice (Voice Match)",
            subtitle = if (isEnrolled) {
                "Enrolled ($sampleCount/3 samples) · Mode: ${activePreset.label} — rejects other speakers."
            } else {
                "Teach Aura your voice in 3 quick phrases so only you can activate or command it."
            },
            checked = respondOnlyToMe,
            onCheckedChange = { enabled ->
                if (enabled && !isEnrolled) {
                    showEnrollmentDialog = true
                } else {
                    JarvisPreferences.respondOnlyToMyVoice.set(enabled)
                }
            }
        )

        Spacer(Modifier.height(6.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OwnerVoiceManager.SensitivityPreset.entries.forEach { preset ->
                val selected = preset == activePreset
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
                    border = BorderStroke(
                        1.dp,
                        if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline.copy(alpha = 0.25f)
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(10.dp))
                        .clickable {
                            JarvisPreferences.ownerVoiceThreshold.set(preset.threshold)
                            JarvisPreferences.ownerVoiceSensitivityPreset.set(preset.id)
                        }
                ) {
                    Text(
                        text = preset.label,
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

        Spacer(Modifier.height(6.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Button(
                onClick = { showEnrollmentDialog = true },
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.weight(1f)
            ) {
                Text(
                    if (isEnrolled) "Train / Test Voice Match" else "Setup Voice Match (3 Steps)",
                    fontSize = 11.5.sp,
                    maxLines = 1
                )
            }
            if (isEnrolled) {
                OutlinedButton(
                    onClick = { AuraLiveVoiceManager.clearVoiceEnrollment() },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Text("Reset", fontSize = 11.5.sp, maxLines = 1)
                }
            }
        }

        Spacer(Modifier.height(8.dp))

        VoiceToggleRow(
            title = "Offline Vosk wake standby",
            subtitle = "Uses offline Vosk + Owner Voice Match when Wake Phrase trigger is enabled.",
            checked = voskWakeOn,
            onCheckedChange = { JarvisPreferences.voskWakeWordEnabled.set(it) }
        )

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
