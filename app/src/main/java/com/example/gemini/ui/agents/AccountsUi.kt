package com.example.gemini.ui.agents

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Login
import androidx.compose.material.icons.automirrored.outlined.Logout
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.SwapHoriz
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import coil.compose.SubcomposeAsyncImage
import coil.request.ImageRequest
import com.example.gemini.data.agent.claude.ClaudeCliStatus
import com.example.gemini.data.remote.AgyHubClient
import com.example.gemini.domain.model.AgentKind
import com.example.gemini.ui.components.AppIconImage
import com.example.gemini.ui.components.accent
import com.example.gemini.ui.components.label
import com.example.gemini.ui.drawer.parseProfileAvatarModel

/** Account avatar: the profile picture or initial when signed in, a sign-in glyph otherwise; status badge corner. */
@Composable
private fun AccountAvatar(
    agent: AgentKind,
    entry: AgentStatusEntry,
    initial: Char?,
    pictureUrl: String? = null,
    size: Dp = 26.dp
) {
    val accent = agent.accent()
    Box(Modifier.size(size)) {
        val ring = Modifier.size(size).clip(CircleShape).border(1.5.dp, accent.copy(alpha = 0.7f), CircleShape)
        when {
            !entry.isReady -> Box(ring.background(accent.copy(alpha = 0.12f)), contentAlignment = Alignment.Center) {
                if (entry.isSignedOut) {
                    Icon(Icons.AutoMirrored.Outlined.Login, null, tint = accent, modifier = Modifier.size(size * 0.5f))
                } else {
                    AgentMark(agent, size = size)
                }
            }
            pictureUrl != null -> SubcomposeAsyncImage(
                model = ImageRequest.Builder(LocalContext.current).data(parseProfileAvatarModel(pictureUrl)).crossfade(true).build(),
                contentDescription = null,
                modifier = ring,
                contentScale = ContentScale.Crop,
                loading = { InitialCircle(initial, accent, size) },
                error = { InitialCircle(initial, accent, size) }
            )
            else -> Box(ring) { InitialCircle(initial, accent, size) }
        }
        Box(
            Modifier
                .align(Alignment.BottomEnd)
                .offset(x = 2.dp, y = 2.dp)
                .size(size * 0.38f)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.surface)
                .padding(1.5.dp)
                .clip(CircleShape)
                .background(entry.color)
        )
    }
}

@Composable
private fun InitialCircle(initial: Char?, accent: Color, size: Dp) {
    Box(Modifier.fillMaxSize().background(accent), contentAlignment = Alignment.Center) {
        Text((initial?.uppercaseChar() ?: '•').toString(), fontSize = (size.value * 0.44f).sp, fontWeight = FontWeight.Bold, color = Color.White)
    }
}

/**
 * Drawer footer button for the agent accounts: one avatar per enabled agent (sign-in glyph when signed out) with
 * its status badge. Opens [AccountsDialog].
 */
internal data class EffectiveAgyIdentity(
    val displayName: String,
    val email: String,
    val profilePictureUrl: String?
)

internal fun resolveEffectiveAgyIdentity(
    agyAuth: AgyHubClient.AgyAuthInfo,
    accountsState: com.example.gemini.data.remote.AgyAccounts.State?
): EffectiveAgyIdentity {
    val active = accountsState?.accounts?.firstOrNull { it.active }
    val diskEmail = active?.email?.takeIf { it.isNotBlank() }
        ?: accountsState?.current?.takeIf { it.signedIn }?.email?.takeIf { it.isNotBlank() }
    if (diskEmail != null && !agyAuth.email.equals(diskEmail, ignoreCase = true)) {
        val label = active?.name?.takeIf { it.isNotBlank() }
            ?: diskEmail.substringBefore('@').ifBlank { diskEmail }
        return EffectiveAgyIdentity(displayName = label, email = diskEmail, profilePictureUrl = null)
    }
    return EffectiveAgyIdentity(
        displayName = agyAuth.displayName.ifBlank { diskEmail?.substringBefore('@').orEmpty() },
        email = agyAuth.email.ifBlank { diskEmail.orEmpty() },
        profilePictureUrl = agyAuth.profilePictureUrl?.takeIf { it.isNotBlank() }
    )
}

