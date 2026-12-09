package com.example.gemini.data.remote

/**
 * Pure Kotlin tag wrapping, collapsing, orphan-handover cleanup, and title sanitization
 * shared between [PromptExpansion] runtime code and JVM unit tests.
 */
object PromptExpansionCodec {
    const val TAG = "aura-expansion"
    const val LEGACY_TAG = "antigem-expansion"
    const val ZWJ = "\u2060"

    private val ATTACHED_FILES = Regex("<attached-files>[\\s\\S]*?</attached-files>")
    private val STRAY_TAGS = Regex("<\\u2060?/?(?:$TAG|$LEGACY_TAG)\\u2060?(?:\\s+command=\"[^\"]*\")?\\s*>")
    private val ORPHAN_HANDOVER_COMPLETE = Regex(
        "\\[Seamless Agent Tier Handover from '[^\\n]*\\]:[\\s\\S]*?Continue helping the user seamlessly with full context from above\\.?"
    )
    private val ORPHAN_HANDOVER_LINE = Regex("\\[Seamless Agent Tier Handover from '[^\\n]*\\]:[^\\n]*(?:\\n|$)")

    private fun nextTagOpen(text: String, pos: Int): Pair<Int, Int>? {
        val prefixes = listOf("<$TAG command=\"", "<$LEGACY_TAG command=\"")
        var bestIdx = -1
        var bestLen = 0
        for (p in prefixes) {
            val idx = text.indexOf(p, pos)
            if (idx >= 0 && (bestIdx < 0 || idx < bestIdx)) {
                bestIdx = idx
                bestLen = p.length
            }
        }
        return if (bestIdx >= 0) bestIdx to bestLen else null
    }

    private fun nextTagClose(text: String, pos: Int): Pair<Int, Int>? {
        val suffixes = listOf("</$TAG>", "</$LEGACY_TAG>")
        var bestIdx = -1
        var bestLen = 0
        for (s in suffixes) {
            val idx = text.indexOf(s, pos)
            if (idx >= 0 && (bestIdx < 0 || idx < bestIdx)) {
                bestIdx = idx
                bestLen = s.length
            }
        }
        return if (bestIdx >= 0) bestIdx to bestLen else null
    }

    fun collapse(text: String): String {
        val hasTag = text.contains("<$TAG") || text.contains("</$TAG") ||
            text.contains("<$LEGACY_TAG") || text.contains("</$LEGACY_TAG") ||
            text.contains("<$ZWJ$TAG") || text.contains("</$ZWJ$TAG") ||
            text.contains("<$ZWJ$LEGACY_TAG") || text.contains("</$ZWJ$LEGACY_TAG")
        val hasHandoverLeak = text.contains("[Seamless Agent Tier Handover") &&
            (text.contains("</$TAG") || text.contains("</$LEGACY_TAG"))
        if (!hasTag && !hasHandoverLeak) return text

        val out = StringBuilder(text.length)
        var pos = 0
        var depth = 0
        var outerCommand = ""
        var hadOrphanArtifact = false

        while (pos < text.length) {
            val openMatch = nextTagOpen(text, pos)
            val closeMatch = nextTagClose(text, pos)
            val nextOpen = openMatch?.first ?: -1
            val nextClose = closeMatch?.first ?: -1

            when {
                nextOpen >= 0 && (nextClose < 0 || nextOpen < nextClose) -> {
                    val attrStart = nextOpen + openMatch!!.second
                    val attrEnd = text.indexOf("\">", attrStart)
                    if (attrEnd < 0) {
                        if (depth == 0) out.append(text, pos, nextOpen)
                        hadOrphanArtifact = true
                        pos = text.length
                        break
                    }
                    if (depth == 0) {
                        out.append(text, pos, nextOpen)
                        outerCommand = unescape(text.substring(attrStart, attrEnd))
                    }
                    depth++
                    pos = attrEnd + 2
                }
                nextClose >= 0 -> {
                    if (depth > 0) {
                        depth--
                        if (depth == 0) {
                            out.append(outerCommand)
                            outerCommand = ""
                        }
                    } else {
                        out.append(text, pos, nextClose)
                        val handoverIdx = out.lastIndexOf("[Seamless Agent Tier Handover from '")
                        if (handoverIdx >= 0) {
                            // Orphan closing tag after an unclosed handover header: drop only the leaked handover segment before closing expansion tag.
                            out.setLength(handoverIdx)
                        }
                        hadOrphanArtifact = true
                    }
                    pos = nextClose + closeMatch!!.second
                }
                else -> {
                    if (depth == 0) {
                        out.append(text, pos, text.length)
                    } else {
                        out.append(outerCommand)
                        hadOrphanArtifact = true
                    }
                    pos = text.length
                }
            }
        }

        var collapsed = out.toString()
        if (collapsed.contains("<$TAG") || collapsed.contains("</$TAG") ||
            collapsed.contains("<$LEGACY_TAG") || collapsed.contains("</$LEGACY_TAG") ||
            collapsed.contains("<$ZWJ") || collapsed.contains("</$ZWJ")
        ) {
            collapsed = collapsed.replace(STRAY_TAGS, "")
            hadOrphanArtifact = true
        }
        if (hadOrphanArtifact && collapsed.contains("[Seamless Agent Tier Handover from '")) {
            collapsed = collapsed
                .replace(ORPHAN_HANDOVER_COMPLETE, "")
                .replace(ORPHAN_HANDOVER_LINE, "")
        }
        return collapsed.replace(Regex("^(?:\\s*\\n)+"), "")
    }

    fun stripForSummary(text: String): String =
        collapse(text)
            .replace(ATTACHED_FILES, "")
            .replace(STRAY_TAGS, "")
            .replace(ORPHAN_HANDOVER_COMPLETE, "")
            .replace(ORPHAN_HANDOVER_LINE, "")
            .trim()

    fun cleanTitle(title: String): String {
        if (!title.contains("<$TAG") && !title.contains("</$TAG") &&
            !title.contains("<$LEGACY_TAG") && !title.contains("</$LEGACY_TAG") &&
            !title.contains("<attached-files>")
        ) return title
        return collapse(title)
            .replace(ATTACHED_FILES, "")
            .substringBefore("<$TAG")
            .substringBefore("<$LEGACY_TAG")
            .substringBefore("<attached-files>")
            .trim()
    }

    fun sanitizeInnerTags(body: String): String =
        body.replace("<$TAG", "<$ZWJ$TAG").replace("</$TAG>", "</$ZWJ$TAG>")
            .replace("<$LEGACY_TAG", "<$ZWJ$LEGACY_TAG").replace("</$LEGACY_TAG>", "</$ZWJ$LEGACY_TAG>")

    fun block(command: String, body: String): String =
        "<$TAG command=\"${escape(command)}\">\n${sanitizeInnerTags(body)}\n</$TAG>"

    fun hidden(body: String): String = block("", body)

    fun labeled(label: String, body: String): String = block(label, body)

    fun escape(value: String): String =
        value.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;").replace(">", "&gt;")

    fun unescape(value: String): String =
        value.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&amp;", "&")
}
