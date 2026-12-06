package com.crootagent.mobile.data.storage

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.crootagent.mobile.data.model.StoredLontarConfig
import com.google.gson.Gson

interface ConfigStorage {
    fun load(): StoredLontarConfig?
    fun save(config: StoredLontarConfig)
    fun clear()
    fun wipeLegacyPlaintextPrefs()
}

class SecureConfigStore(private val context: Context) : ConfigStorage {

    private val gson = Gson()
    @Volatile private var hasLoaded = false
    @Volatile private var cachedConfig: StoredLontarConfig? = null

    private val securePrefs: SharedPreferences? by lazy {
        try {
            createEncryptedPrefs()
        } catch (_: Exception) {
            runCatching { context.deleteSharedPreferences(SECURE_PREFS_NAME) }
            runCatching { createEncryptedPrefs() }.getOrNull()
        }
    }

    private fun createEncryptedPrefs(): SharedPreferences {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()

        return EncryptedSharedPreferences.create(
            context,
            SECURE_PREFS_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    fun warmUp() {
        load()
    }

    override fun load(): StoredLontarConfig? {
        if (hasLoaded) return cachedConfig
        val loaded = try {
            val raw = securePrefs?.getString(KEY_STORED_BUNDLE_CONFIG, null)
            if (raw.isNullOrBlank()) null else gson.fromJson(raw, StoredLontarConfig::class.java)
        } catch (_: Exception) {
            null
        }
        cachedConfig = loaded
        hasLoaded = true
        return loaded
    }

    override fun save(config: StoredLontarConfig) {
        cachedConfig = config
        hasLoaded = true
        securePrefs?.edit()
            ?.putString(KEY_STORED_BUNDLE_CONFIG, gson.toJson(config))
            ?.apply()
    }

    override fun clear() {
        cachedConfig = null
        hasLoaded = true
        securePrefs?.edit()?.remove(KEY_STORED_BUNDLE_CONFIG)?.apply()
    }

    override fun wipeLegacyPlaintextPrefs() {
        val legacy = context.getSharedPreferences(LEGACY_PREFS_NAME, Context.MODE_PRIVATE)
        if (legacy.all.isNotEmpty()) {
            legacy.edit().clear().apply()
        }
        context.deleteSharedPreferences(LEGACY_PREFS_NAME)
    }

    companion object {
        private const val LEGACY_PREFS_NAME = "crootagent_prefs"
        private const val SECURE_PREFS_NAME = "lontar_secure_prefs"
        private const val KEY_STORED_BUNDLE_CONFIG = "stored_config_json"
    }
}
