package com.example.gemini.data.local

import android.content.Context
import android.os.Build
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * Rewrites Termux/foreign-package symlink targets & dpkg alternatives databases,
 * verifies dpkg-owned package files via `.list` manifests (never `dpkg --verify`),
 * restores APT keyring symlinks, and generates the `DPkg::Post-Invoke` sweep script.
 */
object TermuxPrefixRepair {

    private const val TAG = "TermuxPrefixRepair"
    private const val PREFS_NAME = "aura_prefix_repair"
    private const val KEY_REPAIR_REVISION = "repair_revision"
    private const val KEY_PENDING_REINSTALL = "pending_reinstall_packages"
    const val CURRENT_REPAIR_REVISION = "prefix-repair-v1"

    internal val TERMUX_APT_KEYRING_FILES = listOf(
        "2096779623.gpg",
        "agnostic-apollo.gpg",
        "grimler.gpg",
        "kcubeterm.gpg",
        "landfillbaby.gpg",
        "mradityaalok.gpg",
        "termux-autobuilds.gpg",
        "thunder-coding.gpg"
    )

    private val CRITICAL_PACKAGES = setOf(
        "npm", "nodejs", "termux-keyring", "ca-certificates",
        "vim", "neovim", "dpkg", "apt", "pnpm", "ripgrep",
        "gh", "android-tools"
    )

    private val repairLock = Any()

    data class RepairReport(
        val skipped: Boolean = false,
        val retargetedSymlinks: Int = 0,
        val rewrittenAlternativesFiles: Int = 0,
        val relinkedAlternativesLinks: Int = 0,
        val restoredKeyrings: Int = 0,
        val brokenPackages: List<String> = emptyList(),
        val reinstalledPackages: List<String> = emptyList(),
        val backupDir: String? = null,
        val logFile: String? = null
    ) {
        val madeLocalChanges: Boolean
            get() = retargetedSymlinks > 0 ||
                rewrittenAlternativesFiles > 0 ||
                relinkedAlternativesLinks > 0 ||
                restoredKeyrings > 0
    }

    internal fun foreignPackagesFor(packageName: String?): List<String> = buildList {
        if (packageName != "com.termux") add("com.termux")
        if (!packageName.isNullOrBlank() && packageName != "ai.antigem") add("ai.antigem")
    }

    private fun normalizeDirPath(path: String): String = path.trimEnd('/').ifEmpty { "/" }

    internal fun inferPackageName(prefixDir: File): String? {
        val norm = normalizeDirPath(prefixDir.absolutePath)
        val marker = "/files/"
        val idx = norm.lastIndexOf(marker)
        if (idx <= 0) return null
        val beforeFiles = norm.substring(0, idx)
        val candidate = beforeFiles.substringAfterLast('/')
        return candidate.takeIf { it.contains('.') }
    }

    private fun isUnderPath(path: String, root: String): Boolean =
        path == root || path.startsWith("$root/")

    /**
     * Rewrites absolute Termux (or foreign AntiGem) symlink/path targets to the runtime
     * [prefixPath] / [homePath]. Leaves relative targets, already-rewritten targets, and
     * external paths (`/system/...`, `/vendor/...`) completely untouched.
     */
    fun rewriteTermuxPathTarget(
        rawTarget: String?,
        prefixPath: String,
        homePath: String,
        targetPackageName: String? = inferPackageName(File(prefixPath))
    ): String {
        val target = rawTarget ?: return ""
        if (target.isEmpty() || !target.startsWith("/")) return target

        val cleanPrefix = normalizeDirPath(prefixPath)
        val cleanHome = normalizeDirPath(homePath)
        val filesRoot = File(cleanPrefix).parentFile?.let { normalizeDirPath(it.absolutePath) }
            ?: cleanPrefix.substringBeforeLast('/', "")
        val appRoot = File(filesRoot).parentFile?.let { normalizeDirPath(it.absolutePath) }
            ?: filesRoot.substringBeforeLast('/', "")

        if (isUnderPath(target, cleanPrefix) || isUnderPath(target, cleanHome)) {
            return target
        }

        // Handle `/data/data/<thisPkg>/files/usr|home` <-> `/data/user/0/<thisPkg>/files/usr|home` equivalence
        val thisPkg = targetPackageName?.takeIf { it.isNotBlank() }
        val foreignPkgs = foreignPackagesFor(thisPkg)

        for (foreignPkg in foreignPkgs) {
            for (rootPrefix in listOf("/data/data/$foreignPkg", "/data/user/0/$foreignPkg")) {
                if (!isUnderPath(target, rootPrefix)) continue
                val relAfterPkg = target.removePrefix(rootPrefix) // "" or "/..."

                when {
                    relAfterPkg == "/files/usr" || relAfterPkg.startsWith("/files/usr/") -> {
                        return cleanPrefix + relAfterPkg.removePrefix("/files/usr")
                    }
                    relAfterPkg == "/files/home" || relAfterPkg.startsWith("/files/home/") -> {
                        return cleanHome + relAfterPkg.removePrefix("/files/home")
                    }
                    relAfterPkg == "/files" || relAfterPkg.startsWith("/files/") -> {
                        return filesRoot + relAfterPkg.removePrefix("/files")
                    }
                    relAfterPkg == "/usr" || relAfterPkg.startsWith("/usr/") -> {
                        return cleanPrefix + relAfterPkg.removePrefix("/usr")
                    }
                    relAfterPkg == "/home" || relAfterPkg.startsWith("/home/") -> {
                        return cleanHome + relAfterPkg.removePrefix("/home")
                    }
                    relAfterPkg == "/cache" || relAfterPkg.startsWith("/cache/") -> {
                        return appRoot + relAfterPkg
                    }
                    relAfterPkg.isEmpty() -> {
                        return cleanPrefix
                    }
                    else -> {
                        return filesRoot + relAfterPkg
                    }
                }
            }
        }
        return target
    }

