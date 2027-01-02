package com.example.gemini.data.asr.tinyasr

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream

sealed class TinyAsrModelStatus {
    data object NotDownloaded : TinyAsrModelStatus()
    data class Downloading(val progress: Float, val label: String = "Downloading…") : TinyAsrModelStatus()
    data object Ready : TinyAsrModelStatus()
    data class Error(val message: String) : TinyAsrModelStatus()
}

/**
 * Manages downloading, decompressing, verifying, and deleting offline TinyASR Hindi (`hi-mr-ur`)
 * and `silero-vad` models under `filesDir/tinyasr`.
 */
object TinyAsrModelManager {
    private const val TAG = "TinyAsrModelManager"
    private const val MODELS_MANIFEST_URL = "https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models.json"
    private const val DIR_NAME = "tinyasr"
    private const val ASR_FILE_NAME = "hi-mr-ur.tzf"
    private const val VAD_FILE_NAME = "silero_vad.onnx"
    private const val META_FILE_NAME = "meta.json"
    private const val USER_AGENT = "AuraAI-Android/TinyASR"
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 60_000
    private const val MAX_REDIRECTS = 6

    private val mutex = Mutex()

    @Volatile
    private var modelDir: File? = null

    private val _status = MutableStateFlow<TinyAsrModelStatus>(TinyAsrModelStatus.NotDownloaded)
    val status: StateFlow<TinyAsrModelStatus> = _status.asStateFlow()

    fun init(context: Context) {
        val dir = File(context.applicationContext.filesDir, DIR_NAME)
        modelDir = dir
        refreshStatus()
    }

    private fun asrFile(): File? = modelDir?.let { File(it, ASR_FILE_NAME) }
    private fun vadFile(): File? = modelDir?.let { File(it, VAD_FILE_NAME) }
    private fun metaFile(): File? = modelDir?.let { File(it, META_FILE_NAME) }

    fun isReady(): Boolean {
        val asr = asrFile() ?: return false
        val vad = vadFile() ?: return false
        return asr.isFile && asr.length() > 1024L && vad.isFile && vad.length() > 1024L
    }

    fun modelPaths(): Pair<String, String>? {
        if (!isReady()) return null
        val asr = asrFile() ?: return null
        val vad = vadFile() ?: return null
        return asr.absolutePath to vad.absolutePath
    }

    private fun refreshStatus() {
        _status.value = when {
            !TinyAsrNative.isAvailable -> TinyAsrModelStatus.Error(
                TinyAsrNative.loadError?.let { "Native TinyASR unavailable: $it" }
                    ?: "Native TinyASR library not bundled in this build"
            )
            isReady() -> TinyAsrModelStatus.Ready
            else -> TinyAsrModelStatus.NotDownloaded
        }
    }

    fun downloadHindiModel(scope: CoroutineScope) {
        scope.launch(Dispatchers.IO) {
            downloadHindiModelSuspend()
        }
    }

