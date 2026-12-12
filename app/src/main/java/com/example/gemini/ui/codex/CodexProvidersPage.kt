package com.example.gemini.ui.codex

import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.NetworkCheck
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.gemini.data.agent.codex.CodexChatBackend
import com.example.gemini.data.agent.codex.CodexConfigProvider
import com.example.gemini.data.agent.codex.CodexProvider
import com.example.gemini.data.agent.codex.CodexProviderModel
import com.example.gemini.data.agent.codex.CodexProviderTestResult
import com.example.gemini.data.agent.codex.codexTokenLabel
import com.example.gemini.data.agent.codex.effortLabel
import com.example.gemini.data.agent.codex.sizeLabel
import com.example.gemini.theme.QuotaAmber
import com.example.gemini.theme.QuotaGreen
import com.example.gemini.theme.QuotaRed
import com.example.gemini.ui.claude.ClaudeCard
import com.example.gemini.ui.components.CodexAccent
import kotlinx.coroutines.launch

/** Reasoning efforts Codex knows, least first. */
private val EFFORTS = listOf("none", "minimal", "low", "medium", "high", "xhigh", "max")

/** A starting point for a popular endpoint; everything stays editable (and testable) in the editor. */
private class Preset(val label: String, val note: String, val provider: CodexProvider)

private val PRESETS = listOf(
    Preset("Sail", "Sail Research's OpenAI-compatible API.", CodexProvider(name = "Sail", base_url = "https://api.sailresearch.com/v1")),
    Preset("OpenRouter", "Hundreds of models with one key (its Responses API is in beta).", CodexProvider(name = "OpenRouter", base_url = "https://openrouter.ai/api/v1")),
    Preset("Ollama", "Ollama on this device or your network (use your computer's address).", CodexProvider(name = "Ollama", base_url = "http://127.0.0.1:11434/v1")),
    Preset("LM Studio", "LM Studio's local server (use your computer's address).", CodexProvider(name = "LM Studio", base_url = "http://127.0.0.1:1234/v1")),
    Preset("Custom", "Any endpoint that serves OpenAI's Responses API.", CodexProvider())
)

private fun toast(context: android.content.Context, msg: String) = Toast.makeText(context, msg, Toast.LENGTH_LONG).show()

