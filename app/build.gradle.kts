import groovy.json.JsonSlurper
import java.util.Base64

val versionFile = rootProject.file("version.json")
val parsedVersion = if (versionFile.exists()) {
    @Suppress("UNCHECKED_CAST")
    JsonSlurper().parseText(versionFile.readText()) as Map<String, Any>
} else {
    mapOf("version_code" to 1, "version_name" to "1.0.0")
}

val appVersionCode = (parsedVersion["version_code"] as? Number)?.toInt() ?: 1
val appVersionName = (parsedVersion["version_name"] as? String) ?: "1.0.0"

val debugKeystoreFile = rootProject.file("debug.keystore")
val debugKeystoreBase64File = rootProject.file("debug.keystore.base64")
val isAiStudioContainer = debugKeystoreBase64File.exists()
if (isAiStudioContainer && !debugKeystoreFile.exists()) {
    runCatching {
        val cleanBase64 = debugKeystoreBase64File.readText().replace("\\s".toRegex(), "")
        debugKeystoreFile.writeBytes(Base64.getDecoder().decode(cleanBase64))
    }
}

// The IDE bridge (Go) reports the same version as the app: its build embeds a copy of version.json, refreshed here on
// every Gradle build so the two can never differ and nobody has to remember it.
val syncBridgeVersion by tasks.registering(Copy::class) {
    from(versionFile)
    into(rootProject.file("agy_ide_bridge/pkg/buildinfo"))
}
tasks.matching { it.name == "preBuild" }.configureEach { dependsOn(syncBridgeVersion) }

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.compose.compiler)
  alias(libs.plugins.kotlin.serialization)
  alias(libs.plugins.wire)
}

