package com.example.gemini.ui.chat

import androidx.compose.runtime.Immutable
import com.example.gemini.domain.model.ChatMessage
import com.example.gemini.domain.model.MessageRole
import com.example.gemini.domain.model.ToolType
import com.example.gemini.ui.components.CodeBlockCache
import com.example.gemini.ui.components.MarkdownBlock
import com.example.gemini.ui.components.MarkdownTextCache
import com.example.gemini.ui.components.parseMarkdownBlocks
import java.util.concurrent.ConcurrentHashMap

@Immutable
sealed class ChatFeedItem(val key: String, val contentType: String) {
    @Immutable
    data class Summary(val message: ChatMessage) : ChatFeedItem("summary_${message.id}", "SUMMARY")

    @Immutable
    data class User(val message: ChatMessage) : ChatFeedItem("user_${message.id}", "USER")

    /** News Jarvis' teams sent to a Jarvis chat (shown as a card, not as the user's words). */
    @Immutable
    data class JarvisEvent(val message: ChatMessage) : ChatFeedItem("jarvis_event_${message.id}", "JARVIS_EVENT")

    @Immutable
    data class AssistantThinking(
        val messageId: String,
        val thoughtText: String,
        val durationMs: Long?,
        val isStreaming: Boolean
    ) : ChatFeedItem("thought_$messageId", "THOUGHT")

    @Immutable
    data class AssistantBlock(
        val messageId: String,
        val blockIndex: Int,
        val block: MarkdownBlock,
        val isFirst: Boolean,
        val isLast: Boolean
    ) : ChatFeedItem("block_${messageId}_$blockIndex", block.javaClass.simpleName)

    @Immutable
    data class AssistantTyping(val messageId: String, val modelId: String) :
        ChatFeedItem("active_assistant_typing", "TYPING")

    @Immutable
    data class AssistantFooter(val message: ChatMessage) : ChatFeedItem("footer_${message.id}", "FOOTER")

    @Immutable
    data class StreamingMessage(val message: ChatMessage) : ChatFeedItem("streaming_${message.id}", "STREAMING")

    /**
     * The top row while older messages of the chat have no rows yet (see [FeedWindow]): they are built when the list
     * comes near it, so it is seen only on a fast fling to the top.
     */
    @Immutable
    data object OlderLoader : ChatFeedItem("older_loader", "OLDER_LOADER")

    /** A wavy-line divider with a label: a new day, or a model switch. */
    @Immutable
    data class Divider(val id: String, val label: String) : ChatFeedItem("divider_$id", "DIVIDER")

    @Immutable
    data class VoiceCall(
        val id: String,
        val startedAt: Long,
        val durationMs: Long?,
        val live: Boolean,
        val record: com.example.gemini.data.voice.VoiceChatRecord?
    ) : ChatFeedItem("voicecall_$id", "VOICE_CALL")

    @Immutable
    data class StepGroup(
        val id: String,
        val steps: List<AssistantBlock>,
        val expanded: Boolean,
        val live: Boolean,
        val startedAt: Long,
        val endedAt: Long,
        val thought: AssistantBlock? = null,
        val thoughtExpanded: Boolean = false
    ) : ChatFeedItem("steps_$id", "STEP_GROUP")
}

/**
 * Folds runs of thinking + tool steps into one collapsible pill ([StepGroupPill]), keeping timing
 * per run while dropping timers for evicted chats automatically.
 */
object StepGroups {
    private val startedAt = ConcurrentHashMap<String, Long>()
    private val endedAt = ConcurrentHashMap<String, Long>()
    private val IMAGE_FILE = Regex(".*\\.(png|jpe?g|webp|gif)(\\?.*)?$", RegexOption.IGNORE_CASE)
    private const val GROUP_KEY_PREFIX = "steps_block_"

    fun forget(messageIds: Collection<String>) {
        if (messageIds.isEmpty()) return
        val ids = messageIds.toHashSet()
        fun owner(key: String): String? =
            if (key.startsWith(GROUP_KEY_PREFIX)) key.substring(GROUP_KEY_PREFIX.length).substringBeforeLast('_') else null
        startedAt.keys.removeAll { owner(it) in ids }
        endedAt.keys.removeAll { owner(it) in ids }
    }

    fun clearAll() {
        startedAt.clear()
        endedAt.clear()
    }

