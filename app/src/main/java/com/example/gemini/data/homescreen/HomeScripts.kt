package com.example.gemini.data.homescreen

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.system.Os
import android.system.OsConstants
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.lifecycleScope
import com.example.gemini.R
import com.example.gemini.data.local.LocalEnvironmentManager
import com.example.gemini.data.local.LocalTerminalManager
import com.example.gemini.data.preferences.AuthPreferences
import com.example.gemini.data.run.RunManager
import com.example.gemini.data.run.RunStatus
import com.example.gemini.ui.chat.ChatViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Scripts on the home screen, the way Termux:Widget does it: every file in `~/.shortcuts` (and its folders, 5 deep)
 * runs in a new terminal tab, files in a folder named `tasks` run in the background (as a Run, with a notification when
 * they end), `~/.shortcuts/icons/<name>.png` is the icon of `<name>`'s home-screen shortcut, and hidden files are left
 * out. A script runs with the interpreter its first line names (`#!/usr/bin/env python3` → python3), else bash.
 *
 * Where `~` is: Aura AI's own home (files/home).
 *
 * What may run: a file whose path is in `~/.shortcuts` (a symlink there may point anywhere in the home, so scripts kept
 * in `~/scripts` work without copies) and whose real file is in the app's own storage: Aura AI's home or its programs
 * (files/usr). Shared storage is refused everywhere: any app with the storage permission could change a script there and
 * have Aura AI run it. Links come signed ([HomeLinks]), so no other app can ask for a script at all.
 */
object HomeScripts {
    /**
     * One script of ~/.shortcuts. [path] is where it is in ~/.shortcuts; [link]: a symlink there (to a script elsewhere),
     * which Settings can remove without touching the script.
     * [modified] (ms) and [size] are the real file's, for sorting in Settings (0: not known).
     */
    data class Script(
        val path: String,
        val background: Boolean,
        val label: String,
        val link: Boolean = false,
        val modified: Long = 0L,
        val size: Long = 0L
    ) {
        val name: String get() = path.substringAfterLast('/')
    }

    /** What ~/.shortcuts holds. */
    data class Listing(
        val scripts: List<Script>,
        val hasFolder: Boolean,
        val home: String?,
        val error: String? = null
    ) {
        val read: Boolean get() = home != null || error != null
    }

    /** A folder's entries in the "add a script" picker. */
    data class Entry(val name: String, val dir: Boolean)
    data class Browse(val dir: String, val entries: List<Entry>, val error: String? = null)

    private const val CHANNEL = "home_scripts"
    private const val MAX_DEPTH = 5
    /** A symlink to a big folder (the home itself) in ~/.shortcuts must not make every widget redraw walk all of it. */
    private const val MAX_SCRIPTS = 500
    private const val MAX_VISITED = 5000
    private const val ICON_MAX_BYTES = 1024 * 1024
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val _changes = MutableStateFlow(0)
    /** Bumped when the list may have changed (the Scripts widget reads the folder again). */
    val changes: StateFlow<Int> = _changes.asStateFlow()

    fun touch() {
        _changes.value++
    }

    // ------------------------------------------------------------------ where

    /** Aura AI's own ~/.shortcuts. */
    fun dir(context: Context): File = File(LocalEnvironmentManager.getHomeDir(context), ".shortcuts")

    fun whereLabel(@Suppress("UNUSED_PARAMETER") context: Context): String = "~/.shortcuts"

    // ------------------------------------------------------------------ the list

    /** The scripts now in Aura AI's home. */
    fun listing(context: Context): Listing = termuxListing(context)

    fun list(context: Context): List<Script> = listing(context).scripts

    /** Notifies listeners/widgets to refresh the script listing. */
    suspend fun refresh(context: Context): Listing {
        touch()
        return listing(context.applicationContext)
    }

