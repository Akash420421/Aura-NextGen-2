package com.example.gemini.ui.agents

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.RestartAlt
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.ui.res.painterResource
import com.example.gemini.R
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.gemini.data.agent.claude.ClaudeCliStatus
import com.example.gemini.data.agent.claude.ClaudeStatus
import com.example.gemini.data.agent.opencode.OpenCodeState
import com.example.gemini.data.agent.codex.CodexState
import com.example.gemini.data.remote.AgyHubClient
import com.example.gemini.data.remote.SystemConnectionState
import com.example.gemini.data.remote.SystemStatus
import com.example.gemini.domain.model.AgentKind
import com.example.gemini.ui.components.accent
import com.example.gemini.ui.components.label

/** One agent's health: drives the split status dot, its popup, the accounts dialog and the new-chat picker. */
data class AgentStatusEntry(
    val agent: AgentKind,
    val label: String,
    val color: Color,
    val detail: String? = null,
    val action: AgentStatusAction? = null,
    /** Transitional (starting, checking, signing in): the dot pulses. */
    val pending: Boolean = false,
    val isReady: Boolean = false,
    val isSignedOut: Boolean = false
)

class AgentStatusAction(val label: String, val onClick: () -> Unit)

fun agyStatusEntry(
    state: SystemConnectionState,
    authInfo: AgyHubClient.AgyAuthInfo,
    isAuthBusy: Boolean,
    inStartupGrace: Boolean,
    serverRestarting: Boolean,
    onSignIn: () -> Unit,
    onCheckAuth: () -> Unit,
    onRetry: () -> Unit,
    onRestartServer: () -> Unit,
    isSwitchingAccount: Boolean = false
): AgentStatusEntry {
    val status = state.status
    fun entry(label: String, color: Color = status.dotColor, detail: String? = null, action: AgentStatusAction? = null, pending: Boolean = false) =
        AgentStatusEntry(AgentKind.AGY, label, color, detail, action, pending, isReady = status == SystemStatus.READY && !isAuthBusy && !isSwitchingAccount)
    return when {
        serverRestarting -> entry("Restarting…", SystemStatus.STARTING.dotColor, "The local server is restarting.", pending = true)
        isSwitchingAccount -> entry("Switching…", SystemStatus.ACQUIRING_CSRF.dotColor, "Syncing switched Google account.", pending = true)
        isAuthBusy -> entry("Signing in…", SystemStatus.ACQUIRING_CSRF.dotColor, "Finish signing in with Google in your browser.", AgentStatusAction("Check", onCheckAuth), pending = true)
        status == SystemStatus.OFFLINE && inStartupGrace -> entry("Starting…", SystemStatus.STARTING.dotColor, "Starting the local server.", pending = true)
        status == SystemStatus.OFFLINE && state is SystemConnectionState.Connected -> entry(
            "Offline",
            detail = "The Antigravity hub is stopped.",
            action = AgentStatusAction("Restart", onRestartServer)
        )
        status == SystemStatus.OFFLINE -> entry(
            "Offline",
            detail = "The local server is not running.",
            action = AgentStatusAction("Start", onRestartServer)
        )
        status == SystemStatus.STARTING -> entry("Starting…", detail = "The Antigravity hub is starting.", pending = true)
        status == SystemStatus.ACQUIRING_CSRF -> entry("Connecting…", detail = "Getting a session token from the hub.", pending = true)
        status == SystemStatus.CHECKING_AUTH -> entry("Checking sign-in…", pending = true)
        status == SystemStatus.UNAUTHENTICATED -> entry(
            "Sign in required",
            detail = "Sign in with Google to chat with Antigravity.",
            action = AgentStatusAction("Sign in", onSignIn)
        ).copy(isSignedOut = true)
        status == SystemStatus.READY -> entry(
            "Ready",
            detail = listOf(authInfo.email, authInfo.userTier.ifBlank { authInfo.planName })
                .filter { it.isNotBlank() }.joinToString(" · ").ifBlank { null }
        )
        else -> entry(
            "Error",
            detail = (state as? SystemConnectionState.Connected)?.error ?: (state as? SystemConnectionState.Error)?.message,
            action = if (state is SystemConnectionState.Connected) AgentStatusAction("Restart", onRestartServer) else AgentStatusAction("Retry", onRetry)
        )
    }
}

