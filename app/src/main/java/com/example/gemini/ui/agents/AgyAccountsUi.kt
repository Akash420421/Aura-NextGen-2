package com.example.gemini.ui.agents

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.example.gemini.data.remote.AgyAccounts
import com.example.gemini.data.remote.AgyHubClient
import com.example.gemini.ui.components.AppToastHelper
import com.example.gemini.ui.components.ChatToastType

private class AccountsAsk(
    val title: String,
    val text: String,
    val confirm: String,
    val destructive: Boolean = false,
    val other: String? = null,
    val onOther: () -> Unit = {},
    val onConfirm: () -> Unit
)

/**
 * Popup dialog for managing and switching saved Google accounts (AntiGem style).
 */
@Composable
fun SavedAccountsDialog(
    entry: AgentStatusEntry?,
    auth: AgyHubClient.AgyAuthInfo,
    onDismiss: () -> Unit
) {
    Dialog(onDismissRequest = onDismiss) {
        Card(
            shape = RoundedCornerShape(24.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            elevation = CardDefaults.cardElevation(defaultElevation = 8.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            AgyAccountsPanel(
                entry = entry,
                auth = auth,
                onClose = onDismiss,
                modifier = Modifier.padding(18.dp)
            )
        }
    }
}

/**
 * Saved Antigravity logins card (used in Settings > Antigravity > CLI).
 */
@Composable
fun AgyAccountsCard(
    entry: AgentStatusEntry?,
    auth: AgyHubClient.AgyAuthInfo,
    modifier: Modifier = Modifier
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.05f),
        modifier = modifier.fillMaxWidth()
    ) {
        AgyAccountsPanel(
            entry = entry,
            auth = auth,
            onClose = null,
            modifier = Modifier.padding(14.dp)
        )
    }
}

