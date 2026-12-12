package com.example.gemini.ui.components.feedselect

import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.DelegatingNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.GlobalPositionAwareModifierNode
import androidx.compose.ui.node.LayoutAwareModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.style.ResolvedTextDirection
import java.util.TreeMap

/*
 * Text selection for the chat feed, made by the app instead of Compose's SelectionContainer:
 * - the selection is data (feed item key + which text in it + character), not live layouts, so it can span blocks and
 *   messages, survive scrolling them away, and nothing has to stay loaded for it;
 * - the handles are drawn in the chat's own window and redrawn from the selected texts' position callbacks (after
 *   layout, before drawing), so they move in the same frame as the text: no trailing popup windows;
 * - the Copy bar is drawn in the chat too (no system floating toolbar window);
 * - each tool card is an island ([LocalFeedIsland]): a selection started in the reply skips tool cards (not highlighted,
 *   not copied), one started inside a tool card stays inside that card;
 * - texts in other windows (a dialog opened from a block) never take part, so the "layouts are not part of the same
 *   hierarchy" crash can't happen here.
 * Nothing runs while nothing is selected: no position callbacks, no index of the feed, no recomposition.
 * Touch: long-press (then drag), handles, tap to clear. Mouse: drag, double / triple click, Shift+click, right-click.
 * Keyboard: Ctrl+C, Ctrl+A, Esc. The gestures, the handles and the Copy bar are in FeedSelectionLayer.kt.
 */

/** One end of a selection: the feed item ([item] = its list key), which text inside it ([part]), and the character. */
@Immutable
data class FeedAnchor(val item: String, val part: Long, val offset: Int)

/** A selection with [start] before [end] ([end]'s offset is exclusive). */
@Immutable
data class FeedRange(val start: FeedAnchor, val end: FeedAnchor)

/** The chat feed's selection; null outside the feed (dialogs, sheets, other screens keep Compose's own selection). */
val LocalFeedSelection = staticCompositionLocalOf<FeedSelectionState?> { null }

/** The key of the feed item being drawn; null = its texts take no part (thinking, media and other non-text items). */
val LocalFeedItem = staticCompositionLocalOf<String?> { null }

/** The tool card the texts belong to (its own selection island); null = the reply's flowing text. */
val LocalFeedIsland = staticCompositionLocalOf<String?> { null }

/** The part number the current block's texts start at, and the shift for blocks nested in it (see [FeedBlock]). */
internal val LocalFeedPartBase = staticCompositionLocalOf { 0L }
internal val LocalFeedPartShift = staticCompositionLocalOf { 40 }

/** True when texts drawn here take part in the feed's selection (so they need no SelectionContainer of their own). */
@Composable
fun isInFeedSelection(): Boolean = LocalFeedSelection.current != null && LocalFeedItem.current != null

/**
 * Wraps the [index]-th block of a block list drawn inside one feed item (a streaming reply, a details block's body), so
 * its texts get part numbers after the previous block's and before the next one's. [island]: the block is a tool card,
 * a selection island of its own. Outside the feed: just [content].
 */
@Composable
fun FeedBlock(index: Int, island: Boolean = false, content: @Composable () -> Unit) {
    val item = LocalFeedItem.current
    if (LocalFeedSelection.current == null || item == null) {
        content()
        return
    }
    val shift = LocalFeedPartShift.current
    if (shift < 8) {
        // nested too deep to number: not selectable here
        CompositionLocalProvider(LocalFeedItem provides null) { content() }
        return
    }
    val base = LocalFeedPartBase.current + ((index + 1).toLong() shl shift)
    CompositionLocalProvider(
        LocalFeedPartBase provides base,
        LocalFeedPartShift provides shift - 16,
        LocalFeedIsland provides if (island) "$item@$base" else LocalFeedIsland.current
    ) { content() }
}

/** What a selectable text adds: [modifier] last in its chain (next to the text) and [onTextLayout]. */
class FeedText internal constructor(val modifier: Modifier, val onTextLayout: (TextLayoutResult) -> Unit)

