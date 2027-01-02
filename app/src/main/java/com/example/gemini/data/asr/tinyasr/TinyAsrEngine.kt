package com.example.gemini.data.asr.tinyasr

import android.util.Log
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Thread-safe Kotlin wrapper around [TinyAsrNative] providing streaming sessions and
 * convenient one-shot 16 kHz mono PCM16 transcription. All errors are logged/returned, never thrown.
 */
class TinyAsrEngine {
    companion object {
        private const val TAG = "TinyAsrEngine"
        private const val CHUNK_SAMPLES = 4_800 // 300ms @ 16kHz
    }

    private val mutex = Mutex()
    private val parser = TinyAsrEventParser()

    @Volatile
    private var modelHandle: Long = 0L

    @Volatile
    private var sessionHandle: Long = 0L

    val isLoaded: Boolean
        get() = modelHandle != 0L

    @Volatile
    var lastError: String? = null
        private set

    suspend fun loadModels(asrPath: String, vadPath: String, threads: Int = 2): Boolean = mutex.withLock {
        if (!TinyAsrNative.isAvailable) {
            lastError = TinyAsrNative.loadError ?: "TinyASR native library unavailable"
            return@withLock false
        }
        runCatching {
            freeSessionUnlocked()
            freeModelsUnlocked()
            val handle = TinyAsrNative.load(asrPath, vadPath, threads.coerceIn(1, 4))
            if (handle == 0L) {
                lastError = TinyAsrNative.lastError().ifBlank { "Failed to load TinyASR models" }
                Log.w(TAG, "loadModels failed: $lastError")
                false
            } else {
                modelHandle = handle
                lastError = null
                Log.i(TAG, "TinyASR models loaded (threads=${threads.coerceIn(1, 4)})")
                true
            }
        }.onFailure { err ->
            lastError = err.message ?: err.javaClass.simpleName
            Log.e(TAG, "loadModels exception: $lastError", err)
        }.getOrDefault(false)
    }

    suspend fun startSession(lang: String = "hi"): Boolean = mutex.withLock {
        if (modelHandle == 0L) {
            lastError = "Models not loaded"
            return@withLock false
        }
        runCatching {
            freeSessionUnlocked()
            parser.reset()
            val handle = TinyAsrNative.sessionNew(modelHandle, lang)
            if (handle == 0L) {
                lastError = TinyAsrNative.lastError().ifBlank { "Failed to start TinyASR session" }
                Log.w(TAG, "startSession($lang) failed: $lastError")
                false
            } else {
                sessionHandle = handle
                lastError = null
                true
            }
        }.onFailure { err ->
            lastError = err.message ?: err.javaClass.simpleName
            Log.e(TAG, "startSession exception: $lastError", err)
        }.getOrDefault(false)
    }

    suspend fun pushPcm16k(pcm: ByteArray): String = mutex.withLock {
        val sess = sessionHandle
        if (sess == 0L || pcm.isEmpty()) return@withLock parser.fullText()
        runCatching {
            val samples = TinyAsrEventParser.pcm16LeToFloat(pcm)
            var offset = 0
            while (offset < samples.size) {
                val end = minOf(offset + CHUNK_SAMPLES, samples.size)
                val count = end - offset
                val slice = if (offset == 0 && end == samples.size) samples else samples.copyOfRange(offset, end)
                val json = TinyAsrNative.sessionPush(sess, slice, count)
                parser.applyEventsJson(json)
                offset = end
            }
            parser.fullText()
        }.onFailure { err ->
            lastError = err.message ?: err.javaClass.simpleName
            Log.w(TAG, "pushPcm16k error: $lastError")
        }.getOrDefault(parser.fullText())
    }

    suspend fun finishSession(): String = mutex.withLock {
        val sess = sessionHandle
        if (sess == 0L) return@withLock parser.fullText()
        runCatching {
            val json = TinyAsrNative.sessionFinish(sess)
            parser.applyEventsJson(json)
        }.onFailure { err ->
            lastError = err.message ?: err.javaClass.simpleName
            Log.w(TAG, "finishSession error: $lastError")
        }
        val text = parser.fullText()
        freeSessionUnlocked()
        text
    }

    suspend fun transcribePcm16k(pcm: ByteArray, lang: String = "hi"): String {
        if (pcm.isEmpty()) return ""
        if (!isLoaded) return ""
        if (!startSession(lang)) return ""
        return try {
            pushPcm16k(pcm)
            finishSession()
        } catch (e: Exception) {
            lastError = e.message ?: e.javaClass.simpleName
            Log.w(TAG, "transcribePcm16k error: $lastError")
            ""
        }
    }

    suspend fun close() = mutex.withLock {
        freeSessionUnlocked()
        freeModelsUnlocked()
        parser.reset()
    }

    private fun freeSessionUnlocked() {
        val sess = sessionHandle
        sessionHandle = 0L
        if (sess != 0L) {
            runCatching { TinyAsrNative.sessionFree(sess) }
        }
    }

    private fun freeModelsUnlocked() {
        val handle = modelHandle
        modelHandle = 0L
        if (handle != 0L) {
            runCatching { TinyAsrNative.free(handle) }
        }
    }
}