fun claudeStatusEntry(
    state: ClaudeStatus,
    status: ClaudeCliStatus?,
    error: String?,
    serverRestarting: Boolean,
    inStartupGrace: Boolean = false,
    onSignIn: () -> Unit,
    onSetup: () -> Unit,
    onRestartServer: () -> Unit,
    onRetry: () -> Unit
): AgentStatusEntry {
    if (serverRestarting) {
        return AgentStatusEntry(AgentKind.CLAUDE, "Restarting…", ClaudeStatus.CHECKING.dotColor, "The local server is restarting.", pending = true)
    }
    if (state == ClaudeStatus.BRIDGE_OFFLINE && inStartupGrace) {
        return AgentStatusEntry(AgentKind.CLAUDE, "Starting…", ClaudeStatus.CHECKING.dotColor, "Starting the local server.", pending = true)
    }
    val auth = status?.auth
    fun entry(detail: String? = null, action: AgentStatusAction? = null) = AgentStatusEntry(
        AgentKind.CLAUDE, state.label, state.dotColor, detail, action,
        pending = state == ClaudeStatus.CHECKING || state == ClaudeStatus.SIGNING_IN,
        isReady = state == ClaudeStatus.READY,
        isSignedOut = state == ClaudeStatus.SIGNED_OUT
    )
    return when (state) {
        ClaudeStatus.CHECKING -> entry("Looking for the Claude Code CLI and its sign-in.")
        ClaudeStatus.BRIDGE_OFFLINE -> entry(error ?: "The local server is not running.", AgentStatusAction("Start", onRestartServer))
        ClaudeStatus.BRIDGE_OUTDATED -> entry(error, AgentStatusAction("Restart", onRestartServer))
        ClaudeStatus.NOT_INSTALLED -> entry("The claude CLI is not installed on this device.", AgentStatusAction("Set up", onSetup))
        ClaudeStatus.SIGNED_OUT -> entry("Sign in with your Claude subscription or an Anthropic Console account.", AgentStatusAction("Sign in", onSignIn))
        ClaudeStatus.SIGNING_IN -> entry("Finish signing in in your browser.", AgentStatusAction("Open", onSignIn))
        ClaudeStatus.READY -> entry(
            listOfNotNull(auth?.email, auth?.subscriptionType?.let { claudePlanLabel(it) }, status?.version?.substringBefore(" "))
                .joinToString(" · ").ifBlank { null }
        )
        ClaudeStatus.ERROR -> entry(error, AgentStatusAction("Retry", onRetry))
    }
}

fun openCodeStatusEntry(
    state: com.example.gemini.data.agent.opencode.OpenCodeState,
    status: com.example.gemini.data.agent.opencode.OpenCodeStatus?,
    serverRestarting: Boolean,
    inStartupGrace: Boolean = false,
    onSetup: () -> Unit,
    onRestartServer: () -> Unit,
    onRetry: () -> Unit
): AgentStatusEntry {
    val color = when (state) {
        OpenCodeState.READY -> SystemStatus.READY.dotColor
        OpenCodeState.CHECKING -> SystemStatus.STARTING.dotColor
        OpenCodeState.OFFLINE, OpenCodeState.DISABLED, OpenCodeState.OUTDATED -> SystemStatus.OFFLINE.dotColor
        else -> ClaudeStatus.ERROR.dotColor
    }
    if (serverRestarting) {
        return AgentStatusEntry(AgentKind.OPENCODE, "Restarting…", SystemStatus.STARTING.dotColor, "The local server is restarting.", pending = true)
    }
    if (state == OpenCodeState.OFFLINE && inStartupGrace) {
        return AgentStatusEntry(AgentKind.OPENCODE, "Starting…", SystemStatus.STARTING.dotColor, "Starting the local server.", pending = true)
    }
    fun entry(detail: String? = null, action: AgentStatusAction? = null) = AgentStatusEntry(
        AgentKind.OPENCODE, state.label, color, detail, action,
        pending = state == OpenCodeState.CHECKING,
        isReady = state == OpenCodeState.READY
    )
    return when (state) {
        OpenCodeState.CHECKING -> entry("Starting… waiting for the server.")
        OpenCodeState.READY -> entry(listOfNotNull(status?.version?.let { "Aura Free $it" }, if (status?.running == true) "running" else "starts with the first message").joinToString(" · "))
        OpenCodeState.NOT_INSTALLED -> entry("Aura Free is not installed yet. Tap Install to set it up.", AgentStatusAction("Install", onSetup))
        OpenCodeState.DISABLED -> entry("The server was started with Aura Free off.", AgentStatusAction("Restart", onRestartServer))
        OpenCodeState.OUTDATED -> entry("This server has no Aura Free support yet. Restart it.", AgentStatusAction("Restart", onRestartServer))
        OpenCodeState.OFFLINE -> entry("The server is not running.", AgentStatusAction("Start", onRestartServer))
        OpenCodeState.ERROR -> entry(status?.error, AgentStatusAction("Retry", onRetry))
    }
}

