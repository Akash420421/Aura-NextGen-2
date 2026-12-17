package com.example.gemini

import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import android.widget.Toast
import com.example.gemini.data.adb.AdbConnectManager
import com.example.gemini.data.updater.PluginUpdateCheckWorker
import com.example.gemini.data.updater.UpdateCheckWorker
import com.telemetrydeck.sdk.TelemetryDeck
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

class AntiGemApplication : Application(), coil.ImageLoaderFactory, androidx.work.Configuration.Provider {
    /**
     * WorkManager sets itself up from this on its first use (its startup provider entry is removed in the manifest).
     * Android sometimes creates the app without running the startup providers first (seen when it started the
     * process only for the Automation accessibility service), and then the update-check scheduling in [onCreate]
     * crashed with "WorkManager is not initialized properly".
     */
    override val workManagerConfiguration: androidx.work.Configuration
        get() = androidx.work.Configuration.Builder().build()

    /**
     * Images that live on the bridge (a server's files, attachments) need the security header, which Coil's
     * default client does not send. Only requests to the bridge address get it.
     */
    override fun newImageLoader(): coil.ImageLoader {
        val client = okhttp3.OkHttpClient.Builder().proxySelector(com.example.gemini.data.remote.core.LocalDirectProxySelector)
            .addInterceptor { chain ->
                val req = chain.request()
                val bridge = com.example.gemini.data.preferences.AuthPreferences.currentBridgeHttpUrl.toHttpUrlOrNull()
                val sameServer = bridge != null && req.url.host == bridge.host && req.url.port == bridge.port
                chain.proceed(
                    if (sameServer) req.newBuilder()
                        .header(com.example.gemini.data.preferences.AuthPreferences.currentFramedHeader, "true")
                        .apply { com.example.gemini.data.preferences.AuthPreferences.edgeHeader()?.let { (n, v) -> header(n, v) } }
                        .build()
                    else req
                )
            }
            .build()
        return coil.ImageLoader.Builder(this)
            .okHttpClient(client)
            // decoded pictures kept for instant redraw: a share of the heap, not Coil's default quarter
            .memoryCache { coil.memory.MemoryCache.Builder(this).maxSizePercent(IMAGE_MEMORY_SHARE).build() }
            .build()
    }

