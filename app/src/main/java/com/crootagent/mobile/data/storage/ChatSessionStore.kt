package com.crootagent.mobile.data.storage

import android.content.Context
import com.crootagent.mobile.data.model.ChatSession
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import java.io.File
import java.util.concurrent.Executors

data class SessionStateSnapshot(
    val activeSessionId: String = "",
    val sessions: List<ChatSession> = emptyList()
)

interface SessionStorage {
    fun loadSessions(): SessionStateSnapshot
    fun saveSessions(snapshot: SessionStateSnapshot)
    fun clearSessions() {}
}

class LocalSessionStore(private val context: Context) : SessionStorage {

    private val gson = Gson()
    private val writeExecutor = Executors.newSingleThreadExecutor()
    @Volatile private var hasLoaded = false
    @Volatile private var cachedSnapshot: SessionStateSnapshot = SessionStateSnapshot()

    private val file: File
        get() = File(context.filesDir, SESSIONS_FILE_NAME)

    fun warmUp() {
        loadSessions()
    }

    override fun loadSessions(): SessionStateSnapshot {
        if (hasLoaded) return cachedSnapshot
        val loaded = try {
            if (!file.exists()) {
                SessionStateSnapshot()
            } else {
                val raw = file.readText(Charsets.UTF_8)
                val type = object : TypeToken<SessionStateSnapshot>() {}.type
                gson.fromJson<SessionStateSnapshot>(raw, type) ?: SessionStateSnapshot()
            }
        } catch (_: Exception) {
            SessionStateSnapshot()
        }
        cachedSnapshot = loaded
        hasLoaded = true
        return loaded
    }

    override fun saveSessions(snapshot: SessionStateSnapshot) {
        val trimmed = snapshot.copy(
            sessions = snapshot.sessions.take(25).map { sess ->
                sess.copy(
                    messages = sess.messages.takeLast(80).map { msg ->
                        if (msg.isStreaming) msg.copy(isStreaming = false) else msg
                    }
                )
            }
        )
        cachedSnapshot = trimmed
        hasLoaded = true
        writeExecutor.execute {
            try {
                file.writeText(gson.toJson(trimmed), Charsets.UTF_8)
            } catch (_: Exception) {
                // Non-fatal persistence failure; in-memory state stays usable.
            }
        }
    }

    override fun clearSessions() {
        cachedSnapshot = SessionStateSnapshot()
        hasLoaded = true
        writeExecutor.execute {
            runCatching { file.delete() }
        }
    }

    companion object {
        private const val SESSIONS_FILE_NAME = "lontar_chat_sessions.json"
    }
}
