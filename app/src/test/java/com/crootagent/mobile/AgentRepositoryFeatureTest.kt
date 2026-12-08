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

        val repo = AgentRepository(ioDispatcher = testDispatcher, customClient = client)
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
        assertEquals("groq", result.failedOverFrom)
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
}
