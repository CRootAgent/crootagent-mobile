package com.crootagent.mobile.data.model

data class ChatMessage(
    val id: String = java.util.UUID.randomUUID().toString(),
    val role: String, // "user" or "assistant"
    val content: String,
    val thinking: String = "",
    val model: String? = null,
    val usedProviderId: String? = null,
    val usedModelId: String? = null,
    val failedOverFrom: String? = null,
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val totalTokens: Int = 0,
    val isTokenEstimated: Boolean = false,
    val durationMs: Long = 0L,
    val attachmentNames: List<String> = emptyList(),
    val attachmentContext: String = "",
    val timestamp: Long = System.currentTimeMillis(),
    val isUiNotice: Boolean = false,
    val isStreaming: Boolean = false
)
