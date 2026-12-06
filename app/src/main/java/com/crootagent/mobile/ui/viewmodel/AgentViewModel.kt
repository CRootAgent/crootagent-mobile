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
import com.crootagent.mobile.data.repository.AgentRepository
import com.crootagent.mobile.data.storage.ConfigStorage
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

    private val _storedConfig = MutableLiveData<StoredLontarConfig?>()
    val storedConfig: LiveData<StoredLontarConfig?> = _storedConfig

    private val _isConfigured = MutableLiveData(false)
    val isConfigured: LiveData<Boolean> = _isConfigured

    private val _activeModel = MutableLiveData("Terkunci")
    val activeModel: LiveData<String> = _activeModel

    private val _provider = MutableLiveData("")
    val provider: LiveData<String> = _provider

    private val _mode = MutableLiveData("build")
    val mode: LiveData<String> = _mode

    private val _language = MutableLiveData("id")
    val language: LiveData<String> = _language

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
            val active = snap.sessions.find { it.id == snap.activeSessionId } ?: snap.sessions.first()
            _sessions.value = snap.sessions
            _activeSessionId.value = active.id
            _messages.value = active.messages
        } else {
            val initial = ChatSession(
                title = "Sesi 1",
                providerId = config?.defaultProvider.orEmpty(),
                messages = emptyList()
            )
            _sessions.value = listOf(initial)
            _activeSessionId.value = initial.id
        }
    }

    private fun updateSessionMessages(
        targetSessionId: String,
        nextMessages: List<ChatMessage>,
        firstPromptTitle: String? = null,
        persistToDisk: Boolean = true
    ) {
        val cfgProv = _storedConfig.value?.defaultProvider.orEmpty()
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
        val ready = config != null && config.hasAnyConfiguredProvider()
        _storedConfig.value = config
        _isConfigured.value = ready
        _mode.value = config?.mode?.ifBlank { "build" } ?: "build"
        _language.value = LontarI18n.normalizeCode(config?.language)

        val curMsgs = _messages.value.orEmpty()
        if (ready && config != null) {
            _provider.value = config.defaultProvider
            _activeModel.value = config.activeModelId()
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
        }
    }

    fun importBundle(bundleText: String, pin: String, replaceAll: Boolean): Result<StoredLontarConfig> {
        return try {
            val payload = SyncBundleCodec.decrypt(bundleText, pin)
            val merged = SyncBundleCodec.toStoredConfig(_storedConfig.value, payload, replaceAll)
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

    fun selectProviderModel(providerId: String, modelId: String) {
        val current = _storedConfig.value ?: return
        val updated = SyncBundleCodec.selectProviderModel(current, providerId, modelId)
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
        activeGenerationJob?.cancel()
        timerJob?.cancel()
    }

    fun sendMessage(prompt: String) {
        if (_isLoading.value == true) return
        val trimmed = prompt.trim()
        val currentAttachments = _attachments.value.orEmpty()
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
        val userDisplay = if (attachmentNames.isEmpty()) {
            effectivePrompt
        } else {
            "$effectivePrompt\n\n[Lampiran: ${attachmentNames.joinToString(", ")}]"
        }

        val turnSessionId = _activeSessionId.value.orEmpty()
        val preservedHistory = _messages.value.orEmpty().filterNot { it.model == "lontar-locked" }
        val userMsg = ChatMessage(
            role = "user",
            content = userDisplay,
            attachmentNames = attachmentNames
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
        _attachments.value = emptyList()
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

                val finalMsg = response.copy(id = streamPlaceholderId, isStreaming = false)
                updateSessionMessages(turnSessionId, turnPrefix + finalMsg)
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
            }
        }
    }

    fun compactCurrentSession() {
        val config = _storedConfig.value ?: return
        val currentList = _messages.value.orEmpty()
        if (currentList.count { !it.isUiNotice } <= 4) return

        _isLoading.value = true
        _statusText.value = "Meringkas sesi percakapan..."
        activeGenerationJob?.cancel()
        activeGenerationJob = viewModelScope.launch {
            try {
                val compacted = repository.compactMessages(currentList, config)
                setAndPersistMessages(compacted)
            } finally {
                _statusText.value = ""
                _isLoading.value = false
            }
        }
    }

    fun createNewSession() {
        val all = _sessions.value.orEmpty()
        val newSession = ChatSession(
            title = "Sesi ${all.size + 1}",
            providerId = _storedConfig.value?.defaultProvider.orEmpty()
        )
        val updated = listOf(newSession) + all
        _sessions.value = updated
        _activeSessionId.value = newSession.id
        _messages.value = emptyList()
        applyLoadedConfig(_storedConfig.value)
        sessionStorage?.saveSessions(SessionStateSnapshot(newSession.id, updated))
    }

    fun switchSession(sessionId: String) {
        val target = _sessions.value.orEmpty().find { it.id == sessionId } ?: return
        _activeSessionId.value = target.id
        _messages.value = target.messages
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
        sessionStorage?.saveSessions(SessionStateSnapshot(nextActive.id, remaining))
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
