package com.omnidocs.app.docimport

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.omnidocs.app.ocr.OcrEngine
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import java.io.File
import java.io.FileOutputStream

/**
 * Converts PDF files to HTML and Markdown-structured plain text using Apache PDFBox,
 * with automatic Android [PdfRenderer] + [OcrEngine] fallback for scanned/image-only PDFs.
 */
class PdfDocumentConverter(
    private val ocrEngine: OcrEngine? = null
) : DocumentConverter {

    override val supportedMimeTypes = listOf(
        "application/pdf"
    )

    private var initialized = false

    private fun init(context: Context) {
        if (!initialized) {
            PDFBoxResourceLoader.init(context.applicationContext)
            initialized = true
        }
    }

    override suspend fun convert(context: Context, uri: Uri, fileName: String): ConversionOutcome {
        return try {
            init(context)

            val inputStream = context.contentResolver.openInputStream(uri)
                ?: return ConversionOutcome.Failure("Couldn't open \"$fileName\"")

            val pdfBytes = ImportStreamLimits.openBoundedStream(
                inputStream = inputStream,
                maxBytes = ImportStreamLimits.MAX_BINARY_IMPORT_BYTES,
                fileName = fileName
            ).use { it.readBytes() }

            var text = pdfBytes.inputStream().use { stream ->
                PDDocument.load(stream).use { document ->
                    if (document.numberOfPages > ImportStreamLimits.MAX_PDF_PAGES) {
                        throw ImportStreamLimits.ImportLimitExceededException(
                            "\"$fileName\" exceeds maximum page limit (${ImportStreamLimits.MAX_PDF_PAGES} pages)"
                        )
                    }
                    val stripper = PDFTextStripper().apply {
                        startPage = 1
                        endPage = ImportStreamLimits.MAX_PDF_PAGES
                    }
                    stripper.getText(document).take(ImportStreamLimits.MAX_TEXT_IMPORT_CHARS)
                }
            }

            // Scanned PDF fallback: if embedded text is missing/minimal, render pages
            // through PdfRenderer and run on-device ML Kit OCR.
            if (text.trim().length < MIN_TEXT_THRESHOLD_FOR_OCR && ocrEngine != null) {
                val ocrText = extractTextViaPdfRendererOcr(context, pdfBytes)
                if (!ocrText.isNullOrBlank()) {
                    text = ocrText.take(ImportStreamLimits.MAX_TEXT_IMPORT_CHARS)
                }
            }

            if (text.isBlank()) return ConversionOutcome.Failure("No text content found in \"$fileName\"")

            val title = extractTitle(text, fileName)
            val (html, structuredPlain) = structureExtractedText(text)

            ConversionOutcome.Success(
                ConversionResult(
                    title = title,
                    htmlContent = html,
                    plainText = structuredPlain
                )
            )
        } catch (e: Exception) {
            ConversionOutcome.Failure("Couldn't import \"$fileName\": ${e.message ?: e.javaClass.simpleName}")
        }
    }

    /**
     * Preserves section headings and tabular rows in both HTML and Markdown-compatible
     * plainText so [com.omnidocs.app.ai.NoteBlockAdapter] can build header-aware chunks
     * and keep tables intact during RAG indexing.
     */
    internal fun structureExtractedText(rawText: String): Pair<String, String> {
        val lines = rawText.replace("\r\n", "\n").lines()
        val htmlBuilder = StringBuilder()
        val plainBuilder = StringBuilder()

        var inTable = false
        var tableColCount = 0

        fun closeTableIfOpen() {
            if (inTable) {
                htmlBuilder.append("</table>")
                plainBuilder.append("\n")
                inTable = false
                tableColCount = 0
            }
        }

        for (rawLine in lines) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty()) {
                closeTableIfOpen()
                if (plainBuilder.isNotEmpty() && !plainBuilder.endsWith("\n\n")) {
                    plainBuilder.append("\n")
                }
                continue
            }

            // Detect tabular row: tab-separated or multi-space (3+) separated columns
            val cells = splitTableColumns(trimmed)
            if (cells != null) {
                if (!inTable) {
                    inTable = true
                    tableColCount = cells.size
                    htmlBuilder.append("<table>")
                    plainBuilder.append("| ").append(cells.joinToString(" | ")).append(" |\n")
                    plainBuilder.append("| ").append(List(cells.size) { "---" }.joinToString(" | ")).append(" |\n")
                } else {
                    val normalizedCells = if (cells.size < tableColCount) {
                        cells + List(tableColCount - cells.size) { "" }
                    } else cells
                    plainBuilder.append("| ").append(normalizedCells.joinToString(" | ")).append(" |\n")
                }
                htmlBuilder.append("<tr>")
                for (cell in cells) {
                    htmlBuilder.append("<td>").append(escapeHtml(cell)).append("</td>")
                }
                htmlBuilder.append("</tr>")
                continue
            }

            closeTableIfOpen()

            val headingLevel = detectHeadingLevel(trimmed)
            if (headingLevel != null) {
                val hashes = "#".repeat(headingLevel)
                htmlBuilder.append("<h$headingLevel>").append(escapeHtml(trimmed)).append("</h$headingLevel>")
                plainBuilder.append("$hashes $trimmed\n")
            } else {
                htmlBuilder.append("<p>").append(escapeHtml(trimmed)).append("</p>")
                plainBuilder.append(trimmed).append("\n")
            }
        }

        closeTableIfOpen()
        return htmlBuilder.toString() to plainBuilder.toString().trim()
    }

    private fun detectHeadingLevel(line: String): Int? {
        if (line.length !in 3..80) return null
        if (line.endsWith(".") || line.endsWith(",") || line.endsWith(";")) return null
        // Numbered section headings: "1. Overview", "2.1 Architecture", "3.2.1 Details"
        val numbered = NUMBERED_HEADING_REGEX.matchEntire(line)
        if (numbered != null) {
            val depth = numbered.groupValues[1].count { it == '.' }
            return (depth + 1).coerceIn(1, 3)
        }
        // Short ALL-CAPS section headers (at least 2 letters, no lowercase)
        val letters = line.filter { it.isLetter() }
        if (letters.length >= 3 && letters.all { it.isUpperCase() } && line.split(Regex("\\s+")).size <= 8) {
            return 2
        }
        return null
    }

    private fun splitTableColumns(line: String): List<String>? {
        val rawCells = when {
            line.contains('\t') -> line.split('\t')
            MULTI_SPACE_COL_REGEX.containsMatchIn(line) -> line.split(MULTI_SPACE_COL_REGEX)
            else -> return null
        }.map { it.trim() }.filter { it.isNotEmpty() }
        return if (rawCells.size >= 2) rawCells else null
    }

    private suspend fun extractTextViaPdfRendererOcr(context: Context, pdfBytes: ByteArray): String? {
        val engine = ocrEngine ?: return null
        val tempPdf = File.createTempFile("ocr_scan_", ".pdf", context.cacheDir)
        return try {
            FileOutputStream(tempPdf).use { it.write(pdfBytes) }
            val pfd = ParcelFileDescriptor.open(tempPdf, ParcelFileDescriptor.MODE_READ_ONLY)
            pfd.use { descriptor ->
                PdfRenderer(descriptor).use { renderer ->
                    val pageCount = renderer.pageCount.coerceAtMost(MAX_OCR_PDF_PAGES)
                    val sb = StringBuilder()
                    for (pageIdx in 0 until pageCount) {
                        renderer.openPage(pageIdx).use { page ->
                            val scale = 2.0f
                            val width = (page.width * scale).toInt().coerceIn(1, MAX_RENDER_PX)
                            val height = (page.height * scale).toInt().coerceIn(1, MAX_RENDER_PX)
                            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                            try {
                                bitmap.eraseColor(Color.WHITE)
                                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                val ocr = engine.recognizeBitmap(bitmap, 0, "en")
                                if (ocr != null && ocr.text.isNotBlank()) {
                                    sb.append("## Page ").append(pageIdx + 1).append('\n')
                                    sb.append(ocr.text.trim()).append("\n\n")
                                }
                            } finally {
                                if (!bitmap.isRecycled) bitmap.recycle()
                            }
                        }
                    }
                    sb.toString().trim().ifBlank { null }
                }
            }
        } catch (_: Exception) {
            null
        } finally {
            tempPdf.delete()
        }
    }

    companion object {
        private const val MIN_TEXT_THRESHOLD_FOR_OCR = 15
        private const val MAX_OCR_PDF_PAGES = 10
        private const val MAX_RENDER_PX = 2048
        private val NUMBERED_HEADING_REGEX = Regex("""^(\d+(?:\.\d+){0,2})[.)]?\s+[A-Z].+$""")
        private val MULTI_SPACE_COL_REGEX = Regex("""\s{3,}""")
    }

    private fun extractTitle(text: String, fileName: String): String {
        // Try to use the first non-blank line as title if it's short enough
        val firstLine = text.lines().firstOrNull { it.trim().isNotBlank() }?.trim()
        return if (firstLine != null && firstLine.length <= 80) {
            firstLine
        } else {
            fileName.substringBeforeLast('.')
        }
    }

    private fun escapeHtml(text: String): String {
        return text
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
    }
}