    /**
     * Rewrites hardlink (`tarEntry.isLink`) member paths inside TAR/DEB extraction so hardlink
     * targets resolve inside [prefixDir] or [homeDir] instead of `/data/data/com.termux/...`.
     */
    fun rewriteTarHardlinkTarget(
        rawLinkName: String,
        prefixDir: File,
        homeDir: File
    ): File? {
        val clean = rawLinkName.trim().removePrefix("./").removePrefix("/")
        if (clean.isBlank()) return null
        val isHome = clean.startsWith("home/") || clean.contains("/files/home/")
        return if (isHome) {
            val relHome = clean
                .replaceFirst(Regex("^.*?files/home/"), "")
                .removePrefix("home/")
                .removePrefix("./")
            if (relHome.isBlank()) null else File(homeDir, relHome)
        } else {
            val relUsr = clean
                .replaceFirst(Regex("^.*?files/usr/"), "")
                .replaceFirst(Regex("^.*?files/"), "")
                .removePrefix("usr/")
                .removePrefix("./")
            if (relUsr.isBlank()) null else File(prefixDir, relUsr)
        }
    }

    // ---------------- Low-level symlink helpers (Android API 24-37 + Host JVM safe) ----------------

    private fun isAndroidRuntime(): Boolean = try {
        Build.VERSION.SDK_INT != 0
    } catch (_: Throwable) {
        false
    }

    internal fun isSymlink(file: File): Boolean = try {
        if (isAndroidRuntime() && Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            OsConstants.S_ISLNK(Os.lstat(file.absolutePath).st_mode)
        } else {
            Files.isSymbolicLink(file.toPath())
        }
    } catch (_: Throwable) {
        false
    }

    internal fun readSymlinkTarget(file: File): String? = try {
        if (isAndroidRuntime() && Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            Os.readlink(file.absolutePath)
        } else {
            Files.readSymbolicLink(file.toPath()).toString()
        }
    } catch (_: Throwable) {
        null
    }

