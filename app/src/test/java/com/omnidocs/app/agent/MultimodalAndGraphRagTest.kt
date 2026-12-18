package com.omnidocs.app.agent

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import com.omnidocs.app.ai.LlamaCppService
import com.omnidocs.app.ai.NoteBlockAdapter
import com.omnidocs.app.ai.SmartSnippetExtractor
import com.omnidocs.app.data.local.ActionItemDao
import com.omnidocs.app.data.local.ContentBlockDao
import com.omnidocs.app.data.local.EntityDao
import com.omnidocs.app.data.local.EntityMentionDao
import com.omnidocs.app.data.local.NoteDao
import com.omnidocs.app.data.local.NoteLinkDao
import com.omnidocs.app.data.local.entity.EntityEntity
import com.omnidocs.app.data.local.entity.EntityMentionEntity
import com.omnidocs.app.data.local.entity.NoteEntity
import com.omnidocs.app.docimport.ConversionOutcome
import com.omnidocs.app.docimport.DocumentConverterFactory
import com.omnidocs.app.docimport.PptxDocumentConverter
import com.omnidocs.app.docimport.XlsxDocumentConverter
import com.omnidocs.app.ocr.OcrEngine
import com.omnidocs.app.ocr.OcrEngineFactory
import com.omnidocs.app.ocr.OcrResult
import com.omnidocs.app.search.TableLinearizer
import com.omnidocs.app.search.VectorSearch
import com.omnidocs.app.search.VectorSearch.SearchResult
import com.omnidocs.app.vocabulary.VocabularyDictionaryService
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.apache.poi.xslf.usermodel.XMLSlideShow
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.ArgumentMatchers.anyBoolean
import org.mockito.ArgumentMatchers.anyFloat
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class MultimodalAndGraphRagTest {

    @Test
    fun `TableLinearizer enriches pipe tables with column-aware semantic rows`() {
        val raw = """
            ## Financial Summary
            | Quarter | Revenue | Margin |
            | --- | --- | --- |
            | Q3 | 3400 | 22% |
            | Q4 | 4100 | 25% |
        """.trimIndent()

        val enriched = TableLinearizer.linearizeTablesForEmbedding(raw)
        assertTrue(enriched.contains("Table Summary:"))
        assertTrue(enriched.contains("Columns: Quarter, Revenue, Margin"))
        assertTrue(enriched.contains("Row 1: Quarter: Q3; Revenue: 3400; Margin: 22%"))
        assertTrue(enriched.contains("Row 2: Quarter: Q4; Revenue: 4100; Margin: 25%"))

        // Plain prose without tables is untouched
        val prose = "Simple note without pipe tables."
        assertEquals(prose, TableLinearizer.linearizeTablesForEmbedding(prose))
    }

    @Test
    fun `XlsxDocumentConverter emits markdown pipe tables compatible with TableLinearizer`() = runTest {
        val wbBytes = ByteArrayOutputStream().use { bos ->
            XSSFWorkbook().use { wb ->
                val sheet = wb.createSheet("Revenue")
                val header = sheet.createRow(0)
                header.createCell(0).setCellValue("Quarter")
                header.createCell(1).setCellValue("Amount")
                val row1 = sheet.createRow(1)
                row1.createCell(0).setCellValue("Q3")
                row1.createCell(1).setCellValue(3400.0)
                wb.write(bos)
            }
            bos.toByteArray()
        }

        val ctx = mock(Context::class.java)
        val resolver = mock(ContentResolver::class.java)
        val uri = mock(Uri::class.java)
        `when`(ctx.contentResolver).thenReturn(resolver)
        `when`(resolver.openInputStream(uri)).thenReturn(ByteArrayInputStream(wbBytes))

        val outcome = XlsxDocumentConverter().convert(ctx, uri, "financials.xlsx") as ConversionOutcome.Success
        assertTrue(outcome.result.plainText.contains("| Quarter | Amount |"))
        assertTrue(outcome.result.plainText.contains("| --- | --- |"))
        assertTrue(outcome.result.plainText.contains("| Q3 | 3400 |"))

        val linearized = TableLinearizer.linearizeTablesForEmbedding(outcome.result.plainText)
        assertTrue(linearized.contains("Row 1: Quarter: Q3; Amount: 3400"))
    }

    @Test
    fun `PptxDocumentConverter extracts tables and speaker notes from slides`() = runTest {
        val pptxBytes = ByteArrayOutputStream().use { bos ->
            XMLSlideShow().use { show ->
                val slide = show.createSlide()
                val titleBox = slide.createTextBox()
                titleBox.text = "Architecture Overview"

                val table = slide.createTable(2, 2)
                table.getCell(0, 0).text = "Layer"
                table.getCell(0, 1).text = "Engine"
                table.getCell(1, 0).text = "Search"
                table.getCell(1, 1).text = "Hybrid RRF"

                val notes = show.getNotesSlide(slide)
                val notesShape = notes.shapes.filterIsInstance<org.apache.poi.xslf.usermodel.XSLFTextShape>().firstOrNull()
                    ?: notes.createTextBox()
                notesShape.text = "Emphasize offline latency under 50ms"

                show.write(bos)
            }
            bos.toByteArray()
        }

        val ctx = mock(Context::class.java)
        val resolver = mock(ContentResolver::class.java)
        val uri = mock(Uri::class.java)
        `when`(ctx.contentResolver).thenReturn(resolver)
        `when`(resolver.openInputStream(uri)).thenReturn(ByteArrayInputStream(pptxBytes))

        val outcome = PptxDocumentConverter().convert(ctx, uri, "deck.pptx") as ConversionOutcome.Success
        assertTrue(outcome.result.plainText.contains("## Slide 1"))
        assertTrue(outcome.result.plainText.contains("Architecture Overview"))
        assertTrue(outcome.result.plainText.contains("| Layer | Engine |"))
        assertTrue(outcome.result.plainText.contains("| Search | Hybrid RRF |"))
        assertTrue(outcome.result.plainText.contains("Speaker Notes: Emphasize offline latency under 50ms"))
        assertTrue(outcome.result.htmlContent.contains("<table>"))
        assertTrue(outcome.result.htmlContent.contains("<blockquote>"))
    }

    @Test
    fun `RetrievalAgent bridges unlinked notes via shared entity_mentions and propagates imageUrl`() = runTest {
        val vectorSearch = mock(VectorSearch::class.java)
        val noteDao = mock(NoteDao::class.java)
        val contentBlockDao = mock(ContentBlockDao::class.java)
        val noteLinkDao = mock(NoteLinkDao::class.java)
        val actionItemDao = mock(ActionItemDao::class.java)
        val entityDao = mock(EntityDao::class.java)
        val entityMentionDao = mock(EntityMentionDao::class.java)

        val seedNote = NoteEntity(
            id = "seed_1",
            title = "Project Apollo Kickoff",
            content = "Project Apollo latency budget review.",
            plainText = "Project Apollo latency budget review.",
            isPinned = false,
            language = "en",
            createdAt = 1000L,
            updatedAt = 1000L,
            imageUrl = "/data/user/0/com.omnidocs.app/files/attachments/apollo_diagram.jpg"
        )
        val coMentionedNote = NoteEntity(
            id = "bridge_2",
            title = "Thermal Test Results",
            content = "Project Apollo sustained 45 tokens/sec on Snapdragon.",
            plainText = "Project Apollo sustained 45 tokens/sec on Snapdragon.",
            isPinned = false,
            language = "en",
            createdAt = 2000L,
            updatedAt = 2000L,
            imageUrl = null
        )

        `when`(vectorSearch.hybridSearch(anyString(), anyFloat(), anyFloat(), anyInt()))
            .thenReturn(listOf(SearchResult(seedNote, 0.85f, "bm25", "BM25 match", 0.85f)))
        `when`(contentBlockDao.getBlocksForNoteIds(listOf("seed_1"))).thenReturn(emptyList())
        `when`(noteLinkDao.getLinksForNote("seed_1")).thenReturn(flowOf(emptyList()))

        val apolloEntity = EntityEntity(
            id = "ent_apollo",
            entityType = "concept",
            canonicalName = "Project Apollo",
            createdAt = 1000L,
            updatedAt = 1000L
        )
        `when`(entityDao.getAllEntitiesSync()).thenReturn(listOf(apolloEntity))
        `when`(entityMentionDao.getMentionsForNoteIdsSync(listOf("seed_1")))
            .thenReturn(listOf(EntityMentionEntity(id = "m1", entityId = "ent_apollo", noteId = "seed_1", startOffset = 0, endOffset = 14, confidence = 0.95f)))
        `when`(entityMentionDao.getNoteIdsForEntitiesSync(listOf("ent_apollo")))
            .thenReturn(listOf("seed_1", "bridge_2"))
        `when`(noteDao.getNoteById("bridge_2")).thenReturn(coMentionedNote)

        val agent = RetrievalAgent(
            vectorSearch = vectorSearch,
            noteDao = noteDao,
            contentBlockDao = contentBlockDao,
            smartSnippetExtractor = SmartSnippetExtractor(),
            vocabularyDictionaryService = VocabularyDictionaryService(),
            noteBlockAdapter = NoteBlockAdapter(),
            noteLinkDao = noteLinkDao,
            embeddingDao = mock(com.omnidocs.app.data.local.EmbeddingDao::class.java),
            embeddingService = mock(com.omnidocs.app.search.EmbeddingService::class.java),
            actionItemDao = actionItemDao,
            entityDao = entityDao,
            entityMentionDao = entityMentionDao
        )

        val result = agent.execute(
            AgentInput("RETRIEVE_EVIDENCE", mapOf("query" to "Project Apollo latency", "topK" to "5")),
            AgentContext(jobId = "job_entity")
        ) as AgentResult.Success

        val arr = JSONArray(result.payload["candidatesJson"] as String)
        val noteIds = (0 until arr.length()).map { arr.getJSONObject(it).getString("noteId") }
        assertTrue("Expected seed note in candidates", "seed_1" in noteIds)
        assertTrue("Expected entity-bridged note in candidates", "bridge_2" in noteIds)

        val seedObj = (0 until arr.length()).map { arr.getJSONObject(it) }.first { it.getString("noteId") == "seed_1" }
        assertEquals(seedNote.imageUrl, seedObj.optString("imageUrl"))

        val bridgeObj = (0 until arr.length()).map { arr.getJSONObject(it) }.first { it.getString("noteId") == "bridge_2" }
        assertTrue(bridgeObj.getBoolean("isGraphExpanded"))
        assertTrue(bridgeObj.getString("noteTitle").contains("shared entity: Project Apollo"))
    }

    @Test
    fun `ExtractionAgent merges VLM visual caption blocks with OCR blocks cleanly`() = runTest {
        val ctx = mock(Context::class.java)
        val ocrFactory = mock(OcrEngineFactory::class.java)
        val llama = mock(LlamaCppService::class.java)

        val agent = ExtractionAgent(ctx, DocumentConverterFactory(), ocrFactory, llama, null)

        val combined = agent.buildImageExtractionPayload(
            fileName = "architecture_diagram.png",
            mimeType = "image/png",
            ocrResult = OcrResult(text = "Diagram label A", html = "<p>Diagram label A</p>", blocks = emptyList()),
            visualCaption = "Flowchart showing RetrievalAgent feeding AnswerAgent."
        )!!
        val plain = combined["plainText"] as String
        assertTrue(plain.contains("## Visual Summary"))
        assertTrue(plain.contains("Flowchart showing RetrievalAgent feeding AnswerAgent."))
        assertTrue(plain.contains("Diagram label A"))

        val blocks = JSONArray(combined["blocksJson"] as String)
        assertEquals("visual_caption", blocks.getJSONObject(0).getString("blockType"))

        // Even with zero OCR text, a VLM caption rescues diagram/photo notes
        val captionOnly = agent.buildImageExtractionPayload(
            fileName = "chart.png",
            mimeType = "image/png",
            ocrResult = null,
            visualCaption = "Bar chart of Q3 revenue growth."
        )
        assertTrue(captionOnly != null && (captionOnly["plainText"] as String).contains("Bar chart"))
    }
}
