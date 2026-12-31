package com.example.gemini.ui.settings

import com.example.gemini.ui.components.bouncyVerticalScroll
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.gemini.data.remote.CustomSlashCommand
import com.example.gemini.data.remote.CustomSlashCommands
import com.example.gemini.ui.browser.BrowserExtensionManager

@Composable
fun CustomSlashCommandsScreen() {
    val context = LocalContext.current
    LaunchedEffect(Unit) { CustomSlashCommands.init(context) }
    var editing by remember { mutableStateOf<CustomSlashCommand?>(null) }
    var creating by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<CustomSlashCommand?>(null) }

    Column(Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            "Custom / commands expand to your prompt template. Use \$ARGUMENTS for anything typed after the command.",
            fontSize = 12.5.sp,
            lineHeight = 17.sp,
            color = Color(0xFF6B7280)
        )
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(
                onClick = { creating = true },
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF111111), contentColor = Color.White)
            ) { Text("Add command", fontWeight = FontWeight.SemiBold) }
            OutlinedButton(
                onClick = { CustomSlashCommands.restoreDefaults() },
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(0.8.dp, com.example.gemini.theme.AppColors.border)
            ) { Text("Restore defaults", color = com.example.gemini.theme.AppColors.onBackground) }
        }
        if (CustomSlashCommands.commands.isEmpty()) Text("No custom commands yet.", fontSize = 13.sp, color = com.example.gemini.theme.AppColors.textSecondary)
        CustomSlashCommands.commands.forEach { command ->
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = com.example.gemini.theme.AppColors.card,
                shadowElevation = if (com.example.gemini.theme.isAppInDarkTheme()) 0.dp else 2.dp,
                border = BorderStroke(0.8.dp, com.example.gemini.theme.AppColors.border),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("/${command.name}", fontSize = 15.5.sp, fontWeight = FontWeight.SemiBold, color = com.example.gemini.theme.AppColors.onBackground, fontFamily = FontFamily.Monospace)
                        if (CustomSlashCommands.isDefault(command.name)) Surface(shape = RoundedCornerShape(6.dp), color = com.example.gemini.theme.AppColors.fill) {
                            Text("Built-in", fontSize = 10.5.sp, fontWeight = FontWeight.Medium, color = com.example.gemini.theme.AppColors.textSecondary, modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp))
                        }
                    }
                    if (command.description.isNotBlank()) Text(command.description, fontSize = 12.5.sp, color = com.example.gemini.theme.AppColors.onBackground.copy(alpha = 0.85f))
                    if (command.pluginId.isNotBlank()) Text("Plugin: ${command.pluginId}${if (command.skill.isNotBlank()) " · ${command.skill}" else ""}", fontSize = 11.5.sp, color = com.example.gemini.theme.AppColors.textSecondary)
                    if (command.expansion.isNotBlank()) Text(command.expansion, fontSize = 12.sp, lineHeight = 16.sp, maxLines = 3, overflow = TextOverflow.Ellipsis, color = com.example.gemini.theme.AppColors.textSecondary)
                    HorizontalDivider(thickness = 0.6.dp, color = com.example.gemini.theme.AppColors.border, modifier = Modifier.padding(top = 4.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = { editing = command }) { Text("Edit", color = com.example.gemini.theme.AppColors.onBackground, fontWeight = FontWeight.Medium) }
                        TextButton(onClick = { deleting = command }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
                    }
                }
            }
        }
    }

    if (creating || editing != null) CustomSlashCommandDialog(
        initial = editing,
        onDismiss = { creating = false; editing = null }
    )
    deleting?.let { command -> AlertDialog(
        onDismissRequest = { deleting = null }, title = { Text("Delete /${command.name}?") },
        confirmButton = { TextButton(onClick = { CustomSlashCommands.delete(command.name); deleting = null }) { Text("Delete", color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton(onClick = { deleting = null }) { Text("Cancel") } }
    ) }
}

@Composable
private fun CustomSlashCommandDialog(initial: CustomSlashCommand?, onDismiss: () -> Unit) {
    var name by remember { mutableStateOf(initial?.name.orEmpty()) }
    var description by remember { mutableStateOf(initial?.description.orEmpty()) }
    var expansion by remember { mutableStateOf(initial?.expansion.orEmpty()) }
    var pluginId by remember { mutableStateOf(initial?.pluginId.orEmpty()) }
    var skill by remember { mutableStateOf(initial?.skill.orEmpty()) }
    var error by remember { mutableStateOf<String?>(null) }
    val plugins = BrowserExtensionManager.instance.extensions.filter { it.isEnabled || it.id == pluginId }
    val plugin = plugins.firstOrNull { it.id == pluginId }
    val skills = plugin?.skills.orEmpty()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "New slash command" else "Edit /${initial.name}") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = name, onValueChange = { name = it.removePrefix("/").trim() }, label = { Text("Name") }, prefix = { Text("/") }, singleLine = true)
                OutlinedTextField(value = description, onValueChange = { description = it }, label = { Text("Description (shown in the / list)") }, singleLine = true)
                OutlinedTextField(value = expansion, onValueChange = { expansion = it }, label = { Text("Expands to") },
                    placeholder = { Text("e.g. Review \$ARGUMENTS for bugs and explain each one") }, minLines = 4, maxLines = 10)
                Choice("Plugin", plugin?.let { "${it.folderName} (${it.name})" } ?: "None",
                    listOf("" to "None") + plugins.map { it.id to "${it.folderName} (${it.name})" }) { pluginId = it; skill = "" }
                if (plugin != null && skills.isNotEmpty()) Choice("Skill", skill.ifBlank { "None (whole plugin)" },
                    listOf("" to "None (whole plugin)") + skills.map { it.name to it.name }) { skill = it }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = { TextButton(onClick = {
            runCatching { CustomSlashCommands.save(CustomSlashCommand(name, description.trim(), expansion.trim(), pluginId, skill), initial?.name) }
                .onSuccess { onDismiss() }.onFailure { error = it.message }
        }) { Text("Save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@Composable
private fun Choice(label: String, current: String, options: List<Pair<String, String>>, onPick: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Column {
        Text(label, style = MaterialTheme.typography.labelMedium)
        Box {
            OutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth()) {
                Text(current, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                options.forEach { (value, text) -> DropdownMenuItem(text = { Text(text) }, onClick = { onPick(value); open = false }) }
            }
        }
    }
}
