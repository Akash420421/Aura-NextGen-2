package com.example.gemini.ui.settings.search

import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import com.example.gemini.ui.components.ZcodeAccent
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.hintText
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.gemini.data.jarvis.JarvisMcp
import com.example.gemini.theme.AppColors
import com.example.gemini.theme.ClaudeTerracotta
import com.example.gemini.theme.GeminiBlue
import com.example.gemini.ui.components.ClaudeAccent
import com.example.gemini.ui.components.CodexAccent
import com.example.gemini.ui.components.DirectApiAccent
import com.example.gemini.ui.components.DshAccent
import com.example.gemini.ui.components.LocalTalkBackOn
import com.example.gemini.ui.components.OpenCodeAccent
import com.example.gemini.ui.components.SearchAccent
import com.example.gemini.ui.components.a11yMinTouchTarget
import com.example.gemini.ui.components.talkBackFocusMark
import com.example.gemini.ui.settings.SettingsSection
import kotlinx.coroutines.launch
import org.json.JSONArray

/** Recent queries and recently opened settings, persisted on device. */
internal object SettingsSearchRecents {
    private const val MAX = 6
    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences("settings_search", Context.MODE_PRIVATE)

    private fun read(context: Context, key: String): List<String> = runCatching {
        val a = JSONArray(prefs(context).getString(key, "[]"))
        (0 until a.length()).map { a.getString(it) }
    }.getOrDefault(emptyList())

    private fun write(context: Context, key: String, list: List<String>) {
        prefs(context).edit().putString(key, JSONArray(list).toString()).apply()
    }

    fun queries(context: Context) = read(context, "queries")
    fun opened(context: Context) = read(context, "opened")

    fun addQuery(context: Context, q: String) {
        val t = q.trim()
        if (t.isEmpty()) return
        write(context, "queries", (listOf(t) + queries(context).filterNot { it.equals(t, ignoreCase = true) }).take(MAX))
    }

    fun removeQuery(context: Context, q: String) = write(context, "queries", queries(context) - q)
    fun clearQueries(context: Context) = write(context, "queries", emptyList())

    fun addOpened(context: Context, id: String) =
        write(context, "opened", (listOf(id) + opened(context).filter { it != id }).take(MAX))
}

@Stable
internal class SettingsSearchState(private val queryState: MutableState<TextFieldValue>, val list: LazyListState) {
    var query: TextFieldValue
        get() = queryState.value
        set(value) { queryState.value = value }

    /** The result opened last (its id), for TalkBack to go back onto when Back returns here. Read in effects only. */
    var lastOpenedId: String? = null
}

/** TalkBack names (see talkBackFocusMark): the search field, and a result row by its entry's id. */
private const val FIELD_MARK = "settings-search-field"
private fun resultMark(id: String) = "settings-search-result:$id"

@Composable
internal fun rememberSettingsSearchState(): SettingsSearchState {
    val query = rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue()) }
    val list = rememberLazyListState()
    return remember(query, list) { SettingsSearchState(query, list) }
}

