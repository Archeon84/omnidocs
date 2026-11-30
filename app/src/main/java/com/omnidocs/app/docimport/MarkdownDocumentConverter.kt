package com.omnidocs.app.docimport

import android.content.Context
import android.net.Uri
import com.vladsch.flexmark.html.HtmlRenderer
import com.vladsch.flexmark.parser.Parser

/**
 * Converts Markdown files to HTML using flexmark-java.
 */
class MarkdownDocumentConverter : DocumentConverter {

    override val supportedMimeTypes = listOf(
        "text/markdown",
        "text/x-markdown"
    )

    private val parser = Parser.builder().build()
    private val renderer = HtmlRenderer.builder().build()

    override suspend fun convert(context: Context, uri: Uri, fileName: String): ConversionOutcome {
        return try {
            val inputStream = context.contentResolver.openInputStream(uri)
                ?: return ConversionOutcome.Failure("Couldn't open \"$fileName\"")
            val markdown = ImportStreamLimits.readBoundedText(inputStream, fileName)

            if (markdown.isBlank()) return ConversionOutcome.Failure("No text content found in \"$fileName\"")

            val title = extractTitle(markdown, fileName)
            val document = parser.parse(markdown)
            val rawHtml = renderer.render(document)
            val html = com.omnidocs.app.util.HtmlSanitizer.sanitize(rawHtml)

            ConversionOutcome.Success(
                ConversionResult(
                    title = title,
                    htmlContent = html,
                    plainText = markdown.trim()
                )
            )
        } catch (e: Exception) {
            ConversionOutcome.Failure("Couldn't import \"$fileName\": ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun extractTitle(markdown: String, fileName: String): String {
        // Try to extract from first heading
        val firstHeading = markdown.lines()
            .firstOrNull { it.startsWith("# ") }
            ?.removePrefix("# ")
            ?.trim()

        return firstHeading ?: fileName.substringBeforeLast('.')
    }
}
