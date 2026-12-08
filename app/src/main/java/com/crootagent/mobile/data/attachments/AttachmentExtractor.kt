package com.crootagent.mobile.data.attachments

import com.crootagent.mobile.data.model.ChatAttachment
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.zip.ZipInputStream

object AttachmentExtractor {
    const val TOKEN_CONFIRM_THRESHOLD_CHARS = 16_000
    const val MAX_TEXT_BYTES = 2 * 1024 * 1024
    const val MAX_DOCX_BYTES = 12 * 1024 * 1024
    const val MAX_IMAGE_BYTES = 5 * 1024 * 1024
    const val MAX_AUDIO_BYTES = 12 * 1024 * 1024
    const val MAX_VIDEO_BYTES = 14 * 1024 * 1024
    const val MAX_PDF_BYTES = 15 * 1024 * 1024
    private const val MAX_ZIP_ENTRY_BYTES = 16 * 1024 * 1024

    val TEXT_EXTENSIONS = setOf(
        "txt", "md", "markdown", "json", "toml", "yaml", "yml", "csv", "tsv", "log",
        "js", "mjs", "cjs", "jsx", "ts", "tsx", "rs", "py", "kt", "kts", "java",
        "go", "c", "cpp", "h", "hpp", "css", "scss", "html", "xml", "svg", "sql", "sh"
    )

    val IMAGE_MIME_BY_EXT = mapOf(
        "png" to "image/png",
        "jpg" to "image/jpeg",
        "jpeg" to "image/jpeg",
        "webp" to "image/webp",
        "gif" to "image/gif"
    )

    val AUDIO_MIME_BY_EXT = mapOf(
        "mp3" to "audio/mpeg",
        "wav" to "audio/wav",
        "m4a" to "audio/mp4",
        "aac" to "audio/aac",
        "ogg" to "audio/ogg",
        "opus" to "audio/opus",
        "flac" to "audio/flac"
    )

    val VIDEO_MIME_BY_EXT = mapOf(
        "mp4" to "video/mp4",
        "m4v" to "video/mp4",
        "mov" to "video/quicktime",
        "webm" to "video/webm",
        "mkv" to "video/x-matroska",
        "avi" to "video/x-msvideo",
        "3gp" to "video/3gpp"
    )

    fun formatByteSize(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        if (bytes < 1024L * 1024L) return "${(bytes / 1024L)} KB"
        return String.format(java.util.Locale.US, "%.1f MB", bytes.toDouble() / (1024.0 * 1024.0))
    }

    fun formatDurationMs(durationMs: Long): String {
        if (durationMs <= 0L) return ""
        val totalSec = durationMs / 1000L
        val mins = totalSec / 60L
        val secs = totalSec % 60L
        return String.format(java.util.Locale.US, "%d:%02d", mins, secs)
    }

    fun estimateTokensFromChars(chars: Int): Int {
        if (chars <= 0) return 0
        return (chars + 3) / 4
    }

    fun computeTotalChars(attachments: List<ChatAttachment>, promptText: String): Int {
        var total = promptText.length
        for (att in attachments) {
            total += when (att.kind) {
                "image" -> 1024
                "audio" -> 2048
                "video" -> 4096
                else -> att.textContent?.length ?: 0
            }
        }
        return total
    }

    fun shouldConfirmLargeAttachments(attachments: List<ChatAttachment>, promptText: String): Boolean {
        if (attachments.isEmpty()) return false
        return computeTotalChars(attachments, promptText) > TOKEN_CONFIRM_THRESHOLD_CHARS
    }

    fun readBoundedBytes(stream: InputStream, maxBytes: Int, label: String): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = stream.read(buf)
            if (n <= 0) break
            total += n
            if (total > maxBytes) {
                throw IllegalArgumentException("Ukuran '$label' melebihi batas ${(maxBytes / (1024 * 1024))} MB.")
            }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    fun extractTextFromWordXml(xml: String): String {
        val structured = xml
            .replace(Regex("<w:tab\\b[^>]*?/?>", RegexOption.IGNORE_CASE), "\t")
            .replace(Regex("<w:(?:br|cr)\\b[^>]*?/?>", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("</w:tc>", RegexOption.IGNORE_CASE), "\t")
            .replace(Regex("</w:tr>", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("</w:p>", RegexOption.IGNORE_CASE), "\n")

        val stripped = structured.replace(Regex("<[^>]+>"), "")
        val decoded = decodeXmlEntities(stripped)
        return decoded
            .replace(Regex("\\t+\\n"), "\n")
            .replace(Regex("[ \\t]{2,}"), " ")
            .replace(Regex("\\n{3,}"), "\n\n")
            .trim()
    }

    private fun decodeXmlEntities(raw: String): String {
        val hexFixed = Regex("&#x([0-9a-fA-F]+);").replace(raw) { m ->
            val code = m.groupValues[1].toIntOrNull(16)
            if (code != null && Character.isValidCodePoint(code)) String(Character.toChars(code)) else ""
        }
        val decFixed = Regex("&#(\\d+);").replace(hexFixed) { m ->
            val code = m.groupValues[1].toIntOrNull(10)
            if (code != null && Character.isValidCodePoint(code)) String(Character.toChars(code)) else ""
        }
        return decFixed
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&amp;", "&")
    }

    fun extractDocxText(docxBytes: ByteArray): String {
        val xmlEntries = linkedMapOf<String, String>()
        ZipInputStream(ByteArrayInputStream(docxBytes)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val name = entry.name
                if (!entry.isDirectory && (
                    name.equals("word/document.xml", ignoreCase = true) ||
                        name.matches(Regex("^word/header\\d+\\.xml$", RegexOption.IGNORE_CASE)) ||
                        name.matches(Regex("^word/footer\\d+\\.xml$", RegexOption.IGNORE_CASE)) ||
                        name.equals("word/footnotes.xml", ignoreCase = true)
                    )
                ) {
                    val xmlBytes = readBoundedBytes(zis, MAX_ZIP_ENTRY_BYTES, name)
                    xmlEntries[name.lowercase()] = xmlBytes.toString(Charsets.UTF_8)
                }
                zis.closeEntry()
            }
        }

        val mainXml = xmlEntries["word/document.xml"]
            ?: throw IllegalArgumentException("Berkas .docx tidak valid atau tidak memiliki word/document.xml.")

        val sections = mutableListOf<String>()
        xmlEntries.keys
            .filter { it.startsWith("word/header") }
            .sorted()
            .forEach { k ->
                val text = extractTextFromWordXml(xmlEntries[k].orEmpty())
                if (text.isNotEmpty()) sections.add(text)
            }

        val mainText = extractTextFromWordXml(mainXml)
        if (mainText.isNotEmpty()) sections.add(mainText)

        xmlEntries["word/footnotes.xml"]?.let { fn ->
            val fnText = extractTextFromWordXml(fn)
            if (fnText.isNotEmpty()) sections.add("[Catatan Kaki]\n$fnText")
        }

        xmlEntries.keys
            .filter { it.startsWith("word/footer") }
            .sorted()
            .forEach { k ->
                val text = extractTextFromWordXml(xmlEntries[k].orEmpty())
                if (text.isNotEmpty()) sections.add(text)
            }

        val combined = sections.joinToString("\n\n").trim()
        if (combined.isEmpty()) {
            throw IllegalArgumentException("Dokumen .docx tidak mengandung teks yang dapat diekstrak.")
        }
        return combined
    }
}
