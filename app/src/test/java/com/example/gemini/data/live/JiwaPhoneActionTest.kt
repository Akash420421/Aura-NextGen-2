package com.example.gemini.data.live

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JiwaPhoneActionTest {

    private fun tap(target: String = "Search", effect: String = "none") =
        PhoneStep(action = "tap", effect = effect, targetName = target)

    // ---------- validation ----------
    @Test
    fun `validate accepts a well-formed batch`() {
        assertNull(JiwaActionSpec.validate(listOf(tap(), PhoneStep(action = "wait", waitMs = 500))))
    }

    @Test
    fun `validate rejects empty and oversized batches`() {
        assertTrue(JiwaActionSpec.validate(emptyList()) != null)
        val nine = List(9) { tap("T$it") }
        assertTrue(JiwaActionSpec.validate(nine)!!.contains("at most"))
    }

    @Test
    fun `validate rejects unknown action and tap without target`() {
        assertTrue(JiwaActionSpec.validate(listOf(PhoneStep(action = "fly"))) != null)
        assertTrue(JiwaActionSpec.validate(listOf(PhoneStep(action = "tap"))) != null)
        assertNull(JiwaActionSpec.validate(listOf(PhoneStep(action = "tap", x = 500, y = 500))))
    }

    @Test
    fun `unknown effect normalizes to none`() {
        assertEquals("none", JiwaActionSpec.normalizeEffect("explode"))
        assertEquals("pay", JiwaActionSpec.normalizeEffect(" PAY "))
    }

    // ---------- effect gate ----------
    @Test
    fun `risky effect batch is blocked without approval and runner never runs`() = runBlocking {
        var calls = 0
        val executor = JiwaBatchExecutor(JiwaBatchGuard())
        val outcome = executor.execute(listOf(tap(effect = "pay")), approved = false) { _, _ ->
            calls++
            StepOutcome(true, "ran")
        }
        assertEquals("needs_approval", outcome.status)
        assertEquals(0, calls)
        assertTrue(outcome.message.contains("approved=true"))
    }

    @Test
    fun `risky effect batch runs after spoken approval`() = runBlocking {
        var calls = 0
        val executor = JiwaBatchExecutor(JiwaBatchGuard())
        val outcome = executor.execute(listOf(tap(effect = "send")), approved = true) { _, _ ->
            calls++
            StepOutcome(true, "sent")
        }
        assertEquals("success", outcome.status)
        assertEquals(1, calls)
    }

    // ---------- repeat / rounds discipline (Jiwa gemini.js loop) ----------
    @Test
    fun `identical batch runs once then is skipped then stopped`() = runBlocking {
        val executor = JiwaBatchExecutor(JiwaBatchGuard())
        val batch = listOf(tap("Subscribe"))
        val runner: suspend (PhoneStep, Int) -> StepOutcome = { _, _ -> StepOutcome(true, "ok") }

        assertEquals("success", executor.execute(batch, false, runner).status)
        assertEquals("skipped_duplicate", executor.execute(batch, false, runner).status)
        assertEquals("stopped", executor.execute(batch, false, runner).status)
    }

    @Test
    fun `rounds cap stops endless distinct batches`() {
        val guard = JiwaBatchGuard()
        var lastVerdict: JiwaBatchGuard.Verdict? = null
        for (i in 0..JiwaActionSpec.MAX_ROUNDS) {
            lastVerdict = guard.check(listOf(tap("T$i")), approved = false).verdict
        }
        assertEquals(JiwaBatchGuard.Verdict.STOP_ROUNDS, lastVerdict)
    }

    @Test
    fun `guard resets after a quiet window`() {
        var now = 1_000_000L
        val guard = JiwaBatchGuard(nowMs = { now })
        val batch = listOf(tap("Settings"))
        assertEquals(JiwaBatchGuard.Verdict.PROCEED, guard.check(batch, false).verdict)
        guard.recordExecuted(batch)
        assertEquals(JiwaBatchGuard.Verdict.SKIPPED_DUPLICATE, guard.check(batch, false).verdict)
        now += 121_000L
        assertEquals(JiwaBatchGuard.Verdict.PROCEED, guard.check(batch, false).verdict)
    }

    // ---------- execution ----------
    @Test
    fun `executor stops at first failing step`() = runBlocking {
        val executor = JiwaBatchExecutor(JiwaBatchGuard())
        val steps = listOf(tap("A"), tap("B"), tap("C"))
        var calls = 0
        val outcome = executor.execute(steps, approved = false) { _, index ->
            calls++
            if (index == 1) StepOutcome(false, "element gone") else StepOutcome(true, "ok")
        }
        assertEquals("partial", outcome.status)
        assertEquals(1, outcome.completedSteps)
        assertEquals(2, calls)
    }
}
