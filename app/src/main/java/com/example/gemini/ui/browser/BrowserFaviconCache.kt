package com.example.gemini.ui.browser

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Downloads and caches authentic website favicons locally in `filesDir/browser_favicons/`
 * so custom start-page shortcuts show crisp real icons offline and persist across restarts.
 */
object BrowserFaviconCache {
    private const val DIR_NAME = "browser_favicons"

    fun hostOf(rawUrl: String): String {
        val formatted = if (rawUrl.startsWith("http://", true) || rawUrl.startsWith("https://", true)) {
            rawUrl
        } else {
            "https://$rawUrl"
        }
        return runCatching {
            Uri.parse(formatted).host?.lowercase()?.removePrefix("www.").orEmpty()
        }.getOrDefault("")
    }

    fun cacheFileFor(context: Context, url: String): File {
        val host = hostOf(url).ifBlank { url.lowercase().trim() }
        val hash = MessageDigest.getInstance("SHA-256")
            .digest(host.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(24)
        val dir = File(context.applicationContext.filesDir, DIR_NAME)
        if (!dir.exists()) dir.mkdirs()
        return File(dir, "$hash.png")
    }

    fun existingLocalPath(context: Context, url: String): String? {
        val f = runCatching { cacheFileFor(context, url) }.getOrNull() ?: return null
        return if (f.exists() && f.length() > 64L) f.absolutePath else null
    }

    fun loadBitmap(path: String?): Bitmap? {
        if (path.isNullOrBlank()) return null
        return runCatching {
            val f = File(path)
            if (f.exists() && f.length() > 64L) BitmapFactory.decodeFile(f.absolutePath) else null
        }.getOrNull()
    }

    suspend fun fetchAndCache(context: Context, rawUrl: String): String? = withContext(Dispatchers.IO) {
        val host = hostOf(rawUrl)
        if (host.isBlank() || host == "localhost" || host.startsWith("127.")) return@withContext null
        val target = cacheFileFor(context, rawUrl)
        if (target.exists() && target.length() > 64L) return@withContext target.absolutePath

        val candidates = listOf(
            "https://www.google.com/s2/favicons?sz=128&domain=${Uri.encode(host)}",
            "https://icons.duckduckgo.com/ip3/${Uri.encode(host)}.ico",
            "https://$host/favicon.ico"
        )
        for (iconUrl in candidates) {
            val ok = runCatching {
                val conn = (URL(iconUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 6000
                    readTimeout = 6000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "Mozilla/5.0")
                }
                try {
                    if (conn.responseCode in 200..299) {
                        val bytes = conn.inputStream.use { it.readBytes() }
                        if (bytes.size > 64) {
                            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                            if (bmp != null && bmp.width >= 8 && bmp.height >= 8) {
                                target.outputStream().use { out ->
                                    bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                                }
                                bmp.recycle()
                                return@runCatching true
                            }
                        }
                    }
                    false
                } finally {
                    conn.disconnect()
                }
            }.getOrDefault(false)
            if (ok) return@withContext target.absolutePath
        }
        null
    }
}
