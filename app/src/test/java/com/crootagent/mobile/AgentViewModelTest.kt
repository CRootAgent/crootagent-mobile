package com.crootagent.mobile

import androidx.arch.core.executor.testing.InstantTaskExecutorRule
import com.crootagent.mobile.data.model.ChatMessage
import com.crootagent.mobile.data.model.StoredLontarConfig
import com.crootagent.mobile.data.repository.AgentRepository
import com.crootagent.mobile.data.storage.ConfigStorage
import com.crootagent.mobile.ui.viewmodel.AgentViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AgentViewModelTest {

    @get:Rule
    val instantTaskExecutorRule = InstantTaskExecutorRule()

    private val testDispatcher = StandardTestDispatcher()
    private lateinit var storage: FakeConfigStorage
    private lateinit var repository: AgentRepository
    private lateinit var viewModel: AgentViewModel

    private class FakeConfigStorage : ConfigStorage {
        var value: StoredLontarConfig? = null
        var legacyWiped = false
        override fun load(): StoredLontarConfig? = value
        override fun save(config: StoredLontarConfig) {
            value = config
        }
        override fun clear() {
            value = null
        }
        override fun wipeLegacyPlaintextPrefs() {
            legacyWiped = true
        }
    }

    companion object {
        private const val GOLDEN_CLI_VECTOR =
            "lontar1.AAECAwQFBgcICQoLDA0ODw.EBESExQVFhcYGRob.jku98diZ9a6DNLCX2j4OzvKK-Yz3OW95nH4hUDIJGtCJ_ztYoKKvPGh3vaaOcEFejG20z5jA43EIgg_NxBCSqbO-6CUnS5nF-9g769oVHeIInlJMLhvJT1bHBTF18g6GimlSjM1WvAI-L6iw3r5OGL8wKomU1mvAfwf36CUQYaLzY6RZp4eDL-IsXpqKGJcWhC2OrwqByMbQSy-JLg-C-S9IKrseBymaNzTKZXdxbRsl1eT-tDR3J4wJ6J7nN00bATemm6VPJGHw6e8ytI7do7HRdMLd8jrcqlvCR7BFjRTPxH4VAYPJWDcYEAGcxe3xh7I2vjmgKUEtQ2-3orNaSy6Y599hJdgZzEwWmq6FlNnKTd6BpwM8338p_KtZmrL50tQbtSEnyx5BE9SyI9LeRHw46xG2HT9jpNvtWLjzLV_lisQeDe1cJCDQuUCzEvYKkC3JUxpdQDKyLelupPi_Seh8fY1y9G4"
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        storage = FakeConfigStorage()
        repository = AgentRepository(ioDispatcher = testDispatcher)
        viewModel = AgentViewModel(repository, storage)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun startupWipesLegacyPlaintextAndLocksChatUntilImport() {
        assertTrue(storage.legacyWiped)
        assertFalse(viewModel.isConfigured.value ?: true)

        viewModel.sendMessage("Cek status")
        // Unconfigured prompt must NOT execute simulated ReAct responses
        val last = viewModel.messages.value?.lastOrNull()
        assertTrue(last?.content?.contains("Impor Paket Lontar") == true)
    }

    @Test
    fun importBundleUnlocksChatUpdatesActiveModelAndClearRelocks() = runTest(testDispatcher) {
        val summary = viewModel.importBundle(GOLDEN_CLI_VECTOR, "lontar2026", replaceAll = false)
        assertTrue(summary.isSuccess)
        assertTrue(viewModel.isConfigured.value == true)
        assertEquals("groq", viewModel.provider.value)
        assertEquals("llama-3.3-70b-versatile", viewModel.activeModel.value)

        viewModel.clearCredentials()
        assertFalse(viewModel.isConfigured.value ?: true)
        assertEquals(null, storage.load())

        advanceUntilIdle()
    }

    @Test
    fun sanitizeHistoryRemovesUiNoticesAndLeadingAssistantTurns() {
        val raw = listOf(
            ChatMessage(role = "assistant", content = "Lontar Mobile siap (groq: llama).", isUiNotice = true),
            ChatMessage(role = "assistant", content = "Sambutan asisten tanpa user"),
            ChatMessage(role = "user", content = "Hai"),
            ChatMessage(role = "assistant", content = "API Error (502): Bad Gateway", isUiNotice = true),
            ChatMessage(role = "assistant", content = "Halo kembali!"),
            ChatMessage(role = "user", content = "Pertanyaan kedua")
        )

        val cleaned = AgentRepository.sanitizeConversationHistory(raw)
        assertEquals(listOf("user", "assistant", "user"), cleaned.map { it.role })
        assertFalse(cleaned.any { it.isUiNotice })
        assertEquals("Hai", cleaned.first().content)
    }

    @Test
    fun streamingMultipleTurnsNeverOverwritesPreviousMessages() = runTest(testDispatcher) {
        val mockResponses = ArrayDeque(listOf("Jawaban pertama", "Jawaban kedua"))
        val fakeClient = okhttp3.OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val text = mockResponses.removeFirst()
                val sse = "data: {\"choices\":[{\"delta\":{\"content\":\"$text\"}}]}\n\ndata: [DONE]\n\n"
                okhttp3.Response.Builder()
                    .request(req)
                    .protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(sse.toResponseBody("text/event-stream".toMediaType()))
                    .build()
            }
            .build()

        val vm = AgentViewModel(AgentRepository(testDispatcher, fakeClient), storage)
        vm.importBundle(GOLDEN_CLI_VECTOR, "lontar2026", replaceAll = false)

        vm.sendMessage("Prompt ke 1")
        advanceUntilIdle()
        vm.sendMessage("Prompt ke 2")
        advanceUntilIdle()

        val finalMsgs = vm.messages.value.orEmpty().filterNot { it.isUiNotice }
        assertEquals(4, finalMsgs.size)
        assertEquals("Prompt ke 1", finalMsgs[0].content)
        assertEquals("Jawaban pertama", finalMsgs[1].content)
        assertEquals("Prompt ke 2", finalMsgs[2].content)
        assertEquals("Jawaban kedua", finalMsgs[3].content)
        assertFalse(finalMsgs.any { it.isStreaming })
    }

    @Test
    fun cleanNewSessionsAndSmartPromptRenameWorkAsExpected() = runTest(testDispatcher) {
        val fakeClient = okhttp3.OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val sse = "data: {\"choices\":[{\"delta\":{\"content\":\"Oke\"}}]}\n\ndata: [DONE]\n\n"
                okhttp3.Response.Builder()
                    .request(req)
                    .protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(sse.toResponseBody("text/event-stream".toMediaType()))
                    .build()
            }
            .build()

        val vm = AgentViewModel(AgentRepository(testDispatcher, fakeClient), storage)
        vm.importBundle(GOLDEN_CLI_VECTOR, "lontar2026", replaceAll = false)
        // Import and new session must not auto-inject notice bubbles (#6)
        assertTrue(vm.messages.value.orEmpty().isEmpty())

        vm.sendMessage("Tolong buatkan fungsi autentikasi JWT dengan Spring Boot")
        advanceUntilIdle()
        val autoTitle = vm.sessions.value?.firstOrNull()?.title.orEmpty()
        assertTrue(autoTitle.startsWith("Fungsi autentikasi JWT"))

        val sid = vm.activeSessionId.value.orEmpty()
        vm.renameSession(sid, "Auth API Production")
        assertEquals("Auth API Production", vm.sessions.value?.firstOrNull()?.title)
    }

    @Test
    fun failoverAutomaticallySwitchesActiveModelCompactWorksOnTwoMessagesAndPinSortsTop() = runTest(testDispatcher) {
        val fakeClient = okhttp3.OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val url = req.url.toString()
                if (url.contains("groq.com")) {
                    okhttp3.Response.Builder()
                        .request(req)
                        .protocol(okhttp3.Protocol.HTTP_1_1)
                        .code(429)
                        .message("Rate Limit")
                        .body("{\"error\":{\"message\":\"Limit reached\"}}".toResponseBody("application/json".toMediaType()))
                        .build()
                } else if (url.contains("generativelanguage")) {
                    val sse = "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"Sukses pindah provider\"}]}}],\"usageMetadata\":{\"promptTokenCount\":21,\"candidatesTokenCount\":9,\"totalTokenCount\":30}}\n\n"
                    okhttp3.Response.Builder()
                        .request(req)
                        .protocol(okhttp3.Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(sse.toResponseBody("text/event-stream".toMediaType()))
                        .build()
                } else {
                    val sse = "data: {\"choices\":[{\"delta\":{\"content\":\"Sukses pindah provider\"}}],\"usage\":{\"prompt_tokens\":21,\"completion_tokens\":9,\"total_tokens\":30}}\n\ndata: [DONE]\n\n"
                    okhttp3.Response.Builder()
                        .request(req)
                        .protocol(okhttp3.Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(sse.toResponseBody("text/event-stream".toMediaType()))
                        .build()
                }
            }
            .build()

        val vm = AgentViewModel(AgentRepository(testDispatcher, fakeClient), storage)
        vm.importBundle(GOLDEN_CLI_VECTOR, "lontar2026", replaceAll = false)
        vm.updateProviderEndpoint(
            "gemini",
            "https://generativelanguage.googleapis.com",
            "AIza-backup-key",
            "gemini-3.5-flash-lite"
        )
        assertEquals("groq", vm.provider.value)

        // Send on groq -> hits 429 -> fails over to gemini -> active provider & model auto-switch!
        vm.sendMessage("Cek failover otomatis")
        advanceUntilIdle()
        assertEquals("gemini", vm.provider.value)
        assertEquals("gemini-3.5-flash-lite", vm.activeModel.value)
        assertEquals("gemini", storage.load()?.defaultProvider)
        assertEquals(30, vm.sessionTokenTotals.value?.totalTokens)

        // Ringkas should work cleanly even when only 2 messages exist
        vm.compactCurrentSession()
        advanceUntilIdle()
        assertEquals(1, vm.messages.value?.size)
        assertTrue(vm.messages.value?.first()?.content?.contains("Konteks Ringkas") == true)

        // Pin session moves newly pinned older session above newer session
        val firstSessionId = vm.activeSessionId.value.orEmpty()
        vm.createNewSession()
        assertEquals(2, vm.sessions.value?.size)
        assertEquals(firstSessionId, vm.sessions.value?.get(1)?.id)

        vm.togglePinSession(firstSessionId)
        assertEquals(firstSessionId, vm.sessions.value?.first()?.id)
        assertTrue(vm.sessions.value?.first()?.isPinned == true)
    }

    @Test
    fun customProviderEditPreservesKeyAndEditDeleteDraftWork() = runTest(testDispatcher) {
        val fakeClient = okhttp3.OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val sse = "data: {\"choices\":[{\"delta\":{\"content\":\"Balasan ok\"}}]}\n\ndata: [DONE]\n\n"
                okhttp3.Response.Builder()
                    .request(req)
                    .protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(sse.toResponseBody("text/event-stream".toMediaType()))
                    .build()
            }
            .build()

        val vm = AgentViewModel(AgentRepository(testDispatcher, fakeClient), storage)
        vm.upsertCustomProvider("myapi", "https://api.example.com/v1", "secret-123", "model-a")
        // Editing URL/model without re-entering API key must preserve existing key
        vm.upsertCustomProvider("myapi", "https://api.example.com/v2", null, "model-b")
        val savedCustom = storage.load()?.customProviders?.get("myapi")
        assertEquals("secret-123", savedCustom?.apiKey)
        assertEquals("https://api.example.com/v2", savedCustom?.baseUrl)
        assertEquals("model-b", savedCustom?.model)

        // Per-session draft isolation
        val s1 = vm.activeSessionId.value.orEmpty()
        vm.updateSessionDraft(s1, "Draft Sesi 1")
        vm.createNewSession()
        assertEquals("", vm.currentSessionDraft())
        vm.switchSession(s1)
        assertEquals("Draft Sesi 1", vm.currentSessionDraft())

        // Send -> Delete -> Edit flow
        vm.sendMessage("Pertanyaan awal")
        advanceUntilIdle()
        assertEquals(2, vm.messages.value?.size)
        val userMsgId = vm.messages.value!!.first().id
        val assistantMsgId = vm.messages.value!!.last().id

        vm.deleteMessage(assistantMsgId)
        assertEquals(1, vm.messages.value?.size)

        val restored = vm.prepareEditUserMessage(userMsgId)
        assertEquals("Pertanyaan awal", restored)
        assertEquals(0, vm.messages.value?.size)
    }

    @Test
    fun promptQueueSupportsEnqueueEditRemoveAndClear() = runTest(testDispatcher) {
        val vm = AgentViewModel(AgentRepository(testDispatcher), storage)
        vm.enqueuePrompt("Prompt antrean 1")
        vm.enqueuePrompt("Prompt antrean 2")
        assertEquals(2, vm.promptQueue.value?.size)

        val firstId = vm.promptQueue.value!![0].id
        val secondId = vm.promptQueue.value!![1].id

        val popped = vm.popQueuedForEdit(firstId)
        assertEquals("Prompt antrean 1", popped)
        assertEquals(1, vm.promptQueue.value?.size)
        assertEquals(secondId, vm.promptQueue.value!![0].id)

        vm.removeQueuedPrompt(secondId)
        assertTrue(vm.promptQueue.value.orEmpty().isEmpty())

        vm.enqueuePrompt("Prompt antrean 3")
        vm.clearPromptQueue()
        assertTrue(vm.promptQueue.value.orEmpty().isEmpty())
    }
}
