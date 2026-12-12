package com.example.gemini.ui.components

import android.view.accessibility.AccessibilityManager
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.SheetState
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState

/*
 * TalkBack / keyboard helpers. They only add semantics and focus rules: nothing is drawn differently and touch works
 * as before. Compose builds the semantics tree only while an accessibility service asks for it, so without TalkBack
 * these cost nothing.
 */

/**
 * For a screen kept alive while another is shown (drawn with alpha 0 and moved off-screen): while [visible] is false,
 * TalkBack can't reach anything inside it and keyboard Tab / arrow keys don't walk into it. A requestFocus from code
 * still goes through (the screens hand the keyboard over to each other that way).
 *
 * Put it LAST in the modifier chain: only its tail changes when [visible] does, so the nodes before it stay as they are.
 */
@OptIn(ExperimentalComposeUiApi::class)
fun Modifier.hiddenWhileOffscreen(visible: Boolean): Modifier =
    this
        .focusProperties {
            onEnter = {
                if (!visible && requestedFocusDirection != FocusDirection.Enter) cancelFocusChange()
            }
        }
        .focusGroup()
        .then(if (visible) Modifier else Modifier.clearAndSetSemantics { })

/**
 * On a settings-style row (label + description + a Switch or Checkbox; pass Role.Checkbox for the latter): TalkBack reads the whole row as
 * ONE item ("Show message stats, token counts…, On, Switch") and double-tap toggles it. Pair it with
 * [mergedIntoRow] on the control itself so it isn't a second stop. Touch is untouched: the row doesn't become tappable.
 *
 * Don't use it on a row that already has `.clickable` / `.toggleable` (that already is one item with its own action).
 */
fun Modifier.toggleRowSemantics(
    checked: Boolean,
    onCheckedChange: ((Boolean) -> Unit)?,
    role: Role = Role.Switch,
    enabled: Boolean = true
): Modifier = semantics(mergeDescendants = true) {
    this.role = role
    toggleableState = ToggleableState(checked)
    if (!enabled || onCheckedChange == null) disabled()
    if (onCheckedChange != null) onClick { if (enabled) onCheckedChange(!checked); enabled }
}

/** On the Switch / Checkbox inside a row that has [toggleRowSemantics]: hidden from TalkBack, still works by touch. */
fun Modifier.mergedIntoRow(): Modifier = clearAndSetSemantics { }

/**
 * On a terminal extra key (they react to raw touch, so TalkBack had nothing to double-tap): reads its full name
 * ("Page up", not "PGUP"), double-tap presses it, and a sticky key (CTRL / ALT: the ones with [onLongClick]) also says
 * Off / Active / Locked and offers "Lock or unlock" in TalkBack's actions menu. TalkBack speaks the new state by itself
 * when it changes.
 */
fun Modifier.terminalKeySemantics(
    label: String,
    isActive: Boolean,
    isLocked: Boolean,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)?,
    /** The key's swipe-up key (Termux's popup): an action in TalkBack's actions menu. */
    popupLabel: String? = null,
    onPopup: (() -> Unit)? = null
): Modifier = clearAndSetSemantics {
    contentDescription = terminalKeySpokenName(label)
    role = Role.Button
    if (popupLabel != null && onPopup != null) {
        customActions = listOf(
            CustomAccessibilityAction("Swipe up: ${terminalKeySpokenName(popupLabel)}") { onPopup(); true }
        )
    }
    if (onLongClick != null) {
        stateDescription = when {
            isLocked -> "Locked"
            isActive -> "Active for the next key"
            else -> "Off"
        }
        onLongClick(label = "Lock or unlock") { onLongClick(); true }
    }
    onClick { onClick(); true }
}

/** What TalkBack says for a terminal key's label: symbols and abbreviations become words. */
private fun terminalKeySpokenName(label: String): String = when (label) {
    "ESC" -> "Escape"
    "/" -> "Slash"
    "-" -> "Dash"
    "HOME" -> "Home"
    "END" -> "End"
    "↑" -> "Up arrow"
    "↓" -> "Down arrow"
    "←" -> "Left arrow"
    "→" -> "Right arrow"
    "↹", "TAB" -> "Tab"
    "PGUP", "PGUP" -> "Page up"
    "PGDN", "PGDN" -> "Page down"
    "CTRL", "CTRL", "CTRL" -> "Control"
    "ALT", "ALT", "ALT" -> "Alt"
    "SHIFT" -> "Shift"
    "↲", "ENTER" -> "Enter"
    "⌫", "BKSP" -> "Backspace"
    "⌦", "DEL" -> "Delete"
    "INS" -> "Insert"
    "␣", "SPACE" -> "Space"
    "☰", "DRAWER" -> "Sessions menu"
    "⌨", "KEYBOARD" -> "Keyboard"
    "⎘", "PASTE" -> "Paste"
    else -> label
}