    private fun termuxListing(context: Context): Listing {
        val home = LocalEnvironmentManager.getHomeDir(context)
        val root = File(home, ".shortcuts")
        if (!root.isDirectory) return Listing(emptyList(), hasFolder = false, home = home.absolutePath)
        val found = mutableListOf<String>()
        var visited = 0
        fun walk(d: File, depth: Int) {
            if (depth > MAX_DEPTH) return
            for (f in d.listFiles().orEmpty()) {
                if (++visited > MAX_VISITED || found.size >= MAX_SCRIPTS) return
                if (f.name.startsWith(".")) continue
                if (depth == 0 && f.name == "icons") continue
                when {
                    f.isDirectory -> walk(f, depth + 1)
                    // broken links are neither; files outside the allowed places are left out, as they can't run
                    f.isFile && allowedReal(context, f) != null -> found += f.absolutePath
                }
            }
        }
        runCatching { walk(root, 0) }
        val prefix = root.absolutePath + "/"
        val scripts = found.sortedWith { a, b -> compareRel(a.removePrefix(prefix), b.removePrefix(prefix)) }
            .map { p -> File(p).let { f -> toScript(prefix, p, link = isLink(p), modified = f.lastModified(), size = f.length()) } }
        return Listing(scripts, hasFolder = true, home = home.absolutePath)
    }

    private fun toScript(prefix: String, path: String, link: Boolean, modified: Long = 0L, size: Long = 0L): Script {
        val parts = path.removePrefix(prefix).split('/')
        val name = parts.last()
        val parent = parts.getOrNull(parts.size - 2)
        // like Termux:Widget: a script in a folder named tasks runs in the background; "folder/name" below the top
        val label = if (parent == null || (parts.size == 2 && parent == "tasks")) name else "$parent/$name"
        return Script(path, background = parent == "tasks", label = label, link = link, modified = modified, size = size)
    }

    /** Files before folders at each level, then natural order (2 before 10), as in Termux:Widget. */
    private fun compareRel(a: String, b: String): Int {
        val x = a.split('/')
        val y = b.split('/')
        var i = 0
        while (i < x.size && i < y.size) {
            val xFile = i == x.size - 1
            val yFile = i == y.size - 1
            if (xFile != yFile) return if (xFile) -1 else 1
            val c = natural(x[i], y[i])
            if (c != 0) return c
            i++
        }
        return x.size - y.size
    }

    private fun natural(a: String, b: String): Int {
        var i = 0
        var j = 0
        while (i < a.length && j < b.length) {
            if (a[i].isDigit() && b[j].isDigit()) {
                var ei = i
                while (ei < a.length && a[ei].isDigit()) ei++
                var ej = j
                while (ej < b.length && b[ej].isDigit()) ej++
                val na = a.substring(i, ei).trimStart('0')
                val nb = b.substring(j, ej).trimStart('0')
                if (na.length != nb.length) return na.length - nb.length
                val c = na.compareTo(nb)
                if (c != 0) return c
                i = ei
                j = ej
            } else {
                val c = a[i].lowercaseChar().compareTo(b[j].lowercaseChar())
                if (c != 0) return c
                i++
                j++
            }
        }
        val rest = (a.length - i) - (b.length - j)
        return if (rest != 0) rest else a.compareTo(b)
    }

    private fun isLink(path: String): Boolean = runCatching { OsConstants.S_ISLNK(Os.lstat(path).st_mode) }.getOrDefault(false)

    // ------------------------------------------------------------------ what may run (Aura AI's home)

    /** The places a script's real file may be in: Aura AI's home and its programs (only the app can write there). */
    private fun allowedRoots(context: Context): List<String> =
        listOf(LocalEnvironmentManager.getHomeDir(context), LocalEnvironmentManager.getPrefixDir(context))
            .map { runCatching { it.canonicalPath }.getOrDefault(it.absolutePath) + File.separator }

    /** The real file of [file] (symlinks followed) when it may run, else null. */
    private fun allowedReal(context: Context, file: File): File? {
        val real = runCatching { file.canonicalFile }.getOrNull() ?: return null
        if (!real.isFile) return null
        return real.takeIf { r -> allowedRoots(context).any { r.path.startsWith(it) } }
    }

    /** [path] is a plain path inside ~/.shortcuts (no "." or ".." on the way). */
    private fun inShortcuts(root: String, path: String): Boolean =
        path.startsWith("$root/") && path.split('/').none { it == "." || it == ".." }

