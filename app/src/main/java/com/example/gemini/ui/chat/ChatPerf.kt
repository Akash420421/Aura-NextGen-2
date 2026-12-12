package com.example.gemini.ui.chat

import android.util.Log
import android.view.Choreographer
import com.example.gemini.BuildConfig
import com.example.gemini.domain.model.ChatMessage
import java.io.FilterInputStream
import java.io.InputStream
import java.util.concurrent.atomic.AtomicInteger

/**
 * Debug-only timing of opening a chat and of a chat that streams (log tag `CHAT_PERF`; read with
 * `adb logcat -s CHAT_PERF`). Does nothing in release builds.
 */
object ChatPerf {
    private const val TAG = "CHAT_PERF"
    private const val SUMMARY_NS = 10_000_000_000L
    /** An open that never reaches a frame (an empty chat, an error) stops logging after this. */
    private const val OPEN_MAX_NS = 60_000_000_000L

    @JvmField val on: Boolean = BuildConfig.DEBUG

    private class Open(val id: String, val agent: String, val t0: Long) {
        val seen = HashSet<String>()
    }

    @Volatile private var open: Open? = null

    /** Markdown parses done by the row cache (counted only in debug builds). */
    @JvmField val parses = AtomicInteger()

    // ---- the open

    /** The user opened chat [id] of [agent]. */
    fun tap(id: String, agent: String) {
        if (!on) return
        open = Open(id, agent, System.nanoTime())
        Log.d(TAG, "[$agent $id] +0ms tap")
    }

    /**
     * Stage [stage] of the open in progress, logged once per open. [id]: the chat it belongs to (null: the chat being
     * opened, for code that does not know the id).
     */
    fun mark(stage: String, detail: String = "", id: String? = null) {
        if (!on) return
        val o = current(id) ?: return
        synchronized(o) { if (!o.seen.add(stage)) return }
        log(o, stage, detail)
    }

    /**
     * A network call made while a chat opens (every call is logged: paging makes several). [size]: bytes of a streamed
     * answer, chars of one read as a string (the same for JSON that is mostly ASCII).
     */
    fun net(what: String, size: Long, fetchMs: Long, decodeMs: Long) {
        if (!on) return
        val o = current(null) ?: return
        log(o, "net", "${what.take(90)} size=$size fetch=${fetchMs}ms decode=${decodeMs}ms")
    }

    /**
     * Wraps a backend's `toChatMessages`: times it, logs the open's first emit with messages, and feeds the streaming
     * summary.
     */
    inline fun emit(build: () -> List<ChatMessage>): List<ChatMessage> {
        if (!on) return build()
        val t = System.nanoTime()
        val msgs = build()
        emitted(System.nanoTime() - t, msgs.size)
        return msgs
    }

    fun emitted(ns: Long, count: Int) {
        if (!on) return
        if (count > 0) mark("emit", "msgs=$count convert=${ns / 1_000_000}ms")
        sample(emitNs = ns)
    }

    /** Rows built for chat [convKey] from [messages] (FeedSnapshot.build). */
    fun rows(convKey: String, messages: Int, rows: Int, parsesDone: Int, ns: Long) {
        if (!on) return
        if (messages > 0) mark("rows built", "msgs=$messages rows=$rows parses=$parsesDone build=${ns / 1_000_000}ms", convKey)
        sample(rowsNs = ns, rowParses = parsesDone)
    }

    /** ChatScreen has rows for chat [convKey]: the open ends once the next frame is drawn. */
    fun frame(convKey: String, rows: Int) {
        if (!on) return
        val o = current(convKey) ?: return
        synchronized(o) { if (!o.seen.add("frame")) return }
        Choreographer.getInstance().postFrameCallback {
            if (open !== o) return@postFrameCallback
            log(o, "FIRST FRAME", "rows=$rows heap=${heapMb()}MB")
            open = null
        }
    }

    /** A line of its own (probes, events worth seeing that are not a stage of an open). */
    fun note(text: String) {
        if (on) Log.d(TAG, text)
    }

    /**
     * Debug switches: `key=value` lines in the app's `files/chat_perf_probe` (absent file: all off;
     * never read in release builds).
     */
    fun probe(key: String): String? {
        if (!on) return null
        val f = java.io.File("/data/user/0/${BuildConfig.APPLICATION_ID}/files/chat_perf_probe")
        if (!f.isFile) return null
        return runCatching { f.readLines() }.getOrNull()?.firstNotNullOfOrNull { line ->
            val (k, v) = line.split('=', limit = 2).takeIf { it.size == 2 } ?: return@firstNotNullOfOrNull null
            v.trim().takeIf { k.trim() == key }
        }
    }

    private fun current(id: String?): Open? {
        val o = open ?: return null
        if (id != null && id != o.id) return null
        if (System.nanoTime() - o.t0 > OPEN_MAX_NS) {
            open = null
            return null
        }
        return o
    }

    private fun log(o: Open, stage: String, detail: String) {
        Log.d(TAG, "[${o.agent} ${o.id}] +${(System.nanoTime() - o.t0) / 1_000_000}ms $stage $detail")
    }

    // ---- the streaming summary

    private val lock = Any()
    private var windowStart = 0L
    private var emits = 0
    private var emitNsSum = 0L
    private var builds = 0
    private var buildNsSum = 0L
    private var windowParses = 0

    private fun sample(emitNs: Long = -1, rowsNs: Long = -1, rowParses: Int = 0) {
        val now = System.nanoTime()
        val line: String
        synchronized(lock) {
            if (windowStart == 0L) windowStart = now
            if (emitNs >= 0) { emits++; emitNsSum += emitNs }
            if (rowsNs >= 0) { builds++; buildNsSum += rowsNs; windowParses += rowParses }
            val span = now - windowStart
            if (span < SUMMARY_NS) return
            val secs = span / 1e9
            line = "stream ${"%.0f".format(secs)}s: emits=$emits (${"%.1f".format(emits / secs)}/s, " +
                "avg convert=${avgMs(emitNsSum, emits)}ms) builds=$builds (avg build=${avgMs(buildNsSum, builds)}ms) " +
                "parses=$windowParses (${"%.1f".format(windowParses / secs)}/s) heap=${heapMb()}MB"
            windowStart = now
            emits = 0; emitNsSum = 0; builds = 0; buildNsSum = 0; windowParses = 0
        }
        Log.d(TAG, line)
    }

    private fun avgMs(sumNs: Long, n: Int) = if (n == 0) "-" else "%.1f".format(sumNs / n / 1e6)

    private fun heapMb(): Long = Runtime.getRuntime().let { (it.totalMemory() - it.freeMemory()) / (1024 * 1024) }

    // ---- bytes of a streamed answer

    /** [raw] counting the bytes read from it (only made in debug builds). */
    class Counting(raw: InputStream) : FilterInputStream(raw) {
        var bytes = 0L
            private set

        override fun read(): Int = super.read().also { if (it >= 0) bytes++ }
        override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) bytes += it }
    }
}
