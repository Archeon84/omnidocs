package com.omnidocs.app.agent

import com.omnidocs.app.ai.NoteBlockAdapter
import com.omnidocs.app.data.local.NoteLinkDao
import com.omnidocs.app.data.local.RagSelfImprovementDao
import com.omnidocs.app.data.local.entity.NoteEntity
import com.omnidocs.app.data.local.entity.NoteLinkEntity
import com.omnidocs.app.data.local.entity.RagAdaptiveParamEntity
import com.omnidocs.app.data.local.entity.RagFeedbackEntity
import com.omnidocs.app.data.local.entity.RagLearnedAliasEntity
import com.omnidocs.app.docimport.PdfDocumentConverter
import com.omnidocs.app.graph.Bm25Scorer
import com.omnidocs.app.vocabulary.VocabularyDictionaryService
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`

/**
 * Golden offline evaluation harness and unit tests for OmniDocs Agentic Hybrid RAG
 * and its closed-loop self-improvement subsystems.
 */
class RagEvaluationHarnessTest {

    // ── 1. Golden Evaluation Benchmark (Recall@K, MRR, Verification, Abstention) ──

    @Test
    fun `golden RAG benchmark meets Recall@3, MRR, verification, and abstention targets`() {
        val corpus = listOf(
            NoteEntity(
                id = "n1",
                title = "Database Migration Spec",
                content = "Migration 20 to 21 adds rag_feedback and rag_learned_aliases tables.",
                plainText = "Migration 20 to 21 adds rag_feedback and rag_learned_aliases tables for offline RAG self-improvement.",
                isPinned = false,
                language = "en",
                createdAt = 1000L,
                updatedAt = 1000L,
                imageUrl = null
            ),
            NoteEntity(
                id = "n2",
                title = "LHDN Tax Filing Checklist",
                content = "Submit e-Filing to Lembaga Hasil Dalam Negeri before April 30.",
                plainText = "Submit e-Filing to LHDN Lembaga Hasil Dalam Negeri before April 30 with EA form and receipts.",
                isPinned = false,
                language = "en",
                createdAt = 1000L,
                updatedAt = 1000L,
                imageUrl = null
            ),
            NoteEntity(
                id = "n3",
                title = "Q3 Engineering OKR",
                content = "Reduce on-device LLM prefill latency by 30 percent on Snapdragon 8 Gen 2.",
                plainText = "Q3 Engineering OKR: reduce on-device LLM prefill latency by 30 percent on Snapdragon 8 Gen 2.",
                isPinned = false,
                language = "en",
                createdAt = 1000L,
                updatedAt = 1000L,
                imageUrl = null
            ),
            NoteEntity(
                id = "n4",
                title = "Sprint Action Items",
                content = "Action item: wire DocumentGrader into ResearchCoordinator before Friday.",
                plainText = "Action item: wire DocumentGrader into ResearchCoordinator before Friday deadline.",
                isPinned = false,
                language = "en",
                createdAt = 1000L,
                updatedAt = 1000L,
                imageUrl = null
            )
        )

        data class GoldenCase(
            val query: String,
            val expectedNoteId: String?, // null = out-of-domain, must abstain
            val mockAnswer: String
        )

        val cases = listOf(
            GoldenCase(
                query = "What tables does migration 20 to 21 add?",
                expectedNoteId = "n1",
                mockAnswer = "Migration 20 to 21 adds rag_feedback and rag_learned_aliases tables [Source 1]."
            ),
            GoldenCase(
                query = "When is LHDN tax filing due?",
                expectedNoteId = "n2",
                mockAnswer = "LHDN tax filing is due before April 30 with EA form and receipts [Source 1]."
            ),
            GoldenCase(
                query = "What is the Q3 engineering OKR for latency?",
                expectedNoteId = "n3",
                mockAnswer = "The Q3 engineering OKR is to reduce on-device LLM prefill latency by 30 percent [Source 1]."
            ),
            GoldenCase(
                query = "What are my sprint action items?",
                expectedNoteId = "n4",
                mockAnswer = "The sprint action item is to wire DocumentGrader into ResearchCoordinator before Friday [Source 1]."
            ),
            GoldenCase(
                query = "What is the recipe for sourdough pasta?",
                expectedNoteId = null,
                mockAnswer = "Insufficient evidence in your workspace to answer this question."
            )
        )

        val docsTokens = corpus.associate { it.id to Bm25Scorer.tokenize("${it.title} ${it.title} ${it.plainText}") }
        val idf = Bm25Scorer.computeIdf(docsTokens.values.toList())
        val avgLen = docsTokens.values.map { it.size.toFloat() }.average().toFloat()
        val verifier = VerificationAgent()

        var recallHits = 0
        var positiveCount = 0
        var mrrSum = 0.0
        var verifiedCount = 0
        var abstentionCorrect = 0
        var negativeCount = 0

        for (case in cases) {
            val qTokens = Bm25Scorer.tokenize(case.query)
            val ranked = corpus.map { note ->
                val tokens = docsTokens[note.id]!!
                val freqs = tokens.groupingBy { it }.eachCount()
                val score = Bm25Scorer.score(qTokens, freqs, tokens.size, avgLen, idf)
                note to score
            }.filter { it.second > 0f }.sortedByDescending { it.second }

            if (case.expectedNoteId != null) {
                positiveCount++
                val rankIndex = ranked.indexOfFirst { it.first.id == case.expectedNoteId }
                if (rankIndex in 0..2) recallHits++
                if (rankIndex >= 0) mrrSum += 1.0 / (rankIndex + 1)

                val topNote = ranked.first().first
                val report = verifier.verify(
                    answer = case.mockAnswer,
                    citations = listOf(
                        Citation(
                            noteId = topNote.id,
                            noteTitle = topNote.title,
                            quoteSnippet = topNote.plainText,
                            sourceIndex = 1
                        )
                    ),
                    initialConfidence = "HIGH"
                )
                if (report.isVerified) verifiedCount++
            } else {
                negativeCount++
                val report = verifier.verify(
                    answer = case.mockAnswer,
                    citations = emptyList(),
                    initialConfidence = "LOW"
                )
                if (ranked.isEmpty() && report.isVerified) abstentionCorrect++
            }
        }

        val recallAt3 = recallHits.toDouble() / positiveCount
        val mrr = mrrSum / positiveCount
        val verificationRate = verifiedCount.toDouble() / positiveCount
        val abstentionPrecision = abstentionCorrect.toDouble() / negativeCount

        assertTrue("Recall@3 ($recallAt3) should be >= 0.85", recallAt3 >= 0.85)
        assertTrue("MRR ($mrr) should be >= 0.80", mrr >= 0.80)
        assertEquals("Citation verification rate should be 1.0", 1.0, verificationRate, 0.001)
        assertEquals("Abstention precision should be 1.0", 1.0, abstentionPrecision, 0.001)
    }

    // ── 2. QueryRewriter Tests ──

    @Test
    fun `query rewriter resolves follow-up pronouns and expands acronyms on retry`() {
        val vocab = VocabularyDictionaryService()
        vocab.registerCustomTerm("OKR", "Quarterly Goals")
        val rewriter = QueryRewriter(vocab)

        val rewrittenHistory = rewriter.rewriteWithHistory(
            query = "What is the deadline for it?",
            conversationHistory = listOf(
                "user" to "Tell me about the Database Migration Spec",
                "assistant" to "The Database Migration Spec covers Room version 21."
            )
        )
        assertTrue(rewrittenHistory.contains("database", ignoreCase = true))
        assertTrue(rewrittenHistory.contains("deadline", ignoreCase = true))

        val retryExpanded = rewriter.rewriteForRetry("\"OKR\" status")
        assertNotNull(retryExpanded)
        assertTrue(retryExpanded!!.contains("Quarterly Goals", ignoreCase = true))

        val retryStripped = rewriter.rewriteForRetry("What did I write about offline architecture?")
        assertNotNull(retryStripped)
        assertEquals("offline architecture", retryStripped)

        // Already minimal term with no acronym expansion returns null (no redundant retry)
        assertNull(rewrittenNullCheck(rewriter, "architecture"))
    }

    private fun rewrittenNullCheck(rewriter: QueryRewriter, query: String): String? =
        rewriter.rewriteForRetry(query)

    // ── 3. DocumentGrader Tests ──

    @Test
    fun `document grader retains relevant and high-confidence chunks and drops low-score noise`() {
        val grader = DocumentGrader()
        val arr = JSONArray().apply {
            // 1. Relevant lexical + good score -> KEEP
            put(JSONObject().apply {
                put("noteId", "n1")
                put("noteTitle", "RAG Architecture")
                put("text", "Hybrid search combines BM25 and vector embeddings via RRF.")
                put("score", 0.52)
                put("isGraphExpanded", false)
            })
            // 2. Low score, zero lexical overlap -> DROP
            put(JSONObject().apply {
                put("noteId", "n2")
                put("noteTitle", "Grocery List")
                put("text", "Buy milk, eggs, and bananas at the market.")
                put("score", 0.14)
                put("isGraphExpanded", false)
            })
            // 3. Explicit graph neighbor above graph pass threshold -> KEEP
            put(JSONObject().apply {
                put("noteId", "n3")
                put("noteTitle", "Evaluation Metrics (linked from [[RAG Architecture]])")
                put("text", "Track MRR and Recall@K over golden workspace benchmarks.")
                put("score", 0.30)
                put("isGraphExpanded", true)
            })
        }

        val outcome = grader.gradeCandidatesJson("hybrid search embeddings", arr.toString())
        assertEquals(2, outcome.keptCount)
        assertEquals(1, outcome.droppedCount)
        assertTrue(outcome.filteredCandidatesJson.contains("RAG Architecture"))
        assertFalse(outcome.filteredCandidatesJson.contains("Grocery List"))
        assertTrue(outcome.filteredCandidatesJson.contains("Evaluation Metrics"))
    }

    // ── 4. RagAnswerCache Tests ──

    @Test
    fun `answer cache serves normalized hits and invalidates on watermark or model change`() {
        val cache = RagAnswerCache()
        val sample = GroundedResearchResult(
            jobId = "job-1",
            question = "How does hybrid search work?",
            answer = "It fuses BM25 and E5 cosine via RRF [Source 1].",
            citations = emptyList(),
            confidence = "HIGH",
            isVerified = true,
            insufficientEvidence = false,
            queryType = "SEMANTIC",
            durationMs = 450L
        )

        cache.put("How does hybrid search work?", "en", "qwen3-1.7b", corpusWatermark = 1000L, result = sample, nowMs = 5000L)

        // Hit with whitespace/casing normalization
        val hit = cache.get("  how does   hybrid search work? ", "en", "qwen3-1.7b", corpusWatermark = 1000L, nowMs = 6000L)
        assertNotNull(hit)
        assertEquals("job-1", hit!!.jobId)

        // Miss when a note is edited (watermark advances)
        assertNull(cache.get("How does hybrid search work?", "en", "qwen3-1.7b", corpusWatermark = 2000L, nowMs = 6000L))

        // Miss when model changes
        assertNull(cache.get("How does hybrid search work?", "en", "llama3-8b", corpusWatermark = 1000L, nowMs = 6000L))

        // Incomplete answers are never cached
        cache.put("incomplete q", "en", "qwen3-1.7b", 1000L, sample.copy(answerIncomplete = true), nowMs = 5000L)
        assertNull(cache.get("incomplete q", "en", "qwen3-1.7b", 1000L, nowMs = 6000L))
    }

    // ── 5. RagSelfImprovementEngine Tests ──

    @Test
    fun `self-improvement engine adapts weights, learns aliases, and reinforces graph edges`() = runTest {
        val fakeDao = InMemoryRagSelfImprovementDao()
        val linkDao = mock(NoteLinkDao::class.java)
        val vocab = VocabularyDictionaryService()

        val userLink = NoteLinkEntity(
            id = "link-user", sourceNoteId = "seed", targetNoteId = "cited-graph",
            linkType = "references", confidence = 0.80f, createdBy = "user", createdAt = 1000L
        )
        val ruleLink = NoteLinkEntity(
            id = "link-rule", sourceNoteId = "seed", targetNoteId = "unused-graph",
            linkType = "related", confidence = 0.70f, createdBy = "rule", createdAt = 1000L
        )
        `when`(linkDao.getLinksForNote("cited-graph")).thenReturn(flowOf(listOf(userLink)))
        `when`(linkDao.getLinksForNote("unused-graph")).thenReturn(flowOf(listOf(ruleLink)))

        val engine = RagSelfImprovementEngine(fakeDao, linkDao, vocab)

        // Record 3 verified BM25-dominant outcomes for SEMANTIC queries
        repeat(3) { idx ->
            engine.recordQueryOutcome(
                jobId = "j-$idx",
                query = "how does bm25 work",
                queryType = QueryType.SEMANTIC.name,
                modelId = "e5-small_384",
                wasVerified = true,
                insufficientEvidence = false,
                bm25LegCount = 4,
                semanticLegCount = 1,
                graphLegCount = 1,
                topScore = 0.55f,
                citedNoteIds = setOf("cited-graph"),
                retrievedGraphNoteIds = setOf("cited-graph", "unused-graph")
            )
        }

        // Explicit positive feedback on j-0 should further reinforce BM25 weight
        engine.recordExplicitFeedback("j-0", rating = 1)
        val (adaptedBm25, adaptedSemantic) = engine.getAdaptiveWeights(QueryType.SEMANTIC, 0.3f, 0.7f)
        assertTrue("Expected adapted BM25 weight > 0.50, got $adaptedBm25", adaptedBm25 > 0.50f)
        assertEquals(1.0f, adaptedBm25 + adaptedSemantic, 0.01f)

        // Verify graph edge reinforcement & decay calls
        org.mockito.Mockito.verify(linkDao, org.mockito.Mockito.atLeastOnce())
            .updateLinkConfidence("link-user", 0.80f + RagSelfImprovementEngine.GRAPH_BOOST_STEP)
        org.mockito.Mockito.verify(linkDao, org.mockito.Mockito.atLeastOnce())
            .updateLinkConfidence("link-rule", 0.70f - RagSelfImprovementEngine.GRAPH_DECAY_STEP)

        // Reformulation alias learning: "okr" -> "quarterly goals" (surface forms preserved)
        val learned = engine.recordQueryReformulation("my okr status", "my quarterly goals status")
        assertNotNull(learned)
        assertEquals("OKR", learned!!.first)
        assertEquals("quarterly goals", learned.second)
        assertEquals("quarterly goals", vocab.expandAcronym("OKR"))
    }

    // ── 6. QueryClassifierAgent Date Range Extraction Test ──

    @Test
    fun `query classifier extracts date range metadata and task or entity flags`() {
        val classifier = QueryClassifierAgent()
        val fixedNow = 1_780_000_000_000L

        val dateStrategy = classifier.classify("Notes from 2026-08-28", nowMs = fixedNow)
        assertEquals(QueryType.DATE, dateStrategy.queryType)
        assertNotNull(dateStrategy.dateRangeStartMs)
        assertNotNull(dateStrategy.dateRangeEndMs)
        assertTrue(dateStrategy.dateRangeEndMs!! > dateStrategy.dateRangeStartMs!!)

        val taskStrategy = classifier.classify("Show my pending action items")
        assertTrue(taskStrategy.preferTaskNotes)
        assertEquals(15, taskStrategy.topK)

        val entityStrategy = classifier.classify("Who is the project lead?")
        assertTrue(entityStrategy.preferEntityNotes)
    }

    // ── 7. Structure-Preserving PDF Converter + NoteBlockAdapter Integration Test ──

    @Test
    fun `pdf converter preserves markdown headings and tables for NoteBlockAdapter chunking`() {
        val converter = PdfDocumentConverter()
        val rawPdfText = """
            EXECUTIVE SUMMARY
            OmniDocs runs fully offline on Android devices.

            1.2 Hybrid Retrieval
            Metric   Baseline   Upgraded
            Recall@3   0.72   0.94
            MRR   0.65   0.89
        """.trimIndent()

        val (html, markdownPlain) = converter.structureExtractedText(rawPdfText)
        assertTrue(html.contains("<h2>EXECUTIVE SUMMARY</h2>"))
        assertTrue(html.contains("<h2>1.2 Hybrid Retrieval</h2>"))
        assertTrue(html.contains("<table>"))
        assertTrue(markdownPlain.contains("## EXECUTIVE SUMMARY"))
        assertTrue(markdownPlain.contains("## 1.2 Hybrid Retrieval"))
        assertTrue(markdownPlain.contains("| Metric | Baseline | Upgraded |"))

        val adapter = NoteBlockAdapter()
        val segments = adapter.chunkText("pdf-1", "Architecture Report", markdownPlain)
        assertTrue("Expected at least 2 section-aware segments", segments.size >= 2)
        assertTrue(segments.any { it.headerContext?.contains("1.2 Hybrid Retrieval") == true })
    }

    /** Lightweight in-memory DAO for deterministic self-improvement unit tests. */
    private class InMemoryRagSelfImprovementDao : RagSelfImprovementDao {
        private val feedbacks = mutableListOf<RagFeedbackEntity>()
        private val params = mutableMapOf<String, RagAdaptiveParamEntity>()
        private val aliases = mutableMapOf<String, RagLearnedAliasEntity>()

        override suspend fun insertFeedback(feedback: RagFeedbackEntity) {
            feedbacks.removeAll { it.id == feedback.id }
            feedbacks.add(feedback)
        }

        override suspend fun getFeedbackByJobId(jobId: String): RagFeedbackEntity? =
            feedbacks.lastOrNull { it.jobId == jobId }

        override suspend fun updateRatingByJobId(jobId: String, rating: Int) {
            for (i in feedbacks.indices) {
                if (feedbacks[i].jobId == jobId) {
                    feedbacks[i] = feedbacks[i].copy(rating = rating)
                }
            }
        }

        override suspend fun updateCitationClickByJobId(jobId: String, noteId: String) {
            for (i in feedbacks.indices) {
                if (feedbacks[i].jobId == jobId) {
                    feedbacks[i] = feedbacks[i].copy(citationClickedNoteId = noteId)
                }
            }
        }

        override suspend fun getRecentFeedback(limit: Int): List<RagFeedbackEntity> =
            feedbacks.sortedByDescending { it.createdAt }.take(limit)

        override suspend fun getAdaptiveParam(key: String): RagAdaptiveParamEntity? = params[key]

        override suspend fun upsertAdaptiveParam(param: RagAdaptiveParamEntity) {
            params[param.paramKey] = param
        }

        override suspend fun getAllAdaptiveParams(): List<RagAdaptiveParamEntity> = params.values.toList()

        override suspend fun getLearnedAliases(limit: Int): List<RagLearnedAliasEntity> =
            aliases.values.sortedByDescending { it.hitCount }.take(limit)

        override suspend fun getAlias(aliasTerm: String): RagLearnedAliasEntity? = aliases[aliasTerm]

        override suspend fun upsertAlias(alias: RagLearnedAliasEntity) {
            aliases[alias.aliasTerm] = alias
        }
    }
}
