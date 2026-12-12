package com.example.gemini.ui.homescreen

import android.os.Build
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Box
import androidx.compose.material.icons.outlined.CheckBox
import androidx.compose.material.icons.outlined.CheckBoxOutlineBlank
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.foundation.selection.selectable
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.ArrowDownward
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.semantics.Role
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Chat
import androidx.compose.material.icons.outlined.AppShortcut
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.outlined.TouchApp
import androidx.compose.material.icons.outlined.Widgets
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.gemini.data.homescreen.HomeAction
import com.example.gemini.data.homescreen.HomeChat
import com.example.gemini.data.homescreen.HomeLinks
import com.example.gemini.data.homescreen.HomePrefs
import com.example.gemini.data.homescreen.HomeScripts
import com.example.gemini.data.homescreen.HomeShortcuts
import com.example.gemini.data.homescreen.HomeSnapshot
import com.example.gemini.domain.model.AgentKind
import com.example.gemini.ui.chat.ChatViewModelHolder
import com.example.gemini.ui.components.AppToastHelper
import com.example.gemini.ui.components.ChatToastType
import com.example.gemini.ui.components.mergedIntoRow
import com.example.gemini.ui.components.toggleRowSemantics
import kotlinx.coroutines.flow.MutableStateFlow
import com.example.gemini.ui.settings.SettingsSection
import com.example.gemini.ui.settings.search.SearchableSetting
import com.example.gemini.ui.settings.search.searchableSetting

