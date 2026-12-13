package com.example.gemini.data.live

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class AudioPlayer(
    private val onPlaybackStateChanged: (isPlaying: Boolean) -> Unit,
    private val onPlaybackAmplitude: (amplitude: Float) -> Unit,
    private val onTurnPlaybackCompleted: (() -> Unit)? = null
) {
    companion object {
        private const val TAG = "AudioPlayer"
        const val SAMPLE_RATE = VoiceConfig.PLAYBACK_OUTPUT_SAMPLE_RATE
        const val CHANNEL_CONFIG = AudioFormat.CHANNEL_OUT_MONO
        const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT
    }

    private var audioTrack: AudioTrack? = null
    private val trackLock = Any()
    private val audioQueue = LinkedBlockingQueue<ByteArray>()
    private val isRunning = AtomicBoolean(false)
    private val isPlayingState = AtomicBoolean(false)
    private val isPaused = AtomicBoolean(false)
    private val isTurnComplete = AtomicBoolean(false)
    private val bytesPlayedInTurn = AtomicLong(0L)
    @Volatile
    private var currentGain: Float = VoiceConfig.FULL_PLAYBACK_GAIN
    @Volatile
    private var lastVoiceSample: Int = 0
    @Volatile
    private var duckRampGeneration: Int = 0
    // Slow playback AGC (owned by enqueue thread = session actor; reset per turn).
    @Volatile
    private var agcGain: Float = 1.0f
    private var playbackThread: Thread? = null

    init {
        initAudioTrack()
    }

    private fun initAudioTrack() {
        val minBufferSize = AudioTrack.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT)
        // 192,000 bytes = 2 full seconds of 48kHz 16-bit mono PCM headroom (upsampled from 24kHz).
        // Guarantees zero buffer underruns across network jitter and keeps hardware voip_rx AEC active.
        val bufferSize = maxOf(minBufferSize * 8, 192000)

        // USAGE_VOICE_COMMUNICATION lets Android hardware AEC pair playback reference with VOICE_COMMUNICATION mic.
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        val format = AudioFormat.Builder()
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(CHANNEL_CONFIG)
            .setEncoding(AUDIO_FORMAT)
            .build()

        val track = AudioTrack.Builder()
            .setAudioAttributes(attributes)
            .setAudioFormat(format)
            .setBufferSizeInBytes(bufferSize)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        runCatching { track.setVolume(currentGain) }
        audioTrack = track
    }

    fun notifyTurnComplete() {
        isTurnComplete.set(true)
    }

    fun resetTurnProgress() {
        bytesPlayedInTurn.set(0L)
        lastVoiceSample = 0
        agcGain = 1.0f
    }

    fun getTurnPlaybackDurationMs(): Long {
        // 48000 samples/s * 2 bytes/sample = 96 bytes per ms
        return bytesPlayedInTurn.get() / 96L
    }

    fun setDuckGain(gain: Float, smoothMs: Int = VoiceConfig.PLAYBACK_DUCK_RAMP_MS.toInt()) {
        val clamped = gain.coerceIn(0.05f, 1.0f)
        val generation = ++duckRampGeneration
        if (smoothMs <= 0) {
            currentGain = clamped
            applyTrackVolume(clamped)
        } else {
            val startGain = currentGain
            Thread {
                val steps = (smoothMs / 8).coerceAtLeast(1)
                for (step in 1..steps) {
                    if (generation != duckRampGeneration || !isRunning.get()) break
                    val fraction = step.toFloat() / steps.toFloat()
                    val value = startGain + (clamped - startGain) * fraction
                    currentGain = value
                    applyTrackVolume(value)
                    try {
                        Thread.sleep(8)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
                if (generation == duckRampGeneration) {
                    currentGain = clamped
                    applyTrackVolume(clamped)
                }
            }.apply {
                name = "AudioPlayerGainRamp"
                isDaemon = true
                start()
            }
        }
        VoiceDiagnostics.logPlayback(
            if (clamped < 0.99f) "ducked" else "resumed",
            "gain=$clamped smoothMs=$smoothMs"
        )
    }

    private fun applyTrackVolume(value: Float) {
        synchronized(trackLock) {
            runCatching {
                audioTrack?.let { track ->
                    if (track.state == AudioTrack.STATE_INITIALIZED) {
                        track.setVolume(value)
                    }
                }
            }
        }
    }

    fun duckForPossibleBargeIn() {
        setDuckGain(
            VoiceConfig.BARGE_IN_DUCK_GAIN,
            smoothMs = VoiceConfig.PLAYBACK_DUCK_RAMP_MS.toInt()
        )
    }

    fun restoreFullVolume() {
        if (isPaused.get()) {
            resumePlayback()
        }
        setDuckGain(
            VoiceConfig.FULL_PLAYBACK_GAIN,
            smoothMs = VoiceConfig.PLAYBACK_RESTORE_RAMP_MS.toInt()
        )
    }

    fun pausePlayback() {
        if (isPaused.getAndSet(true)) return
        synchronized(trackLock) {
            runCatching {
                audioTrack?.let { track ->
                    if (track.state == AudioTrack.STATE_INITIALIZED &&
                        track.playState == AudioTrack.PLAYSTATE_PLAYING
                    ) {
                        track.pause()
                    }
                }
            }
        }
        onPlaybackAmplitude(0f)
        VoiceDiagnostics.logPlayback("paused", "queuedChunks=${audioQueue.size}")
    }

    fun resumePlayback() {
        val wasPaused = isPaused.getAndSet(false)
        if (!wasPaused) return
        synchronized(trackLock) {
            runCatching {
                audioTrack?.let { track ->
                    if (track.state == AudioTrack.STATE_INITIALIZED &&
                        track.playState != AudioTrack.PLAYSTATE_PLAYING
                    ) {
                        track.play()
                    }
                }
            }
        }
        VoiceDiagnostics.logPlayback("resumed", "queuedChunks=${audioQueue.size}")
    }

    fun start() {
        if (isRunning.get()) return
        isRunning.set(true)

        playbackThread = Thread {
            try {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
            } catch (_: Exception) {}
            var silenceCounter = 0
            while (isRunning.get()) {
                try {
                    if (isPaused.get()) {
                        Thread.sleep(25)
                        continue
                    }

                    if (!isPlayingState.get()) {
                        val firstChunk = audioQueue.poll(30, TimeUnit.MILLISECONDS)
                        if (firstChunk != null && firstChunk.isNotEmpty()) {
                            isTurnComplete.set(false)
                            isPlayingState.set(true)
                            silenceCounter = 0
                            VoiceDiagnostics.logPlayback("started", "bytes=${firstChunk.size}")
                            onPlaybackStateChanged(true)

                            synchronized(trackLock) {
                                audioTrack?.let { track ->
                                    if (track.state == AudioTrack.STATE_INITIALIZED &&
                                        track.playState != AudioTrack.PLAYSTATE_PLAYING
                                    ) {
                                        try {
                                            track.setVolume(currentGain)
                                            track.play()
                                        } catch (e: Exception) {
                                            Log.e(TAG, "Error calling play(): ${e.message}")
                                        }
                                    }
                                }
                            }

                            writeToTrack(firstChunk)
                            val amplitude = AudioUtils.calculateRmsNormalized(firstChunk, firstChunk.size)
                            onPlaybackAmplitude(amplitude * currentGain)
                        }
                        continue
                    }

                    // Currently playing
                    val chunk = audioQueue.poll(20, TimeUnit.MILLISECONDS)
                    if (chunk != null && chunk.isNotEmpty()) {
                        silenceCounter = 0
                        val amplitude = AudioUtils.calculateRmsNormalized(chunk, chunk.size)
                        onPlaybackAmplitude(amplitude * currentGain)
                        writeToTrack(chunk)
                    } else {
                        silenceCounter++
                        // Clean turn completion:
                        // 1. If Gemini signaled turnComplete: wait 8 cycles (~160ms) of empty queue
                        // 2. If generating: wait 40 cycles (~800ms) to tolerate packet jitter
                        val shouldFinish = (isTurnComplete.get() && silenceCounter >= 8) || (silenceCounter >= 40)

                        if (shouldFinish && isPlayingState.get()) {
                            isPlayingState.set(false)
                            currentGain = VoiceConfig.FULL_PLAYBACK_GAIN
                            synchronized(trackLock) {
                                runCatching { audioTrack?.setVolume(currentGain) }
                            }
                            onPlaybackStateChanged(false)
                            onPlaybackAmplitude(0f)
                            VoiceDiagnostics.logPlayback(
                                "completed",
                                "playedMs=${getTurnPlaybackDurationMs()}"
                            )
                            onTurnPlaybackCompleted?.invoke()
                        }
                    }
                } catch (_: InterruptedException) {
                    break
                } catch (e: Exception) {
                    Log.e(TAG, "Error in playback worker: ${e.message}")
                }
            }
        }.apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    fun enqueueAudio(pcmData: ByteArray) {
        if (pcmData.size >= 16) {
            val (upsampled, nextLast) = AudioUtils.upsample24kTo48k(pcmData, lastVoiceSample)
            lastVoiceSample = nextLast
            if (upsampled.isNotEmpty()) {
                normalizeChunkInPlace(upsampled)
                audioQueue.offer(upsampled)
            }
        }
    }

    /**
     * Slow AGC toward a consistent RMS target + soft limiter. Attack is fast (level drops
     * quickly when audio gets loud), release is slow (gain recovers over many chunks) so
     * sentence-to-sentence loudness from the model does not pump up and down audibly.
     */
    private fun normalizeChunkInPlace(pcm48k: ByteArray) {
        val sampleCount = pcm48k.size / 2
        if (sampleCount <= 0) return

        var sumSquares = 0.0
        var i = 0
        while (i + 1 < pcm48k.size) {
            val sample = (pcm48k[i].toInt() and 0xFF) or (pcm48k[i + 1].toInt() shl 8)
            val signed = if (sample >= 32768) sample - 65536 else sample
            sumSquares += (signed.toDouble() * signed) / (32767.0 * 32767.0)
            i += 2
        }
        val rms = kotlin.math.sqrt(sumSquares / sampleCount.toDouble()).toFloat()

        if (rms > 0.004f) {
            val desired = (VoiceConfig.PLAYBACK_TARGET_RMS / rms).coerceIn(
                VoiceConfig.PLAYBACK_AGC_MIN_GAIN,
                VoiceConfig.PLAYBACK_AGC_MAX_GAIN
            )
            val alpha = if (desired < agcGain) 0.30f else 0.05f
            agcGain += (desired - agcGain) * alpha
        } else {
            // Drift back toward unity gain during silence so the next turn starts neutral.
            agcGain += (1.0f - agcGain) * 0.02f
        }

        val limiterThreshold = 0.92f * 32767f
        val headroom = 32767f - limiterThreshold
        val gain = agcGain
        var pos = 0
        while (pos + 1 < pcm48k.size) {
            val raw = (pcm48k[pos].toInt() and 0xFF) or (pcm48k[pos + 1].toInt() shl 8)
            val signed = (if (raw >= 32768) raw - 65536 else raw).toFloat()
            var value = signed * gain
            val absValue = kotlin.math.abs(value)
            if (absValue > limiterThreshold) {
                val excess = (absValue - limiterThreshold) / headroom
                val compressed = limiterThreshold + headroom * (1.0 - kotlin.math.exp(-excess.toDouble())).toFloat()
                value = if (value < 0f) -compressed else compressed
            }
            val clamped = value.coerceIn(-32767f, 32767f).toInt()
            pcm48k[pos] = (clamped and 0xFF).toByte()
            pcm48k[pos + 1] = ((clamped shr 8) and 0xFF).toByte()
            pos += 2
        }
    }

    /**
     * Instantly flushes audio playback upon confirmed user barge-in / interruption.
     */
    fun flush() {
        // Brief fade-out first so confirmed barge-in does not click/pop on the speaker.
        duckRampGeneration++
        if (isPlayingState.get()) {
            val startGain = currentGain
            val fadeSteps = (VoiceConfig.PLAYBACK_FADE_OUT_MS / 8L).toInt().coerceIn(1, 6)
            for (step in 1..fadeSteps) {
                val value = startGain * (1f - step.toFloat() / (fadeSteps + 1).toFloat())
                applyTrackVolume(value)
                try {
                    Thread.sleep(8)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
        val droppedChunks = audioQueue.size
        audioQueue.clear()
        lastVoiceSample = 0
        isPaused.set(false)
        isTurnComplete.set(true)
        currentGain = VoiceConfig.FULL_PLAYBACK_GAIN
        synchronized(trackLock) {
            try {
                audioTrack?.let {
                    if (it.state == AudioTrack.STATE_INITIALIZED) {
                        try { it.pause() } catch (_: Exception) {}
                        try { it.flush() } catch (_: Exception) {}
                        try { it.stop() } catch (_: Exception) {}
                        try { it.setVolume(VoiceConfig.FULL_PLAYBACK_GAIN) } catch (_: Exception) {}
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error flushing AudioTrack: ${e.message}")
            }
        }
        val wasPlaying = isPlayingState.getAndSet(false)
        if (wasPlaying || droppedChunks > 0) {
            VoiceDiagnostics.logPlayback(
                "flushed",
                "wasPlaying=$wasPlaying droppedChunks=$droppedChunks"
            )
            onPlaybackStateChanged(false)
            onPlaybackAmplitude(0f)
        }
    }

    fun stopPlayback() {
        flush()
    }

    fun isPlaying(): Boolean = isPlayingState.get() || !audioQueue.isEmpty()

    fun release() {
        isRunning.set(false)
        isPaused.set(false)
        lastVoiceSample = 0
        playbackThread?.interrupt()
        playbackThread = null
        audioQueue.clear()

        synchronized(trackLock) {
            try {
                audioTrack?.let {
                    if (it.playState == AudioTrack.PLAYSTATE_PLAYING) {
                        it.stop()
                    }
                    it.release()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error releasing AudioTrack: ${e.message}")
            } finally {
                audioTrack = null
            }
        }
    }

    private fun writeToTrack(chunk: ByteArray) {
        synchronized(trackLock) {
            var track = audioTrack
            if (track == null || track.state != AudioTrack.STATE_INITIALIZED) {
                initAudioTrack()
                track = audioTrack
            }
            track?.let { t ->
                if (t.state == AudioTrack.STATE_INITIALIZED && t.playState != AudioTrack.PLAYSTATE_PLAYING) {
                    try {
                        t.setVolume(currentGain)
                        t.play()
                    } catch (_: Exception) {}
                }
                val written = t.write(chunk, 0, chunk.size)
                if (written > 0) {
                    bytesPlayedInTurn.addAndGet(written.toLong())
                } else if (written < 0) {
                    Log.w(TAG, "AudioTrack write failed ($written). Reinitializing AudioTrack...")
                    try { t.release() } catch (_: Exception) {}
                    initAudioTrack()
                    audioTrack?.let { reloaded ->
                        try {
                            if (reloaded.state == AudioTrack.STATE_INITIALIZED) {
                                reloaded.setVolume(currentGain)
                                reloaded.play()
                                val retryWritten = reloaded.write(chunk, 0, chunk.size)
                                if (retryWritten > 0) {
                                    bytesPlayedInTurn.addAndGet(retryWritten.toLong())
                                }
                            }
                        } catch (e: Exception) {
                            Log.e(TAG, "Error playing recreated track: ${e.message}")
                        }
                    }
                }
            }
        }
    }
}
