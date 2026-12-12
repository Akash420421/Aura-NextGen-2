package com.example.gemini.ui.components.feedselect

import android.content.res.Configuration
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusTarget
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.LayoutAwareModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.gemini.data.clipboard.SafeClipboard
import kotlin.math.hypot
import kotlin.math.roundToInt

private val HANDLE_RADIUS = 10.dp
private val HANDLE_TOUCH_RADIUS = 28.dp
private val EDGE_SCROLL_ZONE = 48.dp
private val EDGE_SCROLL_MAX_PER_SECOND = 900.dp

private enum class DragHandle { START, END }

/** How a touch that might become a selection ended before the long-press time: a tap, or a move (a scroll). */
private const val TAP = 1
private const val MOVED = 2

/** Sizes in px for the gestures (a key of the gesture handler: a new density gives new ones). */
private class GesturePx(
    val handleRadius: Float,
    val handleTouch: Float,
    val hitSlop: Float,
    val mouseHitSlop: Float,
    val mouseDragSlop: Float,
    val edgeZone: Float,
    val edgeSpeed: Float
)

/** A drag near the list's top or bottom scrolls it; plain fields, so a finger move writes no state. */
private class EdgeScroll {
    var speed = 0f
    var lastPos = Offset.Zero
    var onScrolled: ((Offset) -> Unit)? = null

    fun update(pos: Offset, listHeight: Float, zone: Float, maxSpeed: Float) {
        lastPos = pos
        speed = when {
            listHeight <= 0f -> 0f
            pos.y < zone -> -maxSpeed * ((zone - pos.y) / zone).coerceIn(0f, 1.5f)
            pos.y > listHeight - zone -> maxSpeed * ((pos.y - (listHeight - zone)) / zone).coerceIn(0f, 1.5f)
            else -> 0f
        }
    }

    fun stop() {
        speed = 0f
        onScrolled = null
    }
}

/**
 * Draws the touch handles in the chat window on top of the feed. Redrawn by the selected texts' position callbacks (after
 * layout, before drawing), so the handles move in the same frame as the text.
 */
internal class FeedOverlayNode(var state: FeedSelectionState) :
    Modifier.Node(), DrawModifierNode, LayoutAwareModifierNode, CompositionLocalConsumerModifierNode {

    var coords: LayoutCoordinates? = null
        private set

    override fun onAttach() {
        state.overlay = this
    }

    override fun onDetach() {
        if (state.overlay === this) state.overlay = null
        coords = null
    }

    fun update(state: FeedSelectionState) {
        if (this.state === state) return
        if (this.state.overlay === this) this.state.overlay = null
        this.state = state
        if (isAttached) state.overlay = this
        invalidateDraw()
    }

    override fun onPlaced(coordinates: LayoutCoordinates) {
        coords = coordinates
    }

    fun redraw() {
        if (isAttached) invalidateDraw()
    }

    override fun ContentDrawScope.draw() {
        drawContent()
        if (!state.handles) return
        val r = state.range ?: return
        val c = coords?.takeIf { it.isAttached } ?: return
        if (state.compare(r.start, r.end) >= 0) return
        val color = currentValueOf(LocalTextSelectionColors).handleColor
        val radius = HANDLE_RADIUS.toPx()
        state.point(r.start, isStart = true, within = c)?.takeIf { isHandleVisible(it, size) }?.let {
            drawHandle(it, hangsLeft = !it.rtl, radius = radius, color = color)
        }
        state.point(r.end, isStart = false, within = c)?.takeIf { isHandleVisible(it, size) }?.let {
            drawHandle(it, hangsLeft = it.rtl, radius = radius, color = color)
        }
    }
}

private fun isHandleVisible(p: AnchorPoint, viewport: Size): Boolean =
    p.x >= -2f && p.x <= viewport.width + 2f && p.bottom >= 0f && p.top <= viewport.height

