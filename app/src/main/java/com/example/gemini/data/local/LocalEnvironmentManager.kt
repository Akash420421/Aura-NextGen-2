package com.example.gemini.data.local

import android.app.ActivityManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.system.Os
import android.util.Log
import androidx.core.app.NotificationCompat
import com.example.gemini.R
import com.example.gemini.data.preferences.AuthPreferences
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.apache.commons.compress.archivers.ar.ArArchiveEntry
import org.apache.commons.compress.archivers.ar.ArArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipFile as CommonsZipFile
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import java.io.*
import java.text.DecimalFormat
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

data class LocalCommandResult(
    val exitCode: Int,
    val output: String,
    val durationMs: Long
)

data class DeviceHardwareInfo(
    val arch: String,
    val vaBits: Int?, // 39, 48, or null if unknown (N/A)
    val hasAtomics: Boolean?, // true, false, or null if unknown (N/A)
    val supportedAbis: List<String>
)

sealed class BootstrapSource {
    object Auto : BootstrapSource()
    object BaseMinimum : BootstrapSource()
    data class DirectUrl(val url: String) : BootstrapSource()
    data class LocalZipUri(val uri: android.net.Uri) : BootstrapSource()
}

object LocalEnvironmentManager {

    private const val TAG = "LocalEnvironmentManager"
    private const val BOOTSTRAP_VERSION = "2026.08"
    private const val UNPACK_RATIO = 3.2
    private const val ENV_LABEL = "the local Linux environment"
    // Minimum 10 MB required for a real Termux bootstrap archive
    private const val MIN_BOOTSTRAP_SIZE_BYTES = 10 * 1024 * 1024L

    const val HARDCODED_ROOTFS_URL = "https://github.com/Santoshkurmi/antigem/releases/download/rootfs-v1/bootrapz_2026-10-04.zip"
    const val HARDCODED_ROOTFS_TAG = "rootfs-v1"
    const val HARDCODED_ROOTFS_ASSET = "bootrapz_2026-10-04.zip"
    const val HARDCODED_ROOTFS_SIZE_BYTES = 350 * 1024 * 1024L

    const val UBUNTU_ROOTFS_URL = "https://github.com/termux/proot-distro/releases/download/v4.30.1/ubuntu-questing-aarch64-pd-v4.30.1.tar.xz"
    const val UBUNTU_ROOTFS_TAG = "v4.30.1"
    const val UBUNTU_ROOTFS_ASSET = "ubuntu-questing-aarch64-pd-v4.30.1.tar.xz"
    const val UBUNTU_ROOTFS_SIZE_BYTES = 35 * 1024 * 1024L

    private const val NOTIFICATION_CHANNEL_ID = "antigem_bootstrap_install"
    private const val NOTIFICATION_ID = 4096
    @Volatile
    private var lastNotificationTime = 0L

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .retryOnConnectionFailure(true)
        .build()

    private val _installerState = MutableStateFlow<LocalInstallerState>(LocalInstallerState.Idle)
    val installerState: StateFlow<LocalInstallerState> = _installerState.asStateFlow()

    private val _installerLogs = MutableStateFlow<List<String>>(emptyList())
    val installerLogs: StateFlow<List<String>> = _installerLogs.asStateFlow()

