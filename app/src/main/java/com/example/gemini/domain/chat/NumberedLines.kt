package com.example.gemini.domain.chat

/**
 * A file read as agents return it, with a number before each line ("   12→text", "12\ttext", "12: text"): the text
 * without the numbers and the number of its first line, so a card can draw the numbers as a gutter.
 */
object NumberedLines {
    /** One line, exactly as [strip] reads it (used for the rare line the scan below leaves to it). */
    private val LINE = Regex("^\\s*(\\d+)(?:→|\\t|\\| ?|:(?: |$))(.*)$")

    /**
     * Null when [text] is not numbered lines counting up by one.
     *
     * Runs for every file read of a chat when it opens (hundreds of reads, tens of thousands of lines), so lines are
     * scanned by hand instead of with [LINE]: same result, no regex match and no strings per line. A line holding a
     * character that ends a line for a regex (`\r` inside it, U+0085, U+2028, U+2029) goes to [LINE] as before.
     */
    fun strip(text: String): Pair<Int, String>? {
        var end = text.length
        while (end > 0 && text[end - 1] == '\n') end--
        val firstEnd = text.indexOf('\n').let { if (it < 0 || it > end) end else it }
        if (text.substring(0, firstEnd).isBlank()) return null
        var first = -1
        var expected = -1
        val out = StringBuilder(end)
        var start = 0
        while (true) {
            val nl = text.indexOf('\n', start).let { if (it < 0 || it > end) end else it }
            var lineEnd = nl
            while (lineEnd > start && text[lineEnd - 1] == '\r') lineEnd--
            val n = scanLine(text, start, lineEnd, out) ?: return null
            if (first < 0) { first = n; expected = n }
            if (n != expected) return null
            expected++
            if (nl >= end) break
            out.append('\n')
            start = nl + 1
        }
        return first to out.toString()
    }

    /**
     * Reads the line text[from, to) (its trailing `\r` already cut): appends what follows the number to [out] and
     * returns the number, or null when the line is not a numbered one.
     */
    private fun scanLine(text: String, from: Int, to: Int, out: StringBuilder): Int? {
        var i = from
        while (i < to && isRegexSpace(text[i])) i++
        val digits = i
        var n = 0L
        while (i < to && text[i] in '0'..'9') {
            n = n * 10 + (text[i] - '0')
            if (n > Int.MAX_VALUE) return null
            i++
        }
        if (i == digits || i >= to) return null
        val rest = when (text[i]) {
            '→', '\t' -> i + 1
            '|' -> if (i + 1 < to && text[i + 1] == ' ') i + 2 else i + 1
            ':' -> when {
                i + 1 == to -> to
                text[i + 1] == ' ' -> i + 2
                else -> return regexLine(text, from, to, out)
            }
            else -> return null
        }
        for (k in rest until to) if (isLineBreak(text[k])) return regexLine(text, from, to, out)
        out.append(text, rest, to)
        return n.toInt()
    }

    private fun regexLine(text: String, from: Int, to: Int, out: StringBuilder): Int? {
        val m = LINE.find(text.substring(from, to)) ?: return null
        val n = m.groupValues[1].toIntOrNull() ?: return null
        out.append(m.groupValues[2])
        return n
    }

    /** `\s` of a (non-Unicode) regex. */
    private fun isRegexSpace(c: Char) = c == ' ' || c == '\t' || c == '\n' || c == '\u000B' || c == '\u000C' || c == '\r'

    /** What `.` does not match and `$` may stop before. */
    private fun isLineBreak(c: Char) = c == '\r' || c == '\u0085' || c == ' ' || c == ' '

    /** " (lines 12-40)" for a card's command: the part of the file that was read. */
    fun range(first: Int, count: Int): String = if (count <= 0) "" else " (lines $first-${first + count - 1})"
}