/**
 * Makes the text drawn with the result take part in the feed's selection as part [part] of the current block. [join] is
 * put before it when it is copied after the item's previous text ("" = same line, "\t" = next table cell). [gutter]:
 * every line starts with this many characters of line numbers, left out when copying. Null outside the feed. Put
 * [FeedText.modifier] LAST in the text's modifier chain, after any padding.
 */
@Composable
fun rememberFeedText(part: Long, join: String = "\n", gutter: Int = 0): FeedText? {
    val state = LocalFeedSelection.current ?: return null
    val item = LocalFeedItem.current ?: return null
    val island = LocalFeedIsland.current
    val base = LocalFeedPartBase.current
    val handle = remember { FeedTextHandle() }
    handle.gutter = gutter
    return remember(state, item, island, base, part, join) {
        FeedText(
            FeedTextElement(state, item, island, base + part, join, handle).then(Modifier.pointerHoverIcon(PointerIcon.Text)),
            handle::onLayout
        )
    }
}

/** The text's last layout, handed over by the text itself (a modifier can't read it). */
internal class FeedTextHandle {
    var layout: TextLayoutResult? = null
        private set
    /** As state: a text that grows (streaming) recomputes its highlighted range. */
    var length by mutableIntStateOf(0)
        private set
    var gutter = 0
    var node: FeedTextNode? = null

    fun onLayout(result: TextLayoutResult) {
        layout = result
        val n = result.layoutInput.text.length
        if (length != n) length = n
        node?.onLaidOut()
    }
}

private data class FeedTextElement(
    val state: FeedSelectionState,
    val item: String,
    val island: String?,
    val part: Long,
    val join: String,
    val handle: FeedTextHandle
) : ModifierNodeElement<FeedTextNode>() {
    override fun create() = FeedTextNode(state, item, island, part, join, handle)
    override fun update(node: FeedTextNode) = node.update(state, item, island, part, join, handle)
    override fun InspectorInfo.inspectableProperties() {
        name = "feedText"
    }
}

/** While handles are shown: tells the selection that a selected text moved (scroll), so the handles follow at once. */
private class FeedPositionWatcher(val state: () -> FeedSelectionState) : Modifier.Node(), GlobalPositionAwareModifierNode {
    override fun onGloballyPositioned(coordinates: LayoutCoordinates) = state().onMoved()
}

/** A selectable text: registered while attached, paints its part of the selection behind the text. */
internal class FeedTextNode(
    var state: FeedSelectionState,
    var item: String,
    var island: String?,
    var part: Long,
    var join: String,
    var handle: FeedTextHandle
) : DelegatingNode(), DrawModifierNode, LayoutAwareModifierNode, CompositionLocalConsumerModifierNode {

    /** Where the text is (its own box = the text's coordinates); null until placed. Positions are read when needed. */
    var coords: LayoutCoordinates? = null
        private set
    /** The window the text is in: texts of other windows (dialogs) never take part. */
    var root: LayoutCoordinates? = null
        private set
    val layout: TextLayoutResult? get() = handle.layout

    // derived: a text outside the selection doesn't redraw while the selection changes
    private var range: State<TextRange?> = makeRange()
    private var path: Path? = null
    private var pathFor: Pair<TextLayoutResult, TextRange>? = null
    private var watcher: FeedPositionWatcher? = null

    private fun makeRange() = derivedStateOf { state.rangeIn(item, part, handle.length, island) }

    /** Position callbacks only while a selection with handles exists: none at all otherwise (scrolling costs nothing). */
    fun watch(on: Boolean) {
        if (!isAttached) return
        val w = watcher
        if (on && w == null) watcher = delegate(FeedPositionWatcher { state })
        else if (!on && w != null) {
            undelegate(w)
            watcher = null
        }
    }

    override fun onAttach() {
        handle.node = this
        state.register(this)
    }

    override fun onDetach() {
        state.unregister(this)
        if (handle.node === this) handle.node = null
        coords = null
        root = null
    }

    fun update(state: FeedSelectionState, item: String, island: String?, part: Long, join: String, handle: FeedTextHandle) {
        if (state === this.state && item == this.item && island == this.island && part == this.part &&
            join == this.join && handle === this.handle
        ) return
        this.state.unregister(this)
        if (this.handle.node === this) this.handle.node = null
        this.state = state
        this.item = item
        this.island = island
        this.part = part
        this.join = join
        this.handle = handle
        handle.node = this
        state.register(this)
        range = makeRange()
        invalidateDraw()
    }

    fun onLaidOut() {
        if (isAttached) state.onTextLaidOut(this)
    }

    override fun onPlaced(coordinates: LayoutCoordinates) {
        coords = coordinates
        if (root == null) root = coordinates.findRootCoordinates()
    }

    override fun ContentDrawScope.draw() {
        val r = range.value
        val l = handle.layout
        if (r != null && l != null && r.max <= l.layoutInput.text.length) {
            val key = l to r
            val p = if (pathFor == key) path else l.getPathForRange(r.min, r.max).also { path = it; pathFor = key }
            if (p != null) drawPath(p, currentValueOf(LocalTextSelectionColors).backgroundColor)
        }
        drawContent()
    }
}