/**
 * Settings → Intelligent (Codex) → Custom providers: OpenAI Responses-compatible APIs whose models show up in the
 * model picker next to ChatGPT's. A chat on one runs with that provider's endpoint, key and model sizes (the bridge
 * passes them per chat); config.toml, the ChatGPT login and other chats are not changed.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CodexProvidersPage(backend: CodexChatBackend) {
    val context = LocalContext.current
    val providers by backend.providers.collectAsState()
    var configProviders by remember { mutableStateOf<List<CodexConfigProvider>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<Pair<CodexProvider, String?>?>(null) }
    var toDelete by remember { mutableStateOf<CodexProvider?>(null) }
    var saved by remember { mutableStateOf<CodexProvider?>(null) }
    var restarting by remember { mutableStateOf(false) }
    var importing by remember { mutableStateOf<String?>(null) }
    val testing = remember { mutableStateMapOf<String, Boolean>() }
    val results = remember { mutableStateMapOf<String, CodexProviderTestResult>() }
    val muted = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f)

    suspend fun reload() {
        loading = true
        backend.client.providers(detect = true).onSuccess { r ->
            if (r.success) configProviders = r.config_providers.orEmpty()
        }
        backend.refreshProviders()
        loading = false
    }
    LaunchedEffect(Unit) { reload() }
    val scope = androidx.compose.runtime.rememberCoroutineScope()

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Other OpenAI-compatible APIs", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                Text(
                    "Run Intelligent chats on any API that serves OpenAI's Responses API: Sail, OpenRouter, a company gateway or a local server. " +
                        "Their models appear in the model picker next to ChatGPT's. ChatGPT chats keep your login, and config.toml is not changed.",
                    fontSize = 11.5.sp, lineHeight = 15.sp, color = muted
                )
            }
            if (loading) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = CodexAccent)
            else IconButton(onClick = { scope.launch { reload() } }) { Icon(Icons.Outlined.Refresh, "Refresh") }
        }

        // ---- providers set up by hand in config.toml
        configProviders.filter { !it.imported }.forEach { cp ->
            Surface(shape = RoundedCornerShape(12.dp), color = QuotaAmber.copy(alpha = 0.1f), border = BorderStroke(1.dp, QuotaAmber.copy(alpha = 0.4f))) {
                Column(Modifier.padding(12.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("config.toml has a provider set up by hand: ${cp.name}", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                    if (cp.base_url.isNotBlank()) Text(cp.base_url, fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = muted)
                    if (cp.default) Text("config.toml makes it the default: chats on Intelligent's own models go to it instead of your ChatGPT login.", fontSize = 11.5.sp, color = muted)
                    Text("Importing copies it here, with its key and models. Chats you started on it keep working, and its table stays in config.toml.", fontSize = 11.sp, color = muted)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        val busy = importing != null
                        fun runImport(chatgpt: Boolean) {
                            importing = cp.id
                            backend.importConfigProvider(cp.id, chatgpt) { r ->
                                importing = null
                                val name = r.provider?.name ?: cp.name
                                toast(context, when {
                                    !r.success -> r.error ?: "Failed"
                                    r.warning != null -> r.warning
                                    r.needs_key -> "Imported $name: enter its API key (it could not be found)"
                                    else -> "Imported $name"
                                })
                                scope.launch { reload() }
                                if (r.success && r.needs_key) r.provider?.let { editing = it to null }
                            }
                        }
                        TextButton(enabled = !busy, onClick = { runImport(false) }) {
                            Text(if (importing == cp.id) "Importing…" else "Import it", color = CodexAccent)
                        }
                        if (cp.default) TextButton(enabled = !busy, onClick = { runImport(true) }) {
                            Text("Import, and use ChatGPT by default again", color = CodexAccent)
                        }
                    }
                }
            }
        }

        // ---- quick start
        Text("Add a provider", fontWeight = FontWeight.SemiBold, fontSize = 12.5.sp)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            PRESETS.forEach { preset ->
                OutlinedButton(onClick = { editing = preset.provider to preset.note }) { Text("+ ${preset.label}") }
            }
        }

        if (providers.isEmpty() && !loading) {
            ClaudeCard {
                Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("No custom providers yet", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                    Text("Pick a preset above or add your own endpoint.", fontSize = 11.5.sp, color = muted)
                }
            }
        }

        providers.forEach { p ->
            ProviderCard(
                p = p,
                testing = testing[p.id] == true,
                result = results[p.id],
                onEdit = { editing = p to null },
                onDelete = { toDelete = p },
                onTest = {
                    testing[p.id] = true
                    results.remove(p.id)
                    backend.testProvider(p, p.models.firstOrNull()?.id.orEmpty()) { res ->
                        testing[p.id] = false
                        results[p.id] = res
                    }
                }
            )
        }
    }

    editing?.let { (p, note) ->
        ProviderEditor(p, backend, note = note, onDismiss = { editing = null }) { toSave, done ->
            backend.saveProvider(toSave) { err ->
                done(err)
                if (err == null) {
                    editing = null
                    results.remove(toSave.id)
                    // open chats keep the settings they were loaded with
                    if (toSave.id.isNotBlank()) saved = toSave
                }
            }
        }
    }

    saved?.let { p ->
        AlertDialog(
            onDismissRequest = { saved = null },
            title = { Text("Saved ${p.name}", fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("New chats use it right away. Chats already open on it keep the settings they were loaded with until the engine restarts.", fontSize = 13.5.sp)
                    Text("Restarting ends replies that are running.", fontSize = 12.sp, color = muted)
                }
            },
            confirmButton = {
                TextButton(enabled = !restarting, onClick = {
                    restarting = true
                    backend.restartServer { err ->
                        restarting = false
                        saved = null
                        toast(context, err?.let { "Restart failed: $it" } ?: "Intelligent engine restarted")
                    }
                }) { Text(if (restarting) "Restarting…" else "Restart now", color = CodexAccent) }
            },
            dismissButton = { TextButton(onClick = { saved = null }) { Text("Later") } }
        )
    }

    toDelete?.let { p ->
        AlertDialog(
            onDismissRequest = { toDelete = null },
            title = { Text("Remove ${p.name}?", fontWeight = FontWeight.Bold) },
            text = { Text("Its key and models are deleted here. Chats on it cannot continue until it is added again.", fontSize = 13.5.sp) },
            confirmButton = {
                TextButton(onClick = {
                    backend.deleteProvider(p.id) { err -> err?.let { toast(context, it) } }
                    toDelete = null
                }) { Text("Remove", color = QuotaRed) }
            },
            dismissButton = { TextButton(onClick = { toDelete = null }) { Text("Cancel") } }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProviderCard(
    p: CodexProvider,
    testing: Boolean,
    result: CodexProviderTestResult?,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onTest: () -> Unit
) {
    val muted = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f)
    var expanded by remember(p.id) { mutableStateOf(false) }
    ClaudeCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(p.name, fontWeight = FontWeight.Bold, fontSize = 14.5.sp)
                Text(p.base_url, fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            IconButton(onClick = onEdit) { Icon(Icons.Outlined.Edit, "Edit") }
            IconButton(onClick = onDelete) { Icon(Icons.Outlined.Delete, "Remove", tint = QuotaRed.copy(alpha = 0.8f)) }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            when {
                p.api_key_hint != null -> Badge("key ${p.api_key_hint}")
                p.env_key.isNotBlank() -> Badge("key from ${p.env_key}")
                else -> Badge("no key")
            }
            if (p.headers.isNotEmpty()) Badge(if (p.headers.size == 1) "1 header" else "${p.headers.size} headers")
            if (p.official_client) Badge("official client")
            if (p.query_params.isNotEmpty()) Badge("?" + p.query_params.keys.joinToString("&"))
            if (p.max_retries < 0) Badge("no retries") else if (p.max_retries > 0) Badge("retries: ${p.max_retries}")
            if (p.config_id.isNotBlank()) Badge("from config.toml")
        }
        Spacer(Modifier.size(8.dp))
        Text("Models (${p.models.size})", fontWeight = FontWeight.SemiBold, fontSize = 12.5.sp)
        if (p.models.isEmpty()) Text("None yet: open Edit to fetch or add models.", fontSize = 11.5.sp, color = QuotaAmber)
        (if (expanded) p.models else p.models.take(5)).forEach { m ->
            Column(Modifier.padding(vertical = 3.dp)) {
                Text(m.name?.takeIf { it.isNotBlank() } ?: m.id, fontSize = 13.sp)
                Text(
                    listOfNotNull(m.id.takeIf { !m.name.isNullOrBlank() }, m.sizeLabel(p) ?: "context unknown (272K assumed)", m.effortLabel(), "images".takeIf { m.images }).joinToString(" · "),
                    fontSize = 10.5.sp, fontFamily = FontFamily.Monospace, color = muted
                )
            }
        }
        if (p.models.size > 5) {
            TextButton(onClick = { expanded = !expanded }) {
                Text(if (expanded) "Show fewer" else "Show all ${p.models.size}", color = CodexAccent, fontSize = 12.sp)
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(enabled = !testing && p.models.isNotEmpty(), onClick = onTest) {
                Icon(Icons.Outlined.NetworkCheck, null, Modifier.size(16.dp), tint = CodexAccent)
                Spacer(Modifier.width(6.dp))
                Text("Test connection", color = CodexAccent)
            }
            if (testing) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = CodexAccent)
        }
        result?.let { TestResultView(it) }
    }
}

@Composable
private fun Badge(text: String) {
    Text(
        text, fontSize = 10.5.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
        modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.07f)).padding(horizontal = 7.dp, vertical = 3.dp)
    )
}

@Composable
private fun TestResultView(r: CodexProviderTestResult) {
    val color = if (r.ok) QuotaGreen else QuotaRed
    Surface(shape = RoundedCornerShape(10.dp), color = color.copy(alpha = 0.1f), border = BorderStroke(1.dp, color.copy(alpha = 0.35f)), modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(10.dp), verticalAlignment = Alignment.Top) {
            Icon(if (r.ok) Icons.Outlined.CheckCircle else Icons.Outlined.ErrorOutline, null, tint = color, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                if (r.ok) {
                    Text("Connected · ${r.latency_ms} ms", fontWeight = FontWeight.SemiBold, fontSize = 12.5.sp)
                    Text("${r.model} answered: \"${r.reply.take(60).ifBlank { "…" }}\"", fontSize = 11.5.sp)
                } else {
                    Text("Connection failed", fontWeight = FontWeight.SemiBold, fontSize = 12.5.sp)
                    Text(r.error, fontSize = 11.5.sp)
                    if (r.hint.isNotBlank()) Text(r.hint, fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f))
                }
                if (r.url.isNotBlank()) Text(r.url, fontSize = 10.sp, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f))
            }
        }
    }
}

// ---------------------------------------------------------------- editor

/** "128k" / "1.5m" / "200000" → tokens; blank → 0; null when it is not a number. */
private fun parseTokens(text: String): Long? {
    val t = text.trim().lowercase().replace(",", "").replace("_", "")
    if (t.isEmpty()) return 0
    val mult = when {
        t.endsWith("m") -> 1_000_000.0
        t.endsWith("k") -> 1000.0
        else -> 1.0
    }
    val n = t.trimEnd('k', 'm').toDoubleOrNull() ?: return null
    return (n * mult).toLong().takeIf { it >= 0 }
}

