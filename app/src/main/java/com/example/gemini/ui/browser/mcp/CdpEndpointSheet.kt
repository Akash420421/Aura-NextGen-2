package com.example.gemini.ui.browser.mcp

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.gemini.data.clipboard.SafeClipboard
import com.example.gemini.data.rea.ReaWebBridge
import com.example.gemini.theme.AppColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Browser ⋮ menu → Automation endpoint: switches [CdpEndpoint] on or off and shows what Playwright and Puppeteer
 * connect to (with the token), what works, and the risk of sharing the URL.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CdpEndpointSheet(onDismiss: () -> Unit) {
    val context = LocalContext.current
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { CdpEndpoint.load(context) } }
    val endpoint by CdpEndpoint.state.collectAsState()
    val bridge by ReaWebBridge.state.collectAsState()
    val warning = AppColors.warning
    val muted = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.background,
        tonalElevation = 0.dp,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        dragHandle = {
            Box(
                modifier = Modifier
                    .padding(top = 10.dp, bottom = 6.dp)
                    .size(width = 36.dp, height = 4.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.2f))
            )
        }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text("Automation endpoint", fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            Text(
                "A Chrome DevTools Protocol (CDP) endpoint on this phone, so Playwright, Puppeteer and other DevTools scripts " +
                    "(in the terminal, or on a computer over adb) can drive this browser's tabs.",
                fontSize = 13.sp, lineHeight = 18.sp, color = muted
            )

            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .clickable(role = Role.Switch) { CdpEndpoint.setEnabled(context, !endpoint.enabled) }
                    .padding(vertical = 6.dp)
            ) {
                Column(Modifier.weight(1f).padding(end = 12.dp)) {
                    Text("Endpoint on", fontSize = 14.5.sp, fontWeight = FontWeight.Medium)
                    Text(
                        "Stays on after Aura AI restarts. While no script is connected it only waits; the browser's DevTools turns on when one connects.",
                        fontSize = 12.sp, lineHeight = 16.sp, color = muted
                    )
                }
                Switch(checked = endpoint.enabled, onCheckedChange = { CdpEndpoint.setEnabled(context, it) })
            }

            if (endpoint.enabled) {
                when {
                    bridge.running && bridge.cdpOn -> {
                        val connectedText = when {
                            bridge.cdpClients <= 0 -> ""
                            bridge.cdpClients == 1 -> " · 1 script connected"
                            else -> " · ${bridge.cdpClients} scripts connected"
                        }
                        Text(
                            "Listening on 127.0.0.1:${bridge.port}" + connectedText + (bridge.lastActivity?.let { " · $it" } ?: ""),
                            fontSize = 12.5.sp, color = MaterialTheme.colorScheme.primary
                        )
                    }
                    bridge.error != null -> Text(bridge.error.orEmpty(), fontSize = 12.5.sp, color = MaterialTheme.colorScheme.error)
                }
            }

            Surface(shape = RoundedCornerShape(12.dp), color = warning.copy(alpha = 0.12f)) {
                Text(
                    "Anyone with this URL can read and control every tab of this browser, including sites you are signed in to. " +
                        "The token in it keeps other apps on this phone out: give it only to your own scripts.",
                    fontSize = 12.sp, lineHeight = 17.sp, color = warning, modifier = Modifier.padding(12.dp)
                )
            }

            if (endpoint.enabled && endpoint.token.isNotEmpty()) {
                val port = bridge.port
                val http = CdpEndpoint.httpUrl(port, endpoint.token)
                val ws = CdpEndpoint.wsUrl(port, endpoint.token)
                Section("Playwright")
                CopyRow(http)
                CopyRow("const browser = await chromium.connectOverCDP('$http');")
                Section("Puppeteer")
                CopyRow(ws)
                CopyRow("const browser = await puppeteer.connect({ browserWSEndpoint: '$ws' });")
                Text(
                    "From a computer (USB or Wireless debugging), forward the port first, then use the same URLs:",
                    fontSize = 12.5.sp, lineHeight = 17.sp, color = muted
                )
                CopyRow("adb forward tcp:$port tcp:$port", secret = false)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { CdpEndpoint.newToken(context) }) { Text("New token") }
                    Text("Disconnects scripts that use the old one.", fontSize = 12.sp, color = muted)
                }
            }

            Spacer(Modifier.height(2.dp))
            Text(
                "Works: the browser's tabs (and new ones), navigation, clicks and typing, JavaScript, network interception, " +
                    "cookies and screenshots. Not available: separate browser contexts (incognito) and page.pdf(). Chat, mini apps " +
                    "and Google sign-in pages are never shown to scripts.",
                fontSize = 12.sp, lineHeight = 17.sp, color = muted
            )
        }
    }
}

@Composable
private fun Section(title: String) {
    Text(title, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 4.dp))
}

@Composable
private fun CopyRow(text: String, secret: Boolean = true) {
    val context = LocalContext.current
    Surface(shape = RoundedCornerShape(10.dp), color = AppColors.fill, modifier = Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 12.dp)) {
            Text(
                text, fontSize = 12.sp, lineHeight = 16.sp, fontFamily = FontFamily.Monospace,
                modifier = Modifier.weight(1f).padding(vertical = 8.dp)
            )
            IconButton(onClick = { SafeClipboard.copy(context, "Text", text, sensitive = secret) }) {
                Icon(Icons.Outlined.ContentCopy, "Copy", Modifier.size(18.dp))
            }
        }
    }
}
