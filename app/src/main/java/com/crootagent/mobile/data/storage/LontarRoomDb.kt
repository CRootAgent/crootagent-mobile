package com.crootagent.mobile.data.storage

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.crootagent.mobile.data.model.ChatMessage
import com.crootagent.mobile.data.model.ChatSession
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken

@Entity(tableName = "sessions_snapshot")
data class SessionSnapshotEntity(
    @PrimaryKey val id: String = "default",
    val activeSessionId: String,
    val sessionsJson: String,
    val updatedAtMillis: Long
)

@Entity(tableName = "app_meta")
data class AppMetaEntity(
    @PrimaryKey val key: String,
    val value: String
)

@Entity(tableName = "chat_sessions")
data class SessionEntity(
    @PrimaryKey val id: String,
    val title: String,
    val providerId: String,
    val isPinned: Boolean,
    val draftText: String,
    val updatedAt: Long,
    val position: Int
)

@Entity(
    tableName = "chat_messages",
    indices = [Index(value = ["sessionId"])]
)
data class MessageEntity(
    @PrimaryKey val rowKey: String,
    val messageId: String,
    val sessionId: String,
    val position: Int,
    val role: String,
    val content: String,
    val thinking: String,
    val model: String?,
    val usedProviderId: String?,
    val usedModelId: String?,
    val failedOverFrom: String?,
    val promptTokens: Int,
    val completionTokens: Int,
    val totalTokens: Int,
    val isTokenEstimated: Boolean,
    val durationMs: Long,
    val attachmentNamesJson: String,
    val attachmentContext: String,
    val timestamp: Long,
    val isUiNotice: Boolean
)

@Dao
interface SessionSnapshotDao {
    @Query("SELECT * FROM sessions_snapshot WHERE id = 'default' LIMIT 1")
    fun getSnapshot(): SessionSnapshotEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun upsert(entity: SessionSnapshotEntity)

    @Query("DELETE FROM sessions_snapshot")
    fun clearAll()
}

@Dao
interface NormalizedSessionDao {
    @Query("SELECT value FROM app_meta WHERE `key` = 'active_session_id' LIMIT 1")
    fun getActiveSessionId(): String?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun upsertMeta(meta: AppMetaEntity)

    @Query("SELECT * FROM chat_sessions ORDER BY position ASC")
    fun getAllSessions(): List<SessionEntity>

    @Query("SELECT * FROM chat_messages WHERE sessionId = :sessionId ORDER BY position ASC")
    fun getMessagesForSession(sessionId: String): List<MessageEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertSessions(sessions: List<SessionEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertMessages(messages: List<MessageEntity>)

    @Query("DELETE FROM chat_messages")
    fun deleteAllMessages()

    @Query("DELETE FROM chat_sessions")
    fun deleteAllSessions()

    @Query("DELETE FROM app_meta")
    fun deleteAllMeta()

    @Transaction
    fun replaceSnapshot(
        activeSessionId: String,
        sessions: List<SessionEntity>,
        messages: List<MessageEntity>
    ) {
        deleteAllMessages()
        deleteAllSessions()
        upsertMeta(AppMetaEntity("active_session_id", activeSessionId))
        if (sessions.isNotEmpty()) insertSessions(sessions)
        if (messages.isNotEmpty()) insertMessages(messages)
    }

    @Transaction
    fun clearNormalized() {
        deleteAllMessages()
        deleteAllSessions()
        deleteAllMeta()
    }
}

@Database(
    entities = [
        SessionSnapshotEntity::class,
        AppMetaEntity::class,
        SessionEntity::class,
        MessageEntity::class
    ],
    version = 2,
    exportSchema = false
)
abstract class LontarRoomDb : RoomDatabase() {
    abstract fun sessionSnapshotDao(): SessionSnapshotDao
    abstract fun normalizedSessionDao(): NormalizedSessionDao

