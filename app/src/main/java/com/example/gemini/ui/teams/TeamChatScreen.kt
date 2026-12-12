package com.example.gemini.ui.teams

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.gemini.data.teams.ChatKind
import com.example.gemini.data.teams.ChatLine
import com.example.gemini.data.teams.TeamCore
import com.example.gemini.data.teams.chats.ChatEngine
import com.example.gemini.ui.components.mergedIntoRow
import com.example.gemini.ui.components.toggleRowSemantics

/** A group, team chat or side chat on its own page (docs/teams/08-ui.md § Team chat screen). */
@Composable
fun TeamChatPage(chatId: String, isVisible: Boolean, onBack: () -> Unit) {
    val version by TeamCore.version.collectAsState()
    val chat = remember(chatId, version) { TeamCore.chat(chatId) }
    if (chat == null) {
        LaunchedEffect(Unit) { onBack() }
        return
    }
    var menu by remember { mutableStateOf(false) }
    var people by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().statusBarsPadding().imePadding()) {
        TeamsTopBar(title = chat.title, onBack = onBack) {
            IconButton(onClick = { menu = true }) { Icon(Icons.Outlined.MoreVert, contentDescription = "More") }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text("Members here") }, onClick = { menu = false; people = true })
                val muted = chat.mutedUntil > System.currentTimeMillis()
                if (muted) DropdownMenuItem(text = { Text("Unmute") }, onClick = { menu = false; TeamCore.muteChat(chatId, 0) })
                else {
                    DropdownMenuItem(text = { Text("Mute for 1 hour") }, onClick = { menu = false; TeamCore.muteChat(chatId, System.currentTimeMillis() + 3_600_000) })
                    DropdownMenuItem(text = { Text("Mute for 8 hours") }, onClick = { menu = false; TeamCore.muteChat(chatId, System.currentTimeMillis() + 8 * 3_600_000) })
                    DropdownMenuItem(text = { Text("Mute until I unmute") }, onClick = { menu = false; TeamCore.muteChat(chatId, Long.MAX_VALUE) })
                }
                if (chat.kind != ChatKind.TEAM) DropdownMenuItem(text = { Text("Delete chat") }, onClick = { menu = false; confirmDelete = true })
            }
        }
        TeamChatContent(chatId = chatId, isVisible = isVisible, modifier = Modifier.weight(1f))
    }
    if (people) HoldsDialog(chatId) { people = false }
    if (confirmDelete) AlertDialog(
        onDismissRequest = { confirmDelete = false },
        title = { Text("Delete this chat?") },
        text = { Text("Its lines are deleted. The members keep what they learned.") },
        confirmButton = { TextButton(onClick = { confirmDelete = false; TeamCore.deleteChat(chatId); onBack() }) { Text("Delete") } },
        dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } }
    )
}

/** Who is in the chat; switch one off to hold them here ("pause @Raj here"). */
@Composable
private fun HoldsDialog(chatId: String, onDismiss: () -> Unit) {
    val version by TeamCore.version.collectAsState()
    val chat = remember(chatId, version) { TeamCore.chat(chatId) } ?: return
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } },
        title = { Text("Members here") },
        text = {
            Column {
                Text("A member switched off is on hold here: skipped until you switch it on.", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                chat.memberIds.mapNotNull { TeamCore.member(it) }.forEach { m ->
                    Row(Modifier.fillMaxWidth().toggleRowSemantics(m.id !in chat.holds, { on -> ChatEngine.hold(chatId, m.id, !on) }).padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        MemberFace(m, 30.dp)
                        Spacer(Modifier.width(10.dp))
                        Text(if (m.id == chat.hostId) "${m.name} · host" else m.name, modifier = Modifier.weight(1f))
                        Switch(checked = m.id !in chat.holds, onCheckedChange = { on -> ChatEngine.hold(chatId, m.id, !on) }, modifier = Modifier.mergedIntoRow())
                    }
                }
            }
        }
    )
}

