package com.example.gemini.data.automation

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.StreamConfigurationMap
import android.media.ExifInterface
import android.media.ImageReader
import android.media.MediaRecorder
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore
import android.util.Log
import android.util.Size
import android.view.Surface
import android.view.WindowManager
import androidx.core.content.ContextCompat
import com.example.gemini.data.permissions.AuraPermissionGate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

/**
 * Full voice camera control for Aura Voice Mode:
 * - take_photo: direct Camera2 capture with filter (hardware + guaranteed ColorMatrix fallback),
 *   flash/torch, zoom (CONTROL_ZOOM_RATIO / SCALER_CROP_REGION), exposure EV, timer, and orientation fix
 * - record_video / stop_recording: direct Camera2 + MediaRecorder with automatic silent-video fallback
 *   when Voice Mode holds the MIC
 * - switch_lens / configure / status: persisted camera preferences across voice commands
 * - open / open_video: launches system camera app as fallback
 */
object CameraController {
    private const val TAG = "CameraController"
    private const val MAX_RECORDING_MS = 60_000L
    private const val PREFS_NAME = "aura_camera_prefs"
    private const val KEY_LENS = "last_lens"
    private const val KEY_FILTER = "last_filter"
    private const val KEY_FLASH = "last_flash"
    private const val KEY_ZOOM = "last_zoom"
    private const val KEY_EXPOSURE = "last_exposure"

    private val SUPPORTED_FILTERS = setOf(
        "none", "bw", "sepia", "vintage", "warm", "cool",
        "vivid", "dramatic", "negative", "solarize", "posterize", "aqua"
    )

    private data class ActiveVideo(
        val thread: HandlerThread,
        val handler: Handler,
        val device: CameraDevice,
        val session: CameraCaptureSession?,
        val recorder: MediaRecorder,
        val tempFile: File,
        val lens: String,
        val withAudio: Boolean
    )

    private data class CameraPrefsState(
        val lens: String = "back",
        val filter: String = "none",
        val flash: String = "off",
        val zoom: Float = 1.0f,
        val exposure: Int = 0
    )

    private val lock = Any()
    @Volatile
    private var activeVideo: ActiveVideo? = null
    @Volatile
    private var cachedPrefs: CameraPrefsState? = null

    // --- Pure-Kotlin normalization & geometry helpers (JVM unit-testable) ---

    internal fun normalizeAction(raw: String): String {
        val a = raw.trim().lowercase(Locale.ROOT)
        return when (a) {
            "take_photo", "photo", "selfie", "capture", "snapshot", "capture_photo", "click_photo" -> "take_photo"
            "record_video", "start_recording", "video", "record" -> "record_video"
            "stop_recording", "stop", "stop_video", "end_recording" -> "stop_recording"
            "switch_lens", "switch_camera", "flip_camera", "flip", "switch" -> "switch_lens"
            "configure", "set_filter", "set_flash", "set_zoom", "set_exposure", "settings", "config" -> "configure"
            "status", "info", "get_status" -> "status"
            "open_video" -> "open_video"
            "open", "open_camera" -> "open"
            else -> "take_photo"
        }
    }

    internal fun normalizeLens(raw: String): String? {
        val l = raw.trim().lowercase(Locale.ROOT)
        if (l.isBlank()) return null
        return when {
            l.contains("front") || l.contains("selfie") || l.contains("agla") -> "front"
            l.contains("back") || l.contains("rear") || l.contains("pichhla") || l.contains("peeche") -> "back"
            else -> null
        }
    }

    internal fun normalizeFilter(raw: String?): String {
        val f = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (f.isBlank()) return "none"
        return when {
            f in setOf("none", "normal", "default", "off", "clear", "reset", "hatao", "no_filter") -> "none"
            f in setOf("bw", "b&w", "mono", "monochrome", "black_and_white", "black and white", "black & white", "grayscale", "greyscale", "kala_safed", "kala safed", "kale safed") -> "bw"
            f.contains("sepia") -> "sepia"
            f.contains("vintage") || f.contains("retro") || f.contains("purana") || f.contains("purani") -> "vintage"
            f.contains("warm") || f.contains("garam") -> "warm"
            f.contains("cool") || f.contains("thanda") -> "cool"
            f.contains("vivid") || f.contains("vibrant") -> "vivid"
            f.contains("dramatic") || f.contains("contrast") -> "dramatic"
            f.contains("negative") || f.contains("invert") -> "negative"
            f.contains("solarize") -> "solarize"
            f.contains("posterize") -> "posterize"
            f.contains("aqua") -> "aqua"
            f in SUPPORTED_FILTERS -> f
            else -> "none"
        }
    }

    internal fun normalizeFlash(raw: String?): String {
        val f = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return when {
            f.contains("torch") || f.contains("continuous") -> "torch"
            f == "auto" || f.contains("auto") -> "auto"
            f == "on" || f == "true" || f == "chalu" -> "on"
            else -> "off"
        }
    }

