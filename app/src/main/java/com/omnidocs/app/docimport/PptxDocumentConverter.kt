package com.omnidocs.app.docimport

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import com.omnidocs.app.ocr.OcrEngine
import kotlinx.coroutines.runBlocking
import org.apache.poi.xslf.usermodel.XSLFPictureShape
import org.apache.poi.xslf.usermodel.XSLFSlide
import org.apache.poi.xslf.usermodel.XSLFTable
import org.apache.poi.xslf.usermodel.XSLFTextShape
import org.apache.poi.xslf.usermodel.XMLSlideShow

/**
 * Converts PowerPoint PPTX files to HTML and Markdown-structured plain text using Apache POI.
 * Extracts text shapes, slide tables, speaker notes, and embedded picture text (via optional OCR).
 */
class PptxDocumentConverter(
    private val ocrEngine: OcrEngine? = null
) : DocumentConverter {

    override val supportedMimeTypes = listOf(
        "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        "application/vnd.ms-powerpoint"
    )

    override suspend fun convert(context: Context, uri: Uri, fileName: String): ConversionOutcome {
        return try {
            val inputStream = context.contentResolver.openInputStream(uri)
                ?: return ConversionOutcome.Failure("Couldn't open \"$fileName\"")
            val (title, html, plain) = ImportStreamLimits.openBoundedStream(
                inputStream = inputStream,
                maxBytes = ImportStreamLimits.MAX_BINARY_IMPORT_BYTES,
                fileName = fileName
            ).use { stream ->
                XMLSlideShow(stream).use { slideshow ->
                    if (slideshow.slides.size > ImportStreamLimits.MAX_PPTX_SLIDES) {
                        throw ImportStreamLimits.ImportLimitExceededException(
                            "\"$fileName\" exceeds maximum slide limit (${ImportStreamLimits.MAX_PPTX_SLIDES} slides)"
                        )
                    }
                    val docTitle = fileName.substringBeforeLast('.')
                    val htmlBuilder = StringBuilder()
                    val plainBuilder = StringBuilder()

                    for ((idx, slide) in slideshow.slides.withIndex()) {
                        if (plainBuilder.length >= ImportStreamLimits.MAX_TEXT_IMPORT_CHARS) {
                            htmlBuilder.appendLine("<p><em>[Presentation truncated: exceeded character limit]</em></p>")
                            plainBuilder.appendLine("[Presentation truncated: exceeded character limit]")
                            break
                        }
                        htmlBuilder.appendLine("<h2>Slide ${idx + 1}</h2>")
                        plainBuilder.appendLine("## Slide ${idx + 1}")

                        extractSlideContent(slide, htmlBuilder, plainBuilder)
                        htmlBuilder.appendLine()
                        plainBuilder.appendLine()
                    }
                    Triple(docTitle, htmlBuilder.toString().trim(), plainBuilder.toString().trim())
                }
            }

            if (html.isEmpty()) return ConversionOutcome.Failure("No text content found in \"$fileName\"")

            ConversionOutcome.Success(
                ConversionResult(
                    title = title,
                    htmlContent = html,
                    plainText = plain
                )
            )
        } catch (e: Exception) {
            ConversionOutcome.Failure("Couldn't import \"$fileName\": ${e.message ?: e.javaClass.simpleName}")
        }
    }

    internal fun extractSlideContent(
        slide: XSLFSlide,
        htmlBuilder: StringBuilder,
        plainBuilder: StringBuilder
    ) {
        // 1. Shapes: text boxes, tables, and embedded pictures
        for (shape in slide.shapes) {
            when (shape) {
                is XSLFTable -> appendSlideTable(shape, htmlBuilder, plainBuilder)
                is XSLFTextShape -> {
                    val text = shape.text?.trim()
                    if (!text.isNullOrEmpty()) {
                        htmlBuilder.appendLine("<p>${escapeHtml(text)}</p>")
                        plainBuilder.appendLine(text)
                    }
                }
                is XSLFPictureShape -> appendPictureContent(shape, htmlBuilder, plainBuilder)
            }
        }

        // 2. Speaker notes
        val notes = slide.notes
        if (notes != null) {
            val noteTexts = notes.shapes
                .filterIsInstance<XSLFTextShape>()
                .mapNotNull { it.text?.trim()?.takeIf { t -> t.isNotBlank() } }
                .filter { !it.all { ch -> ch.isDigit() } } // skip slide number placeholders
            if (noteTexts.isNotEmpty()) {
                val joined = noteTexts.joinToString("\n")
                htmlBuilder.appendLine("<blockquote><strong>Speaker Notes:</strong> ${escapeHtml(joined)}</blockquote>")
                plainBuilder.appendLine("Speaker Notes: $joined")
            }
        }
    }

    private fun appendSlideTable(
        table: XSLFTable,
        htmlBuilder: StringBuilder,
        plainBuilder: StringBuilder
    ) {
        if (table.rows.isEmpty()) return
        htmlBuilder.append("<table>")
        for ((rowIdx, row) in table.rows.withIndex()) {
            htmlBuilder.append("<tr>")
            val cells = mutableListOf<String>()
            for (cell in row.cells) {
                val cellText = cell.text?.trim().orEmpty()
                htmlBuilder.append("<td>${escapeHtml(cellText)}</td>")
                cells.add(cellText.replace("|", "\\|").replace("\n", " "))
            }
            htmlBuilder.append("</tr>")
            plainBuilder.appendLine("| ${cells.joinToString(" | ")} |")
            if (rowIdx == 0 && cells.isNotEmpty()) {
                plainBuilder.appendLine("| ${List(cells.size) { "---" }.joinToString(" | ")} |")
            }
        }
        htmlBuilder.appendLine("</table>")
    }

    private fun appendPictureContent(
        picture: XSLFPictureShape,
        htmlBuilder: StringBuilder,
        plainBuilder: StringBuilder
    ) {
        val engine = ocrEngine ?: return
        val data = try {
            picture.pictureData?.data
        } catch (_: Exception) {
            null
        } ?: return
        if (data.isEmpty() || data.size > MAX_SLIDE_IMAGE_BYTES) return

        val bitmap = try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return
            var sampleSize = 1
            val longest = maxOf(bounds.outWidth, bounds.outHeight)
            while (longest / sampleSize > MAX_SLIDE_IMAGE_PX * 2) {
                sampleSize *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            BitmapFactory.decodeByteArray(data, 0, data.size, decodeOpts)
        } catch (_: Throwable) {
            null
        } ?: return

        try {
            val ocr = runBlocking { engine.recognizeBitmap(bitmap, 0, "en") }
            val text = ocr?.text?.trim()
            if (!text.isNullOrBlank()) {
                htmlBuilder.appendLine("<p><em>[Slide Image Text]</em> ${escapeHtml(text)}</p>")
                plainBuilder.appendLine("[Slide Image Text]: $text")
            }
        } catch (_: Exception) {
            // Best-effort slide image OCR
        } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    private fun escapeHtml(text: String): String {
        return text
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
    }

    companion object {
        private const val MAX_SLIDE_IMAGE_BYTES = 10 * 1024 * 1024
        private const val MAX_SLIDE_IMAGE_PX = 1024
    }
}
