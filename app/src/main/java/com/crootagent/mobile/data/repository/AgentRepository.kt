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
import kotlinx.coroutines.delay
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
    private val customClient: OkHttpClient? = null,
    private val transientRetryDelayMs: Long = DEFAULT_TRANSIENT_RETRY_DELAY_MS
) {

    private val okHttpClient: OkHttpClient
        get() = customClient ?: SHARED_OK_HTTP_CLIENT

    private class ProviderHttpException(
        val statusCode: Int,
        message: String,
        val retryAfterSecs: Long? = null,
        val detail: String = ""
    ) : RuntimeException(message)

    data class ProviderReply(
        val content: String,
        val thinking: String,
        val promptTokens: Int = 0,
        val completionTokens: Int = 0,
        val totalTokens: Int = 0,
        val isTokenEstimated: Boolean = false,
        val finishReason: String? = null
    )

    data class SseDeltaExtraction(
        val text: String = "",
        val thinking: String = "",
        val promptTokens: Int = 0,
        val completionTokens: Int = 0,
        val totalTokens: Int = 0,
        val finishReason: String? = null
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
        private const val MAX_HISTORY_TURNS = 160
        private const val MAX_HISTORY_CHARS = 320_000
        private const val MAX_AUTO_CONTINUATIONS = 5
        private const val STREAM_IDLE_TIMEOUT_MS = 75_000L
        private const val STREAM_MAX_DURATION_MS = 240_000L
        private const val MAX_FAILOVER_BUDGET_MS = 90_000L
        private const val MAX_FAILOVER_CANDIDATES = 5
        private const val DEFAULT_TRANSIENT_RETRY_DELAY_MS = 1_500L
        private const val AUTO_CONTINUE_PROMPT =
            "Lanjutkan persis dari bagian terakhir yang terpotong tanpa mengulang teks sebelumnya."

        private val PROVIDER_COOLDOWN_UNTIL = java.util.concurrent.ConcurrentHashMap<String, Long>()

        internal fun clearProviderCooldowns() {
            PROVIDER_COOLDOWN_UNTIL.clear()
        }

        private fun isInCooldown(providerId: String, model: String): Boolean {
            val key = "${SyncBundleCodec.canonicalProviderName(providerId)}:${model.trim().lowercase()}"
            val until = PROVIDER_COOLDOWN_UNTIL[key] ?: return false
            if (until <= System.currentTimeMillis()) {
                PROVIDER_COOLDOWN_UNTIL.remove(key)
                return false
            }
            return true
        }

        private fun markProviderCooldown(providerId: String, model: String, err: Throwable) {
            val key = "${SyncBundleCodec.canonicalProviderName(providerId)}:${model.trim().lowercase()}"
            val status = (err as? ProviderHttpException)?.statusCode ?: 0
            val ttlMs = if (status in setOf(401, 402, 403, 404) || isAccountExhaustedError(err)) {
                180_000L
            } else {
                45_000L
            }
            PROVIDER_COOLDOWN_UNTIL[key] = System.currentTimeMillis() + ttlMs
        }

        internal fun isTruncatedFinishReason(reason: String?): Boolean {
            val norm = reason?.trim()?.lowercase() ?: return false
            return norm == "length" || norm == "max_tokens" || norm == "max_output_tokens"
        }

        internal fun normalizeReasoningEffort(raw: String?): String? {
            return when (raw?.trim()?.lowercase()) {
                "low", "medium", "high", "xhigh" -> raw.trim().lowercase()
                else -> null
            }
        }

        private fun effortToBudget(effort: String): Int? = when (effort) {
            "low" -> 1024
            "medium" -> 4096
            "high" -> 8192
            "xhigh" -> 16384
            else -> null
        }

        internal fun applyOpenAiReasoningEffort(
            body: JsonObject,
            providerId: String,
            model: String,
            effort: String?
        ) {
            val eff = normalizeReasoningEffort(effort) ?: return
            val m = model.lowercase()
            val supports = when (providerId.lowercase()) {
                "openai" -> m.startsWith("o1") || m.startsWith("o3") || m.startsWith("o4") ||
                    m.startsWith("gpt-5") || m.contains("codex")
                "openrouter" -> m.contains("o1") || m.contains("o3") || m.contains("o4") ||
                    m.contains("r1") || m.contains("reason") || m.contains("gpt-5") || m.contains("qwq")
                "groq" -> m.contains("gpt-oss") || m.contains("deepseek-r1") || m.contains("qwq")
                else -> false
            }
            if (supports) {
                val wireEffort = if (eff == "xhigh" && !m.contains("gpt-5")) "high" else eff
                body.addProperty("reasoning_effort", wireEffort)
            }
        }

        internal fun applyGeminiReasoningEffort(
            body: JsonObject,
            model: String,
            effort: String?
        ) {
            val eff = normalizeReasoningEffort(effort) ?: return
            val budget = effortToBudget(eff) ?: return
            val m = model.lowercase()
            if (m.contains("2.5") || m.contains("3.") || m.contains("thinking")) {
                val genCfg = body.getAsJsonObject("generationConfig") ?: JsonObject().also {
                    body.add("generationConfig", it)
                }
                genCfg.add("thinkingConfig", JsonObject().apply {
                    addProperty("thinkingBudget", budget)
                })
            }
        }

        internal fun applyAnthropicReasoningEffort(
            body: JsonObject,
            model: String,
            effort: String?
        ) {
            val eff = normalizeReasoningEffort(effort) ?: return
            val budget = effortToBudget(eff) ?: return
            val m = model.lowercase()
            if (m.contains("3-7") || m.contains("3.7") || m.contains("sonnet-4") ||
                m.contains("opus-4") || m.contains("haiku-4")
            ) {
                body.add("thinking", JsonObject().apply {
                    addProperty("type", "enabled")
                    addProperty("budget_tokens", budget)
                })
                val curMax = body.get("max_tokens")?.asInt ?: 0
                val minRequired = budget + 8192
                if (curMax < minRequired) {
                    body.addProperty("max_tokens", minRequired)
                }
            }
        }

        internal fun applyOpenAiTemperature(
            body: JsonObject,
            providerId: String,
            model: String,
            temperature: Double?
        ) {
            if (temperature == null || body.has("reasoning_effort")) return
            val m = model.lowercase()
            if (providerId.lowercase() == "openai" &&
                (m.startsWith("o1") || m.startsWith("o3") || m.startsWith("o4"))
            ) {
                return
            }
            body.addProperty("temperature", temperature)
        }

        internal fun applyAnthropicTemperature(body: JsonObject, temperature: Double?) {
            if (temperature == null || body.has("thinking")) return
            body.addProperty("temperature", temperature.coerceIn(0.0, 1.0))
        }

        private val LEARNED_CONTEXT_LIMITS = java.util.concurrent.ConcurrentHashMap<String, Int>()
        private val ROUND_CONTEXT_SIZES = setOf(
            4096, 8192, 16384, 24576, 32000, 32768, 49152, 64000, 65536, 128000, 131072, 200000, 262144, 1000000
        )

        internal fun isContextOverflowError(errText: String?): Boolean {
            val low = errText?.lowercase() ?: return false
            val explicitSizeOverflow = low.contains("context_length_exceeded") ||
                low.contains("maximum context length") ||
                low.contains("context window") ||
                low.contains("exceeds the context") ||
                low.contains("prompt is too long") ||
                low.contains("request too large") ||
                low.contains("payload too large") ||
                low.contains("reduce the length") ||
                low.contains("input token count") ||
                low.contains("exceeds the maximum number of tokens") ||
                low.contains("max_input_tokens") ||
                low.contains("http 413") ||
                (low.contains("413") && low.contains("too large"))
            if (explicitSizeOverflow) return true
            if (low.contains("rate limit") ||
                low.contains("rate_limit") ||
                low.contains("too many requests") ||
                low.contains("per minute") ||
                low.contains("tpm") ||
                low.contains("rpm") ||
                low.contains("quota") ||
                low.contains("http 429")
            ) {
                return false
            }
            return low.contains("too many tokens") ||
                (low.contains("context") && low.contains("token") && (low.contains("limit") || low.contains("exceed"))) ||
                (low.contains("prompt") && low.contains("token") && (low.contains("limit") || low.contains("exceed"))) ||
                (low.contains("input") && low.contains("token") && low.contains("exceed"))
        }

        internal fun parseContextLimitFromError(errText: String?): Int? {
            if (errText.isNullOrBlank()) return null
            val regex = Regex("""\b\d{1,3}(?:,\d{3})+\b|\b\d{4,7}\b""")
            var fallback: Int? = null
            for (m in regex.findAll(errText)) {
                val n = m.value.replace(",", "").toIntOrNull() ?: continue
                if (n in 4096..2_000_000) {
                    if (n in ROUND_CONTEXT_SIZES) return n
                    if (fallback == null) fallback = n
                }
            }
            return fallback
        }

        internal fun resolveEffectiveContextWindow(providerId: String, model: String): Int {
            val key = "${SyncBundleCodec.canonicalProviderName(providerId)}:${model.trim().lowercase()}"
            LEARNED_CONTEXT_LIMITS[key]?.let { return it }
            val m = model.lowercase()
            return when {
                m.contains("8k") || m.contains("8192") -> 8192
                m.contains("16k") || m.contains("16384") -> 16384
                m.contains("32k") || m.contains("32768") || m.contains("gemma2-9b") || m.contains("mixtral-8x7b") -> 32768
                m.contains("gemini") -> 1_000_000
                m.contains("claude") -> 200_000
                m.contains("gpt-4.1") || m.contains("gpt-5") -> 1_000_000
                else -> 128_000
            }
        }

        private fun buildRollingHistorySummary(dropped: List<ChatMessage>): String {
            if (dropped.isEmpty()) return ""
            val bullets = dropped.takeLast(24).mapNotNull { msg ->
                val clean = msg.content.replace(Regex("\\s+"), " ").trim()
                if (clean.isEmpty()) return@mapNotNull null
                val tag = if (msg.role.equals("user", ignoreCase = true)) "User" else "Lontar"
                "- [$tag] ${clean.take(280)}"
            }
            if (bullets.isEmpty()) return ""
            return "[Ringkasan Konteks Sebelumnya (${dropped.size} pesan diringkas agar muat context window)]\n${bullets.joinToString("\n")}"
        }

        internal fun clipTextWithHeadTail(text: String, maxChars: Int): String {
            if (maxChars <= 0 || text.length <= maxChars) return text
            val notice = "\n... [dipotong demi batas konteks] ...\n"
            if (maxChars <= notice.length + 120) return text.take(maxChars)
            val usable = maxChars - notice.length
            val headLen = (usable * 0.65).toInt().coerceAtLeast(60)
            val tailLen = (usable - headLen).coerceAtLeast(60)
            return "${text.take(headLen)}$notice${text.takeLast(tailLen)}"
        }

        internal fun budgetAttachmentsForChars(
            attachments: List<ChatAttachment>,
            maxChars: Int
        ): List<ChatAttachment> {
            if (attachments.isEmpty() || maxChars <= 0) return attachments
            val textEntries = attachments.filter { !it.textContent.isNullOrBlank() }
            if (textEntries.isEmpty()) return attachments
            val totalText = textEntries.sumOf { it.textContent!!.length }
            if (totalText <= maxChars) return attachments

            val minShare = minOf(400, maxOf(80, maxChars / textEntries.size))
            return attachments.map { att ->
                val raw = att.textContent
                if (raw.isNullOrBlank()) {
                    att
                } else {
                    val proportional = ((raw.length.toDouble() / totalText.toDouble()) * maxChars).toInt()
                    val share = maxOf(minShare, proportional).coerceAtMost(maxChars)
                    att.copy(textContent = clipTextWithHeadTail(raw, share))
                }
            }
        }

        internal fun sanitizeConversationHistory(
            history: List<ChatMessage>,
            maxChars: Int = MAX_HISTORY_CHARS
        ): List<ChatMessage> {
            val allValid = history.filter { !it.isUiNotice && it.content.isNotBlank() }
            val filtered = allValid.takeLast(MAX_HISTORY_TURNS)
            val maxAttachmentPerMsg = (maxChars * 0.45).toInt().coerceAtLeast(2_000)

            val bounded = mutableListOf<ChatMessage>()
            var chars = 0
            var splitIdx = filtered.size
            for (i in filtered.indices.reversed()) {
                val item = filtered[i]
                val effectiveContent = if (item.attachmentContext.isNotBlank()) {
                    val clippedAtt = clipTextWithHeadTail(item.attachmentContext, maxAttachmentPerMsg)
                    "${item.content}\n\n$clippedAtt"
                } else {
                    item.content
                }
                if (bounded.isNotEmpty() && chars + effectiveContent.length > maxChars) break
                val finalContent = if (bounded.isEmpty() && effectiveContent.length > maxChars) {
                    clipTextWithHeadTail(effectiveContent, maxChars)
                } else {
                    effectiveContent
                }
                // Clear attachmentContext on the hydrated copy so subsequent 32k retries won't re-append it.
                bounded.add(0, item.copy(content = finalContent, attachmentContext = ""))
                chars += finalContent.length
                splitIdx = i
            }
            val trimmed = bounded.dropWhile { !it.role.equals("user", ignoreCase = true) }
            val droppedCount = (allValid.size - filtered.size) + splitIdx
            if (droppedCount > 0) {
                val summary = buildRollingHistorySummary(allValid.take(droppedCount))
                if (summary.isNotEmpty()) {
                    return listOf(
                        ChatMessage(role = "user", content = summary),
                        ChatMessage(role = "assistant", content = "Dipahami, ringkasan konteks sebelumnya akan saya jadikan acuan.")
                    ) + trimmed
                }
            }
            return trimmed
        }

        private val SHARED_OK_HTTP_CLIENT: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .writeTimeout(60, TimeUnit.SECONDS)
                .readTimeout(90, TimeUnit.SECONDS)
                .callTimeout(240, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build()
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

        internal fun isAccountExhaustedError(err: Throwable): Boolean {
            val status = (err as? ProviderHttpException)?.statusCode ?: 0
            if (status == 402) return true
            val msg = err.message.orEmpty().lowercase()
            return listOf(
                "insufficient balance",
                "insufficient_balance",
                "insufficient_quota",
                "insufficient quota",
                "insufficient credit",
                "insufficient_credits",
                "out of credits",
                "credit balance is too low",
                "exceeded your current quota",
                "billing",
                "monthly quota",
                "daily quota",
                "out of tokens",
                "free_limit",
                "free limit"
            ).any { msg.contains(it) }
        }

        internal fun isTransientRateLimitError(err: Throwable): Boolean {
            if (isAccountExhaustedError(err)) return false
            val status = (err as? ProviderHttpException)?.statusCode ?: 0
            if (status == 429) return true
            val msg = err.message.orEmpty().lowercase()
            return listOf(
                "rate_limit",
                "rate limit",
                "too many requests",
                "requests per minute",
                "tokens per minute",
                "concurrency limit",
                "resource_exhausted",
                "quota exceeded"
            ).any { msg.contains(it) }
        }

        internal fun isTransientServerError(err: Throwable): Boolean {
            val status = (err as? ProviderHttpException)?.statusCode ?: 0
            if (status in setOf(500, 502, 503, 529)) return true
            val msg = err.message.orEmpty().lowercase()
            return listOf(
                "overloaded",
                "at capacity",
                "service unavailable",
                "temporarily unavailable",
                "bad gateway",
                "internal server error"
            ).any { msg.contains(it) }
        }

        internal fun extractRetryAfterSecs(err: Throwable): Long? {
            (err as? ProviderHttpException)?.retryAfterSecs?.let { return it }
            val msg = err.message.orEmpty().lowercase()
            val match = Regex("""(?:try again in|retry after|retry in|wait)\s+(\d+(?:\.\d+)?)\s*(ms|s)""").find(msg)
                ?: return null
            val raw = match.groupValues[1].toDoubleOrNull() ?: return null
            if (raw <= 0.0) return null
            val secs = if (match.groupValues[2] == "ms") kotlin.math.ceil(raw / 1000.0).toLong() else kotlin.math.ceil(raw).toLong()
            return secs.coerceIn(1L, 120L)
        }

        internal fun classifyFailoverReason(err: Throwable): String {
            val httpErr = err as? ProviderHttpException
            val status = httpErr?.statusCode ?: 0
            val msg = err.message.orEmpty().lowercase()
            val base = when {
                isAccountExhaustedError(err) -> "saldo/kuota habis"
                isTransientRateLimitError(err) -> "rate limit sementara (RPM/TPM)"
                status == 408 || status == 504 || msg.contains("timeout") || msg.contains("timed out") ->
                    "koneksi timeout"
                err is IOException || listOf("connection reset", "connection refused", "socket", "offline", "dns").any { msg.contains(it) } ->
                    "koneksi terputus atau gangguan jaringan"
                status == 404 || status == 410 || listOf("model_not_found", "model not found", "does not exist", "deprecated", "no endpoints found").any { msg.contains(it) } ->
                    "model tidak ditemukan atau tidak tersedia"
                isTransientServerError(err) ->
                    "server penyedia sedang gangguan/padat"
                msg.contains("kosong") || msg.contains("empty response") ->
                    "respons penyedia kosong"
                status > 0 -> "HTTP $status"
                else -> "gangguan penyedia"
            }
            val snippet = (httpErr?.detail?.takeIf { it.isNotBlank() } ?: err.message.orEmpty())
                .replace(Regex("""^[^:]+API Error \(\d+\):\s*""", RegexOption.IGNORE_CASE), "")
                .replace(Regex("""\s+"""), " ")
                .trim()
                .take(84)
            val detailTag = when {
                status > 0 && snippet.isNotEmpty() -> "HTTP $status: $snippet"
                status > 0 -> "HTTP $status"
                else -> snippet
            }
            return if (detailTag.isNotEmpty() && !detailTag.equals(base, ignoreCase = true)) {
                "$base [$detailTag]"
            } else {
                base
            }
        }

        internal fun isRetryableFailure(err: Throwable): Boolean {
            if (err is CancellationException) return false
            if (err is ProviderHttpException) {
                if (err.statusCode == 401 || (err.statusCode == 403 && !isAccountExhaustedError(err))) return false
                if (err.statusCode in setOf(402, 404, 408, 410, 429, 500, 502, 503, 504, 529)) return true
                if (err.statusCode == 400) return isAccountExhaustedError(err)
                return isAccountExhaustedError(err) || isTransientRateLimitError(err) || isTransientServerError(err)
            }
            if (err is IOException) return true
            val msg = err.message.orEmpty().lowercase()
            return listOf("timeout", "timed out", "connection reset", "kosong", "empty response").any { msg.contains(it) }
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
        val rawCandidates = if (config.autoFailover) {
            buildCandidateProviders(config)
        } else {
            config.resolveCredentials(primaryProvider)?.let { listOf(primaryProvider to it.third) } ?: emptyList()
        }

        if (rawCandidates.isEmpty()) {
            return@withContext ChatMessage(
                role = "assistant",
                content = "Provider '$primaryProvider' belum memiliki kredensial aktif. Pilih model lain yang tersedia atau impor ulang paket lontar1.",
                model = "$primaryProvider:unconfigured",
                isUiNotice = true
            )
        }

        val primaryCand = rawCandidates.first()
        val fallbackPool = rawCandidates.drop(1)
        val readyFallbacks = fallbackPool.filter { (pid, mdl) -> !isInCooldown(pid, mdl) }
        val effectiveFallbacks = (if (readyFallbacks.isNotEmpty()) readyFallbacks else fallbackPool.take(2))
            .take(MAX_FAILOVER_CANDIDATES)
        val candidates = listOf(primaryCand) + effectiveFallbacks

        val baseSystemPrompt = LontarI18n.modeSystemPrompt(config.mode, config.language)
        val orchBlock = if (config.orchestratorEnabled) {
            "\nMode Orchestrator Aktif: susun rencana singkat internal, audit ketergantungan terkait, eksekusi langkah berurutan hingga tuntas, lalu verifikasi hasil sebelum jawaban akhir."
        } else {
            ""
        }
        val customSys = config.systemPrompt.trim()
        val systemPrompt = if (customSys.isNotEmpty()) {
            "$baseSystemPrompt$orchBlock\n\nInstruksi Tambahan Pengguna:\n$customSys"
        } else {
            "$baseSystemPrompt$orchBlock"
        }
        val reasoningEffort = config.effectiveReasoningEffort()
        val temperature = config.temperature?.takeIf { it in 0.0..2.0 }
        val baseChars = systemPrompt.length +
            history.filter { !it.isUiNotice && it.content.isNotBlank() }
                .sumOf { it.content.length + it.attachmentContext.length } +
            prompt.length +
            attachments.sumOf { it.textContent?.length ?: 1024 }

        var lastError: Exception? = null
        var lastFailoverReason: String? = null
        var lastModelBadge = "$primaryProvider"
        val failoverStartedMs = System.currentTimeMillis()

        for (index in candidates.indices) {
            currentCoroutineContext().ensureActive()
            if (index > 0 && System.currentTimeMillis() - failoverStartedMs >= MAX_FAILOVER_BUDGET_MS) {
                break
            }
            val (providerId, activeModel) = candidates[index]
            val creds = config.resolveCredentials(providerId) ?: continue
            val (rawBaseUrl, apiKey, resolvedModel) = creds
            val modelToUse = activeModel.ifBlank { resolvedModel }
            lastModelBadge = "$modelToUse [$providerId]"
            val fromPrev = if (index == 0) null else {
                val r = lastFailoverReason
                if (r.isNullOrBlank()) candidates[index - 1].first else "${candidates[index - 1].first} ($r)"
            }

            onStatus(providerId, modelToUse, fromPrev)

            try {
                val replyData = executeSingleProvider(
                    providerId = providerId,
                    baseUrl = rawBaseUrl,
                    apiKey = apiKey,
                    model = modelToUse,
                    systemPrompt = systemPrompt,
                    temperature = temperature,
                    reasoningEffort = reasoningEffort,
                    history = history,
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
                    failedOverFrom = if (providerId != primaryProvider) {
                        val r = lastFailoverReason
                        if (r.isNullOrBlank()) primaryProvider else "$primaryProvider ($r)"
                    } else null,
                    promptTokens = replyData.promptTokens,
                    completionTokens = replyData.completionTokens,
                    totalTokens = replyData.totalTokens,
                    isTokenEstimated = replyData.isTokenEstimated
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                var effectiveErr = e
                // Retry primary once on transient RPM/TPM 429 or 5xx hiccup before failing over
                if (index == 0 && (isTransientRateLimitError(effectiveErr) || isTransientServerError(effectiveErr))) {
                    val retryAfter = extractRetryAfterSecs(effectiveErr)
                    val shouldRetry = retryAfter == null || retryAfter <= 8L
                    if (shouldRetry) {
                        val waitMs = if (retryAfter != null) {
                            (retryAfter * 1000L).coerceAtMost(8_000L)
                        } else {
                            transientRetryDelayMs.coerceAtLeast(0L)
                        }
                        onStatus(providerId, modelToUse, null)
                        if (waitMs > 0L) delay(waitMs)
                        try {
                            val retryReply = executeSingleProvider(
                                providerId = providerId,
                                baseUrl = rawBaseUrl,
                                apiKey = apiKey,
                                model = modelToUse,
                                systemPrompt = systemPrompt,
                                temperature = temperature,
                                reasoningEffort = reasoningEffort,
                                history = history,
                                rawUserPrompt = prompt,
                                attachments = attachments,
                                fallbackPromptChars = baseChars,
                                onDelta = onDelta
                            )
                            return@withContext ChatMessage(
                                role = "assistant",
                                content = retryReply.content,
                                thinking = retryReply.thinking,
                                model = "$modelToUse [$providerId]",
                                usedProviderId = providerId,
                                usedModelId = modelToUse,
                                failedOverFrom = null,
                                promptTokens = retryReply.promptTokens,
                                completionTokens = retryReply.completionTokens,
                                totalTokens = retryReply.totalTokens,
                                isTokenEstimated = retryReply.isTokenEstimated
                            )
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (retryErr: Exception) {
                            effectiveErr = retryErr
                        }
                    }
                }
                markProviderCooldown(providerId, modelToUse, effectiveErr)
                lastError = effectiveErr
                lastFailoverReason = classifyFailoverReason(effectiveErr)
                val canRetry = config.autoFailover && index + 1 < candidates.size && isRetryableFailure(effectiveErr)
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
        reasoningEffort: String?,
        history: List<ChatMessage>,
        rawUserPrompt: String,
        attachments: List<ChatAttachment>,
        fallbackPromptChars: Int,
        onDelta: (String, String) -> Unit
    ): ProviderReply {
        val effectiveCw = resolveEffectiveContextWindow(providerId, model)
        val initialMaxChars = (effectiveCw * 0.68 * 3.5).toInt().coerceAtLeast(12_000)
        var workingHistory = sanitizeConversationHistory(history, initialMaxChars)
        var workingPrompt = rawUserPrompt
        var workingAttachments = budgetAttachmentsForChars(
            attachments,
            (initialMaxChars * 0.65).toInt().coerceAtLeast(8_000)
        )
        var overflowRetries = 0
        val combinedContent = StringBuilder()
        val combinedThinking = StringBuilder()
        var totalPromptTok = 0
        var totalCompTok = 0
        var anyEstimated = false
        var lastFinishReason: String? = null

        var round = 0
        while (round <= MAX_AUTO_CONTINUATIONS) {
            currentCoroutineContext().ensureActive()
            val prefixContent = combinedContent.toString()
            val prefixThinking = combinedThinking.toString()
            val wrappedDelta: (String, String) -> Unit = { deltaText, deltaThink ->
                val fullText = if (prefixContent.isEmpty()) deltaText else prefixContent + deltaText
                val fullThink = when {
                    prefixThinking.isEmpty() -> deltaThink
                    deltaThink.isEmpty() -> prefixThinking
                    else -> "$prefixThinking\n\n$deltaThink"
                }
                onDelta(fullText, fullThink)
            }

            val turn = try {
                when (providerId) {
                    "gemini" -> callGeminiStreaming(
                        baseUrl, apiKey, model, systemPrompt, temperature, reasoningEffort, workingHistory, workingPrompt, workingAttachments, fallbackPromptChars, wrappedDelta
                    )
                    "anthropic" -> callAnthropicStreaming(
                        baseUrl, apiKey, model, systemPrompt, temperature, reasoningEffort, workingHistory, workingPrompt, workingAttachments, fallbackPromptChars, wrappedDelta
                    )
                    else -> callOpenAiStreaming(
                        providerId, baseUrl, apiKey, model, systemPrompt, temperature, reasoningEffort, workingHistory, workingPrompt, workingAttachments, fallbackPromptChars, wrappedDelta
                    )
                }
            } catch (err: Exception) {
                if (isContextOverflowError(err.message) && overflowRetries < 2) {
                    overflowRetries += 1
                    val parsedLimit = parseContextLimitFromError(err.message)
                    val curCw = resolveEffectiveContextWindow(providerId, model)
                    val nextLimit = parsedLimit ?: minOf(curCw, 32_768)
                    val key = "${SyncBundleCodec.canonicalProviderName(providerId)}:${model.trim().lowercase()}"
                    LEARNED_CONTEXT_LIMITS[key] = nextLimit
                    val factor = if (overflowRetries == 1) 0.55 else 0.30
                    val shrunkChars = (nextLimit * factor * 3.2).toInt().coerceAtLeast(6_000)
                    workingHistory = sanitizeConversationHistory(
                        workingHistory,
                        (shrunkChars * 0.65).toInt().coerceAtLeast(3_000)
                    )
                    workingAttachments = budgetAttachmentsForChars(
                        workingAttachments,
                        (shrunkChars * 0.55).toInt().coerceAtLeast(4_000)
                    )
                    val maxPromptChars = (shrunkChars * 0.45).toInt().coerceAtLeast(2_000)
                    if (workingPrompt.length > maxPromptChars) {
                        workingPrompt = clipTextWithHeadTail(workingPrompt, maxPromptChars)
                    }
                    continue
                }
                throw err
            }

            if (turn.content.isNotEmpty()) combinedContent.append(turn.content)
            if (turn.thinking.isNotBlank()) {
                if (combinedThinking.isNotEmpty()) combinedThinking.append("\n\n")
                combinedThinking.append(turn.thinking)
            }
            totalPromptTok += turn.promptTokens
            totalCompTok += turn.completionTokens
            if (turn.isTokenEstimated) anyEstimated = true
            lastFinishReason = turn.finishReason

            if (!isTruncatedFinishReason(turn.finishReason) || turn.content.isBlank() || round >= MAX_AUTO_CONTINUATIONS) {
                break
            }

            val turnUserText = if (workingAttachments.isNotEmpty()) {
                combinePromptWithAttachments(workingPrompt, workingAttachments, includeMediaFallbackNotes = false)
            } else {
                workingPrompt
            }
            workingHistory = workingHistory + listOf(
                ChatMessage(role = "user", content = turnUserText),
                ChatMessage(role = "assistant", content = turn.content)
            )
            workingPrompt = AUTO_CONTINUE_PROMPT
            workingAttachments = emptyList()
            round += 1
        }

        return ProviderReply(
            content = combinedContent.toString(),
            thinking = combinedThinking.toString(),
            promptTokens = totalPromptTok,
            completionTokens = totalCompTok,
            totalTokens = totalPromptTok + totalCompTok,
            isTokenEstimated = anyEstimated,
            finishReason = lastFinishReason
        )
    }

    private suspend fun callGeminiStreaming(
        rawBaseUrl: String,
        apiKey: String,
        model: String,
        systemPrompt: String,
        temperature: Double?,
        reasoningEffort: String?,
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
            applyGeminiReasoningEffort(this, model, reasoningEffort)
        }

        val req = Request.Builder()
            .url(url)
            .addHeader("x-goog-api-key", apiKey)
            .addHeader("Content-Type", "application/json")
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        return executeSseOrJson("gemini", req, fallbackPromptChars, onDelta, sseExtractor = { json ->
            val candidate = json.getAsJsonArray("candidates")?.firstOrNull()?.asJsonObject
            val parts = candidate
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
            val fr = candidate?.get("finishReason")?.takeIf { !it.isJsonNull }?.asString
            SseDeltaExtraction(text, thinking, pTok, cTok, tTok, fr)
        }, nonSseExtractor = { rawJson ->
            val root = JsonParser.parseString(rawJson).asJsonObject
            val candidate = root.getAsJsonArray("candidates")?.firstOrNull()?.asJsonObject
            val parts = candidate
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
            val fr = candidate?.get("finishReason")?.takeIf { !it.isJsonNull }?.asString
            val finalContent = content.ifEmpty { combinedText }
            val (fp, fc, est) = finalizeTokenUsage(pTok, cTok, tTok, fallbackPromptChars, finalContent)
            ProviderReply(finalContent, combinedThink, fp, fc, fp + fc, est, fr)
        })
    }

    private suspend fun callAnthropicStreaming(
        rawBaseUrl: String,
        apiKey: String,
        model: String,
        systemPrompt: String,
        temperature: Double?,
        reasoningEffort: String?,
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
            addProperty("max_tokens", 16384)
            addProperty("system", systemPrompt)
            addProperty("stream", true)
            applyAnthropicReasoningEffort(this, model, reasoningEffort)
            applyAnthropicTemperature(this, temperature)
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
                    val sr = json.getAsJsonObject("delta")?.get("stop_reason")?.takeIf { !it.isJsonNull }?.asString
                    SseDeltaExtraction(completionTokens = cTok, finishReason = sr)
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
            val sr = root.get("stop_reason")?.takeIf { !it.isJsonNull }?.asString
            val (fp, fc, est) = finalizeTokenUsage(pTok, cTok, pTok + cTok, fallbackPromptChars, finalContent)
            ProviderReply(finalContent, thinking, fp, fc, fp + fc, est, sr)
        })
    }

    private suspend fun callOpenAiStreaming(
        providerId: String,
        rawBaseUrl: String,
        apiKey: String,
        model: String,
        systemPrompt: String,
        temperature: Double?,
        reasoningEffort: String?,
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
            applyOpenAiReasoningEffort(this, providerId, model, reasoningEffort)
            applyOpenAiTemperature(this, providerId, model, temperature)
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
            val choice = json.getAsJsonArray("choices")?.firstOrNull()?.asJsonObject
            val delta = choice?.getAsJsonObject("delta")
            val text = delta?.get("content")?.takeIf { !it.isJsonNull }?.asString.orEmpty()
            val reason = delta?.get("reasoning_content")?.takeIf { !it.isJsonNull }?.asString
                ?: delta?.get("reasoning")?.takeIf { !it.isJsonNull }?.asString
                ?: ""
            val u = json.getAsJsonObject("usage")
            val pTok = u?.get("prompt_tokens")?.takeIf { !it.isJsonNull }?.asInt ?: 0
            val cTok = u?.get("completion_tokens")?.takeIf { !it.isJsonNull }?.asInt ?: 0
            val tTok = u?.get("total_tokens")?.takeIf { !it.isJsonNull }?.asInt ?: 0
            val fr = choice?.get("finish_reason")?.takeIf { !it.isJsonNull }?.asString
            SseDeltaExtraction(text, reason, pTok, cTok, tTok, fr)
        }, nonSseExtractor = { rawJson ->
            val root = JsonParser.parseString(rawJson).asJsonObject
            val choice = root.getAsJsonArray("choices")?.firstOrNull()?.asJsonObject
            val msgObj = choice?.getAsJsonObject("message")
            val reply = msgObj?.get("content")?.takeIf { !it.isJsonNull }?.asString.orEmpty()
            val reason = msgObj?.get("reasoning_content")?.takeIf { !it.isJsonNull }?.asString.orEmpty()
            val fr = choice?.get("finish_reason")?.takeIf { !it.isJsonNull }?.asString
            val (clean, inlineThink) = splitThinkingAndContent(reply)
            val combinedThink = listOf(reason.trim(), inlineThink).filter { it.isNotEmpty() }.joinToString("\n\n")
            val finalContent = if (isTruncatedFinishReason(fr) && !reply.contains("<think>")) {
                reply.trimStart()
            } else {
                clean.ifEmpty { reply.trim() }
            }
            val u = root.getAsJsonObject("usage")
            val pTok = u?.get("prompt_tokens")?.takeIf { !it.isJsonNull }?.asInt ?: 0
            val cTok = u?.get("completion_tokens")?.takeIf { !it.isJsonNull }?.asInt ?: 0
            val tTok = u?.get("total_tokens")?.takeIf { !it.isJsonNull }?.asInt ?: 0
            val (fp, fc, est) = finalizeTokenUsage(pTok, cTok, tTok, fallbackPromptChars, finalContent)
            ProviderReply(finalContent, combinedThink, fp, fc, fp + fc, est, fr)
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
                val rawErr = runCatching { res.body?.string().orEmpty() }.getOrDefault("").take(4_096)
                val parsedMsg = runCatching {
                    JsonParser.parseString(rawErr).asJsonObject
                        .getAsJsonObject("error")?.get("message")?.asString
                }.getOrNull()
                val errSnippet = rawErr
                    .replace(Regex("<[^>]+>"), " ")
                    .replace(Regex("\\s+"), " ")
                    .trim()
                    .take(400)
                val detail = (parsedMsg ?: errSnippet.ifEmpty { "Respons kosong" }).take(140)
                val retryAfterSecs = res.header("Retry-After")
                    ?.trim()
                    ?.toDoubleOrNull()
                    ?.takeIf { it > 0.0 }
                    ?.let { kotlin.math.ceil(it).toLong().coerceIn(1L, 120L) }
                val msg = "$providerLabel API Error (${res.code}): $detail"
                throw ProviderHttpException(res.code, msg, retryAfterSecs, detail)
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
            var capturedFinishReason: String? = null
            val tokenUsage = IntArray(3) // [0]=prompt, [1]=completion, [2]=total
            val streamStartedMs = System.currentTimeMillis()
            var lastProgressMs = streamStartedMs

            while (!source.exhausted()) {
                currentCoroutineContext().ensureActive()
                val line = source.readUtf8Line() ?: break
                rawLines.append(line).append('\n')
                val nowLoop = System.currentTimeMillis()
                if (nowLoop - lastProgressMs > STREAM_IDLE_TIMEOUT_MS ||
                    nowLoop - streamStartedMs > STREAM_MAX_DURATION_MS
                ) {
                    call.cancel()
                    throw java.net.SocketTimeoutException(
                        "koneksi timeout pada $providerLabel (stream diam >${STREAM_IDLE_TIMEOUT_MS / 1000}s tanpa token)"
                    )
                }
                val trimmed = line.trimStart()
                if (!trimmed.startsWith("data:")) continue
                val payload = trimmed.removePrefix("data:").trim()
                if (payload.isEmpty() || payload == "[DONE]") continue
                val jsonObj = runCatching { JsonParser.parseString(payload).asJsonObject }.getOrNull() ?: continue
                parsedAnyEvent = true
                val extracted = sseExtractor(jsonObj)
                if (extracted.text.isNotEmpty() || extracted.thinking.isNotEmpty() || !extracted.finishReason.isNullOrBlank()) {
                    lastProgressMs = nowLoop
                }
                if (extracted.promptTokens > 0) tokenUsage[0] = extracted.promptTokens
                if (extracted.completionTokens > 0) tokenUsage[1] = extracted.completionTokens
                if (extracted.totalTokens > 0) tokenUsage[2] = extracted.totalTokens
                if (!extracted.finishReason.isNullOrBlank()) capturedFinishReason = extracted.finishReason
                if (extracted.thinking.isNotEmpty()) filter.pushReasoning(extracted.thinking)
                if (extracted.text.isNotEmpty()) filter.pushText(extracted.text)

                if ((extracted.text.isNotEmpty() || extracted.thinking.isNotEmpty()) && nowLoop - lastEmitMs >= 110L) {
                    lastEmitMs = nowLoop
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
                return ProviderReply(finalContent, finalThink, fp, fc, fp + fc, est, capturedFinishReason)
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
            "$who: ${m.content.take(2400)}"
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
