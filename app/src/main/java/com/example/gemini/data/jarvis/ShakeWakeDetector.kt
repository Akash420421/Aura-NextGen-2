package com.example.gemini.data.jarvis

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import com.example.gemini.data.live.AuraLiveVoiceManager
import kotlin.math.sqrt

/**
 * Battery-friendly background accelerometer listener that wakes Aura Live Voice
 * on two deliberate firm shakes within 900ms, ignoring normal walking or pocket motion.
 */
object ShakeWakeDetector : SensorEventListener {

    private const val TAG = "ShakeWakeDetector"
    private const val SHAKE_G_THRESHOLD = 2.45f
    private const val MIN_GAP_BETWEEN_SHAKES_MS = 160L
    private const val MAX_WINDOW_TWO_SHAKES_MS = 900L
    private const val COOLDOWN_AFTER_TRIGGER_MS = 3000L

    private var appContext: Context? = null
    private var sensorManager: SensorManager? = null
    private var registered = false

    private var firstShakeAtMs = 0L
    private var lastTriggerAtMs = 0L

    @Synchronized
    fun sync(context: Context) {
        appContext = context.applicationContext
        if (JarvisPreferences.shakeToWake.value) {
            start(context.applicationContext)
        } else {
            stop()
        }
    }

    @Synchronized
    fun start(context: Context) {
        if (registered) return
        val ctx = context.applicationContext
        appContext = ctx
        val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as? SensorManager ?: return
        val accel = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return
        sensorManager = sm
        registered = sm.registerListener(this, accel, SensorManager.SENSOR_DELAY_NORMAL)
        Log.d(TAG, "Background shake-to-wake listener registered=$registered")
    }

    @Synchronized
    fun stop() {
        if (!registered) return
        runCatching { sensorManager?.unregisterListener(this) }
        registered = false
        firstShakeAtMs = 0L
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (event == null || !JarvisPreferences.shakeToWake.value) return
        val gX = event.values[0] / SensorManager.GRAVITY_EARTH
        val gY = event.values[1] / SensorManager.GRAVITY_EARTH
        val gZ = event.values[2] / SensorManager.GRAVITY_EARTH
        val gForce = sqrt(gX * gX + gY * gY + gZ * gZ)
        if (gForce < SHAKE_G_THRESHOLD) return

        val now = System.currentTimeMillis()
        if (now - lastTriggerAtMs < COOLDOWN_AFTER_TRIGGER_MS) return

        val first = firstShakeAtMs
        if (first == 0L || (now - first) > MAX_WINDOW_TWO_SHAKES_MS) {
            firstShakeAtMs = now
            return
        }
        if ((now - first) < MIN_GAP_BETWEEN_SHAKES_MS) {
            return
        }

        // Confirmed firm double-shake!
        firstShakeAtMs = 0L
        lastTriggerAtMs = now
        val ctx = appContext ?: return
        Log.i(TAG, "Confirmed firm double-shake (gForce=${"%.2f".format(gForce)}) -> waking Aura Voice")
        buzzFeedback(ctx)
        if (!AuraLiveVoiceManager.isLive()) {
            AuraLiveVoiceManager.startSession(ctx)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    @Suppress("DEPRECATION")
    private fun buzzFeedback(context: Context) {
        runCatching {
            val v = context.getSystemService(Vibrator::class.java) ?: return
            if (Build.VERSION.SDK_INT >= 26) {
                v.vibrate(VibrationEffect.createOneShot(45, 110))
            } else {
                v.vibrate(45)
            }
        }
    }
}
