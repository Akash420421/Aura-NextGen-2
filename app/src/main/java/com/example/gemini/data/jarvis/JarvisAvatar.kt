package com.example.gemini.data.jarvis

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.net.Uri
import android.provider.DocumentsContract
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * The user's own picture for Jarvis (Settings → Jarvis → Screen & look → Custom avatar), shown instead of the robot face
 * on the orb, the panel and the Jarvis icons. One picture per state ([Slot]); a state without its own uses the idle one,
 * and with no idle picture (or the switch off) the robot is drawn as before.
 *
 * Cost: nothing while the switch is off (no file is read). While on, the saved pictures are small round PNGs
 * ([OUT_PX] square, about 330 KB each in memory) decoded once off the main thread and shared by every orb and icon.
 * Every file and decode error is caught: a bad picture just means the robot is shown.
 */
object JarvisAvatar {
    enum class Slot(val key: String) { IDLE("idle"), LISTENING("listening"), THINKING("thinking"), SPEAKING("speaking"), ATTENTION("attention"), BANNER("banner") }

    /** Side of a saved (cropped, round) picture in px: sharp on the largest orb / badge, small in memory. */
    const val OUT_PX = 288
    /** Longest side of the kept original (for "Adjust" later) and of a picture opened in the crop screen. */
    private const val SRC_MAX = 1280

    /** The loaded pictures; [get] falls back to the idle one. */
    class Images(private val map: Map<Slot, ImageBitmap>) {
        operator fun get(slot: Slot): ImageBitmap? = map[slot] ?: map[Slot.IDLE]
        fun has(slot: Slot) = slot in map
        val isEmpty: Boolean get() = map.isEmpty()
    }

    private var dir: File? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _version = MutableStateFlow(0)
    /** Bumped on every change of the saved pictures (the settings page reloads its previews). */
    val version: StateFlow<Int> get() = _version
    private val _shown = MutableStateFlow<Images?>(null)
    /** What the orb and the icons draw: null = the robot (switch off or no picture saved). */
    val shown: StateFlow<Images?> get() = _shown

    @Synchronized
    fun init(context: Context) {
        if (dir != null) return
        dir = File(context.applicationContext.filesDir, "jarvis_avatar")
        scope.launch {
            combine(JarvisPreferences.avatarEnabled.state, _version) { on, _ -> on }.collectLatest { on ->
                _shown.value = if (on) Images(loadAll()).takeIf { !it.isEmpty } else null
            }
        }
    }

    private fun roundFile(slot: Slot) = dir?.let { File(it, "${slot.key}.png") }
    private fun sourceFile(slot: Slot) = dir?.let { File(it, "${slot.key}_src.jpg") }

    /** Every saved round picture (empty when there is none or nothing can be read). */
    suspend fun loadAll(): Map<Slot, ImageBitmap> = withContext(Dispatchers.IO) {
        val out = LinkedHashMap<Slot, ImageBitmap>()
        for (slot in Slot.entries) {
            val f = roundFile(slot) ?: continue
            if (!f.isFile) continue
            try {
                val bmp = BitmapFactory.decodeFile(f.path) ?: continue
                bmp.prepareToDraw()
                out[slot] = bmp.asImageBitmap()
            } catch (_: Throwable) {
                // unreadable file or out of memory: this state falls back to idle / the robot
            }
        }
        out
    }

    /** The kept original of [slot] (to adjust the crop again), or null. */
    suspend fun loadSource(slot: Slot): Bitmap? = withContext(Dispatchers.IO) {
        val f = sourceFile(slot) ?: return@withContext null
        if (!f.isFile) return@withContext null
        try { BitmapFactory.decodeFile(f.path) } catch (_: Throwable) { null }
    }

