package com.crootagent.mobile.data.storage

import com.crootagent.mobile.data.model.ChatMessage
import com.crootagent.mobile.data.model.ChatSession
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonParser

object SessionBackupCodec {

    private val gson: Gson = GsonBuilder().setPrettyPrinting().create()

    data class BackupEnvelope(
        val format: String = "lontar-sessions-backup",
        val version: Int = 1,
        val exportedAt: String = java.time.Instant.now().toString(),
        val sessions: List<ChatSession> = emptyList()
    )

    fun exportJson(sessions: List<ChatSession>): String {
        return gson.toJson(BackupEnvelope(sessions = sessions))
    }

    fun parseJson(rawJson: String): List<ChatSession> {
        val root = try {
            JsonParser.parseString(rawJson.trim())
        } catch (e: Exception) {
            throw IllegalArgumentException("Berkas cadangan sesi bukan JSON yang valid.")
        }

        val array = when {
            root.isJsonArray -> root.asJsonArray
            root.isJsonObject && root.asJsonObject.has("sessions") && root.asJsonObject.get("sessions").isJsonArray ->
                root.asJsonObject.getAsJsonArray("sessions")
            else -> throw IllegalArgumentException("Format cadangan sesi Lontar tidak dikenali.")
        }

        val parsed = mutableListOf<ChatSession>()
        array.forEachIndexed { idx, el ->
            if (!el.isJsonObject) return@forEachIndexed
            val obj = el.asJsonObject
            val msgsJson = obj.get("messages")?.takeIf { it.isJsonArray }?.asJsonArray ?: return@forEachIndexed
            val msgs = mutableListOf<ChatMessage>()
            for (mIdx in 0 until msgsJson.size()) {
                val mEl = msgsJson.get(mIdx)
                if (!mEl.isJsonObject) continue
                val mObj = mEl.asJsonObject
                val content = mObj.get("content")?.takeIf { !it.isJsonNull }?.asString ?: continue
                val role = mObj.get("role")?.takeIf { !it.isJsonNull }?.asString ?: "user"
                val id = mObj.get("id")?.takeIf { !it.isJsonNull }?.asString ?: "imp_${idx}_${mIdx}"
                val model = mObj.get("model")?.takeIf { !it.isJsonNull }?.asString
                val thinking = mObj.get("thinking")?.takeIf { !it.isJsonNull }?.asString.orEmpty()
                val usedProviderId = mObj.get("usedProviderId")?.takeIf { !it.isJsonNull }?.asString
                val usedModelId = mObj.get("usedModelId")?.takeIf { !it.isJsonNull }?.asString
                val failedOverFrom = mObj.get("failedOverFrom")?.takeIf { !it.isJsonNull }?.asString
                val usageObj = mObj.get("usage")?.takeIf { it.isJsonObject }?.asJsonObject
                val promptTokens = mObj.get("promptTokens")?.takeIf { !it.isJsonNull }?.asInt
                    ?: usageObj?.get("promptTokens")?.takeIf { !it.isJsonNull }?.asInt
                    ?: usageObj?.get("prompt_tokens")?.takeIf { !it.isJsonNull }?.asInt
                    ?: 0
                val completionTokens = mObj.get("completionTokens")?.takeIf { !it.isJsonNull }?.asInt
                    ?: usageObj?.get("completionTokens")?.takeIf { !it.isJsonNull }?.asInt
                    ?: usageObj?.get("completion_tokens")?.takeIf { !it.isJsonNull }?.asInt
                    ?: 0
                val totalTokens = mObj.get("totalTokens")?.takeIf { !it.isJsonNull }?.asInt
                    ?: usageObj?.get("totalTokens")?.takeIf { !it.isJsonNull }?.asInt
                    ?: usageObj?.get("total_tokens")?.takeIf { !it.isJsonNull }?.asInt
                    ?: (promptTokens + completionTokens)
                val isTokenEstimated = mObj.get("isTokenEstimated")?.takeIf { !it.isJsonNull }?.asBoolean
                    ?: usageObj?.get("estimated")?.takeIf { !it.isJsonNull }?.asBoolean
                    ?: false
                val durationMs = mObj.get("durationMs")?.takeIf { !it.isJsonNull }?.asLong ?: 0L
                val attachmentNames = mObj.get("attachmentNames")
                    ?.takeIf { it.isJsonArray }
                    ?.asJsonArray
                    ?.mapNotNull { it.takeIf { e -> !e.isJsonNull }?.asString }
                    ?: emptyList()
                val attachmentContext = mObj.get("attachmentContext")?.takeIf { !it.isJsonNull }?.asString.orEmpty()
                val timestamp = mObj.get("timestamp")?.takeIf { !it.isJsonNull }?.asLong
                    ?: mObj.get("createdAt")?.takeIf { !it.isJsonNull }?.asLong
                    ?: System.currentTimeMillis()
                val isUiNotice = mObj.get("isUiNotice")?.takeIf { !it.isJsonNull }?.asBoolean ?: false
                msgs.add(
                    ChatMessage(
                        id = id,
                        role = if (role.equals("assistant", ignoreCase = true)) "assistant" else "user",
                        content = content,
                        thinking = thinking,
                        model = model,
                        usedProviderId = usedProviderId,
                        usedModelId = usedModelId,
                        failedOverFrom = failedOverFrom,
                        promptTokens = promptTokens,
                        completionTokens = completionTokens,
                        totalTokens = totalTokens,
                        isTokenEstimated = isTokenEstimated,
                        durationMs = durationMs,
                        attachmentNames = attachmentNames,
                        attachmentContext = attachmentContext,
                        timestamp = timestamp,
                        isUiNotice = isUiNotice,
                        isStreaming = false
                    )
                )
            }
            val id = obj.get("id")?.takeIf { !it.isJsonNull }?.asString?.ifBlank { null }
                ?: "sess_imp_${System.currentTimeMillis()}_$idx"
            val title = obj.get("title")?.takeIf { !it.isJsonNull }?.asString
                ?: obj.get("name")?.takeIf { !it.isJsonNull }?.asString
                ?: "Sesi Dipulihkan"
            val providerId = obj.get("providerId")?.takeIf { !it.isJsonNull }?.asString
                ?: obj.get("provider")?.takeIf { !it.isJsonNull }?.asString
                ?: ""
            val isPinned = obj.get("isPinned")?.takeIf { !it.isJsonNull }?.asBoolean
                ?: obj.get("pinned")?.takeIf { !it.isJsonNull }?.asBoolean
                ?: false
            val draftText = obj.get("draftText")?.takeIf { !it.isJsonNull }?.asString.orEmpty()
            val updatedAt = obj.get("updatedAt")?.takeIf { !it.isJsonNull }?.asLong ?: System.currentTimeMillis()
            parsed.add(
                ChatSession(
                    id = id,
                    title = title.take(120),
                    providerId = providerId,
                    isPinned = isPinned,
                    draftText = draftText,
                    updatedAt = updatedAt,
                    messages = msgs
                )
            )
        }
        if (parsed.isEmpty()) {
            throw IllegalArgumentException("Tidak ada sesi valid di dalam berkas cadangan.")
        }
        return parsed
    }

