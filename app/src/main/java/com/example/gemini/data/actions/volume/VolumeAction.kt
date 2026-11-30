package com.example.gemini.data.actions.volume

import android.content.Context
import com.example.gemini.data.automation.VolumeController
import com.example.gemini.data.router.ActionResult
import com.example.gemini.data.router.VoiceAction
import com.example.gemini.data.voice.VoiceIntent
import com.example.gemini.data.voice.VoiceIntentParams
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Official Android [android.media.AudioManager] executor for device volume control.
 * Priority (a): uses [VolumeController] directly with read-back verification and DND permission handling.
 */
class VolumeAction(
    private val silentFeedbackProvider: () -> Boolean = { true }
) : VoiceAction {

    override val actionName: String = VoiceIntent.ACTION_SET_VOLUME

    override suspend fun execute(context: Context, params: VoiceIntentParams): ActionResult =
        withContext(Dispatchers.IO) {
            val spec = VolumeMapper.mapParams(params)
            val vc = VolumeController(context.applicationContext)
            val silentFeedback = silentFeedbackProvider()

            val batch = when (spec.action) {
                "get" -> vc.getVolumeSummaryDetailed(spec.stream)
                "set" -> vc.executeVolumeBatch(
                    action = "set",
                    stream = spec.stream,
                    requestedPercent = spec.percentage ?: 50,
                    stepPercent = spec.stepPercent,
                    silentFeedback = silentFeedback
                )
                "increase" -> vc.executeVolumeBatch(
                    action = "increase",
                    stream = spec.stream,
                    stepPercent = spec.stepPercent,
                    steps = spec.steps,
                    silentFeedback = silentFeedback
                )
                "decrease" -> vc.executeVolumeBatch(
                    action = "decrease",
                    stream = spec.stream,
                    stepPercent = spec.stepPercent,
                    steps = spec.steps,
                    silentFeedback = silentFeedback
                )
                "mute" -> vc.executeVolumeBatch(
                    action = "mute",
                    stream = spec.stream,
                    silentFeedback = true
                )
                "unmute" -> vc.executeVolumeBatch(
                    action = "unmute",
                    stream = spec.stream,
                    silentFeedback = silentFeedback
                )
                else -> vc.getVolumeSummaryDetailed(spec.stream)
            }

            when {
                batch.permissionRequired -> ActionResult.NeedsPermission(
                    permissionName = "NOTIFICATION_POLICY",
                    message = batch.message
                )
                batch.verified -> ActionResult.Success(
                    message = batch.message,
                    verified = true,
                    data = mapOf(
                        "action" to spec.action,
                        "stream" to spec.stream,
                        "actual_percent" to batch.actualPercent,
                        "capped_by_system" to batch.cappedBySystem
                    )
                )
                else -> ActionResult.Failure(
                    reason = batch.message,
                    retryable = false
                )
            }
        }
}