@Composable
private fun topIcon(section: SettingsSection): Pair<ImageVector, Color> {
    val c = AppColors
    return when (section) {
        SettingsSection.THEMES -> Icons.Outlined.Palette to c.accentPink
        SettingsSection.APPEARANCE -> Icons.Outlined.Tune to c.accentAlt
        SettingsSection.HOME_SCREEN -> Icons.Outlined.Widgets to c.accentTeal
        SettingsSection.SERVERS -> Icons.Outlined.Dns to c.info
        SettingsSection.AGENTS -> Icons.Outlined.SmartToy to MaterialTheme.colorScheme.primary
        SettingsSection.CAPABILITIES -> Icons.Outlined.Tune to c.accentTeal
        SettingsSection.CONNECTORS -> Icons.Outlined.Hub to c.accentIndigo
        SettingsSection.VOICE_DICTATION -> Icons.Outlined.GraphicEq to c.accentTeal
        SettingsSection.PRIVACY -> Icons.Outlined.Lock to c.info
        SettingsSection.AGENT_MEMORY, SettingsSection.AGENT_HISTORY -> Icons.Outlined.Memory to c.accentIndigo
        SettingsSection.GLOBAL_CONTEXT -> Icons.Outlined.Rule to c.warning
        SettingsSection.ANTIGRAVITY, SettingsSection.AGY_CLI, SettingsSection.AGY_CLOUD ->
            Icons.Outlined.WorkspacePremium to GeminiBlue
        SettingsSection.CLAUDE, SettingsSection.CLAUDE_PAGE -> Icons.Outlined.Code to ClaudeAccent
        SettingsSection.OPENCODE, SettingsSection.OPENCODE_PAGE -> Icons.Outlined.CloudQueue to OpenCodeAccent
        SettingsSection.CODEX, SettingsSection.CODEX_PAGE -> Icons.Outlined.Psychology to CodexAccent
        SettingsSection.DSH, SettingsSection.DSH_PAGE -> Icons.Outlined.Terminal to DshAccent
        SettingsSection.ZCODE, SettingsSection.ZCODE_PAGE -> Icons.Outlined.Bolt to ZcodeAccent
        SettingsSection.SEARCH -> Icons.Outlined.Search to SearchAccent
        SettingsSection.API_KEY -> Icons.Outlined.VpnKey to DirectApiAccent
        SettingsSection.AGY_VOICE -> Icons.Outlined.RecordVoiceOver to GeminiBlue
        SettingsSection.TEAMS -> Icons.Outlined.Groups to c.accentIndigo
        SettingsSection.JARVIS, SettingsSection.JARVIS_PERMISSIONS, SettingsSection.JARVIS_CONTACTS,
        SettingsSection.JARVIS_WA_AUTO_REPLY, SettingsSection.JARVIS_AGENT, SettingsSection.JARVIS_PERSONALITY,
        SettingsSection.JARVIS_SETUP, SettingsSection.JARVIS_WAKE, SettingsSection.JARVIS_LISTEN,
        SettingsSection.JARVIS_VOICE, SettingsSection.JARVIS_TASKS, SettingsSection.JARVIS_APPROVALS,
        SettingsSection.JARVIS_SCREEN, SettingsSection.JARVIS_CHAT, SettingsSection.JARVIS_LIVE_API,
        SettingsSection.JARVIS_MEMORY -> Icons.Outlined.RecordVoiceOver to c.accentTeal
        SettingsSection.WEBVIEW_EXTENSIONS -> Icons.Outlined.Extension to c.accentAlt
        SettingsSection.SLASH_COMMANDS -> Icons.Outlined.Bolt to c.warning
        SettingsSection.MCP, SettingsSection.SKILLS_PLUGINS, SettingsSection.COMMANDS -> Icons.Outlined.Security to c.warning
        SettingsSection.TERMINAL -> Icons.Outlined.Terminal to c.accentIndigo
        SettingsSection.BACKUPS -> Icons.Outlined.Backup to c.info
        SettingsSection.DATA_PROTECTION -> Icons.Outlined.Security to c.success
        SettingsSection.PROJECT_CHECKPOINTS -> Icons.Outlined.History to c.info
        SettingsSection.CONNECT_PC -> Icons.Outlined.Computer to c.accentTeal
        SettingsSection.STEM_RENDERING -> Icons.Outlined.Science to c.accentTeal
        SettingsSection.DIAGNOSTICS -> Icons.Outlined.Speed to c.success
        SettingsSection.TERMUX_SUPPORT, SettingsSection.TERMUX_API -> Icons.Outlined.Cable to c.accentIndigo
        SettingsSection.X11_DESKTOP -> Icons.Outlined.DesktopWindows to c.accentIndigo
        SettingsSection.UTILITIES -> Icons.Outlined.Handyman to c.accentTeal
        SettingsSection.GITHUB -> Icons.Outlined.AccountTree to c.accentAlt
        SettingsSection.REA, SettingsSection.REA_GROUPS -> Icons.Outlined.BugReport to c.accentPink
        SettingsSection.ANDROID_DEV -> Icons.Outlined.Android to c.success
        SettingsSection.ADB_CONNECT, SettingsSection.ANDROID_AUTOMATION -> Icons.Outlined.PhoneAndroid to c.accentTeal
        SettingsSection.TROUBLESHOOT -> Icons.Outlined.HealthAndSafety to c.warning
        SettingsSection.ABOUT, SettingsSection.CHANGELOG -> Icons.Outlined.Info to c.accentAlt
        SettingsSection.DEVELOPER, SettingsSection.DEV_LOGS, SettingsSection.DEV_RUNTIME -> Icons.Outlined.DeveloperMode to c.accentIndigo
        else -> Icons.Outlined.Settings to MaterialTheme.colorScheme.primary
    }
}

