package com.crootagent.mobile

import com.crootagent.mobile.data.crypto.SyncBundleCodec
import com.crootagent.mobile.data.model.CustomProviderEntry
import com.crootagent.mobile.data.model.RecentModelEntry
import com.crootagent.mobile.data.model.SyncPayloadV1
import com.crootagent.mobile.data.model.SyncProviderEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncBundleCodecTest {

    companion object {
        private const val GOLDEN_CLI_VECTOR =
            "lontar1.AAECAwQFBgcICQoLDA0ODw.EBESExQVFhcYGRob.jku98diZ9a6DNLCX2j4OzvKK-Yz3OW95nH4hUDIJGtCJ_ztYoKKvPGh3vaaOcEFejG20z5jA43EIgg_NxBCSqbO-6CUnS5nF-9g769oVHeIInlJMLhvJT1bHBTF18g6GimlSjM1WvAI-L6iw3r5OGL8wKomU1mvAfwf36CUQYaLzY6RZp4eDL-IsXpqKGJcWhC2OrwqByMbQSy-JLg-C-S9IKrseBymaNzTKZXdxbRsl1eT-tDR3J4wJ6J7nN00bATemm6VPJGHw6e8ytI7do7HRdMLd8jrcqlvCR7BFjRTPxH4VAYPJWDcYEAGcxe3xh7I2vjmgKUEtQ2-3orNaSy6Y599hJdgZzEwWmq6FlNnKTd6BpwM8338p_KtZmrL50tQbtSEnyx5BE9SyI9LeRHw46xG2HT9jpNvtWLjzLV_lisQeDe1cJCDQuUCzEvYKkC3JUxpdQDKyLelupPi_Seh8fY1y9G4"
    }

    @Test
    fun decryptsExactCliGoldenVectorAcrossLanguages() {
        val padded = "\n  $GOLDEN_CLI_VECTOR \r\n"
        val payload = SyncBundleCodec.decrypt(padded, "lontar2026")

        assertEquals(1, payload.v)
        assertEquals("cli", payload.source)
        assertEquals("groq", payload.defaultProvider)
        assertEquals("gsk-vector-1234", payload.providers["groq"]?.apiKey)
        assertEquals("llama-3.3-70b-versatile", payload.providers["groq"]?.model)
        assertEquals("groq", payload.recentModels.first().providerId)
    }

    @Test
    fun roundtripEncryptDecryptAndCustomProviders() {
        val payload = SyncPayloadV1(
            v = 1,
            exportedAt = "2026-12-02T01:30:00Z",
            source = "android",
            defaultProvider = "deepseek",
            providers = mapOf(
                "deepseek" to SyncProviderEntry(
                    apiKey = "dsk-mobile-test",
                    model = "deepseek-chat",
                    baseUrl = "https://api.deepseek.com"
                ),
                "groq" to SyncProviderEntry(apiKey = null, model = null, baseUrl = null)
            ),
            recentModels = listOf(RecentModelEntry("deepseek", "deepseek-chat"))
        )

        val encoded = SyncBundleCodec.encrypt(payload, "4321")
        assertTrue(encoded.startsWith("lontar1."))

        val decoded = SyncBundleCodec.decrypt(encoded, "4321")
        assertEquals("deepseek", decoded.defaultProvider)
        assertEquals("dsk-mobile-test", decoded.providers["deepseek"]?.apiKey)

        val stored = SyncBundleCodec.toStoredConfig(null, decoded, replaceAll = false)
        assertEquals("deepseek", stored.defaultProvider)
        assertEquals("dsk-mobile-test", stored.providers["deepseek"]?.apiKey)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsShortPin() {
        SyncBundleCodec.decrypt(GOLDEN_CLI_VECTOR, "123")
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsWrongPin() {
        SyncBundleCodec.decrypt(GOLDEN_CLI_VECTOR, "9999")
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsOversizedBundle() {
        SyncBundleCodec.decrypt("a".repeat(1_100_000), "lontar2026")
    }

    @Test
    fun unconfiguredOllamaDoesNotShadowCustomProviderOrUnlockEmptyConfig() {
        val emptyWithOllamaPlaceholder = SyncPayloadV1(
            v = 1,
            source = "cli",
            defaultProvider = "groq",
            providers = mapOf(
                "groq" to SyncProviderEntry(null, null, null),
                "ollama" to SyncProviderEntry(null, null, null)
            )
        )
        val emptyStored = SyncBundleCodec.toStoredConfig(null, emptyWithOllamaPlaceholder, replaceAll = false)
        assertFalse(emptyStored.hasAnyConfiguredProvider())

        val withCustomOnly = SyncPayloadV1(
            v = 1,
            source = "cli",
            defaultProvider = "groq",
            providers = mapOf(
                "ollama" to SyncProviderEntry(null, null, null)
            ),
            customProviders = mapOf(
                "huggingface" to CustomProviderEntry(
                    name = "huggingface",
                    baseUrl = "https://router.huggingface.co/v1",
                    apiKey = "hf_only_key",
                    model = "Qwen/Qwen3-4B"
                )
            )
        )
        val customStored = SyncBundleCodec.toStoredConfig(null, withCustomOnly, replaceAll = false)
        assertTrue(customStored.hasAnyConfiguredProvider())
        assertEquals("huggingface", customStored.defaultProvider)
    }

    @Test
    fun removingCustomProviderPurgesSyncedRecentAndHiddenModels() {
        val payload = SyncPayloadV1(
            v = 1,
            source = "web",
            defaultProvider = "sumopod",
            providers = mapOf(
                "gemini" to SyncProviderEntry(apiKey = "AIza-ok", model = "gemini-2.5-flash", baseUrl = null)
            ),
            customProviders = mapOf(
                "sumopod" to CustomProviderEntry(
                    name = "sumopod",
                    baseUrl = "https://ai.sumopod.com/v1",
                    apiKey = "sk-sumo",
                    model = "gpt-4o-mini"
                )
            ),
            recentModels = listOf(
                RecentModelEntry("sumopod", "gpt-4o-mini"),
                RecentModelEntry("gemini", "gemini-2.5-flash")
            ),
            syncedModels = mapOf(
                "sumopod" to listOf("gpt-4o-mini", "claude-3-7-sonnet"),
                "gemini" to listOf("gemini-2.5-flash")
            ),
            hiddenModels = listOf(RecentModelEntry("sumopod", "gpt-4o-mini"))
        )
        val stored = SyncBundleCodec.toStoredConfig(null, payload, replaceAll = true)
        val cleaned = SyncBundleCodec.removeCustomProvider(stored, "sumopod")

        assertFalse(cleaned.customProviders.containsKey("sumopod"))
        assertFalse(cleaned.syncedModels.containsKey("sumopod"))
        assertEquals(listOf("gemini-2.5-flash"), cleaned.syncedModels["gemini"])
        assertEquals(1, cleaned.recentModels.size)
        assertEquals("gemini", cleaned.recentModels.first().providerId)
        assertTrue(cleaned.hiddenModels.isEmpty())
        assertEquals("gemini", cleaned.defaultProvider)
    }
}