/**
 * Settings → Home screen: Aura AI's widgets, shortcuts (pages, new chats, one chat, scripts), the app icon's menu and
 * how the widgets look.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HomeScreenSettingsCard(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    remember { HomePrefs.init(context); HomeSnapshot.load(context) }
    val snap by HomeSnapshot.state.collectAsState()
    val enabledFlow = remember { ChatViewModelHolder.peek()?.enabledAgents ?: MutableStateFlow(snap?.enabledAgents?.toSet() ?: AgentKind.entries.toSet()) }
    val enabled by enabledFlow.collectAsState()
    val recentOn by HomePrefs.recentInMenu.collectAsState()
    val colors by HomePrefs.colors.collectAsState()
    val opacity by HomePrefs.opacity.collectAsState()
    val hideTitles by HomePrefs.hideTitles.collectAsState()
    val scriptsTick by HomeScripts.changes.collectAsState()
    val scriptList = remember(scriptsTick) { HomeScripts.listing(context) }
    val scripts = scriptList.scripts
    var readingScripts by remember { mutableStateOf(false) }
    var addingScript by remember { mutableStateOf(false) }
    // how many of each widget are placed: counted again whenever this page comes back
    var counts by remember { mutableStateOf(WidgetKind.entries.associateWith { HomeWidgets.count(context, it) }) }
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val obs = LifecycleEventObserver { _, e ->
            if (e == Lifecycle.Event.ON_RESUME) {
                counts = WidgetKind.entries.associateWith { HomeWidgets.count(context, it) }
                HomeScripts.touch()
            }
        }
        owner.lifecycle.addObserver(obs)
        onDispose { owner.lifecycle.removeObserver(obs) }
    }
    // the chat picker for a chat icon is open
    var pickingChat by remember { mutableStateOf(false) }
    var askNewKey by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val canPinWidgets = HomeWidgets.canPin(context)

    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SearchableSetting(SettingsSection.HOME_SCREEN, "Widgets", hint = "Live Aura AI on your home screen: chats update while the agents work, even with the app in the background.", keywords = "launcher add pin live") {
            Section(Icons.Outlined.Widgets, "Widgets") {
                Hint("Live Aura AI on your home screen: chats update while the agents work, even with the app in the background.")
                Spacer(Modifier.height(8.dp))
                WidgetKind.entries.forEach { k ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(k.title, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                                val n = counts[k] ?: 0
                                if (n > 0) {
                                    Spacer(Modifier.width(8.dp))
                                    Surface(shape = RoundedCornerShape(50), color = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)) {
                                        Text(if (n == 1) "On home screen" else "$n on home screen", fontSize = 10.5.sp, color = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 1.dp))
                                    }
                                }
                            }
                            Text(k.description, fontSize = 12.sp, color = subtle())
                        }
                        Spacer(Modifier.width(8.dp))
                        if (canPinWidgets) {
                            OutlinedButton(onClick = { HomeWidgets.pin(context, k) }) { Text("Add") }
                        }
                    }
                }
                if (!canPinWidgets) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "To add one: long-press an empty spot on your home screen → Widgets → Aura AI.",
                        fontSize = 12.5.sp, color = MaterialTheme.colorScheme.primary
                    )
                } else {
                    Hint("Or: long-press the home screen → Widgets → Aura AI. On Android 12+, long-press a widget to change it.")
                }
            }
        }

        SearchableSetting(SettingsSection.HOME_SCREEN, "Shortcuts", hint = "An icon that opens one thing in one tap. Android asks before adding each one.", keywords = "launcher icon pin quick") {
            Section(Icons.Outlined.AppShortcut, "Shortcuts") {
                Hint("An icon that opens one thing in one tap. Android asks before adding each one.")
                Spacer(Modifier.height(10.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                    HomeAction.entries.filter { it.availableFor(enabled) }.forEach { a ->
                        Column(
                            Modifier.width(74.dp).clickable { HomeShortcuts.pinAction(context, a) }.padding(vertical = 4.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            ActionDisc(a, 44)
                            Text(a.label, fontSize = 11.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
                                modifier = Modifier.padding(top = 4.dp))
                        }
                    }
                }
            }
        }

        SearchableSetting(SettingsSection.HOME_SCREEN, "A chat on the home screen", hint = "An icon that opens one chat right away, like the ChatGPT and Claude apps. It has the agent's color and the chat's initials, follows renames, and greys out if the chat is deleted.", keywords = "pin shortcut icon conversation") {
            Section(Icons.AutoMirrored.Outlined.Chat, "A chat on the home screen") {
                Hint(
                    "An icon that opens one chat right away, like the ChatGPT and Claude apps. It has the agent's color and the chat's initials, follows renames, and greys out if the chat is deleted."
                )
                Spacer(Modifier.height(8.dp))
                OutlinedButton(onClick = { pickingChat = true }) { Text("Choose a chat") }
                Spacer(Modifier.height(4.dp))
                Hint("Also: ⋮ on a chat in the sidebar → Add to home screen, or long-press a chat's title at the top of the chat.")
            }
        }

        SearchableSetting(SettingsSection.HOME_SCREEN, "App icon menu", keywords = "long press launcher shortcuts") {
            Section(Icons.Outlined.TouchApp, "App icon menu") {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.searchableSetting(
                        SettingsSection.HOME_SCREEN, "Newest chats", hint = "Long-press the Aura AI icon: your 3 newest chats, next to Voice call. Drag one out to keep it on the home screen.", keywords = "recent app icon menu"
                    ).toggleRowSemantics(recentOn, { HomePrefs.setRecentInMenu(it) })
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Newest chats", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                        Hint("Long-press the Aura AI icon: your 3 newest chats, next to Voice call. Drag one out to keep it on the home screen.")
                    }
                    Switch(checked = recentOn, onCheckedChange = { HomePrefs.setRecentInMenu(it) }, modifier = Modifier.mergedIntoRow())
                }
            }
        }

        SearchableSetting(SettingsSection.HOME_SCREEN, "Scripts (~/.shortcuts)", hint = "Like Termux:Widget: files in ~/.shortcuts open a terminal tab that runs them, files in ~/.shortcuts/tasks run in the background and notify you when they end, and ~/.shortcuts/icons/<name>.png becomes the icon of <name>'s shortcut. Scripts kept elsewhere in your home work through a link: Add a script, or ln -s ~/scripts/backup.sh ~/.shortcuts/. The first line picks the interpreter (#!/usr/bin/env python3), otherwise bash. Files on shared storage never run: other apps could change them.", keywords = "termux widget bash tasks") {
            Section(Icons.Outlined.Terminal, "Scripts (~/.shortcuts)") {
                Hint("Like Termux:Widget: files in ~/.shortcuts open a terminal tab that runs them, files in ~/.shortcuts/tasks run in the background and notify you when they end, and ~/.shortcuts/icons/<name>.png becomes the icon of <name>'s shortcut. Scripts kept elsewhere in your home work through a link: Add a script, or ln -s ~/scripts/backup.sh ~/.shortcuts/. The first line picks the interpreter (#!/usr/bin/env python3), otherwise bash. Files on shared storage never run: other apps could change them.")
                Spacer(Modifier.height(6.dp))
                when {
                    scriptList.error != null -> Text(
                        "Could not read ~/.shortcuts: ${scriptList.error}",
                        fontSize = 12.5.sp, color = MaterialTheme.colorScheme.error
                    )
                    scriptList.read && !scriptList.hasFolder -> OutlinedButton(onClick = {
                        scope.launch {
                            if (HomeScripts.ensureFolders(context)) {
                                AppToastHelper.showToast("Made ~/.shortcuts and ~/.shortcuts/tasks", ChatToastType.SUCCESS)
                                HomeWidgets.refreshScripts(context)
                            } else {
                                AppToastHelper.showToast("Set up the terminal first", ChatToastType.INFO)
                            }
                        }
                    }) { Text("Make the folders") }
                    scripts.isEmpty() -> Text("No scripts yet.", fontSize = 12.5.sp, color = subtle())
                }
                val menuIds by HomePrefs.menuScripts.collectAsState()
                // the app icon's long-press menu exists from Android 7.1
                val hasIconMenu = Build.VERSION.SDK_INT >= 25
                val sortBy by HomePrefs.scriptsSort.collectAsState()
                val sortDesc by HomePrefs.scriptsSortDesc.collectAsState()
                // name = Termux:Widget's order (files before folders, 2 before 10); ties keep it (sortedBy is stable)
                val shownScripts = remember(scripts, sortBy, sortDesc) {
                    when (sortBy) {
                        HomePrefs.SORT_DATE -> if (sortDesc) scripts.sortedByDescending { it.modified } else scripts.sortedBy { it.modified }
                        HomePrefs.SORT_SIZE -> if (sortDesc) scripts.sortedByDescending { it.size } else scripts.sortedBy { it.size }
                        else -> if (sortDesc) scripts.reversed() else scripts
                    }
                }
                if (scripts.size > 1) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                        listOf(
                            HomePrefs.SORT_NAME to "Name",
                            HomePrefs.SORT_DATE to "Date",
                            HomePrefs.SORT_SIZE to "Size"
                        ).forEach { (id, label) ->
                            FilterChip(selected = sortBy == id, onClick = { HomePrefs.setScriptsSort(id, sortDesc) }, label = { Text(label) })
                        }
                        FilterChip(
                            selected = false,
                            onClick = { HomePrefs.setScriptsSort(sortBy, !sortDesc) },
                            leadingIcon = { Icon(if (sortDesc) Icons.Outlined.ArrowDownward else Icons.Outlined.ArrowUpward, null, Modifier.size(16.dp)) },
                            label = {
                                Text(
                                    when (sortBy) {
                                        HomePrefs.SORT_DATE -> if (sortDesc) "Newest first" else "Oldest first"
                                        HomePrefs.SORT_SIZE -> if (sortDesc) "Largest first" else "Smallest first"
                                        else -> if (sortDesc) "Z to A" else "A to Z"
                                    }
                                )
                            }
                        )
                    }
                }
                shownScripts.forEach { s ->
                    val inMenu = HomeShortcuts.scriptShortcutId(s) in menuIds
                    var moreOpen by remember(s.path) { mutableStateOf(false) }
                    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(s.label, fontWeight = FontWeight.Medium, fontSize = 13.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                (if (s.background) "In the background" else "In a terminal tab") +
                                    if (inMenu) " · " + "App icon menu" else "",
                                fontSize = 11.5.sp, color = subtle()
                            )
                        }
                        TextButton(onClick = { scope.launch { HomeShortcuts.pinScript(context, s) } }) { Text("Add icon") }
                        if (hasIconMenu || s.link) {
                            Box {
                                IconButton(onClick = { moreOpen = true }) {
                                    Icon(Icons.Outlined.MoreVert, "More for ${s.label}")
                                }
                                DropdownMenu(expanded = moreOpen, onDismissRequest = { moreOpen = false }) {
                                    if (hasIconMenu) {
                                        DropdownMenuItem(
                                            text = { Text("In app icon menu") },
                                            leadingIcon = {
                                                Icon(if (inMenu) Icons.Outlined.CheckBox else Icons.Outlined.CheckBoxOutlineBlank, null)
                                            },
                                            onClick = {
                                                moreOpen = false
                                                if (!HomeShortcuts.setInMenu(context, s, !inMenu)) {
                                                    AppToastHelper.showToast(
                                                        "Up to ${HomeShortcuts.MENU_SCRIPTS_MAX} scripts fit in the app icon menu", ChatToastType.INFO
                                                    )
                                                }
                                            }
                                        )
                                    }
                                    if (s.link) {
                                        // a link added here (or by ln -s): only the link goes, the script stays
                                        DropdownMenuItem(
                                            text = { Text("Remove") },
                                            onClick = {
                                                moreOpen = false
                                                scope.launch {
                                                    if (HomeScripts.removeLink(context, s)) {
                                                        AppToastHelper.showToast("Removed ${s.label} (the script itself is still there)", ChatToastType.SUCCESS)
                                                        HomeWidgets.refreshScripts(context)
                                                    } else {
                                                        AppToastHelper.showToast("Could not remove ${s.label}", ChatToastType.ERROR)
                                                    }
                                                }
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                if (scriptList.hasFolder) {
                    Spacer(Modifier.height(4.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (scriptList.hasFolder) {
                            OutlinedButton(onClick = { addingScript = true }) { Text("Add a script") }
                            Spacer(Modifier.width(4.dp))
                        }
                        IconButton(onClick = {
                            scope.launch {
                                readingScripts = true
                                HomeScripts.refresh(context)
                                HomeWidgets.refreshScripts(context)
                                readingScripts = false
                            }
                        }) { Icon(Icons.Outlined.Refresh, "Look again") }
                        Hint("Added or renamed scripts? Look again (the widget has ⟳ too).")
                    }
                }
                if (Build.VERSION.SDK_INT >= 30 && scriptList.hasFolder) {
                    Spacer(Modifier.height(6.dp))
                    Hint("Device controls (Android 11+): your scripts can also be buttons in Quick Settings → Device controls (add the tile with ✏️ if it's missing), then Add controls → Aura AI. Running one needs the phone unlocked.")
                }
            }
        }

        SearchableSetting(SettingsSection.HOME_SCREEN, "Widget look", keywords = "colors background opacity glass") {
            Section(Icons.Outlined.Palette, "Widget look") {
                Text("Colors", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = colors == HomePrefs.COLORS_APP, onClick = { HomePrefs.setColors(HomePrefs.COLORS_APP); HomeWidgets.refreshAll(context) },
                        label = { Text("Aura AI theme") })
                    if (Build.VERSION.SDK_INT >= 31) {
                        FilterChip(selected = colors == HomePrefs.COLORS_WALLPAPER, onClick = { HomePrefs.setColors(HomePrefs.COLORS_WALLPAPER); HomeWidgets.refreshAll(context) },
                            label = { Text("Wallpaper colors") })
                    }
                }
                Spacer(Modifier.height(6.dp))
                Text("Background", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(100 to "Solid", 85 to "Glass", 60 to "Clear").forEach { (v, label) ->
                        FilterChip(selected = opacity == v, onClick = { HomePrefs.setOpacity(v); HomeWidgets.refreshAll(context) }, label = { Text(label) })
                    }
                }
                Spacer(Modifier.height(6.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.searchableSetting(
                        SettingsSection.HOME_SCREEN, "Hide chat names", hint = "Widgets show \"Claude Code chat\" and no reply text, for a home screen others can see.", keywords = "privacy titles widget"
                    ).toggleRowSemantics(hideTitles, { HomePrefs.setHideTitles(it); HomeWidgets.refreshAll(context) })
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Hide chat names", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                        Hint("Widgets show \"Claude Code chat\" and no reply text, for a home screen others can see.")
                    }
                    Switch(checked = hideTitles, onCheckedChange = { HomePrefs.setHideTitles(it); HomeWidgets.refreshAll(context) }, modifier = Modifier.mergedIntoRow())
                }
            }
        }

        SearchableSetting(SettingsSection.HOME_SCREEN, "Link key", hint = "Shortcuts and widgets carry a key only Aura AI knows, so other apps can't run your scripts or start Jarvis or a call through them. If you think a shortcut leaked, make a new key: Aura AI's shortcuts and widgets get it at once.", keywords = "security new reset leaked") {
            Section(Icons.Outlined.Key, "Link key") {
                Hint("Shortcuts and widgets carry a key only Aura AI knows, so other apps can't run your scripts or start Jarvis or a call through them. If you think a shortcut leaked, make a new key: Aura AI's shortcuts and widgets get it at once.")
                Spacer(Modifier.height(8.dp))
                OutlinedButton(onClick = { askNewKey = true }) { Text("New key") }
            }
        }
    }

    if (askNewKey) {
        AlertDialog(
            onDismissRequest = { askNewKey = false },
            title = { Text("Make a new key for home-screen links?", fontSize = 18.sp) },
            text = { Text("Shortcuts and widgets on Android 8 and newer are updated right away. Shortcuts added on Android 7 stop working until you add them again.") },
            confirmButton = {
                TextButton(onClick = {
                    askNewKey = false
                    scope.launch {
                        withContext(Dispatchers.IO) { HomeLinks.resetKey(context.applicationContext) }
                        AppToastHelper.showToast("New key made: shortcuts and widgets were updated.", ChatToastType.SUCCESS)
                    }
                }) { Text("New key") }
            },
            dismissButton = { TextButton(onClick = { askNewKey = false }) { Text("Cancel") } }
        )
    }

    if (addingScript) {
        AddScriptDialog(onDismiss = { addingScript = false }) { name ->
            addingScript = false
            AppToastHelper.showToast("$name is on the Scripts widget now", ChatToastType.SUCCESS)
            HomeWidgets.refreshScripts(context)
        }
    }

    if (pickingChat) {
        ChatPickerDialog(
            title = "Which chat should get an icon?",
            chats = snap?.chats.orEmpty(),
            onDismiss = { pickingChat = false }
        ) { c ->
            pickingChat = false
            HomeShortcuts.pinChat(context, c.id, c.agentKind, c.title)
        }
    }
}

@Composable
private fun ChatPickerDialog(title: String, chats: List<HomeChat>, onDismiss: () -> Unit, onPick: (HomeChat) -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title, fontSize = 18.sp) },
        text = {
            if (chats.isEmpty()) {
                Text("No chats yet.")
            } else {
                LazyColumn(Modifier.heightIn(max = 440.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    items(chats, key = { it.id }) { c -> ChatPickRow(c) { onPick(c) } }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

/**
 * Picks a script anywhere in Aura AI's home and puts a link to it in ~/.shortcuts, or in
 * ~/.shortcuts/tasks to run in the background: the script stays where it is, no copy.
 */
