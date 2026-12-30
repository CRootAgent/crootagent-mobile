package com.crootagent.mobile

import androidx.arch.core.executor.testing.InstantTaskExecutorRule
import com.crootagent.mobile.data.attachments.AttachmentExtractor
import com.crootagent.mobile.data.i18n.LontarI18n
import com.crootagent.mobile.data.model.ChatAttachment
import com.crootagent.mobile.data.model.ChatMessage
import com.crootagent.mobile.data.model.StoredLontarConfig
import com.crootagent.mobile.data.model.SyncProviderEntry
import com.crootagent.mobile.data.repository.AgentRepository
import com.crootagent.mobile.data.storage.ConfigStorage
import com.crootagent.mobile.data.storage.SessionStateSnapshot
import com.crootagent.mobile.data.storage.SessionStorage
import com.crootagent.mobile.ui.viewmodel.AgentViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@OptIn(ExperimentalCoroutinesApi::class)
class AgentRepositoryFeatureTest {

    @get:Rule
    val instantTaskExecutorRule = InstantTaskExecutorRule()

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun extractsDocxParagraphsTablesAndHeadersCleanly() {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry("word/header1.xml"))
            zos.write("<w:hdr><w:p><w:r><w:t>Dokumen Lontar</w:t></w:r></w:p></w:hdr>".toByteArray())
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("word/document.xml"))
            zos.write(
                "<w:document><w:body><w:p><w:r><w:t>Isi &amp; Kontrak</w:t></w:r></w:p><w:tbl><w:tr><w:tc><w:p><w:r><w:t>Android</w:t></w:r></w:p></w:tc><w:tc><w:p><w:r><w:t>Kotlin</w:t></w:r></w:p></w:tc></w:tr></w:tbl></w:body></w:document>".toByteArray()
            )
            zos.closeEntry()
        }

        val extracted = AttachmentExtractor.extractDocxText(baos.toByteArray())
        assertTrue(extracted.contains("Dokumen Lontar"))
        assertTrue(extracted.contains("Isi & Kontrak"))
        assertTrue(extracted.contains("Android"))
        assertTrue(extracted.contains("Kotlin"))
    }

    @Test
    fun languagePackHas12LanguagesAndUpdatesDirectives() {
        assertEquals(12, LontarI18n.LANGUAGES.size)
        assertEquals("ja", LontarI18n.normalizeCode("Japanese"))
        assertTrue(LontarI18n.aiReplyDirective("ko").contains("한국어"))
        assertTrue(LontarI18n.modeSystemPrompt("study", "en").contains("Reply in English"))
    }

    @Test
    fun streamsSseWithThinkFilterFailsOverOn429AndDiscoversModels() = runTest(testDispatcher) {
        val seenHosts = mutableListOf<String>()
        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val url = req.url.toString()
                seenHosts.add(url)

                when {
                    url.contains("groq.com") -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(429)
                        .message("Too Many Requests")
                        .body("{\"error\":{\"message\":\"Rate limit\"}}".toResponseBody("application/json".toMediaType()))
                        .build()

                    url.contains("deepseek.com/models") -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("{\"data\":[{\"id\":\"deepseek-chat\"},{\"id\":\"deepseek-reasoner\"}]}".toResponseBody("application/json".toMediaType()))
                        .build()

                    url.contains("deepseek.com/chat/completions") -> {
                        val sseBody = listOf(
                            "data: {\"choices\":[{\"delta\":{\"content\":\"<thi\"}}]}",
                            "data: {\"choices\":[{\"delta\":{\"content\":\"nk>Rasional DeepSeek</thi\"}}]}",
                            "data: {\"choices\":[{\"delta\":{\"content\":\"nk>Halo dari DeepSeek!\"}}]}",
                            "data: [DONE]"
                        ).joinToString("\n\n") + "\n\n"
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(sseBody.toResponseBody("text/event-stream".toMediaType()))
                            .build()
                    }

                    else -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(404)
                        .message("Not Found")
                        .body("{}".toResponseBody("application/json".toMediaType()))
                        .build()
                }
            })
            .build()

        AgentRepository.clearProviderCooldowns()
        val repo = AgentRepository(ioDispatcher = testDispatcher, customClient = client, transientRetryDelayMs = 1L)
        val cfg = StoredLontarConfig(
            defaultProvider = "groq",
            providers = mapOf(
                "groq" to SyncProviderEntry("gsk-1", "llama-3.3-70b-versatile", "https://api.groq.com/openai/v1"),
                "deepseek" to SyncProviderEntry("dsk-1", "deepseek-chat", "https://api.deepseek.com")
            ),
            language = "en",
            autoFailover = true
        )

        val deltaSnapshots = mutableListOf<String>()
        val result = repo.executeWithStreaming(
            prompt = "Halo Android",
            history = emptyList(),
            attachments = listOf(ChatAttachment(kind = "docx", name = "spec.docx", textContent = "Konten DOCX")),
            config = cfg,
            onDelta = { text, _ -> deltaSnapshots.add(text) }
        )

        assertEquals("Halo dari DeepSeek!", result.content)
        assertEquals("Rasional DeepSeek", result.thinking)
        assertTrue(
            "Expected detailed transient rate-limit reason, got: ${result.failedOverFrom}",
            result.failedOverFrom?.contains("groq (rate limit sementara (RPM/TPM)") == true &&
                result.failedOverFrom?.contains("HTTP 429") == true
        )
        assertTrue(result.model?.contains("deepseek") == true)
        assertTrue(seenHosts.any { it.contains("groq.com") })

        val discovered = repo.fetchModels(cfg, "deepseek")
        assertEquals(listOf("deepseek-chat", "deepseek-reasoner"), discovered)
    }

    @Test
    fun confirmsLargeAttachmentsAndPersistsSessionsAcrossReload() {
        val bigAttachment = ChatAttachment(kind = "docx", name = "besar.docx", textContent = "x".repeat(16_100))
        assertTrue(AttachmentExtractor.shouldConfirmLargeAttachments(listOf(bigAttachment), "cek"))
        assertFalse(AttachmentExtractor.shouldConfirmLargeAttachments(emptyList(), "x".repeat(20_000)))

        val configStore = object : ConfigStorage {
            var cfg: StoredLontarConfig? = StoredLontarConfig(
                defaultProvider = "groq",
                providers = mapOf("groq" to SyncProviderEntry("gsk-ok", "llama-3.3-70b-versatile", null))
            )
            override fun load(): StoredLontarConfig? = cfg
            override fun save(config: StoredLontarConfig) { cfg = config }
            override fun clear() { cfg = null }
            override fun wipeLegacyPlaintextPrefs() {}
        }

        val sessionStore = object : SessionStorage {
            var snap = SessionStateSnapshot()
            override fun loadSessions(): SessionStateSnapshot = snap
            override fun saveSessions(snapshot: SessionStateSnapshot) { snap = snapshot }
        }

        val vm = AgentViewModel(AgentRepository(testDispatcher), configStore, sessionStore)
        vm.selectMode("study")
        vm.selectLanguage("en")
        assertEquals("study", configStore.cfg?.mode)
        assertEquals("en", configStore.cfg?.language)

        vm.createNewSession()
        assertEquals(2, vm.sessions.value?.size)
        assertEquals(2, sessionStore.snap.sessions.size)

        // System language normalization maps legacy Android "in" to "id" and syncSystemLanguage persists
        assertEquals("id", LontarI18n.normalizeCode("in"))
        vm.syncSystemLanguage("in")
        assertEquals("id", vm.language.value)
        assertEquals("id", configStore.cfg?.language)

        // Endpoint update and custom endpoint persistence
        vm.updateProviderEndpoint("groq", "https://custom-groq.example.com/v1/chat/completions", null, "llama-3.3-70b-specdec")
        assertEquals("https://custom-groq.example.com/v1", configStore.cfg?.activeEndpointUrl())
        assertEquals("llama-3.3-70b-specdec", configStore.cfg?.activeModelId())

        // Video & Audio attachment token accounting
        val mediaAtts = listOf(
            ChatAttachment(kind = "audio", name = "voice.mp3", sizeBytes = 2048, audioFormat = "mp3", mimeType = "audio/mpeg", base64Data = "SUQz"),
            ChatAttachment(kind = "video", name = "clip.mp4", sizeBytes = 4096, mimeType = "video/mp4", base64Data = "AAAA")
        )
        assertTrue(AttachmentExtractor.computeTotalChars(mediaAtts, "cek") >= 6144)
    }

    @Test
    fun parsesGeminiUsageAndAttachesAudioVideoInlineData() = runTest(testDispatcher) {
        var capturedBody = ""
        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val buf = okio.Buffer()
                req.body?.writeTo(buf)
                capturedBody = buf.readUtf8()
                val json = "{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"Video dan audio terbaca.\"}]}}],\"usageMetadata\":{\"promptTokenCount\":320,\"candidatesTokenCount\":45,\"totalTokenCount\":365}}"
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(json.toResponseBody("application/json".toMediaType()))
                    .build()
            })
            .build()

        val repo = AgentRepository(ioDispatcher = testDispatcher, customClient = client)
        val cfg = StoredLontarConfig(
            defaultProvider = "gemini",
            providers = mapOf("gemini" to SyncProviderEntry("AIza-gem", "gemini-3.5-flash-lite", null))
        )
        val msg = repo.executeWithStreaming(
            prompt = "Jelaskan isi audio dan video",
            history = emptyList(),
            attachments = listOf(
                ChatAttachment(kind = "audio", name = "suara.mp3", mimeType = "audio/mpeg", audioFormat = "mp3", base64Data = "SUQzAw=="),
                ChatAttachment(kind = "video", name = "demo.mp4", mimeType = "video/mp4", base64Data = "AAAAFA==")
            ),
            config = cfg
        )
        assertEquals("Video dan audio terbaca.", msg.content)
        assertEquals(320, msg.promptTokens)
        assertEquals(45, msg.completionTokens)
        assertEquals(365, msg.totalTokens)
        assertFalse(msg.isTokenEstimated)
        assertTrue(capturedBody.contains("audio/mpeg"))
        assertTrue(capturedBody.contains("video/mp4"))
    }

    @Test
    fun autoContinuesWhenProviderTruncatesWithLengthFinishReason() = runTest(testDispatcher) {
        var calls = 0
        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                calls += 1
                val req = chain.request()
                val json = if (calls == 1) {
                    """{"choices":[{"message":{"content":"Bagian awal "},"finish_reason":"length"}],"usage":{"prompt_tokens":30,"completion_tokens":10,"total_tokens":40}}"""
                } else {
                    """{"choices":[{"message":{"content":"dan lanjutan selesai."},"finish_reason":"stop"}],"usage":{"prompt_tokens":50,"completion_tokens":12,"total_tokens":62}}"""
                }
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(json.toResponseBody("application/json".toMediaType()))
                    .build()
            })
            .build()

        val repo = AgentRepository(ioDispatcher = testDispatcher, customClient = client)
        val cfg = StoredLontarConfig(
            defaultProvider = "groq",
            providers = mapOf("groq" to SyncProviderEntry("gsk-test", "llama-3.3-70b-versatile", null))
        )
        val msg = repo.executeWithStreaming(
            prompt = "Buat penjelasan panjang",
            history = emptyList(),
            config = cfg
        )
        assertEquals(2, calls)
        assertEquals("Bagian awal dan lanjutan selesai.", msg.content)
        assertEquals(80, msg.promptTokens)
        assertEquals(22, msg.completionTokens)
        assertEquals(102, msg.totalTokens)
    }

    @Test
    fun recoversFrom32kContextOverflowByTrimmingAndSummarizingHistory() = runTest(testDispatcher) {
        var calls = 0
        var secondBodyLen = 0
        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                calls += 1
                val req = chain.request()
                val buf = okio.Buffer()
                req.body?.writeTo(buf)
                val bodyStr = buf.readUtf8()
                if (calls == 1) {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(400)
                        .message("Bad Request")
                        .body("""{"error":{"message":"This model's maximum context length is 32768 tokens. Please reduce the length."}}""".toResponseBody("application/json".toMediaType()))
                        .build()
                } else {
                    secondBodyLen = bodyStr.length
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("""{"choices":[{"message":{"content":"Pulih setelah ringkas konteks."},"finish_reason":"stop"}],"usage":{"prompt_tokens":350,"completion_tokens":10,"total_tokens":360}}""".toResponseBody("application/json".toMediaType()))
                        .build()
                }
            })
            .build()

        val repo = AgentRepository(ioDispatcher = testDispatcher, customClient = client)
        val cfg = StoredLontarConfig(
            defaultProvider = "groq",
            providers = mapOf("groq" to SyncProviderEntry("gsk-test", "custom-32k-mobile", null))
        )
        val hugeHistory = mutableListOf<ChatMessage>()
        for (i in 1..12) {
            hugeHistory += ChatMessage(role = "user", content = "Pesan lama $i " + "A".repeat(6000))
            hugeHistory += ChatMessage(role = "assistant", content = "Balasan lama $i " + "B".repeat(6000))
        }
        val msg = repo.executeWithStreaming(
            prompt = "Pertanyaan terbaru",
            history = hugeHistory,
            config = cfg
        )
        assertEquals(2, calls)
        assertEquals("Pulih setelah ringkas konteks.", msg.content)
        assertTrue("Expected shrunk payload < 70000 chars, got $secondBodyLen", secondBodyLen < 70_000)
    }

    @Test
    fun rehydratesAttachmentContextAcrossTurnsAndPreservesAttachmentsOnAutoContinue() = runTest(testDispatcher) {
        val capturedBodies = mutableListOf<String>()
        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val buf = okio.Buffer()
                req.body?.writeTo(buf)
                capturedBodies += buf.readUtf8()
                val json = if (capturedBodies.size == 1) {
                    """{"choices":[{"message":{"content":"Bagian 1 selesai. "},"finish_reason":"length"}],"usage":{"prompt_tokens":100,"completion_tokens":20,"total_tokens":120}}"""
                } else {
                    """{"choices":[{"message":{"content":"Bagian 2 selesai."},"finish_reason":"stop"}],"usage":{"prompt_tokens":140,"completion_tokens":25,"total_tokens":165}}"""
                }
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(json.toResponseBody("application/json".toMediaType()))
                    .build()
            })
            .build()

        val repo = AgentRepository(ioDispatcher = testDispatcher, customClient = client)
        val cfg = StoredLontarConfig(
            defaultProvider = "groq",
            providers = mapOf("groq" to SyncProviderEntry("gsk-test", "llama-3.3-70b-versatile", null))
        )
        val historyWithAttachment = listOf(
            ChatMessage(
                role = "user",
                content = "Cek fungsi inti\n\n[Lampiran: arsitektur.rs]",
                attachmentNames = listOf("arsitektur.rs"),
                attachmentContext = "=== [Lampiran: arsitektur.rs] ===\nfn rahasia_lontar_v42() {}"
            ),
            ChatMessage(role = "assistant", content = "Fungsi sudah dicek.")
        )
        val currentAtt = listOf(
            ChatAttachment(kind = "text", name = "spec.md", textContent = "KONTRAK_MODUL_TERKINI_99")
        )

        val msg = repo.executeWithStreaming(
            prompt = "Bandingkan keduanya secara detail",
            history = historyWithAttachment,
            attachments = currentAtt,
            config = cfg
        )

        assertEquals(2, capturedBodies.size)
        assertEquals("Bagian 1 selesai. Bagian 2 selesai.", msg.content)
        assertTrue("Turn 1 must rehydrate prior attachmentContext", capturedBodies[0].contains("rahasia_lontar_v42"))
        assertTrue("Turn 1 must include current attachment", capturedBodies[0].contains("KONTRAK_MODUL_TERKINI_99"))
        assertTrue("Auto-continue turn 2 must retain prior attachmentContext", capturedBodies[1].contains("rahasia_lontar_v42"))
        assertTrue("Auto-continue turn 2 must retain round-0 attachment text", capturedBodies[1].contains("KONTRAK_MODUL_TERKINI_99"))
    }

    @Test
    fun budgetsOversizedAttachmentsOn32kOverflowRetry() = runTest(testDispatcher) {
        val capturedLengths = mutableListOf<Int>()
        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val buf = okio.Buffer()
                req.body?.writeTo(buf)
                capturedLengths += buf.readUtf8().length
                if (capturedLengths.size == 1) {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(400)
                        .message("Bad Request")
                        .body("""{"error":{"message":"This model's maximum context length is 32768 tokens. Please reduce the length."}}""".toResponseBody("application/json".toMediaType()))
                        .build()
                } else {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("""{"choices":[{"message":{"content":"Lampiran dipotong aman."},"finish_reason":"stop"}],"usage":{"prompt_tokens":400,"completion_tokens":12,"total_tokens":412}}""".toResponseBody("application/json".toMediaType()))
                        .build()
                }
            })
            .build()

        val repo = AgentRepository(ioDispatcher = testDispatcher, customClient = client)
        val cfg = StoredLontarConfig(
            defaultProvider = "groq",
            providers = mapOf("groq" to SyncProviderEntry("gsk-test", "custom-32k-att-test", null))
        )
        val giantAttachment = listOf(
            ChatAttachment(kind = "pdf", name = "buku_besar.pdf", textContent = "X".repeat(95_000))
        )
        val msg = repo.executeWithStreaming(
            prompt = "Ringkas buku ini",
            history = emptyList(),
            attachments = giantAttachment,
            config = cfg
        )

        assertEquals(2, capturedLengths.size)
        assertEquals("Lampiran dipotong aman.", msg.content)
        assertTrue(
            "Expected retry payload (${capturedLengths[1]}) < initial (${capturedLengths[0]}) and < 45000",
            capturedLengths[1] < capturedLengths[0] && capturedLengths[1] < 45_000
        )
    }

    @Test
    fun retriesTransient429WithoutFailoverAndIgnoresHttp400GenerateWordFalsePositive() = runTest(testDispatcher) {
        AgentRepository.clearProviderCooldowns()
        var groqCalls = 0
        val retryClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val url = req.url.toString()
                if (url.contains("groq.com")) {
                    groqCalls += 1
                    if (groqCalls == 1) {
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(429)
                            .message("Too Many Requests")
                            .body("""{"error":{"message":"Rate limit reached for RPM"}}""".toResponseBody("application/json".toMediaType()))
                            .build()
                    } else {
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body("""{"choices":[{"message":{"content":"Pulih tanpa pindah provider"},"finish_reason":"stop"}]}""".toResponseBody("application/json".toMediaType()))
                            .build()
                    }
                } else {
                    throw AssertionError("Unexpected failover call to $url")
                }
            })
            .build()

        val repo = AgentRepository(ioDispatcher = testDispatcher, customClient = retryClient, transientRetryDelayMs = 1L)
        val cfg = StoredLontarConfig(
            defaultProvider = "groq",
            providers = mapOf(
                "groq" to SyncProviderEntry("gsk-1", "llama-3.3-70b-versatile", "https://api.groq.com/openai/v1"),
                "deepseek" to SyncProviderEntry("dsk-1", "deepseek-chat", "https://api.deepseek.com")
            ),
            autoFailover = true
        )
        val okMsg = repo.executeWithStreaming(prompt = "Tes RPM burst", history = emptyList(), config = cfg)
        assertEquals(2, groqCalls)
        assertEquals("Pulih tanpa pindah provider", okMsg.content)
        assertEquals(null, okMsg.failedOverFrom)

        // HTTP 400 error mentioning "generateContent" and "model" must NOT falsely trigger failover
        AgentRepository.clearProviderCooldowns()
        var fallbackCalled = false
        val badReqClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val url = req.url.toString()
                if (url.contains("generativelanguage")) {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(400)
                        .message("Bad Request")
                        .body("""{"error":{"message":"Invalid generateContent temperature parameter for model"}}""".toResponseBody("application/json".toMediaType()))
                        .build()
                } else {
                    fallbackCalled = true
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("""{"choices":[{"message":{"content":"Should not run"}}]}""".toResponseBody("application/json".toMediaType()))
                        .build()
                }
            })
            .build()

        val repo2 = AgentRepository(ioDispatcher = testDispatcher, customClient = badReqClient, transientRetryDelayMs = 1L)
        val cfg2 = StoredLontarConfig(
            defaultProvider = "gemini",
            providers = mapOf(
                "gemini" to SyncProviderEntry("AIza-1", "gemini-3.5-flash-lite", "https://generativelanguage.googleapis.com"),
                "deepseek" to SyncProviderEntry("dsk-1", "deepseek-chat", "https://api.deepseek.com")
            ),
            autoFailover = true
        )
        val errMsg = repo2.executeWithStreaming(prompt = "Tes 400", history = emptyList(), config = cfg2)
        assertFalse("HTTP 400 validation error containing 'generate'/'model' must NOT fail over", fallbackCalled)
        assertTrue(errMsg.isUiNotice)
        assertTrue(errMsg.content.contains("400"))
    }

    @Test
    fun reasoningEffortMappingAndLegacyDefaultsWorkSafely() {
        val legacyCfg = StoredLontarConfig(reasoningEffort = null)
        assertEquals("high", legacyCfg.effectiveReasoningEffort())

        val gpt5 = com.google.gson.JsonObject()
        AgentRepository.applyOpenAiReasoningEffort(gpt5, "openai", "gpt-5-mini", "xhigh")
        assertEquals("xhigh", gpt5.get("reasoning_effort").asString)
        AgentRepository.applyOpenAiTemperature(gpt5, "openai", "gpt-5-mini", 0.2)
        assertFalse(gpt5.has("temperature"))

        val o3 = com.google.gson.JsonObject()
        AgentRepository.applyOpenAiReasoningEffort(o3, "openai", "o3-mini", "xhigh")
        assertEquals("high", o3.get("reasoning_effort").asString)

        val groqOss = com.google.gson.JsonObject()
        AgentRepository.applyOpenAiReasoningEffort(groqOss, "groq", "openai/gpt-oss-120b", "xhigh")
        assertEquals("high", groqOss.get("reasoning_effort").asString)

        val llama = com.google.gson.JsonObject()
        AgentRepository.applyOpenAiReasoningEffort(llama, "groq", "llama-3.3-70b-versatile", "high")
        assertFalse(llama.has("reasoning_effort"))

        val gem = com.google.gson.JsonObject()
        AgentRepository.applyGeminiReasoningEffort(gem, "gemini-2.5-pro", "xhigh")
        assertEquals(16384, gem.getAsJsonObject("generationConfig").getAsJsonObject("thinkingConfig").get("thinkingBudget").asInt)

        val claude = com.google.gson.JsonObject().apply { addProperty("max_tokens", 8192) }
        AgentRepository.applyAnthropicReasoningEffort(claude, "claude-haiku-4-5", "xhigh")
        assertEquals(16384, claude.getAsJsonObject("thinking").get("budget_tokens").asInt)
        assertEquals(24576, claude.get("max_tokens").asInt)
        AgentRepository.applyAnthropicTemperature(claude, 0.3)
        assertFalse(claude.has("temperature"))
    }
}
