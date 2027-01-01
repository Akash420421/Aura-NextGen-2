package com.example.gemini.data.live

import android.util.Log
import com.example.gemini.BuildConfig
import com.example.gemini.data.jarvis.JarvisPreferences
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
    val lastDecision: String = "",
    val gateAttempts: Int = 0,
    val gateRejects: Int = 0,
    val gateReasonCounts: Map<String, Int> = emptyMap(),
    val ownerDistanceP50: Float? = null,
    val ownerDistanceP95: Float? = null,
    val bargeInAttempts: Int = 0,
    val bargeInAccepted: Int = 0,
    val notifQueued: Int = 0,
    val notifDispatched: Int = 0,
    val notifStarvationMs: Long = 0L,
    val firstAudioLatencyMs: Long = 0L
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

    private val metricsLock = Any()
    private val ownerDistanceHistory = ArrayDeque<Float>()
    private const val MAX_DISTANCE_HISTORY = 200

    fun resetSessionCounters() {
        lastVadLogAtMs = 0L
        synchronized(metricsLock) {
            ownerDistanceHistory.clear()
        }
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

    fun recordGateDecision(decision: SpeakerDecision) {
        VoiceSessionLog.record(
            "Speaker",
            "allowed=${decision.allowed} reason=${decision.reason} sim=${decision.similarity} dist=${decision.distance} thr=${decision.threshold}"
        )
        if (!JarvisPreferences.voiceDebugMetrics.value) return
        val (p50, p95) = synchronized(metricsLock) {
            decision.distance?.takeIf { it.isFinite() }?.let { dist ->
                if (ownerDistanceHistory.size >= MAX_DISTANCE_HISTORY) {
                    ownerDistanceHistory.removeFirst()
                }
                ownerDistanceHistory.addLast(dist)
            }
            if (ownerDistanceHistory.isEmpty()) {
                null to null
            } else {
                val sorted = ownerDistanceHistory.sorted()
                percentile(sorted, 0.50) to percentile(sorted, 0.95)
            }
        }
        _snapshot.update { current ->
            val nextCounts = current.gateReasonCounts.toMutableMap()
            nextCounts[decision.reason] = (nextCounts[decision.reason] ?: 0) + 1
            current.copy(
                gateAttempts = current.gateAttempts + 1,
                gateRejects = current.gateRejects + if (decision.allowed) 0 else 1,
                gateReasonCounts = nextCounts,
                ownerDistanceP50 = p50 ?: current.ownerDistanceP50,
                ownerDistanceP95 = p95 ?: current.ownerDistanceP95
            )
        }
        if (!decision.allowed) {
            val distStr = decision.distance?.let { String.format(Locale.US, "%.3f", it) } ?: "null"
            val thrStr = decision.threshold?.let { String.format(Locale.US, "%.3f", it) } ?: "null"
            logVoice('W', "gate_reject reason=${decision.reason} dist=$distStr thr=$thrStr")
        }
    }

    fun recordNotificationQueued() {
        if (!JarvisPreferences.voiceDebugMetrics.value) return
        _snapshot.update { it.copy(notifQueued = it.notifQueued + 1) }
    }

    fun recordNotificationDispatched(starvationMs: Long) {
        if (!JarvisPreferences.voiceDebugMetrics.value) return
        val clamped = starvationMs.coerceAtLeast(0L)
        _snapshot.update {
            it.copy(
                notifDispatched = it.notifDispatched + 1,
                notifStarvationMs = maxOf(it.notifStarvationMs, clamped)
            )
        }
    }

    fun recordFirstAudioLatency(latencyMs: Long) {
        if (!JarvisPreferences.voiceDebugMetrics.value) return
        val clamped = latencyMs.coerceAtLeast(0L)
        _snapshot.update { it.copy(firstAudioLatencyMs = clamped) }
        logVoice('I', "first_audio_latency_ms=$clamped")
    }

    private fun percentile(sorted: List<Float>, q: Double): Float {
        if (sorted.isEmpty()) return 0f
        val idx = kotlin.math.ceil(q * sorted.size).toInt().coerceIn(1, sorted.size) - 1
        return sorted[idx]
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
            val metricsOn = JarvisPreferences.voiceDebugMetrics.value
            val incFalse = if (normalizedDecision == "rejected") 1 else 0
            val incConfirmed = if (normalizedDecision == "confirmed") 1 else 0
            val incBackchannel = if (classification.equals("BACKCHANNEL", ignoreCase = true)) 1 else 0
            val nextAttempts = if (!metricsOn) current.bargeInAttempts else when (normalizedDecision) {
                "pending" -> current.bargeInAttempts + 1
                "confirmed" -> maxOf(current.bargeInAttempts, current.bargeInAccepted + 1)
                else -> current.bargeInAttempts
            }
            val nextAccepted = if (!metricsOn) current.bargeInAccepted else current.bargeInAccepted + incConfirmed
            current.copy(
                falseBargeIns = current.falseBargeIns + incFalse,
                confirmedBargeIns = current.confirmedBargeIns + incConfirmed,
                backchannelsIgnored = current.backchannelsIgnored + incBackchannel,
                bargeInAttempts = nextAttempts,
                bargeInAccepted = nextAccepted,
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

    private val counters = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicLong>()

    fun incCounter(name: String, delta: Long = 1L) {
        if (name.isBlank()) return
        counters.computeIfAbsent(name) { java.util.concurrent.atomic.AtomicLong(0L) }.addAndGet(delta)
    }

    fun getCounter(name: String): Long = counters[name]?.get() ?: 0L

    fun snapshotCounters(): Map<String, Long> =
        counters.entries.sortedBy { it.key }.associate { it.key to it.value.get() }

    fun resetCounters() {
        counters.clear()
    }

    fun dumpCounters(stage: String = "summary") {
        val snap = snapshotCounters()
        if (snap.isEmpty()) return
        val detail = snap.entries.joinToString(" ") { "${it.key}=${it.value}" }
        logActionEvent("diagnostics", stage, detail)
    }

    fun logActionEvent(stage: String, actionName: String, detail: String) {
        logAction('I', "action stage=$stage name=$actionName $detail")
    }

    fun logVoice(level: Char, message: String) {
        VoiceSessionLog.record("V", message)
        if (!debugEnabled) return
        logSink(level, TAG_VOICE, message)
    }

    fun logAction(level: Char, message: String) {
        VoiceSessionLog.record("A", message)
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
