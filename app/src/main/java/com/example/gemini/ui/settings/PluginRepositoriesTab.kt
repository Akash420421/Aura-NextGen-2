package com.example.gemini.ui.settings

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.FolderZip
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.gemini.ui.claude.ClaudeCard
import com.example.gemini.ui.browser.PluginRepo
import com.example.gemini.ui.browser.PluginRepositories
import com.example.gemini.ui.browser.PluginVersions
import com.example.gemini.ui.browser.RepoPlugin
import com.example.gemini.ui.browser.RepoPluginDetails
import kotlinx.coroutines.launch
import com.example.gemini.ui.settings.search.searchableSetting

/**
 * Settings → Custom AntiGem Plugins → Repositories: GitHub repositories of plugin folders, their plugins with
 * install/update status, and the guide for hosting one. [runOperation]'s result is shown as a notice.
 */
@Composable
fun PluginRepositoriesTab(busy: Boolean, runOperation: (suspend () -> String?) -> Unit, folderTaken: (String) -> Boolean, freeFolder: (String) -> String) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var input by remember { mutableStateOf("") }
    var addError by remember { mutableStateOf<String?>(null) }
    var guide by remember { mutableStateOf<String?>(null) }
    // A new install whose default folder name is taken waits here for another name (with what the user approved)
    var pending by remember { mutableStateOf<Triple<PluginRepo, RepoPlugin, RepoPluginDetails>?>(null) }
    var folder by remember { mutableStateOf("") }
    // The plugin whose details dialog is open; askFirst: opened by Install/Update rather than View
    var details by remember { mutableStateOf<Triple<PluginRepo, RepoPlugin, Boolean>?>(null) }

    fun install(repo: PluginRepo, plugin: RepoPlugin, name: String, shown: RepoPluginDetails) = runOperation {
        val installed = PluginRepositories.install(repo, plugin, name, updateId = null, shown = shown)
        "Installed ${installed.folderName} ${PluginVersions.label(installed.version)} from ${repo.label}"
    }
    // runs after the user saw and approved the plugin's details ([shown]) in PluginDetailsDialog
    fun installOrUpdate(repo: PluginRepo, plugin: RepoPlugin, shown: RepoPluginDetails) {
        val installed = PluginRepositories.installedFor(repo, plugin)
        if (installed != null) runOperation {
            val updated = PluginRepositories.install(repo, plugin, installed.folderName, installed.id, shown = shown)
            "Updated ${updated.folderName}: ${PluginVersions.label(installed.version)} → ${PluginVersions.label(updated.version)}"
        } else {
            val name = plugin.path.substringAfterLast('/').replace(Regex("[^A-Za-z0-9._-]"), "-").trimStart('.', '-', '_').take(64).ifBlank { "plugin" }
            if (folderTaken(name)) { pending = Triple(repo, plugin, shown); folder = freeFolder(name) } else install(repo, plugin, name, shown)
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        ClaudeCard(Modifier.searchableSetting(SettingsSection.WEBVIEW_EXTENSIONS, "Host your own repository", keywords = "guide publish github")) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Host your own repository", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.semantics { heading() })
                    Text("Layout guide and ${PluginRepositories.INDEX}", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                IconButton(onClick = { guide = runCatching { readBundledGuide(context) }.getOrElse { "Guide not found: ${it.message}" } }) { Icon(Icons.Outlined.Visibility, "View guide") }
                IconButton(onClick = { scope.launch { saveToDownloads(context, "antigem-plugin-repository.md", readBundledGuide(context)) } }) { Icon(Icons.Outlined.Download, "Download guide") }
            }
        }
        ClaudeCard(Modifier.searchableSetting(SettingsSection.WEBVIEW_EXTENSIONS, "Plugin SDK for PC", hint = "Docs and examples ZIP for building plugins.", keywords = "download docs examples zip")) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Plugin SDK for PC", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.semantics { heading() })
                    Text("Docs and examples ZIP for building plugins.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                IconButton(onClick = { scope.launch { saveToDownloads(context, "antigem-plugin-sdk.zip", bundledSdkZip(context), "application/zip") } }) { Icon(Icons.Outlined.FolderZip, "Download plugin SDK ZIP") }
            }
        }
        ClaudeCard {
            Text("Add GitHub repository", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SlimPanelInput(
                    value = input,
                    onValueChange = { input = it; addError = null },
                    placeholder = "owner/repo or URL",
                    accent = Color(0xFF171717),
                    imeAction = ImeAction.Done,
                    modifier = Modifier
                        .weight(1f)
                        .searchableSetting(SettingsSection.WEBVIEW_EXTENSIONS, "GitHub repository", hint = "Only add repositories you trust.", keywords = "add plugin source")
                )
                Button(
                    enabled = input.isNotBlank(),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF171717), contentColor = Color.White),
                    modifier = Modifier.heightIn(min = 42.dp),
                    onClick = {
                        runCatching { PluginRepositories.parse(input).also { PluginRepositories.add(it) } }
                            .onSuccess { repo -> input = ""; scope.launch { PluginRepositories.refresh(repo) } }
                            .onFailure { addError = it.message }
                    }
                ) { Text("Add", fontSize = 13.sp) }
            }
            Spacer(Modifier.height(4.dp))
            Text(
                addError ?: "Only add repositories you trust: plugins run code on your device.",
                fontSize = 11.5.sp,
                color = if (addError != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        if (PluginRepositories.repos.isEmpty()) Text("No repositories added.", style = MaterialTheme.typography.bodySmall)
        PluginRepositories.repos.forEach { repo ->
            val listing = PluginRepositories.listings[repo.label]
            ClaudeCard {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(listing?.title ?: repo.label, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.semantics { heading() })
                            if (listing?.title != null && listing.title != repo.label) Text(repo.label, fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (repo.label in PluginRepositories.loading) CircularProgressIndicator(Modifier.size(20.dp).semantics { contentDescription = "Checking…" }, strokeWidth = 2.dp, color = Color(0xFF171717))
                        else IconButton(onClick = { scope.launch { PluginRepositories.refresh(repo) } }) { Icon(Icons.Outlined.Refresh, "Check for updates") }
                        IconButton(onClick = { PluginRepositories.remove(repo) }) { Icon(Icons.Outlined.Delete, "Remove repository") }
                    }
                    PluginRepositories.errors[repo.label]?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
                    if (listing != null && listing.plugins.isEmpty()) Text("This repository lists no plugins.", style = MaterialTheme.typography.bodySmall)
                    listing?.plugins?.forEach { plugin ->
                        RepoPluginRow(repo, plugin, busy, onView = { details = Triple(repo, plugin, false) }, onInstall = { details = Triple(repo, plugin, true) })
                    }
                }
            }
        }
    }

    guide?.let { MarkdownViewerDialog("Plugin repository guide", it, "antigem-plugin-repository.md") { guide = null } }
    details?.let { (repo, plugin, askFirst) ->
        PluginDetailsDialog(repo, plugin, PluginRepositories.installedFor(repo, plugin), askFirst, busy,
            onInstall = { shown -> details = null; installOrUpdate(repo, plugin, shown) }, onDismiss = { details = null })
    }
    pending?.let { (repo, plugin, shown) ->
        val taken = folderTaken(folder)
        AlertDialog(
            onDismissRequest = { pending = null }, title = { Text("Install ${plugin.name}") },
            text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("A plugin already uses the folder ${plugin.path.substringAfterLast('/')}. Choose another folder name for this one.")
                OutlinedTextField(value = folder, onValueChange = { folder = it }, label = { Text("Folder name") }, singleLine = true,
                    isError = taken, supportingText = if (taken) {{ Text("A plugin already uses this folder name") }} else null)
            } },
            confirmButton = { TextButton(enabled = folder.isNotBlank() && !taken, onClick = { val name = folder.trim(); pending = null; install(repo, plugin, name, shown) }) { Text("Install") } },
            dismissButton = { TextButton(onClick = { pending = null }) { Text("Cancel") } }
        )
    }
}

