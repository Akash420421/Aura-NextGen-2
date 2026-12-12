package com.example.gemini.data.teams.growth

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** The pure text parts of growth (docs/teams/05-growth.md): no Android, no database, unit-tested. */
object GrowthText {

    private val correctionStart = Regex(
        "^(no\\b|nope\\b|nah\\b|wrong\\b|incorrect\\b|that'?s (not|wrong|incorrect)\\b|this is (not|wrong)\\b|it'?s (not|wrong)\\b|" +
            "not (what|right|quite|correct|like)\\b|instead\\b|don'?t\\b|do not\\b|stop\\b|you (forgot|missed|broke|ignored)\\b|why did you\\b)"
    )
    private val notCorrection = Regex("^(no (problem|worries|thanks|thank you)|don'?t (forget|worry))\\b")

    /** Does a message to a member start like a correction ("no", "wrong", "instead", "don't" …)? A cheap check: the member judges. */
    fun isCorrection(text: String): Boolean {
        val t = text.trim().lowercase().trimStart { !it.isLetter() }.replace('’', '\'')
        if (t.isEmpty() || notCorrection.containsMatchIn(t)) return false
        return correctionStart.containsMatchIn(t)
    }

    /** "If one of these is a lasting lesson…": the hidden block a member's next turn gets ([items] already worded). */
    fun feedbackBlock(items: List<String>): String? {
        if (items.isEmpty()) return null
        return buildString {
            appendLine("Feedback since your last turn:")
            items.forEach { appendLine("- $it") }
            append("If one of these is a lasting lesson (how you should work from now on), save it in one short line with team_note " +
                "about=\"lesson\"; about a colleague or the user: about=\"<name>\" / about=\"you\". Don't save one-off details, and don't " +
                "mention this note to anyone.")
        }
    }

    /** "worked together 7× · last 3 Dec · your reviews of them: 5 pass, 1 issues" (null: nothing to say). */
    fun statsLine(together: Int, lastAt: Long?, myPass: Int, myIssues: Int, theirPass: Int, theirIssues: Int): String? {
        val parts = ArrayList<String>()
        if (together > 0) {
            parts += "worked together $together×"
            lastAt?.let { parts += "last " + SimpleDateFormat("d MMM", Locale.US).format(Date(it)) }
        }
        if (myPass + myIssues > 0) parts += "your reviews of them: $myPass pass, $myIssues issues"
        if (theirPass + theirIssues > 0) parts += "their reviews of you: $theirPass pass, $theirIssues issues"
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }

    // ------------------------------------------------------------------ line edits (team_note, Undo)

    fun appendLine(cur: String, line: String) = (if (cur.isBlank()) "" else cur.trimEnd() + "\n") + line + "\n"

    /** Adds [line] under `## name` (made when missing). */
    fun addUnder(cur: String, name: String, line: String): String {
        val lines = cur.lines().toMutableList()
        val head = lines.indexOfFirst { it.trim().equals("## $name", true) }
        if (head < 0) return (if (cur.isBlank()) "" else cur.trimEnd() + "\n\n") + "## $name\n$line\n"
        var end = head + 1
        while (end < lines.size && !lines[end].trim().startsWith("## ")) end++
        while (end > head + 1 && lines[end - 1].isBlank()) end--
        lines.add(end, line)
        return lines.joinToString("\n").trimEnd() + "\n"
    }

    /** The lines of [cur] (inside `## section` when given) that contain [words], case-insensitive. */
    fun matching(cur: String, words: String, section: String? = null): List<String> {
        val w = words.trim().lowercase()
        if (w.isEmpty()) return emptyList()
        return linesOf(cur, section).filter { it.isNotBlank() && !it.trim().startsWith("#") && it.lowercase().contains(w) }
    }

    /** [cur] without the first line equal to [line] (inside `## section` when given); null when it isn't there. */
    fun removeLine(cur: String, line: String, section: String? = null): String? {
        val lines = cur.lines().toMutableList()
        var from = 0
        var to = lines.size
        if (section != null) {
            val head = lines.indexOfFirst { it.trim().equals("## $section", true) }
            if (head < 0) return null
            from = head + 1
            to = (from until lines.size).firstOrNull { lines[it].trim().startsWith("## ") } ?: lines.size
        }
        val i = (from until to).firstOrNull { lines[it].trim() == line.trim() } ?: return null
        lines.removeAt(i)
        // a person's section with no lines left goes too
        if (section != null) {
            val head = lines.indexOfFirst { it.trim().equals("## $section", true) }
            val end = (head + 1 until lines.size).firstOrNull { lines[it].trim().startsWith("## ") } ?: lines.size
            if (head >= 0 && (head + 1 until end).all { lines[it].isBlank() }) repeat(end - head) { lines.removeAt(head) }
        }
        val out = lines.joinToString("\n").trim()
        return if (out.isEmpty()) "" else out + "\n"
    }

    /** Undo of a reset: the old file, plus lines written since that the old file doesn't have. */
    fun mergeBack(before: String, now: String): String {
        val have = before.lines().map { it.trim() }.toSet()
        val extra = now.lines().filter { it.isNotBlank() && it.trim() !in have && !it.trim().startsWith("## ") }
        return if (extra.isEmpty()) before else appendLine(before, extra.joinToString("\n"))
    }

    fun lineCount(text: String) = text.lines().count { it.isNotBlank() && !it.trim().startsWith("#") }

    /** Lines of one `## section` (or the whole text). */
    fun linesOf(cur: String, section: String?): List<String> {
        val lines = cur.lines()
        if (section == null) return lines
        val head = lines.indexOfFirst { it.trim().equals("## $section", true) }
        if (head < 0) return emptyList()
        val end = (head + 1 until lines.size).firstOrNull { lines[it].trim().startsWith("## ") } ?: lines.size
        return lines.subList(head + 1, end)
    }

    fun clip(s: String, max: Int): String {
        val t = s.trim().replace(Regex("\\s+"), " ")
        return if (t.length <= max) t else t.take(max - 1).trimEnd() + "…"
    }
}
