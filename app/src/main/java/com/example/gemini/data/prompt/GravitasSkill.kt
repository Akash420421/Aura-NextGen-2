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
 * Installs the bundled Gravitas skill (`app/src/main/assets/gravitas`) into the local
 * Antigravity / agent skills folders (`~/.gemini/antigravity/skills/gravitas` and
 * `~/.agents/skills/gravitas`) so Gemini models and `/gravitas` always have it available.
 */
object GravitasSkill {
    private const val TAG = "GravitasSkill"
    private const val ASSET_ROOT = "gravitas"
    private const val VERSION_STAMP = "1"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun installBundledAsync(context: Context) {
        val app = context.applicationContext
        scope.launch {
            runCatching { ensureInstalled(app) }
                .onFailure { Log.w(TAG, "Failed bundling Gravitas skill: ${it.message}") }
        }
    }

    fun ensureInstalled(context: Context) {
        val stampValue = "${BuildConfig.VERSION_CODE}:$VERSION_STAMP"
        val homeDir = File(context.filesDir, "home")
        val targets = listOf(
            File(homeDir, ".gemini/antigravity/skills/gravitas"),
            File(homeDir, ".agents/skills/gravitas")
        )
        for (dir in targets) {
            val marker = File(dir, ".aura-installed")
            if (marker.isFile && runCatching { marker.readText().trim() == stampValue }.getOrDefault(false)) {
                continue
            }
            copyAssetTree(context.assets, ASSET_ROOT, dir)
            runCatching { marker.writeText(stampValue) }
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
