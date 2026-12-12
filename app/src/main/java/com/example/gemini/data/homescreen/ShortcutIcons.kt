package com.example.gemini.data.homescreen

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import androidx.core.graphics.drawable.IconCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.security.MessageDigest

/**
 * Icons the user chose for home-screen shortcuts (in the icon dialog every "Add to home screen" opens): one PNG per
 * shortcut id, an adaptive icon (the launcher cuts it to its own shape). Everything that builds a shortcut asks [icon]
 * first, so a chat's rename and the app icon's menu (same id) keep the user's icon.
 */
object ShortcutIcons {
    /** An adaptive icon is 108 dp; launchers show about its middle 72 dp (2/3). */
    const val SIZE_PX = 432
    private const val VISIBLE = 2f / 3f

    private fun dir(context: Context) = File(context.applicationContext.filesDir, "home_screen/shortcut_icons")

    private fun file(context: Context, id: String): File {
        val hex = MessageDigest.getInstance("SHA-256").digest(id.toByteArray()).joinToString("") { "%02x".format(it) }
        return File(dir(context), hex.take(40) + ".png")
    }

    /** The picture saved for shortcut [id] (null: none, it uses its own icon). */
    fun bitmap(context: Context, id: String): Bitmap? = runCatching {
        val f = file(context, id)
        if (f.isFile) BitmapFactory.decodeFile(f.absolutePath) else null
    }.getOrNull()

    /** The user's icon for shortcut [id], or null (then the shortcut's default). */
    fun icon(context: Context, id: String): IconCompat? = bitmap(context, id)?.let { IconCompat.createWithAdaptiveBitmap(it) }

    fun save(context: Context, id: String, bmp: Bitmap): Boolean = runCatching {
        val f = file(context, id)
        f.parentFile?.mkdirs()
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        tmp.renameTo(f)
    }.getOrDefault(false)

    /** Back to the shortcut's own icon. */
    fun clear(context: Context, id: String) {
        runCatching { file(context, id).delete() }
    }

    /**
     * A cropped picture as an adaptive icon. The crop screen shows a square of [viewport] px with the picture drawn at
     * [scale] and its centre moved by ([offX], [offY]); that square becomes the part the launcher shows, the rest of
     * the icon (cut away by most launchers) gets more of the picture around it, or black where it ends.
     */
    fun renderPicture(src: Bitmap, viewport: Float, scale: Float, offX: Float, offY: Float): Bitmap {
        val o = SIZE_PX.toFloat()
        val k = o * VISIBLE / viewport
        val w = src.width * scale * k
        val h = src.height * scale * k
        val left = o / 2f + offX * k - w / 2f
        val top = o / 2f + offY * k - h / 2f
        val out = Bitmap.createBitmap(SIZE_PX, SIZE_PX, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        c.drawColor(Color.BLACK)
        c.drawBitmap(src, null, RectF(left, top, left + w, top + h), Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
        return out
    }
}

/**
 * "Add to home screen" anywhere in the app asks here; the icon dialog (ShortcutIconHost, in MainActivity and in the
 * mini app screen) shows the request in the Activity that asked, saves the chosen icon under [Request.id] and then
 * runs [Request.pin].
 */
object ShortcutIconPicker {
    class Request(
        /** The shortcut's id: its custom icon is kept under it. */
        val id: String,
        /** The shortcut's name, shown in the dialog. */
        val label: String,
        /** The shortcut's own icon (for the preview of "Default"). */
        val defaultIcon: suspend (Context) -> IconCompat?,
        /** Builds the shortcut (which picks up the saved icon) and asks the launcher to place it. Runs on the main thread. */
        val pin: suspend (Context) -> Unit
    ) {
        /** The Activity that asked (its identity hash; 0 = none: MainActivity shows it). */
        var owner: Int = 0
            internal set
    }

    private val _request = MutableStateFlow<Request?>(null)
    val request: StateFlow<Request?> = _request.asStateFlow()

    fun ask(context: Context, r: Request) {
        r.owner = activityOf(context)?.let { System.identityHashCode(it) } ?: 0
        _request.value = r
    }

    fun activityOf(context: Context): android.app.Activity? {
        var c: Context? = context
        while (c is android.content.ContextWrapper) {
            if (c is android.app.Activity) return c
            c = c.baseContext
        }
        return null
    }

    fun done(r: Request) {
        _request.compareAndSet(r, null)
    }
}
