package com.example.gemini.ui.settings

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import android.util.Base64
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AccountCircle
import androidx.compose.material.icons.outlined.Groups
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.gemini.data.remote.AgyHubClient
import com.example.gemini.theme.QuotaGreen
import com.example.gemini.ui.agents.AgentStatusEntry
import com.example.gemini.ui.components.AppToastHelper
import com.example.gemini.ui.components.ChatToastType
import com.example.gemini.ui.components.ClaudeAccent
import com.example.gemini.ui.components.bouncyVerticalScroll
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * Encrypted BYOK store for "Custom Provider" under "Your Agent"
 * (modeled directly on AntiGem v3's AgyProvider: Android Keystore AES/GCM + AtomicFile in noBackupFilesDir).
 * Plaintext API keys are never persisted to SharedPreferences or logged.
 */
object AgyCustomProviderPrefs {
    private const val KEYSTORE_ALIAS = "aura.agy.custom_provider"
    private const val FILE_NAME = "agy-custom-provider.json"

    private var file: AtomicFile? = null
    private var ciphertext: String = ""

    var enabled by mutableStateOf(false)
        private set
    var providerKind by mutableStateOf("GEMINI")
        private set
    var baseUrl by mutableStateOf("")
        private set
    var modelName by mutableStateOf("")
        private set
    var hasSavedKey by mutableStateOf(false)
        private set

    @Synchronized
    fun init(context: Context) {
        if (file != null) return
        val storeFile = AtomicFile(File(context.applicationContext.noBackupFilesDir, FILE_NAME))
        file = storeFile
        runCatching {
            val data = JSONObject(storeFile.readFully().decodeToString())
            ciphertext = data.optString("key", "")
            enabled = data.optBoolean("enabled", false)
            providerKind = data.optString("kind", "GEMINI").ifBlank { "GEMINI" }
            baseUrl = data.optString("base_url", "")
            modelName = data.optString("model", "")
            hasSavedKey = ciphertext.isNotBlank()
        }
    }

    private fun secretKey(create: Boolean): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEYSTORE_ALIAS, null) as? SecretKey)?.let { return it }
        check(create)
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(
                    KEYSTORE_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build()
            )
            generateKey()
        }
    }

    private fun encrypt(value: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey(true))
        return Base64.encodeToString(cipher.iv + cipher.doFinal(value.encodeToByteArray()), Base64.NO_WRAP)
    }

    private fun persist(keyCipher: String, isEnabled: Boolean, kind: String, url: String, model: String) {
        val target = file ?: return
        val payload = JSONObject()
            .put("key", keyCipher)
            .put("enabled", isEnabled)
            .put("kind", kind)
            .put("base_url", url)
            .put("model", model)
            .toString()
            .encodeToByteArray()
        val out = target.startWrite()
        try {
            out.write(payload)
            target.finishWrite(out)
        } catch (err: Exception) {
            target.failWrite(out)
            throw err
        }
        ciphertext = keyCipher
    }

    fun save(context: Context, kind: String, url: String, model: String, apiKeyInput: String): Boolean {
        init(context)
        val trimmedUrl = url.trim()
        val trimmedModel = model.trim()
        val trimmedKey = apiKeyInput.trim()
        return runCatching {
            val nextCipher = if (trimmedKey.isNotEmpty()) encrypt(trimmedKey) else ciphertext
            persist(nextCipher, enabled, kind, trimmedUrl, trimmedModel)
            providerKind = kind
            baseUrl = trimmedUrl
            modelName = trimmedModel
            hasSavedKey = nextCipher.isNotBlank()
            true
        }.getOrDefault(false)
    }

    fun updateEnabled(context: Context, value: Boolean) {
        init(context)
        runCatching {
            persist(ciphertext, value, providerKind, baseUrl, modelName)
            enabled = value
        }
    }

    fun clear(context: Context) {
        init(context)
        runCatching { file?.delete() }
        ciphertext = ""
        enabled = false
        providerKind = "GEMINI"
        baseUrl = ""
        modelName = ""
        hasSavedKey = false
    }
}

/**
 * Dedicated "Your Account" page under "Your Agent" — clean status card with zero overlapping text.
 */