fun codexStatusEntry(
    state: com.example.gemini.data.agent.codex.CodexState,
    status: com.example.gemini.data.agent.codex.CodexStatus?,
    account: com.example.gemini.data.agent.codex.CodexAccount?,
    serverRestarting: Boolean,
    inStartupGrace: Boolean = false,
    onSetup: () -> Unit,
    onSignIn: () -> Unit,
    onRestartServer: () -> Unit,
    onRetry: () -> Unit
): AgentStatusEntry {
    val color = when (state) {
        CodexState.READY -> SystemStatus.READY.dotColor
        CodexState.CHECKING -> SystemStatus.STARTING.dotColor
        CodexState.SIGNED_OUT -> ClaudeStatus.SIGNED_OUT.dotColor
        CodexState.OFFLINE, CodexState.DISABLED, CodexState.OUTDATED -> SystemStatus.OFFLINE.dotColor
        else -> ClaudeStatus.ERROR.dotColor
    }
    if (serverRestarting) {
        return AgentStatusEntry(AgentKind.CODEX, "Restarting…", SystemStatus.STARTING.dotColor, "The local server is restarting.", pending = true)
    }
    if (state == CodexState.OFFLINE && inStartupGrace) {
        return AgentStatusEntry(AgentKind.CODEX, "Starting…", SystemStatus.STARTING.dotColor, "Starting the local server.", pending = true)
    }
    fun entry(detail: String? = null, action: AgentStatusAction? = null) = AgentStatusEntry(
        AgentKind.CODEX, state.label, color, detail, action,
        pending = state == CodexState.CHECKING,
        isReady = state == CodexState.READY,
        isSignedOut = state == CodexState.SIGNED_OUT
    )
    return when (state) {
        CodexState.CHECKING -> entry("Starting… waiting for the server.")
        CodexState.READY -> entry(
            listOfNotNull(account?.email, account?.plan?.replaceFirstChar { it.uppercase() }, status?.version?.let { "Codex $it" })
                .joinToString(" · ").ifBlank { null }
        )
        CodexState.SIGNED_OUT -> entry("Sign in with your ChatGPT account to use Codex.", AgentStatusAction("Sign in", onSignIn))
        CodexState.NOT_INSTALLED -> entry(
            "Intelligent CLI is not installed yet. Tap Install to set it up automatically.",
            AgentStatusAction("Install", onSetup)
        )
        CodexState.DISABLED -> entry("The server was started with Codex off.", AgentStatusAction("Restart", onRestartServer))
        CodexState.OUTDATED -> entry("This server has no Codex support yet. Update it.", AgentStatusAction("Restart", onRestartServer))
        CodexState.OFFLINE -> entry("The server is not running.", AgentStatusAction("Start", onRestartServer))
        CodexState.ERROR -> entry(status?.error, AgentStatusAction("Retry", onRetry))
    }
}