@Composable
fun AccountsButton(
    agy: AgentStatusEntry?,
    claude: AgentStatusEntry?,
    agyAuth: AgyHubClient.AgyAuthInfo,
    claudeStatus: ClaudeCliStatus?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    openCode: AgentStatusEntry? = null,
    codex: AgentStatusEntry? = null,
    codexEmail: String? = null
) {
    val entries = listOfNotNull(agy, claude, openCode, codex)
    val needsSignIn = entries.any { it.isSignedOut }
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(22.dp),
        color = Color.White,
        shadowElevation = 2.dp,
        border = BorderStroke(1.dp, Color(0xFFE6E5E1)),
        modifier = modifier
    ) {
        Row(Modifier.padding(start = 6.dp, end = 12.dp, top = 5.dp, bottom = 5.dp), verticalAlignment = Alignment.CenterVertically) {
            Box {
                AppIconImage(
                    contentDescription = "Aura AI",
                    modifier = Modifier
                        .size(26.dp)
                        .clip(CircleShape)
                )
                if (needsSignIn) {
                    Box(
                        Modifier
                            .align(Alignment.TopEnd)
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(Color(0xFFDC2626))
                            .border(1.5.dp, Color.White, CircleShape)
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
            Text(
                text = "Accounts",
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = Color(0xFF171717),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/** Both agents' accounts: who is signed in, plan, and sign in / out (usage lives in Settings and the model picker). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AccountsDialog(
    agy: AgentStatusEntry?,
    claude: AgentStatusEntry?,
    agyAuth: AgyHubClient.AgyAuthInfo,
    claudeStatus: ClaudeCliStatus?,
    onAgySignOut: () -> Unit,
    onAgyCancelSignIn: () -> Unit,
    onClaudeSignOut: () -> Unit,
    onClaudeSettings: () -> Unit,
    onDismiss: () -> Unit,
    openCode: AgentStatusEntry? = null,
    /** Version, connected providers, model count. */
    openCodeFacts: List<String> = emptyList(),
    onOpenCodeSettings: () -> Unit = {},
    onOpenCodeProviders: (() -> Unit)? = null,
    codex: AgentStatusEntry? = null,
    codexEmail: String? = null,
    /** Plan, version, usage. */
    codexFacts: List<String> = emptyList(),
    onCodexSignOut: () -> Unit = {},
    onCodexSettings: () -> Unit = {}
) {
    val context = LocalContext.current
    var showSavedAccounts by remember { mutableStateOf(false) }
    val agyAccountsState by com.example.gemini.data.remote.AgyAccounts.state.collectAsState()
    val effectiveAgy = remember(agyAuth, agyAccountsState) { resolveEffectiveAgyIdentity(agyAuth, agyAccountsState) }
    LaunchedEffect(agyAuth.isLoggedIn, agyAuth.email, effectiveAgy.email) {
        val fb = effectiveAgy.email.ifBlank { agyAuth.email }
        if (fb.isNotBlank()) {
            com.example.gemini.data.remote.AgyAccounts.fallbackEmail = fb
        }
        com.example.gemini.data.remote.AgyAccounts.refresh()
    }
    Dialog(onDismissRequest = onDismiss) {
        Card(
            shape = RoundedCornerShape(24.dp),
            colors = CardDefaults.cardColors(containerColor = Color.White),
            elevation = CardDefaults.cardElevation(defaultElevation = 8.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Accounts & Intelligence", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = Color(0xFF171717), modifier = Modifier.weight(1f))
                    IconButton(onClick = onDismiss, modifier = Modifier.size(30.dp)) {
                        Icon(Icons.Outlined.Close, "Close", tint = Color(0xFF737373))
                    }
                }
                Text(
                    "Manage signed-in profiles for each tier.",
                    fontSize = 12.sp,
                    color = Color(0xFF737373)
                )
                Spacer(Modifier.height(14.dp))

                // User profile banner at top when signed in
                if (agy != null && (agy.isReady || agyAccountsState?.current?.signedIn == true) && effectiveAgy.email.isNotBlank()) {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = Color(0xFFF7F7F5),
                        border = BorderStroke(1.dp, Color(0xFFE6E5E1)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                            AccountAvatar(AgentKind.AGY, agy, effectiveAgy.displayName.firstOrNull(), effectiveAgy.profilePictureUrl, size = 44.dp)
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text(effectiveAgy.displayName.ifBlank { "Aura Account" }, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFF171717), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(effectiveAgy.email, fontSize = 12.sp, color = Color(0xFF737373), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                    Spacer(Modifier.height(14.dp))
                }

                // Bottom 3 Tier Cards: Expert | Intelligent | Fast
                Text("Intelligence Tiers", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFF737373))
                Spacer(Modifier.height(8.dp))

                agy?.let { entry ->
                    val showAccountIdentity = entry.isReady || (agyAccountsState?.current?.signedIn == true && effectiveAgy.email.isNotBlank())
                    AccountSection(
                        entry = entry,
                        avatar = { AccountAvatar(AgentKind.AGY, entry, effectiveAgy.displayName.firstOrNull(), effectiveAgy.profilePictureUrl, size = 40.dp) },
                        title = "Expert",
                        subtitle = if (showAccountIdentity) effectiveAgy.email.ifBlank { entry.detail } else entry.detail,
                        facts = emptyList()
                    ) {
                        when {
                            entry.isReady -> {
                                SectionButton("Sign out", Icons.AutoMirrored.Outlined.Logout, danger = true) {
                                    onAgySignOut()
                                    onDismiss()
                                }
                                SectionButton("Switch", Icons.Outlined.SwapHoriz) {
                                    showSavedAccounts = true
                                }
                            }
                            entry.pending && entry.action != null -> {
                                entry.action.let { SectionButton(it.label, primary = Color(0xFF171717)) { it.onClick() } }
                                SectionButton("Cancel") { onAgyCancelSignIn() }
                            }
                            else -> {
                                entry.action?.let {
                                    SectionButton(it.label, primary = Color(0xFF171717)) {
                                        it.onClick()
                                        onDismiss()
                                    }
                                }
                                SectionButton("Switch", Icons.Outlined.SwapHoriz) {
                                    showSavedAccounts = true
                                }
                            }
                        }
                    }
                }

                if (showSavedAccounts) {
                    SavedAccountsDialog(
                        entry = agy,
                        auth = agyAuth,
                        onDismiss = { showSavedAccounts = false }
                    )
                }

                codex?.let { entry ->
                    if (agy != null) Spacer(Modifier.height(10.dp))
                    CodexAccountSection(entry, codexEmail, codexFacts, onCodexSignOut, onCodexSettings, onDismiss)
                }

                openCode?.let { entry ->
                    if (agy != null || codex != null) Spacer(Modifier.height(10.dp))
                    OpenCodeAccountSection(entry, openCodeFacts, onOpenCodeSettings, onOpenCodeProviders ?: onOpenCodeSettings, onDismiss)
                }

                claude?.let { entry ->
                    if (agy != null || codex != null || openCode != null) Spacer(Modifier.height(10.dp))
                    val auth = claudeStatus?.auth
                    AccountSection(
                        entry = entry,
                        avatar = { AccountAvatar(AgentKind.CLAUDE, entry, auth?.email?.firstOrNull(), size = 40.dp) },
                        title = "Deep Mode",
                        subtitle = if (entry.isReady) auth?.email else entry.detail,
                        facts = if (entry.isReady) listOfNotNull(
                            auth?.subscriptionType?.let { claudePlanLabel(it) },
                            auth?.authMethod?.let { claudeAuthMethodLabel(it) }
                        ) else emptyList()
                    ) {
                        if (entry.isReady) {
                            SectionButton("Manage", Icons.Outlined.Settings) {
                                onClaudeSettings()
                                onDismiss()
                            }
                            SectionButton("Sign out", Icons.AutoMirrored.Outlined.Logout, danger = true) { onClaudeSignOut() }
                        } else {
                            entry.action?.let {
                                SectionButton(it.label, primary = Color(0xFF171717)) {
                                    it.onClick()
                                    onDismiss()
                                }
                            }
                            if (!entry.pending) SectionButton("Manage", Icons.Outlined.Settings) {
                                onClaudeSettings()
                                onDismiss()
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CodexAccountSection(
    entry: AgentStatusEntry,
    email: String?,
    facts: List<String>,
    onSignOut: () -> Unit,
    onSettings: () -> Unit,
    onDismiss: () -> Unit
) {
    AccountSection(
        entry = entry,
        avatar = { AccountAvatar(AgentKind.CODEX, entry, email?.firstOrNull(), size = 40.dp) },
        title = "Intelligent",
        subtitle = if (entry.isReady) email ?: "Connected & ready" else entry.detail,
        facts = emptyList()
    ) {
        if (entry.isReady) {
            SectionButton("Account & usage", Icons.Outlined.Settings) {
                onSettings()
                onDismiss()
            }
            SectionButton("Sign out", Icons.AutoMirrored.Outlined.Logout, danger = true) { onSignOut() }
        } else {
            entry.action?.let {
                SectionButton(it.label, primary = Color(0xFF171717)) {
                    it.onClick()
                    onDismiss()
                }
            }
            if (!entry.pending) SectionButton("Manage", Icons.Outlined.Settings) {
                onSettings()
                onDismiss()
            }
        }
    }
}

@Composable
private fun OpenCodeAccountSection(
    entry: AgentStatusEntry,
    facts: List<String>,
    onSettings: () -> Unit,
    onProviders: () -> Unit,
    onDismiss: () -> Unit
) {
    AccountSection(
        entry = entry,
        avatar = { AccountAvatar(AgentKind.OPENCODE, entry, null, size = 40.dp) },
        title = "Fast",
        subtitle = if (entry.isReady) "Free & fast cloud/API providers ready" else "Fast Free Account",
        facts = emptyList()
    ) {
        if (!entry.isReady) entry.action?.let {
            SectionButton(it.label, primary = Color(0xFF171717)) {
                it.onClick()
                onDismiss()
            }
        } else {
            SectionButton("Providers & Keys", primary = Color(0xFF171717)) {
                onProviders()
                onDismiss()
            }
        }
        SectionButton("Manage", Icons.Outlined.Settings) {
            onSettings()
            onDismiss()
        }
    }
}

private fun claudeAuthMethodLabel(raw: String): String = when (raw.lowercase()) {
    "claude.ai", "claudeai", "oauth" -> "Claude account"
    "console", "api_key", "apikey" -> "Anthropic Console"
    else -> raw
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AccountSection(
    entry: AgentStatusEntry,
    avatar: @Composable () -> Unit,
    title: String,
    subtitle: String?,
    facts: List<String>,
    actions: @Composable () -> Unit
) {
    val accent = entry.agent.accent()
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = Color(0xFFF7F7F5),
        border = BorderStroke(1.dp, Color(0xFFE6E5E1)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                avatar()
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(title, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    subtitle?.let {
                        Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f), maxLines = 3, overflow = TextOverflow.Ellipsis)
                    }
                }
                Spacer(Modifier.width(8.dp))
                StatusChip(entry)
            }
            if (facts.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    facts.forEach { fact ->
                        Text(
                            fact,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f),
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f))
                                .padding(horizontal = 8.dp, vertical = 3.dp)
                        )
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) { actions() }
        }
    }
}

@Composable
private fun StatusChip(entry: AgentStatusEntry) {
    Row(
        Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(entry.color.copy(alpha = 0.12f))
            .padding(horizontal = 8.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.size(6.dp).clip(CircleShape).background(entry.color))
        Spacer(Modifier.width(5.dp))
        Text(entry.label, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = entry.color, maxLines = 1)
    }
}

@Composable
private fun SectionButton(
    text: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector? = null,
    danger: Boolean = false,
    primary: Color? = null,
    onClick: () -> Unit
) {
    val color = when {
        danger -> com.example.gemini.theme.AppColors.danger
        primary != null -> primary
        else -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.8f)
    }
    if (primary != null) {
        Surface(onClick = onClick, shape = RoundedCornerShape(12.dp), color = primary) {
            Text(text, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = Color.White, modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp))
        }
        return
    }
    TextButton(onClick = onClick, contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 10.dp, vertical = 4.dp)) {
        icon?.let {
            Icon(it, null, tint = color, modifier = Modifier.size(15.dp))
            Spacer(Modifier.width(5.dp))
        }
        Text(text, fontSize = 12.5.sp, fontWeight = FontWeight.Medium, color = color)
    }
}
