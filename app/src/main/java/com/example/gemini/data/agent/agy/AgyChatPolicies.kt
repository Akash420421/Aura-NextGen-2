package com.example.gemini.data.agent.agy

import android.content.Context
import android.content.SharedPreferences
import com.example.gemini.data.remote.SlashCommandsCache
import com.example.gemini.domain.model.AgentKind
import com.example.gemini.domain.model.Conversation
import com.example.gemini.domain.model.SessionClassification
import java.util.concurrent.ConcurrentHashMap

/**
 * Durable key-value abstraction for per-conversation custom titles so JVM tests can
 * exercise title protection without Android SharedPreferences or SQLite.
 */
interface CustomTitleBacking {
    fun getCustomTitle(conversationId: String): String?
    fun setCustomTitle(conversationId: String, title: String)
    fun clearCustomTitle(conversationId: String)
    fun hasCustomTitle(conversationId: String): Boolean = !getCustomTitle(conversationId).isNullOrBlank()
    fun allCustomTitles(): Map<String, String>
}

class InMemoryCustomTitleBacking(
    initial: Map<String, String> = emptyMap()
) : CustomTitleBacking {
    private val map = ConcurrentHashMap<String, String>().apply {
        initial.forEach { (k, v) -> if (v.isNotBlank()) put(k, v) }
    }

    override fun getCustomTitle(conversationId: String): String? = map[conversationId]

    override fun setCustomTitle(conversationId: String, title: String) {
        val clean = title.trim()
        if (clean.isNotEmpty()) map[conversationId] = clean else map.remove(conversationId)
    }

    override fun clearCustomTitle(conversationId: String) {
        map.remove(conversationId)
    }

    override fun allCustomTitles(): Map<String, String> = map.toMap()
}

class SharedPrefsCustomTitleBacking(context: Context) : CustomTitleBacking {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val cache = ConcurrentHashMap<String, String>().apply {
        for ((k, v) in prefs.all) {
            if (k.startsWith(KEY_PREFIX) && v is String && v.isNotBlank()) {
                put(k.removePrefix(KEY_PREFIX), v)
            }
        }
    }

    override fun getCustomTitle(conversationId: String): String? = cache[conversationId]

    override fun setCustomTitle(conversationId: String, title: String) {
        val clean = title.trim()
        if (clean.isEmpty()) {
            clearCustomTitle(conversationId)
            return
        }
        cache[conversationId] = clean
        prefs.edit().putString("$KEY_PREFIX$conversationId", clean).commit()
    }

    override fun clearCustomTitle(conversationId: String) {
        cache.remove(conversationId)
        prefs.edit().remove("$KEY_PREFIX$conversationId").commit()
    }

    override fun allCustomTitles(): Map<String, String> = cache.toMap()

    companion object {
        private const val PREFS_NAME = "agy_custom_titles"
        private const val KEY_PREFIX = "title:"
    }
}

data class SyncedTitleDecision(
    val title: String,
    val hasCustomTitle: Boolean,
    val needsHubReconcile: Boolean
)

/**
 * Pure title protection and auto-title policy for AGY conversations.
 */
object AgyTitlePolicy {

    fun isGenericTitle(title: String?): Boolean {
        val t = title?.trim().orEmpty()
        return t.isEmpty() ||
            t.equals("New Chat", ignoreCase = true) ||
            t.equals("Antigravity Chat", ignoreCase = true) ||
            t.equals("Untitled Chat", ignoreCase = true)
    }

    /**
     * Auto-title on send ONLY when the chat is genuinely brand-new & unsaved
     * (no known daemon cascade, no persisted/loaded history, generic placeholder title,
     * and no custom-title marker). Empty loaded messages on an existing chat NEVER
     * authorize overwriting its title.
     */
    fun shouldAutoTitleOnSend(
        currentTitle: String?,
        isKnownDaemonCascade: Boolean,
        existsInSavedConversations: Boolean,
        knownStepCount: Int,
        hasCustomTitleMarker: Boolean,
        conversationHasCustomFlag: Boolean,
        hasLoadedMessages: Boolean
    ): Boolean {
        if (hasCustomTitleMarker || conversationHasCustomFlag) return false
        if (!isGenericTitle(currentTitle)) return false
        if (isKnownDaemonCascade) return false
        if (existsInSavedConversations && knownStepCount > 0) return false
        if (hasLoadedMessages) return false
        return true
    }

