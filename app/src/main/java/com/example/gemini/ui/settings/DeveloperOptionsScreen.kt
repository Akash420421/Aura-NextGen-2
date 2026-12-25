package com.example.gemini.ui.settings

import com.example.gemini.data.debug.DeveloperOptions
import com.example.gemini.theme.AppColors
import com.example.gemini.theme.ClaudeTerracotta
import com.example.gemini.theme.QuotaGreen
import com.example.gemini.ui.components.bouncyVerticalScroll
import com.example.gemini.ui.components.mergedIntoRow
import com.example.gemini.ui.components.toggleRowSemantics
import com.example.gemini.ui.icons.AuraIcons
import com.example.gemini.ui.settings.search.SearchableSetting
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.automirrored.outlined.Subject
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

/**
 * Settings → Developer options (unlocked in About: the version, 7 taps). The master switch on top;
 * Diagnostics & Performance, the app log and runtime info (pages of their own); CPU meter and restart tool.
 * [onTurnedOff]: the master switch went off (the page is gone); [onCloseSettings] closes Settings.
 */
@Composable
internal fun DeveloperOptionsScreen(
    cardBg: Color,
    cardBorder: BorderStroke,
    hudOn: Boolean,
    onNavigate: (SettingsSection) -> Unit,
    onTurnedOff: () -> Unit,
    onCloseSettings: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var confirmRestart by remember { mutableStateOf(false) }
    val c = AppColors

    if (confirmRestart) {
        AlertDialog(
            onDismissRequest = { confirmRestart = false },
            title = { Text("Restart app") },
            text = { Text("Restart Aura AI now? Anything running in the app stops.") },
            confirmButton = {
                Button(
                    onClick = { confirmRestart = false; restartApp(context) },
                    colors = ButtonDefaults.buttonColors(containerColor = ClaudeTerracotta)
                ) { Text("Restart", fontWeight = FontWeight.Bold) }
            },
            dismissButton = { TextButton(onClick = { confirmRestart = false }) { Text("Cancel") } }
        )
    }

    Column(
        Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // the master switch
        DevCard(cardBg, cardBorder) {
            SearchableSetting(
                SettingsSection.DEVELOPER, "Use developer options", hint = "Off hides this page and its row, and pauses everything on it. Turn it on again and it is all as it was.",
                keywords = "developer mode debug hide"
            ) {
                DevSwitchRow("Use developer options", "Off hides this page and its row, and pauses everything on it. Turn it on again and it is all as it was.", DeveloperOptions.enabled) { on ->
                    scope.launch {
                        DeveloperOptions.setEnabled(context, on)
                        if (!on) {
                            com.example.gemini.data.debug.PerfMeter.switchTo(false)
                            onTurnedOff()
                        }
                    }
                }
            }
        }

        // debugging pages (rows that open a page: found in search by the page itself)
        SettingsRowGroup(
            listOf(
                SettingsRowItem(Icons.Outlined.Speed, AuraIcons.Ink, SettingsSection.DIAGNOSTICS.title,
                    if (hudOn) "HUD on" else null, if (hudOn) QuotaGreen else null) { onNavigate(SettingsSection.DIAGNOSTICS) },
                SettingsRowItem(Icons.AutoMirrored.Outlined.Subject, AuraIcons.Ink, SettingsSection.DEV_LOGS.title) { onNavigate(SettingsSection.DEV_LOGS) },
                SettingsRowItem(Icons.Outlined.Memory, AuraIcons.Ink, SettingsSection.DEV_RUNTIME.title) { onNavigate(SettingsSection.DEV_RUNTIME) },
            ),
            Color.White
        )

        // tools
        DevCard(Color.White, BorderStroke(0.9.dp, Color(0xFFE8E8E6))) {
            DevCardTitle(Icons.Outlined.Build, "Tools")
            SearchableSetting(
                SettingsSection.DEVELOPER, "CPU & processes", hint = "A small pill over the app with the CPU Aura AI uses: the app itself plus its bridge, agents and tools. Tap it for every process with its CPU, memory and command. Off again after a restart.",
                keywords = "cpu process manager memory ram performance task overlay"
            ) {
                DevSwitchRow("CPU & processes", "A small pill over the app with the CPU Aura AI uses: the app itself plus its bridge, agents and tools. Tap it for every process with its CPU, memory and command. Off again after a restart.", com.example.gemini.data.debug.PerfMeter.enabled) { on ->
                    com.example.gemini.data.debug.PerfMeter.switchTo(on)
                }
            }
            SearchableSetting(
                SettingsSection.DEVELOPER, "Restart app", hint = "Closes Aura AI and opens it again.",
                keywords = "reload relaunch kill"
            ) {
                DevActionRow("Restart app", "Closes Aura AI and opens it again.", "Restart") {
                    confirmRestart = true
                }
            }
        }
    }
}

/** Closes the app and opens it again. */
private fun restartApp(context: Context) {
    val intent = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return
    context.startActivity(Intent.makeRestartActivityTask(intent.component))
    Runtime.getRuntime().exit(0)
}

@Composable
internal fun DevCard(cardBg: Color, cardBorder: BorderStroke, content: @Composable ColumnScope.() -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = cardBg),
        border = cardBorder
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
    }
}

@Composable
internal fun DevCardTitle(icon: ImageVector, title: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Icon(icon, null, tint = AuraIcons.Ink, modifier = Modifier.size(21.dp))
        Text(title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = AuraIcons.Ink)
    }
}

@Composable
private fun DevSwitchRow(title: String, subtitle: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleRowSemantics(checked, onChange),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = MaterialTheme.colorScheme.onSurface)
            Text(subtitle, fontSize = 11.5.sp, lineHeight = 15.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
        }
        Switch(
            checked = checked,
            onCheckedChange = onChange,
            colors = SwitchDefaults.colors(checkedThumbColor = Color.White, checkedTrackColor = QuotaGreen),
            modifier = Modifier.mergedIntoRow()
        )
    }
}

/** A tool: title and what it does, the whole row is the button ([action] names it, on the right and for TalkBack). */
@Composable
private fun DevActionRow(title: String, subtitle: String, action: String, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable(role = Role.Button, onClickLabel = action, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = MaterialTheme.colorScheme.onSurface)
            Text(subtitle, fontSize = 11.5.sp, lineHeight = 15.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
        }
        Text(action, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = ClaudeTerracotta)
    }
}
