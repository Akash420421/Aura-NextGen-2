package com.example.gemini.ui.settings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import android.content.Intent
import android.net.Uri
import com.example.gemini.ui.browser.BrowserExtension
import com.example.gemini.ui.browser.PluginBridge
import com.example.gemini.ui.browser.PluginRepo
import com.example.gemini.ui.browser.PluginVersions
import com.example.gemini.ui.browser.RepoPlugin
import com.example.gemini.ui.browser.RepoPluginDetails
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/** What one manifest permission means for the user; [sensitive] ones are shown with a warning. */
private data class PermissionInfo(val icon: ImageVector, val title: String, val text: String, val sensitive: Boolean)

private fun permissionInfo(name: String): PermissionInfo = when (name) {
    "antigemFiles" -> PermissionInfo(Icons.Outlined.Folder, "Your files and phone actions", "Read, change and delete files in your home folder and /sdcard, download files, and tap or type in browser tabs it can access.", true)
    "storage", "unlimitedStorage" -> PermissionInfo(Icons.Outlined.Storage, "Its own saved data", "Keep settings and data for itself.", false)
    "alarms" -> PermissionInfo(Icons.Outlined.Schedule, "Run on a schedule", "Wake itself up at set times, even when no agent is using it.", false)
    "downloads" -> PermissionInfo(Icons.Outlined.Download, "Download files", "Save files from the internet into its own Downloads folder.", false)
    "scripting" -> PermissionInfo(Icons.Outlined.Code, "Run code on websites", "Add its own code to the websites it can act on: it can read and change what you see there.", true)
    "debugger" -> PermissionInfo(Icons.Outlined.BugReport, "Full control of web pages", "Control the websites it can act on at a low level, including what you type there.", true)
    "cookies" -> PermissionInfo(Icons.Outlined.Cookie, "Website cookies", "Read and change cookies of the websites it can act on, which can include your logins.", true)
    "tabs" -> PermissionInfo(Icons.Outlined.Tab, "Browser tabs", "See the address and title of your open browser tabs.", false)
    "activeTab" -> PermissionInfo(Icons.Outlined.Tab, "The current tab", "Act on the browser tab that is open when it is used.", false)
    else -> PermissionInfo(Icons.Outlined.Extension, name, "A permission Aura AI doesn't describe.", false)
}

/** Site patterns that mean every website. */
private val ALL_SITES = setOf("<all_urls>", "*://*/*", "http://*/*", "https://*/*")

/** Host patterns may also sit in "permissions" (as the extension host reads them): split them out. */
private fun isHost(p: String) = p.contains("://") || p == "<all_urls>"

/** What an installed plugin asks for now (permissions, hosts, content-script pages), to show what an update adds. */
private fun installedAsks(extension: BrowserExtension): Set<String> {
    val asks = extension.permissions.toMutableSet()
    runCatching {
        val manifest = JSONObject(File(extension.dirPath, "manifest.json").readText())
        manifest.optJSONArray("host_permissions")?.let { a -> (0 until a.length()).forEach { asks += a.optString(it) } }
        val scripts = manifest.optJSONArray("content_scripts")
        if (scripts != null) for (i in 0 until scripts.length()) {
            val m = scripts.optJSONObject(i)?.optJSONArray("matches") ?: continue
            (0 until m.length()).forEach { asks += m.optString(it) }
        }
    }
    return asks
}

/**
 * Who made a repository plugin, where it comes from and what it can do, read from its manifest through the IDE
 * bridge. The same dialog is the View screen and the question before an install or update ([askFirst]): its button
 * installs, updates or reinstalls with what it showed ([onInstall] gets the details the user saw).
 */
