package com.example.gemini.data.actions.whatsapp

import android.content.ClipData
import android.content.Context
import android.content.Intent
import com.example.gemini.data.automation.ActivityLauncherHelper
import com.example.gemini.data.automation.AppLauncher
import com.example.gemini.data.automation.AutomationAccessibilityService
import com.example.gemini.data.automation.ContactCaller

/**
 * Primary [Intent.ACTION_SEND] / [Intent.ACTION_SEND_MULTIPLE] WhatsApp image sharing strategy
 * with safe contact JID resolution, URI grant permissions, dual-WhatsApp disambiguation,
 * and post-launch [WhatsAppUiAutomator] verification.
 */
object WhatsAppSendStrategy {

    sealed class StrategyResult {
        data class SentOrReady(
            val sent: Boolean,
            val message: String,
            val recipientName: String?,
            val imageCount: Int
        ) : StrategyResult()

        data class AmbiguousContact(val query: String, val matches: List<String>) : StrategyResult()
        data class AmbiguousApp(val contactName: String?, val count: Int) : StrategyResult()
        object MissingContactsPermission : StrategyResult()
        data class Error(val reason: String) : StrategyResult()
    }

    suspend fun sendImages(
        context: Context,
        images: List<ImageRepository.MediaImageItem>,
        contactName: String?,
        appNumber: Int? = null,
        confirmed: Boolean = true
    ): StrategyResult {
        if (images.isEmpty()) {
            return StrategyResult.Error("Koi image select nahi hui.")
        }

        val rawContact = contactName?.trim()?.takeIf { it.isNotBlank() }
        val isPronounForActiveChat = isPronounReference(rawContact)
        val detectedActiveChat = if (isPronounForActiveChat) detectActiveWhatsAppChatTitle() else null
        val cleanContact = detectedActiveChat ?: if (isPronounForActiveChat) null else rawContact
        var resolvedName: String? = cleanContact
        var phoneDigits: String? = null

        if (cleanContact != null && ContactCaller.hasContactsPermission(context)) {
            val matches = ContactCaller.findMatches(context, cleanContact)
            if (matches.size > 1) {
                val exact = matches.firstOrNull { it.name.equals(cleanContact, ignoreCase = true) }
                if (exact == null && !isPronounForActiveChat) {
                    return StrategyResult.AmbiguousContact(
                        query = cleanContact,
                        matches = matches.take(5).map { "${it.name} (${it.number})" }
                    )
                }
                if (exact != null) {
                    resolvedName = exact.name
                    phoneDigits = normalizePhoneDigits(exact.number)
                }
            } else if (matches.size == 1) {
                resolvedName = matches.first().name
                phoneDigits = normalizePhoneDigits(matches.first().number)
            }
        } else if (cleanContact != null && !isPronounForActiveChat && !ContactCaller.hasContactsPermission(context)) {
            return StrategyResult.MissingContactsPermission
        }

        val appMatches = AppLauncher.findMatchingApps(context, "WhatsApp")
        val isDual = appMatches.size >= 2 || (appMatches.isNotEmpty() && AppLauncher.isDualAppEnabled(context, appMatches[0].packageName))
        if (isDual && appNumber == null && appMatches.size >= 2) {
            return StrategyResult.AmbiguousApp(resolvedName, appMatches.size)
        }

        val targetIndex = (appNumber ?: 1) - 1
        val targetApp = if (appMatches.isNotEmpty() && targetIndex in appMatches.indices) {
            appMatches[targetIndex]
        } else {
            appMatches.firstOrNull()
        }
        val chosenPackage = targetApp?.packageName ?: if (appNumber == 2) "com.whatsapp.w4b" else "com.whatsapp"

        val uris = ArrayList(images.map { it.uri })
        val intent = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).apply {
                putExtra(Intent.EXTRA_STREAM, uris.first())
            }
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            }
        }.apply {
            type = "image/*"
            setPackage(chosenPackage)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (!phoneDigits.isNullOrBlank()) {
                putExtra("jid", "$phoneDigits@s.whatsapp.net")
            }
            val clip = ClipData.newRawUri("Aura Images", uris.first())
            for (i in 1 until uris.size) {
                clip.addItem(ClipData.Item(uris[i]))
            }
            clipData = clip
        }

        for (uri in uris) {
            runCatching {
                context.grantUriPermission(chosenPackage, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }

        val launched = ActivityLauncherHelper.startActivitySafely(context, intent)
        if (!launched) {
            return StrategyResult.Error("WhatsApp share sheet open nahi ho paaya. Check karein ki WhatsApp installed hai.")
        }

        val uiOutcome = WhatsAppUiAutomator.verifyAndCompleteShare(
            contactName = resolvedName,
            resolvedPhoneDigits = phoneDigits,
            imageCount = uris.size,
            autoConfirmSend = confirmed
        )

        return StrategyResult.SentOrReady(
            sent = uiOutcome.sent,
            message = uiOutcome.message,
            recipientName = resolvedName,
            imageCount = uris.size
        )
    }

    fun isPronounReference(rawContact: String?): Boolean {
        val clean = rawContact?.trim()?.lowercase(java.util.Locale.ROOT).orEmpty()
        return clean.isBlank() || clean in setOf(
            "current", "this", "this chat", "current chat", "isko", "is chat",
            "ise", "yahan", "inhe", "unhe", "ispar", "is par", "active", "active chat"
        )
    }

    /** Reads the currently open WhatsApp chat header title from Accessibility so 'isko photo/msg bhej de' auto-targets the active chat. */
    fun detectActiveWhatsAppChatTitle(): String? {
        val svc = AutomationAccessibilityService.instance ?: return null
        val root = svc.getActiveRootNode(forceRefresh = true) ?: return null
        val pkg = root.packageName?.toString()?.lowercase(java.util.Locale.ROOT).orEmpty()
        if (!pkg.contains("whatsapp")) return null
        val q = ArrayDeque<android.view.accessibility.AccessibilityNodeInfo>()
        q.add(root)
        var scanned = 0
        var headerCandidate: String? = null
        var hasComposer = false
        val rect = android.graphics.Rect()
        while (q.isNotEmpty() && scanned < 120) {
            val n = q.removeFirst()
            scanned++
            val vid = n.viewIdResourceName?.lowercase(java.util.Locale.ROOT).orEmpty()
            val txt = n.text?.toString()?.trim().orEmpty()
            n.getBoundsInScreen(rect)
            if (vid.contains("entry") || vid.contains("composer")) hasComposer = true
            if ((vid.contains("conversation_contact_name") || (rect.top in 40..280 && n.isVisibleToUser && !n.isEditable && txt.length >= 2)) &&
                !txt.equals("WhatsApp", ignoreCase = true) &&
                !txt.equals("Chats", ignoreCase = true) &&
                !txt.equals("Navigate up", ignoreCase = true) &&
                !txt.contains("last seen", ignoreCase = true) &&
                !txt.equals("online", ignoreCase = true) &&
                !txt.equals("typing...", ignoreCase = true)
            ) {
                if (vid.contains("conversation_contact_name") || headerCandidate == null) {
                    headerCandidate = txt
                }
            }
            for (i in 0 until n.childCount.coerceAtMost(24)) {
                n.getChild(i)?.let { q.add(it) }
            }
        }
        return if (hasComposer) headerCandidate else null
    }

    private fun normalizePhoneDigits(rawNumber: String): String? {
        var digits = rawNumber.filter { it.isDigit() }
        if (digits.isBlank()) return null
        if (digits.length == 10) {
            digits = "91$digits"
        } else if (digits.startsWith("0") && digits.length == 11) {
            digits = "91" + digits.substring(1)
        }
        return digits
    }
}
