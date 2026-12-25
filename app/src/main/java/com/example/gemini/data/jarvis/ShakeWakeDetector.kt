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
 * on two deliberate firm opposite-direction shakes (Vivo flashlight-style chop)
 * within 700ms, ignoring walking, jogging, running, or pocket bumps.
 */
object ShakeWakeDetector : SensorEventListener {

    private const val TAG = "ShakeWakeDetector"
    // Linear acceleration (gravity removed) peak in m/s² (~2.8g linear jerk required per flick)
    private const val LINEAR_SHAKE_THRESHOLD_MS2 = 27.5f
    private const val MIN_GAP_BETWEEN_SHAKES_MS = 170L
    private const val MAX_WINDOW_TWO_SHAKES_MS = 700L
    private const val COOLDOWN_AFTER_TRIGGER_MS = 3500L
    private const val GRAVITY_ALPHA = 0.82f

    private var appContext: Context? = null
    private var sensorManager: SensorManager? = null
    private var registered = false

    private val gravity = FloatArray(3)
    private var gravityInitialized = false
    private var firstShakeAtMs = 0L
    private var firstVecX = 0f
    private var firstVecY = 0f
    private var firstVecZ = 0f
    private var lastPeakAtMs = 0L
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
        gravityInitialized = false
        registered = sm.registerListener(this, accel, SensorManager.SENSOR_DELAY_UI)
        Log.d(TAG, "Background shake-to-wake listener registered=$registered")
    }

    @Synchronized
    fun stop() {
        if (!registered) return
        runCatching { sensorManager?.unregisterListener(this) }
        registered = false
        gravityInitialized = false
        firstShakeAtMs = 0L
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (event == null || !JarvisPreferences.shakeToWake.value) return
        val rawX = event.values[0]
        val rawY = event.values[1]
        val rawZ = event.values[2]
        if (!gravityInitialized) {
            gravity[0] = rawX; gravity[1] = rawY; gravity[2] = rawZ
            gravityInitialized = true
            return
        }
        // High-pass filter strips steady gravity and slow tilt
        gravity[0] = GRAVITY_ALPHA * gravity[0] + (1f - GRAVITY_ALPHA) * rawX
        gravity[1] = GRAVITY_ALPHA * gravity[1] + (1f - GRAVITY_ALPHA) * rawY
        gravity[2] = GRAVITY_ALPHA * gravity[2] + (1f - GRAVITY_ALPHA) * rawZ
        val lx = rawX - gravity[0]
        val ly = rawY - gravity[1]
        val lz = rawZ - gravity[2]
        val linearMag = sqrt(lx * lx + ly * ly + lz * lz)
        if (linearMag < LINEAR_SHAKE_THRESHOLD_MS2) return

        val now = System.currentTimeMillis()
        if (now - lastTriggerAtMs < COOLDOWN_AFTER_TRIGGER_MS) return
        if (now - lastPeakAtMs < MIN_GAP_BETWEEN_SHAKES_MS) return
        lastPeakAtMs = now

        val first = firstShakeAtMs
        if (first == 0L || (now - first) > MAX_WINDOW_TWO_SHAKES_MS) {
            firstShakeAtMs = now
            firstVecX = lx; firstVecY = ly; firstVecZ = lz
            return
        }

        // Require deliberate flick-back / cross-axis snap rather than repetitive vertical jogging steps
        val dot = firstVecX * lx + firstVecY * ly + firstVecZ * lz
        val firstMag = sqrt(firstVecX * firstVecX + firstVecY * firstVecY + firstVecZ * firstVecZ).coerceAtLeast(1f)
        val cosAngle = dot / (firstMag * linearMag)
        if (cosAngle > 0.35f) {
            // Same direction spike (e.g., repeated running step or bump) -> treat as fresh first impulse
            firstShakeAtMs = now
            firstVecX = lx; firstVecY = ly; firstVecZ = lz
            return
        }

        // Confirmed deliberate double-shake!
        firstShakeAtMs = 0L
        lastTriggerAtMs = now
        val ctx = appContext ?: return
        Log.i(TAG, "Confirmed firm double-shake (linear=${"%.1f".format(linearMag)} m/s², cos=${"%.2f".format(cosAngle)}) -> waking Aura Voice")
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