/** Android's selection handle: a drop whose square corner touches the end of the selection, under its line. */
private fun DrawScope.drawHandle(p: AnchorPoint, hangsLeft: Boolean, radius: Float, color: Color) {
    drawCircle(color = color, radius = radius, center = Offset(if (hangsLeft) p.x - radius else p.x + radius, p.bottom + radius))
    drawRect(color = color, topLeft = Offset(if (hangsLeft) p.x - radius else p.x, p.bottom), size = Size(radius, radius))
}

private data class FeedOverlayElement(val state: FeedSelectionState) : ModifierNodeElement<FeedOverlayNode>() {
    override fun create() = FeedOverlayNode(state)
    override fun update(node: FeedOverlayNode) = node.update(state)
    override fun InspectorInfo.inspectableProperties() {
        name = "feedSelectionOverlay"
    }
}

/**
 * Wraps the chat feed's LazyColumn ([content]) with its text selection:
 * - touch: long-press selects a word, dragging on extends it; drop handles; a tap or Back ends it; dragging near the
 *   top or bottom scrolls;
 * - mouse: drag selects, double click a word, triple click a whole text, Shift+click extends, right-click the Copy bar;
 * - keyboard (while the chat holds the focus for a selection): Ctrl+C copies, Ctrl+A selects all, Esc ends it.
 * While nothing is selected it adds nothing to scrolling or drawing; a touch only starts a long-press timer.
 */