android {
    namespace = "com.example.gemini"
    compileSdk = 37
    compileSdkMinor = 1
    ndkVersion = libs.versions.androidNdk.get()
    defaultConfig {
        applicationId = "com.aura.ai"
        minSdk = 24
        targetSdk = 28
        versionCode = appVersionCode
        versionName = appVersionName
        // The local environment (glibc, proot, IDE bridge, bootstrap) is arm64 only, but armeabi-v7a is kept so 32-bit
        // ARM phones can install the app and use server mode (bridge on a PC). x86/x86_64 copies of dependency
        // libraries stay out of the APK (except inside AI Studio's x86_64 emulator container).
        if (isAiStudioContainer) {
            ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86") }
        } else {
            ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
        }
    }

    signingConfigs {
        create("release") {
            storeFile = file("release.jks")
            storePassword = "123456"
            keyAlias = "antigem"
            keyPassword = "123456"
        }
        // Cloud debug artifacts use a stable, private CI keystore when present, so an updated APK can
        // install over the previous CI build instead of receiving a different runner-generated debug key.
        if (file("aura-debug.jks").exists()) {
            create("auraDebug") {
                storeFile = file("aura-debug.jks")
                storePassword = System.getenv("AURA_DEBUG_STORE_PASSWORD") ?: ""
                keyAlias = "aura-debug"
                keyPassword = System.getenv("AURA_DEBUG_KEY_PASSWORD") ?: ""
            }
        }
        if (rootProject.file("debug.keystore").exists()) {
            create("debugConfig") {
                storeFile = rootProject.file("debug.keystore")
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }

    flavorDimensions += "mode"
    productFlavors {
        // Dedicated fork ports avoid attaching to another installed AntiGem/Termux bridge or hub.
        create("standard") {
            dimension = "mode"
            applicationId = "com.aura.ai"
            buildConfigField("int", "BRIDGE_PORT", "1244")
            buildConfigField("int", "HUB_PORT", "1245")
            buildConfigField("int", "BROWSER_MCP_PORT", "8769")
            buildConfigField("boolean", "IS_SHARED_USER_ID", "false")
        }
        create("termux") {
            dimension = "mode"
            applicationId = if (isAiStudioContainer) "com.aura.ai" else "com.termux"
            buildConfigField("int", "BRIDGE_PORT", "1244")
            buildConfigField("int", "HUB_PORT", "1245")
            buildConfigField("int", "BROWSER_MCP_PORT", "8769")
            buildConfigField("boolean", "IS_SHARED_USER_ID", "false")
        }
        create("termuxShared") {
            dimension = "mode"
            applicationId = "com.termux"
            buildConfigField("int", "BRIDGE_PORT", "1244")
            buildConfigField("int", "HUB_PORT", "1245")
            buildConfigField("int", "BROWSER_MCP_PORT", "8769")
            buildConfigField("boolean", "IS_SHARED_USER_ID", "true")
        }
    }

    buildTypes {
        debug {
            if (file("aura-debug.jks").exists()) {
                signingConfig = signingConfigs.getByName("auraDebug")
            } else if (rootProject.file("debug.keystore").exists()) {
                signingConfig = signingConfigs.getByName("debugConfig")
            }
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    base {
        archivesName.set("antiGem")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        // Backports java.nio.file / java.time APIs (e.g. StandardOpenOption) down to minSdk 24
        isCoreLibraryDesugaringEnabled = true
    }
    lint {
        checkReleaseBuilds = false
        abortOnError = false
        disable += "ExpiredTargetSdkVersion"
    }

    buildFeatures {
      compose = true
      aidl = false
      buildConfig = true
      shaders = false
    }

    androidResources {
        noCompress += listOf("gz", "tgz", "tar.gz", "tar", "xz")
    }

    packaging {
      resources {
        excludes += "/META-INF/{AL2.0,LGPL2.1}"
        excludes += "*.xsd"
        excludes += "**/*.xsd"
        excludes += "META-INF/INDEX.LIST"
        excludes += "META-INF/io.netty.versions.properties"
        excludes += "META-INF/DEPENDENCIES"
        excludes += "META-INF/LICENSE*"
        excludes += "META-INF/NOTICE*"
        // jcodings (pulled in by the editor's TextMate highlighting through joni) ships character-set converters
        // (Big5, EUC-JP, GBK…, 1.1 MB) that regex matching never uses; its Unicode tables (tables/CR_*) stay
        excludes += "tables/Transcoder_*"
      }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

kotlin {
    jvmToolchain(21)
}

dependencies {
  val composeBom = platform(libs.androidx.compose.bom)
  implementation(composeBom)
  androidTestImplementation(composeBom)

  // Core Android dependencies
  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.core.splashscreen)
  implementation(libs.androidx.lifecycle.runtime.ktx)
  implementation(libs.androidx.activity.compose)
  implementation("androidx.swiperefreshlayout:swiperefreshlayout:1.1.0")
  implementation("androidx.work:work-runtime-ktx:2.10.0")
  // Home-screen widgets (chats, quick actions, one chat, scripts)
  implementation("androidx.glance:glance-appwidget:1.2.0")
  implementation("androidx.glance:glance-material3:1.2.0")

  // Arch Components
  implementation(libs.androidx.lifecycle.runtime.compose)
  implementation(libs.androidx.lifecycle.viewmodel.compose)

  // Compose
  implementation(libs.androidx.compose.ui)
  implementation(libs.androidx.compose.ui.tooling.preview)
  implementation(libs.androidx.compose.material3)
  implementation(libs.androidx.compose.material.icons.extended)
  // Tooling
  debugImplementation(libs.androidx.compose.ui.tooling)
  // Instrumented tests
  androidTestImplementation(libs.androidx.compose.ui.test.junit4)
  debugImplementation(libs.androidx.compose.ui.test.manifest)

  // Networking and Serialization
  implementation(libs.okhttp)
  implementation(libs.okhttp.sse)
  implementation(libs.androidx.webkit)
  implementation(libs.kotlinx.serialization.json)
  implementation(libs.androidx.datastore.preferences)
  implementation("com.telemetrydeck:kotlin-sdk:6.0.1")

  // Image Loading (Coil for Markdown Images and IDE Asset Viewer)
  implementation("io.coil-kt:coil-compose:2.7.0")
  implementation("io.coil-kt:coil-svg:2.7.0")

  // Shizuku (Settings → ADB Connect → Shizuku): shell-user commands without adb pairing
  implementation("dev.rikka.shizuku:api:13.1.5")
  implementation("dev.rikka.shizuku:provider:13.1.5")

  // Native Android JLaTeXMath / LaTeX Renderer (Pure Android Canvas, Zero WebViews)
  implementation("io.noties.markwon:ext-latex:4.6.2")
  implementation("ru.noties:jlatexmath-android:0.2.0")

  // Pure Java/Kotlin SSH Client (Persistent Termux SSH connection pool)
  implementation("com.github.mwiede:jsch:0.2.20")

  // HTML Parser & Web Content Scraper (Free Web Search & Webpage Reader)
  implementation("org.jsoup:jsoup:1.18.3")

  // Sora Editor (Industry standard Android Code Editor)
  implementation("io.github.Rosemoe.sora-editor:editor:0.23.6")
  implementation("io.github.Rosemoe.sora-editor:language-textmate:0.23.6")
  implementation("io.github.Rosemoe.sora-editor:language-java:0.23.6")

  // Archive and Compression Utilities (Supports tar, xz, ar, deb extraction)
  implementation("org.apache.commons:commons-compress:1.26.1")
  implementation("org.tukaani:xz:1.9")
  coreLibraryDesugaring("com.android.tools:desugar_jdk_libs_nio:2.1.5")

  // Termux Terminal Emulator with 16 KB-aligned Native PTY Support
  implementation(project(":termux-terminal-emulator"))
  implementation("com.google.guava:listenablefuture:1.0")

  // Local tests: jUnit, coroutines, Android runner
  testImplementation(libs.junit)
  testImplementation(libs.kotlinx.coroutines.test)

  // Instrumented tests: jUnit rules and runners
  androidTestImplementation(libs.androidx.test.core)
  androidTestImplementation(libs.androidx.test.ext.junit)
  androidTestImplementation(libs.androidx.test.runner)
  androidTestImplementation(libs.androidx.test.espresso.core)

  // Wire Protobuf & gRPC runtime
  implementation(libs.wire.runtime)
  implementation(libs.wire.grpc.client)

  // Offline Vosk speech & 128-d x-vector speaker verification (Part 7 parity)
  implementation("net.java.dev.jna:jna:5.13.0@aar")
  implementation("com.alphacephei:vosk-android:0.3.75@aar")

  // On-device OCR text recognition (Jiwa label-pointing fallback when the
  // Accessibility tree has no match). Bundled model — works fully offline.
  implementation("com.google.mlkit:text-recognition:16.0.1")

  // Navigation
  implementation(libs.androidx.navigation3.ui)
  implementation(libs.androidx.navigation3.runtime)
  implementation(libs.androidx.lifecycle.viewmodel.navigation3)
}

configurations.all {
  resolutionStrategy {
    force("com.squareup.okhttp3:okhttp:4.12.0")
    force("com.squareup.okhttp3:okhttp-android:4.12.0")
  }
}

wire {
  sourcePath {
    srcDir("src/main/proto")
  }
  kotlin {
    rpcRole = "client"
    rpcCallStyle = "suspending"
  }
}

// The bridge is built into build/ and shipped xz-compressed (13 MB -> 3.8 MB in the APK); the app unpacks it into the
// terminal's bin/ (LocalServerManager). Preset 6 compresses as well as -9e here, with an 8 MB dictionary, so unpacking
// needs little memory.
val hasGoCompiler = (System.getenv("PATH") ?: "")
  .split(File.pathSeparator)
  .any { dir -> dir.isNotBlank() && File(dir, "go").canExecute() }

val agyIdeBridgeRaw = layout.buildDirectory.file("intermediates/agyIdeBridge/agy_ide_bridge")
val buildAgyIdeBridge = tasks.register<Exec>("buildAgyIdeBridge") {
  dependsOn(syncBridgeVersion) // the bridge embeds the app's version
  enabled = hasGoCompiler
  val bridgeSourceDir = layout.projectDirectory.dir("../agy_ide_bridge")
  val rawFile = agyIdeBridgeRaw.get().asFile

  doFirst {
    rawFile.parentFile.mkdirs()
  }

  workingDir = bridgeSourceDir.asFile
  environment("GOOS", "android")
  environment("GOARCH", "arm64")
  environment("CGO_ENABLED", "0")
  commandLine("go", "build", "-ldflags=-s -w -checklinkname=0", "-o", rawFile.absolutePath, "main.go")
}

val compressAgyIdeBridge = tasks.register<Exec>("compressAgyIdeBridge") {
  dependsOn(buildAgyIdeBridge)
  enabled = hasGoCompiler
  val binDir = layout.projectDirectory.dir("src/main/assets/bin").asFile
  val rawFile = agyIdeBridgeRaw.get().asFile

  doFirst {
    binDir.mkdirs()
    // an uncompressed copy left by older builds would be packaged too
    File(binDir, "agy_ide_bridge").delete()
  }

  commandLine("sh", "-c", "xz -6 -T1 -c \"$1\" > \"$2\"", "sh", rawFile.absolutePath, File(binDir, "agy_ide_bridge.xz").absolutePath)
}

val copyScriptsToAssets = tasks.register<Copy>("copyScriptsToAssets") {
  from(layout.projectDirectory.file("../scripts/backup_bootstrap.sh")) {
    rename { "backup_bootstrap" }
  }
  from(layout.projectDirectory.file("../scripts/backup_chats.sh")) {
    rename { "backup_chats" }
  }
  from(layout.projectDirectory.file("../scripts/restore_chats.sh")) {
    rename { "restore_chats" }
  }
  from(layout.projectDirectory.file("../scripts/backup_projects.sh")) {
    rename { "backup_projects" }
  }
  from(layout.projectDirectory.file("../scripts/restore_projects.sh")) {
    rename { "restore_projects" }
  }
  from(layout.projectDirectory.file("../scripts/backup_proot_ubuntu.sh")) {
    rename { "backup_proot_ubuntu" }
  }
  from(layout.projectDirectory.file("../scripts/git_clone.sh")) {
    rename { "git_clone" }
  }
  into(layout.projectDirectory.dir("src/main/assets/bin"))
}

tasks.named("preBuild") {
  dependsOn(compressAgyIdeBridge, copyScriptsToAssets)
}




// Bundle built-in extensions. The app-owned runtime lives in src/main/assets/browser-runtime.
val bundleBrowserExtensions by tasks.registering(Sync::class) {
    from(rootProject.file("extensions")) {
        exclude("**/test/**", "**/node_modules/**", "**/.storage/**", "**/.antigem-state/**")
    }
    into(layout.buildDirectory.dir("generated/browserExtensionAssets/browser-extensions"))
}
android.sourceSets.getByName("main").assets.srcDir(layout.buildDirectory.dir("generated/browserExtensionAssets").get().asFile)
tasks.named("preBuild").configure { dependsOn(bundleBrowserExtensions) }

// Documentation is served by the developer MCP; models do not need the app source tree.
val bundleExtensionDocs by tasks.registering(Sync::class) {
    from(rootProject.file("extension_docs"))
    into(layout.buildDirectory.dir("generated/extensionDocAssets/extension-docs"))
}
android.sourceSets.getByName("main").assets.srcDir(layout.buildDirectory.dir("generated/extensionDocAssets").get().asFile)
android.sourceSets.getByName("main").jniLibs.srcDir(layout.buildDirectory.dir("generated/tinyasrJniLibs").get().asFile)
tasks.named("preBuild").configure { dependsOn(bundleExtensionDocs) }

// Changelog: the app's "What's new" page is built from the git history of version.json, one entry per version_code
// (the newest commit of each wins, dated by that commit). The version.json being built is used for its own version, so
// an uncommitted bump shows up too. Needs the full history: CI checks out with fetch-depth 0. Without git (or with a
// shallow clone) only the current version is listed.
abstract class GenerateChangelogTask : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val versionJson: RegularFileProperty

    @get:Internal
    abstract val repoDir: DirectoryProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    init {
        // the history changes with every commit, which no file input captures; the output is rewritten only if it changed
        outputs.upToDateWhen { false }
    }

    private fun git(vararg args: String): String? = try {
        val process = ProcessBuilder(listOf("git", "-C", repoDir.get().asFile.absolutePath) + args)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
        val out = process.inputStream.bufferedReader().readText()
        if (process.waitFor() == 0) out else null
    } catch (_: Exception) {
        null
    }

    private fun changesOf(raw: Any?): List<String> = when (raw) {
        is List<*> -> raw.map { it.toString() }
        is String -> raw.split('\n')
        else -> emptyList()
    }.map { it.trim().trimStart('•', '-', '*', ' ').trim() }.filter { it.isNotEmpty() }

    @Suppress("UNCHECKED_CAST")
    private fun parse(text: String): Map<String, Any?>? = try {
        groovy.json.JsonSlurper().parseText(text) as? Map<String, Any?>
    } catch (_: Exception) {
        null
    }

    private fun kotlinString(s: String) = "\"" + s
        .replace("\\", "\\\\").replace("\"", "\\\"").replace("$", "\\$")
        .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t") + "\""

    @TaskAction
    fun generate() {
        data class Entry(val code: Int, val name: String, val date: String?, val changes: List<String>)
        val byCode = LinkedHashMap<Int, Entry>()

        // newest first: the first commit seen for a version_code is its latest edit
        val log = git("log", "--format=%H %cI", "--", "version.json")
        if (log == null) logger.warn("Changelog: git history unavailable, listing only the current version")
        else if (git("rev-parse", "--is-shallow-repository")?.trim() == "true") logger.warn("Changelog: shallow clone, older versions may be missing")
        log.orEmpty().lineSequence().filter { it.isNotBlank() }.forEach { line ->
            val sha = line.substringBefore(' ')
            val date = line.substringAfter(' ').take(10)
            val json = git("show", "$sha:version.json")?.let(::parse) ?: return@forEach
            val code = (json["version_code"] as? Number)?.toInt() ?: return@forEach
            if (code in byCode) return@forEach
            byCode[code] = Entry(code, json["version_name"]?.toString() ?: "?", date, changesOf(json["changelog"]))
        }

        parse(versionJson.get().asFile.readText())?.let { json ->
            val code = (json["version_code"] as? Number)?.toInt() ?: return@let
            byCode[code] = Entry(code, json["version_name"]?.toString() ?: "?", byCode[code]?.date, changesOf(json["changelog"]))
        }

        val body = byCode.values.sortedByDescending { it.code }.joinToString(",\n") { e ->
            "        ChangelogEntry(${e.code}, ${kotlinString(e.name)}, ${e.date?.let(::kotlinString) ?: "null"}, listOf(" +
                e.changes.joinToString(", ") { kotlinString(it) } + "))"
        }
        val source = """
            |package com.example.gemini.data.changelog
            |
            |// Generated by the generateChangelog Gradle task from the git history of version.json. Do not edit.
            |internal object GeneratedChangelog {
            |    val entries: List<ChangelogEntry> = listOf(
            |$body
            |    )
            |}
            |""".trimMargin()

        val out = outputDir.get().asFile.resolve("com/example/gemini/data/changelog/GeneratedChangelog.kt")
        out.parentFile.mkdirs()
        if (!out.exists() || out.readText() != source) out.writeText(source)
    }
}

val generateChangelog = tasks.register<GenerateChangelogTask>("generateChangelog") {
    versionJson.set(versionFile)
    repoDir.set(rootProject.layout.projectDirectory)
    outputDir.set(layout.buildDirectory.dir("generated/changelog/kotlin"))
}

// Settings search index: scans searchableSetting(...) / SearchableSetting(...) calls at build time so search has zero
// runtime reflection overhead.
abstract class GenerateSettingsIndexTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    private class Row(
        val id: String,
        val section: String,
        val title: String,
        val hint: String?,
        val keywords: String,
        val page: String?,
        val jarvis: String?
    )

    private fun kotlinString(s: String) = "\"" + s
        .replace("\\", "\\\\").replace("\"", "\\\"").replace("$", "\\$")
        .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t") + "\""

    /** Splits the arguments of a call whose "(" immediately precedes [from]. */
    private fun splitArgs(t: String, from: Int): List<String>? {
        val args = ArrayList<String>()
        var depth = 0
        var i = from
        var argStart = from
        while (i < t.length) {
            val c = t[i]
            when {
                c == '"' -> {
                    i++
                    while (i < t.length && t[i] != '"') {
                        if (t[i] == '\\') i++
                        i++
                    }
                }
                c == '\'' -> {
                    i++
                    while (i < t.length && t[i] != '\'') {
                        if (t[i] == '\\') i++
                        i++
                    }
                }
                c == '/' && i + 1 < t.length && t[i + 1] == '/' -> {
                    while (i < t.length && t[i] != '\n') i++
                }
                c == '(' || c == '[' || c == '{' -> depth++
                c == ')' || c == ']' || c == '}' -> {
                    if (depth == 0) {
                        val last = t.substring(argStart, i).trim()
                        if (last.isNotEmpty()) args += last
                        return args
                    }
                    depth--
                }
                c == ',' && depth == 0 -> {
                    args += t.substring(argStart, i).trim()
                    argStart = i + 1
                }
            }
            i++
        }
        return null
    }

    @TaskAction
    fun generate() {
        val start = Regex("""(?<![\w$])(searchableSetting|SearchableSetting)\s*\(""")
        val sectionRe = Regex("""^(?:[\w.]*\.)?SettingsSection\.([A-Z][A-Z0-9_]*)$""")
        val literalRe = Regex("""^"((?:[^"\\$]|\\.)*)"$""")
        val names = listOf("section", "title", "hint", "keywords", "page", "jarvis")
        val rows = LinkedHashMap<String, Row>()
        sources.files
            .filter { it.isFile && it.name.endsWith(".kt") && it.name != "SettingsSearchApi.kt" }
            .sortedBy { it.path }
            .forEach { f ->
                val text = f.readText()
                if (!text.contains("earchableSetting")) return@forEach
                for (m in start.findAll(text)) {
                    val lineStart = text.lastIndexOf('\n', m.range.first) + 1
                    val before = text.substring(lineStart, m.range.first).trimStart()
                    if (before.startsWith("//") || before.startsWith("*") || before.startsWith("/*") ||
                        Regex("""\bfun\b""").containsMatchIn(before)
                    ) continue
                    val line = text.substring(0, m.range.first).count { it == '\n' } + 1
                    val where = "src/main/java/${f.path.substringAfter("/src/main/java/")}:$line"
                    fun fail(msg: String): Nothing = throw GradleException("Settings search index, $where: $msg")
                    val args = splitArgs(text, m.range.last + 1) ?: fail("the call never closes")
                    val values = HashMap<String, String>()
                    var pos = 0
                    for (a in args) {
                        val named = Regex("""^([a-zA-Z]+)\s*=(?!=)\s*(.+)$""", RegexOption.DOT_MATCHES_ALL).find(a)
                        if (named != null && named.groupValues[1] in names) values[named.groupValues[1]] = named.groupValues[2].trim()
                        else if (named != null && named.groupValues[1] == "content") continue
                        else if (a.startsWith("{")) continue
                        else {
                            if (pos >= names.size) fail("too many arguments")
                            values[names[pos++]] = a
                        }
                    }
                    val section = values["section"]?.let { sectionRe.find(it)?.groupValues?.get(1) }
                        ?: fail("the first argument must be SettingsSection.X (found: ${values["section"]})")
                    fun unescapeLiteral(raw: String) = raw
                        .replace("\\\"", "\"")
                        .replace("\\\\", "\\")
                        .replace("\\n", "\n")
                        .replace("\\t", "\t")
                    fun literal(name: String): String? = values[name]?.let {
                        if (it == "null") null
                        else literalRe.find(it)?.groupValues?.get(1)?.let(::unescapeLiteral)
                            ?: fail("$name must be a plain string literal (found: $it)")
                    }
                    val title = literal("title") ?: fail("title must be a plain string literal (found: ${values["title"]})")
                    val hint = literal("hint")
                    val keywords = literal("keywords").orEmpty().replace('\t', ' ').replace('\n', ' ')
                    val page = literal("page")
                    val jarvis = literal("jarvis")
                    val slug = title.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_').ifEmpty { "item_${rows.size}" }
                    val id = section + (page?.let { ":$it" } ?: "") + "/" + slug
                    rows.putIfAbsent(id, Row(id, section, title, hint, keywords, page, jarvis))
                }
            }

        val list = rows.values.toList()
        val out = StringBuilder()
        out.append("package com.example.gemini.ui.settings.search\n\n")
        out.append("import com.example.gemini.ui.settings.SettingsSection\n\n")
        out.append("/** Written by the generateSettingsIndex build task from searchableSetting(...)/SearchableSetting(...) calls. Don't edit. */\n")
        out.append("internal object GeneratedSettingsIndex {\n")
        out.append("    const val COUNT = ${list.size}\n\n")
        val data = list.joinToString("\n") { r -> listOf(r.id, r.page.orEmpty(), r.keywords, r.jarvis.orEmpty()).joinToString("\t") }
        val chunks = data.chunked(16000).ifEmpty { listOf("") }
        chunks.forEachIndexed { i, c -> out.append("    private const val D$i = ${kotlinString(c)}\n") }
        out.append("\n    /** One line per row: id, page, keywords, Jarvis key (tab-separated, empty = none). */\n")
        out.append("    val DATA: String get() = ${chunks.indices.joinToString(" + ") { "D$it" }}\n")

        fun whenFun(name: String, type: String, default: String, value: (Row) -> String) {
            val parts = list.indices.chunked(400)
            out.append("\n    fun $name(i: Int): $type = when (i / 400) {\n")
            parts.forEachIndexed { p, _ -> out.append("        $p -> ${name}$p(i)\n") }
            out.append("        else -> $default\n    }\n")
            parts.forEachIndexed { p, idx ->
                out.append("\n    private fun ${name}$p(i: Int): $type = when (i) {\n")
                idx.forEach { i -> out.append("        $i -> ${value(list[i])}\n") }
                out.append("        else -> $default\n    }\n")
            }
        }
        whenFun("section", "SettingsSection", "SettingsSection.MAIN") { "SettingsSection.${it.section}" }
        whenFun("title", "String", "\"\"") { kotlinString(it.title) }
        whenFun("hint", "String?", "null") { it.hint?.let(::kotlinString) ?: "null" }
        out.append("}\n")

        val source = out.toString()
        val file = outputDir.get().asFile.resolve("com/example/gemini/ui/settings/search/GeneratedSettingsIndex.kt")
        file.parentFile.mkdirs()
        if (!file.exists() || file.readText() != source) file.writeText(source)
        logger.info("Settings search index: ${list.size} rows")
    }
}

val generateSettingsIndex = tasks.register<GenerateSettingsIndexTask>("generateSettingsIndex") {
    sources.from(fileTree("src/main/java") { include("**/*.kt") })
    outputDir.set(layout.buildDirectory.dir("generated/settingsIndex/kotlin"))
}

androidComponents {
    beforeVariants { variantBuilder ->
        if (isAiStudioContainer && variantBuilder.flavorName != "termux") {
            variantBuilder.enable = false
        }
    }
    onVariants { variant ->
        variant.sources.kotlin?.addGeneratedSourceDirectory(generateChangelog, GenerateChangelogTask::outputDir)
        variant.sources.kotlin?.addGeneratedSourceDirectory(generateSettingsIndex, GenerateSettingsIndexTask::outputDir)
    }
}

abstract class SyncAiStudioDebugApkTask : DefaultTask() {
    @get:Internal
    abstract val apkRootDir: DirectoryProperty

    init {
        outputs.upToDateWhen { false }
    }

    @TaskAction
    fun sync() {
        val root = apkRootDir.get().asFile
        val candidates = listOf(
            File(root, "termux/debug/antiGem-termux-debug.apk"),
            File(root, "standard/debug/antiGem-standard-debug.apk")
        )
        val sourceApk = candidates.firstOrNull { it.exists() } ?: return
        val targetDir = File(root, "debug")
        targetDir.mkdirs()
        val targetApk = File(targetDir, "app-debug.apk")
        sourceApk.copyTo(targetApk, overwrite = true)

        val sourceMeta = File(sourceApk.parentFile, "output-metadata.json")
        if (sourceMeta.exists()) {
            val updatedMeta = sourceMeta.readText()
                .replace(sourceApk.name, "app-debug.apk")
                .replace("\"termuxDebug\"", "\"debug\"")
                .replace("\"standardDebug\"", "\"debug\"")
            File(targetDir, "output-metadata.json").writeText(updatedMeta)
        }
    }
}

val syncAiStudioDebugApk = tasks.register<SyncAiStudioDebugApkTask>("syncAiStudioDebugApk") {
    apkRootDir.set(layout.buildDirectory.dir("outputs/apk"))
}

tasks.matching {
    it.name == "assembleDebug" || it.name == "assembleTermuxDebug" || it.name == "assembleStandardDebug"
}.configureEach {
    finalizedBy(syncAiStudioDebugApk)
}