fun dshStatusEntry(
    state: com.example.gemini.data.agent.dsh.DshState,
    status: com.example.gemini.data.agent.dsh.DshStatus?,
    serverRestarting: Boolean,
    inStartupGrace: Boolean = false,
    onSetup: () -> Unit,
    onRestartServer: () -> Unit,
    onRetry: () -> Unit
): AgentStatusEntry {
    val color = when (state) {
        com.example.gemini.data.agent.dsh.DshState.READY -> SystemStatus.READY.dotColor
        com.example.gemini.data.agent.dsh.DshState.CHECKING -> SystemStatus.STARTING.dotColor
        com.example.gemini.data.agent.dsh.DshState.OFFLINE, com.example.gemini.data.agent.dsh.DshState.DISABLED, com.example.gemini.data.agent.dsh.DshState.OUTDATED -> SystemStatus.OFFLINE.dotColor
        else -> ClaudeStatus.ERROR.dotColor
    }
    if (serverRestarting) {
        return AgentStatusEntry(AgentKind.DSH, "Restarting…", SystemStatus.STARTING.dotColor, "The local server is restarting.", pending = true)
    }
    if (state == com.example.gemini.data.agent.dsh.DshState.OFFLINE && inStartupGrace) {
        return AgentStatusEntry(AgentKind.DSH, "Starting…", SystemStatus.STARTING.dotColor, "Starting the local server.", pending = true)
    }
    fun entry(detail: String? = null, action: AgentStatusAction? = null) = AgentStatusEntry(
        AgentKind.DSH, state.label, color, detail, action,
        pending = state == com.example.gemini.data.agent.dsh.DshState.CHECKING,
        isReady = state == com.example.gemini.data.agent.dsh.DshState.READY
    )
    return when (state) {
        com.example.gemini.data.agent.dsh.DshState.CHECKING -> entry("Starting… waiting for the server.")
        com.example.gemini.data.agent.dsh.DshState.READY -> entry(status?.version?.takeIf { it.isNotBlank() }?.let { "v$it" })
        com.example.gemini.data.agent.dsh.DshState.NOT_INSTALLED -> entry("Open Aura IDE is not installed yet: the server installs it (a minute or two, 0.7 GB).", AgentStatusAction("Install", onSetup))
        com.example.gemini.data.agent.dsh.DshState.DISABLED -> entry("The server was started with Open Aura IDE turned off. Restart it to use it.", AgentStatusAction("Restart", onRestartServer))
        com.example.gemini.data.agent.dsh.DshState.OUTDATED -> entry("This server has no Open Aura IDE support yet. Update the app and restart the server.", AgentStatusAction("Restart", onRestartServer))
        com.example.gemini.data.agent.dsh.DshState.OFFLINE -> entry("The server is not running.", AgentStatusAction("Start", onRestartServer))
        com.example.gemini.data.agent.dsh.DshState.ERROR -> entry(status?.error, AgentStatusAction("Retry", onRetry))
    }
}