    suspend fun downloadHindiModelSuspend(): Result<Pair<String, String>> = mutex.withLock {
        withContext(Dispatchers.IO) {
            val dir = modelDir ?: return@withContext Result.failure<Pair<String, String>>(
                IllegalStateException("TinyAsrModelManager not initialized")
            ).also { _status.value = TinyAsrModelStatus.Error("Model manager not initialized") }

            if (!TinyAsrNative.isAvailable) {
                val msg = TinyAsrNative.loadError?.let { "Native TinyASR unavailable: $it" }
                    ?: "Native TinyASR library not bundled in this build"
                _status.value = TinyAsrModelStatus.Error(msg)
                return@withContext Result.failure(IllegalStateException(msg))
            }

            try {
                dir.mkdirs()
                _status.value = TinyAsrModelStatus.Downloading(0.02f, "Fetching model catalog…")
                val nativeVer = TinyAsrNative.version().takeIf { it > 0 } ?: 10
                val manifestJson = fetchTextWithRedirects(MODELS_MANIFEST_URL)
                val (asrUrl, vadUrl) = TinyAsrEventParser.resolveModelUrls(
                    modelsJson = manifestJson,
                    languageCode = "hi",
                    maxVersion = nativeVer
                ) ?: error("No compatible Hindi (hi) / silero-vad model found for TinyASR version $nativeVer")

                val vadDest = File(dir, VAD_FILE_NAME)
                val asrDest = File(dir, ASR_FILE_NAME)

                _status.value = TinyAsrModelStatus.Downloading(0.05f, "Downloading Silero VAD…")
                downloadAndGunzipAtomic(vadUrl, vadDest) { p ->
                    _status.value = TinyAsrModelStatus.Downloading(0.05f + p * 0.10f, "Downloading Silero VAD…")
                }

                _status.value = TinyAsrModelStatus.Downloading(0.15f, "Downloading Hindi model (≈34 MB)…")
                downloadAndGunzipAtomic(asrUrl, asrDest) { p ->
                    _status.value = TinyAsrModelStatus.Downloading(0.15f + p * 0.83f, "Downloading Hindi model (≈34 MB)…")
                }

                val meta = JSONObject()
                    .put("version", nativeVer)
                    .put("language", "hi")
                    .put("asrUrl", asrUrl)
                    .put("vadUrl", vadUrl)
                    .put("downloadedAtMs", System.currentTimeMillis())
                File(dir, META_FILE_NAME).writeText(meta.toString())

                _status.value = TinyAsrModelStatus.Ready
                Log.i(TAG, "TinyASR Hindi model ready at ${asrDest.absolutePath}")
                Result.success(asrDest.absolutePath to vadDest.absolutePath)
            } catch (e: Exception) {
                val msg = e.message ?: e.javaClass.simpleName
                Log.e(TAG, "TinyASR download failed: $msg", e)
                _status.value = TinyAsrModelStatus.Error(msg)
                Result.failure(e)
            }
        }
    }

    suspend fun deleteModels() = mutex.withLock {
        withContext(Dispatchers.IO) {
            runCatching {
                asrFile()?.delete()
                vadFile()?.delete()
                metaFile()?.delete()
                modelDir?.listFiles()?.filter { it.name.endsWith(".tmp") }?.forEach { it.delete() }
            }
            refreshStatus()
        }
    }

    private fun openWithRedirects(rawUrl: String): HttpURLConnection {
        var currentUrl = rawUrl
        repeat(MAX_REDIRECTS) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("User-Agent", USER_AGENT)
                requestMethod = "GET"
            }
            val code = conn.responseCode
            if (code in 300..399) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) error("Redirect without Location header from $currentUrl")
                currentUrl = URL(URL(currentUrl), loc).toString()
            } else if (code in 200..299) {
                return conn
            } else {
                conn.disconnect()
                error("HTTP $code downloading $currentUrl")
            }
        }
        error("Too many redirects downloading $rawUrl")
    }

    private fun fetchTextWithRedirects(rawUrl: String): String {
        val conn = openWithRedirects(rawUrl)
        return try {
            conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun downloadAndGunzipAtomic(
        url: String,
        dest: File,
        onProgress: (Float) -> Unit
    ) {
        val gzTmp = File(dest.parentFile, "${dest.name}.gz.tmp")
        val outTmp = File(dest.parentFile, "${dest.name}.tmp")
        gzTmp.delete()
        outTmp.delete()
        val conn = openWithRedirects(url)
        try {
            val total = conn.contentLengthLong
            var readTotal = 0L
            val buf = ByteArray(16 * 1024)
            BufferedInputStream(conn.inputStream).use { input ->
                FileOutputStream(gzTmp).use { out ->
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        readTotal += n
                        if (total > 0L) {
                            onProgress((readTotal.toFloat() / total.toFloat()).coerceIn(0f, 1f))
                        }
                    }
                    out.flush()
                }
            }
            GZIPInputStream(BufferedInputStream(gzTmp.inputStream())).use { gz ->
                FileOutputStream(outTmp).use { out ->
                    while (true) {
                        val n = gz.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                    }
                    out.flush()
                }
            }
            if (!outTmp.renameTo(dest)) {
                dest.delete()
                if (!outTmp.renameTo(dest)) {
                    outTmp.copyTo(dest, overwrite = true)
                    outTmp.delete()
                }
            }
        } finally {
            conn.disconnect()
            gzTmp.delete()
            outTmp.delete()
        }
    }
}
