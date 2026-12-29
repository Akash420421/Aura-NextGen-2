package com.example.gemini.data.vision

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.util.DisplayMetrics
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/**
 * Manages background screen capture via Android's MediaProjection API.
 * Streams real-time downscaled JPEG frames to the AI voice session
 * and supports on-demand high-resolution screen verification snapshots.
 */
class ScreenCaptureManager private constructor() {

    companion object {
        private const val TAG = "ScreenCaptureManager"

        @Volatile
        private var instance: ScreenCaptureManager? = null

        fun getInstance(): ScreenCaptureManager {
            return instance ?: synchronized(this) {
                instance ?: ScreenCaptureManager().also { instance = it }
            }
        }
    }

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var backgroundThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null

    private var projectionCallback: MediaProjection.Callback? = null

    private val _isSharing = MutableStateFlow(false)
    val isSharing: StateFlow<Boolean> = _isSharing.asStateFlow()
    private val _hasReceivedFrame = MutableStateFlow(false)
    val hasReceivedFrame: StateFlow<Boolean> = _hasReceivedFrame.asStateFlow()

    private var onFrameCallback: ((ByteArray) -> Unit)? = null
    var onStoppedListener: (() -> Unit)? = null
    private var lastFrameTime = 0L
    @Volatile
    private var lastBitmapTime = 0L
    @Volatile
    private var lastSentFrameHash = 0L
    @Volatile
    private var lastCapturedFrameHash = 0L
    @Volatile
    private var lastCapturedAtElapsedMs = 0L
    @Volatile
    private var captureWidthPx = 0
    @Volatile
    private var captureHeightPx = 0
    private var minFrameIntervalMs = 1000L
    private val keepaliveFrameIntervalMs = 12_000L
    private var framesSent = 0

    data class FrameMeta(
        val frameHash: Long,
        val capturedAtElapsedMs: Long,
        val captureWidthPx: Int,
        val captureHeightPx: Int
    )

    fun latestFrameMetadata(): FrameMeta = FrameMeta(
        frameHash = lastCapturedFrameHash,
        capturedAtElapsedMs = lastCapturedAtElapsedMs,
        captureWidthPx = captureWidthPx,
        captureHeightPx = captureHeightPx
    )

    fun lastBitmapAtMs(): Long = lastBitmapTime

    @Volatile
    private var latestBitmap: Bitmap? = null
    private val bitmapLock = Any()

    fun isScreenShareActive(): Boolean = _isSharing.value

    fun hasRecentFrame(maxAgeMs: Long = 2_000L): Boolean =
        _isSharing.value && _hasReceivedFrame.value &&
            lastBitmapTime > 0L && System.currentTimeMillis() - lastBitmapTime <= maxAgeMs

    @SuppressLint("WrongConstant")
    fun startCapture(
        projection: MediaProjection?,
        metrics: DisplayMetrics,
        frameListener: ((ByteArray) -> Unit)? = null
    ): Boolean {
        if (projection == null) {
            Log.e(TAG, "Cannot start screen capture: MediaProjection is null")
            return false
        }
        if (_isSharing.value) {
            Log.w(TAG, "Screen capture is already active")
            return false
        }

        this.mediaProjection = projection
        this.onFrameCallback = frameListener
        this.framesSent = 0

        val originalWidth = metrics.widthPixels
        val originalHeight = metrics.heightPixels
        val density = metrics.densityDpi

        // Target 768px max dimension (optimal for Multimodal Vision)
        val maxDimension = 768f
        val scale = (maxDimension / maxOf(originalWidth, originalHeight)).coerceAtMost(1.0f)
        val captureWidth = (originalWidth * scale).toInt() and 1.inv()
        val captureHeight = (originalHeight * scale).toInt() and 1.inv()
        this.captureWidthPx = captureWidth
        this.captureHeightPx = captureHeight

        Log.i(TAG, "Starting screen capture: ${captureWidth}x${captureHeight} (orig: ${originalWidth}x${originalHeight}) at density $density")

        backgroundThread = HandlerThread("AuraScreenCaptureThread").apply { start() }
        backgroundHandler = Handler(backgroundThread!!.looper)

        // Android 14+ requirement: Register callback before createVirtualDisplay
        val callback = object : MediaProjection.Callback() {
            override fun onStop() {
                Log.i(TAG, "MediaProjection stopped by system")
                stopCapture()
                onStoppedListener?.invoke()
            }
        }
        this.projectionCallback = callback

        return try {
            projection.registerCallback(callback, backgroundHandler)

            imageReader = ImageReader.newInstance(
                captureWidth,
                captureHeight,
                PixelFormat.RGBA_8888,
                2
            )

            imageReader?.setOnImageAvailableListener({ reader ->
                handleImageAvailable(reader, captureWidth, captureHeight)
            }, backgroundHandler)

            virtualDisplay = projection.createVirtualDisplay(
                "AuraScreenMirror",
                captureWidth,
                captureHeight,
                density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader?.surface,
                object : VirtualDisplay.Callback() {
                    override fun onPaused() {
                        Log.d(TAG, "VirtualDisplay paused")
                    }
                    override fun onResumed() {
                        Log.d(TAG, "VirtualDisplay resumed")
                    }
                    override fun onStopped() {
                        Log.d(TAG, "VirtualDisplay stopped")
                    }
                },
                backgroundHandler
            ) ?: throw IllegalStateException("Android did not create a screen capture display")

            _hasReceivedFrame.value = false
            _isSharing.value = true
            Log.i(TAG, "Screen capture display started; waiting for first frame")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Could not start screen capture: ${e.message}", e)
            stopCapture()
            false
        }
    }

