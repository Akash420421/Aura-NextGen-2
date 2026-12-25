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
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.outlined.Login
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.AlertDialog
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
import androidx.compose.ui.window.DialogProperties
import coil.compose.SubcomposeAsyncImage
import coil.request.ImageRequest
import com.example.gemini.data.agent.claude.ClaudeCliStatus
import com.example.gemini.data.remote.AgyHubClient
import com.example.gemini.domain.model.AgentKind
import com.example.gemini.ui.components.AppIconImage
import com.example.gemini.ui.components.accent
import com.example.gemini.ui.components.label
import com.example.gemini.ui.drawer.parseProfileAvatarModel

/**
 * "Sign out of [agentName]?" with Sign out / Cancel, shown before every agent sign-out (a sign-out button can appear right
 * where Check or Sign in was a moment ago, so a quick extra tap must not sign the user out). [account]: the email, if known.
 */
@Composable
fun ConfirmSignOutDialog(agentName: String, account: String?, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Sign out of $agentName?") },
        text = {
            Column {
                account?.takeIf { it.isNotBlank() }?.let {
                    Text(it, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(6.dp))
                }
                Text("You will have to sign in to $agentName again to use its models.")
            }
        },
        confirmButton = {
            TextButton(onClick = { onDismiss(); onConfirm() }) { Text("Sign out", color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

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
    codexEmail: String? = null,
    dsh: AgentStatusEntry? = null,
    zcode: AgentStatusEntry? = null,
    directApi: AgentStatusEntry? = null
) {
    val entries = listOfNotNull(agy, claude, openCode, codex, dsh, zcode, directApi)
    val needsSignIn = entries.any { it.isSignedOut }
    val glassOn = com.example.gemini.theme.AuraVisualPrefs.liquidGlassEnabled
    val surfaceColor = com.example.gemini.theme.AppColors.card
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(22.dp),
        color = surfaceColor,
        shadowElevation = if (glassOn) 0.dp else 2.dp,
        border = BorderStroke(
            1.dp,
            if (glassOn) com.example.gemini.theme.AuraVisualPrefs.glassBorder(
                MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f),
                com.example.gemini.theme.isAppInDarkTheme()
            ) else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.10f)
        ),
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
                            .background(MaterialTheme.colorScheme.error)
                            .border(1.5.dp, MaterialTheme.colorScheme.surface, CircleShape)
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
            Text(
                text = "Accounts",
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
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
    onAgySignIn: () -> Unit = {},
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
    onCodexSettings: () -> Unit = {},
    dsh: AgentStatusEntry? = null,
    dshFacts: List<String> = emptyList(),
    onDshSettings: () -> Unit = {},
    zcode: AgentStatusEntry? = null,
    zcodeFacts: List<String> = emptyList(),
    onZcodeSettings: () -> Unit = {},
    directApi: AgentStatusEntry? = null,
    directApiFacts: List<String> = emptyList(),
    onDirectApiSettings: () -> Unit = {}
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
    val isDark = com.example.gemini.theme.isAppInDarkTheme()
    val glassOn = com.example.gemini.theme.AuraVisualPrefs.liquidGlassEnabled
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = true,
            decorFitsSystemWindows = false
        )
    ) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = com.example.gemini.theme.AppColors.card,
            border = BorderStroke(
                1.dp,
                if (glassOn) com.example.gemini.theme.AuraVisualPrefs.glassBorder(
                    MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f), isDark
                ) else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.10f)
            ),
            shadowElevation = if (glassOn) 0.dp else 8.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "Accounts & Intelligence",
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(onClick = onDismiss, modifier = Modifier.size(30.dp)) {
                        Icon(Icons.Outlined.Close, "Close", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                Spacer(Modifier.height(12.dp))

                // Intelligence Tiers: Expert | Intelligent | Aura Free | API Key
                Text(
                    "Intelligence Tiers",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(8.dp))

                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    agy?.let { entry ->
                        val hasSaved = agyAccountsState?.accounts?.isNotEmpty() == true
                        val showAccountIdentity = entry.isReady || (agyAccountsState?.current?.signedIn == true && effectiveAgy.email.isNotBlank())
                        val isSignedOutOrBusySignIn = !entry.isReady && (entry.isSignedOut || entry.label.contains("Sign", ignoreCase = true))
                        val subtitle = if (showAccountIdentity) {
                            effectiveAgy.email.ifBlank { entry.detail }
                        } else {
                            entry.detail ?: "Tap to sign in with Google in Chrome"
                        }
                        val rowClick = {
                            when {
                                entry.isReady || hasSaved -> showSavedAccounts = true
                                isSignedOutOrBusySignIn -> {
                                    onAgySignIn()
                                    onDismiss()
                                }
                                entry.action != null -> {
                                    entry.action.onClick()
                                    onDismiss()
                                }
                                else -> {
                                    onAgySignIn()
                                    onDismiss()
                                }
                            }
                        }
                        SlimTierRow(
                            entry = entry,
                            avatar = { AccountAvatar(AgentKind.AGY, entry, effectiveAgy.displayName.firstOrNull(), effectiveAgy.profilePictureUrl, size = 38.dp) },
                            title = "Expert",
                            subtitle = subtitle,
                            actionLabel = when {
                                entry.isReady -> null
                                isSignedOutOrBusySignIn && !hasSaved -> "Sign in"
                                else -> entry.action?.label
                            },
                            onClick = rowClick
                        )
                    }

                    codex?.let { entry ->
                        SlimTierRow(
                            entry = entry,
                            avatar = { AccountAvatar(AgentKind.CODEX, entry, codexEmail?.firstOrNull(), size = 38.dp) },
                            title = "Intelligent",
                            subtitle = if (entry.isReady) codexEmail ?: "Connected & ready" else entry.detail ?: "Tap to sign in or configure",
                            actionLabel = if (!entry.isReady) entry.action?.label else null,
                            onClick = {
                                if (!entry.isReady && entry.action != null) {
                                    entry.action.onClick()
                                } else {
                                    onCodexSettings()
                                }
                                onDismiss()
                            }
                        )
                    }

                    openCode?.let { entry ->
                        SlimTierRow(
                            entry = entry,
                            avatar = { AccountAvatar(AgentKind.OPENCODE, entry, null, size = 38.dp) },
                            title = "Aura Free",
                            subtitle = if (entry.isReady) "Free & fast cloud models ready" else entry.detail ?: "Tap to set up free models",
                            actionLabel = if (!entry.isReady) entry.action?.label else null,
                            onClick = {
                                if (!entry.isReady && entry.action != null) {
                                    entry.action.onClick()
                                } else {
                                    (onOpenCodeProviders ?: onOpenCodeSettings)()
                                }
                                onDismiss()
                            }
                        )
                    }

                    claude?.let { entry ->
                        val auth = claudeStatus?.auth
                        SlimTierRow(
                            entry = entry,
                            avatar = { AccountAvatar(AgentKind.CLAUDE, entry, auth?.email?.firstOrNull(), size = 38.dp) },
                            title = "Deep Mode",
                            subtitle = if (entry.isReady) auth?.email ?: "Legacy agent ready" else entry.detail ?: "Tap to configure",
                            actionLabel = if (!entry.isReady) entry.action?.label else null,
                            onClick = {
                                if (!entry.isReady && entry.action != null) {
                                    entry.action.onClick()
                                } else {
                                    onClaudeSettings()
                                }
                                onDismiss()
                            }
                        )
                    }

                    dsh?.let { entry ->
                        SlimTierRow(
                            entry = entry,
                            avatar = { AccountAvatar(AgentKind.DSH, entry, null, size = 38.dp) },
                            title = "API IDE",
                            subtitle = if (entry.isReady) dshFacts.joinToString(" · ").ifBlank { "Connected & ready" } else entry.detail ?: "Tap to configure",
                            actionLabel = if (!entry.isReady) entry.action?.label else null,
                            onClick = {
                                if (!entry.isReady && entry.action != null) {
                                    entry.action.onClick()
                                } else {
                                    onDshSettings()
                                }
                                onDismiss()
                            }
                        )
                    }

                    zcode?.let { entry ->
                        SlimTierRow(
                            entry = entry,
                            avatar = { AccountAvatar(AgentKind.ZCODE, entry, null, size = 38.dp) },
                            title = "Open Aura IDE",
                            subtitle = if (entry.isReady) zcodeFacts.joinToString(" · ").ifBlank { "Connected & ready" } else entry.detail ?: "Tap to configure",
                            actionLabel = if (!entry.isReady) entry.action?.label else null,
                            onClick = {
                                if (!entry.isReady && entry.action != null) {
                                    entry.action.onClick()
                                } else {
                                    onZcodeSettings()
                                }
                                onDismiss()
                            }
                        )
                    }

                    directApi?.let { entry ->
                        SlimTierRow(
                            entry = entry,
                            avatar = { AccountAvatar(AgentKind.API_KEY, entry, null, size = 38.dp) },
                            title = "API key",
                            subtitle = entry.detail ?: "Direct provider keys on this device",
                            actionLabel = if (!entry.isReady) entry.action?.label else null,
                            onClick = {
                                onDirectApiSettings()
                                onDismiss()
                            }
                        )
                    }
                }

                if (showSavedAccounts) {
                    SavedAccountsDialog(
                        entry = agy,
                        auth = agyAuth,
                        onDismiss = { showSavedAccounts = false }
                    )
                }
            }
        }
    }
}

@Composable
private fun SlimTierRow(
    entry: AgentStatusEntry,
    avatar: @Composable () -> Unit,
    title: String,
    subtitle: String?,
    actionLabel: String? = null,
    onClick: () -> Unit
) {
    val isDark = com.example.gemini.theme.isAppInDarkTheme()
    val glassOn = com.example.gemini.theme.AuraVisualPrefs.liquidGlassEnabled
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = if (glassOn) 0.55f else 0.55f),
        border = BorderStroke(
            1.dp,
            if (glassOn) com.example.gemini.theme.AuraVisualPrefs.glassBorder(
                MaterialTheme.colorScheme.onSurface.copy(alpha = 0.10f), isDark
            ) else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            avatar()
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = title,
                    fontSize = 14.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            if (!actionLabel.isNullOrBlank()) {
                Spacer(Modifier.width(8.dp))
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = MaterialTheme.colorScheme.onSurface
                ) {
                    Text(
                        text = actionLabel,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.surface,
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(entry.color)
            )
            Spacer(Modifier.width(6.dp))
            Icon(
                imageVector = Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}
