package com.example.gemini.data.teams.timers

import java.util.Calendar
import java.util.Locale

/**
 * When a routine runs (docs/teams/04-tasks.md § Recurring). Pure: no Android, unit-tested. Specs are short strings:
 * "daily 09:00", "weekdays 09:00", "weekly mon,thu 09:00", "every 3h", "once 2026-12-06 09:00".
 */
object RoutineSchedule {

    sealed interface Spec
    data class Daily(val minute: Int) : Spec
    data class Weekdays(val minute: Int) : Spec
    /** [days]: Calendar.MONDAY … Calendar.SUNDAY. */
    data class Weekly(val days: Set<Int>, val minute: Int) : Spec
    data class EveryHours(val hours: Int) : Spec
    data class Once(val at: Long) : Spec

    val DAY_KEYS = listOf("mon" to Calendar.MONDAY, "tue" to Calendar.TUESDAY, "wed" to Calendar.WEDNESDAY, "thu" to Calendar.THURSDAY,
        "fri" to Calendar.FRIDAY, "sat" to Calendar.SATURDAY, "sun" to Calendar.SUNDAY)

    fun parse(spec: String): Spec? {
        val p = spec.trim().lowercase().split(Regex("\\s+"))
        return when (p.firstOrNull()) {
            "daily" -> p.getOrNull(1)?.let { minuteOf(it) }?.let { Daily(it) }
            "weekdays" -> p.getOrNull(1)?.let { minuteOf(it) }?.let { Weekdays(it) }
            "weekly" -> {
                val days = p.getOrNull(1)?.split(',')?.mapNotNull { d -> DAY_KEYS.firstOrNull { it.first == d }?.second }?.toSet().orEmpty()
                val m = p.getOrNull(2)?.let { minuteOf(it) }
                if (days.isEmpty() || m == null) null else Weekly(days, m)
            }
            "every" -> p.getOrNull(1)?.removeSuffix("h")?.toIntOrNull()?.takeIf { it in 1..24 }?.let { EveryHours(it) }
            "once" -> {
                val d = p.getOrNull(1)?.split('-')?.mapNotNull { it.toIntOrNull() }
                val m = p.getOrNull(2)?.let { minuteOf(it) }
                if (d == null || d.size != 3 || m == null) null
                else Calendar.getInstance().apply { clear(); set(d[0], d[1] - 1, d[2], m / 60, m % 60) }.timeInMillis.let { Once(it) }
            }
            else -> null
        }
    }

    fun format(s: Spec): String = when (s) {
        is Daily -> "daily ${hhmm(s.minute)}"
        is Weekdays -> "weekdays ${hhmm(s.minute)}"
        is Weekly -> "weekly ${DAY_KEYS.filter { it.second in s.days }.joinToString(",") { it.first }} ${hhmm(s.minute)}"
        is EveryHours -> "every ${s.hours}h"
        is Once -> Calendar.getInstance().apply { timeInMillis = s.at }.let {
            "once %04d-%02d-%02d %s".format(Locale.US, it.get(Calendar.YEAR), it.get(Calendar.MONTH) + 1, it.get(Calendar.DAY_OF_MONTH),
                hhmm(it.get(Calendar.HOUR_OF_DAY) * 60 + it.get(Calendar.MINUTE)))
        }
    }

    /** The first run strictly after [after] (null: a one-time routine whose time has passed). */
    fun next(s: Spec, after: Long): Long? {
        when (s) {
            is Once -> return s.at.takeIf { it > after }
            is EveryHours -> return after + s.hours * 3_600_000L
            else -> Unit
        }
        val minute = when (s) { is Daily -> s.minute; is Weekdays -> s.minute; is Weekly -> s.minute; else -> 0 }
        val cal = Calendar.getInstance().apply {
            timeInMillis = after
            set(Calendar.HOUR_OF_DAY, minute / 60); set(Calendar.MINUTE, minute % 60); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }
        repeat(9) {
            if (cal.timeInMillis > after && fits(s, cal.get(Calendar.DAY_OF_WEEK))) return cal.timeInMillis
            cal.add(Calendar.DAY_OF_MONTH, 1)
        }
        return null
    }

    private fun fits(s: Spec, dow: Int) = when (s) {
        is Weekdays -> dow != Calendar.SATURDAY && dow != Calendar.SUNDAY
        is Weekly -> dow in s.days
        else -> true
    }

    /** In plain English (for members: briefs and tool replies; the app's screens word it themselves). */
    fun describe(s: Spec): String = when (s) {
        is Daily -> "every day at ${hhmm(s.minute)}"
        is Weekdays -> "every weekday at ${hhmm(s.minute)}"
        is Weekly -> "every ${DAY_KEYS.filter { it.second in s.days }.joinToString(", ") { it.first.replaceFirstChar { c -> c.uppercase() } }} at ${hhmm(s.minute)}"
        is EveryHours -> if (s.hours == 1) "every hour" else "every ${s.hours} hours"
        is Once -> "once, ${format(s).removePrefix("once ")}"
    }