@Composable
fun FeedSelectionLayer(
    state: FeedSelectionState,
    listState: LazyListState,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    state.haptic = LocalHapticFeedback.current
    val px = remember(density) {
        with(density) {
            GesturePx(
                handleRadius = HANDLE_RADIUS.toPx(),
                handleTouch = HANDLE_TOUCH_RADIUS.toPx(),
                hitSlop = 12.dp.toPx(),
                mouseHitSlop = 8.dp.toPx(),
                mouseDragSlop = 4.dp.toPx(),
                edgeZone = EDGE_SCROLL_ZONE.toPx(),
                edgeSpeed = EDGE_SCROLL_MAX_PER_SECOND.toPx()
            )
        }
    }
    // with a hardware keyboard a touch selection takes the focus too, so Ctrl+C copies it
    val configuration = LocalConfiguration.current
    val hardKeyboard by rememberUpdatedState(
        configuration.keyboard == Configuration.KEYBOARD_QWERTY &&
            configuration.hardKeyboardHidden == Configuration.HARDKEYBOARDHIDDEN_NO
    )
    val edge = remember { EdgeScroll() }
    // derived: Back is armed / disarmed once, not on every change of the selection while dragging
    val hasSelection by remember(state) { derivedStateOf { state.range != null } }

    fun copySelection() {
        val text = state.selectedText()
        if (text.isNotEmpty() && SafeClipboard.copy(context, "Copied text", text)) {
            Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show()
        }
    }

    fun takeFocus() {
        state.tookFocus = true
        runCatching { state.focusRequester.requestFocus() }
    }

    // a drag near the top or bottom edge scrolls the list, every frame while the finger (or mouse) stays there
    LaunchedEffect(state.dragging) {
        if (!state.dragging) return@LaunchedEffect
        var last = 0L
        while (state.dragging) {
            val dt = withFrameNanos { now ->
                val d = if (last == 0L) 0f else ((now - last) / 1_000_000_000f).coerceAtMost(0.05f)
                last = now
                d
            }
            val speed = edge.speed
            if (speed != 0f && dt > 0f && listState.scrollBy(speed * dt) != 0f) edge.onScrolled?.invoke(edge.lastPos)
        }
    }

    BackHandler(enabled = hasSelection) { state.clear() }

    CompositionLocalProvider(LocalFeedSelection provides state) {
        Box(
            modifier = modifier
                .focusRequester(state.focusRequester)
                .onFocusChanged { focus ->
                    if (state.tookFocus && !focus.hasFocus) {
                        state.tookFocus = false
                        state.clear()
                    }
                }
                // focusable only while something is selected: no Tab stop, nothing for TalkBack otherwise
                .focusProperties { canFocus = state.range != null }
                .onKeyEvent { ev ->
                    if (ev.type != KeyEventType.KeyDown || state.range == null) return@onKeyEvent false
                    val ctrl = ev.isCtrlPressed || ev.isMetaPressed
                    when {
                        ev.key == Key.Escape -> { state.clear(); true }
                        (ctrl && ev.key == Key.C) || ev.key == Key.Copy -> { copySelection(); true }
                        ctrl && ev.key == Key.A -> { state.selectAll(); true }
                        else -> false
                    }
                }
                .focusTarget()
        ) {
            Box(
                modifier = Modifier
                    .onPlaced { state.listCoords = it }
                    .then(FeedOverlayElement(state))
                    // the Initial pass: this sees every touch before the list and its items (a message's tap, a
                    // link), and takes it over only once a selection gesture is sure (long-press, handle, drag)
                    .pointerInput(state, listState, px) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)

                            // ---------------- mouse ----------------
                            if (down.type == PointerType.Mouse) {
                                val event = currentEvent
                                if (event.buttons.isSecondaryPressed) {
                                    // right-click: the Copy bar there (on a word outside the selection: that word)
                                    val inside = state.isInsideSelection(down.position, px.mouseHitSlop)
                                    val hit = if (inside) null else state.hit(down.position, nearest = false, slopPx = px.mouseHitSlop, anyIsland = true)
                                    if (!inside && hit == null) return@awaitEachGesture
                                    down.consume()
                                    if (hit != null) {
                                        val word = state.wordRange(hit.first, hit.second)
                                        state.begin(word, handles = false, island = hit.first.island)
                                        state.mouseBase = word.start
                                        state.mouseBaseIsland = hit.first.island
                                    }
                                    state.menuAt = down.position
                                    state.menu = true
                                    takeFocus()
                                    consumeUntilUp(down.id)
                                    return@awaitEachGesture
                                }
                                if (!event.buttons.isPrimaryPressed) return@awaitEachGesture

                                // Shift+click: from where the last selection started to here
                                val base = state.mouseBase
                                if (event.keyboardModifiers.isShiftPressed && base != null && state.index(base.item) >= 0) {
                                    down.consume()
                                    val baseIsland = state.mouseBaseIsland
                                    state.begin(FeedRange(base, base), handles = false, island = baseIsland)
                                    state.mouseBase = base
                                    state.mouseBaseIsland = baseIsland
                                    state.anchorAt(down.position, px.mouseHitSlop)?.let { state.set(state.ordered(base, it)) }
                                    takeFocus()
                                    state.dragging = true
                                    val extend: (Offset) -> Unit = { p ->
                                        state.anchorAt(p, px.mouseHitSlop)?.let { state.set(state.ordered(base, it)) }
                                    }
                                    edge.onScrolled = extend
                                    trackDrag(down.id) { p ->
                                        extend(p)
                                        edge.update(p, listHeight(state), px.edgeZone, px.edgeSpeed)
                                    }
                                    state.dragging = false
                                    edge.stop()
                                    return@awaitEachGesture
                                }

                                val hit = state.hit(down.position, nearest = false, slopPx = px.mouseHitSlop, anyIsland = true)
                                val sameSpot = down.uptimeMillis - state.lastClickAt <= viewConfiguration.doubleTapTimeoutMillis &&
                                    (down.position - state.lastClickPos).getDistance() <= viewConfiguration.touchSlop * 2f
                                val clicks = if (sameSpot) state.clickCount % 3 + 1 else 1
                                state.lastClickAt = down.uptimeMillis
                                state.lastClickPos = down.position
                                state.clickCount = clicks

                                if (hit == null) {
                                    // a click beside the texts ends the selection (a drag from there does nothing)
                                    if (state.range != null && awaitTapOrMove(down.id, px.mouseDragSlop, consumeTap = false) == TAP) state.clear()
                                    return@awaitEachGesture
                                }
                                val (node, offset) = hit

                                if (clicks >= 2) {
                                    // double click: a word; triple click: the whole text; dragging on extends by it
                                    down.consume()
                                    val start = if (clicks == 2) state.wordRange(node, offset) else state.partRange(node)
                                    state.begin(start, handles = false, island = node.island)
                                    state.mouseBase = start.start
                                    state.mouseBaseIsland = node.island
                                    takeFocus()
                                    state.dragging = true
                                    val extend: (Offset) -> Unit = { p -> extendFrom(state, start, p, px.mouseHitSlop) }
                                    edge.onScrolled = extend
                                    trackDrag(down.id) { p ->
                                        extend(p)
                                        edge.update(p, listHeight(state), px.edgeZone, px.edgeSpeed)
                                    }
                                    state.dragging = false
                                    edge.stop()
                                    return@awaitEachGesture
                                }

                                // one click: a drag selects from here; a plain click goes through (a link opens)
                                val anchor = FeedAnchor(node.item, node.part, offset)
                                if (awaitTapOrMove(down.id, px.mouseDragSlop, consumeTap = false) == TAP) {
                                    state.clear()
                                    state.mouseBase = anchor
                                    state.mouseBaseIsland = node.island
                                    return@awaitEachGesture
                                }
                                state.begin(FeedRange(anchor, anchor), handles = false, island = node.island)
                                state.mouseBase = anchor
                                state.mouseBaseIsland = node.island
                                takeFocus()
                                state.dragging = true
                                val extend: (Offset) -> Unit = { p ->
                                    state.anchorAt(p, px.mouseHitSlop)?.let { state.set(state.ordered(anchor, it)) }
                                }
                                edge.onScrolled = extend
                                currentEvent.changes.firstOrNull { it.id == down.id }?.let { it.consume(); extend(it.position) }
                                trackDrag(down.id) { p ->
                                    extend(p)
                                    edge.update(p, listHeight(state), px.edgeZone, px.edgeSpeed)
                                }
                                state.dragging = false
                                edge.stop()
                                state.range?.let { if (state.compare(it.start, it.end) >= 0) state.clear() }
                                return@awaitEachGesture
                            }

                            // ---------------- touch / stylus ----------------
                            // a handle under the finger: drag it
                            if (state.handles && state.range != null) {
                                val grabbed = hitHandle(state, down.position, px)
                                if (grabbed != null) {
                                    down.consume()
                                    val r = state.range ?: return@awaitEachGesture
                                    val (which, grabOffset) = grabbed
                                    val fixed = if (which == DragHandle.START) r.end else r.start
                                    state.dragging = true
                                    state.menu = false
                                    state.menuAt = null
                                    val move: (Offset) -> Unit = { p ->
                                        val cur = state.anchorAt(p + grabOffset, px.hitSlop)
                                        if (cur != null && state.compare(cur, fixed) != 0) state.set(state.ordered(fixed, cur))
                                    }
                                    edge.onScrolled = move
                                    trackDrag(down.id) { p ->
                                        move(p)
                                        edge.update(p, listHeight(state), px.edgeZone, px.edgeSpeed)
                                    }
                                    state.dragging = false
                                    edge.stop()
                                    if (state.range != null) state.menu = true
                                    return@awaitEachGesture
                                }
                            }

                            // a long press starts a selection; a tap ends one (and goes no further); a move is a scroll
                            val outcome = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                                awaitTapOrMove(down.id, viewConfiguration.touchSlop, consumeTap = state.range != null)
                            }
                            if (outcome == TAP) {
                                if (state.range != null) state.clear()
                                return@awaitEachGesture
                            }
                            if (outcome != null) return@awaitEachGesture

                            // long press: the word under the finger (only now is anything looked up)
                            val pos = currentEvent.changes.firstOrNull { it.id == down.id }?.position ?: down.position
                            val hit = state.hit(pos, nearest = false, slopPx = px.hitSlop, anyIsland = true)
                                ?: return@awaitEachGesture
                            state.haptic?.performHapticFeedback(HapticFeedbackType.LongPress)
                            val word = state.wordRange(hit.first, hit.second)
                            state.begin(word, handles = true, island = hit.first.island)
                            if (hardKeyboard) takeFocus()
                            state.dragging = true
                            val extend: (Offset) -> Unit = { p -> extendFrom(state, word, p, px.hitSlop) }
                            edge.onScrolled = extend
                            trackDrag(down.id) { p ->
                                extend(p)
                                edge.update(p, listHeight(state), px.edgeZone, px.edgeSpeed)
                            }
                            state.dragging = false
                            edge.stop()
                            if (state.range != null) state.menu = true
                        }
                    }
            ) {
                content()
            }

            // the Copy / Select all bar, drawn in the chat (no popup window, no system toolbar)
            val showMenu = state.menu && state.range != null && !state.dragging && !listState.isScrollInProgress
            if (showMenu) {
                val marginPx = with(density) { 8.dp.roundToPx() }
                val aboveGapPx = with(density) { 10.dp.roundToPx() }
                val belowGapPx = with(density) { 28.dp.roundToPx() }
                // read here so the bar is placed again when they change
                val menuAt = state.menuAt
                state.range
                state.layoutTick
                FeedCopyBar(
                    onCopy = {
                        copySelection()
                        state.clear()
                    },
                    onSelectAll = { state.selectAll() },
                    modifier = Modifier.layout { measurable, constraints ->
                        val placeable = measurable.measure(constraints.copy(minWidth = 0, minHeight = 0))
                        val list = state.listCoords?.takeIf { it.isAttached }
                        val pos = if (list != null) {
                            barPosition(
                                barW = placeable.width,
                                barH = placeable.height,
                                maxW = constraints.maxWidth,
                                maxH = constraints.maxHeight,
                                marginPx = marginPx,
                                aboveGapPx = aboveGapPx,
                                belowGapPx = belowGapPx,
                                menuAt = menuAt,
                                bounds = if (menuAt == null) state.selectionBounds(list) else null
                            )
                        } else null
                        layout(placeable.width, placeable.height) {
                            if (pos != null) placeable.place(pos.first, pos.second)
                        }
                    }
                )
            }
        }
    }
}

