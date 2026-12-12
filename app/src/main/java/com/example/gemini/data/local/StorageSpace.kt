package com.example.gemini.data.local

import android.os.Environment
import android.os.StatFs
import android.system.ErrnoException
import android.system.OsConstants
import java.io.File

/**
 * Checks free storage before large local installs/updates (so a nearly full device gets an actionable
 * shortage message instead of a corrupt half-install) and turns write-time ENOSPC errors into readable text.
 */
object StorageSpace {
    /** Headroom kept free after an install for apt/npm caches, temp files, and app stability. */
    const val MARGIN_BYTES = 200L * 1024 * 1024

    /** Free bytes on [dir]'s partition (`/data` fallback when [dir] isn't directly readable); -1 if unknown. */
    fun freeBytes(dir: File): Long =
        runCatching { StatFs(dir.absolutePath).availableBytes }
            .recoverCatching { StatFs(Environment.getDataDirectory().absolutePath).availableBytes }
            .getOrDefault(-1L)

    /**
     * Returns null when [needed] bytes fit on [dir]'s partition (or free space cannot be determined),
     * otherwise a clear message naming what needed space, how much is needed/free, and how much more to free.
     * [reclaimable]: bytes the install deletes before writing (an existing install it replaces).
     */
    fun shortage(dir: File, needed: Long, what: String, reclaimable: Long = 0L): String? {
        val free = freeBytes(dir)
        if (free < 0 || free + reclaimable >= needed) return null
        val have = free + reclaimable
        val missing = (needed - have).coerceAtLeast(1L)
        return "Not enough storage for $what: needs ${format(needed)}, ${format(have)} free — free up about ${format(missing)} and try again."
    }

    /** True when [e] or one of its causes failed because storage ran out (`ENOSPC`). */
    fun isOutOfSpace(e: Throwable?): Boolean = generateSequence(e) { it.cause }.take(8).any {
        (it is ErrnoException && it.errno == OsConstants.ENOSPC) || isOutOfSpaceLine(it.message)
    }

    /** True for a tool/log line reporting out-of-space (`ENOSPC` / `No space left` / `apt` shortage). */
    fun isOutOfSpaceLine(line: String?): Boolean = line != null && (
        line.contains("ENOSPC") ||
            line.contains("No space left on device", ignoreCase = true) ||
            line.contains("You don't have enough free space", ignoreCase = true)
        )

    /** User-facing out-of-space message ([what] null for generic script/install tasks). */
    fun outOfSpaceMessage(what: String? = null): String =
        if (what.isNullOrBlank()) {
            "The phone ran out of storage space. Free up space and try again."
        } else {
            "The phone ran out of storage space while installing $what. Free up space and try again."
        }

    /** Parses an install step's size label (e.g. `"~150 MB"`, `"1.5 GB"`) into bytes; 0 if unparseable. */
    fun parseSize(label: String): Long {
        val m = Regex("([0-9]+(?:[.][0-9]+)?) *(KB|MB|GB)", RegexOption.IGNORE_CASE).find(label) ?: return 0L
        val unit = when (m.groupValues[2].uppercase()) {
            "GB" -> 1024.0 * 1024 * 1024
            "MB" -> 1024.0 * 1024
            else -> 1024.0
        }
        return (m.groupValues[1].toDouble() * unit).toLong()
    }

    fun format(bytes: Long): String = LocalEnvironmentManager.formatFileSize(bytes)
}
