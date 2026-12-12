package com.example.gemini.ui.components

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle

/**
 * Colours for a file edit's diff in a tool card: added lines green, removed lines red, hunk headers ("@@ … @@") in
 * the accent colour, everything else as plain text.
 */
internal class DiffColors(
    val addedText: Color,
    val addedBg: Color,
    val removedText: Color,
    val removedBg: Color,
    val hunk: Color,
    /** The line-number gutter and folded stretches. */
    val gutter: Color = Color.Gray
)

/**
 * True when [text] reads as a unified diff, as the agents' edit cards carry it: a hunk header ("@@ -1,2 +1,3 @@"),
 * or a new file whose every line is "+…". Plain file contents or a result message ("Edited x.kt") are not.
 */
internal fun looksLikeUnifiedDiff(text: String): Boolean {
    if (text.isBlank()) return false
    var added = 0
    var other = 0
    for (line in text.lineSequence()) {
        if (line.startsWith("@@ ") && line.indexOf("@@", 3) > 0) return true
        if (line.isEmpty()) continue
        if (line.startsWith("+")) added++ else other++
    }
    if (added > 0 && other == 0) return true
    // a diff without hunk headers (Antigravity's): every line marked "+", "-" or " ", some of them changes
    var changed = 0
    for (line in text.lineSequence()) {
        if (line.isEmpty()) continue
        when (line[0]) {
            '+', '-' -> changed++
            ' ' -> {}
            else -> return false
        }
    }
    return changed > 0
}

/** The kind of each line of a diff, by its first character (see [looksLikeUnifiedDiff]). */
internal enum class DiffLineKind { ADDED, REMOVED, HUNK, OTHER, FOLD }

internal fun diffLineKind(line: String): DiffLineKind = when {
    line.startsWith("@@") -> DiffLineKind.HUNK
    // (the cards' diffs carry no "---" / "+++" file headers: a removed "-- comment" line stays red)
    line.startsWith("+") -> DiffLineKind.ADDED
    line.startsWith("-") -> DiffLineKind.REMOVED
    else -> DiffLineKind.OTHER
}

/** A full diff's file header line ("diff --git", "index …", "--- a/x", "+++ b/x"): not an added / removed line. */
internal fun isDiffFileHeader(line: String): Boolean =
    line.startsWith("diff --git ") || line.startsWith("index ") || line.startsWith("+++ ") || line.startsWith("--- ") ||
        line.startsWith("new file mode") || line.startsWith("deleted file mode")

/**
 * [text] (a diff) with each added / removed / hunk line coloured. [fileHeaders]: the text is a whole diff (a ```diff
 * block) whose file header lines stay plain (bold).
 */
internal fun highlightDiff(text: String, colors: DiffColors, fileHeaders: Boolean = false): AnnotatedString = buildAnnotatedString {
    text.split('\n').forEachIndexed { i, line ->
        if (i > 0) append('\n')
        if (fileHeaders && isDiffFileHeader(line)) {
            withStyle(SpanStyle(fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)) { append(line) }
            return@forEachIndexed
        }
        when (diffLineKind(line)) {
            DiffLineKind.ADDED -> withStyle(SpanStyle(color = colors.addedText, background = colors.addedBg)) { append(line) }
            DiffLineKind.REMOVED -> withStyle(SpanStyle(color = colors.removedText, background = colors.removedBg)) { append(line) }
            DiffLineKind.HUNK -> withStyle(SpanStyle(color = colors.hunk)) { append(line) }
            DiffLineKind.OTHER, DiffLineKind.FOLD -> append(line)
        }
    }
}

// ---------------------------------------------------------------- the edit card's diff view (GitHub style)

private val HUNK_HEADER = Regex("^@@ -(\\d+)(?:,\\d+)? \\+(\\d+)(?:,\\d+)? @@")

/**
 * A diff as the edit card draws it: [text] has one line per row, each starting with a [gutterLength]-character gutter
 * (old and new line numbers); [kinds] tells each row's colour (a [DiffLineKind.FOLD] row stands for unchanged lines
 * left out).
 */
internal class DiffView(val text: String, val kinds: List<DiffLineKind>, val gutterLength: Int)