private fun listHeight(state: FeedSelectionState): Float =
    state.listCoords?.takeIf { it.isAttached }?.size?.height?.toFloat() ?: 0f

/** Extends a selection that started as [start] (a word, a whole text) to the character at [pos], either way. */
private fun extendFrom(state: FeedSelectionState, start: FeedRange, pos: Offset, slopPx: Float) {
    val cur = state.anchorAt(pos, slopPx) ?: return
    state.set(
        when {
            state.compare(cur, start.start) < 0 -> FeedRange(cur, start.end)
            state.compare(cur, start.end) > 0 -> FeedRange(start.start, cur)
            else -> start
        }
    )
}

/** The handle under [pos] (list coordinates) and how far the finger is from the middle of its line. */
private fun hitHandle(state: FeedSelectionState, pos: Offset, px: GesturePx): Pair<DragHandle, Offset>? {
    val r = state.range ?: return null
    val c = state.listCoords?.takeIf { it.isAttached } ?: return null
    if (state.compare(r.start, r.end) >= 0) return null
    val viewport = Size(c.size.width.toFloat(), c.size.height.toFloat())

    fun distTo(p: AnchorPoint, hangsLeft: Boolean): Pair<Float, Offset> {
        val cx = if (hangsLeft) p.x - px.handleRadius else p.x + px.handleRadius
        val cy = p.bottom + px.handleRadius
        return hypot(pos.x - cx, pos.y - cy) to Offset(p.x - pos.x, (p.top + p.bottom) * 0.5f - pos.y)
    }

    var best: DragHandle? = null
    var bestDist = px.handleTouch
    var bestOffset = Offset.Zero
    state.point(r.start, isStart = true, within = c)?.takeIf { isHandleVisible(it, viewport) }?.let { sp ->
        val (d, off) = distTo(sp, hangsLeft = !sp.rtl)
        if (d <= bestDist) { bestDist = d; best = DragHandle.START; bestOffset = off }
    }
    state.point(r.end, isStart = false, within = c)?.takeIf { isHandleVisible(it, viewport) }?.let { ep ->
        val (d, off) = distTo(ep, hangsLeft = ep.rtl)
        if (d <= bestDist) { bestDist = d; best = DragHandle.END; bestOffset = off }
    }
    return best?.let { it to bestOffset }
}

