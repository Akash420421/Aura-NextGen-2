package com.example.gemini.ui.codex

import android.util.JsonReader
import android.util.JsonToken
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.gemini.data.agent.codex.CodexChatBackend
import com.example.gemini.data.agent.opencode.a
import com.example.gemini.data.agent.opencode.bool
import com.example.gemini.data.agent.opencode.o
import com.example.gemini.data.agent.opencode.str
import com.example.gemini.theme.QuotaGreen
import com.example.gemini.theme.QuotaRed
import com.example.gemini.ui.claude.ClaudeCard
import com.example.gemini.ui.components.AppToastHelper
import com.example.gemini.ui.components.ChatToastType
import com.example.gemini.ui.components.CodexAccent
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import com.example.gemini.ui.settings.SettingsSection
import com.example.gemini.ui.settings.search.searchableSetting
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription

private fun toast(msg: String, ok: Boolean = true) =
    AppToastHelper.showToast(msg, if (ok) ChatToastType.SUCCESS else ChatToastType.ERROR)

/** One plugin of a marketplace, from Codex' `plugin/list`. */
private data class CxPlugin(
    val id: String,
    val name: String,
    val title: String,
    val description: String,
    val category: String?,
    val version: String?,
    val installed: Boolean,
    val enabled: Boolean,
    val marketplace: String,
    val marketplacePath: String?
)

private data class CxMarketplace(val name: String, val title: String, val path: String?, val plugins: List<CxPlugin>)

private data class CxPluginData(val marketplaces: List<CxMarketplace>, val loadErrors: List<String>) {
    val all: List<CxPlugin> = marketplaces.flatMap { it.plugins }.distinctBy { it.id }
}

private data class CxSearchPage(val plugins: List<CxPlugin>, val nextCursor: String?)

private fun CxPlugin.withInstalled(installed: List<CxPlugin>): CxPlugin {
    // Remote search may report installed=false for an installed remote plugin, so use Codex' installed list.
    // Match by id first; a local plugin of the same name in another marketplace is not the remote one.
    val match = installed.firstOrNull { it.id == id }
        ?: installed.firstOrNull { it.name == name && it.marketplace == marketplace }
        ?: return this
    return copy(
        installed = true,
        enabled = match.enabled,
        version = match.version ?: version,
        marketplacePath = match.marketplacePath ?: marketplacePath
    )
}

private fun parsePluginList(result: JsonElement): CxPluginData {
    val o = result as? JsonObject ?: return CxPluginData(emptyList(), emptyList())
    val markets = o.a("marketplaces").orEmpty().mapNotNull { m ->
        val mo = m as? JsonObject ?: return@mapNotNull null
        val name = mo.str("name") ?: return@mapNotNull null
        val path = mo.str("path")
        val plugins = mo.a("plugins").orEmpty().mapNotNull { p ->
            val po = p as? JsonObject ?: return@mapNotNull null
            val ui = po.o("interface")
            val pName = po.str("name") ?: return@mapNotNull null
            CxPlugin(
                id = po.str("id") ?: "$pName@$name",
                name = pName,
                title = ui.str("displayName") ?: pName,
                description = ui.str("shortDescription") ?: ui.str("longDescription") ?: "",
                category = ui.str("category"),
                version = po.str("localVersion") ?: po.str("version"),
                installed = po.bool("installed") == true,
                enabled = po.bool("enabled") != false,
                marketplace = name,
                marketplacePath = path
            )
        }.distinctBy { it.id }
        CxMarketplace(name, mo.o("interface").str("displayName") ?: name, path, plugins)
    }.distinctBy { it.name } // marketplace and plugin rows are keyed by name / id: a repeat would crash the list
    val errors = o.a("marketplaceLoadErrors").orEmpty().mapNotNull { (it as? JsonObject)?.str("message") }
    return CxPluginData(markets, errors)
}

/**
 * Parses one page of Codex' remote catalog (`plugin/search`) as a stream: `keywords` and screenshots can be over
 * 1 MB per plugin, so only the fields the list shows are kept.
 */
