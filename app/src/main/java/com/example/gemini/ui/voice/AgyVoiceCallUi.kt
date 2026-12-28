package com.example.gemini.ui.voice

import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.CallEnd
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ClosedCaption
import androidx.compose.material.icons.rounded.ClosedCaptionDisabled
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.Hearing
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.VolumeUp
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import com.example.gemini.data.voice.AgyVoice
import com.example.gemini.data.voice.AgyVoiceCall
import com.example.gemini.data.voice.AgyVoiceCall.AudioOutput
import com.example.gemini.data.voice.AgyVoiceCall.Phase
import com.example.gemini.data.voice.AgyVoicePreferences
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin

private fun rgb(v: Int) = Color(0xFF000000.toInt() or v)
private val CallRed = Color(0xFFDC2626)
private val Ink = Color(0xFF111111)
private val MutedInk = Color(0xFF71717A)
private val SoftSurface = Color(0xFFF4F4F2)
private val HairlineBorder = BorderStroke(0.6.dp, Color(0x14000000))

/** "01:23" (or "1:02:03") since the voice agent picked up; null before that. */
@Composable
private fun rememberCallClock(connectedAt: Long): String? {
    var now by remember { mutableLongStateOf(android.os.SystemClock.elapsedRealtime()) }
    LaunchedEffect(connectedAt) {
        while (connectedAt > 0) {
            now = android.os.SystemClock.elapsedRealtime()
            delay(500)
        }
    }
    if (connectedAt <= 0) return null
    val s = ((now - connectedAt) / 1000).coerceAtLeast(0)
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, (s / 60) % 60, s % 60) else "%02d:%02d".format(s / 60, s % 60)
}

private fun statusLine(st: AgyVoiceCall.State, agentWorking: Boolean): String = when (st.phase) {
    Phase.CONNECTING -> st.statusText.ifBlank { "Connecting…" }
    Phase.RECONNECTING -> if (st.statusText.startsWith("Switching")) st.statusText
        else if (st.maxAttempts > 0) "Reconnecting… (${st.attempt}/${st.maxAttempts})" else "Reconnecting…"
    Phase.ENDING -> "Ending…"
    Phase.FAILED -> "Call ended"
    Phase.IDLE -> ""
    Phase.LIVE -> when {
        st.muted -> "You're muted"
        st.agentSpeaking -> "${st.voice} is speaking · talk to interrupt"
        st.userSpeaking -> "Listening…"
        agentWorking -> "The agent is working on it…"
        else -> "Listening"
    }
}

/**
 * The full-screen call (shown while a call runs and is not minimized). Back minimizes it to [AgyVoiceCallPill].
 * [agentWorking]: the call's chat is running a turn right now.
 */
@Composable
fun AgyVoiceCallScreen(agentWorking: Boolean, onOpenAgySettings: () -> Unit) {
    val st by AgyVoiceCall.state.collectAsState()
    if (!st.active || st.minimized) return
    var panel by remember { mutableStateOf<CallPanel?>(null) }
    fun dismiss() {
        when {
            panel != null -> panel = null
            st.phase == Phase.FAILED -> AgyVoiceCall.end()
            else -> AgyVoiceCall.setMinimized(true)
        }
    }
    Dialog(
        onDismissRequest = ::dismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false, dismissOnClickOutside = false)
    ) {
        CallContent(st, agentWorking, onOpenAgySettings, panel, { panel = it }, ::dismiss)
    }
}

private enum class CallPanel { VOICES, PICKER, LOG }

