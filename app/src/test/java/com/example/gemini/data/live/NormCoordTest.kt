package com.example.gemini.data.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NormCoordTest {

    @Test
    fun mapsAndClampsPortraitAndLandscape() {
        assertTrue(NormCoord.isValid(0, 1000))
        assertFalse(NormCoord.isValid(-1, 500))
        assertFalse(NormCoord.isValid(500, 1001))
        assertFalse(NormCoord.isValid(null, 500))

        assertEquals(0f to 0f, NormCoord.toPixels(0, 0, 1080, 2400))
        assertEquals(540f to 1200f, NormCoord.toPixels(500, 500, 1080, 2400))
        assertEquals(1079f to 2399f, NormCoord.toPixels(1000, 1000, 1080, 2400))

        // Landscape swapped dims
        assertEquals(1200f to 540f, NormCoord.toPixels(500, 500, 2400, 1080))
        assertEquals(0f to 0f, NormCoord.toPixels(500, 500, 0, 0))
    }

    @Test
    fun convertsBoundsToNormalizedSpace() {
        val norm = NormCoord.toNormBounds(108, 240, 540, 1200, 1080, 2400)
        assertEquals(listOf(100, 100, 500, 500), norm)
        assertNull(NormCoord.toNormBounds(0, 0, 10, 10, 0, 100))
    }
}
