package com.example.gemini.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.gemini.data.jarvis.JarvisPreferences
import com.example.gemini.data.live.AuraLiveVoiceManager
import com.example.gemini.data.live.OwnerVoiceManager
import com.example.gemini.data.live.VoskModelManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * "Hey Google"-style 3-phrase Owner Voice Match enrollment, Live Verification Test,
 * and Strict / Balanced / Relaxed threshold selector ported from Playlist/Part 7.
 */
@Composable
fun VoiceEnrollmentDialog(
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val isModelReady by VoskModelManager.isModelReady.collectAsState()
    val isSpeakerModelReady by VoskModelManager.isSpeakerModelReady.collectAsState()
    val voskStatus by VoskModelManager.statusMessage.collectAsState()
    val respondOnlyToMe by JarvisPreferences.respondOnlyToMyVoice.state.collectAsState()
    val savedThreshold by JarvisPreferences.ownerVoiceThreshold.state.collectAsState()
    val savedSamplesJson by JarvisPreferences.ownerVoiceSamplesJson.state.collectAsState()
    val savedEmbedding by JarvisPreferences.enrolledVoiceEmbedding.state.collectAsState()

    val isLiveSessionActive = remember { AuraLiveVoiceManager.isLive() }
    val modelsReady = isModelReady && isSpeakerModelReady
    val existingEnrolled = remember(savedSamplesJson, savedEmbedding) {
        OwnerVoiceManager.hasEnrolledProfile()
    }
    val savedSampleCount = remember(savedSamplesJson, savedEmbedding) {
        OwnerVoiceManager.enrolledSampleCount()
    }

    val recordedSamples = remember {
        mutableStateListOf<FloatArray>().apply {
            addAll(OwnerVoiceManager.loadSampleVectors())
        }
    }
    var currentStepIndex by remember {
        mutableIntStateOf(recordedSamples.size.coerceAtMost(OwnerVoiceManager.REQUIRED_ENROLL_SAMPLES - 1))
    }
    var isRecordingEnroll by remember { mutableStateOf(false) }
    var isProcessingEnroll by remember { mutableStateOf(false) }
    var enrollFeedback by remember { mutableStateOf("") }
    var liveMicAmp by remember { mutableFloatStateOf(0f) }

    var isTestingVoice by remember { mutableStateOf(false) }
    var isVerifyingTest by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<OwnerVoiceManager.VerificationResult?>(null) }
    var testMessage by remember { mutableStateOf("") }

    val enrollStopFlag = remember { AtomicBoolean(false) }
    val testStopFlag = remember { AtomicBoolean(false) }

    DisposableEffect(Unit) {
        VoskModelManager.init(context)
        onDispose {
            enrollStopFlag.set(true)
            testStopFlag.set(true)
        }
    }

    Dialog(
        onDismissRequest = {
            enrollStopFlag.set(true)
            testStopFlag.set(true)
            onDismiss()
        },
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 20.dp),
            shape = RoundedCornerShape(24.dp),
            color = Color(0xFFFFFFFF),
            tonalElevation = 8.dp
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(20.dp)
            ) {
                // Header
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Voice Match Setup",
                            fontSize = 19.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFF1A1A1A)
                        )
                        Text(
                            text = if (modelsReady) "Offline Kaldi 128-d Biometrics Ready" else voskStatus,
                            fontSize = 11.5.sp,
                            color = if (modelsReady) Color(0xFF1E8E3E) else Color(0xFFB26A00)
                        )
                    }
                    IconButton(onClick = {
                        enrollStopFlag.set(true)
                        testStopFlag.set(true)
                        onDismiss()
                    }) {
                        Icon(Icons.Default.Close, contentDescription = "Close", tint = Color(0xFF4A4A4F))
                    }
                }

                if (isLiveSessionActive) {
                    Spacer(Modifier.height(10.dp))
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = Color(0xFFFFF4E5),
                        border = BorderStroke(1.dp, Color(0xFFFFCC80)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "Live Voice session chal raha hai — pehle session band karein phir sample record karein.",
                            fontSize = 12.sp,
                            color = Color(0xFF7A4100),
                            modifier = Modifier.padding(12.dp)
                        )
                    }
                }

                Spacer(Modifier.height(12.dp))

                // Master Toggle + Status Card
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = Color(0xFFF6F7FA),
                    border = BorderStroke(1.dp, Color(0x14000000)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
                            Text(
                                text = "Respond Only To My Voice",
                                fontSize = 14.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = Color(0xFF1A1A1A)
                            )
                            Text(
                                text = if (existingEnrolled) {
                                    "Enrolled ($savedSampleCount/3 samples) — sirf aapki awaaz par wake & reply karega"
                                } else {
                                    "Abhi voiceprint save nahi hai. Neeche 3 samples record karein."
                                },
                                fontSize = 11.5.sp,
                                lineHeight = 15.sp,
                                color = Color(0xFF5F6368)
                            )
                        }
                        Switch(
                            checked = respondOnlyToMe,
                            onCheckedChange = { enabled ->
                                if (enabled && !OwnerVoiceManager.hasEnrolledProfile()) {
                                    enrollFeedback = "Pehle neeche 3 voice samples record karein."
                                } else {
                                    JarvisPreferences.respondOnlyToMyVoice.set(enabled)
                                }
                            }
                        )
                    }
                }

                Spacer(Modifier.height(14.dp))

                // Step-by-Step 3-Phrase Training Card
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = Color(0xFFF8F9FD),
                    border = BorderStroke(1.dp, Color(0xFF2F6FED).copy(alpha = 0.22f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Train Your Voice (3 Steps)",
                                fontSize = 14.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = Color(0xFF1A1A1A)
                            )
                            Text(
                                text = "${recordedSamples.size.coerceAtMost(3)}/3 Saved",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (recordedSamples.size >= 3) Color(0xFF1E8E3E) else Color(0xFF2F6FED)
                            )
                        }

                        Spacer(Modifier.height(8.dp))

                        // Step indicators
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            repeat(OwnerVoiceManager.REQUIRED_ENROLL_SAMPLES) { idx ->
                                val done = idx < recordedSamples.size
                                val active = idx == currentStepIndex && recordedSamples.size < 3
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = when {
                                        done -> Color(0xFF1E8E3E).copy(alpha = 0.14f)
                                        active -> Color(0xFF2F6FED).copy(alpha = 0.14f)
                                        else -> Color(0xFFECEEF3)
                                    },
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable(enabled = !isRecordingEnroll && !isTestingVoice) {
                                            currentStepIndex = idx
                                        }
                                ) {
                                    Row(
                                        modifier = Modifier.padding(vertical = 7.dp, horizontal = 6.dp),
                                        horizontalArrangement = Arrangement.Center,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        if (done) {
                                            Icon(
                                                Icons.Default.Check,
                                                contentDescription = null,
                                                tint = Color(0xFF1E8E3E),
                                                modifier = Modifier.size(14.dp)
                                            )
                                            Spacer(Modifier.width(4.dp))
                                        }
                                        Text(
                                            text = "Sample ${idx + 1}",
                                            fontSize = 11.5.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = when {
                                                done -> Color(0xFF1E8E3E)
                                                active -> Color(0xFF2F6FED)
                                                else -> Color(0xFF5F6368)
                                            }
                                        )
                                    }
                                }
                            }
                        }

                        Spacer(Modifier.height(10.dp))

                        val promptText = OwnerVoiceManager.ENROLLMENT_PROMPTS[
                            currentStepIndex.coerceIn(0, OwnerVoiceManager.ENROLLMENT_PROMPTS.lastIndex)
                        ]
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = Color(0xFFFFFFFF),
                            border = BorderStroke(1.dp, Color(0x14000000)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.padding(12.dp)) {
                                Text(
                                    text = "Apni natural / dheemi awaaz mein bolein:",
                                    fontSize = 11.sp,
                                    color = Color(0xFF6B7280)
                                )
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    text = "\"$promptText\"",
                                    fontSize = 14.5.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = Color(0xFF111827),
                                    lineHeight = 20.sp
                                )
                            }
                        }

                        if (isRecordingEnroll || isTestingVoice) {
                            Spacer(Modifier.height(8.dp))
                            LinearProgressIndicator(
                                progress = { liveMicAmp.coerceIn(0.05f, 1f) },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(6.dp)
                                    .clip(RoundedCornerShape(3.dp)),
                                color = Color(0xFF2F6FED),
                                trackColor = Color(0xFFE5E7EB)
                            )
                        }

                        Spacer(Modifier.height(10.dp))

                        Button(
                            enabled = modelsReady && !isLiveSessionActive && !isProcessingEnroll && !isTestingVoice,
                            onClick = {
                                if (isRecordingEnroll) {
                                    enrollStopFlag.set(true)
                                } else {
                                    enrollStopFlag.set(false)
                                    isRecordingEnroll = true
                                    enrollFeedback = "Sun raha hoon... Phrase ${currentStepIndex + 1} bolein, phir Stop dabayein."
                                    scope.launch {
                                        val pcm = AuraLiveVoiceManager.recordVoiceMatchAudio(
                                            context = context,
                                            stopFlag = enrollStopFlag,
                                            maxDurationMs = 3600L,
                                            onAmplitude = { amp -> liveMicAmp = amp }
                                        )
                                        isRecordingEnroll = false
                                        liveMicAmp = 0f
                                        if (pcm == null || pcm.size < 16000 * 2 * 2 / 5) {
                                            enrollFeedback = "Awaaz bahut chhoti thi (min 0.4s bolein). Dubara try karein."
                                            return@launch
                                        }
                                        isProcessingEnroll = true
                                        enrollFeedback = "128-d voiceprint extract ho raha hai..."
                                        val vec = withContext(Dispatchers.Default) {
                                            OwnerVoiceManager.extractSpeakerVector(pcm)
                                        }
                                        isProcessingEnroll = false
                                        if (vec != null) {
                                            val idx = currentStepIndex.coerceIn(0, OwnerVoiceManager.REQUIRED_ENROLL_SAMPLES - 1)
                                            if (idx < recordedSamples.size) {
                                                recordedSamples[idx] = vec
                                            } else {
                                                recordedSamples.add(vec)
                                            }
                                            OwnerVoiceManager.saveEnrolledSamples(recordedSamples.toList())
                                            if (recordedSamples.size >= OwnerVoiceManager.REQUIRED_ENROLL_SAMPLES) {
                                                JarvisPreferences.respondOnlyToMyVoice.set(true)
                                                enrollFeedback = "3/3 samples complete! Owner Voice Match ON ho gaya hai."
                                            } else {
                                                currentStepIndex = recordedSamples.size
                                                enrollFeedback = "Sample ${idx + 1} saved! Ab Sample ${currentStepIndex + 1} record karein."
                                            }
                                        } else {
                                            enrollFeedback = "Clear speech detect nahi hui. Mic ke thoda paas ya saaf bolein."
                                        }
                                    }
                                }
                            },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (isRecordingEnroll) Color(0xFFD93025) else Color(0xFF2F6FED)
                            ),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(
                                imageVector = if (isRecordingEnroll) Icons.Default.GraphicEq else Icons.Default.Mic,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = when {
                                    isProcessingEnroll -> "Processing Voiceprint..."
                                    isRecordingEnroll -> "Stop & Save Sample ${currentStepIndex + 1}"
                                    recordedSamples.size >= 3 -> "Re-Record Sample ${currentStepIndex + 1}"
                                    else -> "Record Sample ${currentStepIndex + 1}"
                                },
                                fontSize = 13.5.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }

                        if (enrollFeedback.isNotBlank()) {
                            Spacer(Modifier.height(6.dp))
                            Text(
                                text = enrollFeedback,
                                fontSize = 12.sp,
                                color = Color(0xFF1F2937),
                                lineHeight = 16.sp
                            )
                        }
                    }
                }

                Spacer(Modifier.height(14.dp))

                // Live Test Card (Part 7 parity)
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = Color(0xFFF6F7FA),
                    border = BorderStroke(1.dp, Color(0x14000000)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Text(
                            text = "Live Recognition Test",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Color(0xFF1A1A1A)
                        )
                        Text(
                            text = "Test karein ki Aura aapki awaaz pehchan raha hai aur kisi aur ko reject karta hai.",
                            fontSize = 11.5.sp,
                            color = Color(0xFF5F6368)
                        )
                        Spacer(Modifier.height(10.dp))

                        OutlinedButton(
                            enabled = modelsReady && !isLiveSessionActive && !isRecordingEnroll && !isVerifyingTest && existingEnrolled,
                            onClick = {
                                if (isTestingVoice) {
                                    testStopFlag.set(true)
                                } else {
                                    testStopFlag.set(false)
                                    isTestingVoice = true
                                    testResult = null
                                    testMessage = "Kuch bhi bolein (1-2 sec), phir Stop & Verify dabayein..."
                                    scope.launch {
                                        val pcm = AuraLiveVoiceManager.recordVoiceMatchAudio(
                                            context = context,
                                            stopFlag = testStopFlag,
                                            maxDurationMs = 3200L,
                                            onAmplitude = { amp -> liveMicAmp = amp }
                                        )
                                        isTestingVoice = false
                                        liveMicAmp = 0f
                                        if (pcm == null || pcm.size < 16000 * 2 * 2 / 5) {
                                            testMessage = "Recording bahut chhoti thi — 1-2 second bolein."
                                            return@launch
                                        }
                                        isVerifyingTest = true
                                        val res = withContext(Dispatchers.Default) {
                                            OwnerVoiceManager.verifySpeakerAudio(pcm)
                                        }
                                        isVerifyingTest = false
                                        testResult = res
                                        testMessage = ""
                                    }
                                }
                            },
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(
                                1.dp,
                                if (isTestingVoice) Color(0xFFD97706) else Color(0xFF2F6FED)
                            ),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(
                                imageVector = Icons.Default.VerifiedUser,
                                contentDescription = null,
                                tint = if (isTestingVoice) Color(0xFFD97706) else Color(0xFF2F6FED),
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = when {
                                    isVerifyingTest -> "Verifying Voice..."
                                    isTestingVoice -> "Stop & Verify Now"
                                    else -> "Test Voice Match (Speak Now)"
                                },
                                color = if (isTestingVoice) Color(0xFFD97706) else Color(0xFF2F6FED),
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }

                        if (testMessage.isNotBlank()) {
                            Spacer(Modifier.height(6.dp))
                            Text(testMessage, fontSize = 11.5.sp, color = Color(0xFF4B5563))
                        }

                        testResult?.let { res ->
                            Spacer(Modifier.height(10.dp))
                            val bg = if (res.isMatch) Color(0xFFE6F4EA) else Color(0xFFFCE8E6)
                            val fg = if (res.isMatch) Color(0xFF137333) else Color(0xFFC5221F)
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = bg,
                                border = BorderStroke(1.dp, fg.copy(alpha = 0.35f)),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(modifier = Modifier.padding(12.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Box(
                                            modifier = Modifier
                                                .size(24.dp)
                                                .clip(CircleShape)
                                                .background(fg),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Icon(
                                                imageVector = if (res.isMatch) Icons.Default.Check else Icons.Default.Warning,
                                                contentDescription = null,
                                                tint = Color.White,
                                                modifier = Modifier.size(14.dp)
                                            )
                                        }
                                        Spacer(Modifier.width(8.dp))
                                        Text(
                                            text = if (res.isMatch) {
                                                "VERIFIED: OWNER (${res.similarityPercent}% MATCH)"
                                            } else {
                                                "REJECTED: UNKNOWN VOICE (${res.similarityPercent}% MATCH)"
                                            },
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = fg
                                        )
                                    }
                                    Spacer(Modifier.height(4.dp))
                                    Text(
                                        text = if (res.isMatch) {
                                            "Awaaz match ho gayi! (Distance: ${String.format(Locale.US, "%.2f", res.distance)}, Threshold: ${res.threshold})"
                                        } else {
                                            "Doosri awaaz detect hui — Aura isse ignore karega. (Distance: ${String.format(Locale.US, "%.2f", res.distance)}, Threshold: ${res.threshold})"
                                        },
                                        fontSize = 11.5.sp,
                                        color = fg
                                    )
                                }
                            }
                        }
                    }
                }

                Spacer(Modifier.height(14.dp))

                // 3 Sensitivity Presets (Strict / Balanced / Relaxed)
                Text(
                    text = "Voice Match Sensitivity",
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color(0xFF1A1A1A)
                )
                Spacer(Modifier.height(6.dp))
                val activePreset = OwnerVoiceManager.SensitivityPreset.fromThreshold(savedThreshold)
                OwnerVoiceManager.SensitivityPreset.entries.forEach { preset ->
                    val selected = preset == activePreset
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = if (selected) Color(0xFF2F6FED).copy(alpha = 0.08f) else Color(0xFFF6F7FA),
                        border = BorderStroke(
                            1.dp,
                            if (selected) Color(0xFF2F6FED).copy(alpha = 0.45f) else Color(0x12000000)
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 3.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .clickable {
                                JarvisPreferences.ownerVoiceThreshold.set(preset.threshold)
                                JarvisPreferences.ownerVoiceSensitivityPreset.set(preset.id)
                            }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = selected,
                                onClick = {
                                    JarvisPreferences.ownerVoiceThreshold.set(preset.threshold)
                                    JarvisPreferences.ownerVoiceSensitivityPreset.set(preset.id)
                                }
                            )
                            Spacer(Modifier.width(6.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "${preset.label} (${preset.threshold})",
                                    fontSize = 13.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (selected) Color(0xFF2F6FED) else Color(0xFF1A1A1A)
                                )
                                Text(
                                    text = preset.subtitle,
                                    fontSize = 11.sp,
                                    color = Color(0xFF5F6368)
                                )
                            }
                        }
                    }
                }

                Spacer(Modifier.height(12.dp))

                // Reset + Done buttons
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedButton(
                        enabled = existingEnrolled && !isRecordingEnroll && !isTestingVoice,
                        onClick = {
                            recordedSamples.clear()
                            currentStepIndex = 0
                            testResult = null
                            testMessage = ""
                            AuraLiveVoiceManager.clearVoiceEnrollment()
                            enrollFeedback = "Voiceprint reset ho gaya."
                        },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                        border = BorderStroke(1.dp, Color(0xFFD93025).copy(alpha = 0.45f)),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Reset Voiceprint", color = Color(0xFFD93025), fontSize = 12.5.sp)
                    }
                    Button(
                        onClick = {
                            enrollStopFlag.set(true)
                            testStopFlag.set(true)
                            onDismiss()
                        },
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Done", fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}
