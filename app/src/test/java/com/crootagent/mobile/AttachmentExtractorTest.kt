package com.crootagent.mobile

import com.crootagent.mobile.data.attachments.AttachmentExtractor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class AttachmentExtractorTest {

    private fun buildZip(entries: List<Pair<String, ByteArray>>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            for ((name, data) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(data)
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    @Test
    fun extractsDocxPptxXlsxAndEpubCleanly() {
        val docx = buildZip(
            listOf(
                "word/document.xml" to "<w:document><w:body><w:p><w:r><w:t>Laporan Proyek Lontar &amp; Evaluasi</w:t></w:r></w:p></w:body></w:document>".toByteArray()
            )
        )
        val docxText = AttachmentExtractor.extractDocxText(docx)
        assertTrue(docxText.contains("Laporan Proyek Lontar & Evaluasi"))

        val pptx = buildZip(
            listOf(
                "ppt/slides/slide1.xml" to "<p:sld><a:t>Slide Pembuka</a:t><a:t>Ekosistem Lontar</a:t></p:sld>".toByteArray(),
                "ppt/slides/slide2.xml" to "<p:sld><a:t>Auto Failover 429</a:t></p:sld>".toByteArray()
            )
        )
        val pptxText = AttachmentExtractor.extractPptxText(pptx)
        assertTrue(pptxText.contains("[Slide 1]"))
        assertTrue(pptxText.contains("Ekosistem Lontar"))
        assertTrue(pptxText.contains("[Slide 2]"))
        assertTrue(pptxText.contains("Auto Failover 429"))

        val xlsx = buildZip(
            listOf(
                "xl/sharedStrings.xml" to "<sst><si><t>Modul</t></si><si><t>LinePct</t></si><si><t>db.rs</t></si></sst>".toByteArray(),
                "xl/worksheets/sheet1.xml" to "<worksheet><sheetData><row><c t=\"s\"><v>0</v></c><c t=\"s\"><v>1</v></c></row><row><c t=\"s\"><v>2</v></c><c><v>93.10</v></c></row></sheetData></worksheet>".toByteArray()
            )
        )
        val xlsxText = AttachmentExtractor.extractXlsxText(xlsx)
        assertTrue(xlsxText.contains("[Sheet 1]"))
        assertTrue(xlsxText.contains("Modul\tLinePct"))
        assertTrue(xlsxText.contains("db.rs\t93.10"))

        val epub = buildZip(
            listOf(
                "OEBPS/ch1.xhtml" to "<html><body><h1>Bab 1</h1><p>Naskah Digital Lontar.</p><script>evil()</script></body></html>".toByteArray()
            )
        )
        val epubText = AttachmentExtractor.extractEpubText(epub)
        assertTrue(epubText.contains("[Bab 1]"))
        assertTrue(epubText.contains("Naskah Digital Lontar."))
        assertFalse(epubText.contains("evil()"))
    }

    @Test
    fun safeZipBlocksSensitiveFilesTraversalAndNestedArchives() {
        val zip = buildZip(
            listOf(
                "docs/catatan.txt" to "Catatan aman untuk dianalisis.".toByteArray(),
                ".env" to "OPENAI_API_KEY=sk-secret-must-not-leak".toByteArray(),
                "../escape.txt" to "path_traversal_must_block".toByteArray(),
                "keys/id_rsa" to "PRIVATE_KEY_BLOCKED".toByteArray(),
                "nested.zip" to byteArrayOf(0x50, 0x4b, 0x03, 0x04),
                "bin/raw.exe" to byteArrayOf(0x00, 0x01, 0x02, 0x03)
            )
        )
        val out = AttachmentExtractor.extractSafeZipArchive(zip)
        assertTrue(out.contains("Catatan aman untuk dianalisis."))
        assertFalse(out.contains("sk-secret-must-not-leak"))
        assertFalse(out.contains("path_traversal_must_block"))
        assertFalse(out.contains("PRIVATE_KEY_BLOCKED"))
        assertTrue(out.contains("4 diblokir"))
    }

    @Test
    fun extractsPrintableFallbackFromLegacyBinaryDoc() {
        val raw = byteArrayOf(0xD0.toByte(), 0xCF.toByte(), 0x11, 0xE0.toByte(), 0x00, 0x00) +
            "Dokumen proyek lama Lontar v4".toByteArray() +
            byteArrayOf(0x00, 0x01, 0x02)
        val out = AttachmentExtractor.extractLegacyBinaryText(raw, "doc")
        assertTrue(out.contains("Dokumen proyek lama Lontar v4"))
    }

    @Test
    fun preservesXlsxEmptyColumnPositionsAndJoinsMultiRunInlineStrings() {
        val xlsx = buildZip(
            listOf(
                "xl/sharedStrings.xml" to "<sst><si><t>Alpha</t></si><si><t>Gamma</t></si></sst>".toByteArray(),
                "xl/worksheets/sheet1.xml" to (
                    "<worksheet><sheetData>" +
                        "<row r=\"1\"><c r=\"A1\" t=\"s\"><v>0</v></c><c r=\"C1\" t=\"s\"><v>1</v></c></row>" +
                        "<row r=\"2\"><c r=\"A2\" t=\"inlineStr\"><is><r><t>Halo </t></r><r><t>Lontar</t></r></is></c><c r=\"B2\"><v>42</v></c></row>" +
                    "</sheetData></worksheet>"
                    ).toByteArray()
            )
        )
        val out = AttachmentExtractor.extractXlsxText(xlsx)
        assertTrue("Expected column B empty tab preserved, got:\n$out", out.contains("Alpha\t\tGamma"))
        assertTrue("Expected joined inline runs, got:\n$out", out.contains("Halo Lontar\t42"))
    }

    @Test
    fun extractsSelectableTextFromPdfAndReturnsEmptyForBlankPdf() {
        fun buildMinimalPdf(contentStream: String): ByteArray {
            val streamBytes = contentStream.toByteArray(Charsets.ISO_8859_1)
            val objs = listOf(
                "1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n",
                "2 0 obj\n<< /Type /Pages /Kids [3 0 R] /Count 1 >>\nendobj\n",
                "3 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Resources << /Font << /F1 4 0 R >> >> /Contents 5 0 R >>\nendobj\n",
                "4 0 obj\n<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>\nendobj\n",
                "5 0 obj\n<< /Length ${streamBytes.size} >>\nstream\n$contentStream\nendstream\nendobj\n"
            )
            val sb = StringBuilder("%PDF-1.4\n")
            val offsets = mutableListOf<Int>()
            for (o in objs) {
                offsets += sb.length
                sb.append(o)
            }
            val xrefPos = sb.length
            sb.append("xref\n0 ${objs.size + 1}\n")
            sb.append("0000000000 65535 f \n")
            for (off in offsets) {
                sb.append(String.format(java.util.Locale.US, "%010d 00000 n \n", off))
            }
            sb.append("trailer\n<< /Size ${objs.size + 1} /Root 1 0 R >>\nstartxref\n$xrefPos\n%%EOF")
            return sb.toString().toByteArray(Charsets.ISO_8859_1)
        }

        val textPdf = buildMinimalPdf("BT /F1 12 Tf 72 720 Td (Laporan Proyek Lontar Native PDF Extractor) Tj ET")
        val extracted = AttachmentExtractor.extractPdfText(textPdf)
        assertTrue("Expected PDF text extracted, got: '$extracted'", extracted.contains("Laporan Proyek Lontar Native PDF Extractor"))
        assertTrue(extracted.contains("--- Halaman 1/1 ---"))

        val blankPdf = buildMinimalPdf("")
        assertEquals("", AttachmentExtractor.extractPdfText(blankPdf))
    }
}
