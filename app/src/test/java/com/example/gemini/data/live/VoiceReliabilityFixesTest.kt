package com.example.gemini.data.live

import android.content.SharedPreferences
import android.media.AudioManager
import com.example.gemini.data.jarvis.JarvisPreferences
import com.example.gemini.data.permissions.AuraPermissionGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone
import kotlin.math.PI
import kotlin.math.sin

class VoiceReliabilityFixesTest {

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = linkedMapOf<String, Any?>()

        override fun getAll(): MutableMap<String, *> = data.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = (data[key] as? String) ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = (data[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (data[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (data[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (data[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = linkedMapOf<String, Any?>()
            private var clearAll = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = values?.toSet()
            }
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun remove(key: String?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = REMOVE_SENTINEL
            }
            override fun clear(): SharedPreferences.Editor = apply { clearAll = true }

            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                if (clearAll) data.clear()
                for ((k, v) in pending) {
                    if (v === REMOVE_SENTINEL) data.remove(k) else data[k] = v
                }
            }
        }

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}

        private object REMOVE_SENTINEL
    }

    private fun speechFrame(frameIdx: Int = 0, amp: Float = 0.20f): ByteArray {
        val sr = VoiceConfig.MIC_SAMPLE_RATE.toDouble()
        val out = ByteArray(VoiceConfig.FRAME_BYTES)
        for (n in 0 until VoiceConfig.SAMPLES_PER_FRAME) {
            val t = (frameIdx * VoiceConfig.SAMPLES_PER_FRAME + n) / sr
            val s = 0.45 * sin(2.0 * PI * 145.0 * t) +
                0.35 * sin(2.0 * PI * 680.0 * t) +
                0.20 * sin(2.0 * PI * 1650.0 * t)
            val pcm = (s.toFloat() * amp).coerceIn(-1f, 1f) * 32767f
            val v = pcm.toInt().toShort()
            out[n * 2] = (v.toInt() and 0xFF).toByte()
            out[n * 2 + 1] = ((v.toInt() shr 8) and 0xFF).toByte()
        }
        return out
    }

    @Test
    fun `AssistantAudioFocusPolicy never holds MODE_IN_COMMUNICATION and acquires transient duck focus only during playback`() {
        var audioMode = AudioManager.MODE_NORMAL
        var focusRequestCount = 0
        var focusAbandonCount = 0
        val policy = AssistantAudioFocusPolicy(
            getMode = { audioMode },
            setMode = { audioMode = it },
            requestTransientDuckFocus = {
                focusRequestCount++
                true
            },
            abandonTransientFocus = {
                focusAbandonCount++
            }
        )

        policy.onSessionStart()
        assertEquals(AudioManager.MODE_NORMAL, audioMode)
        assertEquals(0, focusRequestCount)
        assertFalse(policy.isPlaybackFocusHeld)

        policy.beginAssistantPlayback()
        assertEquals(1, focusRequestCount)
        assertTrue(policy.isPlaybackFocusHeld)
        assertEquals(AudioManager.MODE_NORMAL, audioMode)

        policy.endAssistantPlayback()
        assertEquals(1, focusAbandonCount)
        assertFalse(policy.isPlaybackFocusHeld)
        assertEquals(AudioManager.MODE_NORMAL, audioMode)

        // If device happened to start in MODE_IN_COMMUNICATION, policy normalizes back and stops cleanly
        audioMode = AudioManager.MODE_IN_COMMUNICATION
        policy.beginAssistantPlayback()
        policy.onSessionStop()
        assertEquals(AudioManager.MODE_NORMAL, audioMode)
        assertFalse(policy.isPlaybackFocusHeld)
        assertEquals(2, focusAbandonCount)
    }

    @Test
    fun `manual activity VAD streams zero idle frames and sends activityStart and activityEnd cleanly`() {
        VoiceDiagnostics.debugEnabled = false
        var now = 2_000L
        val openGate = DefaultSpeakerGate(enabledProvider = { false })
        val controller = VoiceSessionController(
            speakerGate = openGate,
            clockMs = { now }
        )

        val ws = object : VoiceAudioTransport {
            var starts = 0
            var ends = 0
            val chunks = mutableListOf<ByteArray>()
            override fun isSessionReady(): Boolean = true
            override fun isManualActivityControl(): Boolean = true
            override fun sendActivityStart() { starts++ }
            override fun sendActivityEnd() { ends++ }
            override fun sendAudioChunk(pcm16k: ByteArray) { chunks.add(pcm16k) }
            override fun sendExactDirective(prompt: String, turnComplete: Boolean) {}
        }

        controller.startSessionForTest(ws)

        // 25 frames (500ms) of silence must emit zero frames and zero activityStart calls
        repeat(25) {
            now += 20L
            controller.driveEventForTest(VoiceSessionController.VoiceEvent.MicFrameCaptured(ByteArray(VoiceConfig.FRAME_BYTES), 0f, AudioFrequencyData()))
        }
        assertEquals(0, ws.starts)
        assertEquals(0, ws.ends)
        assertEquals(0, ws.chunks.size)

        // Brief 5-frame noise spike (100ms < 140ms MIN_SPEECH_MS_TO_START_TURN) must also emit zero frames
        repeat(5) { idx ->
            now += 20L
            controller.driveEventForTest(VoiceSessionController.VoiceEvent.MicFrameCaptured(speechFrame(idx), 0.3f, AudioFrequencyData()))
        }
        assertEquals(0, ws.starts)
        assertEquals(0, ws.chunks.size)

        // Reset, then sustained 1s speech triggers activityStart + includes pre-roll, followed by 800ms silence -> activityEnd
        repeat(20) {
            now += 20L
            controller.driveEventForTest(VoiceSessionController.VoiceEvent.MicFrameCaptured(ByteArray(VoiceConfig.FRAME_BYTES), 0f, AudioFrequencyData()))
        }
        repeat(50) { idx ->
            now += 20L
            controller.driveEventForTest(VoiceSessionController.VoiceEvent.MicFrameCaptured(speechFrame(idx), 0.5f, AudioFrequencyData()))
        }
        assertEquals(1, ws.starts)
        assertTrue(ws.chunks.size >= VoiceConfig.PRE_ROLL_FRAMES)

        repeat(42) {
            now += 20L
            controller.driveEventForTest(VoiceSessionController.VoiceEvent.MicFrameCaptured(ByteArray(VoiceConfig.FRAME_BYTES), 0f, AudioFrequencyData()))
        }
        assertEquals(1, ws.ends)
    }

    @Test
    fun `manual activity path runs acoustic soft boost and streams boosted quiet speech with zero idle frames`() {
        VoiceDiagnostics.debugEnabled = false
        var now = 4_000L
        val openGate = DefaultSpeakerGate(enabledProvider = { false })
        val controller = VoiceSessionController(
            speakerGate = openGate,
            clockMs = { now },
            softSpeechBoostProvider = { true }
        )

        val ws = object : VoiceAudioTransport {
            var starts = 0
            var ends = 0
            val chunks = mutableListOf<ByteArray>()
            override fun isSessionReady(): Boolean = true
            override fun isManualActivityControl(): Boolean = true
            override fun sendActivityStart() { starts++ }
            override fun sendActivityEnd() { ends++ }
            override fun sendAudioChunk(pcm16k: ByteArray) { chunks.add(pcm16k) }
            override fun sendExactDirective(prompt: String, turnComplete: Boolean) {}
        }

        controller.startSessionForTest(ws)

        // Idle silence sends zero frames
        repeat(20) {
            now += 20L
            controller.driveEventForTest(VoiceSessionController.VoiceEvent.MicFrameCaptured(ByteArray(VoiceConfig.FRAME_BYTES), 0f, AudioFrequencyData()))
        }
        assertEquals(0, ws.starts)
        assertEquals(0, ws.chunks.size)

        // Quiet speech (~ -41 dBFS, amp = 0.020f): acoustic filter should soft-boost it and manual path should send it
        val rawFrames = (0 until 20).map { speechFrame(it, amp = 0.020f) }
        val rawRms = run {
            val f = rawFrames.first()
            var sumSq = 0.0
            for (i in 0 until f.size / 2) {
                val lo = f[i * 2].toInt() and 0xFF
                val hi = f[i * 2 + 1].toInt()
                val s = ((hi shl 8) or lo).toShort() / 32768.0
                sumSq += s * s
            }
            kotlin.math.sqrt(sumSq / (f.size / 2))
        }

        for (raw in rawFrames) {
            now += 20L
            controller.driveEventForTest(VoiceSessionController.VoiceEvent.MicFrameCaptured(raw, 0.15f, AudioFrequencyData()))
        }
        assertEquals(1, ws.starts)
        assertTrue("Expected boosted speech frames to be streamed", ws.chunks.isNotEmpty())
        val maxSentRms = ws.chunks.maxOf { f ->
            var sumSq = 0.0
            for (i in 0 until f.size / 2) {
                val lo = f[i * 2].toInt() and 0xFF
                val hi = f[i * 2 + 1].toInt()
                val s = ((hi shl 8) or lo).toShort() / 32768.0
                sumSq += s * s
            }
            kotlin.math.sqrt(sumSq / (f.size / 2))
        }
        assertTrue("Manual path must send soft-boosted PCM (maxSentRms=$maxSentRms > rawRms=$rawRms)", maxSentRms > rawRms * 1.15)

        // Trailing silence closes turn cleanly
        repeat(45) {
            now += 20L
            controller.driveEventForTest(VoiceSessionController.VoiceEvent.MicFrameCaptured(ByteArray(VoiceConfig.FRAME_BYTES), 0f, AudioFrequencyData()))
        }
        assertEquals(1, ws.ends)
    }

    @Test
    fun `HindiAsrNormalizer suppresses reported foreign ASR hallucinations and keeps valid short Hinglish words`() {
        assertTrue(HindiAsrNormalizer.isNoiseOrForeignHallucination("salud"))
        assertTrue(HindiAsrNormalizer.isNoiseOrForeignHallucination("en abril"))
        assertTrue(HindiAsrNormalizer.isNoiseOrForeignHallucination("Ablam"))
        assertTrue(HindiAsrNormalizer.isNoiseOrForeignHallucination("auschwitz"))
        assertTrue(HindiAsrNormalizer.isNoiseOrForeignHallucination("nareszcie"))
        assertTrue(HindiAsrNormalizer.isNoiseOrForeignHallucination("xz"))

        assertFalse(HindiAsrNormalizer.isNoiseOrForeignHallucination("hi"))
        assertFalse(HindiAsrNormalizer.isNoiseOrForeignHallucination("ok"))
        assertFalse(HindiAsrNormalizer.isNoiseOrForeignHallucination("ha"))
        assertFalse(HindiAsrNormalizer.isNoiseOrForeignHallucination("na"))
        assertFalse(HindiAsrNormalizer.isNoiseOrForeignHallucination("tv"))
        assertFalse(HindiAsrNormalizer.isNoiseOrForeignHallucination("abhi kitne baje hain"))
    }

    @Test
    fun `mergeVoiceTranscriptChunks deduplicates exact repeats, cumulative prefixes, and overlaps`() {
        assertEquals(
            "Abhi 7 baj ke 51 minute hue hain.",
            ChatContextBridge.mergeVoiceTranscriptChunks(
                "Abhi 7 baj ke 51 minute hue hain.",
                "Abhi 7 baj ke 51 minute hue hain."
            )
        )
        assertEquals(
            "Abhi 7 baj ke 51 minute",
            ChatContextBridge.mergeVoiceTranscriptChunks(
                "Abhi 7 baj",
                "Abhi 7 baj ke 51 minute"
            )
        )
        assertEquals(
            "Haan sun raha hoon bhai",
            ChatContextBridge.mergeVoiceTranscriptChunks(
                "Haan sun raha ",
                "sun raha hoon bhai"
            )
        )
        assertEquals(
            "Main abhi",
            ChatContextBridge.mergeVoiceTranscriptChunks("Main", "abhi")
        )
    }

    @Test
    fun `formatLocalDateTime always uses explicit IST timezone even when JVM default is UTC`() {
        val originalTz = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            // 2026-12-17 14:21:00 UTC == 2026-12-17 19:51:00 IST (07:51 PM Asia/Kolkata)
            val instantMs = 1797517260_000L
            val ist = TimeZone.getTimeZone("Asia/Kolkata")
            val formatted = AuraLiveVoiceManager.formatLocalDateTime(nowMs = instantMs, timeZone = ist)
            assertTrue("Expected 07:51 PM IST in '$formatted'", formatted.contains("07:51 PM"))
            assertTrue("Expected Asia/Kolkata in '$formatted'", formatted.contains("Asia/Kolkata"))
            assertTrue("Expected UTC+05:30 in '$formatted'", formatted.contains("UTC+05:30"))
            assertFalse("Must never show UTC 02:21 PM for IST", formatted.contains("02:21 PM"))
        } finally {
            TimeZone.setDefault(originalTz)
        }
    }

    @Test
    fun `JarvisPreferences voice defaults migration v2 runs once and preserves later user changes`() {
        val prefs = InMemorySharedPreferences().apply {
            edit()
                .putInt(JarvisPreferences.KEY_VOICE_DEFAULTS_MIGRATION_VERSION, 1)
                .putBoolean("respond_only_to_my_voice", true)
                .putBoolean("permanent_male_voice", true)
                .putBoolean("voice_strict_owner_gate_v2", true)
                .putFloat("mic_sensitivity_level", 0.58f)
                .putString("noise_filter_strength", "strong")
                .putBoolean("offer_resume_after_interrupt", true)
                .putBoolean("show_voice_debug_overlay", true)
                .apply()
        }

        try {
            JarvisPreferences.resetForTest()
            JarvisPreferences.initForTest(prefs)

            assertEquals(
                JarvisPreferences.VOICE_DEFAULTS_MIGRATION_VERSION,
                prefs.getInt(JarvisPreferences.KEY_VOICE_DEFAULTS_MIGRATION_VERSION, 0)
            )
            assertEquals("Jago Jarvis", JarvisPreferences.wakePhrase.value)
            assertEquals(800, JarvisPreferences.voiceSilenceDurationMs.value)
            assertFalse(JarvisPreferences.respondOnlyToMyVoice.value)
            assertFalse(JarvisPreferences.voiceStrictOwnerGate.value)
            assertFalse(JarvisPreferences.permanentMaleVoice.value)
            assertEquals(0.72f, JarvisPreferences.micSensitivityLevel.value, 0.001f)
            assertEquals("normal", JarvisPreferences.noiseFilterStrength.value)
            assertFalse(JarvisPreferences.offerResumeAfterInterrupt.value)
            assertFalse(JarvisPreferences.showVoiceDebugOverlay.value)
            assertTrue(JarvisPreferences.autoSkipAdReels.value)
            assertTrue(JarvisPreferences.autoSkipYouTubeAds.value)
            assertEquals(
                JarvisPreferences.AUTO_SKIP_DEFAULTS_MIGRATION_VERSION,
                prefs.getInt(JarvisPreferences.KEY_AUTO_SKIP_DEFAULTS_MIGRATION_VERSION, 0)
            )

            // Simulate user manually customizing preferences after migration
            JarvisPreferences.micSensitivityLevel.set(0.85f)
            JarvisPreferences.liveVoice.set("Aoede")
            JarvisPreferences.autoSkipAdReels.set(false)
            JarvisPreferences.autoSkipYouTubeAds.set(false)

            // Second init must NOT overwrite manual choices
            JarvisPreferences.resetForTest()
            JarvisPreferences.initForTest(prefs)
            assertEquals(0.85f, JarvisPreferences.micSensitivityLevel.value, 0.001f)
            assertEquals("Aoede", JarvisPreferences.liveVoice.value)
            assertFalse(JarvisPreferences.autoSkipAdReels.value)
            assertFalse(JarvisPreferences.autoSkipYouTubeAds.value)
        } finally {
            JarvisPreferences.resetForTest()
        }
    }

    @Test
    fun `AudioFocus loss during Reels or external media never freezes Aura mic capture`() {
        VoiceDiagnostics.debugEnabled = false
        var now = 3_000L
        var focusPauseCallbacks = mutableListOf<Boolean>()
        val openGate = DefaultSpeakerGate(enabledProvider = { false })
        val controller = VoiceSessionController(
            speakerGate = openGate,
            clockMs = { now }
        )
        val ws = object : VoiceAudioTransport {
            val chunks = mutableListOf<ByteArray>()
            override fun isSessionReady(): Boolean = true
            override fun isManualActivityControl(): Boolean = true
            override fun sendActivityStart() {}
            override fun sendActivityEnd() {}
            override fun sendAudioChunk(pcm16k: ByteArray) { chunks.add(pcm16k) }
            override fun sendExactDirective(prompt: String, turnComplete: Boolean) {}
        }
        val callbacks = VoiceUiCallbacks(
            onStateVisualChanged = { _, _, _ -> },
            onAmplitudeChanged = {},
            onSpokenSentenceUpdated = {},
            onUserTurnStarted = {},
            onBargeInConfirmed = {},
            onMicPermissionOrHardwareError = {},
            onFocusPausedChanged = { focusPauseCallbacks.add(it) }
        )
        controller.startSessionForTest(ws, callbacks)

        // Simulate Instagram Reels / YouTube acquiring audio focus
        controller.driveEventForTest(VoiceSessionController.VoiceEvent.AudioFocusChanged(HeadsetAudioRouter.AudioFocusState.LOST_TRANSIENT))
        controller.driveEventForTest(VoiceSessionController.VoiceEvent.AudioFocusChanged(HeadsetAudioRouter.AudioFocusState.LOST))
        assertTrue("Mic must never pause on focus loss", focusPauseCallbacks.none { it })

        // Sustained user speech while Reels runs -> must still trigger activity and stream!
        repeat(14) { idx ->
            now += 20L
            controller.driveEventForTest(VoiceSessionController.VoiceEvent.MicFrameCaptured(speechFrame(idx), 0.45f, AudioFrequencyData()))
        }
        assertTrue("Mic frames must continue streaming during focus loss", ws.chunks.isNotEmpty())
    }

    @Test
    fun `Dynamic voice target and YouTube casual-chatter guard behave deterministically`() {
        assertEquals("Aoede" to "female", GeminiConstants.resolveDynamicVoiceTarget(null, "female", "Charon"))
        assertEquals("Kore" to "female", GeminiConstants.resolveDynamicVoiceTarget("", "ladki", "Aoede"))
        assertEquals("Charon" to "male", GeminiConstants.resolveDynamicVoiceTarget("", "male", "Aoede"))
        assertEquals("Orus" to "male", GeminiConstants.resolveDynamicVoiceTarget("", "male", "Charon"))
        assertEquals("Leda" to "female", GeminiConstants.resolveDynamicVoiceTarget("leda", null, "Charon"))

        assertFalse(AuraLiveVoiceManager.hasExplicitYouTubePlayIntent("dekh raha hoon", "graph"))
        assertFalse(AuraLiveVoiceManager.hasExplicitYouTubePlayIntent("haan theek hai", "random"))
        assertTrue(AuraLiveVoiceManager.hasExplicitYouTubePlayIntent("YouTube par Kesariya chalao", "Kesariya"))
        assertTrue(AuraLiveVoiceManager.hasExplicitYouTubePlayIntent("play arijit singh song", "arijit singh"))

        assertEquals(
            com.example.gemini.data.voice.AgyVoicePreferences.LANGUAGE_AUTO,
            com.example.gemini.data.voice.AgyVoicePreferences.DEFAULT_LANGUAGE
        )
    }

    @Test
    fun `PendingAccessibilityQueue auto-retries within 60s TTL, expires afterward, and clears cleanly`() {
        var now = 50_000L
        val queue = AuraPermissionGate.PendingAccessibilityQueue(ttlMs = 60_000L, clockMs = { now })

        var retried = 0
        queue.enqueue("Short-video swipe (up)") { retried++ }
        assertTrue(queue.hasPending())

        now += 15_000L
        val action = queue.consumeIfValid()
        assertNotNull(action)
        action!!.onRetry()
        assertEquals(1, retried)
        assertFalse(queue.hasPending())
        assertNull(queue.consumeIfValid())

        // Expired after > 60s
        queue.enqueue("Screen scroll") { retried++ }
        now += 61_000L
        assertFalse(queue.hasPending())
        assertNull(queue.consumeIfValid())
        assertEquals(1, retried)

        // Explicit clear (e.g. session stop / cancel)
        queue.enqueue("Tap item") { retried++ }
        assertTrue(queue.hasPending())
        queue.clear()
        assertFalse(queue.hasPending())
        assertNull(queue.consumeIfValid())
    }

    @Test
    fun `evaluateVolumeOutcome does not blame Safe Volume when lowering volume fails`() {
        val lowerBlocked = DeviceControlHelper.evaluateVolumeOutcome(
            streamLabel = "Media",
            action = "set",
            requestedPercent = 10,
            targetStep = 2,
            beforeStep = 10,
            afterStep = 10,
            maxStep = 15
        )
        assertFalse(lowerBlocked.verified)
        assertFalse(lowerBlocked.cappedBySystem)
        assertFalse(lowerBlocked.errorReason.orEmpty().contains("Safe Volume"))
    }
}