@Composable
private fun CallContent(
    st: AgyVoiceCall.State,
    agentWorking: Boolean,
    onOpenAgySettings: () -> Unit,
    panel: CallPanel?,
    show: (CallPanel?) -> Unit,
    dismiss: () -> Unit
) {
    val context = LocalContext.current
    val voice = AgyVoicePreferences.voiceOf(st.voice)
    val captionsOn by AgyVoicePreferences.captions.collectAsState()
    val clock = rememberCallClock(st.connectedAt)
    val showVoices = panel == CallPanel.VOICES
    val showLog = panel == CallPanel.LOG

    // a call keeps the screen on; a light tap when the agent picks up and when the call drops
    com.example.gemini.ui.components.KeepScreenOn(st.active)
    val haptics = LocalHapticFeedback.current
    var wasLive by remember { mutableStateOf(false) }
    LaunchedEffect(st.phase) {
        if (st.phase == Phase.LIVE && !wasLive) haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        if (st.phase == Phase.FAILED) haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        wasLive = st.phase == Phase.LIVE || wasLive
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(Color.White, Color(0xFFFAFAFA), Color(0xFFF4F4F2))))
    ) {
        Column(
            Modifier.fillMaxSize().systemBarsPadding().padding(horizontal = 20.dp, vertical = 12.dp)
                .then(if (showVoices || showLog) Modifier.clearAndSetSemantics { } else Modifier)
        ) {
            // ---- top bar (original Aura AI minimalist studio header)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(
                    onClick = dismiss,
                    shape = CircleShape,
                    color = Color.White,
                    shadowElevation = 2.5.dp,
                    border = HairlineBorder,
                    modifier = Modifier.size(40.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(Icons.Rounded.KeyboardArrowDown, "Minimize", tint = Ink, modifier = Modifier.size(22.dp))
                    }
                }
                Column(
                    Modifier.weight(1f).padding(horizontal = 12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    val isCodex = st.provider == AgyVoiceCall.Provider.CODEX
                    Text(
                        st.title.ifBlank { if (isCodex) "Codex" else "Aura Call" },
                        color = Ink,
                        fontSize = 16.5.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        if (isCodex) "Codex voice"
                        else "${voice.name}${(if (st.language != AgyVoicePreferences.LANGUAGE_AUTO) " · ${AgyVoicePreferences.languageLabel(st.language)}" else "")}",
                        color = MutedInk,
                        fontSize = 12.sp,
                        maxLines = 1
                    )
                }
                if (clock != null) {
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = SoftSurface,
                        border = HairlineBorder,
                        modifier = Modifier.padding(end = 6.dp)
                    ) {
                        Row(Modifier.padding(horizontal = 10.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                            LiveDot(Ink)
                            Spacer(Modifier.width(6.dp))
                            Text(clock, color = Ink, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
                Surface(
                    onClick = { show(CallPanel.LOG) },
                    shape = CircleShape,
                    color = Color.White,
                    shadowElevation = 2.5.dp,
                    border = HairlineBorder,
                    modifier = Modifier.size(40.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(Icons.Rounded.Info, "Call log", tint = Ink, modifier = Modifier.size(19.dp))
                    }
                }
            }

            // ---- status pill
            Spacer(Modifier.height(16.dp))
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                Surface(
                    shape = RoundedCornerShape(50),
                    color = if (st.phase == Phase.LIVE) Color.White else SoftSurface,
                    shadowElevation = if (st.phase == Phase.LIVE) 1.5.dp else 0.dp,
                    border = HairlineBorder
                ) {
                    Text(
                        statusLine(st, agentWorking),
                        color = if (st.phase == Phase.LIVE) Ink else MutedInk,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .padding(horizontal = 14.dp, vertical = 6.dp)
                            .semantics { if (st.phase != Phase.LIVE) liveRegion = LiveRegionMode.Polite }
                    )
                }
            }

            // ---- original Aura AI acoustic sphere visualizer
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                val side = minOf(maxWidth, maxHeight) * 0.88f
                VoiceOrb(
                    voice = voice, phase = st.phase, muted = st.muted, agentWorking = agentWorking && st.phase == Phase.LIVE,
                    modifier = Modifier.size(side).clearAndSetSemantics { }
                )
            }

            // ---- failure card or captions
            if (st.phase == Phase.FAILED) {
                FailureCard(
                    st,
                    onRetry = { AgyVoiceCall.retry(context) },
                    onUpdate = { AgyVoiceCall.end(); onOpenAgySettings() },
                    onDetails = { show(CallPanel.LOG) },
                    onClose = { AgyVoiceCall.end() }
                )
            } else if (captionsOn) {
                Captions(st, voice, Modifier.fillMaxWidth().height(164.dp))
            } else {
                Spacer(Modifier.height(20.dp))
            }

            // ---- floating soft-3D pure white control dock
            Spacer(Modifier.height(14.dp))
            if (st.phase != Phase.FAILED) {
                Surface(
                    shape = RoundedCornerShape(32.dp),
                    color = Color.White,
                    shadowElevation = 6.dp,
                    border = HairlineBorder,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RoundControl(if (st.muted) Icons.Rounded.MicOff else Icons.Rounded.Mic, if (st.muted) "Unmute" else "Mute", active = st.muted) { AgyVoiceCall.toggleMute() }
                        AudioOutputControl(st)
                        RoundControl(if (captionsOn) Icons.Rounded.ClosedCaption else Icons.Rounded.ClosedCaptionDisabled, "Captions", active = captionsOn, toggledOn = captionsOn) {
                            AgyVoicePreferences.setCaptions(!captionsOn)
                        }
                        if (st.provider != AgyVoiceCall.Provider.CODEX) {
                            RoundControl(Icons.Rounded.Tune, "Voice", active = false) { show(CallPanel.VOICES) }
                        }
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Surface(onClick = { AgyVoiceCall.end() }, shape = CircleShape, color = CallRed, modifier = Modifier.size(54.dp)) {
                                Box(contentAlignment = Alignment.Center) { Icon(Icons.Rounded.CallEnd, "End call", tint = Color.White, modifier = Modifier.size(25.dp)) }
                            }
                            Spacer(Modifier.height(5.dp))
                            Text("End", color = MutedInk, fontSize = 11.sp, fontWeight = FontWeight.Medium, modifier = Modifier.clearAndSetSemantics { })
                        }
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
        }

        // ---- voice & speed panel scrim
        AnimatedVisibility(visible = showVoices, enter = fadeIn(), exit = fadeOut()) {
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.28f)).clearAndSetSemantics { }.clickable(
                interactionSource = remember { MutableInteractionSource() }, indication = null
            ) { show(null) })
        }
        AnimatedVisibility(
            visible = showVoices,
            enter = slideInVertically { it } + fadeIn(),
            exit = slideOutVertically { it } + fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter)
        ) {
            VoicePanel(
                callVoice = st.voice,
                callLanguage = st.language,
                inCall = st.inCall,
                onBrowse = { show(CallPanel.PICKER) }
            ) { show(null) }
        }

        // ---- call log scrim
        AnimatedVisibility(visible = showLog, enter = fadeIn(), exit = fadeOut()) {
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.28f)).clearAndSetSemantics { }.clickable(
                interactionSource = remember { MutableInteractionSource() }, indication = null
            ) { show(null) })
        }
        AnimatedVisibility(
            visible = showLog,
            enter = slideInVertically { it } + fadeIn(),
            exit = slideOutVertically { it } + fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter)
        ) {
            CallLogPanel(st.log) { show(null) }
        }
    }

    if (panel == CallPanel.PICKER) {
        AgyVoicePickerDialog(
            initialVoice = AgyVoicePreferences.voice.value,
            subtitle = "Swipe to hear each voice. The call switches to the one you pick.",
            onChoose = {
                AgyVoicePreferences.setVoice(it)
                AgyVoiceCall.changeVoice(it)
                show(null)
            },
            onDismiss = { show(null) }
        )
    }
}

@Composable
private fun LiveDot(color: Color) {
    val pulse by rememberInfiniteTransition(label = "dot").animateFloat(
        0.35f, 1f, infiniteRepeatable(tween(800), RepeatMode.Reverse), label = "dotA"
    )
    Box(Modifier.size(7.dp).clip(CircleShape).background(color.copy(alpha = pulse)))
}

/**
 * [toggledOn]: for an on/off control, TalkBack reads it as a switch with its state ([a11yLabel] is then its fixed name,
 * where the shown [label] says the state).
 */