/**
 * Waits (Initial pass, consuming nothing until it decides) for the pointer to go up ([TAP], consumed when [consumeTap])
 * or to move past [slop] or a second finger to come ([MOVED]).
 */
private suspend fun AwaitPointerEventScope.awaitTapOrMove(id: PointerId, slop: Float, consumeTap: Boolean): Int {
    val start = currentEvent.changes.firstOrNull { it.id == id }?.position
    while (true) {
        val ev = awaitPointerEvent(PointerEventPass.Initial)
        if (ev.changes.count { it.pressed } > 1) return MOVED
        val change: PointerInputChange = ev.changes.firstOrNull { it.id == id } ?: return MOVED
        if (!change.pressed) {
            if (consumeTap) change.consume()
            return TAP
        }
        if (start != null && (change.position - start).getDistance() > slop) return MOVED
    }
}

/** Every move of the pointer until it goes up, consumed (the list doesn't scroll, nothing under it is pressed). */
private suspend fun AwaitPointerEventScope.trackDrag(id: PointerId, onMove: (Offset) -> Unit) {
    while (true) {
        val ev = awaitPointerEvent(PointerEventPass.Initial)
        val change = ev.changes.firstOrNull { it.id == id } ?: break
        change.consume()
        if (!change.pressed) break
        onMove(change.position)
    }
}