private fun pairsText(m: Map<String, String>, sep: String) = m.entries.joinToString("\n") { "${it.key}$sep${it.value}" }

/** "name<separator>value" lines → a map, or the first line that is not like that. */
private fun parsePairs(text: String, separator: Char): Pair<Map<String, String>, String?> {
    val out = linkedMapOf<String, String>()
    text.lines().map { it.trim() }.filter { it.isNotEmpty() }.forEach { line ->
        val i = line.indexOf(separator)
        if (i <= 0) return emptyMap<String, String>() to "This line is not valid: $line"
        out[line.substring(0, i).trim()] = line.substring(i + 1).trim()
    }
    return out to null
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProviderEditor(
    initial: CodexProvider,
    backend: CodexChatBackend,
    note: String?,
    onDismiss: () -> Unit,
    onSave: (CodexProvider, (String?) -> Unit) -> Unit
) {
    val isNew = initial.id.isBlank()
    val muted = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f)
    var name by remember { mutableStateOf(initial.name) }
    var baseUrl by remember { mutableStateOf(initial.base_url) }
    var key by remember { mutableStateOf("") }
    var envKey by remember { mutableStateOf(initial.env_key) }
    var models by remember { mutableStateOf(initial.models) }
    var headers by remember { mutableStateOf(pairsText(initial.headers, ": ")) }
    var query by remember { mutableStateOf(pairsText(initial.query_params, "=")) }
    var officialClient by remember { mutableStateOf(initial.official_client) }
    var retriesText by remember { mutableStateOf(if (initial.max_retries > 0) initial.max_retries.toString() else if (initial.max_retries < 0) "0" else "") }
    var idleText by remember { mutableStateOf(if (initial.idle_timeout_sec > 0) initial.idle_timeout_sec.toString() else "") }
    var defaultCtxText by remember { mutableStateOf(if (initial.default_context > 0) initial.default_context.toString() else "") }
    var newModel by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var testing by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<CodexProviderTestResult?>(null) }
    var fetching by remember { mutableStateOf(false) }
    var fetched by remember { mutableStateOf<List<CodexProviderModel>?>(null) }
    var fetchError by remember { mutableStateOf<String?>(null) }
    var editingModel by remember { mutableStateOf<CodexProviderModel?>(null) }
    val draft = initial.copy(default_context = parseTokens(defaultCtxText) ?: 0)

    /** The provider as the form shows it, or the first problem with it. */
    fun build(): Pair<CodexProvider?, String?> {
        val (h, hErr) = parsePairs(headers, ':')
        if (hErr != null) return null to hErr
        val (q, qErr) = parsePairs(query, '=')
        if (qErr != null) return null to qErr
        val retriesRaw = retriesText.trim().toIntOrNull()
        if (retriesText.isNotBlank() && (retriesRaw == null || retriesRaw !in 0..10)) return null to "Retries must be a number from 0 to 10."
        val retries = when {
            retriesText.isBlank() -> 0
            retriesRaw == 0 -> -1
            else -> retriesRaw ?: 0
        }
        val idle = if (idleText.isBlank()) 0 else idleText.trim().toIntOrNull() ?: return null to "The timeout must be a number of seconds."
        val defCtx = parseTokens(defaultCtxText) ?: return null to "The context window must be a number (e.g. 128k)."
        return initial.copy(
            name = name.trim(), base_url = baseUrl.trim(), api_key = key.trim().ifBlank { null }, env_key = envKey.trim(),
            headers = h, query_params = q, official_client = officialClient, max_retries = retries, idle_timeout_sec = idle, default_context = defCtx, models = models
        ) to null
    }

    fun runTest(model: String) {
        val (p, err) = build()
        if (p == null) {
            testResult = CodexProviderTestResult(error = err.orEmpty())
            return
        }
        testing = true
        testResult = null
        backend.testProvider(p, model) { res ->
            testing = false
            testResult = res
        }
    }

    fun runFetch() {
        val (p, err) = build()
        if (p == null) {
            error = err
            return
        }
        error = null
        fetchError = null
        fetching = true
        backend.fetchProviderModels(p) { out ->
            fetching = false
            if (out.success && out.models.isNotEmpty()) fetched = out.models else fetchError = out.error ?: "The endpoint listed no models."
        }
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().systemBarsPadding().imePadding()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onDismiss) { Icon(Icons.Outlined.Close, "Close") }
                    Text(if (isNew) "Add provider" else "Edit ${initial.name}", fontWeight = FontWeight.Bold, fontSize = 17.sp, modifier = Modifier.weight(1f))
                    TextButton(
                        enabled = !saving && name.isNotBlank() && baseUrl.isNotBlank(),
                        onClick = {
                            val (p, err) = build()
                            if (p == null) {
                                error = err
                                return@TextButton
                            }
                            saving = true
                            error = null
                            onSave(p) { e ->
                                saving = false
                                error = e
                            }
                        }
                    ) { Text(if (saving) "Saving…" else "Save", color = CodexAccent, fontWeight = FontWeight.Bold) }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
                Column(
                    Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    note?.let { Text(it, fontSize = 12.sp, color = muted) }
                    error?.let { Text(it, fontSize = 12.5.sp, color = QuotaRed, fontWeight = FontWeight.SemiBold) }

                    // ---- connection
                    EditorSection("Connection", "Where requests are sent") {
                        OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        OutlinedTextField(
                            baseUrl, { baseUrl = it }, label = { Text("Base URL") }, singleLine = true,
                            placeholder = { Text("https://api.example.com/v1") }, modifier = Modifier.fillMaxWidth(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                            supportingText = { Text("Requests go to <base URL>/responses (OpenAI's Responses API). It usually ends in /v1.") }
                        )
                        OutlinedTextField(
                            key, { key = it }, label = { Text("API key") }, singleLine = true,
                            placeholder = { Text(if (initial.api_key_hint != null) "unchanged (${initial.api_key_hint})" else "sk-…") },
                            visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(),
                            supportingText = { Text("Leave it empty for a local server that needs no key.") }
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            OutlinedButton(enabled = !testing && baseUrl.isNotBlank(), onClick = { runTest(models.firstOrNull()?.id ?: newModel.trim()) }) {
                                Icon(Icons.Outlined.NetworkCheck, null, Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Test connection")
                            }
                            Spacer(Modifier.width(10.dp))
                            if (testing) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = CodexAccent)
                        }
                        Text("Sends one short message to ${models.firstOrNull()?.id ?: newModel.trim().ifBlank { "the first model" }}.", fontSize = 11.sp, color = muted)
                        testResult?.let { TestResultView(it) }
                    }

                    // ---- models
                    EditorSection("Models (${models.size})", "These appear in the model picker. Tap one to set its context window, reasoning efforts or image support.") {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            OutlinedButton(enabled = !fetching && baseUrl.isNotBlank(), onClick = { runFetch() }) {
                                Icon(Icons.Outlined.CloudDownload, null, Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Fetch from endpoint")
                            }
                            Spacer(Modifier.width(10.dp))
                            if (fetching) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = CodexAccent)
                        }
                        Text("Reads {base URL}/models and detects model sizes and capabilities.", fontSize = 11.sp, color = muted)
                        fetchError?.let { msg ->
                            Surface(shape = RoundedCornerShape(10.dp), color = QuotaRed.copy(alpha = 0.1f), border = BorderStroke(1.dp, QuotaRed.copy(alpha = 0.35f)), modifier = Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text("Could not fetch the models", fontWeight = FontWeight.SemiBold, fontSize = 12.5.sp)
                                    Text(msg, fontSize = 11.5.sp)
                                }
                            }
                        }
                        models.forEach { m ->
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f).clickable { editingModel = m }.padding(vertical = 4.dp)) {
                                    Text(m.name?.takeIf { it.isNotBlank() } ?: m.id, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    val size = m.sizeLabel(draft)
                                    Text(
                                        listOfNotNull(m.id.takeIf { !m.name.isNullOrBlank() }, size ?: "context unknown (272K assumed): tap to set", m.effortLabel(), "images".takeIf { m.images }).joinToString(" · "),
                                        fontSize = 10.5.sp, fontFamily = FontFamily.Monospace,
                                        color = if (size != null) muted else QuotaAmber, maxLines = 2, overflow = TextOverflow.Ellipsis
                                    )
                                }
                                TextButton(enabled = !testing, onClick = { runTest(m.id) }, contentPadding = PaddingValues(horizontal = 8.dp)) {
                                    Text("Test", color = CodexAccent, fontSize = 12.sp)
                                }
                                IconButton(onClick = { editingModel = m }, modifier = Modifier.size(32.dp)) { Icon(Icons.Outlined.Edit, "Edit model", Modifier.size(16.dp)) }
                                IconButton(onClick = { models = models - m }, modifier = Modifier.size(32.dp)) { Icon(Icons.Outlined.Close, "Remove model", Modifier.size(16.dp)) }
                            }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            OutlinedTextField(
                                value = newModel, onValueChange = { newModel = it }, singleLine = true, modifier = Modifier.weight(1f),
                                placeholder = { Text("model id (e.g. gpt-4.1)", fontSize = 12.sp) },
                                textStyle = MaterialTheme.typography.bodySmall
                            )
                            IconButton(
                                enabled = newModel.isNotBlank() && newModel.none { it.isWhitespace() } && models.none { it.id == newModel.trim() },
                                onClick = {
                                    models = models + CodexProviderModel(newModel.trim())
                                    newModel = ""
                                }
                            ) { Icon(Icons.Outlined.Add, "Add model", tint = CodexAccent) }
                        }
                    }

                    // ---- advanced
                    EditorSection("Advanced", "Context size, headers, query parameters, retries and timeouts") {
                        OutlinedTextField(
                            defaultCtxText, { defaultCtxText = it }, label = { Text("Context window of models without one") }, singleLine = true,
                            isError = parseTokens(defaultCtxText) == null, placeholder = { Text("e.g. 128k (blank: 272K)") }, modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            headers, { headers = it }, label = { Text("Headers (Name: value, one per line)") }, minLines = 2, maxLines = 6,
                            placeholder = { Text("HTTP-Referer: https://example.com\nX-Title: Aura AI") },
                            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace), modifier = Modifier.fillMaxWidth()
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth()
                                .clickable { officialClient = !officialClient }
                                .semantics { role = Role.Switch; toggleableState = ToggleableState(officialClient) }
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text("Official Codex client identity", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                                Text("Sends codex_cli_rs as the client name (originator and User-Agent) instead of aura. Turn on for relays that only accept official Codex clients.", fontSize = 11.sp, color = muted)
                            }
                            Switch(checked = officialClient, onCheckedChange = { officialClient = it }, colors = SwitchDefaults.colors(checkedTrackColor = CodexAccent))
                        }
                        OutlinedTextField(
                            query, { query = it }, label = { Text("Query parameters (name=value, one per line)") }, minLines = 1, maxLines = 4,
                            placeholder = { Text("api-version=2025-04-01-preview") },
                            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace), modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            envKey, { envKey = it.filter { c -> c.isLetterOrDigit() || c == '_' } }, label = { Text("Key from an environment variable (optional)") }, singleLine = true,
                            placeholder = { Text("SAIL_API_KEY") }, modifier = Modifier.fillMaxWidth(),
                            supportingText = { Text("Its name on the server, e.g. SAIL_API_KEY. Used when no key is saved here.") }
                        )
                        OutlinedTextField(
                            retriesText, { retriesText = it.filter(Char::isDigit) }, label = { Text("Retries when a request fails (0 = never)") }, singleLine = true,
                            placeholder = { Text("Default") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            idleText, { idleText = it.filter(Char::isDigit) }, label = { Text("Stream idle timeout (seconds)") }, singleLine = true,
                            placeholder = { Text("Default") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    Text("Changes apply to new chats right away, and to chats already open after restarting the engine.", fontSize = 11.sp, color = muted)
                }
            }
        }
    }

    editingModel?.let { m ->
        ModelEditDialog(m, draft, onDismiss = { editingModel = null }) { updated ->
            models = models.map { if (it.id == m.id) updated else it }
            editingModel = null
        }
    }

    fetched?.let { list ->
        FetchedModelsDialog(name.ifBlank { initial.name }, list, models, onDismiss = { fetched = null }) { picked ->
            // fill in what the saved models lack, then add the new ones
            val byId = list.associateBy { it.id }
            models = models.map { m ->
                val f = byId[m.id] ?: return@map m
                m.copy(
                    context_length = m.context_length.takeIf { it > 0 } ?: f.context_length,
                    max_output_tokens = m.max_output_tokens.takeIf { it > 0 } ?: f.max_output_tokens,
                    efforts = m.efforts.ifEmpty { f.efforts },
                    default_effort = m.default_effort.ifBlank { f.default_effort },
                    images = m.images || f.images
                )
            } + picked.filter { p -> models.none { it.id == p.id } }
            fetched = null
        }
    }
}

