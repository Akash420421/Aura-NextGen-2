package com.example.gemini.data.actions.whatsapp

import android.graphics.Rect
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import com.example.gemini.data.automation.AutomationAccessibilityService
import com.example.gemini.data.util.ScreenMetrics
import kotlinx.coroutines.delay
import java.util.Locale

/**
 * Accessibility-driven fallback and post-Intent verifier for sending images on WhatsApp.
 * Never taps Send blindly: verifies BOTH media preview/caption state AND matching contact name.
 */
object WhatsAppUiAutomator {
    private const val TAG = "WhatsAppUiAutomator"

    data class UiOutcome(
        val sent: Boolean,
        val readyForUserConfirm: Boolean,
        val message: String
    )

    suspend fun verifyAndCompleteShare(
        contactName: String?,
        resolvedPhoneDigits: String?,
        imageCount: Int,
        autoConfirmSend: Boolean
    ): UiOutcome {
        val svc = AutomationAccessibilityService.instance
            ?: return UiOutcome(
                sent = false,
                readyForUserConfirm = true,
                message = "WhatsApp khul gaya hai (${imageCount} photo${if (imageCount > 1) "s" else ""}). Accessibility band hone se auto-verify skip hua — screen par dekhkar Send tap karein."
            )

        // Wait up to 3.5s for WhatsApp window to appear
        var root: AccessibilityNodeInfo? = null
        val waitDeadline = System.currentTimeMillis() + 3_500L
        while (System.currentTimeMillis() < waitDeadline) {
            val active = svc.getActiveRootNode(forceRefresh = true)
            val pkg = active?.packageName?.toString()?.lowercase(Locale.ROOT).orEmpty()
            if (active != null && (pkg == "com.whatsapp" || pkg == "com.whatsapp.w4b")) {
                root = active
                break
            }
            delay(200L)
        }

        if (root == null) {
            return UiOutcome(
                sent = false,
                readyForUserConfirm = true,
                message = "WhatsApp share sheet launch kiya gaya hai."
            )
        }

        delay(450L)
        root = svc.getActiveRootNode(forceRefresh = true) ?: root

        // Detect whether WhatsApp landed directly on the media caption/send screen OR contact picker
        if (isComposerOrMediaPreviewScreen(root)) {
            return handleMediaPreviewScreen(svc, root, contactName, resolvedPhoneDigits, imageCount, autoConfirmSend)
        }

        // Otherwise we are likely on WhatsApp's "Send to..." contact picker
        if (contactName.isNullOrBlank()) {
            return UiOutcome(
                sent = false,
                readyForUserConfirm = true,
                message = "WhatsApp contact picker khul gaya hai ($imageCount photo${if (imageCount > 1) "s" else ""} ready). Contact select karke Send tap karein."
            )
        }

        // Try searching for contactName inside WhatsApp's "Send to..." picker
        val picked = searchAndPickContactInSharePicker(svc, contactName)
        if (!picked.first) {
            return UiOutcome(
                sent = false,
                readyForUserConfirm = true,
                message = picked.second
            )
        }

        delay(650L)
        val postPickRoot = svc.getActiveRootNode(forceRefresh = true)
        if (postPickRoot != null && isComposerOrMediaPreviewScreen(postPickRoot)) {
            return handleMediaPreviewScreen(svc, postPickRoot, contactName, resolvedPhoneDigits, imageCount, autoConfirmSend)
        }

        return UiOutcome(
            sent = false,
            readyForUserConfirm = true,
            message = "WhatsApp par '$contactName' select kar diya hai — photo preview check karke Send tap karein."
        )
    }

