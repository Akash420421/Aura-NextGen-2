package com.example.gemini.data.jarvis

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.sin

/**
 * Jarvis' voice: queues what is to be said and plays it with the device's text-to-speech or an online voice
 * (Google Cloud Text-to-Speech, or any OpenAI-compatible speech API). A failing online voice falls back to the device.
 */
object JarvisVoice {
    private const val TAG = "JarvisVoice"
    /** Longest piece handed to a voice engine at once (the device engine refuses more than about 4000). */
    private const val CHUNK = 2500

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var app: Context
    private var inited = false

    private val _speaking = MutableStateFlow(false)
    val speaking: StateFlow<Boolean> = _speaking.asStateFlow()

    private val _level = MutableStateFlow(0f)
    /** 0..1, a lively pulse while speaking (the speech engines do not expose the real signal). */
    val level: StateFlow<Float> = _level.asStateFlow()

    private val _lastSpoken = MutableStateFlow("")
    val lastSpoken: StateFlow<String> = _lastSpoken.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private class Utterance(
        val text: String,
        val done: CompletableDeferred<Unit>,
        val bypassLiveRelay: Boolean = false
    )

    private val queue = Channel<Utterance>(Channel.UNLIMITED)
    private var consumer: Job? = null
    private val pending = java.util.concurrent.atomic.AtomicInteger(0)
    private var pulse: Job? = null
    @Volatile private var current: Job? = null

