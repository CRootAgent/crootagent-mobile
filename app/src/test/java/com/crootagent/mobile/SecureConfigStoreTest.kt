package com.crootagent.mobile

import com.crootagent.mobile.data.crypto.SyncBundleCodec
import com.crootagent.mobile.data.model.CustomProviderEntry
import com.crootagent.mobile.data.model.RecentModelEntry
import com.crootagent.mobile.data.model.StoredLontarConfig
import com.crootagent.mobile.data.model.SyncProviderEntry
import com.crootagent.mobile.data.storage.ConfigStorage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SecureConfigStoreTest {

    private class InMemoryStorage : ConfigStorage {
        var current: StoredLontarConfig? = null
        var legacyWiped: Boolean = false
        override fun load(): StoredLontarConfig? = current
        override fun save(config: StoredLontarConfig) {
            current = config
        }
        override fun clear() {
            current = null
        }
        override fun wipeLegacyPlaintextPrefs() {
            legacyWiped = true
        }
    }

    @Test
    fun selectModelUpdatesDefaultAndPinsToTopOfRecent() {
        val cfg = StoredLontarConfig(
            defaultProvider = "groq",
            providers = mapOf(
                "groq" to SyncProviderEntry("gsk-1", "llama-3.3-70b-versatile", "https://api.groq.com/openai/v1"),
                "gemini" to SyncProviderEntry("AIza-1", "gemini-2.5-flash", "https://generativelanguage.googleapis.com")
            ),
            customProviders = mapOf(
                "huggingface" to CustomProviderEntry("huggingface", "https://router.huggingface.co/v1/", "hf_1", "Qwen/Qwen3-4B")
            ),
            recentModels = listOf(RecentModelEntry("groq", "llama-3.3-70b-versatile"))
        )

        val updated = SyncBundleCodec.selectProviderModel(cfg, "huggingface", "Qwen/Qwen3-4B")
        assertEquals("huggingface", updated.defaultProvider)
        assertEquals("huggingface", updated.recentModels.first().providerId)
        assertEquals("Qwen/Qwen3-4B", updated.recentModels.first().modelId)
        assertEquals("https://router.huggingface.co/v1", updated.customProviders["huggingface"]?.baseUrl)
        assertTrue(updated.hasAnyConfiguredProvider())

        val storage = InMemoryStorage()
        storage.save(updated)
        assertEquals("huggingface", storage.load()?.defaultProvider)
        storage.clear()
        assertNull(storage.load())
        storage.wipeLegacyPlaintextPrefs()
        assertTrue(storage.legacyWiped)
        assertFalse(StoredLontarConfig().hasAnyConfiguredProvider())
    }
}
