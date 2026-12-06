package com.crootagent.mobile.data.model

data class ChatMessage(
    val id: String = java.util.UUID.randomUUID().toString(),
    val role: String, // "user" or "assistant"
    val content: String,
    val thinking: String = "",
    val model: String? = null,
    val failedOverFrom: String? = null,
    val attachmentNames: List<String> = emptyList(),
    val timestamp: Long = System.currentTimeMillis(),
    val isUiNotice: Boolean = false,
    val isStreaming: Boolean = false
)