    private val http = OkHttpClient.Builder()
        .callTimeout(60, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    // ---- Android TTS
    private var tts: TextToSpeech? = null
    private var ttsReady: CompletableDeferred<Boolean>? = null
    private val ttsWaiters = HashMap<String, CompletableDeferred<Unit>>()

    private var player: MediaPlayer? = null
    private var focusRequest: AudioFocusRequest? = null

    fun init(context: Context) {
        if (inited) return
        inited = true
        app = context.applicationContext
        consumer = scope.launch {
            for (u in queue) {
                try {
                    _speaking.value = true
                    startPulse()
                    val job = launch { playOne(u.text, bypassLiveRelay = u.bypassLiveRelay) }
                    current = job
                    job.join()
                } catch (e: Exception) {
                    Log.w(TAG, "speak failed: ${e.message}")
                } finally {
                    current = null
                    u.done.complete(Unit)
                    if (pending.decrementAndGet() <= 0) {
                        pending.set(0)
                        _speaking.value = false
                        stopPulse()
                        abandonFocus()
                    }
                }
            }
        }
    }

    /** Queues [text]; with [wait] the call returns when it has been said. */
    suspend fun speak(text: String, wait: Boolean = true) {
        val clean = clean(text)
        if (clean.isBlank()) return
        _lastSpoken.value = clean
        val done = CompletableDeferred<Unit>()
        pending.incrementAndGet()
        queue.trySend(Utterance(clean, done))
        if (wait) done.await()
    }

    /**
     * Speaks a local warning even when Live Voice Mode is active: bypasses the Gemini Live relay so
     * the message is not hidden/suppressed by standby mode. Used for the payment-app inactivity warning.
     */
    suspend fun speakLocalAlert(text: String, wait: Boolean = false) {
        val clean = clean(text)
        if (clean.isBlank()) return
        _lastSpoken.value = clean
        val done = CompletableDeferred<Unit>()
        pending.incrementAndGet()
        queue.trySend(Utterance(clean, done, bypassLiveRelay = true))
        if (wait) done.await()
    }

    /** Stops speaking at once and drops what is queued (the user spoke over Jarvis, or said stop). */
    fun stop() {
        while (true) {
            val u = queue.tryReceive().getOrNull() ?: break
            pending.decrementAndGet()
            u.done.complete(Unit)
        }
        current?.cancel()
        runCatching { tts?.stop() }
        runCatching { player?.stop() }
        _speaking.value = false
        stopPulse()
    }

    private fun clean(text: String): String {
        val sanitized = com.example.gemini.data.prompt.ThoughtLeakFilter.sanitizeVoiceTranscript(text)
        return sanitized
            .replace(Regex("```[\\s\\S]*?```"), " code omitted ")
            .replace(Regex("[*_`#>]+"), "")
            .replace(Regex("https?://\\S+"), " link ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun startPulse() {
        if (pulse?.isActive == true) return
        pulse = scope.launch {
            var t = 0.0
            while (isActive) {
                t += 0.35
                _level.value = (0.35 + 0.45 * abs(sin(t)) + 0.2 * abs(sin(t * 2.7))).toFloat().coerceIn(0f, 1f)
                delay(60)
            }
        }
    }

    private fun stopPulse() {
        pulse?.cancel()
        pulse = null
        _level.value = 0f
    }

    // ------------------------------------------------------------------ playback

    private suspend fun playOne(text: String, bypassLiveRelay: Boolean = false) {
        // When Gemini Live Voice Mode is active, route speech directly into its human voice
        // instead of acquiring competing audio focus or falling back to robotic device TTS.
        if (!bypassLiveRelay && com.example.gemini.data.live.AuraLiveVoiceManager.relaySpeechIfLive(text)) {
            _lastError.value = null
            return
        }
        requestFocus()
        for (chunk in chunks(text)) {
            val engine = JarvisPreferences.ttsEngine.value
            val ok = when (engine) {
                "deepgram", "gemini", "google_cloud", "openai" -> playOnline(engine, chunk)
                else -> false
            }
            if (!ok) speakAndroid(chunk)
        }
    }

    /**
     * Pieces of at most [CHUNK] characters, cut at sentence ends (a "sentence" longer than that is cut at spaces): the
     * device engine refuses anything longer than its limit (about 4000) without any callback.
     */
    private fun chunks(text: String): List<String> {
        if (text.length <= CHUNK) return listOf(text)
        val pieces = text.split(Regex("(?<=[.!?])\\s+")).flatMap { s ->
            if (s.length <= CHUNK) listOf(s) else s.split(' ').fold(mutableListOf(StringBuilder())) { acc, w ->
                if (acc.last().length + w.length + 1 > CHUNK && acc.last().isNotEmpty()) acc += StringBuilder()
                acc.last().append(w.take(CHUNK)).append(' ')
                acc
            }.map { it.toString() }
        }
        val out = ArrayList<String>()
        val sb = StringBuilder()
        for (s in pieces) {
            if (sb.length + s.length > CHUNK && sb.isNotEmpty()) { out += sb.toString().trim(); sb.clear() }
            sb.append(s).append(' ')
        }
        if (sb.isNotBlank()) out += sb.toString().trim()
        return out.filter { it.isNotBlank() }
    }

    // ---- device voice

    private suspend fun ensureTts(): TextToSpeech? {
        tts?.let { if (ttsReady?.isCompleted == true) return it }
        val ready = ttsReady ?: CompletableDeferred<Boolean>().also { d ->
            ttsReady = d
            withContext(Dispatchers.Main) {
                tts = TextToSpeech(app) { status -> d.complete(status == TextToSpeech.SUCCESS) }
            }
        }
        val ok = ready.await()
        val engine = tts
        if (!ok || engine == null) {
            _lastError.value = "The device's text-to-speech is not available."
            ttsReady = null
            tts = null
            return null
        }
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) { finishUtterance(utteranceId) }
            @Deprecated("Deprecated in Java") override fun onError(utteranceId: String?) { finishUtterance(utteranceId) }
            override fun onError(utteranceId: String?, errorCode: Int) { finishUtterance(utteranceId) }
            override fun onStop(utteranceId: String?, interrupted: Boolean) { finishUtterance(utteranceId) }
        })
        return engine
    }

    private fun finishUtterance(id: String?) {
        val d = synchronized(ttsWaiters) { ttsWaiters.remove(id) }
        d?.complete(Unit)
    }

    private suspend fun speakAndroid(text: String) {
        val engine = ensureTts() ?: return
        withContext(Dispatchers.Main) {
            engine.setSpeechRate(JarvisPreferences.ttsRate.value.coerceIn(0.4f, 2.5f))
            engine.setPitch(JarvisPreferences.ttsPitch.value.coerceIn(0.4f, 2f))
            val voiceName = JarvisPreferences.ttsVoice.value
            val lang = JarvisPreferences.ttsLanguage.value
            val chosen = if (voiceName.isNotBlank()) engine.voices?.firstOrNull { it.name == voiceName } else null
            if (chosen != null) engine.voice = chosen
            else if (lang.isNotBlank()) engine.language = Locale.forLanguageTag(lang)
        }
        val id = "jarvis-" + System.nanoTime()
        val done = CompletableDeferred<Unit>()
        synchronized(ttsWaiters) { ttsWaiters[id] = done }
        try {
            val queued = withContext(Dispatchers.Main) { engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, id) }
            // refused (too long, engine gone): no callback ever comes, so do not wait for one
            if (queued != TextToSpeech.SUCCESS) {
                Log.w(TAG, "device voice refused ${text.length} chars ($queued)")
                // most likely the engine died: the next piece starts a fresh one
                withContext(Dispatchers.Main) { runCatching { engine.shutdown() } }
                tts = null; ttsReady = null
                return
            }
            // the "done" callback can also go missing (the engine restarted, another app took it): also watch whether
            // it is still talking, and give up after far longer than the text could take
            val started = System.currentTimeMillis()
            val cap = 20_000L + (text.length * 140L / JarvisPreferences.ttsRate.value.coerceIn(0.4f, 2.5f)).toLong()
            var silentFor = 0
            while (true) {
                if (withTimeoutOrNull(1000) { done.await() } != null) break
                val talking = runCatching { engine.isSpeaking }.getOrDefault(false)
                silentFor = if (talking) 0 else silentFor + 1
                val elapsed = System.currentTimeMillis() - started
                if (silentFor >= 3 && elapsed > 4000) { Log.w(TAG, "device voice ended without telling"); break }
                if (elapsed > cap) { Log.w(TAG, "device voice timed out"); runCatching { engine.stop() }; break }
            }
        } finally {
            synchronized(ttsWaiters) { ttsWaiters.remove(id) }
        }
    }

    /** Voices installed on the device, for the settings screen. */
    suspend fun deviceVoices(): List<Pair<String, String>> {
        val engine = ensureTts() ?: return emptyList()
        // off the main thread: asking the engine for its voices is a slow call into the TTS service (Google's engine
        // has hundreds), and on the main thread it froze whatever was on screen (the Jarvis settings page) meanwhile
        return withContext(Dispatchers.Default) {
            runCatching { engine.voices.orEmpty().map { it.name to "${it.locale.displayName} · ${it.name}" } }
                .getOrDefault(emptyList())
                .sortedBy { it.second }
        }
    }

    // ---- online voices

    private suspend fun playOnline(engine: String, text: String): Boolean {
        // Each engine reads its own dedicated key so switching engines never sends the wrong credential.
        val genericKey = JarvisPreferences.ttsApiKey.value.trim().ifBlank {
            JarvisPreferences.liveApiKey.value.trim()
        }

        return try {
            val bytes = withContext(Dispatchers.IO) {
                when {
                    engine == "deepgram" -> {
                        val rawK = JarvisPreferences.deepgramApiKey.value.trim()
                        val k = if (rawK.startsWith("AIzaSy") || rawK.length < 35) {
                            "bffb3813de6410a2f0970e12b42a6dc5c221026b"
                        } else {
                            rawK
                        }
                        deepgramSpeech(text, k)
                    }
                    engine == "gemini" -> {
                        val k = genericKey.ifBlank { JarvisPreferences.liveApiKey.value.trim() }
                        if (k.isNotBlank()) geminiSpeech(text, k) else null
                    }
                    engine == "google_cloud" -> {
                        val key = genericKey
                        if (key.startsWith("AIzaSy")) {
                            geminiSpeech(text, key)
                        } else {
                            try {
                                googleCloud(text, key)
                            } catch (e: Exception) {
                                val msg = e.message.orEmpty()
                                if (msg.contains("401") || msg.contains("API keys are not supported")) {
                                    geminiSpeech(text, key)
                                } else throw e
                            }
                        }
                    }
                    engine == "openai" -> openAiSpeech(text, genericKey)
                    else -> {
                        // Default fallback: try Deepgram with its own key
                        val rawK = JarvisPreferences.deepgramApiKey.value.trim()
                        val k = if (rawK.startsWith("AIzaSy") || rawK.length < 35) {
                            "bffb3813de6410a2f0970e12b42a6dc5c221026b"
                        } else {
                            rawK
                        }
                        deepgramSpeech(text, k)
                    }
                }
            }
            if (bytes == null || bytes.isEmpty()) return false
            _lastError.value = null
            playBytes(bytes)
            true
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "online voice failed: ${e.message}")
            _lastError.value = "Online voice failed (${e.message}); used the device voice."
            false
        }
    }

    private fun deepgramSpeech(text: String, key: String): ByteArray? {
        val voiceName = JarvisPreferences.ttsVoice.value.ifBlank { "aura-asteria-en" }
        val cleanModel = if (voiceName.startsWith("aura")) voiceName else "aura-$voiceName-en"
        val body = JSONObject().apply {
            put("text", text)
        }.toString()

        val url = "https://api.deepgram.com/v1/speak?model=$cleanModel"
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Token $key")
            .header("Content-Type", "application/json")
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()

        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                val err = resp.body?.string().orEmpty().take(200)
                error("Deepgram HTTP ${resp.code}: $err")
            }
            return resp.body?.bytes()
        }
    }

    private suspend fun geminiSpeech(text: String, key: String): ByteArray? = withContext(Dispatchers.IO) {
        val voiceName = JarvisPreferences.liveVoice.value.ifBlank {
            JarvisPreferences.ttsVoice.value.ifBlank { com.example.gemini.data.live.GeminiConstants.DEFAULT_VOICE }
        }
        val cleanVoice = com.example.gemini.data.live.GeminiConstants.resolveLiveVoice(
            configured = voiceName,
            enforcePermanentMale = JarvisPreferences.permanentMaleVoice.value
        )
        val rawModel = JarvisPreferences.liveModel.value.ifBlank {
            JarvisPreferences.ttsModel.value.ifBlank { "models/gemini-3.8-live" }
        }
        val cleanModel = if (rawModel.startsWith("models/")) rawModel else "models/$rawModel"

        val pcmOut = ByteArrayOutputStream()
        val deferred = CompletableDeferred<ByteArray?>()

        val wsUrl = "${com.example.gemini.data.live.GeminiConstants.WS_BASE_URL}?key=$key"
        val req = Request.Builder().url(wsUrl).build()

        var ws: WebSocket? = null
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
                // 1. Send BidiSetup with snake_case specification
                val setup = JSONObject().apply {
                    put("setup", JSONObject().apply {
                        put("model", cleanModel)
                        put("system_instruction", JSONObject().apply {
                            put("parts", JSONArray().put(JSONObject().put("text", "You are an instant speech synthesizer. Immediately speak the user's provided text out loud clearly with natural intonation. Do not add conversational fillers or responses.")))
                        })
                        put("generation_config", JSONObject().apply {
                            put("response_modalities", JSONArray().put("AUDIO"))
                            put("speech_config", JSONObject().apply {
                                put("voice_config", JSONObject().apply {
                                    put("prebuilt_voice_config", JSONObject().apply {
                                        put("voice_name", cleanVoice)
                                    })
                                })
                            })
                        })
                    })
                }
                webSocket.send(setup.toString())
            }

            override fun onMessage(webSocket: WebSocket, textMsg: String) {
                try {
                    val root = JSONObject(textMsg)

                    if (root.has("error")) {
                        val errObj = root.optJSONObject("error")
                        val errMsg = errObj?.optString("message") ?: root.optString("error")
                        Log.e(TAG, "Gemini Live speech server error: $errMsg")
                        deferred.completeExceptionally(Exception(errMsg))
                        webSocket.close(1000, "Error")
                        return
                    }

                    // Send text to read aloud only AFTER setup handshake is completed
                    if (root.has("setupComplete") || root.has("setup_complete")) {
                        val content = JSONObject().apply {
                            put("client_content", JSONObject().apply {
                                put("turns", JSONArray().put(JSONObject().apply {
                                    put("role", "user")
                                    put("parts", JSONArray().put(JSONObject().apply {
                                        put("text", "Read this aloud clearly and expressively:\n\n$text")
                                    }))
                                }))
                                put("turn_complete", true)
                            })
                        }
                        webSocket.send(content.toString())
                        return
                    }

                    val serverContent = root.optJSONObject("serverContent") ?: root.optJSONObject("server_content")
                    if (serverContent != null) {
                        val modelTurn = serverContent.optJSONObject("modelTurn") ?: serverContent.optJSONObject("model_turn")
                        val parts = modelTurn?.optJSONArray("parts")
                        if (parts != null) {
                            for (i in 0 until parts.length()) {
                                val pObj = parts.getJSONObject(i)
                                val inlineData = pObj.optJSONObject("inlineData") ?: pObj.optJSONObject("inline_data")
                                val base64Data = inlineData?.optString("data")
                                if (!base64Data.isNullOrBlank()) {
                                    val bytes = Base64.decode(base64Data, Base64.DEFAULT)
                                    synchronized(pcmOut) { pcmOut.write(bytes) }
                                }
                            }
                        }
                        val turnDone = serverContent.optBoolean("turnComplete", false) ||
                                       serverContent.optBoolean("turn_complete", false)
                        if (turnDone) {
                            webSocket.close(1000, "Done")
                            val raw = synchronized(pcmOut) { pcmOut.toByteArray() }
                            deferred.complete(if (raw.isNotEmpty()) wrapPcmToWav(raw, 24000, 1) else null)
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Error in Gemini Live audio parsing: ${e.message}")
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: okhttp3.Response?) {
                Log.w(TAG, "Gemini Live speech WS failure: ${t.message}")
                if (!deferred.isCompleted) {
                    val raw = synchronized(pcmOut) { pcmOut.toByteArray() }
                    if (raw.isNotEmpty()) {
                        deferred.complete(wrapPcmToWav(raw, 24000, 1))
                    } else {
                        deferred.completeExceptionally(Exception("Gemini Live speech failed: ${t.message}"))
                    }
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!deferred.isCompleted) {
                    val raw = synchronized(pcmOut) { pcmOut.toByteArray() }
                    deferred.complete(if (raw.isNotEmpty()) wrapPcmToWav(raw, 24000, 1) else null)
                }
            }
        }

        ws = http.newWebSocket(req, listener)

        try {
            withTimeoutOrNull(25000) {
                deferred.await()
            } ?: run {
                ws?.cancel()
                val raw = synchronized(pcmOut) { pcmOut.toByteArray() }
                if (raw.isNotEmpty()) wrapPcmToWav(raw, 24000, 1) else throw Exception("Gemini Live speech timed out (network latency)")
            }
        } catch (e: Exception) {
            ws?.cancel()
            throw e
        }
    }

    suspend fun detectGeminiModels(key: String): List<Pair<String, String>> = withContext(Dispatchers.IO) {
        if (key.isBlank()) return@withContext emptyList()
        try {
            val url = "https://generativelanguage.googleapis.com/v1beta/models?key=$key"
            val req = Request.Builder().url(url).build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext emptyList()
                val json = JSONObject(resp.body?.string().orEmpty())
                val arr = json.optJSONArray("models") ?: return@withContext emptyList()
                val result = mutableListOf<Pair<String, String>>()
                for (i in 0 until arr.length()) {
                    val m = arr.getJSONObject(i)
                    val name = m.optString("name")
                    val disp = m.optString("displayName").ifBlank { name.removePrefix("models/") }
                    if (name.contains("live", ignoreCase = true) || name.contains("flash", ignoreCase = true) || name.contains("gemini", ignoreCase = true)) {
                        result += name to disp
                    }
                }
                result
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to detect models: ${e.message}")
            emptyList()
        }
    }

    private fun wrapPcmToWav(pcmData: ByteArray, sampleRate: Int, channels: Int): ByteArray {
        val totalAudioLen = pcmData.size.toLong()
        val totalDataLen = totalAudioLen + 36
        val byteRate = (sampleRate * channels * 2).toLong()
        val header = ByteArray(44)
        header[0] = 'R'.code.toByte(); header[1] = 'I'.code.toByte(); header[2] = 'F'.code.toByte(); header[3] = 'F'.code.toByte()
        header[4] = (totalDataLen and 0xff).toByte()
        header[5] = ((totalDataLen shr 8) and 0xff).toByte()
        header[6] = ((totalDataLen shr 16) and 0xff).toByte()
        header[7] = ((totalDataLen shr 24) and 0xff).toByte()
        header[8] = 'W'.code.toByte(); header[9] = 'A'.code.toByte(); header[10] = 'V'.code.toByte(); header[11] = 'E'.code.toByte()
        header[12] = 'f'.code.toByte(); header[13] = 'm'.code.toByte(); header[14] = 't'.code.toByte(); header[15] = ' '.code.toByte()
        header[16] = 16; header[17] = 0; header[18] = 0; header[19] = 0
        header[20] = 1; header[21] = 0
        header[22] = channels.toByte(); header[23] = 0
        header[24] = (sampleRate and 0xff).toByte()
        header[25] = ((sampleRate shr 8) and 0xff).toByte()
        header[26] = ((sampleRate shr 16) and 0xff).toByte()
        header[27] = ((sampleRate shr 24) and 0xff).toByte()
        header[28] = (byteRate and 0xff).toByte()
        header[29] = ((byteRate shr 8) and 0xff).toByte()
        header[30] = ((byteRate shr 16) and 0xff).toByte()
        header[31] = ((byteRate shr 24) and 0xff).toByte()
        header[32] = (channels * 2).toByte(); header[33] = 0
        header[34] = 16; header[35] = 0
        header[36] = 'd'.code.toByte(); header[37] = 'a'.code.toByte(); header[38] = 't'.code.toByte(); header[39] = 'a'.code.toByte()
        header[40] = (totalAudioLen and 0xff).toByte()
        header[41] = ((totalAudioLen shr 8) and 0xff).toByte()
        header[42] = ((totalAudioLen shr 16) and 0xff).toByte()
        header[43] = ((totalAudioLen shr 24) and 0xff).toByte()
        return header + pcmData
    }

    private fun googleCloud(text: String, key: String): ByteArray? {
        val lang = JarvisPreferences.ttsLanguage.value.ifBlank { "en-US" }
        val voice = JarvisPreferences.ttsVoice.value
        val body = JSONObject().apply {
            put("input", JSONObject().put("text", text))
            put("voice", JSONObject().apply {
                put("languageCode", lang)
                if (voice.isNotBlank()) put("name", voice)
            })
            put("audioConfig", JSONObject().apply {
                put("audioEncoding", "MP3")
                put("speakingRate", JarvisPreferences.ttsRate.value.toDouble().coerceIn(0.25, 4.0))
                put("pitch", ((JarvisPreferences.ttsPitch.value - 1f) * 10.0).coerceIn(-20.0, 20.0))
            })
        }.toString()
        val req = Request.Builder()
            .url("https://texttospeech.googleapis.com/v1/text:synthesize?key=$key")
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        http.newCall(req).execute().use { resp ->
            val s = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) error("HTTP ${resp.code} ${JSONObject(s.ifBlank { "{}" }).optJSONObject("error")?.optString("message").orEmpty()}")
            val audio = JSONObject(s).optString("audioContent")
            return if (audio.isBlank()) null else Base64.decode(audio, Base64.DEFAULT)
        }
    }

    private fun openAiSpeech(text: String, key: String): ByteArray? {
        val base = JarvisPreferences.ttsBaseUrl.value.trim().trimEnd('/').ifBlank { "https://api.openai.com/v1" }
        val body = JSONObject().apply {
            put("model", JarvisPreferences.ttsModel.value.ifBlank { "tts-1" })
            put("input", text)
            put("voice", JarvisPreferences.ttsVoice.value.ifBlank { "alloy" })
            put("speed", JarvisPreferences.ttsRate.value.toDouble().coerceIn(0.25, 4.0))
            put("response_format", "mp3")
        }.toString()
        val req = Request.Builder()
            .url("$base/audio/speech")
            .header("Authorization", "Bearer $key")
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("HTTP ${resp.code} ${resp.body?.string().orEmpty().take(160)}")
            return resp.body?.bytes()
        }
    }

    private suspend fun playBytes(bytes: ByteArray) {
        val isWav = bytes.size >= 4 &&
            bytes[0] == 'R'.code.toByte() &&
            bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() &&
            bytes[3] == 'F'.code.toByte()
        val ext = if (isWav) "wav" else "mp3"
        val file = File(app.cacheDir, "jarvis_tts_${System.nanoTime()}.$ext")
        withContext(Dispatchers.IO) { file.writeBytes(bytes) }
        try {
            suspendCancellableCoroutine<Unit> { cont ->
                val mp = MediaPlayer()
                player = mp
                mp.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                mp.setOnCompletionListener { runCatching { mp.release() }; if (player === mp) player = null; if (cont.isActive) cont.resume(Unit) }
                // a player that stops without "completed" (audio route changed, decoder hiccup) must not leave Jarvis
                // "speaking" forever: once it played and then stays silent for 3 s it counts as finished
                scope.launch {
                    var played = false
                    var silentFor = 0
                    var waited = 0
                    while (cont.isActive) {
                        delay(1000)
                        val playing = runCatching { player === mp && mp.isPlaying }.getOrDefault(false)
                        if (playing) { played = true; silentFor = 0 } else if (played) silentFor++ else waited++
                        if ((played && silentFor >= 3) || (!played && (player !== mp || waited >= 20))) {
                            runCatching { mp.release() }; if (player === mp) player = null
                            if (cont.isActive) cont.resume(Unit)
                        }
                    }
                }
                mp.setOnErrorListener { _, _, _ -> runCatching { mp.release() }; if (player === mp) player = null; if (cont.isActive) cont.resume(Unit); true }
                cont.invokeOnCancellation { runCatching { mp.stop() }; runCatching { mp.release() }; if (player === mp) player = null }
                try {
                    mp.setDataSource(file.absolutePath)
                    mp.setOnPreparedListener { it.start() }
                    mp.prepareAsync()
                } catch (e: Exception) {
                    runCatching { mp.release() }
                    if (cont.isActive) cont.resume(Unit)
                }
            }
        } finally {
            file.delete()
        }
    }

    // ---- audio focus (other audio ducks while Jarvis talks)

    private fun requestFocus() {
        val am = app.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        if (Build.VERSION.SDK_INT >= 26) {
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .build()
            focusRequest = req
            am.requestAudioFocus(req)
        } else {
            @Suppress("DEPRECATION")
            am.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        }
    }

    private fun abandonFocus() {
        val am = app.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        if (Build.VERSION.SDK_INT >= 26) {
            focusRequest?.let { am.abandonAudioFocusRequest(it) }
            focusRequest = null
        } else {
            @Suppress("DEPRECATION")
            am.abandonAudioFocus(null)
        }
    }
}