/**
 * True while TalkBack (touch exploration) is on; updates when it's switched on or off while the screen is showing.
 * For things that should only change under TalkBack (bigger touch targets, extra semantics nodes).
 */
@Composable
fun rememberTalkBackOn(): Boolean {
    val context = LocalContext.current
    val manager = remember(context) {
        context.getSystemService(android.content.Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
    }
    var on by remember(manager) { mutableStateOf(manager?.isTouchExplorationEnabled == true) }
    DisposableEffect(manager) {
        val listener = AccessibilityManager.TouchExplorationStateChangeListener { enabled -> on = enabled }
        manager?.addTouchExplorationStateChangeListener(listener)
        on = manager?.isTouchExplorationEnabled == true
        onDispose { manager?.removeTouchExplorationStateChangeListener(listener) }
    }
    return on
}

/**
 * [rememberTalkBackOn] read once at the activity's root (MainActivity, the floating chat window) and handed down, for
 * rows and list items that need it: `Modifier.a11yMinTouchTarget(LocalTalkBackOn.current)`. One listener for the whole
 * app instead of one per item; elsewhere (other activities) it stays false, so nothing changes there.
 */
val LocalTalkBackOn = compositionLocalOf { false }

/** The name [talkBackFocusMark] gives a node, for [moveTalkBackFocus] to find it by. */
private val TalkBackFocusMarkKey = SemanticsPropertyKey<String>("AntigemTalkBackFocusMark")
private var SemanticsPropertyReceiver.focusMark by TalkBackFocusMarkKey

/**
 * Names this node for [moveTalkBackFocus]. Semantics only: nothing is drawn differently and touch is untouched; add it
 * only while TalkBack is on (`if (talkBackOn) Modifier.talkBackFocusMark(…) else Modifier`) so it isn't there otherwise.
 */
fun Modifier.talkBackFocusMark(mark: String): Modifier = semantics { focusMark = mark }

/**
 * Puts TalkBack on the node named [mark] by [talkBackFocusMark] (or on the item it is part of: the row TalkBack reads as
 * one; for a wrapper around a row, the first item inside it), and TalkBack reads it out. For when what TalkBack was on
 * goes away: a search result that opened its page, a button that hides itself once pressed. Call it on the main thread,
 * once that node is on screen. False when TalkBack is off or the node isn't there: say something instead then.
 */
fun moveTalkBackFocus(view: android.view.View, mark: String): Boolean {
    val owner = (view as? androidx.compose.ui.node.RootForTest)?.semanticsOwner ?: return false
    return try {
        val target = findMarked(owner.unmergedRootSemanticsNode, mark)?.let { talkBackItemFor(it) }
        target != null && !target.isRoot && view.accessibilityNodeProvider?.performAction(
            target.id, android.view.accessibility.AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null
        ) == true
    } catch (e: Exception) {
        false
    }
}

private fun findMarked(node: SemanticsNode, mark: String): SemanticsNode? {
    if (node.config.getOrNull(TalkBackFocusMarkKey) == mark) return node
    for (child in node.children) findMarked(child, mark)?.let { return it }
    return null
}

/** What TalkBack stops on for [marked]: the closest node that reads its insides as one item, else the first one inside. */
private fun talkBackItemFor(marked: SemanticsNode): SemanticsNode? {
    var n: SemanticsNode? = marked
    while (n != null) {
        if (n.config.isMergingSemanticsOfDescendants) return n
        n = n.parent
    }
    return firstItemIn(marked)
}

private fun firstItemIn(node: SemanticsNode): SemanticsNode? {
    val c = node.config
    if (c.isMergingSemanticsOfDescendants || c.contains(SemanticsProperties.Text) ||
        c.contains(SemanticsProperties.EditableText) || c.contains(SemanticsProperties.ContentDescription)
    ) return node
    for (child in node.children) firstItemIn(child)?.let { return it }
    return null
}

/**
 * At least 48 × 48dp while [talkBackOn]; nothing changes otherwise. Put it BEFORE size() / height() in the chain
 * (size() then gives way to it). Icons keep their size; a button's press highlight or a key's background grows with
 * it. Pass the result of one [rememberTalkBackOn] per screen, not one per button. [minSize]: for content drawn with a
 * scaled LocalDensity (the floating switcher's size setting), pass 48dp divided by that scale so it is 48dp on screen.
 */
fun Modifier.a11yMinTouchTarget(talkBackOn: Boolean, minSize: Dp = 48.dp): Modifier =
    if (talkBackOn) this.sizeIn(minWidth = minSize, minHeight = minSize) else this

/**
 * A bottom sheet's state that opens at full height while TalkBack is on (half-open sheets need a two-finger drag under
 * TalkBack, and part of the list starts off-screen) and at half height as before otherwise. Read once when the sheet
 * opens: turning TalkBack on or off while a sheet is open doesn't rebuild it.
 *
 * Not rememberModalBottomSheetState: its half-open stop disappears when the sheet gets shorter than half the window,
 * and if that happens while the sheet is animating there, Material3 1.5 is left with no offset and crashes
 * ("AnchoredDraggableState was not initialized correctly"). This state always keeps the half-open stop (for a short
 * sheet it sits where Expanded is), so it looks the same but can't lose its target.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun rememberSheetStateFullUnderTalkBack(): SheetState {
    val context = LocalContext.current
    val talkBackOn = remember {
        (context.getSystemService(android.content.Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager)
            ?.isTouchExplorationEnabled == true
    }
    return rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = if (talkBackOn) setOf(SheetValue.Hidden, SheetValue.Expanded)
        else setOf(SheetValue.Hidden, SheetValue.PartiallyExpanded, SheetValue.Expanded),
    )
}

/**
 * True while the pages are covered by something drawn over all of them (the page overview): MainActivity provides it
 * around the pages. [HideFromTalkBackWhile] hides its view then too; other native views read it themselves (the
 * browser's WebView).
 */
val LocalCoveredForTalkBack = compositionLocalOf { false }

/**
 * A native View shown through AndroidView (the terminal, the code editor): Compose's semantics don't reach inside it, so
 * while [hidden] (a drawer or panel drawn over it, or its screen hidden) or [LocalCoveredForTalkBack] it is taken out
 * of TalkBack's reach here, with everything inside it. Nothing is drawn differently.
 */
@Composable
fun HideFromTalkBackWhile(view: android.view.View?, hidden: Boolean) {
    val hide = hidden || LocalCoveredForTalkBack.current
    DisposableEffect(view, hide) {
        view?.importantForAccessibility =
            if (hide) android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            else android.view.View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        onDispose { }
    }
}

/**
 * What TalkBack says for a git file's status letter ("Modified", not "M"). The bridge sends "U" for an untracked file
 * (the Untracked list: pass [untracked]) while git's own "U" in the staged / changes lists is a conflict; a commit's
 * files can carry a score ("R100"), so only the first letter counts.
 */
fun gitStatusSpokenName(status: String, untracked: Boolean = false): String = when (status.firstOrNull()) {
    'M' -> "Modified"
    'A' -> "Added"
    'D' -> "Deleted"
    'R' -> "Renamed"
    'C' -> "Copied"
    'T' -> "Type changed"
    '?' -> "Untracked"
    'U' -> if (untracked) "Untracked" else "Conflict"
    else -> status
}

/**
 * On a terminal: "Read terminal output" in TalkBack's actions menu (TalkBack itself only gets the rows on screen). It
 * hands [onRead] the whole output, scrollback included, with wrapped lines joined back (its last 2000 lines at most),
 * to show as selectable text. An accessibility action only: nothing changes on screen or for touch.
 */
fun com.termux.view.TerminalView.addReadOutputA11yAction(onRead: (String) -> Unit) {
    androidx.core.view.ViewCompat.addAccessibilityAction(this, "Read terminal output") { view, _ ->
        val text = (view as com.termux.view.TerminalView).currentSession?.emulator?.screen
            ?.getTranscriptTextWithFullLinesJoined()?.trimEnd() ?: ""
        val lines = text.lines()
        onRead(if (lines.size > 2000) lines.takeLast(2000).joinToString("\n") else text)
        true
    }
}
