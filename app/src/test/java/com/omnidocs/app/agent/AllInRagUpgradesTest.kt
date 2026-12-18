package com.omnidocs.app.agent

import com.omnidocs.app.ai.NoteBlockAdapter
import com.omnidocs.app.ai.SmartSnippetExtractor
import com.omnidocs.app.data.local.ActionItemDao
import com.omnidocs.app.data.local.ContentBlockDao
import com.omnidocs.app.data.local.EntityDao
import com.omnidocs.app.data.local.EntityMentionDao
import com.omnidocs.app.data.local.NoteDao
import com.omnidocs.app.data.local.NoteLinkDao
import com.omnidocs.app.data.local.entity.ActionItemEntity
import com.omnidocs.app.data.local.entity.EntityEntity
import com.omnidocs.app.data.local.entity.NoteEntity
import com.omnidocs.app.search.VectorSearch
import com.omnidocs.app.search.VectorSearch.SearchResult
import com.omnidocs.app.vocabulary.VocabularyDictionaryService
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.ArgumentMatchers.anyFloat
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`

class AllInRagUpgradesTest {

    @Test
    fun `ContextualCompressor distills long prose chunks while preserving tables and headers`() {
        val compressor = ContextualCompressor()
        val fillerSentences = (1..12).joinToString(" ") { idx ->
            "Background filler sentence number $idx discussing unrelated logistics and catering."
        }
        val longChunk = "## Thermal Architecture\n$fillerSentences The Snapdragon thermal throttle budget caps prefill at 1024 tokens. Another filler sentence about office supplies."
        val tableChunk = "## Metrics\n| Metric | Value |\n| --- | --- |\n| Recall@3 | 0.94 |\n" + " ".repeat(200)

        val input = JSONArray().apply {
            put(JSONObject().apply {
                put("noteId", "n1")
                put("noteTitle", "Perf")
                put("text", longChunk)
                put("score", 0.8)
            })
            put(JSONObject().apply {
                put("noteId", "n2")
                put("noteTitle", "Table")
                put("text", tableChunk)
                put("score", 0.7)
            })
        }.toString()

        val compressedJson = compressor.compressCandidatesJson(
            query = "thermal throttle budget",
            candidatesJson = input,
            compressAboveTotalChars = 200,
            targetMaxCharsPerChunk = 300
        )
        val out = JSONArray(compressedJson)
        val compressedProse = out.getJSONObject(0).getString("text")
        val keptTable = out.getJSONObject(1).getString("text")

        assertTrue("Header should be preserved", compressedProse.startsWith("## Thermal Architecture"))
        assertTrue("Relevant sentence must survive compression", compressedProse.contains("thermal throttle budget"))
        assertTrue("Compressed chunk must be shorter than original", compressedProse.length < longChunk.length)
        assertEquals("Pipe table chunk must remain verbatim", tableChunk, keptTable)
    }

    @Test
    fun `QueryRewriter decomposes compound queries and RetrievalAgent fuses sub-query results via RRF`() = runTest {
        val parts = QueryRewriter.decomposeCompoundQuery("Compare Q3 thermal budget vs SQLCipher migration")
        assertEquals(listOf("Q3 thermal budget", "SQLCipher migration"), parts)

        assertTrue(QueryRewriter.decomposeCompoundQuery("How does BM25 work?").isEmpty())

        val vectorSearch = mock(VectorSearch::class.java)
        val noteDao = mock(NoteDao::class.java)
        val contentBlockDao = mock(ContentBlockDao::class.java)
        val noteLinkDao = mock(NoteLinkDao::class.java)

        val thermalNote = NoteEntity(
            id = "n_thermal", title = "Q3 Thermal Budget",
            content = "Q3 thermal budget caps tokens on warm devices.",
            plainText = "Q3 thermal budget caps tokens on warm devices.",
            isPinned = false, language = "en", createdAt = 1000L, updatedAt = 1000L, imageUrl = null
        )
        val sqlNote = NoteEntity(
            id = "n_sql", title = "SQLCipher Migration",
            content = "SQLCipher migration encrypts Room at version 21.",
            plainText = "SQLCipher migration encrypts Room at version 21.",
            isPinned = false, language = "en", createdAt = 2000L, updatedAt = 2000L, imageUrl = null
        )

        `when`(vectorSearch.hybridSearch(anyString(), anyFloat(), anyFloat(), anyInt()))
            .thenAnswer { inv ->
                when (inv.getArgument<String>(0)) {
                    "Q3 thermal budget" -> listOf(SearchResult(thermalNote, 0.85f, "bm25", "BM25", 0.85f))
                    "SQLCipher migration" -> listOf(SearchResult(sqlNote, 0.82f, "bm25", "BM25", 0.82f))
                    else -> emptyList()
                }
            }
        `when`(contentBlockDao.getBlocksForNoteIds(listOf("n_thermal", "n_sql"))).thenReturn(emptyList())
        `when`(noteLinkDao.getLinksForNote("n_thermal")).thenReturn(flowOf(emptyList()))
        `when`(noteLinkDao.getLinksForNote("n_sql")).thenReturn(flowOf(emptyList()))

        val agent = RetrievalAgent(
            vectorSearch = vectorSearch,
            noteDao = noteDao,
            contentBlockDao = contentBlockDao,
            smartSnippetExtractor = SmartSnippetExtractor(),
            vocabularyDictionaryService = VocabularyDictionaryService(),
            noteBlockAdapter = NoteBlockAdapter(),
            noteLinkDao = noteLinkDao
        )

        val candidates = agent.retrieveEvidence(
            query = "Compare Q3 thermal budget vs SQLCipher migration",
            bm25Weight = 0.5f,
            semanticWeight = 0.5f,
            topK = 5
        )
        val ids = candidates.map { it.noteId }.toSet()
        assertTrue("Expected thermal note from sub-query 1", "n_thermal" in ids)
        assertTrue("Expected SQLCipher note from sub-query 2", "n_sql" in ids)
    }

    @Test
    fun `StructuredWorkspaceQueryService resolves exact task, note, and entity aggregates`() = runTest {
        val noteDao = mock(NoteDao::class.java)
        val actionItemDao = mock(ActionItemDao::class.java)
        val entityDao = mock(EntityDao::class.java)

        val now = 2_000_000_000L
        `when`(actionItemDao.getAllActionItemsSync()).thenReturn(
            listOf(
                ActionItemEntity("t1", "n1", null, "Submit tax report", "Desc", "Alice", now - 10_000L, "pending", "high", 1000L, 1000L),
                ActionItemEntity("t2", "n1", null, "Write unit tests", "Desc", null, now + 50_000L, "pending", "medium", 1000L, 1000L),
                ActionItemEntity("t3", "n2", null, "Ship v1.0", "Desc", null, null, "completed", "high", 1000L, 1000L)
            )
        )
        `when`(noteDao.getAllNotesSync()).thenReturn(
            listOf(
                NoteEntity("n1", "Tax Checklist", "text", "text", isPinned = true, language = "en", createdAt = 1000L, updatedAt = 3000L, imageUrl = null),
                NoteEntity("n2", "Release Notes", "text", "text", isPinned = false, language = "en", createdAt = 1000L, updatedAt = 2000L, imageUrl = null)
            )
        )
        `when`(entityDao.getAllEntitiesSync()).thenReturn(
            listOf(EntityEntity("e1", "person", "Alice", createdAt = 1000L, updatedAt = 1000L))
        )

        val service = StructuredWorkspaceQueryService(noteDao, actionItemDao, entityDao)

        val taskRes = service.resolveAggregateEvidence("How many overdue tasks do I have?", QueryType.TASK, nowMs = now)
        assertEquals(1, taskRes.size)
        assertTrue(taskRes.first().text.contains("Active/pending tasks: 2"))
        assertTrue(taskRes.first().text.contains("Overdue tasks: 1"))
        assertTrue(taskRes.first().text.contains("Completed tasks: 1"))
        assertTrue(taskRes.first().text.contains("Submit tax report"))
        assertFalse(taskRes.first().text.contains("Write unit tests")) // filtered to overdue only

        val noteRes = service.resolveAggregateEvidence("How many notes do I have?", QueryType.MIXED, nowMs = now)
        assertEquals(1, noteRes.size)
        assertTrue(noteRes.first().text.contains("Total active notes: 2"))
        assertTrue(noteRes.first().text.contains("Pinned notes: 1"))

        val entityRes = service.resolveAggregateEvidence("List all people", QueryType.ENTITY, nowMs = now)
        assertEquals(1, entityRes.size)
        assertTrue(entityRes.first().text.contains("Alice"))
    }

    @Test
    fun `TopicClusterSummaryService and QueryClassifierAgent handle global summary themes`() = runTest {
        val classifier = QueryClassifierAgent()
        val strategy = classifier.classify("What are the main themes across all my notes?")
        assertTrue(strategy.isGlobalSummary)
        val aggStrategy = classifier.classify("How many overdue tasks do I have?")
        assertTrue(aggStrategy.isAggregateQuery)

        val noteDao = mock(NoteDao::class.java)
        val entityDao = mock(EntityDao::class.java)
        `when`(noteDao.getAllNotesSync()).thenReturn(
            listOf(
                NoteEntity("n1", "Hybrid RAG", "BM25 + HNSW.", "BM25 + HNSW fuses ranks.", isPinned = false, language = "en", createdAt = 1000L, updatedAt = 3000L, imageUrl = null, tags = "[\"rag\",\"search\"]"),
                NoteEntity("n2", "Eval Metrics", "Recall@3 and MRR.", "Recall@3 and MRR track quality.", isPinned = false, language = "en", createdAt = 1000L, updatedAt = 2000L, imageUrl = null, tags = "[\"rag\"]"),
                NoteEntity("n3", "SQLCipher KeyStore", "AES-256 GCM.", "AES-256 GCM protects database.", isPinned = false, language = "en", createdAt = 1000L, updatedAt = 1500L, imageUrl = null, tags = "[\"security\"]")
            )
        )
        `when`(entityDao.getAllEntitiesSync()).thenReturn(emptyList())

        val clusterService = TopicClusterSummaryService(noteDao, entityDao)
        val clusters = clusterService.buildGlobalClusterEvidence("What are the main themes across all my notes?")
        assertEquals(3, clusters.size)
        assertTrue(clusters[0].noteTitle.contains("#rag (2 notes)"))
        assertTrue(clusters.any { it.noteTitle.contains("#search (1 notes)") })
        assertTrue(clusters.any { it.noteTitle.contains("#security (1 notes)") })
        assertTrue(clusters[0].text.contains("Hybrid RAG"))
    }

    @Test
    fun `ContextualCompressor preserves structured and cluster candidates even when total exceeds budget`() {
        val compressor = ContextualCompressor()
        val longStructured = (1..20).joinToString("\n") { idx ->
            "- Item $idx: Quarterly budget milestone and milestone check number $idx"
        }
        val arr = JSONArray().apply {
            put(JSONObject().apply {
                put("noteId", "n_struct")
                put("noteTitle", "Structured Workspace Index (Tasks)")
                put("text", longStructured)
                put("score", 0.96)
                put("matchType", "structured")
            })
            put(JSONObject().apply {
                put("noteId", "n_prose")
                put("noteTitle", "Long Note")
                put("text", ("Unrelated filler sentence about weather. ".repeat(60)) + "The Q3 deadline is October 15.")
                put("score", 0.70)
                put("matchType", "hybrid")
            })
        }

        val out = compressor.compressCandidatesJson(
            query = "How many overdue tasks do I have for October deadline?",
            candidatesJson = arr.toString(),
            compressAboveTotalChars = 500,
            targetMaxCharsPerChunk = 250
        )
        val parsed = JSONArray(out)
        assertEquals(longStructured, parsed.getJSONObject(0).getString("text"))
        assertTrue(parsed.getJSONObject(1).getString("text").length < arr.getJSONObject(1).getString("text").length)
    }
}