private fun parsePluginSearch(reader: JsonReader): CxSearchPage {
    val plugins = mutableListOf<CxPlugin>()
    var nextCursor: String? = null
    reader.beginObject()
    while (reader.hasNext()) {
        when (reader.nextName()) {
            "data" -> if (reader.peek() == JsonToken.NULL) {
                reader.nextNull()
            } else {
                reader.beginArray()
                while (reader.hasNext()) parsePluginSearchItem(reader)?.let { plugins += it }
                reader.endArray()
            }
            "nextCursor" -> nextCursor = reader.stringOrNull()
            else -> reader.skipValue()
        }
    }
    reader.endObject()
    return CxSearchPage(plugins.distinctBy { it.id }, nextCursor)
}

private fun parsePluginSearchItem(reader: JsonReader): CxPlugin? {
    var marketplace: String? = null
    var marketplacePath: String? = null
    var plugin: CxPlugin? = null
    reader.beginObject()
    while (reader.hasNext()) {
        when (reader.nextName()) {
            "marketplaceName" -> marketplace = reader.stringOrNull()
            "marketplacePath" -> marketplacePath = reader.stringOrNull()
            "plugin" -> plugin = parsePluginSummary(reader)
            else -> reader.skipValue()
        }
    }
    reader.endObject()
    val p = plugin ?: return null
    val market = marketplace ?: p.marketplace
    return p.copy(
        id = p.id.ifBlank { "${p.name}@$market" },
        marketplace = market,
        marketplacePath = marketplacePath ?: p.marketplacePath
    )
}