@Composable
private fun EditorSection(title: String, subtitle: String, content: @Composable () -> Unit) {
    ClaudeCard {
        Text(title, fontWeight = FontWeight.Bold, fontSize = 14.sp)
        Text(subtitle, fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f))
        Column(Modifier.padding(top = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { content() }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ModelEditDialog(model: CodexProviderModel, provider: CodexProvider, onDismiss: () -> Unit, onSave: (CodexProviderModel) -> Unit) {
    val muted = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f)
    var name by remember { mutableStateOf(model.name.orEmpty()) }
    var ctx by remember { mutableStateOf(if (model.context_length > 0) model.context_length.toString() else "") }
    var out by remember { mutableStateOf(if (model.max_output_tokens > 0) model.max_output_tokens.toString() else "") }
    var images by remember { mutableStateOf(model.images) }
    var efforts by remember { mutableStateOf(model.efforts.toSet()) }
    var defaultEffort by remember { mutableStateOf(model.default_effort) }
    val ctxValue = parseTokens(ctx)
    val outValue = parseTokens(out)
    val ordered = EFFORTS.filter { it in efforts } + efforts.filter { it !in EFFORTS }
    val chipColors = FilterChipDefaults.filterChipColors(selectedContainerColor = CodexAccent.copy(alpha = 0.2f))
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(model.id, fontWeight = FontWeight.Bold, fontSize = 15.sp, fontFamily = FontFamily.Monospace) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { name = it }, label = { Text("Display name (optional)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(
                    ctx, { ctx = it }, label = { Text("Context window (tokens)") }, singleLine = true, isError = ctxValue == null,
                    placeholder = { Text(if (provider.default_context > 0) "default: ${codexTokenLabel(provider.default_context)}" else "e.g. 128k, 1m") },
                    modifier = Modifier.fillMaxWidth(),
                    supportingText = { Text("Compacts the chat before it reaches this size.") }
                )
                OutlinedTextField(
                    out, { out = it }, label = { Text("Max output tokens (optional)") }, singleLine = true, isError = outValue == null,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth()
                        .clickable { images = !images }
                        .semantics { role = Role.Switch; toggleableState = ToggleableState(images) }
                ) {
                    Text("Reads images", fontWeight = FontWeight.SemiBold, fontSize = 13.sp, modifier = Modifier.weight(1f))
                    Switch(checked = images, onCheckedChange = { images = it }, colors = SwitchDefaults.colors(checkedTrackColor = CodexAccent))
                }
                Text("Reasoning efforts", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                Text("The efforts the model accepts. With none selected, no reasoning setting is sent (for models that reject it).", fontSize = 11.sp, color = muted)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    EFFORTS.forEach { e ->
                        FilterChip(
                            selected = e in efforts, colors = chipColors, label = { Text(codexEffortLabel(e)) },
                            onClick = {
                                efforts = if (e in efforts) efforts - e else efforts + e
                                if (defaultEffort !in efforts) defaultEffort = ""
                            }
                        )
                    }
                }
                if (ordered.isNotEmpty()) {
                    Text("Default effort", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        (listOf("") + ordered).forEach { e ->
                            FilterChip(selected = defaultEffort == e, colors = chipColors, onClick = { defaultEffort = e }, label = { Text(codexEffortLabel(e)) })
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = ctxValue != null && outValue != null, onClick = {
                onSave(
                    model.copy(
                        name = name.trim().ifBlank { null }, context_length = ctxValue ?: 0, max_output_tokens = outValue ?: 0,
                        images = images, efforts = ordered, default_effort = defaultEffort.takeIf { it in ordered }.orEmpty()
                    )
                )
            }) { Text("OK", color = CodexAccent) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@Composable
private fun FetchedModelsDialog(
    providerName: String,
    models: List<CodexProviderModel>,
    current: List<CodexProviderModel>,
    onDismiss: () -> Unit,
    onAdd: (List<CodexProviderModel>) -> Unit
) {
    val existing = remember(current) { current.map { it.id }.toSet() }
    var picked by remember { mutableStateOf(emptySet<String>()) }
    var query by remember { mutableStateOf("") }
    val muted = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f)
    val shown = models.filter { query.isBlank() || it.id.contains(query, true) || it.name.orEmpty().contains(query, true) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("$providerName: ${models.size} models", fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (models.size > 8) {
                    OutlinedTextField(query, { query = it }, placeholder = { Text("Search") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                }
                Row {
                    TextButton(onClick = { picked = picked + shown.map { it.id }.filter { it !in existing } }) { Text("Select all") }
                    TextButton(onClick = { picked = picked - shown.map { it.id }.toSet() }) { Text("None") }
                }
                LazyColumn(Modifier.heightIn(max = 380.dp)) {
                    items(shown, key = { it.id }) { m ->
                        val added = m.id in existing
                        Row(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                                .clickable(enabled = !added) { picked = if (m.id in picked) picked - m.id else picked + m.id }
                                .semantics { role = Role.Checkbox; toggleableState = ToggleableState(added || m.id in picked) },
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(
                                checked = added || m.id in picked, onCheckedChange = null, enabled = !added,
                                colors = CheckboxDefaults.colors(checkedColor = CodexAccent)
                            )
                            Spacer(Modifier.width(6.dp))
                            Column(Modifier.weight(1f).padding(vertical = 4.dp)) {
                                Text(m.name?.takeIf { it.isNotBlank() } ?: m.id, fontSize = 13.sp)
                                Text(
                                    listOfNotNull(
                                        m.id.takeIf { !m.name.isNullOrBlank() }, m.sizeLabel(), m.effortLabel(),
                                        "images".takeIf { m.images }, "added".takeIf { added }
                                    ).joinToString(" · "),
                                    fontSize = 10.5.sp, fontFamily = FontFamily.Monospace, color = muted
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onAdd(models.filter { it.id in picked }) }) {
                Text(if (picked.isEmpty()) "Update details" else "Add ${picked.size}", color = CodexAccent)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}
