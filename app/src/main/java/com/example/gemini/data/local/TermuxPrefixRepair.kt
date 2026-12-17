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
    const val CURRENT_REPAIR_REVISION = "prefix-repair-v3"

    internal val MAINTAINER_SCRIPT_EXTS = setOf(
        "postinst", "preinst", "prerm", "postrm", "triggers", "config"
    )
    private val NON_SCRIPT_INFO_EXTS = setOf(
        "list", "md5sums", "conffiles", "shlibs", "symbols", "clilibs", "menutest", "substvars"
    )
    private const val MAX_MAINTAINER_SCRIPT_BYTES = 1024 * 1024L
    private const val MAX_BIN_SCRIPT_BYTES = 512 * 1024L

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
        val rewrittenMaintainerScripts: Int = 0,
        val rewrittenBinScripts: Int = 0,
        val rewrittenDpkgDbFiles: Int = 0,
        val configuredPendingPackages: Boolean = false,
        val brokenPackages: List<String> = emptyList(),
        val reinstalledPackages: List<String> = emptyList(),
        val backupDir: String? = null,
        val logFile: String? = null
    ) {
        val madeLocalChanges: Boolean
            get() = retargetedSymlinks > 0 ||
                rewrittenAlternativesFiles > 0 ||
                relinkedAlternativesLinks > 0 ||
                restoredKeyrings > 0 ||
                rewrittenMaintainerScripts > 0 ||
                rewrittenBinScripts > 0 ||
                rewrittenDpkgDbFiles > 0 ||
                configuredPendingPackages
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

        val normTarget = normalizeDirPath(target)
        if (isUnderPath(target, cleanPrefix) ||
            isUnderPath(target, cleanHome) ||
            isUnderPath(target, filesRoot) ||
            isUnderPath(filesRoot, normTarget)
        ) {
            return target
        }

        val thisPkg = targetPackageName?.takeIf { it.isNotBlank() }
        val foreignPkgs = foreignPackagesFor(thisPkg)

        for (foreignPkg in foreignPkgs) {
            val escaped = Regex.escape(foreignPkg)
            val prefixMatch = Regex("^/data/(?:data|user/\\d+)/$escaped(/.*)?$").find(target) ?: continue
            val relAfterPkg = prefixMatch.groupValues[1] // "" or "/..."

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

    // ---------------- Maintainer Script, Bin Script & termux-exec Helpers ----------------

    private fun computePathRoots(prefixDir: File, homeDir: File): Pair<String, String> {
        val cleanPrefix = normalizeDirPath(prefixDir.absolutePath)
        val filesRoot = prefixDir.parentFile?.let { normalizeDirPath(it.absolutePath) }
            ?: cleanPrefix.substringBeforeLast('/', "")
        val appRoot = File(filesRoot).parentFile?.let { normalizeDirPath(it.absolutePath) }
            ?: filesRoot.substringBeforeLast('/', "")
        return filesRoot to appRoot
    }

    private fun startsWithPathBoundary(s: String, pathPrefix: String): Boolean {
        if (pathPrefix.isEmpty() || !s.startsWith(pathPrefix)) return false
        if (s.length == pathPrefix.length) return true
        val next = s[pathPrefix.length]
        return next == '/' || (!next.isLetterOrDigit() && next != '_' && next != '-' && next != '.')
    }

    internal fun rewriteTextPathPrefixes(
        text: String,
        prefixPath: String,
        homePath: String,
        targetPackageName: String? = inferPackageName(File(prefixPath))
    ): String {
        if (text.isEmpty() || text.indexOf('\u0000') >= 0) return text
        val cleanPrefix = normalizeDirPath(prefixPath)
        val cleanHome = normalizeDirPath(homePath)
        val prefixFile = File(cleanPrefix)
        val filesRoot = prefixFile.parentFile?.let { normalizeDirPath(it.absolutePath) }
            ?: cleanPrefix.substringBeforeLast('/', "")
        val appRoot = File(filesRoot).parentFile?.let { normalizeDirPath(it.absolutePath) }
            ?: filesRoot.substringBeforeLast('/', "")

        fun replaceGuardedRegex(input: String, oldRegex: String, suffixKind: String, replacement: String): String {
            if (replacement.isEmpty() || !input.contains("/data/")) return input
            return Regex("(?<![A-Za-z0-9_./])($oldRegex)$suffixKind(?=/|$|[^A-Za-z0-9_.-])").replace(input) { m ->
                val matchedBase = m.groupValues[1]
                val hostTmpUnderAncestor = isUnderPath(cleanPrefix, "$matchedBase/files/usr") ||
                    isUnderPath(cleanPrefix, "$matchedBase/files")
                val rest = input.substring(m.range.first)
                val alreadyTarget = startsWithPathBoundary(rest, cleanPrefix) ||
                    startsWithPathBoundary(rest, cleanHome) ||
                    startsWithPathBoundary(rest, filesRoot) ||
                    startsWithPathBoundary(rest, appRoot) ||
                    (hostTmpUnderAncestor && (startsWithPathBoundary(rest, "$matchedBase/files/usr/tmp") ||
                        startsWithPathBoundary(rest, "$matchedBase/usr/tmp")))
                if (alreadyTarget || matchedBase + suffixKind == replacement) m.value else replacement
            }
        }

        var out = text
        for (foreignPkg in foreignPackagesFor(targetPackageName)) {
            val basePattern = "/data/(?:data|user/\\d+)/${Regex.escape(foreignPkg)}"
            out = replaceGuardedRegex(out, basePattern, "/files/usr", cleanPrefix)
            out = replaceGuardedRegex(out, basePattern, "/files/home", cleanHome)
            out = replaceGuardedRegex(out, basePattern, "/files", filesRoot)
            out = replaceGuardedRegex(out, basePattern, "/usr", cleanPrefix)
            out = replaceGuardedRegex(out, basePattern, "/home", cleanHome)
            out = replaceGuardedRegex(out, basePattern, "/cache", "$appRoot/cache")
        }
        return out
    }

    internal fun rewriteScriptContent(
        raw: String,
        prefixDir: File,
        homeDir: File,
        packageName: String?,
        validateShebangExecutable: Boolean = true
    ): String {
        if (raw.isEmpty() || raw.indexOf('\u0000') >= 0 || raw.startsWith("\u007fELF")) return raw
        val cleanPrefix = normalizeDirPath(prefixDir.absolutePath)
        val cleanHome = normalizeDirPath(homeDir.absolutePath)

        var updated = rewriteTextPathPrefixes(raw, cleanPrefix, cleanHome, packageName)
        if (!updated.startsWith("#!")) return updated

        val nlIdx = updated.indexOf('\n')
        val firstLine = if (nlIdx >= 0) updated.substring(0, nlIdx) else updated
        val rest = if (nlIdx >= 0) updated.substring(nlIdx) else ""
        val afterHashBang = firstLine.removePrefix("#!").trimStart()
        val match = Regex("^(\\S+)(.*)$").find(afterHashBang) ?: return updated
        val rawInterp = match.groupValues[1]
        val argsSuffix = match.groupValues[2]

        var interp = rewriteTermuxPathTarget(rawInterp, cleanPrefix, cleanHome, packageName)
        if (validateShebangExecutable && interp != "/system/bin/sh" && interp != "/bin/sh") {
            val interpFile = File(interp)
            if (!interpFile.isFile || !interpFile.canExecute()) {
                val base = interpFile.name
                val prefixCandidate = File(prefixDir, "bin/$base")
                val prefixSh = File(prefixDir, "bin/sh")
                interp = when {
                    prefixCandidate.isFile && prefixCandidate.canExecute() -> prefixCandidate.absolutePath
                    prefixSh.isFile && prefixSh.canExecute() -> prefixSh.absolutePath
                    else -> "/system/bin/sh"
                }
            }
        }
        val newFirstLine = "#!$interp$argsSuffix"
        return if (newFirstLine == firstLine) updated else newFirstLine + rest
    }

    private fun isLooksLikeTextFile(file: File): Boolean {
        val sample = runCatching {
            file.inputStream().use { ins ->
                val buf = ByteArray(512)
                val n = ins.read(buf)
                if (n <= 0) ByteArray(0) else buf.copyOf(n)
            }
        }.getOrNull() ?: return false
        if (sample.isEmpty()) return false
        if (sample.size >= 4 && sample[0] == 0x7f.toByte() && sample[1] == 'E'.code.toByte() && sample[2] == 'L'.code.toByte() && sample[3] == 'F'.code.toByte()) {
            return false
        }
        return sample.none { it == 0.toByte() }
    }

    private fun writeFileAtomicallyPreservingMode(
        target: File,
        content: String,
        ensureExecutable: Boolean
    ): Boolean {
        val parent = target.parentFile ?: return false
        val wasExec = ensureExecutable || target.canExecute()
        val origMode = if (isAndroidRuntime()) {
            runCatching { Os.lstat(target.absolutePath).st_mode and 511 }.getOrNull()
        } else null
        val tmp = File(parent, ".${target.name}.tmp.${System.nanoTime()}")
        return try {
            tmp.writeText(content)
            val mode = when {
                origMode != null && origMode != 0 -> if (wasExec) (origMode or 493) else origMode
                wasExec -> 493 // 0755
                else -> 420 // 0644
            }
            if (wasExec) {
                tmp.setExecutable(true, false)
                tmp.setReadable(true, false)
            } else {
                tmp.setReadable(true, false)
            }
            runCatching { Os.chmod(tmp.absolutePath, mode) }
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
                if (wasExec) target.setExecutable(true, false)
                runCatching { Os.chmod(target.absolutePath, mode) }
            }
            true
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            Log.w(TAG, "Atomic write failed for ${target.absolutePath}: ${t.message}")
            false
        }
    }

    internal fun repairMaintainerScripts(
        prefixDir: File,
        homeDir: File,
        packageName: String?,
        logs: MutableList<String>
    ): Int {
        val infoDir = File(prefixDir, "var/lib/dpkg/info")
        if (!infoDir.isDirectory) return 0

        val files = infoDir.listFiles()?.filter { f ->
            if (!f.isFile || isSymlink(f)) return@filter false
            if (f.name.startsWith(".") || f.name.endsWith(".tmp")) return@filter false
            if (f.length() !in 1L..MAX_MAINTAINER_SCRIPT_BYTES) return@filter false
            val ext = f.name.substringAfterLast('.', "")
            if (ext in NON_SCRIPT_INFO_EXTS) return@filter false
            ext in MAINTAINER_SCRIPT_EXTS || isLooksLikeTextFile(f)
        }.orEmpty().sortedBy { it.name }

        var count = 0
        for (f in files) {
            if (!isLooksLikeTextFile(f)) continue
            val raw = runCatching { f.readText() }.getOrNull() ?: continue
            val ext = f.name.substringAfterLast('.', "")
            if (ext !in MAINTAINER_SCRIPT_EXTS && !raw.startsWith("#!")) continue
            val updated = rewriteScriptContent(raw, prefixDir, homeDir, packageName, validateShebangExecutable = true)
            if (updated != raw) {
                val execScript = ext in setOf("postinst", "preinst", "prerm", "postrm", "config") || raw.startsWith("#!")
                if (writeFileAtomicallyPreservingMode(f, updated, ensureExecutable = execScript)) {
                    count++
                    logs += "maintainer-script: rewrote ${f.name}"
                }
            }
        }
        return count
    }

    internal fun repairBinScriptsAndTermuxExec(
        prefixDir: File,
        homeDir: File,
        packageName: String?,
        logs: MutableList<String>
    ): Int {
        var count = 0
        val binDir = File(prefixDir, "bin")
        if (binDir.isDirectory) {
            val scripts = binDir.listFiles()?.filter { f ->
                f.isFile && !isSymlink(f) && !f.name.startsWith(".") &&
                    f.length() in 3L..MAX_BIN_SCRIPT_BYTES && isLooksLikeTextFile(f)
            }.orEmpty().sortedBy { it.name }

            for (script in scripts) {
                val raw = runCatching { script.readText() }.getOrNull() ?: continue
                val updated = rewriteScriptContent(raw, prefixDir, homeDir, packageName, validateShebangExecutable = true)
                if (updated != raw) {
                    if (writeFileAtomicallyPreservingMode(script, updated, ensureExecutable = true)) {
                        count++
                        if (count <= 40) logs += "bin-script: rewrote ${script.name}"
                    }
                }
            }
        }

        // Ensure primary termux-exec LD_PRELOAD library & compatibility symlink exist on disk
        val libDir = File(prefixDir, "lib")
        if (libDir.isDirectory) {
            val directSo = File(libDir, "libtermux-exec-direct-ld-preload.so")
            val linkerSo = File(libDir, "libtermux-exec-linker-ld-preload.so")
            val activeSo = File(libDir, "libtermux-exec-ld-preload.so")
            val compatLink = File(libDir, "libtermux-exec.so")

            val preferLinker = if (isAndroidRuntime()) Build.VERSION.SDK_INT >= 29 else false
            val preferred = when {
                preferLinker && linkerSo.isFile -> linkerSo
                directSo.isFile -> directSo
                linkerSo.isFile -> linkerSo
                else -> null
            }
            if (preferred != null && (!activeSo.exists() ||
                    (preferLinker && directSo.isFile && activeSo.length() == directSo.length() &&
                        runCatching { activeSo.readBytes().contentEquals(directSo.readBytes()) }.getOrDefault(false)))
            ) {
                val tmp = File(libDir, ".libtermux-exec-ld-preload.so.tmp")
                runCatching {
                    preferred.copyTo(tmp, overwrite = true)
                    runCatching { Os.chmod(tmp.absolutePath, 493) }
                    if (!tmp.renameTo(activeSo)) {
                        tmp.copyTo(activeSo, overwrite = true)
                        tmp.delete()
                    }
                    logs += "termux-exec: synced libtermux-exec-ld-preload.so -> ${preferred.name}"
                }.onFailure { runCatching { tmp.delete() } }
            }
            if (activeSo.isFile && !compatLink.exists() && !isSymlink(compatLink)) {
                setSymlink("libtermux-exec-ld-preload.so", compatLink)
            }
        }
        return count
    }

    internal fun parsePendingDpkgPackages(statusFile: File): List<String> {
        if (!statusFile.isFile) return emptyList()
        val pending = linkedSetOf<String>()
        var currentPkg: String? = null
        var needsConfigure = false
        runCatching {
            statusFile.forEachLine { line ->
                if (line.isBlank()) {
                    if (currentPkg != null && needsConfigure) pending += currentPkg!!
                    currentPkg = null
                    needsConfigure = false
                } else if (line.startsWith("Package:")) {
                    currentPkg = line.removePrefix("Package:").trim()
                } else if (line.startsWith("Status:")) {
                    val v = line.removePrefix("Status:").trim()
                    needsConfigure = v.contains("half-configured") ||
                        v.contains("unpacked") ||
                        v.contains("triggers-awaited") ||
                        v.contains("triggers-pending")
                }
            }
            if (currentPkg != null && needsConfigure) pending += currentPkg!!
        }
        return pending.toList()
    }

    // ---------------- Pre-migration Backups & Shareable Repair Log ----------------

    internal fun backupBeforeRepair(prefixDir: File): String? {
        val trustedDir = File(prefixDir, "etc/apt/trusted.gpg.d")
        val altDir = File(prefixDir, "var/lib/dpkg/alternatives")
        val infoDir = File(prefixDir, "var/lib/dpkg/info")
        if (!trustedDir.exists() && !altDir.exists() && !infoDir.exists()) return null

        val backupBase = File(prefixDir, "var/backups/aura-prefix-repair")
        val existing = backupBase.listFiles()?.filter { it.isDirectory }?.maxByOrNull { it.name }
        if (existing != null && File(existing, "dpkg-info-scripts").isDirectory) {
            return existing.absolutePath
        }

        val snapshotDir = existing ?: File(
            backupBase,
            SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        ).apply { mkdirs() }

        fun copyTreeSafely(srcDir: File, dstDir: File, filter: (File) -> Boolean = { true }) {
            if (!srcDir.isDirectory || dstDir.exists()) return
            dstDir.mkdirs()
            val manifest = StringBuilder()
            srcDir.listFiles().orEmpty().filter(filter).sortedBy { it.name }.forEach { item ->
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
        copyTreeSafely(infoDir, File(snapshotDir, "dpkg-info-scripts")) { f ->
            f.name.substringAfterLast('.', "") in MAINTAINER_SCRIPT_EXTS
        }
        val diversFile = File(prefixDir, "var/lib/dpkg/diversions")
        if (diversFile.isFile) {
            runCatching { diversFile.copyTo(File(snapshotDir, "diversions"), overwrite = true) }
        }
        return snapshotDir.absolutePath
    }

    /**
     * Rewrites foreign `/data/data/com.termux|ai.antigem` paths in `info/<pkg>.list`, `info/<pkg>.conffiles`,
     * `var/lib/dpkg/diversions`, and `Conffiles:` lines inside `var/lib/dpkg/status`.
     * Prevents EACCES (`Permission denied`) when upgrading/removing packages from upstream bootstrap archives.
     */
    internal fun repairDpkgDbPaths(
        prefixDir: File,
        homeDir: File,
        packageName: String?,
        logs: MutableList<String>
    ): Int {
        val cleanPrefix = normalizeDirPath(prefixDir.absolutePath)
        val cleanHome = normalizeDirPath(homeDir.absolutePath)
        val (filesRoot, appRoot) = computePathRoots(prefixDir, homeDir)
        val foreignPkgs = foreignPackagesFor(packageName)
        if (foreignPkgs.isEmpty()) return 0

        val foreignPkgRegex = foreignPkgs.joinToString("|") { Regex.escape(it) }
        val foreignListPrefixRe = Regex("^(/data/(?:data|user/\\d+)/(?:$foreignPkgRegex))(/.*)?$")
        var count = 0

        fun rewriteListText(raw: String): String {
            val outLines = ArrayList<String>()
            val seen = HashSet<String>()
            val ancestorChain = buildList {
                var cur = appRoot
                while (cur.length > 1 && cur != "/data") {
                    add(0, cur)
                    cur = cur.substringBeforeLast('/', "")
                    if (cur.isEmpty()) break
                }
            }
            val lines = raw.split('\n')
            val endsWithNewline = raw.endsWith("\n")
            val iter = if (endsWithNewline) lines.dropLast(1) else lines
            for (line in iter) {
                val trimmed = line.trimEnd('\r')
                val trailingSlash = trimmed.endsWith("/") && trimmed.length > 1
                val normalized = trimmed.trimEnd('/')
                if (trimmed == "/data/data" || trimmed == "/data/data/") {
                    if (!filesRoot.startsWith("/data/data/")) {
                        for (anc in ancestorChain) {
                            val formatted = if (trailingSlash) "$anc/" else anc
                            if (seen.add(formatted)) outLines += formatted
                        }
                        continue
                    }
                }
                val m = foreignListPrefixRe.matchEntire(normalized)
                if (m != null && !isUnderPath(cleanPrefix, normalized) && !isUnderPath(filesRoot, normalized)) {
                    val rel = m.groupValues[2]
                    val mapped = when {
                        rel.isEmpty() -> appRoot
                        rel == "/files/usr" || rel.startsWith("/files/usr/") -> cleanPrefix + rel.removePrefix("/files/usr")
                        rel == "/files/home" || rel.startsWith("/files/home/") -> cleanHome + rel.removePrefix("/files/home")
                        rel == "/files" || rel.startsWith("/files/") -> filesRoot + rel.removePrefix("/files")
                        else -> rewriteTermuxPathTarget(normalized, cleanPrefix, cleanHome, packageName)
                    }
                    val finalLine = if (trailingSlash && !mapped.endsWith("/")) "$mapped/" else mapped
                    if (seen.add(finalLine)) outLines += finalLine
                } else {
                    if (seen.add(trimmed)) outLines += trimmed
                }
            }
            val joined = outLines.joinToString("\n")
            return if (endsWithNewline && joined.isNotEmpty()) "$joined\n" else joined
        }

        val infoDir = File(prefixDir, "var/lib/dpkg/info")
        if (infoDir.isDirectory) {
            val dbFiles = infoDir.listFiles { f ->
                f.isFile && !isSymlink(f) && (f.name.endsWith(".list") || f.name.endsWith(".conffiles"))
            }.orEmpty().sortedBy { it.name }
            for (f in dbFiles) {
                val raw = runCatching { f.readText() }.getOrNull() ?: continue
                if (!raw.contains("com.termux") && !raw.contains("ai.antigem")) continue
                val updated = if (f.name.endsWith(".list")) rewriteListText(raw) else rewriteTextPathPrefixes(raw, cleanPrefix, cleanHome, packageName)
                if (updated != raw && writeFileAtomicallyPreservingMode(f, updated, ensureExecutable = false)) {
                    count++
                    if (count <= 30) logs += "dpkg-db: rewrote ${f.name}"
                }
            }
        }

        val diversFile = File(prefixDir, "var/lib/dpkg/diversions")
        if (diversFile.isFile && !isSymlink(diversFile)) {
            val raw = runCatching { diversFile.readText() }.getOrNull()
            if (raw != null && (raw.contains("com.termux") || raw.contains("ai.antigem"))) {
                val updated = rewriteTextPathPrefixes(raw, cleanPrefix, cleanHome, packageName)
                if (updated != raw && writeFileAtomicallyPreservingMode(diversFile, updated, ensureExecutable = false)) {
                    count++
                    logs += "dpkg-db: rewrote diversions"
                }
            }
        }

        val statusFile = File(prefixDir, "var/lib/dpkg/status")
        if (statusFile.isFile && !isSymlink(statusFile)) {
            val raw = runCatching { statusFile.readText() }.getOrNull()
            if (raw != null && raw.contains("Conffiles:")) {
                val sb = StringBuilder(raw.length)
                var inConffiles = false
                var statusChanged = false
                val lines = raw.split('\n')
                val hasTrailingNl = raw.endsWith("\n")
                val iter = if (hasTrailingNl) lines.dropLast(1) else lines
                for (i in iter.indices) {
                    val line = iter[i]
                    if (line.startsWith("Conffiles:")) {
                        inConffiles = true
                        sb.append(line).append('\n')
                    } else if (inConffiles && line.startsWith(" ")) {
                        val spaceIdx = line.indexOf(' ', startIndex = 1)
                        if (spaceIdx > 1) {
                            val origPath = line.substring(1, spaceIdx)
                            val rest = line.substring(spaceIdx)
                            val mapped = rewriteTermuxPathTarget(origPath, cleanPrefix, cleanHome, packageName)
                            if (mapped != origPath) statusChanged = true
                            sb.append(' ').append(mapped).append(rest).append('\n')
                        } else {
                            sb.append(line).append('\n')
                        }
                    } else {
                        inConffiles = false
                        sb.append(line).append('\n')
                    }
                }
                val updated = if (hasTrailingNl) sb.toString() else sb.toString().removeSuffix("\n")
                if (statusChanged && writeFileAtomicallyPreservingMode(statusFile, updated, ensureExecutable = false)) {
                    count++
                    logs += "dpkg-db: rewrote Conffiles paths in status"
                }
            }
        }
        return count
    }

    private fun writeRepairLog(prefixDir: File, report: RepairReport, detailLogs: List<String>): String? {
        val logDir = File(prefixDir, "var/log").apply { mkdirs() }
        val logFile = File(logDir, "aura-prefix-repair.log")
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        runCatching {
            logFile.appendText(
                buildString {
                    appendLine("=== [$stamp] Aura Prefix Repair ($CURRENT_REPAIR_REVISION) ===")
                    appendLine("symlinks_retargeted=${report.retargetedSymlinks}, alternatives_rewritten=${report.rewrittenAlternativesFiles}, alternatives_relinked=${report.relinkedAlternativesLinks}, keyrings_restored=${report.restoredKeyrings}, maintainer_scripts=${report.rewrittenMaintainerScripts}, bin_scripts=${report.rewrittenBinScripts}, dpkg_db_files=${report.rewrittenDpkgDbFiles}, configured_pending=${report.configuredPendingPackages}")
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
            val schemeRe = Regex("^/data/(?:data|user/\\d+)/${Regex.escape(pkg)}(/.*)?$")
            val match = schemeRe.matchEntire(trimmed) ?: continue
            val rel = match.groupValues[1].trimEnd('/')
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
        val skipAntigemTextRewrite = isAntigem ||
            isUnderPath(cleanPrefix, "/data/data/ai.antigem/files") ||
            isUnderPath(cleanPrefix, "/data/user/0/ai.antigem/files")
        val isTermux = packageName == "com.termux"
        val targetFilters = buildList {
            if (!isTermux) {
                add("-lname '/data/data/com.termux*'")
                add("-lname '/data/user/*/com.termux*'")
            }
            if (!isAntigem) {
                add("-lname '/data/data/ai.antigem*'")
                add("-lname '/data/user/*/ai.antigem*'")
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

        val hookAntigemSed = if (skipAntigemTextRewrite) {
            ""
        } else {
            " \\\n" + """
        -e 's|/data/data/ai\.antigem/files/usr|'"${'$'}PREFIX"'|g' \
        -e 's|/data/user/[0-9][0-9]*/ai\.antigem/files/usr|'"${'$'}PREFIX"'|g' \
        -e 's|/data/data/ai\.antigem/files/home|'"${'$'}HOME"'|g' \
        -e 's|/data/user/[0-9][0-9]*/ai\.antigem/files/home|'"${'$'}HOME"'|g' \
        -e 's|/data/data/ai\.antigem/files|'"${'$'}FILES_ROOT"'|g' \
        -e 's|/data/user/[0-9][0-9]*/ai\.antigem/files|'"${'$'}FILES_ROOT"'|g'
            """.trimIndent()
        }

        return """#!/system/bin/sh
# Managed by Aura AI (edits are overwritten).
# Keeps maintainer scripts, bin scripts, symlink targets, APT keyrings, and dpkg alternatives valid in ${'$'}PREFIX/${'$'}HOME.
PREFIX='$cleanPrefix'
HOME='$cleanHome'
FILES_ROOT='$filesRoot'
PKG_NAME='$packageName'
SKIP_ANTIGEM_REWRITE='${if (skipAntigemTextRewrite) "1" else "0"}'
PATH="${'$'}PREFIX/bin:${'$'}PREFIX/bin/applets:/system/bin:/system/xbin:${'$'}{PATH:-}"
export PREFIX HOME PATH TERMUX__PREFIX="${'$'}PREFIX" TERMUX__ROOTFS="${'$'}FILES_ROOT"
HOOK_MODE="${'$'}{1:-auto}"
HOOK_LOG="${'$'}PREFIX/var/log/aura-prefix-hook.log"
mkdir -p "${'$'}PREFIX/var/log" 2>/dev/null || true
if [ -f "${'$'}HOOK_LOG" ]; then
    _sz="$(wc -c < "${'$'}HOOK_LOG" 2>/dev/null || printf '0')"
    if [ "${'$'}_sz" -gt 65536 ] 2>/dev/null; then
        tail -c 32768 "${'$'}HOOK_LOG" > "${'$'}HOOK_LOG.tmp" 2>/dev/null && mv -f "${'$'}HOOK_LOG.tmp" "${'$'}HOOK_LOG" 2>/dev/null || true
    fi
fi
log_hook() { printf '[%s] %s\n' "${'$'}HOOK_MODE" "${'$'}*" >> "${'$'}HOOK_LOG" 2>/dev/null || true; }

rewrite_text_file() {
    _rf="${'$'}1"
    _default_exec="${'$'}2"
    [ -f "${'$'}_rf" ] && [ ! -L "${'$'}_rf" ] && [ -s "${'$'}_rf" ] || return 0
    _has_foreign=0
    if grep -qE '/data/(data|user/[0-9]+)/com\.termux/(files|usr|home)' "${'$'}_rf" 2>/dev/null; then
        _has_foreign=1
    elif [ "${'$'}SKIP_ANTIGEM_REWRITE" != 1 ] && grep -qE '/data/(data|user/[0-9]+)/ai\.antigem/(files|usr|home)' "${'$'}_rf" 2>/dev/null; then
        _has_foreign=1
    fi
    # Check if shebang interpreter is non-executable even if path was already rewritten
    _l1=""
    IFS= read -r _l1 < "${'$'}_rf" 2>/dev/null || true
    _need_shb_fix=0
    case "${'$'}_l1" in
        '#!'*)
            _shb="${'$'}{_l1#\#!}"
            while [ "${'$'}_shb" != "${'$'}{_shb# }" ] || [ "${'$'}_shb" != "${'$'}{_shb#	}" ]; do
                _shb="${'$'}{_shb# }"
                _shb="${'$'}{_shb#	}"
            done
            _interp="${'$'}{_shb%% *}"
            _interp="${'$'}{_interp%%	*}"
            if [ -n "${'$'}_interp" ] && [ ! -x "${'$'}_interp" ]; then
                _need_shb_fix=1
            fi
            ;;
    esac
    [ "${'$'}_has_foreign" = 1 ] || [ "${'$'}_need_shb_fix" = 1 ] || return 0

    _tmp="${'$'}{_rf%/*}/.${'$'}{_rf##*/}.tmp.${'$'}${'$'}"
    sed \
        -e 's|/data/data/com\.termux/files/usr|'"${'$'}PREFIX"'|g' \
        -e 's|/data/user/[0-9][0-9]*/com\.termux/files/usr|'"${'$'}PREFIX"'|g' \
        -e 's|/data/data/com\.termux/files/home|'"${'$'}HOME"'|g' \
        -e 's|/data/user/[0-9][0-9]*/com\.termux/files/home|'"${'$'}HOME"'|g' \
        -e 's|/data/data/com\.termux/files|'"${'$'}FILES_ROOT"'|g' \
        -e 's|/data/user/[0-9][0-9]*/com\.termux/files|'"${'$'}FILES_ROOT"'|g' \
        -e 's|/data/data/com\.termux/usr|'"${'$'}PREFIX"'|g' \
        -e 's|/data/data/com\.termux/home|'"${'$'}HOME"'|g'${hookAntigemSed} "${'$'}_rf" > "${'$'}_tmp" 2>/dev/null || { rm -f "${'$'}_tmp" 2>/dev/null || true; return 0; }

    # Validate rewritten shebang interpreter exists & is executable; fall back to PREFIX/bin/sh or /system/bin/sh
    _nl1=""
    IFS= read -r _nl1 < "${'$'}_tmp" 2>/dev/null || true
    case "${'$'}_nl1" in
        '#!'*)
            _shb="${'$'}{_nl1#\#!}"
            while [ "${'$'}_shb" != "${'$'}{_shb# }" ] || [ "${'$'}_shb" != "${'$'}{_shb#	}" ]; do
                _shb="${'$'}{_shb# }"
                _shb="${'$'}{_shb#	}"
            done
            _interp="${'$'}{_shb%% *}"
            _interp="${'$'}{_interp%%	*}"
            _rest="${'$'}{_shb#"${'$'}_interp"}"
            if [ -n "${'$'}_interp" ] && [ ! -x "${'$'}_interp" ]; then
                _fb="/system/bin/sh"
                [ -x "${'$'}PREFIX/bin/sh" ] && _fb="${'$'}PREFIX/bin/sh"
                _tmp2="${'$'}{_tmp}.shb"
                printf '#!%s%s\n' "${'$'}_fb" "${'$'}_rest" > "${'$'}_tmp2" 2>/dev/null && \
                    tail -n +2 "${'$'}_tmp" >> "${'$'}_tmp2" 2>/dev/null && \
                    mv -f "${'$'}_tmp2" "${'$'}_tmp" 2>/dev/null || rm -f "${'$'}_tmp2" 2>/dev/null || true
            fi
            ;;
    esac
    if [ "${'$'}_default_exec" = 1 ] || [ -x "${'$'}_rf" ]; then
        chmod 0755 "${'$'}_tmp" 2>/dev/null || true
    else
        chmod 0644 "${'$'}_tmp" 2>/dev/null || true
    fi
    if ! cmp -s "${'$'}_rf" "${'$'}_tmp" 2>/dev/null; then
        mv -f "${'$'}_tmp" "${'$'}_rf" 2>/dev/null && log_hook "rewrote ${'$'}{_rf}" || rm -f "${'$'}_tmp" 2>/dev/null || true
    else
        rm -f "${'$'}_tmp" 2>/dev/null || true
    fi
}

# 0. Keep Aura dpkg relocation wrapper intact if a dpkg upgrade overwrote bin/dpkg
if [ -f "${'$'}PREFIX/libexec/aura-dpkg-wrapper" ] && [ -e "${'$'}PREFIX/bin/dpkg" ]; then
    if ! grep -q "aura-dpkg-wrapper" "${'$'}PREFIX/bin/dpkg" 2>/dev/null; then
        _dpkg_l1=""
        IFS= read -r _dpkg_l1 < "${'$'}PREFIX/bin/dpkg" 2>/dev/null || true
        case "${'$'}_dpkg_l1" in
            '#!'*) ;;
            *) mv -f "${'$'}PREFIX/bin/dpkg" "${'$'}PREFIX/bin/dpkg.distrib" 2>/dev/null || true ;;
        esac
        cp -f "${'$'}PREFIX/libexec/aura-dpkg-wrapper" "${'$'}PREFIX/bin/dpkg.aura-tmp" 2>/dev/null && \
            chmod 0755 "${'$'}PREFIX/bin/dpkg.aura-tmp" 2>/dev/null && \
            mv -f "${'$'}PREFIX/bin/dpkg.aura-tmp" "${'$'}PREFIX/bin/dpkg" 2>/dev/null && \
            log_hook "restored bin/dpkg wrapper" || rm -f "${'$'}PREFIX/bin/dpkg.aura-tmp" 2>/dev/null || true
    fi
fi

# 0a. Rewrite dpkg maintainer scripts and conffiles/diversions under var/lib/dpkg
if [ -d "${'$'}PREFIX/var/lib/dpkg/info" ]; then
    for _ms in "${'$'}PREFIX/var/lib/dpkg/info"/*.postinst "${'$'}PREFIX/var/lib/dpkg/info"/*.preinst "${'$'}PREFIX/var/lib/dpkg/info"/*.prerm "${'$'}PREFIX/var/lib/dpkg/info"/*.postrm "${'$'}PREFIX/var/lib/dpkg/info"/*.triggers "${'$'}PREFIX/var/lib/dpkg/info"/*.config "${'$'}PREFIX/var/lib/dpkg/info"/*.conffiles; do
        [ -f "${'$'}_ms" ] && [ ! -L "${'$'}_ms" ] || continue
        case "${'$'}_ms" in *.triggers|*.conffiles) rewrite_text_file "${'$'}_ms" 0 ;; *) rewrite_text_file "${'$'}_ms" 1 ;; esac
    done
fi
[ -f "${'$'}PREFIX/var/lib/dpkg/diversions" ] && rewrite_text_file "${'$'}PREFIX/var/lib/dpkg/diversions" 0

# 0b. Rewrite text helper scripts in PREFIX/bin (e.g. termux-exec-ld-preload-lib, pkg)
if [ -d "${'$'}PREFIX/bin" ]; then
    for _bs in termux-exec-ld-preload-lib termux-exec-system-linker-exec pkg apt-key dpkg-realpath; do
        [ -f "${'$'}PREFIX/bin/${'$'}_bs" ] && [ ! -L "${'$'}PREFIX/bin/${'$'}_bs" ] && rewrite_text_file "${'$'}PREFIX/bin/${'$'}_bs" 1
    done
fi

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
            val detailLogs = mutableListOf<String>()

            val backupDir = if (createBackup) backupBeforeRepair(prefixDir) else null
            val fixedSymlinks = repairForeignSymlinks(prefixDir, homeDir, packageName, detailLogs)
            val restoredKeyrings = repairAptKeyring(prefixDir, detailLogs)
            val (rewrittenAltFiles, relinkedAltLinks) = repairAlternatives(prefixDir, homeDir, packageName, detailLogs)
            val fixedMaintainer = repairMaintainerScripts(prefixDir, homeDir, packageName, detailLogs)
            val fixedBinScripts = repairBinScriptsAndTermuxExec(prefixDir, homeDir, packageName, detailLogs)
            val fixedDpkgDbFiles = repairDpkgDbPaths(prefixDir, homeDir, packageName, detailLogs)
            val brokenPkgs = findBrokenDpkgPackages(prefixDir, homeDir, packageName)

            val preliminary = RepairReport(
                skipped = false,
                retargetedSymlinks = fixedSymlinks,
                rewrittenAlternativesFiles = rewrittenAltFiles,
                relinkedAlternativesLinks = relinkedAltLinks,
                restoredKeyrings = restoredKeyrings,
                rewrittenMaintainerScripts = fixedMaintainer,
                rewrittenBinScripts = fixedBinScripts,
                rewrittenDpkgDbFiles = fixedDpkgDbFiles,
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
        val dpkgStatusFile = File(prefixDir, "var/lib/dpkg/status")
        val pendingDpkgPkgs = parsePendingDpkgPackages(dpkgStatusFile)

        // Fast O(1) check after migration unless forced, pending configure exists, or broken packages remain
        if (!force && completedRev == CURRENT_REPAIR_REVISION && pendingReinstall.isEmpty() && pendingDpkgPkgs.isEmpty()) {
            val keyringPresent = File(prefixDir, "share/termux-keyring/termux-autobuilds.gpg").let { it.isFile && it.length() > 0L }
            val keyringBroken = keyringPresent && !File(prefixDir, "etc/apt/trusted.gpg.d/termux-autobuilds.gpg").let { it.exists() && it.length() > 0L }
            val termuxExecPostinst = File(prefixDir, "var/lib/dpkg/info/termux-exec.postinst")
            val termuxExecPostinstBroken = termuxExecPostinst.isFile && runCatching {
                val first = termuxExecPostinst.bufferedReader().use { it.readLine().orEmpty() }
                first.contains("/data/data/com.termux") || first.contains("/data/user/0/com.termux") ||
                    (context.packageName != "ai.antigem" && first.contains("/data/data/ai.antigem"))
            }.getOrDefault(false)
            val quickBroken = !isNpmHealthy(prefixDir) || keyringBroken || termuxExecPostinstBroken
            if (!quickBroken) {
                return RepairReport(skipped = true)
            }
        }

        LocalEnvironmentManager.ensureTermuxAptAndPrefixPaths(context, force = true)
        val report = repairPrefixDirectories(
            prefixDir = prefixDir,
            homeDir = homeDir,
            packageName = context.packageName,
            createBackup = true
        )

        var configuredPending = false
        if (pendingDpkgPkgs.isNotEmpty() || allowPackageReinstall) {
            val stillPending = parsePendingDpkgPackages(dpkgStatusFile)
            if (stillPending.isNotEmpty()) {
                val cleanPrefix = normalizeDirPath(prefixDir.absolutePath)
                val configureCmd = buildString {
                    append("export DEBIAN_FRONTEND=noninteractive ")
                    append("PREFIX='$cleanPrefix' ")
                    append("HOME='${normalizeDirPath(homeDir.absolutePath)}' ")
                    append("TERMUX__PREFIX='$cleanPrefix' ")
                    append("TERMUX__ROOTFS='${prefixDir.parentFile?.let { normalizeDirPath(it.absolutePath) } ?: ""}' ")
                    append("ANDROID__BUILD_VERSION_SDK='${Build.VERSION.SDK_INT}' ")
                    append("APT_CONFIG='$cleanPrefix/etc/apt/aura-apt.conf' ")
                    append("DPKG_ADMINDIR='$cleanPrefix/var/lib/dpkg'; ")
                    append("dpkg --configure --pending || dpkg --configure -a")
                }
                val cfgRes = kotlinx.coroutines.runBlocking {
                    LocalEnvironmentManager.executeCommand(configureCmd, context = context, timeoutSeconds = 60L)
                }
                configuredPending = cfgRes.exitCode == 0
                writeRepairLog(
                    prefixDir,
                    report.copy(configuredPendingPackages = configuredPending),
                    listOf("dpkg --configure --pending (${stillPending.joinToString(",")}) exit=${cfgRes.exitCode}: ${cfgRes.output.take(400)}")
                )
                repairPrefixDirectories(prefixDir, homeDir, context.packageName, createBackup = false)
            }
        }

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
                // Re-verify after reinstall and sweep any newly unpacked symlinks/alternatives/scripts
                val afterSweep = repairPrefixDirectories(prefixDir, homeDir, context.packageName, createBackup = false)
                val remaining = afterSweep.brokenPackages
                prefs.edit()
                    .putString(KEY_REPAIR_REVISION, CURRENT_REPAIR_REVISION)
                    .putStringSet(KEY_PENDING_REINSTALL, remaining.toSet())
                    .apply()
                return report.copy(
                    configuredPendingPackages = configuredPending,
                    reinstalledPackages = reinstalled,
                    brokenPackages = remaining
                )
            }
        }

        prefs.edit()
            .putString(KEY_REPAIR_REVISION, CURRENT_REPAIR_REVISION)
            .putStringSet(KEY_PENDING_REINSTALL, toReinstall.toSet())
            .apply()

        return report.copy(
            configuredPendingPackages = configuredPending,
            brokenPackages = toReinstall
        )
    }

    fun getPendingReinstallPackages(context: Context): Set<String> =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getStringSet(KEY_PENDING_REINSTALL, emptySet()).orEmpty()
}
