package com.example.gemini.data.automation

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.ContactsContract

/**
 * Automates sending WhatsApp messages and placing WhatsApp voice/video calls hands-free,
 * including dual app (cloned WhatsApp) selection and call confirmation.
 */
object WhatsAppMessenger {

    sealed class SendResult {
        data class Success(val contactName: String, val phoneNumber: String, val appName: String) : SendResult()
        data class RequiresConfirmation(val contactName: String, val phoneNumber: String, val message: String) : SendResult()
        data class MultipleAppsFound(val contactName: String, val count: Int) : SendResult()
        data class ContactNotFound(val name: String) : SendResult()
        data class MultipleContactsFound(val name: String, val matches: List<String>) : SendResult()
        object MissingPermission : SendResult()
        data class Error(val reason: String) : SendResult()
    }

    sealed class CallResult {
        data class Success(val contactName: String, val callType: String, val appName: String) : CallResult()
        data class RequiresConfirmation(val contactName: String, val callType: String) : CallResult()
        data class MultipleAppsFound(val contactName: String, val count: Int) : CallResult()
        data class ContactNotFound(val name: String) : CallResult()
        data class MultipleContactsFound(val name: String, val matches: List<String>) : CallResult()
        object MissingPermission : CallResult()
        data class Error(val reason: String) : CallResult()
    }

    private sealed class DirectTarget {
        data class Ready(val contactName: String, val phoneDigits: String) : DirectTarget()
        data class Error(val result: SendResult) : DirectTarget()
    }

    private fun isRawPhoneInput(raw: String): Boolean {
        val trimmed = raw.trim()
        val digits = trimmed.filter { it.isDigit() }
        return digits.length >= 7 && trimmed.all { it.isDigit() || it == '+' || it == ' ' || it == '-' || it == '(' || it == ')' }
    }

    private fun resolveTarget(context: Context, recipientName: String): DirectTarget {
        val trimmed = recipientName.trim()
        if (trimmed.isEmpty()) {
            return DirectTarget.Error(SendResult.ContactNotFound(recipientName))
        }

        // Raw phone number: open directly via deep link with zero contacts permission needed.
        if (isRawPhoneInput(trimmed)) {
            val digits = AuraContactsManager.normalizePhoneDigitsForDeepLink(trimmed)
            if (digits.isEmpty()) {
                return DirectTarget.Error(SendResult.Error("No valid phone number digits for $trimmed."))
            }
            if (!ContactCaller.isSelfReference(trimmed) && ContactCaller.isSelfPhoneNumber(context, digits)) {
                return DirectTarget.Error(
                    SendResult.Error("Safety guard: that phone number is your own number, not another contact.")
                )
            }
            return DirectTarget.Ready(trimmed, digits)
        }

        // Check AuraContactsManager FIRST (via ContactCaller.findMatches) even when READ_CONTACTS is NOT granted!
        val matches = ContactCaller.findMatches(context, trimmed)
        if (matches.isEmpty()) {
            return if (!ContactCaller.hasContactsPermission(context)) {
                DirectTarget.Error(SendResult.MissingPermission)
            } else {
                DirectTarget.Error(SendResult.ContactNotFound(trimmed))
            }
        }
        if (matches.size > 1) {
            val exactMatch = matches.firstOrNull { it.name.equals(trimmed, ignoreCase = true) }
            if (exactMatch == null) {
                return DirectTarget.Error(SendResult.MultipleContactsFound(trimmed, matches.map { "${it.name} (${it.number})" }))
            }
        }

        val targetContact = matches.firstOrNull { it.name.equals(trimmed, ignoreCase = true) } ?: matches.first()
        val savedCustom = AuraContactsManager.findCustomMatch(targetContact.name)
        if (savedCustom != null && !savedCustom.isWhatsApp) {
            return DirectTarget.Error(SendResult.Error("WhatsApp is disabled for ${savedCustom.name} in Aura Contacts."))
        }
        val phoneDigits = AuraContactsManager.normalizePhoneDigitsForDeepLink(targetContact.number)
        if (phoneDigits.isEmpty()) {
            return DirectTarget.Error(SendResult.Error("No valid phone number digits for ${targetContact.name}."))
        }
        if (!ContactCaller.isSelfReference(trimmed) && ContactCaller.isSelfPhoneNumber(context, phoneDigits)) {
            return DirectTarget.Error(
                SendResult.Error("Safety guard: '$trimmed' resolved to your own phone number, not another contact.")
            )
        }
        return DirectTarget.Ready(targetContact.name, phoneDigits)
    }