    /** The real file to run for a link of Aura AI's own ~/.shortcuts, or null after telling why not. */
    private fun termuxReal(context: Context, path: String): File? {
        val file = File(path)
        if (!inShortcuts(dir(context).absolutePath, path)) {
            toast(context, "Only scripts in ~/.shortcuts can run from the home screen")
            return null
        }
        if (!file.exists()) {
            toast(context, "${file.name} is gone (renamed or deleted?)")
            return null
        }
        return allowedReal(context, file) ?: run {
            toast(context, "${file.name} isn't run: its real file must be in Aura AI's home (or its programs), not on shared storage that other apps can change")
            null
        }
    }

    /** The command for a script of Aura AI's home: a program as it is, else the interpreter of its first line, else bash. */
    fun command(real: File): String {
        val head = runCatching {
            real.inputStream().use { s ->
                val b = ByteArray(256)
                val n = s.read(b)
                if (n <= 0) ByteArray(0) else b.copyOf(n)
            }
        }.getOrDefault(ByteArray(0))
        if (head.size >= 4 && head[0] == 0x7F.toByte() && head[1] == 'E'.code.toByte() && head[2] == 'L'.code.toByte() && head[3] == 'F'.code.toByte()) {
            return quote(real.absolutePath)
        }
        val first = String(head, Charsets.UTF_8).substringBefore('\n').trimEnd('\r')
        val interp = if (first.startsWith("#!")) {
            val parts = first.removePrefix("#!").trim().split(Regex("\\s+")).filter { it.isNotBlank() }
            val exe = parts.firstOrNull()?.substringAfterLast('/').orEmpty()
            // "#!/usr/bin/env python3" → python3; "#!/bin/bash -e" → bash -e (Android has no /usr/bin/env)
            val chosen = if (exe == "env") parts.drop(1).filterNot { it.startsWith("-") } else listOf(exe) + parts.drop(1)
            chosen.joinToString(" ").ifBlank { "bash" }
        } else "bash"
        return "$interp ${quote(real.absolutePath)}"
    }

    private fun quote(s: String) = "'" + s.replace("'", "'\\''") + "'"

    // ------------------------------------------------------------------ running

    private fun remoteTerminal(): Boolean = AuthPreferences.remoteShell

    /** A new terminal tab running the script; the terminal page comes up. */
    fun runInTerminal(activity: ComponentActivity, vm: ChatViewModel, target: HomeLinks.Target.Script) {
        val name = target.path.substringAfterLast('/')
        activity.lifecycleScope.launch {
            if (remoteTerminal() || vm.useSshTerminal.first()) {
                toast(activity, "Scripts run in this phone's terminal: set the terminal to Local (Settings → Terminal)")
                return@launch
            }
            if (!LocalEnvironmentManager.isInstalled(activity)) {
                toast(activity, "Set up the terminal first (open Terminal in Aura AI)")
                return@launch
            }
            val real = termuxReal(activity, target.path) ?: return@launch
            val workDir = LocalEnvironmentManager.getHomeDir(activity).absolutePath
            val command = command(real)
            if (!vm.isLocalToolsEnabled.first()) vm.setLocalToolsEnabled(true)
            // the terminal's own tabs first, so the new one is not replaced while they are restored
            LocalTerminalManager.getOrCreateOrRestoreSessions(activity)
            LocalTerminalManager.createNewSession(
                activity.applicationContext,
                workingDir = workDir,
                initialCommand = command,
                sessionTitle = name.substringBeforeLast('.').ifBlank { name }
            )
            vm.requestViewMode("TERMINAL")
        }
    }

    /** How a background script is doing, for a Device controls button ([runInBackground]'s onState). */
    sealed interface RunState {
        data object Started : RunState
        data class Ended(val status: RunStatus, val exit: Int?) : RunState
        /** It did not start (a toast said why). */
        data object Refused : RunState
    }

