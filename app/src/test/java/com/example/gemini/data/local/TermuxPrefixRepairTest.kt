package com.example.gemini.data.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.Paths

class TermuxPrefixRepairTest {

    private val auraPrefix = "/data/user/0/com.aura.ai/files/usr"
    private val auraHome = "/data/user/0/com.aura.ai/files/home"

    @Test
    fun `rewriteTermuxPathTarget handles usr home legacy foreign relative already-rewritten and external paths`() {
        assertEquals(
            "$auraPrefix/share/termux-keyring/grimler.gpg",
            TermuxPrefixRepair.rewriteTermuxPathTarget(
                "/data/data/com.termux/files/usr/share/termux-keyring/grimler.gpg",
                auraPrefix, auraHome, "com.aura.ai"
            )
        )
        assertEquals(
            "$auraPrefix/etc/alternatives/vim",
            TermuxPrefixRepair.rewriteTermuxPathTarget(
                "/data/user/0/com.termux/files/usr/etc/alternatives/vim",
                auraPrefix, auraHome, "com.aura.ai"
            )
        )
        assertEquals(
            "$auraHome/.bashrc",
            TermuxPrefixRepair.rewriteTermuxPathTarget(
                "/data/data/com.termux/files/home/.bashrc",
                auraPrefix, auraHome, "com.aura.ai"
            )
        )
        assertEquals(
            "$auraPrefix/bin/nvim",
            TermuxPrefixRepair.rewriteTermuxPathTarget(
                "/data/data/com.termux/usr/bin/nvim",
                auraPrefix, auraHome, "com.aura.ai"
            )
        )
        assertEquals(
            "$auraPrefix/bin/less",
            TermuxPrefixRepair.rewriteTermuxPathTarget(
                "/data/data/ai.antigem/files/usr/bin/less",
                auraPrefix, auraHome, "com.aura.ai"
            )
        )
        // Own ai.antigem package leaves ai.antigem target alone
        assertEquals(
            "/data/data/ai.antigem/files/usr/bin/less",
            TermuxPrefixRepair.rewriteTermuxPathTarget(
                "/data/data/ai.antigem/files/usr/bin/less",
                "/data/user/0/ai.antigem/files/usr",
                "/data/user/0/ai.antigem/files/home",
                "ai.antigem"
            )
        )
        // Relative symlink untouched
        assertEquals(
            "../bin/less",
            TermuxPrefixRepair.rewriteTermuxPathTarget("../bin/less", auraPrefix, auraHome, "com.aura.ai")
        )
        assertEquals(
            "bash",
            TermuxPrefixRepair.rewriteTermuxPathTarget("bash", auraPrefix, auraHome, "com.aura.ai")
        )
        // Already-rewritten target untouched
        assertEquals(
            "$auraPrefix/bin/git",
            TermuxPrefixRepair.rewriteTermuxPathTarget("$auraPrefix/bin/git", auraPrefix, auraHome, "com.aura.ai")
        )
        // External target untouched
        assertEquals(
            "/system/bin/sh",
            TermuxPrefixRepair.rewriteTermuxPathTarget("/system/bin/sh", auraPrefix, auraHome, "com.aura.ai")
        )
        // Companion packages (com.termux.x11 / com.termux.termuxam) must not be corrupted
        assertEquals(
            "/data/data/com.termux.x11/files/usr/bin/x",
            TermuxPrefixRepair.rewriteTermuxPathTarget(
                "/data/data/com.termux.x11/files/usr/bin/x",
                auraPrefix, auraHome, "com.aura.ai"
            )
        )
    }