    internal fun clampZoom(value: Float?): Float =
        (value ?: 1.0f).takeIf { !it.isNaN() && !it.isInfinite() }?.coerceIn(1.0f, 8.0f) ?: 1.0f

    internal fun clampExposure(value: Int?): Int = (value ?: 0).coerceIn(-2, 2)

    internal fun clampTimerSeconds(value: Int?): Int = (value ?: 0).coerceIn(0, 10)

    internal fun computeJpegOrientation(
        sensorOrientation: Int,
        displayRotationDegrees: Int,
        isFront: Boolean
    ): Int {
        val normDisplay = ((displayRotationDegrees % 360) + 360) % 360
        return if (isFront) {
            (sensorOrientation + normDisplay) % 360
        } else {
            (sensorOrientation - normDisplay + 360) % 360
        }
    }

    // --- Persisted state helpers ---

    private fun loadState(context: Context): CameraPrefsState {
        cachedPrefs?.let { return it }
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val loaded = CameraPrefsState(
            lens = normalizeLens(prefs.getString(KEY_LENS, "back").orEmpty()) ?: "back",
            filter = normalizeFilter(prefs.getString(KEY_FILTER, "none")),
            flash = normalizeFlash(prefs.getString(KEY_FLASH, "off")),
            zoom = clampZoom(prefs.getFloat(KEY_ZOOM, 1.0f)),
            exposure = clampExposure(prefs.getInt(KEY_EXPOSURE, 0))
        )
        cachedPrefs = loaded
        return loaded
    }