    private fun handleImageAvailable(reader: ImageReader, width: Int, height: Int) {
        val now = System.currentTimeMillis()
        if (now - lastBitmapTime < 500L && latestBitmap != null) {
            val img = reader.acquireLatestImage()
            img?.close()
            return
        }

        var image: Image? = null
        try {
            image = reader.acquireLatestImage() ?: return
            val planes = image.planes
            if (planes.isEmpty()) return

            val buffer: ByteBuffer = planes[0].buffer
            val pixelStride = planes[0].pixelStride
            val rowStride = planes[0].rowStride
            val rowPadding = rowStride - pixelStride * width

            val cleanBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val rowBytes = width * pixelStride

            if (rowPadding == 0 && buffer.remaining() >= width * height * pixelStride) {
                buffer.position(0)
                cleanBitmap.copyPixelsFromBuffer(buffer)
            } else {
                val rowBuffer = ByteArray(rowBytes)
                val destBuffer = ByteBuffer.allocate(width * height * 4)
                val totalRows = minOf(height, image.height)
                for (row in 0 until totalRows) {
                    val srcPos = row * rowStride
                    if (srcPos + rowBytes <= buffer.capacity()) {
                        buffer.position(srcPos)
                        buffer.get(rowBuffer, 0, rowBytes)
                        destBuffer.put(rowBuffer, 0, rowBytes)
                    }
                }
                destBuffer.rewind()
                cleanBitmap.copyPixelsFromBuffer(destBuffer)
            }

            synchronized(bitmapLock) {
                val old = latestBitmap
                latestBitmap = cleanBitmap
                old?.recycle()
                lastBitmapTime = now
            }
            _hasReceivedFrame.value = true

            if (now - lastFrameTime >= minFrameIntervalMs) {
                val frameHash = computeFrameHash(cleanBitmap)
                val changed = frameHash != lastSentFrameHash
                val keepaliveDue = (now - lastFrameTime) >= keepaliveFrameIntervalMs
                if (changed || keepaliveDue) {
                    lastFrameTime = now
                    lastSentFrameHash = frameHash
                    lastCapturedFrameHash = frameHash
                    lastCapturedAtElapsedMs = android.os.SystemClock.elapsedRealtime()
                    val jpegBytes = compressBitmapToJpeg(cleanBitmap, 72)
                    framesSent++
                    onFrameCallback?.invoke(jpegBytes)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error acquiring image frame: ${e.message}", e)
        } finally {
            image?.close()
        }
    }

    private fun computeFrameHash(bitmap: Bitmap): Long {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return 0L
        var hash = -3750763034362895579L // FNV-1a offset basis
        val stepX = (w / 16).coerceAtLeast(1)
        val stepY = (h / 16).coerceAtLeast(1)
        var y = stepY / 2
        while (y < h) {
            var x = stepX / 2
            while (x < w) {
                val pixel = bitmap.getPixel(x, y)
                hash = (hash xor pixel.toLong()) * 1099511628211L
                x += stepX
            }
            y += stepY
        }
        return hash
    }

    fun captureSnapshotJpeg(quality: Int = 75): ByteArray? {
        synchronized(bitmapLock) {
            val bmp = latestBitmap ?: return null
            if (bmp.isRecycled) return null
            lastFrameTime = System.currentTimeMillis()
            val frameHash = computeFrameHash(bmp)
            lastSentFrameHash = frameHash
            lastCapturedFrameHash = frameHash
            lastCapturedAtElapsedMs = android.os.SystemClock.elapsedRealtime()
            return compressBitmapToJpeg(bmp, quality)
        }
    }

    fun getLatestJpegBytes(): ByteArray? = captureSnapshotJpeg(70)

    /** Defensive copy of the latest frame for on-device OCR (Jiwa label fallback). Caller must recycle. */
    fun getLatestBitmapCopy(): Bitmap? {
        synchronized(bitmapLock) {
            val bmp = latestBitmap ?: return null
            if (bmp.isRecycled) return null
            return bmp.copy(bmp.config ?: Bitmap.Config.ARGB_8888, false)
        }
    }

    private fun compressBitmapToJpeg(bitmap: Bitmap, quality: Int): ByteArray {
        val stream = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, quality, stream)
        return stream.toByteArray()
    }

    fun setStreamingInterval(intervalMs: Long) {
        this.minFrameIntervalMs = intervalMs.coerceAtLeast(300L)
    }

    fun stopCapture() {
        Log.i(TAG, "Stopping screen capture...")
        _isSharing.value = false
        _hasReceivedFrame.value = false
        onFrameCallback = null
        framesSent = 0
        lastBitmapTime = 0L
        lastSentFrameHash = 0L
        lastCapturedFrameHash = 0L
        lastCapturedAtElapsedMs = 0L
        captureWidthPx = 0
        captureHeightPx = 0

        try {
            virtualDisplay?.release()
        } catch (e: Exception) {
            Log.e(TAG, "Error releasing virtual display: ${e.message}")
        }
        virtualDisplay = null

        try {
            imageReader?.close()
        } catch (e: Exception) {
            Log.e(TAG, "Error closing image reader: ${e.message}")
        }
        imageReader = null

        try {
            projectionCallback?.let { mediaProjection?.unregisterCallback(it) }
        } catch (e: Exception) {
            Log.e(TAG, "Error unregistering projection callback: ${e.message}")
        }
        projectionCallback = null

        try {
            mediaProjection?.stop()
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping media projection: ${e.message}")
        }
        mediaProjection = null

        backgroundThread?.quitSafely()
        backgroundThread = null
        backgroundHandler = null

        synchronized(bitmapLock) {
            latestBitmap?.recycle()
            latestBitmap = null
        }
    }
}
