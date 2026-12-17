package com.example.gemini.data.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate

class TlsAndPackageInstallerTest {

    private fun resolveBundledCertFile(): File {
        val candidates = listOf(
            File("src/main/assets/tls/cert.pem"),
            File("app/src/main/assets/tls/cert.pem")
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Bundled CA certificate asset not found in ${candidates.map { it.absolutePath }}")
    }

    @Test
    fun `bundled CA asset exists and contains valid X509 certificates`() {
        val certFile = resolveBundledCertFile()
        assertTrue("Bundled cert.pem should pass bundle validation", LocalEnvironmentManager.isValidCaBundle(certFile))

        val cf = CertificateFactory.getInstance("X.509")
        val certs = certFile.inputStream().use { cf.generateCertificates(it) }
        assertTrue("Expected at least 100 root CAs, found ${certs.size}", certs.size >= 100)
        assertTrue(certs.all { it is X509Certificate })
    }

    @Test
    fun `provisionCaCertificates restores missing empty or corrupt cert bundles`() {
        val tempRoot = Files.createTempDirectory("aura_ca_test").toFile()
        try {
            val prefixDir = File(tempRoot, "data/data/com.aura.ai/files/usr").apply { mkdirs() }
            val assetBytes = resolveBundledCertFile().readBytes()

            // Initial missing files
            assertTrue(
                LocalEnvironmentManager.provisionCaCertificates(prefixDir, { ByteArrayInputStream(assetBytes) })
            )
            val certPem = File(prefixDir, "etc/tls/cert.pem")
            val sslCaCrt = File(prefixDir, "etc/ssl/certs/ca-certificates.crt")
            assertTrue(LocalEnvironmentManager.isValidCaBundle(certPem))
            assertTrue(LocalEnvironmentManager.isValidCaBundle(sslCaCrt))
            assertEquals(assetBytes.size.toLong(), certPem.length())
            assertEquals(assetBytes.size.toLong(), sslCaCrt.length())

            // Corrupt / truncate both files and verify self-heal
            certPem.writeText("broken")
            sslCaCrt.writeText("")
            assertFalse(LocalEnvironmentManager.isValidCaBundle(certPem))

            assertTrue(
                LocalEnvironmentManager.provisionCaCertificates(prefixDir, { ByteArrayInputStream(assetBytes) })
            )
            assertTrue(LocalEnvironmentManager.isValidCaBundle(certPem))
            assertTrue(LocalEnvironmentManager.isValidCaBundle(sslCaCrt))
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `buildTlsEnvironmentMap exports all 5 CA vars using actual runtime prefix`() {
        val tempRoot = Files.createTempDirectory("aura_env_test").toFile()
        try {
            val prefixDir = File(tempRoot, "data/user/0/com.aura.ai/files/usr").apply { mkdirs() }
            val assetBytes = resolveBundledCertFile().readBytes()
            LocalEnvironmentManager.provisionCaCertificates(prefixDir, { ByteArrayInputStream(assetBytes) })

            val sslConf = File(prefixDir, "etc/tls/openssl.cnf").apply {
                parentFile?.mkdirs()
                writeText("HOME = .\n")
            }

            val env = LocalEnvironmentManager.buildTlsEnvironmentMap(prefixDir, sslConf)
            val expectedCert = File(prefixDir, "etc/tls/cert.pem").absolutePath
            val expectedDir = File(prefixDir, "etc/ssl/certs").absolutePath

            assertEquals(expectedCert, env["SSL_CERT_FILE"])
            assertEquals(expectedDir, env["SSL_CERT_DIR"])
            assertEquals(expectedCert, env["CURL_CA_BUNDLE"])
            assertEquals(expectedCert, env["GIT_SSL_CAINFO"])
            assertEquals(expectedCert, env["REQUESTS_CA_BUNDLE"])
            assertEquals(sslConf.absolutePath, env["OPENSSL_CONF"])
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `writeTermuxAptConfigs creates 99-aura-tls conf rewrites ai antigem scripts and fixes sources`() {
        val tempRoot = Files.createTempDirectory("aura_apt_test").toFile()
        try {
            val appBase = File(tempRoot, "data/user/0/com.termux").apply { mkdirs() }
            val filesDir = File(appBase, "files").apply { mkdirs() }
            val prefixDir = File(filesDir, "usr").apply { mkdirs() }
            val etcDir = File(prefixDir, "etc").apply { mkdirs() }
            val homeDir = File(filesDir, "home").apply { mkdirs() }

            // Seed simulated ai.antigem bootstrap scripts & stale hook
            val binDir = File(prefixDir, "bin").apply { mkdirs() }
            File(binDir, "pkg").writeText(
                """
                #!/data/data/ai.antigem/files/usr/bin/bash
                MIRROR_BASE_DIR="/data/data/ai.antigem/files/usr/etc/termux/mirrors"
                cache_dir="/data/data/ai.antigem/cache/apt/archives"
                --user-agent "Termux (ai.antigem; install-prefix:/data/data/ai.antigem/files/usr)"
                """.trimIndent()
            )
            File(binDir, "dpkg").writeText(
                """
                #!/data/data/ai.antigem/files/usr/bin/sh
                REAL='/data/data/ai.antigem/files/usr/bin/dpkg.distrib'
                """.trimIndent()
            )
            val relocateDir = File(prefixDir, "libexec/antigem").apply { mkdirs() }
            File(relocateDir, "relocate-debs").writeText(
                """
                #!/data/data/ai.antigem/files/usr/bin/sh
                OLD='com.termux'
                NEW='ai.antigem'
                """.trimIndent()
            )
            val aptConfD = File(etcDir, "apt/apt.conf.d").apply { mkdirs() }
            File(aptConfD, "99antigem-relocate").writeText(
                "DPkg::Pre-Install-Pkgs { \"/data/data/ai.antigem/files/usr/libexec/antigem/relocate-debs --apt\"; };\n"
            )

            LocalEnvironmentManager.writeTermuxAptConfigs(
                prefixDir = prefixDir,
                etcDir = etcDir,
                homeDir = homeDir,
                packageName = "com.termux",
                cacheBaseDir = appBase
            )

            val tlsConf = File(aptConfD, "99-aura-tls.conf").readText()
            val expectedPrefix = prefixDir.absolutePath.trimEnd('/')
            assertTrue(tlsConf.contains("Acquire::https::CaInfo \"$expectedPrefix/etc/tls/cert.pem\";"))
            assertTrue(tlsConf.contains("Acquire::https::Verify-Peer \"true\";"))
            assertTrue(tlsConf.contains("Acquire::https::Verify-Host \"true\";"))
            assertTrue(tlsConf.contains("Acquire::Retries \"3\";"))
            assertFalse(tlsConf.contains("/data/data/com.termux") || tlsConf.contains("/data/data/ai.antigem"))

            val auraAptConf = File(etcDir, "apt/aura-apt.conf").readText()
            assertTrue(auraAptConf.contains("Acquire::https::CaInfo \"$expectedPrefix/etc/tls/cert.pem\";"))
            assertTrue(auraAptConf.contains("Dir::Etc::parts \"$expectedPrefix/etc/apt/apt.conf.d/\";"))

            val updatedPkg = File(binDir, "pkg").readText()
            assertFalse(updatedPkg.contains("ai.antigem"))
            assertTrue(updatedPkg.contains(expectedPrefix))
            assertTrue(updatedPkg.contains("${appBase.absolutePath}/cache/apt/archives"))

            val updatedDpkg = File(binDir, "dpkg").readText()
            assertFalse(updatedDpkg.contains("ai.antigem"))
            assertTrue(updatedDpkg.contains("REAL='$expectedPrefix/bin/dpkg.distrib'"))

            val updatedRelocate = File(relocateDir, "relocate-debs").readText()
            assertTrue(updatedRelocate.contains("NEW='com.termux'"))
            assertTrue(updatedRelocate.contains("[ \"\$OLD\" = \"\$NEW\" ] && exit 0"))

            val updatedHook = File(aptConfD, "99antigem-relocate").readText()
            assertFalse(updatedHook.contains("DPkg::Pre-Install-Pkgs"))

            val postInvokeConf = File(aptConfD, "99-aura-post-invoke.conf").readText()
            assertTrue(postInvokeConf.contains("DPkg::Lock::Timeout"))
            assertTrue(postInvokeConf.contains("DPkg::Pre-Invoke"))
            assertTrue(postInvokeConf.contains("--pre || true"))
            assertTrue(postInvokeConf.contains("DPkg::Post-Invoke"))
            assertTrue(postInvokeConf.contains("--post || true"))
            assertTrue(postInvokeConf.contains("$expectedPrefix/libexec/aura-prefix-sweep"))
            val sweepScript = File(prefixDir, "libexec/aura-prefix-sweep")
            assertTrue(sweepScript.isFile)
            assertTrue(sweepScript.readText().contains("trusted.gpg.d"))
            assertTrue(sweepScript.readText().contains("var/lib/dpkg/info"))

            val sourcesList = File(etcDir, "apt/sources.list").readText()
            assertTrue(sourcesList.contains("deb https://"))
            assertTrue(sourcesList.contains("stable main"))
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `buildAptInstallScript includes noninteractive dpkg recovery explicit CaInfo fallback and package`() {
        val prefix = "/data/user/0/com.aura.ai/files/usr"
        val adbScript = LocalEnvironmentManager.buildAptInstallScript(prefix, "android-tools", isTermuxEnv = true, verifyCommand = "adb version")
        val ghScript = LocalEnvironmentManager.buildAptInstallScript(prefix, "gh", isTermuxEnv = true, verifyCommand = "gh --version")

        for ((pkg, script) in listOf("android-tools" to adbScript, "gh" to ghScript)) {
            assertTrue(script.contains("export DEBIAN_FRONTEND=noninteractive"))
            assertTrue(script.contains("export TERMUX__PREFIX='$prefix'"))
            assertTrue(script.contains("export TERMUX__ROOTFS='/data/user/0/com.aura.ai/files'"))
            assertTrue(script.contains("export SSL_CERT_FILE='$prefix/etc/tls/cert.pem'"))
            assertTrue(script.contains("export CURL_CA_BUNDLE='$prefix/etc/tls/cert.pem'"))
            assertTrue(script.contains("export GIT_SSL_CAINFO='$prefix/etc/tls/cert.pem'"))
            assertTrue(script.contains("export REQUESTS_CA_BUNDLE='$prefix/etc/tls/cert.pem'"))
            assertTrue(script.contains("restore_aura_keyring"))
            assertTrue(script.contains("has_gpg_error"))
            assertTrue(script.contains("NO_PUBKEY"))
            assertTrue(script.contains("--pre >/dev/null 2>&1 || true"))
            assertTrue(script.contains("dpkg --configure --pending || dpkg --configure -a || true"))
            assertTrue(script.contains("Acquire::https::CaInfo="))
            assertTrue(script.contains("Acquire::https::Verify-Peer=false"))
            assertTrue(script.contains("install -y --reinstall"))
            assertTrue(script.contains("ca-certificates"))
            assertTrue(script.contains("apt-get \$TLS_OPTS install -y \$KEEP_CONFS ca-certificates $pkg"))
            assertFalse("Avoid bash-only PIPESTATUS", script.contains("PIPESTATUS"))
        }

        // Verify POSIX sh & bash syntax cleanly when available in test host (both raw and executeCommand subshell wrap)
        val shells = listOfNotNull(
            File("/system/bin/sh").takeIf { it.canExecute() },
            File("/bin/sh").takeIf { it.canExecute() },
            File("/data/data/ai.antigem/files/usr/bin/bash").takeIf { it.canExecute() },
            File("/data/user/0/ai.antigem/files/usr/bin/bash").takeIf { it.canExecute() }
        ).distinctBy { it.canonicalPath }
        for (shBin in shells) {
            for (wrapped in listOf(ghScript, "( $ghScript ) < /dev/null", adbScript, "( $adbScript ) < /dev/null")) {
                val proc = ProcessBuilder(shBin.absolutePath, "-n")
                    .redirectErrorStream(true)
                    .start()
                proc.outputStream.use { it.write(wrapped.toByteArray()) }
                val out = proc.inputStream.bufferedReader().readText()
                assertEquals("Shell syntax check (${shBin.name}) failed: $out", 0, proc.waitFor())
            }
        }
    }

    @Test
    fun `writeTermuxAptConfigs installs managed dpkg wrapper diverts ELF dpkg and relocates apt cached debs`() {
        val tempRoot = Files.createTempDirectory("aura_dpkg_wrapper_test").toFile()
        try {
            val appBase = File(tempRoot, "data/user/10/com.example.aura").apply { mkdirs() }
            val filesDir = File(appBase, "files").apply { mkdirs() }
            val prefixDir = File(filesDir, "usr").apply { mkdirs() }
            val etcDir = File(prefixDir, "etc").apply { mkdirs() }
            val homeDir = File(filesDir, "home").apply { mkdirs() }
            val binDir = File(prefixDir, "bin").apply { mkdirs() }

            // Seed ELF dpkg binary (as in upstream Termux bootstrap) without dpkg.distrib yet
            val elfDpkgBytes = "\u007fELF\u0002\u0001\u0001ORIG_DPKG".toByteArray()
            File(binDir, "dpkg").writeBytes(elfDpkgBytes)

            LocalEnvironmentManager.writeTermuxAptConfigs(
                prefixDir = prefixDir,
                etcDir = etcDir,
                homeDir = homeDir,
                packageName = "com.example.aura",
                cacheBaseDir = appBase
            )

            val distribFile = File(binDir, "dpkg.distrib")
            assertTrue("Expected ELF dpkg moved to dpkg.distrib", distribFile.isFile)
            assertEquals(elfDpkgBytes.decodeToString(), distribFile.readBytes().decodeToString())

            val diversText = File(prefixDir, "var/lib/dpkg/diversions").readText()
            assertTrue(diversText.contains("${prefixDir.absolutePath}/bin/dpkg\n${prefixDir.absolutePath}/bin/dpkg.distrib\n:\n"))

            val wrapperFile = File(binDir, "dpkg")
            val wrapperText = wrapperFile.readText()
            assertTrue(wrapperText.contains("aura-dpkg-wrapper"))
            assertTrue(wrapperText.contains("relocate-debs"))
            assertFalse("Wrapper must NOT skip apt cache archives", wrapperText.contains("*/cache/apt/archives/*) return 1"))
            assertTrue(File(prefixDir, "libexec/aura-dpkg-wrapper").isFile)

            val shBin = listOfNotNull(
                File("/system/bin/sh").takeIf { it.canExecute() },
                File("/bin/sh").takeIf { it.canExecute() },
                File("/data/data/ai.antigem/files/usr/bin/bash").takeIf { it.canExecute() },
                File("/data/user/0/ai.antigem/files/usr/bin/bash").takeIf { it.canExecute() }
            ).firstOrNull() ?: return

            // Syntax check wrapper
            val syntax = ProcessBuilder(shBin.absolutePath, "-n", wrapperFile.absolutePath).redirectErrorStream(true).start()
            val synOut = syntax.inputStream.bufferedReader().readText()
            assertEquals("dpkg wrapper syntax error: $synOut", 0, syntax.waitFor())

            // Execution check: with DPKG_FRONTEND_LOCKED=1 and deb inside var/cache/apt/archives/,
            // wrapper must call agy_ide_bridge relocate-debs and pass relocated temp path to dpkg.distrib
            val realArgsLog = File(tempRoot, "real_args.log")
            distribFile.writeText(
                """#!${shBin.absolutePath}
printf '%s\n' "$@" > '${realArgsLog.absolutePath}'
exit 0
"""
            )
            distribFile.setExecutable(true, false)

            val bridgeFile = File(binDir, "agy_ide_bridge")
            val bridgeCallsLog = File(tempRoot, "bridge_calls.log")
            bridgeFile.writeText(
                """#!${shBin.absolutePath}
printf '%s\n' "$*" >> '${bridgeCallsLog.absolutePath}'
out_dir=""
prev=""
last=""
for a in "$@"; do
  if [ "${'$'}prev" = "--out-dir" ]; then out_dir="${'$'}a"; fi
  prev="${'$'}a"
  last="${'$'}a"
done
reloc="${'$'}out_dir/reloc_${'$'}{last##*/}"
cp "${'$'}last" "${'$'}reloc"
printf '%s\t%s\n' "${'$'}last" "${'$'}reloc"
exit 0
"""
            )
            bridgeFile.setExecutable(true, false)

            val archivesDir = File(prefixDir, "var/cache/apt/archives").apply { mkdirs() }
            val cachedDeb = File(archivesDir, "ca-certificates_1_all.deb").apply { writeText("CACHED_RAW_DEB") }

            val run = ProcessBuilder(
                shBin.absolutePath, wrapperFile.absolutePath,
                "--unpack", cachedDeb.absolutePath
            ).apply {
                environment()["DPKG_FRONTEND_LOCKED"] = "1"
                environment()["TMPDIR"] = File(prefixDir, "tmp").apply { mkdirs() }.absolutePath
                redirectErrorStream(true)
            }.start()
            val runOut = run.inputStream.bufferedReader().readText()
            assertEquals("dpkg wrapper execution failed: $runOut", 0, run.waitFor())

            val bridgeLogText = bridgeCallsLog.readText()
            assertTrue("Expected relocate-debs --prefix ${prefixDir.absolutePath}", bridgeLogText.contains("relocate-debs --prefix ${prefixDir.absolutePath}"))
            val realArgs = realArgsLog.readText().lines().filter { it.isNotBlank() }
            assertEquals("--unpack", realArgs[0])
            assertTrue("dpkg.distrib must receive relocated copy, got ${realArgs[1]}", realArgs[1] != cachedDeb.absolutePath && realArgs[1].contains("reloc_ca-certificates_1_all.deb"))
            assertEquals("CACHED_RAW_DEB", cachedDeb.readText())
        } finally {
            tempRoot.deleteRecursively()
        }
    }
}
