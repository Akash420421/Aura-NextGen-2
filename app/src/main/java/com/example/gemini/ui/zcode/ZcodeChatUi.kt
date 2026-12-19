package com.example.gemini.ui.zcode

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.gemini.data.agent.zcode.ZcodeChatBackend
import com.example.gemini.data.agent.zcode.ZcodePendingRequest
import com.example.gemini.data.agent.zcode.ZcodePreferences
import com.example.gemini.data.agent.zcode.ZcodeState
import com.example.gemini.domain.model.AgentKind
import com.example.gemini.theme.AppColors
import com.example.gemini.ui.claude.ClaudePickerSheet
import com.example.gemini.ui.claude.ControlChip
import com.example.gemini.ui.claude.PickerOption
import com.example.gemini.ui.components.ZcodeAccent

private fun zcodeModeIcon(mode: String): ImageVector = when (mode) {
    ZcodePreferences.MODE_PLAN -> Icons.Outlined.Lock
    ZcodePreferences.MODE_EDIT -> Icons.Outlined.EditNote
    ZcodePreferences.MODE_GUARDED -> Icons.Outlined.PanTool
    ZcodePreferences.MODE_YOLO -> Icons.Outlined.WarningAmber
    else -> Icons.Outlined.VerifiedUser
}

private fun zcodeModeDescription(mode: String): String = when (mode) {
    ZcodePreferences.MODE_BUILD -> "Prompts before running commands or editing outside allowed scope."
    ZcodePreferences.MODE_EDIT -> "Applies file edits automatically; asks for high-risk shell actions."
    ZcodePreferences.MODE_GUARDED -> "Strict checks before writes or shell execution."
    ZcodePreferences.MODE_PLAN -> "Read-only exploration and architecture planning."
    ZcodePreferences.MODE_YOLO -> "Runs tools and shell commands automatically without prompts."
    else -> ""
}

@Composable
fun ZcodeControlsStrip(
    backend: ZcodeChatBackend,
    @Suppress("UNUSED_PARAMETER") onSelectModel: () -> Unit = {}
) {
    val mode by backend.permissionMode.collectAsState()
    val thoughtLevel by backend.thoughtLevel.collectAsState()
    val levels by backend.supportedThoughtLevels.collectAsState()
    var showModeSheet by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 2.dp)
    ) {
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            ControlChip(
                text = when (mode) {
                    ZcodePreferences.MODE_BUILD -> "Mode: Build"
                    ZcodePreferences.MODE_EDIT -> "Mode: Edit"
                    ZcodePreferences.MODE_PLAN -> "Mode: Plan"
                    ZcodePreferences.MODE_GUARDED -> "Mode: Guarded"
                    ZcodePreferences.MODE_YOLO -> "Mode: YOLO"
                    else -> mode
                },
                icon = zcodeModeIcon(mode),
                color = if (mode == ZcodePreferences.MODE_YOLO) AppColors.warning else ZcodeAccent,
                highlighted = mode == ZcodePreferences.MODE_PLAN || mode == ZcodePreferences.MODE_YOLO,
                onClick = { showModeSheet = true }
            )

            if (levels.size > 1) {
                ControlChip(
                    text = "Thinking: ${thoughtLevel.replaceFirstChar { it.uppercase() }}",
                    icon = Icons.Outlined.Psychology,
                    color = ZcodeAccent,
                    highlighted = thoughtLevel == "enabled" || thoughtLevel == "high",
                    onClick = {
                        val idx = levels.indexOf(thoughtLevel)
                        val next = levels[(idx + 1).mod(levels.size)]
                        backend.selectThoughtLevel(next)
                    }
                )
            }
        }
    }

    if (showModeSheet) {
        ClaudePickerSheet(
            title = "ZCode Mode",
            subtitle = "Execution and tool permission policy",
            onDismiss = { showModeSheet = false },
            agent = AgentKind.ZCODE
        ) {
            ZcodePreferences.MODES.forEach { m ->
                PickerOption(
                    title = ZcodePreferences.modeLabel(m),
                    description = zcodeModeDescription(m),
                    color = if (m == ZcodePreferences.MODE_YOLO) AppColors.warning else ZcodeAccent,
                    selected = m == mode,
                    icon = zcodeModeIcon(m),
                    onClick = {
                        backend.selectPermissionMode(m)
                        showModeSheet = false
                    }
                )
            }
        }
    }
}

@Composable
fun ZcodeApprovalPanel(backend: ZcodeChatBackend) {
    val pending by backend.pendingApprovals.collectAsState()
    val req: ZcodePendingRequest = pending.firstOrNull() ?: return

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp),
        shape = RoundedCornerShape(14.dp),
        color = AppColors.card,
        border = BorderStroke(1.dp, ZcodeAccent.copy(alpha = 0.45f))
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(Icons.Outlined.Shield, null, tint = ZcodeAccent, modifier = Modifier.size(18.dp))
                Text(
                    text = "Allow ${req.toolName}?",
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
            if (req.summary.isNotBlank()) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = req.summary,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (req.reason.isNotBlank()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = req.reason,
                    fontSize = 11.5.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(modifier = Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = { backend.denyRequest(req) },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Deny", color = MaterialTheme.colorScheme.error)
                }
                OutlinedButton(
                    onClick = { backend.approveRequest(req, allowAlways = true) },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Always")
                }
                Button(
                    onClick = { backend.approveRequest(req, allowAlways = false) },
                    colors = ButtonDefaults.buttonColors(containerColor = ZcodeAccent, contentColor = Color.White),
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Allow")
                }
            }
        }
    }
}

@Composable
fun ZcodeStatusBanner(
    backend: ZcodeChatBackend,
    onOpenSettings: (ZcodeSettingsPage) -> Unit
) {
    val chatState by backend.chatState.collectAsState()
    if (chatState == ZcodeState.READY || chatState == ZcodeState.CHECKING) return

    val (title, actionLabel, targetPage) = when (chatState) {
        ZcodeState.SIGNED_OUT -> Triple(
            "Sign in with Z.ai / BigModel or add an API key to chat with ZCode.",
            "Setup ZCode",
            ZcodeSettingsPage.ACCOUNT
        )
        ZcodeState.NOT_INSTALLED, ZcodeState.NODE_MISSING -> Triple(
            chatState.label + " — tap Install to set up ZCode runtime & Node 24+.",
            "Install",
            ZcodeSettingsPage.RUNTIME
        )
        else -> Triple(
            "ZCode server: ${chatState.label}",
            "Check",
            ZcodeSettingsPage.RUNTIME
        )
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp),
        shape = RoundedCornerShape(12.dp),
        color = ZcodeAccent.copy(alpha = 0.1f),
        border = BorderStroke(1.dp, ZcodeAccent.copy(alpha = 0.35f))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(Icons.Outlined.Info, null, tint = ZcodeAccent, modifier = Modifier.size(18.dp))
            Text(
                text = title,
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f)
            )
            TextButton(onClick = { onOpenSettings(targetPage) }) {
                Text(actionLabel, color = ZcodeAccent, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}
