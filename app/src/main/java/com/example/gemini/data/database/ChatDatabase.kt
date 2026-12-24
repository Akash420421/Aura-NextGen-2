package com.example.gemini.data.database

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import com.example.gemini.domain.model.ChatMessage
import com.example.gemini.domain.model.Conversation
import com.example.gemini.domain.model.MessageRole
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * ChatDatabase: Android SQLite single-source-of-truth database for Aura chat & voice sessions.
 * Persists session metadata and full conversation history across app restarts.
 */
class ChatDatabase private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DATABASE_NAME, null, DATABASE_VERSION) {

    companion object {
        private const val TAG = "ChatDatabase"
        private const val DATABASE_NAME = "aura_chat.db"
        private const val DATABASE_VERSION = 5

        private const val TABLE_SESSIONS = "sessions"
        private const val COL_SESSION_ID = "id"
        private const val COL_SESSION_TITLE = "title"
        private const val COL_SESSION_TYPE = "session_type"
        private const val COL_SESSION_AGENT = "agent"
        private const val COL_CUSTOM_TITLE = "custom_title"
        private const val COL_SESSION_CREATED_AT = "created_at"
        private const val COL_SESSION_UPDATED_AT = "updated_at"
        private const val COL_SESSION_ARCHIVED = "archived"
        private const val COL_SESSION_PROJECT_NAME = "project_name"
        private const val COL_SESSION_PROJECT_TYPE = "project_type"
        private const val COL_SESSION_PROJECT_PATH = "project_path"
        private const val COL_SESSION_SUMMARY = "summary"
        private const val COL_SESSION_LAST_ACTIVE_AT = "last_active_at"

        private const val TABLE_MESSAGES = "messages"
        private const val COL_MSG_ID = "id"
        private const val COL_MSG_CONV_ID = "conversation_id"
        private const val COL_MSG_ROLE = "role"
        private const val COL_MSG_CONTENT = "content"
        private const val COL_MSG_VIA_VOICE = "via_voice"
        private const val COL_MSG_CREATED_AT = "created_at"
        private const val COL_MSG_UPDATED_AT = "updated_at"

        @Volatile
        private var instance: ChatDatabase? = null

        fun getInstance(context: Context): ChatDatabase {
            return instance ?: synchronized(this) {
                instance ?: ChatDatabase(context.applicationContext).also { instance = it }
            }
        }
    }

    data class SessionMetadata(
        val id: String,
        val title: String,
        val sessionType: String = com.example.gemini.domain.model.SessionClassification.SESSION_TYPE_CHAT,
        val projectName: String = "",
        val projectType: String = "",
        val projectPath: String = "",
        val summary: String = "",
        val createdAt: Long = System.currentTimeMillis(),
        val updatedAt: Long = System.currentTimeMillis(),
        val lastActiveAt: Long = updatedAt,
        val archived: Boolean = false,
        val hasCustomTitle: Boolean = false,
        val agent: String = "AGY"
    ) {
        fun toConversation(): Conversation {
            val resolvedAgent = com.example.gemini.domain.model.AgentKind.fromStoredName(agent)
                ?: com.example.gemini.domain.model.AgentKind.AGY
            return Conversation(
                id = id,
                title = title,
                createdAt = createdAt,
                updatedAt = updatedAt,
                archived = archived,
                summary = summary.ifBlank { null },
                workspaceUri = projectPath,
                agent = resolvedAgent,
                sessionType = com.example.gemini.domain.model.SessionClassification.normalizeSessionType(sessionType),
                hasCustomTitle = hasCustomTitle
            )
        }
    }

    private val dbScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _sessions = MutableStateFlow<List<Conversation>>(emptyList())
    val sessions: StateFlow<List<Conversation>> = _sessions.asStateFlow()

