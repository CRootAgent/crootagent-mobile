package com.crootagent.mobile.data.attachments

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import com.crootagent.mobile.data.model.ChatAttachment
import java.io.ByteArrayOutputStream
import java.util.Base64
import kotlin.math.min

object AndroidAttachmentReader {

    fun queryDisplayName(resolver: ContentResolver, uri: Uri): String {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) {
                    val name = cursor.getString(idx)
                    if (!name.isNullOrBlank()) return name
                }
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "berkas"
    }

    fun readUriAsAttachments(resolver: ContentResolver, uri: Uri): List<ChatAttachment> {
        val name = queryDisplayName(resolver, uri)
        val ext = name.substringAfterLast('.', "").lowercase()
        val mime = resolver.getType(uri)?.lowercase().orEmpty()

        if (AttachmentExtractor.TEXT_EXTENSIONS.contains(ext) || mime.startsWith("text/") || mime == "image/svg+xml") {
            val bytes = resolver.openInputStream(uri)?.use {
                AttachmentExtractor.readBoundedBytes(it, AttachmentExtractor.MAX_TEXT_BYTES, name)
            } ?: throw IllegalArgumentException("Gagal membuka berkas '$name'.")
            return listOf(
                ChatAttachment(
                    kind = "text",
                    name = name,
                    sizeBytes = bytes.size.toLong(),
                    textContent = bytes.toString(Charsets.UTF_8)
                )
            )
        }

        if (ext == "docx" || mime == "application/vnd.openxmlformats-officedocument.wordprocessingml.document") {
            val bytes = resolver.openInputStream(uri)?.use {
                AttachmentExtractor.readBoundedBytes(it, AttachmentExtractor.MAX_DOCX_BYTES, name)
            } ?: throw IllegalArgumentException("Gagal membuka berkas '$name'.")
            val extracted = AttachmentExtractor.extractDocxText(bytes)
            return listOf(
                ChatAttachment(
                    kind = "docx",
                    name = name,
                    sizeBytes = bytes.size.toLong(),
                    textContent = extracted
                )
            )
        }

        if (ext == "pptx" || mime == "application/vnd.openxmlformats-officedocument.presentationml.presentation") {
            val bytes = resolver.openInputStream(uri)?.use {
                AttachmentExtractor.readBoundedBytes(it, AttachmentExtractor.MAX_DOCX_BYTES, name)
            } ?: throw IllegalArgumentException("Gagal membuka berkas '$name'.")
            return listOf(
                ChatAttachment(
                    kind = "text",
                    name = name,
                    sizeBytes = bytes.size.toLong(),
                    textContent = AttachmentExtractor.extractPptxText(bytes)
                )
            )
        }

        if (ext == "xlsx" || mime == "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet") {
            val bytes = resolver.openInputStream(uri)?.use {
                AttachmentExtractor.readBoundedBytes(it, AttachmentExtractor.MAX_DOCX_BYTES, name)
            } ?: throw IllegalArgumentException("Gagal membuka berkas '$name'.")
            return listOf(
                ChatAttachment(
                    kind = "text",
                    name = name,
                    sizeBytes = bytes.size.toLong(),
                    textContent = AttachmentExtractor.extractXlsxText(bytes)
                )
            )
        }

        if (ext == "epub" || mime == "application/epub+zip") {
            val bytes = resolver.openInputStream(uri)?.use {
                AttachmentExtractor.readBoundedBytes(it, AttachmentExtractor.MAX_DOCX_BYTES, name)
            } ?: throw IllegalArgumentException("Gagal membuka berkas '$name'.")
            return listOf(
                ChatAttachment(
                    kind = "text",
                    name = name,
                    sizeBytes = bytes.size.toLong(),
                    textContent = AttachmentExtractor.extractEpubText(bytes)
                )
            )
        }

        if (ext == "doc" || ext == "xls") {
            val bytes = resolver.openInputStream(uri)?.use {
                AttachmentExtractor.readBoundedBytes(it, AttachmentExtractor.MAX_DOCX_BYTES, name)
            } ?: throw IllegalArgumentException("Gagal membuka berkas '$name'.")
            return listOf(
                ChatAttachment(
                    kind = "text",
                    name = name,
                    sizeBytes = bytes.size.toLong(),
                    textContent = AttachmentExtractor.extractLegacyBinaryText(bytes, ext)
                )
            )
        }

        if (ext == "zip" || mime == "application/zip" || mime == "application/x-zip-compressed") {
            val bytes = resolver.openInputStream(uri)?.use {
                AttachmentExtractor.readBoundedBytes(it, AttachmentExtractor.MAX_DOCX_BYTES, name)
            } ?: throw IllegalArgumentException("Gagal membuka arsip '$name'.")
            return listOf(
                ChatAttachment(
                    kind = "text",
                    name = name,
                    sizeBytes = bytes.size.toLong(),
                    textContent = AttachmentExtractor.extractSafeZipArchive(bytes)
                )
            )
        }

        if (ext == "rar" || mime == "application/vnd.rar" || mime == "application/x-rar-compressed") {
            throw IllegalArgumentException(
                "Format .rar bersifat proprietary sehingga tidak didukung langsung di Android. Ekstrak dulu atau buka di Lontar CLI."
            )
        }

        val resolvedImageMime = AttachmentExtractor.IMAGE_MIME_BY_EXT[ext]
            ?: if (mime.startsWith("image/")) mime else null
        if (resolvedImageMime != null) {
            val rawBytes = resolver.openInputStream(uri)?.use {
                AttachmentExtractor.readBoundedBytes(it, AttachmentExtractor.MAX_IMAGE_BYTES, name)
            } ?: throw IllegalArgumentException("Gagal membuka gambar '$name'.")
            val (finalBytes, finalMime) = downscaleImageIfNeeded(rawBytes, resolvedImageMime)
            return listOf(
                ChatAttachment(
                    kind = "image",
                    name = name,
                    sizeBytes = rawBytes.size.toLong(),
                    mimeType = finalMime,
                    base64Data = Base64.getEncoder().encodeToString(finalBytes)
                )
            )
        }

        if (ext == "pdf" || mime == "application/pdf") {
            val pdfBytes = resolver.openInputStream(uri)?.use {
                AttachmentExtractor.readBoundedBytes(it, AttachmentExtractor.MAX_PDF_BYTES, name)
            }
            if (pdfBytes != null) {
                val extractedText = AttachmentExtractor.extractPdfText(pdfBytes)
                if (extractedText.isNotBlank()) {
                    return listOf(
                        ChatAttachment(
                            kind = "pdf",
                            name = name,
                            sizeBytes = pdfBytes.size.toLong(),
                            textContent = extractedText
                        )
                    )
                }
            }
            return renderPdfPagesAsAttachments(resolver, uri, name)
        }

        val resolvedAudioMime = when {
            mime.startsWith("audio/") -> mime
            AttachmentExtractor.AUDIO_MIME_BY_EXT.containsKey(ext) -> AttachmentExtractor.AUDIO_MIME_BY_EXT[ext]
            else -> null
        }
        if (resolvedAudioMime != null) {
            val bytes = resolver.openInputStream(uri)?.use {
                AttachmentExtractor.readBoundedBytes(it, AttachmentExtractor.MAX_AUDIO_BYTES, name)
            } ?: throw IllegalArgumentException("Gagal membuka berkas audio '$name'.")
            val durationMs = extractMediaDurationMs(resolver, uri)
            val format = when (ext) {
                "wav" -> "wav"
                "mp3" -> "mp3"
                else -> ext.ifBlank { "mp3" }
            }
            return listOf(
                ChatAttachment(
                    kind = "audio",
                    name = name,
                    sizeBytes = bytes.size.toLong(),
                    durationMs = durationMs,
                    audioFormat = format,
                    mimeType = resolvedAudioMime,
                    base64Data = Base64.getEncoder().encodeToString(bytes)
                )
            )
        }

        val resolvedVideoMime = when {
            mime.startsWith("video/") -> mime
            AttachmentExtractor.VIDEO_MIME_BY_EXT.containsKey(ext) -> AttachmentExtractor.VIDEO_MIME_BY_EXT[ext]
            else -> null
        }
        if (resolvedVideoMime != null) {
            val bytes = resolver.openInputStream(uri)?.use {
                AttachmentExtractor.readBoundedBytes(it, AttachmentExtractor.MAX_VIDEO_BYTES, name)
            } ?: throw IllegalArgumentException("Gagal membuka berkas video '$name'.")
            val durationMs = extractMediaDurationMs(resolver, uri)
            return listOf(
                ChatAttachment(
                    kind = "video",
                    name = name,
                    sizeBytes = bytes.size.toLong(),
                    durationMs = durationMs,
                    mimeType = resolvedVideoMime,
                    base64Data = Base64.getEncoder().encodeToString(bytes)
                )
            )
        }

        throw IllegalArgumentException(
            "Format '$name' belum didukung. Gunakan teks/kode, .docx, PDF, gambar, audio, atau video."
        )
    }

    private fun extractMediaDurationMs(resolver: ContentResolver, uri: Uri): Long {
        val retriever = MediaMetadataRetriever()
        return try {
            resolver.openFileDescriptor(uri, "r")?.use { pfd ->
                retriever.setDataSource(pfd.fileDescriptor)
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull() ?: 0L
            } ?: 0L
        } catch (_: Exception) {
            0L
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun downscaleImageIfNeeded(bytes: ByteArray, mimeType: String): Pair<ByteArray, String> {
        if (bytes.size <= 1_200_000) return bytes to mimeType
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
        if (maxDim <= 0) return bytes to mimeType

        var sampleSize = 1
        while (maxDim / sampleSize > 1600) {
            sampleSize *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return bytes to mimeType
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 85, out)
        bmp.recycle()
        return out.toByteArray() to "image/jpeg"
    }

    private fun renderPdfPagesAsAttachments(
        resolver: ContentResolver,
        uri: Uri,
        fileName: String
    ): List<ChatAttachment> {
        val pfd = resolver.openFileDescriptor(uri, "r")
            ?: throw IllegalArgumentException("Gagal membuka PDF '$fileName'.")
        val result = mutableListOf<ChatAttachment>()
        pfd.use { descriptor ->
            val statSize = descriptor.statSize
            if (statSize > AttachmentExtractor.MAX_PDF_BYTES) {
                throw IllegalArgumentException(
                    "PDF '$fileName' terlalu besar (maksimal ${AttachmentExtractor.MAX_PDF_BYTES / (1024 * 1024)} MB)."
                )
            }
            val renderer = PdfRenderer(descriptor)
            renderer.use { pdf ->
                val totalPages = pdf.pageCount
                val maxPages = min(totalPages, 8)
                if (maxPages == 0) {
                    throw IllegalArgumentException("PDF '$fileName' kosong.")
                }
                for (i in 0 until maxPages) {
                    pdf.openPage(i).use { page ->
                        val scale = if (page.width > 0) min(1280f / page.width.toFloat(), 2f) else 1.5f
                        val w = (page.width * scale).toInt().coerceAtLeast(1)
                        val h = (page.height * scale).toInt().coerceAtLeast(1)
                        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                        Canvas(bitmap).drawColor(Color.WHITE)
                        page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        val out = ByteArrayOutputStream()
                        bitmap.compress(Bitmap.CompressFormat.JPEG, 82, out)
                        bitmap.recycle()
                        val jpgBytes = out.toByteArray()
                        val label = if (totalPages > maxPages && i == maxPages - 1) {
                            "$fileName (hal ${i + 1}/$totalPages; hal ${maxPages + 1}..$totalPages dilewati)"
                        } else {
                            "$fileName (hal ${i + 1}/$totalPages)"
                        }
                        result.add(
                            ChatAttachment(
                                kind = "image",
                                name = label,
                                sizeBytes = jpgBytes.size.toLong(),
                                mimeType = "image/jpeg",
                                base64Data = Base64.getEncoder().encodeToString(jpgBytes)
                            )
                        )
                    }
                }
            }
        }
        return result
    }
}