    /**
     * Resolves what title should appear after a hub/cloud summary sync without
     * clobbering a pending rename or durably marked custom title.
     */
    fun resolveSyncedTitle(
        incomingHubTitle: String?,
        localTitle: String?,
        storedCustomTitle: String?,
        pendingRenameTitle: String?
    ): SyncedTitleDecision {
        val pending = pendingRenameTitle?.trim()?.takeIf { it.isNotEmpty() }
        if (pending != null) {
            return SyncedTitleDecision(
                title = pending,
                hasCustomTitle = true,
                needsHubReconcile = false
            )
        }
        val custom = storedCustomTitle?.trim()?.takeIf { it.isNotEmpty() }
        val hub = incomingHubTitle?.trim()?.takeIf { it.isNotEmpty() }
        if (custom != null) {
            return SyncedTitleDecision(
                title = custom,
                hasCustomTitle = true,
                needsHubReconcile = hub != null && hub != custom
            )
        }
        val resolved = when {
            hub != null && !isGenericTitle(hub) -> hub
            !localTitle.isNullOrBlank() -> localTitle.trim()
            else -> hub.orEmpty()
        }
        return SyncedTitleDecision(
            title = resolved,
            hasCustomTitle = false,
            needsHubReconcile = false
        )
    }
}

/**
 * Pure slash-command request builder for AGY backend.
 * Returns null for voice sessions, non-AGY chats, or when no conversation is active,
 * and omits unknown/stale cascade IDs until registered in [knownDaemonCascadeIds].
 */
object AgySlashCommandPolicy {
    fun buildRequest(
        currentConversation: Conversation?,
        knownDaemonCascadeIds: Set<String>,
        modelEnum: String,
        activeVoiceConvId: String? = null,
        isKnownVoiceSession: Boolean = false
    ): SlashCommandsCache.Request? {
        if (currentConversation == null) return null
        if (isKnownVoiceSession ||
            SessionClassification.isVoiceConversation(currentConversation, activeVoiceConvId = activeVoiceConvId)
        ) {
            return null
        }
        if (currentConversation.agent != AgentKind.AGY) {
            return null
        }
        val cascadeId = if (currentConversation.id in knownDaemonCascadeIds) currentConversation.id else ""
        return SlashCommandsCache.Request(
            cascadeId = cascadeId,
            workspaceUri = currentConversation.workspaceUri.orEmpty(),
            modelEnum = modelEnum
        )
    }
}

/**
 * Pure trajectory paging planner so opening large AGY chats always requests a bounded
 * tail window and never falls back to unbounded full-trajectory streaming.
 */
object AgyTrajectoryPagePlanner {

    data class PageBounds(
        val startIndex: Int,
        val endIndexExclusive: Int
    )

    fun resolveStepCount(lastKnownNonZero: Int, incomingCount: Int): Int =
        if (incomingCount > 0) incomingCount else lastKnownNonZero.coerceAtLeast(0)

    /**
     * Plans the initial page bounds for [totalSteps].
     * - For known large histories (`totalSteps > tail + minOlderSteps`), slices `[T - tail, T + slack)`.
     * - For smaller known histories (`1..tail+minOlderSteps`), slices `[0, T + slack)` (still bounded).
     * - For existing chats whose step count is temporarily unknown (`totalSteps <= 0`), returns a bounded
     *   probe `[0, tail + slack)` rather than `null`, preventing unbounded full downloads.
     * - Only genuinely new/unsaved chats (`isExistingChat == false && totalSteps <= 0`) return `null`.
     */
    fun planInitialPage(
        totalSteps: Int,
        tail: Int,
        minOlderSteps: Int,
        pageEndSlack: Int,
        isExistingChat: Boolean
    ): PageBounds? {
        val safeTail = tail.coerceAtLeast(1)
        val safeSlack = pageEndSlack.coerceAtLeast(1)
        return when {
            totalSteps > safeTail + minOlderSteps.coerceAtLeast(0) -> {
                val start = (totalSteps - safeTail).coerceAtLeast(0)
                PageBounds(startIndex = start, endIndexExclusive = totalSteps + safeSlack)
            }
            totalSteps > 0 -> {
                PageBounds(startIndex = 0, endIndexExclusive = totalSteps + safeSlack)
            }
            isExistingChat -> {
                PageBounds(startIndex = 0, endIndexExclusive = safeTail)
            }
            else -> null
        }
    }

    /**
     * Recomputes a bounded tail page when the first stream frame reports a larger `total_length`
     * or the returned indices stopped short of the tail. Never returns an unbounded `null` page.
     */
    fun recomputeOnMismatch(
        serverTotal: Int,
        tail: Int,
        pageEndSlack: Int
    ): PageBounds {
        val safeTail = tail.coerceAtLeast(1)
        val safeSlack = pageEndSlack.coerceAtLeast(1)
        if (serverTotal <= 0) {
            return PageBounds(startIndex = 0, endIndexExclusive = safeTail)
        }
        val start = (serverTotal - safeTail).coerceAtLeast(0)
        return PageBounds(startIndex = start, endIndexExclusive = serverTotal + safeSlack)
    }

    fun isPageMissingTail(serverTotal: Int, lastReturnedIndex: Int?): Boolean =
        serverTotal > 0 && (lastReturnedIndex ?: -1) < serverTotal - 1
}