private fun parsePluginSummary(reader: JsonReader): CxPlugin? {
    var id = ""
    var name = ""
    var version: String? = null
    var localVersion: String? = null
    var installed = false
    var enabled = true
    var title: String? = null
    var description: String? = null
    var category: String? = null
    reader.beginObject()
    while (reader.hasNext()) {
        when (reader.nextName()) {
            "id" -> id = reader.stringOrNull().orEmpty()
            "name" -> name = reader.stringOrNull().orEmpty()
            "version" -> version = reader.stringOrNull()
            "localVersion" -> localVersion = reader.stringOrNull()
            "installed" -> installed = reader.booleanOr(false)
            "enabled" -> enabled = reader.booleanOr(true)
            "interface" -> if (reader.peek() == JsonToken.NULL) {
                reader.nextNull()
            } else {
                reader.beginObject()
                while (reader.hasNext()) {
                    when (reader.nextName()) {
                        "displayName" -> title = reader.stringOrNull()
                        "shortDescription" -> description = reader.stringOrNull()
                        "longDescription" -> if (description == null) description = reader.stringOrNull() else reader.skipValue()
                        "category" -> category = reader.stringOrNull()
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()
            }
            else -> reader.skipValue()
        }
    }
    reader.endObject()
    if (name.isBlank()) return null
    return CxPlugin(
        id = id.ifBlank { name },
        name = name,
        title = title ?: name,
        description = description ?: "",
        category = category,
        version = localVersion ?: version,
        installed = installed,
        enabled = enabled,
        marketplace = "",
        marketplacePath = null
    )
}

private fun JsonReader.stringOrNull(): String? =
    if (peek() == JsonToken.NULL) { nextNull(); null } else nextString()

private fun JsonReader.booleanOr(default: Boolean): Boolean = when (peek()) {
    JsonToken.NULL -> { nextNull(); default }
    JsonToken.BOOLEAN -> nextBoolean()
    else -> { skipValue(); default }
}

/** "method not found" from an older Codex: the plugin commands came with newer versions. */
private fun friendly(e: Throwable): String {
    val msg = e.message ?: "Codex did not answer"
    return if (msg.contains("method not found", ignoreCase = true) || msg.contains("unknown variant", ignoreCase = true))
        "This Codex is too old to manage plugins. Update it in Settings → Codex → Account & CLI." else msg
}

/**
 * Settings → Codex → Plugins: Codex' own plugin commands over its app-server (`plugin/list`, `plugin/install`,
 * `plugin/uninstall`, `marketplace/add|upgrade|remove`), the same as `codex plugin …`. A marketplace is a git
 * repository with a plugin catalog: Codex reads its own format and Claude Code's.
 */
@Composable
fun CodexPluginsPage(backend: CodexChatBackend) {
    val scope = rememberCoroutineScope()
    var data by remember { mutableStateOf<CxPluginData?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    var tab by remember { mutableIntStateOf(0) }
    var query by remember { mutableStateOf("") }
    var marketSource by remember { mutableStateOf("") }
    var addingMarket by remember { mutableStateOf(false) }
    val ops = remember { mutableStateMapOf<String, String>() } // plugin id / marketplace name → running action
    // Marketplaces tab: the marketplace whose plugins are shown under it, and the filter of that list
    var expandedMarket by remember { mutableStateOf<String?>(null) }
    var marketQuery by remember { mutableStateOf("") }
    var scrollToMarket by remember { mutableStateOf<String?>(null) }
    // a repository Codex couldn't add as a marketplace: (source, why) for the "Set up with AI" dialog
    var aiSetup by remember { mutableStateOf<Pair<String, String?>?>(null) }
    var lastFailed by remember { mutableStateOf<Pair<String, String?>?>(null) }
    // Remote plugins may not be in the local list (older bridge fallback); this small list keeps Installed complete.
    var installedRemote by remember { mutableStateOf<List<CxPlugin>>(emptyList()) }
    // Remote tab: Codex' ChatGPT catalog is searched server-side; only one page is kept in memory.
    var remoteQuery by remember { mutableStateOf("") }
    var remoteResults by remember { mutableStateOf<List<CxPlugin>>(emptyList()) }
    var remoteCursor by remember { mutableStateOf<String?>(null) }
    var remoteLoading by remember { mutableStateOf(false) }
    var remoteError by remember { mutableStateOf<String?>(null) }
    var remoteSearched by remember { mutableStateOf(false) }
    var remoteSeq by remember { mutableIntStateOf(0) }

    suspend fun reload() {
        loading = true
        // Prefer Go bridge's fast disk-backed GET /api/codex/plugins (<50 KB, one disk scan, no app-server RPC).
        // It already includes remote-installed plugins (~/.codex/plugins/cache/<marketplace>-remote). Only fall
        // back to Codex' local-only plugin/list RPC on an older bridge without /plugins.
        val fastRes = backend.client.pluginsLocal()
        val fromFast = fastRes.isSuccess
        val finalRes = if (fromFast) fastRes else {
            val msg = fastRes.exceptionOrNull()?.message.orEmpty()
            if (msg.contains("no Codex support", ignoreCase = true) || msg.contains("404") || msg.contains("unknown codex endpoint", ignoreCase = true)) {
                backend.client.rpc("plugin/list", buildJsonObject {
                    put("marketplaceKinds", buildJsonArray { add(JsonPrimitive("local")) })
                }, timeoutMs = 90_000)
            } else fastRes
        }
        finalRes
            .onSuccess {
                data = parsePluginList(it)
                error = null
                if (fromFast) installedRemote = emptyList()
            }
            .onFailure { error = friendly(it); installedRemote = emptyList() }
        if (finalRes.isSuccess && !fromFast) {
            // Remote-installed plugins are not in Codex' local list; Codex keeps this answer tiny (~10 KB).
            backend.client.rpc("plugin/installed", buildJsonObject { }, timeoutMs = 30_000)
                .onSuccess { installedRemote = parsePluginList(it).all.filter { p -> p.installed } }
                .onFailure { installedRemote = emptyList() }
        }
        loading = false
    }
    LaunchedEffect(Unit) { reload() }

    fun run(key: String, action: String, method: String, params: JsonObject, done: (JsonElement) -> String) {
        ops[key] = action
        scope.launch {
            backend.client.rpc(method, params, timeoutMs = 300_000)
                .onSuccess {
                    toast(done(it))
                    reload()
                    // a plugin brings skills: the "/" menu reads them again
                    backend.refreshSkills()
                }
                .onFailure { toast(friendly(it), ok = false) }
            ops.remove(key)
        }
    }

    fun install(p: CxPlugin) = run(p.id, "install", "plugin/install", buildJsonObject {
        put("pluginName", p.name)
        if (p.marketplacePath != null) put("marketplacePath", p.marketplacePath) else put("remoteMarketplaceName", p.marketplace)
    }) { res ->
        val apps = (res as? JsonObject)?.a("appsNeedingAuth").orEmpty().mapNotNull { (it as? JsonObject)?.str("name") }
        if (apps.isNotEmpty()) "${p.title} installed. Start a new chat to use it. Sign in to ${apps.joinToString()} when Codex asks." else "${p.title} installed. Start a new chat to use it."
    }

    suspend fun searchRemote(reset: Boolean) {
        val q = remoteQuery.trim()
        if (q.length < 2) {
            remoteResults = emptyList()
            remoteCursor = null
            remoteError = null
            remoteSearched = false
            remoteLoading = false
            return
        }
        val seq = ++remoteSeq
        if (reset) {
            remoteResults = emptyList()
            remoteCursor = null
        }
        remoteLoading = true
        remoteError = null
        val res = backend.client.rpcStream("plugin/search", buildJsonObject {
            put("searchTerm", q)
            put("scope", "global")
            put("limit", 10)
            if (!reset) remoteCursor?.let { put("cursor", it) }
        }, timeoutMs = 60_000) { reader -> parsePluginSearch(reader) }
        // Ignore an answer whose query was replaced or cleared while it was in flight.
        if (seq != remoteSeq || remoteQuery.trim() != q) return
        res.onSuccess { page ->
            remoteResults = (if (reset) page.plugins else remoteResults + page.plugins).distinctBy { it.id }
            remoteCursor = page.nextCursor
            remoteSearched = true
        }.onFailure {
            remoteError = friendly(it)
            if (reset) {
                remoteResults = emptyList()
                remoteCursor = null
            }
        }
        remoteLoading = false
    }

    LaunchedEffect(remoteQuery) {
        // A new query invalidates any answer still on its way for the previous one.
        ++remoteSeq
        remoteResults = emptyList()
        remoteCursor = null
        remoteError = null
        remoteSearched = false
        if (remoteQuery.trim().length < 2) {
            remoteLoading = false
            return@LaunchedEffect
        }
        remoteLoading = true
        delay(450)
        searchRemote(true)
    }

    Column(Modifier.fillMaxSize()) {
        TabRow(selectedTabIndex = tab, containerColor = Color.Transparent) {
            listOf("Installed", "Discover", "Remote", "Marketplaces").forEachIndexed { i, t ->
                Tab(selected = tab == i, onClick = { tab = i }, text = { Text(t, fontSize = 13.sp) })
            }
        }
        val d = data
        if (d == null) {
            Column(Modifier.padding(16.dp)) {
                if (error != null) {
                    Text(error!!, fontSize = 12.5.sp, color = MaterialTheme.colorScheme.error)
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(onClick = { scope.launch { reload() } }, enabled = !loading) { Text("Try again") }
                } else Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = CodexAccent)
                    Spacer(Modifier.width(8.dp))
                    Text("Loading plugins…", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
                }
            }
            return@Column
        }
        val installed = (d.all.filter { it.installed } + installedRemote).distinctBy { it.id }
        val available = d.all.filter { !it.installed }
        val q = query.trim().lowercase()
        val results = if (q.isEmpty()) available else available.filter { "${it.title}\n${it.name}\n${it.description}\n${it.category.orEmpty()}\n${it.marketplace}".lowercase().contains(q) }
        val listState = rememberLazyListState()
        LaunchedEffect(scrollToMarket, d) {
            val name = scrollToMarket ?: return@LaunchedEffect
            val i = d.marketplaces.indexOfFirst { it.name == name }
            // before the marketplaces: the error lines, "about" and "add"; only the opened one has rows under it
            if (tab == 3 && i >= 0) listState.animateScrollToItem((if (error != null) 1 else 0) + d.loadErrors.size + 2 + i)
            scrollToMarket = null
        }
        LazyColumn(
            Modifier.fillMaxSize(), state = listState,
            contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (error != null) item(key = "error") { Text(error!!, fontSize = 12.sp, color = MaterialTheme.colorScheme.error) }
            d.loadErrors.forEachIndexed { i, e -> item(key = "le$i") { Text(e, fontSize = 11.5.sp, color = MaterialTheme.colorScheme.error) } }
            when (tab) {
                0 -> {
                    if (installed.isEmpty()) item(key = "none") { Hint("No plugins installed. Find some in Discover, or add a marketplace from GitHub.") }
                    items(installed.size, key = { "i_${installed[it].id}_$it" }) { i ->
                        val p = installed[i]
                        PluginCard(p, ops[p.id], onToggle = { on ->
                            // off: Codex keeps it installed but loads it in no chat (`[plugins."<id>"] enabled = false`)
                            ops[p.id] = "toggle"
                            scope.launch {
                                backend.setPluginEnabled(p.id, on)
                                    .onSuccess {
                                        toast(if (on) "${p.title} turned on: start a new chat to use it" else "${p.title} turned off: new chats won't load it")
                                        reload()
                                        backend.refreshSkills()
                                    }
                                    .onFailure { toast(friendly(it), ok = false) }
                                ops.remove(p.id)
                            }
                        }) {
                            OutlinedButton(onClick = {
                                run(p.id, "uninstall", "plugin/uninstall", buildJsonObject { put("pluginId", p.id) }) { "${p.title} uninstalled" }
                            }, enabled = ops[p.id] == null) { Text("Uninstall", fontSize = 12.sp, color = QuotaRed) }
                        }
                    }
                }
                1 -> {
                    item(key = "search") {
                        CodexCompactInput(
                            value = query,
                            onValueChange = { query = it },
                            placeholder = "Search ${available.size} plugins",
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    item(key = "count") { Hint("${results.size} plugin(s)") }
                    items(results.size, key = { "a_" + results[it].id }) { i ->
                        val p = results[i]
                        PluginCard(p, ops[p.id]) {
                            Button(onClick = { install(p) }, enabled = ops[p.id] == null, colors = ButtonDefaults.buttonColors(containerColor = CodexAccent)) {
                                Text("Install", fontSize = 12.sp)
                            }
                        }
                    }
                }
                2 -> {
                    item(key = "rsearch") {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CodexCompactInput(
                                value = remoteQuery,
                                onValueChange = { remoteQuery = it },
                                placeholder = "Search 21,000+ ChatGPT plugins",
                                leadingIcon = Icons.Outlined.Search,
                                modifier = Modifier.weight(1f),
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                                keyboardActions = KeyboardActions(onSearch = { scope.launch { searchRemote(true) } })
                            )
                            Spacer(Modifier.width(8.dp))
                            Button(
                                onClick = { scope.launch { searchRemote(true) } },
                                enabled = remoteQuery.trim().length >= 2 && !remoteLoading,
                                colors = ButtonDefaults.buttonColors(containerColor = CodexAccent)
                            ) {
                                if (remoteLoading) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = Color.White)
                                else Text("Search", fontSize = 12.sp)
                            }
                        }
                    }
                    item(key = "rnote") {
                        val hint = when {
                            remoteQuery.trim().length < 2 -> "Codex' ChatGPT catalog has 21,000+ plugins. Type at least 2 letters to search it."
                            remoteLoading -> "Searching the ChatGPT catalog…"
                            remoteError != null -> ""
                            remoteSearched -> "${remoteResults.size} result(s) from the ChatGPT catalog"
                            else -> "Search the ChatGPT catalog; results install like any other plugin."
                        }
                        if (hint.isNotEmpty()) Hint(hint)
                    }
                    remoteError?.let { msg ->
                        item(key = "rerr") { Text(msg, fontSize = 12.sp, color = MaterialTheme.colorScheme.error) }
                    }
                    items(remoteResults.size, key = { "r_${remoteResults[it].id}_$it" }) { i ->
                        val p = remoteResults[i].withInstalled(installed)
                        PluginCard(p, ops[p.id]) {
                            if (!p.installed) {
                                Button(onClick = { install(p) }, enabled = ops[p.id] == null, colors = ButtonDefaults.buttonColors(containerColor = CodexAccent)) {
                                    Text("Install", fontSize = 12.sp)
                                }
                            }
                        }
                    }
                    if (remoteCursor != null) item(key = "rmore") {
                        OutlinedButton(
                            onClick = { scope.launch { searchRemote(false) } },
                            enabled = !remoteLoading,
                            modifier = Modifier.fillMaxWidth()
                        ) { Text(if (remoteLoading) "Loading…" else "Load more", fontSize = 12.sp) }
                    }
                    if (remoteSearched && !remoteLoading && remoteError == null && remoteResults.isEmpty()) {
                        item(key = "rnone") { Hint("No remote plugins matched “${remoteQuery.trim()}”.") }
                    }
                }
                else -> {
                    item(key = "about") {
                        Hint("A marketplace is a git repository with a plugin catalog. Codex reads its own catalogs and Claude Code's (.claude-plugin/marketplace.json). Tap one to see its plugins and install them here; Discover lists the plugins of every marketplace.")
                    }
                    item(key = "add") {
                        ClaudeCard(Modifier.searchableSetting(
                            SettingsSection.CODEX_PAGE, "Add a marketplace", hint = "GitHub owner/repo, owner/repo@branch, or a git URL",
                            keywords = "plugin catalog repository", page = "PLUGINS"
                        )) {
                            Text("Add a marketplace", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                            Hint("GitHub owner/repo, owner/repo@branch, or a git URL")
                            lastFailed?.let { failed ->
                                com.example.gemini.ui.settings.SetupWithAiLink(CodexAccent) { aiSetup = failed }
                            }
                            Spacer(Modifier.height(6.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                CodexCompactInput(
                                    value = marketSource,
                                    onValueChange = { marketSource = it.trim() },
                                    placeholder = "owner/repo",
                                    modifier = Modifier.weight(1f),
                                    enabled = !addingMarket
                                )
                                Spacer(Modifier.width(8.dp))
                                Button(onClick = {
                                    addingMarket = true
                                    scope.launch {
                                        backend.client.rpc("marketplace/add", buildJsonObject { put("source", marketSource) }, timeoutMs = 300_000)
                                            .onSuccess { res ->
                                                val o = res as? JsonObject
                                                val name = o.str("marketplaceName") ?: marketSource
                                                toast(if (o.bool("alreadyAdded") == true) "$name was already added" else "Added $name: pick its plugins below.")
                                                marketSource = ""
                                                reload()
                                                // open it with its plugins, so they can be installed right here
                                                expandedMarket = name
                                                marketQuery = ""
                                                scrollToMarket = name
                                                lastFailed = null
                                            }
                                            .onFailure {
                                                toast(friendly(it), ok = false)
                                                aiSetup = marketSource to friendly(it)
                                                lastFailed = aiSetup
                                            }
                                        addingMarket = false
                                    }
                                }, enabled = marketSource.isNotBlank() && !addingMarket, colors = ButtonDefaults.buttonColors(containerColor = CodexAccent)) {
                                    if (addingMarket) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = Color.White) else Text("Add")
                                }
                            }
                        }
                    }
                    d.marketplaces.forEach { m ->
                        val open = expandedMarket == m.name
                        item(key = "m_" + m.name) {
                            val op = ops["m:" + m.name]
                            // Codex' own catalog (cached under .tmp/plugins) can't be removed
                            val builtIn = m.path?.contains("/.tmp/plugins/") == true
                            ClaudeCard {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Row(
                                        Modifier.weight(1f).clickable { expandedMarket = if (open) null else m.name; marketQuery = "" },
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(Modifier.weight(1f)) {
                                            Text(m.title, fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp)
                                            Hint("${m.plugins.size} plugin(s)" + (if (builtIn) " · built into Codex" else "") + (if (m.title != m.name) " · ${m.name}" else ""))
                                        }
                                        Icon(if (open) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, if (open) "Hide plugins" else "Show plugins")
                                    }
                                    if (op != null) Progress(op)
                                    else {
                                        IconButton(onClick = {
                                            run("m:" + m.name, "update", "marketplace/upgrade", buildJsonObject { put("marketplaceName", m.name) }) { res ->
                                                val errs = (res as? JsonObject)?.a("errors").orEmpty().mapNotNull { (it as? JsonObject)?.str("message") }
                                                if (errs.isEmpty()) "${m.title} is up to date" else "${m.title}: ${errs.first()}"
                                            }
                                        }) { Icon(Icons.Outlined.Refresh, "Update catalog") }
                                        if (!builtIn) IconButton(onClick = {
                                            run("m:" + m.name, "remove", "marketplace/remove", buildJsonObject { put("marketplaceName", m.name) }) { "${m.title} removed" }
                                        }) { Icon(Icons.Outlined.Delete, "Remove", tint = QuotaRed.copy(alpha = 0.8f)) }
                                    }
                                }
                            }
                        }
                        if (open) {
                            // its plugins, to install right here (the same as from Discover)
                            val plugins = m.plugins.sortedBy { it.title.lowercase() }
                            if (plugins.size > 8) item(key = "mq_" + m.name) {
                                CodexCompactInput(
                                    value = marketQuery,
                                    onValueChange = { marketQuery = it },
                                    placeholder = "Search ${plugins.size} plugins in ${m.title}",
                                    modifier = Modifier.fillMaxWidth().padding(start = 12.dp)
                                )
                            }
                            val mq = marketQuery.trim().lowercase()
                            val shown = if (mq.isEmpty()) plugins else plugins.filter { "${it.title}\n${it.name}\n${it.description}\n${it.category.orEmpty()}".lowercase().contains(mq) }
                            if (plugins.isEmpty()) item(key = "me_" + m.name) {
                                Column(Modifier.padding(start = 12.dp)) { Hint("No plugins in this marketplace yet. Update it if it was just added.") }
                            }
                            items(shown.size, key = { "mp_" + m.name + "_" + shown[it].id }) { j ->
                                val p = shown[j]
                                Column(Modifier.padding(start = 12.dp)) {
                                    PluginCard(p, ops[p.id]) {
                                        if (!p.installed) Button(onClick = { install(p) }, enabled = ops[p.id] == null, colors = ButtonDefaults.buttonColors(containerColor = CodexAccent)) {
                                            Text("Install", fontSize = 12.sp)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            item(key = "foot") { Hint("Plugins are loaded when a chat starts: start a new chat after installing or removing one.") }
        }
    }
    aiSetup?.let { (src, why) ->
        com.example.gemini.ui.settings.SetupWithAiDialog(src, com.example.gemini.domain.model.AgentKind.CODEX, why) { aiSetup = null }
    }
}

@Composable
private fun Hint(text: String) {
    Text(text, fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f))
}

@Composable
private fun Progress(action: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = CodexAccent)
        Spacer(Modifier.width(6.dp))
        Text(
            when (action) {
                "install" -> "Installing…"
                "uninstall", "remove" -> "Removing…"
                "update" -> "Updating…"
                else -> "Working…"
            },
            fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = CodexAccent
        )
    }
}

@Composable
private fun PluginCard(p: CxPlugin, op: String?, onToggle: ((Boolean) -> Unit)? = null, action: @Composable () -> Unit) {
    ClaudeCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(p.title, fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp)
                Hint(listOfNotNull(p.version?.let { "v$it" }, p.category, p.marketplace, if (p.installed && !p.enabled) "Disabled" else null).joinToString(" · "))
            }
            if (op != null) Progress(op)
            else if (p.installed && onToggle != null) Switch(
                checked = p.enabled, onCheckedChange = onToggle,
                colors = SwitchDefaults.colors(checkedTrackColor = CodexAccent),
                // TalkBack: which one this turns on or off
                modifier = Modifier.semantics { contentDescription = p.title }
            )
            else if (p.installed) Text("Installed", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = QuotaGreen)
        }
        if (p.description.isNotBlank()) Text(p.description, fontSize = 11.5.sp, maxLines = 3, overflow = TextOverflow.Ellipsis,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f))
        if (op == null) Row(Modifier.padding(top = 6.dp)) { action() }
    }
}