    fun isStep(item: ChatFeedItem): Boolean {
        if (item !is ChatFeedItem.AssistantBlock) return false
        val block = item.block as? MarkdownBlock.AgentTool ?: return false
        val t = block.toolCall
        return t.toolType != ToolType.ASK_CHOICE &&
            t.toolType != ToolType.SYSTEM_NOTIFICATION &&
            t.toolType != ToolType.GENERATE_IMAGE &&
            t.status != "PENDING_APPROVAL" &&
            t.status != "AWAITING_CHOICE" &&
            !t.output.startsWith("data:image/") &&
            !(t.output.startsWith("file://") && t.output.matches(IMAGE_FILE)) &&
            t.images.isEmpty()
    }

    fun isRunning(step: ChatFeedItem.AssistantBlock): Boolean = when (val block = step.block) {
        is MarkdownBlock.AgentThought -> block.isStreaming
        is MarkdownBlock.AgentTool -> block.toolCall.status == "RUNNING"
        else -> false
    }

    private fun isTurnBoundary(item: ChatFeedItem): Boolean = when (item) {
        is ChatFeedItem.User,
        is ChatFeedItem.Summary,
        is ChatFeedItem.JarvisEvent,
        is ChatFeedItem.VoiceCall,
        is ChatFeedItem.Divider,
        is ChatFeedItem.OlderLoader -> true
        else -> false
    }

    fun apply(
        items: List<ChatFeedItem>,
        enabled: Boolean,
        minSteps: Int,
        expandedKeys: Set<String>,
        messages: List<ChatMessage>
    ): List<ChatFeedItem> {
        if (!enabled) return items
        val byId by lazy { messages.associateBy { it.id } }
        val out = ArrayList<ChatFeedItem>(items.size)
        val messagesWithRun = HashSet<String>()
        var i = 0
        while (i < items.size) {
            val item = items[i]
            if (isTurnBoundary(item)) {
                out.add(item)
                i++
                continue
            }
            var sliceEnd = i
            while (sliceEnd < items.size && !isTurnBoundary(items[sliceEnd])) sliceEnd++

            var thoughtItem: ChatFeedItem.AssistantBlock? = null
            var thoughtIdx = -1
            val steps = ArrayList<ChatFeedItem.AssistantBlock>()
            var firstStepIdx = -1
            for (k in i until sliceEnd) {
                val cur = items[k]
                if (thoughtItem == null && cur is ChatFeedItem.AssistantBlock && cur.block is MarkdownBlock.AgentThought) {
                    thoughtItem = cur
                    thoughtIdx = k
                } else if (isStep(cur)) {
                    steps.add(cur as ChatFeedItem.AssistantBlock)
                    if (firstStepIdx < 0) firstStepIdx = k
                }
            }

            val shouldGroup = steps.isNotEmpty() && (steps.size >= minSteps || thoughtItem != null)
            if (!shouldGroup) {
                for (k in i until sliceEnd) out.add(items[k])
                i = sliceEnd
                continue
            }

            val first = steps.first()
            val firstOfReply = messagesWithRun.add(first.messageId)
            val msg = byId[first.messageId]
            val lastStepMsgId = steps.last().messageId
            val lastPos = (i until sliceEnd).lastOrNull { isStep(items[it]) } ?: sliceEnd
            val hasTrailingText = (lastPos + 1 until sliceEnd).any {
                val trailing = items[it]
                trailing is ChatFeedItem.AssistantBlock && trailing.messageId == lastStepMsgId && trailing.block !is MarkdownBlock.AgentThought
            }
            val live = steps.any { isRunning(it) } || (byId[lastStepMsgId]?.isStreaming == true && !hasTrailingText)
            val key = "steps_${first.key}"
            val thoughtKey = "thought_${first.key}"
            val now = System.currentTimeMillis()
            val started: Long
            val ended: Long
            if (live) {
                started = startedAt.getOrPut(key) {
                    val created = msg?.createdAt ?: 0L
                    if (firstOfReply && created in 1..now) created else now
                }
                endedAt.remove(key)
                ended = 0L
            } else {
                started = startedAt[key] ?: 0L
                ended = if (started > 0) endedAt.getOrPut(key) { now } else 0L
            }
            val open = key in expandedKeys
            val thoughtOpen = thoughtKey in expandedKeys
            val insertAt = when {
                thoughtIdx >= 0 && firstStepIdx >= 0 -> minOf(thoughtIdx, firstStepIdx)
                thoughtIdx >= 0 -> thoughtIdx
                else -> firstStepIdx
            }

            for (k in i until sliceEnd) {
                val cur = items[k]
                if (k == insertAt) {
                    out.add(
                        ChatFeedItem.StepGroup(
                            id = first.key,
                            steps = steps,
                            expanded = open,
                            live = live,
                            startedAt = started,
                            endedAt = ended,
                            thought = thoughtItem,
                            thoughtExpanded = thoughtOpen
                        )
                    )
                    if (open) out.addAll(steps)
                }
                if (cur === thoughtItem || isStep(cur)) continue
                out.add(cur)
            }
            i = sliceEnd
        }
        return out
    }
}

