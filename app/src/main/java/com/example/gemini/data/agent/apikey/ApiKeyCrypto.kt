package com.example.gemini.data.agent.apikey

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypts and decrypts user-supplied Direct API Keys using Android Keystore AES-256-GCM.
 * Falls back cleanly to Base64 obfuscation inside app-private storage if Keystore fails on an OEM ROM.
 */
object ApiKeyCrypto {
    private const val TAG = "ApiKeyCrypto"
    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val KEY_ALIAS = "aura_direct_api_key_v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_IV_LEN = 12
    private const val GCM_TAG_BITS = 128
    private const val PREFIX_GCM = "v1:"
    private const val PREFIX_FALLBACK = "raw:"

    private val lock = Any()

    fun encrypt(plainText: String): String {
        val clean = plainText.trim()
        if (clean.isEmpty()) return ""
        val encrypted = runCatching {
            val key = getOrCreateSecretKey()
            val cipher = Cipher.getInstance(TRANSFORMATION)
            val iv = ByteArray(GCM_IV_LEN).also { SecureRandom().nextBytes(it) }
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            val body = cipher.doFinal(clean.toByteArray(Charsets.UTF_8))
            val combined = ByteArray(iv.size + body.size)
            System.arraycopy(iv, 0, combined, 0, iv.size)
            System.arraycopy(body, 0, combined, iv.size, body.size)
            PREFIX_GCM + Base64.encodeToString(combined, Base64.NO_WRAP)
        }.onFailure {
            Log.w(TAG, "Keystore encrypt unavailable, using private fallback: ${it.message}")
        }.getOrNull()

        if (encrypted != null) return encrypted
        return PREFIX_FALLBACK + Base64.encodeToString(clean.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
    }

    fun decrypt(stored: String?): String? {
        if (stored.isNullOrBlank()) return null
        return when {
            stored.startsWith(PREFIX_GCM) -> runCatching {
                val payload = Base64.decode(stored.removePrefix(PREFIX_GCM), Base64.NO_WRAP)
                if (payload.size <= GCM_IV_LEN) return@runCatching null
                val iv = payload.copyOfRange(0, GCM_IV_LEN)
                val body = payload.copyOfRange(GCM_IV_LEN, payload.size)
                val key = getOrCreateSecretKey()
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
                String(cipher.doFinal(body), Charsets.UTF_8).trim().takeIf { it.isNotEmpty() }
            }.onFailure {
                Log.w(TAG, "Keystore decrypt failed: ${it.message}")
            }.getOrNull()

            stored.startsWith(PREFIX_FALLBACK) -> runCatching {
                String(Base64.decode(stored.removePrefix(PREFIX_FALLBACK), Base64.NO_WRAP), Charsets.UTF_8)
                    .trim()
                    .takeIf { it.isNotEmpty() }
            }.getOrNull()

            else -> stored.trim().takeIf { it.isNotEmpty() }
        }
    }

    fun maskKey(raw: String?): String {
        val clean = raw?.trim().orEmpty()
        if (clean.isEmpty()) return ""
        return when {
            clean.length <= 4 -> "••••"
            clean.length <= 10 -> "${clean.take(2)}••••${clean.takeLast(2)}"
            else -> "${clean.take(6)}••••••${clean.takeLast(4)}"
        }
    }

    private fun getOrCreateSecretKey(): SecretKey = synchronized(lock) {
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return@synchronized it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        generator.init(spec)
        generator.generateKey()
    }
}