    /**
     * Opens a picked picture: decoded at a reduced size (a 50 MP photo never lands in memory whole), turned upright
     * (camera EXIF rotation) and scaled to at most [SRC_MAX] px. Only the first frame of an animated file is used.
     * Null when it can't be read.
     */
    suspend fun decodeSource(context: Context, uri: Uri): Bitmap? = withContext(Dispatchers.IO) {
        try {
            val cr = context.applicationContext.contentResolver
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            // only the size is read here (decodeStream returns null by design with inJustDecodeBounds)
            (cr.openInputStream(uri) ?: return@withContext null).use { BitmapFactory.decodeStream(it, null, bounds) }
            val w = bounds.outWidth
            val h = bounds.outHeight
            if (w <= 0 || h <= 0) return@withContext null
            var sample = 1
            while (maxOf(w, h) / (sample * 2) >= SRC_MAX) sample *= 2
            val opts = BitmapFactory.Options().apply { inSampleSize = sample; inPreferredConfig = Bitmap.Config.ARGB_8888 }
            var bmp = cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) } ?: return@withContext null
            val degrees = try {
                cr.openInputStream(uri)?.use {
                    when (android.media.ExifInterface(it).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 0)) {
                        android.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90
                        android.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180
                        android.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270
                        else -> 0
                    }
                } ?: 0
            } catch (_: Throwable) { 0 }
            val longest = maxOf(bmp.width, bmp.height)
            val scale = if (longest > SRC_MAX) SRC_MAX.toFloat() / longest else 1f
            if (degrees != 0 || scale < 1f) {
                val m = Matrix().apply { postScale(scale, scale); postRotate(degrees.toFloat()) }
                val turned = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
                if (turned !== bmp) bmp.recycle()
                bmp = turned
            }
            bmp
        } catch (_: Throwable) {
            null
        }
    }

    /** [src] turned a quarter to the right (the crop screen's rotate button). */
    fun rotate90(src: Bitmap): Bitmap? = try {
        Bitmap.createBitmap(src, 0, 0, src.width, src.height, Matrix().apply { postRotate(90f) }, true)
    } catch (_: Throwable) { null }

    /**
     * Cuts the round picture out of [src] as the crop screen shows it: a square viewport of [viewport] px, the picture
     * drawn at [scale] (picture px → viewport px) with its centre moved by ([offX], [offY]) from the viewport centre.
     */
    fun renderRound(src: Bitmap, viewport: Float, scale: Float, offX: Float, offY: Float): Bitmap {
        val o = OUT_PX
        val k = o / viewport
        val w = src.width * scale * k
        val h = src.height * scale * k
        val left = o / 2f + offX * k - w / 2f
        val top = o / 2f + offY * k - h / 2f
        val square = Bitmap.createBitmap(o, o, Bitmap.Config.ARGB_8888)
        Canvas(square).drawBitmap(src, null, RectF(left, top, left + w, top + h), Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
        val round = Bitmap.createBitmap(o, o, Bitmap.Config.ARGB_8888)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { shader = BitmapShader(square, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) }
        Canvas(round).drawCircle(o / 2f, o / 2f, o / 2f, paint)
        square.recycle()
        return round
    }

    /** The round picture filling the viewport, centred (folder import: adjust it later in settings). */
    private fun renderCentered(src: Bitmap): Bitmap {
        val v = OUT_PX.toFloat()
        return renderRound(src, v, v / minOf(src.width, src.height), 0f, 0f)
    }

    /** Saves [slot]: the round picture and the original it was cut from. False when it couldn't be written. */
    suspend fun save(slot: Slot, source: Bitmap, round: Bitmap): Boolean = withContext(Dispatchers.IO) {
        val ok = try {
            dir?.mkdirs()
            val src = sourceFile(slot) ?: return@withContext false
            val png = roundFile(slot) ?: return@withContext false
            writeAtomically(src) { source.compress(Bitmap.CompressFormat.JPEG, 90, it) }
            writeAtomically(png) { round.compress(Bitmap.CompressFormat.PNG, 100, it) }
        } catch (_: Throwable) {
            false
        }
        if (ok) _version.update { it + 1 }
        ok
    }

    private inline fun writeAtomically(target: File, write: (java.io.OutputStream) -> Boolean): Boolean {
        val tmp = File(target.parentFile, target.name + ".tmp")
        val ok = tmp.outputStream().use { write(it) }
        if (!ok) { tmp.delete(); return false }
        if (!tmp.renameTo(target)) {
            target.delete()
            if (!tmp.renameTo(target)) { tmp.delete(); return false }
        }
        return true
    }

    suspend fun remove(slot: Slot) = withContext(Dispatchers.IO) {
        try {
            roundFile(slot)?.delete()
            sourceFile(slot)?.delete()
        } catch (_: Throwable) {
        }
        _version.update { it + 1 }
    }

    /**
     * Imports a folder the user picked: files named like a state ("idle.png", "Thinking.jpg"…, any picture type) are
     * cut round (centred) and saved; other files are ignored. Returns how many pictures were saved.
     */
    suspend fun importFolder(context: Context, tree: Uri): Int = withContext(Dispatchers.IO) {
        var saved = 0
        try {
            val cr = context.applicationContext.contentResolver
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            val found = LinkedHashMap<Slot, Uri>()
            cr.query(
                children,
                arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE),
                null, null, null
            )?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0) ?: continue
                    val name = c.getString(1) ?: continue
                    val mime = c.getString(2).orEmpty()
                    if (!mime.startsWith("image/")) continue
                    val base = name.substringBeforeLast('.').trim().lowercase()
                    val slot = Slot.entries.firstOrNull { it.key == base } ?: continue
                    if (slot !in found) found[slot] = DocumentsContract.buildDocumentUriUsingTree(tree, id)
                }
            }
            for ((slot, uri) in found) {
                val src = decodeSource(context, uri) ?: continue
                try {
                    val round = renderCentered(src)
                    if (save(slot, src, round)) saved++
                    round.recycle()
                } catch (_: Throwable) {
                }
                src.recycle()
            }
        } catch (_: Throwable) {
        }
        saved
    }
}