    private suspend fun handleMediaPreviewScreen(
        svc: AutomationAccessibilityService,
        root: AccessibilityNodeInfo,
        contactName: String?,
        resolvedPhoneDigits: String?,
        imageCount: Int,
        autoConfirmSend: Boolean
    ): UiOutcome {
        val visibleTexts = collectAllVisibleLabels(root)
        val recipientMatched = isRecipientVisible(visibleTexts, contactName, resolvedPhoneDigits)

        if (!autoConfirmSend) {
            val targetLabel = contactName ?: "selected chat"
            return UiOutcome(
                sent = false,
                readyForUserConfirm = true,
                message = "WhatsApp par $imageCount photo${if (imageCount > 1) "s" else ""} preview ready hai ($targetLabel). Confirm karte hi bhej dunga."
            )
        }

        if (!contactName.isNullOrBlank() && !recipientMatched) {
            Log.w(TAG, "Refusing blind image send: could not confirm '$contactName' on composer screen")
            return UiOutcome(
                sent = false,
                readyForUserConfirm = true,
                message = "Photo preview khula hai, par recipient '$contactName' confirm nahi ho paaya. Safety ke liye khud verify karke Send tap karein."
            )
        }

        val sendBtn = svc.findVerifiedWhatsAppSendButton(root)
            ?: findShareNextOrSendFab(root)
        if (sendBtn != null && svc.clickNodeAndTap(sendBtn)) {
            delay(500L)
            return UiOutcome(
                sent = true,
                readyForUserConfirm = false,
                message = "WhatsApp par ${contactName ?: "recipient"} ko $imageCount photo${if (imageCount > 1) "s" else ""} bhej di gayi hai."
            )
        }

        return UiOutcome(
            sent = false,
            readyForUserConfirm = true,
            message = "WhatsApp preview ready hai, par Send button auto-tap nahi ho paaya — screen par Send tap karein."
        )
    }

    private suspend fun searchAndPickContactInSharePicker(
        svc: AutomationAccessibilityService,
        contactName: String
    ): Pair<Boolean, String> {
        val root = svc.getActiveRootNode(forceRefresh = true)
            ?: return false to "WhatsApp picker screen accessible nahi hai."
        val searchIcon = findNodeByKeyword(root) { node ->
            val v = node.viewIdResourceName?.lowercase(Locale.ROOT).orEmpty()
            val d = node.contentDescription?.toString()?.lowercase(Locale.ROOT).orEmpty()
            v.contains("menuitem_search") || (d == "search" && !node.isEditable)
        }
        if (searchIcon != null) {
            svc.clickNodeAndTap(searchIcon)
            delay(450L)
        }

        val typed = svc.directInjectText(
            textToType = contactName,
            targetInputName = "Search",
            submit = false,
            clearExisting = true
        )
        if (!typed.isSuccess) {
            return false to "WhatsApp contact picker me '$contactName' search nahi ho paaya. Kripya manually select karein."
        }

        delay(800L)
        val afterRoot = svc.getActiveRootNode(forceRefresh = true)
            ?: return false to "WhatsApp search results nahi mile."

        val bounds = ScreenMetrics.getBounds(svc)
        val queryLower = contactName.trim().lowercase(Locale.ROOT)
        val queryTokens = queryLower.split(Regex("\\s+")).filter { it.length >= 2 }

        val matches = collectMatchingContactRows(afterRoot, queryLower, queryTokens, bounds.widthPx)
        if (matches.isEmpty()) {
            return false to "WhatsApp picker me '$contactName' nahi mila. Manually select karein."
        }

        val exactMatches = matches.filter { it.first.equals(queryLower, ignoreCase = true) }
        val chosen = when {
            exactMatches.size == 1 -> exactMatches.first()
            exactMatches.size > 1 -> return false to "WhatsApp me '$contactName' naam ke ek se zyada chats hain; safety ke liye khud select karein."
            matches.size == 1 -> matches.first()
            else -> return false to "WhatsApp me '$contactName' se milte-julte kai contacts mile; safety ke liye khud select karein."
        }

        val rect = Rect()
        chosen.second.getBoundsInScreen(rect)
        val tapX = (rect.left + rect.width() * 0.62f).coerceAtLeast(bounds.widthPx * 0.30f)
        val tapY = rect.exactCenterY()
        svc.clickAt(tapX, tapY, 80L)
        delay(450L)

        // Tap forward/arrow FAB on contact picker if shown
        val nextRoot = svc.getActiveRootNode(forceRefresh = true)
        val nextBtn = nextRoot?.let { findShareNextOrSendFab(it) }
        if (nextBtn != null) {
            svc.clickNodeAndTap(nextBtn)
        }
        return true to "Selected $contactName"
    }

    private fun isComposerOrMediaPreviewScreen(root: AccessibilityNodeInfo): Boolean {
        val labels = collectAllVisibleLabels(root)
        val hasSendOrCaption = labels.any { it.contains("add a caption") || it.contains("caption") } ||
            AutomationAccessibilityService.instance?.findVerifiedWhatsAppSendButton(root) != null
        val hasPickerTitle = labels.any { it == "send to..." || it == "send to…" || it == "forward to" }
        return hasSendOrCaption && !hasPickerTitle
    }

