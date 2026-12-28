package com.example.gemini.data.automation

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Manages custom user-defined contacts with nicknames/aliases for WhatsApp and Phone calling.
 * Persists data to SharedPreferences in JSON format.
 */
object AuraContactsManager {

    private const val PREFS_NAME = "aura_custom_contacts"
    private const val KEY_CONTACTS = "contacts_json"

    data class ContactItem(
        val id: String = UUID.randomUUID().toString(),
        val name: String,
        val number: String,
        val aliases: List<String> = emptyList(),
        val isWhatsApp: Boolean = true,
        val isPhone: Boolean = true,
        val isTelegram: Boolean = true,
        val autoReplyEnabled: Boolean = false
    )

    private val _contacts = MutableStateFlow<List<ContactItem>>(emptyList())
    val contacts: StateFlow<List<ContactItem>> = _contacts.asStateFlow()

    private var prefs: SharedPreferences? = null

    fun init(context: Context) {
        if (prefs == null) {
            prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            loadContacts()
        }
    }

    private fun loadContacts() {
        val jsonStr = prefs?.getString(KEY_CONTACTS, null) ?: return
        try {
            val arr = JSONArray(jsonStr)
            val list = mutableListOf<ContactItem>()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val aliasesArr = obj.optJSONArray("aliases")
                val aliases = mutableListOf<String>()
                if (aliasesArr != null) {
                    for (j in 0 until aliasesArr.length()) {
                        aliases.add(aliasesArr.getString(j))
                    }
                }
                list.add(
                    ContactItem(
                        id = obj.optString("id", UUID.randomUUID().toString()),
                        name = obj.getString("name"),
                        number = obj.getString("number"),
                        aliases = aliases,
                        isWhatsApp = obj.optBoolean("isWhatsApp", true),
                        isPhone = obj.optBoolean("isPhone", true),
                        isTelegram = obj.optBoolean("isTelegram", true),
                        autoReplyEnabled = obj.optBoolean("autoReplyEnabled", false)
                    )
                )
            }
            _contacts.value = list
        } catch (e: Exception) {
            android.util.Log.e("AuraContactsManager", "Failed to load contacts", e)
        }
    }

    private fun saveContacts() {
        try {
            val arr = JSONArray()
            for (item in _contacts.value) {
                val obj = JSONObject().apply {
                    put("id", item.id)
                    put("name", item.name)
                    put("number", item.number)
                    put("isWhatsApp", item.isWhatsApp)
                    put("isPhone", item.isPhone)
                    put("isTelegram", item.isTelegram)
                    put("autoReplyEnabled", item.autoReplyEnabled)
                    val aliasesArr = JSONArray()
                    item.aliases.forEach { aliasesArr.put(it) }
                    put("aliases", aliasesArr)
                }
                arr.put(obj)
            }
            prefs?.edit()?.putString(KEY_CONTACTS, arr.toString())?.apply()
        } catch (e: Exception) {
            android.util.Log.e("AuraContactsManager", "Failed to save contacts", e)
        }
    }

    fun addContact(
        name: String,
        number: String,
        aliases: List<String>,
        isWhatsApp: Boolean = true,
        isPhone: Boolean = true,
        autoReplyEnabled: Boolean = false,
        isTelegram: Boolean = true
    ) {
        val newItem = ContactItem(
            name = name.trim(),
            number = number.trim(),
            aliases = aliases.map { it.trim() }.filter { it.isNotEmpty() },
            isWhatsApp = isWhatsApp,
            isPhone = isPhone,
            isTelegram = isTelegram,
            autoReplyEnabled = autoReplyEnabled
        )
        _contacts.value = _contacts.value + newItem
        saveContacts()
    }

    fun updateContact(
        id: String,
        name: String,
        number: String,
        aliases: List<String>,
        isWhatsApp: Boolean,
        isPhone: Boolean,
        autoReplyEnabled: Boolean = false,
        isTelegram: Boolean = true
    ) {
        _contacts.value = _contacts.value.map {
            if (it.id == id) {
                it.copy(
                    name = name.trim(),
                    number = number.trim(),
                    aliases = aliases.map { a -> a.trim() }.filter { a -> a.isNotEmpty() },
                    isWhatsApp = isWhatsApp,
                    isPhone = isPhone,
                    isTelegram = isTelegram,
                    autoReplyEnabled = autoReplyEnabled
                )
            } else it
        }
        saveContacts()
    }

    fun deleteContact(id: String) {
        _contacts.value = _contacts.value.filter { it.id != id }
        saveContacts()
    }

    fun upsertContact(
        name: String,
        number: String,
        aliases: List<String> = emptyList(),
        isWhatsApp: Boolean = true,
        isPhone: Boolean = true,
        autoReplyEnabled: Boolean = false,
        isTelegram: Boolean = true
    ): ContactItem {
        val cleanName = name.trim()
        val cleanNum = number.trim()
        val normDigits = cleanNum.filter { it.isDigit() }.let { d ->
            if (d.length > 10) d.takeLast(10) else d
        }
        val existing = _contacts.value.firstOrNull { item ->
            item.name.equals(cleanName, ignoreCase = true) ||
                (normDigits.length >= 7 && item.number.filter { it.isDigit() }.endsWith(normDigits))
        }
        return if (existing != null) {
            val mergedAliases = (existing.aliases + aliases)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinctBy { it.lowercase() }
            updateContact(
                id = existing.id,
                name = cleanName.ifBlank { existing.name },
                number = cleanNum.ifBlank { existing.number },
                aliases = mergedAliases,
                isWhatsApp = isWhatsApp,
                isPhone = isPhone,
                autoReplyEnabled = autoReplyEnabled,
                isTelegram = isTelegram
            )
            _contacts.value.first { it.id == existing.id }
        } else {
            val newItem = ContactItem(
                name = cleanName,
                number = cleanNum,
                aliases = aliases.map { it.trim() }.filter { it.isNotEmpty() },
                isWhatsApp = isWhatsApp,
                isPhone = isPhone,
                isTelegram = isTelegram,
                autoReplyEnabled = autoReplyEnabled
            )
            _contacts.value = _contacts.value + newItem
            saveContacts()
            newItem
        }
    }

    /**
     * Normalizes a saved or spoken phone number into E.164 digits without '+'.
     * Defaults bare 10-digit Indian numbers (and 11-digit 0-prefixed numbers) to country code 91.
     */
    fun normalizePhoneDigitsForDeepLink(rawNumber: String): String {
        val digits = rawNumber.filter { it.isDigit() }
        if (digits.length < 7) return ""
        return when {
            digits.length == 10 -> "91$digits"
            digits.startsWith("0") && digits.length == 11 -> "91${digits.substring(1)}"
            else -> digits
        }
    }

    /**
     * Direct WhatsApp chat deep link (`https://wa.me/<digits>` with optional prefilled text).
     */
    fun buildWhatsAppDirectUrl(rawNumber: String, encodedMessage: String = ""): String? {
        val digits = normalizePhoneDigitsForDeepLink(rawNumber)
        if (digits.isEmpty()) return null
        return if (encodedMessage.isNotBlank()) {
            "https://wa.me/$digits?text=$encodedMessage"
        } else {
            "https://wa.me/$digits"
        }
    }

    /**
     * Direct Telegram chat deep link by phone number.
     * Uses `tg://resolve?phone=<digits>` (in-app) or `https://t.me/+<digits>` (universal HTTPS).
     */
    fun buildTelegramDirectUrl(rawNumber: String, preferHttps: Boolean = false): String? {
        val digits = normalizePhoneDigitsForDeepLink(rawNumber)
        if (digits.isEmpty()) return null
        return if (preferHttps) "https://t.me/+$digits" else "tg://resolve?phone=$digits"
    }

    fun searchContacts(query: String? = null): List<ContactItem> {
        val q = query?.trim()?.lowercase().orEmpty()
        if (q.isBlank()) return _contacts.value
        val qDigits = q.filter { it.isDigit() }
        return _contacts.value.filter { item ->
            item.name.lowercase().contains(q) ||
                item.aliases.any { it.lowercase().contains(q) || q.contains(it.lowercase()) } ||
                item.number.lowercase().contains(q) ||
                (qDigits.length >= 4 && item.number.filter { it.isDigit() }.contains(qDigits))
        }
    }

    /**
     * Resolves matching contact from custom contacts by exact name, exact alias,
     * phone digits, or safe partial/word-boundary match (so short aliases like
     * "you" never falsely match "youtube").
     */
    fun findCustomMatch(query: String): ContactItem? {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return null
        val list = _contacts.value
        list.firstOrNull { it.name.trim().lowercase() == q }?.let { return it }
        list.firstOrNull { item ->
            item.aliases.any { it.trim().lowercase() == q }
        }?.let { return it }

        val qDigits = q.filter { it.isDigit() }
        if (qDigits.length >= 7 && q.all { it.isDigit() || it == '+' || it == ' ' || it == '-' || it == '(' || it == ')' }) {
            val normTail = if (qDigits.length > 10) qDigits.takeLast(10) else qDigits
            list.firstOrNull { item ->
                val itemDigits = item.number.filter { it.isDigit() }
                itemDigits.isNotEmpty() && itemDigits.endsWith(normTail)
            }?.let { return it }
        }

        if (q.length >= 2) {
            list.firstOrNull { item ->
                val nameLower = item.name.trim().lowercase()
                nameLower.startsWith(q) || nameLower.contains(q)
            }?.let { return it }
        }

        val queryWords = q.split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }.toSet()
        return list.firstOrNull { item ->
            item.aliases.any { rawAlias ->
                val alias = rawAlias.trim().lowercase()
                alias.length >= 3 && (alias in queryWords || q == alias)
            }
        }
    }

    /**
     * Matches an incoming WhatsApp sender title against Aura's custom saved contacts
     * using exact/normalized comparisons to avoid false auto-reply matches.
     */
    fun findAutoReplyContactMatch(senderDisplay: String): ContactItem? {
        val normSender = WhatsAppAutoReplyHelper.normalizeSenderKey(senderDisplay)
        if (normSender.isBlank()) return null
        return _contacts.value.firstOrNull { item ->
            val normName = WhatsAppAutoReplyHelper.normalizeSenderKey(item.name)
            normName == normSender ||
                item.aliases.any { alias ->
                    val normAlias = WhatsAppAutoReplyHelper.normalizeSenderKey(alias)
                    normAlias.isNotBlank() && normAlias == normSender
                }
        }
    }
}
