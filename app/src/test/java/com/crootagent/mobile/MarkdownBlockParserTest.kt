package com.crootagent.mobile

import com.crootagent.mobile.ui.markdown.CodeTokenKind
import com.crootagent.mobile.ui.markdown.MarkdownBlock
import com.crootagent.mobile.ui.markdown.MarkdownBlockParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownBlockParserTest {

    @Test
    fun parsesProseCodeAndUntruncatedTableBlocks() {
        val sample = """
            Penjelasan singkat:

            ```kotlin
            fun greet(name: String): String {
                return "Halo ${'$'}name"
            }
            ```

            | Nama Kolom Panjang | Keterangan Detail Lebih Dari 24 Karakter |
            | --- | --- |
            | Lontar Android | Mendukung tabel scroll horizontal penuh |
            | Lontar Web | Mendukung KaTeX dan Mermaid |
        """.trimIndent()

        assertTrue(MarkdownBlockParser.hasStructuredBlocks(sample))
        val blocks = MarkdownBlockParser.parse(sample)
        assertEquals(3, blocks.size)

        assertTrue(blocks[0] is MarkdownBlock.ProseBlock)
        val codeBlock = blocks[1] as MarkdownBlock.CodeBlock
        assertEquals("kotlin", codeBlock.lang)
        assertTrue(codeBlock.code.contains("fun greet"))

        val tableBlock = blocks[2] as MarkdownBlock.TableBlock
        assertEquals(listOf("Nama Kolom Panjang", "Keterangan Detail Lebih Dari 24 Karakter"), tableBlock.headers)
        assertEquals(2, tableBlock.rows.size)
        assertEquals("Mendukung tabel scroll horizontal penuh", tableBlock.rows[0][1])
    }

    @Test
    fun tokenizesCodeSyntaxAndFormatsLatexWhilePreservingCurrency() {
        val src = "pub fn main() { let x = 42; // ok }"
        val tokens = MarkdownBlockParser.tokenizeCode(src, "rust")
        assertEquals(src, tokens.joinToString("") { it.text })
        assertTrue(tokens.any { it.kind == CodeTokenKind.KEYWORD && it.text == "pub" })
        assertTrue(tokens.any { it.kind == CodeTokenKind.NUMBER && it.text == "42" })
        assertTrue(tokens.any { it.kind == CodeTokenKind.COMMENT && it.text.contains("// ok") })

        val mathOut = MarkdownBlockParser.formatLatexSymbols("Luas: \$\\pi r^2\$ dan harga \$100 serta \$\\frac{a}{b}\$")
        assertTrue(mathOut.contains("π"))
        assertTrue(mathOut.contains("r²"))
        assertTrue(mathOut.contains("(a)/(b)"))
        assertTrue(mathOut.contains("\$100"))
        assertFalse(MarkdownBlockParser.hasStructuredBlocks("Pesan biasa tanpa kode atau tabel."))
    }
}
