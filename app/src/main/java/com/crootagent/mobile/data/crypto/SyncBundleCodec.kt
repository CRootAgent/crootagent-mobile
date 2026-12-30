package com.crootagent.mobile.data.crypto

import com.crootagent.mobile.data.model.CustomProviderEntry
import com.crootagent.mobile.data.model.RecentModelEntry
import com.crootagent.mobile.data.model.StoredLontarConfig
import com.crootagent.mobile.data.model.SyncPayloadV1
import com.crootagent.mobile.data.model.SyncProviderEntry
import com.google.gson.Gson
import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import java.util.Base64
import java.util.zip.Deflater
import java.util.zip.Inflater
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

object SyncBundleCodec {

    private const val PREFIX = "lontar1"
    private const val PREFIX_Z = "lontar1z"
    private const val ITERATIONS = 210_000
    private const val KEY_BITS = 256
    private const val TAG_BITS = 128
    private const val MAX_BUNDLE_CHARS = 1_048_576
    private const val MIN_PIN_CHARS = 4
    private val AAD = "lontar-sync-v1".toByteArray(Charsets.UTF_8)
    private val AAD_Z = "lontar-sync-v1z".toByteArray(Charsets.UTF_8)
    private val gson = Gson()
    private val b64Encoder = Base64.getUrlEncoder().withoutPadding()
    private val b64Decoder = Base64.getUrlDecoder()

    fun canonicalProviderName(raw: String?): String {
        return when (raw.orEmpty().trim().lowercase()) {
            "google" -> "gemini"
            "samba" -> "sambanova"
            "claude" -> "anthropic"
            "zai", "zhipu", "bigmodel" -> "z.ai"
            "hf" -> "huggingface"
            "nim" -> "nvidia"
            "kimi" -> "moonshot"
            "grok" -> "xai"
            else -> raw.orEmpty().trim().lowercase()
        }
    }

    fun normalizeCustomBaseUrl(raw: String?): String {
        var cleaned = raw.orEmpty().trim().trimEnd('/')
        for (suffix in listOf("/chat/completions", "/completions", "/models")) {
            if (cleaned.lowercase().endsWith(suffix)) {
                cleaned = cleaned.dropLast(suffix.length).trimEnd('/')
            }
        }
        return cleaned
    }

    fun normalizeOllamaUrl(raw: String?): String {
        val trimmed = raw.orEmpty().trim().trimEnd('/')
        if (trimmed.isEmpty()) return "http://localhost:11434/v1"
        return if (trimmed.lowercase().endsWith("/v1")) trimmed else "$trimmed/v1"
    }

    private fun validatePin(pin: String) {
        if (pin.codePointCount(0, pin.length) < MIN_PIN_CHARS) {
            throw IllegalArgumentException("PIN/passphrase minimal $MIN_PIN_CHARS karakter.")
        }
    }

    private fun deriveAesKey(pin: String, salt: ByteArray): SecretKeySpec {
        val spec = PBEKeySpec(pin.toCharArray(), salt, ITERATIONS, KEY_BITS)
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val bytes = factory.generateSecret(spec).encoded
        return SecretKeySpec(bytes, "AES")
    }

    fun encrypt(payload: SyncPayloadV1, pin: String): String {
        validatePin(pin)
        val rng = SecureRandom()
        val salt = ByteArray(16).also { rng.nextBytes(it) }
        val iv = ByteArray(12).also { rng.nextBytes(it) }
        val key = deriveAesKey(pin, salt)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        cipher.updateAAD(AAD)
        val jsonBytes = gson.toJson(payload).toByteArray(Charsets.UTF_8)
        val ciphertext = cipher.doFinal(jsonBytes)

        return listOf(
            PREFIX,
            b64Encoder.encodeToString(salt),
            b64Encoder.encodeToString(iv),
            b64Encoder.encodeToString(ciphertext)
        ).joinToString(".")
    }

