package com.example.gemini.data.live

import com.example.gemini.data.prompt.AuraVoicePromptProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceSensitivityGateTest {

    @Test
    fun `default high sensitivity captures normal indoor speech easily unlike v2_4_21`() {
        val gates = VoiceSensitivityGate.computeThresholds(
            ambientNoiseFloor = 0.025f,
            sensitivityLevel = 0.72f,
            dynamicMode = true,
            hasHeadset = false,
            lastSpeakerPlaybackAmp = 0f
        )
        // Normal indoor speaking amplitude (~0.052f) must pass smoothly
        assertTrue("Expected speechThreshold <= 0.06f, was ${gates.speechThreshold}", gates.speechThreshold <= 0.06f)
        assertTrue(0.052f >= gates.speechThreshold)
    }

    @Test
    fun `manual mode respects user slider from max sensitive to strict`() {
        val maxSens = VoiceSensitivityGate.computeThresholds(
            ambientNoiseFloor = 0.060f,
            sensitivityLevel = 1.0f,
            dynamicMode = false,
            hasHeadset = false,
            lastSpeakerPlaybackAmp = 0f
        )
        val strict = VoiceSensitivityGate.computeThresholds(
            ambientNoiseFloor = 0.015f,
            sensitivityLevel = 0.0f,
            dynamicMode = false,
            hasHeadset = false,
            lastSpeakerPlaybackAmp = 0f
        )
        // Manual mode ignores ambient noise floor and follows slider strictly
        assertTrue(maxSens.speechThreshold <= 0.025f)
        assertTrue(strict.speechThreshold >= 0.10f)
    }

    @Test
    fun `dynamic mode adapts above louder ambient noise and recovers when room quiets`() {
        var floor = 0.020f
        repeat(15) {
            floor = VoiceSensitivityGate.updateAmbientFloor(floor, sampleAmp = 0.030f, isAssistantSpeaking = false)
        }
        val noisyGates = VoiceSensitivityGate.computeThresholds(floor, 0.72f, dynamicMode = true, hasHeadset = false, lastSpeakerPlaybackAmp = 0f)
        assertTrue(noisyGates.speechThreshold > 0.044f)

        repeat(40) {
            floor = VoiceSensitivityGate.updateAmbientFloor(floor, sampleAmp = 0.015f, isAssistantSpeaking = false)
        }
        val quietGates = VoiceSensitivityGate.computeThresholds(floor, 0.72f, dynamicMode = true, hasHeadset = false, lastSpeakerPlaybackAmp = 0f)
        assertTrue(quietGates.speechThreshold < noisyGates.speechThreshold)
    }

    @Test
    fun `gemini start sensitivity maps slider and dynamic mode accurately`() {
        assertEquals("START_SENSITIVITY_HIGH", VoiceSensitivityGate.geminiStartSensitivity(0.72f, dynamicMode = true))
        assertEquals("START_SENSITIVITY_HIGH", VoiceSensitivityGate.geminiStartSensitivity(0.80f, dynamicMode = false))
        assertEquals("START_SENSITIVITY_MEDIUM", VoiceSensitivityGate.geminiStartSensitivity(0.58f, dynamicMode = true))
        assertEquals("START_SENSITIVITY_LOW", VoiceSensitivityGate.geminiStartSensitivity(0.58f, dynamicMode = true, VoiceConfig.NoiseFilterStrength.STRONG))
        assertEquals("START_SENSITIVITY_MEDIUM", VoiceSensitivityGate.geminiStartSensitivity(0.75f, dynamicMode = true, VoiceConfig.NoiseFilterStrength.STRONG))
        assertEquals("START_SENSITIVITY_MEDIUM", VoiceSensitivityGate.geminiStartSensitivity(0.45f, dynamicMode = false))
        assertEquals("START_SENSITIVITY_LOW", VoiceSensitivityGate.geminiStartSensitivity(0.20f, dynamicMode = false))
    }

    @Test
    fun `realtime prompt compiles WhatsApp Web linking, shortcut modal, and Spotify ad verification rules`() {
        val prompt = AuraVoicePromptProfile.compileRealtimePrompt(enforceMalePersona = true)
        assertTrue(prompt.contains("web.whatsapp.com"))
        assertTrue(prompt.contains("Add Shortcut"))
        assertTrue(prompt.contains("Advertisement"))
        assertTrue(prompt.contains("8 linking boxes"))
    }
}
