package com.example.gemini.ui.voice

import com.example.gemini.data.live.AuraLiveVoiceManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PetGazeMapperTest {

    @Test
    fun mapsInkDirectionToClampedVisiGazeWithInvertedY() {
        assertNull(PetGazeMapper.mapInkToGaze(null, 500f))
        assertNull(PetGazeMapper.mapInkToGaze(500f, null))

        // Ink top-left relative to bottom-right pet -> look left (x < 0) and up (y > 0)
        val topLeft = PetGazeMapper.mapInkToGaze(100f, 100f)
        assertNotNull(topLeft)
        assertTrue(topLeft!!.x < 0f)
        assertTrue(topLeft.y > 0f)
        assertTrue(topLeft.x in -1f..1f)
        assertTrue(topLeft.y in -1f..1f)

        // Exact same point -> straight ahead (0, 0)
        val center = PetGazeMapper.mapInkToGaze(
            PetGazeMapper.DEFAULT_PET_CX_NORM,
            PetGazeMapper.DEFAULT_PET_CY_NORM
        )
        assertEquals(0f, center!!.x, 1e-4f)
        assertEquals(0f, center.y, 1e-4f)
    }

    @Test
    fun mapsAllVoicePhasesToVisiActivities() {
        assertEquals("listening", PetGazeMapper.phaseToActivity(AuraLiveVoiceManager.Phase.LISTENING))
        assertEquals("thinking", PetGazeMapper.phaseToActivity(AuraLiveVoiceManager.Phase.THINKING))
        assertEquals("speaking", PetGazeMapper.phaseToActivity(AuraLiveVoiceManager.Phase.SPEAKING))
        assertEquals("working", PetGazeMapper.phaseToActivity(AuraLiveVoiceManager.Phase.WORKING))
        assertEquals("idle", PetGazeMapper.phaseToActivity(AuraLiveVoiceManager.Phase.IDLE))
        assertEquals("idle", PetGazeMapper.phaseToActivity(AuraLiveVoiceManager.Phase.IDLE_READY))
        assertEquals("idle", PetGazeMapper.phaseToActivity(AuraLiveVoiceManager.Phase.CONNECTING))
        assertEquals("idle", PetGazeMapper.phaseToActivity(AuraLiveVoiceManager.Phase.MUTED))
    }
}
