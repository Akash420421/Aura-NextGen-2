package com.example.gemini.ui.vscreen

import android.content.Intent
import android.os.Build
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.gemini.data.vscreen.VScreen
import com.example.gemini.theme.QuotaGreen
import com.example.gemini.ui.settings.Amber
import com.example.gemini.ui.settings.Hint
import com.example.gemini.ui.settings.StepCard

/** Settings → Android Automation → 4. Virtual screen (Android 11+; docs/vscreen/04-preview-ui.md). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun VScreenSettingsCard(cardBg: Color, cardBorder: BorderStroke, accessReady: Boolean) {
    val context = LocalContext.current
    var enabled by remember { mutableStateOf(VScreen.isEnabled(context)) }
    var size by remember { mutableStateOf(VScreen.size(context)) }
    var idle by remember { mutableIntStateOf(VScreen.idleMinutes(context)) }
    val state by VScreen.state.collectAsState()

    StepCard(4, "Virtual screen", if (state.running) "Running" else if (enabled) "On" else "Optional",
        cardBg, cardBorder, badgeColor = if (enabled) QuotaGreen else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)) {
        Hint("Let the AI open apps on a hidden second screen, so you can keep using your phone. You can watch it live, touch it, and move an app to your screen or back.")
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Use a virtual screen", fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            Switch(
                checked = enabled,
                // needs shell access to turn on; turning off always works
                enabled = enabled || accessReady,
                onCheckedChange = { on -> VScreen.setEnabled(context, on); enabled = on }
            )
        }
        if (!accessReady) Text("Needs ADB, Shizuku or root (step 3).", fontSize = 12.sp, color = Amber)
        if (!enabled) return@StepCard

        Text("Size", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            VScreen.Size.entries.forEach { s ->
                val (w, h, _) = remember(s) { VScreen.pixelsFor(context, s) }
                val label = when (s) {
                    VScreen.Size.LIGHT -> "Light"
                    VScreen.Size.BALANCED -> "Balanced"
                    VScreen.Size.SHARP -> "Sharp"
                }
                FilterChip(
                    selected = s == size,
                    onClick = { VScreen.setSize(context, s); size = s },
                    label = { Text("$label · $w × $h", fontSize = 12.5.sp) }
                )
            }
        }
        if (state.running && VScreen.pixelsFor(context, size).first != state.width) Hint("The new size is used the next time it starts.")

        Text("Stop after idle", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(5, 10, 30, 0).forEach { m ->
                FilterChip(
                    selected = m == idle,
                    onClick = { VScreen.setIdleMinutes(context, m); idle = m },
                    label = { Text(if (m == 0) "Never" else "$m min", fontSize = 12.5.sp) }
                )
            }
        }
        if (Build.VERSION.SDK_INT < 34) Text("Android 11–13: works, but the keyboard or focus may sometimes jump to your screen. Best on Android 14+.", fontSize = 12.sp, color = Amber)
        Hint(if (state.running) "Running on display ${state.displayId}: ${state.logicalWidth} × ${state.logicalHeight}" else "Off. It starts when the AI uses a phone tool, or when you open it.")
        state.message?.takeIf { !state.running }?.let { Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.error) }
        Button(onClick = {
            context.startActivity(Intent(context, VScreenActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }) { Text("Open virtual screen") }
    }
}
