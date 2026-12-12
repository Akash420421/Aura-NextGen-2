package com.example.gemini.ui.teams

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Groups
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.example.gemini.data.teams.FreshCard
import com.example.gemini.data.teams.FreshRule
import com.example.gemini.data.teams.TeamCore
import com.example.gemini.data.teams.health.MemberHealth
import com.example.gemini.domain.model.AgentKind
import com.example.gemini.ui.chat.ChatViewModel
import com.example.gemini.ui.settings.SettingsSection
import com.example.gemini.ui.settings.search.searchableSetting
import kotlinx.coroutines.launch
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import com.example.gemini.ui.components.mergedIntoRow
import com.example.gemini.ui.components.toggleRowSemantics

/** Settings → Teams (docs/teams/08-ui.md): fresh chats per agent and per model (02-runtime.md § Fresh chats), the chat list. */
@Composable
fun TeamsSettings(vm: ChatViewModel, onBack: () -> Unit) {
    Column(Modifier.fillMaxSize().statusBarsPadding().imePadding()) {
        TeamsTopBar(title = "Teams settings", onBack = onBack)
        TeamsSettingsContent(vm, Modifier.weight(1f))
    }
}

/** The settings themselves: on the Teams page (Teams ⋮ → Settings) and in the app's Settings → Teams. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TeamsSettingsContent(vm: ChatViewModel, modifier: Modifier = Modifier, onOpenTeams: (() -> Unit)? = null) {
    // Teams starts with the app's screen; until then there is nothing to set
    if (!TeamCore.attached) return
    val company by TeamCore.company.collectAsState()
    val enabled by vm.enabledAgents.collectAsState()
    val agents = AgentKind.entries.filter { it != AgentKind.API_KEY && it in enabled }
    var newModelCard by remember { mutableStateOf<AgentKind?>(null) }
    var newModelId by remember { mutableStateOf("") }
    fun save(key: String, card: FreshCard?) {
        TeamCore.saveCompany(company.copy(fresh = if (card == null) company.fresh - key else company.fresh + (key to card)))
    }
    Column(modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
            // in the app's Settings: the way to the Teams page itself (members, teams, chats live there)
            onOpenTeams?.let { open ->
                Card(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 4.dp).clickable(onClick = open)) {
                    Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        androidx.compose.material3.Icon(androidx.compose.material.icons.Icons.Outlined.Groups, contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text("Open the Teams page", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            Text("Add members and teams, see their chats, tasks and routines. It is also in the page switcher (the grid button).", style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        androidx.compose.material3.Icon(androidx.compose.material.icons.Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                            contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            Row(Modifier.searchableSetting(
                SettingsSection.TEAMS, "Show team chats in the chat list", hint = "Chats members make themselves (groups, tasks). Your own chats with members are always listed. They never notify.",
                keywords = "list hide show"
            ).fillMaxWidth().toggleRowSemantics(company.showTeamChatsInList, { TeamCore.saveCompany(company.copy(showTeamChatsInList = it)) }).padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Show team chats in the chat list", style = MaterialTheme.typography.bodyLarge)
                    Text("Chats members make themselves (groups, tasks). Your own chats with members are always listed. They never notify.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(checked = company.showTeamChatsInList, onCheckedChange = { TeamCore.saveCompany(company.copy(showTeamChatsInList = it)) }, modifier = Modifier.mergedIntoRow())
            }
            SafetySettings()
            GrowthSettings()
            Text("Fresh chats", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.searchableSetting(
                SettingsSection.TEAMS, "Fresh chats", hint = "AI providers keep a chat's start ready (cached) only for a while, and nobody says exactly how long. After that, continuing a long chat reads the whole history again at full price. Here you decide, per agent, when a member's chat continues in a fresh chat that starts with a summary instead. The member still knows everything through the summary, its memory and its activity.", keywords = "new chat context reset summary"
            ).padding(top = 12.dp))
            Text(
                "AI providers keep a chat's start ready (cached) only for a while, and nobody says exactly how long. After that, continuing a long chat reads the whole history again at full price. Here you decide, per agent, when a member's chat continues in a fresh chat that starts with a summary instead. The member still knows everything through the summary, its memory and its activity.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            agents.forEach { a ->
                FreshCardEditor(MemberHealth.agentName(a), company.fresh[a.name], onChange = { save(a.name, it) })
            }
            val modelCards = company.fresh.keys.filter { ':' in it }.sorted()
            modelCards.forEach { key ->
                val agent = runCatching { AgentKind.valueOf(key.substringBefore(':')) }.getOrNull()
                FreshCardEditor("${agent?.let { MemberHealth.agentName(it) } ?: key.substringBefore(':')} · ${key.substringAfter(':')}",
                    company.fresh[key], onChange = { save(key, it) }, onRemove = { save(key, null) })
            }
            Text("Add a card for one model (it wins over its agent's card)", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.searchableSetting(
                SettingsSection.TEAMS, "Add a card for one model (it wins over its agent's card)", keywords = "fresh chats per model"
            ).padding(top = 12.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                agents.forEach { a -> FilterChip(selected = newModelCard == a, onClick = { newModelCard = a }, label = { Text(MemberHealth.agentName(a)) }) }
            }
            newModelCard?.let { a ->
                val models = MemberHealth.modelsOf(vm, a)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    models.forEach { m -> FilterChip(selected = newModelId == m.id, onClick = { newModelId = m.id }, label = { Text(m.displayName.ifBlank { m.id }) }) }
                }
                OutlinedTextField(value = newModelId, onValueChange = { newModelId = it }, label = { Text("Model id") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                TextButton(enabled = newModelId.isNotBlank(), onClick = {
                    save("${a.name}:${newModelId.trim()}", company.fresh[a.name] ?: FreshCard())
                    newModelCard = null; newModelId = ""
                }) { Text("Add card") }
            }
            Spacer(Modifier.height(48.dp))
    }
}

/** One fresh-chat card: every setting of [FreshCard] (null = the defaults). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FreshCardEditor(title: String, card0: FreshCard?, onChange: (FreshCard?) -> Unit, onRemove: (() -> Unit)? = null) {
    val card = card0 ?: FreshCard()
    var open by remember { mutableStateOf(false) }
    Card(Modifier.fillMaxWidth().padding(top = 10.dp)) {
        Column(Modifier.padding(12.dp)) {
            Row(Modifier.fillMaxWidth().clickable { open = !open }, verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    Text(summaryOf(card) + if (card0 == null) " (default)" else "", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text(if (open) "Close" else "Change", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            }
            if (!open) return@Column
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
                listOf("smart" to "Smart", "continue" to "Always continue", "fresh" to "Always start fresh").forEach { (k, label) ->
                    FilterChip(selected = card.mode == k, onClick = { onChange(card.copy(mode = k)) }, label = { Text(label) })
                }
            }
            Text("Rules (the first match starts fresh)", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 8.dp))
            card.rules.forEachIndexed { i, r ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    NumberField("Idle minutes", r.idleMinutes, Modifier.weight(1f)) { v -> onChange(card.copy(rules = card.rules.toMutableList().also { it[i] = r.copy(idleMinutes = v.coerceIn(1, 10_080)) })) }
                    Spacer(Modifier.width(8.dp))
                    NumberField("Bigger than (tokens)", r.minTokens, Modifier.weight(1f)) { v -> onChange(card.copy(rules = card.rules.toMutableList().also { it[i] = r.copy(minTokens = v.coerceAtLeast(0)) })) }
                    if (card.rules.size > 1) TextButton(onClick = { onChange(card.copy(rules = card.rules.filterIndexed { j, _ -> j != i })) }) { Text("Remove") }
                }
            }
            TextButton(onClick = { onChange(card.copy(rules = card.rules + FreshRule(240, 0))) }) { Text("Add rule") }
            Row {
                NumberField("Always continue below (tokens)", card.neverBelowTokens, Modifier.weight(1f)) { onChange(card.copy(neverBelowTokens = it.coerceAtLeast(0))) }
                Spacer(Modifier.width(8.dp))
                NumberField("Hard limit (tokens, 0 = off)", card.hardLimitTokens, Modifier.weight(1f)) { onChange(card.copy(hardLimitTokens = it.coerceAtLeast(0))) }
            }
            Text("Applies to", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 8.dp))
            FlowRow {
                Check("Your chats", card.dms) { onChange(card.copy(dms = it)) }
                Check("Groups and team chats", card.chats) { onChange(card.copy(chats = it)) }
                Check("Members' side chats", card.side) { onChange(card.copy(side = it)) }
                Check("Tasks", card.tasks) { onChange(card.copy(tasks = it)) }
            }
            Row {
                NumberField("Summary size (tokens)", card.summaryTokens, Modifier.weight(1f)) { onChange(card.copy(summaryTokens = it.coerceIn(300, 8_000))) }
                Spacer(Modifier.width(8.dp))
                NumberField("Last lines kept", card.keepLines, Modifier.weight(1f)) { onChange(card.copy(keepLines = it.coerceIn(0, 50))) }
            }
            Text("The fresh chat also gets", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 8.dp))
            FlowRow {
                Check("What it did elsewhere", card.withLifeLog) { onChange(card.copy(withLifeLog = it)) }
                Check("Open tasks", card.withOpenTasks) { onChange(card.copy(withOpenTasks = it)) }
                Check("Matching notes", card.withNotes) { onChange(card.copy(withNotes = it)) }
            }
            OutlinedTextField(value = card.summaryModel, onValueChange = { onChange(card.copy(summaryModel = it.trim())) },
                label = { Text("Model that writes the summary (empty: the member's)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            Row(Modifier.fillMaxWidth().toggleRowSemantics(card.showInChat, { onChange(card.copy(showInChat = it)) }), verticalAlignment = Alignment.CenterVertically) {
                Text("Show when a chat started fresh", modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                Switch(checked = card.showInChat, onCheckedChange = { onChange(card.copy(showInChat = it)) }, modifier = Modifier.mergedIntoRow())
            }
            Row {
                TextButton(onClick = { onChange(null) }) { Text("Back to defaults") }
                onRemove?.let { TextButton(onClick = it) { Text("Remove card") } }
            }
        }
    }
}

private fun summaryOf(c: FreshCard): String = when (c.mode) {
    "continue" -> "Always continues the same chat"
    "fresh" -> "Starts fresh after ${c.rules.firstOrNull()?.idleMinutes ?: 60} min idle"
    else -> c.rules.joinToString("; ") { "after ${it.idleMinutes} min idle when over ${it.minTokens / 1000}k tokens" }
        .replaceFirstChar { it.uppercase() } + if (c.hardLimitTokens > 0) "; always over ${c.hardLimitTokens / 1000}k" else ""
}

@Composable
private fun Check(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    // TalkBack: one item ("label, checked, checkbox"), the box itself isn't a second stop; touch is as before
    Row(Modifier.toggleable(value = checked, role = Role.Checkbox, onValueChange = onChange).padding(end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = checked, onCheckedChange = onChange, modifier = Modifier.mergedIntoRow())
        Text(label, style = MaterialTheme.typography.bodyMedium)
    }
}

/** A whole-number field that saves when the text is a number. */
@Composable
private fun NumberField(label: String, value: Int, modifier: Modifier = Modifier, onValue: (Int) -> Unit) {
    var text by remember(value) { mutableStateOf(value.toString()) }
    OutlinedTextField(
        value = text,
        onValueChange = { t -> text = t.filter { it.isDigit() }.take(7); text.toIntOrNull()?.let(onValue) },
        label = { Text(label) }, singleLine = true, modifier = modifier,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
    )
}


