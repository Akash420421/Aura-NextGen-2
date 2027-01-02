package com.example.gemini.data.asr.tinyasr

import android.util.Log

/**
 * JNI binding to `libtinyasr_jni.so` (offline Hindi/Hinglish Zipformer ASR + Silero VAD).
 * All calls guard against [UnsatisfiedLinkError] so missing native binaries never crash the app.
 */
object TinyAsrNative {
    private const val TAG = "TinyAsrNative"

    @Volatile
    var loadError: String? = null
        private set

    val isAvailable: Boolean = runCatching {
        System.loadLibrary("tinyasr_jni")
        true
    }.onFailure { err ->
        loadError = err.message ?: err.javaClass.simpleName
        Log.w(TAG, "libtinyasr_jni unavailable: $loadError")
    }.getOrDefault(false)

    private external fun nativeVersion(): Int
    private external fun nativeLoad(asrPath: String, vadPath: String, threads: Int): Long
    private external fun nativeFree(handle: Long)
    private external fun nativeLastError(): String
    private external fun nativeSessionNew(handle: Long, lang: String): Long
    private external fun nativeSessionPush(session: Long, samples: FloatArray, count: Int): String
    private external fun nativeSessionFinish(session: Long): String
    private external fun nativeSessionFree(session: Long)

    fun version(): Int {
        if (!isAvailable) return 0
        return try {
            nativeVersion()
        } catch (e: UnsatisfiedLinkError) {
            Log.w(TAG, "nativeVersion failed: ${e.message}")
            0
        }
    }

    fun load(asrPath: String, vadPath: String, threads: Int): Long {
        if (!isAvailable) return 0L
        return try {
            nativeLoad(asrPath, vadPath, threads)
        } catch (e: UnsatisfiedLinkError) {
            loadError = e.message ?: e.javaClass.simpleName
            0L
        }
    }

    fun free(handle: Long) {
        if (!isAvailable || handle == 0L) return
        try {
            nativeFree(handle)
        } catch (e: UnsatisfiedLinkError) {
            Log.w(TAG, "nativeFree failed: ${e.message}")
        }
    }

    fun lastError(): String {
        if (!isAvailable) return loadError ?: "Native library libtinyasr_jni not loaded"
        return try {
            nativeLastError()
        } catch (e: UnsatisfiedLinkError) {
            e.message ?: "UnsatisfiedLinkError"
        }
    }

    fun sessionNew(handle: Long, lang: String): Long {
        if (!isAvailable || handle == 0L) return 0L
        return try {
            nativeSessionNew(handle, lang)
        } catch (e: UnsatisfiedLinkError) {
            loadError = e.message ?: e.javaClass.simpleName
            0L
        }
    }

    fun sessionPush(session: Long, samples: FloatArray, count: Int): String {
        if (!isAvailable || session == 0L || count <= 0) return "[]"
        return try {
            nativeSessionPush(session, samples, count)
        } catch (e: UnsatisfiedLinkError) {
            Log.w(TAG, "nativeSessionPush failed: ${e.message}")
            "[]"
        }
    }

    fun sessionFinish(session: Long): String {
        if (!isAvailable || session == 0L) return "[]"
        return try {
            nativeSessionFinish(session)
        } catch (e: UnsatisfiedLinkError) {
            Log.w(TAG, "nativeSessionFinish failed: ${e.message}")
            "[]"
        }
    }

    fun sessionFree(session: Long) {
        if (!isAvailable || session == 0L) return
        try {
            nativeSessionFree(session)
        } catch (e: UnsatisfiedLinkError) {
            Log.w(TAG, "nativeSessionFree failed: ${e.message}")
        }
    }
}