@Composable
private fun RoundControl(
    icon: ImageVector,
    label: String,
    active: Boolean,
    toggledOn: Boolean? = null,
    a11yLabel: String = label,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Surface(
            onClick = onClick,
            enabled = enabled,
            shape = CircleShape,
            color = if (active) Ink else SoftSurface,
            border = BorderStroke(0.6.dp, if (active) Ink else Color(0x14000000)),
            modifier = Modifier.size(48.dp).semantics {
                if (toggledOn != null) {
                    role = Role.Switch
                    toggleableState = ToggleableState(toggledOn)
                } else role = Role.Button
            }
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(icon, a11yLabel, tint = if (active) Color.White else Ink, modifier = Modifier.size(21.dp))
            }
        }
        Spacer(Modifier.height(5.dp))
        Text(label, color = MutedInk, fontSize = 11.sp, fontWeight = FontWeight.Medium, maxLines = 1, modifier = Modifier.clearAndSetSemantics { })
    }
}

@Composable
private fun AudioOutputControl(st: AgyVoiceCall.State) {
    val context = LocalContext.current
    val output = st.audioOutput
    val label = output?.label ?: "Audio output"
    val speakerOn = output == AudioOutput.SPEAKER
    val speakerToggle = st.audioOutputs.size == 2 &&
        AudioOutput.EARPIECE in st.audioOutputs && AudioOutput.SPEAKER in st.audioOutputs
    var showOutputs by remember { mutableStateOf(false) }
    val selectOutput: (AudioOutput) -> Unit = { target ->
        if (!AgyVoiceCall.selectAudioOutput(target)) {
            Toast.makeText(context, "Couldn't switch audio output", Toast.LENGTH_SHORT).show()
        }
    }
    Box {
        RoundControl(
            icon = output?.icon ?: Icons.Rounded.VolumeUp,
            label = label,
            active = speakerOn || (!speakerToggle && output != null),
            toggledOn = speakerOn.takeIf { speakerToggle },
            a11yLabel = when {
                speakerToggle -> "Speaker"
                output != null -> "Audio output, ${label}"
                else -> label
            },
            enabled = st.inCall && st.audioOutputs.any { it != output }
        ) {
            if (speakerToggle) selectOutput(if (speakerOn) AudioOutput.EARPIECE else AudioOutput.SPEAKER)
            else showOutputs = true
        }
        DropdownMenu(
            expanded = showOutputs && st.inCall,
            onDismissRequest = { showOutputs = false },
            containerColor = Color.White,
            border = HairlineBorder
        ) {
            st.audioOutputs.forEach { option ->
                val isActive = option == output
                DropdownMenuItem(
                    text = { Text(option.label, fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Normal) },
                    leadingIcon = { Icon(option.icon, contentDescription = null) },
                    trailingIcon = { if (isActive) Icon(Icons.Rounded.Check, contentDescription = null) },
                    colors = MenuDefaults.itemColors(
                        textColor = Ink,
                        leadingIconColor = Ink,
                        trailingIconColor = Ink
                    ),
                    modifier = Modifier.semantics { selected = isActive },
                    onClick = {
                        showOutputs = false
                        if (!isActive) selectOutput(option)
                    }
                )
            }
        }
    }
}

private val AudioOutput.label: String
    get() = when (this) {
        AudioOutput.EARPIECE -> "Earpiece"
        AudioOutput.SPEAKER -> "Speaker"
        AudioOutput.BLUETOOTH -> "Bluetooth"
        AudioOutput.HEADPHONES -> "Headphones"
    }

private val AudioOutput.icon: ImageVector
    get() = when (this) {
        AudioOutput.EARPIECE -> Icons.Rounded.Hearing
        AudioOutput.SPEAKER -> Icons.Rounded.VolumeUp
        AudioOutput.BLUETOOTH -> Icons.Rounded.Bluetooth
        AudioOutput.HEADPHONES -> Icons.Rounded.Headphones
    }

// ------------------------------------------------------------------------------------------------ orb

/**
 * The call's living orb in the voice's colours: it breathes while idle, swells with the voice, ripples when you talk,
 * swirls faster while the agent works, and a ring spins while connecting.
 */
@Composable
private fun VoiceOrb(voice: AgyVoice, phase: Phase, muted: Boolean, agentWorking: Boolean, modifier: Modifier = Modifier) {
    val st by AgyVoiceCall.state.collectAsState()
    val livePhase = when {
        phase == Phase.CONNECTING || phase == Phase.RECONNECTING || phase == Phase.ENDING ->
            com.example.gemini.data.live.AuraLiveVoiceManager.Phase.THINKING
        phase != Phase.LIVE -> com.example.gemini.data.live.AuraLiveVoiceManager.Phase.IDLE
        muted -> com.example.gemini.data.live.AuraLiveVoiceManager.Phase.MUTED
        st.agentSpeaking -> com.example.gemini.data.live.AuraLiveVoiceManager.Phase.SPEAKING
        agentWorking -> com.example.gemini.data.live.AuraLiveVoiceManager.Phase.WORKING
        else -> com.example.gemini.data.live.AuraLiveVoiceManager.Phase.LISTENING
    }
    com.example.gemini.ui.components.AuraOrbView(
        livePhase = livePhase,
        modifier = modifier,
        onOrbTapped = { if (st.phase == Phase.LIVE) AgyVoiceCall.toggleMute() }
    )
}