/** A text seen while a selection existed: copying needs it even after it scrolled away. */
private class SeenText(val text: String, val join: String, val island: String?, val gutter: Int)

/** Where a selection end is drawn, in the coordinates asked for: the caret x and its line's top and bottom. */
internal class AnchorPoint(val x: Float, val top: Float, val bottom: Float, val rtl: Boolean)

/**
 * The chat feed's text selection. [indexOf] gives an item's place in the feed (-1 = gone), [keyAt] the key at a place,
 * [itemText] the whole text of a reply item that isn't on screen (for copying; null for tool cards), [replyOf] the
 * first and last text item of the reply an item belongs to (Select all).
 */
@Stable
class FeedSelectionState internal constructor(
    private val indexOf: () -> (String) -> Int,
    private val keyAt: () -> (Int) -> String?,
    private val itemText: () -> (String) -> String?,
    private val replyOf: () -> (String) -> Pair<String, String>?
) {
    /** The selection; null = none. */
    var range by mutableStateOf<FeedRange?>(null)
        internal set
    /** The tool card the selection is in (it stays inside it); null = the reply's text (tool cards skipped). */
    var island: String? = null
        private set
    /** Touch selections show the drag handles; mouse ones don't. */
    var handles by mutableStateOf(false)
        internal set
    /** The Copy bar is wanted (shown unless a drag or a scroll is going on). */
    var menu by mutableStateOf(false)
        internal set
    /** A right-click opened the Copy bar here (list coordinates); null = next to the selection. */
    internal var menuAt by mutableStateOf<Offset?>(null)
    internal var dragging by mutableStateOf(false)
    /** Bumped when an end's text is laid out again (a streaming reply): the Copy bar is placed again. */
    internal var layoutTick by mutableIntStateOf(0)

    /** The list's own coordinates (gestures come in these). */
    internal var listCoords: LayoutCoordinates? = null
    internal var overlay: FeedOverlayNode? = null
    internal var haptic: HapticFeedback? = null
    internal val focusRequester = FocusRequester()
    /** The feed took keyboard focus for this selection (mouse, or a hardware keyboard): losing it ends the selection. */
    internal var tookFocus = false
    /** Mouse: where the last selection started and its island (Shift+click extends from here). */
    internal var mouseBase: FeedAnchor? = null
    internal var mouseBaseIsland: String? = null
    internal var lastClickAt = 0L
    internal var lastClickPos = Offset.Zero
    internal var clickCount = 0

    private val nodes = HashMap<String, HashMap<Long, FeedTextNode>>()
    private val seen = HashMap<String, TreeMap<Long, SeenText>>()
    private var watching = false

    internal fun register(node: FeedTextNode) {
        nodes.getOrPut(node.item) { HashMap() }[node.part] = node
        node.watch(watching)
        if (range != null) remember(node)
    }

    internal fun unregister(node: FeedTextNode) {
        val byPart = nodes[node.item] ?: return
        if (byPart[node.part] === node) byPart.remove(node.part)
        if (byPart.isEmpty()) nodes.remove(node.item)
    }

    internal fun onTextLaidOut(node: FeedTextNode) {
        val r = range ?: return
        remember(node)
        if (node.item == r.start.item || node.item == r.end.item) {
            layoutTick++
            overlay?.redraw()
        }
    }

    internal fun onMoved() {
        if (range != null && handles) overlay?.redraw()
    }

    private fun setWatching(on: Boolean) {
        if (watching == on) return
        watching = on
        nodes.values.forEach { byPart -> byPart.values.forEach { it.watch(on) } }
    }

    private fun remember(node: FeedTextNode) {
        val text = node.layout?.layoutInput?.text?.text ?: return
        seen.getOrPut(node.item) { TreeMap() }[node.part] = SeenText(text, node.join, node.island, node.handle.gutter)
    }

    internal fun index(key: String): Int = indexOf()(key)

    /** Order of two anchors: by feed item, then text, then character. */
    internal fun compare(a: FeedAnchor, b: FeedAnchor): Int {
        if (a.item != b.item) return index(a.item).compareTo(index(b.item))
        if (a.part != b.part) return a.part.compareTo(b.part)
        return a.offset.compareTo(b.offset)
    }

    internal fun ordered(a: FeedAnchor, b: FeedAnchor): FeedRange = if (compare(a, b) <= 0) FeedRange(a, b) else FeedRange(b, a)

    /** The selected characters of one text (its [length]; [textIsland] = its tool card), or null. */
    internal fun rangeIn(item: String, part: Long, length: Int, textIsland: String?): TextRange? {
        val r = range ?: return null
        if (textIsland != island) return null
        val i = index(item)
        if (i < 0) return null
        val si = index(r.start.item)
        val ei = index(r.end.item)
        if (i < si || i > ei) return null
        if (i == si && part < r.start.part) return null
        if (i == ei && part > r.end.part) return null
        val s = if (i == si && part == r.start.part) r.start.offset.coerceIn(0, length) else 0
        val e = if (i == ei && part == r.end.part) r.end.offset.coerceIn(0, length) else length
        return if (s < e) TextRange(s, e) else null
    }

    /** Starts a new selection in [island] (the texts on screen are remembered for copying). */
    internal fun begin(range: FeedRange, handles: Boolean, island: String?) {
        seen.clear()
        this.island = island
        this.range = range
        this.handles = handles
        menu = false
        menuAt = null
        nodes.values.forEach { byPart -> byPart.values.forEach { remember(it) } }
        setWatching(handles)
        overlay?.redraw()
    }

    internal fun set(range: FeedRange) {
        if (this.range != range) {
            this.range = range
            overlay?.redraw()
        }
    }

    fun clear() {
        if (range == null && !menu) return
        range = null
        island = null
        handles = false
        menu = false
        menuAt = null
        dragging = false
        mouseBase = null
        mouseBaseIsland = null
        seen.clear()
        setWatching(false)
        overlay?.redraw()
    }

    /** Ends the selection when its first or last item left the feed (a reply was regenerated, a chat cleared). */
    fun validate() {
        val r = range ?: return
        if (index(r.start.item) < 0 || index(r.end.item) < 0) clear()
    }

    /** Select all: the whole tool card the selection is in, else the whole reply (or user message), tool cards skipped. */
    fun selectAll() {
        val r = range ?: return
        val isl = island
        if (isl != null) {
            // the card's texts, on screen or seen
            var lo: Long = Long.MAX_VALUE
            var hi: Long = Long.MIN_VALUE
            var hiLen = 0
            nodes[r.start.item]?.values?.forEach { n ->
                if (n.island != isl) return@forEach
                if (n.part < lo) lo = n.part
                if (n.part > hi) { hi = n.part; hiLen = n.layout?.layoutInput?.text?.length ?: 0 }
            }
            seen[r.start.item]?.forEach { (p, t) ->
                if (t.island != isl) return@forEach
                if (p < lo) lo = p
                if (p > hi) { hi = p; hiLen = t.text.length }
            }
            if (lo > hi) return
            set(FeedRange(FeedAnchor(r.start.item, lo, 0), FeedAnchor(r.start.item, hi, hiLen)))
        } else {
            val (first, last) = replyOf()(r.start.item) ?: return
            set(FeedRange(FeedAnchor(first, Long.MIN_VALUE, 0), FeedAnchor(last, Long.MAX_VALUE, Int.MAX_VALUE)))
        }
        menuAt = null
        layoutTick++
    }

    /** The selected text: texts seen on screen as drawn, reply items never on screen from their data. */
    fun selectedText(): String {
        val r = range ?: return ""
        val si = index(r.start.item)
        val ei = index(r.end.item)
        if (si < 0 || ei < si) return ""
        val isl = island
        val out = StringBuilder()
        for (i in si..ei) {
            val key = keyAt()(i) ?: continue
            val parts = seen[key]?.filterValues { it.island == isl }
            val piece = StringBuilder()
            if (!parts.isNullOrEmpty()) {
                for ((part, t) in parts) {
                    if (i == si && part < r.start.part) continue
                    if (i == ei && part > r.end.part) continue
                    val from = if (i == si && part == r.start.part) r.start.offset.coerceIn(0, t.text.length) else 0
                    val to = if (i == ei && part == r.end.part) r.end.offset.coerceIn(0, t.text.length) else t.text.length
                    if (from >= to) continue
                    if (piece.isNotEmpty()) piece.append(t.join)
                    if (t.gutter > 0) piece.appendWithoutGutter(t.text, from, to, t.gutter)
                    else piece.append(t.text, from, to)
                }
            } else if (isl == null && seen[key] == null) {
                // never on screen: from its data (tool cards give nothing)
                itemText()(key)?.let { piece.append(it) }
            }
            if (piece.isNotEmpty()) {
                if (out.isNotEmpty()) out.append('\n')
                out.append(piece)
            }
        }
        return out.toString()
    }

    // ---- positions (all for texts on screen, in this window) ----

    /**
     * The text under [pos] (list coordinates) and the character there. [nearest]: else the closest text on screen.
     * [anyIsland]: any text (a new selection); else only texts of the selection's island (extending it).
     */
    internal fun hit(pos: Offset, nearest: Boolean, slopPx: Float, anyIsland: Boolean = false): Pair<FeedTextNode, Int>? {
        val list = listCoords?.takeIf { it.isAttached } ?: return null
        val listRoot = list.findRootCoordinates()
        val listW = list.size.width.toFloat()
        val listH = list.size.height.toFloat()
        var best: FeedTextNode? = null
        var bestLocal = Offset.Zero
        var bestDist = Float.MAX_VALUE
        for (byPart in nodes.values) for (node in byPart.values) {
            if (!anyIsland && node.island != island) continue
            val c = node.coords?.takeIf { it.isAttached } ?: continue
            if (node.layout == null || node.root !== listRoot) continue
            val topLeft = list.localPositionOf(c, Offset.Zero)
            // on screen only (items kept just outside the list, or scrolled sideways out of view, are skipped)
            if (topLeft.y > listH || topLeft.y + c.size.height < 0f) continue
            if (topLeft.x > listW || topLeft.x + c.size.width < 0f) continue
            val local = c.localPositionOf(list, pos)
            val w = c.size.width.toFloat()
            val h = c.size.height.toFloat()
            val dx = if (local.x < 0f) -local.x else if (local.x > w) local.x - w else 0f
            val dy = if (local.y < 0f) -local.y else if (local.y > h) local.y - h else 0f
            // a line above or below matters more than a column beside
            val d = dy * 4f + dx
            if (d < bestDist) {
                bestDist = d
                best = node
                bestLocal = local
            }
        }
        val node = best ?: return null
        if (!nearest && bestDist > slopPx) return null
        val l = node.layout ?: return null
        val clamped = Offset(
            bestLocal.x.coerceIn(0f, l.size.width.toFloat()),
            bestLocal.y.coerceIn(0f, (l.size.height - 1).coerceAtLeast(0).toFloat())
        )
        return node to l.getOffsetForPosition(clamped)
    }

    /** The character nearest [pos] in the selection's island (extending a selection). */
    internal fun anchorAt(pos: Offset, slopPx: Float): FeedAnchor? =
        hit(pos, nearest = true, slopPx = slopPx)?.let { (n, o) -> FeedAnchor(n.item, n.part, o) }

    /** The word around [offset] inside [node] (a single character when there is no word there). */
    internal fun wordRange(node: FeedTextNode, offset: Int): FeedRange {
        val l = node.layout
        val len = l?.layoutInput?.text?.length ?: 0
        if (l == null || len == 0) {
            val a = FeedAnchor(node.item, node.part, 0)
            return FeedRange(a, a)
        }
        val probe = offset.coerceIn(0, len - 1)
        val word = l.getWordBoundary(probe)
        var s = word.min.coerceIn(0, len)
        var e = word.max.coerceIn(0, len)
        if (s == e) {
            s = probe
            e = (probe + 1).coerceAtMost(len)
        }
        return FeedRange(FeedAnchor(node.item, node.part, s), FeedAnchor(node.item, node.part, e))
    }

    /** The whole text of [node] (triple click). */
    internal fun partRange(node: FeedTextNode): FeedRange {
        val len = node.layout?.layoutInput?.text?.length ?: 0
        return FeedRange(FeedAnchor(node.item, node.part, 0), FeedAnchor(node.item, node.part, len))
    }

    /** True when [pos] (list coordinates) falls inside the current selection. */
    internal fun isInsideSelection(pos: Offset, slopPx: Float): Boolean {
        val r = range ?: return false
        val (node, off) = hit(pos, nearest = false, slopPx = slopPx) ?: return false
        val a = FeedAnchor(node.item, node.part, off)
        return compare(a, r.start) >= 0 && compare(a, r.end) <= 0
    }

    /** The box around the selection's part on screen, in [within]'s coordinates (where the Copy bar goes); null = none. */
    internal fun selectionBounds(within: LayoutCoordinates): Rect? {
        val r = range ?: return null
        if (!within.isAttached) return null
        val w = within.size.width.toFloat()
        val h = within.size.height.toFloat()
        if (w <= 0f || h <= 0f) return null
        val withinRoot = within.findRootCoordinates()
        val sp = point(r.start, isStart = true, within = within)?.takeIf { it.bottom >= 0f && it.top <= h }
        val ep = point(r.end, isStart = false, within = within)?.takeIf { it.bottom >= 0f && it.top <= h }
        if (sp != null && ep != null) {
            return Rect(
                minOf(sp.x, ep.x).coerceIn(0f, w), minOf(sp.top, ep.top).coerceIn(0f, h),
                maxOf(sp.x, ep.x).coerceIn(0f, w), maxOf(sp.bottom, ep.bottom).coerceIn(0f, h)
            )
        }
        // an end is off screen: the selected texts that are on screen
        var minX = Float.POSITIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        for (byPart in nodes.values) for (node in byPart.values) {
            val c = node.coords?.takeIf { it.isAttached } ?: continue
            val l = node.layout ?: continue
            if (node.root !== withinRoot) continue
            val sel = rangeIn(node.item, node.part, l.layoutInput.text.length, node.island) ?: continue
            val topLeft = within.localPositionOf(c, Offset.Zero)
            if (topLeft.y + c.size.height < 0f || topLeft.y > h || topLeft.x + c.size.width < 0f || topLeft.x > w) continue
            val top = (topLeft.y + l.getLineTop(l.getLineForOffset(sel.min))).coerceIn(0f, h)
            val bottom = (topLeft.y + l.getLineBottom(l.getLineForOffset((sel.max - 1).coerceAtLeast(sel.min)))).coerceIn(0f, h)
            minY = minOf(minY, top)
            maxY = maxOf(maxY, bottom)
            minX = minOf(minX, topLeft.x.coerceIn(0f, w))
            maxX = maxOf(maxX, (topLeft.x + c.size.width).coerceIn(0f, w))
        }
        return if (minY <= maxY && minX <= maxX) Rect(minX, minY, maxX, maxY) else null
    }

    /** The text an end sits in; Long.MIN_VALUE / MAX_VALUE parts (Select all) = the island's first / last text. */
    private fun nodeFor(a: FeedAnchor): FeedTextNode? {
        val byPart = nodes[a.item] ?: return null
        byPart[a.part]?.let { return it }
        val isl = island
        return when (a.part) {
            Long.MIN_VALUE -> byPart.values.filter { it.island == isl }.minByOrNull { it.part }
            Long.MAX_VALUE -> byPart.values.filter { it.island == isl }.maxByOrNull { it.part }
            else -> null
        }
    }

    /** Where an end of the selection is drawn, in [within]'s coordinates; null when its text isn't on screen. */
    internal fun point(a: FeedAnchor, isStart: Boolean, within: LayoutCoordinates): AnchorPoint? {
        val node = nodeFor(a) ?: return null
        val c = node.coords?.takeIf { it.isAttached } ?: return null
        if (!within.isAttached || node.root !== within.findRootCoordinates()) return null
        val l = node.layout ?: return null
        val len = l.layoutInput.text.length
        val off = when {
            a.part == Long.MIN_VALUE -> 0
            a.part == Long.MAX_VALUE || a.offset == Int.MAX_VALUE -> len
            else -> a.offset.coerceIn(0, len)
        }
        if (l.lineCount == 0) return null
        val lineOf = l.getLineForOffset(off)
        // an end right after a line break or wrap belongs to the line before
        val endOfPrev = !isStart && off > 0 && l.getLineForOffset(off - 1) != lineOf
        val line = if (endOfPrev) l.getLineForOffset(off - 1) else lineOf
        val rtl = l.getParagraphDirection(if (len == 0) 0 else off.coerceAtMost(len - 1)) == ResolvedTextDirection.Rtl
        val x = if (endOfPrev) {
            if (rtl) l.getLineLeft(line) else l.getLineRight(line)
        } else l.getHorizontalPosition(off, usePrimaryDirection = true)
        val topLeft = within.localPositionOf(c, Offset(x, l.getLineTop(line)))
        val bottom = within.localPositionOf(c, Offset(x, l.getLineBottom(line))).y
        return AnchorPoint(topLeft.x, topLeft.y, bottom, rtl)
    }
}

