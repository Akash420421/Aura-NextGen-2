package com.example.gemini.data.actions.volume

import com.example.gemini.data.live.DeviceControlHelper
import com.example.gemini.data.voice.VoiceIntentParams
import java.util.Locale

/**
 * Normalizes and clamps volume intent parameters (0-100%, 5-50% step, stream) on top of [DeviceControlHelper].
 */
object VolumeMapper {

    data class ResolvedVolumeSpec(
        val action: String,       // "set", "increase", "decrease", "mute", "unmute", "get"
        val stream: String,       // "music", "ring", "alarm", "notification", "call", "all"
        val percentage: Int?,     // 0..100
        val stepPercent: Int,     // 5..50
        val steps: Int?
    )

    fun mapParams(params: VoiceIntentParams): ResolvedVolumeSpec {
        val stream = DeviceControlHelper.normalizeStream(params.stream)
        val stepFromIntensity = when (params.intensity?.lowercase(Locale.ROOT)) {
            "low" -> 8
            "high" -> 30
            else -> params.stepPercent.coerceIn(5, 50)
        }
        val explicitPct = params.volumePercent?.coerceIn(0, 100)
        val explicitAct = params.volumeAction?.trim()?.lowercase(Locale.ROOT).orEmpty()

        val resolvedAction = when {
            explicitAct in setOf("set", "increase", "decrease", "mute", "unmute", "get") -> explicitAct
            params.mute == true -> "mute"
            params.mute == false -> "unmute"
            explicitPct != null -> "set"
            params.relative.equals("up", ignoreCase = true) -> "increase"
            params.relative.equals("down", ignoreCase = true) -> "decrease"
            else -> "get"
        }

        return ResolvedVolumeSpec(
            action = resolvedAction,
            stream = stream,
            percentage = if (resolvedAction == "set") explicitPct ?: 50 else explicitPct,
            stepPercent = stepFromIntensity,
            steps = when (params.intensity?.lowercase(Locale.ROOT)) {
                "low" -> 1
                "high" -> 3
                else -> null
            }
        )
    }
}