/** The orb itself, driven by a microphone level and a voice level (0..1). */
@Composable
internal fun OrbCanvas(
    voice: AgyVoice,
    phase: Phase,
    micLevel: Float,
    voiceLevel: Float,
    agentWorking: Boolean = false,
    dimmed: Boolean = false,
    modifier: Modifier = Modifier
) {
    val micA by animateFloatAsState(micLevel, tween(110), label = "mic")
    val outA by animateFloatAsState(voiceLevel, tween(110), label = "out")
    val work by animateFloatAsState(if (agentWorking) 1f else 0f, tween(600), label = "work")
    val dim by animateFloatAsState(if (dimmed) 0.55f else 1f, tween(400), label = "dim")
    var time by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(Unit) {
        val start = withFrameNanos { it }
        while (true) withFrameNanos { time = (it - start) / 1_000_000_000f }
    }
    val connecting = phase == Phase.CONNECTING || phase == Phase.RECONNECTING

    // Original Aura AI monochrome geometric acoustic core + live equalizer bars
    Canvas(modifier.graphicsLayer { alpha = dim }) {
        val c = center
        val coreR = size.minDimension / 2f * 0.44f
        val energy = max(outA, micA * 0.85f)
        val breathe = 1f + 0.025f * sin(time * 2.0f) + 0.10f * energy
        val r = coreR * breathe

        // Soft studio ambient halo
        drawCircle(
            Brush.radialGradient(
                listOf(Color(0xFF111111).copy(alpha = 0.08f + 0.09f * energy), Color.Transparent),
                center = c,
                radius = r * 2.15f
            ),
            radius = r * 2.15f,
            center = c
        )

        // Precision concentric acoustic rings
        for (i in 0 until 3) {
            val baseRing = coreR * (1.28f + i * 0.28f)
            val ripple = if (energy > 0.03f || connecting) {
                val p = ((time * (if (connecting) 0.55f else 0.95f)) + i / 3f) % 1f
                baseRing + p * coreR * 0.25f
            } else {
                baseRing + sin(time * 1.4f + i) * 3f
            }
            val ringAlpha = (0.18f - i * 0.045f + energy * 0.14f).coerceIn(0.05f, 0.36f)
            drawCircle(
                color = Ink.copy(alpha = ringAlpha),
                radius = ripple,
                center = c,
                style = Stroke(width = 1.25.dp.toPx())
            )
        }

        // Rotating arc while connecting or agent working
        if (connecting || work > 0.1f) {
            spinner(c, r * 1.22f, time * if (connecting) 1.1f else 0.8f, Ink)
        }

        // Sculpted obsidian centerpiece sphere
        drawCircle(
            Brush.radialGradient(
                listOf(Color(0xFF2B2B30), Color(0xFF111111), Color(0xFF0A0A0C)),
                center = c - Offset(r * 0.28f, r * 0.28f),
                radius = r * 1.55f
            ),
            radius = r,
            center = c
        )

        // Subtle rim stroke
        drawCircle(
            color = Color.White.copy(alpha = 0.12f),
            radius = r - 1.dp.toPx(),
            center = c,
            style = Stroke(width = 1.dp.toPx())
        )

        // Live 5-bar precision equalizer inside sphere
        val barCount = 5
        val spacing = r * 0.22f
        val barW = r * 0.095f
        val maxBarH = r * 0.88f
        val minBarH = r * 0.18f
        for (idx in 0 until barCount) {
            val weight = when (idx) {
                2 -> 1.0f
                1, 3 -> 0.72f
                else -> 0.44f
            }
            val osc = 0.5f + 0.5f * sin(time * (4.2f + idx * 1.1f) + idx * 1.4f)
            val level = (0.14f + energy * 0.95f * (0.45f + 0.55f * osc) + work * 0.25f * osc) * weight
            val barH = (minBarH + (maxBarH - minBarH) * level).coerceAtMost(maxBarH)
            val x = c.x + (idx - (barCount - 1) / 2f) * spacing
            drawLine(
                color = Color.White.copy(alpha = if (dimmed) 0.55f else 0.95f),
                start = Offset(x, c.y - barH / 2f),
                end = Offset(x, c.y + barH / 2f),
                strokeWidth = barW,
                cap = StrokeCap.Round
            )
        }
    }
}

private fun blobPath(c: Offset, r: Float, t: Float, amp: Float, seed: Float): Path {
    val n = 72
    val pts = Array(n) { k ->
        val a = (2 * PI * k / n).toFloat()
        val wobble = 0.55f * sin(3 * a + t * 1.3f + seed) + 0.30f * sin(5 * a - t * 1.7f + seed * 2f) + 0.35f * sin(2 * a + t * 0.7f - seed)
        val rr = r * (1f + amp * wobble)
        Offset(c.x + rr * cos(a), c.y + rr * sin(a))
    }
    val path = Path()
    val mid = { a: Offset, b: Offset -> Offset((a.x + b.x) / 2f, (a.y + b.y) / 2f) }
    path.moveTo(mid(pts[n - 1], pts[0]).x, mid(pts[n - 1], pts[0]).y)
    for (k in 0 until n) {
        val p = pts[k]
        val m = mid(p, pts[(k + 1) % n])
        path.quadraticTo(p.x, p.y, m.x, m.y)
    }
    path.close()
    return path
}

private fun DrawScope.spinner(c: Offset, r: Float, t: Float, color: Color) {
    drawArc(
        color = color.copy(alpha = 0.85f),
        startAngle = (t * 260f) % 360f, sweepAngle = 70f, useCenter = false,
        topLeft = c - Offset(r, r), size = Size(r * 2, r * 2),
        style = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round)
    )
}

// ------------------------------------------------------------------------------------------------ captions