    /** Runs the script without a terminal (on the Run page) and says when it is done. Main thread. */
    fun runInBackground(context: Context, target: HomeLinks.Target.Script, onState: ((RunState) -> Unit)? = null) {
        val app = context.applicationContext
        val name = target.path.substringAfterLast('/')
        fun refused() {
            onState?.invoke(RunState.Refused)
        }
        if (remoteTerminal()) {
            toast(app, "Scripts run on this phone: turn server mode off to run them")
            refused()
            return
        }
        if (!LocalEnvironmentManager.isInstalled(app)) {
            toast(app, "Set up the terminal first (open Terminal in Aura AI)")
            refused()
            return
        }
        scope.launch {
            val real = termuxReal(app, target.path)
            if (real == null) {
                refused()
                return@launch
            }
            val folder = LocalEnvironmentManager.getHomeDir(app).absolutePath
            val command = command(real)
            // the app's service keeps the process (and the script) alive in the background
            runCatching { com.example.gemini.data.service.TermuxService.start(app) }
            val run = runCatching {
                RunManager.start(app, name = name, command = command, folder = folder, origin = "home")
            }.getOrElse {
                toast(app, "Could not start $name: ${it.message}")
                refused()
                return@launch
            }
            toast(app, "Running $name…")
            onState?.invoke(RunState.Started)
            val end = RunManager.runs.map { list -> list.firstOrNull { it.id == run.id } }
                .first { it == null || it.status != RunStatus.RUNNING }
            if (end == null) {
                onState?.invoke(RunState.Ended(RunStatus.STOPPED, null))
                return@launch
            }
            onState?.invoke(RunState.Ended(end.status, end.exitCode))
            notifyDone(app, end.id, name, end.status, end.exitCode)
        }
    }

    // ------------------------------------------------------------------ managing ~/.shortcuts

    /** Makes ~/.shortcuts with its tasks and icons folders. */
    suspend fun ensureFolders(context: Context): Boolean {
        val app = context.applicationContext
        val ok = withContext(Dispatchers.IO) {
            runCatching {
                File(dir(app), "tasks").mkdirs()
                File(dir(app), "icons").mkdirs()
                dir(app).isDirectory
            }.getOrDefault(false)
        }
        refresh(app)
        return ok
    }