private suspend fun AwaitPointerEventScope.consumeUntilUp(id: PointerId) {
    while (true) {
        val ev = awaitPointerEvent(PointerEventPass.Initial)
        val change = ev.changes.firstOrNull { it.id == id } ?: break
        change.consume()
        if (!change.pressed) break
    }
}

/** Where the Copy bar goes: above the selection, else below it, else at the top; at [menuAt] after a right-click. */
private fun barPosition(
    barW: Int,
    barH: Int,
    maxW: Int,
    maxH: Int,
    marginPx: Int,
    aboveGapPx: Int,
    belowGapPx: Int,
    menuAt: Offset?,
    bounds: androidx.compose.ui.geometry.Rect?
): Pair<Int, Int>? {
    if (maxW <= 0 || maxH <= 0) return null
    val maxX = (maxW - barW - marginPx).coerceAtLeast(marginPx)
    val maxY = (maxH - barH - marginPx).coerceAtLeast(marginPx)
    if (menuAt != null) {
        val x = (menuAt.x - barW / 2f).roundToInt().coerceIn(marginPx, maxX)
        val above = (menuAt.y - barH - aboveGapPx).roundToInt()
        val y = if (above >= marginPx) above else (menuAt.y + aboveGapPx).roundToInt().coerceIn(marginPx, maxY)
        return x to y
    }
    val b = bounds ?: return null
    val x = ((b.left + b.right) / 2f - barW / 2f).roundToInt().coerceIn(marginPx, maxX)
    val above = (b.top - barH - aboveGapPx).roundToInt()
    val below = (b.bottom + belowGapPx).roundToInt()
    val y = when {
        above >= marginPx -> above
        below <= maxY -> below
        else -> marginPx
    }
    return x to y
}

@Composable
private fun FeedCopyBar(onCopy: () -> Unit, onSelectAll: () -> Unit, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 4.dp,
        shadowElevation = 6.dp,
        border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
    ) {
        Row(modifier = Modifier.height(IntrinsicSize.Min), verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "Copy",
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier
                    .clickable(onClick = onCopy)
                    .padding(horizontal = 16.dp, vertical = 10.dp)
            )
            VerticalDivider(
                modifier = Modifier
                    .fillMaxHeight()
                    .padding(vertical = 8.dp)
                    .width(0.5.dp),
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
            )
            Text(
                text = "Select all",
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier
                    .clickable(onClick = onSelectAll)
                    .padding(horizontal = 16.dp, vertical = 10.dp)
            )
        }
    }
}