    private val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun setupInstallNotificationChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            if (notificationManager != null) {
                val channel = NotificationChannel(
                    NOTIFICATION_CHANNEL_ID,
                    "Rootfs Installation",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Shows progress while downloading and installing the Linux rootfs"
                    setShowBadge(false)
                }
                notificationManager.createNotificationChannel(channel)
            }
        }
    }

    private fun updateInstallNotification(
        context: Context,
        title: String,
        content: String,
        progress: Int, // 0..100, -1 for indeterminate, -2 to cancel
        ongoing: Boolean = true,
        force: Boolean = false
    ) {
        try {
            val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return

            if (progress == -2) {
                notificationManager.cancel(NOTIFICATION_ID)
                return
            }

            val now = System.currentTimeMillis()
            if (!force && now - lastNotificationTime < 1000) {
                return
            }
            lastNotificationTime = now

            setupInstallNotificationChannel(context)

            val builder = NotificationCompat.Builder(context, NOTIFICATION_CHANNEL_ID)
                .setContentTitle(title)
                .setContentText(content)
                .setSmallIcon(R.drawable.ic_aura_notification)
                .setOngoing(ongoing)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)

            if (progress in 0..100) {
                builder.setProgress(100, progress, false)
            } else if (progress == -1) {
                builder.setProgress(0, 0, true)
            }

            notificationManager.notify(NOTIFICATION_ID, builder.build())
        } catch (e: Exception) {
            Log.w(TAG, "Failed updating install notification: ${e.message}")
        }
    }

    fun log(message: String) {
        Log.d(TAG, message)
        val time = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())
        _installerLogs.value = (_installerLogs.value + "[$time] $message").takeLast(600)
    }

    fun clearLogs() {
        _installerLogs.value = emptyList()
    }

    fun getPrefixDir(context: Context): File = File(context.filesDir, "usr")
    fun getBinDir(context: Context): File = File(getPrefixDir(context), "bin")
    fun getLibDir(context: Context): File = File(getPrefixDir(context), "lib")
    fun getEtcDir(context: Context): File = File(getPrefixDir(context), "etc")
    fun getTmpDir(context: Context): File = File(getPrefixDir(context), "tmp")
    fun getHomeDir(context: Context): File = File(context.filesDir, "home")
    fun getProjectsDir(context: Context): File = File(getHomeDir(context), "projects")
    fun getUbuntuRootDir(context: Context): File = File(context.filesDir, "ubuntu")

    fun getOpenSslConfFile(context: Context): File {
        val tlsDir = File(getPrefixDir(context), "etc/tls")
        val cnfFile = File(tlsDir, "openssl.cnf")
        if (!cnfFile.exists()) {
            runCatching {
                tlsDir.mkdirs()
                cnfFile.writeText("# Minimal OpenSSL config for Aura AI\nHOME = .\n")
            }
        }
        return if (cnfFile.exists() && cnfFile.canRead()) cnfFile else File("/dev/null")
    }

    private const val BUNDLED_CA_ASSET_PATH = "tls/cert.pem"
    private const val MIN_CA_BUNDLE_BYTES = 4096L
    private const val APT_CONFIG_REVISION = "tls-v5"

    internal val HEALTHY_TERMUX_MAIN_MIRRORS = listOf(
        "https://packages-cf.termux.dev/apt/termux-main",
        "https://packages.termux.dev/apt/termux-main",
        "https://grimler.se/termux/termux-main",
        "https://mirror.fcix.net/termux/termux-main",
        "https://ftp.fau.de/termux/termux-main",
        "https://repository.su/termux/termux-main/"
    )

    internal fun isValidCaBundle(file: File): Boolean {
        if (!file.exists() || !file.isFile || !file.canRead() || file.length() < MIN_CA_BUNDLE_BYTES) {
            return false
        }
        return runCatching {
            file.inputStream().use { input ->
                val sample = ByteArray(4096)
                val read = input.read(sample)
                if (read <= 0) false else String(sample, 0, read, Charsets.ISO_8859_1).contains("BEGIN CERTIFICATE")
            }
        }.getOrDefault(false)
    }

    private fun chmodSafe(path: String, mode: Int) {
        runCatching { Os.chmod(path, mode) }
    }

    internal fun provisionCaCertificates(
        prefixDir: File,
        openAssetStream: () -> InputStream?,
        logWarn: (String) -> Unit = {}
    ): Boolean {
        val tlsDir = File(prefixDir, "etc/tls")
        val tlsCertsDir = File(tlsDir, "certs")
        val sslCertsDir = File(prefixDir, "etc/ssl/certs")
        listOf(tlsDir, tlsCertsDir, File(prefixDir, "etc/ssl"), sslCertsDir).forEach { dir ->
            if (!dir.exists()) dir.mkdirs()
            dir.setReadable(true, false)
            dir.setExecutable(true, false)
            chmodSafe(dir.absolutePath, 493) // 0755
        }

        val certPem = File(tlsDir, "cert.pem")
        val sslCaCrt = File(sslCertsDir, "ca-certificates.crt")

        if (!isValidCaBundle(certPem)) {
            val stream = runCatching { openAssetStream() }.getOrNull()
            if (stream != null) {
                val tmp = File(tlsDir, "cert.pem.tmp")
                runCatching {
                    stream.use { input ->
                        FileOutputStream(tmp).use { output -> input.copyTo(output) }
                    }
                    if (!isValidCaBundle(tmp)) {
                        tmp.delete()
                        error("Bundled CA asset failed validation")
                    }
                    if (certPem.exists()) certPem.delete()
                    if (!tmp.renameTo(certPem)) {
                        tmp.copyTo(certPem, overwrite = true)
                        tmp.delete()
                    }
                    certPem.setReadable(true, false)
                    chmodSafe(certPem.absolutePath, 420) // 0644
                }.onFailure { err ->
                    tmp.delete()
                    logWarn("Failed provisioning bundled CA cert.pem: ${err.message}")
                }
            } else {
                logWarn("Bundled CA asset ($BUNDLED_CA_ASSET_PATH) missing and ${certPem.absolutePath} unavailable")
            }
        }

        if (isValidCaBundle(certPem) && (!isValidCaBundle(sslCaCrt) || sslCaCrt.length() != certPem.length())) {
            val tmp = File(sslCertsDir, "ca-certificates.crt.tmp")
            runCatching {
                certPem.inputStream().use { input ->
                    FileOutputStream(tmp).use { output -> input.copyTo(output) }
                }
                if (sslCaCrt.exists()) sslCaCrt.delete()
                if (!tmp.renameTo(sslCaCrt)) {
                    tmp.copyTo(sslCaCrt, overwrite = true)
                    tmp.delete()
                }
                sslCaCrt.setReadable(true, false)
                chmodSafe(sslCaCrt.absolutePath, 420) // 0644
            }.onFailure { err ->
                tmp.delete()
                logWarn("Failed syncing ${sslCaCrt.absolutePath}: ${err.message}")
            }
        }

        return isValidCaBundle(certPem) && isValidCaBundle(sslCaCrt)
    }

    fun ensureCaCertificatesProvisioned(context: Context): Boolean {
        return provisionCaCertificates(
            prefixDir = getPrefixDir(context),
            openAssetStream = { runCatching { context.assets.open(BUNDLED_CA_ASSET_PATH) }.getOrNull() },
            logWarn = { msg -> Log.w(TAG, msg) }
        )
    }

    internal fun buildTlsEnvironmentMap(prefixDir: File, openSslConfFile: File): Map<String, String> {
        val certPem = File(prefixDir, "etc/tls/cert.pem")
        val sslCertsDir = File(prefixDir, "etc/ssl/certs").takeIf { it.exists() && it.isDirectory }
            ?: File(prefixDir, "etc/tls/certs")
        val map = LinkedHashMap<String, String>()
        if (openSslConfFile.exists() && openSslConfFile.canRead()) {
            map["OPENSSL_CONF"] = openSslConfFile.absolutePath
        }
        val certPath = certPem.absolutePath
        map["SSL_CERT_FILE"] = certPath
        map["SSL_CERT_DIR"] = sslCertsDir.absolutePath
        map["CURL_CA_BUNDLE"] = certPath
        map["GIT_SSL_CAINFO"] = certPath
        map["REQUESTS_CA_BUNDLE"] = certPath
        return map
    }

    fun buildTlsEnvironment(context: Context): Map<String, String> {
        ensureCaCertificatesProvisioned(context)
        val prefix = getPrefixDir(context)
        val sslConf = getOpenSslConfFile(context)
        return buildTlsEnvironmentMap(prefix, sslConf)
    }

    fun getSslCertFile(context: Context): File? {
        ensureCaCertificatesProvisioned(context)
        val certFile = File(getPrefixDir(context), "etc/tls/cert.pem")
        return if (isValidCaBundle(certFile)) certFile else null
    }

    fun getSslCertsDir(context: Context): File? {
        ensureCaCertificatesProvisioned(context)
        val sslCertsDir = File(getPrefixDir(context), "etc/ssl/certs")
        if (sslCertsDir.exists() && sslCertsDir.isDirectory) return sslCertsDir
        val certsDir = File(getPrefixDir(context), "etc/tls/certs")
        return if (certsDir.exists() && certsDir.isDirectory) certsDir else null
    }
    /**
     * The standalone Aura AI package and the Termux package use their own sandboxed Termux prefix. Older com.antigem
     * installs keep using Ubuntu when one is already installed, preserving their existing rootfs layout.
     */
    fun isTermuxPackage(context: Context): Boolean = context.packageName == "com.termux" ||
        context.packageName == "com.aura.ai" ||
        (context.packageName == "com.antigem" && !isUbuntuInstalled(context))

    /** True when the local Termux bootstrap environment is installed on this device. */
    fun isTermuxInstalled(context: Context): Boolean {
        val binDir = getBinDir(context)
        val homeDir = getHomeDir(context)
        return binDir.exists() && binDir.isDirectory &&
            (File(binDir, "sh").exists() || File(binDir, "dash").exists() || File(binDir, "bash").exists() || File(binDir, "busybox").exists()) &&
            homeDir.exists()
    }

    fun findTermuxExecLibrary(context: Context): File? = findTermuxExecLibrary(context.packageName, context.filesDir)

    fun findTermuxExecLibrary(packageName: String, filesDir: File? = null): File? {
        val prefix = System.getenv("PREFIX")?.takeIf { it.isNotBlank() }?.let { File(it) }
        val candidates = listOfNotNull(
            prefix?.let { File(it, "lib/libtermux-exec.so") },
            filesDir?.let { File(it, "usr/lib/libtermux-exec.so") },
            File("/data/data/$packageName/files/usr/lib/libtermux-exec.so")
        ).distinctBy { it.absolutePath }
        return candidates.firstOrNull { it.isFile && it.canRead() }
    }

    fun getRuntimeLibraryPath(context: Context): String {
        val prefix = getPrefixDir(context)
        val libDir = getLibDir(context)
        return listOf(
            libDir.absolutePath,
            "${prefix.absolutePath}/lib",
            "${prefix.absolutePath}/lib64",
            "${context.filesDir.absolutePath}/lib",
            "${context.filesDir.absolutePath}/bin",
            "/data/data/${context.packageName}/files/usr/lib",
            "/system/lib64",
            "/system/lib"
        ).distinct().joinToString(":")
    }

    fun ensureProotExtracted(context: Context): String {
        val binDir = File(context.filesDir, "bin")
        val libDir = File(context.filesDir, "lib")
        binDir.mkdirs()
        libDir.mkdirs()

        val prootBin = File(binDir, "proot")
        val loaderBin = File(binDir, "loader")
        val tallocLib = File(libDir, "libtalloc.so.2")
        val tallocBin = File(binDir, "libtalloc.so.2")

        try {
            if (!prootBin.exists() || prootBin.length() < 10000L) {
                context.assets.open("bin/proot").use { input ->
                    FileOutputStream(prootBin).use { output ->
                        input.copyTo(output)
                    }
                }
                prootBin.setExecutable(true, false)
                prootBin.setReadable(true, false)
                try { Os.chmod(prootBin.absolutePath, 493) } catch (_: Exception) {}
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed extracting proot from assets: ${e.message}")
        }

        try {
            if (!loaderBin.exists() || loaderBin.length() < 1000L) {
                context.assets.open("bin/loader").use { input ->
                    FileOutputStream(loaderBin).use { output ->
                        input.copyTo(output)
                    }
                }
                loaderBin.setExecutable(true, false)
                loaderBin.setReadable(true, false)
                try { Os.chmod(loaderBin.absolutePath, 493) } catch (_: Exception) {}
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed extracting loader from assets: ${e.message}")
        }

        try {
            if (!tallocLib.exists() || tallocLib.length() < 1000L) {
                val assetStream = try {
                    context.assets.open("lib/libtalloc.so.2")
                } catch (_: Exception) {
                    context.assets.open("bin/libtalloc.so.2")
                }
                assetStream.use { input ->
                    FileOutputStream(tallocLib).use { output ->
                        input.copyTo(output)
                    }
                }
                tallocLib.setReadable(true, false)
                try { Os.chmod(tallocLib.absolutePath, 493) } catch (_: Exception) {}
            }
            if (!tallocBin.exists() || tallocBin.length() < 1000L) {
                if (tallocLib.exists()) {
                    try {
                        tallocLib.copyTo(tallocBin, overwrite = true)
                        tallocBin.setReadable(true, false)
                        try { Os.chmod(tallocBin.absolutePath, 493) } catch (_: Exception) {}
                    } catch (_: Exception) {}
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed extracting talloc from assets: ${e.message}")
        }

        if (prootBin.exists() && prootBin.length() > 0L) {
            prootBin.setExecutable(true, false)
            prootBin.setReadable(true, false)
            try { Os.chmod(prootBin.absolutePath, 493) } catch (_: Exception) {}
            return prootBin.absolutePath
        }

        val nativeLib = File(context.applicationInfo.nativeLibraryDir, "libproot.so")
        if (nativeLib.exists() && nativeLib.canExecute()) {
            return nativeLib.absolutePath
        }

        return prootBin.absolutePath
    }

    fun getProotBinaryPath(context: Context): String = ensureProotExtracted(context)

    fun getProotLoaderPath(context: Context): String {
        ensureProotExtracted(context)
        return File(File(context.filesDir, "bin"), "loader").absolutePath
    }

    fun setupFakeSysdata(context: Context): List<Pair<File, String>> {
        val sysdataDir = File(context.filesDir, "sysdata").apply { mkdirs() }
        val emptyDir = File(sysdataDir, "sys_empty").apply { mkdirs() }

        val entries = listOf(
            Triple("loadavg", "/proc/loadavg", "0.12 0.07 0.02 2/165 765\n"),
            Triple("stat", "/proc/stat", "cpu  1957 0 2877 93280 262 342 254 87 0 0\ncpu0 31 0 226 12027 82 10 4 9 0 0\nintr 127541\nctxt 140223\nbtime 1680020856\nprocesses 772\nprocs_running 2\nprocs_blocked 0\nsoftirq 75663\n"),
            Triple("uptime", "/proc/uptime", "124.08 932.80\n"),
            Triple("version", "/proc/version", "Linux version 6.17.0-PRoot-Distro (proot@termux) (gcc (GCC) 13.3.0, GNU ld (GNU Binutils) 2.42) #1 SMP PREEMPT_DYNAMIC Fri, 10 Oct 2025 00:00:00 +0000\n"),
            Triple("vmstat", "/proc/vmstat", "nr_free_pages 1743136\nnr_inactive_anon 179281\nnr_active_anon 7183\nnr_inactive_file 22858\nnr_active_file 51328\npgpgin 890508\npgpgout 0\npswpin 0\npswpout 0\npgfault 176973\n"),
            Triple("sysctl_entry_cap_last_cap", "/proc/sys/kernel/cap_last_cap", "40\n"),
            Triple("sysctl_inotify_max_user_watches", "/proc/sys/fs/inotify/max_user_watches", "4096\n"),
            Triple("sysctl_kernel_overflowuid", "/proc/sys/kernel/overflowuid", "65534\n"),
            Triple("sysctl_kernel_overflowgid", "/proc/sys/kernel/overflowgid", "65534\n"),
            Triple("fips_enabled", "/proc/sys/crypto/fips_enabled", "0\n")
        )

        val bindings = mutableListOf<Pair<File, String>>()
        if (File("/sys/fs/selinux").exists()) {
            bindings.add(emptyDir to "/sys/fs/selinux")
        }

        for ((name, guestPath, content) in entries) {
            val file = File(sysdataDir, name)
            if (!file.exists() || file.length() == 0L) {
                file.writeText(content)
            }
            var readable = false
            try {
                val realFile = File(guestPath)
                if (realFile.exists() && realFile.canRead()) {
                    FileInputStream(realFile).use { it.read() }
                    readable = true
                }
            } catch (_: Exception) {
                readable = false
            }
            if (!readable || guestPath.contains("fips_enabled")) {
                bindings.add(file to guestPath)
            }
        }
        return bindings
    }

    fun setupProotDistroUbuntuFixups(context: Context, ubuntuDir: File) {
        val resolvConf = File(ubuntuDir, "etc/resolv.conf")
        resolvConf.parentFile?.mkdirs()
        resolvConf.writeText("nameserver 8.8.8.8\nnameserver 8.8.4.4\n")

        val hosts = File(ubuntuDir, "etc/hosts")
        hosts.parentFile?.mkdirs()
        hosts.writeText(
            "# IPv4.\n" +
            "127.0.0.1   localhost.localdomain localhost\n\n" +
            "# IPv6.\n" +
            "::1         localhost.localdomain localhost ip6-localhost ip6-loopback\n" +
            "fe00::0     ip6-localnet\n" +
            "ff00::0     ip6-mcastprefix\n" +
            "ff02::1     ip6-allnodes\n" +
            "ff02::2     ip6-allrouters\n" +
            "ff02::3     ip6-allhosts\n"
        )

        // 1. Policy rc.d: exits 101 to prevent systemd service invocation during dpkg install/uninstall (fixes Error 100)
        val sbinDir = File(ubuntuDir, "usr/sbin").apply { mkdirs() }
        val policyRcd = File(sbinDir, "policy-rc.d")
        policyRcd.writeText("#!/bin/sh\nexit 101\n")
        policyRcd.setExecutable(true, false)
        policyRcd.setReadable(true, false)
        try { Os.chmod(policyRcd.absolutePath, 493) } catch (_: Exception) {}

        // 2. APT sandbox root user configuration and cleanup desktop/interactive hooks
        val aptConfDir = File(ubuntuDir, "etc/apt/apt.conf.d").apply { mkdirs() }
        File(aptConfDir, "01sandbox").writeText("APT::Sandbox::User \"root\";\nDir::Bin::methods \"/usr/lib/apt/methods\";\n")
        File(aptConfDir, "02no-recommends").writeText("APT::Install-Recommends \"0\";\nAPT::Install-Suggests \"0\";\n")
        File(aptConfDir, "20packagekit").delete()
        File(aptConfDir, "70debconf").delete()

        // 3. Register Android UID/GID in /etc/passwd and /etc/group (matches proot-distro helpers/rootfs.py)
        try {
            val uid = android.os.Process.myUid()
            val etcDir = File(ubuntuDir, "etc").apply { mkdirs() }
            val passwd = File(etcDir, "passwd")
            val shadow = File(etcDir, "shadow")
            val group = File(etcDir, "group")
            val gshadow = File(etcDir, "gshadow")

            val appUser = "aid_app"
            if (passwd.exists() && !passwd.readText().contains(appUser)) {
                passwd.appendText("$appUser:x:$uid:$uid:AndroidApp:/:/sbin/nologin\n")
            }
            if (shadow.exists() && !shadow.readText().contains(appUser)) {
                shadow.appendText("$appUser:*:18446:0:99999:7:::\n")
            }
            val groupText = if (group.exists()) group.readText() else ""
            if (!groupText.contains(appUser)) {
                group.appendText("$appUser:x:$uid:root,$appUser\n")
            }
            val gshadowText = if (gshadow.exists()) gshadow.readText() else ""
            if (!gshadowText.contains(appUser)) {
                gshadow.appendText("$appUser:*::root,$appUser\n")
            }

            // Standard Android supplementary network GIDs from proot-distro
            val supplementaryGids = listOf(
                "aid_inet" to 3003,
                "aid_net_raw" to 3004,
                "aid_admin" to 3005
            )
            for ((gname, gid) in supplementaryGids) {
                if (!groupText.contains(gname)) {
                    group.appendText("$gname:x:$gid:root,$appUser\n")
                }
                if (!gshadowText.contains(gname)) {
                    gshadow.appendText("$gname:*::root,$appUser\n")
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Non-fatal error registering Android UIDs: ${e.message}")
        }

        File(ubuntuDir, "tmp").apply {
            mkdirs()
            try { Os.chmod(absolutePath, 511) } catch (_: Exception) {}
        }
        File(ubuntuDir, "dev").mkdirs()
        File(ubuntuDir, "proc").mkdirs()
        File(ubuntuDir, "sys").mkdirs()
        File(ubuntuDir, "root").mkdirs()
        val rootBashrc = File(File(ubuntuDir, "root"), ".bashrc")
        if (!rootBashrc.exists() || !rootBashrc.readText().contains("/usr/local/sbin")) {
            rootBashrc.appendText("\nexport PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:\$PATH\n")
        }
        // Ubuntu's /etc/zsh/zshrc compinit does ~15k fpath stats under proot (~30s first start)
        val rootZshenv = File(File(ubuntuDir, "root"), ".zshenv")
        if (!rootZshenv.exists()) {
            rootZshenv.writeText("skip_global_compinit=1\n")
        }

        val profileD = File(File(ubuntuDir, "etc"), "profile.d").apply { mkdirs() }
        val termuxProfile = File(profileD, "termux-profile.sh")
        termuxProfile.writeText(
            "export PATH=\"/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:\$PATH\"\n" +
            "export HOME=\"/root\"\n" +
            "export USER=\"root\"\n" +
            "export LOGNAME=\"root\"\n" +
            "export TERM=\"xterm-256color\"\n" +
            "export COLORTERM=\"truecolor\"\n" +
            "export LANG=\"C.UTF-8\"\n"
        )
        try { Os.chmod(termuxProfile.absolutePath, 420) } catch (_: Exception) {}

        ensureRootfsCompatibilityLinks(ubuntuDir)
    }

    fun ensureRootfsCompatibilityLinks(ubuntuDir: File): Boolean {
        if (!ubuntuDir.isDirectory) return false
        val links = mapOf(
            "bin" to "usr/bin",
            "lib" to "usr/lib",
            "sbin" to "usr/sbin"
        )
        return runCatching {
            links.forEach { (name, destination) ->
                val link = File(ubuntuDir, name)
                val path = link.toPath()
                if (java.nio.file.Files.isSymbolicLink(path)) {
                    val currentTarget = java.nio.file.Files.readSymbolicLink(path).toString()
                    if (currentTarget != destination) {
                        java.nio.file.Files.delete(path)
                        Os.symlink(destination, link.absolutePath)
                    }
                } else if (!link.exists()) {
                    Os.symlink(destination, link.absolutePath)
                }
            }
            File(ubuntuDir, "usr/bin/env").setExecutable(true, false)
            File(ubuntuDir, "usr/bin/bash").setExecutable(true, false)
            File(ubuntuDir, "bin/bash").exists() || File(ubuntuDir, "usr/bin/bash").exists()
        }.onFailure {
            Log.e(TAG, "Failed ensuring Ubuntu compatibility links: ${it.message}")
        }.getOrDefault(false)
    }

    fun isUbuntuInstalled(context: Context): Boolean {
        val ubuntuDir = getUbuntuRootDir(context)
        val bash = File(ubuntuDir, "bin/bash")
        val sh = File(ubuntuDir, "bin/sh")
        val usrBash = File(ubuntuDir, "usr/bin/bash")
        return ubuntuDir.exists() && (bash.exists() || sh.exists() || usrBash.exists())
    }

    fun isInstalled(context: Context): Boolean {
        if (!isTermuxPackage(context)) {
            return isUbuntuInstalled(context)
        }
        val binDir = getBinDir(context)
        val homeDir = getHomeDir(context)
        return (binDir.exists() && binDir.isDirectory && (File(binDir, "sh").exists() || File(binDir, "dash").exists() || File(binDir, "bash").exists() || File(binDir, "busybox").exists())) &&
                homeDir.exists()
    }

    fun getInstallPath(context: Context): String {
        return if (!isTermuxPackage(context)) {
            getUbuntuRootDir(context).absolutePath
        } else {
            getPrefixDir(context).absolutePath
        }
    }

    fun getFormattedDiskSpace(context: Context): String {
        var totalBytes = 0L
        if (!isTermuxPackage(context)) {
            val ubuntu = getUbuntuRootDir(context)
            val home = getHomeDir(context)
            if (ubuntu.exists()) totalBytes += calculateDirectorySize(ubuntu)
            if (home.exists()) totalBytes += calculateDirectorySize(home)
        } else {
            val prefix = getPrefixDir(context)
            val home = getHomeDir(context)
            if (prefix.exists()) totalBytes += calculateDirectorySize(prefix)
            if (home.exists()) totalBytes += calculateDirectorySize(home)
        }
        return formatFileSize(totalBytes)
    }

    /** The app's Claude Code launcher: `$PREFIX/bin/claude` (the bridge is started with `--claude-bin` pointing here). */
    fun getClaudeWrapperFile(context: Context): File = File(getBinDir(context), "claude")

    /**
     * Writes the Claude Code launcher. The official binary is built for glibc, so it runs through the bundled glibc
     * loader. Claude's own installer and updater only manage `~/.local/share/claude/versions/<version>` and the
     * `~/.local/bin/claude` link, never `$PREFIX/bin`, so updates cannot break this launcher: it always starts the
     * newest version found. `~/.local/bin/claude` (first on the terminal PATH) is pointed back at the launcher whenever
     * an update replaced it. Called on every server start and new terminal; only rewrites what changed.
     */
    fun ensureClaudeWrapper(context: Context) {
        if (!isTermuxPackage(context)) return
        try {
            val prefix = getPrefixDir(context).absolutePath
            val home = getHomeDir(context).absolutePath
            val bin = getBinDir(context)
            if (!bin.exists()) return
            val script = """
                |#!$prefix/bin/bash
                |# Claude Code launcher written by Aura AI on every start (edits are overwritten).
                |# The official Claude binary needs glibc: start the newest installed version through the bundled loader.
                |# Claude's updater only changes ~/.local/share/claude/versions and ~/.local/bin/claude, never this file.
                |VERSIONS_DIR="$home/.local/share/claude/versions"
                |GLIBC_LIB="$prefix/glibc/lib"
                |LOADER="${'$'}GLIBC_LIB/ld-linux-aarch64.so.1"
                |TARGET=""
                |if [ -d "${'$'}VERSIONS_DIR" ]; then
                |    for v in ${'$'}(ls -1 "${'$'}VERSIONS_DIR" 2>/dev/null | grep -E '^[0-9]+\.[0-9]+\.[0-9]+${'$'}' | sort -V -r); do
                |        if [ -f "${'$'}VERSIONS_DIR/${'$'}v" ] && [ -s "${'$'}VERSIONS_DIR/${'$'}v" ]; then
                |            TARGET="${'$'}VERSIONS_DIR/${'$'}v"
                |            break
                |        fi
                |    done
                |fi
                |if [ -z "${'$'}TARGET" ]; then
                |    for f in "$prefix/lib/node_modules/@anthropic-ai/claude-code/bin/claude.exe" "$prefix/lib/node_modules/@anthropic-ai/claude-code/bin/claude"; do
                |        if [ -f "${'$'}f" ]; then
                |            TARGET="${'$'}f"
                |            break
                |        fi
                |    done
                |fi
                |if [ -z "${'$'}TARGET" ]; then
                |    echo "Claude Code is not installed. Install it in Aura AI: Settings > Claude Code > Account & CLI." >&2
                |    exit 127
                |fi
                |if [ ! -x "${'$'}LOADER" ]; then
                |    echo "The glibc runtime is missing (${'$'}LOADER). Reopen Aura AI to restore it." >&2
                |    exit 127
                |fi
                |# termux-exec is a bionic library: it must not be preloaded into the glibc process
                |unset LD_PRELOAD
                |exec "${'$'}LOADER" --library-path "${'$'}GLIBC_LIB" "${'$'}TARGET" "${'$'}@"
                |""".trimMargin()
            val wrapper = getClaudeWrapperFile(context)
            if (!wrapper.exists() || isSymlink(wrapper) || wrapper.readText() != script) {
                if (isSymlink(wrapper)) wrapper.delete()
                val tmp = File(bin, ".claude.tmp")
                tmp.writeText(script)
                tmp.setExecutable(true, false)
                tmp.setReadable(true, false)
                if (!tmp.renameTo(wrapper)) {
                    wrapper.delete()
                    tmp.renameTo(wrapper)
                }
                wrapper.setExecutable(true, false)
            }
            // the terminal finds ~/.local/bin first: keep `claude` there pointing at the launcher
            val localBin = File(home, ".local/bin")
            localBin.mkdirs()
            val link = File(localBin, "claude")
            val pointsToWrapper = try {
                Os.readlink(link.absolutePath) == wrapper.absolutePath
            } catch (_: Exception) {
                false
            }
            if (!pointsToWrapper) {
                // delete() also removes a (possibly dangling) symlink left by Claude's updater
                link.delete()
                Os.symlink(wrapper.absolutePath, link.absolutePath)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Claude launcher setup failed: ${e.message}")
        }
    }

    fun getOpenCodeWrapperFile(context: Context): File = File(getBinDir(context), "opencode")

    private const val OPENCODE_WRAPPER_MARKER = "# OpenCode launcher written by Aura AI"

    /** Writes `$PREFIX/bin/opencode` launcher for OpenCode's glibc binary when installed. */
    fun ensureOpenCodeWrapper(context: Context) {
        if (!isTermuxPackage(context)) return
        try {
            val prefix = getPrefixDir(context).absolutePath
            val home = getHomeDir(context).absolutePath
            val bin = getBinDir(context)
            if (!bin.exists()) return
            val target = File(home, ".opencode/bin/opencode")
            val wrapper = getOpenCodeWrapperFile(context)
            val ours = !isSymlink(wrapper) && wrapper.isFile && wrapper.length() < 8192 &&
                wrapper.readText().contains(OPENCODE_WRAPPER_MARKER)
            if (!target.isFile) {
                if (ours) wrapper.delete()
                return
            }
            if (wrapper.exists() && !ours) return
            val script = """
                |#!$prefix/bin/bash
                |$OPENCODE_WRAPPER_MARKER (edits are overwritten; removed when OpenCode is uninstalled).
                |TARGET="${target.absolutePath}"
                |GLIBC_LIB="$prefix/glibc/lib"
                |LOADER="${'$'}GLIBC_LIB/ld-linux-aarch64.so.1"
                |if [ ! -f "${'$'}TARGET" ]; then
                |    echo "OpenCode is not installed. Install it in Aura AI: Settings > Aura Free." >&2
                |    exit 127
                |fi
                |if [ ! -x "${'$'}LOADER" ]; then
                |    echo "The glibc runtime is missing (${'$'}LOADER). Reopen Aura AI to restore it." >&2
                |    exit 127
                |fi
                |unset LD_PRELOAD
                |[ -n "${'$'}TMPDIR" ] || export TMPDIR="$prefix/tmp"
                |case "${'$'}1" in
                |    -v|--version|-h|--help|serve|service|upgrade|uninstall|completion) ;;
                |    *)
                |        REG="${'$'}{XDG_STATE_HOME:-${'$'}HOME/.local/state}/opencode/service.json"
                |        PID=""
                |        [ -f "${'$'}REG" ] && PID=${'$'}(sed -n 's/.*"pid": *\([0-9][0-9]*\).*/\1/p' "${'$'}REG" | head -n 1)
                |        if [ -z "${'$'}PID" ] || ! kill -0 "${'$'}PID" 2>/dev/null; then
                |            if command -v setsid >/dev/null 2>&1; then DETACH="setsid"; else DETACH="nohup"; fi
                |            ${'$'}DETACH "${'$'}LOADER" --library-path "${'$'}GLIBC_LIB" "${'$'}TARGET" serve --service </dev/null >/dev/null 2>&1 &
                |            SPID=${'$'}!
                |            for _ in ${'$'}(seq 150); do
                |                grep -Eq "\"pid\": *${'$'}SPID([^0-9]|${'$'})" "${'$'}REG" 2>/dev/null && break
                |                kill -0 "${'$'}SPID" 2>/dev/null || { echo "The OpenCode server did not start." >&2; break; }
                |                sleep 0.2
                |            done
                |        fi
                |        ;;
                |esac
                |exec "${'$'}LOADER" --library-path "${'$'}GLIBC_LIB" "${'$'}TARGET" "${'$'}@"
                |""".trimMargin()
            if (ours && wrapper.readText() == script) return
            if (isSymlink(wrapper)) wrapper.delete()
            val tmp = File(bin, ".opencode.tmp")
            tmp.writeText(script)
            tmp.setExecutable(true, false)
            tmp.setReadable(true, false)
            if (!tmp.renameTo(wrapper)) {
                wrapper.delete()
                tmp.renameTo(wrapper)
            }
            wrapper.setExecutable(true, false)
        } catch (e: Exception) {
            Log.w(TAG, "OpenCode launcher setup failed: ${e.message}")
        }
    }

    const val PREF_TERMUX_API_PROVIDER = "termux_api_provider"
    const val TERMUX_API_PROVIDER_BUILTIN = "builtin"
    const val TERMUX_API_PROVIDER_EXTERNAL = "external"

    fun getTermuxApiProvider(context: Context): String {
        return try {
            val prefs = context.getSharedPreferences("anti_gem_terminal_prefs", Context.MODE_PRIVATE)
            prefs.getString(PREF_TERMUX_API_PROVIDER, TERMUX_API_PROVIDER_BUILTIN) ?: TERMUX_API_PROVIDER_BUILTIN
        } catch (_: Exception) {
            TERMUX_API_PROVIDER_BUILTIN
        }
    }

    fun setTermuxApiProvider(context: Context, provider: String) {
        try {
            val prefs = context.getSharedPreferences("anti_gem_terminal_prefs", Context.MODE_PRIVATE)
            prefs.edit().putString(PREF_TERMUX_API_PROVIDER, provider).apply()
            if (provider == TERMUX_API_PROVIDER_BUILTIN) {
                ensureTermuxApiDispatcher(context)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to set Termux API provider: ${e.message}")
        }
    }

    fun ensureTermuxApiDispatcher(context: Context) {
        if (getTermuxApiProvider(context) == TERMUX_API_PROVIDER_EXTERNAL) {
            // In external mode, do not overwrite libexec/termux-api so the official binary installed via 'pkg install termux-api' remains active.
            return
        }
        try {
            val libexecDir = File(getPrefixDir(context), "libexec")
            if (!libexecDir.exists()) libexecDir.mkdirs()
            val dispatcherFile = File(libexecDir, "termux-api")
            val scriptContent = """
                #!${File(getBinDir(context), "bash").absolutePath}
                METHOD="${'$'}1"
                shift

                EXTRA_ARGS=()
                if [ ! -t 0 ]; then
                    INPUT=${'$'}(timeout 0.1 cat 2>/dev/null || true)
                    if [ -n "${'$'}INPUT" ]; then
                        EXTRA_ARGS=(--es text "${'$'}INPUT" --es message "${'$'}INPUT" --es content "${'$'}INPUT")
                    fi
                fi

                TMP_DIR="${'$'}{TMPDIR:-${getTmpDir(context).absolutePath}}"
                mkdir -p "${'$'}TMP_DIR"
                TMP_OUT="${'$'}TMP_DIR/api_out.${'$'}${'$'}"

                am broadcast --user 0 \
                    -a "com.termux.api" \
                    -n "${context.packageName}/com.example.gemini.data.receiver.TermuxApiReceiver" \
                    --es "api_method" "${'$'}METHOD" \
                    --es "socket_output" "${'$'}TMP_OUT" \
                    "${'$'}{EXTRA_ARGS[@]}" \
                    "${'$'}@" > /dev/null 2>&1

                case "${'$'}METHOD" in
                    Toast|toast|Vibrate|vibrate|Torch|torch|TextToSpeech|tts|tts-speak|Volume|volume|NotificationRemove|notification-remove)
                        ;;
                    *)
                        for i in 1 2 3 4 5 6 7 8 9 10; do
                            if [ -s "${'$'}TMP_OUT" ]; then
                                cat "${'$'}TMP_OUT"
                                echo ""
                                break
                            fi
                            sleep 0.05
                        done
                        ;;
                esac

                rm -f "${'$'}TMP_OUT"
            """.trimIndent()

            dispatcherFile.writeText(scriptContent)
            dispatcherFile.setExecutable(true, false)
            dispatcherFile.setReadable(true, false)
            Os.chmod(dispatcherFile.absolutePath, 493) // 0755
        } catch (e: Exception) {
            Log.w(TAG, "Failed ensuring termux-api dispatcher: ${e.message}")
        }
    }

    /** A 32-bit-only phone (no 64-bit ABI): the local Linux environment cannot run on it. */
    fun isUnsupported32BitDevice(): Boolean = Build.SUPPORTED_64_BIT_ABIS.isNullOrEmpty()

    fun getBootstrapArch(): String {
        val abis = Build.SUPPORTED_ABIS ?: emptyArray()
        for (abi in abis) {
            when {
                abi.startsWith("arm64") || abi.equals("aarch64", ignoreCase = true) -> return "aarch64"
                abi.startsWith("armeabi") || abi.equals("arm", ignoreCase = true) -> return "arm"
                abi.contains("x86_64") -> return "x86_64"
                abi.contains("x86") || abi.equals("i686", ignoreCase = true) -> return "i686"
            }
        }
        return "aarch64"
    }

    fun getDeviceHardwareInfo(): DeviceHardwareInfo {
        val arch = getBootstrapArch()
        val abis = Build.SUPPORTED_ABIS?.toList() ?: emptyList()

        var vaBits: Int? = null
        try {
            val mapsFile = File("/proc/self/maps")
            if (mapsFile.exists() && mapsFile.canRead()) {
                var maxAddress = 0L
                var foundAny = false
                mapsFile.forEachLine { line ->
                    val range = line.substringBefore(' ')
                    val endHex = range.substringAfter('-')
                    val endAddr = endHex.toLongOrNull(16)
                    if (endAddr != null) {
                        foundAny = true
                        if (endAddr > maxAddress) {
                            maxAddress = endAddr
                        }
                    }
                }
                if (foundAny && maxAddress > 0) {
                    vaBits = if (maxAddress > (1L shl 39)) 48 else 39
                }
            }
        } catch (_: Exception) {
            vaBits = null
        }

        var hasAtomics: Boolean? = null
        try {
            val cpuinfo = File("/proc/cpuinfo")
            if (cpuinfo.exists() && cpuinfo.canRead()) {
                val content = cpuinfo.readText()
                if (content.isNotBlank()) {
                    hasAtomics = content.contains("atomics", ignoreCase = true)
                }
            }
        } catch (_: Exception) {
            hasAtomics = null
        }

        return DeviceHardwareInfo(
            arch = arch,
            vaBits = vaBits,
            hasAtomics = hasAtomics,
            supportedAbis = abis
        )
    }



    fun calculateDirectorySize(dir: File): Long {
        var size = 0L
        val files = dir.listFiles() ?: return 0L
        for (f in files) {
            size += if (f.isDirectory) calculateDirectorySize(f) else f.length()
        }
        return size
    }

    fun formatFileSize(bytes: Long): String {
        if (bytes <= 0) return "0 B"
        val units = arrayOf("B", "KB", "MB", "GB")
        val digitGroups = (Math.log10(bytes.toDouble()) / Math.log10(1024.0)).toInt().coerceIn(0, units.size - 1)
        val df = DecimalFormat("#,##0.#")
        return "${df.format(bytes / Math.pow(1024.0, digitGroups.toDouble()))} ${units[digitGroups]}"
    }

    fun resetState() {
        _installerState.value = LocalInstallerState.Idle
    }

    suspend fun discoverBootstrapPackage(context: Context): DiscoveredPackageInfo? = withContext(Dispatchers.IO) {
        val arch = getBootstrapArch()
        val packageName = context.packageName
        val isTermux = isTermuxPackage(context)
        val info = if (isTermux) {
            DiscoveredPackageInfo(
                url = HARDCODED_ROOTFS_URL,
                releaseTag = HARDCODED_ROOTFS_TAG,
                assetName = HARDCODED_ROOTFS_ASSET,
                arch = arch,
                sizeBytes = HARDCODED_ROOTFS_SIZE_BYTES,
                sizeFormatted = "~350 MB",
                packageName = packageName
            )
        } else {
            DiscoveredPackageInfo(
                url = UBUNTU_ROOTFS_URL,
                releaseTag = UBUNTU_ROOTFS_TAG,
                assetName = UBUNTU_ROOTFS_ASSET,
                arch = "arm64",
                sizeBytes = UBUNTU_ROOTFS_SIZE_BYTES,
                sizeFormatted = "~29 MB",
                packageName = packageName
            )
        }
        _installerState.value = LocalInstallerState.AwaitingConfirmation(info)
        info
    }

    private fun resolveBootstrapUrls(arch: String): List<String> {
        val urls = mutableListOf<String>()

        // 1. Query GitHub API for latest release assets dynamically
        try {
            val apiRequest = Request.Builder()
                .url("https://api.github.com/repos/termux/termux-packages/releases/latest")
                .header("User-Agent", "GeminiApp-BootstrapInstaller/1.0")
                .header("Accept", "application/vnd.github.v3+json")
                .build()

            httpClient.newCall(apiRequest).execute().use { response ->
                if (response.isSuccessful) {
                    val bodyString = response.body?.string()
                    if (!bodyString.isNullOrBlank()) {
                        val json = JSONObject(bodyString)
                        val assets = json.optJSONArray("assets")
                        if (assets != null) {
                            for (i in 0 until assets.length()) {
                                val asset = assets.getJSONObject(i)
                                val name = asset.optString("name", "")
                                val downloadUrl = asset.optString("browser_download_url", "")
                                if (name == "bootstrap-$arch.zip" && downloadUrl.isNotBlank()) {
                                    urls.add(downloadUrl)
                                }
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to query GitHub API latest release: ${e.message}")
        }

        // 2. Query GitHub API releases list if latest didn't yield assets
        if (urls.isEmpty()) {
            try {
                val apiRequest = Request.Builder()
                    .url("https://api.github.com/repos/termux/termux-packages/releases?per_page=5")
                    .header("User-Agent", "GeminiApp-BootstrapInstaller/1.0")
                    .header("Accept", "application/vnd.github.v3+json")
                    .build()

                httpClient.newCall(apiRequest).execute().use { response ->
                    if (response.isSuccessful) {
                        val bodyString = response.body?.string()
                        if (!bodyString.isNullOrBlank()) {
                            val releases = JSONArray(bodyString)
                            for (r in 0 until releases.length()) {
                                val releaseObj = releases.getJSONObject(r)
                                val assets = releaseObj.optJSONArray("assets") ?: continue
                                for (i in 0 until assets.length()) {
                                    val asset = assets.getJSONObject(i)
                                    val name = asset.optString("name", "")
                                    val downloadUrl = asset.optString("browser_download_url", "")
                                    if (name == "bootstrap-$arch.zip" && downloadUrl.isNotBlank() && !urls.contains(downloadUrl)) {
                                        urls.add(downloadUrl)
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to query GitHub API releases list: ${e.message}")
            }
        }

        // 3. Fallback known weekly release tags
        val fallbackTags = listOf(
            "bootstrap-2026.08.30-r1+apt.android-7",
            "bootstrap-2026.08.23-r1+apt.android-7",
            "bootstrap-2026.08.16-r1+apt.android-7",
            "bootstrap-2026.08.09-r1+apt.android-7",
            "bootstrap-2026.08.02-r1+apt.android-7",
            "bootstrap-2026.07.26-r1+apt.android-7"
        )
        for (tag in fallbackTags) {
            val encodedTag = tag.replace("+", "%2B")
            val fallbackUrl = "https://github.com/termux/termux-packages/releases/download/$encodedTag/bootstrap-$arch.zip"
            if (!urls.contains(fallbackUrl)) {
                urls.add(fallbackUrl)
            }
        }

        return urls
    }

    suspend fun installLocalEnvironment(
        context: Context,
        authPreferences: AuthPreferences,
        source: BootstrapSource = BootstrapSource.Auto
    ): Boolean = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val prefixDir = getPrefixDir(appContext)
        val binDir = getBinDir(appContext)
        val libDir = getLibDir(appContext)
        val etcDir = getEtcDir(appContext)
        val tmpDir = getTmpDir(appContext)
        val homeDir = getHomeDir(appContext)
        val projectsDir = getProjectsDir(appContext)

        val arch = getBootstrapArch()

        clearLogs()
        log("Starting installation: arch=$arch, source=${source.javaClass.simpleName}")

        val oldEnvBytes = if (!isTermuxPackage(appContext) && getUbuntuRootDir(appContext).exists()) {
            calculateDirectorySize(getUbuntuRootDir(appContext))
        } else if (prefixDir.exists()) {
            calculateDirectorySize(prefixDir)
        } else 0L
        val expectedArchive = when (source) {
            is BootstrapSource.Auto -> if (isTermuxPackage(appContext)) HARDCODED_ROOTFS_SIZE_BYTES else UBUNTU_ROOTFS_SIZE_BYTES
            is BootstrapSource.BaseMinimum -> 35 * 1024 * 1024L
            else -> 0L
        }
        if (expectedArchive > 0L) {
            val total = expectedArchive + (expectedArchive * UNPACK_RATIO).toLong() + StorageSpace.MARGIN_BYTES
            val preShortage = StorageSpace.shortage(appContext.filesDir, expectedArchive + StorageSpace.MARGIN_BYTES, ENV_LABEL)
                ?: StorageSpace.shortage(appContext.filesDir, total, ENV_LABEL, reclaimable = oldEnvBytes)
            if (preShortage != null) {
                log("❌ $preShortage")
                return@withContext failInstall(appContext, preShortage)
            }
        }

        // Ensure a clean slate by clearing any previous partial/broken install
        resetEnvironment(appContext)

        var unpackStarted = false
        try {
            Log.d(TAG, "Starting local bootstrap installation (arch: $arch, source: $source) at ${prefixDir.absolutePath}...")
            updateInstallNotification(appContext, "Installing Linux Rootfs", "Starting installation...", -1, force = true)

            // Ensure base directories exist
            tmpDir.mkdirs()
            homeDir.mkdirs()
            projectsDir.mkdirs()

            val tempZipFile = File(appContext.cacheDir, "bootstrap-$arch-download.zip")
            if (tempZipFile.exists()) {
                tempZipFile.delete()
            }

            var downloadSucceeded = false
            var finalDownloadedSize = 0L

            when (source) {
                is BootstrapSource.Auto -> {
                    val isTermux = isTermuxPackage(appContext)
                    val targetUrl = if (isTermux) HARDCODED_ROOTFS_URL else UBUNTU_ROOTFS_URL
                    val targetAsset = if (isTermux) HARDCODED_ROOTFS_ASSET else UBUNTU_ROOTFS_ASSET
                    val targetSizeBytes = if (isTermux) HARDCODED_ROOTFS_SIZE_BYTES else UBUNTU_ROOTFS_SIZE_BYTES
                    val titlePrefix = if (isTermux) "Aura AI Rootfs" else "Ubuntu Rootfs"

                    _installerState.value = LocalInstallerState.Downloading(
                        bytesDownloaded = 0L,
                        totalBytes = targetSizeBytes,
                        progressFraction = 0.02f,
                        speedText = "Connecting...",
                        currentPackageName = targetAsset
                    )
                    updateInstallNotification(appContext, "Downloading $titlePrefix", "Connecting...", -1)

                    try {
                        val request = Request.Builder()
                            .url(targetUrl)
                            .header("User-Agent", "GeminiApp-LocalTerminal/${Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64"}")
                            .build()

                        httpClient.newCall(request).execute().use { response ->
                            if (!response.isSuccessful) {
                                val errorMsg = "Download failed: HTTP ${response.code} from release server."
                                updateInstallNotification(appContext, "Installation Failed", errorMsg, -2, ongoing = false, force = true)
                                _installerState.value = LocalInstallerState.Error(errorMessage = errorMsg, canRetry = true)
                                return@withContext false
                            }

                            val body = response.body
                            if (body == null) {
                                val errorMsg = "Download failed: Empty response body."
                                updateInstallNotification(appContext, "Installation Failed", errorMsg, -2, ongoing = false, force = true)
                                _installerState.value = LocalInstallerState.Error(errorMessage = errorMsg, canRetry = true)
                                return@withContext false
                            }

                            val contentLength = body.contentLength()
                            val expectedTotal = if (contentLength > 0) contentLength else targetSizeBytes
                            var bytesReadTotal = 0L
                            val startTime = System.currentTimeMillis()

                            val buffer = ByteArray(64 * 1024)
                            FileOutputStream(tempZipFile).use { outStream ->
                                body.byteStream().use { inStream ->
                                    var read: Int
                                    var lastUpdate = System.currentTimeMillis()
                                    while (inStream.read(buffer).also { read = it } != -1) {
                                        outStream.write(buffer, 0, read)
                                        bytesReadTotal += read

                                        val now = System.currentTimeMillis()
                                        if (now - lastUpdate > 120) {
                                            val elapsedSec = (now - startTime) / 1000.0
                                            val speed = if (elapsedSec > 0) bytesReadTotal / elapsedSec else 0.0
                                            val speedFormatted = "${formatFileSize(speed.toLong())}/s"
                                            val fraction = (bytesReadTotal.toFloat() / expectedTotal.toFloat()).coerceIn(0.05f, 0.95f)

                                            _installerState.value = LocalInstallerState.Downloading(
                                                bytesDownloaded = bytesReadTotal,
                                                totalBytes = expectedTotal,
                                                progressFraction = fraction,
                                                speedText = speedFormatted,
                                                currentPackageName = targetAsset
                                            )
                                            val pct = (fraction * 100).toInt()
                                            updateInstallNotification(appContext, "Downloading $titlePrefix ($pct%)", "$speedFormatted • $targetAsset", pct)
                                            lastUpdate = now
                                        }
                                    }
                                }
                            }

                            finalDownloadedSize = tempZipFile.length()
                            if (finalDownloadedSize >= MIN_BOOTSTRAP_SIZE_BYTES && validateArchiveIntegrity(tempZipFile)) {
                                downloadSucceeded = true
                            } else {
                                tempZipFile.delete()
                                val errorMsg = "Downloaded rootfs archive was incomplete or corrupted."
                                updateInstallNotification(appContext, "Installation Failed", errorMsg, -2, ongoing = false, force = true)
                                _installerState.value = LocalInstallerState.Error(errorMessage = errorMsg, canRetry = true)
                                return@withContext false
                            }
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "Download attempt failed from $targetUrl: ${e.message}")
                        if (tempZipFile.exists()) tempZipFile.delete()
                        val errorMsg = if (StorageSpace.isOutOfSpace(e)) StorageSpace.outOfSpaceMessage(ENV_LABEL)
                        else "Download failed: ${e.message ?: "Network error"}"
                        return@withContext failInstall(appContext, errorMsg)
                    }
                }

                is BootstrapSource.BaseMinimum -> {
                    _installerState.value = LocalInstallerState.Downloading(
                        bytesDownloaded = 0L,
                        totalBytes = 35 * 1024 * 1024L,
                        progressFraction = 0.02f,
                        speedText = "Finding package...",
                        currentPackageName = "bootstrap-$arch.zip"
                    )
                    updateInstallNotification(appContext, "Downloading Linux Rootfs", "Finding bootstrap package...", -1)

                    val downloadUrls = resolveBootstrapUrls(arch)
                    Log.d(TAG, "Resolved ${downloadUrls.size} candidate bootstrap download URLs for $arch")

                    for ((index, url) in downloadUrls.withIndex()) {
                        try {
                            Log.d(TAG, "Trying download mirror [${index + 1}/${downloadUrls.size}]: $url")
                            _installerState.value = LocalInstallerState.Downloading(
                                bytesDownloaded = 0L,
                                totalBytes = 35 * 1024 * 1024L,
                                progressFraction = 0.05f,
                                speedText = "Connecting mirror ${index + 1}...",
                                currentPackageName = "bootstrap-$arch.zip"
                            )
                            updateInstallNotification(appContext, "Downloading Linux Rootfs", "Connecting mirror ${index + 1}...", -1)

                            val request = Request.Builder()
                                .url(url)
                                .header("User-Agent", "GeminiApp-LocalTerminal/${Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64"}")
                                .build()

                            httpClient.newCall(request).execute().use { response ->
                                if (!response.isSuccessful) {
                                    Log.w(TAG, "Mirror returned HTTP ${response.code}: $url")
                                    return@use
                                }

                                val body = response.body ?: return@use
                                val contentLength = body.contentLength()
                                if (contentLength in 1 until MIN_BOOTSTRAP_SIZE_BYTES) {
                                    Log.w(TAG, "Rejected URL $url due to content length: $contentLength bytes (< 10 MB)")
                                    return@use
                                }

                                val expectedTotal = if (contentLength > 0) contentLength else 35 * 1024 * 1024L
                                var bytesReadTotal = 0L
                                val startTime = System.currentTimeMillis()

                                val buffer = ByteArray(64 * 1024)
                                FileOutputStream(tempZipFile).use { outStream ->
                                    body.byteStream().use { inStream ->
                                        var read: Int
                                        var lastUpdate = System.currentTimeMillis()
                                        while (inStream.read(buffer).also { read = it } != -1) {
                                            outStream.write(buffer, 0, read)
                                            bytesReadTotal += read

                                            val now = System.currentTimeMillis()
                                            if (now - lastUpdate > 120) {
                                                val elapsedSec = (now - startTime) / 1000.0
                                                val speed = if (elapsedSec > 0) bytesReadTotal / elapsedSec else 0.0
                                                val speedFormatted = "${formatFileSize(speed.toLong())}/s"
                                                val fraction = (bytesReadTotal.toFloat() / expectedTotal.toFloat()).coerceIn(0.05f, 0.95f)

                                                _installerState.value = LocalInstallerState.Downloading(
                                                    bytesDownloaded = bytesReadTotal,
                                                    totalBytes = expectedTotal,
                                                    progressFraction = fraction,
                                                    speedText = speedFormatted,
                                                    currentPackageName = "bootstrap-$arch.zip"
                                                )
                                                val pct = (fraction * 100).toInt()
                                                updateInstallNotification(appContext, "Downloading Linux Rootfs ($pct%)", "$speedFormatted • bootstrap-$arch.zip", pct)
                                                lastUpdate = now
                                            }
                                        }
                                    }
                                }

                                finalDownloadedSize = tempZipFile.length()
                                if (finalDownloadedSize >= MIN_BOOTSTRAP_SIZE_BYTES && validateArchiveIntegrity(tempZipFile)) {
                                    downloadSucceeded = true
                                } else {
                                    tempZipFile.delete()
                                }
                            }

                            if (downloadSucceeded) break
                        } catch (e: Exception) {
                            Log.w(TAG, "Download attempt failed from $url: ${e.message}")
                            if (tempZipFile.exists()) tempZipFile.delete()
                            if (StorageSpace.isOutOfSpace(e)) {
                                return@withContext failInstall(appContext, StorageSpace.outOfSpaceMessage(ENV_LABEL))
                            }
                        }
                    }
                }

                is BootstrapSource.DirectUrl -> {
                    val customUrl = source.url.trim()
                    if (customUrl.isBlank() || !customUrl.startsWith("http")) {
                        val errorMsg = "Invalid download URL. Please provide a valid http/https direct link."
                        updateInstallNotification(appContext, "Installation Failed", errorMsg, -2, ongoing = false, force = true)
                        _installerState.value = LocalInstallerState.Error(errorMessage = errorMsg, canRetry = true)
                        return@withContext false
                    }

                    _installerState.value = LocalInstallerState.Downloading(
                        bytesDownloaded = 0L,
                        totalBytes = 35 * 1024 * 1024L,
                        progressFraction = 0.05f,
                        speedText = "Connecting direct URL...",
                        currentPackageName = customUrl.substringAfterLast("/").take(30)
                    )
                    updateInstallNotification(appContext, "Downloading Linux Rootfs", "Connecting direct URL...", -1)

                    try {
                        val request = Request.Builder()
                            .url(customUrl)
                            .header("User-Agent", "GeminiApp-LocalTerminal/${Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64"}")
                            .build()

                        httpClient.newCall(request).execute().use { response ->
                            if (!response.isSuccessful) {
                                val errorMsg = "Server returned HTTP ${response.code} for: $customUrl"
                                updateInstallNotification(appContext, "Installation Failed", errorMsg, -2, ongoing = false, force = true)
                                _installerState.value = LocalInstallerState.Error(errorMessage = errorMsg, canRetry = true)
                                return@withContext false
                            }

                            val body = response.body
                            if (body == null) {
                                updateInstallNotification(appContext, "Installation Failed", "Empty response body", -2, ongoing = false, force = true)
                                _installerState.value = LocalInstallerState.Error(errorMessage = "Empty response body received from URL.", canRetry = true)
                                return@withContext false
                            }

                            val contentLength = body.contentLength()
                            val expectedTotal = if (contentLength > 0) contentLength else 35 * 1024 * 1024L
                            var bytesReadTotal = 0L
                            val startTime = System.currentTimeMillis()

                            val buffer = ByteArray(64 * 1024)
                            FileOutputStream(tempZipFile).use { outStream ->
                                body.byteStream().use { inStream ->
                                    var read: Int
                                    var lastUpdate = System.currentTimeMillis()
                                    while (inStream.read(buffer).also { read = it } != -1) {
                                        outStream.write(buffer, 0, read)
                                        bytesReadTotal += read

                                        val now = System.currentTimeMillis()
                                        if (now - lastUpdate > 120) {
                                            val elapsedSec = (now - startTime) / 1000.0
                                            val speed = if (elapsedSec > 0) bytesReadTotal / elapsedSec else 0.0
                                            val speedFormatted = "${formatFileSize(speed.toLong())}/s"
                                            val fraction = (bytesReadTotal.toFloat() / expectedTotal.toFloat()).coerceIn(0.05f, 0.95f)

                                            _installerState.value = LocalInstallerState.Downloading(
                                                bytesDownloaded = bytesReadTotal,
                                                totalBytes = expectedTotal,
                                                progressFraction = fraction,
                                                speedText = speedFormatted,
                                                currentPackageName = customUrl.substringAfterLast("/").take(25)
                                            )
                                            val pct = (fraction * 100).toInt()
                                            updateInstallNotification(appContext, "Downloading Linux Rootfs ($pct%)", speedFormatted, pct)
                                            lastUpdate = now
                                        }
                                    }
                                }
                            }
                            finalDownloadedSize = tempZipFile.length()
                            if (finalDownloadedSize < MIN_BOOTSTRAP_SIZE_BYTES) {
                                val errorMsg = "Downloaded file from URL is only ${formatFileSize(finalDownloadedSize)} (< 10 MB required)."
                                tempZipFile.delete()
                                updateInstallNotification(appContext, "Installation Failed", errorMsg, -2, ongoing = false, force = true)
                                _installerState.value = LocalInstallerState.Error(errorMessage = errorMsg, canRetry = true)
                                return@withContext false
                            }
                            if (!validateArchiveIntegrity(tempZipFile)) {
                                val errorMsg = "Downloaded file is not a valid archive."
                                tempZipFile.delete()
                                updateInstallNotification(appContext, "Installation Failed", errorMsg, -2, ongoing = false, force = true)
                                _installerState.value = LocalInstallerState.Error(errorMessage = errorMsg, canRetry = true)
                                return@withContext false
                            }
                            downloadSucceeded = true
                        }
                    } catch (e: Exception) {
                        if (tempZipFile.exists()) tempZipFile.delete()
                        val errorMsg = if (StorageSpace.isOutOfSpace(e)) StorageSpace.outOfSpaceMessage(ENV_LABEL)
                        else "Direct download failed: ${e.localizedMessage ?: e.message}"
                        return@withContext failInstall(appContext, errorMsg)
                    }
                }

                is BootstrapSource.LocalZipUri -> {
                    _installerState.value = LocalInstallerState.Downloading(
                        bytesDownloaded = 0L,
                        totalBytes = 35 * 1024 * 1024L,
                        progressFraction = 0.1f,
                        speedText = "Importing file...",
                        currentPackageName = "Local Archive"
                    )
                    updateInstallNotification(appContext, "Importing Linux Rootfs", "Importing archive file...", -1, force = true)

                    try {
                        val inStream = appContext.contentResolver.openInputStream(source.uri)
                            ?: throw IOException("Could not open input stream from chosen file")

                        var bytesReadTotal = 0L
                        val buffer = ByteArray(64 * 1024)
                        FileOutputStream(tempZipFile).use { outStream ->
                            inStream.use { input ->
                                var read: Int
                                while (input.read(buffer).also { read = it } != -1) {
                                    outStream.write(buffer, 0, read)
                                    bytesReadTotal += read
                                }
                            }
                        }
                        finalDownloadedSize = tempZipFile.length()
                        if (finalDownloadedSize < MIN_BOOTSTRAP_SIZE_BYTES) {
                            val errorMsg = "Selected file is only ${formatFileSize(finalDownloadedSize)} (< 10 MB minimum required)."
                            tempZipFile.delete()
                            updateInstallNotification(appContext, "Installation Failed", errorMsg, -2, ongoing = false, force = true)
                            _installerState.value = LocalInstallerState.Error(errorMessage = errorMsg, canRetry = true)
                            return@withContext false
                        }
                        if (!validateArchiveIntegrity(tempZipFile)) {
                            val errorMsg = "The selected file (${formatFileSize(finalDownloadedSize)}) is not a valid or readable archive."
                            tempZipFile.delete()
                            updateInstallNotification(appContext, "Installation Failed", errorMsg, -2, ongoing = false, force = true)
                            _installerState.value = LocalInstallerState.Error(errorMessage = errorMsg, canRetry = true)
                            return@withContext false
                        }
                        downloadSucceeded = true
                    } catch (e: Exception) {
                        if (tempZipFile.exists()) tempZipFile.delete()
                        val errorMsg = if (StorageSpace.isOutOfSpace(e)) StorageSpace.outOfSpaceMessage(ENV_LABEL)
                        else "Failed to import selected ZIP file: ${e.localizedMessage ?: e.message}"
                        return@withContext failInstall(appContext, errorMsg)
                    }
                }
            }

            if (!downloadSucceeded || !tempZipFile.exists() || tempZipFile.length() < MIN_BOOTSTRAP_SIZE_BYTES) {
                val errorMsg = "Bootstrap archive is missing or invalid (< 10 MB). Please check source and retry."
                Log.e(TAG, errorMsg)
                updateInstallNotification(appContext, "Installation Failed", errorMsg, -2, ongoing = false, force = true)
                _installerState.value = LocalInstallerState.Error(
                    errorMessage = errorMsg,
                    canRetry = true
                )
                return@withContext false
            }

            // Check if this file is a GZIP/XZ tarball or a ZIP archive
            var innerZipFound: File? = null
            var isDebsOnlyArchive = false
            var isGzipTar = false
            var isXzTar = false

            val headerBytes = ByteArray(6)
            try {
                FileInputStream(tempZipFile).use { it.read(headerBytes) }
            } catch (_: Exception) {}

            if (headerBytes.size >= 2 && headerBytes[0] == 0x1f.toByte() && headerBytes[1] == 0x8b.toByte()) {
                isGzipTar = true
            } else if (headerBytes.size >= 2 && headerBytes[0] == 0xFD.toByte() && headerBytes[1] == 0x37.toByte()) {
                isXzTar = true
            } else {
                try {
                    java.util.zip.ZipFile(tempZipFile).use { outerZip ->
                        val entries = outerZip.entries()
                        var hasRootfsFiles = false
                        while (entries.hasMoreElements()) {
                            val entry = entries.nextElement()
                            val name = entry.name
                            val isInnerBootstrapZip = if (isTermuxPackage(appContext)) {
                                (name.endsWith(".zip") && name.contains("bootstrap")) || (name.endsWith(".zip") && !name.contains("__MACOSX"))
                            } else {
                                name.endsWith(".zip") && !name.contains("/")
                            }
                            if (isInnerBootstrapZip) {
                                val innerFile = File(appContext.cacheDir, "inner_bootstrap.zip")
                                outerZip.getInputStream(entry).use { inStream ->
                                    FileOutputStream(innerFile).use { outStream ->
                                        inStream.copyTo(outStream)
                                    }
                                }
                                innerZipFound = innerFile
                                break
                            }
                            if (name.contains("bin/") || name.contains("usr/")) {
                                hasRootfsFiles = true
                            }
                            if (name.endsWith("debs.tar.gz") || name.endsWith(".deb")) {
                                isDebsOnlyArchive = true
                            }
                        }
                        if (!hasRootfsFiles && isDebsOnlyArchive && innerZipFound == null) {
                            isDebsOnlyArchive = true
                        } else {
                            isDebsOnlyArchive = false
                        }
                    }
                } catch (e: Exception) {
                    if (StorageSpace.isOutOfSpace(e)) throw e
                    Log.w(TAG, "Error inspecting outer ZIP structure: ${e.message}")
                }
            }

            val inner = innerZipFound
            val archiveToExtract = if (inner != null && inner.exists() && inner.length() > 0) {
                tempZipFile.delete()
                inner
            } else {
                tempZipFile
            }

            val unpackedZipBytes = if (isGzipTar || isXzTar || isDebsOnlyArchive) 0L else runCatching {
                java.util.zip.ZipFile(archiveToExtract).use { z -> z.entries().asSequence().sumOf { it.size.coerceAtLeast(0L) } }
            }.getOrDefault(0L)
            val unpackBytes = if (unpackedZipBytes > 0L) unpackedZipBytes else (archiveToExtract.length() * UNPACK_RATIO).toLong()
            StorageSpace.shortage(appContext.filesDir, unpackBytes + StorageSpace.MARGIN_BYTES, ENV_LABEL)?.let { shortage ->
                archiveToExtract.delete()
                log("❌ $shortage")
                return@withContext failInstall(appContext, shortage)
            }

            unpackStarted = true
            // STEP 2: Extract verified bootstrap archive
            val archiveFormatName = if (isXzTar) "XZ" else if (isGzipTar) "GZIP" else if (isDebsOnlyArchive) "DEB" else "ZIP"
            log("Archive ready: ${formatFileSize(archiveToExtract.length())}, format=$archiveFormatName")
            Log.d(TAG, "Extracting verified bootstrap archive (${formatFileSize(archiveToExtract.length())}, format=$archiveFormatName)...")
            _installerState.value = LocalInstallerState.Extracting(
                extractedFilesCount = 0,
                totalFilesEstimate = if (isDebsOnlyArchive) 155 else 1200,
                progressFraction = 0.05f,
                currentFileName = "Preparing directory structure..."
            )
            updateInstallNotification(appContext, "Extracting Linux Rootfs (0%)", "Preparing directory structure...", 0, force = true)

            // Reset target directory for a clean install
            if (!isTermuxPackage(appContext)) {
                val ubuntuDir = getUbuntuRootDir(appContext)
                if (ubuntuDir.exists()) {
                    ubuntuDir.deleteRecursively()
                }
                ubuntuDir.mkdirs()
            } else {
                if (prefixDir.exists()) {
                    prefixDir.deleteRecursively()
                }
                prefixDir.mkdirs()
                binDir.mkdirs()
                libDir.mkdirs()
                etcDir.mkdirs()
                tmpDir.mkdirs()
            }

            var extractedCount = 0

            if (isDebsOnlyArchive) {
                log("Unpacking DEB packages from archive into ${prefixDir.absolutePath}...")
                extractDebsArchive(archiveToExtract, prefixDir, appContext) { count, total, pkgName ->
                    val fraction = (count.toFloat() / total.toFloat()).coerceIn(0.05f, 0.95f)
                    _installerState.value = LocalInstallerState.Extracting(
                        extractedFilesCount = count,
                        totalFilesEstimate = total,
                        progressFraction = fraction,
                        currentFileName = "Unpacking package: $pkgName"
                    )
                    val pct = (fraction * 100).toInt()
                    updateInstallNotification(appContext, "Extracting Packages ($pct%)", "Unpacking $pkgName ($count/$total)", pct)
                }
            } else if (isGzipTar || isXzTar) {
                val isUbuntuMode = !isTermuxPackage(appContext)
                val destDir = if (isUbuntuMode) getUbuntuRootDir(appContext) else prefixDir
                log("Extracting rootfs files from $archiveFormatName tarball into ${destDir.absolutePath}...")

                val rawStream = BufferedInputStream(FileInputStream(archiveToExtract))
                val compressedStream: InputStream = if (isXzTar) {
                    XZCompressorInputStream(rawStream)
                } else {
                    GzipCompressorInputStream(rawStream)
                }
                TarArchiveInputStream(compressedStream).use { tarIn ->
                    var entry: TarArchiveEntry? = tarIn.nextEntry
                    while (entry != null) {
                        val rawName = entry.name
                        val cleanPath = rawName.removePrefix("./").removePrefix("/")
                        if (cleanPath.isNotEmpty()) {
                            val isHomePath = cleanPath.startsWith("home/") || cleanPath.contains("/files/home/")
                            val targetFile = if (isHomePath) {
                                val relHome = cleanPath
                                    .replaceFirst(Regex("^.*?files/home/"), "")
                                    .removePrefix("home/")
                                    .removePrefix("./")
                                if (relHome.isBlank()) null else File(homeDir, relHome)
                            } else if (isUbuntuMode) {
                                val relUbuntu = ubuntuLegacyRelativePath(cleanPath)
                                if (relUbuntu.isBlank() || relUbuntu == "/") null else File(destDir, relUbuntu)
                            } else {
                                val entryName = cleanPath
                                    .replaceFirst(Regex("^.*?files/usr/"), "")
                                    .replaceFirst(Regex("^.*?files/"), "")
                                    .removePrefix("usr/")
                                    .removePrefix("./")
                                if (entryName.isBlank() || entryName == "/") null else File(prefixDir, entryName)
                            }

                            if (targetFile != null) {
                                targetFile.parentFile?.let { p ->
                                    if (!p.exists()) {
                                        p.mkdirs()
                                        try { Os.chmod(p.absolutePath, 493) } catch (_: Exception) {}
                                    }
                                }

                                if (entry.isSymbolicLink) {
                                    if (targetFile.exists() || isSymlink(targetFile)) {
                                        targetFile.setWritable(true, true)
                                        try { targetFile.delete() } catch (_: Exception) {}
                                    }
                                    val rawLinkTarget = entry.linkName
                                    if (!rawLinkTarget.isNullOrBlank()) {
                                        val symlinkTarget = if (isUbuntuMode) {
                                            rawLinkTarget
                                        } else {
                                            TermuxPrefixRepair.rewriteTermuxPathTarget(
                                                rawTarget = rawLinkTarget,
                                                prefixPath = prefixDir.absolutePath,
                                                homePath = homeDir.absolutePath,
                                                targetPackageName = appContext.packageName
                                            )
                                        }
                                        try {
                                            Os.symlink(symlinkTarget, targetFile.absolutePath)
                                        } catch (e: Exception) {
                                            Log.w(TAG, "Failed creating symlink $cleanPath -> $symlinkTarget: ${e.message}")
                                        }
                                    }
                                } else if (entry.isLink) {
                                    if (targetFile.exists() || isSymlink(targetFile)) {
                                        targetFile.setWritable(true, true)
                                        try { targetFile.delete() } catch (_: Exception) {}
                                    }
                                    val hardTarget = if (isUbuntuMode) {
                                        val rel = ubuntuLegacyRelativePath(entry.linkName.removePrefix("./").removePrefix("/"))
                                        if (rel.isBlank() || rel == "/") null else File(destDir, rel)
                                    } else {
                                        TermuxPrefixRepair.rewriteTarHardlinkTarget(entry.linkName, prefixDir, homeDir)
                                    }
                                    if (hardTarget != null && hardTarget.exists()) {
                                        try {
                                            Os.link(hardTarget.absolutePath, targetFile.absolutePath)
                                        } catch (_: Exception) {
                                            runCatching { hardTarget.copyTo(targetFile, overwrite = true) }
                                        }
                                    }
                                } else if (entry.isDirectory) {
                                    targetFile.mkdirs()
                                    val dirMode = if (isUbuntuMode && entry.mode != 0) {
                                        (entry.mode and 511) or 448
                                    } else if (entry.mode != 0) (entry.mode and 511) or 493 else 493
                                    try { Os.chmod(targetFile.absolutePath, dirMode) } catch (_: Exception) {}
                                } else {
                                    if (targetFile.exists() || isSymlink(targetFile)) {
                                        targetFile.setWritable(true, true)
                                        try { targetFile.delete() } catch (_: Exception) {}
                                    }
                                    try {
                                        FileOutputStream(targetFile).use { fos ->
                                            tarIn.copyTo(fos)
                                        }
                                        val unixMode = entry.mode and 511
                                        val isExecutableDir = targetFile.parentFile?.name in listOf("bin", "libexec", "applets", "sbin")
                                        val isExecutablePath = targetFile.absolutePath.contains("/bin/") || targetFile.absolutePath.contains("/libexec/")
                                        if (isUbuntuMode && unixMode != 0) {
                                            // Exact mode from the rootfs tarball (e.g. /etc/shadow 0640)
                                            try { Os.chmod(targetFile.absolutePath, unixMode) } catch (_: Exception) {}
                                        } else if (isExecutableDir || isExecutablePath || !targetFile.name.contains(".")) {
                                            targetFile.setExecutable(true, false)
                                            targetFile.setReadable(true, false)
                                            targetFile.setWritable(true, true)
                                            try { Os.chmod(targetFile.absolutePath, if (unixMode != 0) unixMode or 493 else 493) } catch (_: Exception) {}
                                        } else {
                                            targetFile.setReadable(true, false)
                                            try { Os.chmod(targetFile.absolutePath, if (unixMode != 0) unixMode or 420 else 420) } catch (_: Exception) {}
                                        }
                                    } catch (e: Exception) {
                                        if (StorageSpace.isOutOfSpace(e)) throw e
                                        Log.w(TAG, "Error extracting $rawName to ${targetFile.absolutePath}: ${e.message}")
                                    }
                                }
                            }
                        }

                        extractedCount++
                        if (extractedCount % 50 == 0) {
                            val fraction = (extractedCount.toFloat() / (extractedCount + 300).toFloat()).coerceIn(0.05f, 0.95f)
                            _installerState.value = LocalInstallerState.Extracting(
                                extractedFilesCount = extractedCount,
                                totalFilesEstimate = extractedCount + 300,
                                progressFraction = fraction,
                                currentFileName = rawName
                            )
                            val pct = (fraction * 100).toInt()
                            updateInstallNotification(appContext, "Extracting Rootfs ($pct%)", rawName.substringAfterLast("/"), pct)
                        }
                        entry = tarIn.nextEntry
                    }
                }
            } else {
                val isUbuntuMode = !isTermuxPackage(appContext)
                val destDir = if (isUbuntuMode) getUbuntuRootDir(appContext) else prefixDir
                log("Extracting rootfs files from ZIP into ${destDir.absolutePath}...")
                val symlinksFromTxt = mutableListOf<Pair<String, String>>()
                CommonsZipFile(archiveToExtract).use { zip ->
                    val entriesList = zip.entries.toList()
                    val totalEntries = entriesList.size
                    // Rootfs-relative layout (backup_proot_ubuntu): no "ubuntu/" or host ".../files/ubuntu/" prefix
                    val isRootfsRelativeZip = isUbuntuMode && entriesList.none { e ->
                        val n = e.name.removePrefix("./")
                        n.startsWith("ubuntu/") || ubuntuHostPrefixRegex.containsMatchIn(n)
                    }
                    if (isUbuntuMode) log("Ubuntu ZIP layout: ${if (isRootfsRelativeZip) "rootfs-relative" else "ubuntu/ prefixed"}")

                    for (entry in entriesList) {
                        val rawName = entry.name

                        if (rawName == "SYMLINKS.txt" || rawName.endsWith("/SYMLINKS.txt")) {
                            try {
                                zip.getInputStream(entry).bufferedReader(Charsets.UTF_8).useLines { lines ->
                                    lines.forEach { line ->
                                        val trimmed = line.trim()
                                        if (trimmed.isNotEmpty()) {
                                            val parts = trimmed.split("←")
                                            if (parts.size == 2) {
                                                symlinksFromTxt.add(Pair(parts[0].trim(), parts[1].trim()))
                                            }
                                        }
                                    }
                                }
                            } catch (e: Exception) {
                                Log.w(TAG, "Failed reading SYMLINKS.txt: ${e.message}")
                            }
                            continue
                        }

                        val cleanPath = rawName.removePrefix("./")
                        val isHomePath = !isRootfsRelativeZip && (cleanPath.startsWith("home/") || cleanPath.contains("/files/home/"))
                        val targetFile = if (isRootfsRelativeZip) {
                            if (cleanPath.isBlank() || cleanPath == "/") null else File(destDir, cleanPath)
                        } else if (isHomePath) {
                            val relHome = cleanPath
                                .replaceFirst(Regex("^.*?files/home/"), "")
                                .removePrefix("home/")
                                .removePrefix("./")
                            if (relHome.isBlank()) null else File(homeDir, relHome)
                        } else if (isUbuntuMode) {
                            val relUbuntu = ubuntuLegacyRelativePath(cleanPath)
                            if (relUbuntu.isBlank() || relUbuntu == "/") null else File(destDir, relUbuntu)
                        } else {
                            val entryName = cleanPath
                                .replaceFirst(Regex("^.*?files/usr/"), "")
                                .replaceFirst(Regex("^.*?files/"), "")
                                .removePrefix("usr/")
                                .removePrefix("./")
                            if (entryName.isBlank() || entryName == "/") null else File(prefixDir, entryName)
                        }

                        if (targetFile != null) {
                            val unixMode = entry.unixMode

                            if (entry.isUnixSymlink) {
                                try {
                                    targetFile.parentFile?.let { p ->
                                        if (!p.exists()) {
                                            p.mkdirs()
                                            try { Os.chmod(p.absolutePath, 493) } catch (_: Exception) {}
                                        }
                                    }
                                    if (targetFile.exists() || isSymlink(targetFile)) {
                                        targetFile.setWritable(true, true)
                                        try { targetFile.delete() } catch (_: Exception) {}
                                    }
                                    val rawSymlinkTarget = zip.getUnixSymlink(entry)
                                    if (!rawSymlinkTarget.isNullOrBlank()) {
                                        val symlinkTarget = if (isUbuntuMode) {
                                            rawSymlinkTarget
                                        } else {
                                            TermuxPrefixRepair.rewriteTermuxPathTarget(
                                                rawTarget = rawSymlinkTarget,
                                                prefixPath = prefixDir.absolutePath,
                                                homePath = homeDir.absolutePath,
                                                targetPackageName = appContext.packageName
                                            )
                                        }
                                        Os.symlink(symlinkTarget, targetFile.absolutePath)
                                    }
                                } catch (e: Exception) {
                                    Log.w(TAG, "Failed creating embedded symlink for $rawName: ${e.message}")
                                }
                            } else if (entry.isDirectory) {
                                targetFile.mkdirs()
                                val dirMode = if (unixMode != 0) unixMode else 493 // 0755
                                try {
                                    Os.chmod(targetFile.absolutePath, if (isUbuntuMode) dirMode or 448 else dirMode)
                                } catch (e: Exception) {
                                    Log.w(TAG, "chmod failed on directory ${targetFile.name}: ${e.message}")
                                }
                            } else {
                                targetFile.parentFile?.let { p ->
                                    if (!p.exists()) {
                                        p.mkdirs()
                                        try { Os.chmod(p.absolutePath, 493) } catch (_: Exception) {}
                                    }
                                }

                                if (targetFile.exists() || isSymlink(targetFile)) {
                                    targetFile.setWritable(true, true)
                                    try {
                                        targetFile.delete()
                                    } catch (_: Exception) {}
                                }

                                try {
                                    zip.getInputStream(entry).use { inStream ->
                                        FileOutputStream(targetFile).use { fos ->
                                            inStream.copyTo(fos)
                                        }
                                    }

                                    // Apply exact Unix mode recorded in the ZIP header
                                    if (unixMode != 0) {
                                        try {
                                            Os.chmod(targetFile.absolutePath, if (isUbuntuMode) unixMode and 511 else unixMode)
                                        } catch (e: Exception) {
                                            Log.w(TAG, "chmod failed on ${targetFile.name} (mode $unixMode): ${e.message}")
                                        }
                                    } else {
                                        // Fallback if ZIP had no Unix attributes
                                        val isExecutableDir = targetFile.parentFile?.name in listOf("bin", "libexec", "applets", "sbin")
                                        val isExecutablePath = targetFile.absolutePath.contains("/bin/") || targetFile.absolutePath.contains("/libexec/")
                                        if (isExecutableDir || isExecutablePath || !targetFile.name.contains(".")) {
                                            targetFile.setExecutable(true, false)
                                        }
                                        targetFile.setReadable(true, false)
                                        targetFile.setWritable(true, true)
                                    }
                                } catch (e: Exception) {
                                    if (StorageSpace.isOutOfSpace(e)) throw e
                                    Log.w(TAG, "Non-fatal error extracting ${rawName} to ${targetFile.absolutePath}: ${e.message}")
                                }
                            }
                        }

                        extractedCount++
                        if (extractedCount % 20 == 0 || extractedCount == totalEntries) {
                            val fraction = (extractedCount.toFloat() / totalEntries.toFloat()).coerceIn(0.05f, 0.95f)
                            _installerState.value = LocalInstallerState.Extracting(
                                extractedFilesCount = extractedCount,
                                totalFilesEstimate = totalEntries,
                                progressFraction = fraction,
                                currentFileName = rawName
                            )
                            val pct = (fraction * 100).toInt()
                            updateInstallNotification(appContext, "Extracting Rootfs ($pct%)", rawName.substringAfterLast("/"), pct)
                        }
                    }

                    // Apply all symlinks listed in SYMLINKS.txt
                    if (symlinksFromTxt.isNotEmpty()) {
                        log("Creating ${symlinksFromTxt.size} symlinks from SYMLINKS.txt...")
                        for ((target, linkRelPath) in symlinksFromTxt) {
                            try {
                                val cleanRel = linkRelPath.removePrefix("./")
                                val isHome = cleanRel.startsWith("home/") || cleanRel.contains("/files/home/")
                                val linkFile = if (isHome) {
                                    val relHome = cleanRel
                                        .replaceFirst(Regex("^.*?files/home/"), "")
                                        .removePrefix("home/")
                                        .removePrefix("./")
                                    if (relHome.isBlank()) null else File(homeDir, relHome)
                                } else if (isUbuntuMode) {
                                    val relUbuntu = ubuntuLegacyRelativePath(cleanRel)
                                    if (relUbuntu.isBlank() || relUbuntu == "/") null else File(destDir, relUbuntu)
                                } else {
                                    val relUsr = cleanRel
                                        .replaceFirst(Regex("^.*?files/usr/"), "")
                                        .replaceFirst(Regex("^.*?files/"), "")
                                        .removePrefix("usr/")
                                        .removePrefix("./")
                                    if (relUsr.isBlank() || relUsr == "/") null else File(prefixDir, relUsr)
                                }

                                if (linkFile != null) {
                                    linkFile.parentFile?.let { p ->
                                        if (!p.exists()) {
                                            p.mkdirs()
                                            try { Os.chmod(p.absolutePath, 493) } catch (_: Exception) {}
                                        }
                                    }
                                    if (linkFile.exists() || isSymlink(linkFile)) {
                                        linkFile.setWritable(true, true)
                                        try { linkFile.delete() } catch (_: Exception) {}
                                    }
                                    val rewrittenTarget = if (isUbuntuMode) {
                                        target
                                    } else {
                                        TermuxPrefixRepair.rewriteTermuxPathTarget(
                                            rawTarget = target,
                                            prefixPath = prefixDir.absolutePath,
                                            homePath = homeDir.absolutePath,
                                            targetPackageName = appContext.packageName
                                        )
                                    }
                                    Os.symlink(rewrittenTarget, linkFile.absolutePath)
                                }
                            } catch (e: Exception) {
                                Log.w(TAG, "Error creating symlink for $linkRelPath -> $target: ${e.message}")
                            }
                        }
                    }
                }
            }

            // Clean up downloaded zip
            tempZipFile.delete()

            // STEP 3: Configure Shell Profiles & Environment
            log("Configuring shell profiles (.bashrc) and directory permissions...")
            _installerState.value = LocalInstallerState.Configuring(
                stepDescription = "Configuring shell profiles, paths, and environment...",
                progressFraction = 0.90f
            )
            updateInstallNotification(appContext, "Configuring Linux Environment (90%)", "Configuring paths, permissions, and shell profiles...", 90, force = true)
            
            if (!isTermuxPackage(appContext)) {
                val ubuntuDir = getUbuntuRootDir(appContext)
                setupProotDistroUbuntuFixups(appContext, ubuntuDir)
                log("Finalizing initial dpkg package triggers...")
                executeCommand(
                    command = "DEBIAN_FRONTEND=noninteractive dpkg --configure -a",
                    context = appContext
                )
            } else {
                runCatching { LocalServerManager.ensureBridgeBinary(appContext) }
                configureEnvironmentFiles(appContext, prefixDir, binDir, etcDir, homeDir, projectsDir)
                val initialRepair = TermuxPrefixRepair.repairPrefixDirectories(
                    prefixDir = prefixDir,
                    homeDir = homeDir,
                    packageName = appContext.packageName,
                    createBackup = false
                )
                if (initialRepair.madeLocalChanges || initialRepair.brokenPackages.isNotEmpty()) {
                    log("Prefix sweep: symlinks=${initialRepair.retargetedSymlinks}, alt=${initialRepair.rewrittenAlternativesFiles}, keyring=${initialRepair.restoredKeyrings}, dpkgDb=${initialRepair.rewrittenDpkgDbFiles}, pendingReinstall=${initialRepair.brokenPackages}")
                }
            }

            // STEP 4: Strict Verification
            _installerState.value = LocalInstallerState.Verifying(
                testName = "Verifying Linux environment and shell execution..."
            )
            updateInstallNotification(appContext, "Verifying Installation (95%)", "Testing shell environment...", 95, force = true)
            delay(200)

            val checkDir = if (!isTermuxPackage(appContext)) getUbuntuRootDir(appContext) else prefixDir
            val installedSize = calculateDirectorySize(checkDir)
            val installedSizeStr = formatFileSize(installedSize)
            log("Total installed rootfs size: $installedSizeStr ($installedSize bytes)")

            if (installedSize < 5 * 1024 * 1024L) {
                val errorMsg = "Verification failed: installed package directory is too small ($installedSizeStr). Installation is incomplete."
                log("❌ $errorMsg")
                cleanupFailedInstall(appContext, authPreferences)
                updateInstallNotification(appContext, "Installation Failed", errorMsg, -2, ongoing = false, force = true)
                _installerState.value = LocalInstallerState.Error(
                    errorMessage = errorMsg,
                    canRetry = true
                )
                return@withContext false
            }

            log("Running verification test command in shell...")
            val testRes = executeCommand(
                command = "echo 'GEMINI_LOCAL_TOOLS_OK' && pwd && which bash",
                context = appContext
            )
            log("Verification output: ${testRes.output.trim()}")

            if (!testRes.output.contains("GEMINI_LOCAL_TOOLS_OK")) {
                val errorMsg = "Shell verification test failed: ${testRes.output}"
                log("❌ $errorMsg")
                cleanupFailedInstall(appContext, authPreferences)
                updateInstallNotification(appContext, "Installation Failed", errorMsg, -2, ongoing = false, force = true)
                _installerState.value = LocalInstallerState.Error(
                    errorMessage = errorMsg,
                    canRetry = true
                )
                return@withContext false
            }

            // Save installation state in preferences
            authPreferences.setLocalToolsInstalled(true, BOOTSTRAP_VERSION)
            authPreferences.setLocalToolsEnabled(true)
            authPreferences.setTerminalToolEnabled(true)

            _installerState.value = LocalInstallerState.Success(
                message = "Termux Linux environment verified and installed successfully!",
                prefixPath = prefixDir.absolutePath,
                totalDiskUsageFormatted = getFormattedDiskSpace(appContext)
            )
            updateInstallNotification(appContext, "Installation Complete", "Termux Linux environment is verified and ready!", 100, ongoing = false, force = true)
            log("✅ Local environment ready and verified! Total space: ${getFormattedDiskSpace(appContext)}")
            LocalTerminalManager.autoLaunchServerIfReady(appContext)
            managerScope.launch {
                runCatching {
                    TermuxPrefixRepair.repairTermuxPrefixIfNeeded(
                        context = appContext,
                        force = true,
                        allowPackageReinstall = true
                    )
                }
            }
            return@withContext true

        } catch (e: Exception) {
            Log.e(TAG, "Failed to install local tools: ${e.message}", e)
            if (StorageSpace.isOutOfSpace(e)) {
                File(appContext.cacheDir, "bootstrap-$arch-download.zip").delete()
                File(appContext.cacheDir, "inner_bootstrap.zip").delete()
                if (unpackStarted) prefixDir.deleteRecursively()
                cleanupFailedInstall(appContext, authPreferences)
                log("❌ Out of storage: ${e.message}")
                return@withContext failInstall(appContext, StorageSpace.outOfSpaceMessage(ENV_LABEL))
            }
            cleanupFailedInstall(appContext, authPreferences)
            return@withContext failInstall(appContext, "Installation failed: ${e.localizedMessage ?: e.message}")
        }
    }

    private fun failInstall(appContext: Context, errorMsg: String): Boolean {
        updateInstallNotification(appContext, "Installation Failed", errorMsg, -2, ongoing = false, force = true)
        _installerState.value = LocalInstallerState.Error(errorMessage = errorMsg, canRetry = true)
        return false
    }

    private suspend fun cleanupFailedInstall(context: Context, authPreferences: AuthPreferences) {
        try {
            log("🧹 Cleaning up incomplete/failed installation via uninstaller (resetEnvironment)...")
            resetEnvironment(context)
            authPreferences.setLocalToolsInstalled(false)
            authPreferences.setLocalToolsEnabled(false)
            authPreferences.setTerminalToolEnabled(false)
        } catch (e: Exception) {
            Log.w(TAG, "Cleanup error: ${e.message}")
        }
    }

    private fun validateArchiveIntegrity(file: File): Boolean {
        if (!file.exists() || file.length() < MIN_BOOTSTRAP_SIZE_BYTES) {
            Log.w(TAG, "File size check failed: ${file.length()} bytes (< 10 MB required)")
            return false
        }
        return try {
            val header = ByteArray(6)
            FileInputStream(file).use { it.read(header) }
            val isGzip = header.size >= 2 && header[0] == 0x1f.toByte() && header[1] == 0x8b.toByte()
            val isXz = header.size >= 2 && header[0] == 0xFD.toByte() && header[1] == 0x37.toByte()
            if (isXz) {
                TarArchiveInputStream(XZCompressorInputStream(BufferedInputStream(FileInputStream(file)))).use { tarIn ->
                    tarIn.nextEntry != null
                }
            } else if (isGzip) {
                TarArchiveInputStream(GzipCompressorInputStream(BufferedInputStream(FileInputStream(file)))).use { tarIn ->
                    tarIn.nextEntry != null
                }
            } else {
                java.util.zip.ZipFile(file).use { zip ->
                    val count = zip.size()
                    Log.d(TAG, "validateArchiveIntegrity: ZIP contains $count entries")
                    count > 0
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Archive integrity error: ${e.message}", e)
            false
        }
    }

    private val ubuntuHostPrefixRegex = Regex("^(?:.*/)?files/ubuntu/")

    private fun ubuntuLegacyRelativePath(cleanPath: String): String =
        cleanPath
            .replaceFirst(ubuntuHostPrefixRegex, "")
            .replaceFirst(Regex("^ubuntu-[^/]+/"), "")
            .removePrefix("ubuntu/")
            .removePrefix("./")

    private fun isSymlink(file: File): Boolean {
        return try {
            val canon = if (file.parent == null) file else File(file.parentFile?.canonicalFile, file.name)
            canon.canonicalFile != canon.absoluteFile
        } catch (_: Exception) {
            false
        }
    }

    private fun extractGlibcMinAsset(context: Context, prefixDir: File): Boolean {
        log("Checking for bundled minimal Glibc runtime...")
        // shipped xz-compressed: 4.3 MB -> 1.2 MB in the APK
        val assetName = "glibc-min-arm64.tar.xz"
        val inStream = try {
            context.assets.open(assetName)
        } catch (e: Exception) {
            log("ℹ Minimal Glibc asset ($assetName) not found in APK: ${e.message}")
            return false
        }

        return try {
            val glibcDir = File(prefixDir, "glibc")
            glibcDir.mkdirs()
            File(glibcDir, "lib").mkdirs()
            File(glibcDir, "etc").mkdirs()

            var extractedFiles = 0
            org.tukaani.xz.XZInputStream(BufferedInputStream(inStream, 64 * 1024)).use { rawStream ->
                TarArchiveInputStream(rawStream).use { tarIn ->
                    var entry: TarArchiveEntry? = tarIn.nextEntry
                    while (entry != null) {
                        val rawName = entry.name
                        val entryName = rawName.removePrefix("glibc/").removePrefix("./glibc/").removePrefix("./")
                        if (entryName.isNotBlank() && entryName != "/") {
                            val targetFile = File(glibcDir, entryName)
                            if (entry.isDirectory) {
                                targetFile.mkdirs()
                            } else if (entry.isSymbolicLink) {
                                targetFile.parentFile?.mkdirs()
                                if (targetFile.exists() || isSymlink(targetFile)) {
                                    targetFile.delete()
                                }
                                try {
                                    Os.symlink(entry.linkName, targetFile.absolutePath)
                                } catch (e: Exception) {
                                    Log.w(TAG, "Symlink error for ${entry.name}: ${e.message}")
                                }
                            } else {
                                targetFile.parentFile?.mkdirs()
                                FileOutputStream(targetFile).use { fos ->
                                    tarIn.copyTo(fos)
                                }
                                targetFile.setExecutable(true, false)
                                targetFile.setReadable(true, false)
                                extractedFiles++
                            }
                        }
                        entry = tarIn.nextEntry
                    }
                }
            }
            log("✓ Successfully unpacked bundled Glibc runtime ($extractedFiles files) from $assetName into ${glibcDir.absolutePath}")
            true
        } catch (e: Exception) {
            val err = "❌ Failed extracting glibc-min asset: ${e.localizedMessage ?: e.message}"
            log(err)
            Log.e(TAG, err, e)
            false
        }
    }

    /**
     * Extracts the bundled ZCode CLI runtime archive (`assets/zcode/zcode-runtime.tar.xz`)
     * into `~/.local/share/zcode/current/` when missing or when `VERSION` differs.
     */
    fun extractZcodeRuntimeAsset(
        context: Context,
        homeDir: File = getHomeDir(context)
    ): Boolean {
        val assetPath = "zcode/zcode-runtime.tar.xz"
        val shareDir = File(homeDir, ".local/share/zcode")
        val targetDir = File(shareDir, "current")
        val entryFile = File(targetDir, "zcode.cjs")
        val versionFile = File(targetDir, "VERSION")
        val expectedVersion = "0.18.4"
        if (entryFile.isFile && runCatching { versionFile.readText().trim() }.getOrNull() == expectedVersion) {
            return true
        }
        val inStream = try {
            context.assets.open(assetPath)
        } catch (_: Exception) {
            return entryFile.isFile
        }
        return try {
            val stageDir = File(shareDir, "current.unpacking")
            if (stageDir.exists()) stageDir.deleteRecursively()
            stageDir.mkdirs()

            org.tukaani.xz.XZInputStream(BufferedInputStream(inStream, 64 * 1024)).use { rawStream ->
                TarArchiveInputStream(rawStream).use { tarIn ->
                    var entry: TarArchiveEntry? = tarIn.nextEntry
                    while (entry != null) {
                        val rel = entry.name.removePrefix("./")
                        if (rel.isNotBlank() && rel != "/" && !rel.contains("..")) {
                            val outFile = File(stageDir, rel)
                            if (entry.isDirectory) {
                                outFile.mkdirs()
                            } else if (!entry.isSymbolicLink) {
                                outFile.parentFile?.mkdirs()
                                FileOutputStream(outFile).use { fos -> tarIn.copyTo(fos) }
                                outFile.setReadable(true, false)
                                if (rel == "zcode.cjs") outFile.setExecutable(true, false)
                            }
                        }
                        entry = tarIn.nextEntry
                    }
                }
            }
            if (!File(stageDir, "zcode.cjs").isFile) {
                stageDir.deleteRecursively()
                return false
            }
            if (targetDir.exists()) targetDir.deleteRecursively()
            if (!stageDir.renameTo(targetDir)) {
                stageDir.copyRecursively(targetDir, overwrite = true)
                stageDir.deleteRecursively()
            }
            val binDir = File(homeDir, ".local/bin").apply { mkdirs() }
            val shBin = File(getPrefixDir(context), "bin/sh").takeIf { it.isFile }?.absolutePath ?: "/system/bin/sh"
            val nodeBin = File(getPrefixDir(context), "bin/node").takeIf { it.isFile }?.absolutePath ?: "node"
            File(binDir, "zcode").apply {
                writeText("#!$shBin\nexport ZCODE_APP_VERSION=\"${'$'}{ZCODE_APP_VERSION:-4.2.0}\"\nexec \"$nodeBin\" \"${targetDir.absolutePath}/zcode.cjs\" \"$@\"\n")
                setExecutable(true, false)
            }
            Log.i(TAG, "✓ Unpacked bundled ZCode runtime into ${targetDir.absolutePath}")
            true
        } catch (e: Exception) {
            Log.w(TAG, "Failed extracting bundled ZCode runtime: ${e.message}")
            entryFile.isFile
        }
    }

    private fun readAndroidNameservers(): List<String> {
        val ips = LinkedHashSet<String>()
        listOf("net.dns1", "net.dns2", "net.dns3").forEach { prop ->
            runCatching {
                val proc = ProcessBuilder("/system/bin/getprop", prop).redirectErrorStream(true).start()
                val valStr = proc.inputStream.bufferedReader().readText().trim()
                proc.waitFor()
                if (valStr.matches(Regex("""^\d{1,3}(\.\d{1,3}){3}$""")) || valStr.contains(':')) {
                    if (valStr.isNotBlank()) ips.add(valStr)
                }
            }
        }
        ips.add("8.8.8.8")
        ips.add("8.8.4.4")
        ips.add("1.1.1.1")
        return ips.toList()
    }

    private fun patchFixedLengthBytes(file: File, replacements: List<Pair<ByteArray, ByteArray>>) {
        if (!file.isFile || isSymlink(file)) return
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return
        var modified = false
        for ((oldBytes, newBytes) in replacements) {
            if (oldBytes.size != newBytes.size) continue
            var i = 0
            while (i <= bytes.size - oldBytes.size) {
                var match = true
                for (j in oldBytes.indices) {
                    if (bytes[i + j] != oldBytes[j]) {
                        match = false
                        break
                    }
                }
                if (match) {
                    System.arraycopy(newBytes, 0, bytes, i, newBytes.size)
                    modified = true
                    i += oldBytes.size
                } else {
                    i++
                }
            }
        }
        if (modified) {
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeBytes(bytes)
            runCatching { Os.chmod(tmp.absolutePath, 493) }
            if (!tmp.renameTo(file)) {
                tmp.delete()
            }
        }
    }

    private fun ensureSymlinkTarget(linkFile: File, targetPath: String) {
        runCatching {
            if (isSymlink(linkFile)) {
                val existing = Os.readlink(linkFile.absolutePath)
                if (existing == targetPath) return
                linkFile.delete()
            } else if (linkFile.exists()) {
                return
            }
            Os.symlink(targetPath, linkFile.absolutePath)
        }
    }

    /** Shared glibc resolver + com.termux path-patching setup for both bootstrap and self-heal. */
    private fun configureGlibcRuntimeFiles(context: Context, prefixDir: File, etcDir: File, homeDir: File) {
        etcDir.mkdirs()
        val resolvContent = readAndroidNameservers().joinToString("\n", postfix = "\n") { "nameserver $it" }
        val etcResolv = File(etcDir, "resolv.conf")
        if (!etcResolv.exists() || etcResolv.length() == 0L) {
            etcResolv.writeText(resolvContent)
            runCatching { Os.chmod(etcResolv.absolutePath, 420) }
        }
        val etcHosts = File(etcDir, "hosts")
        if (!etcHosts.exists()) {
            etcHosts.writeText("127.0.0.1 localhost\n::1 localhost\n")
            runCatching { Os.chmod(etcHosts.absolutePath, 420) }
        }

        val glibcDir = File(prefixDir, "glibc")
        val glibcEtc = File(glibcDir, "etc").apply { mkdirs() }
        File(glibcEtc, "nsswitch.conf").writeText("hosts: files dns\nnetworks: files\nprotocols: files\nservices: files\n")

        val glibcResolv = File(glibcEtc, "resolv.conf")
        if (!glibcResolv.exists() && !isSymlink(glibcResolv)) {
            runCatching { Os.symlink(etcResolv.absolutePath, glibcResolv.absolutePath) }
                .onFailure { glibcResolv.writeText(resolvContent) }
        }
        val glibcHosts = File(glibcEtc, "hosts")
        if (!glibcHosts.exists() && !isSymlink(glibcHosts)) {
            runCatching { Os.symlink(etcHosts.absolutePath, glibcHosts.absolutePath) }
                .onFailure { glibcHosts.writeText("127.0.0.1 localhost\n::1 localhost\n") }
        }

        val glibcLib = File(glibcDir, "lib")
        if (glibcLib.exists()) {
            runCatching {
                val nssDns = File(glibcLib, "libnss_dns.so")
                if (!nssDns.exists()) Os.symlink("libnss_dns.so.2", nssDns.absolutePath)
                val nssFiles = File(glibcLib, "libnss_files.so")
                if (!nssFiles.exists()) Os.symlink("libnss_files.so.2", nssFiles.absolutePath)
            }.onFailure { Log.w(TAG, "Glibc lib symlink setup: ${it.message}") }

            patchTermuxPrefixPaths(context, prefixDir, homeDir, glibcLib)
        }
        ensureTermuxAptConfig(prefixDir, etcDir, homeDir)
    }

    @Volatile
    private var lastAptReadyPrefix: String = ""

    /**
     * Ensures CA certificates, apt / dpkg directories, dynamic `aura-apt.conf` + `99-aura-tls.conf`,
     * and fixed-length `com.termux` / `ai.antigem` path patches exist so `pkg` / `apt-get` works
     * reliably in any package ID and actual runtime `$PREFIX`.
     */
    fun ensureTermuxAptAndPrefixPaths(context: Context, force: Boolean = false) {
        ensureCaCertificatesProvisioned(context)
        if (isTermuxInstalled(context)) {
            runCatching { LocalServerManager.ensureBridgeBinary(context) }
        }
        val prefixDir = getPrefixDir(context)
        val homeDir = getHomeDir(context)
        val etcDir = getEtcDir(context)
        val key = "$APT_CONFIG_REVISION:${context.packageName}:${prefixDir.absolutePath}"
        val tlsConfExists = File(etcDir, "apt/apt.conf.d/99-aura-tls.conf").exists()
        val postInvokeExists = File(etcDir, "apt/apt.conf.d/99-aura-post-invoke.conf").exists()
        val sweepScriptExists = File(prefixDir, "libexec/aura-prefix-sweep").exists()
        val dpkgWrapperExists = File(prefixDir, "libexec/aura-dpkg-wrapper").exists() &&
            (!File(prefixDir, "bin/dpkg.distrib").exists() ||
                (File(prefixDir, "bin/dpkg").isFile &&
                    runCatching { File(prefixDir, "bin/dpkg").readText().contains("aura-dpkg-wrapper") }.getOrDefault(false)))
        val sourcesExists = File(etcDir, "apt/sources.list").exists()
        val caReady = isValidCaBundle(File(etcDir, "tls/cert.pem")) &&
            isValidCaBundle(File(etcDir, "ssl/certs/ca-certificates.crt"))
        if (!force && lastAptReadyPrefix == key &&
            File(etcDir, "apt/aura-apt.conf").exists() &&
            tlsConfExists && postInvokeExists && sweepScriptExists && dpkgWrapperExists && sourcesExists && caReady
        ) {
            return
        }
        patchTermuxPrefixPaths(context, prefixDir, homeDir, File(prefixDir, "glibc/lib"))
        val cacheBaseDir = context.cacheDir.parentFile ?: context.filesDir.parentFile
        writeTermuxAptConfigs(prefixDir, etcDir, homeDir, context.packageName, cacheBaseDir)
        lastAptReadyPrefix = key
    }

    private fun patchTermuxPrefixPaths(
        context: Context,
        prefixDir: File,
        homeDir: File,
        glibcLib: File
    ) {
        val filesNorm = context.filesDir.absolutePath.trimEnd('/').let {
            val userMatch = Regex("^/data/user/\\d+/").find(it)
            if (userMatch != null) "/data/data/" + it.substring(userMatch.range.last + 1) else it
        }
        val pkgBaseNorm = filesNorm.removeSuffix("/files")
        val replacements = mutableListOf<Pair<ByteArray, ByteArray>>()
        val sourcePackageBases = listOf("/data/data/com.termux", "/data/data/ai.antigem")

        for (oldPkgBase in sourcePackageBases) {
            val oldFiles = "$oldPkgBase/files"
            if (filesNorm == oldFiles) continue

            val oldUsr = "$oldFiles/usr"
            val oldHome = "$oldFiles/home"
            val oldCache = "$oldPkgBase/cache"
            if (!filesNorm.startsWith("/data/data/")) continue

            if (filesNorm.length == oldFiles.length) {
                val targetUsr = "$filesNorm/usr"
                val targetHome = "$filesNorm/home"
                val targetCache = "$pkgBaseNorm/cache"
                if (targetUsr.length == oldUsr.length) {
                    replacements += oldUsr.toByteArray(Charsets.US_ASCII) to targetUsr.toByteArray(Charsets.US_ASCII)
                }
                if (targetHome.length == oldHome.length) {
                    replacements += oldHome.toByteArray(Charsets.US_ASCII) to targetHome.toByteArray(Charsets.US_ASCII)
                }
                if (targetCache.length == oldCache.length) {
                    replacements += oldCache.toByteArray(Charsets.US_ASCII) to targetCache.toByteArray(Charsets.US_ASCII)
                }
            } else {
                val uZeros = oldUsr.length - filesNorm.length - 2
                val hZeros = oldHome.length - filesNorm.length - 2
                if (uZeros >= 0 && hZeros >= 0) {
                    val usrAliasName = "u" + "0".repeat(uZeros)
                    val homeAliasName = "h" + "0".repeat(hZeros)
                    ensureSymlinkTarget(File(context.filesDir, usrAliasName), prefixDir.absolutePath)
                    ensureSymlinkTarget(File(context.filesDir, homeAliasName), homeDir.absolutePath)
                    replacements += oldUsr.toByteArray(Charsets.US_ASCII) to "$filesNorm/$usrAliasName".toByteArray(Charsets.US_ASCII)
                    replacements += oldHome.toByteArray(Charsets.US_ASCII) to "$filesNorm/$homeAliasName".toByteArray(Charsets.US_ASCII)
                }
            }
        }

        if (replacements.isEmpty()) return

        if (glibcLib.exists()) {
            glibcLib.listFiles()?.filter { it.isFile && it.name.contains(".so") }?.forEach { libFile ->
                patchFixedLengthBytes(libFile, replacements)
            }
        }
        val binDir = File(prefixDir, "bin")
        if (binDir.exists()) {
            val aptBins = setOf(
                "apt", "apt-get", "apt-cache", "apt-config", "apt-key", "apt-mark",
                "dpkg", "dpkg.distrib", "dpkg-deb", "dpkg-divert", "dpkg-query", "dpkg-split", "dpkg-trigger",
                "update-alternatives", "gpgv", "gpg-error",
                "curl", "git", "gh"
            )
            binDir.listFiles()?.filter { it.isFile && it.name in aptBins }?.forEach { f ->
                patchFixedLengthBytes(f, replacements)
            }
        }
        val libDir = File(prefixDir, "lib")
        if (libDir.exists()) {
            libDir.listFiles()?.filter { f ->
                f.isFile && f.name.contains(".so") && (
                    f.name.startsWith("libapt") ||
                        f.name.startsWith("libdpkg") ||
                        f.name.startsWith("libtermux-exec") ||
                        f.name.startsWith("libgnutls") ||
                        f.name.startsWith("libcurl") ||
                        f.name.startsWith("libcrypto") ||
                        f.name.startsWith("libssl")
                    )
            }?.forEach { libFile ->
                patchFixedLengthBytes(libFile, replacements)
            }
        }
        val methodsDir = File(prefixDir, "lib/apt/methods")
        if (methodsDir.exists()) {
            methodsDir.listFiles()?.filter { it.isFile }?.forEach { f ->
                patchFixedLengthBytes(f, replacements)
            }
        }
        val gitCoreHttps = File(prefixDir, "libexec/git-core/git-remote-https")
        if (gitCoreHttps.exists() && gitCoreHttps.isFile) {
            patchFixedLengthBytes(gitCoreHttps, replacements)
        }
    }

    private fun ensureTermuxAptConfig(prefixDir: File, etcDir: File, homeDir: File) {
        val pkgName = prefixDir.parentFile?.parentFile?.name?.takeIf { it.contains('.') } ?: "com.termux"
        val cacheBase = prefixDir.parentFile?.parentFile
        writeTermuxAptConfigs(prefixDir, etcDir, homeDir, pkgName, cacheBase)
    }

    internal fun buildTlsAptConfigText(prefixPath: String): String {
        val cleanPrefix = prefixPath.trimEnd('/')
        return buildString {
            appendLine("Acquire::https::CaInfo \"${cleanPrefix}/etc/tls/cert.pem\";")
            appendLine("Acquire::https::Verify-Peer \"true\";")
            appendLine("Acquire::https::Verify-Host \"true\";")
            appendLine("Acquire::Retries \"3\";")
        }
    }

    internal fun buildDpkgWrapperScriptText(prefixPath: String, homePath: String): String {
        val cleanPrefix = prefixPath.trimEnd('/')
        val cleanHome = homePath.trimEnd('/')
        return """#!/system/bin/sh
# aura-dpkg-wrapper: Relocates Termux/foreign .deb archives dynamically before invoking dpkg.distrib.
SCRIPT_DIR="$(cd "$(dirname "${'$'}0")" 2>/dev/null && pwd)"
DEFAULT_PREFIX='$cleanPrefix'
DEFAULT_HOME='$cleanHome'
if [ -n "${'$'}{SCRIPT_DIR:-}" ] && [ "${'$'}{SCRIPT_DIR%/bin}" != "${'$'}SCRIPT_DIR" ]; then
    PREFIX="${'$'}{PREFIX:-${'$'}{SCRIPT_DIR%/bin}}"
else
    PREFIX="${'$'}{PREFIX:-${'$'}DEFAULT_PREFIX}"
fi
PREFIX="${'$'}{PREFIX%/}"
FILES_ROOT="${'$'}{PREFIX%/*}"
HOME="${'$'}{HOME:-${'$'}FILES_ROOT/home}"
if [ -z "${'$'}HOME" ] || [ "${'$'}HOME" = "/home" ]; then HOME="${'$'}DEFAULT_HOME"; fi
export PREFIX HOME TERMUX__PREFIX="${'$'}{TERMUX__PREFIX:-${'$'}PREFIX}" TERMUX__ROOTFS="${'$'}{TERMUX__ROOTFS:-${'$'}FILES_ROOT}" DPKG_ADMINDIR="${'$'}{DPKG_ADMINDIR:-${'$'}PREFIX/var/lib/dpkg}"
case ":${'$'}{LD_LIBRARY_PATH:-}:" in
    *":${'$'}PREFIX/lib:"*) ;;
    *) export LD_LIBRARY_PATH="${'$'}PREFIX/lib${'$'}{LD_LIBRARY_PATH:+:${'$'}LD_LIBRARY_PATH}" ;;
esac
REAL="${'$'}PREFIX/bin/dpkg.distrib"
BRIDGE="${'$'}PREFIX/bin/agy_ide_bridge"

install=0
recursive=0
for a in "${'$'}@"; do
    case "${'$'}a" in
        --install|--unpack|--record-avail) install=1 ;;
        --recursive) recursive=1 ;;
        --*) ;;
        -?*)
            case "${'$'}a" in *[iA]*) install=1 ;; esac
            case "${'$'}a" in *R*) recursive=1 ;; esac
            ;;
    esac
done

[ "${'$'}install" = 1 ] || exec "${'$'}REAL" "${'$'}@"

has_deb=0
for a in "${'$'}@"; do
    if [ -f "${'$'}a" ]; then
        case "${'$'}a" in *.deb) has_deb=1; break ;; esac
    elif [ "${'$'}recursive" = 1 ] && [ -d "${'$'}a" ]; then
        has_deb=1; break
    fi
done
[ "${'$'}has_deb" = 1 ] || exec "${'$'}REAL" "${'$'}@"

if [ ! -x "${'$'}BRIDGE" ]; then
    echo "[aura-dpkg] ERROR: missing ${'$'}BRIDGE required to relocate .deb packages for ${'$'}PREFIX" >&2
    exit 1
fi

TMP="${'$'}{TMPDIR:-${'$'}PREFIX/tmp}"
mkdir -p "${'$'}TMP" 2>/dev/null || true
work="$(mktemp -d "${'$'}TMP/aura-dpkg.XXXXXX")" || exit 1
trap 'rm -rf "${'$'}work"' EXIT
trap 'exit 130' INT TERM

_tab="$(printf '\t')"
map_file="${'$'}work/map.tsv"
n=0
pidx=0
arg_idx=0
for a in "${'$'}@"; do
    if [ -f "${'$'}a" ]; then
        case "${'$'}a" in
            *.deb)
                pidx=$((pidx + 1))
                sub="${'$'}work/p${'$'}pidx"
                mkdir -p "${'$'}sub"
                if ! "${'$'}BRIDGE" relocate-debs --prefix "${'$'}PREFIX" --home "${'$'}HOME" --files-root "${'$'}FILES_ROOT" --out-dir "${'$'}sub" "${'$'}a" >> "${'$'}map_file"; then
                    echo "[aura-dpkg] ERROR: failed relocating ${'$'}a" >&2
                    exit 1
                fi
                ;;
        esac
    elif [ "${'$'}recursive" = 1 ] && [ -d "${'$'}a" ]; then
        arg_idx=$((arg_idx + 1))
        rdir="${'$'}work/dir${'$'}arg_idx"
        mkdir -p "${'$'}rdir"
        rmap="${'$'}work/rmap${'$'}arg_idx.tsv"
        find -L "${'$'}a" -type f -name '*.deb' > "${'$'}work/rlist${'$'}arg_idx" 2>/dev/null || true
        while IFS= read -r debp; do
            [ -n "${'$'}debp" ] || continue
            pidx=$((pidx + 1))
            sub="${'$'}work/p${'$'}pidx"
            mkdir -p "${'$'}sub"
            if ! "${'$'}BRIDGE" relocate-debs --prefix "${'$'}PREFIX" --home "${'$'}HOME" --files-root "${'$'}FILES_ROOT" --out-dir "${'$'}sub" "${'$'}debp" >> "${'$'}rmap"; then
                echo "[aura-dpkg] ERROR: failed relocating ${'$'}debp" >&2
                exit 1
            fi
        done < "${'$'}work/rlist${'$'}arg_idx"
        if [ -s "${'$'}rmap" ]; then
            while IFS="${'$'}_tab" read -r orig_p new_p; do
                [ -n "${'$'}new_p" ] || continue
                n=$((n + 1))
                if [ "${'$'}new_p" = "${'$'}orig_p" ]; then
                    ln -s "$(readlink -f "${'$'}orig_p" 2>/dev/null || printf '%s' "${'$'}orig_p")" "${'$'}rdir/${'$'}n-${'$'}{orig_p##*/}"
                else
                    mv -f "${'$'}new_p" "${'$'}rdir/${'$'}n-${'$'}{orig_p##*/}"
                fi
            done < "${'$'}rmap"
            printf '%s\t%s\n' "${'$'}a" "${'$'}rdir" >> "${'$'}map_file"
        fi
    fi
done

[ -s "${'$'}map_file" ] || exec "${'$'}REAL" "${'$'}@"

count=${'$'}#
i=0
while [ "${'$'}i" -lt "${'$'}count" ]; do
    a="${'$'}1"
    shift
    i=$((i + 1))
    mapped=""
    while IFS="${'$'}_tab" read -r k v; do
        if [ "${'$'}k" = "${'$'}a" ] && [ -n "${'$'}v" ]; then
            mapped="${'$'}v"
            break
        fi
    done < "${'$'}map_file"
    [ -n "${'$'}mapped" ] && a="${'$'}mapped"
    set -- "${'$'}@" "${'$'}a"
done

"${'$'}REAL" "${'$'}@"
"""
    }

    private fun isElfBinaryFile(file: File): Boolean {
        if (!file.isFile || file.length() < 4) return false
        return runCatching {
            file.inputStream().use { s ->
                val b = ByteArray(4)
                s.read(b) == 4 && b[0] == 0x7f.toByte() && b[1] == 'E'.code.toByte() && b[2] == 'L'.code.toByte() && b[3] == 'F'.code.toByte()
            }
        }.getOrDefault(false)
    }

    private fun ensureDpkgWrapperInstalled(prefixDir: File, homeDir: File, packageName: String) {
        val prefixPath = prefixDir.absolutePath.trimEnd('/')
        val homePath = homeDir.absolutePath.trimEnd('/')
        val binDir = File(prefixDir, "bin").apply { mkdirs() }
        val libexecDir = File(prefixDir, "libexec").apply { mkdirs() }
        chmodSafe(libexecDir.absolutePath, 493)

        val wrapperBody = buildDpkgWrapperScriptText(prefixPath, homePath)
        val wrapperTpl = File(libexecDir, "aura-dpkg-wrapper")
        if (!wrapperTpl.exists() || runCatching { wrapperTpl.readText() }.getOrNull() != wrapperBody) {
            wrapperTpl.writeText(wrapperBody)
        }
        wrapperTpl.setExecutable(true, false)
        wrapperTpl.setReadable(true, false)
        chmodSafe(wrapperTpl.absolutePath, 493)

        val dpkgFile = File(binDir, "dpkg")
        val distribFile = File(binDir, "dpkg.distrib")
        if (isElfBinaryFile(dpkgFile)) {
            if (!distribFile.exists()) {
                if (!dpkgFile.renameTo(distribFile)) {
                    dpkgFile.copyTo(distribFile, overwrite = true)
                    dpkgFile.delete()
                }
                val diversFile = File(prefixDir, "var/lib/dpkg/diversions").apply { parentFile?.mkdirs() }
                val existingDiv = if (diversFile.isFile) runCatching { diversFile.readText() }.getOrDefault("") else ""
                if (!existingDiv.contains("${prefixPath}/bin/dpkg\n")) {
                    diversFile.appendText("${prefixPath}/bin/dpkg\n${prefixPath}/bin/dpkg.distrib\n:\n")
                }
            } else {
                dpkgFile.delete()
            }
        }
        if (distribFile.exists()) {
            distribFile.setExecutable(true, false)
            chmodSafe(distribFile.absolutePath, 493)
        }
        if (distribFile.exists() || packageName != "com.termux") {
            if (!dpkgFile.exists() || runCatching { dpkgFile.readText() }.getOrNull() != wrapperBody) {
                dpkgFile.writeText(wrapperBody)
            }
            dpkgFile.setExecutable(true, false)
            dpkgFile.setReadable(true, false)
            chmodSafe(dpkgFile.absolutePath, 493)
        }
    }

    internal fun writeTermuxAptConfigs(
        prefixDir: File,
        etcDir: File,
        homeDir: File,
        packageName: String,
        cacheBaseDir: File? = null
    ) {
        runCatching {
            val aptEtc = File(etcDir, "apt").apply { mkdirs() }
            val aptConfD = File(aptEtc, "apt.conf.d").apply { mkdirs() }
            File(aptEtc, "sources.list.d").mkdirs()
            File(aptEtc, "preferences.d").mkdirs()
            File(prefixDir, "var/lib/apt/lists/partial").mkdirs()
            File(prefixDir, "var/cache/apt/archives/partial").mkdirs()
            File(prefixDir, "var/log/apt").mkdirs()
            val dpkgDir = File(prefixDir, "var/lib/dpkg").apply { mkdirs() }
            listOf("info", "updates", "alternatives", "parts", "triggers").forEach {
                File(dpkgDir, it).mkdirs()
            }
            val statusFile = File(dpkgDir, "status")
            if (!statusFile.exists()) statusFile.createNewFile()
            val availFile = File(dpkgDir, "available")
            if (!availFile.exists()) availFile.createNewFile()

            val prefixPath = prefixDir.absolutePath.trimEnd('/')
            val homePath = homeDir.absolutePath.trimEnd('/')
            val cacheAptPath = File(cacheBaseDir ?: File(prefixDir, "var"), "cache/apt").let {
                if (cacheBaseDir != null) "${cacheBaseDir.absolutePath.trimEnd('/')}/cache/apt" else "${prefixPath}/var/cache/apt"
            }

            // Rewrite hardcoded paths from BOTH com.termux and ai.antigem bootstrap origins
            val pathPairs = listOf(
                "/data/data/com.termux/files/usr" to prefixPath,
                "/data/data/com.termux/files/home" to homePath,
                "/data/data/com.termux/cache/apt" to cacheAptPath,
                "/data/data/ai.antigem/files/usr" to prefixPath,
                "/data/data/ai.antigem/files/home" to homePath,
                "/data/data/ai.antigem/cache/apt" to cacheAptPath
            )

            val textTargets = buildList {
                listOf("pkg", "dpkg", "apt-key", "dpkg-fsys-usrunmess", "dpkg-realpath", "termux-setup-package-manager").forEach {
                    add(File(prefixDir, "bin/$it"))
                }
                add(File(prefixDir, "libexec/antigem/relocate-debs"))
                add(File(aptEtc, "sources.list"))
                File(aptEtc, "sources.list.d").listFiles()?.filter { it.isFile }?.let { addAll(it) }
                aptConfD.listFiles()?.filter { it.isFile }?.let { addAll(it) }
            }
            for (f in textTargets) {
                if (!f.exists() || !f.isFile) continue
                val raw = runCatching { f.readText() }.getOrNull() ?: continue
                var updated = raw
                for ((oldPath, newPath) in pathPairs) {
                    if (newPath != oldPath && updated.contains(oldPath)) {
                        updated = updated.replace(oldPath, newPath)
                    }
                }
                if (f.name == "pkg" && packageName != "ai.antigem" && updated.contains("Termux (ai.antigem;")) {
                    updated = updated.replace("Termux (ai.antigem;", "Termux ($packageName;")
                }
                if (f.name == "relocate-debs" && packageName != "ai.antigem") {
                    updated = updated.replace("NEW='ai.antigem'", "NEW='$packageName'")
                    if (packageName == "com.termux" && !updated.contains("[ \"\$OLD\" = \"\$NEW\" ] && exit 0")) {
                        updated = updated.replace("NEW='com.termux'", "NEW='com.termux'\n[ \"\$OLD\" = \"\$NEW\" ] && exit 0")
                    }
                }
                if (updated != raw) {
                    f.writeText(updated)
                }
            }

            // Disable legacy in-place .deb relocator hook in Phase 1 (preserves apt archive cache & avoids
            // invalid path/binary mutation; symlink targets, alternatives DB, and keyrings are repaired via Post-Invoke).
            val relocateHook = File(aptConfD, "99antigem-relocate")
            if (relocateHook.exists()) {
                val msg = if (packageName == "com.termux") {
                    "// Package ID is com.termux; no .deb path relocation needed.\n"
                } else {
                    "// Legacy in-place .deb relocator disabled; handled by Aura Post-Invoke sweep.\n"
                }
                if (runCatching { relocateHook.readText() }.getOrNull() != msg) {
                    relocateHook.writeText(msg)
                }
            }

            // Write 99-aura-tls.conf with exact runtime $PREFIX path
            val tlsConfBody = buildTlsAptConfigText(prefixPath)
            val tlsConfFile = File(aptConfD, "99-aura-tls.conf")
            if (!tlsConfFile.exists() || runCatching { tlsConfFile.readText() }.getOrNull() != tlsConfBody) {
                tlsConfFile.writeText(tlsConfBody)
                tlsConfFile.setReadable(true, false)
            }

            // Install managed Aura bin/dpkg relocation wrapper (relocates .deb archives dynamically before dpkg.distrib)
            ensureDpkgWrapperInstalled(prefixDir, homeDir, packageName)

            // Write libexec/aura-prefix-sweep and DPkg::Post-Invoke hook so newly unpacked symlinks,
            // alternatives DB paths, and APT keyrings are automatically swept after every apt/dpkg run.
            val libexecDir = File(prefixDir, "libexec").apply { mkdirs() }
            chmodSafe(libexecDir.absolutePath, 493)
            val sweepFile = File(libexecDir, "aura-prefix-sweep")
            val sweepBody = TermuxPrefixRepair.buildPrefixSweepScriptText(
                prefixPath = prefixPath,
                homePath = homePath,
                packageName = packageName
            )
            if (!sweepFile.exists() || runCatching { sweepFile.readText() }.getOrNull() != sweepBody) {
                sweepFile.writeText(sweepBody)
            }
            sweepFile.setExecutable(true, false)
            sweepFile.setReadable(true, false)
            chmodSafe(sweepFile.absolutePath, 493)

            val postInvokeConf = buildString {
                appendLine("DPkg::Lock::Timeout \"60\";")
                appendLine("DPkg::Pre-Invoke { \"${prefixPath}/libexec/aura-prefix-sweep --pre || true\"; };")
                appendLine("DPkg::Post-Invoke { \"${prefixPath}/libexec/aura-prefix-sweep --post || true\"; };")
            }
            val postInvokeFile = File(aptConfD, "99-aura-post-invoke.conf")
            if (!postInvokeFile.exists() || runCatching { postInvokeFile.readText() }.getOrNull() != postInvokeConf) {
                postInvokeFile.writeText(postInvokeConf)
                postInvokeFile.setReadable(true, false)
            }

            // Ensure sources.list has a valid active Termux repository (apt picks binary-<dpkg arch> automatically)
            val sourcesFile = File(aptEtc, "sources.list")
            val sourcesRaw = if (sourcesFile.exists()) runCatching { sourcesFile.readText() }.getOrDefault("") else ""
            val hasValidDeb = sourcesRaw.lineSequence().any { line ->
                val trimmed = line.trim()
                trimmed.startsWith("deb ") && (trimmed.contains("https://") || trimmed.contains("http://")) &&
                    !trimmed.contains("ai.antigem")
            }
            if (!hasValidDeb) {
                sourcesFile.writeText("deb ${HEALTHY_TERMUX_MAIN_MIRRORS.first()} stable main\n")
                sourcesFile.setReadable(true, false)
            }

            val confBody = buildString {
                appendLine("Dir \"${prefixPath}/\";")
                appendLine("Dir::State \"${prefixPath}/var/lib/apt/\";")
                appendLine("Dir::State::status \"${prefixPath}/var/lib/dpkg/status\";")
                appendLine("Dir::Cache \"${prefixPath}/var/cache/apt/\";")
                appendLine("Dir::Etc \"${prefixPath}/etc/apt/\";")
                appendLine("Dir::Etc::main \"${prefixPath}/etc/apt/apt.conf\";")
                appendLine("Dir::Etc::parts \"${prefixPath}/etc/apt/apt.conf.d/\";")
                appendLine("Dir::Etc::sourcelist \"${prefixPath}/etc/apt/sources.list\";")
                appendLine("Dir::Etc::sourceparts \"${prefixPath}/etc/apt/sources.list.d/\";")
                appendLine("Dir::Log \"${prefixPath}/var/log/apt/\";")
                appendLine("Dir::Bin::dpkg \"${prefixPath}/bin/dpkg\";")
                appendLine("Dir::Bin::Methods \"${prefixPath}/lib/apt/methods/\";")
                appendLine("DPkg::Options:: \"--admindir=${prefixPath}/var/lib/dpkg\";")
                append(tlsConfBody)
            }
            File(aptEtc, "aura-apt.conf").writeText(confBody)
            val mainAptConf = File(aptEtc, "apt.conf")
            val existingMain = if (mainAptConf.exists()) runCatching { mainAptConf.readText() }.getOrDefault("") else ""
            if (!mainAptConf.exists() ||
                existingMain.contains("/data/data/ai.antigem") ||
                (prefixPath != "/data/data/com.termux/files/usr" && existingMain.contains("/data/data/com.termux/files/usr")) ||
                !existingMain.contains("Acquire::https::CaInfo")
            ) {
                mainAptConf.writeText(confBody)
            }
        }.onFailure {
            Log.w(TAG, "ensureTermuxAptConfig warning: ${it.message}")
        }
    }

    fun buildPackageInstallScript(
        context: Context,
        packageName: String,
        verifyCommand: String? = null
    ): String {
        ensureCaCertificatesProvisioned(context)
        ensureTermuxAptAndPrefixPaths(context, force = true)
        if (isTermuxPackage(context) && isTermuxInstalled(context)) {
            TermuxPrefixRepair.repairPrefixDirectories(
                prefixDir = getPrefixDir(context),
                homeDir = getHomeDir(context),
                packageName = context.packageName,
                createBackup = false
            )
        }
        val isTermux = isTermuxPackage(context)
        val prefixPath = if (isTermux) getPrefixDir(context).absolutePath.trimEnd('/') else null
        return buildAptInstallScript(
            prefixPath = prefixPath,
            packageName = packageName,
            isTermuxEnv = isTermux,
            verifyCommand = verifyCommand
        )
    }

    internal fun buildAptInstallScript(
        prefixPath: String?,
        packageName: String,
        isTermuxEnv: Boolean,
        verifyCommand: String? = null
    ): String {
        val keepConfs = "-o Dpkg::Options::=--force-confdef -o Dpkg::Options::=--force-confold"
        val verifySuffix = verifyCommand?.takeIf { it.isNotBlank() }?.let {
            " && ( $it || { echo '[aura-pkg] ERROR: verification step failed ($it)' >&2; exit 1; } )"
        } ?: ""
        if (!isTermuxEnv || prefixPath.isNullOrBlank()) {
            return buildString {
                append("export DEBIAN_FRONTEND=noninteractive && ")
                append("(dpkg --configure -a || true) && ")
                append("apt-get update && ")
                append("apt-get install -y $keepConfs ca-certificates $packageName")
                append(verifySuffix)
            }
        }
        val cleanPrefix = prefixPath.trimEnd('/')
        val cleanFilesRoot = File(cleanPrefix).parentFile?.absolutePath?.trimEnd('/') ?: cleanPrefix.substringBeforeLast('/')
        val cleanAppData = File(cleanFilesRoot).parentFile?.absolutePath?.trimEnd('/') ?: cleanFilesRoot.substringBeforeLast('/')
        val cleanHome = "$cleanFilesRoot/home"
        val caFile = "$cleanPrefix/etc/tls/cert.pem"
        val sslDir = "$cleanPrefix/etc/ssl/certs"
        val sourcesFile = "$cleanPrefix/etc/apt/sources.list"
        val sweepScript = "$cleanPrefix/libexec/aura-prefix-sweep"
        val sdkLine = if (Build.VERSION.SDK_INT > 0) "export ANDROID__BUILD_VERSION_SDK='${Build.VERSION.SDK_INT}'" else ""
        val mirrorsBash = HEALTHY_TERMUX_MAIN_MIRRORS.joinToString(" ") { "'$it'" }
        return """
            export DEBIAN_FRONTEND=noninteractive
            export PREFIX='$cleanPrefix'
            export HOME='$cleanHome'
            export TERMUX__PREFIX='$cleanPrefix'
            export TERMUX__ROOTFS='$cleanFilesRoot'
            export TERMUX_APP__DATA_DIR='$cleanAppData'
            $sdkLine
            export APT_CONFIG='$cleanPrefix/etc/apt/aura-apt.conf'
            export DPKG_ADMINDIR='$cleanPrefix/var/lib/dpkg'
            export SSL_CERT_FILE='$caFile'
            export SSL_CERT_DIR='$sslDir'
            export CURL_CA_BUNDLE='$caFile'
            export GIT_SSL_CAINFO='$caFile'
            export REQUESTS_CA_BUNDLE='$caFile'
            restore_aura_keyring() {
                if [ -x '$sweepScript' ]; then
                    '$sweepScript' --pre >/dev/null 2>&1 || true
                fi
                if [ -d '$cleanPrefix/share/termux-keyring' ]; then
                    mkdir -p '$cleanPrefix/etc/apt/trusted.gpg.d' 2>/dev/null || true
                    for _k in 2096779623.gpg agnostic-apollo.gpg grimler.gpg kcubeterm.gpg landfillbaby.gpg mradityaalok.gpg termux-autobuilds.gpg thunder-coding.gpg; do
                        _src="$cleanPrefix/share/termux-keyring/${'$'}_k"
                        _dst="$cleanPrefix/etc/apt/trusted.gpg.d/${'$'}_k"
                        if [ -s "${'$'}_src" ]; then
                            ln -sfn "${'$'}_src" "${'$'}_dst" 2>/dev/null || cp "${'$'}_src" "${'$'}_dst" 2>/dev/null || true
                        fi
                    done
                fi
            }
            echo "[aura-pkg] Preflight: checking maintainer scripts, symlinks, keyring, and dpkg state..."
            restore_aura_keyring
            dpkg --configure --pending || dpkg --configure -a || true
            ARCH="${'$'}(dpkg --print-architecture 2>/dev/null || uname -m)"
            echo "[aura-pkg] arch=${'$'}ARCH pkg=$packageName"
            KEEP_CONFS='$keepConfs'
            TLS_OPTS="-o Acquire::https::CaInfo=$caFile -o Acquire::https::Verify-Peer=true -o Acquire::https::Verify-Host=true -o Acquire::Retries=3 -o DPkg::Lock::Timeout=60"
            LOG_FILE="${'$'}{TMPDIR:-$cleanPrefix/tmp}/aura_apt_${'$'}${'$'}.log"
            SRC_FILE='$sourcesFile'
            SRC_BAK="${'$'}{TMPDIR:-$cleanPrefix/tmp}/aura_sources_${'$'}${'$'}.bak"
            [ -f "${'$'}SRC_FILE" ] && cp "${'$'}SRC_FILE" "${'$'}SRC_BAK" 2>/dev/null || true
            cleanup_aura_apt() { rm -f "${'$'}LOG_FILE" "${'$'}SRC_BAK" 2>/dev/null || true; }
            run_strict_update() {
                FIFO_FILE="${'$'}{TMPDIR:-$cleanPrefix/tmp}/aura_fifo_${'$'}${'$'}"
                rm -f "${'$'}FIFO_FILE"
                RC=0
                if mkfifo "${'$'}FIFO_FILE" 2>/dev/null; then
                    tee "${'$'}LOG_FILE" < "${'$'}FIFO_FILE" &
                    TEE_PID=${'$'}!
                    apt-get ${'$'}TLS_OPTS update >"${'$'}FIFO_FILE" 2>&1
                    RC=${'$'}?
                    wait "${'$'}TEE_PID" 2>/dev/null || true
                    rm -f "${'$'}FIFO_FILE"
                else
                    apt-get ${'$'}TLS_OPTS update >"${'$'}LOG_FILE" 2>&1
                    RC=${'$'}?
                    cat "${'$'}LOG_FILE"
                fi
                if [ "${'$'}RC" -eq 0 ] && grep -qiE "certificate verification failed|no system certificates|issuer is unknown|could not handshake|some index files failed to download|failed to fetch|NO_PUBKEY|GPG error|signatures couldn't be verified|is not signed" "${'$'}LOG_FILE" 2>/dev/null; then
                    return 100
                fi
                return "${'$'}RC"
            }
            has_tls_error() {
                grep -qiE "certificate verification failed|no system certificates|issuer is unknown|certificate is not trusted|could not handshake|cafile" "${'$'}LOG_FILE" 2>/dev/null
            }
            has_gpg_error() {
                grep -qiE "NO_PUBKEY|GPG error|signatures couldn't be verified|public key is not available|is not signed" "${'$'}LOG_FILE" 2>/dev/null
            }
            run_tls_bootstrap_once() {
                echo "[aura-pkg] Running one-time emergency TLS bootstrap..."
                apt-get -o Acquire::https::Verify-Peer=false -o Acquire::https::Verify-Host=false update || true
                apt-get -o Acquire::https::Verify-Peer=false -o Acquire::https::Verify-Host=false install -y --reinstall ${'$'}KEEP_CONFS ca-certificates || true
                ([ -s "${'$'}SSL_CERT_FILE" ] && cp "${'$'}SSL_CERT_FILE" "$sslDir/ca-certificates.crt" 2>/dev/null || true)
                restore_aura_keyring
                run_strict_update
            }
            BOOTSTRAPPED=0
            GPG_REPAIRED=0
            UPDATED=0
            if run_strict_update; then
                UPDATED=1
            else
                if [ "${'$'}GPG_REPAIRED" -eq 0 ] && has_gpg_error; then
                    GPG_REPAIRED=1
                    echo "[aura-pkg] GPG/NO_PUBKEY detected; restoring keyring symlinks and retrying update..."
                    restore_aura_keyring
                    if run_strict_update; then
                        UPDATED=1
                    fi
                fi
                if [ "${'$'}UPDATED" -ne 1 ] && [ "${'$'}BOOTSTRAPPED" -eq 0 ] && has_tls_error; then
                    BOOTSTRAPPED=1
                    if run_tls_bootstrap_once; then
                        UPDATED=1
                    fi
                fi
                if [ "${'$'}UPDATED" -ne 1 ]; then
                    for MIRROR in $mirrorsBash; do
                        echo "[aura-pkg] Trying mirror: ${'$'}MIRROR"
                        printf 'deb %s stable main\n' "${'$'}MIRROR" > "${'$'}SRC_FILE"
                        if run_strict_update; then
                            UPDATED=1
                            break
                        fi
                        if [ "${'$'}GPG_REPAIRED" -eq 0 ] && has_gpg_error; then
                            GPG_REPAIRED=1
                            echo "[aura-pkg] Restoring keyring after mirror GPG error..."
                            restore_aura_keyring
                            if run_strict_update; then
                                UPDATED=1
                                break
                            fi
                        fi
                        if [ "${'$'}BOOTSTRAPPED" -eq 0 ] && has_tls_error; then
                            BOOTSTRAPPED=1
                            if run_tls_bootstrap_once; then
                                UPDATED=1
                                break
                            fi
                        fi
                    done
                fi
            fi
            if [ "${'$'}UPDATED" -ne 1 ]; then
                echo "[aura-pkg] ERROR: apt-get update failed across primary and fallback mirrors." >&2
                [ -f "${'$'}SRC_BAK" ] && cp "${'$'}SRC_BAK" "${'$'}SRC_FILE" 2>/dev/null || true
                cleanup_aura_apt
                exit 100
            fi
            cleanup_aura_apt
            echo "[aura-pkg] Installing $packageName..."
            if ! apt-get ${'$'}TLS_OPTS install -y ${'$'}KEEP_CONFS ca-certificates $packageName; then
                echo "[aura-pkg] First install attempt failed; running prefix/dpkg repair and retrying..."
                restore_aura_keyring
                dpkg --configure --pending || dpkg --configure -a || true
                if ! apt-get ${'$'}TLS_OPTS install -y ${'$'}KEEP_CONFS ca-certificates $packageName; then
                    echo "[aura-pkg] ERROR: apt-get install failed for $packageName." >&2
                    exit 100
                fi
            fi
            restore_aura_keyring
            ${verifyCommand?.takeIf { it.isNotBlank() }?.let { "$it || { echo '[aura-pkg] ERROR: verification command failed ($it)' >&2; exit 1; }" } ?: ":"}
        """.trimIndent().trimEnd()
    }

    fun ensureGlibcEnvironment(context: Context): Boolean {
        val prefixDir = getPrefixDir(context)
        val glibcDir = File(prefixDir, "glibc")
        val glibcLib = File(glibcDir, "lib")
        val ldLinux = File(glibcLib, "ld-linux-aarch64.so.1")

        if (!ldLinux.exists()) {
            extractGlibcMinAsset(context, prefixDir)
        }
        extractZcodeRuntimeAsset(context, getHomeDir(context))

        configureGlibcRuntimeFiles(context, prefixDir, getEtcDir(context), getHomeDir(context))
        return ldLinux.exists()
    }

    private fun extractDebsArchive(
        archiveFile: File,
        prefixDir: File,
        appContext: Context,
        onProgress: (Int, Int, String) -> Unit
    ) {
        val cacheDir = File(appContext.cacheDir, "deb_extract_tmp")
        if (cacheDir.exists()) cacheDir.deleteRecursively()
        cacheDir.mkdirs()

        try {
            var debsTarGzFile: File? = null

            // 1. Try to open as a ZIP archive
            var isZip = false
            try {
                java.util.zip.ZipFile(archiveFile).use { zip ->
                    isZip = true
                    val entries = zip.entries()
                    while (entries.hasMoreElements()) {
                        val entry = entries.nextElement()
                        val name = entry.name
                        if (name.endsWith("debs.tar.gz") || name.endsWith(".tar.gz") || name.endsWith(".tgz")) {
                            val target = File(cacheDir, "debs.tar.gz")
                            zip.getInputStream(entry).use { inStream ->
                                FileOutputStream(target).use { outStream ->
                                    inStream.copyTo(outStream)
                                }
                            }
                            debsTarGzFile = target
                            log("Extracted debs.tar.gz from zip archive (${formatFileSize(target.length())})")
                            break
                        } else if (name.endsWith(".deb")) {
                            val target = File(cacheDir, name.substringAfterLast("/"))
                            zip.getInputStream(entry).use { inStream ->
                                FileOutputStream(target).use { outStream ->
                                    inStream.copyTo(outStream)
                                }
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                log("Not a standard ZIP: ${e.message}")
            }

            if (!isZip) {
                debsTarGzFile = archiveFile
            }

            // 2. Unpack debs.tar.gz if found
            if (debsTarGzFile != null && debsTarGzFile.exists()) {
                try {
                    TarArchiveInputStream(GzipCompressorInputStream(BufferedInputStream(FileInputStream(debsTarGzFile)))).use { tarIn ->
                        var entry: TarArchiveEntry? = tarIn.nextEntry
                        while (entry != null) {
                            if (!entry.isDirectory && entry.name.endsWith(".deb")) {
                                val debName = entry.name.substringAfterLast("/")
                                val destDeb = File(cacheDir, debName)
                                FileOutputStream(destDeb).use { fos ->
                                    tarIn.copyTo(fos)
                                }
                            }
                            entry = tarIn.nextEntry
                        }
                    }
                } catch (e: Exception) {
                    log("Error unpacking debs.tar.gz: ${e.message}")
                }
            }

            val debFiles = cacheDir.listFiles { _, name -> name.endsWith(".deb") }?.toList() ?: emptyList()
            log("Found ${debFiles.size} deb packages in cache to extract into ${prefixDir.absolutePath}")

            val dpkgStatusDir = File(prefixDir, "var/lib/dpkg")
            dpkgStatusDir.mkdirs()
            File(dpkgStatusDir, "info").mkdirs()
            File(dpkgStatusDir, "updates").mkdirs()
            val dpkgStatusFile = File(dpkgStatusDir, "status")
            if (!dpkgStatusFile.exists()) dpkgStatusFile.createNewFile()
            val dpkgAvailFile = File(dpkgStatusDir, "available")
            if (!dpkgAvailFile.exists()) dpkgAvailFile.createNewFile()

            var extractedCount = 0
            val totalDebs = debFiles.size.coerceAtLeast(1)

            for (debFile in debFiles) {
                try {
                    val pkgName = debFile.name.substringBefore("_")
                    extractSingleDebFile(debFile, prefixDir, dpkgStatusFile, appContext)
                    log("✓ Extracted package ($extractedCount/$totalDebs): $pkgName")
                } catch (e: Exception) {
                    log("⚠ Failed extracting deb ${debFile.name}: ${e.message}")
                }
                extractedCount++
                onProgress(extractedCount, totalDebs, debFile.name.substringBefore("_"))
            }

        } finally {
            cacheDir.deleteRecursively()
        }
    }

    private fun extractSingleDebFile(debFile: File, prefixDir: File, dpkgStatusFile: File, appContext: Context) {
        val tempDebDir = File(appContext.cacheDir, "deb_tmp_${Math.abs(debFile.name.hashCode())}")
        if (tempDebDir.exists()) tempDebDir.deleteRecursively()
        tempDebDir.mkdirs()
        try {
            var dataTarFile: File? = null
            var controlTarFile: File? = null

            ArArchiveInputStream(BufferedInputStream(FileInputStream(debFile))).use { arIn ->
                var arEntry: ArArchiveEntry? = arIn.nextEntry
                while (arEntry != null) {
                    val cleanName = arEntry.name.trim().removeSuffix("/")
                    if (cleanName.startsWith("data.tar")) {
                        val dest = File(tempDebDir, cleanName)
                        FileOutputStream(dest).use { fos -> arIn.copyTo(fos) }
                        dataTarFile = dest
                    } else if (cleanName.startsWith("control.tar")) {
                        val dest = File(tempDebDir, cleanName)
                        FileOutputStream(dest).use { fos -> arIn.copyTo(fos) }
                        controlTarFile = dest
                    }
                    arEntry = arIn.nextEntry
                }
            }

            // 1. Extract data.tar.* into prefixDir
            if (dataTarFile != null && dataTarFile.exists() && dataTarFile.length() > 0) {
                val fileName = dataTarFile.name
                val rawStream: InputStream = when {
                    fileName.endsWith(".xz") -> XZCompressorInputStream(BufferedInputStream(FileInputStream(dataTarFile)))
                    fileName.endsWith(".gz") || fileName.endsWith(".tgz") -> GzipCompressorInputStream(BufferedInputStream(FileInputStream(dataTarFile)))
                    else -> BufferedInputStream(FileInputStream(dataTarFile))
                }
                TarArchiveInputStream(rawStream).use { tarIn ->
                    var tarEntry: TarArchiveEntry? = tarIn.nextEntry
                    while (tarEntry != null) {
                        val rawTarName = tarEntry.name
                        val normalized = rawTarName
                            .removePrefix("./")
                            .replaceFirst(Regex("^data/data/[^/]+/files/usr/"), "")
                            .replaceFirst(Regex("^data/data/[^/]+/files/"), "")
                            .removePrefix("usr/")
                            .removePrefix("./")

                        if (normalized.isNotBlank() && normalized != "/") {
                            val targetFile = File(prefixDir, normalized)
                            if (tarEntry.isDirectory) {
                                targetFile.mkdirs()
                            } else if (tarEntry.isSymbolicLink) {
                                try {
                                    targetFile.parentFile?.mkdirs()
                                    if (targetFile.exists() || isSymlink(targetFile)) {
                                        targetFile.delete()
                                    }
                                    val rewritten = TermuxPrefixRepair.rewriteTermuxPathTarget(
                                        rawTarget = tarEntry.linkName,
                                        prefixPath = prefixDir.absolutePath,
                                        homePath = getHomeDir(appContext).absolutePath,
                                        targetPackageName = appContext.packageName
                                    )
                                    Os.symlink(rewritten, targetFile.absolutePath)
                                } catch (e: Exception) {
                                    // Non-fatal symlink notice
                                }
                            } else if (tarEntry.isLink) {
                                try {
                                    targetFile.parentFile?.mkdirs()
                                    if (targetFile.exists() || isSymlink(targetFile)) {
                                        targetFile.delete()
                                    }
                                    val hardTarget = TermuxPrefixRepair.rewriteTarHardlinkTarget(
                                        tarEntry.linkName,
                                        prefixDir,
                                        getHomeDir(appContext)
                                    )
                                    if (hardTarget != null && hardTarget.exists()) {
                                        runCatching { Os.link(hardTarget.absolutePath, targetFile.absolutePath) }
                                            .onFailure { runCatching { hardTarget.copyTo(targetFile, overwrite = true) } }
                                    }
                                } catch (_: Exception) {}
                            } else {
                                targetFile.parentFile?.mkdirs()
                                FileOutputStream(targetFile).use { fos ->
                                    tarIn.copyTo(fos)
                                }
                                val isExec = targetFile.parentFile?.name in listOf("bin", "libexec", "applets", "sbin") ||
                                        targetFile.absolutePath.contains("/bin/") ||
                                        !targetFile.name.contains(".")
                                if (isExec) {
                                    targetFile.setExecutable(true, false)
                                    targetFile.setReadable(true, false)
                                }
                            }
                        }
                        tarEntry = tarIn.nextEntry
                    }
                }
            }

            // 2. Extract control.tar.* into dpkgStatusFile
            if (controlTarFile != null && controlTarFile.exists() && controlTarFile.length() > 0) {
                val fileName = controlTarFile.name
                val rawStream: InputStream = when {
                    fileName.endsWith(".xz") -> XZCompressorInputStream(BufferedInputStream(FileInputStream(controlTarFile)))
                    fileName.endsWith(".gz") || fileName.endsWith(".tgz") -> GzipCompressorInputStream(BufferedInputStream(FileInputStream(controlTarFile)))
                    else -> BufferedInputStream(FileInputStream(controlTarFile))
                }
                TarArchiveInputStream(rawStream).use { tarIn ->
                    var tarEntry: TarArchiveEntry? = tarIn.nextEntry
                    while (tarEntry != null) {
                        val cName = tarEntry.name.removePrefix("./")
                        if (cName == "control") {
                            val controlText = tarIn.bufferedReader(Charsets.UTF_8).readText()
                            if (controlText.isNotBlank()) {
                                FileOutputStream(dpkgStatusFile, true).bufferedWriter().use { writer ->
                                    writer.write(controlText.trim())
                                    writer.write("\nStatus: install ok installed\n\n")
                                }
                            }
                        }
                        tarEntry = tarIn.nextEntry
                    }
                }
            }
        } finally {
            tempDebDir.deleteRecursively()
        }
    }


    private fun configureEnvironmentFiles(
        context: Context,
        prefixDir: File,
        binDir: File,
        etcDir: File,
        homeDir: File,
        projectsDir: File
    ) {
        val dashFile = File(binDir, "dash")
        val bashFile = File(binDir, "bash")
        val shFile = File(binDir, "sh")

        // Ensure a working sh fallback exists if not present in archive
        if (!shFile.exists() || !shFile.canExecute()) {
            if (bashFile.exists() && bashFile.canExecute()) {
                try { Os.symlink("bash", shFile.absolutePath) } catch (_: Exception) {}
            } else if (dashFile.exists() && dashFile.canExecute()) {
                try { Os.symlink("dash", shFile.absolutePath) } catch (_: Exception) {}
            }
        }

        binDir.listFiles()?.filter { it.isFile && it.length() in 3L..524288L }?.forEach { script ->
            runCatching {
                val buf = ByteArray(512)
                val n = script.inputStream().use { it.read(buf) }
                if (n > 0) {
                    val sample = buf.copyOf(n)
                    val isElf = n >= 4 && sample[0] == 0x7f.toByte() && sample[1] == 'E'.code.toByte() && sample[2] == 'L'.code.toByte() && sample[3] == 'F'.code.toByte()
                    if (!isElf && sample.none { it == 0.toByte() }) {
                        val raw = script.readText()
                        val updated = TermuxPrefixRepair.rewriteScriptContent(
                            raw = raw,
                            prefixDir = prefixDir,
                            homeDir = homeDir,
                            packageName = context.packageName,
                            validateShebangExecutable = true
                        )
                        if (updated != raw) {
                            script.writeText(updated)
                        }
                    }
                }
            }.onFailure { Log.w(TAG, "Could not repair script paths on ${script.name}: ${it.message}") }
        }

        binDir.listFiles()?.filter { it.isFile }?.forEach { executable ->
            runCatching {
                executable.setExecutable(true, false)
                Os.chmod(executable.absolutePath, 493) // 0755
            }.onFailure { Log.w(TAG, "Could not set executable permission on ${executable.name}: ${it.message}") }
        }

        projectsDir.mkdirs()

        // Setup $HOME/.bashrc only if not provided by the archive
        val bashrc = File(homeDir, ".bashrc")
        if (!bashrc.exists()) {
            bashrc.writeText(
                """# Gemini Local Linux Environment
export PREFIX="${prefixDir.absolutePath}"
export HOME="${homeDir.absolutePath}"
export PATH="${homeDir.absolutePath}/.local/bin:${binDir.absolutePath}:${binDir.absolutePath}/applets:/system/bin:/system/xbin"
export TMPDIR="${prefixDir.absolutePath}/tmp"
export TERM="xterm-256color"
export COLORTERM="truecolor"
export TERMUX_VERSION="0.118.0"
export TERMUX_MAIN_PACKAGE_NAME="${context.packageName}"
export TERMUX_APK_RELEASE="GITHUB"
export LD_LIBRARY_PATH="${context.filesDir.absolutePath}/lib:${context.filesDir.absolutePath}/bin:${prefixDir.absolutePath}/lib"
export ANDROID_DATA="/data"
export ANDROID_ROOT="/system"
export SSL_CERT_FILE="${prefixDir.absolutePath}/etc/tls/cert.pem"
export SSL_CERT_DIR="${prefixDir.absolutePath}/etc/ssl/certs"
export CURL_CA_BUNDLE="${prefixDir.absolutePath}/etc/tls/cert.pem"
export GIT_SSL_CAINFO="${prefixDir.absolutePath}/etc/tls/cert.pem"
export REQUESTS_CA_BUNDLE="${prefixDir.absolutePath}/etc/tls/cert.pem"
export LANG="en_US.UTF-8"
export LC_ALL="en_US.UTF-8"

alias ll='ls -la'
alias la='ls -A'
alias l='ls -CF'
alias cls='clear'
alias proj='cd ${projectsDir.absolutePath}'

# Termux styled color prompt
PS1='\[\033[01;32m\]gemini\[\033[00m\]:\[\033[01;34m\]\w\[\033[00m\]\$ '
""".trimIndent()
            )
            try { Os.chmod(bashrc.absolutePath, 420) } catch (_: Exception) {} // 0644
        }

        val profile = File(homeDir, ".profile")
        if (!profile.exists()) {
            profile.writeText(
                """if [ -f "${bashrc.absolutePath}" ]; then
    . "${bashrc.absolutePath}"
fi
""".trimIndent()
            )
            try { Os.chmod(profile.absolutePath, 420) } catch (_: Exception) {} // 0644
        }

        val filesDirPath = context.filesDir.absolutePath
        val appDataDirPath = prefixDir.parentFile?.parentFile?.absolutePath
            ?: context.filesDir.parentFile?.absolutePath
            ?: filesDirPath

        // Setup $PREFIX/etc/profile only if not provided by archive
        val etcProfile = File(etcDir, "profile")
        if (!etcProfile.exists()) {
            etcProfile.writeText(
                """export PREFIX="${prefixDir.absolutePath}"
export TERMUX__PREFIX="${prefixDir.absolutePath}"
export TERMUX__ROOTFS="$filesDirPath"
export TERMUX_APP__DATA_DIR="$appDataDirPath"
export HOME="${homeDir.absolutePath}"
export PATH="${homeDir.absolutePath}/.local/bin:${binDir.absolutePath}:${binDir.absolutePath}/applets:/system/bin:/system/xbin"
export TMPDIR="${prefixDir.absolutePath}/tmp"
export TERM="xterm-256color"
export COLORTERM="truecolor"
export TERMUX_VERSION="0.118.0"
export TERMUX_MAIN_PACKAGE_NAME="${context.packageName}"
export TERMUX_APK_RELEASE="GITHUB"
export LD_LIBRARY_PATH="$filesDirPath/lib:$filesDirPath/bin:${prefixDir.absolutePath}/lib"
export ANDROID_DATA="/data"
export ANDROID_ROOT="/system"
export SSL_CERT_FILE="${prefixDir.absolutePath}/etc/tls/cert.pem"
export SSL_CERT_DIR="${prefixDir.absolutePath}/etc/ssl/certs"
export CURL_CA_BUNDLE="${prefixDir.absolutePath}/etc/tls/cert.pem"
export GIT_SSL_CAINFO="${prefixDir.absolutePath}/etc/tls/cert.pem"
export REQUESTS_CA_BUNDLE="${prefixDir.absolutePath}/etc/tls/cert.pem"
export LANG="en_US.UTF-8"
export LC_ALL="en_US.UTF-8"
""".trimIndent()
            )
            try { Os.chmod(etcProfile.absolutePath, 420) } catch (_: Exception) {} // 0644
        }

        val envExports = listOf(
            "TERMUX__PREFIX=" to "export TERMUX__PREFIX=\"${prefixDir.absolutePath}\"",
            "TERMUX__ROOTFS=" to "export TERMUX__ROOTFS=\"$filesDirPath\"",
            "TERMUX_APP__DATA_DIR=" to "export TERMUX_APP__DATA_DIR=\"$appDataDirPath\"",
            "LD_LIBRARY_PATH=" to "export LD_LIBRARY_PATH=\"$filesDirPath/lib:$filesDirPath/bin:${prefixDir.absolutePath}/lib\"",
            "SSL_CERT_FILE=" to "export SSL_CERT_FILE=\"${prefixDir.absolutePath}/etc/tls/cert.pem\"",
            "SSL_CERT_DIR=" to "export SSL_CERT_DIR=\"${prefixDir.absolutePath}/etc/ssl/certs\"",
            "CURL_CA_BUNDLE=" to "export CURL_CA_BUNDLE=\"${prefixDir.absolutePath}/etc/tls/cert.pem\"",
            "GIT_SSL_CAINFO=" to "export GIT_SSL_CAINFO=\"${prefixDir.absolutePath}/etc/tls/cert.pem\"",
            "REQUESTS_CA_BUNDLE=" to "export REQUESTS_CA_BUNDLE=\"${prefixDir.absolutePath}/etc/tls/cert.pem\""
        )
        listOf(bashrc, profile, etcProfile).forEach { environmentFile ->
            if (environmentFile.isFile) {
                val text = environmentFile.readText()
                val missing = envExports.filter { (key, _) -> !text.contains(key) }.map { it.second }
                if (missing.isNotEmpty()) {
                    environmentFile.appendText("\n" + missing.joinToString("\n") + "\n")
                }
            }
        }

        // Provision bundled root CA bundle into $PREFIX/etc/tls/cert.pem & $PREFIX/etc/ssl/certs/ca-certificates.crt
        ensureCaCertificatesProvisioned(context)

        // Extract bundled minimal glibc runtime (1.7MB) if available
        extractGlibcMinAsset(context, prefixDir)
        extractZcodeRuntimeAsset(context, homeDir)

        // Configure Glibc DNS, NSS resolver, and com.termux path patches via shared helper
        configureGlibcRuntimeFiles(context, prefixDir, etcDir, homeDir)

        // Ensure README in projects directory
        val readme = File(projectsDir, "README.md")
        if (!readme.exists()) {
            readme.writeText(
                """# Projects Directory
This directory is your local workspace for coding and AI agent file operations.
All files created here persist inside the application.
""".trimIndent()
            )
        }

        // Generate fresh SSH host keys if OpenSSH (ssh-keygen) is installed
        val sshKeygen = File(binDir, "ssh-keygen")
        if (sshKeygen.exists()) {
            val sshDir = File(etcDir, "ssh")
            if (!sshDir.exists()) {
                sshDir.mkdirs()
                try { Os.chmod(sshDir.absolutePath, 493) } catch (_: Exception) {} // 0755
            }
            try {
                val pb = ProcessBuilder(sshKeygen.absolutePath, "-A")
                pb.environment()["PREFIX"] = prefixDir.absolutePath
                pb.environment()["HOME"] = homeDir.absolutePath
                pb.environment()["PATH"] = "${binDir.absolutePath}:/system/bin"
                pb.environment()["LD_LIBRARY_PATH"] = getRuntimeLibraryPath(context)
                findTermuxExecLibrary(context)?.let { execLib ->
                    if (execLib.exists() && execLib.canRead()) {
                        pb.environment()["LD_PRELOAD"] = execLib.absolutePath
                    }
                }
                val process = pb.start()
                process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)
                log("Generated fresh OpenSSH host keys via ssh-keygen -A")
            } catch (e: Exception) {
                Log.w(TAG, "Failed to run ssh-keygen -A: ${e.message}")
            }
        }
    }

    suspend fun executeCommand(
        command: String,
        context: Context? = null,
        workingDir: String? = null,
        customEnv: Map<String, String>? = null,
        timeoutSeconds: Long = 60,
        onOutputLine: ((String) -> Unit)? = null
    ): LocalCommandResult = withContext(Dispatchers.IO) {
        val startTime = System.currentTimeMillis()
        val env = mutableMapOf<String, String>()

        if (context != null && !isTermuxPackage(context) && isUbuntuInstalled(context)) {
            val prootBin = getProotBinaryPath(context)
            val ubuntuDir = getUbuntuRootDir(context)
            val homeDir = getHomeDir(context)
            val prootTmpDir = File(context.filesDir, "tmp").apply {
                mkdirs()
                try { Os.chmod(absolutePath, 511) } catch (_: Exception) {}
            }
            val shmDir = File(context.filesDir, "shm").apply {
                mkdirs()
                try { Os.chmod(absolutePath, 511) } catch (_: Exception) {}
            }
            val sysdataBindings = setupFakeSysdata(context)
            val cmdList = mutableListOf(
                prootBin,
                "--kill-on-exit",
                "--link2symlink",
                "--sysvipc",
                "--kernel-release=\\Linux\\localhost\\6.1.0\\2026.08\\aarch64\\localdomain\\-1\\",
                "-L",
                "--change-id=0:0",
                "--rootfs=${ubuntuDir.absolutePath}",
                "--cwd=/root",
                "--bind=/dev",
                "--bind=/proc",
                "--bind=/sys",
                "--bind=/dev/urandom:/dev/random",
                "--bind=${shmDir.absolutePath}:/dev/shm",
                "--bind=${prootTmpDir.absolutePath}:/tmp"
            )
            for ((fakeFile, guestPath) in sysdataBindings) {
                cmdList.add("--bind=${fakeFile.absolutePath}:$guestPath")
            }
            listOf(
                "/apex", "/odm", "/product", "/system", "/system_ext", "/vendor",
                "/plat_property_contexts", "/property_contexts"
            ).forEach { hostPath ->
                if (File(hostPath).exists()) {
                    val destInRootfs = File(ubuntuDir, hostPath.removePrefix("/"))
                    if (File(hostPath).isDirectory) {
                        destInRootfs.mkdirs()
                    } else {
                        destInRootfs.parentFile?.mkdirs()
                        if (!destInRootfs.exists()) {
                            try { destInRootfs.createNewFile() } catch (_: Exception) {}
                        }
                    }
                    cmdList.add("-b")
                    cmdList.add(hostPath)
                }
            }
            if (File("/storage").exists() && File("/storage").canRead()) {
                cmdList.add("-b")
                cmdList.add("/storage")
            }
            if (File("/storage/emulated/0").exists()) {
                cmdList.add("-b")
                cmdList.add("/storage/emulated/0:/sdcard")
            } else if (File("/sdcard").exists()) {
                cmdList.add("-b")
                cmdList.add("/sdcard")
            }
            cmdList.addAll(
                listOf(
                    "-b", "${homeDir.absolutePath}:/root/workspace",
                    "-w", "/root",
                    "/bin/bash", "-c", command
                )
            )
            val processBuilder = ProcessBuilder(cmdList)
            processBuilder.environment()["HOME"] = "/root"
            processBuilder.environment()["USER"] = "root"
            processBuilder.environment()["TERM"] = "xterm-256color"
            processBuilder.environment()["LANG"] = "C.UTF-8"
            processBuilder.environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            processBuilder.environment()["TMPDIR"] = "/tmp"
            processBuilder.environment()["DEBIAN_FRONTEND"] = "noninteractive"
            // processBuilder.environment()["PROOT_NO_SECCOMP"] = "1"
            processBuilder.environment()["PROOT_LOADER"] = getProotLoaderPath(context)
            processBuilder.environment()["PROOT_TMP_DIR"] = prootTmpDir.absolutePath
            processBuilder.environment()["LD_LIBRARY_PATH"] = "${context.filesDir.absolutePath}/lib:${context.filesDir.absolutePath}/bin"
            if (customEnv != null) {
                processBuilder.environment().putAll(customEnv)
            }
            processBuilder.redirectErrorStream(true)
            return@withContext try {
                val process = processBuilder.start()
                val outputBuilder = StringBuilder()
                val reader = BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8))
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    outputBuilder.append(line).append("\n")
                    onOutputLine?.invoke(line!!)
                }
                val exited = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
                val durationMs = System.currentTimeMillis() - startTime
                if (!exited) {
                    process.destroyForcibly()
                    outputBuilder.append("\n[Process timed out after ${timeoutSeconds}s]")
                    LocalCommandResult(exitCode = 124, output = outputBuilder.toString().trim(), durationMs = durationMs)
                } else {
                    LocalCommandResult(exitCode = process.exitValue(), output = outputBuilder.toString().trim(), durationMs = durationMs)
                }
            } catch (e: Exception) {
                val durationMs = System.currentTimeMillis() - startTime
                Log.e(TAG, "Command execution error: ${e.message}")
                LocalCommandResult(
                    exitCode = 1,
                    output = "Execution failed: ${e.localizedMessage ?: e.message}",
                    durationMs = durationMs
                )
            }
        }

        var resolvedWorkingDir = workingDir
        if (context != null) {
            ensureTermuxAptAndPrefixPaths(context)
            val prefix = getPrefixDir(context)
            val bin = getBinDir(context)
            val lib = getLibDir(context)
            val home = getHomeDir(context)
            val tmp = getTmpDir(context)

            env["PREFIX"] = prefix.absolutePath
            env["HOME"] = home.absolutePath
            env["TERMUX__PREFIX"] = prefix.absolutePath
            env["TERMUX__ROOTFS"] = context.filesDir.absolutePath
            context.filesDir.parentFile?.let { env["TERMUX_APP__DATA_DIR"] = it.absolutePath }
            if (Build.VERSION.SDK_INT > 0) env["ANDROID__BUILD_VERSION_SDK"] = Build.VERSION.SDK_INT.toString()
            env["APT_CONFIG"] = "${prefix.absolutePath}/etc/apt/aura-apt.conf"
            env["DPKG_ADMINDIR"] = "${prefix.absolutePath}/var/lib/dpkg"
            env["PATH"] = "${home.absolutePath}/.local/bin:${bin.absolutePath}:${bin.absolutePath}/applets:/system/bin:/system/xbin"
            env["TMPDIR"] = tmp.absolutePath
            env["TERM"] = "xterm-256color"
            env["COLORTERM"] = "truecolor"
            env["TERMUX_VERSION"] = "0.118.0"
            env["TERMUX_MAIN_PACKAGE_NAME"] = context.packageName
            env["TERMUX_APK_RELEASE"] = "GITHUB"
            env["TERMUX_APP_PID"] = android.os.Process.myPid().toString()
            env["ANDROID_DATA"] = "/data"
            env["ANDROID_ROOT"] = "/system"
            env["LANG"] = "en_US.UTF-8"
            env["LC_ALL"] = "en_US.UTF-8"
            env["LD_LIBRARY_PATH"] = getRuntimeLibraryPath(context)
            env.putAll(buildTlsEnvironment(context))
            findTermuxExecLibrary(context)?.let { execLib ->
                if (execLib.exists() && execLib.canRead()) {
                    env["LD_PRELOAD"] = execLib.absolutePath
                }
            }

            if (resolvedWorkingDir == null || !File(resolvedWorkingDir).exists()) {
                resolvedWorkingDir = home.absolutePath
            }
        }

        if (customEnv != null) {
            env.putAll(customEnv)
        }

        val shellBinary = if (context != null) {
            val localBash = File(getBinDir(context), "bash")
            val localDash = File(getBinDir(context), "dash")
            val localSh = File(getBinDir(context), "sh")
            when {
                localBash.exists() && localBash.canExecute() -> localBash.absolutePath
                localDash.exists() && localDash.canExecute() -> localDash.absolutePath
                localSh.exists() && localSh.canExecute() -> localSh.absolutePath
                localDash.exists() -> localDash.absolutePath
                localBash.exists() -> localBash.absolutePath
                localSh.exists() -> localSh.absolutePath
                else -> "/system/bin/sh"
            }
        } else {
            "/system/bin/sh"
        }

        val processBuilder = ProcessBuilder(shellBinary, "-c", command)
        if (resolvedWorkingDir != null && File(resolvedWorkingDir).exists()) {
            processBuilder.directory(File(resolvedWorkingDir))
        }

        val procEnv = processBuilder.environment()
        procEnv.putAll(env)
        processBuilder.redirectErrorStream(true)

        return@withContext try {
            val process = processBuilder.start()
            val outputBuilder = StringBuilder()

            val reader = BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8))
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                outputBuilder.append(line).append("\n")
                onOutputLine?.invoke(line!!)
            }

            val exited = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
            val durationMs = System.currentTimeMillis() - startTime

            if (!exited) {
                process.destroyForcibly()
                outputBuilder.append("\n[Process timed out after ${timeoutSeconds}s]")
                LocalCommandResult(exitCode = 124, output = outputBuilder.toString().trim(), durationMs = durationMs)
            } else {
                val exitCode = process.exitValue()
                LocalCommandResult(exitCode = exitCode, output = outputBuilder.toString().trim(), durationMs = durationMs)
            }
        } catch (e: Exception) {
            val durationMs = System.currentTimeMillis() - startTime
            Log.e(TAG, "Command execution error: ${e.message}")
            LocalCommandResult(
                exitCode = 1,
                output = "Execution failed: ${e.localizedMessage ?: e.message}",
                durationMs = durationMs
            )
        }
    }

    fun clearAppDataAndReset(context: Context) {
        Log.d(TAG, "[Reset] Triggering Android OS application data wipe...")
        try {
            LocalServerManager.forceKillAll()
        } catch (_: Exception) {}

        try {
            LocalTerminalManager.closeAll()
        } catch (_: Exception) {}

        try {
            val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val cleared = activityManager?.clearApplicationUserData() ?: false
            if (!cleared) {
                openAppInfoSettings(context)
            }
        } catch (e: Exception) {
            Log.w(TAG, "clearApplicationUserData failed, opening App Info settings: ${e.message}")
            openAppInfoSettings(context)
        }
    }

    fun openAppInfoSettings(context: Context) {
        try {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", context.packageName, null)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            context.startActivity(intent)
        } catch (e: Exception) {
            Log.e(TAG, "Failed opening App Info settings: ${e.message}")
        }
    }

    suspend fun resetEnvironment(context: Context) = withContext(Dispatchers.IO) {
        Log.d(TAG, "[Reset] Stopping local services and resetting installer state...")
        try {
            LocalServerManager.forceKillAll()
        } catch (e: Exception) {
            Log.w(TAG, "Error stopping local server during reset: ${e.message}")
        }

        try {
            LocalTerminalManager.closeAll()
        } catch (e: Exception) {
            Log.w(TAG, "Error closing terminal sessions during reset: ${e.message}")
        }

        LocalServerManager.resetAutoStartFlag()

        try {
            com.example.gemini.data.remote.AgyBridgeService.instance.notifyLocalStopped()
        } catch (_: Exception) {}

        val appContext = context.applicationContext
        updateInstallNotification(appContext, "", "", -2, ongoing = false, force = true)
        _installerState.value = LocalInstallerState.Idle
        clearLogs()
        Log.d(TAG, "Local environment installer state cleared.")
    }

    suspend fun executeScriptLive(
        context: Context,
        scriptName: String,
        args: List<String> = emptyList(),
        onLogLine: (String) -> Unit
    ): LocalCommandResult = withContext(Dispatchers.IO) {
        val startTime = System.currentTimeMillis()
        ensureTermuxAptAndPrefixPaths(context)
        val binDir = getBinDir(context)
        val prefixDir = getPrefixDir(context)
        val homeDir = getHomeDir(context)
        val tmpDir = getTmpDir(context)

        // Find script binary
        var scriptFile = File(binDir, scriptName)
        if (!scriptFile.exists() || !scriptFile.canExecute()) {
            val usrBinFile = File(prefixDir, "bin/$scriptName")
            if (usrBinFile.exists() && usrBinFile.canExecute()) {
                scriptFile = usrBinFile
            }
        }

        if (!scriptFile.exists()) {
            val msg = "❌ Error: Script '$scriptName' not found at ${scriptFile.absolutePath}!"
            withContext(Dispatchers.Main) { onLogLine(msg) }
            return@withContext LocalCommandResult(1, msg, System.currentTimeMillis() - startTime)
        }
        scriptFile.setExecutable(true, false)

        val bashPath = when {
            File(binDir, "bash").exists() -> File(binDir, "bash").absolutePath
            File(prefixDir, "bin/bash").exists() -> File(prefixDir, "bin/bash").absolutePath
            File(binDir, "sh").exists() -> File(binDir, "sh").absolutePath
            else -> "sh"
        }

        val cmdList = mutableListOf(bashPath, scriptFile.absolutePath)
        cmdList.addAll(args)

        val pb = ProcessBuilder(cmdList)
        pb.directory(homeDir)
        val env = pb.environment()
        env["PREFIX"] = prefixDir.absolutePath
        env["HOME"] = homeDir.absolutePath
        env["TERMUX__PREFIX"] = prefixDir.absolutePath
        env["TERMUX__ROOTFS"] = context.filesDir.absolutePath
        context.filesDir.parentFile?.let { env["TERMUX_APP__DATA_DIR"] = it.absolutePath }
        if (Build.VERSION.SDK_INT > 0) env["ANDROID__BUILD_VERSION_SDK"] = Build.VERSION.SDK_INT.toString()
        env["APT_CONFIG"] = "${prefixDir.absolutePath}/etc/apt/aura-apt.conf"
        env["DPKG_ADMINDIR"] = "${prefixDir.absolutePath}/var/lib/dpkg"
        env["TMPDIR"] = tmpDir.absolutePath
        env["PATH"] = "${homeDir.absolutePath}/.local/bin:${binDir.absolutePath}:${prefixDir.absolutePath}/bin:/system/bin:/system/xbin"
        env["LD_LIBRARY_PATH"] = getRuntimeLibraryPath(context)
        findTermuxExecLibrary(context)?.let { execLib ->
            if (execLib.exists() && execLib.canRead()) {
                env["LD_PRELOAD"] = execLib.absolutePath
            }
        }
        env.putAll(buildTlsEnvironment(context))
        env["TERM"] = "xterm-256color"
        env["COLORTERM"] = "truecolor"
        env["LANG"] = "en_US.UTF-8"

        pb.redirectErrorStream(true)
        val process = pb.start()
        try {
            val outputBuilder = StringBuilder()
            val reader = BufferedReader(InputStreamReader(process.inputStream))
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                val currentLine = line ?: continue
                outputBuilder.appendLine(currentLine)
                withContext(Dispatchers.Main) {
                    onLogLine(currentLine)
                }
            }

            val exitCode = process.waitFor()
            LocalCommandResult(
                exitCode = exitCode,
                output = outputBuilder.toString(),
                durationMs = System.currentTimeMillis() - startTime
            )
        } finally {
            if (process.isAlive) {
                try {
                    process.destroyForcibly()
                } catch (_: Exception) {}
            }
        }
    }

    suspend fun executeCommandLive(
        context: Context,
        command: String,
        onLogLine: (String) -> Unit
    ): LocalCommandResult = withContext(Dispatchers.IO) {
        val startTime = System.currentTimeMillis()
        ensureTermuxAptAndPrefixPaths(context)
        val binDir = getBinDir(context)
        val prefixDir = getPrefixDir(context)
        val homeDir = getHomeDir(context)
        val tmpDir = getTmpDir(context)

        val bashPath = when {
            File(binDir, "bash").exists() -> File(binDir, "bash").absolutePath
            File(prefixDir, "bin/bash").exists() -> File(prefixDir, "bin/bash").absolutePath
            File(binDir, "sh").exists() -> File(binDir, "sh").absolutePath
            else -> "sh"
        }

        val pb = ProcessBuilder(listOf(bashPath, "-c", command))
        pb.directory(homeDir)
        val env = pb.environment()
        env["PREFIX"] = prefixDir.absolutePath
        env["HOME"] = homeDir.absolutePath
        env["TERMUX__PREFIX"] = prefixDir.absolutePath
        env["TERMUX__ROOTFS"] = context.filesDir.absolutePath
        context.filesDir.parentFile?.let { env["TERMUX_APP__DATA_DIR"] = it.absolutePath }
        if (Build.VERSION.SDK_INT > 0) env["ANDROID__BUILD_VERSION_SDK"] = Build.VERSION.SDK_INT.toString()
        env["APT_CONFIG"] = "${prefixDir.absolutePath}/etc/apt/aura-apt.conf"
        env["DPKG_ADMINDIR"] = "${prefixDir.absolutePath}/var/lib/dpkg"
        env["TMPDIR"] = tmpDir.absolutePath
        env["PATH"] = "${homeDir.absolutePath}/.local/bin:${binDir.absolutePath}:${prefixDir.absolutePath}/bin:/system/bin:/system/xbin"
        env["LD_LIBRARY_PATH"] = getRuntimeLibraryPath(context)
        findTermuxExecLibrary(context)?.let { execLib ->
            if (execLib.exists() && execLib.canRead()) {
                env["LD_PRELOAD"] = execLib.absolutePath
            }
        }
        env.putAll(buildTlsEnvironment(context))
        env["DEBIAN_FRONTEND"] = "noninteractive"
        env.putAll(buildTlsEnvironment(context))
        env["TERM"] = "xterm-256color"
        env["COLORTERM"] = "truecolor"
        env["LANG"] = "en_US.UTF-8"

        pb.redirectErrorStream(true)
        val process = pb.start()
        try {
            val outputBuilder = StringBuilder()
            val reader = BufferedReader(InputStreamReader(process.inputStream))
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                val currentLine = line ?: continue
                outputBuilder.appendLine(currentLine)
                withContext(Dispatchers.Main) {
                    onLogLine(currentLine)
                }
            }

            val exitCode = process.waitFor()
            LocalCommandResult(
                exitCode = exitCode,
                output = outputBuilder.toString(),
                durationMs = System.currentTimeMillis() - startTime
            )
        } catch (e: Exception) {
            val msg = "❌ Error executing command: ${e.message}"
            withContext(Dispatchers.Main) { onLogLine(msg) }
            LocalCommandResult(1, msg, System.currentTimeMillis() - startTime)
        } finally {
            if (process.isAlive) {
                try {
                    process.destroyForcibly()
                } catch (_: Exception) {}
            }
        }
    }

    fun launchInstall(
        context: Context,
        authPreferences: AuthPreferences,
        source: BootstrapSource = BootstrapSource.Auto
    ): Job {
        return managerScope.launch {
            installLocalEnvironment(context, authPreferences, source)
        }
    }

    fun launchDiscover(context: Context): Job {
        return managerScope.launch {
            discoverBootstrapPackage(context)
        }
    }

    fun launchReset(
        context: Context,
        onComplete: (() -> Unit)? = null
    ): Job {
        return managerScope.launch {
            resetEnvironment(context)
            onComplete?.invoke()
        }
    }
}
