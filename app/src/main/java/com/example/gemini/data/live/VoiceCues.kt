package com.example.gemini.data.live

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI
import kotlin.math.sin

/**
 * Lightweight synthesized audio chimes for Phase 2B (PRD FR-11).
 *
 * Plays short rising/falling two-tone cues on its own short-lived `AudioTrack`
 * (`USAGE_MEDIA`), never touching `AudioPlayer` or the voice session's audio clock.
 * Respects ringer/silent mode and current media volume; any failure is a silent no-op.
 */
object VoiceCues {
    private const val SAMPLE_RATE = 24_000
    private const val TONE_MS = 90
    private val generation = AtomicLong(0L)
    private val mainHandler = Handler(Looper.getMainLooper())

    fun playReadyChime(context: Context?) {
        if (!VoiceFeatureFlags.voiceCues.value) return
        playTwoTone(context, startHz = 660.0, endHz = 880.0)
    }

    fun playEndChime(context: Context?) {
        if (!VoiceFeatureFlags.voiceCues.value) return
        playTwoTone(context, startHz = 880.0, endHz = 660.0)
    }

    private fun playTwoTone(context: Context?, startHz: Double, endHz: Double) {
        val ctx = context?.applicationContext ?: return
        runCatching {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            val gain = when (am.ringerMode) {
                AudioManager.RINGER_MODE_SILENT -> return
                AudioManager.RINGER_MODE_VIBRATE -> 0.30f
                else -> 0.65f
            }
            val gen = generation.incrementAndGet()
            val samplesPerTone = (SAMPLE_RATE * TONE_MS) / 1000
            val totalSamples = samplesPerTone * 2
            val pcm = ShortArray(totalSamples)
            fillTone(pcm, 0, samplesPerTone, startHz, gain)
            fillTone(pcm, samplesPerTone, samplesPerTone, endHz, gain)

            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(SAMPLE_RATE)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(totalSamples * 2)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()

            track.write(pcm, 0, totalSamples)
            if (gen != generation.get()) {
                runCatching { track.release() }
                return
            }
            track.play()
            mainHandler.postDelayed({
                runCatching {
                    track.stop()
                    track.release()
                }
            }, (TONE_MS * 2L) + 120L)
        }
    }

    private fun fillTone(dest: ShortArray, offset: Int, count: Int, freqHz: Double, gain: Float) {
        val fadeSamples = (count * 0.15).toInt().coerceAtLeast(1)
        for (i in 0 until count) {
            val env = when {
                i < fadeSamples -> i.toFloat() / fadeSamples
                i > count - fadeSamples -> (count - i).toFloat() / fadeSamples
                else -> 1f
            }
            val s = sin(2.0 * PI * freqHz * i / SAMPLE_RATE) * gain * env
            dest[offset + i] = (s * Short.MAX_VALUE).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
    }
}
