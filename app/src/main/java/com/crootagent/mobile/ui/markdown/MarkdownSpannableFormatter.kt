package com.crootagent.mobile.ui.markdown

import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.text.style.URLSpan
import android.text.style.UnderlineSpan

object MarkdownSpannableFormatter {

    // Jelaga Kemiri Dark Syntax Palette (WCAG AA >= 4.5:1 on #100C08)
    private const val NIGHT_CODE_BG = 0xFF100C08.toInt()
    private const val NIGHT_CORAL = 0xFFE88F61.toInt()
    private const val NIGHT_CREAM = 0xFFE8C078.toInt()
    private const val NIGHT_MUTED = 0xFFB19E83.toInt()
    private const val NIGHT_PLAIN = 0xFFF3E9D6.toInt()
    private const val NIGHT_STRING = 0xFF7AD0A8.toInt()
    private const val NIGHT_NUMBER = 0xFFF2B56B.toInt()
    private const val NIGHT_FUNC = 0xFF8AC8E8.toInt()
    private const val NIGHT_ATTR = 0xFFC8B4EB.toInt()
    private const val NIGHT_DEL = 0xFFF08B7D.toInt()

    // Naskah Lontar Siang Light Syntax Palette (WCAG AA >= 4.5:1 on #EFE4CE)
    private const val DAY_CODE_BG = 0xFFEFE4CE.toInt()
    private const val DAY_CORAL = 0xFF8E3B1F.toInt()
    private const val DAY_CREAM = 0xFF7A4B10.toInt()
    private const val DAY_MUTED = 0xFF5C4A38.toInt()
    private const val DAY_PLAIN = 0xFF19120B.toInt()
    private const val DAY_STRING = 0xFF1B5E42.toInt()
    private const val DAY_NUMBER = 0xFF8C4115.toInt()
    private const val DAY_FUNC = 0xFF1E547A.toInt()
    private const val DAY_ATTR = 0xFF65338A.toInt()
    private const val DAY_DEL = 0xFFA62C1E.toInt()

    private const val MAX_CACHE_ENTRIES = 64

    private val FENCE_REGEX = Regex("```([a-zA-Z0-9_+-]*)\\n?([\\s\\S]*?)```")
    private val TOKEN_REGEX = Regex(
        "(`[^`\\n]+`|\\[[^\\]\\n]+]\\(https?://[^)\\s]+\\)|https?://[^\\s)<>]+|\\*\\*[^*\\n]+?\\*\\*|__[^_\\n]+?__|\\*[^*\\n]+?\\*)"
    )
    private val TABLE_SEP_REGEX = Regex("^\\s*\\|?(?:\\s*:?-{2,}:?\\s*\\|)+\\s*:?-{2,}:?\\s*\\|?\\s*$")

