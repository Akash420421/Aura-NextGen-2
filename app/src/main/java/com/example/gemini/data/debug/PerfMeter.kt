package com.example.gemini.data.debug

import android.system.Os
import android.system.OsConstants
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

/** One process of the app's Linux user: the app itself, or something it started (the bridge, an agent, a tool). */
class PerfProcess(
    val pid: Int,
    val name: String,
    val command: String,
    /** Share of the whole phone's CPU over the last second, 0–100. */
    val cpu: Float,
    val rssBytes: Long,
    val isApp: Boolean,
)

class PerfSample(
    /** The app's own process, the others (bridge, agents, tools), both: share of the whole phone's CPU, 0–100. */
    val cpuApp: Float = 0f,
    val cpuOthers: Float = 0f,
    val cores: Int = 1,
    /** Busiest first. */
    val processes: List<PerfProcess> = emptyList(),
)

/**
 * Developer options → CPU & processes. Off (the default, and after every restart) it is nothing: no thread, no timer.
 * On: once a second /proc is read for the CPU time and memory of every process of the app's Linux user (Android shows
 * an app only its own processes): the app and what it started (the bridge, agents, tools). The Ubuntu chroot's
 * processes run as root, so they aren't in it.
 */
object PerfMeter {
    /** The switch (not saved: off after a restart). */
    var enabled by mutableStateOf(false)
        private set

    private val _sample = MutableStateFlow(PerfSample())
    val sample: StateFlow<PerfSample> = _sample.asStateFlow()

    private var scope: CoroutineScope? = null
    private var cpuJob: Job? = null

    fun switchTo(on: Boolean) {
        if (on == enabled) return
        enabled = on
        if (on) startCpu() else stopAll()
    }

    // ---------------------------------------------------------------- CPU

    private class Prev(val start: Long, val ticks: Long)

    private fun startCpu() {
        val s = CoroutineScope(Dispatchers.IO + SupervisorJob()).also { scope = it }
        cpuJob = s.launch {
            val clk = runCatching { Os.sysconf(OsConstants._SC_CLK_TCK) }.getOrDefault(100L).coerceAtLeast(1L)
            val cores = runCatching { Os.sysconf(OsConstants._SC_NPROCESSORS_CONF).toInt() }.getOrDefault(0)
                .takeIf { it > 0 } ?: Runtime.getRuntime().availableProcessors()
            val page = runCatching { Os.sysconf(OsConstants._SC_PAGESIZE) }.getOrDefault(4096L)
            val myPid = android.os.Process.myPid()
            val myUid = android.os.Process.myUid()
            val prev = HashMap<Int, Prev>()
            // a process' command line, read once per process (pid + start time)
            val commands = HashMap<Long, String>()
            var lastNs = System.nanoTime()
            while (isActive) {
                delay(1000)
                val now = System.nanoTime()
                val seconds = ((now - lastNs) / 1e9).coerceAtLeast(0.2)
                lastNs = now
                val seen = HashSet<Int>()
                val list = ArrayList<PerfProcess>()
                var app = 0f
                var others = 0f
                File("/proc").list()?.forEach { name ->
                    val pid = name.toIntOrNull() ?: return@forEach
                    // only the app's own user (Android hides other apps' processes anyway)
                    if (runCatching { Os.stat("/proc/$pid").st_uid }.getOrNull() != myUid) return@forEach
                    val stat = runCatching { File("/proc/$pid/stat").readText() }.getOrNull() ?: return@forEach
                    val open = stat.indexOf('(')
                    val close = stat.lastIndexOf(')')
                    if (open < 0 || close < open) return@forEach
                    val comm = stat.substring(open + 1, close)
                    // after ")": state ppid pgrp session tty tpgid flags minflt cminflt majflt cmajflt utime stime … starttime(19) vsize rss(21)
                    val f = stat.substring(close + 2).split(' ')
                    val ticks = (f.getOrNull(11)?.toLongOrNull() ?: 0L) + (f.getOrNull(12)?.toLongOrNull() ?: 0L)
                    val start = f.getOrNull(19)?.toLongOrNull() ?: 0L
                    val rss = (f.getOrNull(21)?.toLongOrNull() ?: 0L) * page
                    seen += pid
                    val before = prev[pid]?.takeIf { it.start == start }
                    prev[pid] = Prev(start, ticks)
                    val delta = if (before == null) 0L else (ticks - before.ticks).coerceAtLeast(0L)
                    val cpu = (delta.toFloat() / clk / seconds.toFloat() / cores * 100f).coerceIn(0f, 100f)
                    val key = pid.toLong() shl 32 xor start
                    val command = commands.getOrPut(key) {
                        runCatching {
                            File("/proc/$pid/cmdline").readBytes().let { b ->
                                String(b, Charsets.UTF_8).trimEnd('\u0000').replace('\u0000', ' ')
                            }
                        }.getOrNull()?.takeIf { it.isNotBlank() }?.take(400) ?: comm
                    }
                    val isApp = pid == myPid
                    if (isApp) app += cpu else others += cpu
                    list += PerfProcess(pid, comm, command, cpu, rss, isApp)
                }
                prev.keys.retainAll(seen)
                commands.keys.retainAll { k -> (k ushr 32).toInt() in seen }
                _sample.value = PerfSample(
                    cpuApp = app, cpuOthers = others, cores = cores,
                    processes = list.sortedWith(compareByDescending<PerfProcess> { it.cpu }.thenByDescending { it.rssBytes })
                )
            }
        }
    }

    private fun stopAll() {
        cpuJob?.cancel()
        cpuJob = null
        scope?.cancel()
        scope = null
        _sample.value = PerfSample()
    }
}
