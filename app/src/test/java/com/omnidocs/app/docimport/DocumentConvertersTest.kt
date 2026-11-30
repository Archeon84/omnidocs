package com.omnidocs.app.docimport

import org.junit.Assert.*
import org.junit.Test

class DocumentConvertersTest {

    private val factory = DocumentConverterFactory()

    @Test
    fun testFactoryResolvesMarkdownByExtension() {
        val converter = factory.getConverter("application/octet-stream", "meeting_notes.md")
        assertTrue(converter is MarkdownDocumentConverter)
    }

    @Test
    fun testFactoryResolvesPdfByMimeAndExtension() {
        val converterByExt = factory.getConverter("application/octet-stream", "document.pdf")
        assertTrue(converterByExt is PdfDocumentConverter)

        val converterByMime = factory.getConverter("application/pdf", "unknown_file")
        assertTrue(converterByMime is PdfDocumentConverter)
    }

    @Test
    fun testFactoryResolvesOfficeFormats() {
        val docxConverter = factory.getConverter("application/octet-stream", "report.docx")
        assertTrue(docxConverter is DocxDocumentConverter)

        val xlsxConverter = factory.getConverter("application/octet-stream", "data.xlsx")
        assertTrue(xlsxConverter is XlsxDocumentConverter)

        val pptxConverter = factory.getConverter("application/octet-stream", "presentation.pptx")
        assertTrue(pptxConverter is PptxDocumentConverter)
    }

    @Test
    fun testFactoryFallbackToPlainTextView() {
        val fallback = factory.getConverter("unknown/mime-type", "file.custom_ext")
        assertTrue(fallback is PlainTextViewConverter)
    }

    @Test
    fun testMarkdownTitleExtraction() {
        val md = """
            # Executive Summary Q3

            This is the introduction paragraph.
            - Point 1
            - Point 2
        """.trimIndent()

        val firstHeading = md.lines()
            .firstOrNull { it.startsWith("# ") }
            ?.removePrefix("# ")
            ?.trim()

        assertEquals("Executive Summary Q3", firstHeading)
    }

    @Test
    fun testBoundedStreamRejectsOversizedPayload() {
        val data = ByteArray(1024) { 'a'.code.toByte() }
        val boundedOk = ImportStreamLimits.openBoundedStream(
            inputStream = java.io.ByteArrayInputStream(data),
            maxBytes = 1024L,
            fileName = "ok.bin"
        )
        assertEquals(1024, boundedOk.readBytes().size)

        val oversized = ByteArray(1025) { 'a'.code.toByte() }
        val boundedTooBig = ImportStreamLimits.openBoundedStream(
            inputStream = java.io.ByteArrayInputStream(oversized),
            maxBytes = 1024L,
            fileName = "too_big.bin"
        )
        try {
            boundedTooBig.readBytes()
            fail("Expected ImportLimitExceededException")
        } catch (e: ImportStreamLimits.ImportLimitExceededException) {
            assertTrue(e.message!!.contains("too_big.bin"))
        }
    }

    @Test
    fun testHtmlAndMarkdownConvertersRejectOversizedInputWithoutOom() = kotlinx.coroutines.runBlocking {
        val mockContext = org.mockito.Mockito.mock(android.content.Context::class.java)
        val mockResolver = org.mockito.Mockito.mock(android.content.ContentResolver::class.java)
        val mockUri = org.mockito.Mockito.mock(android.net.Uri::class.java)
        org.mockito.Mockito.`when`(mockContext.contentResolver).thenReturn(mockResolver)

        val oversizedBytes = ByteArray(ImportStreamLimits.MAX_TEXT_IMPORT_BYTES.toInt() + 16) { 'x'.code.toByte() }
        org.mockito.Mockito.`when`(mockResolver.openInputStream(mockUri))
            .thenReturn(java.io.ByteArrayInputStream(oversizedBytes))
            .thenReturn(java.io.ByteArrayInputStream(oversizedBytes))

        val htmlOutcome = HtmlDocumentConverter().convert(mockContext, mockUri, "huge.html")
        assertTrue("HTML converter must fail safely on oversized stream", htmlOutcome is ConversionOutcome.Failure)

        val mdOutcome = MarkdownDocumentConverter().convert(mockContext, mockUri, "huge.md")
        assertTrue("Markdown converter must fail safely on oversized stream", mdOutcome is ConversionOutcome.Failure)
    }

    @Test
    fun testHtmlAndMarkdownConvertersStripRemoteImagesOnValidInput() = kotlinx.coroutines.runBlocking {
        val mockContext = org.mockito.Mockito.mock(android.content.Context::class.java)
        val mockResolver = org.mockito.Mockito.mock(android.content.ContentResolver::class.java)
        val mockUri = org.mockito.Mockito.mock(android.net.Uri::class.java)
        org.mockito.Mockito.`when`(mockContext.contentResolver).thenReturn(mockResolver)

        val htmlPayload = "<html><title>Report</title><body><p>Safe</p><img src=\"https://evil.test/t.png\"></body></html>"
        val mdPayload = "# Heading\n\nBody ![tracker](https://evil.test/md.png)"
        org.mockito.Mockito.`when`(mockResolver.openInputStream(mockUri))
            .thenReturn(java.io.ByteArrayInputStream(htmlPayload.toByteArray()))
            .thenReturn(java.io.ByteArrayInputStream(mdPayload.toByteArray()))

        val htmlOutcome = HtmlDocumentConverter().convert(mockContext, mockUri, "report.html") as ConversionOutcome.Success
        assertFalse(htmlOutcome.result.htmlContent.contains("https://evil.test/t.png"))
        assertTrue(htmlOutcome.result.htmlContent.contains("Safe"))

        val mdOutcome = MarkdownDocumentConverter().convert(mockContext, mockUri, "note.md") as ConversionOutcome.Success
        assertFalse(mdOutcome.result.htmlContent.contains("https://evil.test/md.png"))
        assertTrue(mdOutcome.result.htmlContent.contains("Heading"))
    }
}
