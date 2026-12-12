package com.example.gemini.ui.components

import com.example.gemini.data.debug.PerfMeter
import com.example.gemini.data.debug.PerfProcess
import com.example.gemini.theme.AppColors
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import kotlin.math.roundToInt

private fun pct(v: Float): String = if (v >= 10f) "${v.roundToInt()}%" else "%.1f%%".format(v)

private fun mb(bytes: Long): String = if (bytes >= 1L shl 30) "%.1f GB".format(bytes / (1L shl 30).toDouble())
    else "${bytes / (1L shl 20)} MB"

/**
 * Developer options → CPU & processes: a draggable pill with the CPU the app and what it started (bridge, agents,
 * tools) use; a tap opens every process with its CPU, memory and command. Only composed while it is on (MainActivity).
 */
@Composable
fun PerfMeterOverlay() {
    val s by PerfMeter.sample.collectAsState()
    var open by rememberSaveable { mutableStateOf(false) }

    val density = LocalDensity.current
    val config = LocalConfiguration.current
    val maxX = with(density) { (config.screenWidthDp.dp - 120.dp).toPx() }
    val maxY = with(density) { (config.screenHeightDp.dp - 60.dp).toPx() }
    var x by remember { mutableFloatStateOf(with(density) { 12.dp.toPx() }) }
    var y by remember { mutableFloatStateOf(maxY * 0.3f) }

    val total = s.cpuApp + s.cpuOthers
    val cpuColor = when {
        total >= 50f -> AppColors.danger
        total >= 20f -> AppColors.warning
        else -> AppColors.editorText
    }

    Box(Modifier.fillMaxSize().zIndex(9998f)) {
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = AppColors.editorPanel.copy(alpha = 0.93f),
            border = BorderStroke(1.dp, cpuColor.copy(alpha = 0.45f)),
            shadowElevation = 6.dp,
            modifier = Modifier
                .offset { IntOffset(x.roundToInt(), y.roundToInt()) }
                .pointerInput(Unit) {
                    detectDragGestures { change, d ->
                        change.consume()
                        x = (x + d.x).coerceIn(0f, maxX.coerceAtLeast(0f))
                        y = (y + d.y).coerceIn(0f, maxY.coerceAtLeast(0f))
                    }
                }
                .clickable { open = !open }
        ) {
            Row(Modifier.padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "CPU ${pct(total)} (${pct(s.cpuApp)} + ${pct(s.cpuOthers)}) · ${(if ((s.processes.size).toInt() == 1) "${s.processes.size} process" else "${s.processes.size} processes")}",
                    fontSize = 11.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, color = cpuColor
                )
            }
        }

        if (open) ProcessPanel(s.processes, s.cpuApp, s.cpuOthers, s.cores, onClose = { open = false })
    }
}

@Composable
private fun ProcessPanel(processes: List<PerfProcess>, app: Float, others: Float, cores: Int, onClose: () -> Unit) {
    val config = LocalConfiguration.current
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = AppColors.editorPanel.copy(alpha = 0.97f),
        border = BorderStroke(1.dp, AppColors.editorText.copy(alpha = 0.12f)),
        shadowElevation = 10.dp,
        modifier = Modifier
            .statusBarsPadding()
            .padding(12.dp)
            .fillMaxWidth()
            .heightIn(max = (config.screenHeightDp * 0.6f).dp)
    ) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        (if ((processes.size).toInt() == 1) "${processes.size} process" else "${processes.size} processes"),
                        fontSize = 14.sp, fontWeight = FontWeight.Bold, color = AppColors.editorText
                    )
                    Text(
                        "${"App"} ${pct(app)} · ${"Bridge & agents"} ${pct(others)}",
                        fontSize = 11.5.sp, fontFamily = FontFamily.Monospace, color = AppColors.editorMuted
                    )
                }
                TextButton(onClick = { PerfMeter.switchTo(false) }) { Text("Turn off", color = AppColors.danger) }
                TextButton(onClick = onClose) { Text("Close") }
            }
            Text(
                "CPU is a share of the whole phone ($cores cores) over the last second.",
                fontSize = 10.5.sp, lineHeight = 14.sp, color = AppColors.editorMuted,
                modifier = Modifier.padding(vertical = 6.dp)
            )
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(processes, key = { it.pid }) { p -> ProcessRow(p) }
            }
        }
    }
}

@Composable
private fun ProcessRow(p: PerfProcess) {
    // the whole command on a tap (long ones are cut to two lines)
    var full by remember { mutableStateOf(false) }
    val cpuColor = when {
        p.cpu >= 25f -> AppColors.danger
        p.cpu >= 5f -> AppColors.warning
        else -> AppColors.editorText
    }
    Column(Modifier.fillMaxWidth().clickable { full = !full }.padding(vertical = 2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                p.name + if (p.isApp) " (${"this app"})" else "",
                fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = AppColors.editorText,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f)
            )
            Text("${p.pid}", fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = AppColors.editorMuted)
            Spacer(Modifier.width(10.dp))
            Text(mb(p.rssBytes), fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = AppColors.editorMuted)
            Spacer(Modifier.width(10.dp))
            Text(pct(p.cpu), fontSize = 12.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, color = cpuColor)
        }
        Text(
            p.command,
            fontSize = 10.5.sp, lineHeight = 13.sp, fontFamily = FontFamily.Monospace,
            color = AppColors.editorText.copy(alpha = 0.7f),
            maxLines = if (full) Int.MAX_VALUE else 2, overflow = TextOverflow.Ellipsis
        )
    }
}
