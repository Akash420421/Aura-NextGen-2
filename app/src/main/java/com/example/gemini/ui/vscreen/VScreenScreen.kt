package com.example.gemini.ui.vscreen

import android.content.Context
import android.content.Intent
import android.view.KeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.Apps
import androidx.compose.material.icons.outlined.PhoneAndroid
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.gemini.data.automation.AndroidAutomation
import com.example.gemini.data.vscreen.VScreen
import com.example.gemini.theme.QuotaGreen
import com.example.gemini.ui.components.AppToastHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The virtual screen live: watch, touch, type, Back / Apps / To my screen / Stop. Starts it when it is off. */
@Composable
fun VScreenScreen(onClose: () -> Unit, onLeave: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by VScreen.state.collectAsState()
    var starting by remember { mutableStateOf(false) }
    var startError by remember { mutableStateOf<String?>(null) }
    var showApps by remember { mutableStateOf(false) }
    var confirmStop by remember { mutableStateOf(false) }
    var typed by remember { mutableStateOf("") }
    var aiActive by remember { mutableStateOf(false) }
    var tasks by remember { mutableStateOf<List<VScreen.Task>>(emptyList()) }

    suspend fun start() {
        starting = true
        startError = null
        VScreen.ensureRunning(context).onFailure { startError = it.message }
        starting = false
    }
    LaunchedEffect(Unit) { if (!VScreen.state.value.running) start() }
    // the status dot and which apps are where, while this is shown
    LaunchedEffect(state.running) {
        while (state.running) {
            aiActive = System.currentTimeMillis() - VScreen.aiUsedAt < 5_000
            tasks = runCatching { VScreen.tasks() }.getOrDefault(emptyList())
            delay(1_500)
        }
    }
    val here = tasks.filter { it.displayId == state.displayId && state.running }
    val front = here.firstOrNull()?.pkg

    // a Surface, so text and icons get the theme's content colour
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
    Column(Modifier.fillMaxSize().systemBarsPadding().imePadding()) {
        // top bar: back, title, AI-active dot, app in front
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onClose) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") }
            Column(Modifier.weight(1f)) {
                Text("Virtual screen", fontSize = 16.sp, fontWeight = FontWeight.Bold)
                if (state.running) Text(front?.let { appLabel(context, it) } ?: "No app is open on the virtual screen", fontSize = 11.5.sp,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (state.running) {
                Box(Modifier.size(8.dp).clip(CircleShape).background(if (aiActive) QuotaGreen else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.3f)))
                Spacer(Modifier.width(6.dp))
                Text(if (aiActive) "AI active" else "Idle", fontSize = 12.sp, modifier = Modifier.padding(end = 12.dp))
            }
        }

        // the screen
        Box(Modifier.weight(1f).fillMaxWidth().background(Color.Black), contentAlignment = Alignment.Center) {
            if (state.running) {
                AndroidView(factory = { VScreenView(it) }, modifier = Modifier.fillMaxSize())
            } else Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(24.dp)) {
                if (starting) {
                    CircularProgressIndicator(Modifier.size(28.dp), color = Color.White)
                    Spacer(Modifier.height(12.dp))
                    Text("Starting the virtual screen…", color = Color.White, fontSize = 13.sp)
                } else {
                    Text("The virtual screen is off.", color = Color.White, fontSize = 14.sp)
                    (startError ?: state.message)?.let {
                        Spacer(Modifier.height(8.dp))
                        Text(it, color = Color(0xFFFF8A80), fontSize = 12.sp)
                    }
                    Spacer(Modifier.height(12.dp))
                    Button(onClick = { scope.launch { start() } }) { Text("Start") }
                }
            }
        }

        if (state.running) {
            // the virtual screen has no keyboard: text goes into its focused field
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = typed, onValueChange = { typed = it }, singleLine = true,
                    placeholder = { Text("Type into the focused field", fontSize = 13.sp) },
                    modifier = Modifier.weight(1f)
                )
                TextButton(enabled = typed.isNotEmpty(), onClick = {
                    when (AndroidAutomation.typeOnVirtual(typed)) {
                        AndroidAutomation.TypeResult.OK -> typed = ""
                        AndroidAutomation.TypeResult.NO_FIELD -> AppToastHelper.showToast("Tap a text field on the virtual screen first.")
                        AndroidAutomation.TypeResult.NO_SERVICE -> AppToastHelper.showToast("Android Automation's accessibility service isn't running.")
                        AndroidAutomation.TypeResult.REFUSED -> AppToastHelper.showToast("The field didn't accept the text.")
                        AndroidAutomation.TypeResult.NOT_RUNNING -> Unit
                    }
                }) { Text("Type") }
                TextButton(onClick = { scope.launch { runCatching { VScreen.key(KeyEvent.KEYCODE_ENTER) } } }) { Text("Enter") }
            }
            HorizontalDivider()
            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                BarButton(Icons.AutoMirrored.Outlined.Undo, "Back") { scope.launch { runCatching { VScreen.key(KeyEvent.KEYCODE_BACK) } } }
                BarButton(Icons.Outlined.Apps, "Apps") { showApps = true }
                BarButton(Icons.Outlined.PhoneAndroid, "To my screen") {
                    val task = here.firstOrNull()
                    if (task == null) AppToastHelper.showToast("No app is open on the virtual screen")
                    else scope.launch {
                        if (VScreen.moveTask(task.taskId, android.view.Display.DEFAULT_DISPLAY)) onLeave()
                        else AppToastHelper.showToast("Android didn't move the app.")
                    }
                }
                BarButton(Icons.Outlined.Stop, "Stop") {
                    if (here.isNotEmpty()) confirmStop = true else scope.launch { VScreen.stop(); onClose() }
                }
            }
        }
    }
    }

    if (showApps) AppsSheet(
        context = context,
        onYourScreen = tasks.filter { it.displayId == android.view.Display.DEFAULT_DISPLAY },
        onDismiss = { showApps = false },
        onOpen = { pkg, intent ->
            showApps = false
            scope.launch {
                runCatching {
                    VScreen.pullOver(pkg)
                    VScreen.launch(intent)
                    delay(600)
                    if (!VScreen.keepOnVirtual(pkg)) AppToastHelper.showToast("This app refuses to run on the virtual screen; it opened on your screen.")
                }.onFailure { AppToastHelper.showToast(it.message ?: "Android didn't move the app.") }
            }
        },
        onBringHere = { task ->
            showApps = false
            scope.launch { if (!VScreen.moveTask(task.taskId, state.displayId)) AppToastHelper.showToast("Android didn't move the app.") }
        }
    )

    if (confirmStop) AlertDialog(
        onDismissRequest = { confirmStop = false },
        title = { Text("Stop the virtual screen?") },
        text = { Text("The apps open on it are closed.") },
        confirmButton = {
            TextButton(onClick = { confirmStop = false; scope.launch { VScreen.stop(); onClose() } }) { Text("Stop") }
        },
        dismissButton = { TextButton(onClick = { confirmStop = false }) { Text("Cancel") } }
    )
}

