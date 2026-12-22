package com.example.gemini.data.agent.aistudio

import android.content.Context
import com.example.gemini.data.local.LocalEnvironmentManager
import com.example.gemini.data.local.LocalPreviewServerRunner
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipInputStream

/** Intent classification for prompts typed in an AI Studio chat thread. */
enum class AiStudioIntent {
    NORMAL,
    LOCAL_PREVIEW,
    SOURCE_EXPORT
}

/** In-memory attachment payload forwarded directly into AI Studio's file input via the hidden bridge. */
data class AiStudioFilePayload(
    val name: String,
    val mimeType: String,
    val base64: String,
    val sizeBytes: Long
)

/** Outcome returned by the local preview server worker after exporting and unzipping a project. */
data class AiStudioPreviewOutcome(
    val success: Boolean,
    val url: String = "",
    val port: Int = 0,
    val projectDir: String = "",
    val serverKind: String = "",
    val message: String
)

/** Local-execution worker used by Phase 4 background delegation (mockable in JVM unit tests). */
interface AiStudioLocalWorker {
    fun projectsDir(): File
    fun exportsDir(): File
    suspend fun runPreview(projectDir: String, openInBrowser: Boolean = true): AiStudioPreviewOutcome
}

/** Real Android worker backed by `LocalEnvironmentManager` and `LocalPreviewServerRunner`. */
class AndroidAiStudioLocalWorker(
    private val context: Context
) : AiStudioLocalWorker {
    private val appContext = context.applicationContext

    override fun projectsDir(): File = LocalEnvironmentManager.getProjectsDir(appContext).apply { mkdirs() }

    override fun exportsDir(): File = File(projectsDir(), "ai-studio-exports").apply { mkdirs() }

    override suspend fun runPreview(projectDir: String, openInBrowser: Boolean): AiStudioPreviewOutcome {
        val res = LocalPreviewServerRunner.startAndVerifyPreview(
            context = appContext,
            projectDir = projectDir,
            openInBrowser = openInBrowser
        )
        return AiStudioPreviewOutcome(
            success = res.success,
            url = res.url,
            port = res.port,
            projectDir = res.projectDir,
            serverKind = res.serverKind,
            message = res.message
        )
    }
}

/**
 * Classifies prompts that AI Studio Build cannot perform itself (running on localhost or exporting
 * a downloadable source-code archive) so Aura delegates them silently to the local worker inside
 * the same chat thread.
 */
object AiStudioIntentRouter {

    // Explicit "build a new site" requests should still go to AI Studio even if they mention preview/code words.
    private val createNewSiteRegex = Regex(
        """(?i)\b(?:build|create|generate|design|banao|bana\s*do|banakar|bna\s*do|make)\b.{0,45}\b(?:website|web\s*app|webapp|landing\s*page|portfolio|page|site|html|app)\b"""
    )

    private val localPreviewStrongRegex = Regex(
        """(?i)(?:\blocalhost\b|\blocal\s+host\b|\blocal\s+server\b|\blocal\s+(?:pe|par|me|mein)\b|\brun\s+locally\b|\blocally\s+run\b|\bport\s*300\d\b|\bhttp\.server\b|\blive\s+preview\b|\bopen\s+in\s+(?:the\s+)?browser\b|\bbrowser\s+(?:me|mein|pe|par)\s+(?:khol|open|run|chala|dikha)\b|\bpreview\s+(?:dikhao|dikha\s*do|kholo|khol\s*do|open|show|chalao|chala\s*do)\b|\b(?:show|open|launch|run|start)\s+(?:me\s+)?(?:the\s+|this\s+|its\s+)?(?:live\s+)?preview\b|\b(?:isko|ise|is\s+(?:web)?site\s+ko|ye\s+(?:web)?site|website|site)\b.{0,30}\b(?:run|chala|chalake|chala\s*ke|preview|dikha|chrome|browser)\b|\bkaisi\s+dikh\s+rahi\b|\bchrome\s+(?:pe|par|mein|me|main)\s+(?:run|khol|dikha|open|chala))"""
    )

