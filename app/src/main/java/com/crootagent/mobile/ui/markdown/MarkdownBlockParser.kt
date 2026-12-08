package com.crootagent.mobile.ui.markdown

sealed class MarkdownBlock {
    data class ProseBlock(val text: String) : MarkdownBlock()
    data class CodeBlock(val lang: String, val code: String) : MarkdownBlock()
    data class TableBlock(val headers: List<String>, val rows: List<List<String>>) : MarkdownBlock()
}

enum class CodeTokenKind {
    PLAIN,
    KEYWORD,
    TYPE,
    STRING,
    NUMBER,
    COMMENT,
    FUNCTION,
    ATTRIBUTE,
    DIFF_ADD,
    DIFF_DEL,
    DIFF_META
}

data class CodeToken(val kind: CodeTokenKind, val text: String)

object MarkdownBlockParser {

    private val FENCE_REGEX = Regex("```([a-zA-Z0-9_+-]*)\\n?([\\s\\S]*?)```")
    private val TABLE_SEP_REGEX = Regex("^\\s*\\|?(?:\\s*:?-{2,}:?\\s*\\|)+\\s*:?-{2,}:?\\s*\\|?\\s*$")

    private val GENERIC_KEYWORDS = setOf(
        "fn", "let", "mut", "pub", "struct", "enum", "impl", "trait", "use", "mod", "match",
        "if", "else", "for", "while", "loop", "return", "async", "await", "const", "static",
        "type", "where", "self", "Self", "true", "false", "None", "Some", "Ok", "Err",
        "fun", "val", "var", "class", "object", "data", "sealed", "override", "suspend",
        "when", "package", "import", "private", "protected", "public", "internal", "null",
        "function", "export", "from", "default", "try", "catch", "finally", "throw", "new",
        "def", "elif", "except", "pass", "with", "yield", "lambda", "True", "False", "in",
        "interface", "extends", "implements", "void", "int", "boolean", "bool", "string"
    )

    private val SQL_KEYWORDS = setOf(
        "SELECT", "FROM", "WHERE", "INSERT", "INTO", "VALUES", "UPDATE", "SET", "DELETE",
        "CREATE", "ALTER", "DROP", "TABLE", "JOIN", "LEFT", "RIGHT", "INNER", "ON", "AS",
        "AND", "OR", "NOT", "NULL", "ORDER", "BY", "GROUP", "HAVING", "LIMIT", "DISTINCT"
    )

    private val LATEX_REPLACEMENTS = listOf(
        "\\alpha" to "α", "\\beta" to "β", "\\gamma" to "γ", "\\delta" to "δ",
        "\\epsilon" to "ε", "\\theta" to "θ", "\\lambda" to "λ", "\\mu" to "μ",
        "\\pi" to "π", "\\sigma" to "σ", "\\tau" to "τ", "\\phi" to "φ", "\\omega" to "ω",
        "\\Delta" to "Δ", "\\Sigma" to "Σ", "\\Omega" to "Ω", "\\Pi" to "Π",
        "\\times" to "×", "\\cdot" to "·", "\\div" to "÷", "\\pm" to "±",
        "\\leq" to "≤", "\\le" to "≤", "\\geq" to "≥", "\\ge" to "≥", "\\neq" to "≠",
        "\\approx" to "≈", "\\equiv" to "≡", "\\infty" to "∞", "\\sum" to "∑",
        "\\prod" to "∏", "\\int" to "∫", "\\partial" to "∂", "\\nabla" to "∇",
        "\\rightarrow" to "→", "\\to" to "→", "\\leftarrow" to "←",
        "\\Rightarrow" to "⇒", "\\iff" to "⇔", "\\in" to "∈", "\\notin" to "∉",
        "\\subset" to "⊂", "\\cup" to "∪", "\\cap" to "∩", "\\forall" to "∀", "\\exists" to "∃"
    )

    private val FRAC_REGEX = Regex("\\\\frac\\{([^{}]+)\\}\\{([^{}]+)\\}")
    private val SQRT_REGEX = Regex("\\\\sqrt\\{([^{}]+)\\}")
    private val DISPLAY_MATH_REGEX = Regex("\\$\\$([\\s\\S]+?)\\$\\$|\\\\\\[([\\s\\S]+?)\\\\\\]")
    private val INLINE_MATH_REGEX = Regex("\\\\\\(([^\\n]+?)\\\\\\)|(?<!\\\\)\\$(?!\\s)((?:\\\\\\$|[^$\\n])+?)(?<!\\s)\\$")

    fun hasStructuredBlocks(raw: String): Boolean {
        if (raw.contains("```")) return true
        val lines = raw.lines()
        for (i in 0 until lines.size - 1) {
            if (isPipeRow(lines[i].trim()) && TABLE_SEP_REGEX.matches(lines[i + 1])) {
                return true
            }
        }
        return false
    }

