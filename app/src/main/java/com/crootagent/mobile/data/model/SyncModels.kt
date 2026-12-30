package com.crootagent.mobile.data.model

import com.google.gson.annotations.SerializedName

data class SyncProviderEntry(
    @SerializedName("api_key") val apiKey: String? = null,
    val model: String? = null,
    @SerializedName("base_url") val baseUrl: String? = null
)

data class CustomProviderEntry(
    val name: String = "",
    @SerializedName("base_url") val baseUrl: String = "",
    @SerializedName("api_key") val apiKey: String? = null,
    val model: String = "default-model"
)

data class RecentModelEntry(
    @SerializedName("provider_id") val providerId: String = "",
    @SerializedName("model_id") val modelId: String = ""
)

data class SyncPayloadV1(
    val v: Int = 1,
    @SerializedName("exported_at") val exportedAt: String = "",
    val source: String = "",
    @SerializedName("default_provider") val defaultProvider: String = "groq",
    val providers: Map<String, SyncProviderEntry> = emptyMap(),
    @SerializedName("custom_providers") val customProviders: Map<String, CustomProviderEntry> = emptyMap(),
    @SerializedName("exa_api_key") val exaApiKey: String? = null,
    @SerializedName("recent_models") val recentModels: List<RecentModelEntry> = emptyList(),
    @SerializedName("synced_models") val syncedModels: Map<String, List<String>> = emptyMap(),
    @SerializedName("hidden_models") val hiddenModels: List<RecentModelEntry> = emptyList()
)

data class ChatAttachment(
    val id: String = java.util.UUID.randomUUID().toString(),
    val kind: String, // "text", "docx", "pdf", "image", "audio", "video"
    val name: String,
    val sizeBytes: Long = 0L,
    val durationMs: Long = 0L,
    val audioFormat: String? = null,
    val textContent: String? = null,
    val mimeType: String? = null,
    val base64Data: String? = null
) {
    fun estimatedTokens(): Int {
        return when (kind) {
            "image" -> 256
            "audio" -> 512
            "video" -> 1024
            else -> ((textContent?.length ?: 0) + 3) / 4
        }
    }
}

data class ChatSession(
    val id: String = java.util.UUID.randomUUID().toString(),
    val title: String = "Sesi Baru",
    val providerId: String = "",
    val isPinned: Boolean = false,
    val draftText: String = "",
    val updatedAt: Long = System.currentTimeMillis(),
    val messages: List<ChatMessage> = emptyList()
)

data class TokenUsageSummary(
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val totalTokens: Int = 0
)

data class StoredLontarConfig(
    val defaultProvider: String = "groq",
    val providers: Map<String, SyncProviderEntry> = emptyMap(),
    val customProviders: Map<String, CustomProviderEntry> = emptyMap(),
    val exaApiKey: String? = null,
    val recentModels: List<RecentModelEntry> = emptyList(),
    val syncedModels: Map<String, List<String>> = emptyMap(),
    val hiddenModels: List<String> = emptyList(),
    val lastSyncSource: String = "",
    val language: String = "id",
    val mode: String = "build",
    val autoFailover: Boolean = true,
    val orchestratorEnabled: Boolean = false,
    val reasoningEffort: String? = "high",
    val systemPrompt: String = "",
    val temperature: Double? = null
) {
    /** Safe for legacy Gson JSON where missing Kotlin String fields deserialize as null. */
    fun effectiveReasoningEffort(): String {
        return when (reasoningEffort?.trim()?.lowercase()) {
            "off", "low", "medium", "high", "xhigh" -> reasoningEffort.trim().lowercase()
            else -> "high"
        }
    }

    fun hasAnyConfiguredProvider(): Boolean {
        val hasBuiltin = providers.any { (id, entry) ->
            if (id == "ollama") {
                defaultProvider == "ollama" || !entry.baseUrl.isNullOrBlank() || !entry.model.isNullOrBlank()
            } else {
                !entry.apiKey.isNullOrBlank()
            }
        }
        val hasCustom = customProviders.values.any { it.baseUrl.isNotBlank() }
        return hasBuiltin || hasCustom
    }

    fun activeModelId(): String {
        val custom = customProviders[defaultProvider]
        if (custom != null && custom.model.isNotBlank()) return custom.model
        val entry = providers[defaultProvider]
        if (entry != null && !entry.model.isNullOrBlank()) return entry.model
        return DEFAULT_MODELS[defaultProvider] ?: "default-model"
    }

    fun resolveEndpointUrl(providerId: String = defaultProvider): String {
        val custom = customProviders[providerId]
        if (custom != null && custom.baseUrl.isNotBlank()) return custom.baseUrl
        val entry = providers[providerId]
        if (entry != null && !entry.baseUrl.isNullOrBlank()) return entry.baseUrl
        return DEFAULT_URLS[providerId] ?: ""
    }

    fun activeEndpointUrl(): String = resolveEndpointUrl(defaultProvider)

    fun resolveCredentials(providerId: String = defaultProvider): Triple<String, String, String>? {
        val custom = customProviders[providerId]
        if (custom != null) {
            return Triple(custom.baseUrl, custom.apiKey.orEmpty(), custom.model)
        }
        val entry = providers[providerId] ?: return null
        val apiKey = entry.apiKey.orEmpty()
        if (providerId == "ollama") {
            if (providerId != defaultProvider && entry.baseUrl.isNullOrBlank() && entry.model.isNullOrBlank()) {
                return null
            }
        } else if (apiKey.isBlank()) {
            return null
        }
        val baseUrl = entry.baseUrl?.takeIf { it.isNotBlank() } ?: DEFAULT_URLS[providerId] ?: ""
        val model = entry.model?.takeIf { it.isNotBlank() } ?: DEFAULT_MODELS[providerId] ?: "default-model"
        return Triple(baseUrl, apiKey, model)
    }

    companion object {
        val DEFAULT_MODELS = mapOf(
            "groq" to "llama-3.3-70b-versatile",
            "gemini" to "gemini-3.5-flash-lite",
            "openrouter" to "meta-llama/llama-3.3-70b-instruct:free",
            "deepseek" to "deepseek-flash",
            "github" to "gpt-4o-mini",
            "sambanova" to "Meta-Llama-3.3-70B-Instruct",
            "mistral" to "mistral-nemo",
            "ollama" to "llama3.2",
            "openai" to "gpt-4o-mini",
            "anthropic" to "claude-3-5-sonnet-20241022"
        )

        val DEFAULT_URLS = mapOf(
            "groq" to "https://api.groq.com/openai/v1",
            "gemini" to "https://generativelanguage.googleapis.com",
            "openrouter" to "https://openrouter.ai/api/v1",
            "deepseek" to "https://api.deepseek.com",
            "github" to "https://models.inference.ai.azure.com",
            "sambanova" to "https://api.sambanova.ai/v1",
            "mistral" to "https://api.mistral.ai/v1",
            "ollama" to "http://localhost:11434/v1",
            "openai" to "https://api.openai.com/v1",
            "anthropic" to "https://api.anthropic.com"
        )
    }
}
