package com.example.gemini.data.live

import android.content.Context
import android.content.res.AssetManager
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.vosk.Model
import org.vosk.SpeakerModel
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Unpacks bundled Vosk ASR (`model-en-us`) and 128-d x-vector speaker embedding (`model-spk`)
 * assets on first launch and keeps both loaded in memory for offline wake-word & owner biometrics.
 */
object VoskModelManager {
    private const val TAG = "VoskModelManager"

    private val _isModelReady = MutableStateFlow(false)
    val isModelReady: StateFlow<Boolean> = _isModelReady.asStateFlow()

    private val _isSpeakerModelReady = MutableStateFlow(false)
    val isSpeakerModelReady: StateFlow<Boolean> = _isSpeakerModelReady.asStateFlow()

    private val _statusMessage = MutableStateFlow("Preparing offline voice models...")
    val statusMessage: StateFlow<String> = _statusMessage.asStateFlow()

    @Volatile
    var model: Model? = null
        private set

    @Volatile
    var speakerModel: SpeakerModel? = null
        private set

    private val isInitializing = AtomicBoolean(false)
    private val defaultScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun init(context: Context, scope: CoroutineScope = defaultScope) {
        val appCtx = context.applicationContext
        if (model != null && speakerModel != null) {
            _isModelReady.value = true
            _isSpeakerModelReady.value = true
            return
        }
        if (!isInitializing.compareAndSet(false, true)) return

        scope.launch(Dispatchers.IO) {
            try {
                _statusMessage.value = "Loading voice recognition engine..."
                val speechDir = File(appCtx.filesDir, "vosk-model")
                val speechMarker = File(speechDir, "am/final.mdl")
                if (!speechMarker.exists() || speechMarker.length() == 0L) {
                    Log.i(TAG, "Unpacking Vosk ASR model -> ${speechDir.absolutePath}")
                    speechDir.deleteRecursively()
                    speechDir.mkdirs()
                    copyAssetFolder(appCtx.assets, "model-en-us", speechDir)
                }

                if (speechMarker.exists() && speechMarker.length() > 0L) {
                    model = Model(speechDir.absolutePath)
                    _isModelReady.value = true
                    Log.i(TAG, "Vosk Model ready.")
                } else {
                    Log.e(TAG, "Vosk ASR model assets missing after copy.")
                    _statusMessage.value = "Voice model assets missing."
                }

                _statusMessage.value = "Loading owner voiceprint engine..."
                val spkDir = File(appCtx.filesDir, "vosk-spk-model")
                val spkMarker = File(spkDir, "final.ext.raw")
                if (!spkMarker.exists() || spkMarker.length() == 0L) {
                    Log.i(TAG, "Unpacking Vosk Speaker model -> ${spkDir.absolutePath}")
                    spkDir.deleteRecursively()
                    spkDir.mkdirs()
                    copyAssetFolder(appCtx.assets, "model-spk", spkDir)
                }

                if (spkMarker.exists() && spkMarker.length() > 0L) {
                    speakerModel = SpeakerModel(spkDir.absolutePath)
                    _isSpeakerModelReady.value = true
                    _statusMessage.value = "Offline voice match ready"
                    Log.i(TAG, "Vosk SpeakerModel ready.")
                } else {
                    Log.e(TAG, "Vosk SpeakerModel assets missing after copy.")
                    _statusMessage.value = "Speaker model unavailable."
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Vosk initialization error: ${t.message}", t)
                _statusMessage.value = "Voice model error: ${t.message ?: "init failed"}"
            } finally {
                isInitializing.set(false)
            }
        }
    }

    private fun copyAssetFolder(assetManager: AssetManager, fromAssetPath: String, toDir: File) {
        val list = runCatching { assetManager.list(fromAssetPath) }.getOrNull()
        if (list.isNullOrEmpty()) {
            runCatching {
                assetManager.open(fromAssetPath).use { input ->
                    toDir.parentFile?.mkdirs()
                    FileOutputStream(toDir).use { output ->
                        input.copyTo(output)
                    }
                }
            }.onFailure { err ->
                Log.w(TAG, "Asset copy skipped for $fromAssetPath: ${err.message}")
            }
        } else {
            toDir.mkdirs()
            for (item in list) {
                val childAsset = if (fromAssetPath.isEmpty()) item else "$fromAssetPath/$item"
                copyAssetFolder(assetManager, childAsset, File(toDir, item))
            }
        }
    }
}
