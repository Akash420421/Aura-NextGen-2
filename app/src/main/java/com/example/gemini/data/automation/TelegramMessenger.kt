package com.example.gemini.data.automation

import android.content.Context
import android.content.Intent
import android.net.Uri

/**
 * Opens direct Telegram chats using phone-number deep links
 * (`tg://resolve?phone=<digits>` with `https://t.me/+<digits>` fallback)
 * without needing Telegram search bar automation or Android READ_CONTACTS
 * for contacts already saved in AuraContactsManager.
 */
object TelegramMessenger {

    sealed class OpenResult {
        data class Success(val contactName: String, val phoneNumber: String, val appName: String) : OpenResult()
        data class ContactNotFound(val name: String) : OpenResult()
        data class MultipleContactsFound(val name: String, val matches: List<String>) : OpenResult()
        object MissingPermission : OpenResult()
        data class Error(val reason: String) : OpenResult()
    }

    private val TELEGRAM_PACKAGES = listOf(
        "org.telegram.messenger",
        "org.telegram.messenger.web",
        "org.telegram.plus",
        "nekox.messenger",
        "org.thunderdog.challegram"
    )

    private fun isRawPhoneInput(raw: String): Boolean {
        val trimmed = raw.trim()
        val digits = trimmed.filter { it.isDigit() }
        return digits.length >= 7 && trimmed.all { it.isDigit() || it == '+' || it == ' ' || it == '-' || it == '(' || it == ')' }
    }

    private fun findTelegramPackage(context: Context): Pair<String, String>? {
        val pm = context.packageManager
        for (pkg in TELEGRAM_PACKAGES) {
            val info = runCatching { pm.getApplicationInfo(pkg, 0) }.getOrNull() ?: continue
            val label = runCatching { pm.getApplicationLabel(info).toString() }.getOrDefault("Telegram")
            return pkg to label
        }
        val fuzzy = AppLauncher.findMatchingApps(context, "Telegram").firstOrNull()
        return fuzzy?.let { it.packageName to it.label }
    }

    fun openChat(context: Context, recipientName: String): OpenResult {
        val trimmed = recipientName.trim()
        if (trimmed.isEmpty()) return OpenResult.ContactNotFound(recipientName)

        val (displayName, phoneDigits) = if (isRawPhoneInput(trimmed)) {
            val digits = AuraContactsManager.normalizePhoneDigitsForDeepLink(trimmed)
            if (digits.isEmpty()) return OpenResult.Error("No valid phone number digits for $trimmed.")
            trimmed to digits
        } else {
            val matches = ContactCaller.findMatches(context, trimmed)
            if (matches.isEmpty()) {
                return if (!ContactCaller.hasContactsPermission(context)) {
                    OpenResult.MissingPermission
                } else {
                    OpenResult.ContactNotFound(trimmed)
                }
            }
            if (matches.size > 1 && matches.none { it.name.equals(trimmed, ignoreCase = true) }) {
                return OpenResult.MultipleContactsFound(trimmed, matches.map { "${it.name} (${it.number})" })
            }
            val targetContact = matches.firstOrNull { it.name.equals(trimmed, ignoreCase = true) } ?: matches.first()
            val savedCustom = AuraContactsManager.findCustomMatch(targetContact.name)
            if (savedCustom != null && !savedCustom.isTelegram) {
                return OpenResult.Error("Telegram is disabled for ${savedCustom.name} in Aura Contacts.")
            }
            val digits = AuraContactsManager.normalizePhoneDigitsForDeepLink(targetContact.number)
            if (digits.isEmpty()) {
                return OpenResult.Error("No valid phone number digits for ${targetContact.name}.")
            }
            targetContact.name to digits
        }

        val tgApp = findTelegramPackage(context)
        val urls = listOf(
            AuraContactsManager.buildTelegramDirectUrl(phoneDigits, preferHttps = false),
            AuraContactsManager.buildTelegramDirectUrl(phoneDigits, preferHttps = true)
        ).filterNotNull()

        // First try launching scoped directly to installed Telegram package
        if (tgApp != null) {
            val (pkg, label) = tgApp
            for (url in urls) {
                val ok = try {
                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                        setPackage(pkg)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    }
                    ActivityLauncherHelper.startActivitySafely(context, intent)
                    true
                } catch (_: Exception) {
                    false
                }
                if (ok) return OpenResult.Success(displayName, phoneDigits, label)
            }
        }

        // Unscoped fallback (handles alternate Telegram forks or browser handoff)
        for (url in urls) {
            val ok = try {
                val fallback = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                ActivityLauncherHelper.startActivitySafely(context, fallback)
                true
            } catch (_: Exception) {
                false
            }
            if (ok) return OpenResult.Success(displayName, phoneDigits, tgApp?.second ?: "Telegram")
        }

        return OpenResult.Error("Could not open Telegram chat. Is Telegram installed on your device?")
    }
}
