package com.example.gemini.ui.teams

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.gemini.data.teams.Access
import com.example.gemini.data.teams.Member
import com.example.gemini.data.teams.MemberLook
import com.example.gemini.data.teams.ModelChoice
import com.example.gemini.data.teams.TeamCore
import com.example.gemini.data.teams.health.MemberHealth
import com.example.gemini.domain.model.AgentKind
import com.example.gemini.ui.chat.ChatViewModel
import com.example.gemini.ui.components.mergedIntoRow
import com.example.gemini.ui.components.toggleRowSemantics

/** Roles to start from: the soul text they suggest (the user can rewrite it). */
private val ROLES = listOf(
    "Lead" to "You lead the team: you split work, decide when something is good enough, and keep the user informed in short updates.",
    "Developer" to "You write clean, working code and test it before you say it is done. You explain changes briefly.",
    "Reviewer" to "You review work carefully: correctness first, then clarity. You point out concrete problems with how to fix them.",
    "Tester" to "You find bugs: you try edge cases, run the tests, and report exactly how to reproduce a problem.",
    "Researcher" to "You find facts and compare options, cite where things come from, and say how sure you are.",
    "Writer" to "You write clear, friendly text for people: docs, messages and summaries, short and well organized."
)

/** Create or edit a member (docs/teams/08-ui.md § Creating). One page with sensible defaults; advanced parts folded. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MemberEditor(vm: ChatViewModel, memberId: String?, onDone: (createdId: String?) -> Unit) {
    val members by TeamCore.members.collectAsState()
    val old = members.firstOrNull { it.id == memberId }
    val enabled by vm.enabledAgents.collectAsState()
    val agents = AgentKind.entries.filter { it != AgentKind.API_KEY && it in enabled }
    var name by remember { mutableStateOf(old?.name.orEmpty()) }
    var role by remember { mutableStateOf(old?.role.orEmpty()) }
    var about by remember { mutableStateOf(old?.about.orEmpty()) }
    var agent by remember { mutableStateOf(old?.agentKind ?: agents.firstOrNull() ?: AgentKind.CLAUDE) }
    var model by remember { mutableStateOf(old?.talk?.model.orEmpty()) }
    var effort by remember { mutableStateOf(old?.talk?.effort.orEmpty()) }
    var separateWork by remember { mutableStateOf(old?.work != null) }
    var workModel by remember { mutableStateOf(old?.work?.model.orEmpty()) }
    var workEffort by remember { mutableStateOf(old?.work?.effort.orEmpty()) }
    var access by remember { mutableStateOf(old?.access ?: Access.EDIT) }
    var folder by remember { mutableStateOf(old?.folder.orEmpty()) }
    var look by remember { mutableStateOf(old?.look ?: MemberLook(pet = MEMBER_AVATARS[members.size % MEMBER_AVATARS.size], colorSet = members.size % 4)) }
    var soul by remember { mutableStateOf(memberId?.let { TeamCore.readFile(it, "SOUL.md") }.orEmpty()) }
    var advanced by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    Column(Modifier.fillMaxSize().statusBarsPadding().imePadding()) {
        TeamsTopBar(title = if (old == null) "New member" else "Edit ${old.name}", onBack = { onDone(null) }) {
            TextButton(onClick = {
                val preview = Member(id = old?.id ?: "", name = TeamCore.cleanName(name), role = role.trim(), about = about.trim(), look = look,
                    agent = agent.name, talk = ModelChoice(model, effort),
                    work = if (separateWork) ModelChoice(workModel, workEffort) else null, access = access,
                    accessCeiling = if (Access.rank(access) > Access.rank(old?.accessCeiling ?: Access.EDIT)) access else old?.accessCeiling ?: Access.EDIT,
                    folder = folder.trim().ifBlank { null })
                if (old == null) {
                    TeamCore.createMember(TeamCore.NewMember(name = name, agent = agent, role = role, about = about, model = model, effort = effort,
                        soul = soul, access = access, folder = preview.folder, look = look,
                        workModel = if (separateWork) workModel else "", workEffort = if (separateWork) workEffort else ""))
                        .onSuccess { onDone(it.id) }.onFailure { error = it.message }
                } else {
                    TeamCore.updateMember(old.copy(name = preview.name, role = preview.role, about = preview.about, look = look, agent = agent.name,
                        talk = preview.talk, work = preview.work, access = access, accessCeiling = preview.accessCeiling, folder = preview.folder))
                        .onSuccess {
                            TeamCore.writeFile(old.id, "SOUL.md", soul.trim() + "\n")
                            onDone(null)
                        }.onFailure { error = it.message }
                }
            }) { Text("Save") }
        }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(vertical = 4.dp)) }
            OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Name (one word)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            Label("Face")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                MEMBER_AVATARS.forEach { k ->
                    val selected = look.kind == "pet" && look.pet == k
                    Box(
                        Modifier.size(52.dp).clip(CircleShape)
                            .border(if (selected) 3.dp else 0.dp, if (selected) MaterialTheme.colorScheme.primary else androidx.compose.ui.graphics.Color.Transparent, CircleShape)
                            .selectable(selected = selected, role = Role.RadioButton) { look = look.copy(kind = "pet", pet = k) },
                        contentAlignment = Alignment.Center
                    ) {
                        FaceArt(MemberLook(kind = "pet", pet = k, colorSet = look.colorSet), if (selected) 50.dp else 40.dp, name)
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Colours", style = MaterialTheme.typography.bodySmall)
                (0..3).forEach { i ->
                    FilterChip(selected = look.colorSet == i, onClick = { look = look.copy(colorSet = i) }, label = { Text("${i + 1}") })
                }
            }
            Label("Role")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ROLES.forEach { (r, s) ->
                    FilterChip(selected = role == r, onClick = {
                        role = r
                        if (soul.isBlank() || ROLES.any { it.second == soul.trim() }) soul = s
                    }, label = { Text(r) })
                }
            }
            OutlinedTextField(value = role, onValueChange = { role = it }, label = { Text("Role") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(value = about, onValueChange = { about = it }, label = { Text("One line colleagues see") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            Label("Agent")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                agents.forEach { a ->
                    FilterChip(selected = agent == a, onClick = {
                        if (agent != a) { agent = a; model = ""; effort = ""; workModel = ""; workEffort = "" }
                    }, label = { Text(MemberHealth.agentName(a)) })
                }
            }
            if (old != null && old.agentKind != agent) {
                Text("Changing the agent starts new chats for ${old.name} (its old chats stay, read-only for it).",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            ModelPicker(vm, agent, "Model for chats", model, effort, { model = it; effort = "" }, { effort = it })
            Row(Modifier.fillMaxWidth().toggleRowSemantics(separateWork, { separateWork = it }).padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("A different model for tasks", style = MaterialTheme.typography.bodyMedium)
                    Text("Talk fast, work deep: a quick model for chats, a strong one for work", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(checked = separateWork, onCheckedChange = { separateWork = it }, modifier = Modifier.mergedIntoRow())
            }
            if (separateWork) ModelPicker(vm, agent, "Model for tasks", workModel, workEffort, { workModel = it; workEffort = "" }, { workEffort = it })
            Label("Personality (soul)")
            OutlinedTextField(value = soul, onValueChange = { soul = it }, placeholder = { Text("Who is this member? How do they talk and work?") },
                minLines = 4, modifier = Modifier.fillMaxWidth())
            Row(Modifier.fillMaxWidth().clickable { advanced = !advanced }.padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(if (advanced) "Hide advanced" else "Advanced: access and folder", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            }
            if (advanced) {
                Label("What it may do without asking")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(Access.TALK to "Talk only", Access.READ to "Read", Access.EDIT to "Edit", Access.AUTO to "Auto", Access.FULL to "Full").forEach { (k, label) ->
                        FilterChip(selected = access == k, onClick = { access = k }, label = { Text(label) })
                    }
                }
                Text(
                    when (access) {
                        Access.TALK -> "Only talks and uses its team tools. No files, no commands."
                        Access.READ -> "Reads files and searches; changes nothing."
                        Access.EDIT -> "Changes files and runs everyday commands in its folder; risky ones ask."
                        Access.AUTO -> "Only risky actions ask."
                        else -> "Everything, except actions that reach outside (push, send, publish, pay): those always ask."
                    },
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(value = folder, onValueChange = { folder = it }, label = { Text("Work folder (empty: home)") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
            }
            Spacer(Modifier.height(32.dp))
        }
    }
}

@Composable
private fun Label(text: String) {
    Text(text, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 14.dp, bottom = 6.dp))
}

/** A model of the agent (only what it offers now; "Agent's default" = none chosen) and its thinking level. */
@Composable
internal fun ModelPicker(vm: ChatViewModel, agent: AgentKind, label: String, model: String, effort: String, onModel: (String) -> Unit, onEffort: (String) -> Unit) {
    val models = MemberHealth.modelsOf(vm, agent)
    var open by remember { mutableStateOf(false) }
    var openEffort by remember { mutableStateOf(false) }
    Label(label)
    Box {
        val shown = models.firstOrNull { it.id == model }?.displayName ?: model.ifBlank { "Agent's default" }
        val missing = model.isNotBlank() && models.isNotEmpty() && models.none { it.id == model }
        TextButton(onClick = { open = true }) { Text(if (missing) "$shown (no longer offered)" else shown, color = if (missing) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary) }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(text = { Text("Agent's default") }, onClick = { open = false; onModel("") })
            models.forEach { m -> DropdownMenuItem(text = { Text(m.displayName.ifBlank { m.id }) }, onClick = { open = false; onModel(m.id) }) }
            if (models.isEmpty()) DropdownMenuItem(text = { Text("The model list is not loaded yet") }, onClick = { open = false }, enabled = false)
        }
    }
    val levels = MemberHealth.effortLevels(vm, agent, model)
    if (levels.isNotEmpty()) Box {
        TextButton(onClick = { openEffort = true }) { Text("Thinking: ${effort.ifBlank { "Model default" }}") }
        DropdownMenu(expanded = openEffort, onDismissRequest = { openEffort = false }) {
            DropdownMenuItem(text = { Text("Model default") }, onClick = { openEffort = false; onEffort("") })
            levels.forEach { l -> DropdownMenuItem(text = { Text(l) }, onClick = { openEffort = false; onEffort(l) }) }
        }
    }
}