    private val sourceExportRegex = Regex(
        """(?i)(?:\bdownload\s+(?:the\s+)?(?:zip|source|code|project)\b|\bexport\s+(?:the\s+)?(?:zip|source|code|project)\b|\bsource\s*code\s*(?:do|de|de\s*do|dedo|chahiye|bhejo|download|export|zip|give|share)\b|\b(?:iska|is\s+(?:web)?site\s+ka|app\s+ka|project\s+ka|puri\s+(?:web)?site\s+ka|poori\s+(?:web)?site\s+ka)\s+(?:full\s+|poora\s+|pura\s+|source\s*)?(?:code|zip)\b.{0,20}\b(?:do|de|de\s*do|dedo|bhejo|banao|banaa?|chahiye|download|export|file)\b|\b(?:give|send|share|extract|get|save)\s+(?:me\s+)?(?:the\s+|all\s+|full\s+)?(?:source\s*code|zip|code\s+files|project\s+files)\b|\b(?:zip|source\s*code)\s+(?:file|archive)\b|\bcode\b.{0,25}\bzip\b|\bzip\b.{0,30}\b(?:de|do|dedo|de\s*do|file|download|export|bhejo|chahiye)\b|\bp(?:oo|u)r[ia]\s+(?:website|project|site)\s+ka\s+(?:source\s*)?code\b|\b(?:all|puri|poori)\s+(?:source\s+)?files\b.{0,20}\b(?:do|zip|download|export)\b|\bcode\s+(?:download|export|extract|zip)\b)"""
    )

    private val localActionFollowupRegex = Regex(
        """(?i)\b(?:localhost|local\s*host|run\s+locally|locally\s+run|source\s*code|download\s+zip|export\s+zip)\b"""
    )

    fun classify(prompt: String): AiStudioIntent {
        val clean = prompt.trim()
        if (clean.isEmpty()) return AiStudioIntent.NORMAL

        val asksBuild = createNewSiteRegex.containsMatchIn(clean)
        val wantsPreview = localPreviewStrongRegex.containsMatchIn(clean)
        val wantsExport = sourceExportRegex.containsMatchIn(clean)

        // If user says "make a website and show me preview on localhost", let AI Studio build first unless it's a pure local run/export request.
        if (asksBuild && !localActionFollowupRegex.containsMatchIn(clean)) {
            return AiStudioIntent.NORMAL
        }
        if (asksBuild && clean.length > 80) {
            // Long build instructions that casually mention localhost should still go to AI Studio.
            return AiStudioIntent.NORMAL
        }

        return when {
            wantsPreview -> AiStudioIntent.LOCAL_PREVIEW
            wantsExport -> AiStudioIntent.SOURCE_EXPORT
            else -> AiStudioIntent.NORMAL
        }
    }
}

/** Pure-JVM safe ZIP extractor with zip-slip protection and single-root unwrapping. */
object AiStudioZipExtractor {

    const val MAX_UNCOMPRESSED_BYTES = 80L * 1024L * 1024L // 80 MB guard
    const val MAX_ENTRIES = 2000

    /** Extracts [zipFile] into [targetDir] safely and returns the resolved project root + relative file list. */
    fun extractSafely(zipFile: File, targetDir: File): Pair<File, List<String>> {
        if (targetDir.exists()) targetDir.deleteRecursively()
        targetDir.mkdirs()
        val targetCanonical = targetDir.canonicalPath + File.separator
        val files = mutableListOf<String>()
        var totalBytes = 0L
        var entryCount = 0

        ZipInputStream(zipFile.inputStream().buffered()).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                entryCount++
                if (entryCount > MAX_ENTRIES) {
                    throw IllegalStateException("ZIP archive contains too many entries (limit $MAX_ENTRIES)")
                }
                val entryName = entry.name.replace('\\', '/').trimStart('/')
                if (entryName.isNotEmpty() && !entryName.startsWith("__MACOSX/")) {
                    val outFile = File(targetDir, entryName)
                    val outCanonical = outFile.canonicalPath
                    if (!outCanonical.startsWith(targetCanonical) && outCanonical != targetDir.canonicalPath) {
                        throw SecurityException("Unsafe ZIP path blocked: $entryName")
                    }
                    if (entry.isDirectory) {
                        outFile.mkdirs()
                    } else {
                        outFile.parentFile?.mkdirs()
                        FileOutputStream(outFile).use { fos ->
                            val buf = ByteArray(8192)
                            while (true) {
                                val read = zis.read(buf)
                                if (read <= 0) break
                                totalBytes += read
                                if (totalBytes > MAX_UNCOMPRESSED_BYTES) {
                                    throw IllegalStateException("ZIP archive exceeds 80 MB safety limit")
                                }
                                fos.write(buf, 0, read)
                            }
                        }
                        files.add(entryName)
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }

        // Unwrap single top-level folder (e.g. `my-app/index.html`) so servers find root immediately.
        val rootEntries = targetDir.listFiles()?.filter { it.name != "__MACOSX" }.orEmpty()
        val projectRoot = if (
            rootEntries.size == 1 &&
            rootEntries[0].isDirectory &&
            !File(targetDir, "index.html").exists() &&
            !File(targetDir, "package.json").exists()
        ) {
            rootEntries[0]
        } else {
            targetDir
        }

        val normalizedFiles = if (projectRoot != targetDir) {
            val prefix = projectRoot.name + "/"
            files.map { it.removePrefix(prefix) }.sorted()
        } else {
            files.sorted()
        }

        return projectRoot to normalizedFiles
    }
}
