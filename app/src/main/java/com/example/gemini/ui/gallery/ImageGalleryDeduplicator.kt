package com.example.gemini.ui.gallery

import java.util.Locale

/**
 * Pure-Kotlin URI/path normalizer and duplicate filter for Aura's Images gallery.
 * Excludes user camera/uploaded attachments and collapses duplicate path/base64 references.
 */
object ImageGalleryDeduplicator {

    private val IMAGE_EXT_REGEX = Regex(""".*\.(png|jpe?g|webp|gif)(?:\?.*)?$""", RegexOption.IGNORE_CASE)

    private val FRAME_FILE_REGEX = Regex(
        """^(f_\d{2,}|frame[_\-]?\d+|keyframe[_\-]?\d+|sheet[_\-]?\d+|contact[_\-]?sheet.*|test[_\-]?frame.*|crop[_\-]?\d+|camera_.*|thumb_.*|favicon.*)$""",
        RegexOption.IGNORE_CASE
    )

    fun isExcludedSource(rawUri: String): Boolean {
        val clean = rawUri.trim()
        if (clean.isBlank()) return true
        val lower = clean.lowercase(Locale.ROOT)
        if (lower.contains(".user_uploaded") ||
            lower.contains("/uploads/") ||
            lower.contains("/scratch/") ||
            lower.contains("/frames/") ||
            lower.contains("/video_frames/") ||
            lower.contains("/keyframes/") ||
            lower.contains("/.system_generated/") ||
            lower.contains("/.analyzer_tmp/") ||
            lower.contains("/tmp/") ||
            lower.contains("tempmediastorage") ||
            lower.contains("/favicon")
        ) {
            return true
        }
        val fileName = clean.removePrefix("file://").substringBefore('?').substringAfterLast('/').lowercase(Locale.ROOT)
        val stem = fileName.substringBeforeLast('.')
        return FRAME_FILE_REGEX.matches(stem)
    }

    fun isSupportedImageUri(rawUri: String): Boolean {
        val clean = rawUri.trim()
        if (clean.isBlank() || isExcludedSource(clean)) return false
        return clean.startsWith("data:image/", ignoreCase = true) ||
            ((clean.startsWith("file://") || clean.startsWith("/") || clean.startsWith("http://") || clean.startsWith("https://")) &&
                clean.substringBefore('#').matches(IMAGE_EXT_REGEX))
    }

    fun dedupeKey(rawUri: String, fileSizeBytes: Long = -1L): String {
        val trimmed = rawUri.trim()
        if (trimmed.startsWith("data:image/", ignoreCase = true)) {
            val payload = trimmed.substringAfter("base64,", trimmed)
            val prefix = payload.take(64)
            val suffix = payload.takeLast(64)
            return "data:${payload.length}:$prefix:$suffix"
        }
        val stripped = trimmed.removePrefix("file://").substringBefore('?').substringBefore('#')
        val name = stripped.substringAfterLast('/').lowercase(Locale.ROOT)
        return if (fileSizeBytes > 0L && name.isNotBlank()) {
            "file:$name:$fileSizeBytes"
        } else {
            "path:${stripped.lowercase(Locale.ROOT)}"
        }
    }

    fun cleanTitle(rawTitle: String, uri: String): String {
        val t = rawTitle.trim()
        val isNoisy = t.isBlank() ||
            t.startsWith("python", ignoreCase = true) ||
            t.startsWith("ls ", ignoreCase = true) ||
            t.startsWith("Message from", ignoreCase = true) ||
            t.equals("caption", ignoreCase = true) ||
            t.startsWith("/") ||
            t.startsWith("data:image/", ignoreCase = true)
        if (!isNoisy) return t

        if (uri.startsWith("data:image/", ignoreCase = true)) return "Generated Image"
        val baseName = uri.removePrefix("file://").substringBefore('?').substringAfterLast('/')
        val stem = baseName.substringBeforeLast('.')
            .removePrefix("aura_")
            .replace(Regex("""_\d{10,}$"""), "")
            .replace('_', ' ')
            .replace('-', ' ')
            .trim()
        return stem.ifBlank { "Generated Image" }
            .replaceFirstChar { it.uppercase(Locale.ROOT) }
    }
}