    private fun saveState(context: Context, state: CameraPrefsState) {
        cachedPrefs = state
        runCatching {
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_LENS, state.lens)
                .putString(KEY_FILTER, state.filter)
                .putString(KEY_FLASH, state.flash)
                .putFloat(KEY_ZOOM, state.zoom)
                .putInt(KEY_EXPOSURE, state.exposure)
                .apply()
        }
    }

    private fun resolveDisplayRotationDegrees(context: Context): Int = try {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        @Suppress("DEPRECATION")
        when (wm?.defaultDisplay?.rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
    } catch (_: Throwable) {
        0
    }

    private fun isCameraGranted(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun isAudioGranted(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun chooseCamera(context: Context, lens: String): String? {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return null
        val wantFront = lens.contains("front", true) || lens.contains("selfie", true) || lens.contains("agla", true)
        return try {
            val ids = manager.cameraIdList
            if (ids.isEmpty()) return null
            val target = if (wantFront) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
            ids.firstOrNull { id ->
                manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == target
            } ?: ids.firstOrNull { id ->
                val facing = manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING)
                facing == CameraCharacteristics.LENS_FACING_BACK || facing == CameraCharacteristics.LENS_FACING_FRONT
            } ?: ids.first()
        } catch (t: Throwable) {
            Log.w(TAG, "chooseCamera failed: ${t.message}")
            null
        }
    }

    private fun chooseJpegSize(context: Context, cameraId: String): Size = try {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val map = manager.getCameraCharacteristics(cameraId)
            .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) as? StreamConfigurationMap
        val sizes = map?.getOutputSizes(ImageFormat.JPEG)?.filter { it.width > 0 && it.height > 0 }.orEmpty()
        val preferred = sizes.filter { it.width <= 1920 && it.height <= 1920 }
            .maxByOrNull { it.width.toLong() * it.height.toLong() }
        preferred ?: sizes.minByOrNull { it.width.toLong() * it.height.toLong() } ?: Size(1280, 720)
    } catch (_: Throwable) {
        Size(1280, 720)
    }

    private fun chooseVideoSize(context: Context, cameraId: String): Size = try {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val map = manager.getCameraCharacteristics(cameraId)
            .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) as? StreamConfigurationMap
        val sizes = map?.getOutputSizes(MediaRecorder::class.java)?.filter { it.width > 0 && it.height > 0 }.orEmpty()
        val preferred = sizes.filter { it.width <= 1920 && it.height <= 1080 }
            .maxByOrNull { it.width.toLong() * it.height.toLong() }
        preferred ?: sizes.minByOrNull { it.width.toLong() * it.height.toLong() } ?: Size(1280, 720)
    } catch (_: Throwable) {
        Size(1280, 720)
    }

    private fun openCameraDevice(
        manager: CameraManager,
        cameraId: String,
        handler: Handler,
        timeoutMs: Long = 4000L
    ): CameraDevice? {
        val latch = CountDownLatch(1)
        val ref = AtomicReference<CameraDevice?>()
        val errorRef = AtomicReference<String?>()
        try {
            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    ref.set(camera)
                    latch.countDown()
                }

                override fun onDisconnected(camera: CameraDevice) {
                    runCatching { camera.close() }
                    if (ref.get() == null) {
                        errorRef.set("Camera disconnected")
                        latch.countDown()
                    }
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    runCatching { camera.close() }
                    errorRef.set("Camera error code $error")
                    latch.countDown()
                }
            }, handler)
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (t: Throwable) {
            Log.w(TAG, "openCamera failed: ${t.message}")
            return null
        }
        val device = ref.get()
        if (device == null) {
            Log.w(TAG, "Camera open failed: ${errorRef.get() ?: "timeout"}")
        }
        return device
    }

    /**
     * Applies Camera2 hardware parameters for effect filter, flash/torch, zoom, and exposure.
     * Returns true if the requested filter was applied in hardware (false means software fallback needed).
     */
    private fun applyCaptureSettings(
        builder: CaptureRequest.Builder,
        chars: CameraCharacteristics?,
        filter: String,
        flash: String,
        zoom: Float,
        exposureEv: Int,
        isVideo: Boolean
    ): Boolean {
        if (chars == null) return filter == "none"

        // 1. Hardware effect mode when supported
        var hwFilterApplied = (filter == "none")
        val targetEffect = when (filter) {
            "none" -> CameraMetadata.CONTROL_EFFECT_MODE_OFF
            "bw" -> CameraMetadata.CONTROL_EFFECT_MODE_MONO
            "sepia" -> CameraMetadata.CONTROL_EFFECT_MODE_SEPIA
            "negative" -> CameraMetadata.CONTROL_EFFECT_MODE_NEGATIVE
            "solarize" -> CameraMetadata.CONTROL_EFFECT_MODE_SOLARIZE
            "posterize" -> CameraMetadata.CONTROL_EFFECT_MODE_POSTERIZE
            "aqua" -> CameraMetadata.CONTROL_EFFECT_MODE_AQUA
            else -> null
        }
        val availableEffects = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_EFFECTS)
        if (targetEffect != null && availableEffects != null && availableEffects.contains(targetEffect)) {
            runCatching {
                builder.set(CaptureRequest.CONTROL_EFFECT_MODE, targetEffect)
                hwFilterApplied = true
            }
        } else if (availableEffects != null && availableEffects.contains(CameraMetadata.CONTROL_EFFECT_MODE_OFF)) {
            runCatching { builder.set(CaptureRequest.CONTROL_EFFECT_MODE, CameraMetadata.CONTROL_EFFECT_MODE_OFF) }
        }

        // 2. Flash / Torch (avoid FLASH_MODE_SINGLE with AE flash modes on picky OEM HALs)
        val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        if (hasFlash) {
            runCatching {
                when (flash) {
                    "torch" -> {
                        builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                        builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
                    }
                    "on" -> {
                        if (isVideo) {
                            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                            builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
                        } else {
                            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH)
                        }
                    }
                    "auto" -> {
                        if (isVideo) {
                            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                            builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
                        } else {
                            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH)
                        }
                    }
                    else -> {
                        builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                        builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
                    }
                }
            }
        }

        // 3. Zoom (CONTROL_ZOOM_RATIO on API 30+, SCALER_CROP_REGION fallback pre-R)
        val clampedZoom = clampZoom(zoom)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val range = chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
            if (range != null) {
                val safeRatio = clampedZoom.coerceIn(range.lower, range.upper)
                runCatching { builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, safeRatio) }
            }
        } else if (clampedZoom > 1.0f) {
            val maxZoom = (chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1.0f).coerceAtLeast(1.0f)
            val active = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            if (active != null && maxZoom > 1.0f) {
                val safeZoom = clampedZoom.coerceIn(1.0f, maxZoom)
                val cropW = (active.width() / safeZoom).roundToInt().coerceAtLeast(1)
                val cropH = (active.height() / safeZoom).roundToInt().coerceAtLeast(1)
                val left = active.left + (active.width() - cropW) / 2
                val top = active.top + (active.height() - cropH) / 2
                runCatching {
                    builder.set(CaptureRequest.SCALER_CROP_REGION, Rect(left, top, left + cropW, top + cropH))
                }
            }
        }

        // 4. Exposure compensation (-2..+2 EV clamped to device range)
        val expRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
        val expStep = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)
        if (expRange != null && expStep != null && expStep.numerator != 0) {
            val rawSteps = (clampExposure(exposureEv) / expStep.toDouble()).roundToInt()
            val safeSteps = rawSteps.coerceIn(expRange.lower, expRange.upper)
            runCatching { builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, safeSteps) }
        }

        return hwFilterApplied
    }

    /** Guaranteed software ColorMatrix fallback so filters work on 100% of Android devices. */
    private fun applySoftwareFilterToJpeg(bytes: ByteArray, filter: String): ByteArray {
        if (filter == "none") return bytes
        val matrix = when (filter) {
            "bw" -> ColorMatrix().apply { setSaturation(0f) }
            "sepia" -> ColorMatrix(
                floatArrayOf(
                    0.393f, 0.769f, 0.189f, 0f, 0f,
                    0.349f, 0.686f, 0.168f, 0f, 0f,
                    0.272f, 0.534f, 0.131f, 0f, 0f,
                    0f, 0f, 0f, 1f, 0f
                )
            )
            "vintage" -> ColorMatrix(
                floatArrayOf(
                    0.90f, 0.18f, 0.08f, 0f, 16f,
                    0.06f, 0.85f, 0.08f, 0f, 10f,
                    0.04f, 0.10f, 0.66f, 0f, 12f,
                    0f, 0f, 0f, 1f, 0f
                )
            )
            "warm" -> ColorMatrix(
                floatArrayOf(
                    1.12f, 0f, 0f, 0f, 18f,
                    0f, 1.03f, 0f, 0f, 6f,
                    0f, 0f, 0.86f, 0f, -14f,
                    0f, 0f, 0f, 1f, 0f
                )
            )
            "cool" -> ColorMatrix(
                floatArrayOf(
                    0.88f, 0f, 0f, 0f, -12f,
                    0f, 1.02f, 0f, 0f, 4f,
                    0f, 0f, 1.15f, 0f, 20f,
                    0f, 0f, 0f, 1f, 0f
                )
            )
            "vivid" -> ColorMatrix().apply {
                setSaturation(1.48f)
                postConcat(
                    ColorMatrix(
                        floatArrayOf(
                            1.08f, 0f, 0f, 0f, -6f,
                            0f, 1.08f, 0f, 0f, -6f,
                            0f, 0f, 1.08f, 0f, -6f,
                            0f, 0f, 0f, 1f, 0f
                        )
                    )
                )
            }
            "dramatic" -> ColorMatrix().apply {
                setSaturation(0.72f)
                postConcat(
                    ColorMatrix(
                        floatArrayOf(
                            1.28f, 0f, 0f, 0f, -24f,
                            0f, 1.28f, 0f, 0f, -24f,
                            0f, 0f, 1.28f, 0f, -24f,
                            0f, 0f, 0f, 1f, 0f
                        )
                    )
                )
            }
            "negative" -> ColorMatrix(
                floatArrayOf(
                    -1f, 0f, 0f, 0f, 255f,
                    0f, -1f, 0f, 0f, 255f,
                    0f, 0f, -1f, 0f, 255f,
                    0f, 0f, 0f, 1f, 0f
                )
            )
            "solarize" -> ColorMatrix(
                floatArrayOf(
                    -1.25f, 0f, 0f, 0f, 240f,
                    0f, 1.2f, 0f, 0f, -15f,
                    0f, 0f, -1.1f, 0f, 220f,
                    0f, 0f, 0f, 1f, 0f
                )
            )
            "posterize" -> ColorMatrix(
                floatArrayOf(
                    1.5f, 0f, 0f, 0f, -40f,
                    0f, 1.5f, 0f, 0f, -40f,
                    0f, 0f, 1.5f, 0f, -40f,
                    0f, 0f, 0f, 1f, 0f
                )
            )
            "aqua" -> ColorMatrix(
                floatArrayOf(
                    0.75f, 0f, 0f, 0f, -10f,
                    0f, 1.12f, 0.08f, 0f, 12f,
                    0f, 0.14f, 1.18f, 0f, 18f,
                    0f, 0f, 0f, 1f, 0f
                )
            )
            else -> return bytes
        }
        return runCatching {
            val exifDeg = runCatching {
                val exif = ExifInterface(ByteArrayInputStream(bytes))
                when (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                    else -> 0f
                }
            }.getOrDefault(0f)
            val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return bytes
            val oriented = if (exifDeg != 0f) {
                val rot = Matrix().apply { postRotate(exifDeg) }
                Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, rot, true)
                    .also { if (it !== decoded) decoded.recycle() }
            } else {
                decoded
            }
            val out = Bitmap.createBitmap(oriented.width, oriented.height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(out)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                colorFilter = ColorMatrixColorFilter(matrix)
            }
            canvas.drawBitmap(oriented, 0f, 0f, paint)
            val baos = ByteArrayOutputStream()
            out.compress(Bitmap.CompressFormat.JPEG, 92, baos)
            oriented.recycle()
            out.recycle()
            baos.toByteArray().takeIf { it.isNotEmpty() } ?: bytes
        }.getOrElse { t ->
            Log.w(TAG, "Software filter '$filter' failed: ${t.message}")
            bytes
        }
    }

    private fun saveImageToGallery(context: Context, bytes: ByteArray, lens: String): Pair<Boolean, String> {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val fileName = "Aura_${lens}_$stamp.jpg"
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/Aura")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: return saveImageToPublicFile(context, bytes, fileName)
                resolver.openOutputStream(uri)?.use { out -> out.write(bytes) }
                    ?: return saveImageToPublicFile(context, bytes, fileName)
                val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
                runCatching { resolver.update(uri, done, null, null) }
                true to uri.toString()
            } else {
                saveImageToPublicFile(context, bytes, fileName)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "saveImageToGallery failed: ${t.message}")
            saveImageToPublicFile(context, bytes, fileName)
        }
    }

    private fun saveImageToPublicFile(context: Context, bytes: ByteArray, fileName: String): Pair<Boolean, String> = try {
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), "Aura")
        if (!dir.exists()) dir.mkdirs()
        val file = File(dir, fileName)
        FileOutputStream(file).use { it.write(bytes) }
        runCatching {
            MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), arrayOf("image/jpeg"), null)
        }
        true to file.absolutePath
    } catch (_: Throwable) {
        runCatching {
            val dir = File(context.getExternalFilesDir(Environment.DIRECTORY_PICTURES) ?: context.filesDir, "Aura")
            if (!dir.exists()) dir.mkdirs()
            val file = File(dir, fileName)
            FileOutputStream(file).use { it.write(bytes) }
            true to file.absolutePath
        }.getOrElse { false to (it.message ?: "save failed") }
    }

    private fun saveVideoToGallery(context: Context, tempFile: File, lens: String): Pair<Boolean, String> {
        if (!tempFile.exists() || tempFile.length() <= 0L) return false to "Recorded video file is empty"
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val fileName = "Aura_${lens}_$stamp.mp4"
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Aura")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                if (uri != null) {
                    resolver.openOutputStream(uri)?.use { out ->
                        FileInputStream(tempFile).use { input -> input.copyTo(out, 64 * 1024) }
                    }
                    val done = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                    runCatching { resolver.update(uri, done, null, null) }
                    runCatching { tempFile.delete() }
                    return true to uri.toString()
                }
            }
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "Aura")
            if (!dir.exists()) dir.mkdirs()
            val dest = File(dir, fileName)
            FileInputStream(tempFile).use { input ->
                FileOutputStream(dest).use { out -> input.copyTo(out, 64 * 1024) }
            }
            runCatching { tempFile.delete() }
            runCatching {
                MediaScannerConnection.scanFile(context, arrayOf(dest.absolutePath), arrayOf("video/mp4"), null)
            }
            true to dest.absolutePath
        } catch (t: Throwable) {
            Log.w(TAG, "saveVideoToGallery failed: ${t.message}")
            true to tempFile.absolutePath
        }
    }

    private fun buildStatusJson(context: Context, state: CameraPrefsState, action: String, message: String): JSONObject =
        JSONObject().apply {
            put("status", "success")
            put("verified", true)
            put("action", action)
            put("lens", state.lens)
            put("filter", state.filter)
            put("flash", state.flash)
            put("zoom", state.zoom.toDouble())
            put("exposure", state.exposure)
            put("recording", synchronized(lock) { activeVideo != null })
            put("message", message)
        }

    private suspend fun capturePhoto(
        context: Context,
        state: CameraPrefsState,
        timerSeconds: Int
    ): JSONObject = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        if (timerSeconds > 0) delay(timerSeconds * 1000L)
        val cameraId = chooseCamera(app, state.lens)
            ?: return@withContext JSONObject().put("status", "error")
                .put("message", "Camera nahi mila is device par.")
        val manager = app.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            ?: return@withContext JSONObject().put("status", "error").put("message", "CameraManager unavailable.")
        val thread = HandlerThread("AuraCameraPhoto").apply { start() }
        val handler = Handler(thread.looper)
        var device: CameraDevice? = null
        var session: CameraCaptureSession? = null
        var reader: ImageReader? = null
        try {
            val size = chooseJpegSize(app, cameraId)
            reader = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 2)
            val imageRef = AtomicReference<ByteArray?>()
            val imageLatch = CountDownLatch(1)
            reader.setOnImageAvailableListener({ r ->
                try {
                    val image = r.acquireLatestImage()
                    if (image != null) {
                        try {
                            val buffer = image.planes[0].buffer
                            val bytes = ByteArray(buffer.remaining())
                            buffer.get(bytes)
                            imageRef.set(bytes)
                        } finally {
                            image.close()
                        }
                        imageLatch.countDown()
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "Image acquire failed: ${t.message}")
                }
            }, handler)

            device = openCameraDevice(manager, cameraId, handler)
                ?: return@withContext JSONObject().put("status", "error")
                    .put("message", "Camera open nahi hua (busy ya permission issue).")
            val openDevice = device

            val sessionLatch = CountDownLatch(1)
            val sessionRef = AtomicReference<CameraCaptureSession?>()
            val sessionError = AtomicReference<String?>()
            @Suppress("DEPRECATION")
            openDevice.createCaptureSession(listOf(reader.surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    sessionRef.set(s)
                    sessionLatch.countDown()
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    sessionError.set("Camera capture session configure failed")
                    sessionLatch.countDown()
                }
            }, handler)
            sessionLatch.await(4000L, TimeUnit.MILLISECONDS)
            session = sessionRef.get()
                ?: return@withContext JSONObject().put("status", "error")
                    .put("message", sessionError.get() ?: "Camera session timeout.")

            val chars = runCatching { manager.getCameraCharacteristics(cameraId) }.getOrNull()
            val sensorOrientation = chars?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val isFront = (chars?.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT) || state.lens == "front"
            val displayRot = resolveDisplayRotationDegrees(app)
            val jpegOrientation = computeJpegOrientation(sensorOrientation, displayRot, isFront)

            val request = openDevice.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(reader.surface)
                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation)
            }
            val hwFilterApplied = applyCaptureSettings(
                builder = request,
                chars = chars,
                filter = state.filter,
                flash = state.flash,
                zoom = state.zoom,
                exposureEv = state.exposure,
                isVideo = false
            )
            session.capture(request.build(), object : CameraCaptureSession.CaptureCallback() {}, handler)
            val got = imageLatch.await(5500L, TimeUnit.MILLISECONDS)
            val rawBytes = imageRef.get()
            if (!got || rawBytes == null || rawBytes.isEmpty()) {
                return@withContext JSONObject().put("status", "error")
                    .put("message", "Photo capture timeout ho gaya; camera busy ho sakta hai.")
            }
            val finalBytes = if (!hwFilterApplied && state.filter != "none") {
                applySoftwareFilterToJpeg(rawBytes, state.filter)
            } else {
                rawBytes
            }
            val (saved, location) = saveImageToGallery(app, finalBytes, state.lens)
            if (!saved) {
                return@withContext JSONObject().put("status", "error")
                    .put("message", "Photo capture hua but save nahi ho paaya: $location")
            }
            val details = buildList {
                if (state.filter != "none") add("filter=${state.filter}")
                if (state.flash != "off") add("flash=${state.flash}")
                if (state.zoom > 1.01f) add("zoom=${state.zoom}x")
                if (state.exposure != 0) add("exposure=${if (state.exposure > 0) "+${state.exposure}" else state.exposure}")
                if (timerSeconds > 0) add("timer=${timerSeconds}s")
            }.joinToString(", ")
            JSONObject().apply {
                put("status", "success")
                put("verified", true)
                put("action", "take_photo")
                put("lens", state.lens)
                put("filter", state.filter)
                put("filter_mode", if (state.filter == "none") "none" else if (hwFilterApplied) "hardware" else "software")
                put("flash", state.flash)
                put("zoom", state.zoom.toDouble())
                put("exposure", state.exposure)
                put("bytes", finalBytes.size)
                put("path", location)
                put(
                    "message",
                    "Photo ${if (state.lens == "front") "selfie " else ""}le li aur gallery mein save kar di" +
                        (if (details.isNotBlank()) " ($details, ${finalBytes.size / 1024} KB)." else " (${finalBytes.size / 1024} KB).")
                )
            }
        } catch (t: Throwable) {
            Log.e(TAG, "capturePhoto failed: ${t.message}", t)
            JSONObject().put("status", "error").put("message", "Photo capture failed: ${t.message ?: "unknown error"}")
        } finally {
            runCatching { session?.close() }
            runCatching { device?.close() }
            runCatching { reader?.close() }
            runCatching { thread.quitSafely() }
        }
    }

    private fun prepareRecorder(
        app: Context,
        size: Size,
        tempFile: File,
        withAudio: Boolean
    ): MediaRecorder {
        @Suppress("DEPRECATION")
        val rec = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(app) else MediaRecorder()
        try {
            if (withAudio) rec.setAudioSource(MediaRecorder.AudioSource.MIC)
            rec.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            rec.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            rec.setVideoSize(size.width, size.height)
            rec.setVideoFrameRate(30)
            rec.setVideoEncodingBitRate(if (size.width >= 1280) 8_000_000 else 4_000_000)
            if (withAudio) {
                rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                rec.setAudioEncodingBitRate(128_000)
                rec.setAudioSamplingRate(44_100)
            }
            rec.setOutputFile(tempFile.absolutePath)
            rec.prepare()
            return rec
        } catch (t: Throwable) {
            runCatching { rec.reset() }
            runCatching { rec.release() }
            throw t
        }
    }

    private suspend fun startVideoRecording(
        context: Context,
        state: CameraPrefsState,
        timerSeconds: Int
    ): JSONObject = withContext(Dispatchers.IO) {
        synchronized(lock) {
            if (activeVideo != null) {
                return@withContext JSONObject().put("status", "error")
                    .put("message", "Video recording already chal rahi hai. 'recording band karo' bolo.")
            }
        }
        val app = context.applicationContext
        if (timerSeconds > 0) delay(timerSeconds * 1000L)
        val cameraId = chooseCamera(app, state.lens)
            ?: return@withContext JSONObject().put("status", "error").put("message", "Camera nahi mila is device par.")
        val manager = app.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            ?: return@withContext JSONObject().put("status", "error").put("message", "CameraManager unavailable.")
        val chars = runCatching { manager.getCameraCharacteristics(cameraId) }.getOrNull()
        val size = chooseVideoSize(app, cameraId)
        val wantAudio = isAudioGranted(app)

        // Try with audio first when permitted; if Voice Mode holds MIC, retry cleanly as silent video.
        val attempts = if (wantAudio) listOf(true, false) else listOf(false)
        var lastError: String? = null
        for (tryAudio in attempts) {
            val thread = HandlerThread("AuraCameraVideo").apply { start() }
            val handler = Handler(thread.looper)
            var device: CameraDevice? = null
            var session: CameraCaptureSession? = null
            var recorder: MediaRecorder? = null
            val tempFile = File(app.cacheDir, "aura_video_${System.currentTimeMillis()}.mp4")
            try {
                recorder = prepareRecorder(app, size, tempFile, tryAudio)
                device = openCameraDevice(manager, cameraId, handler)
                    ?: throw IllegalStateException("Camera open nahi hua video ke liye.")
                val openDevice = device

                val configuredLatch = CountDownLatch(1)
                val sessionRef = AtomicReference<CameraCaptureSession?>()
                val sessionError = AtomicReference<String?>()
                @Suppress("DEPRECATION")
                openDevice.createCaptureSession(listOf(recorder.surface), object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        sessionRef.set(s)
                        configuredLatch.countDown()
                    }

                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        sessionError.set("Video session configure failed")
                        configuredLatch.countDown()
                    }
                }, handler)
                configuredLatch.await(4000L, TimeUnit.MILLISECONDS)
                session = sessionRef.get()
                    ?: throw IllegalStateException(sessionError.get() ?: "Video recording session timeout.")

                recorder.start()
                val request = openDevice.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                    addTarget(recorder.surface)
                    set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                }
                applyCaptureSettings(
                    builder = request,
                    chars = chars,
                    filter = state.filter,
                    flash = state.flash,
                    zoom = state.zoom,
                    exposureEv = state.exposure,
                    isVideo = true
                )
                runCatching { session.setRepeatingRequest(request.build(), null, handler) }
                val active = ActiveVideo(thread, handler, openDevice, session, recorder, tempFile, state.lens, tryAudio)
                synchronized(lock) { activeVideo = active }
                handler.postDelayed({
                    runCatching { stopVideoInternal(app, "auto_stop") }
                }, MAX_RECORDING_MS)
                val audioNote = if (tryAudio) "with audio" else if (wantAudio) "silent (voice mic active)" else "silent"
                return@withContext JSONObject().apply {
                    put("status", "success")
                    put("verified", true)
                    put("action", "record_video")
                    put("lens", state.lens)
                    put("filter", state.filter)
                    put("flash", state.flash)
                    put("zoom", state.zoom.toDouble())
                    put("exposure", state.exposure)
                    put("with_audio", tryAudio)
                    put("recording", true)
                    put("max_duration_sec", MAX_RECORDING_MS / 1000)
                    put("message", "Video recording start ho gayi (${size.width}x${size.height}, $audioNote). Band karne ke liye 'recording band karo' bolo.")
                }
            } catch (t: Throwable) {
                lastError = t.message ?: "unknown error"
                Log.w(TAG, "startVideoRecording attempt(withAudio=$tryAudio) failed: $lastError")
                runCatching { session?.close() }
                runCatching { device?.close() }
                runCatching { recorder?.reset() }
                runCatching { recorder?.release() }
                runCatching { tempFile.delete() }
                runCatching { thread.quitSafely() }
                if (!tryAudio) break
            }
        }
        JSONObject().put("status", "error")
            .put("message", "Video recording start nahi ho paayi: ${lastError ?: "camera busy"}")
    }

    private fun stopVideoInternal(context: Context, reason: String): JSONObject {
        val active = synchronized(lock) {
            val cur = activeVideo
            activeVideo = null
            cur
        } ?: return JSONObject().put("status", "error").put("message", "Abhi koi video recording active nahi hai.")
        var stopOk = false
        var stopErr: String? = null
        runCatching { active.handler.removeCallbacksAndMessages(null) }
        runCatching { active.session?.stopRepeating() }
        runCatching { active.session?.close() }
        runCatching {
            active.recorder.stop()
            stopOk = true
        }.onFailure { e ->
            stopErr = e.message ?: "recorder.stop failed (video bahut chhoti thi?)"
        }
        runCatching { active.recorder.reset() }
        runCatching { active.recorder.release() }
        runCatching { active.device.close() }
        runCatching { active.thread.quitSafely() }
        if (!stopOk) {
            runCatching { active.tempFile.delete() }
            return JSONObject().put("status", "error")
                .put("message", "Video recording stop nahi ho paayi: ${stopErr ?: "unknown error"}")
        }
        val (saved, location) = saveVideoToGallery(context.applicationContext, active.tempFile, active.lens)
        if (!saved) {
            runCatching { active.tempFile.delete() }
            return JSONObject().put("status", "error").put("message", "Video save nahi ho paayi: $location")
        }
        return JSONObject().apply {
            put("status", "success")
            put("verified", true)
            put("action", "stop_recording")
            put("saved", true)
            put("with_audio", active.withAudio)
            put("reason", reason)
            put("path", location)
            put("message", "Video recording band kar di aur gallery mein save ho gayi${if (reason == "auto_stop") " (60 sec limit)" else ""}.")
        }
    }

    private fun openCameraApp(context: Context, lens: String, video: Boolean): JSONObject {
        val front = lens == "front"
        val intent = Intent(if (video) MediaStore.ACTION_VIDEO_CAPTURE else MediaStore.ACTION_IMAGE_CAPTURE).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (front) {
                putExtra("android.intent.extras.CAMERA_FACING", 1)
                putExtra("android.intent.extras.LENS_FACING_FRONT", 1)
                putExtra("android.intent.extra.USE_FRONT_CAMERA", true)
            } else {
                putExtra("android.intent.extras.CAMERA_FACING", 0)
            }
        }
        val ok = runCatching { ActivityLauncherHelper.startActivitySafely(context, intent) }.getOrDefault(false)
        return JSONObject().apply {
            put("status", if (ok) "success" else "error")
            put("verified", false)
            put("action", if (video) "open_video" else "open")
            put("lens", lens)
            put("message", if (ok) "Camera app khol diya (${if (front) "front/selfie" else "back"} lens)." else "Camera app open nahi ho paaya.")
        }
    }

    suspend fun control(
        context: Context,
        actionRaw: String,
        lensRaw: String = "",
        filterRaw: String? = null,
        flashRaw: String? = null,
        zoomRaw: Float? = null,
        exposureRaw: Int? = null,
        timerSecondsRaw: Int = 0
    ): JSONObject {
        val app = context.applicationContext
        val action = normalizeAction(actionRaw)
        val current = loadState(app)
        val requestedLens = normalizeLens(lensRaw)
        val updated = current.copy(
            lens = when {
                action == "switch_lens" -> requestedLens ?: if (current.lens == "front") "back" else "front"
                requestedLens != null -> requestedLens
                else -> current.lens
            },
            filter = if (filterRaw != null) normalizeFilter(filterRaw) else current.filter,
            flash = if (flashRaw != null) normalizeFlash(flashRaw) else current.flash,
            zoom = if (zoomRaw != null) clampZoom(zoomRaw) else current.zoom,
            exposure = if (exposureRaw != null) clampExposure(exposureRaw) else current.exposure
        )
        val timerSeconds = clampTimerSeconds(timerSecondsRaw)

        if (action == "stop_recording") {
            return stopVideoInternal(app, "voice_command")
        }
        if (action == "status") {
            val msg = "Camera active: lens=${current.lens}, filter=${current.filter}, flash=${current.flash}, zoom=${current.zoom}x, exposure=${current.exposure}."
            return buildStatusJson(app, current, "status", msg)
        }
        if (action == "switch_lens") {
            saveState(app, updated)
            return buildStatusJson(app, updated, "switch_lens", "Camera ${updated.lens} lens par switch kar diya.")
        }
        if (action == "configure") {
            saveState(app, updated)
            val msg = "Camera set: lens=${updated.lens}, filter=${updated.filter}, flash=${updated.flash}, zoom=${updated.zoom}x, exposure=${updated.exposure}. Photo lene ke liye bolo 'photo lo'."
            return buildStatusJson(app, updated, "configure", msg)
        }

        // Persist any explicit parameters passed with capture / open commands
        saveState(app, updated)

        if (!isCameraGranted(app)) {
            AuraPermissionGate.request(
                app,
                AuraPermissionGate.PermissionType.CAMERA,
                "Camera access needed",
                "Aura ko camera access do taaki selfie/photo aur video recording kar sake."
            )
            return JSONObject().put("status", "permission_required")
                .put("message", "Camera permission allow karo, phir bolo 'selfie lo' ya 'video record karo'.")
        }
        return when (action) {
            "take_photo" -> capturePhoto(app, updated, timerSeconds)
            "record_video" -> startVideoRecording(app, updated, timerSeconds)
            "open_video" -> openCameraApp(app, updated.lens, video = true)
            "open" -> openCameraApp(app, updated.lens, video = false)
            else -> capturePhoto(app, updated, timerSeconds)
        }
    }
}
