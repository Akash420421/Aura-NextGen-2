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
    val isMuted = AtomicBoolean(false)
    @Volatile
    private var preferredDevice: AudioDeviceInfo? = null

    fun isYieldedForExternalMic(): Boolean = yieldedToExternalMic.get()

    /** Routes capture to headset/BT mic or built-in mic and keeps it across auto-recovery. */
    fun setPreferredDevice(device: AudioDeviceInfo?) {
        preferredDevice = device
        if (device == null) return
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
            val record = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                SAMPLE_RATE,
                CHANNEL_CONFIG,
                AUDIO_FORMAT,
                bufferSize
            )

            if (record.state != AudioRecord.STATE_INITIALIZED) {
                Log.e(TAG, "AudioRecord initialization failed")
                record.release()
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
                            val newRecord = AudioRecord(
                                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                                SAMPLE_RATE,
                                CHANNEL_CONFIG,
                                AUDIO_FORMAT,
                                bufferSize
                            )
                            if (newRecord.state == AudioRecord.STATE_INITIALIZED) {
                                attachEffects(newRecord.audioSessionId)
                                applyPreferredDevice(newRecord)
                                newRecord.startRecording()
                                currentRecord = newRecord
                                audioRecord = newRecord
                                Log.i(TAG, "AudioRecord successfully auto-recovered and restarted!")
                            } else {
                                newRecord.release()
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

    private fun attachEffects(sessionId: Int) {
        releaseEffects()

        val aecAvail = runCatching { AcousticEchoCanceler.isAvailable() }.getOrDefault(false)
        var aecOn = false
        if (aecAvail) {
            runCatching {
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
        }

        val nsAvail = runCatching { NoiseSuppressor.isAvailable() }.getOrDefault(false)
        var nsOn = false
        if (nsAvail) {
            runCatching {
                noiseSuppressor = NoiseSuppressor.create(sessionId)?.apply {
                    enabled = true
                    val controlled = runCatching { hasControl() }.getOrDefault(false)
                    nsOn = controlled && enabled
                    if (!nsOn) {
                        runCatching { release() }
                        noiseSuppressor = null
                    }
                }
            }.onFailure { e ->
                Log.w(TAG, "Failed to attach NoiseSuppressor: ${e.message}")
            }
        }

        val agcAvail = runCatching { AutomaticGainControl.isAvailable() }.getOrDefault(false)
        var agcOn = false
        if (agcAvail) {
            runCatching {
                automaticGainControl = AutomaticGainControl.create(sessionId)?.apply {
                    enabled = true
                    val controlled = runCatching { hasControl() }.getOrDefault(false)
                    agcOn = controlled && enabled
                    if (!agcOn) {
                        runCatching { release() }
                        automaticGainControl = null
                    }
                }
            }.onFailure { e ->
                Log.w(TAG, "Failed to attach AutomaticGainControl: ${e.message}")
            }
        }

        val report = AudioEffectsReport(
            sessionId = sessionId,
            aecAvailable = aecAvail,
            aecEnabled = aecOn,
            nsAvailable = nsAvail,
            nsEnabled = nsOn,
            agcAvailable = agcAvail,
            agcEnabled = agcOn
        )
        lastEffectsReport.set(report)
        Log.i(TAG, "AudioEffects attached: ${report.summaryString()}")
        VoiceDiagnostics.logVoice('I', "audio_effects ${report.summaryString()}")
        onEffectsReported(report)
    }

    private fun releaseEffects() {
        try { echoCanceler?.release() } catch (_: Exception) {}
        echoCanceler = null
        try { noiseSuppressor?.release() } catch (_: Exception) {}
        noiseSuppressor = null
        try { automaticGainControl?.release() } catch (_: Exception) {}
        automaticGainControl = null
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