object ChatFeedCache {
    private const val MAX_CHATS = 3
    private const val PRUNE_SLACK = 32

    private class Slot(
        val message: ChatMessage,
        val content: Int,
        val tools: Int,
        val thought: Int,
        val usage: Int,
        val items: List<ChatFeedItem>
    ) {
        @Volatile
        var warmed = 0
    }

    private class ChatSlots {
        val slots = ConcurrentHashMap<String, Slot>()
        var shownAt = 0L
    }

    private val chats = HashMap<String, ChatSlots>()
    private var showCounter = 0L
    @Volatile
    private var currentChat: String? = null

    private fun slotsFor(conversationId: String, shown: Boolean): ConcurrentHashMap<String, Slot> {
        val key = conversationId.ifBlank { "_default" }
        val dropped = ArrayList<ChatSlots>(1)
        val slots = synchronized(chats) {
            val chat = chats.getOrPut(key) { ChatSlots() }
            if (shown) {
                chat.shownAt = ++showCounter
                currentChat = key
            }
            while (chats.size > MAX_CHATS) {
                val victim = chats.entries
                    .filter { it.key != key && it.key != currentChat }
                    .minByOrNull { it.value.shownAt } ?: break
                chats.remove(victim.key)
                dropped.add(victim.value)
            }
            chat.slots
        }
        dropped.forEach { StepGroups.forget(it.slots.keys) }
        return slots
    }

    fun getOrParse(msg: ChatMessage): List<ChatFeedItem> = getOrParse(msg, slotsFor(msg.conversationId, shown = false))

    private fun getOrParse(msg: ChatMessage, slots: ConcurrentHashMap<String, Slot>): List<ChatFeedItem> =
        slotOf(msg, slots).items

    private fun slotOf(msg: ChatMessage, slots: ConcurrentHashMap<String, Slot>): Slot {
        val slot = slots[msg.id]
        if (slot != null && slot.message === msg) return slot
        val content = msg.content.hashCode()
        val tools = msg.toolCalls.hashCode()
        val thought = msg.thoughtText?.hashCode() ?: 0
        val usage = msg.tokenUsage?.hashCode() ?: 0
        if (slot != null && slot.content == content && slot.tools == tools && slot.thought == thought && slot.usage == usage) {
            return Slot(msg, content, tools, thought, usage, slot.items).also {
                it.warmed = slot.warmed
                slots[msg.id] = it
            }
        }
        return Slot(msg, content, tools, thought, usage, parse(msg)).also { slots[msg.id] = it }
    }

