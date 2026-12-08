package com.crootagent.mobile.data.repository

import com.crootagent.mobile.data.attachments.AttachmentExtractor
import com.crootagent.mobile.data.crypto.SyncBundleCodec
import com.crootagent.mobile.data.i18n.LontarI18n
import com.crootagent.mobile.data.model.ChatAttachment
import com.crootagent.mobile.data.model.ChatMessage
import com.crootagent.mobile.data.model.StoredLontarConfig
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSource
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

class AgentRepository(
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val customClient: OkHttpClient? = null
) {

    private val okHttpClient: OkHttpClient
        get() = customClient ?: SHARED_OK_HTTP_CLIENT

    private class ProviderHttpException(val statusCode: Int, message: String) : RuntimeException(message)

    data class ProviderReply(
        val content: String,
        val thinking: String,
        val promptTokens: Int = 0,
        val completionTokens: Int = 0,
        val totalTokens: Int = 0,
        val isTokenEstimated: Boolean = false
    )

    data class SseDeltaExtraction(
        val text: String = "",
        val thinking: String = "",
        val promptTokens: Int = 0,
        val completionTokens: Int = 0,
        val totalTokens: Int = 0
    )

    data class CompactionResult(
        val messages: List<ChatMessage>,
        val compactedCount: Int,
        val usedAi: Boolean,
        val usedProviderId: String? = null,
        val usedModelId: String? = null,
        val failedOverFrom: String? = null
    )

    internal class ThinkStreamFilter {
        private var inThink = false
        private val pending = StringBuilder()
        private val visible = StringBuilder()
        private val thinking = StringBuilder()

        fun pushText(chunk: String) {
            if (chunk.isEmpty()) return
            pending.append(chunk)
            drain(eof = false)
        }

        fun pushReasoning(chunk: String) {
            if (chunk.isNotEmpty()) thinking.append(chunk)
        }

        fun snapshot(): Pair<String, String> = visible.toString().trimStart() to thinking.toString().trim()

        fun flush(): Pair<String, String> {
            drain(eof = true)
            return visible.toString().trim() to thinking.toString().trim()
        }

        private fun drain(eof: Boolean) {
            val openTag = "<think>"
            val closeTag = "</think>"
            while (pending.isNotEmpty()) {
                val cur = pending.toString()
                if (inThink) {
                    val endIdx = cur.indexOf(closeTag)
                    if (endIdx >= 0) {
                        thinking.append(cur, 0, endIdx)
                        pending.delete(0, endIdx + closeTag.length)
                        inThink = false
                        continue
                    }
                    if (eof) {
                        thinking.append(cur)
                        pending.setLength(0)
                        break
                    }
                    val keep = tailMatchLen(cur, closeTag)
                    if (keep < cur.length) {
                        val move = cur.length - keep
                        thinking.append(cur, 0, move)
                        pending.delete(0, move)
                    }
                    break
                } else {
                    val startIdx = cur.indexOf(openTag)
                    if (startIdx >= 0) {
                        visible.append(cur, 0, startIdx)
                        pending.delete(0, startIdx + openTag.length)
                        inThink = true
                        continue
                    }
                    if (eof) {
                        visible.append(cur)
                        pending.setLength(0)
                        break
                    }
                    val keep = tailMatchLen(cur, openTag)
                    if (keep < cur.length) {
                        val move = cur.length - keep
                        visible.append(cur, 0, move)
                        pending.delete(0, move)
                    }
                    break
                }
            }
        }

        private fun tailMatchLen(text: String, tag: String): Int {
            val max = minOf(text.length, tag.length - 1)
            for (len in max downTo 1) {
                if (text.endsWith(tag.substring(0, len))) return len
            }
            return 0
        }
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val MAX_HISTORY_TURNS = 24
        private const val MAX_HISTORY_CHARS = 48_000

        private val SHARED_OK_HTTP_CLIENT: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(30, TimeUnit.SECONDS)
                .readTimeout(90, TimeUnit.SECONDS)
                .build()
        }

        internal fun sanitizeConversationHistory(history: List<ChatMessage>): List<ChatMessage> {
            val filtered = history
                .filter { !it.isUiNotice && it.content.isNotBlank() }
                .takeLast(MAX_HISTORY_TURNS)

            val bounded = mutableListOf<ChatMessage>()
            var chars = 0
            for (i in filtered.indices.reversed()) {
                val item = filtered[i]
                if (bounded.isNotEmpty() && chars + item.content.length > MAX_HISTORY_CHARS) break
                bounded.add(0, item)
                chars += item.content.length
            }
            return bounded.dropWhile { !it.role.equals("user", ignoreCase = true) }
        }

        internal fun splitThinkingAndContent(raw: String): Pair<String, String> {
            if (!raw.contains("<think>")) return raw.trim() to ""
            val filter = ThinkStreamFilter()
            filter.pushText(raw)
            return filter.flush()
        }

        internal fun buildCandidateProviders(config: StoredLontarConfig): List<Pair<String, String>> {
            val ordered = mutableListOf<Pair<String, String>>()
            val seen = mutableSetOf<String>()

            fun addIfReady(id: String) {
                val canon = SyncBundleCodec.canonicalProviderName(id)
                if (canon.isEmpty() || !seen.add(canon)) return
                val creds = config.resolveCredentials(canon) ?: return
                ordered.add(canon to creds.third)
            }

            addIfReady(config.defaultProvider)
            listOf(
                "groq", "gemini", "openrouter", "deepseek",
                "sambanova", "github", "mistral", "openai", "anthropic"
            ).forEach(::addIfReady)
            config.customProviders.keys.forEach(::addIfReady)
            addIfReady("ollama")

            return ordered
        }

        internal fun isRetryableFailure(err: Throwable): Boolean {
            if (err is CancellationException) return false
            if (err is ProviderHttpException) {
                if (err.statusCode in setOf(402, 408, 429, 500, 502, 503, 504, 529)) return true
                val lower = err.message.orEmpty().lowercase()
                return listOf("quota", "rate", "limit", "overloaded", "capacity", "model", "credit")
                    .any { lower.contains(it) }
            }
            if (err is IOException) return true
            val msg = err.message.orEmpty().lowercase()
            return listOf("timeout", "reset", "empty", "kosong", "502", "503", "429").any { msg.contains(it) }
        }
    }

    suspend fun execute(
        prompt: String,
        history: List<ChatMessage>,
        config: StoredLontarConfig?
    ): ChatMessage {
        return executeWithStreaming(prompt, history, emptyList(), config)
    }

    suspend fun executeWithStreaming(
        prompt: String,
        history: List<ChatMessage>,
        attachments: List<ChatAttachment> = emptyList(),
        config: StoredLontarConfig?,
        onStatus: (providerId: String, modelId: String, failedOverFrom: String?) -> Unit = { _, _, _ -> },
        onDelta: (content: String, thinking: String) -> Unit = { _, _ -> }
    ): ChatMessage = withContext(ioDispatcher) {
        if (config == null || !config.hasAnyConfiguredProvider()) {
            return@withContext ChatMessage(
                role = "assistant",
                content = "Akses API belum aktif. Ketuk 'Impor Paket Lontar' lalu tempel teks lontar1. atau pilih berkas .lontar beserta PIN dari Lontar CLI/Web.",
                model = "lontar-locked",
                isUiNotice = true
            )
        }

        val primaryProvider = SyncBundleCodec.canonicalProviderName(config.defaultProvider)
        val candidates = if (config.autoFailover) {
            buildCandidateProviders(config)
        } else {
            config.resolveCredentials(primaryProvider)?.let { listOf(primaryProvider to it.third) } ?: emptyList()
        }

        if (candidates.isEmpty()) {
            return@withContext ChatMessage(
                role = "assistant",
                content = "Provider '$primaryProvider' belum memiliki kredensial aktif. Pilih model lain yang tersedia atau impor ulang paket lontar1.",
                model = "$primaryProvider:unconfigured",
                isUiNotice = true
            )
        }

        val cleanHistory = sanitizeConversationHistory(history)
        val baseSystemPrompt = LontarI18n.modeSystemPrompt(config.mode, config.language)
        val customSys = config.systemPrompt.trim()
        val systemPrompt = if (customSys.isNotEmpty()) {
            "$baseSystemPrompt\n\nInstruksi Tambahan Pengguna:\n$customSys"
        } else {
            baseSystemPrompt
        }
        val temperature = config.temperature?.takeIf { it in 0.0..2.0 }
        val baseChars = systemPrompt.length +
            cleanHistory.sumOf { it.content.length } +
            prompt.length +
            attachments.sumOf { it.textContent?.length ?: 1024 }

        var lastError: Exception? = null
        var lastModelBadge = "$primaryProvider"

        for (index in candidates.indices) {
            currentCoroutineContext().ensureActive()
            val (providerId, activeModel) = candidates[index]
            val creds = config.resolveCredentials(providerId) ?: continue
            val (rawBaseUrl, apiKey, resolvedModel) = creds
            val modelToUse = activeModel.ifBlank { resolvedModel }
            lastModelBadge = "$modelToUse [$providerId]"
            val fromPrev = if (index == 0) null else candidates[index - 1].first

            onStatus(providerId, modelToUse, fromPrev)

            try {
                val replyData = executeSingleProvider(
                    providerId = providerId,
                    baseUrl = rawBaseUrl,
                    apiKey = apiKey,
                    model = modelToUse,
                    systemPrompt = systemPrompt,
                    temperature = temperature,
                    history = cleanHistory,
                    rawUserPrompt = prompt,
                    attachments = attachments,
                    fallbackPromptChars = baseChars,
                    onDelta = onDelta
                )

                return@withContext ChatMessage(
                    role = "assistant",
                    content = replyData.content,
                    thinking = replyData.thinking,
                    model = "$modelToUse [$providerId]",
                    usedProviderId = providerId,
                    usedModelId = modelToUse,
                    failedOverFrom = if (providerId != primaryProvider) primaryProvider else null,
                    promptTokens = replyData.promptTokens,
                    completionTokens = replyData.completionTokens,
                    totalTokens = replyData.totalTokens,
                    isTokenEstimated = replyData.isTokenEstimated
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
                val canRetry = config.autoFailover && index + 1 < candidates.size && isRetryableFailure(e)
                if (!canRetry) break
            }
        }

        ChatMessage(
            role = "assistant",
            content = "Gagal menghubungi provider: ${lastError?.message ?: "Kesalahan jaringan"}",
            model = lastModelBadge,
            isUiNotice = true
        )
    }

    private fun finalizeTokenUsage(
        promptTokens: Int,
        completionTokens: Int,
        totalTokens: Int,
        fallbackPromptChars: Int,
        replyText: String
    ): Triple<Int, Int, Boolean> {
        if (promptTokens > 0 || completionTokens > 0 || totalTokens > 0) {
            val resolvedTotal = if (totalTokens > 0) totalTokens else promptTokens + completionTokens
            val resolvedComp = if (completionTokens > 0) completionTokens else maxOf(0, resolvedTotal - promptTokens)
            return Triple(promptTokens, resolvedComp, false)
        }
        val estIn = maxOf(1, (fallbackPromptChars + 3) / 4)
        val estOut = maxOf(1, (replyText.length + 3) / 4)
        return Triple(estIn, estOut, true)
    }

    private suspend fun executeSingleProvider(
        providerId: String,
        baseUrl: String,
        apiKey: String,
        model: String,
        systemPrompt: String,
        temperature: Double?,
        history: List<ChatMessage>,
        rawUserPrompt: String,
        attachments: List<ChatAttachment>,
        fallbackPromptChars: Int,
        onDelta: (String, String) -> Unit
    ): ProviderReply {
        return when (providerId) {
            "gemini" -> callGeminiStreaming(
                baseUrl, apiKey, model, systemPrompt, temperature, history, rawUserPrompt, attachments, fallbackPromptChars, onDelta
            )
            "anthropic" -> callAnthropicStreaming(
                baseUrl, apiKey, model, systemPrompt, temperature, history, rawUserPrompt, attachments, fallbackPromptChars, onDelta
            )
            else -> callOpenAiStreaming(
                providerId, baseUrl, apiKey, model, systemPrompt, temperature, history, rawUserPrompt, attachments, fallbackPromptChars, onDelta
            )
        }
    }

    private suspend fun callGeminiStreaming(
        rawBaseUrl: String,
        apiKey: String,
        model: String,
        systemPrompt: String,
        temperature: Double?,
        history: List<ChatMessage>,
        rawUserPrompt: String,
        attachments: List<ChatAttachment>,
        fallbackPromptChars: Int,
        onDelta: (String, String) -> Unit
    ): ProviderReply {
        val cleanBase = rawBaseUrl.trimEnd('/')
        val encodedModel = URLEncoder.encode(model, "UTF-8").replace("+", "%20")
        val url = "$cleanBase/v1beta/models/$encodedModel:streamGenerateContent?alt=sse"
        val userPrompt = combinePromptWithAttachments(rawUserPrompt, attachments, includeMediaFallbackNotes = false)
        val inlineMedia = attachments.filter {
            (it.kind == "image" || it.kind == "audio" || it.kind == "video") && !it.base64Data.isNullOrBlank()
        }

        val contents = JsonArray().apply {
            history.forEach { msg ->
                add(JsonObject().apply {
                    addProperty("role", if (msg.role.equals("user", ignoreCase = true)) "user" else "model")
                    add("parts", JsonArray().apply {
                        add(JsonObject().apply { addProperty("text", msg.content) })
                    })
                })
            }
            add(JsonObject().apply {
                addProperty("role", "user")
                add("parts", JsonArray().apply {
                    add(JsonObject().apply { addProperty("text", userPrompt) })
                    inlineMedia.forEach { media ->
                        add(JsonObject().apply {
                            add("inlineData", JsonObject().apply {
                                addProperty("mimeType", media.mimeType ?: if (media.kind == "audio") "audio/mpeg" else if (media.kind == "video") "video/mp4" else "image/jpeg")
                                addProperty("data", media.base64Data)
                            })
                        })
                    }
                })
            })
        }

        val body = JsonObject().apply {
            add("systemInstruction", JsonObject().apply {
                add("parts", JsonArray().apply {
                    add(JsonObject().apply { addProperty("text", systemPrompt) })
                })
            })
            add("contents", contents)
            if (temperature != null) {
                add("generationConfig", JsonObject().apply {
                    addProperty("temperature", temperature)
                })
            }
        }

        val req = Request.Builder()
            .url(url)
            .addHeader("x-goog-api-key", apiKey)
            .addHeader("Content-Type", "application/json")
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        return executeSseOrJson("gemini", req, fallbackPromptChars, onDelta, sseExtractor = { json ->
            val parts = json.getAsJsonArray("candidates")
                ?.firstOrNull()?.asJsonObject
                ?.getAsJsonObject("content")
                ?.getAsJsonArray("parts")
            var text = ""
            var thinking = ""
            parts?.forEach { elem ->
                val obj = elem.asJsonObject
                val t = obj.get("text")?.takeIf { !it.isJsonNull }?.asString.orEmpty()
                if (t.isNotEmpty()) {
                    val isThought = obj.get("thought")?.takeIf { !it.isJsonNull }?.asBoolean == true
                    if (isThought) thinking += t else text += t
                }
            }
            val um = json.getAsJsonObject("usageMetadata")
            val pTok = um?.get("promptTokenCount")?.takeIf { !it.isJsonNull }?.asInt ?: 0
            val cTok = um?.get("candidatesTokenCount")?.takeIf { !it.isJsonNull }?.asInt ?: 0
            val tTok = um?.get("totalTokenCount")?.takeIf { !it.isJsonNull }?.asInt ?: 0
            SseDeltaExtraction(text, thinking, pTok, cTok, tTok)
        }, nonSseExtractor = { rawJson ->
            val root = JsonParser.parseString(rawJson).asJsonObject
            val parts = root.getAsJsonArray("candidates")
                ?.firstOrNull()?.asJsonObject
                ?.getAsJsonObject("content")
                ?.getAsJsonArray("parts")
            val textParts = mutableListOf<String>()
            val thoughtParts = mutableListOf<String>()
            parts?.forEach { elem ->
                val obj = elem.asJsonObject
                val t = obj.get("text")?.takeIf { !it.isJsonNull }?.asString.orEmpty()
                if (t.isNotEmpty()) {
                    val isThought = obj.get("thought")?.takeIf { !it.isJsonNull }?.asBoolean == true
                    if (isThought) thoughtParts.add(t) else textParts.add(t)
                }
            }
            val combinedText = textParts.joinToString("\n").trim()
            val (content, inlineThink) = splitThinkingAndContent(combinedText)
            val combinedThink = (thoughtParts + listOf(inlineThink)).filter { it.isNotBlank() }.joinToString("\n\n")
            val um = root.getAsJsonObject("usageMetadata")
            val pTok = um?.get("promptTokenCount")?.takeIf { !it.isJsonNull }?.asInt ?: 0
            val cTok = um?.get("candidatesTokenCount")?.takeIf { !it.isJsonNull }?.asInt ?: 0
            val tTok = um?.get("totalTokenCount")?.takeIf { !it.isJsonNull }?.asInt ?: 0
            val finalContent = content.ifEmpty { combinedText }
            val (fp, fc, est) = finalizeTokenUsage(pTok, cTok, tTok, fallbackPromptChars, finalContent)
            ProviderReply(finalContent, combinedThink, fp, fc, fp + fc, est)
        })
    }

    private suspend fun callAnthropicStreaming(
        rawBaseUrl: String,
        apiKey: String,
        model: String,
        systemPrompt: String,
        temperature: Double?,
        history: List<ChatMessage>,
        rawUserPrompt: String,
        attachments: List<ChatAttachment>,
        fallbackPromptChars: Int,
        onDelta: (String, String) -> Unit
    ): ProviderReply {
        val cleanBase = rawBaseUrl.trimEnd('/')
        val url = "$cleanBase/v1/messages"
        val userPrompt = combinePromptWithAttachments(rawUserPrompt, attachments, includeMediaFallbackNotes = true)
        val images = attachments.filter { it.kind == "image" && !it.base64Data.isNullOrBlank() }

        val msgs = JsonArray().apply {
            history.forEach { msg ->
                add(JsonObject().apply {
                    addProperty("role", if (msg.role.equals("user", ignoreCase = true)) "user" else "assistant")
                    addProperty("content", msg.content)
                })
            }
            add(JsonObject().apply {
                addProperty("role", "user")
                if (images.isEmpty()) {
                    addProperty("content", userPrompt)
                } else {
                    add("content", JsonArray().apply {
                        images.forEach { img ->
                            add(JsonObject().apply {
                                addProperty("type", "image")
                                add("source", JsonObject().apply {
                                    addProperty("type", "base64")
                                    addProperty("media_type", img.mimeType ?: "image/jpeg")
                                    addProperty("data", img.base64Data)
                                })
                            })
                        }
                        add(JsonObject().apply {
                            addProperty("type", "text")
                            addProperty("text", userPrompt)
                        })
                    })
                }
            })
        }

        val body = JsonObject().apply {
            addProperty("model", model)
            addProperty("max_tokens", 4096)
            addProperty("system", systemPrompt)
            addProperty("stream", true)
            if (temperature != null) {
                addProperty("temperature", temperature.coerceIn(0.0, 1.0))
            }
            add("messages", msgs)
        }

        val req = Request.Builder()
            .url(url)
            .addHeader("x-api-key", apiKey)
            .addHeader("anthropic-version", "2023-06-01")
            .addHeader("Content-Type", "application/json")
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        return executeSseOrJson("anthropic", req, fallbackPromptChars, onDelta, sseExtractor = { json ->
            when (json.get("type")?.asString) {
                "message_start" -> {
                    val u = json.getAsJsonObject("message")?.getAsJsonObject("usage")
                    val pTok = u?.get("input_tokens")?.takeIf { !it.isJsonNull }?.asInt ?: 0
                    SseDeltaExtraction(promptTokens = pTok)
                }
                "message_delta" -> {
                    val u = json.getAsJsonObject("usage")
                    val cTok = u?.get("output_tokens")?.takeIf { !it.isJsonNull }?.asInt ?: 0
                    SseDeltaExtraction(completionTokens = cTok)
                }
                "content_block_delta" -> {
                    val d = json.getAsJsonObject("delta")
                    val kind = d?.get("type")?.asString.orEmpty()
                    when (kind) {
                        "thinking_delta" -> SseDeltaExtraction(thinking = d?.get("thinking")?.asString.orEmpty())
                        else -> SseDeltaExtraction(text = d?.get("text")?.asString.orEmpty())
                    }
                }
                else -> SseDeltaExtraction()
            }
        }, nonSseExtractor = { rawJson ->
            val root = JsonParser.parseString(rawJson).asJsonObject
            val reply = root.getAsJsonArray("content")
                ?.mapNotNull { it.asJsonObject.get("text")?.takeIf { t -> !t.isJsonNull }?.asString }
                ?.joinToString("\n")?.trim().orEmpty()
            val (content, thinking) = splitThinkingAndContent(reply)
            val u = root.getAsJsonObject("usage")
            val pTok = u?.get("input_tokens")?.takeIf { !it.isJsonNull }?.asInt ?: 0
            val cTok = u?.get("output_tokens")?.takeIf { !it.isJsonNull }?.asInt ?: 0
            val finalContent = content.ifEmpty { reply }
            val (fp, fc, est) = finalizeTokenUsage(pTok, cTok, pTok + cTok, fallbackPromptChars, finalContent)
            ProviderReply(finalContent, thinking, fp, fc, fp + fc, est)
        })
    }

    private suspend fun callOpenAiStreaming(
        providerId: String,
        rawBaseUrl: String,
        apiKey: String,
        model: String,
        systemPrompt: String,
        temperature: Double?,
        history: List<ChatMessage>,
        rawUserPrompt: String,
        attachments: List<ChatAttachment>,
        fallbackPromptChars: Int,
        onDelta: (String, String) -> Unit
    ): ProviderReply {
        val normalizedBase = if (providerId == "ollama") {
            SyncBundleCodec.normalizeOllamaUrl(rawBaseUrl)
        } else {
            SyncBundleCodec.normalizeCustomBaseUrl(rawBaseUrl)
        }
        val url = "$normalizedBase/chat/completions"

        val supportsInlineAudio = Regex("audio|gemini", RegexOption.IGNORE_CASE).containsMatchIn(model)
        val images = attachments.filter { it.kind == "image" && !it.base64Data.isNullOrBlank() }
        val inlineAudios = if (supportsInlineAudio) {
            attachments.filter {
                it.kind == "audio" && !it.base64Data.isNullOrBlank() &&
                    (it.audioFormat == "wav" || it.audioFormat == "mp3")
            }
        } else {
            emptyList()
        }
        val noteAttachments = attachments.filter { it.kind != "audio" || !inlineAudios.contains(it) }
        val userPrompt = combinePromptWithAttachments(rawUserPrompt, noteAttachments, includeMediaFallbackNotes = true)

        val msgs = JsonArray().apply {
            add(JsonObject().apply {
                addProperty("role", "system")
                addProperty("content", systemPrompt)
            })
            history.forEach { msg ->
                add(JsonObject().apply {
                    addProperty("role", if (msg.role.equals("user", ignoreCase = true)) "user" else "assistant")
                    addProperty("content", msg.content)
                })
            }
            add(JsonObject().apply {
                addProperty("role", "user")
                if (images.isEmpty() && inlineAudios.isEmpty()) {
                    addProperty("content", userPrompt)
                } else {
                    add("content", JsonArray().apply {
                        add(JsonObject().apply {
                            addProperty("type", "text")
                            addProperty("text", userPrompt)
                        })
                        images.forEach { img ->
                            val mime = img.mimeType ?: "image/jpeg"
                            add(JsonObject().apply {
                                addProperty("type", "image_url")
                                add("image_url", JsonObject().apply {
                                    addProperty("url", "data:$mime;base64,${img.base64Data}")
                                })
                            })
                        }
                        inlineAudios.forEach { aud ->
                            add(JsonObject().apply {
                                addProperty("type", "input_audio")
                                add("input_audio", JsonObject().apply {
                                    addProperty("data", aud.base64Data)
                                    addProperty("format", aud.audioFormat ?: "mp3")
                                })
                            })
                        }
                    })
                }
            })
        }

        val body = JsonObject().apply {
            addProperty("model", model)
            add("messages", msgs)
            addProperty("stream", true)
            if (temperature != null) {
                addProperty("temperature", temperature)
            }
            if (providerId != "ollama") {
                add("stream_options", JsonObject().apply {
                    addProperty("include_usage", true)
                })
            }
        }

        val builder = Request.Builder()
            .url(url)
            .addHeader("Content-Type", "application/json")
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
        if (apiKey.isNotBlank()) {
            builder.addHeader("Authorization", "Bearer $apiKey")
        }

        return executeSseOrJson(providerId, builder.build(), fallbackPromptChars, onDelta, sseExtractor = { json ->
            val delta = json.getAsJsonArray("choices")?.firstOrNull()?.asJsonObject?.getAsJsonObject("delta")
            val text = delta?.get("content")?.takeIf { !it.isJsonNull }?.asString.orEmpty()
            val reason = delta?.get("reasoning_content")?.takeIf { !it.isJsonNull }?.asString
                ?: delta?.get("reasoning")?.takeIf { !it.isJsonNull }?.asString
                ?: ""
            val u = json.getAsJsonObject("usage")
            val pTok = u?.get("prompt_tokens")?.takeIf { !it.isJsonNull }?.asInt ?: 0
            val cTok = u?.get("completion_tokens")?.takeIf { !it.isJsonNull }?.asInt ?: 0
            val tTok = u?.get("total_tokens")?.takeIf { !it.isJsonNull }?.asInt ?: 0
            SseDeltaExtraction(text, reason, pTok, cTok, tTok)
        }, nonSseExtractor = { rawJson ->
            val root = JsonParser.parseString(rawJson).asJsonObject
            val msgObj = root.getAsJsonArray("choices")?.firstOrNull()?.asJsonObject?.getAsJsonObject("message")
            val reply = msgObj?.get("content")?.takeIf { !it.isJsonNull }?.asString.orEmpty()
            val reason = msgObj?.get("reasoning_content")?.takeIf { !it.isJsonNull }?.asString.orEmpty()
            val (clean, inlineThink) = splitThinkingAndContent(reply)
            val combinedThink = listOf(reason.trim(), inlineThink).filter { it.isNotEmpty() }.joinToString("\n\n")
            val finalContent = clean.ifEmpty { reply.trim() }
            val u = root.getAsJsonObject("usage")
            val pTok = u?.get("prompt_tokens")?.takeIf { !it.isJsonNull }?.asInt ?: 0
            val cTok = u?.get("completion_tokens")?.takeIf { !it.isJsonNull }?.asInt ?: 0
            val tTok = u?.get("total_tokens")?.takeIf { !it.isJsonNull }?.asInt ?: 0
            val (fp, fc, est) = finalizeTokenUsage(pTok, cTok, tTok, fallbackPromptChars, finalContent)
            ProviderReply(finalContent, combinedThink, fp, fc, fp + fc, est)
        })
    }

    private suspend fun executeSseOrJson(
        providerLabel: String,
        request: Request,
        fallbackPromptChars: Int,
        onDelta: (String, String) -> Unit,
        sseExtractor: (JsonObject) -> SseDeltaExtraction,
        nonSseExtractor: (String) -> ProviderReply
    ): ProviderReply {
        val call = okHttpClient.newCall(request)
        val cancelHandle = currentCoroutineContext()[kotlinx.coroutines.Job]?.invokeOnCompletion { cause ->
            if (cause is CancellationException) {
                call.cancel()
            }
        }
        try {
            val response: Response = try {
                call.execute()
            } catch (e: java.io.IOException) {
                currentCoroutineContext().ensureActive()
                throw e
            }
            response.use { res ->
            if (!res.isSuccessful) {
                val errSnippet = runCatching { res.body?.string().orEmpty() }.getOrDefault("")
                    .replace(Regex("<[^>]+>"), " ")
                    .replace(Regex("\\s+"), " ")
                    .trim()
                    .take(180)
                val parsedMsg = runCatching {
                    JsonParser.parseString(errSnippet).asJsonObject
                        .getAsJsonObject("error")?.get("message")?.asString
                }.getOrNull()
                val msg = "$providerLabel API Error (${res.code}): ${parsedMsg ?: errSnippet.ifEmpty { "Respons kosong" }}"
                throw ProviderHttpException(res.code, msg)
            }

            val contentType = res.header("Content-Type").orEmpty().lowercase()
            val body = res.body ?: throw IllegalStateException("$providerLabel mengembalikan body kosong.")

            if (contentType.contains("application/json") && !contentType.contains("event-stream")) {
                val raw = body.string()
                val parsed = nonSseExtractor(raw)
                if (parsed.content.isBlank() && parsed.thinking.isBlank()) {
                    throw IllegalStateException("$providerLabel mengembalikan respons kosong.")
                }
                return parsed.copy(
                    content = parsed.content.ifBlank { parsed.thinking },
                    thinking = if (parsed.content.isNotBlank()) parsed.thinking else ""
                )
            }

            val source: BufferedSource = body.source()
            val filter = ThinkStreamFilter()
            val rawLines = StringBuilder()
            var parsedAnyEvent = false
            var lastEmitMs = 0L
            val tokenUsage = IntArray(3) // [0]=prompt, [1]=completion, [2]=total

            while (!source.exhausted()) {
                currentCoroutineContext().ensureActive()
                val line = source.readUtf8Line() ?: break
                rawLines.append(line).append('\n')
                val trimmed = line.trimStart()
                if (!trimmed.startsWith("data:")) continue
                val payload = trimmed.removePrefix("data:").trim()
                if (payload.isEmpty() || payload == "[DONE]") continue
                val jsonObj = runCatching { JsonParser.parseString(payload).asJsonObject }.getOrNull() ?: continue
                parsedAnyEvent = true
                val extracted = sseExtractor(jsonObj)
                if (extracted.promptTokens > 0) tokenUsage[0] = extracted.promptTokens
                if (extracted.completionTokens > 0) tokenUsage[1] = extracted.completionTokens
                if (extracted.totalTokens > 0) tokenUsage[2] = extracted.totalTokens
                if (extracted.thinking.isNotEmpty()) filter.pushReasoning(extracted.thinking)
                if (extracted.text.isNotEmpty()) filter.pushText(extracted.text)

                val now = System.currentTimeMillis()
                if ((extracted.text.isNotEmpty() || extracted.thinking.isNotEmpty()) && now - lastEmitMs >= 110L) {
                    lastEmitMs = now
                    val (curText, curThink) = filter.snapshot()
                    onDelta(curText, curThink)
                }
            }

            val (flushedText, flushedThink) = filter.flush()
            if (parsedAnyEvent && (flushedText.isNotEmpty() || flushedThink.isNotEmpty())) {
                val finalContent = flushedText.ifEmpty { flushedThink }
                val finalThink = if (flushedText.isNotEmpty()) flushedThink else ""
                val (fp, fc, est) = finalizeTokenUsage(
                    tokenUsage[0],
                    tokenUsage[1],
                    tokenUsage[2],
                    fallbackPromptChars,
                    finalContent
                )
                return ProviderReply(finalContent, finalThink, fp, fc, fp + fc, est)
            }

            val fallbackRaw = rawLines.toString().trim()
            if (fallbackRaw.startsWith("{")) {
                val parsed = nonSseExtractor(fallbackRaw)
                if (parsed.content.isNotBlank()) return parsed
            }

            throw IllegalStateException("$providerLabel mengembalikan respons stream kosong.")
        }
        } finally {
            cancelHandle?.dispose()
        }
    }

    suspend fun fetchModels(config: StoredLontarConfig, providerId: String): List<String> = withContext(ioDispatcher) {
        val canon = SyncBundleCodec.canonicalProviderName(providerId)
        val creds = config.resolveCredentials(canon)
            ?: throw IllegalArgumentException("Provider '$canon' belum terkonfigurasi.")
        val (rawBase, apiKey, _) = creds

        val req = when (canon) {
            "gemini" -> Request.Builder()
                .url("${rawBase.trimEnd('/')}/v1beta/models")
                .addHeader("x-goog-api-key", apiKey)
                .get()
                .build()
            "anthropic" -> Request.Builder()
                .url("${rawBase.trimEnd('/')}/v1/models")
                .addHeader("x-api-key", apiKey)
                .addHeader("anthropic-version", "2023-06-01")
                .get()
                .build()
            else -> {
                val normBase = if (canon == "ollama") {
                    SyncBundleCodec.normalizeOllamaUrl(rawBase)
                } else {
                    SyncBundleCodec.normalizeCustomBaseUrl(rawBase)
                }
                val b = Request.Builder().url("$normBase/models").get()
                if (apiKey.isNotBlank()) b.addHeader("Authorization", "Bearer $apiKey")
                b.build()
            }
        }

        okHttpClient.newCall(req).execute().use { res ->
            val raw = res.body?.string().orEmpty()
            if (!res.isSuccessful) {
                throw ProviderHttpException(res.code, "$canon /models HTTP ${res.code}")
            }
            val root = JsonParser.parseString(raw).asJsonObject
            val models = when (canon) {
                "gemini" -> root.getAsJsonArray("models")?.mapNotNull {
                    it.asJsonObject.get("name")?.asString?.removePrefix("models/")
                }.orEmpty().filter { it.contains("gemini", true) || it.contains("gemma", true) }
                else -> (root.getAsJsonArray("data") ?: root.getAsJsonArray("models"))?.mapNotNull { elem ->
                    if (elem.isJsonPrimitive) elem.asString else elem.asJsonObject.get("id")?.asString ?: elem.asJsonObject.get("name")?.asString
                }.orEmpty()
            }
            models.map { it.trim() }.filter { it.isNotEmpty() }.distinct().sorted()
        }
    }

    suspend fun compactMessages(history: List<ChatMessage>, config: StoredLontarConfig): List<ChatMessage> {
        return compactMessagesDetailed(history, config).messages
    }

    suspend fun compactMessagesDetailed(history: List<ChatMessage>, config: StoredLontarConfig): CompactionResult {
        val valid = history.filter { !it.isUiNotice && it.content.isNotBlank() }
        if (valid.size < 2) return CompactionResult(valid, compactedCount = 0, usedAi = false)
        val keepCount = when {
            valid.size > 4 -> 4
            valid.size >= 3 -> 2
            else -> 0
        }
        val older = if (keepCount > 0) valid.dropLast(keepCount) else valid
        val recent = if (keepCount > 0) valid.takeLast(keepCount) else emptyList()
        val transcript = older.joinToString("\n\n") { m ->
            val who = if (m.role == "user") "User" else "Lontar"
            "$who: ${m.content.take(1000)}"
        }

        val summaryPrompt = if (config.language == "en") {
            "Summarize this earlier conversation in concise bullet points preserving files, decisions, errors, and open goals (max 10 lines):\n\n$transcript"
        } else {
            "Ringkas riwayat percakapan berikut menjadi poin padat dengan mempertahankan nama berkas, keputusan teknis, error, dan tujuan aktif (maks 10 baris):\n\n$transcript"
        }

        val aiAttempt = try {
            execute(summaryPrompt, emptyList(), config)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            null
        }

        val usedAi = aiAttempt != null && !aiAttempt.isUiNotice && aiAttempt.content.isNotBlank()
        val summaryBody = if (usedAi) {
            aiAttempt!!.content
        } else {
            older.takeLast(6).joinToString("\n") { m ->
                "- ${m.role}: ${m.content.replace(Regex("\\s+"), " ").take(140)}"
            }
        }

        val anchor = ChatMessage(
            role = "user",
            content = "[Konteks Ringkas Sesi (${older.size} pesan sebelumnya)]\n$summaryBody",
            model = "compacted"
        )
        return CompactionResult(
            messages = listOf(anchor) + recent,
            compactedCount = older.size,
            usedAi = usedAi,
            usedProviderId = aiAttempt?.usedProviderId,
            usedModelId = aiAttempt?.usedModelId,
            failedOverFrom = aiAttempt?.failedOverFrom
        )
    }

    private fun combinePromptWithAttachments(
        prompt: String,
        attachments: List<ChatAttachment>,
        includeMediaFallbackNotes: Boolean = true
    ): String {
        val sections = mutableListOf<String>()
        attachments
            .filter { it.kind != "image" && it.kind != "audio" && it.kind != "video" && !it.textContent.isNullOrBlank() }
            .forEach { doc ->
                sections.add("[Lampiran: ${doc.name} | ${doc.kind.uppercase()}]\n${doc.textContent}")
            }
        if (includeMediaFallbackNotes) {
            attachments
                .filter { it.kind == "audio" || it.kind == "video" }
                .forEach { media ->
                    val dur = AttachmentExtractor.formatDurationMs(media.durationMs)
                    val meta = listOfNotNull(
                        media.mimeType,
                        AttachmentExtractor.formatByteSize(media.sizeBytes),
                        dur.takeIf { it.isNotEmpty() }?.let { "durasi $it" }
                    ).joinToString(", ")
                    sections.add("[Lampiran ${media.kind.uppercase()}: ${media.name} ($meta) - Gunakan model Gemini untuk pemrosesan media penuh]")
                }
        }
        if (sections.isEmpty()) return prompt
        return "${sections.joinToString("\n\n---\n\n")}\n\n[Pertanyaan Pengguna]\n$prompt"
    }
}
