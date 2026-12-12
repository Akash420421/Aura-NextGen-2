package com.example.gemini.data.teams.timers

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.example.gemini.data.teams.TeamCore
import kotlinx.coroutines.launch

/**
 * Wakes the routine clock at the next routine's time while AntiGem is running in the background (screen off, Doze), so
 * a 09:00 routine runs at 09:00 and not at the next maintenance window. It never starts Teams: when AntiGem was closed,
 * the receiver does nothing and the run counts as missed (docs/teams/04-tasks.md § Recurring).
 */
object RoutineAlarm {
    private const val REQUEST = 7811

    fun schedule(context: Context) {
        val app = context.applicationContext
        val am = app.getSystemService(AlarmManager::class.java) ?: return
        val pi = PendingIntent.getBroadcast(app, REQUEST, Intent(app, RoutineAlarmReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val next = if (!TeamCore.attached || !TeamCore.company.value.routinesOn) null
            else TeamCore.db.routines().filter { !it.paused && it.nextRunAt > 0 }.minOfOrNull { it.nextRunAt }
        if (next == null) { am.cancel(pi); return }
        val exact = android.os.Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()
        runCatching {
            if (exact) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, pi) else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, pi)
        }
    }
}

class RoutineAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        // AntiGem was not running: nothing starts by itself (the run is skipped as missed when it runs again)
        if (!TeamCore.attached) return
        val done = goAsync()
        TeamCore.scope.launch {
            try {
                Routines.tick(com.example.gemini.data.teams.mail.Scheduler.startedAt)
                RoutineAlarm.schedule(context)
            } finally {
                done.finish()
            }
        }
    }
}
