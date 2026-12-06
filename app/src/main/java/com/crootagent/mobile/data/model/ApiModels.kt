package com.crootagent.mobile.data.model

import com.google.gson.annotations.SerializedName

// Gemini API Models
data class GeminiRequest(
    val contents: List<GeminiContent>
)

data class GeminiContent(
    val parts: List<GeminiPart>,
    val role: String = "user"
)

data class GeminiPart(
    val text: String
)

data class GeminiResponse(
    val candidates: List<GeminiCandidate>?
)

data class GeminiCandidate(
    val content: GeminiContent?
)

// Anthropic Messages API Models
data class AnthropicMessageRequest(
    val model: String,
    @SerializedName("max_tokens") val maxTokens: Int = 2048,
    val messages: List<OpenAiMessage>
)

data class AnthropicContentBlock(
    val type: String? = null,
    val text: String? = null
)

data class AnthropicMessageResponse(
    val content: List<AnthropicContentBlock>?
)

// OpenAI-compatible Chat API Models
data class OpenAiChatRequest(
    val model: String,
    val messages: List<OpenAiMessage>,
    @SerializedName("max_tokens") val maxTokens: Int = 2048,
    val temperature: Double = 0.7
)

data class OpenAiMessage(
    val role: String,
    val content: String
)

data class OpenAiChatResponse(
    val choices: List<OpenAiChoice>?
)

data class OpenAiChoice(
    val message: OpenAiMessage?
)