    companion object {
        @Volatile private var instance: LontarRoomDb? = null

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `app_meta` (
                        `key` TEXT NOT NULL,
                        `value` TEXT NOT NULL,
                        PRIMARY KEY(`key`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `chat_sessions` (
                        `id` TEXT NOT NULL,
                        `title` TEXT NOT NULL,
                        `providerId` TEXT NOT NULL,
                        `isPinned` INTEGER NOT NULL,
                        `draftText` TEXT NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        `position` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `chat_messages` (
                        `rowKey` TEXT NOT NULL,
                        `messageId` TEXT NOT NULL,
                        `sessionId` TEXT NOT NULL,
                        `position` INTEGER NOT NULL,
                        `role` TEXT NOT NULL,
                        `content` TEXT NOT NULL,
                        `thinking` TEXT NOT NULL,
                        `model` TEXT,
                        `usedProviderId` TEXT,
                        `usedModelId` TEXT,
                        `failedOverFrom` TEXT,
                        `promptTokens` INTEGER NOT NULL,
                        `completionTokens` INTEGER NOT NULL,
                        `totalTokens` INTEGER NOT NULL,
                        `isTokenEstimated` INTEGER NOT NULL,
                        `durationMs` INTEGER NOT NULL,
                        `attachmentNamesJson` TEXT NOT NULL,
                        `attachmentContext` TEXT NOT NULL,
                        `timestamp` INTEGER NOT NULL,
                        `isUiNotice` INTEGER NOT NULL,
                        PRIMARY KEY(`rowKey`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_chat_messages_sessionId` ON `chat_messages` (`sessionId`)"
                )
            }
        }

        fun getInstance(context: Context): LontarRoomDb =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    LontarRoomDb::class.java,
                    "lontar_mobile.db"
                )
                    .addMigrations(MIGRATION_1_2)
                    .build()
                    .also { instance = it }
            }
    }
}

/**
 * Normalized Room-backed SessionStorage storing each session and message in its own row
 * (avoiding Android SQLite's 2 MB CursorWindow blob limit) with in-memory caching,
 * background writes, and one-time automatic migration from v1 snapshot or legacy JSON file.
 */
class RoomSessionStorage(
    private val normalizedDao: NormalizedSessionDao,
    private val legacySnapshotDao: SessionSnapshotDao? = null,
    private val legacyFallback: SessionStorage? = null
) : SessionStorage {
    private val gson = Gson()
    private val stringListType = object : TypeToken<List<String>>() {}.type
    private val ioExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
    @Volatile private var hasLoaded = false
    @Volatile private var cachedSnapshot: SessionStateSnapshot = SessionStateSnapshot()

    fun warmUp() {
        loadSessions()
    }

    override fun loadSessions(): SessionStateSnapshot {
        if (hasLoaded) return cachedSnapshot
        val loaded = try {
            val sessionRows = normalizedDao.getAllSessions()
            if (sessionRows.isNotEmpty()) {
                val activeId = normalizedDao.getActiveSessionId().orEmpty()
                val sessions = sessionRows.map { s ->
                    val msgs = normalizedDao.getMessagesForSession(s.id).map { m ->
                        val attNames: List<String> = runCatching {
                            gson.fromJson<List<String>>(m.attachmentNamesJson, stringListType)
                        }.getOrNull().orEmpty()
                        ChatMessage(
                            id = m.messageId,
                            role = m.role,
                            content = m.content,
                            thinking = m.thinking,
                            model = m.model,
                            usedProviderId = m.usedProviderId,
                            usedModelId = m.usedModelId,
                            failedOverFrom = m.failedOverFrom,
                            promptTokens = m.promptTokens,
                            completionTokens = m.completionTokens,
                            totalTokens = m.totalTokens,
                            isTokenEstimated = m.isTokenEstimated,
                            durationMs = m.durationMs,
                            attachmentNames = attNames,
                            attachmentContext = m.attachmentContext,
                            timestamp = m.timestamp,
                            isUiNotice = m.isUiNotice,
                            isStreaming = false
                        )
                    }
                    ChatSession(
                        id = s.id,
                        title = s.title,
                        providerId = s.providerId,
                        isPinned = s.isPinned,
                        draftText = s.draftText,
                        updatedAt = s.updatedAt,
                        messages = msgs
                    )
                }
                SessionStateSnapshot(activeId, sessions)
            } else {
                val legacySnap = runCatching { legacySnapshotDao?.getSnapshot() }.getOrNull()
                if (legacySnap != null) {
                    val listType = object : TypeToken<List<ChatSession>>() {}.type
                    val sessions: List<ChatSession> = gson.fromJson(legacySnap.sessionsJson, listType) ?: emptyList()
                    val migrated = SessionStateSnapshot(legacySnap.activeSessionId, sessions)
                    if (migrated.sessions.isNotEmpty()) {
                        persistAsync(migrated, clearLegacySnapshot = true)
                    }
                    migrated
                } else {
                    val migrated = legacyFallback?.loadSessions() ?: SessionStateSnapshot()
                    if (migrated.sessions.isNotEmpty()) {
                        persistAsync(migrated, clearLegacySnapshot = false)
                    }
                    migrated
                }
            }
        } catch (_: Exception) {
            legacyFallback?.loadSessions() ?: SessionStateSnapshot()
        }
        cachedSnapshot = loaded
        hasLoaded = true
        return loaded
    }

    override fun saveSessions(snapshot: SessionStateSnapshot) {
        val trimmed = snapshot.copy(
            sessions = snapshot.sessions.take(60).map { sess ->
                sess.copy(
                    messages = sess.messages.takeLast(200).map { msg ->
                        msg.copy(
                            isStreaming = false,
                            content = msg.content.take(MAX_PERSISTED_CONTENT_CHARS),
                            thinking = msg.thinking.take(MAX_PERSISTED_THINKING_CHARS),
                            attachmentContext = msg.attachmentContext.take(MAX_PERSISTED_ATTACHMENT_CHARS)
                        )
                    }
                )
            }
        )
        cachedSnapshot = trimmed
        hasLoaded = true
        persistAsync(trimmed, clearLegacySnapshot = false)
    }

    private fun persistAsync(snapshot: SessionStateSnapshot, clearLegacySnapshot: Boolean) {
        ioExecutor.execute {
            try {
                val sessionEntities = mutableListOf<SessionEntity>()
                val messageEntities = mutableListOf<MessageEntity>()
                snapshot.sessions.forEachIndexed { sIdx, sess ->
                    sessionEntities.add(
                        SessionEntity(
                            id = sess.id,
                            title = sess.title,
                            providerId = sess.providerId,
                            isPinned = sess.isPinned,
                            draftText = sess.draftText,
                            updatedAt = sess.updatedAt,
                            position = sIdx
                        )
                    )
                    sess.messages.forEachIndexed { mIdx, msg ->
                        messageEntities.add(
                            MessageEntity(
                                rowKey = "${sess.id}::$mIdx::${msg.id}",
                                messageId = msg.id,
                                sessionId = sess.id,
                                position = mIdx,
                                role = msg.role,
                                content = msg.content.take(MAX_PERSISTED_CONTENT_CHARS),
                                thinking = msg.thinking.take(MAX_PERSISTED_THINKING_CHARS),
                                model = msg.model,
                                usedProviderId = msg.usedProviderId,
                                usedModelId = msg.usedModelId,
                                failedOverFrom = msg.failedOverFrom,
                                promptTokens = msg.promptTokens,
                                completionTokens = msg.completionTokens,
                                totalTokens = msg.totalTokens,
                                isTokenEstimated = msg.isTokenEstimated,
                                durationMs = msg.durationMs,
                                attachmentNamesJson = gson.toJson(msg.attachmentNames),
                                attachmentContext = msg.attachmentContext.take(MAX_PERSISTED_ATTACHMENT_CHARS),
                                timestamp = msg.timestamp,
                                isUiNotice = msg.isUiNotice
                            )
                        )
                    }
                }
                normalizedDao.replaceSnapshot(
                    activeSessionId = snapshot.activeSessionId,
                    sessions = sessionEntities,
                    messages = messageEntities
                )
                if (clearLegacySnapshot) {
                    runCatching { legacySnapshotDao?.clearAll() }
                }
            } catch (_: Exception) {
                // Non-fatal persistence failure; in-memory state stays usable.
            }
        }
    }

    override fun clearSessions() {
        cachedSnapshot = SessionStateSnapshot()
        hasLoaded = true
        ioExecutor.execute {
            try {
                normalizedDao.clearNormalized()
                runCatching { legacySnapshotDao?.clearAll() }
                legacyFallback?.clearSessions()
            } catch (_: Exception) {
                // Non-fatal clear failure; in-memory state is already reset.
            }
        }
    }

    companion object {
        internal const val MAX_PERSISTED_CONTENT_CHARS = 200_000
        internal const val MAX_PERSISTED_THINKING_CHARS = 100_000
        internal const val MAX_PERSISTED_ATTACHMENT_CHARS = 80_000
    }
}