/** Notifications, quiet hours, the daily budget, access for everyone, "Always allow" rules (docs/teams/06 § Step 5, 09). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SafetySettings() {
    val company by TeamCore.company.collectAsState()
    val version by TeamCore.version.collectAsState()
    fun save(c: com.example.gemini.data.teams.CompanySettings) = TeamCore.saveCompany(c)
    Text("Notifications", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.searchableSetting(
        SettingsSection.TEAMS, "Notifications", hint = "Smart: replies and results you asked for, and anything that waits on you. Members talking among themselves never notify.", keywords = "alerts notify"
    ).padding(top = 12.dp))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf("smart" to "Smart", "needs_you" to "Only when work waits on me", "off" to "Off").forEach { (k, label) ->
            FilterChip(selected = company.notifyMode == k, onClick = { save(company.copy(notifyMode = k)) }, label = { Text(label) })
        }
    }
    Text("Smart: replies and results you asked for, and anything that waits on you. Members talking among themselves never notify.",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    val q = company.quiet
    Row(Modifier.searchableSetting(SettingsSection.TEAMS, "Quiet while Do Not Disturb is on", keywords = "dnd silent")
        .fillMaxWidth().toggleRowSemantics(q.followDnd, { save(company.copy(quiet = q.copy(followDnd = it))) }).padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("Quiet while Do Not Disturb is on", modifier = Modifier.weight(1f))
        Switch(checked = q.followDnd, onCheckedChange = { save(company.copy(quiet = q.copy(followDnd = it))) }, modifier = Modifier.mergedIntoRow())
    }
    Row(Modifier.searchableSetting(SettingsSection.TEAMS, "My own quiet hours", keywords = "schedule night silent")
        .fillMaxWidth().toggleRowSemantics(q.ownHours, { save(company.copy(quiet = q.copy(ownHours = it))) }), verticalAlignment = Alignment.CenterVertically) {
        Text("My own quiet hours", modifier = Modifier.weight(1f))
        Switch(checked = q.ownHours, onCheckedChange = { save(company.copy(quiet = q.copy(ownHours = it))) }, modifier = Modifier.mergedIntoRow())
    }
    if (q.ownHours) Row {
        OutlinedTextField(value = q.from, onValueChange = { v -> if (Regex("\\d{0,2}:?\\d{0,2}").matches(v)) save(company.copy(quiet = q.copy(from = v))) },
            label = { Text("From (HH:mm)") }, singleLine = true, modifier = Modifier.weight(1f))
        Spacer(Modifier.width(8.dp))
        OutlinedTextField(value = q.to, onValueChange = { v -> if (Regex("\\d{0,2}:?\\d{0,2}").matches(v)) save(company.copy(quiet = q.copy(to = v))) },
            label = { Text("To (HH:mm)") }, singleLine = true, modifier = Modifier.weight(1f))
    }
    Row(Modifier.searchableSetting(
        SettingsSection.TEAMS, "Still tell me when work waits on me", hint = "During quiet hours. Everything else waits for one summary at the end.", keywords = "blocked approval"
    ).fillMaxWidth().toggleRowSemantics(q.stillBlocked, { save(company.copy(quiet = q.copy(stillBlocked = it))) }), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Still tell me when work waits on me")
            Text("During quiet hours. Everything else waits for one summary at the end.", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = q.stillBlocked, onCheckedChange = { save(company.copy(quiet = q.copy(stillBlocked = it))) }, modifier = Modifier.mergedIntoRow())
    }
    // off unless the user turns it on (docs/teams/06-notifications.md § Step 5)
    val ms = company.morning
    Row(Modifier.searchableSetting(
        SettingsSection.TEAMS, "Morning summary", hint = "One quiet notification at this time with what happened since the last one, only if something did (while Aura AI is running).", keywords = "daily digest"
    ).fillMaxWidth().toggleRowSemantics(ms.on, { save(company.copy(morning = ms.copy(on = it))) }).padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Morning summary")
            Text("One quiet notification at this time with what happened since the last one, only if something did (while Aura AI is running).", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = ms.on, onCheckedChange = { save(company.copy(morning = ms.copy(on = it))) }, modifier = Modifier.mergedIntoRow())
    }
    if (ms.on) OutlinedTextField(value = ms.at, onValueChange = { v -> if (Regex("\\d{0,2}:?\\d{0,2}").matches(v)) save(company.copy(morning = ms.copy(at = v))) },
        label = { Text("Time (HH:mm)") }, singleLine = true, modifier = Modifier.fillMaxWidth())

    Text("Daily budget", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.searchableSetting(
        SettingsSection.TEAMS, "Daily budget", hint = "When it is used, members stop starting work on their own (handing out, side chats, routines); your own chats and tasks go on.", keywords = "turns limit cost day"
    ).padding(top = 16.dp))
    val used = remember(version) { runCatching { com.example.gemini.data.teams.safety.Budget.usedToday() }.getOrDefault(0 to 0) }
    Text("Today: ${used.first} member turns, ${used.second} of them on work members started themselves.",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    NumberField("Turns a day for work members start (0 = no limit)", company.dayTurnCap, Modifier.fillMaxWidth()) { save(company.copy(dayTurnCap = it.coerceAtLeast(0))) }
    Text("When it is used, members stop starting work on their own (handing out, side chats, routines); your own chats and tasks go on.",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

    Text("Fewer questions for a while", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.searchableSetting(
        SettingsSection.TEAMS, "Fewer questions for a while", hint = "Never above a member's highest level. Actions that reach outside (push, send, publish, pay) always ask.", keywords = "approval autonomy permission"
    ).padding(top = 16.dp))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(null to "Each member's own level", "auto" to "Auto for everyone", "full" to "Full for everyone").forEach { (k, label) ->
            FilterChip(selected = company.raiseTo == k, onClick = { save(company.copy(raiseTo = k)) }, label = { Text(label) })
        }
    }
    Text("Never above a member's highest level. Actions that reach outside (push, send, publish, pay) always ask.",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    val rules = remember(version) { if (TeamCore.attached) TeamCore.db.allowRules() else emptyList() }
    if (rules.isNotEmpty()) {
        Text("Always allowed", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 10.dp))
        rules.forEach { (mid, key) ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("${TeamCore.member(mid)?.name ?: "?"} · $key", modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                TextButton(onClick = { TeamCore.db.removeAllow(mid, key); TeamCore.bump() }) { Text("Remove") }
            }
        }
    }
}

/** Growth (docs/teams/05-growth.md): Import from Agent Memory, and what every member knows about the user (YOU.md). */
@Composable
private fun GrowthSettings() {
    val version by TeamCore.version.collectAsState()
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var importing by remember { mutableStateOf(false) }
    val g = com.example.gemini.data.teams.growth.Growth
    Text("Growth", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 16.dp))
    Text("Copies your global Agent Memory notes into what every member knows about you. Each memory is copied once; remove any line below.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    TextButton(modifier = Modifier.searchableSetting(
        SettingsSection.TEAMS, "Import from Agent Memory", hint = "Copies your global Agent Memory notes into what every member knows about you. Each memory is copied once; remove any line below.", keywords = "growth notes copy"
    ), enabled = !importing, onClick = {
        importing = true
        scope.launch {
            g.importAgentMemory().fold(
                { n -> com.example.gemini.ui.components.AppToastHelper.showToast(if (n > 0) (if ((n).toInt() == 1) "Imported $n note" else "Imported $n notes") else "Nothing new to import",
                    com.example.gemini.ui.components.ChatToastType.SUCCESS) },
                { e -> com.example.gemini.ui.components.AppToastHelper.showToast("Import failed: ${e.message ?: ""}", com.example.gemini.ui.components.ChatToastType.ERROR) }
            )
            importing = false
        }
    }) { Text("Import from Agent Memory") }
    Text("What members know about you", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, modifier = Modifier.searchableSetting(
        SettingsSection.TEAMS, "What members know about you", keywords = "profile facts growth"
    ).padding(top = 8.dp))
    val lines = remember(version) { g.youLines() }
    if (lines.isEmpty()) Text("Nothing yet. Members add lines when they learn something about you.", style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
    lines.forEach { line ->
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(line.removePrefix("- "), modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            TextButton(onClick = { g.removeYouLine(line) }) { Text("Remove") }
        }
    }
}