/** The lines, the working row, the queue strip and the composer (embedded in the team page too). */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun TeamChatContent(chatId: String, isVisible: Boolean, modifier: Modifier = Modifier) {
    val version by TeamCore.version.collectAsState()
    val speakingMap by ChatEngine.speaking.collectAsState()
    val queuedMap by ChatEngine.queued.collectAsState()
    val chat = remember(chatId, version) { TeamCore.chat(chatId) } ?: return
    val lines = remember(chatId, version) { TeamCore.lines(chatId) }
    val speaking = speakingMap[chatId]?.let { TeamCore.member(it) }
    val queued = queuedMap[chatId].orEmpty()
    val listState = rememberLazyListState()
    var text by remember(chatId) { mutableStateOf("") }
    var replyTo by remember(chatId) { mutableStateOf<ChatLine?>(null) }
    val context = LocalContext.current
    // seen while on screen: no unread dot, no notification for this chat
    DisposableEffect(chatId, isVisible) {
        if (isVisible) TeamsNav.viewing(chatId)
        onDispose { TeamsNav.notViewing(chatId) }
    }
    LaunchedEffect(lines.size, isVisible) {
        if (lines.isNotEmpty()) listState.animateScrollToItem(lines.size - 1)
        if (isVisible) {
            TeamCore.markRead(chatId)
            com.example.gemini.data.teams.attention.TeamNotifier.clear(chatId)
        }
    }
    Column(modifier.fillMaxWidth()) {
        if (chat.kind == ChatKind.SIDE) {
            Surface(color = MaterialTheme.colorScheme.surfaceVariant, modifier = Modifier.fillMaxWidth()) {
                Text("A side chat between colleagues. You can read it; writing here makes it a group with you.",
                    style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
            }
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = listState, contentPadding = PaddingValues(12.dp, 8.dp, 12.dp, 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (lines.isEmpty()) item {
                Text(
                    if (chat.kind == ChatKind.TEAM) "The team chat. Write to the team: its lead answers and pulls colleagues in. @Name asks one member, @all asks everyone."
                    else "Write to start. @Name asks one member, @all asks everyone; otherwise the host answers.",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(24.dp)
                )
            }
            items(lines, key = { it.seq }) { l ->
                LineRow(l, lines) { replyTo = l }
            }
        }
        if (speaking != null) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                MemberFace(speaking, 22.dp, FaceState.WORKING)
                Spacer(Modifier.width(8.dp))
                val busyElsewhere = TeamCore.stateLine(speaking.id).let { it != "in ${chat.title}" && it.startsWith("in ") }
                Text(if (busyElsewhere) "${speaking.name} will answer when free (${TeamCore.stateLine(speaking.id)})" else "${speaking.name} is answering…",
                    style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                TextButton(onClick = { ChatEngine.stop(chatId) }) { Text("Stop") }
            }
        }
        if (queued.isNotEmpty()) {
            LazyRow(Modifier.fillMaxWidth().padding(horizontal = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                items(queued.size) { i ->
                    AssistChip(onClick = { ChatEngine.dropQueued(chatId, i) }, label = { Text(queued[i].take(40), maxLines = 1) },
                        trailingIcon = { Icon(Icons.Outlined.Close, contentDescription = "Remove from the queue", modifier = Modifier.size(16.dp)) })
                }
            }
        }
        // @ suggestions while the last word starts with @
        val word = text.substringAfterLast(' ').substringAfterLast('\n')
        if (word.startsWith("@")) {
            val names = chat.memberIds.mapNotNull { TeamCore.member(it)?.name } + "all"
            LazyRow(Modifier.fillMaxWidth().padding(horizontal = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                items(names.filter { it.startsWith(word.drop(1), true) }) { n ->
                    AssistChip(onClick = { text = text.dropLast(word.length) + "@$n " }, label = { Text("@$n") })
                }
            }
        }
        replyTo?.let { r ->
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Replying to ${speakerName(r)}: ${r.text.take(50)}", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f),
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                IconButton(onClick = { replyTo = null }) { Icon(Icons.Outlined.Close, contentDescription = "Cancel reply") }
            }
        }
        Row(Modifier.fillMaxWidth().navigationBarsPadding().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(value = text, onValueChange = { text = it }, modifier = Modifier.weight(1f), maxLines = 6,
                placeholder = { Text(if (chat.kind == ChatKind.TEAM) "Write to the team" else "Write to the group") })
            IconButton(enabled = text.isNotBlank(), onClick = {
                ChatEngine.postUser(chatId, text.trim(), replyTo?.seq)
                text = ""
                replyTo = null
            }) { Icon(Icons.AutoMirrored.Outlined.Send, contentDescription = "Send") }
        }
    }
}

private fun speakerName(l: ChatLine) = when (l.speaker) {
    "user" -> "you"
    "core" -> "Aura AI"
    else -> TeamCore.member(l.speaker)?.name ?: "a former member"
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun LineRow(l: ChatLine, all: List<ChatLine>, onReply: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    var tellWrong by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val replied = l.replyTo?.let { r -> all.firstOrNull { it.seq == r } }
    when (l.speaker) {
        "core" -> if (l.taskRef != null) {
            // a task card: one line that updates in place; tap → the task
            Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth().clickable { TeamsNav.openTask(l.taskRef) }) {
                Text(l.text, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(10.dp))
            }
        } else Text(l.text, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
        "user" -> Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
            Column(
                Modifier.widthIn(max = 320.dp).background(MaterialTheme.colorScheme.primaryContainer, RoundedCornerShape(14.dp))
                    .combinedClickable(onClick = {}, onLongClick = { menu = true }).padding(horizontal = 12.dp, vertical = 8.dp)
            ) {
                replied?.let { Text("↪ ${speakerName(it)}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onPrimaryContainer) }
                Text(l.text, color = MaterialTheme.colorScheme.onPrimaryContainer, style = MaterialTheme.typography.bodyMedium)
            }
            LineMenu(menu, l, onDismiss = { menu = false }, onReply = onReply, onTellWrong = {}, context = context)
        }
        else -> {
            val m = TeamCore.member(l.speaker)
            Row(Modifier.fillMaxWidth().combinedClickable(onClick = {}, onLongClick = { menu = true })) {
                if (m != null) MemberFace(m, 30.dp) else Spacer(Modifier.size(30.dp))
                Spacer(Modifier.width(8.dp))
                Column(Modifier.weight(1f)) {
                    Text(m?.name ?: "a former member", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary)
                    com.example.gemini.ui.components.MarkdownContent(content = l.text)
                    l.digest?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    // the user's reaction (quiet feedback for the member's next turn, docs/teams/05-growth.md)
                    l.reactions?.let { r -> Text(if (r == "up") "👍 Good" else "👎 Not good", style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
                LineMenu(menu, l, onDismiss = { menu = false }, onReply = onReply, onTellWrong = { tellWrong = true }, context = context)
            }
            if (tellWrong && m != null) TellWrongDialog(m.name, onDismiss = { tellWrong = false }) { text ->
                tellWrong = false
                com.example.gemini.data.teams.growth.Growth.tellWrong(l.seq, text)
                com.example.gemini.ui.components.AppToastHelper.showToast("${m.name} gets this in the next turn; nothing runs now.", com.example.gemini.ui.components.ChatToastType.INFO)
            }
        }
    }
}

/** Long-press → "Tell Raj what was wrong": a short correction kept for the member's next turn (nothing runs now). */
@Composable
private fun TellWrongDialog(name: String, onDismiss: () -> Unit, onSend: (String) -> Unit) {
    var text by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Tell $name what was wrong") },
        text = {
            Column {
                Text("$name gets this in the next turn; nothing runs now.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedTextField(value = text, onValueChange = { text = it }, modifier = Modifier.fillMaxWidth().padding(top = 8.dp), maxLines = 5,
                    placeholder = { Text("What was wrong, in a line or two") })
            }
        },
        confirmButton = { TextButton(enabled = text.isNotBlank(), onClick = { onSend(text.trim()) }) { Text("Send") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@Composable
private fun LineMenu(open: Boolean, l: ChatLine, onDismiss: () -> Unit, onReply: () -> Unit, onTellWrong: () -> Unit, context: android.content.Context) {
    DropdownMenu(expanded = open, onDismissRequest = onDismiss) {
        TeamCore.member(l.speaker)?.let { m ->
            val g = com.example.gemini.data.teams.growth.Growth
            if (l.reactions != "up") DropdownMenuItem(text = { Text("👍 Good") }, onClick = { onDismiss(); g.react(l.seq, "up") })
            if (l.reactions != "down") DropdownMenuItem(text = { Text("👎 Not good") }, onClick = { onDismiss(); g.react(l.seq, "down") })
            if (l.reactions != null) DropdownMenuItem(text = { Text("Remove reaction") }, onClick = { onDismiss(); g.react(l.seq, null) })
            DropdownMenuItem(text = { Text("Tell ${m.name} what was wrong") }, onClick = { onDismiss(); onTellWrong() })
        }
        if (l.speaker != "user") DropdownMenuItem(text = { Text("Reply") }, onClick = { onDismiss(); onReply() })
        DropdownMenuItem(text = { Text("Copy") }, onClick = { onDismiss(); com.example.gemini.data.clipboard.SafeClipboard.copy(context, "Team chat", l.text) })
    }
}
