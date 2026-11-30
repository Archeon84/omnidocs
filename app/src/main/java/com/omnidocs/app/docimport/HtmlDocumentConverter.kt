package com.omnidocs.app.docimport

import android.content.Context
import android.net.Uri
import org.jsoup.Jsoup

/**
 * Converts HTML files to clean HTML for the editor.
 * Strcripts, styles, and non-content elements.
 */
class HtmlDocumentConverter : DocumentConverter {

    override val supportedMimeTypes = listOf(
        "text/html",
        "application/xhtml+xml"
    )

    override suspend fun convert(context: Context, uri: Uri, fileName: String): ConversionOutcome {
        return try {
            val inputStream = context.contentResolver.openInputStream(uri)
                ?: return ConversionOutcome.Failure("Couldn't open \"$fileName\"")
            val rawHtml = ImportStreamLimits.readBoundedText(inputStream, fileName)

            if (rawHtml.isBlank()) return ConversionOutcome.Failure("No text content found in \"$fileName\"")

            val doc = Jsoup.parse(rawHtml)

            // Remove non-content elements
            doc.select("script, style, nav, footer, header, aside, .sidebar, .ad, .advertisement").remove()

            // Get title from <title> tag or fallback to filename
            val title = doc.title().ifBlank { fileName.substringBeforeLast('.') }

            // Get cleaned body HTML
            val rawBody = doc.body()?.html() ?: rawHtml
            val bodyHtml = com.omnidocs.app.util.HtmlSanitizer.sanitize(rawBody)
            val plainText = doc.body()?.text() ?: ""

            ConversionOutcome.Success(
                ConversionResult(
                    title = title,
                    htmlContent = bodyHtml,
                    plainText = plainText
                )
            )
        } catch (e: Exception) {
            ConversionOutcome.Failure("Couldn't import \"$fileName\": ${e.message ?: e.javaClass.simpleName}")
        }
    }
}