fun zcodeStatusEntry(
    state: com.example.gemini.data.agent.zcode.ZcodeState,
    status: com.example.gemini.data.agent.zcode.ZcodeStatus?,
    serverRestarting: Boolean,
    inStartupGrace: Boolean = false,
    onSetup: () -> Unit,
    onRestartServer: () -> Unit,
    onRetry: () -> Unit
): AgentStatusEntry {
    val color = when (state) {
        com.example.gemini.data.agent.zcode.ZcodeState.READY -> SystemStatus.READY.dotColor
        com.example.gemini.data.agent.zcode.ZcodeState.CHECKING -> SystemStatus.STARTING.dotColor
        com.example.gemini.data.agent.zcode.ZcodeState.SIGNED_OUT -> ClaudeStatus.SIGNED_OUT.dotColor
        com.example.gemini.data.agent.zcode.ZcodeState.OFFLINE,
        com.example.gemini.data.agent.zcode.ZcodeState.DISABLED,
        com.example.gemini.data.agent.zcode.ZcodeState.OUTDATED -> SystemStatus.OFFLINE.dotColor
        else -> ClaudeStatus.ERROR.dotColor
    }
    if (serverRestarting) {
        return AgentStatusEntry(AgentKind.ZCODE, "Restarting…", SystemStatus.STARTING.dotColor, "The local server is restarting.", pending = true)
    }
    if (state == com.example.gemini.data.agent.zcode.ZcodeState.OFFLINE && inStartupGrace) {
        return AgentStatusEntry(AgentKind.ZCODE, "Starting…", SystemStatus.STARTING.dotColor, "Starting the local server.", pending = true)
    }
    fun entry(detail: String? = null, action: AgentStatusAction? = null) = AgentStatusEntry(
        AgentKind.ZCODE, state.label, color, detail, action,
        pending = state == com.example.gemini.data.agent.zcode.ZcodeState.CHECKING,
        isReady = state == com.example.gemini.data.agent.zcode.ZcodeState.READY,
        isSignedOut = state == com.example.gemini.data.agent.zcode.ZcodeState.SIGNED_OUT
    )
    return when (state) {
        com.example.gemini.data.agent.zcode.ZcodeState.CHECKING -> entry("Starting… waiting for the server.")
        com.example.gemini.data.agent.zcode.ZcodeState.READY -> entry(
            listOfNotNull(status?.active_provider?.takeIf { it.isNotBlank() }, status?.version?.takeIf { it.isNotBlank() }?.let { "v$it" })
                .joinToString(" · ").ifBlank { "Ready" }
        )
        com.example.gemini.data.agent.zcode.ZcodeState.SIGNED_OUT -> entry("Sign in with Z.ai / BigModel or add an API key.", AgentStatusAction("Sign in", onSetup))
        com.example.gemini.data.agent.zcode.ZcodeState.NOT_INSTALLED,
        com.example.gemini.data.agent.zcode.ZcodeState.NODE_MISSING -> entry("ZCode runtime setup needed.", AgentStatusAction("Install", onSetup))
        com.example.gemini.data.agent.zcode.ZcodeState.DISABLED -> entry("The server was started with ZCode turned off.", AgentStatusAction("Restart", onRestartServer))
        com.example.gemini.data.agent.zcode.ZcodeState.OUTDATED -> entry("This server has no ZCode support yet. Update and restart.", AgentStatusAction("Restart", onRestartServer))
        com.example.gemini.data.agent.zcode.ZcodeState.OFFLINE -> entry("The server is not running.", AgentStatusAction("Start", onRestartServer))
        com.example.gemini.data.agent.zcode.ZcodeState.ERROR -> entry(status?.error, AgentStatusAction("Retry", onRetry))
    }
}

fun cliAgentStatusEntry(
    agent: AgentKind,
    displayName: String,
    state: com.example.gemini.data.agent.cli.CliAgentState,
    status: com.example.gemini.data.agent.cli.CliAgentStatus?,
    serverRestarting: Boolean,
    inStartupGrace: Boolean = false,
    onSetup: () -> Unit,
    onRestartServer: () -> Unit,
    onRetry: () -> Unit
): AgentStatusEntry {
    val color = when (state) {
        com.example.gemini.data.agent.cli.CliAgentState.READY -> SystemStatus.READY.dotColor
        com.example.gemini.data.agent.cli.CliAgentState.CHECKING -> SystemStatus.STARTING.dotColor
        com.example.gemini.data.agent.cli.CliAgentState.SIGNED_OUT -> ClaudeStatus.SIGNED_OUT.dotColor
        com.example.gemini.data.agent.cli.CliAgentState.OFFLINE,
        com.example.gemini.data.agent.cli.CliAgentState.DISABLED,
        com.example.gemini.data.agent.cli.CliAgentState.OUTDATED -> SystemStatus.OFFLINE.dotColor
        else -> ClaudeStatus.ERROR.dotColor
    }
    if (serverRestarting) {
        return AgentStatusEntry(agent, "Restarting…", SystemStatus.STARTING.dotColor, "The local server is restarting.", pending = true)
    }
    if (state == com.example.gemini.data.agent.cli.CliAgentState.OFFLINE && inStartupGrace) {
        return AgentStatusEntry(agent, "Starting…", SystemStatus.STARTING.dotColor, "Starting the local server.", pending = true)
    }
    return when (state) {
        com.example.gemini.data.agent.cli.CliAgentState.CHECKING -> AgentStatusEntry(agent, state.label, color, "Checking $displayName…", pending = true)
        com.example.gemini.data.agent.cli.CliAgentState.READY -> AgentStatusEntry(
            agent, state.label, color,
            listOfNotNull(status?.active_provider?.takeIf { it.isNotBlank() }, status?.version?.takeIf { it.isNotBlank() }?.let { "v$it" })
                .joinToString(" · ").ifBlank { displayName },
            isReady = true
        )
        com.example.gemini.data.agent.cli.CliAgentState.SIGNED_OUT -> AgentStatusEntry(
            agent, state.label, color,
            status?.auth_detail?.ifBlank { status.login_hint } ?: "Sign in or configure $displayName.",
            AgentStatusAction("Set up", onSetup),
            isSignedOut = true
        )
        com.example.gemini.data.agent.cli.CliAgentState.NOT_INSTALLED -> AgentStatusEntry(
            agent, state.label, color,
            status?.error?.ifBlank { null } ?: "$displayName CLI not found.",
            AgentStatusAction("Retry", onRetry)
        )
        com.example.gemini.data.agent.cli.CliAgentState.DISABLED,
        com.example.gemini.data.agent.cli.CliAgentState.OUTDATED,
        com.example.gemini.data.agent.cli.CliAgentState.OFFLINE -> AgentStatusEntry(
            agent, state.label, color,
            "Restart server to use $displayName.",
            AgentStatusAction("Restart", onRestartServer)
        )
        com.example.gemini.data.agent.cli.CliAgentState.ERROR -> AgentStatusEntry(
            agent, state.label, color, status?.error, AgentStatusAction("Retry", onRetry)
        )
    }
}

