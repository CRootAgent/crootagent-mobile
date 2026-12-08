package com.crootagent.mobile

import com.crootagent.mobile.data.crypto.SyncBundleCodec
import com.crootagent.mobile.data.model.ChatMessage
import com.crootagent.mobile.data.model.ChatSession
import com.crootagent.mobile.data.model.SyncProviderEntry
import com.crootagent.mobile.data.model.StoredLontarConfig
import com.crootagent.mobile.data.storage.SessionBackupCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionBackupCodecTest {

    @Test
    fun exportAndParseSessionsRoundtripPreservesPinsAndMessages() {
        val sessions = listOf(
            ChatSession(
                id = "sess_1",
                title = "Audit Kotlin",
                providerId = "gemini",
                isPinned = true,
                messages = listOf(
                    ChatMessage(id = "m1", role = "user", content = "Halo"),
                    ChatMessage(id = "m2", role = "assistant", content = "Hai kembali", model = "gemini-2.5-flash")
                )
            ),
            ChatSession(
                id = "sess_2",
                title = "Catatan Biasa",
                providerId = "groq",
                isPinned = false,
                messages = listOf(
                    ChatMessage(id = "m3", role = "user", content = "Ringkas teks")
                )
            )
        )

        val json = SessionBackupCodec.exportJson(sessions)
        val parsed = SessionBackupCodec.parseJson(json)

        assertEquals(2, parsed.size)
        assertEquals("sess_1", parsed[0].id)
        assertTrue(parsed[0].isPinned)
        assertEquals(2, parsed[0].messages.size)
        assertEquals("gemini-2.5-flash", parsed[0].messages[1].model)
        assertFalse(parsed[1].isPinned)
    }

    @Test
    fun mergeSessionsKeepsPinnedFirstAndReplacesShorterDuplicate() {
        val existing = listOf(
            ChatSession(
                id = "s1",
                title = "Lama",
                isPinned = false,
                messages = listOf(ChatMessage(role = "user", content = "1"))
            ),
            ChatSession(
                id = "s2",
                title = "Tetap",
                isPinned = true,
                messages = listOf(ChatMessage(role = "user", content = "pinned"))
            )
        )
        val restored = listOf(
            ChatSession(
                id = "s1",
                title = "Lebih Lengkap",
                isPinned = false,
                messages = listOf(
                    ChatMessage(role = "user", content = "1"),
                    ChatMessage(role = "assistant", content = "2")
                )
            ),
            ChatSession(
                id = "s3",
                title = "Baru Dipulihkan",
                isPinned = true,
                messages = listOf(ChatMessage(role = "user", content = "hi"))
            )
        )

        val merged = SessionBackupCodec.mergeSessions(existing, restored)
        assertEquals(3, merged.size)
        assertTrue(merged[0].isPinned)
        assertTrue(merged[1].isPinned)
        val s1 = merged.first { it.id == "s1" }
        assertEquals(2, s1.messages.size)
        assertEquals("Lebih Lengkap", s1.title)
    }

    @Test(expected = IllegalArgumentException::class)
    fun parseInvalidJsonThrows() {
        SessionBackupCodec.parseJson("{not valid json")
    }

    @Test
    fun isNewerVersionHandlesSemverAndVPrefix() {
        assertTrue(SessionBackupCodec.isNewerVersion("v4.3", "4.2"))
        assertTrue(SessionBackupCodec.isNewerVersion("4.2.1", "4.2"))
        assertFalse(SessionBackupCodec.isNewerVersion("v4.2", "4.2"))
        assertFalse(SessionBackupCodec.isNewerVersion("v4.1", "4.2"))
    }

    @Test
    fun extractTagFromReleaseUrlParsesGitHubRedirectLocations() {
        assertEquals(
            "v4.2",
            SessionBackupCodec.extractTagFromReleaseUrl("https://github.com/CRootAgent/crootagent-mobile/releases/tag/v4.2")
        )
        assertEquals(
            "v4.2",
            SessionBackupCodec.extractTagFromReleaseUrl("/CRootAgent/crootagent-mobile/releases/tag/v4.2?ref=app")
        )
        assertEquals(
            null,
            SessionBackupCodec.extractTagFromReleaseUrl("https://github.com/CRootAgent/crootagent-mobile/releases")
        )
    }

    @Test
    fun compactCompressedBundleLontar1zRoundtripsCleanly() {
        val cfg = StoredLontarConfig(
            defaultProvider = "gemini",
            language = "id",
            providers = mapOf(
                "gemini" to SyncProviderEntry(apiKey = "AIza-test-1234", model = "gemini-2.5-flash")
            )
        )
        val payload = SyncBundleCodec.toSyncPayload(cfg, source = "cli")
        val full = SyncBundleCodec.encrypt(payload, "4321")
        val compactZ = SyncBundleCodec.encryptCompactZ(payload, "4321")
        assertTrue(compactZ.startsWith("lontar1z."))
        assertTrue(compactZ.length <= full.length)

        val decoded = SyncBundleCodec.decrypt(compactZ, "4321")
        assertEquals("cli", decoded.source)
        assertEquals("gemini", decoded.defaultProvider)
        assertEquals("AIza-test-1234", decoded.providers["gemini"]?.apiKey)

        val stored = SyncBundleCodec.toStoredConfig(null, decoded, replaceAll = true)
        assertEquals("gemini", stored.defaultProvider)
        assertEquals("AIza-test-1234", stored.providers["gemini"]?.apiKey)
    }
}