/** [text] from [from] to [to] without the first [gutter] characters (line numbers) of each line. */
private fun StringBuilder.appendWithoutGutter(text: String, from: Int, to: Int, gutter: Int) {
    var lineStart = text.lastIndexOf('\n', from - 1) + 1
    var pos = from
    while (pos < to) {
        val lineEnd = text.indexOf('\n', lineStart).let { if (it < 0) text.length else it }
        val s = maxOf(pos, minOf(lineStart + gutter, lineEnd))
        val e = minOf(to, lineEnd)
        if (s < e) append(text, s, e)
        if (lineEnd < to) append('\n')
        pos = lineEnd + 1
        lineStart = lineEnd + 1
    }
}

/** Creates and remembers a [FeedSelectionState] whose feed lookups always see the latest data. */
@Composable
fun rememberFeedSelectionState(
    indexOf: (String) -> Int,
    keyAt: (Int) -> String?,
    itemText: (String) -> String?,
    replyOf: (String) -> Pair<String, String>?
): FeedSelectionState {
    val indexOfState = rememberUpdatedState(indexOf)
    val keyAtState = rememberUpdatedState(keyAt)
    val itemTextState = rememberUpdatedState(itemText)
    val replyOfState = rememberUpdatedState(replyOf)
    return remember {
        FeedSelectionState(
            indexOf = { indexOfState.value },
            keyAt = { keyAtState.value },
            itemText = { itemTextState.value },
            replyOf = { replyOfState.value }
        )
    }
}