    /**
     * Android is short of memory, or the app went to the background: drops what can be rebuilt without the user
     * noticing. The open chat keeps its parsed messages; other chats' parsed messages go, and the formatted-text / code
     * caches shrink.
     */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        @Suppress("DEPRECATION")
        val keep = when {
            level >= android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> 0.25f
            level == android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> 1f
            level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> 0.5f
            else -> return
        }
        com.example.gemini.ui.chat.ChatFeedCache.trimToCurrent()
        @Suppress("DEPRECATION")
        if (level == android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            com.example.gemini.ui.chat.ChatTails.onAppHidden()
        }
        if (keep < 1f) {
            com.example.gemini.ui.chat.ChatTails.trimMemory()
            com.example.gemini.ui.components.CodeBlockCache.trim(keep)
            com.example.gemini.ui.components.MarkdownTextCache.trim(keep)
        }
    }

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        // before anything can start WebView: the folder it keeps its data in, so an old Aura AI process that is stuck
        // closing (still holding WebView's lock) can't make WebView fail to start
        com.example.gemini.ui.browser.WebViewDataDir.choose(this)
    }

    @OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
    override fun onCreate() {
        // Compose 1.13 smart selection bug guard: off before any Compose code loads; plain select / copy stay.
        androidx.compose.foundation.ComposeFoundationFlags.isSmartSelectionEnabled = false
        super.onCreate()
        appContext = applicationContext
        if (CrashLogger.isCrashProcess(this)) return
        CrashLogger.install(this)
        // loads the saved server addresses, Remote mode and the SSH key into memory before anything connects
        val appAuthPrefs = com.example.gemini.data.preferences.AuthPreferences(this)
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
            runCatching { appAuthPrefs.ensureDefaultFontScaleOnce() }
        }
        runCatching { com.example.gemini.data.preferences.ReplyCostSetting.init(this) }
            .onFailure { CrashLogger.recordNonFatal(this, "ReplyCostSetting.init", it) }
        runCatching { com.example.gemini.data.preferences.JumpButtonSetting.init(this) }
            .onFailure { CrashLogger.recordNonFatal(this, "JumpButtonSetting.init", it) }
        runCatching { com.example.gemini.data.remote.core.hubws.HubTransport.init(this) }
            .onFailure { CrashLogger.recordNonFatal(this, "HubTransport.init", it) }
        runCatching { com.example.gemini.data.media.InlineMediaStore.init(this) }
            .onFailure { CrashLogger.recordNonFatal(this, "InlineMediaStore.init", it) }
        runCatching { com.example.gemini.theme.ThemeTerminal.init(this) }
            .onFailure { CrashLogger.recordNonFatal(this, "ThemeTerminal.init", it) }
        // permanent Light Porcelain theme before the first screen draws
        runCatching { com.example.gemini.theme.ThemeManager.init(this) }
            .onFailure { CrashLogger.recordNonFatal(this, "ThemeManager.init", it) }
        runCatching { UpdateCheckWorker.schedule(this) }
            .onFailure { CrashLogger.recordNonFatal(this, "UpdateCheckWorker.schedule", it) }
        runCatching { PluginUpdateCheckWorker.schedule(this) }
            .onFailure { CrashLogger.recordNonFatal(this, "PluginUpdateCheckWorker.schedule", it) }
        // Reconnects adb when Wireless debugging turns back on (it gets a new port every time)
        runCatching { AdbConnectManager.init(this) }
            .onFailure { CrashLogger.recordNonFatal(this, "AdbConnectManager.init", it) }
        runCatching { com.example.gemini.data.ssh.SshSessionFactory.init(this) }
            .onFailure { CrashLogger.recordNonFatal(this, "SshSessionFactory.init", it) }
        runCatching { com.example.gemini.data.pc.PcConnect.init(this) }
            .onFailure { CrashLogger.recordNonFatal(this, "PcConnect.init", it) }
        runCatching { com.example.gemini.data.render.RenderBundle.init(this) }
            .onFailure { CrashLogger.recordNonFatal(this, "RenderBundle.init", it) }
        runCatching { com.example.gemini.data.automation.AuraContactsManager.init(this) }
            .onFailure { CrashLogger.recordNonFatal(this, "AuraContactsManager.init", it) }
        runCatching { com.example.gemini.data.jarvis.JarvisPreferences.init(this) }
            .onFailure { CrashLogger.recordNonFatal(this, "JarvisPreferences.init", it) }
        runCatching { com.example.gemini.data.live.VoskModelManager.init(this) }
            .onFailure { CrashLogger.recordNonFatal(this, "VoskModelManager.init", it) }
        runCatching { com.example.gemini.data.memory.AuraMemoryV2.init(this) }
            .onFailure { CrashLogger.recordNonFatal(this, "AuraMemoryV2.init", it) }
        runCatching { com.example.gemini.data.memory.AgentMemory.init(this) }
            .onFailure { CrashLogger.recordNonFatal(this, "AgentMemory.init", it) }
        runCatching { com.example.gemini.data.website.WebsiteDiscoverySession.init(this) }
            .onFailure { CrashLogger.recordNonFatal(this, "WebsiteDiscoverySession.init", it) }
        runCatching { com.example.gemini.data.remote.CustomSlashCommands.init(this) }
            .onFailure { CrashLogger.recordNonFatal(this, "CustomSlashCommands.init", it) }
        runCatching { com.example.gemini.data.prompt.BundledSkills.installAllAsync(this) }
            .onFailure { CrashLogger.recordNonFatal(this, "BundledSkills.install", it) }
        runCatching {
            val prefs = getSharedPreferences("aura_a11y_prefs", Context.MODE_PRIVATE)
            val a11yRunning = com.example.gemini.data.automation.AutomationAccessibilityService.instance != null
            val a11yEnabled = com.example.gemini.data.automation.AndroidAutomation.isServiceEnabledInSettings(this)
            val lastUnbindAt = prefs.getLong("last_unbind_at_ms", 0L)
            val withinGrace = lastUnbindAt > 0L && (System.currentTimeMillis() - lastUnbindAt) <= 8_000L
            if (!a11yRunning && a11yEnabled && !withinGrace) {
                com.example.gemini.data.automation.AutomationAccessibilityService.postWatchdogNotification(
                    context = this,
                    title = "Aura AI Automation Restart Needed",
                    message = "Accessibility Service restart chahiye. Tap karo aur OFF karke dubara ON karein."
                )
            }
            if (com.example.gemini.data.automation.AndroidAutomation.hasDuplicateEntries(this)) {
                if (!prefs.getBoolean("duplicate_a11y_toast_shown", false)) {
                    prefs.edit().putBoolean("duplicate_a11y_toast_shown", true).apply()
                    Toast.makeText(
                        this,
                        "Accessibility me duplicate entries hain — pehle OFF karo, phir ON karo.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }.onFailure { CrashLogger.recordNonFatal(this, "AccessibilityWatchdog.check", it) }
        // the cloud project new Antigravity chats start in (Remote Agents), before the first chat is created
        runCatching { com.example.gemini.data.agent.agy.AgyCloud.init(this) }
            .onFailure { CrashLogger.recordNonFatal(this, "AgyCloud.init", it) }
        // ADB / Shizuku / root: what Android Automation uses, and Shizuku's binder listeners
        runCatching { com.example.gemini.data.adb.DeviceAccess.init(this) }
            .onFailure { CrashLogger.recordNonFatal(this, "DeviceAccess.init", it) }
        // Forks build with their own key, so only official release APKs report real usage.
        if (!BuildConfig.DEBUG && !isOfficialRelease()) {
            Toast.makeText(
                this,
                "Unofficial build: analytics disabled. Developer: set your own TelemetryDeck app ID and RELEASE_CERT_SHA256 in AntiGemApplication.kt.",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        TelemetryDeck.start(
            this,
            TelemetryDeck.Builder()
                .appID("D98008E6-EEE4-4BBC-97A2-E3790251AECF")
                .namespace("com.santoshkurmi")
                .defaultUser(SimpleTelemetryId.getUniqueUserId(this))
                .testMode(BuildConfig.DEBUG)
                .showDebugLogs(BuildConfig.DEBUG)
                .sendNewSessionBeganSignal(true)
        )

    }

    private fun isOfficialRelease(): Boolean = runCatching {
        val signatures: Array<Signature>? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val info = packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo ?: return false
            if (info.hasMultipleSigners()) info.apkContentsSigners else info.signingCertificateHistory
        } else {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNATURES).signatures
        }
        signatures.orEmpty().any { sig ->
            MessageDigest.getInstance("SHA-256").digest(sig.toByteArray())
                .joinToString("") { "%02X".format(it) } == RELEASE_CERT_SHA256
        }
    }.getOrDefault(false)

    companion object {
        @Volatile
        var appContext: Context? = null
            private set

        // SHA-256 of the release.jks certificate (alias "antigem"). Public, safe to commit.
        const val RELEASE_CERT_SHA256 = "CCF2C681063BA941641519E4EAC7F024E92880CCD06EED5070DAA9717380F315"
    }
}

/** Share of the app's memory class Coil may use for decoded images (its default is 0.25). */
private const val IMAGE_MEMORY_SHARE = 0.15