@Composable
private fun BarButton(icon: ImageVector, label: String, onClick: () -> Unit) {
    Column(
        Modifier.clip(MaterialTheme.shapes.small).clickable(onClick = onClick).padding(horizontal = 10.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(22.dp))
        Text(label, fontSize = 11.sp)
    }
}

private fun appLabel(context: Context, pkg: String): String = runCatching {
    val pm = context.packageManager
    pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
}.getOrDefault(pkg)

/** Apps: open one on the virtual screen, or bring one that runs on the user's screen over. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AppsSheet(
    context: Context,
    onYourScreen: List<VScreen.Task>,
    onDismiss: () -> Unit,
    onOpen: (String, Intent) -> Unit,
    onBringHere: (VScreen.Task) -> Unit
) {
    var query by remember { mutableStateOf("") }
    val apps by produceState(initialValue = emptyList<Pair<String, String>>()) {
        value = withContext(Dispatchers.IO) {
            val pm = context.packageManager
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
                .map { it.loadLabel(pm).toString() to it.activityInfo.packageName }
                .filter { !VScreen.isOwnPackage(it.second) }
                .distinctBy { it.second }
                .sortedBy { it.first.lowercase() }
        }
    }
    val home = remember {
        @Suppress("DEPRECATION")
        context.packageManager.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0)?.activityInfo?.packageName
    }
    val movable = onYourScreen.filter { it.pkg.isNotEmpty() && !VScreen.isOwnPackage(it.pkg) && it.pkg != home && it.pkg != "com.android.systemui" }
        .distinctBy { it.pkg }
    val shown = apps.filter { query.isBlank() || it.first.contains(query, true) || it.second.contains(query, true) }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        LazyColumn(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            if (movable.isNotEmpty() && query.isBlank()) {
                item { Text("Running on your screen", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(vertical = 8.dp)) }
                items(movable, key = { "t${it.taskId}" }) { t ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(appLabel(context, t.pkg), fontSize = 14.sp, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        TextButton(onClick = { onBringHere(t) }) { Text("Bring here") }
                    }
                }
                item { HorizontalDivider(Modifier.padding(vertical = 8.dp)) }
            }
            item {
                OutlinedTextField(
                    value = query, onValueChange = { query = it }, singleLine = true,
                    placeholder = { Text("Search apps") },
                    modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)
                )
            }
            items(shown, key = { "a${it.second}" }) { (label, pkg) ->
                Text(label, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth().clickable {
                        context.packageManager.getLaunchIntentForPackage(pkg)?.let { onOpen(pkg, it) }
                    }.padding(vertical = 12.dp))
            }
            item { Spacer(Modifier.height(24.dp)) }
        }
    }
}
