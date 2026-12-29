package com.example.gemini.data.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskAnchorPolicyTest {

    @Test
    fun firesWatchdogAfterThreeObservesWithCooldown() {
        var now = 1_000L
        val policy = TaskAnchorPolicy(clockMs = { now })

        val u1 = policy.onUserTurn("Instagram DM check karo")
        assertFalse(u1.isCorrection)

        assertFalse(policy.onObserveTool().shouldInject)
        assertFalse(policy.onObserveTool().shouldInject)
        val third = policy.onObserveTool()
        assertTrue(third.shouldInject)
        assertEquals(3, third.streakBeforeReset)
        assertNotNull(third.directive)
        assertTrue(third.directive!!.contains("Instagram DM check karo"))

        // Two cooldown observes suppressed
        assertFalse(policy.onObserveTool().shouldInject)
        assertFalse(policy.onObserveTool().shouldInject)
        // Streak restarts after cooldown
        assertFalse(policy.onObserveTool().shouldInject)
        assertFalse(policy.onObserveTool().shouldInject)
        assertTrue(policy.onObserveTool().shouldInject)
    }

    @Test
    fun progressAndCorrectionResetStreakAndSpeechStartExpiresAfterFiveMinutes() {
        var now = 10_000L
        val policy = TaskAnchorPolicy(clockMs = { now })
        policy.onUserTurn("Top message kholo")
        assertFalse(policy.onObserveTool().shouldInject)
        assertFalse(policy.onObserveTool().shouldInject)
        policy.onProgressTool()
        assertFalse(policy.onObserveTool().shouldInject)

        val corr = policy.onUserTurn("nahi ye wala nahi, dusra wala")
        assertTrue(corr.isCorrection)
        assertEquals("nahi ye wala nahi, dusra wala", policy.freshAnchorForSpeechStart(now))

        now += TaskAnchorPolicy.SPEECH_START_ANCHOR_MAX_AGE_MS + 1L
        assertNull(policy.freshAnchorForSpeechStart(now))
    }
}
