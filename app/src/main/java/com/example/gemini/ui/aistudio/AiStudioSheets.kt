package com.example.gemini.ui.aistudio

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Login
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.gemini.data.agent.aistudio.AiStudioChatBackend
import com.example.gemini.data.agent.aistudio.AiStudioGitHubRepo
import com.example.gemini.data.agent.aistudio.AiStudioIntegrationItem
import com.example.gemini.data.agent.aistudio.AiStudioVersionItem
import com.example.gemini.domain.model.AgentKind
import com.example.gemini.theme.QuotaGreen
import com.example.gemini.ui.agents.AgentSheetHeader
import com.example.gemini.ui.components.AiStudioAccent
import kotlinx.coroutines.launch

/** Native in-app GitHub repository import sheet backed by AI Studio's hidden bridge (zero browser leak). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AiStudioGitHubImportSheet(
    backend: AiStudioChatBackend,
    onDismiss: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(true) }
    var importingRepo by remember { mutableStateOf<String?>(null) }
    var needsAuth by remember { mutableStateOf(false) }
    var repos by remember { mutableStateOf<List<AiStudioGitHubRepo>>(emptyList()) }
    var message by remember { mutableStateOf<String?>(null) }
    var isError by remember { mutableStateOf(false) }

    fun refresh(search: String = query) {
        scope.launch {
            loading = true
            isError = false
            message = null
            val res = backend.loadGitHubRepos(search)
            loading = false
            if (res.isSuccess) {
                val (authNeeded, list) = res.getOrThrow()
                needsAuth = authNeeded
                repos = list
                if (!authNeeded && list.isEmpty()) {
                    message = "No repositories found yet. Connect GitHub in AI Studio or try another search."
                }
            } else {
                isError = true
                message = res.exceptionOrNull()?.message ?: "Could not load GitHub repositories."
            }
        }
    }

    LaunchedEffect(Unit) { refresh("") }
    DisposableEffect(Unit) {
        onDispose { backend.closeOverlays() }
    }

    val filtered = remember(repos, query) {
        val q = query.trim().lowercase()
        if (q.isEmpty()) repos
        else repos.filter {
            it.name.lowercase().contains(q) || it.branch.lowercase().contains(q)
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.background,
        tonalElevation = 0.dp,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp)
                .padding(bottom = 18.dp)
                .navigationBarsPadding()
        ) {
            AgentSheetHeader(
                agent = AgentKind.AI_STUDIO,
                title = "Import from GitHub",
                detail = if (loading) "Loading repositories…" else "${filtered.size} repo${if (filtered.size == 1) "" else "s"}",
                refreshing = loading,
                onRefresh = { refresh(query) }
            )
            Spacer(Modifier.height(10.dp))

            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                singleLine = true,
                leadingIcon = { Icon(Icons.Outlined.Search, null) },
                placeholder = { Text("Search repositories") },
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(10.dp))

            if (needsAuth) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Connect your GitHub account", fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp)
                        Text(
                            "GitHub OAuth requires opening the sign-in flow once. After connecting, repo browsing and import run directly inside Aura.",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f)
                        )
                        Button(
                            onClick = {
                                onDismiss()
                                backend.openGitHubOAuthInBrowser()
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = AiStudioAccent, contentColor = Color.White),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Icon(Icons.AutoMirrored.Outlined.Login, null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Connect GitHub", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            } else if (loading) {
                Box(modifier = Modifier.fillMaxWidth().padding(vertical = 28.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp, color = AiStudioAccent)
                }
            } else if (filtered.isEmpty()) {
                Text(
                    text = message ?: "No repositories match \"$query\".",
                    fontSize = 12.5.sp,
                    color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
                    modifier = Modifier.padding(vertical = 18.dp)
                )
            } else {
                message?.let { msg ->
                    Text(
                        msg,
                        fontSize = 12.sp,
                        color = if (isError) MaterialTheme.colorScheme.error else QuotaGreen,
                        modifier = Modifier.padding(bottom = 8.dp)
                    )
                }
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(filtered, key = { "${it.name}_${it.branch}_${it.index}" }) { repo ->
                        val isBusy = importingRepo == repo.name
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surface,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(repo.name, fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    if (repo.branch.isNotBlank()) {
                                        Text(repo.branch, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.58f))
                                    }
                                }
                                Spacer(Modifier.width(8.dp))
                                Button(
                                    enabled = importingRepo == null,
                                    onClick = {
                                        scope.launch {
                                            importingRepo = repo.name
                                            isError = false
                                            message = null
                                            val res = backend.importGitHubRepo(repo)
                                            importingRepo = null
                                            if (res.isSuccess) {
                                                message = "Imported ${repo.name}."
                                                onDismiss()
                                            } else {
                                                isError = true
                                                message = res.exceptionOrNull()?.message ?: "Import failed for ${repo.name}."
                                            }
                                        }
                                    },
                                    shape = RoundedCornerShape(10.dp),
                                    colors = ButtonDefaults.buttonColors(containerColor = AiStudioAccent, contentColor = Color.White),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                                ) {
                                    if (isBusy) {
                                        CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp, color = Color.White)
                                    } else {
                                        Text("Import", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Native in-app Versions sheet backed by AI Studio's hidden bridge. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AiStudioVersionsSheet(
    backend: AiStudioChatBackend,
    onDismiss: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var loading by remember { mutableStateOf(true) }
    var restoringIndex by remember { mutableStateOf<Int?>(null) }
    var items by remember { mutableStateOf<List<AiStudioVersionItem>>(emptyList()) }
    var message by remember { mutableStateOf<String?>(null) }
    var isError by remember { mutableStateOf(false) }

    fun refresh() {
        scope.launch {
            loading = true
            isError = false
            message = null
            val res = backend.loadVersions()
            loading = false
            if (res.isSuccess) {
                items = res.getOrThrow()
                if (items.isEmpty()) message = "No saved version snapshots detected for the active project."
            } else {
                isError = true
                message = res.exceptionOrNull()?.message ?: "Could not load project versions."
            }
        }
    }

    LaunchedEffect(Unit) { refresh() }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.background,
        tonalElevation = 0.dp,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp)
                .padding(bottom = 18.dp)
                .navigationBarsPadding()
        ) {
            AgentSheetHeader(
                agent = AgentKind.AI_STUDIO,
                title = "Versions",
                detail = if (loading) "Loading snapshots…" else "${items.size} snapshot${if (items.size == 1) "" else "s"}",
                refreshing = loading,
                onRefresh = { refresh() }
            )
            Spacer(Modifier.height(10.dp))

            if (loading) {
                Box(modifier = Modifier.fillMaxWidth().padding(vertical = 28.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp, color = AiStudioAccent)
                }
            } else if (items.isEmpty()) {
                Text(
                    message ?: "No version snapshots available.",
                    fontSize = 12.5.sp,
                    color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
                    modifier = Modifier.padding(vertical = 18.dp)
                )
            } else {
                message?.let { msg ->
                    Text(
                        msg,
                        fontSize = 12.sp,
                        color = if (isError) MaterialTheme.colorScheme.error else QuotaGreen,
                        modifier = Modifier.padding(bottom = 8.dp)
                    )
                }
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(items, key = { "${it.index}_${it.label}" }) { ver ->
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surface,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(ver.label, fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    if (ver.subtitle.isNotBlank()) {
                                        Text(ver.subtitle, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.58f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                                Spacer(Modifier.width(8.dp))
                                OutlinedButton(
                                    enabled = restoringIndex == null,
                                    onClick = {
                                        scope.launch {
                                            restoringIndex = ver.index
                                            val res = backend.restoreVersion(ver.index)
                                            restoringIndex = null
                                            if (res.isSuccess) {
                                                isError = false
                                                message = "Restored ${ver.label}."
                                            } else {
                                                isError = true
                                                message = res.exceptionOrNull()?.message ?: "Restore failed."
                                            }
                                        }
                                    },
                                    shape = RoundedCornerShape(10.dp),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                                ) {
                                    Text(if (restoringIndex == ver.index) "…" else "Restore", fontSize = 12.sp, color = AiStudioAccent)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Native in-app Instructions editor synced to AI Studio's hidden panel and persisted locally. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AiStudioInstructionsSheet(
    backend: AiStudioChatBackend,
    onDismiss: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val savedLocal by backend.customInstructions.collectAsState()
    var draft by remember(savedLocal) { mutableStateOf(savedLocal) }
    var loading by remember { mutableStateOf(true) }
    var saving by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var isError by remember { mutableStateOf(false) }

    fun refresh() {
        scope.launch {
            loading = true
            isError = false
            val res = backend.loadInstructions()
            loading = false
            if (res.isSuccess) {
                draft = res.getOrThrow()
            } else {
                isError = true
                message = res.exceptionOrNull()?.message ?: "Loaded local backup instructions."
            }
        }
    }

    LaunchedEffect(Unit) { refresh() }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.background,
        tonalElevation = 0.dp,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp)
                .padding(bottom = 18.dp)
                .navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            AgentSheetHeader(
                agent = AgentKind.AI_STUDIO,
                title = "Instructions",
                detail = if (loading) "Syncing…" else "Project instructions",
                refreshing = loading,
                onRefresh = { refresh() }
            )

            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it },
                placeholder = { Text("Add custom instructions for your website project…") },
                minLines = 5,
                maxLines = 10,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth()
            )

            message?.let { msg ->
                Text(
                    msg,
                    fontSize = 12.sp,
                    color = if (isError) MaterialTheme.colorScheme.error else QuotaGreen
                )
            }

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                OutlinedButton(onClick = onDismiss, shape = RoundedCornerShape(10.dp)) {
                    Text("Close", fontSize = 12.5.sp)
                }
                Spacer(Modifier.width(8.dp))
                Button(
                    enabled = !saving,
                    onClick = {
                        scope.launch {
                            saving = true
                            val res = backend.saveInstructions(draft)
                            saving = false
                            if (res.isSuccess) {
                                isError = false
                                message = "Saved instructions."
                            } else {
                                isError = true
                                message = res.exceptionOrNull()?.message ?: "Saved locally."
                            }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = AiStudioAccent, contentColor = Color.White),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Icon(Icons.Outlined.Check, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(if (saving) "Saving…" else "Save", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

/** Native in-app Integrations sheet (Google Drive, Google Sheets, etc.) backed by the hidden bridge. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AiStudioIntegrationsSheet(
    backend: AiStudioChatBackend,
    onDismiss: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var loading by remember { mutableStateOf(true) }
    var busyIndex by remember { mutableStateOf<Int?>(null) }
    var items by remember { mutableStateOf<List<AiStudioIntegrationItem>>(emptyList()) }
    var message by remember { mutableStateOf<String?>(null) }
    var isError by remember { mutableStateOf(false) }

    fun refresh() {
        scope.launch {
            loading = true
            isError = false
            message = null
            val res = backend.loadIntegrations()
            loading = false
            if (res.isSuccess) {
                items = res.getOrThrow()
                if (items.isEmpty()) {
                    message = "No integrations detected on the active AI Studio page."
                }
            } else {
                isError = true
                message = res.exceptionOrNull()?.message ?: "Could not load integrations."
            }
        }
    }

    LaunchedEffect(Unit) { refresh() }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.background,
        tonalElevation = 0.dp,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp)
                .padding(bottom = 18.dp)
                .navigationBarsPadding()
        ) {
            AgentSheetHeader(
                agent = AgentKind.AI_STUDIO,
                title = "Integrations",
                detail = if (loading) "Loading…" else "${items.size} integration${if (items.size == 1) "" else "s"}",
                refreshing = loading,
                onRefresh = { refresh() }
            )
            Spacer(Modifier.height(10.dp))

            if (loading) {
                Box(modifier = Modifier.fillMaxWidth().padding(vertical = 28.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp, color = AiStudioAccent)
                }
            } else if (items.isEmpty()) {
                Text(
                    message ?: "No integrations available for this project.",
                    fontSize = 12.5.sp,
                    color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
                    modifier = Modifier.padding(vertical = 18.dp)
                )
            } else {
                message?.let { msg ->
                    Text(
                        msg,
                        fontSize = 12.sp,
                        color = if (isError) MaterialTheme.colorScheme.error else QuotaGreen,
                        modifier = Modifier.padding(bottom = 8.dp)
                    )
                }
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(items, key = { "${it.index}_${it.name}" }) { item ->
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surface,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(item.name, fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    if (item.description.isNotBlank()) {
                                        Text(item.description, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.58f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                                Spacer(Modifier.width(8.dp))
                                OutlinedButton(
                                    enabled = busyIndex == null,
                                    onClick = {
                                        scope.launch {
                                            busyIndex = item.index
                                            val res = backend.toggleIntegration(item.index)
                                            busyIndex = null
                                            if (res.isSuccess) {
                                                refresh()
                                            } else {
                                                isError = true
                                                message = res.exceptionOrNull()?.message ?: "Could not update ${item.name}."
                                            }
                                        }
                                    },
                                    shape = RoundedCornerShape(10.dp),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                                ) {
                                    Text(
                                        text = when {
                                            busyIndex == item.index -> "…"
                                            item.connected -> "Connected"
                                            else -> "Connect"
                                        },
                                        fontSize = 12.sp,
                                        color = if (item.connected) QuotaGreen else AiStudioAccent
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
