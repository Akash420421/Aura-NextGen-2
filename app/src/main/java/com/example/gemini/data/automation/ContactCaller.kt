package com.example.gemini.data.automation

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import com.example.gemini.data.actions.whatsapp.WhatsAppChatVerifier
import java.util.Locale

/**
 * Lets Jarvis place phone calls by spoken contact name or raw phone number.
 */
object ContactCaller {

    data class Contact(val name: String, val number: String)

    fun hasContactsPermission(context: Context): Boolean = hasPermission(context, Manifest.permission.READ_CONTACTS)

    fun isSelfReference(raw: String): Boolean = WhatsAppChatVerifier.isSelfReference(raw)

    private fun phoneTail(raw: String): String {
        val digits = raw.filter { it.isDigit() }
        return if (digits.length > 10) digits.takeLast(10) else digits
    }

    /**
     * Reads the user's own phone number(s) from the Contacts profile + telephony line when available.
     * Used only to stop "message Akash" accidentally resolving to the user's own self-chat.
     */
    @Suppress("DEPRECATION")
    fun getSelfPhoneTails(context: Context): Set<String> {
        val tails = mutableSetOf<String>()
        if (hasPermission(context, Manifest.permission.READ_CONTACTS)) {
            val resolver = context.contentResolver
            val profileRawIds = mutableListOf<Long>()
            runCatching {
                resolver.query(
                    ContactsContract.Profile.CONTENT_RAW_CONTACTS_URI,
                    arrayOf(ContactsContract.RawContacts._ID),
                    null,
                    null,
                    null
                )?.use { cursor ->
                    while (cursor.moveToNext()) {
                        profileRawIds.add(cursor.getLong(0))
                    }
                }
            }
            for (rawId in profileRawIds) {
                runCatching {
                    resolver.query(
                        ContactsContract.Data.CONTENT_URI,
                        arrayOf(ContactsContract.Data.DATA1),
                        "${ContactsContract.Data.RAW_CONTACT_ID} = ? AND ${ContactsContract.Data.MIMETYPE} = ?",
                        arrayOf(rawId.toString(), ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE),
                        null
                    )?.use { cursor ->
                        while (cursor.moveToNext()) {
                            val number = cursor.getString(0)?.trim().orEmpty()
                            val tail = phoneTail(number)
                            if (tail.length >= 7) tails.add(tail)
                        }
                    }
                }
            }
        }
        runCatching {
            val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
            val line = tm?.line1Number.orEmpty()
            val tail = phoneTail(line)
            if (tail.length >= 7) tails.add(tail)
        }
        return tails
    }

    fun isSelfPhoneNumber(context: Context, phoneNumber: String?): Boolean {
        val tail = phoneTail(phoneNumber.orEmpty())
        if (tail.length < 7) return false
        return tail in getSelfPhoneTails(context)
    }

    sealed class CallResult {
        data class Success(val contact: Contact) : CallResult()
        data class NoMatch(val query: String) : CallResult()
        data class MultipleMatches(val query: String, val matches: List<Contact>) : CallResult()
        object MissingContactsPermission : CallResult()
        object MissingCallPermission : CallResult()
        object CallFailed : CallResult()
    }

