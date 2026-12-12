package com.example.gemini.ui.chat

import com.example.gemini.data.agent.agy.AgyWebAccess
import com.example.gemini.data.agent.agy.AgyWebLink
import com.example.gemini.data.clipboard.SafeClipboard
import com.example.gemini.data.preferences.AuthPreferences
import com.example.gemini.theme.AppColors
import com.example.gemini.ui.browser.BrowserSessionManager
import com.example.gemini.ui.components.AgyAccent
import com.example.gemini.ui.components.AppToastHelper
import com.example.gemini.ui.components.ChatToastType
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.OpenInBrowser
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

/**
 * Browser access (the Browser chip of an Antigravity chat): agy's own web UI, the same chats, opened on chat
 * [cascadeId] (null: its home page) through the bridge's one-time login link. Off → offers to turn it on.
 */
@Composable
fun AgyBrowserDialog(cascadeId: String?, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var loading by remember { mutableStateOf(true) }
    var link by remember { mutableStateOf<AgyWebLink?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    suspend fun load() {
        loading = true
        error = null
        AgyWebAccess.link(cascadeId)
            .onSuccess {
                link = it
                if (!it.success && it.webEnabled) error = if (!it.hubOnline) "The Antigravity hub is not running. Start it and try again." else it.error
            }
            .onFailure { error = it.message }
        loading = false
    }
    LaunchedEffect(Unit) { load() }
    // the link points at 127.0.0.1 of the machine the server runs on
    val otherMachine = AuthPreferences.currentRemoteMode || AuthPreferences.pcOverride != null
    val l = link
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Outlined.Language, null, tint = AgyAccent) },
        title = { Text("Open in a browser", fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when {
                    // (the button below shows the progress: one spinner only)
                    loading -> Text("Getting the link…", fontSize = 13.sp, lineHeight = 18.sp)
                    l != null && !l.webEnabled -> Text("Browser access is off. Turn it on to open Antigravity's own web page, with the same chats, in a browser on this device.", fontSize = 13.sp, lineHeight = 18.sp)
                    l != null && l.success -> {
                        Text(
                            if (cascadeId != null) "Antigravity's web page opens on this chat. The link works once, for 2 minutes; the browser then stays signed in for 30 days." else "Antigravity's web page opens on its home page. The link works once, for 2 minutes; the browser then stays signed in for 30 days.",
                            fontSize = 13.sp, lineHeight = 18.sp
                        )
                        if (otherMachine) Text("The server runs on another machine: this link opens only in a browser on that machine.", fontSize = 12.sp, color = AppColors.warning)
                    }
                }
                error?.let { Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            val progress = when {
                busy -> "Turning on…"
                loading -> "Opening…"
                else -> null
            }
            when {
                progress != null -> Button(onClick = {}, enabled = false) {
                    CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
                    Spacer(Modifier.width(8.dp))
                    Text(progress)
                }
                l != null && !l.webEnabled -> Button(
                    onClick = {
                        busy = true
                        scope.launch {
                            AgyWebAccess.setEnabled(true)
                                .onSuccess { busy = false; load() }
                                .onFailure { busy = false; error = it.message }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = AgyAccent, contentColor = Color.White)
                ) { Text("Turn on") }
                l != null && l.success && l.url.isNotBlank() -> Column(horizontalAlignment = Alignment.End) {
                    Button(
                        onClick = {
                            BrowserSessionManager.instance.openUrl(l.url, newTab = true)
                            ChatViewModelHolder.peek()?.requestViewMode("BROWSER")
                            onDismiss()
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = AgyAccent, contentColor = Color.White)
                    ) {
                        Icon(Icons.Outlined.OpenInBrowser, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("In the app's browser")
                    }
                    TextButton(onClick = {
                        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(l.url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                        onDismiss()
                    }) { Text("In your browser") }
                    TextButton(onClick = {
                        // a sign-in link for 2 minutes: kept out of keyboards' clipboard history
                        if (SafeClipboard.copy(context, "Antigravity", l.url, sensitive = true)) {
                            AppToastHelper.showToast("Link copied", ChatToastType.SUCCESS)
                        }
                        onDismiss()
                    }) {
                        Icon(Icons.Outlined.ContentCopy, null, Modifier.size(15.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Copy the link")
                    }
                }
                else -> TextButton(onClick = { scope.launch { load() } }) { Text("Try again") }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Close") } }
    )
}