    private val spanCache = object : LinkedHashMap<String, CharSequence>(MAX_CACHE_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CharSequence>?): Boolean {
            return size > MAX_CACHE_ENTRIES
        }
    }

    private data class Palette(
        val codeBg: Int,
        val coral: Int,
        val cream: Int,
        val muted: Int,
        val plain: Int,
        val string: Int,
        val number: Int,
        val func: Int,
        val attr: Int,
        val del: Int
    )

    private fun paletteFor(isNightMode: Boolean): Palette = if (isNightMode) {
        Palette(
            NIGHT_CODE_BG, NIGHT_CORAL, NIGHT_CREAM, NIGHT_MUTED, NIGHT_PLAIN,
            NIGHT_STRING, NIGHT_NUMBER, NIGHT_FUNC, NIGHT_ATTR, NIGHT_DEL
        )
    } else {
        Palette(
            DAY_CODE_BG, DAY_CORAL, DAY_CREAM, DAY_MUTED, DAY_PLAIN,
            DAY_STRING, DAY_NUMBER, DAY_FUNC, DAY_ATTR, DAY_DEL
        )
    }

    fun formatCode(code: String, lang: String, isNightMode: Boolean = true): CharSequence {
        val pal = paletteFor(isNightMode)
        val sb = SpannableStringBuilder()
        for (tok in MarkdownBlockParser.tokenizeCode(code, lang)) {
            val start = sb.length
            sb.append(tok.text)
            val color = when (tok.kind) {
                CodeTokenKind.PLAIN -> pal.plain
                CodeTokenKind.KEYWORD -> pal.coral
                CodeTokenKind.TYPE -> pal.cream
                CodeTokenKind.STRING -> pal.string
                CodeTokenKind.NUMBER -> pal.number
                CodeTokenKind.COMMENT -> pal.muted
                CodeTokenKind.FUNCTION -> pal.func
                CodeTokenKind.ATTRIBUTE -> pal.attr
                CodeTokenKind.DIFF_ADD -> pal.string
                CodeTokenKind.DIFF_DEL -> pal.del
                CodeTokenKind.DIFF_META -> pal.func
            }
            sb.setSpan(ForegroundColorSpan(color), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (tok.kind == CodeTokenKind.KEYWORD || tok.kind == CodeTokenKind.DIFF_META) {
                sb.setSpan(StyleSpan(Typeface.BOLD), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            } else if (tok.kind == CodeTokenKind.COMMENT) {
                sb.setSpan(StyleSpan(Typeface.ITALIC), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        return sb
    }

    fun format(raw: String, isUserBubble: Boolean, isNightMode: Boolean = true): CharSequence {
        if (raw.isBlank() || isUserBubble) return raw
        val normalized = MarkdownBlockParser.formatLatexSymbols(raw)
        val allowInline = normalized.length <= 80_000

        val key = "${if (isNightMode) "N" else "D"}:${if (normalized.length <= 24_000) normalized else "${normalized.length}:${normalized.hashCode()}"}"
        synchronized(spanCache) {
            spanCache[key]?.let { return it }
        }

        val pal = paletteFor(isNightMode)
        val sb = SpannableStringBuilder()
        var lastIdx = 0

        for (match in FENCE_REGEX.findAll(normalized)) {
            if (match.range.first > lastIdx) {
                appendProse(sb, normalized.substring(lastIdx, match.range.first), pal, allowInline)
            }
            val lang = match.groupValues[1].ifBlank { "code" }
            val codeBody = match.groupValues[2].trimEnd()
            appendCodeBlock(sb, lang, codeBody, pal, isNightMode)
            lastIdx = match.range.last + 1
        }

        if (lastIdx < normalized.length) {
            appendProse(sb, normalized.substring(lastIdx), pal, allowInline)
        }

        synchronized(spanCache) {
            spanCache[key] = sb
        }
        return sb
    }

    private fun appendCodeBlock(
        sb: SpannableStringBuilder,
        lang: String,
        code: String,
        pal: Palette,
        isNightMode: Boolean
    ) {
        if (sb.isNotEmpty() && !sb.endsWith("\n")) sb.append("\n")
        val headerStart = sb.length
        sb.append("[$lang]\n")
        sb.setSpan(ForegroundColorSpan(pal.muted), headerStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.setSpan(RelativeSizeSpan(0.82f), headerStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)

        val codeStart = sb.length
        sb.append(formatCode(code, lang, isNightMode)).append("\n")
        sb.setSpan(TypefaceSpan("monospace"), codeStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.setSpan(BackgroundColorSpan(pal.codeBg), codeStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.setSpan(RelativeSizeSpan(0.88f), codeStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    private fun appendProse(sb: SpannableStringBuilder, text: String, pal: Palette, allowInline: Boolean) {
        val lines = text.lines()
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val trimmed = line.trimStart()

            if (i + 1 < lines.size && isPipeRow(trimmed) && TABLE_SEP_REGEX.matches(lines[i + 1])) {
                val tableRows = mutableListOf<List<String>>()
                tableRows.add(parseTableCells(trimmed))
                var rowIdx = i + 2
                while (rowIdx < lines.size && isPipeRow(lines[rowIdx].trimStart())) {
                    tableRows.add(parseTableCells(lines[rowIdx].trimStart()))
                    rowIdx++
                }
                appendFormattedTable(sb, tableRows, pal)
                if (rowIdx < lines.size) sb.append("\n")
                i = rowIdx
                continue
            }

            when {
                trimmed.startsWith("### ") -> appendHeading(sb, trimmed.removePrefix("### "), 1.08f, pal, allowInline)
                trimmed.startsWith("## ") -> appendHeading(sb, trimmed.removePrefix("## "), 1.15f, pal, allowInline)
                trimmed.startsWith("# ") -> appendHeading(sb, trimmed.removePrefix("# "), 1.22f, pal, allowInline)
                trimmed.startsWith("> ") -> {
                    val start = sb.length
                    appendInlineOrPlain(sb, "│ ${trimmed.removePrefix("> ")}", pal, allowInline)
                    sb.setSpan(StyleSpan(Typeface.ITALIC), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sb.setSpan(ForegroundColorSpan(pal.muted), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                trimmed.startsWith("- ") || trimmed.startsWith("* ") -> {
                    appendInlineOrPlain(sb, "• ${trimmed.drop(2)}", pal, allowInline)
                }
                else -> appendInlineOrPlain(sb, line, pal, allowInline)
            }
            if (i < lines.lastIndex) sb.append("\n")
            i++
        }
    }

    private fun appendInlineOrPlain(sb: SpannableStringBuilder, line: String, pal: Palette, allowInline: Boolean) {
        if (allowInline) appendInline(sb, line, pal) else sb.append(line)
    }

    private fun isPipeRow(trimmed: String): Boolean {
        return trimmed.startsWith("|") && trimmed.count { it == '|' } >= 2
    }

    private fun parseTableCells(row: String): List<String> {
        val rawCells = row.trim().trim('|').split('|')
        return rawCells.map { it.trim().replace("**", "").replace("`", "") }
    }

    private fun appendFormattedTable(sb: SpannableStringBuilder, rows: List<List<String>>, pal: Palette) {
        if (rows.isEmpty()) return
        if (sb.isNotEmpty() && !sb.endsWith("\n")) sb.append("\n")
        val colCount = rows.maxOf { it.size }.coerceAtLeast(1)
        val widths = IntArray(colCount) { col ->
            rows.maxOf { r -> r.getOrElse(col) { "" }.length }.coerceAtMost(24).coerceAtLeast(3)
        }

        val blockStart = sb.length
        rows.forEachIndexed { rIdx, row ->
            val lineStart = sb.length
            val formatted = (0 until colCount).joinToString("  ") { col ->
                val cell = row.getOrElse(col) { "" }
                val clipped = if (cell.length > 24) cell.take(21) + "..." else cell
                clipped.padEnd(widths[col])
            }
            sb.append(formatted).append("\n")
            if (rIdx == 0) {
                sb.setSpan(StyleSpan(Typeface.BOLD), lineStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.setSpan(ForegroundColorSpan(pal.coral), lineStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                val sepLine = widths.joinToString("  ") { "─".repeat(it) } + "\n"
                val sepStart = sb.length
                sb.append(sepLine)
                sb.setSpan(ForegroundColorSpan(pal.muted), sepStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            } else {
                sb.setSpan(ForegroundColorSpan(pal.plain), lineStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        sb.setSpan(TypefaceSpan("monospace"), blockStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.setSpan(BackgroundColorSpan(pal.codeBg), blockStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.setSpan(RelativeSizeSpan(0.84f), blockStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    private fun appendHeading(sb: SpannableStringBuilder, heading: String, scale: Float, pal: Palette, allowInline: Boolean) {
        val start = sb.length
        appendInlineOrPlain(sb, heading, pal, allowInline)
        sb.setSpan(StyleSpan(Typeface.BOLD), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.setSpan(RelativeSizeSpan(scale), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.setSpan(ForegroundColorSpan(pal.coral), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    private fun isSafeHttpUrl(url: String): Boolean {
        val lower = url.trim().lowercase()
        return lower.startsWith("https://") || lower.startsWith("http://")
    }

    private fun appendInline(sb: SpannableStringBuilder, line: String, pal: Palette) {
        var cursor = 0
        for (m in TOKEN_REGEX.findAll(line)) {
            if (m.range.first > cursor) {
                sb.append(line.substring(cursor, m.range.first))
            }
            val tok = m.value
            val start = sb.length
            when {
                tok.startsWith("`") && tok.endsWith("`") && tok.length >= 2 -> {
                    sb.append(tok.substring(1, tok.length - 1))
                    sb.setSpan(TypefaceSpan("monospace"), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sb.setSpan(ForegroundColorSpan(pal.coral), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sb.setSpan(BackgroundColorSpan(pal.codeBg), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                tok.startsWith("[") && tok.contains("](") && tok.endsWith(")") -> {
                    val mid = tok.indexOf("](")
                    val label = tok.substring(1, mid)
                    val href = tok.substring(mid + 2, tok.length - 1)
                    if (isSafeHttpUrl(href)) {
                        sb.append(label)
                        sb.setSpan(URLSpan(href), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        sb.setSpan(ForegroundColorSpan(pal.coral), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        sb.setSpan(UnderlineSpan(), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    } else {
                        sb.append(tok)
                    }
                }
                isSafeHttpUrl(tok) -> {
                    val cleanUrl = tok.trimEnd('.', ',', ';', '!', '?')
                    val trailing = tok.substring(cleanUrl.length)
                    sb.append(cleanUrl)
                    sb.setSpan(URLSpan(cleanUrl), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sb.setSpan(ForegroundColorSpan(pal.coral), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sb.setSpan(UnderlineSpan(), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    if (trailing.isNotEmpty()) sb.append(trailing)
                }
                (tok.startsWith("**") && tok.endsWith("**")) || (tok.startsWith("__") && tok.endsWith("__")) -> {
                    sb.append(tok.substring(2, tok.length - 2))
                    sb.setSpan(StyleSpan(Typeface.BOLD), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                tok.startsWith("*") && tok.endsWith("*") && tok.length > 2 -> {
                    sb.append(tok.substring(1, tok.length - 1))
                    sb.setSpan(StyleSpan(Typeface.ITALIC), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                else -> sb.append(tok)
            }
            cursor = m.range.last + 1
        }
        if (cursor < line.length) {
            sb.append(line.substring(cursor))
        }
    }
}