    private fun parse(msg: ChatMessage): List<ChatFeedItem> {
        if (ChatPerf.on) ChatPerf.parses.incrementAndGet()
        val msgItems = mutableListOf<ChatFeedItem>()
        when (msg.role) {
            MessageRole.SUMMARY -> msgItems.add(ChatFeedItem.Summary(msg))
            MessageRole.USER -> {
                if (com.example.gemini.data.jarvis.JarvisEvents.isEventMessage(msg.content)) {
                    msgItems.add(ChatFeedItem.JarvisEvent(msg))
                } else {
                    val shown = com.example.gemini.data.remote.PromptExpansion.collapse(msg.content)
                    msgItems.add(ChatFeedItem.User(if (shown === msg.content) msg else msg.copy(content = shown)))
                }
            }
            MessageRole.ASSISTANT -> {
                val durTag = if (msg.thoughtDurationMs != null && msg.thoughtDurationMs > 0) ":${msg.thoughtDurationMs}" else ""
                val contentToParse = if (!msg.thoughtText.isNullOrEmpty() && !msg.content.contains("<!-- thought") && !msg.content.contains("<thought")) {
                    "<!-- thought$durTag -->\n${msg.thoughtText}\n<!-- /thought -->\n${msg.content}"
                } else {
                    msg.content
                }
                if (contentToParse.isNotEmpty() || msg.toolCalls.isNotEmpty()) {
                    val blocks = parseMarkdownBlocks(contentToParse, msg.toolCalls).filterNot { block ->
                        block is MarkdownBlock.AgentTool &&
                            com.example.gemini.domain.chat.ToolVisibilityFilter.shouldAlwaysHideInChat(block.toolCall)
                    }
                    for (i in blocks.indices) {
                        msgItems.add(
                            ChatFeedItem.AssistantBlock(
                                messageId = msg.id,
                                blockIndex = i,
                                block = blocks[i],
                                isFirst = i == 0,
                                isLast = i == blocks.lastIndex
                            )
                        )
                    }
                    if (msg.content.isNotEmpty() && blocks.isNotEmpty()) {
                        msgItems.add(ChatFeedItem.AssistantFooter(msg))
                    }
                } else if (msg.content.isNotEmpty()) {
                    msgItems.add(ChatFeedItem.AssistantFooter(msg))
                }
            }
            else -> {}
        }
        return msgItems
    }

    private class StreamingParse(
        val messageId: String,
        val text: String,
        val toolCalls: List<com.example.gemini.domain.model.ToolCall>,
        val blocks: List<MarkdownBlock>
    )

    @Volatile
    private var lastStreamingParse: StreamingParse? = null

    private fun parseStreaming(
        messageId: String,
        text: String,
        toolCalls: List<com.example.gemini.domain.model.ToolCall>
    ): List<MarkdownBlock> {
        val last = lastStreamingParse
        if (last != null && last.messageId == messageId && last.text == text && last.toolCalls == toolCalls) {
            return last.blocks
        }
        return parseMarkdownBlocks(text, toolCalls)
            .filterNot { block ->
                block is MarkdownBlock.AgentTool &&
                    com.example.gemini.domain.chat.ToolVisibilityFilter.shouldAlwaysHideInChat(block.toolCall)
            }
            .also {
                lastStreamingParse = StreamingParse(messageId, text, toolCalls, it)
            }
    }

    fun prewarm(messages: List<ChatMessage>, windowSize: Int = 12, isDark: Boolean = true, fromId: String? = null) {
        if (messages.isEmpty()) return
        val targetMessages = if (fromId != null) {
            val idx = messages.indexOfLast { it.id == fromId }
            if (idx >= 0) messages.subList(idx, messages.size)
            else if (messages.size > windowSize) messages.takeLast(windowSize) else messages
        } else {
            if (messages.size > windowSize) messages.takeLast(windowSize) else messages
        }
        val theme = if (isDark) 2 else 1
        var slotsChat: String? = null
        var slots: ConcurrentHashMap<String, Slot>? = null
        for (msg in targetMessages) {
            if (msg.isStreaming) continue
            if (slots == null || slotsChat != msg.conversationId) {
                slotsChat = msg.conversationId
                slots = slotsFor(msg.conversationId, shown = false)
            }
            val slot = slotOf(msg, slots)
            if (slot.warmed == theme) continue
            for (item in slot.items) {
                if (item is ChatFeedItem.AssistantBlock) {
                    when (val block = item.block) {
                        is MarkdownBlock.Code -> CodeBlockCache.prewarm(block.code, block.language)
                        is MarkdownBlock.Paragraph -> MarkdownTextCache.prewarm(block.text, isDark)
                        is MarkdownBlock.Header -> MarkdownTextCache.prewarm(block.text, isDark)
                        is MarkdownBlock.Bullet -> MarkdownTextCache.prewarm(block.text, isDark)
                        is MarkdownBlock.Numbered -> MarkdownTextCache.prewarm(block.text, isDark)
                        is MarkdownBlock.Blockquote -> MarkdownTextCache.prewarm(block.text, isDark)
                        is MarkdownBlock.Task -> MarkdownTextCache.prewarm(block.text, isDark)
                        else -> {}
                    }
                }
            }
            slot.warmed = theme
        }
    }