    fun parse(raw: String): List<MarkdownBlock> {
        if (raw.isEmpty()) return emptyList()
        val blocks = mutableListOf<MarkdownBlock>()
        var lastIdx = 0

        for (match in FENCE_REGEX.findAll(raw)) {
            if (match.range.first > lastIdx) {
                parseProseAndTables(raw.substring(lastIdx, match.range.first), blocks)
            }
            val lang = match.groupValues[1].ifBlank { "code" }
            val code = match.groupValues[2].trimEnd('\n')
            blocks.add(MarkdownBlock.CodeBlock(lang, code))
            lastIdx = match.range.last + 1
        }

        if (lastIdx < raw.length) {
            parseProseAndTables(raw.substring(lastIdx), blocks)
        }
        return blocks
    }

    private fun parseProseAndTables(text: String, out: MutableList<MarkdownBlock>) {
        val lines = text.lines()
        val proseBuf = StringBuilder()
        var i = 0

        fun flushProse() {
            val cleaned = proseBuf.toString().trim('\n')
            if (cleaned.isNotBlank()) {
                out.add(MarkdownBlock.ProseBlock(cleaned))
            }
            proseBuf.clear()
        }

        while (i < lines.size) {
            val line = lines[i]
            if (i + 1 < lines.size && isPipeRow(line.trim()) && TABLE_SEP_REGEX.matches(lines[i + 1])) {
                flushProse()
                val headers = parseTableCells(line)
                val rows = mutableListOf<List<String>>()
                var r = i + 2
                while (r < lines.size && isPipeRow(lines[r].trim())) {
                    rows.add(parseTableCells(lines[r]))
                    r++
                }
                out.add(MarkdownBlock.TableBlock(headers, rows))
                i = r
                continue
            }
            if (proseBuf.isNotEmpty()) proseBuf.append('\n')
            proseBuf.append(line)
            i++
        }
        flushProse()
    }

    private fun isPipeRow(trimmed: String): Boolean {
        return trimmed.contains('|') && trimmed.count { it == '|' } >= 2
    }

    private fun parseTableCells(row: String): List<String> {
        var trimmed = row.trim()
        if (trimmed.startsWith('|')) trimmed = trimmed.substring(1)
        if (trimmed.endsWith('|')) trimmed = trimmed.substring(0, trimmed.length - 1)
        return trimmed.split('|').map { it.trim() }
    }

    fun formatLatexSymbols(raw: String): String {
        if (!raw.contains('$') && !raw.contains("\\(") && !raw.contains("\\[")) return raw
        var out = DISPLAY_MATH_REGEX.replace(raw) { m ->
            val inner = (m.groupValues[1].ifEmpty { m.groupValues[2] }).trim()
            if (inner.isEmpty()) m.value else "\n${prettyMathExpr(inner)}\n"
        }
        out = INLINE_MATH_REGEX.replace(out) { m ->
            val inner = (m.groupValues[1].ifEmpty { m.groupValues[2] }).trim()
            // Do not convert plain currency like $100
            if (inner.isEmpty() || inner.all { it.isDigit() || it == ',' || it == '.' || it == ' ' }) {
                m.value
            } else {
                prettyMathExpr(inner)
            }
        }
        return out
    }

    private fun prettyMathExpr(expr: String): String {
        var s = expr
        repeat(3) {
            s = FRAC_REGEX.replace(s) { "(${it.groupValues[1]})/(${it.groupValues[2]})" }
            s = SQRT_REGEX.replace(s) { "√(${it.groupValues[1]})" }
        }
        for ((tex, uni) in LATEX_REPLACEMENTS) {
            s = s.replace(tex, uni)
        }
        s = s.replace("^2", "²").replace("^3", "³").replace("^n", "ⁿ").replace("^{-1}", "⁻¹")
        s = s.replace("\\text{", "").replace("\\mathrm{", "").replace("\\left", "").replace("\\right", "")
        return s.replace("{", "").replace("}", "").trim()
    }