/** One plugin of a repository: who made it, its install state, and View / Install (both open [PluginDetailsDialog]). */
@Composable
private fun RepoPluginRow(repo: PluginRepo, plugin: RepoPlugin, busy: Boolean, onView: () -> Unit, onInstall: () -> Unit) {
    val installed = PluginRepositories.installedFor(repo, plugin)
    val comparison = installed?.let { PluginVersions.compare(plugin.version, it.version) }
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            PluginIcon(plugin.iconUrl, 36.dp)
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text("${plugin.name} · ${PluginVersions.label(plugin.version)}", style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                // a community plugin: made by someone else, reviewed and listed by this repository, installed from theirs
                if (plugin.owner.isNotBlank()) Text("Community · by @${plugin.owner} · from ${plugin.upstream}",
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.tertiary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                else if (plugin.author.isNotBlank()) Text("By ${plugin.author}",
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.tertiary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (plugin.description.isNotBlank()) Text(plugin.description, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (installed != null) Text(when {
                    comparison == null -> "Installed ${PluginVersions.label(installed.version)} as ${installed.folderName}"
                    comparison > 0 -> "Update available: ${PluginVersions.label(installed.version)} → ${PluginVersions.label(plugin.version)}"
                    comparison == 0 -> "Installed · up to date"
                    else -> "Installed ${PluginVersions.label(installed.version)} is newer than this repository's"
                }, style = MaterialTheme.typography.labelSmall, color = if (comparison != null && comparison > 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onView) { Text("View") }
            Spacer(Modifier.width(6.dp))
            when {
                installed == null -> Button(enabled = !busy, onClick = onInstall, contentPadding = PaddingValues(horizontal = 14.dp)) { Text("Install") }
                comparison != null && comparison > 0 -> Button(enabled = !busy, onClick = onInstall, contentPadding = PaddingValues(horizontal = 14.dp)) { Text("Update") }
                else -> TextButton(enabled = !busy, onClick = onInstall) { Text("Reinstall") }
            }
        }
    }
}

/** Real progress of a repository install or update; the bar only moves without a percentage while the size is unknown. */
@Composable
internal fun PluginInstallProgress(progress: com.example.gemini.ui.browser.RepoInstallProgress, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    fun size(bytes: Long) = android.text.format.Formatter.formatShortFileSize(context, bytes)
    val fraction = progress.fraction
    val files = if (progress.filesTotal > 0) "${progress.filesDone}/${progress.filesTotal} files" else null
    val label = when (progress.phase) {
        "listing" -> "Reading the repository…"
        "downloading" -> listOfNotNull(
            "Downloading", files,
            if (progress.bytesTotal > 0) "${size(progress.bytesDone)} / ${size(progress.bytesTotal)}" else size(progress.bytesDone)
        ).joinToString(" · ")
        "extracting" -> listOfNotNull("Extracting", files).joinToString(" · ")
        "installing" -> "Installing…"
        else -> "Starting plugin…"
    }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        // the text below says the same (phase and percentage): the bar isn't a second stop for TalkBack
        if (fraction != null) LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth().clearAndSetSemantics { })
        else LinearProgressIndicator(Modifier.fillMaxWidth().clearAndSetSemantics { })
        if (progress.note.isNotBlank()) Text(progress.note, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
        Row(Modifier.fillMaxWidth()) {
            Text(label, style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (fraction != null) Text("${(fraction * 100).toInt()}%", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
        }
    }
}