    /** The folders and files of [path] for the picker ([path] null: the home). */
    suspend fun browse(context: Context, path: String?): Browse = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val d = File(path ?: LocalEnvironmentManager.getHomeDir(app).absolutePath)
        val entries = d.listFiles().orEmpty().mapNotNull { f ->
            when {
                f.isDirectory -> Entry(f.name, true)
                f.isFile -> Entry(f.name, false)
                else -> null
            }
        }
        Browse(d.absolutePath, sortEntries(entries))
    }

    private fun sortEntries(list: List<Entry>) = list.sortedWith { a, b -> if (a.dir != b.dir) (if (a.dir) -1 else 1) else natural(a.name, b.name) }

    /** The home the picker starts in (and may not leave). */
    fun pickerHome(context: Context): String? =
        LocalEnvironmentManager.getHomeDir(context).absolutePath

    /** A name for a link in ~/.shortcuts: no "/", not hidden, not ".". */
    fun isGoodName(name: String): Boolean =
        name.isNotBlank() && name.length <= 100 && !name.startsWith(".") && name.none { it == '/' || it.code < 32 }

    /**
     * A symlink in ~/.shortcuts (or ~/.shortcuts/tasks when [background]) named [name] to the script [target] of the
     * home. Null when it was added, else why not.
     */
    suspend fun addLink(context: Context, target: String, name: String, background: Boolean): String? {
        val app = context.applicationContext
        if (!isGoodName(name)) return "Use a name without / that doesn't start with a dot"
        val result = withContext(Dispatchers.IO) {
            val t = File(target)
            if (allowedReal(app, t) == null) return@withContext "That file can't run from the home screen: it is on shared storage (other apps can change it) or outside your home. Copy it into your home first."
            val parent = if (background) File(dir(app), "tasks") else dir(app)
            val link = File(parent, name)
            if (link.exists() || isLink(link.absolutePath)) return@withContext "There is already a $name in ~/.shortcuts"
            runCatching {
                parent.mkdirs()
                Os.symlink(t.absolutePath, link.absolutePath)
                null
            }.getOrElse { it.message ?: it.toString() }
        }
        refresh(app)
        return result
    }

    /** Removes [script]'s symlink from ~/.shortcuts (the script it points to stays). */
    suspend fun removeLink(context: Context, script: Script): Boolean {
        if (!script.link) return false
        val app = context.applicationContext
        val ok = withContext(Dispatchers.IO) {
            inShortcuts(dir(app).absolutePath, script.path) && isLink(script.path) && File(script.path).delete()
        }
        refresh(app)
        return ok
    }

    /**
     * The custom icon of [script]'s shortcut: ~/.shortcuts/icons/<name>.png, as in Termux:Widget (null: none, or not a
     * picture).
     */
    suspend fun icon(context: Context, script: Script): Bitmap? = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val bytes: ByteArray? = runCatching {
            val f = File(File(dir(app), "icons"), script.name + ".png")
            val real = runCatching { f.canonicalFile }.getOrNull()
            val home = LocalEnvironmentManager.getHomeDir(app).canonicalPath + File.separator
            if (real == null || !real.isFile || !real.path.startsWith(home) || real.length() > ICON_MAX_BYTES) null
            else real.readBytes()
        }.getOrNull()
        bytes ?: return@withContext null
        // the size first: a small file can still hold a picture of 20000×20000 (1.6 GB once decoded)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@withContext null
        var sample = 1
        while (bounds.outWidth / sample > 384 || bounds.outHeight / sample > 384) sample *= 2
        val bmp = runCatching {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
        }.getOrNull() ?: return@withContext null
        val max = 192
        if (bmp.width <= max && bmp.height <= max) bmp
        else {
            val s = max.toFloat() / maxOf(bmp.width, bmp.height)
            Bitmap.createScaledBitmap(bmp, (bmp.width * s).toInt().coerceAtLeast(1), (bmp.height * s).toInt().coerceAtLeast(1), true)
        }
    }

    // ------------------------------------------------------------------ the end of a background script

    private fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL) == null) {
                nm.createNotificationChannel(NotificationChannel(CHANNEL, "Home screen scripts", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = "When a script started from the home screen (~/.shortcuts/tasks) ends"
                })
            }
        }
    }

    /**
     * A Device controls button asked for a terminal tab but Android didn't let the app come to the front by itself: a
     * notification opens it (its intent stays with Android, like a widget's).
     */
    fun notifyTapToOpen(context: Context, name: String, target: HomeLinks.Target.Script) {
        runCatching {
            ensureChannel(context)
            val code = ("open:" + target.path).hashCode()
            val open = PendingIntent.getActivity(
                context, code, HomeLinks.intent(context, target),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val n = NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_home_terminal)
                .setContentTitle("Open $name in the terminal")
                .setContentText("Android didn't let Aura AI open by itself: tap to run it in a terminal tab")
                .setContentIntent(open)
                .setAutoCancel(true)
                .setTimeoutAfter(5 * 60_000L)
                .build()
            NotificationManagerCompat.from(context).notify(code, n)
        }
    }

    private fun notifyDone(context: Context, runId: String, name: String, status: RunStatus, exit: Int?) {
        runCatching {
            ensureChannel(context)
            val ok = status == RunStatus.SUCCEEDED
            val title = when (status) {
                RunStatus.SUCCEEDED -> "✓ $name finished"
                RunStatus.STOPPED -> "$name was stopped"
                else -> "✗ $name failed" + (exit?.let { " (exit $it)" } ?: "")
            }
            val tail = runCatching { RunManager.recentOutput(runId, 4) }.getOrDefault("").trim()
            val open = PendingIntent.getActivity(
                context, runId.hashCode(), HomeLinks.intent(context, HomeLinks.Target.RunEntry(runId)),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val n = NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(if (ok) R.drawable.ic_home_check else R.drawable.ic_home_task)
                .setContentTitle(title)
                .setContentText(tail.lineSequence().lastOrNull { it.isNotBlank() } ?: "Tap to see the output")
                .setStyle(NotificationCompat.BigTextStyle().bigText(tail.ifBlank { "Tap to see the output" }))
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
            NotificationManagerCompat.from(context).notify(runId.hashCode(), n)
        }
    }

    private fun toast(context: Context, msg: String) {
        val app = context.applicationContext
        // background callers (the widget's tap, a finished check) are not always on the main thread
        android.os.Handler(android.os.Looper.getMainLooper()).post { Toast.makeText(app, msg, Toast.LENGTH_LONG).show() }
    }
}
