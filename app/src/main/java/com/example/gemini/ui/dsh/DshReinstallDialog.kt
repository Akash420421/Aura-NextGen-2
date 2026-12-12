package com.example.gemini.ui.dsh

import com.example.gemini.data.agent.dsh.DshChatBackend
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties

/** "Later" hides the reinstall question until the app starts again. */
private object DshReinstallPrompt {
    var dismissed by mutableStateOf(false)
}

/**
 * Asks a user whose DeepSeek Harness was installed with npm (installs before 2026-12-05) to reinstall it. npm kept a
 * copy of zod under almost every dsh package, so dsh loaded ~6,000 files at every start; the bridge now installs with
 * pnpm (each package once: about twice as fast to start, 0.7 GB instead of 1.1 GB). The bridge flags such an install
 * in its status (`reinstall_needed`); "Reinstall now" runs the same job as Check & repair, which reinstalls it, and
 * opens Install & server to show the log. The dialog closes only through its buttons (not a tap outside or Back).
 */
@Composable
fun DshReinstallDialog(backend: DshChatBackend) {
    val status by backend.status.collectAsState()
    val job by backend.cliJob.collectAsState()
    val st = status ?: return
    if (!st.installed || !st.reinstall_needed || st.custom_bin.isNotBlank() || job?.running == true || DshReinstallPrompt.dismissed) return
    AlertDialog(
        onDismissRequest = {},
        properties = DialogProperties(dismissOnClickOutside = false, dismissOnBackPress = false),
        title = { Text("Reinstall DeepSeek Harness") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("DeepSeek Harness on this server was installed with npm. npm kept a separate copy of one library (zod) under almost every dsh package, 67 copies, so dsh reads about 6,000 files every time it starts. Aura AI now installs it with pnpm, which keeps each package only once.", fontSize = 14.sp, lineHeight = 20.sp)
                Spacer(Modifier.height(10.dp))
                Text("After reinstalling:\n• DeepSeek Harness starts 2 to 2.5 times faster (on a test phone, 11–23 seconds became 5–10 seconds)\n• installing and updating it takes about half a minute instead of about 6 minutes\n• it takes 0.7 GB of storage instead of 1.1 GB", fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium)
                Spacer(Modifier.height(10.dp))
                Text("Reinstalling takes a minute or two. Your chats, settings, API keys and plugins stay as they are. DeepSeek Harness restarts at the end, so a reply that is still running then is stopped.", fontSize = 14.sp, lineHeight = 20.sp)
                Spacer(Modifier.height(10.dp))
                Text(
                    "You can also do it later: Settings → DeepSeek Harness → Install & server → Check / repair.",
                    fontSize = 12.5.sp, lineHeight = 17.sp,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                DshReinstallPrompt.dismissed = true
                backend.startCliJob("update")
                openDshSettings(DshSettingsPage.SERVER)
            }) { Text("Reinstall now") }
        },
        dismissButton = {
            TextButton(onClick = { DshReinstallPrompt.dismissed = true }) { Text("Later") }
        }
    )
}
