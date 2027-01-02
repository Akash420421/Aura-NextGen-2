package com.example.gemini.data.live

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * In-memory ring buffer of timestamped voice diagnostics (state, VAD decisions, speaker scores,
 * tool calls and reconnect events). Never stores raw audio or full transcripts.
 */
object VoiceSessionLog {
    private const val MAX_LINES = 4000
    private val lines = ArrayDeque<String>()
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val lock = Any()

    fun record(tag: String, message: String) {
        val clean = message.replace('\n', ' ').trim()
        if (clean.isEmpty()) return
        val line = synchronized(lock) {
            val ts = fmt.format(Date())
            val entry = "$ts [$tag] $clean"
            lines.addLast(entry)
            while (lines.size > MAX_LINES) lines.removeFirst()
            entry
        }
    }

    fun snapshot(): List<String> = synchronized(lock) { lines.toList() }

    fun clear() = synchronized(lock) { lines.clear() }
}
