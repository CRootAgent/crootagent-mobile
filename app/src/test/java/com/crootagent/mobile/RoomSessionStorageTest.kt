package com.crootagent.mobile

import com.crootagent.mobile.data.model.ChatMessage
import com.crootagent.mobile.data.model.ChatSession
import com.crootagent.mobile.data.storage.AppMetaEntity
import com.crootagent.mobile.data.storage.MessageEntity
import com.crootagent.mobile.data.storage.NormalizedSessionDao
import com.crootagent.mobile.data.storage.RoomSessionStorage
import com.crootagent.mobile.data.storage.SessionEntity
import com.crootagent.mobile.data.storage.SessionSnapshotDao
import com.crootagent.mobile.data.storage.SessionSnapshotEntity
import com.crootagent.mobile.data.storage.SessionStateSnapshot
import com.crootagent.mobile.data.storage.SessionStorage
import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class RoomSessionStorageTest {

    private class FakeNormalizedDao(
        private val onReplace: (() -> Unit)? = null
    ) : NormalizedSessionDao {
        var reads = 0
        val meta = linkedMapOf<String, String>()
        val sessions = mutableListOf<SessionEntity>()
        val messages = mutableListOf<MessageEntity>()

        override fun getActiveSessionId(): String? = meta["active_session_id"]

        override fun upsertMeta(meta: AppMetaEntity) {
            this.meta[meta.key] = meta.value
        }

        override fun getAllSessions(): List<SessionEntity> {
            reads += 1
            return sessions.sortedBy { it.position }
        }

        override fun getMessagesForSession(sessionId: String): List<MessageEntity> {
            return messages.filter { it.sessionId == sessionId }.sortedBy { it.position }
        }

        override fun insertSessions(sessions: List<SessionEntity>) {
            this.sessions.addAll(sessions)
        }

        override fun insertMessages(messages: List<MessageEntity>) {
            this.messages.addAll(messages)
        }

        override fun deleteAllMessages() {
            messages.clear()
        }

        override fun deleteAllSessions() {
            sessions.clear()
        }

        override fun deleteAllMeta() {
            meta.clear()
        }

        override fun replaceSnapshot(
            activeSessionId: String,
            sessions: List<SessionEntity>,
            messages: List<MessageEntity>
        ) {
            super.replaceSnapshot(activeSessionId, sessions, messages)
            onReplace?.invoke()
        }
    }

    @Test
    fun migratesLegacyJsonOnceAndCachesInMemory() {
        val latch = CountDownLatch(1)
        val fakeNormalizedDao = FakeNormalizedDao(onReplace = { latch.countDown() })
        val legacy = object : SessionStorage {
            override fun loadSessions(): SessionStateSnapshot = SessionStateSnapshot(
                activeSessionId = "s-legacy",
                sessions = listOf(ChatSession(id = "s-legacy", title = "Legacy Chat"))
            )
            override fun saveSessions(snapshot: SessionStateSnapshot) {}
        }

        val store = RoomSessionStorage(fakeNormalizedDao, legacySnapshotDao = null, legacyFallback = legacy)
        val first = store.loadSessions()
        val second = store.loadSessions()

        assertEquals("s-legacy", first.activeSessionId)
        assertEquals("Legacy Chat", first.sessions.first().title)
        assertEquals(first, second)
        assertEquals(1, fakeNormalizedDao.reads)
        assertTrue(latch.await(2, TimeUnit.SECONDS))
        assertEquals("s-legacy", fakeNormalizedDao.getActiveSessionId())
        assertEquals(1, fakeNormalizedDao.sessions.size)
    }

    @Test
    fun migratesV1BlobSnapshotToNormalizedRowsAndPreservesAttachmentContext() {
        val latch = CountDownLatch(1)
        val fakeNormalizedDao = FakeNormalizedDao(onReplace = { latch.countDown() })
        val v1Session = ChatSession(
            id = "s-v1",
            title = "Audit Besar",
            providerId = "gemini",
            isPinned = true,
            draftText = "Lanjut cek baris 42",
            updatedAt = 1_700_000_000_000L,
            messages = listOf(
                ChatMessage(
                    id = "m1",
                    role = "user",
                    content = "Analisis berkas",
                    attachmentNames = listOf("spec.pdf"),
                    attachmentContext = "=== [Lampiran: spec.pdf] ===\nIsi dokumen penuh."
                ),
                ChatMessage(
                    id = "m2",
                    role = "assistant",
                    content = "Hasil analisis",
                    usedProviderId = "gemini",
                    usedModelId = "gemini-3.5-flash-lite",
                    promptTokens = 120,
                    completionTokens = 40,
                    totalTokens = 160,
                    durationMs = 890L
                )
            )
        )
        var v1Blob: SessionSnapshotEntity? = SessionSnapshotEntity(
            activeSessionId = "s-v1",
            sessionsJson = Gson().toJson(listOf(v1Session)),
            updatedAtMillis = 1_700_000_000_000L
        )
        val clearLatch = CountDownLatch(1)
        val fakeV1Dao = object : SessionSnapshotDao {
            override fun getSnapshot(): SessionSnapshotEntity? = v1Blob
            override fun upsert(entity: SessionSnapshotEntity) { v1Blob = entity }
            override fun clearAll() {
                v1Blob = null
                clearLatch.countDown()
            }
        }

        val store = RoomSessionStorage(fakeNormalizedDao, legacySnapshotDao = fakeV1Dao)
        val loaded = store.loadSessions()
        assertEquals("s-v1", loaded.activeSessionId)
        assertEquals(2, loaded.sessions.first().messages.size)
        assertTrue(latch.await(2, TimeUnit.SECONDS))
        assertTrue(clearLatch.await(2, TimeUnit.SECONDS))
        assertNull(v1Blob)
        assertEquals(2, fakeNormalizedDao.messages.size)

        // Fresh RoomSessionStorage reads directly from normalized rows and preserves all fields
        val reloaded = RoomSessionStorage(fakeNormalizedDao, legacySnapshotDao = fakeV1Dao).loadSessions()
        assertEquals("s-v1", reloaded.activeSessionId)
        val restoredSess = reloaded.sessions.first()
        assertEquals("Lanjut cek baris 42", restoredSess.draftText)
        assertEquals(1_700_000_000_000L, restoredSess.updatedAt)
        assertEquals(listOf("spec.pdf"), restoredSess.messages[0].attachmentNames)
        assertEquals("=== [Lampiran: spec.pdf] ===\nIsi dokumen penuh.", restoredSess.messages[0].attachmentContext)
        assertEquals(160, restoredSess.messages[1].totalTokens)
        assertEquals(890L, restoredSess.messages[1].durationMs)
    }
}
