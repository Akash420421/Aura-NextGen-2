package com.example.gemini.data.live

import android.app.KeyguardManager
import android.content.Context
import android.graphics.Rect
import android.os.PowerManager
import android.view.accessibility.AccessibilityNodeInfo
import com.example.gemini.data.automation.AutomationAccessibilityService
import java.util.Locale

/**
 * Android AccessibilityService-backed implementation of [ScreenStateSource].
 */
class AndroidScreenStateSource(
    private val contextProvider: () -> Context?
) : ScreenStateSource {

    override fun lastAccessibilityChangeAtMs(): Long =
        AutomationAccessibilityService.instance?.lastEventAt ?: 0L

    override fun observeSnapshot(maxNodes: Int): ScreenSnapshot? {
        val svc = AutomationAccessibilityService.instance
        val ctx = contextProvider()
        val pm = ctx?.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val isScreenOn = pm?.isInteractive ?: true
        val km = ctx?.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val isLocked = km?.isKeyguardLocked ?: false

        val root = svc?.getAppRootNode() ?: svc?.getActiveRootNode()
        val fgPkg = root?.packageName?.toString()?.takeIf { it.isNotBlank() }
            ?: svc?.foregroundPackage.orEmpty()
        val isKbOpen = svc?.isKeyboardVisible() == true

        val collected = ArrayList<VisibleUiNode>(minOf(64, maxNodes))
        if (root != null) {
            collectVisibleNodes(root, collected, maxNodes, depth = 0)
        }

        val blocker = detectBlockingOverlay(collected)
        val winTitle = collected.firstOrNull {
            it.text.isNotBlank() && !it.className.contains("EditText", ignoreCase = true)
        }?.text.orEmpty()

        return ScreenSnapshot(
            foregroundPackage = fgPkg,
            windowTitle = winTitle,
            isScreenOn = isScreenOn,
            isDeviceLocked = isLocked,
            isKeyboardOpen = isKbOpen,
            hasBlockingOverlay = blocker != null,
            blockingReason = blocker,
            nodes = collected,
            timestampMs = System.currentTimeMillis()
        )
    }

    private fun collectVisibleNodes(
        node: AccessibilityNodeInfo?,
        out: MutableList<VisibleUiNode>,
        maxNodes: Int,
        depth: Int
    ) {
        if (node == null || out.size >= maxNodes || depth > 18) return
        if (node.isVisibleToUser) {
            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val viewId = node.viewIdResourceName?.trim().orEmpty()
            val cls = node.className?.toString()?.substringAfterLast('.')?.trim().orEmpty()
            if (text.isNotBlank() || desc.isNotBlank() || node.isClickable || node.isEditable) {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                out.add(
                    VisibleUiNode(
                        text = text,
                        contentDescription = desc,
                        viewId = viewId,
                        className = cls,
                        enabled = node.isEnabled,
                        clickable = node.isClickable,
                        editable = node.isEditable,
                        bounds = "${rect.left},${rect.top},${rect.right},${rect.bottom}"
                    )
                )
            }
        }
        val count = node.childCount
        for (i in 0 until count) {
            if (out.size >= maxNodes) break
            collectVisibleNodes(node.getChild(i), out, maxNodes, depth + 1)
        }
    }

    private fun detectBlockingOverlay(nodes: List<VisibleUiNode>): String? {
        for (n in nodes) {
            val combined = "${n.text} ${n.contentDescription} ${n.viewId}".lowercase(Locale.ROOT)
            if (combined.contains("progress") && n.className.contains("ProgressBar", ignoreCase = true)) {
                return "loading_spinner"
            }
            if (combined.contains("isn't responding") || combined.contains("keeps stopping")) {
                return "system_crash_dialog"
            }
        }
        return null
    }
}
