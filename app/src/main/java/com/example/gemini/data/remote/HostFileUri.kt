package com.example.gemini.data.remote

/**
 * Project folders as `file:` links for the AGY hub, and back. A bridge on Windows (the VS Code extension's) reports
 * folders as `c:\Projects\My App`; putting `file://` in front of that gives `file://c:\Projects\My App`, which the hub
 * reads as host `c` with port `:\Projects…` and refuses ("invalid port … after host"). A Windows folder becomes
 * `file:///c:/Projects/My%20App`, the link VS Code's `pathToFileURL` makes for it, so a chat started on the phone and
 * one started in VS Code name the folder the same way. Unix paths stay as they always were (`file:///home/me/x`).
 *
 * The other way: cutting `file://` off a Windows link gives `/c:/Projects/My%20App`, which is no Windows path (the
 * bridge reads it as relative) and shows `My%20App` as the name. [toPath] gives `c:/Projects/My App`.
 */
object HostFileUri {
    private const val HEX = "0123456789ABCDEF"

    /** Kept as they are in a folder name (what Node's `pathToFileURL` keeps); everything else is `%XX`. */
    private const val KEEP = "-._!$&'()*+,;=@:"

    /** A folder path (or a link, kept as it is) → the `file:` link to send to the hub. Blank stays blank. */
    fun of(pathOrUri: String): String {
        if (pathOrUri.isBlank()) return pathOrUri
        if (pathOrUri.startsWith("http://") || pathOrUri.startsWith("https://")) return pathOrUri
        if (pathOrUri.startsWith("file://")) {
            // `file://c:\x`: a Windows path that got `file://` put in front of it
            val rest = pathOrUri.removePrefix("file://")
            return if (isDrivePath(rest)) windowsUri(rest) else pathOrUri
        }
        return if (isDrivePath(pathOrUri)) windowsUri(pathOrUri) else "file://$pathOrUri"
    }

    /**
     * A `file:` link (or a path) → the path on the machine it is on, `%20` and the like decoded. A Windows one comes
     * out as `c:/Projects/My App`: forward slashes, as the rest of the app splits paths on `/` (the bridge on Windows
     * takes them). A plain Unix path is returned as it is.
     */
    fun toPath(pathOrUri: String): String {
        if (pathOrUri.startsWith("file://")) {
            val rest = pathOrUri.removePrefix("file://")
            // `file://c:\x` was never encoded: only the separators change
            if (isDrivePath(rest)) return rest.replace('\\', '/')
            val path = decode(rest)
            return if (isWindowsPath(path)) windowsPath(path) else path
        }
        return if (isWindowsPath(pathOrUri)) windowsPath(pathOrUri) else pathOrUri
    }

    /** The folder's own name (its last part) of a path or link, for either separator, decoded; blank for `/`. */
    fun name(pathOrUri: String): String =
        toPath(pathOrUri).split('/', '\\').lastOrNull { it.isNotEmpty() } ?: ""

    /** Whether two paths or links are the same folder (`c:\X`, `C:/x/` and `file:///c:/x` are; Unix keeps case). */
    fun sameFolder(a: String, b: String): Boolean = folderKey(a) == folderKey(b)

    /** One spelling per folder, to compare or dedupe with: Windows drive paths ignore case and the separator. */
    fun folderKey(pathOrUri: String): String {
        val p = toPath(pathOrUri)
        return if (isDrivePath(p)) p.replace('\\', '/').trimEnd('/').lowercase() else p.trimEnd('/')
    }

    /** `c:\x`, `c:/x`, or `/c:/x` (a Windows link with `file://` cut off). */
    fun isWindowsPath(s: String): Boolean = isDrivePath(s) || (s.startsWith("/") && isDrivePath(s.substring(1)))

    /** `c:`, `c:\…` or `c:/…`. */
    private fun isDrivePath(s: String): Boolean =
        s.length >= 2 && s[1] == ':' && (s[0] in 'a'..'z' || s[0] in 'A'..'Z') && (s.length == 2 || s[2] == '\\' || s[2] == '/')

    /** `/c:/x` or `c:\x` → `c:/x`. */
    private fun windowsPath(s: String): String = (if (isDrivePath(s)) s else s.substring(1)).replace('\\', '/')

    private fun windowsUri(path: String): String {
        val parts = path.replace('\\', '/').split('/')
        // parts[0] is the drive (`c:`, kept as the bridge wrote it); the rest are folder names
        return "file:///" + parts[0] + "/" + parts.drop(1).joinToString("/") { encode(it) }
    }

    private fun encode(segment: String): String {
        val sb = StringBuilder()
        for (b in segment.toByteArray(Charsets.UTF_8)) {
            val c = b.toInt() and 0xFF
            val ch = c.toChar()
            if (c < 0x80 && (ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch in KEEP)) sb.append(ch)
            else sb.append('%').append(HEX[c shr 4]).append(HEX[c and 15])
        }
        return sb.toString()
    }

    /** `%XX` → the byte (UTF-8 put back together); a `%` not followed by two hex digits stays as it is. */
    private fun decode(s: String): String {
        if ('%' !in s) return s
        val out = java.io.ByteArrayOutputStream(s.length)
        var i = 0
        while (i < s.length) {
            val hi = if (s[i] == '%' && i + 2 < s.length) Character.digit(s[i + 1], 16) else -1
            val lo = if (hi >= 0) Character.digit(s[i + 2], 16) else -1
            if (hi >= 0 && lo >= 0) {
                out.write(hi * 16 + lo)
                i += 3
            } else {
                // copy one character (a surrogate pair as one) as UTF-8
                val end = if (Character.isHighSurrogate(s[i]) && i + 1 < s.length) i + 2 else i + 1
                out.write(s.substring(i, end).toByteArray(Charsets.UTF_8))
                i = end
            }
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }
}
