package com.example.gemini.data.vision

import android.graphics.Bitmap
import android.util.Log
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Jiwa-style OCR label pointing, Android edition. Jiwa uses Tesseract
 * (`label-worker.js` + `pointing.js`) because Windows has no reliable UI tree;
 * Aura's primary grounding is the Accessibility tree, and this engine is only a
 * fallback for screens where that tree is empty or has no match (games, canvas,
 * some WebViews): read the on-screen text, find the target label, tap its center.
 */
data class OcrBox(
    val text: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val centerX: Float get() = (left + right) / 2f
    val centerY: Float get() = (top + bottom) / 2f
}

/** Pure matcher (no Android types) so it is plain-JVM unit-testable. */
object OcrTextMatcher {

    private val PUNCT = Regex("""[^\p{L}\p{N}\s]""")

    fun normalize(raw: String): String =
        raw.lowercase(Locale.ROOT).replace(PUNCT, " ").replace(Regex("\\s+"), " ").trim()

    /** Exact normalized match > contains > all-words-present. Null when nothing scores. */
    fun bestMatch(boxes: List<OcrBox>, query: String): OcrBox? {
        val q = normalize(query)
        if (q.isBlank()) return null
        val qWords = q.split(' ').filter { it.isNotBlank() }
        if (qWords.isEmpty()) return null

        var best: OcrBox? = null
        var bestScore = 0
        for (box in boxes) {
            val t = normalize(box.text)
            if (t.isBlank()) continue
            val score = when {
                t == q -> 3
                t.contains(q) || q.contains(t) -> 2
                qWords.all { t.contains(it) } -> 1
                else -> 0
            }
            if (score > bestScore) {
                bestScore = score
                best = box
                if (score == 3) break
            }
        }
        return best
    }
}

object OcrGroundingEngine {

    private const val TAG = "OcrGrounding"

    /**
     * Center of the OCR box matching [query] as fractions (0..1) of the bitmap —
     * callers must scale by real display size because the capture frame is
     * downscaled to 768px while taps use physical pixels.
     */
    suspend fun findCenter(query: String, bitmap: Bitmap): Pair<Float, Float>? {
        if (query.isBlank() || bitmap.isRecycled) return null
        val boxes = recognizeBoxes(bitmap)
        val match = OcrTextMatcher.bestMatch(boxes, query) ?: return null
        Log.i(TAG, "OCR matched '$query' -> '${match.text}' at (${match.centerX}, ${match.centerY}) of ${bitmap.width}x${bitmap.height}")
        return (match.centerX / bitmap.width.coerceAtLeast(1)) to (match.centerY / bitmap.height.coerceAtLeast(1))
    }

    /** Latest MediaProjection frame -> OCR center fractions (0..1). Null when screen share is off. */
    suspend fun findTextCenterOnLatestFrame(query: String): Pair<Float, Float>? {
        val bitmap = ScreenCaptureManager.getInstance().getLatestBitmapCopy() ?: return null
        return try {
            findCenter(query, bitmap)
        } catch (e: Exception) {
            Log.w(TAG, "OCR latest-frame lookup failed: ${e.message}")
            null
        } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    /** Public OCR line list wrapper for DM/inbox fallback (PRD FR-7 Phase 1b-OCR). */
    suspend fun recognizeLines(bitmap: Bitmap): List<OcrBox> {
        if (bitmap.isRecycled) return emptyList()
        return recognizeBoxes(bitmap)
    }

    /** Reads visible OCR lines on the latest shared screen frame (max 400 chars). Empty when share is off. */
    suspend fun recognizeLatestFrameText(maxChars: Int = 400): String {
        val bitmap = ScreenCaptureManager.getInstance().getLatestBitmapCopy() ?: return ""
        return try {
            recognizeLines(bitmap)
                .map { it.text }
                .filter { it.isNotBlank() }
                .joinToString(" | ")
                .take(maxChars)
        } catch (e: Exception) {
            Log.w(TAG, "OCR latest-frame lines failed: ${e.message}")
            ""
        } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    private suspend fun recognizeBoxes(bitmap: Bitmap): List<OcrBox> {
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        return try {
            val image = InputImage.fromBitmap(bitmap, 0)
            val text = suspendCancellableCoroutine { cont ->
                recognizer.process(image)
                    .addOnSuccessListener { cont.resume(it) }
                    .addOnFailureListener { e -> cont.resumeWithException(e) }
                    .addOnCanceledListener { cont.cancel() }
            }
            text.textBlocks.flatMap { block ->
                block.lines.mapNotNull { line ->
                    val b = line.boundingBox ?: return@mapNotNull null
                    OcrBox(line.text.trim(), b.left, b.top, b.right, b.bottom)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "OCR recognition failed: ${e.message}")
            emptyList()
        } finally {
            recognizer.close()
        }
    }
}