    fun tokenizeCode(code: String, lang: String): List<CodeToken> {
        if (code.isEmpty()) return emptyList()
        if (code.length > 40_000) return listOf(CodeToken(CodeTokenKind.PLAIN, code))
        val l = lang.trim().lowercase()

        if (l == "diff" || l == "patch") {
            val out = mutableListOf<CodeToken>()
            val lines = code.split('\n')
            lines.forEachIndexed { idx, line ->
                val suffix = if (idx < lines.lastIndex) "\n" else ""
                val kind = when {
                    line.startsWith("+++") || line.startsWith("---") || line.startsWith("@@") -> CodeTokenKind.DIFF_META
                    line.startsWith("+") -> CodeTokenKind.DIFF_ADD
                    line.startsWith("-") -> CodeTokenKind.DIFF_DEL
                    else -> CodeTokenKind.PLAIN
                }
                out.add(CodeToken(kind, line + suffix))
            }
            return out
        }

        val isHashComment = l in setOf("python", "py", "bash", "sh", "zsh", "shell", "yaml", "yml", "toml", "ruby", "rb")
        val isSql = l in setOf("sql", "sqlite", "postgres", "mysql")
        val isJson = l in setOf("json", "jsonc")
        val isRust = l in setOf("rust", "rs")

        val tokens = mutableListOf<CodeToken>()
        fun push(kind: CodeTokenKind, text: String) {
            if (text.isEmpty()) return
            val last = tokens.lastOrNull()
            if (last != null && last.kind == kind) {
                tokens[tokens.lastIndex] = last.copy(text = last.text + text)
            } else {
                tokens.add(CodeToken(kind, text))
            }
        }

        val len = code.length
        var i = 0
        while (i < len) {
            val ch = code[i]
            val next = if (i + 1 < len) code[i + 1] else '\u0000'

            if ((!isHashComment && !isSql && ch == '/' && next == '/') ||
                (isHashComment && ch == '#') ||
                (isSql && ch == '-' && next == '-')
            ) {
                val nl = code.indexOf('\n', i)
                val end = if (nl == -1) len else nl
                push(CodeTokenKind.COMMENT, code.substring(i, end))
                i = end
                continue
            }

            if (!isHashComment && ch == '/' && next == '*') {
                val close = code.indexOf("*/", i + 2)
                val end = if (close == -1) len else close + 2
                push(CodeTokenKind.COMMENT, code.substring(i, end))
                i = end
                continue
            }

            if (ch == '"' || ch == '\'' || (ch == '`' && !isRust)) {
                if (isRust && ch == '\'' && (next.isLetter() || next == '_') && (i + 2 >= len || code[i + 2] != '\'')) {
                    var end = i + 2
                    while (end < len && (code[end].isLetterOrDigit() || code[end] == '_')) end++
                    push(CodeTokenKind.TYPE, code.substring(i, end))
                    i = end
                    continue
                }
                val quote = ch
                var end = i + 1
                while (end < len) {
                    if (code[end] == '\\') {
                        end = (end + 2).coerceAtMost(len)
                        continue
                    }
                    if (code[end] == quote) {
                        end++
                        break
                    }
                    if (code[end] == '\n' && quote != '`') break
                    end++
                }
                val tok = code.substring(i, end)
                val kind = if (isJson && quote == '"') {
                    var look = end
                    while (look < len && (code[look] == ' ' || code[look] == '\t')) look++
                    if (look < len && code[look] == ':') CodeTokenKind.ATTRIBUTE else CodeTokenKind.STRING
                } else {
                    CodeTokenKind.STRING
                }
                push(kind, tok)
                i = end
                continue
            }

            if (ch == '@' && (next.isLetter() || next == '_')) {
                var end = i + 2
                while (end < len && (code[end].isLetterOrDigit() || code[end] == '_' || code[end] == '.')) end++
                push(CodeTokenKind.ATTRIBUTE, code.substring(i, end))
                i = end
                continue
            }

            if (ch.isDigit() && (i == 0 || !(code[i - 1].isLetterOrDigit() || code[i - 1] == '_'))) {
                var end = i + 1
                while (end < len && (code[end].isLetterOrDigit() || code[end] == '.' || code[end] == '_')) end++
                push(CodeTokenKind.NUMBER, code.substring(i, end))
                i = end
                continue
            }

            if (ch.isLetter() || ch == '_') {
                var end = i + 1
                while (end < len && (code[end].isLetterOrDigit() || code[end] == '_')) end++
                val word = code.substring(i, end)
                val isKw = when {
                    isJson -> word == "true" || word == "false" || word == "null"
                    isSql -> SQL_KEYWORDS.contains(word.uppercase())
                    else -> GENERIC_KEYWORDS.contains(word)
                }
                when {
                    isKw -> push(CodeTokenKind.KEYWORD, word)
                    isRust && end < len && code[end] == '!' -> {
                        push(CodeTokenKind.FUNCTION, "$word!")
                        end++
                    }
                    end < len && code[end] == '(' -> push(CodeTokenKind.FUNCTION, word)
                    word.length > 1 && word[0].isUpperCase() -> push(CodeTokenKind.TYPE, word)
                    else -> push(CodeTokenKind.PLAIN, word)
                }
                i = end
                continue
            }

            push(CodeTokenKind.PLAIN, ch.toString())
            i++
        }

        return tokens
    }
}