    private fun hasPermission(context: Context, permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    private fun cleanQueryString(raw: String): String {
        var q = raw.trim().lowercase(Locale.ROOT)
        val prefixes = listOf(
            "message ", "send message to ", "send whatsapp to ", "send telegram to ",
            "whatsapp ", "telegram ", "open contact ", "open ",
            "call ", "phone ", "dial ", "contact ", "to ", "my ", "please ", "karo ", "lagao ", "bhejo "
        )
        val suffixes = listOf(
            " ko message bhejo", " ko whatsapp karo", " ko telegram karo", " ko call karo", " ko call lagao", " ko phone karo",
            " ko message karo", " ko message", " ko whatsapp", " ko telegram", " ko call", " ko phone", " ke paas",
            " ko", " ji", " bhai", " bhaiya", " sir", " beta", " madam", " didi", " uncle", " aunty"
        )
        var changed = true
        while (changed) {
            changed = false
            for (prefix in prefixes) {
                if (q.startsWith(prefix)) {
                    q = q.removePrefix(prefix).trim()
                    changed = true
                }
            }
            for (suffix in suffixes) {
                if (q.endsWith(suffix)) {
                    q = q.removeSuffix(suffix).trim()
                    changed = true
                }
            }
        }
        return q
    }

    fun findMatches(context: Context, spokenName: String): List<Contact> {
        AuraContactsManager.init(context)
        val cleanQuery = cleanQueryString(spokenName)
        if (cleanQuery.isEmpty()) return emptyList()

        // 1. Check Custom Contacts first (Nicknames & Custom numbers take priority!)
        val customMatch = AuraContactsManager.findCustomMatch(cleanQuery)
        if (customMatch != null) {
            if (!isSelfReference(cleanQuery) && isSelfPhoneNumber(context, customMatch.number)) {
                return emptyList()
            }
            return listOf(Contact(customMatch.name, customMatch.number))
        }

        if (!hasPermission(context, Manifest.permission.READ_CONTACTS)) return emptyList()

        val rawCleanQuery = cleanQuery.replace(Regex("[^a-z0-9]"), "")

        val allContacts = mutableListOf<Contact>()
        val resolver = context.contentResolver
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER
        )

        try {
            resolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                projection,
                null,
                null,
                null
            )?.use { cursor ->
                val nameIdx = cursor.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val numberIdx = cursor.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.NUMBER)
                while (cursor.moveToNext()) {
                    val name = cursor.getString(nameIdx) ?: continue
                    val number = cursor.getString(numberIdx) ?: continue
                    if (name.isNotBlank() && number.isNotBlank()) {
                        allContacts.add(Contact(name.trim(), number.trim()))
                    }
                }
            }
        } catch (e: Exception) {
            android.util.Log.e("ContactCaller", "Contact query failed", e)
        }

        if (allContacts.isEmpty()) return emptyList()

        val distinctContactsRaw = allContacts.distinctBy { it.number.filter(Char::isDigit) }
        val allowSelf = isSelfReference(cleanQuery)
        val selfTails = if (allowSelf) emptySet() else getSelfPhoneTails(context)
        val distinctContacts = if (selfTails.isEmpty()) {
            distinctContactsRaw
        } else {
            distinctContactsRaw.filterNot { contact ->
                val tail = phoneTail(contact.number)
                tail.length >= 7 && tail in selfTails
            }
        }
        if (distinctContacts.isEmpty()) return emptyList()

        val aliases = when (cleanQuery) {
            "mom", "mum", "mummy", "mother", "maa", "ammi" -> setOf("mom", "mum", "mummy", "mother", "maa", "ammi", "mommy")
            "dad", "daddy", "father", "papa", "abbu" -> setOf("dad", "daddy", "father", "papa", "abbu", "baba")
            else -> emptySet()
        }
        if (aliases.isNotEmpty()) {
            val aliasMatches = distinctContacts.filter { contact ->
                contact.name.lowercase(Locale.ROOT).split(Regex("[^\\p{L}\\p{N}]+"))
                    .any { token -> token in aliases }
            }
            if (aliasMatches.isNotEmpty()) return aliasMatches
        }

        val exactMatches = distinctContacts.filter { it.name.lowercase(Locale.ROOT) == cleanQuery }
        if (exactMatches.isNotEmpty()) return exactMatches

        val alphaMatches = distinctContacts.filter {
            it.name.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]"), "") == rawCleanQuery
        }
        if (alphaMatches.isNotEmpty()) return alphaMatches

        if (cleanQuery.length >= 2) {
            val startsWithMatches = distinctContacts.filter {
                it.name.lowercase(Locale.ROOT).startsWith(cleanQuery)
            }
            if (startsWithMatches.isNotEmpty()) return startsWithMatches
        }

        val exactWordMatches = distinctContacts.filter { c ->
            val words = c.name.lowercase(Locale.ROOT).split(Regex("[^a-z0-9]+")).filter { it.isNotBlank() }
            words.any { word -> word == cleanQuery }
        }
        if (exactWordMatches.isNotEmpty()) return exactWordMatches

        if (cleanQuery.length >= 3) {
            val wordStartsWithMatches = distinctContacts.filter { c ->
                val words = c.name.lowercase(Locale.ROOT).split(Regex("[^a-z0-9]+")).filter { it.isNotBlank() }
                words.any { word -> word.startsWith(cleanQuery) }
            }
            if (wordStartsWithMatches.isNotEmpty()) return wordStartsWithMatches
        }

        val queryWords = cleanQuery.split(Regex("\\s+")).filter { it.length >= 3 }
        if (queryWords.isNotEmpty()) {
            val queryWordMatches = distinctContacts.filter { c ->
                val contactWords = c.name.lowercase(Locale.ROOT).split(Regex("[^a-z0-9]+")).filter { it.length >= 3 }
                contactWords.any { cWord -> queryWords.contains(cWord) }
            }
            if (queryWordMatches.isNotEmpty()) return queryWordMatches
        }

        return emptyList()
    }

    fun callContact(context: Context, spokenName: String): CallResult {
        if (!hasPermission(context, Manifest.permission.READ_CONTACTS)) return CallResult.MissingContactsPermission
        if (!hasPermission(context, Manifest.permission.CALL_PHONE)) return CallResult.MissingCallPermission

        val rawInput = spokenName.trim()
        if (rawInput.isEmpty()) return CallResult.NoMatch(spokenName)

        val digitsOnly = rawInput.filter { it.isDigit() || it == '+' }
        if (digitsOnly.length >= 3 && rawInput.all { it.isDigit() || it == '+' || it == ' ' || it == '-' || it == '(' || it == ')' }) {
            return placeCall(context, Contact(rawInput, digitsOnly))
        }

        val matches = findMatches(context, spokenName)
        if (matches.isEmpty()) {
            return CallResult.NoMatch(spokenName)
        }

        val distinctNames = matches.map { it.name.lowercase(Locale.ROOT) }.distinct()
        if (distinctNames.size > 1) {
            val cleanQ = cleanQueryString(spokenName)
            val singleExact = matches.firstOrNull { it.name.lowercase(Locale.ROOT) == cleanQ }
            if (singleExact != null) {
                return placeCall(context, singleExact)
            }
            return CallResult.MultipleMatches(spokenName, matches)
        }

        return placeCall(context, matches.first())
    }

    private fun placeCall(context: Context, target: Contact): CallResult {
        return try {
            val intent = Intent(Intent.ACTION_CALL, Uri.parse("tel:${Uri.encode(target.number)}")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ActivityLauncherHelper.startActivitySafely(context, intent)
            CallResult.Success(target)
        } catch (e: Exception) {
            android.util.Log.e("ContactCaller", "Failed to place call to ${target.name}", e)
            CallResult.CallFailed
        }
    }
}