    private fun launchDirectChatIntent(
        context: Context,
        phoneDigits: String,
        encodedMessage: String,
        chosenPackage: String,
        isClone: Boolean
    ): Boolean {
        val candidateUrls = if (encodedMessage.isNotBlank()) {
            listOf(
                "https://api.whatsapp.com/send?phone=$phoneDigits&text=$encodedMessage",
                "https://wa.me/$phoneDigits?text=$encodedMessage",
                "whatsapp://send?phone=$phoneDigits&text=$encodedMessage"
            )
        } else {
            listOf(
                "https://api.whatsapp.com/send?phone=$phoneDigits",
                "https://wa.me/$phoneDigits",
                "whatsapp://send?phone=$phoneDigits"
            )
        }
        fun applyCloneExtras(intent: Intent) {
            if (isClone) {
                intent.putExtra("multi_user_id", 999)
                intent.putExtra("userId", 999)
                intent.putExtra("clone_id", 1)
                intent.putExtra("vivo_clone_id", 1)
                intent.putExtra("is_clone_app", true)
                intent.putExtra("is_clone", true)
                intent.putExtra("clone_app", true)
            }
        }
        for (url in candidateUrls) {
            val ok = try {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                    setPackage(chosenPackage)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    applyCloneExtras(this)
                }
                ActivityLauncherHelper.startActivitySafely(context, intent)
                true
            } catch (_: Exception) {
                false
            }
            if (ok) return true
        }
        // Final unscoped deep-link fallback (lets Android hand off to installed WhatsApp variant)
        for (url in listOf(
            if (encodedMessage.isNotBlank()) "whatsapp://send?phone=$phoneDigits&text=$encodedMessage" else "whatsapp://send?phone=$phoneDigits",
            if (encodedMessage.isNotBlank()) "https://wa.me/$phoneDigits?text=$encodedMessage" else "https://wa.me/$phoneDigits"
        )) {
            val ok = try {
                val fallbackIntent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                ActivityLauncherHelper.startActivitySafely(context, fallbackIntent)
                true
            } catch (_: Exception) {
                false
            }
            if (ok) return true
        }
        return false
    }

    /**
     * Opens a direct 1:1 WhatsApp chat using the contact's phone-number deep link
     * (`api.whatsapp.com/send?phone=...` / `wa.me/<digits>` / `whatsapp://send?phone=...`)
     * without touching WhatsApp Search or sending any message.
     */
    fun openChat(
        context: Context,
        recipientName: String,
        appNumber: Int? = null
    ): SendResult {
        val target = when (val resolved = resolveTarget(context, recipientName)) {
            is DirectTarget.Error -> return resolved.result
            is DirectTarget.Ready -> resolved
        }

        val appMatches = AppLauncher.findMatchingApps(context, "WhatsApp")
        val isDual = appMatches.size >= 2 || (appMatches.isNotEmpty() && AppLauncher.isDualAppEnabled(context, appMatches[0].packageName))
        if (isDual && appNumber == null && appMatches.size >= 2) {
            return SendResult.MultipleAppsFound(target.contactName, appMatches.size)
        }

        val targetIndex = (appNumber ?: 1) - 1
        val targetApp = if (appMatches.isNotEmpty() && targetIndex in appMatches.indices) {
            appMatches[targetIndex]
        } else {
            appMatches.firstOrNull()
        }
        val chosenPackage = targetApp?.packageName ?: if (appNumber == 2) "com.whatsapp.w4b" else "com.whatsapp"
        val isClone = (appNumber ?: 1) == 2 || (targetApp != null && targetApp.isDualOrWorkProfile)

        return if (launchDirectChatIntent(context, target.phoneDigits, "", chosenPackage, isClone)) {
            val targetAppName = targetApp?.label ?: if (chosenPackage.contains("w4b")) "WhatsApp Business" else "WhatsApp"
            SendResult.Success(target.contactName, target.phoneDigits, targetAppName)
        } else {
            SendResult.Error("Could not launch WhatsApp. Is WhatsApp installed on your device?")
        }
    }

    fun sendMessage(
        context: Context,
        recipientName: String,
        message: String,
        appNumber: Int? = null,
        confirmed: Boolean = true,
        autoSend: Boolean = true
    ): SendResult {
        val target = when (val resolved = resolveTarget(context, recipientName)) {
            is DirectTarget.Error -> return resolved.result
            is DirectTarget.Ready -> resolved
        }

        val appMatches = AppLauncher.findMatchingApps(context, "WhatsApp")
        val isDual = appMatches.size >= 2 || (appMatches.isNotEmpty() && AppLauncher.isDualAppEnabled(context, appMatches[0].packageName))

        if (isDual && appNumber == null && appMatches.size >= 2) {
            return SendResult.MultipleAppsFound(target.contactName, appMatches.size)
        }

        if (!confirmed) {
            return SendResult.RequiresConfirmation(target.contactName, target.phoneDigits, message)
        }

        val encodedMessage = Uri.encode(message)
        val targetIndex = (appNumber ?: 1) - 1
        val targetApp = if (appMatches.isNotEmpty() && targetIndex in appMatches.indices) {
            appMatches[targetIndex]
        } else {
            appMatches.firstOrNull()
        }

        val chosenPackage = targetApp?.packageName ?: if (appNumber == 2) "com.whatsapp.w4b" else "com.whatsapp"
        val isClone = (appNumber ?: 1) == 2 || (targetApp != null && targetApp.isDualOrWorkProfile)

        return if (launchDirectChatIntent(context, target.phoneDigits, encodedMessage, chosenPackage, isClone)) {
            if (autoSend) {
                AutomationAccessibilityService.instance?.scheduleWhatsAppAutoSend(
                    expectedRecipient = target.contactName,
                    expectedPhoneDigits = target.phoneDigits,
                    expectedMessage = message
                )
            }
            val targetAppName = targetApp?.label ?: if (chosenPackage.contains("w4b")) "WhatsApp Business" else "WhatsApp"
            SendResult.Success(target.contactName, target.phoneDigits, targetAppName)
        } else {
            SendResult.Error("Could not launch WhatsApp. Is WhatsApp installed on your device?")
        }
    }

    fun placeCall(
        context: Context,
        recipientName: String,
        callType: String = "voice",
        appNumber: Int? = null,
        confirmed: Boolean = true
    ): CallResult {
        val target = when (val resolved = resolveTarget(context, recipientName)) {
            is DirectTarget.Error -> return when (val err = resolved.result) {
                is SendResult.ContactNotFound -> CallResult.ContactNotFound(err.name)
                is SendResult.MultipleContactsFound -> CallResult.MultipleContactsFound(err.name, err.matches)
                SendResult.MissingPermission -> CallResult.MissingPermission
                is SendResult.Error -> CallResult.Error(err.reason)
                else -> CallResult.Error("Could not resolve contact.")
            }
            is DirectTarget.Ready -> resolved
        }

        val appMatches = AppLauncher.findMatchingApps(context, "WhatsApp")
        val isDual = appMatches.size >= 2 || (appMatches.isNotEmpty() && AppLauncher.isDualAppEnabled(context, appMatches[0].packageName))

        if (isDual && appNumber == null && appMatches.size >= 2) {
            return CallResult.MultipleAppsFound(target.contactName, appMatches.size)
        }

        val normalizedType = if (callType.lowercase().contains("video")) "video" else "voice"
        if (!confirmed) {
            return CallResult.RequiresConfirmation(target.contactName, normalizedType)
        }

        val targetIndex = (appNumber ?: 1) - 1
        val targetApp = if (appMatches.isNotEmpty() && targetIndex in appMatches.indices) {
            appMatches[targetIndex]
        } else {
            appMatches.firstOrNull()
        }

        val chosenPackage = targetApp?.packageName ?: if (appNumber == 2) "com.whatsapp.w4b" else "com.whatsapp"
        val targetAppName = targetApp?.label ?: if (chosenPackage.contains("w4b")) "WhatsApp Business" else "WhatsApp"

        val mimeType = if (normalizedType == "video") {
            "vnd.android.cursor.item/vnd.com.whatsapp.video.call"
        } else {
            "vnd.android.cursor.item/vnd.com.whatsapp.voip.call"
        }

        val dataId = findWhatsAppContactDataId(context, target.phoneDigits, mimeType)
        if (dataId != null) {
            val directIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(Uri.parse("content://com.android.contacts/data/$dataId"), mimeType)
                setPackage(chosenPackage)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            try {
                ActivityLauncherHelper.startActivitySafely(context, directIntent)
                return CallResult.Success(target.contactName, normalizedType, targetAppName)
            } catch (_: Exception) {}
        }

        return if (launchDirectChatIntent(context, target.phoneDigits, "", chosenPackage, (appNumber ?: 1) == 2 || (targetApp != null && targetApp.isDualOrWorkProfile))) {
            AutomationAccessibilityService.instance?.scheduleWhatsAppCallAutoTap(normalizedType)
            CallResult.Success(target.contactName, normalizedType, targetAppName)
        } else {
            CallResult.Error("Could not connect WhatsApp $normalizedType call to ${target.contactName}.")
        }
    }

    private fun findWhatsAppContactDataId(context: Context, phoneDigits: String, mimeType: String): Long? {
        val resolver = context.contentResolver
        val projection = arrayOf(ContactsContract.Data._ID, ContactsContract.Data.DATA1)
        val selection = "${ContactsContract.Data.MIMETYPE} = ?"
        val selectionArgs = arrayOf(mimeType)

        return try {
            resolver.query(
                ContactsContract.Data.CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                null
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndexOrThrow(ContactsContract.Data._ID)
                val data1Idx = cursor.getColumnIndexOrThrow(ContactsContract.Data.DATA1)
                val last10 = if (phoneDigits.length >= 10) phoneDigits.takeLast(10) else phoneDigits
                while (cursor.moveToNext()) {
                    val data1 = cursor.getString(data1Idx) ?: continue
                    val cleanData1 = data1.filter { it.isDigit() }
                    if (cleanData1.contains(last10)) {
                        return cursor.getLong(idIdx)
                    }
                }
                null
            }
        } catch (_: Exception) {
            null
        }
    }
}