    fun mergeSessions(existing: List<ChatSession>, restored: List<ChatSession>): List<ChatSession> {
        val byId = LinkedHashMap<String, ChatSession>()
        existing.forEach { byId[it.id] = it }
        restored.forEach { sess ->
            val prev = byId[sess.id]
            if (prev == null || sess.messages.size >= prev.messages.size) {
                byId[sess.id] = sess
            }
        }
        return byId.values.sortedWith(
            compareByDescending<ChatSession> { it.isPinned }.thenByDescending { it.updatedAt }
        )
    }

    fun isNewerVersion(latestTag: String, currentVersion: String): Boolean {
        fun parseParts(raw: String): List<Int> {
            return raw.trim().removePrefix("v").removePrefix("V")
                .split(".")
                .map { it.takeWhile { c -> c.isDigit() }.toIntOrNull() ?: 0 }
                .let { listOf(it.getOrElse(0) { 0 }, it.getOrElse(1) { 0 }, it.getOrElse(2) { 0 }) }
        }
        val a = parseParts(latestTag)
        val b = parseParts(currentVersion)
        for (i in 0..2) {
            if (a[i] != b[i]) return a[i] > b[i]
        }
        return false
    }

    fun extractTagFromReleaseUrl(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val marker = "/releases/tag/"
        val idx = url.indexOf(marker)
        if (idx < 0) return null
        val tail = url.substring(idx + marker.length)
        val clean = tail.substringBefore('?').substringBefore('#').substringBefore('/').trim()
        return clean.takeIf { it.isNotEmpty() }
    }
}
