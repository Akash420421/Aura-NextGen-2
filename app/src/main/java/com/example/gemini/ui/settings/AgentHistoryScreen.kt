package com.example.gemini.ui.settings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DeleteSweep
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import com.example.gemini.data.memory.MemoryBridgeClient
import com.example.gemini.ui.components.bouncyVerticalScroll
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/**
 * Settings -> Agents -> Agent memory & history -> Saved chats.
 */
@Composable
fun AgentHistoryScreen() {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    var reload by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var chats by remember { mutableStateOf<List<MemoryBridgeClient.HistoryChat>>(emptyList()) }
    var viewing by remember { mutableStateOf<Pair<MemoryBridgeClient.HistoryChat, String>?>(null) }
    var confirmClear by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(reload) {
        loading = true
        val res = MemoryBridgeClient.historyList()
        ensureActive()
        res.onSuccess { chats = it; error = null }
            .onFailure { error = it.message ?: "Could not load saved chats" }
        loading = false
    }

    Column(Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Saved chats", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                Text("Cleaned copies stored for cross-chat lookup", fontSize = 12.sp, color = muted)
            }
            if (chats.isNotEmpty()) {
                TextButton(onClick = { confirmClear = true }) {
                    Icon(Icons.Outlined.DeleteSweep, null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Clear all")
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        if (loading) {
            CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
        } else if (error != null) {
            Text(error!!, fontSize = 12.5.sp, color = MaterialTheme.colorScheme.error)
            TextButton(onClick = { reload++ }) { Text("Try again") }
        } else if (chats.isEmpty()) {
            Text("No saved chat transcripts yet.", fontSize = 13.sp, color = muted)
        } else {
            chats.forEach { c ->
                Surface(
                    onClick = {
                        scope.launch {
                            MemoryBridgeClient.historyGet(c.chatId).onSuccess { viewing = it }
                        }
                    },
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)
                ) {
                    Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
                        Text(
                            c.title.ifBlank { "Untitled chat" },
                            fontSize = 14.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        val meta = listOfNotNull(
                            c.agent.takeIf { it.isNotBlank() }?.let { agentLabel(it) },
                            c.projectName.takeIf { it.isNotBlank() },
                            formatDay(c.updated)
                        ).joinToString(" · ")
                        if (meta.isNotEmpty()) {
                            Spacer(Modifier.height(3.dp))
                            Text(meta, fontSize = 11.5.sp, color = muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }

    viewing?.let { (chat, initialText) ->
        var text by remember(chat.chatId) { mutableStateOf(initialText) }
        var saving by remember { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { if (!saving) viewing = null },
            properties = DialogProperties(usePlatformDefaultWidth = false),
            modifier = Modifier.fillMaxWidth(0.94f).widthIn(max = 560.dp),
            title = { Text(chat.title.ifBlank { "Saved chat" }, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    OutlinedTextField(
                        value = text,
                        onValueChange = { text = it },
                        minLines = 10,
                        maxLines = 18,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(enabled = !saving, onClick = {
                    saving = true
                    scope.launch {
                        MemoryBridgeClient.historySave(chat.chatId, text).onSuccess {
                            viewing = null
                            reload++
                        }
                        saving = false
                    }
                }) { Text(if (saving) "Saving…" else "Save") }
            },
            dismissButton = {
                Row {
                    TextButton(enabled = !saving, onClick = {
                        saving = true
                        scope.launch {
                            MemoryBridgeClient.deleteHistory(chat.chatId).onSuccess {
                                viewing = null
                                reload++
                            }
                            saving = false
                        }
                    }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
                    TextButton(enabled = !saving, onClick = { viewing = null }) { Text("Close") }
                }
            }
        )
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("Clear all saved chats?") },
            text = { Text("All saved chat transcripts on the bridge will be removed. Individual memories stay intact.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmClear = false
                    scope.launch {
                        MemoryBridgeClient.historyClear().onSuccess { reload++ }
                    }
                }) { Text("Clear all", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Cancel") } }
        )
    }
}
