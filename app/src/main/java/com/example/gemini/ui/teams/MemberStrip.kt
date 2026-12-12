package com.example.gemini.ui.teams

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.gemini.data.teams.TeamCore
import com.example.gemini.data.teams.health.MemberHealth
import com.example.gemini.ui.chat.ChatViewModel
import kotlinx.coroutines.launch

/** The member strip on a member's chat (docs/teams/08-ui.md § A DM): face, name, role, state; tap → the member's page. */
@Composable
fun TeamMemberStrip(vm: ChatViewModel, chatId: String?) {
    val version by TeamCore.version.collectAsState()
    val pending by TeamCore.pending.collectAsState()
    val m = remember(chatId, version, pending) { if (TeamCore.attached) TeamCore.memberOfChat(chatId) else null } ?: return
    val h = remember(m, version) { MemberHealth.check(vm, m) }
    val working = remember(m.id, version) { TeamCore.isWorking(m.id) }
    val isNew = chatId != null && chatId in pending
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.Button) { TeamsNav.open(m.id) }.padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        MemberFace(m, 30.dp, faceStateOf(m.id, m.paused, working, h.ok))
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(listOf(m.name, m.role).filter { it.isNotBlank() }.joinToString(" · "), style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                when {
                    isNew -> "New chat with ${m.name}: your first message starts it"
                    m.paused -> "Paused"
                    working -> TeamCore.stateLine(m.id).replaceFirstChar { it.uppercase() }
                    !h.ok -> "Can't work: ${h.reason}"
                    else -> "Team member · ${MemberHealth.agentName(m.agentKind)}"
                },
                style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = if (!h.ok && !m.paused) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/** In an empty new chat: "or chat with a member" faces; picking one turns this chat into that member's new chat. */
@Composable
fun TeamMemberPickerRow(vm: ChatViewModel, modifier: Modifier = Modifier) {
    val members by TeamCore.members.collectAsState()
    if (!TeamCore.attached || members.isEmpty()) return
    val scope = rememberCoroutineScope()
    Column(modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        Text("or chat with a team member", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally), modifier = Modifier.padding(top = 6.dp)) {
            items(members, key = { it.id }) { m ->
                Column(
                    Modifier
                        .clickable(role = Role.Button) { scope.launch { TeamsNav.startChatWith(vm, m) } }
                        .semantics { onClick(label = "Chat with ${m.name}") { scope.launch { TeamsNav.startChatWith(vm, m) }; true } }
                        .padding(4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    MemberFace(m, 40.dp)
                    Text(m.name, style = MaterialTheme.typography.labelSmall, maxLines = 1, modifier = Modifier.size(width = 56.dp, height = 18.dp))
                }
            }
        }
    }
}