fun apiKeyStatusEntry(
    configuredCount: Int,
    modelCount: Int,
    onConfigure: () -> Unit
): AgentStatusEntry = if (configuredCount > 0) {
    AgentStatusEntry(
        agent = AgentKind.API_KEY,
        label = "Ready",
        color = ClaudeStatus.READY.dotColor,
        detail = "$configuredCount provider(s) · $modelCount models",
        action = AgentStatusAction("Keys", onConfigure),
        isReady = true
    )
} else {
    AgentStatusEntry(
        agent = AgentKind.API_KEY,
        label = "Add key",
        color = SystemStatus.UNAUTHENTICATED.dotColor,
        detail = "Add an OpenAI, SuperGrok, Anthropic, OpenRouter, Gemini, or custom API key.",
        action = AgentStatusAction("Add key", onConfigure),
        isSignedOut = false
    )
}

fun claudePlanLabel(raw: String): String = when (raw.lowercase()) {
    "pro" -> "Pro"
    "max" -> "Max"
    "team" -> "Team"
    "enterprise" -> "Enterprise"
    else -> raw.replaceFirstChar { it.uppercase() }
}

/**
 * Connection dot for one or two agents. With two different states the upper half is [top] (Antigravity) and the
 * lower half [bottom] (Claude Code); the same state (or one agent) draws one solid dot.
 */
@Composable
fun AgentStatusDot(top: Color, bottom: Color?, modifier: Modifier = Modifier, size: Dp = 11.dp, pulsing: Boolean = false) =
    AgentStatusDot(listOfNotNull(top, bottom), modifier, size, pulsing)

/**
 * Connection dot for up to three agents, one slice each in the order given (Antigravity, Claude Code, OpenCode):
 * one agent is a solid dot, two are an upper and a lower half, three are thirds (top, lower right, lower left).
 * Agents in the same state draw one solid dot.
 */
@Composable
fun AgentStatusDot(colors: List<Color>, modifier: Modifier = Modifier, size: Dp = 11.dp, pulsing: Boolean = false) {
    val alpha = if (pulsing) {
        val transition = rememberInfiniteTransition(label = "agent_dot")
        transition.animateFloat(1f, 0.4f, infiniteRepeatable(tween(850), RepeatMode.Reverse), label = "agent_dot_alpha").value
    } else 1f
    val slices = colors.ifEmpty { listOf(SystemStatus.OFFLINE.dotColor) }
    Canvas(modifier.size(size).graphicsLayer { this.alpha = alpha }) {
        when {
            slices.distinct().size == 1 -> drawCircle(slices.first())
            slices.size == 2 -> {
                drawArc(slices[0], startAngle = 180f, sweepAngle = 180f, useCenter = true)
                drawArc(slices[1], startAngle = 0f, sweepAngle = 180f, useCenter = true)
            }
            else -> {
                // the first slice is centred on top (-90°), then clockwise
                val sweep = 360f / slices.size
                slices.forEachIndexed { i, c -> drawArc(c, startAngle = -90f - sweep / 2 + i * sweep, sweepAngle = sweep, useCenter = true) }
            }
        }
    }
}

