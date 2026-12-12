package com.example.gemini.ui.attention

import com.example.gemini.data.attention.AgentNotifier
import com.example.gemini.ui.settings.SettingsSection
import com.example.gemini.ui.settings.search.SearchableSetting
import com.example.gemini.ui.settings.search.searchableSetting
import com.example.gemini.ui.components.mergedIntoRow
import com.example.gemini.ui.components.toggleRowSemantics
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationManagerCompat

/** Settings → Agents: notifications and the in-app banner when a chat needs you or finishes ([AgentNotifier]). */
@Composable
fun ChatAlertsSettings() {
    val context = LocalContext.current
    val on by AgentNotifier.notificationsOn.collectAsState()
    val needsYou by AgentNotifier.notifyNeedsYou.collectAsState()
    val finished by AgentNotifier.notifyFinished.collectAsState()
    val banner by AgentNotifier.inAppBanner.collectAsState()
    val allowed = NotificationManagerCompat.from(context).areNotificationsEnabled()
    val openSystem = {
        val intent = if (Build.VERSION.SDK_INT >= 26) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).setData(android.net.Uri.parse("package:" + context.packageName))
        }
        runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        Unit
    }
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column {
            SearchableSetting(SettingsSection.AGENTS, "Chat notifications", hint = "Notifications and the in-app banner when a chat needs you or finishes. Off: Aura AI shows none of them.", keywords = "alerts push notify") {
                AlertRow("Chat notifications", "Notifications and the in-app banner when a chat needs you or finishes. Off: Aura AI shows none of them.", on, AgentNotifier::setNotificationsOn)
            }
            if (on) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                if (!allowed) {
                    Text(
                        "Notifications are turned off for Aura AI. Tap to turn them on.",
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.fillMaxWidth().clickable(onClick = openSystem).padding(horizontal = 14.dp, vertical = 10.dp)
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                }
                SearchableSetting(SettingsSection.AGENTS, "Notify when a chat needs you", hint = "Approvals and questions from any chat, with Approve and Deny in the notification. Approving from the lock screen asks you to unlock first.", keywords = "approval question alert") {
                    AlertRow("Notify when a chat needs you", "Approvals and questions from any chat, with Approve and Deny in the notification. Approving from the lock screen asks you to unlock first.", needsYou, AgentNotifier::setNotifyNeedsYou)
                }
                SearchableSetting(SettingsSection.AGENTS, "Notify when a chat finishes", hint = "With the start of its answer and a Reply field. Also when it stops with an error.", keywords = "done complete alert reply") {
                    AlertRow("Notify when a chat finishes", "With the start of its answer and a Reply field. Also when it stops with an error.", finished, AgentNotifier::setNotifyFinished)
                }
                SearchableSetting(SettingsSection.AGENTS, "Banner while Aura AI is open", hint = "When another chat needs you or finishes, a small banner at the top instead of a notification.", keywords = "in-app popup top notification") {
                    AlertRow("Banner while Aura AI is open", "When another chat needs you or finishes, a small banner at the top instead of a notification.", banner, AgentNotifier::setInAppBanner)
                }
                Column(
                    Modifier.searchableSetting(SettingsSection.AGENTS, "Sound and pop-up", hint = "Android's settings for these notifications", keywords = "ringtone notification channel android")
                        .fillMaxWidth().clickable(onClick = openSystem).padding(horizontal = 14.dp, vertical = 10.dp)
                ) {
                    Text("Sound and pop-up", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    Text("Android's settings for these notifications", fontSize = 12.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun AlertRow(title: String, info: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.toggleRowSemantics(checked, onChange).padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            Text(info, fontSize = 12.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = onChange, modifier = Modifier.mergedIntoRow())
    }
}