    private fun deflateRaw(input: ByteArray): ByteArray {
        val deflater = Deflater(Deflater.BEST_COMPRESSION, true)
        return try {
            deflater.setInput(input)
            deflater.finish()
            val out = ByteArrayOutputStream(input.size)
            val buf = ByteArray(4096)
            while (!deflater.finished()) {
                val n = deflater.deflate(buf)
                if (n <= 0) break
                out.write(buf, 0, n)
            }
            out.toByteArray()
        } finally {
            deflater.end()
        }
    }

    private fun inflateRaw(input: ByteArray): ByteArray {
        val inflater = Inflater(true)
        return try {
            inflater.setInput(input)
            val out = ByteArrayOutputStream(input.size * 2)
            val buf = ByteArray(4096)
            var total = 0
            while (!inflater.finished()) {
                val n = inflater.inflate(buf)
                if (n == 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) break
                } else {
                    total += n
                    if (total > MAX_BUNDLE_CHARS) {
                        throw IllegalArgumentException("Payload hasil dekompresi melebihi batas 1 MiB.")
                    }
                    out.write(buf, 0, n)
                }
            }
            out.toByteArray()
        } finally {
            inflater.end()
        }
    }

    fun encryptCompactZ(payload: SyncPayloadV1, pin: String): String {
        validatePin(pin)
        val rng = SecureRandom()
        val salt = ByteArray(16).also { rng.nextBytes(it) }
        val iv = ByteArray(12).also { rng.nextBytes(it) }
        val key = deriveAesKey(pin, salt)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        cipher.updateAAD(AAD_Z)
        val jsonBytes = gson.toJson(payload).toByteArray(Charsets.UTF_8)
        val compressed = deflateRaw(jsonBytes)
        val ciphertext = cipher.doFinal(compressed)

        return listOf(
            PREFIX_Z,
            b64Encoder.encodeToString(salt),
            b64Encoder.encodeToString(iv),
            b64Encoder.encodeToString(ciphertext)
        ).joinToString(".")
    }

    fun decrypt(bundle: String, pin: String): SyncPayloadV1 {
        validatePin(pin)
        if (bundle.length > MAX_BUNDLE_CHARS) {
            throw IllegalArgumentException("Ukuran paket Lontar melebihi batas maksimum 1 MiB.")
        }
        val parts = bundle.trim().split('.')
        if (parts.size != 4 || (parts[0] != PREFIX && parts[0] != PREFIX_Z)) {
            throw IllegalArgumentException("PIN salah atau format paket Lontar tidak valid.")
        }
        val isCompressed = parts[0] == PREFIX_Z

        val salt: ByteArray
        val iv: ByteArray
        val ciphertext: ByteArray
        try {
            salt = b64Decoder.decode(parts[1])
            iv = b64Decoder.decode(parts[2])
            ciphertext = b64Decoder.decode(parts[3])
        } catch (_: IllegalArgumentException) {
            throw IllegalArgumentException("PIN salah atau format paket Lontar tidak valid.")
        }

        if (salt.size != 16 || iv.size != 12 || ciphertext.size < 16) {
            throw IllegalArgumentException("PIN salah atau format paket Lontar tidak valid.")
        }

        val decryptedBytes = try {
            val key = deriveAesKey(pin, salt)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
            cipher.updateAAD(if (isCompressed) AAD_Z else AAD)
            cipher.doFinal(ciphertext)
        } catch (_: Exception) {
            throw IllegalArgumentException("PIN salah atau format paket Lontar tidak valid.")
        }

        val plaintextBytes = try {
            if (isCompressed) inflateRaw(decryptedBytes) else decryptedBytes
        } catch (e: IllegalArgumentException) {
            throw e
        } catch (_: Exception) {
            throw IllegalArgumentException("Data terkompresi paket Lontar rusak.")
        }

        val payload = try {
            gson.fromJson(String(plaintextBytes, Charsets.UTF_8), SyncPayloadV1::class.java)
        } catch (_: Exception) {
            throw IllegalArgumentException("Payload paket Lontar rusak.")
        } ?: throw IllegalArgumentException("Payload paket Lontar kosong.")

        if (payload.v != 1) {
            throw IllegalArgumentException("Versi paket Lontar (v${payload.v}) belum didukung.")
        }
        return payload
    }

    fun toStoredConfig(
        existing: StoredLontarConfig?,
        payload: SyncPayloadV1,
        replaceAll: Boolean
    ): StoredLontarConfig {
        val base = if (replaceAll || existing == null) StoredLontarConfig() else existing

        // Gson reflection can assign null to non-null Kotlin collections when compact payloads omit empty keys.
        @Suppress("USELESS_ELVIS")
        val payloadProviders = payload.providers ?: emptyMap()
        @Suppress("USELESS_ELVIS")
        val payloadCustom = payload.customProviders ?: emptyMap()
        @Suppress("USELESS_ELVIS")
        val payloadRecent = payload.recentModels ?: emptyList()
        @Suppress("USELESS_ELVIS")
        val payloadSynced = payload.syncedModels ?: emptyMap()
        @Suppress("USELESS_ELVIS")
        val payloadHidden = payload.hiddenModels ?: emptyList()
        @Suppress("USELESS_ELVIS")
        val payloadSource = payload.source ?: ""
        @Suppress("USELESS_ELVIS")
        val payloadDefault = payload.defaultProvider ?: ""

        val candidateDefault = canonicalProviderName(payloadDefault)
        val mergedProviders = base.providers.toMutableMap()
        payloadProviders.forEach { (rawId, entry) ->
            val canon = canonicalProviderName(rawId)
            val prev = mergedProviders[canon]
            val nextKey = entry.apiKey?.trim()?.takeIf { it.isNotEmpty() } ?: prev?.apiKey
            val rawModel = entry.model?.trim()?.takeIf { it.isNotEmpty() } ?: prev?.model
            val rawUrl = entry.baseUrl?.trim()?.takeIf { it.isNotEmpty() } ?: prev?.baseUrl
            val isExplicitOllama = canon == "ollama" && (
                candidateDefault == "ollama" ||
                    rawUrl != null ||
                    rawModel != null ||
                    nextKey != null ||
                    prev != null
                )
            val nextModel = rawModel ?: if (canon != "ollama" || isExplicitOllama) {
                StoredLontarConfig.DEFAULT_MODELS[canon]
            } else {
                null
            }
            val nextUrl = if (canon == "ollama" && !rawUrl.isNullOrBlank()) {
                normalizeOllamaUrl(rawUrl)
            } else {
                rawUrl
            }
            if (nextKey != null || nextModel != null || nextUrl != null || prev != null) {
                mergedProviders[canon] = SyncProviderEntry(nextKey, nextModel, nextUrl)
            }
        }

        val mergedCustom = base.customProviders.toMutableMap()
        payloadCustom.forEach { (rawId, cp) ->
            val canon = canonicalProviderName(rawId)
            val cleanUrl = normalizeCustomBaseUrl(cp.baseUrl)
            if (canon.isNotEmpty() && cleanUrl.isNotEmpty()) {
                mergedCustom[canon] = CustomProviderEntry(
                    name = canon,
                    baseUrl = cleanUrl,
                    apiKey = cp.apiKey?.trim()?.takeIf { it.isNotEmpty() },
                    model = cp.model.trim().ifEmpty { "default-model" }
                )
            }
        }

        val dedupRecent = mutableListOf<RecentModelEntry>()
        for (item in payloadRecent + base.recentModels) {
            val pid = canonicalProviderName(item.providerId)
            val mid = item.modelId.trim()
            if (pid.isEmpty() || mid.isEmpty()) continue
            val exists = dedupRecent.any {
                it.providerId == pid && it.modelId.equals(mid, ignoreCase = true)
            }
            if (!exists) dedupRecent.add(RecentModelEntry(pid, mid))
        }

        val mergedSynced = base.syncedModels.toMutableMap()
        payloadSynced.forEach { (rawId, models) ->
            val canon = canonicalProviderName(rawId)
            val existingModels = mergedSynced[canon].orEmpty()
            mergedSynced[canon] = (existingModels + models).distinct()
        }

        val payloadHiddenKeys = payloadHidden.mapNotNull { entry ->
            val pid = canonicalProviderName(entry.providerId)
            val mid = entry.modelId.trim()
            if (pid.isEmpty() || mid.isEmpty()) null else "$pid::$mid"
        }
        val mergedHidden = (base.hiddenModels + payloadHiddenKeys)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()

        val draft = StoredLontarConfig(
            defaultProvider = base.defaultProvider,
            providers = mergedProviders,
            customProviders = mergedCustom,
            exaApiKey = payload.exaApiKey?.trim()?.takeIf { it.isNotEmpty() } ?: base.exaApiKey,
            recentModels = dedupRecent.take(8),
            syncedModels = mergedSynced,
            hiddenModels = mergedHidden,
            lastSyncSource = payloadSource,
            language = base.language,
            mode = base.mode,
            autoFailover = base.autoFailover,
            orchestratorEnabled = base.orchestratorEnabled,
            reasoningEffort = base.effectiveReasoningEffort(),
            systemPrompt = base.systemPrompt,
            temperature = base.temperature
        )

        val resolvedDefault = if (
            candidateDefault.isNotEmpty() && draft.resolveCredentials(candidateDefault) != null
        ) {
            candidateDefault
        } else {
            draft.providers.keys.firstOrNull { it != "ollama" && draft.resolveCredentials(it) != null }
                ?: draft.customProviders.keys.firstOrNull()
                ?: if (draft.resolveCredentials("ollama") != null) "ollama" else null
                ?: candidateDefault.ifEmpty { "groq" }
        }

        return draft.copy(defaultProvider = resolvedDefault)
    }

    fun selectProviderModel(
        config: StoredLontarConfig,
        providerId: String,
        modelId: String
    ): StoredLontarConfig {
        val canon = canonicalProviderName(providerId)
        val cleanModel = modelId.trim().ifEmpty { return config }

        val updatedCustom = config.customProviders.toMutableMap()
        val updatedProviders = config.providers.toMutableMap()

        val existingCustom = updatedCustom[canon]
        if (existingCustom != null) {
            updatedCustom[canon] = existingCustom.copy(
                baseUrl = normalizeCustomBaseUrl(existingCustom.baseUrl),
                model = cleanModel
            )
        } else {
            val prev = updatedProviders[canon] ?: SyncProviderEntry()
            updatedProviders[canon] = prev.copy(model = cleanModel)
        }

        val nextRecent = listOf(RecentModelEntry(canon, cleanModel)) +
            config.recentModels.filterNot {
                canonicalProviderName(it.providerId) == canon &&
                    it.modelId.equals(cleanModel, ignoreCase = true)
            }

        return config.copy(
            defaultProvider = canon,
            providers = updatedProviders,
            customProviders = updatedCustom,
            recentModels = nextRecent.take(8)
        )
    }

    fun updateProviderEndpoint(
        config: StoredLontarConfig,
        providerId: String,
        baseUrl: String?,
        apiKey: String? = null,
        model: String? = null
    ): StoredLontarConfig {
        val canon = canonicalProviderName(providerId)
        if (canon.isEmpty()) return config
        val cleanUrl = baseUrl?.trim()?.let { raw ->
            if (raw.isEmpty()) null
            else if (canon == "ollama") normalizeOllamaUrl(raw) else normalizeCustomBaseUrl(raw)
        }
        val cleanModel = model?.trim()?.takeIf { it.isNotEmpty() }
        val cleanKey = apiKey?.trim()?.takeIf { it.isNotEmpty() }

        val custom = config.customProviders[canon]
        if (custom != null) {
            val updatedCustom = config.customProviders.toMutableMap()
            updatedCustom[canon] = custom.copy(
                baseUrl = cleanUrl ?: custom.baseUrl,
                apiKey = if (apiKey != null) cleanKey else custom.apiKey,
                model = cleanModel ?: custom.model
            )
            return config.copy(customProviders = updatedCustom)
        }

        val updatedProviders = config.providers.toMutableMap()
        val prev = updatedProviders[canon] ?: SyncProviderEntry()
        updatedProviders[canon] = prev.copy(
            baseUrl = cleanUrl,
            apiKey = if (apiKey != null) cleanKey else prev.apiKey,
            model = cleanModel ?: prev.model
        )
        val updatedCfg = config.copy(providers = updatedProviders)
        return if (!config.hasAnyConfiguredProvider() && updatedCfg.hasAnyConfiguredProvider()) {
            val resolvedModel = updatedCfg.providers[canon]?.model?.takeIf { it.isNotBlank() }
                ?: StoredLontarConfig.DEFAULT_MODELS[canon]
                ?: "default-model"
            selectProviderModel(updatedCfg, canon, resolvedModel)
        } else {
            updatedCfg
        }
    }

    fun upsertCustomProvider(
        config: StoredLontarConfig,
        providerId: String,
        baseUrl: String,
        apiKey: String?,
        model: String
    ): StoredLontarConfig {
        val canon = canonicalProviderName(providerId)
        val cleanUrl = normalizeCustomBaseUrl(baseUrl)
        if (canon.isEmpty() || cleanUrl.isEmpty()) return config
        val cleanModel = model.trim().ifEmpty { "default-model" }
        val cleanKey = apiKey?.trim()?.takeIf { it.isNotEmpty() }
        val existingKey = config.customProviders[canon]?.apiKey

        val updatedCustom = config.customProviders.toMutableMap()
        updatedCustom[canon] = CustomProviderEntry(
            name = canon,
            baseUrl = cleanUrl,
            apiKey = if (apiKey != null) cleanKey else existingKey,
            model = cleanModel
        )
        return selectProviderModel(config.copy(customProviders = updatedCustom), canon, cleanModel)
    }

    fun removeCustomProvider(
        config: StoredLontarConfig,
        providerId: String
    ): StoredLontarConfig {
        val canon = canonicalProviderName(providerId)
        val updatedCustom = config.customProviders.toMutableMap()
        if (updatedCustom.remove(canon) == null) return config
        val updatedSynced = config.syncedModels.filterKeys { canonicalProviderName(it) != canon }
        val updatedRecent = config.recentModels.filter { canonicalProviderName(it.providerId) != canon }
        val updatedHidden = config.hiddenModels.filter { raw ->
            val lower = raw.trim().lowercase()
            !lower.startsWith("$canon::") && !lower.startsWith("$canon:")
        }
        val nextDefault = if (config.defaultProvider == canon) {
            config.providers.keys.firstOrNull { config.resolveCredentials(it) != null }
                ?: updatedCustom.keys.firstOrNull()
                ?: "groq"
        } else {
            config.defaultProvider
        }
        return config.copy(
            defaultProvider = nextDefault,
            customProviders = updatedCustom,
            syncedModels = updatedSynced,
            recentModels = updatedRecent,
            hiddenModels = updatedHidden
        )
    }

    fun toSyncPayload(config: StoredLontarConfig, source: String = "android"): SyncPayloadV1 {
        val cleanProviders = config.providers.filter { (id, entry) ->
            if (id == "ollama") {
                config.defaultProvider == "ollama" || !entry.baseUrl.isNullOrBlank()
            } else {
                !entry.apiKey.isNullOrBlank()
            }
        }
        val cleanHidden = config.hiddenModels.mapNotNull { raw ->
            val parts = raw.split("::")
            if (parts.size == 2 && parts[0].isNotBlank() && parts[1].isNotBlank()) {
                RecentModelEntry(canonicalProviderName(parts[0]), parts[1].trim())
            } else {
                null
            }
        }
        return SyncPayloadV1(
            v = 1,
            exportedAt = java.time.Instant.now().toString(),
            source = source,
            defaultProvider = canonicalProviderName(config.defaultProvider).ifBlank { "groq" },
            providers = cleanProviders,
            customProviders = config.customProviders,
            exaApiKey = config.exaApiKey,
            recentModels = config.recentModels.take(8),
            syncedModels = config.syncedModels,
            hiddenModels = cleanHidden
        )
    }
}