/** Round monochrome agent mark (black/white silhouette) with an optional status badge. */
@Composable
fun AgentMark(agent: AgentKind, modifier: Modifier = Modifier, size: Dp = 32.dp, statusColor: Color? = null) {
    val ink = MaterialTheme.colorScheme.onSurface
    Box(modifier.size(size)) {
        Box(
            Modifier.size(size).clip(CircleShape).background(ink.copy(alpha = 0.08f)),
            contentAlignment = Alignment.Center
        ) {
            when (agent) {
                AgentKind.AGY -> Icon(painterResource(R.drawable.ic_agent_expert), null, tint = ink, modifier = Modifier.size(size * 0.62f))
                AgentKind.CLAUDE -> Icon(painterResource(R.drawable.ic_brand_claude), null, tint = ink, modifier = Modifier.size(size * 0.56f))
                AgentKind.OPENCODE -> Icon(painterResource(R.drawable.ic_brand_opencode), null, tint = ink, modifier = Modifier.size(size * 0.56f))
                AgentKind.CODEX -> Icon(painterResource(R.drawable.ic_agent_intelligent), null, tint = ink, modifier = Modifier.size(size * 0.62f))
                AgentKind.DSH -> Icon(painterResource(R.drawable.ic_brand_open_aura_ide), null, tint = ink, modifier = Modifier.size(size * 0.56f))
                AgentKind.ZCODE -> Icon(painterResource(R.drawable.ic_brand_zcode), null, tint = ink, modifier = Modifier.size(size * 0.52f))
                AgentKind.FREEBUFF -> Icon(Icons.Outlined.Terminal, null, tint = ink, modifier = Modifier.size(size * 0.52f))
                AgentKind.QWEN -> Icon(Icons.Outlined.Search, null, tint = ink, modifier = Modifier.size(size * 0.52f))
                AgentKind.KILO -> Icon(Icons.Outlined.Terminal, null, tint = ink, modifier = Modifier.size(size * 0.52f))
                AgentKind.GOOSE -> Icon(Icons.Outlined.Terminal, null, tint = ink, modifier = Modifier.size(size * 0.52f))
                AgentKind.API_KEY -> Icon(Icons.Outlined.Key, null, tint = ink, modifier = Modifier.size(size * 0.52f))
            }
        }
        if (statusColor != null) {
            Box(
                Modifier
                    .align(Alignment.BottomEnd)
                    .size(size * 0.34f)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surface)
                    .padding(1.5.dp)
                    .clip(CircleShape)
                    .background(statusColor)
            )
        }
    }
}

/** One agent row: mark, name, state, detail and its action. */
@Composable
fun AgentStatusRow(entry: AgentStatusEntry, modifier: Modifier = Modifier, onActionDone: () -> Unit = {}) {
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        AgentMark(entry.agent, size = 34.dp, statusColor = entry.color)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(entry.agent.label(), fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface)
                Spacer(Modifier.width(6.dp))
                Text(entry.label, fontSize = 11.5.sp, fontWeight = FontWeight.Medium, color = entry.color, maxLines = 1)
            }
            entry.detail?.let {
                Text(
                    it,
                    fontSize = 11.5.sp,
                    lineHeight = 15.sp,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        entry.action?.let { action ->
            Spacer(Modifier.width(8.dp))
            AgentActionPill(action.label, entry.agent.accent()) {
                action.onClick()
                onActionDone()
            }
        }
    }
}

@Composable
fun AgentActionPill(text: String, color: Color, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(14.dp),
        color = color.copy(alpha = 0.14f),
        border = BorderStroke(1.dp, color.copy(alpha = 0.35f))
    ) {
        Text(
            text,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            color = color,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp)
        )
    }
}

/**
 * Top-bar status: the (split) dot; tapping opens each agent's state with its fix (sign in, set up, restart)
 * and the server logs.
 */
