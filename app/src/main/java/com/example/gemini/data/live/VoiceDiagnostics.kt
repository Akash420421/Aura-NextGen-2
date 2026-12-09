package com.example.gemini.data.live

import android.util.Log
import com.example.gemini.BuildConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.Locale

data class VoiceDebugSnapshot(
    val state: String = "IDLE",
    val vadProb: Float = 0f,
    val rmsDb: Float = VoiceConfig.INITIAL_NOISE_FLOOR_DB,
    val noiseFloorDb: Float = VoiceConfig.INITIAL_NOISE_FLOOR_DB,
    val falseBargeIns: Int = 0,
    val confirmedBargeIns: Int = 0,
    val backchannelsIgnored: Int = 0,
    val aecStatus: String = "unknown",
    val routeLabel: String = "unknown",
    val queuedNotifications: Int = 0,
    val lastDecision: String = ""
)

/**
 * Debug-only diagnostic logger for Voice ("VoiceDbg") and Notification/Action ("ActionDbg")
 * pipelines, plus live StateFlow counters for the optional debug overlay.
 */
object VoiceDiagnostics {
    const val TAG_VOICE = "VoiceDbg"
    const val TAG_ACTION = "ActionDbg"

    @Volatile
    var debugEnabled: Boolean = BuildConfig.DEBUG

    @Volatile
    var logSink: (level: Char, tag: String, message: String) -> Unit = ::defaultAndroidLog

    private val _snapshot = MutableStateFlow(VoiceDebugSnapshot())
    val snapshot: StateFlow<VoiceDebugSnapshot> = _snapshot.asStateFlow()

    @Volatile
    private var lastVadLogAtMs: Long = 0L

    fun resetSessionCounters() {
        lastVadLogAtMs = 0L
        _snapshot.value = VoiceDebugSnapshot()
    }

    fun updateRouteAndEffects(aecStatus: String, routeLabel: String) {
        _snapshot.update { it.copy(aecStatus = aecStatus, routeLabel = routeLabel) }
        logVoice('I', "audio_route route=$routeLabel effects=$aecStatus")
    }

    fun updateNotificationQueueSize(size: Int) {
        _snapshot.update { it.copy(queuedNotifications = size) }
    }

    fun logStateChange(from: String, to: String, reason: String) {
        _snapshot.update { it.copy(state = to, lastDecision = "state:$from->$to ($reason)") }
        logVoice('I', "state $from -> $to reason=$reason")
    }

    fun logVadSample100ms(
        state: String,
        vadProb: Float,
        rmsDb: Float,
        noiseFloorDb: Float,
        isSpeech: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val last = lastVadLogAtMs
        if (nowMs - last < VoiceConfig.DIAGNOSTIC_VAD_LOG_INTERVAL_MS) return
        lastVadLogAtMs = nowMs

        _snapshot.update {
            it.copy(
                state = state,
                vadProb = vadProb,
                rmsDb = rmsDb,
                noiseFloorDb = noiseFloorDb
            )
        }
        if (!debugEnabled) return
        val probStr = String.format(Locale.US, "%.2f", vadProb)
        val rmsStr = String.format(Locale.US, "%.1f", rmsDb)
        val floorStr = String.format(Locale.US, "%.1f", noiseFloorDb)
        logVoice(
            'D',
            "vad state=$state prob=$probStr rms=${rmsStr}dB floor=${floorStr}dB speech=$isSpeech"
        )
    }

    fun logBargeIn(decision: String, classification: String, reason: String) {
        val normalizedDecision = decision.lowercase(Locale.US)
        _snapshot.update { current ->
            val incFalse = if (normalizedDecision == "rejected") 1 else 0
            val incConfirmed = if (normalizedDecision == "confirmed") 1 else 0
            val incBackchannel = if (classification.equals("BACKCHANNEL", ignoreCase = true)) 1 else 0
            current.copy(
                falseBargeIns = current.falseBargeIns + incFalse,
                confirmedBargeIns = current.confirmedBargeIns + incConfirmed,
                backchannelsIgnored = current.backchannelsIgnored + incBackchannel,
                lastDecision = "barge_in:$normalizedDecision[$classification] ($reason)"
            )
        }
        logVoice('I', "barge_in decision=$normalizedDecision class=$classification reason=$reason")
    }

    fun logTranscript(direction: String, text: String) {
        if (!debugEnabled) return
        val clean = text.replace('\n', ' ').trim().take(220)
        logVoice('I', "transcript dir=$direction text=\"$clean\"")
    }

    fun logPlayback(action: String, detail: String = "") {
        val suffix = if (detail.isNotBlank()) " $detail" else ""
        logVoice('I', "playback action=$action$suffix")
    }

    fun logNotificationEvent(stage: String, detail: String) {
        logAction('I', "notif stage=$stage $detail")
    }

    fun logActionEvent(stage: String, actionName: String, detail: String) {
        logAction('I', "action stage=$stage name=$actionName $detail")
    }

    fun logVoice(level: Char, message: String) {
        if (!debugEnabled) return
        logSink(level, TAG_VOICE, message)
    }

    fun logAction(level: Char, message: String) {
        if (!debugEnabled) return
        logSink(level, TAG_ACTION, message)
    }

    private fun defaultAndroidLog(level: Char, tag: String, message: String) {
        try {
            when (level) {
                'D' -> Log.d(tag, message)
                'W' -> Log.w(tag, message)
                'E' -> Log.e(tag, message)
                else -> Log.i(tag, message)
            }
        } catch (_: Throwable) {
            // Safe no-op in pure JVM unit tests without android.util.Log mock
        }
    }
}