@Composable
private fun AddScriptDialog(onDismiss: () -> Unit, onAdded: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val home = remember { HomeScripts.pickerHome(context) }
    // null: the home
    var dir by remember { mutableStateOf<String?>(null) }
    var browse by remember { mutableStateOf<HomeScripts.Browse?>(null) }
    var loading by remember { mutableStateOf(true) }
    var showHidden by remember { mutableStateOf(false) }
    var picked by remember { mutableStateOf<String?>(null) }
    var name by remember { mutableStateOf("") }
    var background by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    LaunchedEffect(dir) {
        loading = true
        browse = HomeScripts.browse(context, dir)
        loading = false
    }
    fun tilde(path: String): String =
        if (home != null && (path == home || path.startsWith("$home/"))) "~" + path.removePrefix(home) else path

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (picked == null) "Pick a script" else "Add to the Scripts widget", fontSize = 18.sp) },
        text = {
            val chosen = picked
            if (chosen == null) {
                val cur = browse?.dir ?: dir ?: home.orEmpty()
                Column {
                    Text(tilde(cur), fontSize = 12.5.sp, color = subtle(), maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Row(
                        Modifier.fillMaxWidth().toggleRowSemantics(showHidden, { showHidden = it }),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Show hidden files", fontSize = 13.sp, modifier = Modifier.weight(1f))
                        Switch(checked = showHidden, onCheckedChange = { showHidden = it }, modifier = Modifier.mergedIntoRow())
                    }
                    val entries = browse?.entries.orEmpty().filter { showHidden || !it.name.startsWith(".") }
                    LazyColumn(Modifier.heightIn(max = 380.dp)) {
                        if (home != null && cur != home && cur.startsWith("$home/")) {
                            item {
                                PickRow(Icons.Outlined.ArrowUpward, "Up one folder") { dir = cur.substringBeforeLast('/') }
                            }
                        }
                        items(entries, key = { (if (it.dir) "d:" else "f:") + it.name }) { e ->
                            PickRow(if (e.dir) Icons.Outlined.Folder else Icons.Outlined.Description, e.name + if (e.dir) "/" else "") {
                                if (e.dir) dir = "$cur/${e.name}"
                                else {
                                    picked = "$cur/${e.name}"
                                    name = e.name
                                    problem = null
                                }
                            }
                        }
                    }
                    when {
                        loading -> Hint("Loading…")
                        browse?.error != null -> Text(browse?.error.orEmpty(), fontSize = 12.5.sp, color = MaterialTheme.colorScheme.error)
                        entries.isEmpty() -> Hint("Nothing here")
                    }
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(tilde(chosen), fontSize = 12.5.sp, color = subtle(), maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Hint("A link to it goes in ~/.shortcuts: the script stays where it is.")
                    OutlinedTextField(
                        value = name, onValueChange = { name = it; problem = null }, singleLine = true,
                        label = { Text("Name") }, modifier = Modifier.fillMaxWidth()
                    )
                    listOf(false to "Opens a terminal tab", true to "Runs in the background").forEach { (bg, label) ->
                        Row(
                            Modifier.fillMaxWidth().selectable(selected = background == bg, role = Role.RadioButton) { background = bg }.padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(selected = background == bg, onClick = null)
                            Spacer(Modifier.width(8.dp))
                            Text(label, fontSize = 13.5.sp)
                        }
                    }
                    problem?.let { Text(it, fontSize = 12.5.sp, color = MaterialTheme.colorScheme.error) }
                }
            }
        },
        confirmButton = {
            val chosen = picked
            if (chosen != null) {
                TextButton(
                    enabled = !busy && HomeScripts.isGoodName(name.trim()),
                    onClick = {
                        busy = true
                        scope.launch {
                            val n = name.trim()
                            val r = HomeScripts.addLink(context, chosen, n, background)
                            busy = false
                            if (r == null) onAdded(n) else problem = r
                        }
                    }
                ) { Text("Add") }
            }
        },
        dismissButton = {
            TextButton(onClick = { if (picked != null) { picked = null; problem = null } else onDismiss() }) {
                Text(if (picked != null) "Back" else "Cancel")
            }
        }
    )
}

@Composable
private fun PickRow(icon: ImageVector, text: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 8.dp, horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(10.dp))
        Text(text, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun Section(icon: ImageVector, title: String, content: @Composable () -> Unit) {
    Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.05f), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(icon, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(10.dp))
                Text(title, fontWeight = FontWeight.Bold, fontSize = 14.sp)
            }
            Spacer(Modifier.height(6.dp))
            content()
        }
    }
}

@Composable
private fun Hint(text: String) {
    Text(text, fontSize = 12.5.sp, color = subtle())
}

@Composable
private fun subtle() = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f)
