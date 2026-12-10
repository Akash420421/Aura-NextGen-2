package com.example.gemini.data.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NotifPumpTest {

    @Test
    fun `consecutive enqueues do not cancel active pump and quiet gap delays dispatch safely`() {
        VoiceDiagnostics.debugEnabled = false
        assertEquals(2, VoiceConfig.NOTIF_SUMMARY_THRESHOLD)
        assertEquals(600, VoiceConfig.NOTIF_MAX_CHARS)
        assertEquals(1200L, VoiceConfig.NOTIF_USER_QUIET_GAP_MS)

        var now = 10_000L
        val sentDirectives = mutableListOf<String>()
        val ws = object : VoiceAudioTransport {
            override fun isSessionReady(): Boolean = true
            override fun isManualActivityControl(): Boolean = false
            override fun sendActivityStart() {}
            override fun sendActivityEnd() {}
            override fun sendAudioChunk(pcm16k: ByteArray) {}
            override fun sendExactDirective(prompt: String, turnComplete: Boolean) {
                sentDirectives.add(prompt)
            }
        }

        val controller = VoiceSessionController(clockMs = { now })
        controller.startSessionForTest(ws, initialState = VoiceState.SPEAKING)

        // Ensure actor dispatcher exists so scheduleNotificationPump creates an active job
        controller.ensureActorStarted()

        // 3 consecutive enqueues must keep the active pump intact (not cancel/starve it)
        repeat(3) { idx ->
            controller.driveEventForTest(
                VoiceSessionController.VoiceEvent.EnqueueNotificationTask(
                    VoiceNotificationSpeechTask("t$idx", "App$idx", "Read message $idx")
                )
            )
            assertTrue("Pump job should remain scheduled on enqueue #$idx", controller.isNotifPumpScheduledForTest())
        }
        assertEquals(3, controller.notificationQueueSizeForTest())

        // Complete assistant turn at t=10_000 -> sets lastTurnEndedAtMs = 10_000 & SPEAKING -> LISTENING
        controller.driveEventForTest(VoiceSessionController.VoiceEvent.ModelTurnComplete)
        controller.driveEventForTest(VoiceSessionController.VoiceEvent.PlaybackCompleted)

        // At +500ms (< 1200ms quiet gap), pump must NOT dispatch
        now += 500L
        controller.driveEventForTest(VoiceSessionController.VoiceEvent.PumpNotificationQueue)
        assertEquals(0, sentDirectives.size)
        assertEquals(3, controller.notificationQueueSizeForTest())

        // At +1300ms (> 1200ms quiet gap), pump dispatches FIFO head cleanly
        now += 800L
        controller.driveEventForTest(VoiceSessionController.VoiceEvent.PumpNotificationQueue)
        assertEquals(1, sentDirectives.size)
        assertEquals("Read message 0", sentDirectives.first())
        assertEquals(2, controller.notificationQueueSizeForTest())

        controller.driveEventForTest(VoiceSessionController.VoiceEvent.StopSession("test_done"))
    }
}