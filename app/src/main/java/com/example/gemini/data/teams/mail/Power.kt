package com.example.gemini.data.teams.mail

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager

/**
 * The phone can't spare much now (docs/teams/02-runtime.md § The scheduler): battery saver on, the phone hot (thermal
 * status severe or worse), or the battery under 15 % and not charging. Then one member works at a time, only on what
 * the user asked for, and routines skip.
 */
object Power {
    fun low(context: Context): Boolean {
        val pm = context.getSystemService(PowerManager::class.java) ?: return false
        if (pm.isPowerSaveMode) return true
        if (Build.VERSION.SDK_INT >= 29 && pm.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE) return true
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return false
        val level = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = battery.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
        val plugged = battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
        return level >= 0 && level * 100 / scale < 15 && !plugged
    }
}
