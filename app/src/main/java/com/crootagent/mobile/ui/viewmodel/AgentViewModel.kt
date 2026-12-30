package com.crootagent.mobile.ui.viewmodel

import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.crootagent.mobile.data.attachments.AttachmentExtractor
import com.crootagent.mobile.data.crypto.SyncBundleCodec
import com.crootagent.mobile.data.i18n.LontarI18n
import com.crootagent.mobile.data.model.ChatAttachment
import com.crootagent.mobile.data.model.ChatMessage
import com.crootagent.mobile.data.model.ChatSession
import com.crootagent.mobile.data.model.StoredLontarConfig
import com.crootagent.mobile.data.model.TokenUsageSummary
import com.crootagent.mobile.data.repository.AgentRepository
import com.crootagent.mobile.data.storage.ConfigStorage
import com.crootagent.mobile.data.storage.SessionBackupCodec
import com.crootagent.mobile.data.storage.SessionStateSnapshot
import com.crootagent.mobile.data.storage.SessionStorage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicReference

data class QueuedPrompt(
    val id: String = java.util.UUID.randomUUID().toString(),
    val prompt: String,
    val attachments: List<ChatAttachment> = emptyList()
)

class AgentViewModel(
    private val repository: AgentRepository,
    private val storage: ConfigStorage,
    private val sessionStorage: SessionStorage? = null,
    private val asyncInit: Boolean = false
) : ViewModel() {

    private val _messages = MutableLiveData<List<ChatMessage>>()
    val messages: LiveData<List<ChatMessage>> = _messages

    private val _sessions = MutableLiveData<List<ChatSession>>(emptyList())
    val sessions: LiveData<List<ChatSession>> = _sessions

    private val _activeSessionId = MutableLiveData("")
    val activeSessionId: LiveData<String> = _activeSessionId

    private val _isLoading = MutableLiveData(false)
    val isLoading: LiveData<Boolean> = _isLoading

    private val _statusText = MutableLiveData("")
    val statusText: LiveData<String> = _statusText

    private val _attachments = MutableLiveData<List<ChatAttachment>>(emptyList())
    val attachments: LiveData<List<ChatAttachment>> = _attachments

    private val _promptQueue = MutableLiveData<List<QueuedPrompt>>(emptyList())
    val promptQueue: LiveData<List<QueuedPrompt>> = _promptQueue

    @Volatile
    private var suppressAutoDequeue: Boolean = false

    private val _storedConfig = MutableLiveData<StoredLontarConfig?>()
    val storedConfig: LiveData<StoredLontarConfig?> = _storedConfig

    private val _isConfigured = MutableLiveData(false)
    val isConfigured: LiveData<Boolean> = _isConfigured

    private val _isInitialized = MutableLiveData(!asyncInit)
    val isInitialized: LiveData<Boolean> = _isInitialized

    private val _activeModel = MutableLiveData("Terkunci")
    val activeModel: LiveData<String> = _activeModel

    private val _provider = MutableLiveData("")
    val provider: LiveData<String> = _provider

    private val _activeEndpoint = MutableLiveData("")
    val activeEndpoint: LiveData<String> = _activeEndpoint

    private val _sessionTokenTotals = MutableLiveData(TokenUsageSummary())
    val sessionTokenTotals: LiveData<TokenUsageSummary> = _sessionTokenTotals

    private val _noticeEvent = MutableLiveData<Pair<String, Boolean>?>()
    val noticeEvent: LiveData<Pair<String, Boolean>?> = _noticeEvent

    private val _mode = MutableLiveData("build")
    val mode: LiveData<String> = _mode

    private val _language = MutableLiveData(LontarI18n.resolveSystemLanguage(null))
    val language: LiveData<String> = _language

    @Volatile
    private var lastSystemLanguage: String = LontarI18n.resolveSystemLanguage(null)

    private var activeGenerationJob: Job? = null
    private var timerJob: Job? = null

    init {
        if (asyncInit) {
            viewModelScope.launch(Dispatchers.IO) {
                storage.wipeLegacyPlaintextPrefs()
                val loadedConfig = storage.load()
                val loadedSessions = sessionStorage?.loadSessions()
                withContext(Dispatchers.Main) {
                    applySessionSnapshot(loadedSessions, loadedConfig)
                    applyLoadedConfig(loadedConfig)
                    _isInitialized.value = true
                }
            }
        } else {
            storage.wipeLegacyPlaintextPrefs()
            val loadedConfig = storage.load()
            restoreOrInitSessions(loadedConfig)
            applyLoadedConfig(loadedConfig)
        }
    }

    private fun restoreOrInitSessions(config: StoredLontarConfig?) {
        applySessionSnapshot(sessionStorage?.loadSessions(), config)
    }

    private fun applySessionSnapshot(snap: SessionStateSnapshot?, config: StoredLontarConfig?) {
        if (snap != null && snap.sessions.isNotEmpty()) {
            val ordered = sortSessionsWithPins(snap.sessions)
            val active = ordered.find { it.id == snap.activeSessionId } ?: ordered.first()
            _sessions.value = ordered
            _activeSessionId.value = active.id
            _messages.value = active.messages
            updateTokenSummary(active.messages)
        } else {
            val initial = ChatSession(
                title = "Sesi 1",
                providerId = config?.defaultProvider.orEmpty(),
                messages = emptyList()
            )
            _sessions.value = listOf(initial)
            _activeSessionId.value = initial.id
            _messages.value = emptyList()
            updateTokenSummary(emptyList())
        }
    }

    private fun updateTokenSummary(messages: List<ChatMessage>) {
        var promptSum = 0
        var completionSum = 0
        var totalSum = 0
        messages.forEach { m ->
            if (m.totalTokens > 0 || m.promptTokens > 0 || m.completionTokens > 0) {
                promptSum += m.promptTokens
                completionSum += m.completionTokens
                totalSum += if (m.totalTokens > 0) m.totalTokens else (m.promptTokens + m.completionTokens)
            }
        }
        _sessionTokenTotals.value = TokenUsageSummary(promptSum, completionSum, totalSum)
    }

    fun consumeNoticeEvent() {
        _noticeEvent.value = null
    }

    private fun updateSessionMessages(
        targetSessionId: String,
        nextMessages: List<ChatMessage>,
        firstPromptTitle: String? = null,
        usedProviderOverride: String? = null,
        persistToDisk: Boolean = true
    ) {
        val cfgProv = usedProviderOverride?.takeIf { it.isNotBlank() }
            ?: _storedConfig.value?.defaultProvider.orEmpty()
        val updated = _sessions.value.orEmpty().map { sess ->
            if (sess.id != targetSessionId) {
                sess
            } else {
                val shouldAutoTitle = sess.title.startsWith("Sesi ") &&
                    sess.messages.none { it.role.equals("user", ignoreCase = true) } &&
                    !firstPromptTitle.isNullOrBlank()
                sess.copy(
                    title = if (shouldAutoTitle) summarizePromptTitle(firstPromptTitle!!) else sess.title,
                    providerId = cfgProv.ifBlank { sess.providerId },
                    updatedAt = System.currentTimeMillis(),
                    messages = nextMessages
                )
            }
        }
        _sessions.value = updated
        if (_activeSessionId.value.orEmpty() == targetSessionId) {
            _messages.value = nextMessages
            updateTokenSummary(nextMessages)
        }
        if (persistToDisk) {
            sessionStorage?.saveSessions(
                SessionStateSnapshot(
                    activeSessionId = _activeSessionId.value.orEmpty(),
                    sessions = updated
                )
            )
        }
    }

    private fun setAndPersistMessages(list: List<ChatMessage>, firstPromptTitle: String? = null) {
        val currentId = _activeSessionId.value.orEmpty()
        updateSessionMessages(currentId, list, firstPromptTitle, persistToDisk = true)
    }

    private fun applyLoadedConfig(config: StoredLontarConfig?) {
        val effectiveConfig = config?.let {
            if (it.language != lastSystemLanguage) it.copy(language = lastSystemLanguage) else it
        }
        val ready = effectiveConfig != null && effectiveConfig.hasAnyConfiguredProvider()
        _storedConfig.value = effectiveConfig
        _isConfigured.value = ready
        _mode.value = effectiveConfig?.mode?.ifBlank { "build" } ?: "build"
        _language.value = lastSystemLanguage

        val curMsgs = _messages.value.orEmpty()
        if (ready && effectiveConfig != null) {
            _provider.value = effectiveConfig.defaultProvider
            _activeModel.value = effectiveConfig.activeModelId()
            _activeEndpoint.value = effectiveConfig.activeEndpointUrl()
            // Remove legacy locked/auto-notice placeholders so new sessions keep clean empty state (#6)
            val cleaned = curMsgs.filterNot {
                it.model == "lontar-locked" || it.model == "sync-ok" ||
                    (it.isUiNotice && it.content.startsWith("Lontar Mobile siap"))
            }
            if (cleaned.size != curMsgs.size) {
                setAndPersistMessages(cleaned)
            }
        } else {
            _provider.value = ""
            _activeModel.value = "Belum Impor"
            _activeEndpoint.value = ""
        }
    }

    fun syncSystemLanguage(langCode: String) {
        val norm = LontarI18n.normalizeCode(langCode)
        lastSystemLanguage = norm
        _language.value = norm
        val current = _storedConfig.value ?: return
        if (current.language != norm) {
            val updated = current.copy(language = norm)
            storage.save(updated)
            _storedConfig.value = updated
        }
    }

    fun importBundle(bundleText: String, pin: String, replaceAll: Boolean): Result<StoredLontarConfig> {
        return try {
            val payload = SyncBundleCodec.decrypt(bundleText, pin)
            val merged = SyncBundleCodec.toStoredConfig(_storedConfig.value, payload, replaceAll)
                .copy(language = lastSystemLanguage)
            if (!merged.hasAnyConfiguredProvider()) {
                throw IllegalArgumentException("Paket impor tidak memiliki API key maupun endpoint aktif.")
            }
            storage.save(merged)
            applyLoadedConfig(merged)
            Result.success(merged)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun importBundleAsync(
        bundleText: String,
        pin: String,
        replaceAll: Boolean,
        onResult: (Result<StoredLontarConfig>) -> Unit
    ) {
        val prevCfg = _storedConfig.value
        val langSnapshot = lastSystemLanguage
        viewModelScope.launch {
            val result = withContext(Dispatchers.Default) {
                try {
                    val payload = SyncBundleCodec.decrypt(bundleText, pin)
                    val merged = SyncBundleCodec.toStoredConfig(prevCfg, payload, replaceAll)
                        .copy(language = langSnapshot)
                    if (!merged.hasAnyConfiguredProvider()) {
                        throw IllegalArgumentException("Paket impor tidak memiliki API key maupun endpoint aktif.")
                    }
                    storage.save(merged)
                    Result.success(merged)
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
            result.onSuccess { applyLoadedConfig(it) }
            onResult(result)
        }
    }

    fun selectProviderModel(providerId: String, modelId: String) {
        val current = _storedConfig.value ?: return
        val updated = SyncBundleCodec.selectProviderModel(current, providerId, modelId)
        storage.save(updated)
        applyLoadedConfig(updated)
    }

    fun updateProviderEndpoint(providerId: String, baseUrl: String?, apiKey: String? = null, model: String? = null) {
        val base = _storedConfig.value ?: StoredLontarConfig(language = lastSystemLanguage)
        val updated = SyncBundleCodec.updateProviderEndpoint(base, providerId, baseUrl, apiKey, model)
        storage.save(updated)
        applyLoadedConfig(updated)
    }

    fun upsertCustomProvider(providerId: String, baseUrl: String, apiKey: String?, model: String) {
        val base = _storedConfig.value ?: StoredLontarConfig(language = lastSystemLanguage)
        val updated = SyncBundleCodec.upsertCustomProvider(base, providerId, baseUrl, apiKey, model)
        storage.save(updated)
        applyLoadedConfig(updated)
    }

    fun removeCustomProvider(providerId: String) {
        val base = _storedConfig.value ?: return
        val updated = SyncBundleCodec.removeCustomProvider(base, providerId)
        storage.save(updated)
        applyLoadedConfig(updated)
    }

    fun selectMode(nextMode: String) {
        val clean = nextMode.lowercase().takeIf { it in setOf("build", "plan", "study") } ?: "build"
        _mode.value = clean
        val current = _storedConfig.value ?: return
        val updated = current.copy(mode = clean)
        storage.save(updated)
        _storedConfig.value = updated
    }

    fun selectLanguage(langCode: String) {
        val norm = LontarI18n.normalizeCode(langCode)
        _language.value = norm
        val current = _storedConfig.value ?: return
        val updated = current.copy(language = norm)
        storage.save(updated)
        _storedConfig.value = updated
    }

    fun setAutoFailover(enabled: Boolean) {
        val current = _storedConfig.value ?: return
        val updated = current.copy(autoFailover = enabled)
        storage.save(updated)
        _storedConfig.value = updated
    }

    fun setOrchestratorEnabled(enabled: Boolean) {
        val current = _storedConfig.value ?: return
        val updated = current.copy(orchestratorEnabled = enabled)
        storage.save(updated)
        _storedConfig.value = updated
    }

    fun refreshModels(providerId: String, onComplete: (Result<List<String>>) -> Unit) {
        val config = _storedConfig.value
        if (config == null || !config.hasAnyConfiguredProvider()) {
            onComplete(Result.failure(IllegalStateException("Belum ada paket kunci diimpor.")))
            return
        }
        viewModelScope.launch {
            val res = runCatching {
                val models = repository.fetchModels(config, providerId)
                val canon = SyncBundleCodec.canonicalProviderName(providerId)
                val mergedMap = config.syncedModels.toMutableMap()
                mergedMap[canon] = (mergedMap[canon].orEmpty() + models).distinct()
                val updated = config.copy(syncedModels = mergedMap)
                storage.save(updated)
                _storedConfig.value = updated
                models
            }
            onComplete(res)
        }
    }

    fun clearCredentials() {
        activeGenerationJob?.cancel()
        timerJob?.cancel()
        storage.clear()
        applyLoadedConfig(null)
    }

    fun clearAllLocalData() {
        activeGenerationJob?.cancel()
        timerJob?.cancel()
        storage.clear()
        sessionStorage?.clearSessions()
        val fresh = ChatSession(title = "Sesi 1")
        _sessions.value = listOf(fresh)
        _activeSessionId.value = fresh.id
        _messages.value = emptyList()
        _attachments.value = emptyList()
        updateTokenSummary(emptyList())
        applyLoadedConfig(null)
    }

    fun addAttachments(items: List<ChatAttachment>) {
        if (items.isEmpty()) return
        _attachments.value = _attachments.value.orEmpty() + items
    }

    fun removeAttachment(id: String) {
        _attachments.value = _attachments.value.orEmpty().filterNot { it.id == id }
    }

    fun shouldConfirmAttachments(promptText: String): Boolean {
        return AttachmentExtractor.shouldConfirmLargeAttachments(_attachments.value.orEmpty(), promptText)
    }

    fun estimateAttachmentStats(promptText: String): Pair<Int, Int> {
        val chars = AttachmentExtractor.computeTotalChars(_attachments.value.orEmpty(), promptText)
        return chars to AttachmentExtractor.estimateTokensFromChars(chars)
    }

    fun stopGeneration() {
        suppressAutoDequeue = true
        activeGenerationJob?.cancel()
        timerJob?.cancel()
    }

    fun enqueuePrompt(prompt: String, explicitAttachments: List<ChatAttachment>? = null) {
        val trimmed = prompt.trim()
        val atts = explicitAttachments ?: _attachments.value.orEmpty()
        if (trimmed.isEmpty() && atts.isEmpty()) return
        suppressAutoDequeue = false
        val effective = trimmed.ifEmpty { "Analisis seluruh berkas lampiran ini." }
        val next = _promptQueue.value.orEmpty() + QueuedPrompt(prompt = effective, attachments = atts)
        _promptQueue.value = next
        if (explicitAttachments == null) {
            _attachments.value = emptyList()
        }
        _noticeEvent.value = "Masuk antrean (#${next.size}). Ketuk Edit untuk mengubah." to false
    }

    fun popQueuedForEdit(queueId: String): String? {
        val current = _promptQueue.value.orEmpty()
        val target = current.find { it.id == queueId } ?: return null
        _promptQueue.value = current.filterNot { it.id == queueId }
        if (target.attachments.isNotEmpty()) {
            _attachments.value = _attachments.value.orEmpty() + target.attachments
        }
        _noticeEvent.value = "Prompt antrean dimuat ke kotak input untuk diedit." to false
        return target.prompt
    }

    fun removeQueuedPrompt(queueId: String) {
        _promptQueue.value = _promptQueue.value.orEmpty().filterNot { it.id == queueId }
    }

    fun clearPromptQueue() {
        _promptQueue.value = emptyList()
        _noticeEvent.value = "Antrean prompt dibersihkan." to false
    }

    fun sendMessage(
        prompt: String,
        overrideHistory: List<ChatMessage>? = null,
        queuedAttachments: List<ChatAttachment>? = null
    ) {
        if (_isLoading.value == true) {
            enqueuePrompt(prompt, queuedAttachments)
            return
        }
        suppressAutoDequeue = false
        val trimmed = prompt.trim()
        val currentAttachments = queuedAttachments ?: _attachments.value.orEmpty()
        if (trimmed.isEmpty() && currentAttachments.isEmpty()) return

        if (trimmed == "/compact" && currentAttachments.isEmpty()) {
            compactCurrentSession()
            return
        }

        val effectivePrompt = trimmed.ifEmpty { "Analisis seluruh berkas lampiran ini." }
        val config = _storedConfig.value
        if (config == null || !config.hasAnyConfiguredProvider()) {
            val currentList = _messages.value.orEmpty().toMutableList()
            currentList.add(
                ChatMessage(
                    role = "assistant",
                    content = "Chat masih terkunci. Ketuk tombol Impor Paket Lontar terlebih dahulu untuk membuka API dari CLI atau Web.",
                    model = "lontar-locked",
                    isUiNotice = true
                )
            )
            setAndPersistMessages(currentList)
            return
        }

        val attachmentNames = currentAttachments.map { it.name }
        val attachmentContext = buildPersistedAttachmentContext(currentAttachments)
        val userDisplay = if (attachmentNames.isEmpty()) {
            effectivePrompt
        } else {
            "$effectivePrompt\n\n[Lampiran: ${attachmentNames.joinToString(", ")}]"
        }

        val turnSessionId = _activeSessionId.value.orEmpty()
        updateSessionDraft(turnSessionId, "")
        val preservedHistory = (overrideHistory ?: _messages.value.orEmpty()).filterNot { it.model == "lontar-locked" }
        val userMsg = ChatMessage(
            role = "user",
            content = userDisplay,
            attachmentNames = attachmentNames,
            attachmentContext = attachmentContext
        )
        val turnPrefix = preservedHistory + userMsg

        val streamPlaceholderId = java.util.UUID.randomUUID().toString()
        val currentProviderRef = AtomicReference(config.defaultProvider)
        val currentModelRef = AtomicReference(config.activeModelId())
        val lastPartialContentRef = AtomicReference("")
        val lastPartialThinkingRef = AtomicReference("")

        val placeholderTemplate = ChatMessage(
            id = streamPlaceholderId,
            role = "assistant",
            content = "",
            model = "${currentModelRef.get()} [${currentProviderRef.get()}]",
            isStreaming = true
        )
        updateSessionMessages(turnSessionId, turnPrefix + placeholderTemplate, effectivePrompt)
        if (queuedAttachments == null) {
            _attachments.value = emptyList()
        }
        _isLoading.value = true

        val startedMs = System.currentTimeMillis()
        timerJob?.cancel()
        timerJob = viewModelScope.launch {
            while (isActive) {
                val secs = (System.currentTimeMillis() - startedMs) / 1000.0
                _statusText.postValue(
                    "${LontarI18n.tr(config.language, "connecting")} ${currentProviderRef.get()} (${currentModelRef.get()}) · ${String.format("%.1fs", secs)}"
                )
                delay(500L)
            }
        }

        activeGenerationJob?.cancel()
        activeGenerationJob = viewModelScope.launch {
            try {
                val response = repository.executeWithStreaming(
                    prompt = effectivePrompt,
                    history = preservedHistory,
                    attachments = currentAttachments,
                    config = config,
                    onStatus = { pid, mid, fromPrev ->
                        currentProviderRef.set(pid)
                        currentModelRef.set(mid)
                        val secs = (System.currentTimeMillis() - startedMs) / 1000.0
                        val prefix = if (fromPrev != null) {
                            "Failover: $fromPrev -> $pid ($mid)"
                        } else {
                            "${LontarI18n.tr(config.language, "connecting")} $pid ($mid)"
                        }
                        _statusText.postValue("$prefix · ${String.format("%.1fs", secs)}")
                    },
                    onDelta = { partialText, partialThink ->
                        lastPartialContentRef.set(partialText)
                        lastPartialThinkingRef.set(partialThink)
                        if (_activeSessionId.value.orEmpty() == turnSessionId) {
                            _messages.postValue(
                                turnPrefix + placeholderTemplate.copy(
                                    content = partialText,
                                    thinking = partialThink,
                                    model = "${currentModelRef.get()} [${currentProviderRef.get()}]",
                                    isStreaming = true
                                )
                            )
                        }
                    }
                )

                val elapsedMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L)
                val finalMsg = response.copy(
                    id = streamPlaceholderId,
                    durationMs = elapsedMs,
                    isStreaming = false
                )
                if (
                    finalMsg.failedOverFrom != null &&
                    !finalMsg.usedProviderId.isNullOrBlank() &&
                    !finalMsg.usedModelId.isNullOrBlank()
                ) {
                    val latestCfg = _storedConfig.value ?: config
                    val switched = SyncBundleCodec.selectProviderModel(
                        latestCfg,
                        finalMsg.usedProviderId,
                        finalMsg.usedModelId
                    )
                    storage.save(switched)
                    applyLoadedConfig(switched)
                    _noticeEvent.value =
                        "Dialihkan otomatis ke ${finalMsg.usedModelId} (${finalMsg.usedProviderId})" to false
                }
                updateSessionMessages(
                    turnSessionId,
                    turnPrefix + finalMsg,
                    usedProviderOverride = finalMsg.usedProviderId
                )
            } catch (_: CancellationException) {
                val lastContent = lastPartialContentRef.get()
                val lastThink = lastPartialThinkingRef.get()
                val stoppedContent = lastContent.ifBlank { LontarI18n.tr(config.language, "aborted") }
                val stoppedMsg = placeholderTemplate.copy(
                    content = stoppedContent,
                    thinking = lastThink,
                    model = "${currentModelRef.get()} [${currentProviderRef.get()}] (stopped)",
                    isUiNotice = lastContent.isBlank(),
                    isStreaming = false
                )
                updateSessionMessages(turnSessionId, turnPrefix + stoppedMsg)
            } finally {
                timerJob?.cancel()
                _statusText.value = ""
                _isLoading.value = false
                if (!suppressAutoDequeue) {
                    val pending = _promptQueue.value.orEmpty()
                    if (pending.isNotEmpty()) {
                        val nextItem = pending.first()
                        _promptQueue.value = pending.drop(1)
                        sendMessage(nextItem.prompt, queuedAttachments = nextItem.attachments)
                    }
                }
            }
        }
    }

    fun compactCurrentSession() {
        if (_isLoading.value == true) return
        val config = _storedConfig.value
        if (config == null || !config.hasAnyConfiguredProvider()) {
            _noticeEvent.value = "Impor paket lontar1. terlebih dahulu." to true
            return
        }
        val currentList = _messages.value.orEmpty()
        val lang = _language.value ?: config.language
        val compactable = currentList.count { !it.isUiNotice && it.content.isNotBlank() }
        if (compactable < 2) {
            _noticeEvent.value = LontarI18n.tr(lang, "compact_need_more") to false
            return
        }

        val targetSessionId = _activeSessionId.value.orEmpty()
        _isLoading.value = true
        _statusText.value = "Meringkas sesi percakapan..."
        activeGenerationJob?.cancel()
        activeGenerationJob = viewModelScope.launch {
            try {
                val res = repository.compactMessagesDetailed(currentList, config)
                if (res.compactedCount > 0) {
                    if (!res.usedAi) {
                        _noticeEvent.value =
                            "Gagal meringkas lewat AI (offline/limit). Riwayat asli dipertahankan agar tidak hilang." to true
                        return@launch
                    }
                    updateSessionMessages(targetSessionId, res.messages)
                    _noticeEvent.value = "${res.compactedCount} pesan diringkas (AI)." to false
                } else {
                    _noticeEvent.value = LontarI18n.tr(lang, "compact_need_more") to false
                }
            } finally {
                _statusText.value = ""
                _isLoading.value = false
            }
        }
    }

    fun updateSessionDraft(sessionId: String, draft: String) {
        if (sessionId.isBlank()) return
        val all = _sessions.value.orEmpty()
        val target = all.find { it.id == sessionId } ?: return
        if (target.draftText == draft) return
        val updated = all.map { if (it.id == sessionId) it.copy(draftText = draft) else it }
        _sessions.value = updated
        sessionStorage?.saveSessions(
            SessionStateSnapshot(
                activeSessionId = _activeSessionId.value.orEmpty(),
                sessions = updated
            )
        )
    }

    fun currentSessionDraft(): String {
        val sid = _activeSessionId.value.orEmpty()
        return _sessions.value.orEmpty().find { it.id == sid }?.draftText.orEmpty()
    }

    fun deleteMessage(messageId: String) {
        if (_isLoading.value == true) return
        val filtered = _messages.value.orEmpty().filterNot { it.id == messageId }
        setAndPersistMessages(filtered)
    }

    fun prepareEditUserMessage(messageId: String): String? {
        if (_isLoading.value == true) return null
        val list = _messages.value.orEmpty()
        val idx = list.indexOfFirst { it.id == messageId }
        if (idx < 0) return null
        val cleanText = list[idx].content.substringBefore("\n\n[Lampiran:").trim()
        setAndPersistMessages(list.take(idx))
        updateSessionDraft(_activeSessionId.value.orEmpty(), cleanText)
        return cleanText
    }

    fun regenerateAssistantMessage(messageId: String) {
        if (_isLoading.value == true) return
        val list = _messages.value.orEmpty()
        val idx = list.indexOfFirst { it.id == messageId }
        if (idx < 0) return
        var userIdx = -1
        for (i in idx - 1 downTo 0) {
            if (list[i].role.equals("user", ignoreCase = true)) {
                userIdx = i
                break
            }
        }
        if (userIdx < 0) {
            _noticeEvent.value = "Tidak ditemukan pesan pengguna untuk diulang." to false
            return
        }
        val cleanPrompt = list[userIdx].content.substringBefore("\n\n[Lampiran:").trim().ifEmpty { "Lanjutkan." }
        val priorAttContext = list[userIdx].attachmentContext
        val restoredAtts = if (priorAttContext.isNotBlank()) {
            listOf(
                ChatAttachment(
                    kind = "text",
                    name = list[userIdx].attachmentNames.joinToString(", ").ifBlank { "Lampiran Sebelumnya" },
                    textContent = priorAttContext
                )
            )
        } else {
            null
        }
        sendMessage(cleanPrompt, overrideHistory = list.take(userIdx), queuedAttachments = restoredAtts)
    }

    private fun buildPersistedAttachmentContext(attachments: List<ChatAttachment>): String {
        val sections = attachments
            .filter { it.kind !in setOf("image", "audio", "video") && !it.textContent.isNullOrBlank() }
            .map { att ->
                val raw = att.textContent.orEmpty().trim()
                if (raw.startsWith("=== [Lampiran:")) raw else "=== [Lampiran: ${att.name}] ===\n$raw"
            }
        if (sections.isEmpty()) return ""
        val joined = sections.joinToString("\n\n")
        val maxChars = 80_000
        if (joined.length <= maxChars) return joined
        val headLen = (maxChars * 0.65).toInt()
        val tailLen = (maxChars - headLen - 64).coerceAtLeast(1_000)
        return "${joined.take(headLen)}\n... [dipotong demi batas penyimpanan lokal] ...\n${joined.takeLast(tailLen)}"
    }

    fun createNewSession() {
        val all = _sessions.value.orEmpty()
        val newSession = ChatSession(
            title = "Sesi ${all.size + 1}",
            providerId = _storedConfig.value?.defaultProvider.orEmpty()
        )
        val updated = sortSessionsWithPins(listOf(newSession) + all)
        _sessions.value = updated
        _activeSessionId.value = newSession.id
        _messages.value = emptyList()
        updateTokenSummary(emptyList())
        applyLoadedConfig(_storedConfig.value)
        sessionStorage?.saveSessions(SessionStateSnapshot(newSession.id, updated))
    }

    fun togglePinSession(sessionId: String) {
        var nowPinned = false
        val updated = _sessions.value.orEmpty().map { sess ->
            if (sess.id == sessionId) {
                nowPinned = !sess.isPinned
                sess.copy(isPinned = nowPinned, updatedAt = System.currentTimeMillis())
            } else {
                sess
            }
        }
        val sorted = sortSessionsWithPins(updated)
        _sessions.value = sorted
        val lang = _language.value ?: "id"
        _noticeEvent.value =
            LontarI18n.tr(lang, if (nowPinned) "session_pinned" else "session_unpinned") to false
        sessionStorage?.saveSessions(
            SessionStateSnapshot(
                activeSessionId = _activeSessionId.value.orEmpty(),
                sessions = sorted
            )
        )
    }

    fun switchSession(sessionId: String) {
        val target = _sessions.value.orEmpty().find { it.id == sessionId } ?: return
        _activeSessionId.value = target.id
        _messages.value = target.messages
        updateTokenSummary(target.messages)
        sessionStorage?.saveSessions(SessionStateSnapshot(target.id, _sessions.value.orEmpty()))
    }

    fun renameSession(sessionId: String, nextTitle: String) {
        val clean = nextTitle.trim().replace(Regex("\\s+"), " ").take(48)
        if (clean.isEmpty()) return
        val updated = _sessions.value.orEmpty().map { sess ->
            if (sess.id == sessionId) sess.copy(title = clean, updatedAt = System.currentTimeMillis()) else sess
        }
        _sessions.value = updated
        sessionStorage?.saveSessions(
            SessionStateSnapshot(
                activeSessionId = _activeSessionId.value.orEmpty(),
                sessions = updated
            )
        )
    }

    fun deleteSession(sessionId: String) {
        val all = _sessions.value.orEmpty()
        if (all.size <= 1) {
            clearMessages()
            return
        }
        val remaining = all.filterNot { it.id == sessionId }
        val nextActive = if (_activeSessionId.value == sessionId) remaining.first() else {
            remaining.find { it.id == _activeSessionId.value } ?: remaining.first()
        }
        _sessions.value = remaining
        _activeSessionId.value = nextActive.id
        _messages.value = nextActive.messages
        updateTokenSummary(nextActive.messages)
        sessionStorage?.saveSessions(SessionStateSnapshot(nextActive.id, remaining))
    }

    private fun sortSessionsWithPins(list: List<ChatSession>): List<ChatSession> {
        val (pinned, unpinned) = list.partition { it.isPinned }
        return pinned + unpinned
    }

    fun exportCurrentSessionMarkdown(): String {
        val active = _sessions.value.orEmpty().find { it.id == _activeSessionId.value }
        val sb = StringBuilder()
        sb.append("# Lontar Mobile Session: ${active?.title ?: "Chat"}\n\n")
        _messages.value.orEmpty().forEach { msg ->
            val who = if (msg.role.equals("user", true)) "Anda" else "Lontar (${msg.model.orEmpty()})"
            sb.append("### $who\n\n${msg.content}\n\n")
        }
        return sb.toString()
    }

    fun clearMessages() {
        setAndPersistMessages(emptyList())
        applyLoadedConfig(_storedConfig.value)
    }

    fun updatePromptPreferences(
        mode: String,
        systemPrompt: String,
        temperature: Double?,
        reasoningEffort: String? = null,
        orchestratorEnabled: Boolean? = null
    ) {
        val cleanMode = when (mode.lowercase()) {
            "plan", "study" -> mode.lowercase()
            else -> "build"
        }
        val cleanTemp = temperature?.takeIf { it in 0.0..2.0 }
        val base = _storedConfig.value ?: StoredLontarConfig()
        val cleanEffort = when (reasoningEffort?.trim()?.lowercase()) {
            "off", "low", "medium", "high", "xhigh" -> reasoningEffort.trim().lowercase()
            null -> base.effectiveReasoningEffort()
            else -> "high"
        }
        val updated = base.copy(
            mode = cleanMode,
            systemPrompt = systemPrompt.trim().take(8000),
            temperature = cleanTemp,
            reasoningEffort = cleanEffort,
            orchestratorEnabled = orchestratorEnabled ?: base.orchestratorEnabled
        )
        storage.save(updated)
        applyLoadedConfig(updated)
        _noticeEvent.value = "Preferensi reasoning, prompt & temperature disimpan." to false
    }

    fun exportBundleAsync(pin: String, onDone: (Result<String>) -> Unit) {
        val cfg = _storedConfig.value
        if (cfg == null || !cfg.hasAnyConfiguredProvider()) {
            onDone(Result.failure(IllegalStateException("Belum ada kredensial untuk diekspor.")))
            return
        }
        viewModelScope.launch {
            val result = withContext(Dispatchers.Default) {
                runCatching {
                    val payload = SyncBundleCodec.toSyncPayload(cfg, source = "android")
                    SyncBundleCodec.encrypt(payload, pin)
                }
            }
            onDone(result)
        }
    }

    fun exportSessionsBackupJson(): String {
        return SessionBackupCodec.exportJson(_sessions.value.orEmpty())
    }

    fun restoreSessionsBackupJson(rawJson: String): Result<Int> {
        return runCatching {
            val imported = SessionBackupCodec.parseJson(rawJson)
            val merged = SessionBackupCodec.mergeSessions(_sessions.value.orEmpty(), imported)
            val activeId = _activeSessionId.value?.takeIf { id -> merged.any { it.id == id } }
                ?: merged.first().id
            val activeSess = merged.first { it.id == activeId }
            _sessions.value = merged
            _activeSessionId.value = activeId
            _messages.value = activeSess.messages
            updateTokenSummary(activeSess.messages)
            sessionStorage?.saveSessions(SessionStateSnapshot(activeId, merged))
            imported.size
        }
    }

    companion object {
        private val FILLER_PREFIXES = listOf(
            "tolong ", "bantu aku ", "bantu saya ", "bantu ", "bisakah kamu ", "bisa ", "coba ",
            "jelaskan tentang ", "jelaskan ", "buatkan ", "buatin ", "please ", "can you ",
            "could you ", "help me ", "halo ", "hai ", "hey "
        )

        fun summarizePromptTitle(rawPrompt: String): String {
            var text = rawPrompt
                .substringBefore("[Lampiran:")
                .replace(Regex("[`#*>\\n\\r]+"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
            if (text.isEmpty()) return "Sesi Baru"

            var changed = true
            while (changed) {
                changed = false
                val lower = text.lowercase()
                for (prefix in FILLER_PREFIXES) {
                    if (lower.startsWith(prefix) && text.length > prefix.length + 4) {
                        text = text.substring(prefix.length).trimStart()
                        changed = true
                        break
                    }
                }
            }

            text = text.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
            if (text.length <= 36) return text
            val clipped = text.substring(0, 36)
            val lastSpace = clipped.lastIndexOf(' ')
            val cleanCut = if (lastSpace >= 16) clipped.substring(0, lastSpace) else clipped
            return "${cleanCut.trimEnd(',', '.', ':', ';')}..."
        }
    }

    class Factory(
        private val repository: AgentRepository,
        private val storage: ConfigStorage,
        private val sessionStorage: SessionStorage? = null,
        private val asyncInit: Boolean = false
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return AgentViewModel(repository, storage, sessionStorage, asyncInit) as T
        }
    }
}