@Composable
internal fun AuraAgyAccountPage(
    entry: AgentStatusEntry?,
    auth: AgyHubClient.AgyAuthInfo,
    cardBg: Color,
    cardBorder: BorderStroke,
    onOpenSavedAccounts: () -> Unit
) {
    val isSignedIn = auth.isLoggedIn
    val primaryName = auth.displayName.ifBlank { auth.fullName }.ifBlank { auth.username }.ifBlank {
        if (isSignedIn) "Signed In" else "Not Signed In"
    }
    val secondaryEmail = auth.email.ifBlank { if (isSignedIn) "Active session" else "Sign in from Saved Accounts" }
    val tierText = auth.userTier.takeIf { it.isNotBlank() }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .bouncyVerticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = cardBg,
            border = cardBorder,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                            .background(ClaudeAccent.copy(alpha = 0.14f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.AccountCircle,
                            contentDescription = null,
                            tint = ClaudeAccent,
                            modifier = Modifier.size(26.dp)
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = primaryName,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = secondaryEmail,
                            fontSize = 12.5.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Box(
                        modifier = Modifier
                            .size(9.dp)
                            .clip(CircleShape)
                            .background(if (isSignedIn) QuotaGreen else Color(0xFF9CA3AF))
                    )
                }

                if (tierText != null || entry != null) {
                    HorizontalDivider(
                        thickness = 0.6.dp,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)
                    )
                    if (tierText != null) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Plan", fontSize = 12.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(
                                tierText,
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }

                Button(
                    onClick = onOpenSavedAccounts,
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = ClaudeAccent, contentColor = Color.White),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Outlined.Groups, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Manage Saved Accounts", fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

/**
 * Dedicated "Custom Provider" BYOK page under "Your Agent" (modeled after AntiGem v3's AgyProviderPage).
 */
@Composable
internal fun AuraAgyProviderPage(
    cardBg: Color,
    cardBorder: BorderStroke
) {
    val context = LocalContext.current
    LaunchedEffect(context) { AgyCustomProviderPrefs.init(context) }

    val enabled = AgyCustomProviderPrefs.enabled
    val savedKind = AgyCustomProviderPrefs.providerKind
    val savedUrl = AgyCustomProviderPrefs.baseUrl
    val savedModel = AgyCustomProviderPrefs.modelName
    val hasSavedKey = AgyCustomProviderPrefs.hasSavedKey

    var kind by remember(savedKind) { mutableStateOf(savedKind) }
    var baseUrl by remember(savedUrl) { mutableStateOf(savedUrl) }
    var model by remember(savedModel) { mutableStateOf(savedModel) }
    var apiKey by remember { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .bouncyVerticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = cardBg,
            border = cardBorder,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Outlined.Key, contentDescription = null, tint = ClaudeAccent, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(10.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Use Custom Provider",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = if (enabled) "Encrypted key saved & enabled" else "Using default signed-in account",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Switch(
                        checked = enabled,
                        enabled = hasSavedKey || enabled,
                        onCheckedChange = {
                            AgyCustomProviderPrefs.updateEnabled(context, it)
                            AppToastHelper.showToast(
                                if (it) "Custom provider enabled" else "Switched to default account",
                                ChatToastType.SUCCESS
                            )
                        },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = ClaudeAccent,
                            checkedTrackColor = ClaudeAccent.copy(alpha = 0.35f)
                        )
                    )
                }
                Text(
                    text = "Keys are encrypted with Android Keystore (AES-GCM). Live daemon routing activates once the bridge binary supports --agy-provider-socket.",
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        Surface(
            shape = RoundedCornerShape(18.dp),
            color = cardBg,
            border = cardBorder,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "Provider Configuration",
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface
                )

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("GEMINI" to "Gemini API", "OPENAI" to "OpenAI-Compatible").forEach { (id, label) ->
                        val selected = kind == id
                        FilterChip(
                            selected = selected,
                            onClick = { kind = id },
                            label = { Text(label, fontSize = 12.5.sp) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = ClaudeAccent.copy(alpha = 0.14f),
                                selectedLabelColor = ClaudeAccent
                            )
                        )
                    }
                }

                OutlinedTextField(
                    value = baseUrl,
                    onValueChange = { baseUrl = it },
                    label = { Text("Base URL (optional)") },
                    placeholder = { Text(if (kind == "GEMINI") "https://generativelanguage.googleapis.com" else "https://api.openai.com/v1") },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = model,
                    onValueChange = { model = it },
                    label = { Text("Default model (optional)") },
                    placeholder = { Text(if (kind == "GEMINI") "gemini-2.5-pro" else "gpt-4o") },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = apiKey,
                    onValueChange = { apiKey = it },
                    label = { Text(if (hasSavedKey) "Replace API key" else "API key") },
                    placeholder = { if (hasSavedKey) Text("•••••••• (saved encrypted)") },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                    modifier = Modifier.fillMaxWidth()
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)
                ) {
                    if (hasSavedKey || savedUrl.isNotBlank() || savedModel.isNotBlank()) {
                        TextButton(onClick = {
                            AgyCustomProviderPrefs.clear(context)
                            baseUrl = ""
                            model = ""
                            apiKey = ""
                            AppToastHelper.showToast("Custom provider cleared", ChatToastType.INFO)
                        }) {
                            Text("Remove", color = Color.Red)
                        }
                    }
                    val canSave = apiKey.trim().isNotEmpty() || hasSavedKey
                    Button(
                        onClick = {
                            val ok = AgyCustomProviderPrefs.save(context, kind, baseUrl, model, apiKey)
                            if (ok) {
                                apiKey = ""
                                AppToastHelper.showToast("Custom provider saved (encrypted)", ChatToastType.SUCCESS)
                            } else {
                                AppToastHelper.showToast("Failed to save encrypted key", ChatToastType.ERROR)
                            }
                        },
                        enabled = canSave,
                        shape = RoundedCornerShape(10.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = ClaudeAccent, contentColor = Color.White)
                    ) {
                        Text("Save", fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}
