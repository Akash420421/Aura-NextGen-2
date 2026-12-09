package com.example.gemini.data.live

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class ActionExecutorTest {

    private class FakeScreenSource : ScreenStateSource {
        val currentSnapshot = AtomicReference<ScreenSnapshot?>(null)
        var lastChangeAt: Long = 0L

        override fun observeSnapshot(maxNodes: Int): ScreenSnapshot? = currentSnapshot.get()
        override fun lastAccessibilityChangeAtMs(): Long = lastChangeAt
    }

    @Test
    fun `wrong foreground app fails precheck cleanly without executing block`() = runBlocking {
        VoiceDiagnostics.debugEnabled = false
        val source = FakeScreenSource()
        source.currentSnapshot.set(
            ScreenSnapshot(
                foregroundPackage = "com.instagram.android",
                nodes = listOf(VisibleUiNode(text = "Comment", clickable = true, enabled = true))
            )
        )
        val executor = ActionExecutor(ScreenVerifier(source, sleepFn = {}))
        val called = AtomicInteger(0)

        val outcome = executor.execute(
            ActionExecutionRequest(
                actionName = "send_whatsapp_message",
                expectedApp = "whatsapp",
                target = "Send",
                checkUiStability = false
            )
        ) {
            called.incrementAndGet()
            ActionStepResult(executed = true, message = "Sent")
        }

        assertFalse(outcome.success)
        assertEquals(PrecheckStatus.WRONG_APP, outcome.precheckStatus)
        assertEquals(0, called.get())
    }

    @Test
    fun `missing required target fails precheck with TARGET_NOT_FOUND without clicking`() = runBlocking {
        VoiceDiagnostics.debugEnabled = false
        val source = FakeScreenSource()
        source.currentSnapshot.set(
            ScreenSnapshot(
                foregroundPackage = "com.whatsapp",
                nodes = listOf(VisibleUiNode(text = "Search", clickable = true, enabled = true))
            )
        )
        val executor = ActionExecutor(ScreenVerifier(source, sleepFn = {}))
        val called = AtomicInteger(0)

        val outcome = executor.execute(
            ActionExecutionRequest(
                actionName = "click_ui_element",
                expectedApp = "whatsapp",
                target = "MissingButton",
                requireTargetInTree = true,
                checkUiStability = false
            )
        ) {
            called.incrementAndGet()
            ActionStepResult(executed = true, message = "Clicked")
        }

        assertFalse(outcome.success)
        assertEquals(PrecheckStatus.TARGET_NOT_FOUND, outcome.precheckStatus)
        assertEquals(0, called.get())
    }

    @Test
    fun `failed postcheck triggers retry up to ACTION_MAX_RETRIES times`() = runBlocking {
        VoiceDiagnostics.debugEnabled = false
        var now = 10_000L
        val source = FakeScreenSource()
        source.currentSnapshot.set(
            ScreenSnapshot(
                foregroundPackage = "com.android.chrome",
                nodes = listOf(VisibleUiNode(text = "Submit", clickable = true, enabled = true))
            )
        )
        val verifier = ScreenVerifier(
            stateSource = source,
            clockMs = { now },
            sleepFn = { ms -> now += ms }
        )
        val executor = ActionExecutor(verifier)
        val attempts = AtomicInteger(0)

        // Screen remains static -> postcheck fails -> must attempt 1 initial + 2 retries = 3 calls
        val outcome = executor.execute(
            ActionExecutionRequest(
                actionName = "click_ui_element",
                expectedApp = "chrome",
                target = "Submit",
                allowRetryOnPostcheckFail = true,
                checkUiStability = false
            )
        ) {
            attempts.incrementAndGet()
            ActionStepResult(executed = true, message = "Tapped Submit")
        }

        assertFalse(outcome.verified)
        assertEquals("POSTCHECK_FAILED", outcome.status)
        assertEquals(1 + VoiceConfig.ACTION_MAX_RETRIES, attempts.get())
    }

    @Test
    fun `HIGH risk action demands confirmation before execution and succeeds after utterance confirm`() = runBlocking {
        VoiceDiagnostics.debugEnabled = false
        val source = FakeScreenSource()
        source.currentSnapshot.set(
            ScreenSnapshot(
                foregroundPackage = "com.whatsapp",
                windowTitle = "Rahul",
                nodes = listOf(VisibleUiNode(text = "Rahul", clickable = true, enabled = true))
            )
        )
        val executor = ActionExecutor(ScreenVerifier(source, sleepFn = {}))
        val actCount = AtomicInteger(0)

        // 1. Unconfirmed call -> blocked cleanly with NEEDS_CONFIRMATION
        val first = executor.execute(
            ActionExecutionRequest(
                actionName = "send_whatsapp_message",
                expectedApp = "whatsapp",
                target = "Rahul",
                highRiskRecipient = "Rahul",
                highRiskContent = "Kal milte hain",
                confirmedByUser = false,
                checkUiStability = false
            )
        ) {
            actCount.incrementAndGet()
            ActionStepResult(executed = true, message = "Sent")
        }

        assertFalse(first.success)
        assertTrue(first.requiresConfirmation)
        assertEquals("NEEDS_CONFIRMATION", first.status)
        assertTrue(first.message.contains("Rahul"))
        assertTrue(first.message.contains("Kal milte hain"))
        assertEquals(0, actCount.get())

        // 2. User speaks confirmation -> second call passes gate cleanly!
        executor.markHighRiskConfirmationFromUtterance("Haan bhej do")
        val second = executor.execute(
            ActionExecutionRequest(
                actionName = "send_whatsapp_message",
                expectedApp = "whatsapp",
                target = "Rahul",
                highRiskRecipient = "Rahul",
                highRiskContent = "Kal milte hain",
                confirmedByUser = false,
                checkUiStability = false
            )
        ) {
            actCount.incrementAndGet()
            ActionStepResult(
                executed = true,
                message = "Message sent to Rahul",
                skipPostcheckVerification = true,
                alreadyVerifiedByStep = true
            )
        }

        assertTrue(second.success)
        assertTrue(second.verified)
        assertEquals(1, actCount.get())
    }
}
