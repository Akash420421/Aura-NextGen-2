package com.example.gemini.data.actions.whatsapp

import android.content.Context
import com.example.gemini.data.permissions.AuraPermissionGate
import com.example.gemini.data.router.ActionResult
import com.example.gemini.data.router.VoiceAction
import com.example.gemini.data.voice.VoiceIntent
import com.example.gemini.data.voice.VoiceIntentParams
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Deterministic executor for sending 1..10 recent gallery images via WhatsApp
 * using [ImageRepository] (MediaStore) + [WhatsAppSendStrategy] + [WhatsAppUiAutomator].
 */
class WhatsAppImageAction : VoiceAction {

    override val actionName: String = VoiceIntent.ACTION_SEND_WHATSAPP_IMAGES

    override suspend fun execute(context: Context, params: VoiceIntentParams): ActionResult =
        withContext(Dispatchers.IO) {
            executeDetailed(
                context = context,
                imageIndexes = params.imageIndexes,
                contactName = params.contactName,
                appNumber = null,
                confirmed = true
            )
        }

    suspend fun executeDetailed(
        context: Context,
        imageIndexes: List<Int>,
        contactName: String?,
        appNumber: Int? = null,
        confirmed: Boolean = true
    ): ActionResult = withContext(Dispatchers.IO) {
        if (!AuraPermissionGate.isGranted(context, AuraPermissionGate.PermissionType.READ_MEDIA_IMAGES)) {
            AuraPermissionGate.requestMediaImagesPermission(context, "Gallery se photos WhatsApp par bhejne")
            return@withContext ActionResult.NeedsPermission(
                permissionName = "READ_MEDIA_IMAGES",
                message = "Gallery photos access karne ke liye Photos permission allow popup screen par dikhaya hai."
            )
        }

        val indexes = imageIndexes.ifEmpty { listOf(1) }.filter { it in 1..10 }.distinct()
        when (val selection = ImageRepository.selectByOneBasedIndexes(context, indexes)) {
            is ImageRepository.SelectionResult.EmptyGallery -> {
                ActionResult.Failure("Device gallery me koi recent photo nahi mili.")
            }
            is ImageRepository.SelectionResult.OutOfRange -> {
                val maxIdx = selection.totalAvailable
                ActionResult.Failure(
                    "Sirf $maxIdx recent photo${if (maxIdx == 1) "" else "s"} mili hain; " +
                        "requested index ${selection.invalidIndexes.joinToString(", ")} available nahi hai."
                )
            }
            is ImageRepository.SelectionResult.Success -> {
                when (
                    val res = WhatsAppSendStrategy.sendImages(
                        context = context,
                        images = selection.items,
                        contactName = contactName,
                        appNumber = appNumber,
                        confirmed = confirmed
                    )
                ) {
                    is WhatsAppSendStrategy.StrategyResult.MissingContactsPermission -> {
                        AuraPermissionGate.request(
                            context = context,
                            type = AuraPermissionGate.PermissionType.READ_CONTACTS,
                            title = "Contacts Permission Needed",
                            message = "'$contactName' ka WhatsApp number dhoondhne ke liye Contacts permission allow karein.",
                            allowLabel = "Allow Contacts"
                        )
                        ActionResult.NeedsPermission(
                            permissionName = "READ_CONTACTS",
                            message = "Contacts permission popup screen par dikha diya hai."
                        )
                    }
                    is WhatsAppSendStrategy.StrategyResult.AmbiguousContact -> {
                        ActionResult.NeedClarification(
                            "'${res.query}' naam ke ek se zyada contacts mile: ${res.matches.joinToString(", ")}. Kis ko bhejna hai?"
                        )
                    }
                    is WhatsAppSendStrategy.StrategyResult.AmbiguousApp -> {
                        ActionResult.NeedClarification(
                            "Phone me ${res.count} WhatsApp apps hain. WhatsApp 1 ya WhatsApp 2 specify karein."
                        )
                    }
                    is WhatsAppSendStrategy.StrategyResult.Error -> {
                        ActionResult.Failure(res.reason)
                    }
                    is WhatsAppSendStrategy.StrategyResult.SentOrReady -> {
                        ActionResult.Success(
                            message = res.message,
                            verified = res.sent,
                            data = mapOf(
                                "sent" to res.sent,
                                "image_count" to res.imageCount,
                                "recipient" to res.recipientName,
                                "selected_indexes" to selection.items.map { it.oneBasedIndex }
                            )
                        )
                    }
                }
            }
        }
    }
}
