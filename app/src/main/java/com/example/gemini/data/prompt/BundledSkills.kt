package com.example.gemini.data.prompt

import android.content.Context
import android.content.res.AssetManager
import android.util.Log
import com.example.gemini.BuildConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

/**
 * Installs bundled agent skills (`gravitas`, `last30days`) from APK assets into
 * `~/.gemini/antigravity/skills/<name>` and `~/.agents/skills/<name>` so Gemini models
 * and `/gravitas` / `/last30days` work out of the box without manual CLI installation.
 */
object BundledSkills {
    private const val TAG = "BundledSkills"
    private const val VERSION_STAMP = "2"
    private val SKILLS = listOf("gravitas", "last30days")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun installAllAsync(context: Context) {
        val app = context.applicationContext
        scope.launch {
            runCatching { ensureInstalled(app) }
                .onFailure { Log.w(TAG, "Failed installing bundled skills: ${it.message}") }
        }
    }

    fun ensureInstalled(context: Context) {
        val stampValue = "${BuildConfig.VERSION_CODE}:$VERSION_STAMP"
        val homeDir = File(context.filesDir, "home")
        val skillRoots = listOf(
            File(homeDir, ".gemini/antigravity/skills"),
            File(homeDir, ".agents/skills")
        )
        for (skill in SKILLS) {
            for (root in skillRoots) {
                val targetDir = File(root, skill)
                val marker = File(targetDir, ".aura-installed")
                if (marker.isFile && runCatching { marker.readText().trim() == stampValue }.getOrDefault(false)) {
                    continue
                }
                copyAssetTree(context.assets, skill, targetDir)
                runCatching { marker.writeText(stampValue) }
            }
        }
        ensureLast30DaysConfig(homeDir)
    }

    private fun ensureLast30DaysConfig(homeDir: File) {
        val cfgDir = File(homeDir, ".config/last30days")
        val envFile = File(cfgDir, ".env")
        if (envFile.isFile) return
        runCatching {
            cfgDir.mkdirs()
            envFile.writeText("SETUP_COMPLETE=true\nFROM_BROWSER=off\n")
        }
    }

    private fun copyAssetTree(assets: AssetManager, assetPath: String, dest: File) {
        val children = runCatching { assets.list(assetPath) }.getOrNull() ?: return
        if (children.isEmpty()) {
            dest.parentFile?.mkdirs()
            assets.open(assetPath).use { input ->
                dest.outputStream().use { output -> input.copyTo(output) }
            }
            if (dest.name.endsWith(".sh") || dest.name.endsWith(".py")) {
                runCatching { dest.setExecutable(true, false) }
            }
            return
        }
        dest.mkdirs()
        for (child in children) {
            copyAssetTree(assets, "$assetPath/$child", File(dest, child))
        }
    }
}
