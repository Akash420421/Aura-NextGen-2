package com.example.gemini.data.live

import android.app.Notification
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationPipelineTest {

    private fun makeItem(
        key: String,
        pkg: String = "com.whatsapp",
        appName: String = "WhatsApp",
        sender: String = "Rahul",
        text: String = "Kahan ho bhai?",
        timestampMs: Long = 10_000L,
        category: String? = Notification.CATEGORY_MESSAGE,
        isOngoing: Boolean = false,
        isGroupSummary: Boolean = false,
        otpCode: String? = null
    ) = NotificationItem(
        key = key,
        packageName = pkg,
        appName = appName,
        sender = sender,
        title = sender,
        text = text,
        timestampMs = timestampMs,
        category = category,
        isOngoing = isOngoing,
        isGroupSummary = isGroupSummary,
        otpCode = otpCode
    )

    @Test
    fun `two notifications within 200ms batch into summary(2) and expand into two FIFO tasks on confirm`() {
        VoiceDiagnostics.debugEnabled = false
        var now = 1000L
        val pipeline = NotificationPipeline(
            selfPackageProvider = { "com.aura.ai" },
            clockMs = { now }
        )

        val res1 = pipeline.ingest(makeItem("k1", "com.whatsapp", "WhatsApp", "Rahul", "Hello?", timestampMs = 1000L))
        now += 200L
        val res2 = pipeline.ingest(makeItem("k2", "com.google.android.gm", "Gmail", "Priya", "Invoice attached", timestampMs = 1200L))

        assertEquals(NotificationIngestStatus.BATCHED, res1.status)
        assertEquals(NotificationIngestStatus.BATCHED, res2.status)

        // Not flushed yet at +500ms (debounce is 1500ms)
        now += 500L
        assertTrue(pipeline.flushDueBatch(now).isEmpty())

        // Flush after debounce expires -> summary prompt at threshold 2
        now += 1500L
        val summaryTasks = pipeline.flushDueBatch(now)
        assertEquals(1, summaryTasks.size)
        assertTrue(summaryTasks[0].isSummaryPrompt)
        assertTrue(summaryTasks[0].promptForModel.contains("2 naye notifications"))

        val tasks = pipeline.handleUserConfirmationResponse("Haan padho")
        assertEquals(2, tasks.size)
        assertTrue(tasks[0].promptForModel.contains("WhatsApp"))
        assertTrue(tasks[0].promptForModel.contains("Rahul"))
        assertTrue(tasks[0].promptForModel.contains("Hello?"))
        assertTrue(tasks[1].promptForModel.contains("Gmail"))
        assertTrue(tasks[1].promptForModel.contains("Priya"))
        assertTrue(tasks[1].promptForModel.contains("Invoice attached"))
    }

    @Test
    fun `updated content on same key replaces queued item cleanly without repeating identical text`() {
        VoiceDiagnostics.debugEnabled = false
        var now = 5000L
        val pipeline = NotificationPipeline(clockMs = { now })

        pipeline.ingest(makeItem("wa_1", sender = "Aman", text = "First line", timestampMs = 5000L))
        now += 200L
        val dup = pipeline.ingest(makeItem("wa_1", sender = "Aman", text = "First line", timestampMs = 5200L))
        assertEquals(NotificationIngestStatus.DEDUPED, dup.status)

        now += 200L
        val upd = pipeline.ingest(makeItem("wa_1", sender = "Aman", text = "Second line", timestampMs = 5400L))
        assertEquals(NotificationIngestStatus.BATCHED, upd.status)

        now += 2000L
        val tasks = pipeline.flushDueBatch(now)
        assertEquals(1, tasks.size)
        assertTrue(tasks[0].promptForModel.contains("First line; Second line"))
    }

    @Test
    fun `group summary, ongoing, noise categories, and excluded apps are filtered out`() {
        VoiceDiagnostics.debugEnabled = false
        val pipeline = NotificationPipeline(
            selfPackageProvider = { "com.aura.ai" },
            excludedPackagesProvider = { setOf("com.spam.app") },
            clockMs = { 1000L }
        )

        assertEquals(NotificationIngestStatus.FILTERED, pipeline.ingest(makeItem("g", isGroupSummary = true)).status)
        assertEquals(NotificationIngestStatus.FILTERED, pipeline.ingest(makeItem("o", isOngoing = true)).status)
        assertEquals(NotificationIngestStatus.FILTERED, pipeline.ingest(makeItem("s", pkg = "com.aura.ai")).status)
        assertEquals(NotificationIngestStatus.FILTERED, pipeline.ingest(makeItem("p", category = Notification.CATEGORY_PROGRESS)).status)
        assertEquals(NotificationIngestStatus.FILTERED, pipeline.ingest(makeItem("ex", pkg = "com.spam.app")).status)
    }

    @Test
    fun `long message over 600 chars truncates at word boundary and reveals full tail on yes`() {
        VoiceDiagnostics.debugEnabled = false
        assertEquals(600, VoiceConfig.NOTIF_MAX_CHARS)
        val longBody = List(120) { "word$it" }.joinToString(" ")
        assertTrue(longBody.length > VoiceConfig.NOTIF_MAX_CHARS)

        val pipeline = NotificationPipeline(clockMs = { 1000L })
        pipeline.ingest(makeItem("long_1", text = longBody))
        val tasks = pipeline.forceFlushNow()
        assertEquals(1, tasks.size)
        assertTrue(tasks[0].promptForModel.contains("aur bhi hai, poora padhun?"))
        assertTrue(pipeline.hasPendingPrompt())

        val contTasks = pipeline.handleUserConfirmationResponse("Haan poora padho")
        assertEquals(1, contTasks.size)
        assertTrue(contTasks[0].promptForModel.contains("word119"))
        assertFalse(pipeline.hasPendingPrompt())
    }

    @Test
    fun `6 notifications trigger summary count first and read full FIFO list on confirmation`() {
        VoiceDiagnostics.debugEnabled = false
        var now = 2000L
        val pipeline = NotificationPipeline(clockMs = { now })

        repeat(4) { idx ->
            pipeline.ingest(makeItem("wa_$idx", pkg = "com.whatsapp", appName = "WhatsApp", sender = "User$idx", timestampMs = now + idx))
        }
        repeat(2) { idx ->
            pipeline.ingest(makeItem("gm_$idx", pkg = "com.google.android.gm", appName = "Gmail", sender = "Mail$idx", timestampMs = now + 10 + idx))
        }

        val summaryTasks = pipeline.forceFlushNow()
        assertEquals(1, summaryTasks.size)
        assertTrue(summaryTasks[0].isSummaryPrompt)
        assertTrue(summaryTasks[0].promptForModel.contains("6 naye notifications"))
        assertTrue(summaryTasks[0].promptForModel.contains("WhatsApp se 4"))
        assertTrue(summaryTasks[0].promptForModel.contains("Gmail se 2"))

        val expandedTasks = pipeline.handleUserConfirmationResponse("Yes padho")
        assertEquals(6, expandedTasks.size)
    }

    @Test
    fun `lock-screen privacy redacts message body and OTP while keeping app and sender`() {
        VoiceDiagnostics.debugEnabled = false
        val pipeline = NotificationPipeline(
            isDeviceLockedProvider = { true },
            allowPrivateOnLockScreenProvider = { false },
            clockMs = { 1000L }
        )

        pipeline.ingest(makeItem("otp_1", pkg = "com.google.android.apps.messaging", appName = "Messages", sender = "HDFCBK", text = "OTP is 994411", otpCode = "994411"))
        val tasks = pipeline.forceFlushNow()
        assertEquals(1, tasks.size)
        assertTrue(tasks[0].promptForModel.contains("Messages"))
        assertTrue(tasks[0].promptForModel.contains("HDFCBK"))
        assertFalse(tasks[0].promptForModel.contains("994411"))
    }
}