    fun buildFeedItems(
        messages: List<ChatMessage>,
        selectedModelId: String,
        dividers: Boolean = false,
        modelName: (String) -> String = { it },
        voiceCalls: List<ChatFeedItem.VoiceCall> = emptyList(),
        /**
         * Rows start at this message (a prompt; see [FeedWindow]); messages before it are not looked at, not even parsed.
         * Null, or an id not in [messages]: the whole chat.
         */
        fromId: String? = null,
        /** The agent has older messages it did not load: the loader row goes on top too. */
        olderAbove: Boolean = false
    ): List<ChatFeedItem> {
        val from = if (fromId == null) 0 else messages.indexOfLast { it.id == fromId }.coerceAtLeast(0)
        val result = ArrayList<ChatFeedItem>((messages.size - from) * 3 + 1)
        val seenKeys = HashSet<String>()
        val chatId = messages.firstOrNull()?.conversationId
        val chatSlots = chatId?.let { slotsFor(it, shown = true) }

        fun addItem(item: ChatFeedItem) {
            if (seenKeys.add(item.key)) {
                result.add(item)
            }
        }

        var lastDay: String? = null
        var lastPromptAt = 0L
        var lastModel: String? = null
        var promptStart = -1
        var nextCall = 0

        // Deduplicate & merge adjacent thoughts in an assistant turn into a single AssistantBlock(AgentThought)
        // so both collapsed StepGroupPill and expanded steps never stack duplicate "Thought for Xs" rows.
        val turnItems = ArrayList<ChatFeedItem>()
        val turnThoughts = ArrayList<MarkdownBlock.AgentThought>()
        var turnFirstAssistantId: String? = null

        fun flushTurn() {
            val attachedWebTools = ArrayList<com.example.gemini.domain.model.ToolCall>()
            val remainingItems = ArrayList<ChatFeedItem>(turnItems.size)
            val seenImages = HashSet<String>()

            if (turnThoughts.isNotEmpty()) {
                for (item in turnItems) {
                    val tool = ((item as? ChatFeedItem.AssistantBlock)?.block as? MarkdownBlock.AgentTool)?.toolCall
                    if (tool != null && (tool.toolType == ToolType.SEARCH_WEB || tool.toolType == ToolType.READ_URL)) {
                        attachedWebTools += tool
                    } else {
                        remainingItems += item
                    }
                }
                val merged = turnThoughts.map { it.thought.trim() }.filter { it.isNotBlank() }
                    .distinct().joinToString("\n\n")
                val duration = turnThoughts.mapNotNull { it.durationMs }.filter { it > 0 }.sum().takeIf { it > 0 }
                val streaming = turnThoughts.any { it.isStreaming }
                if (merged.isNotBlank() || streaming || attachedWebTools.isNotEmpty()) {
                    val ownerId = turnFirstAssistantId ?: "turn_${result.size}"
                    addItem(
                        ChatFeedItem.AssistantBlock(
                            messageId = ownerId,
                            blockIndex = -1,
                            block = MarkdownBlock.AgentThought(
                                thought = merged.ifBlank { "Thinking..." },
                                durationMs = duration,
                                isStreaming = streaming,
                                attachedTools = attachedWebTools
                            ),
                            isFirst = true,
                            isLast = remainingItems.isEmpty()
                        )
                    )
                }
            } else {
                remainingItems.addAll(turnItems)
            }
            for (item in remainingItems) {
                val img = ((item as? ChatFeedItem.AssistantBlock)?.block as? MarkdownBlock.Image)
                if (img != null) {
                    val norm = img.url.trim().substringBefore('?').substringBefore('#')
                    val key = norm.substringAfterLast('/').ifBlank { norm }.lowercase()
                    if (key.isNotBlank() && !seenImages.add(key)) continue
                }
                addItem(item)
            }
            turnItems.clear()
            turnThoughts.clear()
            turnFirstAssistantId = null
        }

        fun routeAssistant(item: ChatFeedItem) {
            when (item) {
                is ChatFeedItem.AssistantBlock -> {
                    val block = item.block
                    if (block is MarkdownBlock.AgentThought) {
                        if (turnFirstAssistantId == null) turnFirstAssistantId = item.messageId
                        turnThoughts += block
                    } else {
                        if (turnFirstAssistantId == null) turnFirstAssistantId = item.messageId
                        turnItems += item
                    }
                }
                is ChatFeedItem.AssistantThinking -> {
                    if (turnFirstAssistantId == null) turnFirstAssistantId = item.messageId
                    turnThoughts += MarkdownBlock.AgentThought(
                        thought = item.thoughtText,
                        durationMs = item.durationMs,
                        isStreaming = item.isStreaming
                    )
                }
                is ChatFeedItem.AssistantFooter -> {
                    if (turnFirstAssistantId == null) turnFirstAssistantId = item.message.id
                    turnItems += item
                }
                is ChatFeedItem.StreamingMessage -> turnItems += item
                is ChatFeedItem.AssistantTyping -> addItem(item)
                else -> addItem(item)
            }
        }

        fun addCall(call: ChatFeedItem.VoiceCall) {
            if (dividers) {
                val day = dayKey(call.startedAt)
                if (day != lastDay) {
                    addItem(ChatFeedItem.Divider("day_$day", dayLabel(call.startedAt)))
                    lastDay = day
                }
            }
            addItem(call)
        }

        if (from == 0 && olderAbove) addItem(ChatFeedItem.OlderLoader)
        if (from > 0) {
            addItem(ChatFeedItem.OlderLoader)
            val top = messages[from]
            if (dividers && top.role == MessageRole.USER) lastDay = dayKey(top.createdAt)
            while (nextCall < voiceCalls.size && voiceCalls[nextCall].startedAt <= top.createdAt) nextCall++
        }
        for (index in from until messages.size) {
            val msg = messages[index]
            if (msg.role == MessageRole.USER) {
                flushTurn()
                while (nextCall < voiceCalls.size && voiceCalls[nextCall].startedAt <= msg.createdAt) {
                    addCall(voiceCalls[nextCall++])
                }
            }
            if (dividers && msg.role == MessageRole.USER) {
                val day = dayKey(msg.createdAt)
                if (day != lastDay) {
                    addItem(ChatFeedItem.Divider("day_$day", dayLabel(msg.createdAt)))
                    lastDay = day
                } else if (lastPromptAt > 0 && msg.createdAt - lastPromptAt >= GAP_DIVIDER_MS) {
                    addItem(ChatFeedItem.Divider("gap_${msg.id}", dayLabel(msg.createdAt)))
                }
                lastPromptAt = msg.createdAt
                promptStart = result.size
            }
            if (dividers && msg.role == MessageRole.ASSISTANT && msg.modelId != null) {
                val previous = lastModel
                if (previous != null && msg.modelId != previous) {
                    val divider = ChatFeedItem.Divider("model_${msg.id}", "Switched to ${modelName(msg.modelId)}")
                    if (seenKeys.add(divider.key)) result.add(if (promptStart >= 0) promptStart else result.size, divider)
                }
                lastModel = msg.modelId
            }
            if (msg.role == MessageRole.ASSISTANT) promptStart = -1
            if (!msg.isStreaming) {
                val parsed = getOrParse(
                    msg,
                    if (chatSlots != null && msg.conversationId == chatId) chatSlots else slotsFor(msg.conversationId, shown = false)
                )
                for (item in parsed) routeAssistant(item)
            } else {
                val hasActiveRunningTool = msg.toolCalls.any {
                    it.status == "RUNNING" || it.status == "PENDING_APPROVAL" || it.status == "AWAITING_CHOICE"
                }
                val durTag = if (msg.thoughtDurationMs != null && msg.thoughtDurationMs > 0) ":${msg.thoughtDurationMs}" else ""
                val contentToParse = if (!msg.thoughtText.isNullOrEmpty() && !msg.content.contains("<!-- thought") && !msg.content.contains("<thought")) {
                    if (msg.content.isBlank()) {
                        "<!-- thought:streaming$durTag -->\n${msg.thoughtText}"
                    } else {
                        "<!-- thought:streaming$durTag -->\n${msg.thoughtText}\n<!-- /thought -->\n${msg.content}"
                    }
                } else {
                    msg.content
                }
                if (contentToParse.isNotEmpty() || msg.toolCalls.isNotEmpty()) {
                    val blocks = parseStreaming(msg.id, contentToParse, msg.toolCalls)
                    for (i in blocks.indices) {
                        routeAssistant(
                            ChatFeedItem.AssistantBlock(
                                messageId = msg.id,
                                blockIndex = i,
                                block = blocks[i],
                                isFirst = i == 0,
                                isLast = i == blocks.lastIndex
                            )
                        )
                    }
                } else if (!hasActiveRunningTool) {
                    addItem(ChatFeedItem.AssistantTyping(msg.id, selectedModelId))
                }
            }
        }
        flushTurn()
        while (nextCall < voiceCalls.size) addCall(voiceCalls[nextCall++])

        if (chatSlots != null && chatSlots.size > messages.size - from + PRUNE_SLACK) {
            val ids = HashSet<String>((messages.size - from) * 2)
            for (index in from until messages.size) ids.add(messages[index].id)
            val gone = chatSlots.keys.filter { it !in ids }
            gone.forEach { chatSlots.remove(it) }
            StepGroups.forget(gone)
        }
        return result
    }