@Composable
fun AgentStatusIndicator(
    entries: List<AgentStatusEntry>,
    onOpenServerLogs: () -> Unit,
    modifier: Modifier = Modifier
) {
    var open by remember { mutableStateOf(false) }
    val agy = entries.find { it.agent == AgentKind.AGY }
    val claude = entries.find { it.agent == AgentKind.CLAUDE }
    val openCode = entries.find { it.agent == AgentKind.OPENCODE }
    val codex = entries.find { it.agent == AgentKind.CODEX }
    val dsh = entries.find { it.agent == AgentKind.DSH }
    val zcode = entries.find { it.agent == AgentKind.ZCODE }
    val apiKey = entries.find { it.agent == AgentKind.API_KEY }
    // one slice per enabled agent
    val colors = listOfNotNull(agy, claude, openCode, codex, dsh, zcode, apiKey).map { it.color }
    Box(
        modifier = modifier.size(36.dp).clip(CircleShape).clickable { open = true },
        contentAlignment = Alignment.Center
    ) {
        AgentStatusDot(
            colors = colors,
            size = if (colors.distinct().size > 1) 12.dp else 11.dp,
            pulsing = entries.any { it.pending }
        )
        AgentStatusMenu(entries, expanded = open, onDismiss = { open = false }, onOpenServerLogs = onOpenServerLogs)
    }
}

/**
 * The agents' status popup (each agent's state with its fix, the server logs and, with [onRestartServer], a restart
 * of the server, which many did not find inside the logs); anchored to its parent.
 */
@Composable
fun AgentStatusMenu(
    entries: List<AgentStatusEntry>,
    expanded: Boolean,
    onDismiss: () -> Unit,
    onOpenServerLogs: () -> Unit,
    onRestartServer: (() -> Unit)? = null
) {
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(16.dp),
        containerColor = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.18f)),
        shadowElevation = 8.dp,
        modifier = Modifier.width(300.dp)
    ) {
        Text(
            "AGENTS",
            fontSize = 10.5.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 1.sp,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 8.dp)
        )
        Column(Modifier.padding(horizontal = 14.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            entries.forEach { AgentStatusRow(it) { onDismiss() } }
        }
        HorizontalDivider(
            Modifier.padding(top = 12.dp),
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)
        )
        Row(
            Modifier
                .fillMaxWidth()
                .clickable {
                    onDismiss()
                    onOpenServerLogs()
                }
                .padding(horizontal = 16.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(Icons.Outlined.Terminal, null, tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f), modifier = Modifier.size(17.dp))
            Spacer(Modifier.width(10.dp))
            Text("Server logs", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f), modifier = Modifier.size(18.dp))
        }
        if (onRestartServer != null) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable {
                        onDismiss()
                        onRestartServer()
                    }
                    .padding(horizontal = 16.dp, vertical = 11.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Outlined.RestartAlt, null, tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f), modifier = Modifier.size(17.dp))
                Spacer(Modifier.width(10.dp))
                Text("Restart server", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
            }
        }
    }
}

/** Centered prompt for an agent that is not ready (empty chat screen). */
@Composable
fun AgentSetupPrompt(
    agent: AgentKind,
    title: String,
    message: String,
    modifier: Modifier = Modifier,
    statusColor: Color? = null,
    actionLabel: String? = null,
    onAction: () -> Unit = {},
    secondaryLabel: String? = null,
    onSecondary: () -> Unit = {}
) {
    val accent = agent.accent()
    Column(
        modifier.fillMaxWidth().padding(horizontal = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        AgentMark(agent, size = 60.dp, statusColor = statusColor)
        Spacer(Modifier.height(16.dp))
        Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface)
        Spacer(Modifier.height(8.dp))
        Text(
            message,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            lineHeight = 20.sp
        )
        if (actionLabel != null) {
            Spacer(Modifier.height(20.dp))
            androidx.compose.material3.Button(
                onClick = onAction,
                shape = RoundedCornerShape(12.dp),
                colors = androidx.compose.material3.ButtonDefaults.buttonColors(containerColor = accent, contentColor = Color.White),
                contentPadding = PaddingValues(horizontal = 24.dp, vertical = 10.dp)
            ) { Text(actionLabel, fontSize = 14.sp, fontWeight = FontWeight.Medium) }
        }
        if (secondaryLabel != null) {
            androidx.compose.material3.TextButton(onClick = onSecondary) {
                Text(secondaryLabel, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f))
            }
        }
    }
}