/** Pill at the top of MainSettingsMenu; tapping opens SettingsSearchScreen. */
@Composable
fun SettingsSearchPill(onClick: () -> Unit) {
    val onSurface = MaterialTheme.colorScheme.onSurface
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 42.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(AppColors.card)
            .border(BorderStroke(1.dp, onSurface.copy(alpha = 0.08f)), RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(Icons.Outlined.Search, null, tint = onSurface.copy(alpha = 0.55f), modifier = Modifier.size(17.dp))
        Spacer(Modifier.width(8.dp))
        Text("Search settings", fontSize = 13.5.sp, color = onSurface.copy(alpha = 0.55f))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SettingsSearchScreen(
    state: SettingsSearchState,
    index: SettingsSearchIndex?,
    onOpen: (SettingsIndexEntry) -> Unit,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val onSurface = MaterialTheme.colorScheme.onSurface
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val query = state.query.text
    val listScope = rememberCoroutineScope()

    val setQuery: (TextFieldValue) -> Unit = { v ->
        val newText = v.text != state.query.text
        state.query = v
        val list = state.list
        if (newText && (list.firstVisibleItemIndex != 0 || list.firstVisibleItemScrollOffset != 0)) {
            listScope.launch { list.scrollToItem(0) }
        }
    }

    var recentTick by remember { mutableIntStateOf(0) }
    val recentQueries = remember(recentTick) { SettingsSearchRecents.queries(context) }
    val recentOpened = remember(recentTick, index) {
        SettingsSearchRecents.opened(context).mapNotNull { id -> index?.byId(id) }
    }
    val hits = remember(index, query) { index?.search(query).orEmpty() }
    val open: (SettingsIndexEntry) -> Unit = { e ->
        if (query.isNotBlank()) SettingsSearchRecents.addQuery(context, query)
        SettingsSearchRecents.addOpened(context, e.id)
        state.lastOpenedId = e.id
        keyboard?.hide()
        onOpen(e)
    }

    val talkBackOn = com.example.gemini.ui.components.rememberTalkBackOn()
    val view = LocalView.current
    val backFromResult = remember { SettingsSearchNav.takeBackToResults() }
    val talkBackToField: () -> Unit = {
        if (talkBackOn) listScope.launch {
            kotlinx.coroutines.delay(120)
            com.example.gemini.ui.components.moveTalkBackFocus(view, FIELD_MARK)
        }
    }

    LaunchedEffect(Unit) {
        val opened = state.lastOpenedId
        if (backFromResult && talkBackOn && opened != null) {
            kotlinx.coroutines.delay(260)
            if (com.example.gemini.ui.components.moveTalkBackFocus(view, resultMark(opened))) return@LaunchedEffect
        }
        if (!backFromResult) {
            runCatching { focus.requestFocus() }
            keyboard?.show()
        }
    }

    val skipCountOnce = remember { booleanArrayOf(backFromResult) }
    if (talkBackOn) {
        LaunchedEffect(query, index) {
            if (skipCountOnce[0]) {
                skipCountOnce[0] = false
                return@LaunchedEffect
            }
            if (query.isBlank() || index == null) return@LaunchedEffect
            kotlinx.coroutines.delay(700)
            @Suppress("DEPRECATION")
            view.announceForAccessibility(
                if (hits.isEmpty()) "Nothing found for “${query.trim()}”" else (if (hits.size == 1) "${hits.size} result" else "${hits.size} results")
            )
        }
    }

    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(start = 4.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onClose) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, "Close search", tint = onSurface)
            }
            Row(
                Modifier
                    .weight(1f)
                    .heightIn(min = 42.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(AppColors.card)
                    .border(BorderStroke(1.dp, onSurface.copy(alpha = 0.14f)), RoundedCornerShape(12.dp))
                    .padding(start = 12.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Outlined.Search, null, tint = onSurface.copy(alpha = 0.55f), modifier = Modifier.size(17.dp))
                Spacer(Modifier.width(8.dp))
                Box(Modifier.weight(1f).heightIn(min = 42.dp), contentAlignment = Alignment.CenterStart) {
                    if (query.isEmpty()) {
                        Text(
                            "Search settings",
                            fontSize = 13.5.sp,
                            color = onSurface.copy(alpha = 0.45f),
                            modifier = Modifier.clearAndSetSemantics { }
                        )
                    }
                    BasicTextField(
                        value = state.query,
                        onValueChange = setQuery,
                        singleLine = true,
                        textStyle = TextStyle(fontSize = 13.5.sp, color = onSurface),
                        cursorBrush = SolidColor(ClaudeTerracotta),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { hits.firstOrNull()?.let { open(it.entry) } }),
                        modifier = Modifier
                            .fillMaxWidth()
                            .focusRequester(focus)
                            .semantics { hintText = "Search settings" }
                            .then(if (talkBackOn) Modifier.talkBackFocusMark(FIELD_MARK) else Modifier)
                    )
                }
                if (query.isNotEmpty()) {
                    IconButton(onClick = { setQuery(TextFieldValue()); talkBackToField() }) {
                        Icon(Icons.Outlined.Close, "Clear search", tint = onSurface.copy(alpha = 0.6f), modifier = Modifier.size(19.dp))
                    }
                }
            }
        }
        HorizontalDivider(thickness = 0.8.dp, color = onSurface.copy(alpha = 0.08f))

        LazyColumn(
            Modifier.fillMaxSize(),
            state = state.list,
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (query.isBlank()) {
                if (recentQueries.isNotEmpty()) {
                    item(key = "rq") {
                        Column {
                            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                                SectionTitle("Recent searches", Modifier.weight(1f))
                                Box(
                                    Modifier
                                        .a11yMinTouchTarget(LocalTalkBackOn.current)
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable(role = Role.Button) {
                                            SettingsSearchRecents.clearQueries(context)
                                            recentTick++
                                            talkBackToField()
                                        }
                                        .semantics { contentDescription = "Clear recent searches" },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        "Clear",
                                        fontSize = 12.5.sp,
                                        color = ClaudeTerracotta,
                                        modifier = Modifier.clearAndSetSemantics { }.padding(horizontal = 8.dp, vertical = 4.dp)
                                    )
                                }
                            }
                            Spacer(Modifier.height(6.dp))
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                recentQueries.forEach { q ->
                                    Row(
                                        Modifier
                                            .clip(RoundedCornerShape(16.dp))
                                            .background(AppColors.card)
                                            .border(BorderStroke(1.dp, onSurface.copy(alpha = 0.06f)), RoundedCornerShape(16.dp))
                                            .clickable(onClickLabel = "Search") {
                                                setQuery(TextFieldValue(q, TextRange(q.length)))
                                                talkBackToField()
                                            }
                                            .padding(start = 12.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            q,
                                            fontSize = 13.sp,
                                            color = onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.widthIn(max = 180.dp)
                                        )
                                        Box(
                                            Modifier
                                                .a11yMinTouchTarget(LocalTalkBackOn.current)
                                                .size(28.dp)
                                                .clip(CircleShape)
                                                .clickable { SettingsSearchRecents.removeQuery(context, q); recentTick++ },
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Icon(Icons.Outlined.Close, "Remove $q", tint = onSurface.copy(alpha = 0.5f), modifier = Modifier.size(14.dp))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                if (recentOpened.isNotEmpty()) {
                    item(key = "ro") {
                        Column {
                            Spacer(Modifier.height(6.dp))
                            SectionTitle("Recently opened", Modifier.padding(horizontal = 4.dp))
                            Spacer(Modifier.height(6.dp))
                            ResultCard(recentOpened.map { SettingsHit(it, 0, emptyList()) }, showTop = true, onOpen = open)
                        }
                    }
                }
                if (recentQueries.isEmpty() && recentOpened.isEmpty()) {
                    item(key = "hint") {
                        Text(
                            "Search for any settings page, theme, MCP server, or toggle by name.",
                            fontSize = 13.sp,
                            color = onSurface.copy(alpha = 0.55f),
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 28.dp)
                        )
                    }
                }
            } else if (hits.isEmpty()) {
                item(key = "none") {
                    Column(Modifier.fillMaxWidth().padding(top = 40.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            "Nothing found for \"${query.trim()}\"",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = onSurface
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "Try another keyword such as theme, font, proxy, or logs.",
                            fontSize = 13.sp,
                            color = onSurface.copy(alpha = 0.55f)
                        )
                    }
                }
            } else {
                item(key = "count") {
                    Text(
                        if (hits.size == 1) "1 result" else "${hits.size} results",
                        fontSize = 11.5.sp,
                        color = onSurface.copy(alpha = 0.5f),
                        modifier = Modifier.padding(horizontal = 6.dp)
                    )
                }
                val groups = LinkedHashMap<SettingsSection, MutableList<SettingsHit>>()
                for (h in hits) groups.getOrPut(SettingsSearchData.top(h.entry.section)) { ArrayList() }.add(h)
                items(groups.entries.toList(), key = { "g" + it.key.name }) { (top, list) ->
                    Column {
                        val (icon, tint) = topIcon(top)
                        Row(
                            Modifier.padding(start = 6.dp, top = 6.dp, bottom = 6.dp).semantics(mergeDescendants = true) { heading() },
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(icon, null, tint = tint, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(7.dp))
                            Text(top.title, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = tint)
                        }
                        ResultCard(list, showTop = false, onOpen = open)
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionTitle(text: String, modifier: Modifier = Modifier) {
    Text(text, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = ClaudeTerracotta, modifier = modifier.semantics { heading() })
}

@Composable
private fun ResultCard(hits: List<SettingsHit>, showTop: Boolean, onOpen: (SettingsIndexEntry) -> Unit) {
    val shape = RoundedCornerShape(18.dp)
    val onSurface = MaterialTheme.colorScheme.onSurface
    Column(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(AppColors.card)
            .border(BorderStroke(1.dp, onSurface.copy(alpha = 0.06f)), shape)
    ) {
        hits.forEachIndexed { i, h ->
            ResultRow(h, showTop, onOpen)
            if (i < hits.lastIndex) {
                HorizontalDivider(Modifier.padding(start = 16.dp), thickness = 0.6.dp, color = onSurface.copy(alpha = 0.07f))
            }
        }
    }
}

private fun highlighted(text: String, ranges: List<IntRange>, color: Color): AnnotatedString = buildAnnotatedString {
    append(text)
    for (r in ranges) {
        if (r.first < 0 || r.last >= text.length) continue
        addStyle(SpanStyle(color = color, fontWeight = FontWeight.Bold), r.first, r.last + 1)
    }
}

private fun shownValue(v: Any?): String? = when (v) {
    null -> null
    is Boolean -> if (v) "On" else "Off"
    is Float, is Double -> (v as Number).toDouble().let { d ->
        if (d == Math.floor(d)) d.toLong().toString() else "%.2f".format(d).trimEnd('0')
    }
    else -> v.toString().takeIf { it.isNotBlank() }?.let { s ->
        if (s.matches(Regex("[A-Z_]+"))) s.lowercase().replace('_', ' ').replaceFirstChar { it.uppercase() } else s
    }?.take(22)
}

@Composable
private fun ResultRow(hit: SettingsHit, showTop: Boolean, onOpen: (SettingsIndexEntry) -> Unit) {
    val e = hit.entry
    val onSurface = MaterialTheme.colorScheme.onSurface
    val scope = rememberCoroutineScope()
    val place = if (showTop) e.path else e.path.substringAfter(" › ", "")
    val jarvis = e.jarvis
    val isSwitch = remember(jarvis) { jarvis != null && runCatching { JarvisMcp.searchIsSwitch(jarvis) }.getOrDefault(false) }
    var refresh by remember { mutableIntStateOf(0) }
    val value by produceState<Any?>(null, jarvis, refresh) {
        value = jarvis?.let { runCatching { JarvisMcp.searchValue(it) }.getOrNull() }
    }
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClickLabel = "Open") { onOpen(e) }
            .then(if (LocalTalkBackOn.current) Modifier.talkBackFocusMark(resultMark(e.id)) else Modifier)
            .heightIn(min = 56.dp)
            .padding(start = 16.dp, end = 10.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                highlighted(e.title, hit.ranges, ClaudeTerracotta),
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
                color = onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            if (place.isNotBlank()) {
                Text(place, fontSize = 11.5.sp, color = onSurface.copy(alpha = 0.5f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            e.hint?.takeIf { it.isNotBlank() }?.let {
                Text(
                    it,
                    fontSize = 12.sp,
                    color = onSurface.copy(alpha = 0.6f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 1.dp)
                )
            }
        }
        Spacer(Modifier.width(8.dp))
        val v = value
        when {
            isSwitch && v is Boolean -> Switch(
                checked = v,
                onCheckedChange = { on -> scope.launch { JarvisMcp.searchSet(jarvis!!, on.toString()); refresh++ } },
                modifier = Modifier.semantics { contentDescription = e.title }
            )
            else -> {
                shownValue(v)?.let {
                    Text(it, fontSize = 12.5.sp, color = onSurface.copy(alpha = 0.55f), maxLines = 1, modifier = Modifier.widthIn(max = 110.dp))
                }
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = onSurface.copy(alpha = 0.35f), modifier = Modifier.size(20.dp))
            }
        }
    }
}
