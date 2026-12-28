package com.example.gemini.data.automation

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.StreamConfigurationMap
import android.media.ImageReader
import android.media.MediaRecorder
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore
import android.util.Log
import android.util.Size
import androidx.core.content.ContextCompat
import com.example.gemini.data.permissions.AuraPermissionGate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Fast camera control for Aura Voice Mode:
 * - take_photo: captures a selfie/back photo directly with Camera2 (no manual shutter tap), saved to gallery
 * - record_video / stop_recording: starts/stops video recording directly with Camera2 + MediaRecorder
 * - open: opens the camera app with the requested lens as a fallback
 */
object CameraController {
    private const val TAG = "CameraController"
    private const val MAX_RECORDING_MS = 60_000L

    private data class ActiveVideo(
        val thread: HandlerThread,
        val handler: Handler,
        val device: CameraDevice,
        val session: CameraCaptureSession?,
        val recorder: MediaRecorder,
        val tempFile: File,
        val lens: String
    )

    private val lock = Any()
    @Volatile
    private var activeVideo: ActiveVideo? = null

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
                // Fallback: try the opposite facing camera if requested one is unavailable
                val facing = manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING)
                facing == CameraCharacteristics.LENS_FACING_BACK || facing == CameraCharacteristics.LENS_FACING_FRONT
            } ?: ids.first()
        } catch (t: Throwable) {
            Log.w(TAG, "chooseCamera failed: ${t.message}")
            null
        }
    }

    private fun chooseJpegSize(context: Context, cameraId: String): Size {
        return try {
            val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val map = manager.getCameraCharacteristics(cameraId)
                .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) as? StreamConfigurationMap
            val sizes = map?.getOutputSizes(ImageFormat.JPEG)?.filter { it.width > 0 && it.height > 0 }.orEmpty()
            val preferred = sizes.filter { it.width <= 1920 && it.height <= 1920 }
                .maxByOrNull { it.width.toLong() * it.height.toLong() }
            preferred ?: sizes.minByOrNull { it.width.toLong() * it.height.toLong() } ?: Size(1280, 720)
        } catch (t: Throwable) {
            Size(1280, 720)
        }
    }

    private fun chooseVideoSize(context: Context, cameraId: String): Size {
        return try {
            val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val map = manager.getCameraCharacteristics(cameraId)
                .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) as? StreamConfigurationMap
            val sizes = map?.getOutputSizes(MediaRecorder::class.java)?.filter { it.width > 0 && it.height > 0 }.orEmpty()
            val preferred = sizes.filter { it.width <= 1920 && it.height <= 1080 }
                .maxByOrNull { it.width.toLong() * it.height.toLong() }
            preferred ?: sizes.minByOrNull { it.width.toLong() * it.height.toLong() } ?: Size(1280, 720)
        } catch (t: Throwable) {
            Size(1280, 720)
        }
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

    private fun saveImageToPublicFile(context: Context, bytes: ByteArray, fileName: String): Pair<Boolean, String> {
        return try {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), "Aura")
            if (!dir.exists()) dir.mkdirs()
            val file = File(dir, fileName)
            FileOutputStream(file).use { it.write(bytes) }
            runCatching {
                MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), arrayOf("image/jpeg"), null)
            }
            true to file.absolutePath
        } catch (t: Throwable) {
            // Last resort: app-private external storage (always writable, no storage permission needed)
            runCatching {
                val dir = File(context.getExternalFilesDir(Environment.DIRECTORY_PICTURES) ?: context.filesDir, "Aura")
                if (!dir.exists()) dir.mkdirs()
                val file = File(dir, fileName)
                FileOutputStream(file).use { it.write(bytes) }
                true to file.absolutePath
            }.getOrElse { false to (it.message ?: "save failed") }
        }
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
            // Keep temp file as fallback so the recording is not lost
            true to tempFile.absolutePath
        }
    }

    private suspend fun capturePhoto(context: Context, lens: String): JSONObject = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val cameraId = chooseCamera(app, lens)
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
                    .put("message", (sessionError.get() ?: "Camera session timeout."))

            val chars = runCatching { manager.getCameraCharacteristics(cameraId) }.getOrNull()
            val sensorOrientation = chars?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val request = openDevice.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(reader.surface)
                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                set(CaptureRequest.JPEG_ORIENTATION, sensorOrientation)
            }
            session?.capture(request.build(), object : CameraCaptureSession.CaptureCallback() {}, handler)
            val got = imageLatch.await(5500L, TimeUnit.MILLISECONDS)
            val bytes = imageRef.get()
            if (!got || bytes == null || bytes.isEmpty()) {
                return@withContext JSONObject().put("status", "error")
                    .put("message", "Photo capture timeout ho gaya; camera busy ho sakta hai.")
            }
            val (saved, location) = saveImageToGallery(app, bytes, lens)
            if (!saved) {
                return@withContext JSONObject().put("status", "error")
                    .put("message", "Photo capture hua but save nahi ho paaya: $location")
            }
            JSONObject().apply {
                put("status", "success")
                put("verified", true)
                put("action", "take_photo")
                put("lens", lens)
                put("bytes", bytes.size)
                put("path", location)
                put("message", "Photo ${if (lens == "front") "selfie " else ""}le li aur gallery mein save kar di (${bytes.size / 1024} KB).")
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

    private suspend fun startVideoRecording(context: Context, lens: String): JSONObject = withContext(Dispatchers.IO) {
        synchronized(lock) {
            if (activeVideo != null) {
                return@withContext JSONObject().put("status", "error")
                    .put("message", "Video recording already chal rahi hai. 'recording band karo' bolo.")
            }
        }
        val app = context.applicationContext
        val cameraId = chooseCamera(app, lens)
            ?: return@withContext JSONObject().put("status", "error").put("message", "Camera nahi mila is device par.")
        val manager = app.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            ?: return@withContext JSONObject().put("status", "error").put("message", "CameraManager unavailable.")
        val thread = HandlerThread("AuraCameraVideo").apply { start() }
        val handler = Handler(thread.looper)
        var device: CameraDevice? = null
        var session: CameraCaptureSession? = null
        var recorder: MediaRecorder? = null
        try {
            val size = chooseVideoSize(app, cameraId)
            val tempFile = File(app.cacheDir, "aura_video_${System.currentTimeMillis()}.mp4")
            @Suppress("DEPRECATION")
            val rec = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(app) else MediaRecorder()
            recorder = rec
            val audioOk = isAudioGranted(app)
            if (audioOk) rec.setAudioSource(MediaRecorder.AudioSource.MIC)
            rec.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            rec.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            rec.setVideoSize(size.width, size.height)
            rec.setVideoFrameRate(30)
            rec.setVideoEncodingBitRate(if (size.width >= 1280) 8_000_000 else 4_000_000)
            if (audioOk) {
                rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                rec.setAudioEncodingBitRate(128_000)
                rec.setAudioSamplingRate(44_100)
            }
            rec.setOutputFile(tempFile.absolutePath)
            rec.prepare()

            device = openCameraDevice(manager, cameraId, handler)
            if (device == null) {
                runCatching { rec.release() }
                return@withContext JSONObject().put("status", "error")
                    .put("message", "Camera open nahi hua video ke liye.")
            }
            val openDevice = device

            val configuredLatch = CountDownLatch(1)
            val sessionRef = AtomicReference<CameraCaptureSession?>()
            val sessionError = AtomicReference<String?>()
            openDevice.createCaptureSession(listOf(rec.surface), object : CameraCaptureSession.StateCallback() {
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
            val activeSession = session
            if (activeSession == null) {
                runCatching { rec.reset() }
                runCatching { rec.release() }
                runCatching { openDevice.close() }
                tempFile.delete()
                return@withContext JSONObject().put("status", "error")
                    .put("message", sessionError.get() ?: "Video recording session timeout.")
            }
            // MediaRecorder must start after the capture session is configured with its surface.
            runCatching { rec.start() }.onFailure { e ->
                runCatching { activeSession.close() }
                runCatching { rec.reset() }
                runCatching { rec.release() }
                runCatching { openDevice.close() }
                tempFile.delete()
                return@withContext JSONObject().put("status", "error")
                    .put("message", "Recorder start nahi hua: ${e.message ?: "camera busy"}")
            }
            val request = openDevice.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                addTarget(rec.surface)
                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            }
            runCatching { activeSession.setRepeatingRequest(request.build(), null, handler) }
            val active = ActiveVideo(thread, handler, openDevice, session, rec, tempFile, lens)
            synchronized(lock) { activeVideo = active }
            handler.postDelayed({
                runCatching { stopVideoInternal(app, "auto_stop") }
            }, MAX_RECORDING_MS)
            JSONObject().apply {
                put("status", "success")
                put("verified", true)
                put("action", "record_video")
                put("lens", lens)
                put("recording", true)
                put("max_duration_sec", MAX_RECORDING_MS / 1000)
                put("message", "Video recording start ho gayi (${size.width}x${size.height}, ${if (audioOk) "with audio" else "silent"}). Band karne ke liye 'recording band karo' bolo.")
            }
        } catch (t: Throwable) {
            Log.e(TAG, "startVideoRecording failed: ${t.message}", t)
            runCatching { session?.close() }
            runCatching { device?.close() }
            runCatching { recorder?.reset() }
            runCatching { recorder?.release() }
            runCatching { thread.quitSafely() }
            JSONObject().put("status", "error").put("message", "Video recording start nahi ho paayi: ${t.message ?: "unknown error"}")
        }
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
            put("reason", reason)
            put("path", location)
            put("message", "Video recording band kar di aur gallery mein save ho gayi${if (reason == "auto_stop") " (60 sec limit)" else ""}.")
        }
    }

    private fun openCameraApp(context: Context, lens: String, video: Boolean): JSONObject {
        val front = lens.contains("front", true) || lens.contains("selfie", true) || lens.contains("agla", true)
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
            put("lens", if (front) "front" else "back")
            put("message", if (ok) "Camera app khol diya (${if (front) "front/selfie" else "back"} lens)." else "Camera app open nahi ho paaya.")
        }
    }

    suspend fun control(context: Context, actionRaw: String, lensRaw: String): JSONObject {
        val app = context.applicationContext
        val action = actionRaw.trim().lowercase(Locale.ROOT)
        val lens = when {
            lensRaw.contains("front", true) || lensRaw.contains("selfie", true) || lensRaw.contains("agla", true) -> "front"
            else -> "back"
        }
        if (action == "stop_recording" || action == "stop" || action == "stop_video" || action == "end_recording") {
            return stopVideoInternal(app, "voice_command")
        }
        if (action == "open" || action == "open_camera") {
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
            return openCameraApp(app, lens, video = false)
        }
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
            "take_photo", "photo", "selfie", "capture", "snapshot", "capture_photo" ->
                capturePhoto(app, lens)
            "record_video", "start_recording", "video", "record" ->
                startVideoRecording(app, lens)
            "open_video" -> openCameraApp(app, lens, video = true)
            else -> capturePhoto(app, lens)
        }
    }
}