    fun allParsed(messages: List<ChatMessage>, fromId: String? = null): Boolean {
        if (messages.isEmpty()) return true
        val slots = synchronized(chats) { chats[messages.first().conversationId.ifBlank { "_default" }]?.slots } ?: return false
        val from = if (fromId == null) 0 else messages.indexOfLast { it.id == fromId }.coerceAtLeast(0)
        for (index in from until messages.size) {
            val m = messages[index]
            if (m.isStreaming) continue
            if (slots[m.id]?.message !== m) return false
        }
        return true
    }

    fun clear() {
        synchronized(chats) { chats.clear() }
        lastStreamingParse = null
        StepGroups.clearAll()
    }

    fun trimToCurrent() {
        val keep = currentChat
        val dropped = synchronized(chats) {
            val gone = chats.filterKeys { it != keep }
            gone.keys.forEach { chats.remove(it) }
            gone.values.toList()
        }
        dropped.forEach { StepGroups.forget(it.slots.keys) }
    }

    private fun dayKey(millis: Long): String {
        val tz = java.util.TimeZone.getDefault()
        return Math.floorDiv(millis + tz.getOffset(millis), DAY_MS).toString()
    }

    private const val DAY_MS = 24 * 60 * 60 * 1000L

    private const val GAP_DIVIDER_MS = 60 * 60 * 1000L