@Composable
fun PluginDetailsDialog(repo: PluginRepo, plugin: RepoPlugin, installed: BrowserExtension?, askFirst: Boolean, busy: Boolean,
                        onInstall: (RepoPluginDetails) -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    var details by remember(repo.label, plugin.path) { mutableStateOf<RepoPluginDetails?>(null) }
    var error by remember(repo.label, plugin.path) { mutableStateOf<String?>(null) }
    var before by remember(installed?.dirPath) { mutableStateOf<Set<String>?>(null) }
    var showTools by remember { mutableStateOf(false) }
    LaunchedEffect(repo.label, plugin.path) {
        runCatching { PluginBridge.repoDetails(repo.label, plugin.path) }
            .onSuccess { details = it }.onFailure { error = it.message ?: it.toString() }
    }
    LaunchedEffect(installed?.dirPath) { before = installed?.let { withContext(Dispatchers.IO) { installedAsks(it) } } }

    val comparison = installed?.let { PluginVersions.compare(plugin.version, it.version) }
    val isUpdate = comparison != null && comparison > 0
    val confirmLabel = when { installed == null -> "Install"; isUpdate -> "Update"; else -> "Reinstall" }
    val title = when {
        !askFirst -> plugin.name
        isUpdate && installed != null -> "Update ${plugin.name} from ${PluginVersions.label(installed.version)} to ${PluginVersions.label(plugin.version)}?"
        else -> "Install ${plugin.name}?"
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    PluginIcon(plugin.iconUrl, 40.dp)
                    Spacer(Modifier.width(10.dp))
                    Column {
                        Text(details?.name?.ifBlank { null } ?: plugin.name, style = MaterialTheme.typography.titleSmall)
                        Text(PluginVersions.label(details?.version?.ifBlank { null } ?: plugin.version), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        (details?.id?.ifBlank { null } ?: plugin.id).takeIf { it.isNotBlank() }?.let {
                            Text("ID: $it", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                val d = details
                when {
                    error != null -> Text("Couldn't read this plugin: ${error.orEmpty()}", color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    d == null -> Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(10.dp))
                        Text("Reading the plugin…", style = MaterialTheme.typography.bodySmall)
                    }
                    else -> {
                        if (d.description.isNotBlank()) Text(d.description, style = MaterialTheme.typography.bodySmall)
                        InfoLine(Icons.Outlined.Person, "Made by", d.author.ifBlank { "Not stated" })
                        if (d.owner.isNotBlank()) InfoLine(Icons.Outlined.Shield, "Listed by", "@${d.owner} · a community plugin, reviewed by ${repo.slug} before it was listed")
                        val source = if (d.upstream.isNotBlank()) d.upstream.substringBefore('@') + " @ " + d.upstream.substringAfter('@').take(12)
                                     else repo.label + "/" + plugin.path
                        InfoLine(Icons.Outlined.Code, "Source", source)
                        if (d.license.isNotBlank()) InfoLine(Icons.Outlined.Info, "License", d.license)
                        if (d.files > 0) InfoLine(Icons.Outlined.FolderZip, "Size",
                            (if ((d.files).toInt() == 1) "${d.files} file" else "${d.files} files") + " · " + android.text.format.Formatter.formatShortFileSize(context, d.bytes))
                        PluginLinks(d)
                        HorizontalDivider()
                        PermissionsSection(d, installed, before)
                        HorizontalDivider()
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Outlined.Build, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            Spacer(Modifier.width(10.dp))
                            Text((if ((d.tools.size).toInt() == 1) "${d.tools.size} tool for agents" else "${d.tools.size} tools for agents"), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                            if (d.tools.isNotEmpty()) TextButton(onClick = { showTools = !showTools }) { Text(if (showTools) "Hide" else "Show") }
                        }
                        if (showTools) Text(d.tools.joinToString(", "), style = MaterialTheme.typography.bodySmall)
                        d.skills?.takeIf { it.isNotEmpty() }?.let { skills ->
                            InfoLine(Icons.Outlined.Description, (if ((skills.size).toInt() == 1) "${skills.size} skill" else "${skills.size} skills"), skills.joinToString(", "))
                        }
                        Text("Every plugin runs its code inside Aura AI and can use the internet. Install only plugins you trust.", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = details != null && !busy, onClick = { details?.let(onInstall) }) { Text(confirmLabel) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(if (askFirst) "Cancel" else "Close") } }
    )
}

/** The permissions, websites and pages the plugin asks for; for an installed plugin, what this version adds. */
@Composable
private fun PermissionsSection(d: RepoPluginDetails, installed: BrowserExtension?, before: Set<String>?) {
    val names = d.permissions.filterNot(::isHost).distinct()
    val hosts = (d.hostPermissions + d.permissions.filter(::isHost)).distinct()
    Text("What it can do", style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
    if (installed != null && before != null) {
        val added = (names + hosts + d.sites).filter { it !in before }.distinct()
        Surface(color = if (added.isEmpty()) MaterialTheme.colorScheme.surfaceVariant else MaterialTheme.colorScheme.errorContainer, shape = MaterialTheme.shapes.small) {
            Column(Modifier.fillMaxWidth().padding(10.dp)) {
                if (added.isEmpty()) Text("This update asks for nothing new.", style = MaterialTheme.typography.bodySmall)
                else {
                    Text("New in this update", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onErrorContainer)
                    Text(added.joinToString(", ") { if (isHost(it) || it in d.sites) it else permissionInfo(it).title },
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onErrorContainer)
                }
            }
        }
    }
    if (names.isEmpty() && hosts.isEmpty() && d.sites.isEmpty()) Text("It asks for no extra permissions.", style = MaterialTheme.typography.bodySmall)
    names.forEach { name ->
        val info = permissionInfo(name)
        PermissionRow(info.icon, info.title, info.text, info.sensitive)
    }
    if (hosts.isNotEmpty()) {
        val all = hosts.any { it in ALL_SITES }
        PermissionRow(Icons.Outlined.Public, "Websites it can act on",
            if (all) "All websites" else hosts.joinToString(", "), sensitive = all)
    }
    if (d.sites.isNotEmpty()) {
        val all = d.sites.any { it in ALL_SITES }
        PermissionRow(Icons.Outlined.Language, "Runs its code on these pages",
            if (all) "All websites" else d.sites.joinToString(", "), sensitive = all)
    }
}

/** Opens the plugin on GitHub: its code, its repository's issues (to report a problem to its author), the author's page. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PluginLinks(d: RepoPluginDetails) {
    val context = LocalContext.current
    fun open(url: String) {
        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }
    val links = listOfNotNull(
        d.sourceUrl.takeIf { it.isNotBlank() }?.let { Triple(Icons.Outlined.Code, "Code on GitHub", it) },
        d.issuesUrl.takeIf { it.isNotBlank() }?.let { Triple(Icons.Outlined.BugReport, "Report an issue", it) },
        d.authorUrl.takeIf { it.isNotBlank() }?.let { Triple(Icons.Outlined.Person, "Author's page", it) },
        d.homepage.takeIf { it.isNotBlank() && it != d.sourceUrl }?.let { Triple(Icons.Outlined.Public, "Homepage", it) }
    )
    if (links.isEmpty()) return
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        links.forEach { (icon, label, url) ->
            AssistChip(onClick = { open(url) }, label = { Text(label) }, leadingIcon = { Icon(icon, null, Modifier.size(AssistChipDefaults.IconSize)) })
        }
    }
}

@Composable
private fun PermissionRow(icon: ImageVector, title: String, text: String, sensitive: Boolean) {
    val tint = if (sensitive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
    Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}, verticalAlignment = Alignment.Top) {
        Icon(if (sensitive) Icons.Outlined.WarningAmber else icon, null, Modifier.size(18.dp), tint = tint)
        Spacer(Modifier.width(10.dp))
        Column {
            Text(title, style = MaterialTheme.typography.bodyMedium, color = if (sensitive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
            Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun InfoLine(icon: ImageVector, label: String, value: String) {
    Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}, verticalAlignment = Alignment.Top) {
        Icon(icon, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(10.dp))
        Column {
            Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(value, style = MaterialTheme.typography.bodySmall)
        }
    }
}