    private fun isRecipientVisible(
        visibleLabels: List<String>,
        contactName: String?,
        phoneDigits: String?
    ): Boolean {
        val cleanName = contactName?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val tailDigits = phoneDigits?.takeLast(6).orEmpty()
        if (cleanName.isBlank() && tailDigits.isBlank()) return true
        val tokens = cleanName.split(Regex("\\s+")).filter { it.length >= 2 }
        return visibleLabels.any { lbl ->
            (cleanName.isNotBlank() && lbl.contains(cleanName)) ||
                (tokens.isNotEmpty() && tokens.all { lbl.contains(it) }) ||
                (tailDigits.length >= 6 && lbl.filter { it.isDigit() }.endsWith(tailDigits))
        }
    }

    private fun collectAllVisibleLabels(root: AccessibilityNodeInfo): List<String> {
        val out = mutableListOf<String>()
        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        var scanned = 0
        while (q.isNotEmpty() && scanned < 140) {
            val n = q.removeFirst()
            scanned++
            if (n.isVisibleToUser) {
                n.text?.toString()?.trim()?.takeIf { it.isNotBlank() }?.let { out.add(it.lowercase(Locale.ROOT)) }
                n.contentDescription?.toString()?.trim()?.takeIf { it.isNotBlank() }?.let { out.add(it.lowercase(Locale.ROOT)) }
            }
            for (i in 0 until n.childCount.coerceAtMost(30)) {
                n.getChild(i)?.let { q.add(it) }
            }
        }
        return out
    }

    private fun collectMatchingContactRows(
        root: AccessibilityNodeInfo,
        queryLower: String,
        queryTokens: List<String>,
        screenWidth: Int
    ): List<Pair<String, AccessibilityNodeInfo>> {
        val out = mutableListOf<Pair<String, AccessibilityNodeInfo>>()
        val rect = Rect()
        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        var scanned = 0
        while (q.isNotEmpty() && scanned < 180) {
            val n = q.removeFirst()
            scanned++
            if (n.isVisibleToUser && !n.isEditable) {
                val vid = n.viewIdResourceName?.lowercase(Locale.ROOT).orEmpty()
                val text = n.text?.toString()?.trim().orEmpty()
                n.getBoundsInScreen(rect)
                val isAvatar = vid.contains("photo") || vid.contains("avatar") ||
                    (rect.right < screenWidth * 0.24f && rect.width() < screenWidth * 0.25f)
                val isSearchBar = vid.contains("search_src_text") || vid.contains("search_input")
                if (!isAvatar && !isSearchBar && rect.top > 180 && text.isNotBlank()) {
                    val lower = text.lowercase(Locale.ROOT)
                    if (lower.contains(queryLower) || (queryTokens.isNotEmpty() && queryTokens.all { lower.contains(it) })) {
                        out.add(lower to n)
                    }
                }
            }
            for (i in 0 until n.childCount.coerceAtMost(30)) {
                n.getChild(i)?.let { q.add(it) }
            }
        }
        return out
    }

    private fun findShareNextOrSendFab(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        return findNodeByKeyword(root) { n ->
            if (!n.isVisibleToUser) return@findNodeByKeyword false
            val vid = n.viewIdResourceName?.lowercase(Locale.ROOT).orEmpty()
            val desc = n.contentDescription?.toString()?.lowercase(Locale.ROOT).orEmpty()
            val notMic = !desc.contains("voice") && !desc.contains("mic") && !desc.contains("record")
            notMic && (vid.endsWith(":id/send") || vid.endsWith(":id/next_btn") ||
                desc == "send" || desc == "next" || desc == "forward")
        }
    }

    private fun findNodeByKeyword(
        root: AccessibilityNodeInfo,
        predicate: (AccessibilityNodeInfo) -> Boolean
    ): AccessibilityNodeInfo? {
        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        var scanned = 0
        while (q.isNotEmpty() && scanned < 150) {
            val n = q.removeFirst()
            scanned++
            if (predicate(n)) return n
            for (i in 0 until n.childCount.coerceAtMost(30)) {
                n.getChild(i)?.let { q.add(it) }
            }
        }
        return null
    }
}