    @Test
    fun `rewriteTarHardlinkTarget resolves hardlinks under prefix and home`() {
        val tempRoot = Files.createTempDirectory("aura_hardlink_test").toFile()
        try {
            val prefix = File(tempRoot, "files/usr")
            val home = File(tempRoot, "files/home")
            assertEquals(
                File(prefix, "bin/perl5.40.0"),
                TermuxPrefixRepair.rewriteTarHardlinkTarget("./data/data/com.termux/files/usr/bin/perl5.40.0", prefix, home)
            )
            assertEquals(
                File(home, ".profile"),
                TermuxPrefixRepair.rewriteTarHardlinkTarget("data/data/com.termux/files/home/.profile", prefix, home)
            )
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `repairPrefixDirectories heals broken prefix alternatives keyrings npm detection and is idempotent`() {
        val tempRoot = Files.createTempDirectory("aura_migration_test").toFile()
        try {
            val filesDir = File(tempRoot, "data/user/0/com.aura.ai/files").apply { mkdirs() }
            val prefixDir = File(filesDir, "usr").apply { mkdirs() }
            val homeDir = File(filesDir, "home").apply { mkdirs() }
            val cleanPrefix = prefixDir.absolutePath

            // Seed real target binaries and keyrings
            File(prefixDir, "bin").mkdirs()
            val bashBin = File(prefixDir, "bin/bash").apply { writeText("#!/bin/sh\n") }
            val nvimBin = File(prefixDir, "bin/nvim").apply { writeText("nvim") }
            val lessBin = File(prefixDir, "bin/less").apply { writeText("less") }
            File(prefixDir, "share/man/man1").mkdirs()
            File(prefixDir, "share/man/man1/less.1.gz").writeText("manless")

            val shareKeyring = File(prefixDir, "share/termux-keyring").apply { mkdirs() }
            for (k in TermuxPrefixRepair.TERMUX_APT_KEYRING_FILES) {
                File(shareKeyring, k).writeText("KEYDATA-$k")
            }

            // Seed broken symlinks pointing to /data/data/com.termux/...
            val trustedDir = File(prefixDir, "etc/apt/trusted.gpg.d").apply { mkdirs() }
            for (k in TermuxPrefixRepair.TERMUX_APT_KEYRING_FILES.take(6)) {
                Files.createSymbolicLink(
                    File(trustedDir, k).toPath(),
                    Paths.get("/data/data/com.termux/files/usr/share/termux-keyring/$k")
                )
            }
            // Leave last 2 keyrings completely missing to verify restoration too

            // Chain: bin/vim -> /data/data/com.termux/files/usr/etc/alternatives/vim -> /data/data/com.termux/files/usr/bin/nvim
            File(prefixDir, "etc/alternatives").mkdirs()
            Files.createSymbolicLink(
                File(prefixDir, "etc/alternatives/vim").toPath(),
                Paths.get("/data/data/com.termux/files/usr/bin/nvim")
            )
            Files.createSymbolicLink(
                File(prefixDir, "bin/vim").toPath(),
                Paths.get("/data/data/com.termux/files/usr/etc/alternatives/vim")
            )
            // Keep a relative symlink and an external symlink that must stay untouched
            Files.createSymbolicLink(File(prefixDir, "bin/sh").toPath(), Paths.get("bash"))
            Files.createSymbolicLink(File(prefixDir, "bin/extsh").toPath(), Paths.get("/system/bin/sh"))

            // Seed alternatives DB files with hardcoded /data/data/com.termux paths
            val altDbDir = File(prefixDir, "var/lib/dpkg/alternatives").apply { mkdirs() }
            File(altDbDir, "vim").writeText(
                """
                auto
                /data/data/com.termux/files/usr/bin/vim

                /data/data/com.termux/files/usr/bin/nvim
                30

                """.trimIndent() + "\n"
            )
            File(altDbDir, "pager").writeText(
                """
                auto
                /data/data/com.termux/files/usr/bin/pager
                pager.1.gz
                /data/data/com.termux/files/usr/share/man/man1/pager.1.gz

                /data/data/com.termux/files/usr/bin/less
                50
                /data/data/com.termux/files/usr/share/man/man1/less.1.gz

                """.trimIndent() + "\n"
            )

            // Seed dpkg status + info/*.list (one healthy bash, one broken npm missing lib/cache/*)
            val dpkgInfo = File(prefixDir, "var/lib/dpkg/info").apply { mkdirs() }
            File(prefixDir, "var/lib/dpkg/status").writeText(
                """
                Package: bash
                Status: install ok installed

                Package: npm
                Status: install ok installed

                """.trimIndent()
            )
            File(dpkgInfo, "bash.list").writeText("/data/data/com.termux/files/usr/bin/bash\n")

            File(prefixDir, "lib/node_modules/npm/node_modules/make-fetch-happen/lib").mkdirs()
            File(prefixDir, "lib/node_modules/npm/package.json").writeText("{}")
            File(prefixDir, "lib/node_modules/npm/node_modules/make-fetch-happen/lib/fetch.js").writeText("// fetch")
            File(dpkgInfo, "npm.list").writeText(
                """
                /data/data/com.termux/files/usr/lib/node_modules/npm/package.json
                /data/data/com.termux/files/usr/lib/node_modules/npm/node_modules/make-fetch-happen/lib/cache/policy.js
                /data/data/com.termux/files/usr/lib/node_modules/npm/node_modules/undici/lib/web/cache/cache.js
                """.trimIndent() + "\n"
            )

            // 1st repair run
            val r1 = TermuxPrefixRepair.repairPrefixDirectories(
                prefixDir = prefixDir,
                homeDir = homeDir,
                packageName = "com.aura.ai",
                createBackup = true
            )
            assertTrue(r1.retargetedSymlinks >= 8)
            assertEquals(2, r1.rewrittenAlternativesFiles)
            assertTrue(r1.restoredKeyrings >= 2)
            assertEquals(listOf("npm"), r1.brokenPackages)
            assertFalse(r1.backupDir.isNullOrBlank())
            assertTrue(File(r1.backupDir!!, "trusted.gpg.d").isDirectory)
            assertTrue(File(r1.backupDir!!, "alternatives/vim").isFile)
            assertTrue(File(r1.logFile!!).isFile)

            // Verify zero /data/data/com.termux symlinks or alternatives DB entries remain
            val remainingTermuxLinks = Files.walk(prefixDir.toPath()).use { stream ->
                stream.filter { p ->
                    !p.toString().contains("/var/backups/") &&
                        Files.isSymbolicLink(p) &&
                        Files.readSymbolicLink(p).toString().contains("/data/data/com.termux")
                }.count()
            }
            assertEquals(0L, remainingTermuxLinks)

            val vimAltText = File(altDbDir, "vim").readText()
            assertFalse(vimAltText.contains("/data/data/com.termux"))
            assertTrue(vimAltText.contains("$cleanPrefix/bin/nvim"))
            val pagerAltText = File(altDbDir, "pager").readText()
            assertFalse(pagerAltText.contains("/data/data/com.termux"))
            assertEquals(lessBin.absolutePath, Files.readSymbolicLink(File(prefixDir, "etc/alternatives/pager").toPath()).toString())
            assertEquals(File(prefixDir, "etc/alternatives/pager").absolutePath, Files.readSymbolicLink(File(prefixDir, "bin/pager").toPath()).toString())

            // Verify all 8 keyring symlinks resolve cleanly and no extra files exist inside trusted.gpg.d
            val trustedFiles = trustedDir.listFiles()?.map { it.name }?.sorted().orEmpty()
            assertEquals(TermuxPrefixRepair.TERMUX_APT_KEYRING_FILES.sorted(), trustedFiles)
            for (k in TermuxPrefixRepair.TERMUX_APT_KEYRING_FILES) {
                assertTrue(File(trustedDir, k).isFile)
            }

            // Relative & external symlinks stayed intact
            assertEquals("bash", Files.readSymbolicLink(File(prefixDir, "bin/sh").toPath()).toString())
            assertEquals("/system/bin/sh", Files.readSymbolicLink(File(prefixDir, "bin/extsh").toPath()).toString())
            assertEquals(nvimBin.absolutePath, Files.readSymbolicLink(File(prefixDir, "etc/alternatives/vim").toPath()).toString())
            assertTrue(bashBin.isFile)

            // Restore npm cache files and verify 2nd run is a pure no-op (idempotent)
            File(prefixDir, "lib/node_modules/npm/node_modules/make-fetch-happen/lib/cache").mkdirs()
            File(prefixDir, "lib/node_modules/npm/node_modules/make-fetch-happen/lib/cache/policy.js").writeText("// ok")
            File(prefixDir, "lib/node_modules/npm/node_modules/undici/lib/web/cache").mkdirs()
            File(prefixDir, "lib/node_modules/npm/node_modules/undici/lib/web/cache/cache.js").writeText("// ok")

            val r2 = TermuxPrefixRepair.repairPrefixDirectories(
                prefixDir = prefixDir,
                homeDir = homeDir,
                packageName = "com.aura.ai",
                createBackup = true
            )
            assertEquals(0, r2.retargetedSymlinks)
            assertEquals(0, r2.rewrittenAlternativesFiles)
            assertEquals(0, r2.relinkedAlternativesLinks)
            assertEquals(0, r2.restoredKeyrings)
            assertTrue(r2.brokenPackages.isEmpty())
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `aura-prefix-sweep shell script fixes dangling symlinks alternatives DB and keyrings idempotently`() {
        val shBin = listOf("/bin/sh", "/system/bin/sh", "/data/data/ai.antigem/files/usr/bin/bash", "/data/user/0/ai.antigem/files/usr/bin/bash")
            .map(::File).firstOrNull { it.canExecute() } ?: return

        val tempRoot = Files.createTempDirectory("aura_sweep_sh_test").toFile()
        try {
            val filesDir = File(tempRoot, "data/user/0/com.aura.ai/files").apply { mkdirs() }
            val prefixDir = File(filesDir, "usr").apply { mkdirs() }
            val homeDir = File(filesDir, "home").apply { mkdirs() }
            val binDir = File(prefixDir, "bin").apply { mkdirs() }
            File(binDir, "less").writeText("less")
            val shareKeyring = File(prefixDir, "share/termux-keyring").apply { mkdirs() }
            for (k in TermuxPrefixRepair.TERMUX_APT_KEYRING_FILES) {
                File(shareKeyring, k).writeText("KEY-$k")
            }
            val trustedDir = File(prefixDir, "etc/apt/trusted.gpg.d").apply { mkdirs() }
            Files.createSymbolicLink(
                File(trustedDir, "termux-autobuilds.gpg").toPath(),
                Paths.get("/data/data/com.termux/files/usr/share/termux-keyring/termux-autobuilds.gpg")
            )
            val altDbDir = File(prefixDir, "var/lib/dpkg/alternatives").apply { mkdirs() }
            File(altDbDir, "pager").writeText(
                "auto\n/data/data/com.termux/files/usr/bin/pager\n\n/data/data/com.termux/files/usr/bin/less\n50\n\n"
            )

            val scriptFile = File(prefixDir, "libexec/aura-prefix-sweep").apply {
                parentFile?.mkdirs()
                writeText(
                    TermuxPrefixRepair.buildPrefixSweepScriptText(
                        prefixPath = prefixDir.absolutePath,
                        homePath = homeDir.absolutePath,
                        packageName = "com.aura.ai"
                    )
                )
                setExecutable(true, false)
            }

            // Syntax check
            val syntaxProc = ProcessBuilder(shBin.absolutePath, "-n", scriptFile.absolutePath).redirectErrorStream(true).start()
            val syntaxOut = syntaxProc.inputStream.bufferedReader().readText()
            assertEquals("Syntax failed: $syntaxOut", 0, syntaxProc.waitFor())

            // Seed half-configured maintainer scripts + non-script .list + $PREFIX/bin script before --pre sweep
            val infoDir = File(prefixDir, "var/lib/dpkg/info").apply { mkdirs() }
            val termuxExecPostinst = File(infoDir, "termux-exec.postinst").apply {
                writeText("#!/data/data/com.termux/files/usr/bin/nonexistent-sh\n/data/data/com.termux/files/usr/bin/termux-exec-ld-preload-lib setup -v\n")
                setExecutable(false, false)
            }
            val listFile = File(infoDir, "termux-exec.list").apply {
                writeText("/data/data/com.termux/files/usr/bin/termux-exec-ld-preload-lib\n")
            }
            val binHelper = File(binDir, "termux-exec-ld-preload-lib").apply {
                writeText("#!/data/data/com.termux/files/usr/bin/sh\n: \"\${TERMUX__PREFIX:=/data/data/com.termux/files/usr}\"\n")
                setExecutable(false, false)
            }

            // Execute sweep --pre and --post
            val run1 = ProcessBuilder(shBin.absolutePath, scriptFile.absolutePath, "--pre").redirectErrorStream(true).start()
            val out1 = run1.inputStream.bufferedReader().readText()
            assertEquals("Sweep --pre failed: $out1", 0, run1.waitFor())

            assertFalse(File(altDbDir, "pager").readText().contains("/data/data/com.termux"))
            assertEquals(
                File(prefixDir, "bin/less").absolutePath,
                Files.readSymbolicLink(File(prefixDir, "etc/alternatives/pager").toPath()).toString()
            )
            assertEquals(
                File(prefixDir, "etc/alternatives/pager").absolutePath,
                Files.readSymbolicLink(File(prefixDir, "bin/pager").toPath()).toString()
            )
            for (k in TermuxPrefixRepair.TERMUX_APT_KEYRING_FILES) {
                assertTrue("Expected keyring $k valid", File(trustedDir, k).isFile)
            }
            val updatedPostinst = termuxExecPostinst.readText()
            assertFalse(updatedPostinst.contains("/data/data/com.termux"))
            assertTrue(updatedPostinst.startsWith("#!/system/bin/sh\n"))
            assertTrue(termuxExecPostinst.canExecute())
            assertTrue(updatedPostinst.contains("${prefixDir.absolutePath}/bin/termux-exec-ld-preload-lib"))
            assertEquals("/data/data/com.termux/files/usr/bin/termux-exec-ld-preload-lib\n", listFile.readText())
            assertFalse(binHelper.readText().contains("/data/data/com.termux"))
            assertTrue(binHelper.readText().contains(prefixDir.absolutePath))
            val hookLog = File(prefixDir, "var/log/aura-prefix-hook.log")
            assertTrue(hookLog.isFile)
            assertTrue(hookLog.readText().contains("--pre"))

            // Idempotent 2nd run (--post)
            val run2 = ProcessBuilder(shBin.absolutePath, scriptFile.absolutePath, "--post").redirectErrorStream(true).start()
            val out2 = run2.inputStream.bufferedReader().readText()
            assertEquals("Second sweep --post failed: $out2", 0, run2.waitFor())
            assertTrue(hookLog.readText().contains("--post"))
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `repairMaintainerScripts repairBinScriptsAndTermuxExec and parsePendingDpkgPackages work and stay idempotent`() {
        val tempRoot = Files.createTempDirectory("aura_maint_repair_test").toFile()
        try {
            val filesDir = File(tempRoot, "data/user/0/com.aura.ai/files").apply { mkdirs() }
            val prefixDir = File(filesDir, "usr").apply { mkdirs() }
            val homeDir = File(filesDir, "home").apply { mkdirs() }
            val binDir = File(prefixDir, "bin").apply { mkdirs() }
            val infoDir = File(prefixDir, "var/lib/dpkg/info").apply { mkdirs() }

            val shBin = File(binDir, "sh").apply {
                writeText("#!/system/bin/sh\nexit 0\n")
                setExecutable(true, false)
            }

            val postinst = File(infoDir, "termux-exec.postinst").apply {
                writeText("#!/data/data/com.termux/files/usr/bin/sh\n${'$'}{TERMUX__PREFIX}/bin/termux-exec-ld-preload-lib setup -v\n")
                setExecutable(false, false)
            }
            val missingInterp = File(infoDir, "lua51.postinst").apply {
                writeText("#!/data/user/0/com.termux/files/usr/bin/missing-bin\nexport HOME=/data/data/com.termux/files/home\n")
                setExecutable(false, false)
            }
            val listFile = File(infoDir, "coreutils.list").apply {
                writeText("/data/data/com.termux/files/usr/bin/ls\n")
            }
            val binScript = File(binDir, "termux-exec-ld-preload-lib").apply {
                writeText("#!/data/data/com.termux/files/usr/bin/sh\n: \"\${TERMUX__PREFIX:=/data/data/com.termux/files/usr}\"\n")
            }
            val statusFile = File(prefixDir, "var/lib/dpkg/status").apply {
                parentFile?.mkdirs()
                writeText(
                    """
                    Package: bash
                    Status: install ok installed
                    Conffiles:
                     /data/data/ai.antigem/files/usr/etc/bash.bashrc deadbeef1234

                    Package: termux-exec
                    Status: install ok half-configured

                    Package: ripgrep
                    Status: install ok unpacked
                    """.trimIndent() + "\n"
                )
            }
            val diversFile = File(prefixDir, "var/lib/dpkg/diversions").apply {
                writeText("/data/user/10/ai.antigem/files/usr/bin/dpkg\n/data/user/10/ai.antigem/files/usr/bin/dpkg.distrib\n:\n")
            }

            assertEquals(listOf("termux-exec", "ripgrep"), TermuxPrefixRepair.parsePendingDpkgPackages(statusFile))

            val report = TermuxPrefixRepair.repairPrefixDirectories(
                prefixDir = prefixDir,
                homeDir = homeDir,
                packageName = "com.aura.ai",
                createBackup = true
            )
            assertEquals(2, report.rewrittenMaintainerScripts)
            assertEquals(1, report.rewrittenBinScripts)
            assertEquals(3, report.rewrittenDpkgDbFiles)
            assertNotNull(report.backupDir)
            assertTrue(File(report.backupDir!!, "dpkg-info-scripts/termux-exec.postinst").isFile)
            assertTrue(File(report.backupDir!!, "diversions").isFile)

            assertTrue(postinst.readText().startsWith("#!${shBin.absolutePath}\n"))
            assertTrue(postinst.canExecute())
            assertTrue(missingInterp.readText().startsWith("#!${shBin.absolutePath}\n"))
            assertTrue(missingInterp.readText().contains("HOME=${homeDir.absolutePath}"))
            assertEquals("${prefixDir.absolutePath}/bin/ls\n", listFile.readText())
            assertEquals("${prefixDir.absolutePath}/bin/dpkg\n${prefixDir.absolutePath}/bin/dpkg.distrib\n:\n", diversFile.readText())
            assertTrue(statusFile.readText().contains(" ${prefixDir.absolutePath}/etc/bash.bashrc deadbeef1234"))
            assertTrue(binScript.readText().contains(": \"\${TERMUX__PREFIX:=${prefixDir.absolutePath}}\""))

            // Fallback to /system/bin/sh when prefix sh isn't executable
            val fallback = TermuxPrefixRepair.rewriteScriptContent(
                raw = "#!/data/data/com.termux/files/usr/bin/missing-only -e\necho /data/data/com.termux/files/usr\n",
                prefixDir = File(tempRoot, "no-such-prefix"),
                homeDir = homeDir,
                packageName = "com.aura.ai",
                validateShebangExecutable = true
            )
            assertTrue(fallback.startsWith("#!/system/bin/sh -e\n"))

            // Second run must be an exact no-op
            val report2 = TermuxPrefixRepair.repairPrefixDirectories(
                prefixDir = prefixDir,
                homeDir = homeDir,
                packageName = "com.aura.ai",
                createBackup = false
            )
            assertEquals(0, report2.rewrittenMaintainerScripts)
            assertEquals(0, report2.rewrittenBinScripts)
            assertEquals(0, report2.rewrittenDpkgDbFiles)
            assertFalse(report2.madeLocalChanges)
        } finally {
            tempRoot.deleteRecursively()
        }
    }
}