    init {
        reloadSessions()
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_SESSIONS (
                $COL_SESSION_ID TEXT PRIMARY KEY,
                $COL_SESSION_TITLE TEXT NOT NULL,
                $COL_SESSION_TYPE TEXT NOT NULL DEFAULT 'CHAT',
                $COL_SESSION_CREATED_AT INTEGER NOT NULL,
                $COL_SESSION_UPDATED_AT INTEGER NOT NULL,
                $COL_SESSION_ARCHIVED INTEGER NOT NULL DEFAULT 0,
                $COL_SESSION_PROJECT_NAME TEXT NOT NULL DEFAULT '',
                $COL_SESSION_PROJECT_TYPE TEXT NOT NULL DEFAULT '',
                $COL_SESSION_PROJECT_PATH TEXT NOT NULL DEFAULT '',
                $COL_SESSION_SUMMARY TEXT NOT NULL DEFAULT '',
                $COL_SESSION_LAST_ACTIVE_AT INTEGER NOT NULL DEFAULT 0,
                $COL_CUSTOM_TITLE INTEGER NOT NULL DEFAULT 0,
                $COL_SESSION_AGENT TEXT NOT NULL DEFAULT 'AGY'
            );
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_MESSAGES (
                $COL_MSG_ID TEXT PRIMARY KEY,
                $COL_MSG_CONV_ID TEXT NOT NULL,
                $COL_MSG_ROLE TEXT NOT NULL,
                $COL_MSG_CONTENT TEXT NOT NULL,
                $COL_MSG_VIA_VOICE INTEGER NOT NULL DEFAULT 1,
                $COL_MSG_CREATED_AT INTEGER NOT NULL,
                $COL_MSG_UPDATED_AT INTEGER NOT NULL
            );
            """.trimIndent()
        )

        db.execSQL("CREATE INDEX IF NOT EXISTS idx_messages_conv_id ON $TABLE_MESSAGES($COL_MSG_CONV_ID);")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_sessions_last_active ON $TABLE_SESSIONS($COL_SESSION_LAST_ACTIVE_AT DESC);")
        Log.i(TAG, "ChatDatabase initialized schema v$DATABASE_VERSION successfully.")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            val migrations = listOf(
                "ALTER TABLE $TABLE_SESSIONS ADD COLUMN $COL_SESSION_PROJECT_NAME TEXT NOT NULL DEFAULT ''",
                "ALTER TABLE $TABLE_SESSIONS ADD COLUMN $COL_SESSION_PROJECT_TYPE TEXT NOT NULL DEFAULT ''",
                "ALTER TABLE $TABLE_SESSIONS ADD COLUMN $COL_SESSION_PROJECT_PATH TEXT NOT NULL DEFAULT ''",
                "ALTER TABLE $TABLE_SESSIONS ADD COLUMN $COL_SESSION_SUMMARY TEXT NOT NULL DEFAULT ''",
                "ALTER TABLE $TABLE_SESSIONS ADD COLUMN $COL_SESSION_LAST_ACTIVE_AT INTEGER NOT NULL DEFAULT 0",
                "UPDATE $TABLE_SESSIONS SET $COL_SESSION_LAST_ACTIVE_AT = $COL_SESSION_UPDATED_AT WHERE $COL_SESSION_LAST_ACTIVE_AT = 0",
                "CREATE INDEX IF NOT EXISTS idx_sessions_last_active ON $TABLE_SESSIONS($COL_SESSION_LAST_ACTIVE_AT DESC)"
            )
            for (sql in migrations) {
                runCatching { db.execSQL(sql) }.onFailure { e ->
                    Log.w(TAG, "Migration step skipped/already applied ($sql): ${e.message}")
                }
            }
            Log.i(TAG, "ChatDatabase migrated cleanly from v$oldVersion to v2.")
        }
        if (oldVersion < 3) {
            val v3Migrations = listOf(
                "ALTER TABLE $TABLE_SESSIONS ADD COLUMN $COL_CUSTOM_TITLE INTEGER NOT NULL DEFAULT 0",
                // Conservatively repair legacy v2 rows misclassified as VOICE due to old default:
                // keep VOICE only when via_voice=1 history or legacy "Voice Session..." prefix exists.
                """
                UPDATE $TABLE_SESSIONS
                SET $COL_SESSION_TYPE = 'CHAT'
                WHERE UPPER($COL_SESSION_TYPE) = 'VOICE'
                  AND NOT EXISTS (
                      SELECT 1 FROM $TABLE_MESSAGES m
                      WHERE m.$COL_MSG_CONV_ID = $TABLE_SESSIONS.$COL_SESSION_ID
                        AND m.$COL_MSG_VIA_VOICE = 1
                  )
                  AND $COL_SESSION_TITLE NOT LIKE 'Voice Session%'
                """.trimIndent()
            )
            for (sql in v3Migrations) {
                runCatching { db.execSQL(sql) }.onFailure { e ->
                    Log.w(TAG, "v3 migration step skipped/already applied: ${e.message}")
                }
            }
            Log.i(TAG, "ChatDatabase migrated cleanly from v$oldVersion to v$newVersion.")
        }
        if (oldVersion < 4) {
            runCatching {
                db.execSQL("ALTER TABLE $TABLE_SESSIONS ADD COLUMN $COL_SESSION_AGENT TEXT NOT NULL DEFAULT 'AGY'")
            }.onFailure { e ->
                Log.w(TAG, "v4 migration step skipped/already applied: ${e.message}")
            }
            Log.i(TAG, "ChatDatabase migrated cleanly from v$oldVersion to v$newVersion (added $COL_SESSION_AGENT).")
        }
        if (oldVersion < 5) {
            val removedAgents = "'SEARCH', 'AI_STUDIO', 'AISTUDIO'"
            runCatching {
                db.execSQL(
                    "DELETE FROM $TABLE_MESSAGES WHERE $COL_MSG_CONV_ID IN (SELECT $COL_SESSION_ID FROM $TABLE_SESSIONS WHERE UPPER($COL_SESSION_AGENT) IN ($removedAgents) OR $COL_SESSION_ID IN ('search-main', 'aistudio-main'))"
                )
                db.execSQL(
                    "DELETE FROM $TABLE_SESSIONS WHERE UPPER($COL_SESSION_AGENT) IN ($removedAgents) OR $COL_SESSION_ID IN ('search-main', 'aistudio-main')"
                )
            }.onFailure { e ->
                Log.w(TAG, "v5 removed-agent cleanup skipped: ${e.message}")
            }
            Log.i(TAG, "ChatDatabase migrated cleanly from v$oldVersion to v$newVersion (purged SEARCH/AI_STUDIO sessions).")
        }
    }

    fun reloadSessions() {
        dbScope.launch {
            val list = queryAllSessionsInternal()
            _sessions.value = list
        }
    }

    suspend fun getAllSessions(): List<Conversation> = withContext(Dispatchers.IO) {
        queryAllSessionsInternal()
    }

    private fun readMetadataFromCursor(c: android.database.Cursor): SessionMetadata {
        fun safeString(col: String): String {
            val idx = c.getColumnIndex(col)
            return if (idx >= 0 && !c.isNull(idx)) c.getString(idx).orEmpty() else ""
        }
        fun safeLong(col: String, fallback: Long = 0L): Long {
            val idx = c.getColumnIndex(col)
            return if (idx >= 0 && !c.isNull(idx)) c.getLong(idx) else fallback
        }
        fun safeInt(col: String, fallback: Int = 0): Int {
            val idx = c.getColumnIndex(col)
            return if (idx >= 0 && !c.isNull(idx)) c.getInt(idx) else fallback
        }
        val updatedAt = safeLong(COL_SESSION_UPDATED_AT, System.currentTimeMillis())
        val lastActiveAt = safeLong(COL_SESSION_LAST_ACTIVE_AT, updatedAt).let { if (it <= 0L) updatedAt else it }
        return SessionMetadata(
            id = safeString(COL_SESSION_ID),
            title = safeString(COL_SESSION_TITLE).ifBlank { "Untitled Chat" },
            sessionType = com.example.gemini.domain.model.SessionClassification.normalizeSessionType(safeString(COL_SESSION_TYPE)),
            projectName = safeString(COL_SESSION_PROJECT_NAME),
            projectType = safeString(COL_SESSION_PROJECT_TYPE),
            projectPath = safeString(COL_SESSION_PROJECT_PATH),
            summary = safeString(COL_SESSION_SUMMARY),
            createdAt = safeLong(COL_SESSION_CREATED_AT, updatedAt),
            updatedAt = updatedAt,
            lastActiveAt = lastActiveAt,
            archived = safeInt(COL_SESSION_ARCHIVED, 0) == 1,
            hasCustomTitle = safeInt(COL_CUSTOM_TITLE, 0) == 1,
            agent = safeString(COL_SESSION_AGENT).trim().uppercase(java.util.Locale.ROOT).ifBlank { "AGY" }
        )
    }

    private fun queryAllSessionsInternal(): List<Conversation> {
        return queryAllMetadataInternal().map { it.toConversation() }
    }

    private fun queryAllMetadataInternal(limit: Int? = null): List<SessionMetadata> {
        val list = mutableListOf<SessionMetadata>()
        val db = readableDatabase
        val cursor = db.query(
            TABLE_SESSIONS,
            null,
            null,
            null,
            null,
            null,
            "MAX($COL_SESSION_LAST_ACTIVE_AT, $COL_SESSION_UPDATED_AT) DESC",
            limit?.toString()
        )
        cursor.use { c ->
            while (c.moveToNext()) {
                list.add(readMetadataFromCursor(c))
            }
        }
        return list
    }

    suspend fun getRecentSessionsWithMetadata(limit: Int = 15): List<SessionMetadata> = withContext(Dispatchers.IO) {
        queryAllMetadataInternal(limit.coerceIn(1, 50))
    }

    /**
     * Searches saved sessions by title, project_name, project_type, project_path, summary,
     * and full message text content.
     */
    suspend fun searchSessions(query: String?, limit: Int = 15): List<SessionMetadata> = withContext(Dispatchers.IO) {
        val bounded = limit.coerceIn(1, 50)
        val clean = query?.trim().orEmpty()
        if (clean.isBlank()) {
            return@withContext queryAllMetadataInternal(bounded)
        }
        val like = "%$clean%"
        val db = readableDatabase
        val list = mutableListOf<SessionMetadata>()
        val sql = """
            SELECT DISTINCT s.* FROM $TABLE_SESSIONS s
            LEFT JOIN $TABLE_MESSAGES m ON s.$COL_SESSION_ID = m.$COL_MSG_CONV_ID
            WHERE s.$COL_SESSION_TITLE LIKE ? COLLATE NOCASE
               OR s.$COL_SESSION_PROJECT_NAME LIKE ? COLLATE NOCASE
               OR s.$COL_SESSION_PROJECT_TYPE LIKE ? COLLATE NOCASE
               OR s.$COL_SESSION_PROJECT_PATH LIKE ? COLLATE NOCASE
               OR s.$COL_SESSION_SUMMARY LIKE ? COLLATE NOCASE
               OR m.$COL_MSG_CONTENT LIKE ? COLLATE NOCASE
            ORDER BY MAX(s.$COL_SESSION_LAST_ACTIVE_AT, s.$COL_SESSION_UPDATED_AT) DESC
            LIMIT ?
        """.trimIndent()
        val cursor = db.rawQuery(sql, arrayOf(like, like, like, like, like, like, bounded.toString()))
        cursor.use { c ->
            while (c.moveToNext()) {
                list.add(readMetadataFromCursor(c))
            }
        }
        list
    }

    /**
     * Token-based session search across metadata + stored message bodies (e.g. hints like
     * ["video", "banane"] or ["cat", "image"]), returning up to [limit] matching candidates.
     */
    suspend fun searchSessionsByTokens(tokens: List<String>, limit: Int = 25): List<SessionMetadata> =
        searchSessionsByTokensWithHits(tokens, limit).map { it.first }

    /**
     * Token-based session search across metadata + stored message bodies, ordered by match_hits
     * first (title/summary bonus + distinct matching messages) and recency second.
     */
    suspend fun searchSessionsByTokensWithHits(
        tokens: List<String>,
        limit: Int = 25
    ): List<Pair<SessionMetadata, Int>> = withContext(Dispatchers.IO) {
        val cleanTokens = tokens.map { it.trim() }.filter { it.length >= 2 }.distinct().take(6)
        if (cleanTokens.isEmpty()) return@withContext emptyList()
        val bounded = limit.coerceIn(1, 50)
        val db = readableDatabase
        val perTokenClauses = mutableListOf<String>()
        val args = mutableListOf<String>()
        for (tok in cleanTokens) {
            val like = "%$tok%"
            perTokenClauses += "(" +
                "s.$COL_SESSION_TITLE LIKE ? COLLATE NOCASE OR " +
                "s.$COL_SESSION_PROJECT_NAME LIKE ? COLLATE NOCASE OR " +
                "s.$COL_SESSION_SUMMARY LIKE ? COLLATE NOCASE OR " +
                "m.$COL_MSG_CONTENT LIKE ? COLLATE NOCASE" +
                ")"
            repeat(4) { args.add(like) }
        }
        val sql = """
            SELECT s.*, COUNT(DISTINCT m.$COL_MSG_ID) AS match_hits
            FROM $TABLE_SESSIONS s
            LEFT JOIN $TABLE_MESSAGES m ON s.$COL_SESSION_ID = m.$COL_MSG_CONV_ID
            WHERE ${perTokenClauses.joinToString(" OR ")}
            GROUP BY s.$COL_SESSION_ID
            ORDER BY match_hits DESC, MAX(s.$COL_SESSION_LAST_ACTIVE_AT, s.$COL_SESSION_UPDATED_AT) DESC
            LIMIT ?
        """.trimIndent()
        args.add(bounded.toString())
        val list = mutableListOf<Pair<SessionMetadata, Int>>()
        val cursor = db.rawQuery(sql, args.toTypedArray())
        cursor.use { c ->
            val hitsIdx = c.getColumnIndex("match_hits")
            while (c.moveToNext()) {
                val hits = if (hitsIdx >= 0 && !c.isNull(hitsIdx)) c.getInt(hitsIdx) else 0
                list.add(readMetadataFromCursor(c) to hits)
            }
        }
        list
    }

    suspend fun getSessionMetadata(id: String): SessionMetadata? = withContext(Dispatchers.IO) {
        val db = readableDatabase
        val cursor = db.query(
            TABLE_SESSIONS,
            null,
            "$COL_SESSION_ID = ?",
            arrayOf(id),
            null,
            null,
            null
        )
        cursor.use { c ->
            if (c.moveToFirst()) readMetadataFromCursor(c) else null
        }
    }

    suspend fun hasSession(id: String): Boolean = withContext(Dispatchers.IO) {
        val db = readableDatabase
        val cursor = db.rawQuery("SELECT 1 FROM $TABLE_SESSIONS WHERE $COL_SESSION_ID = ? LIMIT 1", arrayOf(id))
        cursor.use { it.moveToFirst() }
    }

    suspend fun getSession(id: String): Conversation? = getSessionMetadata(id)?.toConversation()

    suspend fun upsertSession(conv: Conversation, sessionType: String? = null) = withContext(Dispatchers.IO) {
        val existing = getSessionMetadata(conv.id)
        val db = writableDatabase
        val resolvedSessionType = com.example.gemini.domain.model.SessionClassification.normalizeSessionType(
            sessionType ?: conv.sessionType.takeIf { it.isNotBlank() } ?: existing?.sessionType
        )
        val resolvedCustomTitle = conv.hasCustomTitle || (existing?.hasCustomTitle == true)
        val resolvedTitle = when {
            existing?.hasCustomTitle == true && !conv.hasCustomTitle -> existing.title
            conv.title.isNotBlank() -> conv.title
            else -> existing?.title ?: "Untitled Chat"
        }
        val inferredPath = conv.workspaceUri.ifBlank { existing?.projectPath.orEmpty() }
        val inferredProjectName = existing?.projectName?.takeIf { it.isNotBlank() }
            ?: inferredPath.removePrefix("file://").trimEnd('/').substringAfterLast('/').takeIf { it.isNotBlank() }
            ?: ""
        val now = System.currentTimeMillis()
        val values = ContentValues().apply {
            put(COL_SESSION_ID, conv.id)
            put(COL_SESSION_TITLE, resolvedTitle)
            put(COL_SESSION_TYPE, resolvedSessionType)
            put(COL_SESSION_CREATED_AT, conv.createdAt)
            put(COL_SESSION_UPDATED_AT, conv.updatedAt)
            put(COL_SESSION_ARCHIVED, if (conv.archived) 1 else 0)
            put(COL_SESSION_PROJECT_NAME, inferredProjectName)
            put(COL_SESSION_PROJECT_TYPE, existing?.projectType.orEmpty())
            put(COL_SESSION_PROJECT_PATH, inferredPath)
            put(COL_SESSION_SUMMARY, conv.summary?.takeIf { it.isNotBlank() } ?: existing?.summary.orEmpty())
            put(COL_SESSION_LAST_ACTIVE_AT, maxOf(conv.updatedAt, existing?.lastActiveAt ?: 0L, now))
            put(COL_CUSTOM_TITLE, if (resolvedCustomTitle) 1 else 0)
            put(COL_SESSION_AGENT, conv.agent.name)
        }
        db.insertWithOnConflict(TABLE_SESSIONS, null, values, SQLiteDatabase.CONFLICT_REPLACE)
        reloadSessions()
    }

    suspend fun updateSessionMetadata(
        sessionId: String,
        title: String? = null,
        sessionType: String? = null,
        projectName: String? = null,
        projectType: String? = null,
        projectPath: String? = null,
        summary: String? = null,
        lastActiveAt: Long = System.currentTimeMillis(),
        customTitle: Boolean? = null,
        agent: String? = null
    ) = withContext(Dispatchers.IO) {
        if (sessionId.isBlank()) return@withContext
        val existing = getSessionMetadata(sessionId)
        val db = writableDatabase
        val resolvedCustomTitle = customTitle ?: (existing?.hasCustomTitle == true)
        val resolvedTitle = when {
            existing?.hasCustomTitle == true && customTitle != true && customTitle != false -> existing.title
            else -> title?.takeIf { it.isNotBlank() } ?: existing?.title ?: "Untitled Chat"
        }
        val resolvedSessionType = com.example.gemini.domain.model.SessionClassification.normalizeSessionType(
            sessionType ?: existing?.sessionType
        )
        val resolvedPath = projectPath?.takeIf { it.isNotBlank() } ?: existing?.projectPath.orEmpty()
        val resolvedProjectName = projectName?.takeIf { it.isNotBlank() }
            ?: existing?.projectName?.takeIf { it.isNotBlank() }
            ?: resolvedPath.removePrefix("file://").trimEnd('/').substringAfterLast('/').takeIf { it.isNotBlank() }
            ?: ""
        val resolvedAgent = agent?.trim()?.takeIf { it.isNotBlank() }?.uppercase(java.util.Locale.ROOT)
            ?: existing?.agent?.trim()?.takeIf { it.isNotBlank() }?.uppercase(java.util.Locale.ROOT)
            ?: "AGY"
        val values = ContentValues().apply {
            put(COL_SESSION_ID, sessionId)
            put(COL_SESSION_TITLE, resolvedTitle)
            put(COL_SESSION_TYPE, resolvedSessionType)
            put(COL_SESSION_CREATED_AT, existing?.createdAt ?: lastActiveAt)
            put(COL_SESSION_UPDATED_AT, maxOf(existing?.updatedAt ?: 0L, lastActiveAt))
            put(COL_SESSION_ARCHIVED, if (existing?.archived == true) 1 else 0)
            put(COL_SESSION_PROJECT_NAME, resolvedProjectName)
            put(COL_SESSION_PROJECT_TYPE, projectType?.takeIf { it.isNotBlank() } ?: existing?.projectType.orEmpty())
            put(COL_SESSION_PROJECT_PATH, resolvedPath)
            put(COL_SESSION_SUMMARY, summary?.takeIf { it.isNotBlank() } ?: existing?.summary.orEmpty())
            put(COL_SESSION_LAST_ACTIVE_AT, lastActiveAt)
            put(COL_CUSTOM_TITLE, if (resolvedCustomTitle) 1 else 0)
            put(COL_SESSION_AGENT, resolvedAgent)
        }
        db.insertWithOnConflict(TABLE_SESSIONS, null, values, SQLiteDatabase.CONFLICT_REPLACE)
        reloadSessions()
    }

    suspend fun saveCustomTitle(
        sessionId: String,
        title: String,
        sessionType: String = com.example.gemini.domain.model.SessionClassification.SESSION_TYPE_CHAT
    ) {
        updateSessionMetadata(
            sessionId = sessionId,
            title = title,
            sessionType = sessionType,
            customTitle = true
        )
    }

    suspend fun revertCustomTitle(
        sessionId: String,
        title: String?,
        hadCustomTitle: Boolean,
        sessionType: String = com.example.gemini.domain.model.SessionClassification.SESSION_TYPE_CHAT
    ) = withContext(Dispatchers.IO) {
        if (sessionId.isBlank()) return@withContext
        val existing = getSessionMetadata(sessionId) ?: return@withContext
        updateSessionMetadata(
            sessionId = sessionId,
            title = title?.takeIf { it.isNotBlank() } ?: existing.title,
            sessionType = sessionType,
            customTitle = hadCustomTitle
        )
    }

    suspend fun updateSessionTimestamp(sessionId: String, timestamp: Long = System.currentTimeMillis()) = withContext(Dispatchers.IO) {
        val db = writableDatabase
        val values = ContentValues().apply {
            put(COL_SESSION_UPDATED_AT, timestamp)
            put(COL_SESSION_LAST_ACTIVE_AT, timestamp)
        }
        db.update(TABLE_SESSIONS, values, "$COL_SESSION_ID = ?", arrayOf(sessionId))
        reloadSessions()
    }

    suspend fun deleteMessage(messageId: String) = withContext(Dispatchers.IO) {
        if (messageId.isBlank()) return@withContext
        val db = writableDatabase
        db.delete(TABLE_MESSAGES, "$COL_MSG_ID = ?", arrayOf(messageId))
    }

    suspend fun deleteSession(sessionId: String) = withContext(Dispatchers.IO) {
        val db = writableDatabase
        db.delete(TABLE_MESSAGES, "$COL_MSG_CONV_ID = ?", arrayOf(sessionId))
        db.delete(TABLE_SESSIONS, "$COL_SESSION_ID = ?", arrayOf(sessionId))
        reloadSessions()
    }

    suspend fun getMessages(conversationId: String): List<ChatMessage> = withContext(Dispatchers.IO) {
        val list = mutableListOf<ChatMessage>()
        val db = readableDatabase
        val cursor = db.query(
            TABLE_MESSAGES,
            null,
            "$COL_MSG_CONV_ID = ?",
            arrayOf(conversationId),
            null,
            null,
            "$COL_MSG_CREATED_AT ASC"
        )
        cursor.use { c ->
            val idIdx = c.getColumnIndex(COL_MSG_ID)
            val convIdIdx = c.getColumnIndex(COL_MSG_CONV_ID)
            val roleIdx = c.getColumnIndex(COL_MSG_ROLE)
            val contentIdx = c.getColumnIndex(COL_MSG_CONTENT)
            val viaVoiceIdx = c.getColumnIndex(COL_MSG_VIA_VOICE)
            val createdIdx = c.getColumnIndex(COL_MSG_CREATED_AT)

            while (c.moveToNext()) {
                val id = c.getString(idIdx)
                val convId = c.getString(convIdIdx)
                val roleStr = c.getString(roleIdx)
                val content = c.getString(contentIdx)
                val viaVoice = c.getInt(viaVoiceIdx) == 1
                val createdAt = c.getLong(createdIdx)

                val role = if (roleStr.equals("user", ignoreCase = true)) MessageRole.USER else MessageRole.ASSISTANT
                list.add(
                    ChatMessage(
                        id = id,
                        conversationId = convId,
                        role = role,
                        content = content,
                        viaVoice = viaVoice,
                        createdAt = createdAt
                    )
                )
            }
        }
        list
    }

    /**
     * Returns recent assistant messages across ALL saved sessions that contain markdown images or data URIs,
     * enabling Drawer -> Images gallery to auto-sync every AI-generated image across chats.
     */
    suspend fun getAllAssistantImageMessages(limit: Int = 400): List<ChatMessage> = withContext(Dispatchers.IO) {
        val list = mutableListOf<ChatMessage>()
        val db = readableDatabase
        val sql = """
            SELECT * FROM $TABLE_MESSAGES
            WHERE LOWER($COL_MSG_ROLE) != 'user'
              AND (
                $COL_MSG_CONTENT LIKE '%![%'
                OR $COL_MSG_CONTENT LIKE '%data:image/%'
                OR LOWER($COL_MSG_CONTENT) LIKE '%.png%'
                OR LOWER($COL_MSG_CONTENT) LIKE '%.jpg%'
                OR LOWER($COL_MSG_CONTENT) LIKE '%.jpeg%'
                OR LOWER($COL_MSG_CONTENT) LIKE '%.webp%'
              )
            ORDER BY $COL_MSG_CREATED_AT DESC
            LIMIT ?
        """.trimIndent()
        val cursor = db.rawQuery(sql, arrayOf(limit.coerceIn(1, 1000).toString()))
        cursor.use { c ->
            val idIdx = c.getColumnIndex(COL_MSG_ID)
            val convIdIdx = c.getColumnIndex(COL_MSG_CONV_ID)
            val roleIdx = c.getColumnIndex(COL_MSG_ROLE)
            val contentIdx = c.getColumnIndex(COL_MSG_CONTENT)
            val viaVoiceIdx = c.getColumnIndex(COL_MSG_VIA_VOICE)
            val createdIdx = c.getColumnIndex(COL_MSG_CREATED_AT)
            while (c.moveToNext()) {
                val roleStr = c.getString(roleIdx)
                list.add(
                    ChatMessage(
                        id = c.getString(idIdx),
                        conversationId = c.getString(convIdIdx),
                        role = if (roleStr.equals("user", ignoreCase = true)) MessageRole.USER else MessageRole.ASSISTANT,
                        content = c.getString(contentIdx),
                        viaVoice = c.getInt(viaVoiceIdx) == 1,
                        createdAt = c.getLong(createdIdx)
                    )
                )
            }
        }
        list
    }

    suspend fun upsertMessage(message: ChatMessage) = withContext(Dispatchers.IO) {
        if (message.content.isBlank()) return@withContext
        val now = System.currentTimeMillis()
        val db = writableDatabase
        val values = ContentValues().apply {
            put(COL_MSG_ID, message.id)
            put(COL_MSG_CONV_ID, message.conversationId)
            put(COL_MSG_ROLE, if (message.role == MessageRole.USER) "user" else "assistant")
            put(COL_MSG_CONTENT, message.content)
            put(COL_MSG_VIA_VOICE, if (message.viaVoice) 1 else 0)
            put(COL_MSG_CREATED_AT, message.createdAt)
            put(COL_MSG_UPDATED_AT, now)
        }
        db.insertWithOnConflict(TABLE_MESSAGES, null, values, SQLiteDatabase.CONFLICT_REPLACE)

        // Keep session updated timestamp fresh so it floats to the top of drawer
        val sessionValues = ContentValues().apply {
            put(COL_SESSION_UPDATED_AT, now)
            put(COL_SESSION_LAST_ACTIVE_AT, now)
        }
        db.update(TABLE_SESSIONS, sessionValues, "$COL_SESSION_ID = ?", arrayOf(message.conversationId))
        reloadSessions()
    }
}
