package com.example.gemini.ui.settings.search

import com.example.gemini.ui.settings.SettingsSection
import java.text.Normalizer

/**
 * In-memory Settings search index with accent/case folding and 1-typo tolerance.
 */
internal class SettingsIndexEntry(
    val id: String,
    val section: SettingsSection,
    /** Sub-page enum name for CLAUDE_PAGE / OPENCODE_PAGE / CODEX_PAGE, else null. */
    val page: String?,
    val title: String,
    val hint: String?,
    val keywords: String,
    /** Jarvis setting key whose live value search shows (or toggles for bools). */
    val jarvis: String?,
    val kind: Kind,
    val path: String,
) {
    enum class Kind { PAGE, SETTING, ITEM }
}

/** One search result: [ranges] are the matched parts of [SettingsIndexEntry.title] for highlighting. */
internal class SettingsHit(val entry: SettingsIndexEntry, val score: Int, val ranges: List<IntRange>)

internal class SettingsSearchIndex(entries: List<SettingsIndexEntry>) {
    private class Item(val e: SettingsIndexEntry) {
        val title = fold(e.title)
        val titleStarts = wordStarts(title)
        val keywords = fold(e.keywords)
        val keywordStarts = wordStarts(keywords)
        val path = fold(e.path)
        val pathStarts = wordStarts(path)
        val hint = e.hint?.let { fold(it) } ?: ""
        val hintStarts = wordStarts(hint)
        val words: List<String> = (splitWords(title) + splitWords(keywords)).filter { it.length >= 3 }
    }

    private val items = entries.map { Item(it) }
    val size: Int get() = items.size

    fun byId(id: String): SettingsIndexEntry? = items.firstOrNull { it.e.id == id }?.e

    /** Returns up to [limit] ranked results where every query word matches somewhere. */
    fun search(query: String, limit: Int = 80): List<SettingsHit> {
        val tokens = splitWords(fold(query))
        if (tokens.isEmpty()) return emptyList()
        val hits = ArrayList<SettingsHit>()
        for (it in items) {
            var total = 0
            var ranges: MutableList<IntRange>? = null
            var ok = true
            for (t in tokens) {
                val s = score(it, t)
                if (s == 0) { ok = false; break }
                total += s
                titleRange(it, t)?.let { r -> (ranges ?: ArrayList<IntRange>().also { l -> ranges = l }).add(r) }
            }
            if (!ok) continue
            if (it.e.kind == SettingsIndexEntry.Kind.PAGE) total += 6
            total -= (it.title.length / 12).coerceAtMost(5)
            hits += SettingsHit(it.e, total, ranges.orEmpty())
        }
        hits.sortWith(compareByDescending<SettingsHit> { it.score }.thenBy { it.entry.title.length })
        return if (hits.size > limit) hits.subList(0, limit) else hits
    }

    private fun score(it: Item, t: String): Int = when {
        it.title.startsWith(t) -> 120
        startsAWord(it.title, it.titleStarts, t) -> 100
        it.title.contains(t) -> 60
        startsAWord(it.keywords, it.keywordStarts, t) -> 55
        startsAWord(it.path, it.pathStarts, t) -> 35
        startsAWord(it.hint, it.hintStarts, t) -> 25
        it.keywords.contains(t) || it.path.contains(t) -> 20
        t.length >= 3 && it.hint.contains(t) -> 12
        t.length >= 4 && it.words.any { w -> oneTypo(t, w) } -> 8
        else -> 0
    }

    private fun titleRange(it: Item, t: String): IntRange? {
        for (s in it.titleStarts) if (it.title.startsWith(t, s)) return s until s + t.length
        val i = it.title.indexOf(t)
        return if (i >= 0) i until i + t.length else null
    }

    companion object {
        fun fold(s: String): String {
            val out = CharArray(s.length)
            for (i in s.indices) {
                val c = s[i]
                out[i] = if (c.code < 128) c.lowercaseChar() else foldCache.getOrPut(c) {
                    Normalizer.normalize(c.toString(), Normalizer.Form.NFD).firstOrNull()?.lowercaseChar() ?: c
                }
            }
            return String(out)
        }

        private val foldCache = java.util.concurrent.ConcurrentHashMap<Char, Char>()

        private fun isWordChar(c: Char) = c.isLetterOrDigit()

        fun splitWords(s: String): List<String> {
            val out = ArrayList<String>()
            var start = -1
            for (i in s.indices) {
                if (isWordChar(s[i])) {
                    if (start < 0) start = i
                } else if (start >= 0) {
                    out += s.substring(start, i)
                    start = -1
                }
            }
            if (start >= 0) out += s.substring(start)
            return out
        }

        fun wordStarts(s: String): IntArray {
            val out = ArrayList<Int>()
            for (i in s.indices) if (isWordChar(s[i]) && (i == 0 || !isWordChar(s[i - 1]))) out += i
            return out.toIntArray()
        }

        private fun startsAWord(s: String, starts: IntArray, t: String): Boolean {
            for (i in starts) if (s.startsWith(t, i)) return true
            return false
        }

        /** [t] matches [w]'s start (or all of [w]) with at most 1 typo (replace, drop, insert, swap). */
        fun oneTypo(t: String, w: String): Boolean {
            for (len in intArrayOf(t.length, t.length - 1, t.length + 1)) {
                if (len < 3 || len > w.length) continue
                if (within1(t, w, len)) return true
            }
            return false
        }

        private fun within1(a: String, w: String, bLen: Int): Boolean {
            var i = 0
            var j = 0
            var edits = 0
            while (i < a.length && j < bLen) {
                if (a[i] == w[j]) { i++; j++; continue }
                if (++edits > 1) return false
                when {
                    i + 1 < a.length && j + 1 < bLen && a[i] == w[j + 1] && a[i + 1] == w[j] -> { i += 2; j += 2 }
                    a.length > bLen -> i++
                    a.length < bLen -> j++
                    else -> { i++; j++ }
                }
            }
            return edits + (a.length - i) + (bLen - j) <= 1
        }
    }
}
