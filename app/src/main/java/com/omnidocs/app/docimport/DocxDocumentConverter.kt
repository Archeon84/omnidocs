package com.omnidocs.app.docimport

import android.content.Context
import android.net.Uri
import org.apache.poi.xwpf.usermodel.XWPFDocument

/**
 * Converts DOCX files to HTML using Apache POI.
 * Extracts paragraphs, tables, and headings.
 */
class DocxDocumentConverter : DocumentConverter {

    override val supportedMimeTypes = listOf(
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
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
                XWPFDocument(stream).use { doc ->
                    val docTitle = try {
                        doc.properties?.coreProperties?.title?.ifBlank { null }
                            ?: fileName.substringBeforeLast('.')
                    } catch (e: Exception) {
                        fileName.substringBeforeLast('.')
                    }

                    val htmlBuilder = StringBuilder()
                    val plainBuilder = StringBuilder()

                    for (body in doc.bodyElements) {
                        if (plainBuilder.length >= ImportStreamLimits.MAX_TEXT_IMPORT_CHARS) {
                            htmlBuilder.appendLine("<p><em>[Document truncated: exceeded character limit]</em></p>")
                            plainBuilder.appendLine("[Document truncated: exceeded character limit]")
                            break
                        }
                        when (body) {
                            is org.apache.poi.xwpf.usermodel.XWPFParagraph -> {
                                val text = body.text.trim()
                                if (text.isNotEmpty()) {
                                    val escaped = escapeHtml(text)
                                    val tag = headingTag(body.style)
                                    if (tag != null) {
                                        htmlBuilder.appendLine("<$tag>$escaped</$tag>")
                                        val mdPrefix = when (tag) {
                                            "h1" -> "# "
                                            "h2" -> "## "
                                            "h3" -> "### "
                                            else -> "## "
                                        }
                                        plainBuilder.appendLine("$mdPrefix$text")
                                    } else {
                                        htmlBuilder.appendLine("<p>$escaped</p>")
                                        plainBuilder.appendLine(text)
                                    }
                                }
                            }
                            is org.apache.poi.xwpf.usermodel.XWPFTable -> {
                                htmlBuilder.appendLine(renderTable(body))
                                plainBuilder.appendLine(renderTablePlainText(body))
                            }
                        }
                    }
                    Triple(docTitle, htmlBuilder.toString(), plainBuilder.toString())
                }
            }

            val trimmedHtml = html.trim()
            val trimmedPlain = plain.trim()

            if (trimmedHtml.isEmpty()) return ConversionOutcome.Failure("No text content found in \"$fileName\"")

            ConversionOutcome.Success(
                ConversionResult(
                    title = title,
                    htmlContent = trimmedHtml,
                    plainText = trimmedPlain
                )
            )
        } catch (e: Exception) {
            ConversionOutcome.Failure("Couldn't import \"$fileName\": ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun headingTag(style: String?): String? {
        return when {
            style == null -> null
            style.contains("Heading1", ignoreCase = true) -> "h1"
            style.contains("Heading2", ignoreCase = true) -> "h2"
            style.contains("Heading3", ignoreCase = true) -> "h3"
            style.contains("Heading", ignoreCase = true) -> "h2"
            style.contains("Title", ignoreCase = true) -> "h1"
            else -> null
        }
    }

    private fun renderTable(table: org.apache.poi.xwpf.usermodel.XWPFTable): String {
        val sb = StringBuilder("<table>")
        for (row in table.rows) {
            sb.append("<tr>")
            for (cell in row.tableCells) {
                val text = cell.text.trim()
                sb.append("<td>${escapeHtml(text)}</td>")
            }
            sb.append("</tr>")
        }
        sb.append("</table>")
        return sb.toString()
    }

    private fun renderTablePlainText(table: org.apache.poi.xwpf.usermodel.XWPFTable): String {
        val sb = StringBuilder()
        for ((rowIndex, row) in table.rows.withIndex()) {
            val cells = row.tableCells.map { it.text.trim().replace("|", "\\|") }
            sb.appendLine("| ${cells.joinToString(" | ")} |")
            if (rowIndex == 0 && cells.isNotEmpty()) {
                sb.appendLine("| ${List(cells.size) { "---" }.joinToString(" | ")} |")
            }
        }
        return sb.toString()
    }

    private fun escapeHtml(text: String): String {
        return text
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
    }
}