    private fun dayLabel(millis: Long): String {
        val locale = java.util.Locale.getDefault()
        val thisYear = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR)
        val year = java.util.Calendar.getInstance().apply { timeInMillis = millis }.get(java.util.Calendar.YEAR)
        val skeleton = (if (year == thisYear) "EEEMMMd" else "EEEMMMdyyyy") + "Hmm"
        val key = "${locale.toLanguageTag()}|$skeleton|${java.util.TimeZone.getDefault().id}"
        val format = synchronized(dayFormats) {
            dayFormats.getOrPut(key) {
                java.text.SimpleDateFormat(android.text.format.DateFormat.getBestDateTimePattern(locale, skeleton), locale)
            }
        }
        return synchronized(format) { format.format(java.util.Date(millis)) }
    }

    private val dayFormats = HashMap<String, java.text.SimpleDateFormat>()
}

class FeedInput(
    val convKey: String,
    val messages: List<ChatMessage>,
    val selectedModelId: String,
    val modelName: (String) -> String,
    val voiceCalls: List<ChatFeedItem.VoiceCall>,
    /** The message the rows start at (see [FeedWindow]); null: the whole chat. */
    val rowTopId: String? = null,
    /** The agent has older messages it did not load yet. */
    val olderOnServer: Boolean = false
)

@Immutable
class FeedSnapshot(
    val convKey: String,
    val messages: List<ChatMessage>,
    val rows: List<ChatFeedItem>
) {
    companion object {
        fun build(input: FeedInput): FeedSnapshot {
            val t = if (ChatPerf.on) System.nanoTime() else 0L
            val p = if (ChatPerf.on) ChatPerf.parses.get() else 0
            val snapshot = FeedSnapshot(
                input.convKey,
                input.messages,
                ChatFeedCache.buildFeedItems(
                    input.messages,
                    input.selectedModelId,
                    dividers = false,
                    modelName = input.modelName,
                    voiceCalls = input.voiceCalls,
                    fromId = input.rowTopId,
                    olderAbove = input.olderOnServer
                )
            )
            if (ChatPerf.on) ChatPerf.rows(input.convKey, input.messages.size, snapshot.rows.size, ChatPerf.parses.get() - p, System.nanoTime() - t)
            return snapshot
        }
    }
}
