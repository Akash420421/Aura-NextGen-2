package com.example.gemini.data.live

/**
 * Pure sensitivity calibration for Aura Live Voice input & barge-in gating.
 * Supports both Dynamic Auto-Sensitivity (adapts to room ambient noise floor) and
 * Manual Sensitivity (user-controlled threshold from Strict 0.0 to Max Sensitive 1.0).
 */
object VoiceSensitivityGate {

    data class GateThresholds(
        val speechThreshold: Float,
        val bargeInThreshold: Float
    )

    fun updateAmbientFloor(
        currentFloor: Float,
        sampleAmp: Float,
        isAssistantSpeaking: Boolean
    ): Float {
        if (isAssistantSpeaking) return currentFloor
        val clampedCurrent = currentFloor.coerceIn(0.012f, 0.075f)
        return when {
            // Recover quickly when room gets quiet so sensitivity never stays stuck high.
            sampleAmp < clampedCurrent ->
                (clampedCurrent * 0.90f + sampleAmp * 0.10f).coerceIn(0.012f, 0.075f)
            // Track gentle steady noise (fan/AC), ignoring short transient spikes.
            sampleAmp < clampedCurrent * 1.65f ->
                (clampedCurrent * 0.96f + sampleAmp * 0.04f).coerceIn(0.012f, 0.075f)
            else -> clampedCurrent
        }
    }

    fun computeThresholds(
        ambientNoiseFloor: Float,
        sensitivityLevel: Float,
        dynamicMode: Boolean,
        hasHeadset: Boolean,
        lastSpeakerPlaybackAmp: Float
    ): GateThresholds {
        val level = sensitivityLevel.coerceIn(0f, 1f)
        // Maps 1.0 (Max Sensitive) -> 0.020f, 0.72 (Default High) -> 0.044f, 0.5 -> 0.064f, 0.0 (Strict) -> 0.108f.
        val manualBase = (0.108f - level * 0.088f).coerceIn(0.020f, 0.115f)
        val speechThreshold = if (dynamicMode) {
            val snrMultiplier = (2.55f - level * 0.85f).coerceIn(1.65f, 2.65f)
            maxOf(manualBase, ambientNoiseFloor.coerceIn(0.012f, 0.075f) * snrMultiplier)
                .coerceIn(0.020f, 0.125f)
        } else {
            manualBase
        }
        val bargeInThreshold = if (hasHeadset) {
            speechThreshold
        } else {
            val dynamicEchoFloor = (0.125f - level * 0.040f).coerceIn(0.085f, 0.145f)
            maxOf(speechThreshold + 0.018f, dynamicEchoFloor, lastSpeakerPlaybackAmp * 0.58f)
        }
        return GateThresholds(
            speechThreshold = speechThreshold,
            bargeInThreshold = bargeInThreshold
        )
    }

    fun geminiStartSensitivity(
        sensitivityLevel: Float,
        dynamicMode: Boolean,
        noiseFilterStrength: VoiceConfig.NoiseFilterStrength = VoiceConfig.NoiseFilterStrength.NORMAL
    ): String {
        val level = sensitivityLevel.coerceIn(0f, 1f)
        if (noiseFilterStrength == VoiceConfig.NoiseFilterStrength.STRONG) {
            return when {
                level >= 0.72f -> "START_SENSITIVITY_MEDIUM"
                else -> "START_SENSITIVITY_LOW"
            }
        }
        return when {
            level >= 0.72f -> "START_SENSITIVITY_HIGH"
            dynamicMode && level >= 0.45f -> "START_SENSITIVITY_MEDIUM"
            level >= 0.35f -> "START_SENSITIVITY_MEDIUM"
            else -> "START_SENSITIVITY_LOW"
        }
    }

    fun labelFor(sensitivityLevel: Float, dynamicMode: Boolean): String {
        val level = sensitivityLevel.coerceIn(0f, 1f)
        val tier = when {
            level >= 0.85f -> "Max Sensitive"
            level >= 0.65f -> "High"
            level >= 0.42f -> "Balanced"
            else -> "Strict"
        }
        val pct = (level * 100).toInt()
        return if (dynamicMode) "Dynamic · $tier ($pct%)" else "Manual · $tier ($pct%)"
    }
}