/**
 * [diff] with line numbers (from its "@@ -a,b +c,d @@" headers; a diff without them, like Antigravity's whole-file
 * diffs, counts from line 1) and its long unchanged stretches folded to one "[foldLabel]" row, keeping [context]
 * lines around each change.
 */
internal fun diffView(diff: String, context: Int = 3, foldLabel: (Int) -> String): DiffView {
    class Row(val kind: DiffLineKind, val old: Int?, val new: Int?, val text: String, val isContext: Boolean = false)
    val lines = diff.split('\n').let { if (it.size > 1 && it.last().isEmpty()) it.dropLast(1) else it }
    val rows = ArrayList<Row>(lines.size)
    var old = 1
    var new = 1
    for (line in lines) {
        val h = HUNK_HEADER.find(line)
        when {
            h != null -> {
                old = h.groupValues[1].toInt()
                new = h.groupValues[2].toInt()
                rows += Row(DiffLineKind.HUNK, null, null, line)
            }
            line.startsWith("+") -> rows += Row(DiffLineKind.ADDED, null, new++, line)
            line.startsWith("-") -> rows += Row(DiffLineKind.REMOVED, old++, null, line)
            line.isEmpty() || line.startsWith(" ") -> rows += Row(DiffLineKind.OTHER, old++, new++, line, isContext = true)
            // a file name line ("▸ app.py"), "\ No newline at end of file"
            else -> rows += Row(DiffLineKind.OTHER, null, null, line)
        }
    }
    // unchanged lines further than [context] rows from any change are folded
    val changes = rows.indices.filter { rows[it].kind == DiffLineKind.ADDED || rows[it].kind == DiffLineKind.REMOVED }
    val keep = BooleanArray(rows.size) { !rows[it].isContext || changes.isEmpty() }
    for (c in changes) for (i in maxOf(0, c - context)..minOf(rows.lastIndex, c + context)) keep[i] = true
    val shown = ArrayList<Row>(rows.size)
    var i = 0
    while (i < rows.size) {
        if (keep[i]) { shown += rows[i]; i++; continue }
        var j = i
        while (j < rows.size && !keep[j]) j++
        if (j - i == 1) shown += rows[i] // one line: just show it
        else shown += Row(DiffLineKind.FOLD, null, null, foldLabel(j - i))
        i = j
    }
    val width = maxOf(1, shown.maxOfOrNull { maxOf(it.old ?: 0, it.new ?: 0) }?.toString()?.length ?: 1)
    fun num(n: Int?) = (n?.toString() ?: "").padStart(width)
    val text = StringBuilder()
    shown.forEachIndexed { k, r ->
        if (k > 0) text.append('\n')
        text.append(num(r.old)).append(' ').append(num(r.new)).append(" │ ").append(r.text)
    }
    return DiffView(text.toString(), shown.map { it.kind }, width * 2 + 4)
}

/** The rows of [view] (or the start of them, [shownText]: the card's preview) with their gutter and colours. */
internal fun highlightDiffView(shownText: String, view: DiffView, colors: DiffColors): AnnotatedString = buildAnnotatedString {
    shownText.split('\n').forEachIndexed { i, line ->
        if (i > 0) append('\n')
        val cut = minOf(view.gutterLength, line.length)
        withStyle(SpanStyle(color = colors.gutter)) { append(line, 0, cut) }
        val rest = line.substring(cut)
        when (view.kinds.getOrNull(i) ?: DiffLineKind.OTHER) {
            DiffLineKind.ADDED -> withStyle(SpanStyle(color = colors.addedText, background = colors.addedBg)) { append(rest) }
            DiffLineKind.REMOVED -> withStyle(SpanStyle(color = colors.removedText, background = colors.removedBg)) { append(rest) }
            DiffLineKind.HUNK -> withStyle(SpanStyle(color = colors.hunk)) { append(rest) }
            DiffLineKind.FOLD -> withStyle(SpanStyle(color = colors.gutter, fontStyle = androidx.compose.ui.text.font.FontStyle.Italic)) { append(rest) }
            DiffLineKind.OTHER -> append(rest)
        }
    }
}
