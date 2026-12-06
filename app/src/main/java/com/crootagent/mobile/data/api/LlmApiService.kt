package com.crootagent.mobile.data.api

import com.crootagent.mobile.data.model.AnthropicMessageRequest
import com.crootagent.mobile.data.model.AnthropicMessageResponse
import com.crootagent.mobile.data.model.GeminiRequest
import com.crootagent.mobile.data.model.GeminiResponse
import com.crootagent.mobile.data.model.OpenAiChatRequest
import com.crootagent.mobile.data.model.OpenAiChatResponse
import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.Header
import retrofit2.http.POST
import retrofit2.http.Url

interface GeminiApiService {
    @POST
    suspend fun generateContent(
        @Url url: String,
        @Header("x-goog-api-key") apiKey: String,
        @Body request: GeminiRequest
    ): Response<GeminiResponse>
}

interface AnthropicApiService {
    @POST
    suspend fun createMessage(
        @Url url: String,
        @Header("x-api-key") apiKey: String,
        @Header("anthropic-version") version: String = "2023-06-01",
        @Body request: AnthropicMessageRequest
    ): Response<AnthropicMessageResponse>
}

interface OpenAiApiService {
    @POST
    suspend fun createChatCompletion(
        @Url url: String,
        @Header("Authorization") authorization: String?,
        @Body request: OpenAiChatRequest
    ): Response<OpenAiChatResponse>
}