    internal fun pathExistsNoFollow(file: File): Boolean = try {
        if (isAndroidRuntime() && Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            runCatching { Os.lstat(file.absolutePath); true }.getOrDefault(false)
        } else {
            Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)
        }
    } catch (_: Throwable) {
        file.exists()
    }

    internal fun setSymlink(target: String, linkFile: File): Boolean {
        return try {
            linkFile.parentFile?.let { p ->
                if (!p.exists()) {
                    p.mkdirs()
                    runCatching { Os.chmod(p.absolutePath, 493) }
                }
            }
            if (isSymlink(linkFile) || linkFile.exists()) {
                runCatching { linkFile.setWritable(true, true) }
                if (!linkFile.delete()) {
                    if (isAndroidRuntime() && Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                        runCatching { Os.remove(linkFile.absolutePath) }
                    } else {
                        runCatching { Files.deleteIfExists(linkFile.toPath()) }
                    }
                }
            }
            if (isAndroidRuntime() && Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                Os.symlink(target, linkFile.absolutePath)
            } else {
                Files.createSymbolicLink(linkFile.toPath(), java.nio.file.Paths.get(target))
            }
            true
        } catch (t: Throwable) {
            Log.w(TAG, "Failed setting symlink ${linkFile.absolutePath} -> $target: ${t.message}")
            false
        }
    }

    // ---------------- Alternatives DB Parser, Rewriter & Re-linker ----------------

    internal data class AlternativeSlave(val name: String, val linkPath: String)
    internal data class AlternativeOption(
        val path: String,
        val priority: Int,
        val slaveTargets: List<String>
    )
    internal data class ParsedAlternativesGroup(
        val mode: String,
        val masterLink: String,
        val slaves: List<AlternativeSlave>,
        val options: List<AlternativeOption>,
        val rewrittenText: String
    )

    internal fun parseAndRewriteAlternativesText(
        raw: String,
        prefixPath: String,
        homePath: String,
        packageName: String?
    ): ParsedAlternativesGroup? {
        val normalized = raw.replace("\r\n", "\n")
        val lines = normalized.split('\n')
        if (lines.size < 2) return null

        val mode = lines[0].trim()
        if (mode != "auto" && mode != "manual") return null
        val masterLink = rewriteTermuxPathTarget(lines[1].trim(), prefixPath, homePath, packageName)
        if (masterLink.isEmpty()) return null

        val slaves = mutableListOf<AlternativeSlave>()
        var idx = 2
        while (idx < lines.size) {
            val sName = lines[idx]
            if (sName.isEmpty()) {
                idx++
                break
            }
            idx++
            if (idx >= lines.size) break
            val sLink = rewriteTermuxPathTarget(lines[idx].trim(), prefixPath, homePath, packageName)
            idx++
            slaves += AlternativeSlave(sName.trim(), sLink)
        }

        val options = mutableListOf<AlternativeOption>()
        while (idx < lines.size) {
            val optLine = lines[idx].trim()
            if (optLine.isEmpty()) {
                idx++
                continue
            }
            val optPath = rewriteTermuxPathTarget(optLine, prefixPath, homePath, packageName)
            idx++
            val prioStr = if (idx < lines.size) lines[idx].trim() else break
            idx++
            val priority = prioStr.toIntOrNull() ?: 0
            val slaveTargets = ArrayList<String>(slaves.size)
            for (s in slaves.indices) {
                val rawSlave = if (idx < lines.size) lines[idx] else ""
                idx++
                val trimmed = rawSlave.trim()
                slaveTargets += if (trimmed.isEmpty()) "" else rewriteTermuxPathTarget(trimmed, prefixPath, homePath, packageName)
            }
            options += AlternativeOption(optPath, priority, slaveTargets)
        }

        val rebuilt = buildString {
            appendLine(mode)
            appendLine(masterLink)
            for (s in slaves) {
                appendLine(s.name)
                appendLine(s.linkPath)
            }
            appendLine()
            for (opt in options) {
                appendLine(opt.path)
                appendLine(opt.priority.toString())
                for (st in opt.slaveTargets) {
                    appendLine(st)
                }
            }
            appendLine()
        }

        return ParsedAlternativesGroup(
            mode = mode,
            masterLink = masterLink,
            slaves = slaves,
            options = options,
            rewrittenText = rebuilt
        )
    }

    internal fun repairAlternatives(
        prefixDir: File,
        homeDir: File,
        packageName: String?,
        logs: MutableList<String>
    ): Pair<Int, Int> {
        val altDbDir = File(prefixDir, "var/lib/dpkg/alternatives")
        if (!altDbDir.isDirectory) return 0 to 0

        val etcAltDir = File(prefixDir, "etc/alternatives").apply {
            if (!exists()) mkdirs()
            runCatching { Os.chmod(absolutePath, 493) }
        }
        val cleanPrefix = normalizeDirPath(prefixDir.absolutePath)
        val cleanHome = normalizeDirPath(homeDir.absolutePath)

        var rewrittenFiles = 0
        var relinkedCount = 0

        val dbFiles = altDbDir.listFiles()?.filter {
            it.isFile && !isSymlink(it) && !it.name.startsWith(".") && !it.name.endsWith(".tmp")
        }.orEmpty().sortedBy { it.name }

        for (dbFile in dbFiles) {
            val raw = runCatching { dbFile.readText() }.getOrNull() ?: continue
            val parsed = parseAndRewriteAlternativesText(raw, cleanPrefix, cleanHome, packageName) ?: continue

            if (parsed.rewrittenText != raw) {
                val tmp = File(altDbDir, "${dbFile.name}.tmp")
                runCatching {
                    tmp.writeText(parsed.rewrittenText)
                    runCatching { Os.chmod(tmp.absolutePath, 420) }
                    if (!tmp.renameTo(dbFile)) {
                        dbFile.writeText(parsed.rewrittenText)
                        tmp.delete()
                    }
                    rewrittenFiles++
                    logs += "alternatives: rewrote paths in ${dbFile.name}"
                }.onFailure {
                    tmp.delete()
                    Log.w(TAG, "Failed writing alternatives ${dbFile.name}: ${it.message}")
                }
            }

            if (parsed.options.isEmpty()) continue
            val etcGroupLink = File(etcAltDir, dbFile.name)

            // Determine active option carefully (honoring manual selection when valid)
            val chosen: AlternativeOption? = if (parsed.mode == "manual") {
                val curTarget = if (isSymlink(etcGroupLink)) {
                    readSymlinkTarget(etcGroupLink)?.let {
                        rewriteTermuxPathTarget(it, cleanPrefix, cleanHome, packageName)
                    }
                } else null
                parsed.options.firstOrNull { opt ->
                    curTarget != null && opt.path == curTarget && File(opt.path).exists()
                } ?: parsed.options
                    .filter { File(it.path).exists() }
                    .maxByOrNull { it.priority }
            } else {
                parsed.options
                    .filter { File(it.path).exists() }
                    .maxByOrNull { it.priority }
            }

            if (chosen == null) continue

            // Ensure $PREFIX/etc/alternatives/<group> -> chosen.path
            val currentGroupTarget = if (isSymlink(etcGroupLink)) readSymlinkTarget(etcGroupLink) else null
            if (currentGroupTarget != chosen.path) {
                if (setSymlink(chosen.path, etcGroupLink)) {
                    relinkedCount++
                    logs += "relink: ${etcGroupLink.name} -> ${chosen.path}"
                }
            }

            // Ensure masterLink (inside prefix/home) -> $PREFIX/etc/alternatives/<group>
            if (isUnderPath(parsed.masterLink, cleanPrefix) || isUnderPath(parsed.masterLink, cleanHome)) {
                val masterFile = File(parsed.masterLink)
                val currentMasterTarget = if (isSymlink(masterFile)) readSymlinkTarget(masterFile) else null
                if (currentMasterTarget != etcGroupLink.absolutePath && (!masterFile.exists() || isSymlink(masterFile))) {
                    if (setSymlink(etcGroupLink.absolutePath, masterFile)) {
                        relinkedCount++
                        logs += "relink: ${masterFile.name} -> ${etcGroupLink.absolutePath}"
                    }
                }
            }

            // Ensure slaves
            parsed.slaves.forEachIndexed { idx, slave ->
                val target = chosen.slaveTargets.getOrNull(idx).orEmpty()
                if (target.isEmpty() || !File(target).exists()) return@forEachIndexed
                val etcSlaveLink = File(etcAltDir, slave.name)
                val curSlaveTarget = if (isSymlink(etcSlaveLink)) readSymlinkTarget(etcSlaveLink) else null
                if (curSlaveTarget != target) {
                    if (setSymlink(target, etcSlaveLink)) {
                        relinkedCount++
                    }
                }
                if (isUnderPath(slave.linkPath, cleanPrefix) || isUnderPath(slave.linkPath, cleanHome)) {
                    val slaveFile = File(slave.linkPath)
                    val curMasterSlave = if (isSymlink(slaveFile)) readSymlinkTarget(slaveFile) else null
                    if (curMasterSlave != etcSlaveLink.absolutePath && (!slaveFile.exists() || isSymlink(slaveFile))) {
                        if (setSymlink(etcSlaveLink.absolutePath, slaveFile)) {
                            relinkedCount++
                        }
                    }
                }
            }
        }
        return rewrittenFiles to relinkedCount
    }

    // ---------------- Keyring & Symlink Sweep ----------------

    internal fun repairAptKeyring(
        prefixDir: File,
        logs: MutableList<String>
    ): Int {
        val keyringShareDir = File(prefixDir, "share/termux-keyring")
        if (!keyringShareDir.isDirectory) return 0

        val trustedGpgDir = File(prefixDir, "etc/apt/trusted.gpg.d").apply {
            if (!exists()) mkdirs()
            runCatching { Os.chmod(absolutePath, 493) }
        }

        val candidates = linkedSetOf<String>().apply {
            addAll(TERMUX_APT_KEYRING_FILES)
            trustedGpgDir.listFiles()?.forEach { f ->
                if (f.name.endsWith(".gpg") && File(keyringShareDir, f.name).isFile) {
                    add(f.name)
                }
            }
        }

        var restored = 0
        for (name in candidates) {
            val source = File(keyringShareDir, name)
            if (!source.isFile || source.length() == 0L) continue
            runCatching { Os.chmod(source.absolutePath, 420) }

            val dest = File(trustedGpgDir, name)
            val isSym = isSymlink(dest)
            val currentTarget = if (isSym) readSymlinkTarget(dest) else null
            val targetValid = if (isSym) {
                currentTarget == source.absolutePath && dest.isFile && dest.length() > 0L
            } else {
                dest.isFile && dest.length() == source.length()
            }

            if (!targetValid) {
                val ok = setSymlink(source.absolutePath, dest) || runCatching {
                    source.copyTo(dest, overwrite = true)
                    runCatching { Os.chmod(dest.absolutePath, 420) }
                    true
                }.getOrDefault(false)
                if (ok) {
                    restored++
                    logs += "keyring: restored $name -> ${source.absolutePath}"
                }
            }
        }
        return restored
    }

    internal fun repairForeignSymlinks(
        prefixDir: File,
        homeDir: File,
        packageName: String?,
        logs: MutableList<String>
    ): Int {
        if (!prefixDir.isDirectory) return 0
        val cleanPrefix = normalizeDirPath(prefixDir.absolutePath)
        val cleanHome = normalizeDirPath(homeDir.absolutePath)
        val backupsRoot = File(prefixDir, "var/backups").absolutePath.trimEnd('/')
        var fixed = 0

        fun handleSymlink(linkFile: File) {
            val current = readSymlinkTarget(linkFile) ?: return
            val rewritten = rewriteTermuxPathTarget(current, cleanPrefix, cleanHome, packageName)
            if (rewritten != current && setSymlink(rewritten, linkFile)) {
                fixed++
                if (fixed <= 60) {
                    logs += "symlink: ${linkFile.relativeToOrSelf(prefixDir).path}: $current -> $rewritten"
                }
            }
        }

        val queue = ArrayDeque<File>()
        queue.add(prefixDir)
        while (queue.isNotEmpty()) {
            val dir = queue.removeFirst()
            if (dir.absolutePath.trimEnd('/') == backupsRoot) continue
            val children = dir.listFiles() ?: continue
            for (child in children) {
                if (isSymlink(child)) {
                    handleSymlink(child)
                } else if (child.isDirectory) {
                    queue.add(child)
                }
            }
        }
        return fixed
    }

    // ---------------- Pre-migration Backups & Shareable Repair Log ----------------

    internal fun backupBeforeRepair(prefixDir: File): String? {
        val trustedDir = File(prefixDir, "etc/apt/trusted.gpg.d")
        val altDir = File(prefixDir, "var/lib/dpkg/alternatives")
        if (!trustedDir.exists() && !altDir.exists()) return null

        val backupBase = File(prefixDir, "var/backups/aura-prefix-repair")
        val existing = backupBase.listFiles()?.firstOrNull { it.isDirectory }
        if (existing != null) {
            return existing.absolutePath
        }

        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val snapshotDir = File(backupBase, stamp).apply { mkdirs() }

        fun copyTreeSafely(srcDir: File, dstDir: File) {
            if (!srcDir.isDirectory) return
            dstDir.mkdirs()
            val manifest = StringBuilder()
            srcDir.listFiles().orEmpty().sortedBy { it.name }.forEach { item ->
                val outItem = File(dstDir, item.name)
                if (isSymlink(item)) {
                    val target = readSymlinkTarget(item).orEmpty()
                    manifest.appendLine("${item.name} -> $target")
                } else if (item.isFile) {
                    runCatching { item.copyTo(outItem, overwrite = true) }
                }
            }
            if (manifest.isNotEmpty()) {
                runCatching { File(dstDir, "symlinks.manifest").writeText(manifest.toString()) }
            }
        }

        copyTreeSafely(trustedDir, File(snapshotDir, "trusted.gpg.d"))
        copyTreeSafely(altDir, File(snapshotDir, "alternatives"))
        return snapshotDir.absolutePath
    }

    private fun writeRepairLog(prefixDir: File, report: RepairReport, detailLogs: List<String>): String? {
        val logDir = File(prefixDir, "var/log").apply { mkdirs() }
        val logFile = File(logDir, "aura-prefix-repair.log")
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        runCatching {
            logFile.appendText(
                buildString {
                    appendLine("=== [$stamp] Aura Prefix Repair ($CURRENT_REPAIR_REVISION) ===")
                    appendLine("symlinks_retargeted=${report.retargetedSymlinks}, alternatives_rewritten=${report.rewrittenAlternativesFiles}, alternatives_relinked=${report.relinkedAlternativesLinks}, keyrings_restored=${report.restoredKeyrings}")
                    appendLine("broken_packages=${if (report.brokenPackages.isEmpty()) "none" else report.brokenPackages.joinToString(",")}")
                    if (!report.backupDir.isNullOrBlank()) appendLine("backup_dir=${report.backupDir}")
                    for (line in detailLogs) {
                        appendLine("  - $line")
                    }
                }
            )
            // Keep repair log bounded (~128 KB)
            if (logFile.length() > 128 * 1024L) {
                val tail = logFile.readText().takeLast(64 * 1024)
                logFile.writeText(tail)
            }
        }.onFailure {
            Log.w(TAG, "Failed writing repair log: ${it.message}")
            return null
        }
        return logFile.absolutePath
    }

    // ---------------- DPKG File Integrity via info/*.list (never `dpkg --verify`) ----------------

    internal fun mapDpkgListPathToFile(
        rawPath: String,
        prefixDir: File,
        homeDir: File,
        packageName: String? = inferPackageName(prefixDir)
    ): File? {
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty() || trimmed == "/." || trimmed == "/") return null

        val cleanPrefix = normalizeDirPath(prefixDir.absolutePath)
        val cleanHome = normalizeDirPath(homeDir.absolutePath)

        // Skip generic parent container directories
        val pkgNames = buildList {
            if (!packageName.isNullOrBlank()) add(packageName)
            add("com.termux")
            add("ai.antigem")
        }.distinct()

        for (pkg in pkgNames) {
            for (scheme in listOf("/data/data/$pkg", "/data/user/0/$pkg")) {
                if (!isUnderPath(trimmed, scheme)) continue
                val rel = trimmed.removePrefix(scheme).trimEnd('/')
                if (rel.isEmpty() || rel == "/files" || rel == "/files/usr" || rel == "/files/home") {
                    return null
                }
                // Handle both standard `files/usr`, `files/home`, and fixed-length `files/u0+`, `files/h0+`
                return when {
                    rel.startsWith("/files/usr/") -> File(cleanPrefix, rel.removePrefix("/files/usr/"))
                    rel.startsWith("/files/home/") -> File(cleanHome, rel.removePrefix("/files/home/"))
                    Regex("^/files/u0+$").matches(rel) -> null
                    rel.matches(Regex("^/files/u0+/.*")) -> {
                        val after = rel.substringAfter("/files/").substringAfter('/')
                        if (after.isEmpty()) null else File(cleanPrefix, after)
                    }
                    Regex("^/files/h0+$").matches(rel) -> null
                    rel.matches(Regex("^/files/h0+/.*")) -> {
                        val after = rel.substringAfter("/files/").substringAfter('/')
                        if (after.isEmpty()) null else File(cleanHome, after)
                    }
                    else -> null
                }
            }
        }
        return null
    }

    internal fun parseInstalledPackagesFromDpkgStatus(statusFile: File): Set<String> {
        if (!statusFile.isFile) return emptySet()
        val installed = linkedSetOf<String>()
        var currentPkg: String? = null
        var isInstalled = false
        runCatching {
            statusFile.forEachLine { line ->
                if (line.isBlank()) {
                    if (currentPkg != null && isInstalled) installed += currentPkg!!
                    currentPkg = null
                    isInstalled = false
                } else if (line.startsWith("Package:")) {
                    currentPkg = line.removePrefix("Package:").trim()
                } else if (line.startsWith("Status:")) {
                    val statusVal = line.removePrefix("Status:").trim()
                    isInstalled = statusVal.contains("installed") && !statusVal.contains("not-installed") && !statusVal.contains("config-files")
                }
            }
            if (currentPkg != null && isInstalled) installed += currentPkg!!
        }
        return installed
    }

    internal fun isNpmHealthy(prefixDir: File): Boolean {
        val npmPkgJson = File(prefixDir, "lib/node_modules/npm/package.json")
        val npmBin = File(prefixDir, "bin/npm")
        if (!npmPkgJson.exists() && !npmBin.exists() && !isSymlink(npmBin)) {
            return true // npm is not installed here
        }
        val mfhPolicy = File(prefixDir, "lib/node_modules/npm/node_modules/make-fetch-happen/lib/cache/policy.js")
        val undiciCache = File(prefixDir, "lib/node_modules/npm/node_modules/undici/lib/web/cache/cache.js")
        return mfhPolicy.isFile && undiciCache.isFile
    }

    internal fun findBrokenDpkgPackages(
        prefixDir: File,
        homeDir: File,
        packageName: String? = inferPackageName(prefixDir)
    ): List<String> {
        val broken = linkedSetOf<String>()

        if (!isNpmHealthy(prefixDir)) {
            broken += "npm"
        }

        val infoDir = File(prefixDir, "var/lib/dpkg/info")
        if (!infoDir.isDirectory) return broken.toList()

        val statusFile = File(prefixDir, "var/lib/dpkg/status")
        val installedSet = parseInstalledPackagesFromDpkgStatus(statusFile)
        val hasStatusFilter = installedSet.isNotEmpty()

        val listFiles = infoDir.listFiles { _, name -> name.endsWith(".list") }?.sortedBy { it.name }.orEmpty()
        for (listFile in listFiles) {
            val rawName = listFile.name.removeSuffix(".list")
            val pkgName = rawName.substringBefore(':')
            if (hasStatusFilter && rawName !in installedSet && pkgName !in installedSet) continue

            // For critical packages we verify every single path; for non-critical packages we also verify
            // but skip documentation dirs if trimmed, while checking runtime libs/bins/node_modules/etc.
            val checkAllPaths = pkgName in CRITICAL_PACKAGES
            var missingForPkg = false
            runCatching {
                listFile.bufferedReader().useLines { lines ->
                    for (line in lines) {
                        val mapped = mapDpkgListPathToFile(line, prefixDir, homeDir, packageName) ?: continue
                        val relPath = mapped.relativeToOrSelf(prefixDir).path
                        if (!checkAllPaths && (relPath.startsWith("share/doc/") || relPath.startsWith("share/man/"))) {
                            continue
                        }
                        if (!pathExistsNoFollow(mapped)) {
                            missingForPkg = true
                            break
                        }
                    }
                }
            }
            if (missingForPkg) {
                broken += pkgName
            }
        }
        return broken.toList()
    }

    // ---------------- DPkg::Post-Invoke & Preflight Shell Helper ----------------

    internal fun buildPrefixSweepScriptText(
        prefixPath: String,
        homePath: String,
        packageName: String
    ): String {
        val cleanPrefix = normalizeDirPath(prefixPath)
        val cleanHome = normalizeDirPath(homePath)
        val filesRoot = File(cleanPrefix).parentFile?.let { normalizeDirPath(it.absolutePath) }
            ?: cleanPrefix.substringBeforeLast('/')
        val isAntigem = packageName == "ai.antigem"
        val isTermux = packageName == "com.termux"
        val targetFilters = buildList {
            if (!isTermux) {
                add("-lname '/data/data/com.termux*'")
                add("-lname '/data/user/0/com.termux*'")
            }
            if (!isAntigem) {
                add("-lname '/data/data/ai.antigem*'")
                add("-lname '/data/user/0/ai.antigem*'")
            }
        }.joinToString(" -o ")
        val findCmdBlock = if (targetFilters.isNotEmpty()) {
            """
    "${'$'}_find_bin" "${'$'}PREFIX" -path "${'$'}PREFIX/var/backups" -prune -o -type l \( $targetFilters \) -print 2>/dev/null | while IFS= read -r _lnk; do
        [ -L "${'$'}_lnk" ] || continue
        _orig="$(readlink "${'$'}_lnk" 2>/dev/null || true)"
        [ -n "${'$'}_orig" ] || continue
        _new="$(rewrite_target "${'$'}_orig")"
        if [ -n "${'$'}_new" ] && [ "${'$'}_new" != "${'$'}_orig" ]; then
            ln -sfn "${'$'}_new" "${'$'}_lnk" 2>/dev/null || true
        fi
    done
            """.trimIndent()
        } else {
            ""
        }

        return """#!/system/bin/sh
# Managed by Aura AI (edits are overwritten).
# Keeps symlink targets, APT keyrings, and dpkg alternatives pointing inside runtime ${'$'}PREFIX/${'$'}HOME.
PREFIX='$cleanPrefix'
HOME='$cleanHome'
FILES_ROOT='$filesRoot'
PKG_NAME='$packageName'

rewrite_target() {
    _t="${'$'}1"
    case "${'$'}_t" in
        "${'$'}PREFIX"|"${'$'}PREFIX"/*|"${'$'}HOME"|"${'$'}HOME"/*)
            printf '%s' "${'$'}_t"
            return
            ;;
        /*) ;;
        *)
            printf '%s' "${'$'}_t"
            return
            ;;
    esac
    case "${'$'}_t" in
        /data/data/com.termux/files/usr|/data/data/com.termux/files/usr/*)
            printf '%s%s' "${'$'}PREFIX" "${'$'}{_t#/data/data/com.termux/files/usr}" ;;
        /data/user/0/com.termux/files/usr|/data/user/0/com.termux/files/usr/*)
            printf '%s%s' "${'$'}PREFIX" "${'$'}{_t#/data/user/0/com.termux/files/usr}" ;;
        /data/data/com.termux/files/home|/data/data/com.termux/files/home/*)
            printf '%s%s' "${'$'}HOME" "${'$'}{_t#/data/data/com.termux/files/home}" ;;
        /data/user/0/com.termux/files/home|/data/user/0/com.termux/files/home/*)
            printf '%s%s' "${'$'}HOME" "${'$'}{_t#/data/user/0/com.termux/files/home}" ;;
        /data/data/com.termux/files|/data/data/com.termux/files/*)
            printf '%s%s' "${'$'}FILES_ROOT" "${'$'}{_t#/data/data/com.termux/files}" ;;
        /data/user/0/com.termux/files|/data/user/0/com.termux/files/*)
            printf '%s%s' "${'$'}FILES_ROOT" "${'$'}{_t#/data/user/0/com.termux/files}" ;;
        /data/data/com.termux/usr|/data/data/com.termux/usr/*)
            printf '%s%s' "${'$'}PREFIX" "${'$'}{_t#/data/data/com.termux/usr}" ;;
        /data/data/com.termux/home|/data/data/com.termux/home/*)
            printf '%s%s' "${'$'}HOME" "${'$'}{_t#/data/data/com.termux/home}" ;;
        /data/data/ai.antigem/files/usr|/data/data/ai.antigem/files/usr/*)
            if [ "${'$'}PKG_NAME" != "ai.antigem" ]; then
                printf '%s%s' "${'$'}PREFIX" "${'$'}{_t#/data/data/ai.antigem/files/usr}"
            else
                printf '%s' "${'$'}_t"
            fi ;;
        /data/user/0/ai.antigem/files/usr|/data/user/0/ai.antigem/files/usr/*)
            if [ "${'$'}PKG_NAME" != "ai.antigem" ]; then
                printf '%s%s' "${'$'}PREFIX" "${'$'}{_t#/data/user/0/ai.antigem/files/usr}"
            else
                printf '%s' "${'$'}_t"
            fi ;;
        /data/data/ai.antigem/files/home|/data/data/ai.antigem/files/home/*)
            if [ "${'$'}PKG_NAME" != "ai.antigem" ]; then
                printf '%s%s' "${'$'}HOME" "${'$'}{_t#/data/data/ai.antigem/files/home}"
            else
                printf '%s' "${'$'}_t"
            fi ;;
        /data/user/0/ai.antigem/files/home|/data/user/0/ai.antigem/files/home/*)
            if [ "${'$'}PKG_NAME" != "ai.antigem" ]; then
                printf '%s%s' "${'$'}HOME" "${'$'}{_t#/data/user/0/ai.antigem/files/home}"
            else
                printf '%s' "${'$'}_t"
            fi ;;
        *)
            printf '%s' "${'$'}_t" ;;
    esac
}

# 1. Restore missing/broken Termux APT keyrings from share/termux-keyring
if [ -d "${'$'}PREFIX/share/termux-keyring" ]; then
    mkdir -p "${'$'}PREFIX/etc/apt/trusted.gpg.d" 2>/dev/null || true
    for _k in 2096779623.gpg agnostic-apollo.gpg grimler.gpg kcubeterm.gpg landfillbaby.gpg mradityaalok.gpg termux-autobuilds.gpg thunder-coding.gpg; do
        _src="${'$'}PREFIX/share/termux-keyring/${'$'}_k"
        _dst="${'$'}PREFIX/etc/apt/trusted.gpg.d/${'$'}_k"
        if [ -s "${'$'}_src" ]; then
            _cur=""
            [ -L "${'$'}_dst" ] && _cur="$(readlink "${'$'}_dst" 2>/dev/null || true)"
            if [ ! -e "${'$'}_dst" ] || [ "${'$'}_cur" != "${'$'}_src" ]; then
                rm -f "${'$'}_dst" 2>/dev/null || true
                ln -sfn "${'$'}_src" "${'$'}_dst" 2>/dev/null || cp "${'$'}_src" "${'$'}_dst" 2>/dev/null || true
            fi
        fi
    done
fi

# 2. Retarget any symlinks under PREFIX still pointing to Termux/foreign prefix
if [ -d "${'$'}PREFIX" ]; then
    _find_bin="${'$'}PREFIX/bin/find"
    [ -x "${'$'}_find_bin" ] || _find_bin="find"
$findCmdBlock
fi

# 3. Rewrite absolute Termux/foreign paths in dpkg alternatives DB and re-link broken/auto groups
if [ -d "${'$'}PREFIX/var/lib/dpkg/alternatives" ]; then
    mkdir -p "${'$'}PREFIX/etc/alternatives" 2>/dev/null || true
    for _db in "${'$'}PREFIX/var/lib/dpkg/alternatives"/*; do
        [ -f "${'$'}_db" ] && [ ! -L "${'$'}_db" ] || continue
        case "${'$'}_db" in *.tmp|.*/.*) continue ;; esac
        _needs_rw=0
        if grep -qE '^/data/(data|user/0)/com\.termux/' "${'$'}_db" 2>/dev/null; then
            _needs_rw=1
        elif [ "${'$'}PKG_NAME" != "ai.antigem" ] && grep -qE '^/data/(data|user/0)/ai\.antigem/' "${'$'}_db" 2>/dev/null; then
            _needs_rw=1
        fi
        if [ "${'$'}_needs_rw" = 1 ]; then
            _tmp="${'$'}_db.tmp.${'$'}${'$'}"
            : > "${'$'}_tmp"
            while IFS= read -r _line || [ -n "${'$'}_line" ]; do
                case "${'$'}_line" in
                    /*) printf '%s\n' "$(rewrite_target "${'$'}_line")" >> "${'$'}_tmp" ;;
                    *)  printf '%s\n' "${'$'}_line" >> "${'$'}_tmp" ;;
                esac
            done < "${'$'}_db"
            mv -f "${'$'}_tmp" "${'$'}_db" 2>/dev/null || rm -f "${'$'}_tmp"
        fi
        # Re-link highest-priority existing option if etc/alternatives/<group> is missing/dangling
        _grp="${'$'}{_db##*/}"
        _etc_grp="${'$'}PREFIX/etc/alternatives/${'$'}_grp"
        _link_line=""
        _mode_line=""
        _ln_no=0
        while IFS= read -r _line || [ -n "${'$'}_line" ]; do
            _ln_no=${'$'}((_ln_no + 1))
            if [ "${'$'}_ln_no" = 1 ]; then _mode_line="${'$'}_line"
            elif [ "${'$'}_ln_no" = 2 ]; then _link_line="${'$'}_line"; break
            fi
        done < "${'$'}_db"
        if [ ! -e "${'$'}_etc_grp" ] || [ "${'$'}_mode_line" = "auto" ]; then
            _best_opt=""
            _best_prio=-2147483647
            _in_opts=0
            _prev_opt=""
            while IFS= read -r _line || [ -n "${'$'}_line" ]; do
                if [ "${'$'}_in_opts" = 0 ]; then
                    [ -z "${'$'}_line" ] && _in_opts=1
                    continue
                fi
                case "${'$'}_line" in
                    /*) _prev_opt="${'$'}_line" ;;
                    -*|[0-9]*)
                        if [ -n "${'$'}_prev_opt" ] && [ "${'$'}_line" -eq "${'$'}_line" ] 2>/dev/null && [ -e "${'$'}_prev_opt" ] && [ "${'$'}_line" -gt "${'$'}_best_prio" ] 2>/dev/null; then
                            _best_opt="${'$'}_prev_opt"
                            _best_prio="${'$'}_line"
                        fi
                        _prev_opt=""
                        ;;
                    *) _prev_opt="" ;;
                esac
            done < "${'$'}_db"
            if [ -n "${'$'}_best_opt" ]; then
                _cur_etc=""
                [ -L "${'$'}_etc_grp" ] && _cur_etc="$(readlink "${'$'}_etc_grp" 2>/dev/null || true)"
                if [ "${'$'}_cur_etc" != "${'$'}_best_opt" ]; then
                    ln -sfn "${'$'}_best_opt" "${'$'}_etc_grp" 2>/dev/null || true
                fi
                if [ -n "${'$'}_link_line" ]; then
                    case "${'$'}_link_line" in
                        "${'$'}PREFIX"/*|"${'$'}HOME"/*)
                            _cur_master=""
                            [ -L "${'$'}_link_line" ] && _cur_master="$(readlink "${'$'}_link_line" 2>/dev/null || true)"
                            if [ ! -e "${'$'}_link_line" ] || [ "${'$'}_cur_master" != "${'$'}_etc_grp" ]; then
                                ln -sfn "${'$'}_etc_grp" "${'$'}_link_line" 2>/dev/null || true
                            fi
                            ;;
                    esac
                fi
            fi
        fi
    done
fi
exit 0
""".trimIndent()
    }

    // ---------------- High-level Repair Entrypoints ----------------

    /**
     * Runs the idempotent prefix repair on pure directories (no Android Context required — also unit-testable).
     */
    fun repairPrefixDirectories(
        prefixDir: File,
        homeDir: File,
        packageName: String? = inferPackageName(prefixDir),
        createBackup: Boolean = true
    ): RepairReport {
        synchronized(repairLock) {
            if (!prefixDir.isDirectory) return RepairReport(skipped = true)
            val cleanPrefix = normalizeDirPath(prefixDir.absolutePath)
            val cleanHome = normalizeDirPath(homeDir.absolutePath)
            val detailLogs = mutableListOf<String>()

            val backupDir = if (createBackup) backupBeforeRepair(prefixDir) else null
            val fixedSymlinks = repairForeignSymlinks(prefixDir, homeDir, packageName, detailLogs)
            val restoredKeyrings = repairAptKeyring(prefixDir, detailLogs)
            val (rewrittenAltFiles, relinkedAltLinks) = repairAlternatives(prefixDir, homeDir, packageName, detailLogs)
            val brokenPkgs = findBrokenDpkgPackages(prefixDir, homeDir, packageName)

            val preliminary = RepairReport(
                skipped = false,
                retargetedSymlinks = fixedSymlinks,
                rewrittenAlternativesFiles = rewrittenAltFiles,
                relinkedAlternativesLinks = relinkedAltLinks,
                restoredKeyrings = restoredKeyrings,
                brokenPackages = brokenPkgs,
                backupDir = backupDir
            )
            val logPath = if (preliminary.madeLocalChanges || brokenPkgs.isNotEmpty() || detailLogs.isNotEmpty()) {
                writeRepairLog(prefixDir, preliminary, detailLogs)
            } else {
                val existingLog = File(prefixDir, "var/log/aura-prefix-repair.log")
                if (existingLog.exists()) existingLog.absolutePath else null
            }
            return preliminary.copy(logFile = logPath)
        }
    }

    /**
     * Version-gated one-time migration and self-heal for existing installs + preflight for installers.
     * Subsequent launches skip filesystem scans when [CURRENT_REPAIR_REVISION] has already succeeded.
     */
    fun repairTermuxPrefixIfNeeded(
        context: Context,
        force: Boolean = false,
        allowPackageReinstall: Boolean = false
    ): RepairReport {
        if (!LocalEnvironmentManager.isTermuxPackage(context) || !LocalEnvironmentManager.isTermuxInstalled(context)) {
            return RepairReport(skipped = true)
        }
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val completedRev = prefs.getString(KEY_REPAIR_REVISION, null)
        val pendingReinstall = prefs.getStringSet(KEY_PENDING_REINSTALL, emptySet()).orEmpty()

        val prefixDir = LocalEnvironmentManager.getPrefixDir(context)
        val homeDir = LocalEnvironmentManager.getHomeDir(context)

        // Fast O(1) check after migration unless forced or pending reinstall still unresolved
        if (!force && completedRev == CURRENT_REPAIR_REVISION && pendingReinstall.isEmpty()) {
            // Cheap spot check for broken npm or dangling primary keyring
            val keyringPresent = File(prefixDir, "share/termux-keyring/termux-autobuilds.gpg").let { it.isFile && it.length() > 0L }
            val keyringBroken = keyringPresent && !File(prefixDir, "etc/apt/trusted.gpg.d/termux-autobuilds.gpg").let { it.exists() && it.length() > 0L }
            val quickBroken = !isNpmHealthy(prefixDir) || keyringBroken
            if (!quickBroken) {
                return RepairReport(skipped = true)
            }
        }

        LocalEnvironmentManager.ensureTermuxAptAndPrefixPaths(context, force = force)
        val report = repairPrefixDirectories(
            prefixDir = prefixDir,
            homeDir = homeDir,
            packageName = context.packageName,
            createBackup = true
        )

        val toReinstall = (report.brokenPackages + pendingReinstall).distinct()
        val reinstalled = mutableListOf<String>()

        if (allowPackageReinstall && toReinstall.isNotEmpty()) {
            val pkgArgs = toReinstall.joinToString(" ")
            val cmd = LocalEnvironmentManager.buildAptInstallScript(
                prefixPath = prefixDir.absolutePath.trimEnd('/'),
                packageName = pkgArgs,
                isTermuxEnv = true,
                verifyCommand = if ("npm" in toReinstall) "npm --version" else null
            ).replace("install -y ${'$'}KEEP_CONFS ca-certificates $pkgArgs", "install -y ${'$'}KEEP_CONFS --reinstall $pkgArgs")
            val result = kotlinx.coroutines.runBlocking {
                LocalEnvironmentManager.executeCommand(cmd, context = context)
            }
            if (result.exitCode == 0) {
                reinstalled += toReinstall
                // Re-verify after reinstall and sweep any newly unpacked symlinks/alternatives
                val afterSweep = repairPrefixDirectories(prefixDir, homeDir, context.packageName, createBackup = false)
                val remaining = afterSweep.brokenPackages
                prefs.edit()
                    .putString(KEY_REPAIR_REVISION, CURRENT_REPAIR_REVISION)
                    .putStringSet(KEY_PENDING_REINSTALL, remaining.toSet())
                    .apply()
                return report.copy(
                    reinstalledPackages = reinstalled,
                    brokenPackages = remaining
                )
            }
        }

        prefs.edit()
            .putString(KEY_REPAIR_REVISION, CURRENT_REPAIR_REVISION)
            .putStringSet(KEY_PENDING_REINSTALL, toReinstall.toSet())
            .apply()

        return report.copy(brokenPackages = toReinstall)
    }

    fun getPendingReinstallPackages(context: Context): Set<String> =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getStringSet(KEY_PENDING_REINSTALL, emptySet()).orEmpty()
}
