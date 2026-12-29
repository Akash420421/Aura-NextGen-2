package com.example.gemini.data.vision

import java.util.Locale

/**
 * Pure chat-list / DM-inbox row shaper (PRD FR-7).
 *
 * Groups accessibility elements into top-to-bottom conversation rows so Gemini receives
 * explicit `sender`, `preview`, `time`, `unread` (`unknown` when absent — never invented),
 * and `row_id` for reliable `element_id` taps.
 */
object ChatListShaper {
    const val MAX_ROWS = 8
    const val ROW_BAND_PAD_PX = 28
    const val PREVIEW_MAX_CHARS = 120

    private val TIME_REGEX = Regex(
        """(?i)^(\d{1,2}:\d{2}.*|(now|today|yesterday|mon|tue|wed|thu|fri|sat|sun)(\b.*)?)$"""
    )
    private val UNREAD_NUM_REGEX = Regex("""^\d{1,3}$""")
    private val UNREAD_WORD_REGEX = Regex("""(?i)\b(unread|new message|new messages)\b""")
    private val CHAT_APPS = listOf("instagram", "whatsapp", "telegram")
    private val CHAT_VIEW_MARKERS = listOf("direct_inbox", "row_inbox", "inbox_search", "thread_title")
    private val CHAT_TITLES = setOf("messages", "inbox", "chats", "direct")

    data class NodeInput(
        val id: Int,
        val text: String,
        val contentDescription: String,
        val viewId: String,
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
        val isClickable: Boolean
    ) {
        val width: Int get() = (right - left).coerceAtLeast(0)
        val height: Int get() = (bottom - top).coerceAtLeast(0)
        val centerY: Int get() = (top + bottom) / 2
        val label: String get() = text.trim().ifBlank { contentDescription.trim() }
    }

    data class ShapedRow(
        val rowId: Int,
        val sender: String,
        val preview: String,
        val time: String,
        val unread: String,
        val isTop: Boolean
    )

    fun isChatListSurface(pkg: String, title: String, nodes: List<NodeInput>): Boolean {
        val pkgL = pkg.lowercase(Locale.ROOT)
        if (CHAT_APPS.any { pkgL.contains(it) }) {
            // Avoid labelling a reel/feed screen as chat list unless title or inbox markers match
            val titleL = title.trim().lowercase(Locale.ROOT)
            if (titleL in CHAT_TITLES) return true
            if (nodes.any { n ->
                    val vid = n.viewId.lowercase(Locale.ROOT)
                    val lbl = n.label.lowercase(Locale.ROOT)
                    CHAT_VIEW_MARKERS.any { vid.contains(it) || lbl.contains(it) }
                }
            ) return true
        }
        val titleL = title.trim().lowercase(Locale.ROOT)
        if (titleL in CHAT_TITLES) return true
        return nodes.any { n ->
            val vid = n.viewId.lowercase(Locale.ROOT)
            CHAT_VIEW_MARKERS.any { vid.contains(it) }
        }
    }

    fun shapeRows(screenWidthPx: Int, nodes: List<NodeInput>): List<ShapedRow> {
        if (nodes.isEmpty()) return emptyList()
        val width = screenWidthPx.coerceAtLeast(1)
        val sorted = nodes.sortedBy { it.top }

        // Row anchors: clickable containers tall enough to represent a conversation row
        val usedNodeIds = mutableSetOf<Int>()
        val anchors = sorted.filter {
            it.isClickable && it.height in 48..420 && it.width >= (width * 0.45f).toInt()
        }
        if (anchors.isEmpty()) return emptyList()

        val rows = mutableListOf<ShapedRow>()
        for (anchor in anchors) {
            if (rows.size >= MAX_ROWS) break
            val bandTop = anchor.top - ROW_BAND_PAD_PX
            val bandBottom = anchor.bottom + ROW_BAND_PAD_PX
            val band = sorted.filter { n ->
                n.id !in usedNodeIds && n.centerY in bandTop..bandBottom && n.label.isNotBlank()
            }
            if (band.isEmpty()) continue

            // Extract time
            val timeNode = band.firstOrNull { TIME_REGEX.matches(it.label) }
            val timeVal = timeNode?.label.orEmpty()

            // Extract unread badge (only when explicitly present in tree; never invent)
            val unreadWordNode = band.firstOrNull { UNREAD_WORD_REGEX.containsMatchIn(it.label) }
            val unreadNumNode = band.firstOrNull { n ->
                UNREAD_NUM_REGEX.matches(n.label) &&
                    n.width in 1..90 && n.height in 1..64 &&
                    n.left >= (width * 0.65f).toInt()
            }
            val unreadVal = when {
                unreadNumNode != null -> unreadNumNode.label
                unreadWordNode != null -> {
                    val num = Regex("""\b(\d{1,3})\b""").find(unreadWordNode.label)?.groupValues?.getOrNull(1)
                    num ?: "yes"
                }
                else -> "unknown"
            }

            val remaining = band.filter { n ->
                n != timeNode && n != unreadNumNode && !TIME_REGEX.matches(n.label)
            }
            if (remaining.isEmpty()) continue

            // Sender: first text node at x < 40% width, else longest remaining
            val senderNode = remaining.firstOrNull { it.left < (width * 0.40f).toInt() }
                ?: remaining.maxByOrNull { it.label.length }
            val senderVal = senderNode?.label.orEmpty().take(60)
            if (senderVal.isBlank()) continue

            val previewNode = remaining
                .filter { it != senderNode && it != unreadWordNode }
                .maxByOrNull { it.label.length }
            val previewVal = previewNode?.label.orEmpty().replace('\n', ' ').trim().take(PREVIEW_MAX_CHARS)

            // Mark band nodes consumed so overlapping containers don't duplicate rows
            band.forEach { usedNodeIds += it.id }
            usedNodeIds += anchor.id

            rows += ShapedRow(
                rowId = anchor.id,
                sender = senderVal,
                preview = previewVal,
                time = timeVal,
                unread = unreadVal,
                isTop = rows.isEmpty()
            )
        }
        return rows
    }

    fun shape(pkg: String, title: String, screenWidthPx: Int, nodes: List<NodeInput>): String? {
        if (!isChatListSurface(pkg, title, nodes)) return null
        val rows = shapeRows(screenWidthPx, nodes)
        if (rows.isEmpty()) return null
        val sb = StringBuilder()
        sb.append("[CHAT_LIST] rows=").append(rows.size)
        rows.forEachIndexed { idx, row ->
            val cleanSender = row.sender.replace('"', '\'')
            val cleanPreview = row.preview.replace('"', '\'')
            val cleanTime = row.time.replace('"', '\'')
            sb.append('\n')
                .append("row").append(idx)
                .append(" [#").append(row.rowId).append("]")
                .append(if (row.isTop) " top=true" else "")
                .append(" sender=\"").append(cleanSender).append('"')
                .append(" preview=\"").append(cleanPreview).append('"')
                .append(" time=\"").append(cleanTime).append('"')
                .append(" unread=").append(row.unread)
        }
        return sb.toString()
    }
}
