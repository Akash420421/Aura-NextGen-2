package com.example.gemini.data.agent.apikey

import android.content.Context
import android.util.Log
import com.example.gemini.domain.model.AgentKind
import com.example.gemini.domain.model.ChatMessage
import com.example.gemini.domain.model.Conversation
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

/** Atomic JSON conversation persistence for the `API Key` tier (`filesDir/direct_api/`). */
class DirectApiChatStore(context: Context) {

    private val rootDir = File(context.applicationContext.filesDir, "direct_api")
    private val chatsDir = File(rootDir, "chats")
    private val indexFile = File(rootDir, "index.json")

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val ioLock = Any()

    init {
        rootDir.mkdirs()
        chatsDir.mkdirs()
    }

    fun listConversations(): List<Conversation> = synchronized(ioLock) {
        readIndexLocked()
            .sortedByDescending { it.updatedAt }
            .map { it.toConversation() }
    }

    fun loadMessages(conversationId: String): List<ChatMessage> = synchronized(ioLock) {
        val file = chatFile(conversationId)
        if (!file.exists()) return emptyList()
        runCatching {
            val raw = file.readText(Charsets.UTF_8)
            json.decodeFromString<StoredDirectChatFile>(raw).messages
        }.onFailure {
            Log.w(TAG, "Failed to read chat $conversationId: ${it.message}")
        }.getOrDefault(emptyList())
    }

    fun saveConversation(conversation: Conversation, messages: List<ChatMessage>) = synchronized(ioLock) {
        val existing = readIndexLocked().filterNot { it.id == conversation.id }.toMutableList()
        existing.add(
            StoredDirectConversation(
                id = conversation.id,
                title = conversation.title,
                modelId = conversation.modelId,
                createdAt = conversation.createdAt,
                updatedAt = conversation.updatedAt,
                archived = conversation.archived,
                workspaceUri = conversation.workspaceUri
            )
        )
        writeAtomic(indexFile, json.encodeToString(existing.sortedByDescending { it.updatedAt }))
        writeAtomic(chatFile(conversation.id), json.encodeToString(StoredDirectChatFile(conversation.id, messages)))
    }

    fun deleteConversation(conversationId: String) = synchronized(ioLock) {
        val remaining = readIndexLocked().filterNot { it.id == conversationId }
        writeAtomic(indexFile, json.encodeToString(remaining))
        runCatching { chatFile(conversationId).delete() }
    }

    fun forkConversation(sourceId: String, newId: String = UUID.randomUUID().toString(), title: String): Conversation? =
        synchronized(ioLock) {
            val src = readIndexLocked().find { it.id == sourceId } ?: return null
            val now = System.currentTimeMillis()
            val msgs = loadMessages(sourceId).map { it.copy(conversationId = newId, isStreaming = false) }
            val forked = Conversation(
                id = newId,
                title = title,
                modelId = src.modelId,
                sessionId = newId,
                workspaceUri = src.workspaceUri,
                createdAt = now,
                updatedAt = now,
                archived = false,
                agent = AgentKind.API_KEY
            )
            saveConversation(forked, msgs)
            forked
        }

    fun renameConversation(conversationId: String, newTitle: String): Boolean = synchronized(ioLock) {
        val clean = newTitle.trim().ifBlank { return false }
        val index = readIndexLocked()
        if (index.none { it.id == conversationId }) return false
        val updated = index.map { if (it.id == conversationId) it.copy(title = clean) else it }
        writeAtomic(indexFile, json.encodeToString(updated))
        true
    }

    fun setArchived(conversationId: String, archived: Boolean): Boolean = synchronized(ioLock) {
        val index = readIndexLocked()
        if (index.none { it.id == conversationId }) return false
        val updated = index.map { if (it.id == conversationId) it.copy(archived = archived) else it }
        writeAtomic(indexFile, json.encodeToString(updated))
        true
    }

    private fun readIndexLocked(): List<StoredDirectConversation> {
        if (!indexFile.exists()) return emptyList()
        return runCatching {
            json.decodeFromString<List<StoredDirectConversation>>(indexFile.readText(Charsets.UTF_8))
        }.onFailure {
            Log.w(TAG, "Failed to parse index.json: ${it.message}")
        }.getOrDefault(emptyList())
    }

    private fun writeAtomic(target: File, content: String) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(content, Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            target.writeText(content, Charsets.UTF_8)
            tmp.delete()
        }
    }

    private fun chatFile(conversationId: String): File {
        val safeName = conversationId.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        return File(chatsDir, "$safeName.json")
    }

    private fun StoredDirectConversation.toConversation(): Conversation = Conversation(
        id = id,
        title = title,
        modelId = modelId,
        sessionId = id,
        workspaceUri = workspaceUri,
        createdAt = createdAt,
        updatedAt = updatedAt,
        archived = archived,
        agent = AgentKind.API_KEY
    )

    companion object {
        private const val TAG = "DirectApiChatStore"
    }
}
