package com.crootagent.mobile.data.attachments

import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream

/**
 * Bounded extractors for OOXML (.pptx, .xlsx), .epub, legacy binary (.doc/.xls),
 * and strictly guarded .zip archives (no traversal, no secrets, no nested zips).
 */
internal object SafeArchiveExtractor {

    private fun numericSuffixKey(path: String): Pair<Int, String> {
        val digits = path.substringAfterLast('/').filter { it.isDigit() }
        return (digits.toIntOrNull() ?: Int.MAX_VALUE) to path
    }

    private fun stripHtmlTags(raw: String): String {
        val noScript = raw
            .replace(Regex("<script[\\s\\S]*?</script>", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("<style[\\s\\S]*?</style>", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("</(p|div|li|tr|h[1-6])>", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("<[^>]+>"), " ")
        return AttachmentExtractor.decodeXmlEntities(noScript)
            .replace(Regex("[ \\t]+\\n"), "\n")
            .replace(Regex("\\n{3,}"), "\n\n")
            .trim()
    }

    fun extractPptxText(bytes: ByteArray): String {
        val slides = mutableListOf<Pair<String, String>>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val name = entry.name
                if (!entry.isDirectory && name.matches(Regex("^ppt/slides/slide\\d+\\.xml$", RegexOption.IGNORE_CASE))) {
                    val xml = AttachmentExtractor.readBoundedBytes(zis, AttachmentExtractor.MAX_ZIP_ENTRY_BYTES, name)
                        .toString(Charsets.UTF_8)
                    val texts = Regex("<a:t[^>]*>([\\s\\S]*?)</a:t>", RegexOption.IGNORE_CASE)
                        .findAll(xml)
                        .map { AttachmentExtractor.decodeXmlEntities(it.groupValues[1]).trim() }
                        .filter { it.isNotEmpty() }
                        .toList()
                    if (texts.isNotEmpty()) slides += name to texts.joinToString(" ")
                }
                zis.closeEntry()
            }
        }
        slides.sortWith(compareBy({ numericSuffixKey(it.first).first }, { it.first }))
        if (slides.isEmpty()) throw IllegalArgumentException("Berkas .pptx tidak berisi teks slide yang dapat diekstrak.")
        return slides.mapIndexed { idx, (_, text) -> "[Slide ${idx + 1}]\n$text" }.joinToString("\n\n")
    }

    private fun xlsxColRefToIndex(ref: String): Int {
        var idx = 0
        var seen = false
        for (ch in ref) {
            val up = ch.uppercaseChar()
            if (up in 'A'..'Z') {
                idx = idx * 26 + (up - 'A' + 1)
                seen = true
            } else {
                break
            }
        }
        return if (seen) idx - 1 else -1
    }

    fun extractXlsxText(bytes: ByteArray): String {
        val shared = mutableListOf<String>()
        val sheets = mutableListOf<Pair<String, String>>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val name = entry.name
                if (!entry.isDirectory) {
                    if (name.equals("xl/sharedStrings.xml", ignoreCase = true)) {
                        val xml = AttachmentExtractor.readBoundedBytes(zis, AttachmentExtractor.MAX_ZIP_ENTRY_BYTES, name)
                            .toString(Charsets.UTF_8)
                        Regex("<si\\b[^>]*>([\\s\\S]*?)</si>", RegexOption.IGNORE_CASE).findAll(xml).forEach { m ->
                            val acc = Regex("<t[^>]*>([\\s\\S]*?)</t>", RegexOption.IGNORE_CASE)
                                .findAll(m.groupValues[1])
                                .joinToString("") { AttachmentExtractor.decodeXmlEntities(it.groupValues[1]) }
                            shared += acc
                        }
                    } else if (name.matches(Regex("^xl/worksheets/sheet\\d+\\.xml$", RegexOption.IGNORE_CASE))) {
                        sheets += name to AttachmentExtractor.readBoundedBytes(zis, AttachmentExtractor.MAX_ZIP_ENTRY_BYTES, name)
                            .toString(Charsets.UTF_8)
                    }
                }
                zis.closeEntry()
            }
        }
        sheets.sortWith(compareBy({ numericSuffixKey(it.first).first }, { it.first }))
        val out = mutableListOf<String>()
        val cellRefRegex = Regex("""\br\s*=\s*["']([A-Za-z]+)\d+["']""", RegexOption.IGNORE_CASE)
        val inlineRunRegex = Regex("<t[^>]*>([\\s\\S]*?)</t>", RegexOption.IGNORE_CASE)
        sheets.forEachIndexed { idx, (_, xml) ->
            val rows = mutableListOf<String>()
            for (rm in Regex("<row\\b[^>]*>([\\s\\S]*?)</row>", RegexOption.IGNORE_CASE).findAll(xml)) {
                if (rows.size >= 500) {
                    rows += "... [baris tambahan dipotong demi batas konteks]"
                    break
                }
                val cells = mutableListOf<String>()
                for (cm in Regex("<c\\b([^>]*)>([\\s\\S]*?)</c>", RegexOption.IGNORE_CASE).findAll(rm.groupValues[1])) {
                    val attrs = cm.groupValues[1]
                    val body = cm.groupValues[2]
                    val isShared = attrs.contains("t=\"s\"", ignoreCase = true) || attrs.contains("t='s'", ignoreCase = true)
                    val vMatch = Regex("<v>([\\s\\S]*?)</v>", RegexOption.IGNORE_CASE).find(body)
                    val inlineText = if (vMatch == null) {
                        inlineRunRegex.findAll(body)
                            .joinToString("") { AttachmentExtractor.decodeXmlEntities(it.groupValues[1]) }
                    } else {
                        ""
                    }
                    val valStr = when {
                        vMatch != null -> {
                            val rawV = vMatch.groupValues[1].trim()
                            if (isShared) rawV.toIntOrNull()?.let { shared.getOrNull(it) }.orEmpty()
                            else AttachmentExtractor.decodeXmlEntities(rawV)
                        }
                        inlineText.isNotEmpty() -> inlineText
                        else -> ""
                    }.trim()

                    val colRef = cellRefRegex.find(attrs)?.groupValues?.get(1)
                    val colIdx = if (colRef != null) xlsxColRefToIndex(colRef) else -1
                    if (colIdx in 0..255) {
                        while (cells.size <= colIdx) cells.add("")
                        cells[colIdx] = valStr
                    } else if (valStr.isNotEmpty()) {
                        cells.add(valStr)
                    }
                }
                while (cells.isNotEmpty() && cells.last().isEmpty()) {
                    cells.removeAt(cells.lastIndex)
                }
                if (cells.any { it.isNotEmpty() }) rows += cells.joinToString("\t")
            }
            if (rows.isNotEmpty()) out += "[Sheet ${idx + 1}]\n${rows.joinToString("\n")}"
        }
        if (out.isEmpty()) throw IllegalArgumentException("Berkas .xlsx tidak berisi data sel yang dapat diekstrak.")
        return out.joinToString("\n\n")
    }

    fun extractEpubText(bytes: ByteArray): String {
        val chapters = mutableListOf<Pair<String, String>>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val name = entry.name
                val low = name.lowercase()
                if (!entry.isDirectory &&
                    (low.endsWith(".xhtml") || low.endsWith(".html") || low.endsWith(".htm")) &&
                    !low.contains("toc.") && !low.contains("nav.") &&
                    chapters.size < 120
                ) {
                    val raw = AttachmentExtractor.readBoundedBytes(zis, AttachmentExtractor.MAX_ZIP_ENTRY_BYTES, name)
                        .toString(Charsets.UTF_8)
                    val cleaned = stripHtmlTags(raw)
                    if (cleaned.isNotEmpty()) chapters += name to cleaned
                }
                zis.closeEntry()
            }
        }
        chapters.sortBy { it.first }
        if (chapters.isEmpty()) throw IllegalArgumentException("Berkas .epub tidak berisi bab teks yang dapat diekstrak.")
        return chapters.mapIndexed { idx, (_, text) -> "[Bab ${idx + 1}]\n$text" }.joinToString("\n\n")
    }

    fun extractLegacyBinaryText(bytes: ByteArray, ext: String): String {
        val cap = minOf(bytes.size, 5 * 1024 * 1024)
        val runs = mutableListOf<String>()
        val cur = StringBuilder()
        for (i in 0 until cap) {
            val b = bytes[i].toInt() and 0xFF
            if ((b in 0x20..0x7E) || b == 0x0A || b == 0x09) {
                cur.append(b.toChar())
            } else {
                val s = cur.toString().trim()
                if (s.length >= 6 && s.any { it.isLetter() }) runs += s
                cur.setLength(0)
            }
            if (runs.size >= 600) break
        }
        val tail = cur.toString().trim()
        if (tail.length >= 6 && tail.any { it.isLetter() }) runs += tail
        if (runs.isEmpty()) throw IllegalArgumentException("Tidak dapat mengekstrak teks dari berkas legacy .$ext.")
        return "[Ekstraksi fallback biner legacy .$ext]\n\n${runs.joinToString("\n")}"
    }

    private fun classifyZipEntry(rawName: String): String {
        val norm = rawName.replace('\\', '/')
        if (norm.isBlank() || norm.endsWith("/")) return "skip"
        if (norm.startsWith("/") || norm.contains("..") || norm.contains(":")) return "block"
        val low = norm.lowercase()
        val base = low.substringAfterLast('/')
        val ext = base.substringAfterLast('.', "")
        val isCodeFile = ext in setOf(
            "rs", "ts", "tsx", "js", "jsx", "mjs", "cjs", "py", "kt", "kts", "java",
            "go", "c", "cpp", "h", "hpp", "cs", "rb", "php", "swift", "dart", "vue", "svelte"
        )
        val isSecretName = base == ".env" || base.startsWith(".env.") ||
            base == "credentials.json" || base == "secrets.json" ||
            base == "secrets.yaml" || base == "secrets.yml" ||
            base.contains("id_rsa") || base.contains("id_ed25519") ||
            (!isCodeFile && (base.contains("credential") || base.contains("secret"))) ||
            base.endsWith(".pem") || base.endsWith(".key") ||
            base.endsWith(".p12") || base.endsWith(".pfx")
        if (low.startsWith(".git/") || low.contains("/.git/") ||
            low.contains("node_modules/") || low.startsWith("target/") || low.contains("/target/") ||
            isSecretName ||
            base.endsWith(".zip") || base.endsWith(".rar") || base.endsWith(".7z")
        ) return "block"
        val knownText = base in setOf("dockerfile", "makefile", "readme", "license", "procfile", "gemfile", "rakefile")
        return if (knownText || AttachmentExtractor.TEXT_EXTENSIONS.contains(ext) || ext in setOf("docx", "pptx", "xlsx", "epub")) "allow" else "skip"
    }

    fun extractSafeZipArchive(bytes: ByteArray): String {
        val maxFiles = 50
        val maxEntry = 256 * 1024
        val maxTotal = 2 * 1024 * 1024
        var blocked = 0
        var skipped = 0
        var total = 0
        val sections = mutableListOf<String>()
        val blockedNames = mutableListOf<String>()
        val omittedNames = mutableListOf<String>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val verdict = classifyZipEntry(entry.name)
                when {
                    verdict == "block" -> {
                        blocked += 1
                        if (blockedNames.size < 12) blockedNames += entry.name
                    }
                    verdict != "allow" -> if (!entry.isDirectory) skipped += 1
                    sections.size >= maxFiles -> {
                        skipped += 1
                        omittedNames += entry.name
                    }
                    else -> {
                        val raw = runCatching { AttachmentExtractor.readBoundedBytes(zis, maxEntry, entry.name) }.getOrNull()
                        if (raw == null || total + raw.size > maxTotal) {
                            skipped += 1
                            omittedNames += entry.name
                        } else {
                            total += raw.size
                            val ext = entry.name.substringAfterLast('.', "").lowercase()
                            val text = runCatching {
                                when (ext) {
                                    "docx" -> AttachmentExtractor.extractDocxText(raw)
                                    "pptx" -> extractPptxText(raw)
                                    "xlsx" -> extractXlsxText(raw)
                                    "epub" -> extractEpubText(raw)
                                    else -> raw.toString(Charsets.UTF_8).trim()
                                }
                            }.getOrNull().orEmpty()
                            if (text.isNotBlank()) sections += "=== [ZIP: ${entry.name}] ===\n$text"
                        }
                    }
                }
                zis.closeEntry()
            }
        }
        if (sections.isEmpty()) {
            throw IllegalArgumentException("Arsip ZIP tidak berisi berkas teks aman (diblokir: $blocked, dilewati: $skipped).")
        }
        val extra = buildList {
            if (blockedNames.isNotEmpty()) add("[Diblokir: ${blockedNames.joinToString(", ")}]")
            if (omittedNames.isNotEmpty()) {
                val sample = omittedNames.take(25).joinToString(", ")
                val tail = if (omittedNames.size > 25) " (+${omittedNames.size - 25} lagi)" else ""
                add("[Tidak terbaca karena batas ukuran/jumlah (${omittedNames.size} berkas): $sample$tail]")
            }
        }.joinToString("\n")
        val header = "[Ringkasan Arsip ZIP Aman: ${sections.size} berkas dibaca | $blocked diblokir | $skipped dilewati | batas maks $maxFiles berkas & 2 MB]" +
            if (extra.isNotEmpty()) "\n$extra" else ""
        return "$header\n\n${sections.joinToString("\n\n")}"
    }
}