@Composable
private fun AgyAccountsPanel(
    entry: AgentStatusEntry?,
    auth: AgyHubClient.AgyAuthInfo,
    onClose: (() -> Unit)?,
    modifier: Modifier = Modifier
) {
    val state by AgyAccounts.state.collectAsState()
    val error by AgyAccounts.error.collectAsState()
    val busy by AgyAccounts.busy.collectAsState()
    val subtle = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
    var ask by remember { mutableStateOf<AccountsAsk?>(null) }
    var signInWhenSignedOut by remember { mutableStateOf(false) }

    LaunchedEffect(auth.isLoggedIn, auth.email, state?.current?.signedIn, state?.current?.email, state?.current?.saved) {
        val diskEmail = state?.accounts?.firstOrNull { it.active }?.email?.takeIf { it.isNotBlank() }
            ?: state?.current?.takeIf { it.signedIn }?.email?.takeIf { it.isNotBlank() }
        val effectiveEmail = diskEmail ?: auth.email
        if (effectiveEmail.isNotBlank()) AgyAccounts.fallbackEmail = effectiveEmail
        AgyAccounts.refresh()
    }
    LaunchedEffect(state?.current?.signedIn, state?.current?.saved, state?.current?.email, auth.isLoggedIn, auth.email) {
        val st = state ?: return@LaunchedEffect
        val liveEmail = st.current.email.ifBlank { auth.email }
        val isNewDifferentLogin = st.current.signedIn &&
            !st.current.saved &&
            AgyAccounts.saveNextSignIn &&
            (liveEmail.isBlank() || !liveEmail.equals(AgyAccounts.saveNextSignInPreviousEmail, ignoreCase = true))
        if (isNewDifferentLogin) {
            AgyAccounts.saveNextSignIn = false
            AgyAccounts.saveNextSignInPreviousEmail = ""
            AgyAccounts.saveCurrent { err ->
                if (err == null && liveEmail.isNotBlank()) {
                    AppToastHelper.showToast("Saved $liveEmail", ChatToastType.SUCCESS)
                }
            }
        }
    }
    LaunchedEffect(entry?.isSignedOut, signInWhenSignedOut) {
        if (signInWhenSignedOut && entry?.isSignedOut == true) {
            signInWhenSignedOut = false
            entry.action?.onClick?.invoke()
        }
    }

    fun failed(err: Throwable) =
        AppToastHelper.showToast(err.message ?: "That didn't work", ChatToastType.ERROR)

    fun withCurrentKept(
        action: String,
        op: (saveCurrent: Boolean, force: Boolean, done: (Throwable?) -> Unit) -> Unit,
        onOk: () -> Unit
    ) {
        op(false, false) { err ->
            when (err) {
                null -> onOk()
                is AgyAccounts.NotSavedException -> ask = AccountsAsk(
                    title = "${err.email.ifBlank { auth.email.ifBlank { "This account" } }} isn't saved",
                    text = "Save it first so you can switch back to it later.",
                    confirm = "Save and ${action.lowercase()}",
                    other = "$action without saving",
                    onOther = { op(false, true) { e -> if (e == null) onOk() else failed(e) } },
                    onConfirm = { op(true, false) { e -> if (e == null) onOk() else failed(e) } }
                )
                else -> failed(err)
            }
        }
    }

    fun switchTo(acc: AgyAccounts.Account) {
        val go = {
            AgyAccounts.saveNextSignIn = false
            withCurrentKept(
                "Switch",
                { save, force, done -> AgyAccounts.switchTo(acc.email, save, force, done) }
            ) {
                AppToastHelper.showToast("Switched to ${acc.name}", ChatToastType.SUCCESS)
            }
        }
        if (AgyAccounts.replyRunning()) {
            ask = AccountsAsk(
                title = "A reply is running",
                text = "Switching the account now may stop the active response.",
                confirm = "Switch anyway",
                onConfirm = go
            )
        } else {
            go()
        }
    }

    fun addAccount() {
        val go = {
            withCurrentKept(
                "Sign out",
                { save, force, done -> AgyAccounts.clearForNewSignIn(save, force, done) }
            ) {
                signInWhenSignedOut = true
                AppToastHelper.showToast("Sign in with another Google account", ChatToastType.INFO)
            }
        }
        if (AgyAccounts.replyRunning()) {
            ask = AccountsAsk(
                title = "A reply is running",
                text = "Signing out to add an account may stop the active response.",
                confirm = "Go on",
                onConfirm = go
            )
        } else {
            go()
        }
    }

    Column(modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "Saved accounts",
                fontWeight = FontWeight.Bold,
                fontSize = if (onClose != null) 17.sp else 14.sp,
                modifier = Modifier.weight(1f).semantics { heading() }
            )
            if (busy) {
                CircularProgressIndicator(
                    Modifier.size(16.dp).semantics { contentDescription = "Loading" },
                    strokeWidth = 2.dp
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        val st = state
        when {
            st == null && error != null -> {
                Text(
                    error.orEmpty(),
                    fontSize = 12.5.sp,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(onClick = { AgyAccounts.refresh() }) { Text("Retry") }
                    onClose?.let { close -> TextButton(onClick = close) { Text("Close") } }
                }
            }
            st == null -> {
                Text("Loading…", fontSize = 12.5.sp, color = subtle)
                onClose?.let { close ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = close) { Text("Close") }
                    }
                }
            }
            !st.supported -> {
                Text(
                    "Account switching stores copies of the local CLI login file.",
                    fontSize = 12.5.sp,
                    color = subtle
                )
                onClose?.let { close ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = close) { Text("Close") }
                    }
                }
            }
            else -> {
                if (st.current.signedIn && !st.current.saved) {
                    Spacer(Modifier.height(10.dp))
                    Row(
                        Modifier.semantics(mergeDescendants = true) { },
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                st.current.email.ifBlank { auth.email.ifBlank { "Signed-in account" } },
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 13.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                "Signed in now · not saved yet",
                                fontSize = 11.5.sp,
                                color = MaterialTheme.colorScheme.tertiary
                            )
                        }
                        TextButton(enabled = !busy, onClick = {
                            AgyAccounts.saveCurrent { err ->
                                if (err == null) {
                                    AppToastHelper.showToast("Saved ${st.current.email.ifBlank { auth.email }}", ChatToastType.SUCCESS)
                                } else {
                                    failed(err)
                                }
                            }
                        }) { Text("Save") }
                    }
                }
                st.accounts.forEach { acc ->
                    Spacer(Modifier.height(10.dp))
                    Row(
                        Modifier.semantics(mergeDescendants = true) { },
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Surface(
                            shape = CircleShape,
                            color = Color(0xFFF2F2F0),
                            modifier = Modifier.size(34.dp).clearAndSetSemantics { }
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text(
                                    acc.name.trim().take(1).uppercase().ifBlank { "?" },
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp,
                                    color = Color(0xFF111111)
                                )
                            }
                        }
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                acc.name,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 13.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                if (acc.active) "Signed in now"
                                else "Last used ${formatAccountTime(acc.usedAt.takeIf { it > 0 } ?: acc.savedAt)}",
                                fontSize = 11.5.sp,
                                color = if (acc.active) MaterialTheme.colorScheme.primary else subtle
                            )
                        }
                        if (acc.active) {
                            Text(
                                "Active",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(horizontal = 8.dp)
                            )
                        } else {
                            TextButton(enabled = !busy, onClick = { switchTo(acc) }) { Text("Switch") }
                        }
                        IconButton(
                            enabled = !busy,
                            onClick = {
                                ask = AccountsAsk(
                                    title = "Delete saved copy of ${acc.name}?",
                                    text = if (acc.active) {
                                        "It stays signed in; only the saved copy is removed."
                                    } else {
                                        "To use this account again later, you'll need to sign in again."
                                    },
                                    confirm = "Delete",
                                    destructive = true,
                                    onConfirm = {
                                        AgyAccounts.delete(acc.email) { err -> if (err != null) failed(err) }
                                    }
                                )
                            },
                            modifier = Modifier.size(34.dp)
                        ) {
                            Icon(
                                Icons.Outlined.Delete,
                                contentDescription = "Delete saved copy",
                                tint = subtle,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
                if (st.accounts.isEmpty() && !(st.current.signedIn && !st.current.saved)) {
                    Spacer(Modifier.height(8.dp))
                    Text("No saved accounts yet", fontSize = 12.5.sp, color = subtle)
                }
                Spacer(Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedButton(
                        enabled = !busy,
                        onClick = { addAccount() },
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(0.8.dp, Color(0xFFD9D9D6))
                    ) { Text("Add account", color = Color(0xFF111111)) }
                    Spacer(Modifier.weight(1f))
                    onClose?.let { close -> TextButton(onClick = close) { Text("Close") } }
                }
                if (error != null) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        error.orEmpty(),
                        fontSize = 11.5.sp,
                        color = MaterialTheme.colorScheme.error,
                        maxLines = 2,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                    )
                }
            }
        }
    }

    ask?.let { a ->
        AlertDialog(
            onDismissRequest = { ask = null },
            title = { Text(a.title, modifier = Modifier.semantics { heading() }) },
            text = { Text(a.text) },
            confirmButton = {
                TextButton(onClick = { ask = null; a.onConfirm() }) {
                    Text(
                        a.confirm,
                        color = if (a.destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                    )
                }
            },
            dismissButton = {
                Row {
                    a.other?.let { label ->
                        TextButton(onClick = { ask = null; a.onOther() }) {
                            Text(label, color = MaterialTheme.colorScheme.error)
                        }
                    }
                    TextButton(onClick = { ask = null }) { Text("Cancel") }
                }
            }
        )
    }
}

private fun formatAccountTime(ms: Long): String =
    if (ms <= 0) "—" else java.text.SimpleDateFormat("d MMM, HH:mm", java.util.Locale.getDefault()).format(java.util.Date(ms))