@Composable
private fun Captions(st: AgyVoiceCall.State, voice: AgyVoice, modifier: Modifier) {
    val list = rememberLazyListState()
    val last = st.lines.lastOrNull()
    LaunchedEffect(st.lines.size, last?.text?.length) {
        if (st.lines.isNotEmpty()) list.animateScrollToItem(st.lines.lastIndex)
    }
    if (st.lines.isEmpty()) {
        Box(modifier, contentAlignment = Alignment.Center) {
            Text(
                if (st.phase == Phase.LIVE) "Speak naturally — Aura listens and works live." else "",
                color = MutedInk, fontSize = 13.sp, textAlign = TextAlign.Center, modifier = Modifier.padding(horizontal = 24.dp)
            )
        }
        return
    }
    LazyColumn(
        state = list,
        modifier = modifier
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .drawWithContent {
                drawContent()
                drawRect(Brush.verticalGradient(0f to Color.Transparent, 0.3f to Color.Black, 1f to Color.Black), blendMode = BlendMode.DstIn)
            },
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        items(st.lines, key = { it.key }) { line ->
            val user = line.role == AgyVoiceCall.Role.USER
            Column(Modifier.fillMaxWidth(), horizontalAlignment = if (user) Alignment.End else Alignment.Start) {
                Text(
                    if (user) "You" else voice.name,
                    color = MutedInk,
                    fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 4.dp)
                )
                Spacer(Modifier.height(2.dp))
                if (user) {
                    Surface(shape = RoundedCornerShape(14.dp), color = SoftSurface) {
                        Text(
                            line.text,
                            color = Ink,
                            fontSize = 13.5.sp,
                            lineHeight = 18.sp,
                            fontStyle = if (line.interim) FontStyle.Italic else FontStyle.Normal,
                            textAlign = TextAlign.End,
                            modifier = Modifier.widthIn(max = 290.dp).padding(horizontal = 12.dp, vertical = 7.dp)
                        )
                    }
                } else {
                    Text(
                        line.text,
                        color = Ink,
                        fontSize = 15.sp,
                        lineHeight = 20.sp,
                        fontStyle = if (line.interim) FontStyle.Italic else FontStyle.Normal,
                        textAlign = TextAlign.Start,
                        modifier = Modifier.widthIn(max = 310.dp).padding(horizontal = 4.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun FailureCard(st: AgyVoiceCall.State, onRetry: () -> Unit, onUpdate: () -> Unit, onDetails: () -> Unit, onClose: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(22.dp),
        color = Color.White,
        shadowElevation = 4.dp,
        border = HairlineBorder,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(18.dp)) {
            Text("The call couldn't continue", color = Ink, fontWeight = FontWeight.Bold, fontSize = 15.5.sp, modifier = Modifier.semantics { heading() })
            Spacer(Modifier.height(6.dp))
            Text(st.error ?: "Something went wrong.", color = MutedInk, fontSize = 13.sp, lineHeight = 18.sp)
            Spacer(Modifier.height(14.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (st.problem == AgyVoiceCall.Problem.UPDATE_AGY) {
                    Surface(onClick = onUpdate, shape = RoundedCornerShape(50), color = Ink) {
                        Text("Update agy", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 9.dp))
                    }
                } else {
                    Surface(onClick = onRetry, shape = RoundedCornerShape(50), color = Ink) {
                        Text("Try again", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 9.dp))
                    }
                }
                Surface(onClick = onDetails, shape = RoundedCornerShape(50), color = SoftSurface) {
                    Text("Details", color = Ink, fontWeight = FontWeight.Medium, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 9.dp))
                }
                Surface(onClick = onClose, shape = RoundedCornerShape(50), color = SoftSurface) {
                    Text("Close", color = Ink, fontWeight = FontWeight.Medium, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 9.dp))
                }
            }
        }
    }
}

// ------------------------------------------------------------------------------------------------ voice & speed

@Composable
private fun VoicePanel(callVoice: String, callLanguage: String, inCall: Boolean, onBrowse: () -> Unit, onClose: () -> Unit) {
    val context = LocalContext.current
    // tapping a voice only marks it and plays its sample (to compare them); the call switches on "Switch to …"
    var marked by remember(callVoice) { mutableStateOf(callVoice) }
    var markedLanguage by remember(callLanguage) { mutableStateOf(callLanguage) }
    val speed by AgyVoicePreferences.speed.collectAsState()
    val samplePlaying by com.example.gemini.data.voice.AgyVoicePreview.playing.collectAsState()
    val sampleLoading by com.example.gemini.data.voice.AgyVoicePreview.loading.collectAsState()
    DisposableEffect(Unit) { onDispose { com.example.gemini.data.voice.AgyVoicePreview.stop() } }
    Surface(
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        color = Color.White,
        shadowElevation = 10.dp,
        modifier = Modifier.fillMaxWidth().pointerInput(Unit) { detectTapGestures {} }
    ) {
        Column(Modifier.systemBarsPadding().verticalScroll(androidx.compose.foundation.rememberScrollState()).padding(horizontal = 20.dp, vertical = 14.dp)) {
            Box(Modifier.align(Alignment.CenterHorizontally).size(width = 36.dp, height = 4.dp).clip(RoundedCornerShape(2.dp)).background(Color(0xFFE4E4E7)))
            Spacer(Modifier.height(14.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Voice", color = Ink, fontWeight = FontWeight.Bold, fontSize = 16.5.sp, modifier = Modifier.weight(1f).semantics { heading() })
                Text(
                    "Browse voices", color = MutedInk, fontSize = 13.sp, fontWeight = FontWeight.Medium,
                    modifier = Modifier.clip(RoundedCornerShape(50)).clickable(role = Role.Button, onClick = onBrowse).padding(horizontal = 8.dp, vertical = 4.dp)
                )
            }
            Text(
                if (inCall) "Tap to preview, then apply to switch." else "Tap to preview a voice.",
                color = MutedInk, fontSize = 12.sp
            )
            Spacer(Modifier.height(10.dp))
            AgyVoicePreferences.voices.chunked(3).forEach { row ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    row.forEach { v ->
                        val on = v.name == marked
                        val inUse = v.name == callVoice
                        Surface(
                            onClick = {
                                marked = v.name
                                com.example.gemini.data.voice.AgyVoicePreview.play(context, v.name)
                            },
                            shape = RoundedCornerShape(14.dp),
                            color = if (on) Ink else SoftSurface,
                            border = BorderStroke(0.6.dp, if (on) Ink else Color(0x12000000)),
                            modifier = Modifier.weight(1f).semantics { selected = on; role = Role.RadioButton }
                        ) {
                            Column(Modifier.padding(10.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Box(Modifier.size(10.dp).clip(CircleShape).background(if (on) Color.White else Ink))
                                    Spacer(Modifier.width(6.dp))
                                    Text(v.name, color = if (on) Color.White else Ink, fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp, modifier = Modifier.weight(1f))
                                    when {
                                        sampleLoading == v.name || samplePlaying == v.name ->
                                            Icon(Icons.Rounded.VolumeUp, "Playing", tint = if (on) Color.White else Ink, modifier = Modifier.size(14.dp))
                                        inUse -> Icon(Icons.Rounded.Check, null, tint = if (on) Color.White else Ink, modifier = Modifier.size(14.dp))
                                    }
                                }
                                Text(
                                    if (inUse) "Active" else v.tone,
                                    color = if (on) Color.White.copy(alpha = 0.75f) else MutedInk, fontSize = 10.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
            }
            Spacer(Modifier.height(6.dp))
            Text("Language", color = Ink, fontWeight = FontWeight.Bold, fontSize = 16.sp, modifier = Modifier.semantics { heading() })
            Spacer(Modifier.height(8.dp))
            val languageTags = remember { listOf(AgyVoicePreferences.LANGUAGE_AUTO) + AgyVoicePreferences.languages.map { it.first } }
            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth().selectableGroup()) {
                items(languageTags) { tag ->
                    val on = tag == markedLanguage
                    val inUse = tag == callLanguage
                    val english = AgyVoicePreferences.languages.firstOrNull { it.first == tag }?.third
                    Surface(
                        onClick = { markedLanguage = tag },
                        shape = RoundedCornerShape(50),
                        color = if (on) Ink else SoftSurface,
                        modifier = Modifier.semantics { selected = on; role = Role.RadioButton }
                    ) {
                        Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            if (inUse) {
                                Icon(Icons.Rounded.Check, "In use", tint = if (on) Color.White else Ink, modifier = Modifier.size(13.dp))
                                Spacer(Modifier.width(4.dp))
                            }
                            Text(
                                AgyVoicePreferences.languageLabel(tag) + if (english != null && english != AgyVoicePreferences.languageLabel(tag)) " · $english" else "",
                                color = if (on) Color.White else Ink, fontSize = 12.5.sp, fontWeight = FontWeight.Medium, maxLines = 1
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(14.dp))
            Text("Speed", color = Ink, fontWeight = FontWeight.Bold, fontSize = 16.sp, modifier = Modifier.semantics { heading() })
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                AgyVoicePreferences.speeds.forEach { sp ->
                    val on = sp == speed
                    Surface(
                        onClick = { AgyVoiceCall.setSpeed(sp) },
                        shape = RoundedCornerShape(50),
                        color = if (on) Ink else SoftSurface,
                        modifier = Modifier.weight(1f).semantics { selected = on; role = Role.RadioButton }
                    ) {
                        Text(
                            (if (sp % 1.0 == 0.0) sp.toInt().toString() else sp.toString()) + "×",
                            color = if (on) Color.White else Ink, fontSize = 12.5.sp, fontWeight = FontWeight.Medium,
                            textAlign = TextAlign.Center, modifier = Modifier.padding(vertical = 8.dp)
                        )
                    }
                }
            }
            Spacer(Modifier.height(14.dp))
            val voiceChanged = marked != callVoice
            val languageChanged = markedLanguage != callLanguage
            val changed = voiceChanged || languageChanged
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Surface(onClick = onClose, shape = RoundedCornerShape(50), color = SoftSurface, modifier = Modifier.weight(1f)) {
                    Text(if (changed) "Cancel" else "Done", color = Ink, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center, modifier = Modifier.padding(vertical = 11.dp))
                }
                if (changed) {
                    Surface(
                        onClick = {
                            AgyVoicePreferences.setVoice(marked)
                            AgyVoicePreferences.setLanguage(markedLanguage)
                            if (inCall) AgyVoiceCall.switchTo(marked, markedLanguage)
                            onClose()
                        },
                        shape = RoundedCornerShape(50), color = Ink, modifier = Modifier.weight(1.4f)
                    ) {
                        val target = when {
                            voiceChanged && languageChanged -> null
                            voiceChanged -> marked
                            else -> AgyVoicePreferences.languageLabel(markedLanguage)
                        }
                        Text(
                            when {
                                target == null -> "Apply changes"
                                inCall -> "Switch to $target"
                                else -> "Use $target"
                            },
                            color = Color.White, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center, maxLines = 1,
                            modifier = Modifier.padding(vertical = 11.dp)
                        )
                    }
                }
            }
        }
    }
}

// ------------------------------------------------------------------------------------------------ call log

/** What happened in the call: to tell whether the voice agent heard you and why it did (not) answer. */
@Composable
private fun CallLogPanel(log: List<String>, onClose: () -> Unit) {
    val context = LocalContext.current
    val list = rememberLazyListState()
    LaunchedEffect(log.size) { if (log.isNotEmpty()) list.scrollToItem(log.lastIndex) }
    Surface(
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        color = Color.White,
        shadowElevation = 10.dp,
        modifier = Modifier.fillMaxWidth().pointerInput(Unit) { detectTapGestures {} }
    ) {
        Column(Modifier.systemBarsPadding().padding(horizontal = 20.dp, vertical = 14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Call log", color = Ink, fontWeight = FontWeight.Bold, fontSize = 16.5.sp, modifier = Modifier.weight(1f).semantics { heading() })
                Text(
                    "Copy", color = MutedInk, fontSize = 13.sp, fontWeight = FontWeight.Medium,
                    modifier = Modifier.clip(RoundedCornerShape(50)).clickable(role = Role.Button) {
                        if (com.example.gemini.data.clipboard.SafeClipboard.copy(context, "Voice call log", "Aura AI voice call log\n" + log.joinToString("\n")))
                            com.example.gemini.ui.components.AppToastHelper.showToast("Call log copied", com.example.gemini.ui.components.ChatToastType.SUCCESS)
                    }.padding(horizontal = 8.dp, vertical = 4.dp)
                )
            }
            Spacer(Modifier.height(8.dp))
            LazyColumn(state = list, modifier = Modifier.fillMaxWidth().heightIn(max = 520.dp)) {
                items(log) { line ->
                    Text(
                        line, color = Color(0xFF3A3D42), fontSize = 11.5.sp, lineHeight = 16.sp,
                        fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
            Surface(onClick = onClose, shape = RoundedCornerShape(50), color = Ink, modifier = Modifier.fillMaxWidth()) {
                Text("Done", color = Color.White, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center, modifier = Modifier.padding(vertical = 11.dp))
            }
        }
    }
}

// ------------------------------------------------------------------------------------------------ minimized

/** The call while minimized: a pill above the message box (tap to open the call). */
@Composable
fun AgyVoiceCallPill(agentWorking: Boolean, modifier: Modifier = Modifier) {
    val st by AgyVoiceCall.state.collectAsState()
    if (!st.active || !st.minimized) return
    val voice = AgyVoicePreferences.voiceOf(st.voice)
    val clock = rememberCallClock(st.connectedAt)
    val level by AgyVoiceCall.voiceLevel.collectAsState()
    val mic by AgyVoiceCall.micLevel.collectAsState()
    val pulse by animateFloatAsState(1f + 0.35f * max(level, if (st.muted) 0f else mic * 0.7f), tween(120), label = "pill")
    Surface(
        onClick = { AgyVoiceCall.setMinimized(false) },
        shape = RoundedCornerShape(20.dp),
        color = Color.White,
        shadowElevation = 5.dp,
        border = HairlineBorder,
        modifier = modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 6.dp, bottom = 10.dp)
    ) {
        Row(
            Modifier
                .padding(start = 12.dp, end = 6.dp, top = 7.dp, bottom = 7.dp)
                .heightIn(min = 42.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                Modifier.size(22.dp).graphicsLayer { scaleX = pulse; scaleY = pulse }.clip(CircleShape)
                    .background(Ink),
                contentAlignment = Alignment.Center
            ) {
                Box(Modifier.size(6.dp).clip(CircleShape).background(Color.White))
            }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    "Aura Call${(clock?.let { " · $it" } ?: "")}",
                    color = Ink, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1
                )
                Text(statusLine(st, agentWorking), color = MutedInk, fontSize = 11.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (st.phase != Phase.FAILED) {
                IconButton(onClick = { AgyVoiceCall.toggleMute() }) {
                    Icon(if (st.muted) Icons.Rounded.MicOff else Icons.Rounded.Mic, if (st.muted) "Unmute" else "Mute", tint = Ink, modifier = Modifier.size(20.dp))
                }
            }
            Surface(onClick = { AgyVoiceCall.end() }, shape = CircleShape, color = CallRed, modifier = Modifier.padding(end = 4.dp).size(32.dp)) {
                Box(contentAlignment = Alignment.Center) { Icon(Icons.Rounded.CallEnd, "End call", tint = Color.White, modifier = Modifier.size(16.dp)) }
            }
        }
    }
}

// ------------------------------------------------------------------------------------------------ floating window

/**
 * The floating call window minimized ([AgyVoiceBubble]): the voice's orb, pulsing with the talk, over other apps.
 * A tap opens the panel ([onTap]); dragging moves the window ([onDrag], raw screen pixels) and letting go docks it to
 * the nearer side ([onDragEnd]). [onSize] reports the circle's size.
 */
@Composable
fun AgyVoiceFloatingCircle(
    onTap: () -> Unit,
    onDrag: (dx: Float, dy: Float) -> Unit,
    onDragEnd: () -> Unit,
    onSize: (IntSize) -> Unit
) {
    val st by AgyVoiceCall.state.collectAsState()
    if (!st.active) return
    val voice = AgyVoicePreferences.voiceOf(st.voice)
    val level by AgyVoiceCall.voiceLevel.collectAsState()
    val mic by AgyVoiceCall.micLevel.collectAsState()
    val pulse by animateFloatAsState(1f + 0.22f * max(level, if (st.muted) 0f else mic * 0.7f), tween(120), label = "circle")
    val drag = rememberBubbleDrag(onTap = onTap, onDrag = onDrag, onDragEnd = onDragEnd)
    Box(Modifier.onSizeChanged(onSize).padding(6.dp)) {
        Box(
            // raw touch only, so TalkBack gets a name and a double-tap that opens the panel (with "Muted" / "Call ended" below);
            // remembered: this recomposes with the voice level
            Modifier.size(58.dp).then(drag).then(remember(onTap) {
                Modifier.semantics(mergeDescendants = true) {
                    contentDescription = "Voice call${""}"
                    role = Role.Button
                    onClick(label = "Open") { onTap(); true }
                }
            }),
            contentAlignment = Alignment.Center
        ) {
            Box(
                Modifier.size(48.dp).graphicsLayer { scaleX = pulse; scaleY = pulse }.clip(CircleShape)
                    .background(Ink),
                contentAlignment = Alignment.Center
            ) {
                Icon(Icons.Rounded.Mic, null, tint = Color.White, modifier = Modifier.size(22.dp))
            }
            when {
                st.phase == Phase.FAILED -> Box(
                    Modifier.align(Alignment.BottomEnd).size(20.dp).clip(CircleShape).background(CallRed),
                    contentAlignment = Alignment.Center
                ) { Icon(Icons.Rounded.Info, "Call ended", tint = Color.White, modifier = Modifier.size(12.dp)) }
                st.muted -> Box(
                    Modifier.align(Alignment.BottomEnd).size(20.dp).clip(CircleShape).background(CallRed),
                    contentAlignment = Alignment.Center
                ) { Icon(Icons.Rounded.MicOff, "Muted", tint = Color.White, modifier = Modifier.size(12.dp)) }
            }
        }
    }
}

/**
 * The floating call window open ([AgyVoiceBubble]): the call screen in small, on the lower half of the screen over
 * other apps. Status (with the agent working, [agentWorking]), the orb, live captions and the call's controls. Drag the
 * handle down or tap ⌄ to minimize it to the circle ([onMinimize]); [onHide] hides it for the rest of the call. The voice
 * picker and the call log need the app ([onOpenApp]).
 */
@Composable
fun AgyVoiceFloatingPanel(
    agentWorking: Boolean,
    onMinimize: () -> Unit,
    onHide: () -> Unit,
    onOpenApp: () -> Unit,
    onRetry: () -> Unit
) {
    val st by AgyVoiceCall.state.collectAsState()
    if (!st.active) return
    val voice = AgyVoicePreferences.voiceOf(st.voice)
    val captionsOn by AgyVoicePreferences.captions.collectAsState()
    val clock = rememberCallClock(st.connectedAt)
    val minimize by rememberUpdatedState(onMinimize)
    val failed = st.phase == Phase.FAILED
    val shown = remember { MutableTransitionState(false) }.apply { targetState = true }
    AnimatedVisibility(visibleState = shown, enter = slideInVertically { it / 2 } + fadeIn()) {
        Box(
            Modifier
                .fillMaxSize()
                .clip(RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp))
                .background(Brush.verticalGradient(listOf(Color.White, Color(0xFFF7F7F5))))
        ) {
            Column(Modifier.fillMaxSize().padding(horizontal = 16.dp).padding(bottom = 12.dp)) {
                // ---- handle: drag it down to minimize
                Box(
                    Modifier.fillMaxWidth().height(22.dp).pointerInput(Unit) {
                        var pulled = 0f
                        detectVerticalDragGestures(
                            onDragStart = { pulled = 0f },
                            onDragEnd = { if (pulled > 48.dp.toPx()) minimize() }
                        ) { change, dy ->
                            change.consume()
                            pulled += dy
                        }
                    },
                    contentAlignment = Alignment.Center
                ) {
                    Box(Modifier.width(36.dp).height(4.dp).clip(RoundedCornerShape(50)).background(Color(0xFFD4D4D8)))
                }
                // ---- top bar
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { if (failed) AgyVoiceCall.end() else onMinimize() }) {
                        Icon(Icons.Rounded.KeyboardArrowDown, "Minimize", tint = Ink, modifier = Modifier.size(26.dp))
                    }
                    Column(Modifier.weight(1f).padding(horizontal = 2.dp)) {
                        Text(
                            st.title.ifBlank { "Aura Call" }, color = Ink, fontSize = 15.sp,
                            fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis
                        )
                        Text("Aura voice · ${voice.name}", color = MutedInk, fontSize = 11.5.sp, maxLines = 1)
                    }
                    if (clock != null) {
                        Surface(shape = RoundedCornerShape(50), color = SoftSurface) {
                            Row(Modifier.padding(horizontal = 9.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                                LiveDot(Ink)
                                Spacer(Modifier.width(6.dp))
                                Text(clock, color = Ink, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                            }
                        }
                    }
                    IconButton(onClick = onHide) {
                        Icon(Icons.Rounded.VisibilityOff, "Hide for this call", tint = MutedInk, modifier = Modifier.size(20.dp))
                    }
                }
                // ---- status
                Text(
                    statusLine(st, agentWorking),
                    color = if (st.phase == Phase.LIVE) Ink else MutedInk,
                    fontSize = 13.sp, fontWeight = FontWeight.Medium, textAlign = TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth().semantics { if (st.phase != Phase.LIVE) liveRegion = LiveRegionMode.Polite }
                )
                // ---- orb
                BoxWithConstraints(
                    Modifier.fillMaxWidth().weight(if (captionsOn && !failed) 0.42f else 1f),
                    contentAlignment = Alignment.Center
                ) {
                    VoiceOrb(
                        voice = voice, phase = st.phase, muted = st.muted, agentWorking = agentWorking && st.phase == Phase.LIVE,
                        modifier = Modifier.size(minOf(maxWidth, maxHeight) * 0.95f).clearAndSetSemantics { }
                    )
                }
                // ---- failure, or the captions
                if (failed) {
                    FailureCard(
                        st,
                        onRetry = onRetry,
                        onUpdate = onOpenApp,
                        onDetails = onOpenApp,
                        onClose = { AgyVoiceCall.end() }
                    )
                } else if (captionsOn) {
                    Captions(st, voice, Modifier.fillMaxWidth().weight(0.58f))
                }
                // ---- controls
                if (!failed) {
                    Spacer(Modifier.height(10.dp))
                    Surface(
                        shape = RoundedCornerShape(28.dp),
                        color = Color.White,
                        shadowElevation = 4.dp,
                        border = HairlineBorder,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                            RoundControl(if (st.muted) Icons.Rounded.MicOff else Icons.Rounded.Mic, if (st.muted) "Unmute" else "Mute", active = st.muted) { AgyVoiceCall.toggleMute() }
                            AudioOutputControl(st)
                            RoundControl(if (captionsOn) Icons.Rounded.ClosedCaption else Icons.Rounded.ClosedCaptionDisabled, "Captions", active = captionsOn, toggledOn = captionsOn) {
                                AgyVoicePreferences.setCaptions(!captionsOn)
                            }
                            RoundControl(Icons.AutoMirrored.Rounded.OpenInNew, "Open", active = false) { onOpenApp() }
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Surface(onClick = { AgyVoiceCall.end() }, shape = CircleShape, color = CallRed, modifier = Modifier.size(48.dp)) {
                                    Box(contentAlignment = Alignment.Center) { Icon(Icons.Rounded.CallEnd, "End call", tint = Color.White, modifier = Modifier.size(22.dp)) }
                                }
                                Spacer(Modifier.height(5.dp))
                                Text("End", color = MutedInk, fontSize = 11.sp, fontWeight = FontWeight.Medium, modifier = Modifier.clearAndSetSemantics { })
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * The circle's touch handling: drags by raw screen positions (the window moves under the finger, so positions inside it
 * would jump back and forth); a touch that doesn't move past the touch slop is a tap.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun rememberBubbleDrag(onTap: () -> Unit, onDrag: (Float, Float) -> Unit, onDragEnd: () -> Unit): Modifier {
    val slop = LocalViewConfiguration.current.touchSlop
    val tap by rememberUpdatedState(onTap)
    val move by rememberUpdatedState(onDrag)
    val drop by rememberUpdatedState(onDragEnd)
    val t = remember { BubbleTouch() }
    return Modifier.pointerInteropFilter { e ->
        when (e.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> {
                t.downX = e.rawX; t.downY = e.rawY; t.lastX = e.rawX; t.lastY = e.rawY; t.dragging = false
            }
            android.view.MotionEvent.ACTION_MOVE -> {
                if (!t.dragging && hypot(e.rawX - t.downX, e.rawY - t.downY) > slop) t.dragging = true
                if (t.dragging) {
                    move(e.rawX - t.lastX, e.rawY - t.lastY)
                    t.lastX = e.rawX; t.lastY = e.rawY
                }
            }
            android.view.MotionEvent.ACTION_UP -> if (t.dragging) drop() else tap()
            android.view.MotionEvent.ACTION_CANCEL -> if (t.dragging) drop()
        }
        true
    }
}

private class BubbleTouch {
    var downX = 0f
    var downY = 0f
    var lastX = 0f
    var lastY = 0f
    var dragging = false
}
