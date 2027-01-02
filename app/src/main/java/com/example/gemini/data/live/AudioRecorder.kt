package com.example.gemini.data.live

import android.annotation.SuppressLint
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

data class AudioEffectsReport(
    val sessionId: Int = 0,
    val aecAvailable: Boolean = false,
    val aecEnabled: Boolean = false,
    val nsAvailable: Boolean = false,
    val nsEnabled: Boolean = false,
    val agcAvailable: Boolean = false,
    val agcEnabled: Boolean = false
) {
    fun summaryString(): String =
        "sid=$sessionId AEC=${status(aecAvailable, aecEnabled)} " +
            "NS=${status(nsAvailable, nsEnabled)} AGC=${status(agcAvailable, agcEnabled)}"

    private fun status(available: Boolean, enabled: Boolean): String =
        when {
            !available -> "unavail"
            enabled -> "on"
            else -> "off"
        }
}

class AudioRecorder(
    private val onAudioChunk: (chunk: ByteArray, amplitude: Float, frequencyData: AudioFrequencyData) -> Unit,
    private val onEffectsReported: (AudioEffectsReport) -> Unit = {},
    private val shouldYieldToExternalMic: () -> Boolean = { false }
) {
    companion object {
        private const val TAG = "AudioRecorder"
        const val SAMPLE_RATE = VoiceConfig.MIC_SAMPLE_RATE
        const val CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO
        const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT
        // Ultra-low latency 20ms chunk: 16000 samples/sec * 0.02s * 2 bytes/sample = 640 bytes
        const val CHUNK_SIZE_BYTES = VoiceConfig.FRAME_BYTES
    }

    private var audioRecord: AudioRecord? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var automaticGainControl: AutomaticGainControl? = null
    private var recordingJob: Job? = null
    private var consumerJob: Job? = null
    private var frameChannel: Channel<ByteArray>? = null
    private val isRecording = AtomicBoolean(false)
    private val lastEffectsReport = AtomicReference<AudioEffectsReport?>(null)
    private val lastFrameReceivedAtMs = AtomicLong(0L)
    private val yieldedToExternalMic = AtomicBoolean(false)
    private val effectsLock = Any()
    val isMuted = AtomicBoolean(false)
    @Volatile
    private var preferredDevice: AudioDeviceInfo? = null
    @Volatile
    private var activeCaptureSource: Int = MediaRecorder.AudioSource.VOICE_COMMUNICATION
    @Volatile
    private var echoCancellationRequired: Boolean = true
    /** Platform NS/AGC stay ON for the far-field phone mic and OFF for near-field earbud mics. */
    @Volatile
    private var platformNsAgcEnabled: Boolean = true

    private fun sourceName(source: Int): String = when (source) {
        MediaRecorder.AudioSource.VOICE_RECOGNITION -> "VOICE_RECOGNITION"
        MediaRecorder.AudioSource.VOICE_COMMUNICATION -> "VOICE_COMMUNICATION"
        MediaRecorder.AudioSource.MIC -> "MIC"
        MediaRecorder.AudioSource.UNPROCESSED -> "UNPROCESSED"
        else -> "SRC_$source"
    }

    /**
     * Opens an initialized AudioRecord. Spec requires 16kHz mono PCM16 capture with
     * VOICE_COMMUNICATION (platform AEC/NS/AGC for call-mode echo control), falling back
     * to VOICE_RECOGNITION/MIC only if the device refuses the call source.
     */
    private fun openInitializedRecord(bufferSize: Int, preferredSource: Int? = null): AudioRecord? {
        val candidates = buildList {
            if (preferredSource != null) add(preferredSource)
            add(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            add(MediaRecorder.AudioSource.VOICE_RECOGNITION)
            add(MediaRecorder.AudioSource.MIC)
        }.distinct()
        for (source in candidates) {
            val record = runCatching {
                AudioRecord(
                    source,
                    SAMPLE_RATE,
                    CHANNEL_CONFIG,
                    AUDIO_FORMAT,
                    bufferSize
                )
            }.getOrNull()
            if (record == null) {
                Log.w(TAG, "AudioRecord create failed for source=${sourceName(source)}")
                continue
            }
            if (record.state == AudioRecord.STATE_INITIALIZED) {
                activeCaptureSource = source
                if (source != MediaRecorder.AudioSource.VOICE_COMMUNICATION) {
                    Log.w(TAG, "Capture source fallback -> ${sourceName(source)}")
                    VoiceDiagnostics.logVoice('I', "audio_capture_source fallback=${sourceName(source)}")
                }
                return record
            }
            Log.w(TAG, "AudioRecord init failed for source=${sourceName(source)} (state=${record.state})")
            runCatching { record.release() }
        }
        return null
    }

    /** Near-field earbud mics disable platform NS/AGC so soft speech is not crushed. */
    fun setPlatformNsAgcEnabled(enabled: Boolean) {
        if (platformNsAgcEnabled == enabled) return
        platformNsAgcEnabled = enabled
        synchronized(effectsLock) {
            val rec = audioRecord
            if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) {
                VoiceDiagnostics.logVoice('I', "audio_effects_pending nsAgcReq=$enabled (recorder not active)")
                return
            }
            val sessionId = rec.audioSessionId
            releaseNsAgcOnly()
            val (nsOn, agcOn) = attachNsAgcOnly(sessionId)
            val report = buildEffectsReport(sessionId, nsOn = nsOn, agcOn = agcOn)
            lastEffectsReport.set(report)
            Log.i(TAG, "AudioEffects NS/AGC toggled nsAgcReq=$enabled (source=${sourceName(activeCaptureSource)}): ${report.summaryString()}")
            VoiceDiagnostics.logVoice('I', "audio_effects_updated source=${sourceName(activeCaptureSource)} nsAgcReq=$enabled aecReq=$echoCancellationRequired ${report.summaryString()}")
            onEffectsReported(report)
        }
    }

    /** Enables/disables platform AEC (should be on for loudspeaker, optional for headset). */
    fun setEchoCancellationRequired(required: Boolean) {
        if (echoCancellationRequired == required) return
        echoCancellationRequired = required
        synchronized(effectsLock) {
            val existing = echoCanceler
            val rec = audioRecord
            if (existing != null) {
                runCatching {
                    existing.enabled = required
                    if (!required) {
                        runCatching { existing.release() }
                        echoCanceler = null
                    }
                }.onFailure { Log.w(TAG, "Failed to toggle AcousticEchoCanceler: ${it.message}") }
            } else if (required && rec != null && rec.state == AudioRecord.STATE_INITIALIZED) {
                attachAecOnly(rec.audioSessionId)
            }
            if (rec != null && rec.state == AudioRecord.STATE_INITIALIZED) {
                val report = buildEffectsReport(rec.audioSessionId)
                lastEffectsReport.set(report)
                VoiceDiagnostics.logVoice('I', "audio_effects_aec_toggled source=${sourceName(activeCaptureSource)} aecReq=$required nsAgcReq=$platformNsAgcEnabled ${report.summaryString()}")
                onEffectsReported(report)
            }
        }
    }

    fun isYieldedForExternalMic(): Boolean = yieldedToExternalMic.get()

    /** Routes capture to headset/BT mic or built-in mic and keeps it across auto-recovery. */
    fun setPreferredDevice(device: AudioDeviceInfo?) {
        preferredDevice = device
        val rec = audioRecord ?: return
        runCatching {
            if (rec.state == AudioRecord.STATE_INITIALIZED) rec.setPreferredDevice(device)
        }.onFailure { Log.w(TAG, "AudioRecord setPreferredDevice failed: ${it.message}") }
    }

    private fun applyPreferredDevice(record: AudioRecord) {
        val device = preferredDevice ?: return
        runCatching { record.setPreferredDevice(device) }
            .onFailure { Log.w(TAG, "AudioRecord setPreferredDevice failed: ${it.message}") }
    }

    fun setMuted(muted: Boolean) {
        isMuted.set(muted)
        if (muted) {
            // Drain pending queued frames immediately when muted so stale audio is not processed.
            val ch = frameChannel
            while (ch != null && ch.tryReceive().isSuccess) {
                // drain
            }
        }
    }

    fun getLastEffectsReport(): AudioEffectsReport? = lastEffectsReport.get()

    /**
     * Verifies capture health after returning from another app (e.g. YouTube) and restarts
     * AudioRecord cleanly if another app pre-empted the mic stream or read loop stalled.
     */
    fun ensureCapturing(scope: CoroutineScope): Boolean {
        if (shouldYieldToExternalMic()) {
            yieldedToExternalMic.set(true)
            return true
        }
        yieldedToExternalMic.set(false)
        val activeRec = audioRecord
        val ageMs = System.currentTimeMillis() - lastFrameReceivedAtMs.get()
        val healthy = isRecording.get() &&
            activeRec != null &&
            activeRec.state == AudioRecord.STATE_INITIALIZED &&
            activeRec.recordingState == AudioRecord.RECORDSTATE_RECORDING &&
            recordingJob?.isActive == true &&
            consumerJob?.isActive == true &&
            (lastFrameReceivedAtMs.get() == 0L || ageMs < 1500L)
        if (healthy) return true

        Log.w(TAG, "AudioRecorder stalled/preempted (recording=${isRecording.get()}, recState=${activeRec?.recordingState}, frameAgeMs=$ageMs). Restarting capture...")
        stop()
        return start(scope)
    }

    @SuppressLint("MissingPermission")
    fun start(scope: CoroutineScope): Boolean {
        if (isRecording.get()) return true

        val minBufferSize = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT)
        if (minBufferSize == AudioRecord.ERROR || minBufferSize == AudioRecord.ERROR_BAD_VALUE) {
            Log.e(TAG, "Unable to get valid min buffer size")
            return false
        }

        val bufferSize = maxOf(minBufferSize * 4, 32000)

        return try {
            val record = openInitializedRecord(bufferSize)
            if (record == null) {
                Log.e(TAG, "AudioRecord initialization failed for all capture sources")
                return false
            }

            attachEffects(record.audioSessionId)
            applyPreferredDevice(record)

            val channel = Channel<ByteArray>(
                capacity = VoiceConfig.CAPTURE_RING_CAPACITY_FRAMES,
                onBufferOverflow = BufferOverflow.DROP_OLDEST
            )
            frameChannel = channel

            record.startRecording()
            audioRecord = record
            isRecording.set(true)
            Log.i(TAG, "AudioRecorder started source=${sourceName(activeCaptureSource)} session=${record.audioSessionId} aecReq=$echoCancellationRequired nsAgcReq=$platformNsAgcEnabled")
            VoiceDiagnostics.logVoice('I', "audio_capture_start source=${sourceName(activeCaptureSource)} sid=${record.audioSessionId} aecReq=$echoCancellationRequired nsAgcReq=$platformNsAgcEnabled")

            // Consumer coroutine decouples DSP/VAD/network work from the real-time AudioRecord read thread.
            consumerJob = scope.launch(Dispatchers.Default) {
                for (pcmBytes in channel) {
                    if (!isActive || !isRecording.get()) break
                    if (isMuted.get()) {
                        onAudioChunk(ByteArray(0), 0f, AudioFrequencyData())
                        continue
                    }
                    val freq = AudioUtils.analyzeFrequency(pcmBytes, pcmBytes.size, SAMPLE_RATE)
                    onAudioChunk(pcmBytes, freq.amplitude, freq)
                }
            }

            recordingJob = scope.launch(Dispatchers.IO) {
                try {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
                } catch (_: Exception) {}
                val buffer = ByteArray(CHUNK_SIZE_BYTES)
                var currentRecord: AudioRecord? = record
                while (isActive && isRecording.get()) {
                    var consecutiveErrors = 0
                    while (isActive && isRecording.get() && currentRecord != null) {
                        try {
                            if (currentRecord.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                                Log.w(TAG, "AudioRecord no longer in RECORDSTATE_RECORDING (state=${currentRecord.recordingState}). Auto-recovering...")
                                break
                            }
                            val readBytes = currentRecord.read(buffer, 0, buffer.size)
                            if (readBytes > 0) {
                                consecutiveErrors = 0
                                lastFrameReceivedAtMs.set(System.currentTimeMillis())
                                val chunkCopy = if (isMuted.get()) ByteArray(0) else buffer.copyOf(readBytes)
                                channel.trySend(chunkCopy)
                            } else {
                                consecutiveErrors++
                                if (readBytes < 0) {
                                    Log.w(TAG, "AudioRecord read error code: $readBytes (error count: $consecutiveErrors)")
                                }
                                delay(40)
                                val limit = if (readBytes < 0) 10 else 25
                                if (consecutiveErrors > limit && isRecording.get()) {
                                    Log.e(TAG, "Consecutive AudioRecord read stalls/errors ($consecutiveErrors) exceeded limit. Auto-recovering...")
                                    break
                                }
                            }
                        } catch (e: Exception) {
                            Log.e(TAG, "Exception during AudioRecord read loop: ${e.message}", e)
                            delay(50)
                        }
                    }

                    // Auto-recovery on AudioRecord failure (coexist cleanly with Gboard Google Mic)
                    if (isActive && isRecording.get()) {
                        releaseEffects()
                        try { currentRecord?.stop() } catch (_: Exception) {}
                        try { currentRecord?.release() } catch (_: Exception) {}
                        currentRecord = null
                        audioRecord = null
                        if (shouldYieldToExternalMic()) {
                            yieldedToExternalMic.set(true)
                            Log.i(TAG, "Yielding microphone while keyboard/IME is active so Gboard Google Mic works uninterrupted")
                            while (isActive && isRecording.get() && shouldYieldToExternalMic()) {
                                delay(250)
                            }
                            if (isActive && isRecording.get()) {
                                delay(350)
                            }
                        }
                        yieldedToExternalMic.set(false)
                        if (!isActive || !isRecording.get()) break
                        delay(400)
                        try {
                            val newRecord = openInitializedRecord(bufferSize, activeCaptureSource)
                            if (newRecord != null) {
                                attachEffects(newRecord.audioSessionId)
                                applyPreferredDevice(newRecord)
                                newRecord.startRecording()
                                currentRecord = newRecord
                                audioRecord = newRecord
                                Log.i(TAG, "AudioRecord successfully auto-recovered and restarted (source=${sourceName(activeCaptureSource)})!")
                            } else {
                                delay(1000)
                            }
                        } catch (e: Exception) {
                            Log.e(TAG, "AudioRecord auto-recovery failed: ${e.message}", e)
                            delay(1000)
                        }
                    }
                }
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "Error initializing AudioRecord: ${e.message}", e)
            false
        }
    }

    private fun attachAecOnly(sessionId: Int): Boolean {
        val aecAvail = runCatching { AcousticEchoCanceler.isAvailable() }.getOrDefault(false)
        if (!aecAvail || !echoCancellationRequired) return false
        var aecOn = false
        runCatching {
            releaseAecOnly()
            echoCanceler = AcousticEchoCanceler.create(sessionId)?.apply {
                enabled = true
                val controlled = runCatching { hasControl() }.getOrDefault(false)
                aecOn = controlled && enabled
                if (!aecOn) {
                    runCatching { release() }
                    echoCanceler = null
                }
            }
        }.onFailure { e ->
            Log.w(TAG, "Failed to attach AcousticEchoCanceler: ${e.message}")
        }
        return aecOn
    }

    private fun releaseAecOnly() {
        try { echoCanceler?.release() } catch (_: Exception) {}
        echoCanceler = null
    }

    private fun releaseNsAgcOnly() {
        try { noiseSuppressor?.release() } catch (_: Exception) {}
        noiseSuppressor = null
        try { automaticGainControl?.release() } catch (_: Exception) {}
        automaticGainControl = null
    }

    private fun attachNsAgcOnly(sessionId: Int): Pair<Boolean, Boolean> {
        val nsAvail = runCatching { NoiseSuppressor.isAvailable() }.getOrDefault(false)
        val agcAvail = runCatching { AutomaticGainControl.isAvailable() }.getOrDefault(false)
        // Spec: AEC + NS + AGC on the call/phone-mic path for clear duplex audio. Near-field
        // headset mics turn NS/AGC off (setPlatformNsAgcEnabled(false)) to preserve soft speech.
        var nsOn = false
        var agcOn = false
        if (platformNsAgcEnabled) {
            if (nsAvail) {
                runCatching {
                    val ns = NoiseSuppressor.create(sessionId)
                    if (ns != null) {
                        ns.enabled = true
                        val controlled = runCatching { ns.hasControl() }.getOrDefault(false)
                        if (controlled && ns.enabled) {
                            noiseSuppressor = ns
                            nsOn = true
                        } else {
                            runCatching { ns.release() }
                        }
                    }
                }.onFailure { Log.w(TAG, "Failed to attach NoiseSuppressor: ${it.message}") }
            }
            if (agcAvail) {
                runCatching {
                    val agc = AutomaticGainControl.create(sessionId)
                    if (agc != null) {
                        agc.enabled = true
                        val controlled = runCatching { agc.hasControl() }.getOrDefault(false)
                        if (controlled && agc.enabled) {
                            automaticGainControl = agc
                            agcOn = true
                        } else {
                            runCatching { agc.release() }
                        }
                    }
                }.onFailure { Log.w(TAG, "Failed to attach AutomaticGainControl: ${it.message}") }
            }
        }
        return nsOn to agcOn
    }

    private fun buildEffectsReport(
        sessionId: Int,
        aecOn: Boolean = runCatching { echoCanceler?.enabled == true }.getOrDefault(false),
        nsOn: Boolean = runCatching { noiseSuppressor?.enabled == true }.getOrDefault(false),
        agcOn: Boolean = runCatching { automaticGainControl?.enabled == true }.getOrDefault(false)
    ): AudioEffectsReport = AudioEffectsReport(
        sessionId = sessionId,
        aecAvailable = runCatching { AcousticEchoCanceler.isAvailable() }.getOrDefault(false),
        aecEnabled = aecOn,
        nsAvailable = runCatching { NoiseSuppressor.isAvailable() }.getOrDefault(false),
        nsEnabled = nsOn,
        agcAvailable = runCatching { AutomaticGainControl.isAvailable() }.getOrDefault(false),
        agcEnabled = agcOn
    )

    private fun attachEffects(sessionId: Int) {
        val report = synchronized(effectsLock) {
            releaseEffectsUnlocked()
            val aecOn = attachAecOnly(sessionId)
            val (nsOn, agcOn) = attachNsAgcOnly(sessionId)
            buildEffectsReport(sessionId, aecOn = aecOn, nsOn = nsOn, agcOn = agcOn).also {
                lastEffectsReport.set(it)
            }
        }
        Log.i(TAG, "AudioEffects attached (source=${sourceName(activeCaptureSource)}): ${report.summaryString()}")
        VoiceDiagnostics.logVoice('I', "audio_effects source=${sourceName(activeCaptureSource)} aecReq=$echoCancellationRequired nsAgcReq=$platformNsAgcEnabled ${report.summaryString()}")
        onEffectsReported(report)
    }

    private fun releaseEffectsUnlocked() {
        releaseAecOnly()
        releaseNsAgcOnly()
    }

    private fun releaseEffects() {
        synchronized(effectsLock) {
            releaseEffectsUnlocked()
        }
    }

    fun stop() {
        isRecording.set(false)
        recordingJob?.cancel()
        recordingJob = null
        consumerJob?.cancel()
        consumerJob = null
        frameChannel?.close()
        frameChannel = null

        try {
            audioRecord?.stop()
            audioRecord?.release()
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping AudioRecord: ${e.message}")
        } finally {
            audioRecord = null
        }

        releaseEffects()
        lastEffectsReport.set(null)
    }
}