    // ------------------------------------------------------------------ a member's words ("every weekday 9:00")

    /** Words for each day (plural "s" is stripped before matching). */
    private val DAY_WORDS = mapOf("mon" to listOf("mon", "monday"), "tue" to listOf("tue", "tues", "tuesday"),
        "wed" to listOf("wed", "wedne", "wednesday"), "thu" to listOf("thu", "thur", "thurs", "thursday"), "fri" to listOf("fri", "friday"),
        "sat" to listOf("sat", "saturday"), "sun" to listOf("sun", "sunday"))

    private val timeRe = Regex("(?:at\\s+)?(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm)?\\b")
    private val inRe = Regex("^in\\s+(\\d+)\\s*(m|min|mins|minutes?|h|hrs?|hours?)$")
    private val everyHoursRe = Regex("^every\\s+(\\d+)?\\s*(h|hrs?|hours?)$")

    /** A spec from words like "every weekday 9:00", "every monday and thursday at 9am", "every 3 hours", "tomorrow 9:00", "in 2h". */
    fun fromWords(words: String, now: Long = System.currentTimeMillis()): String? {
        val w = words.trim().lowercase().replace(Regex("\\s+"), " ").removeSuffix(".")
        if (w.isEmpty()) return null
        parse(w)?.let { return format(it) }
        inRe.find(w)?.let { m ->
            val n = m.groupValues[1].toLong()
            val ms = if (m.groupValues[2].startsWith("m")) n * 60_000L else n * 3_600_000L
            return format(Once(roundMinute(now + ms)))
        }
        everyHoursRe.find(w)?.let { m -> return (m.groupValues[1].toIntOrNull() ?: 1).takeIf { it in 1..24 }?.let { format(EveryHours(it)) } }
        if (w == "every hour" || w == "hourly") return format(EveryHours(1))
        val minute = timeRe.findAll(w).lastOrNull()?.let { m ->
            var h = m.groupValues[1].toInt()
            val min = m.groupValues[2].toIntOrNull() ?: 0
            when (m.groupValues[3]) { "pm" -> if (h < 12) h += 12; "am" -> if (h == 12) h = 0 }
            if (h in 0..23 && min in 0..59) h * 60 + min else null
        } ?: return null
        val tokens = w.split(Regex("[^a-z]+")).filter { it.isNotEmpty() }.map { it.removeSuffix("s") }.toSet()
        val days = DAY_KEYS.filter { (k, _) -> DAY_WORDS.getValue(k).any { it in tokens } }.map { it.second }.toSet()
        val every = w.startsWith("every") || w.startsWith("daily") || w.startsWith("each")
        return when {
            every && (w.contains("weekday") || w.contains("workday")) -> format(Weekdays(minute))
            every && days.isNotEmpty() -> format(Weekly(days, minute))
            every || w.startsWith("daily") -> format(Daily(minute))
            w.startsWith("tomorrow") -> format(Once(dayAt(now, 1, minute)))
            days.size == 1 -> {
                // "friday 9:00": the next such day
                val cal = Calendar.getInstance().apply { timeInMillis = now }
                var add = 0
                while (add < 8 && (cal.get(Calendar.DAY_OF_WEEK) != days.first() || dayAt(now, add, minute) <= now)) { cal.add(Calendar.DAY_OF_MONTH, 1); add++ }
                format(Once(dayAt(now, add, minute)))
            }
            // "at 17:00" / "today 17:00": today, or tomorrow when it has passed
            else -> format(Once(dayAt(now, 0, minute).let { if (it <= now) dayAt(now, 1, minute) else it }))
        }
    }

    private fun dayAt(now: Long, addDays: Int, minute: Int) = Calendar.getInstance().apply {
        timeInMillis = now; add(Calendar.DAY_OF_MONTH, addDays)
        set(Calendar.HOUR_OF_DAY, minute / 60); set(Calendar.MINUTE, minute % 60); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    private fun roundMinute(t: Long) = (t + 59_999L) / 60_000L * 60_000L

    fun minuteOf(hhmm: String): Int? {
        val p = hhmm.trim().split(':')
        val h = p.getOrNull(0)?.toIntOrNull() ?: return null
        val m = p.getOrNull(1)?.toIntOrNull() ?: 0
        return if (h in 0..23 && m in 0..59) h * 60 + m else null
    }

    fun hhmm(minute: Int) = "%02d:%02d".format(Locale.US, minute / 60, minute % 60)
}
