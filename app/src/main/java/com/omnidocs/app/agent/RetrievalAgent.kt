package com.omnidocs.app.agent

import com.omnidocs.app.ai.NoteBlockAdapter
import com.omnidocs.app.ai.SmartSnippetExtractor
import com.omnidocs.app.data.local.ActionItemDao
import com.omnidocs.app.data.local.ContentBlockDao
import com.omnidocs.app.data.local.EmbeddingDao
import com.omnidocs.app.data.local.EntityDao
import com.omnidocs.app.data.local.EntityMentionDao
import com.omnidocs.app.data.local.NoteDao
import com.omnidocs.app.data.local.NoteLinkDao
import com.omnidocs.app.data.local.entity.ContentBlockEntity
import com.omnidocs.app.data.repository.NotesRepository
import com.omnidocs.app.search.EmbeddingService
import com.omnidocs.app.search.Tokenizer
import com.omnidocs.app.search.VectorSearch
import com.omnidocs.app.search.VectorSearch.SearchResult
import com.omnidocs.app.vocabulary.VocabularyDictionaryService
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject
import javax.inject.Inject
import javax.inject.Singleton

data class EvidenceCandidate(
    val noteId: String,
    val noteTitle: String,
    val text: String,
    val blockId: String? = null,
    val startOffset: Int? = null,
    val endOffset: Int? = null,
    val score: Float,
    val matchType: String = "hybrid",
    val isGraphExpanded: Boolean = false,
    val noteImageUrl: String? = null
)

/**
 * Agent responsible for retrieving relevant notes and content blocks using
 * hybrid BM25 + vector retrieval with reciprocal rank fusion (see [VectorSearch]),
 * augmented with Graph RAG 1-hop link neighborhood expansion across the knowledge graph.
 */
@Singleton
class RetrievalAgent(
    private val vectorSearch: VectorSearch,
    private val noteDao: NoteDao,
    private val contentBlockDao: ContentBlockDao,
    private val smartSnippetExtractor: SmartSnippetExtractor,
    private val vocabularyDictionaryService: VocabularyDictionaryService,
    private val noteBlockAdapter: NoteBlockAdapter,
    private val noteLinkDao: NoteLinkDao,
    private val embeddingDao: EmbeddingDao?,
    private val embeddingService: EmbeddingService?,
    private val actionItemDao: ActionItemDao?,
    private val entityDao: EntityDao?,
    private val entityMentionDao: EntityMentionDao?,
    private val structuredWorkspaceQueryService: StructuredWorkspaceQueryService?,
    private val topicClusterSummaryService: TopicClusterSummaryService?,
    @Suppress("UNUSED_PARAMETER") dummy: Unit?
) : Agent {

    @Inject
    constructor(
        vectorSearch: VectorSearch,
        noteDao: NoteDao,
        contentBlockDao: ContentBlockDao,
        smartSnippetExtractor: SmartSnippetExtractor,
        vocabularyDictionaryService: VocabularyDictionaryService,
        noteBlockAdapter: NoteBlockAdapter,
        noteLinkDao: NoteLinkDao,
        embeddingDao: EmbeddingDao,
        embeddingService: EmbeddingService,
        actionItemDao: ActionItemDao,
        entityDao: EntityDao,
        entityMentionDao: EntityMentionDao,
        structuredWorkspaceQueryService: StructuredWorkspaceQueryService,
        topicClusterSummaryService: TopicClusterSummaryService
    ) : this(
        vectorSearch, noteDao, contentBlockDao, smartSnippetExtractor,
        vocabularyDictionaryService, noteBlockAdapter, noteLinkDao,
        embeddingDao, embeddingService, actionItemDao, entityDao, entityMentionDao,
        structuredWorkspaceQueryService, topicClusterSummaryService, null
    )

    /** Secondary constructor for tests without structured/cluster services (12 parameters) */
    constructor(
        vectorSearch: VectorSearch,
        noteDao: NoteDao,
        contentBlockDao: ContentBlockDao,
        smartSnippetExtractor: SmartSnippetExtractor,
        vocabularyDictionaryService: VocabularyDictionaryService,
        noteBlockAdapter: NoteBlockAdapter,
        noteLinkDao: NoteLinkDao,
        embeddingDao: EmbeddingDao,
        embeddingService: EmbeddingService,
        actionItemDao: ActionItemDao,
        entityDao: EntityDao,
        entityMentionDao: EntityMentionDao
    ) : this(
        vectorSearch, noteDao, contentBlockDao, smartSnippetExtractor,
        vocabularyDictionaryService, noteBlockAdapter, noteLinkDao,
        embeddingDao, embeddingService, actionItemDao, entityDao, entityMentionDao,
        null, null, null
    )

    /** Secondary constructor for tests without metadata DAOs (9 parameters) */
    constructor(
        vectorSearch: VectorSearch,
        noteDao: NoteDao,
        contentBlockDao: ContentBlockDao,
        smartSnippetExtractor: SmartSnippetExtractor,
        vocabularyDictionaryService: VocabularyDictionaryService,
        noteBlockAdapter: NoteBlockAdapter,
        noteLinkDao: NoteLinkDao,
        embeddingDao: EmbeddingDao,
        embeddingService: EmbeddingService
    ) : this(
        vectorSearch, noteDao, contentBlockDao, smartSnippetExtractor,
        vocabularyDictionaryService, noteBlockAdapter, noteLinkDao,
        embeddingDao, embeddingService, null, null, null, null, null, null
    )

    /** Secondary constructor for tests without embeddingDao (7 parameters) */
    constructor(
        vectorSearch: VectorSearch,
        noteDao: NoteDao,
        contentBlockDao: ContentBlockDao,
        smartSnippetExtractor: SmartSnippetExtractor,
        vocabularyDictionaryService: VocabularyDictionaryService,
        noteBlockAdapter: NoteBlockAdapter,
        noteLinkDao: NoteLinkDao
    ) : this(
        vectorSearch, noteDao, contentBlockDao, smartSnippetExtractor,
        vocabularyDictionaryService, noteBlockAdapter, noteLinkDao,
        null, null, null, null, null, null, null, null
    )

    override val id: String = "agent_retrieval"

    override suspend fun execute(input: AgentInput, context: AgentContext): AgentResult {
        if (context.isCancelled()) {
            return AgentResult.PermanentFailure("Retrieval cancelled by user")
        }

        val query = input.payload["query"] ?: ""
        if (query.isBlank()) {
            return AgentResult.PermanentFailure("Query is blank in retrieval payload")
        }

        val topK = input.payload["topK"]?.toIntOrNull() ?: 10
        val bm25Weight = input.payload["bm25Weight"]?.toFloatOrNull() ?: 0.5f
        val semanticWeight = input.payload["semanticWeight"]?.toFloatOrNull() ?: 0.5f
        val useRrf = input.payload["useRrf"]?.toBooleanStrictOrNull() ?: true
        val dateRangeStartMs = input.payload["dateRangeStartMs"]?.toLongOrNull()
        val dateRangeEndMs = input.payload["dateRangeEndMs"]?.toLongOrNull()
        val preferTaskNotes = input.payload["preferTaskNotes"]?.toBooleanStrictOrNull() ?: false
        val preferEntityNotes = input.payload["preferEntityNotes"]?.toBooleanStrictOrNull() ?: false
        val customScoreFloor = input.payload["customScoreFloor"]?.toFloatOrNull()
        val isGlobalSummary = input.payload["isGlobalSummary"]?.toBooleanStrictOrNull() ?: false
        val isAggregateQuery = input.payload["isAggregateQuery"]?.toBooleanStrictOrNull() ?: false
        val queryType = try {
            QueryType.valueOf(input.payload["queryType"] ?: "MIXED")
        } catch (_: Exception) {
            QueryType.MIXED
        }

        val candidates = retrieveEvidence(
            query = query,
            bm25Weight = bm25Weight,
            semanticWeight = semanticWeight,
            topK = topK,
            useRrf = useRrf,
            dateRangeStartMs = dateRangeStartMs,
            dateRangeEndMs = dateRangeEndMs,
            preferTaskNotes = preferTaskNotes,
            preferEntityNotes = preferEntityNotes,
            customScoreFloor = customScoreFloor,
            isGlobalSummary = isGlobalSummary,
            isAggregateQuery = isAggregateQuery,
            queryType = queryType
        )

        if (candidates.isEmpty()) {
            return AgentResult.Success(
                payload = mapOf(
                    "candidateCount" to 0,
                    "candidatesJson" to "[]",
                    "insufficientEvidence" to true,
                    "bm25LegCount" to 0,
                    "semanticLegCount" to 0,
                    "graphLegCount" to 0,
                    "topScore" to 0.0,
                    "graphNoteIdsJson" to "[]"
                )
            )
        }

        val jsonArray = JSONArray()
        var bm25LegCount = 0
        var semanticLegCount = 0
        var graphLegCount = 0
        val graphNoteIds = JSONArray()
        for (c in candidates) {
            val obj = JSONObject()
            obj.put("noteId", c.noteId)
            obj.put("noteTitle", c.noteTitle)
            obj.put("text", c.text)
            obj.put("blockId", c.blockId ?: "")
            obj.put("startOffset", c.startOffset ?: -1)
            obj.put("endOffset", c.endOffset ?: -1)
            obj.put("score", c.score.toDouble())
            obj.put("matchType", c.matchType)
            obj.put("isGraphExpanded", c.isGraphExpanded)
            if (!c.noteImageUrl.isNullOrBlank()) {
                obj.put("imageUrl", c.noteImageUrl)
            }
            jsonArray.put(obj)

            when {
                c.isGraphExpanded -> {
                    graphLegCount++
                    graphNoteIds.put(c.noteId)
                }
                c.matchType == "bm25" -> bm25LegCount++
                c.matchType == "semantic" -> semanticLegCount++
                else -> {
                    bm25LegCount++
                    semanticLegCount++
                }
            }
        }

        val topScore = candidates.maxOfOrNull { it.score }?.toDouble() ?: 0.0

        return AgentResult.Success(
            payload = mapOf(
                "candidateCount" to candidates.size,
                "candidatesJson" to jsonArray.toString(),
                "insufficientEvidence" to false,
                "bm25LegCount" to bm25LegCount,
                "semanticLegCount" to semanticLegCount,
                "graphLegCount" to graphLegCount,
                "topScore" to topScore,
                "graphNoteIdsJson" to graphNoteIds.toString()
            )
        )
    }

    /**
     * Executes hybrid retrieval with relevance gating and per-block relevance scoring.
     */
    suspend fun retrieveEvidence(
        query: String,
        bm25Weight: Float,
        semanticWeight: Float,
        topK: Int,
        useRrf: Boolean = true,
        dateRangeStartMs: Long? = null,
        dateRangeEndMs: Long? = null,
        preferTaskNotes: Boolean = false,
        preferEntityNotes: Boolean = false,
        customScoreFloor: Float? = null,
        isGlobalSummary: Boolean = false,
        isAggregateQuery: Boolean = false,
        queryType: QueryType = QueryType.MIXED
    ): List<EvidenceCandidate> {
        // Normalize query: clean BM shorthand, standardize acronym casing & learned personal aliases
        val normalizedQuery = vocabularyDictionaryService.normalizeTranscript(query)

        val preResolvedCandidates = mutableListOf<EvidenceCandidate>()
        // 0A. Safe parameterized structured index for aggregate/count/list queries
        if (isAggregateQuery && structuredWorkspaceQueryService != null) {
            preResolvedCandidates.addAll(
                structuredWorkspaceQueryService.resolveAggregateEvidence(normalizedQuery, queryType)
            )
        }
        // 0B. Global topic-cluster summaries for broad workspace overview questions
        if (isGlobalSummary && topicClusterSummaryService != null) {
            preResolvedCandidates.addAll(
                topicClusterSummaryService.buildGlobalClusterEvidence(normalizedQuery)
            )
        }

        // Resolve optional metadata-preferred note IDs for TASK / ENTITY queries
        val preferredNoteIds = mutableSetOf<String>()
        if (preferTaskNotes && actionItemDao != null) {
            try {
                preferredNoteIds.addAll(actionItemDao.getNoteIdsWithActionItemsSync())
            } catch (_: Exception) { /* best-effort */ }
        }
        if (preferEntityNotes && entityDao != null && entityMentionDao != null) {
            try {
                val queryLower = normalizedQuery.lowercase()
                val matchedEntityIds = entityDao.getAllEntitiesSync()
                    .filter { it.canonicalName.length >= 2 && queryLower.contains(it.canonicalName.lowercase()) }
                    .map { it.id }
                if (matchedEntityIds.isNotEmpty()) {
                    preferredNoteIds.addAll(entityMentionDao.getNoteIdsForEntitiesSync(matchedEntityIds))
                }
            } catch (_: Exception) { /* best-effort */ }
        }

        val hasAdvancedOptions = !useRrf ||
            dateRangeStartMs != null ||
            dateRangeEndMs != null ||
            preferredNoteIds.isNotEmpty() ||
            customScoreFloor != null

        suspend fun runSingleSearch(q: String): List<SearchResult> {
            return if (!hasAdvancedOptions) {
                vectorSearch.hybridSearch(
                    query = q,
                    bm25Weight = bm25Weight,
                    semanticWeight = semanticWeight,
                    limit = topK * 2
                )
            } else {
                vectorSearch.hybridSearchWithOptions(
                    query = q,
                    bm25Weight = bm25Weight,
                    semanticWeight = semanticWeight,
                    limit = topK * 2,
                    useRrf = useRrf,
                    minUpdatedAt = dateRangeStartMs,
                    maxUpdatedAt = dateRangeEndMs,
                    preferredNoteIds = preferredNoteIds,
                    customScoreFloor = customScoreFloor
                )
            }
        }

        // Multi-query decomposition for compound/comparison queries (e.g., "Compare X and Y"):
        // run each sub-query independently and fuse via RRF so partial-match penalty never drops one side.
        val subQueries = QueryRewriter.decomposeCompoundQuery(normalizedQuery)
        val searchResults: List<SearchResult> = if (subQueries.size >= 2) {
            val subLists = subQueries.map { sq -> runSingleSearch(sq) }
            fuseMultiQueryResults(subLists)
        } else {
            runSingleSearch(normalizedQuery)
        }

        // Single gate (VectorSearch already enforces its floor) plus
        // a drift guard for the semantic leg: at the old 0.05 floor every
        // note cleared as "semantic" and ranked via single-leg full scale,
        // so unrelated notes (e.g. "Smoking"/"ADHD" for "rag system")
        // appeared as top evidence. Genuine paraphrases routinely score
        // 0.50+ on e5; weak drift (floor-0.50) must also overlap lexically.
        val queryTerms = Tokenizer.tokenize(normalizedQuery)
        val queryTermSet = queryTerms.toSet()
        val strongThreshold = driftStrongThreshold(queryTerms.size)
        val qualifiedResults = searchResults.filter { r ->
            if (r.rawScore < VectorSearch.effectiveMinScore(queryTerms.size)) return@filter false
            passesDriftGate(r.matchType, r.passageScore ?: r.score, queryTermSet, r.note.title, r.note.plainText, strongThreshold)
        }.sortedByDescending { it.rawScore }

        val candidates = mutableListOf<EvidenceCandidate>()
        candidates.addAll(preResolvedCandidates)

        val topResults = qualifiedResults.take(topK)
        // Single batch fetch for all candidate notes instead of one query per note
        val blocksByNote: Map<String, List<ContentBlockEntity>> = if (topResults.isNotEmpty()) {
            contentBlockDao.getBlocksForNoteIds(topResults.map { it.note.id })
                .groupBy { it.noteId ?: "" }
        } else {
            emptyMap()
        }

        for (result in topResults) {
            val note = result.note
            val blocks = blocksByNote[note.id].orEmpty()

            var blockHits = 0
            if (blocks.isNotEmpty()) {
                // Score each block by query-term overlap, take top 3.
                // matchesToken uses word boundaries for Latin terms and
                // substring matching for CJK terms (no \b between CJK chars).
                val scoredBlocks = blocks.map { block ->
                    // Fold the text side: queryTerms came from Tokenizer.tokenize
                    // (folded), so raw block text would never match inflections.
                    val lowerContent = Tokenizer.normalizeForMatch(block.content.lowercase())
                    val blockScore = queryTerms.count { Tokenizer.matchesToken(it, lowerContent) }
                    block to blockScore
                }.sortedByDescending { it.second }

                for ((block, _) in scoredBlocks.take(3).filter { it.second > 0 }) {
                    blockHits++
                    candidates.add(
                        EvidenceCandidate(
                            noteId = note.id,
                            noteTitle = note.title,
                            text = block.content,
                            blockId = block.id,
                            startOffset = block.startOffset,
                            endOffset = block.endOffset,
                            score = result.rawScore,
                            matchType = result.matchType,
                            noteImageUrl = note.imageUrl
                        )
                    )
                }
            }
            if (blockHits == 0) {
                // Passage-level linking: extract qualifying passage chunks (up to 3 for long/5,000-word notes)
                val canonicalText = NotesRepository.canonicalChunkText(note)
                val passageIndices = if (result.topPassageIndices.isNotEmpty()) {
                    result.topPassageIndices.take(3)
                } else {
                    listOfNotNull(result.topPassageIndex)
                }

                var extractedPassageCount = 0
                if (passageIndices.isNotEmpty()) {
                    // Fast path: retrieve persisted chunk metadata directly without re-chunking
                    val activeModel = try { (embeddingService as EmbeddingService?)?.activeModelName() ?: "" } catch (e: Throwable) { "" }
                    val storedChunks = if (activeModel.isNotBlank()) {
                        try {
                            (embeddingDao as EmbeddingDao?)?.getNotePassageEmbeddings(note.id, activeModel) ?: emptyList()
                        } catch (e: Throwable) {
                            emptyList()
                        }
                    } else emptyList()

                    val hasValidStoredChunks = storedChunks.isNotEmpty() && storedChunks.any { it.chunkText.isNotBlank() }

                    if (hasValidStoredChunks) {
                        val chunksByIndex = storedChunks.associateBy { it.chunkIndex }
                        for (pIdx in passageIndices) {
                            val chunk = chunksByIndex[pIdx] ?: continue
                            if (chunk.chunkText.isNotBlank()) {
                                val titleWithSection = if (!chunk.sectionHeader.isNullOrBlank()) {
                                    "${note.title} > ${chunk.sectionHeader}"
                                } else {
                                    note.title
                                }
                                candidates.add(
                                    EvidenceCandidate(
                                        noteId = note.id,
                                        noteTitle = titleWithSection,
                                        text = chunk.chunkText,
                                        blockId = null,
                                        startOffset = chunk.startOffset,
                                        endOffset = chunk.endOffset,
                                        score = result.rawScore,
                                        matchType = result.matchType,
                                        noteImageUrl = note.imageUrl
                                    )
                                )
                                extractedPassageCount++
                            }
                        }
                    }

                    // Fallback to on-the-fly chunking if no stored chunk text available
                    if (extractedPassageCount == 0 && canonicalText.isNotBlank()) {
                        val segments = noteBlockAdapter.chunkText(note.id, note.title, canonicalText)
                        for (pIdx in passageIndices) {
                            if (pIdx in segments.indices) {
                                val matchedSegment = segments[pIdx]
                                if (matchedSegment.content.isNotBlank()) {
                                    val expandedText = noteBlockAdapter.expandToParentContext(matchedSegment, canonicalText, maxChars = 1600)
                                    val titleWithSection = if (!matchedSegment.headerContext.isNullOrBlank()) {
                                        "${note.title} > ${matchedSegment.headerContext}"
                                    } else {
                                        note.title
                                    }
                                    candidates.add(
                                        EvidenceCandidate(
                                            noteId = note.id,
                                            noteTitle = titleWithSection,
                                            text = expandedText,
                                            blockId = null,
                                            startOffset = matchedSegment.startOffset,
                                            endOffset = matchedSegment.endOffset,
                                            score = result.rawScore,
                                            matchType = result.matchType,
                                            noteImageUrl = note.imageUrl
                                        )
                                    )
                                    extractedPassageCount++
                                }
                            }
                        }
                    }
                }

                if (extractedPassageCount == 0) {
                    // Fall back to SmartSnippetExtractor if no passage match
                    val snippet = smartSnippetExtractor.extractSnippet(note.plainText, normalizedQuery)
                    if (snippet.isNotBlank()) {
                        val snippetStart = note.plainText.indexOf(snippet).coerceAtLeast(0)
                        candidates.add(
                            EvidenceCandidate(
                                noteId = note.id,
                                noteTitle = note.title,
                                text = snippet,
                                blockId = null,
                                startOffset = snippetStart,
                                endOffset = snippetStart + snippet.length,
                                score = result.rawScore,
                                matchType = result.matchType,
                                noteImageUrl = note.imageUrl
                            )
                        )
                    }
                }
            }
        }

        // ── 4. Graph RAG Multi-Hop Neighborhood Expansion ──────────────────
        // For the top retrieved seed notes, traverse explicit links, wikilinks,
        // and semantic connections in the note_links graph database.
        // Explicit user wikilinks ([[...]]) are authoritative cross-domain bridges.
        // Rule-generated or automated links must satisfy query drift/relevance guards
        // to prevent context pollution from uncurated edges.
        val seedNoteIds = topResults.map { it.note.id }.toSet()
        val graphExpandedCandidates = mutableListOf<EvidenceCandidate>()
        val seenGraphNoteIds = mutableSetOf<String>()

        val topSeedResults = topResults.take(3)
        for (seed in topSeedResults) {
            try {
                val links = noteLinkDao.getLinksForNote(seed.note.id).first()
                for (link in links) {
                    // Only traverse links meeting precision confidence floor
                    if (link.confidence < 0.60f) continue

                    val targetId = if (link.sourceNoteId == seed.note.id) link.targetNoteId else link.sourceNoteId
                    if (targetId !in seedNoteIds && targetId !in seenGraphNoteIds) {
                        val neighbor = noteDao.getNoteById(targetId) ?: continue
                        if (neighbor.plainText.isBlank()) continue

                        // Relevance & Drift Guard for Graph Neighbors:
                        // Explicit human-created links ("references", createdBy == "user") are authoritative
                        // contextual links. Rule-generated or uncurated links MUST pass topical drift gate
                        // (lexical overlap with query in title or body).
                        val isExplicitUserLink = link.createdBy == "user" || link.linkType == "references"
                        if (!isExplicitUserLink) {
                            val passesNeighborGate = hasTopicalQueryOverlap(
                                queryTermSet = queryTermSet,
                                noteTitle = neighbor.title,
                                notePlainText = neighbor.plainText
                            )
                            if (!passesNeighborGate) continue
                        }

                        seenGraphNoteIds.add(targetId)
                        val relationLabel = when (link.linkType) {
                            "references" -> "linked from"
                            "supports" -> "supports"
                            "contradicts" -> "contradicts"
                            "builds_on" -> "builds on"
                            else -> "connected to"
                        }
                        val snippet = smartSnippetExtractor.extractSnippet(neighbor.plainText, normalizedQuery)
                            .ifBlank { neighbor.plainText.take(400).trim() }
                        if (snippet.isNotBlank()) {
                            // 1-hop graph-propagated score: scaled by seed score and link confidence
                            val graphScore = seed.rawScore * link.confidence * 0.75f
                            if (graphScore >= 0.20f) {
                                graphExpandedCandidates.add(
                                    EvidenceCandidate(
                                        noteId = neighbor.id,
                                        noteTitle = "${neighbor.title} ($relationLabel [[${seed.note.title}]])",
                                        text = snippet,
                                        blockId = null,
                                        startOffset = 0,
                                        endOffset = snippet.length,
                                        score = graphScore,
                                        matchType = "graph",
                                        isGraphExpanded = true
                                    )
                                )
                            }

                            // 2-Hop Graph Traversal for very high-confidence explicit connections (>= 0.85)
                            if (link.confidence >= 0.85f && isExplicitUserLink) {
                                try {
                                    val secondHopLinks = noteLinkDao.getLinksForNote(neighbor.id).first()
                                    for (secondLink in secondHopLinks.take(3)) {
                                        if (secondLink.confidence < 0.85f) continue
                                        val twoHopTargetId = if (secondLink.sourceNoteId == neighbor.id) {
                                            secondLink.targetNoteId
                                        } else {
                                            secondLink.sourceNoteId
                                        }
                                        if (twoHopTargetId !in seedNoteIds && twoHopTargetId !in seenGraphNoteIds) {
                                            val twoHopNeighbor = noteDao.getNoteById(twoHopTargetId) ?: continue
                                            if (twoHopNeighbor.plainText.isBlank()) continue

                                            val isTwoHopExplicit = secondLink.createdBy == "user" || secondLink.linkType == "references"
                                            if (!isTwoHopExplicit) {
                                                val passes = hasTopicalQueryOverlap(
                                                    queryTermSet = queryTermSet,
                                                    noteTitle = twoHopNeighbor.title,
                                                    notePlainText = twoHopNeighbor.plainText
                                                )
                                                if (!passes) continue
                                            }

                                            seenGraphNoteIds.add(twoHopTargetId)
                                            val twoHopSnippet = smartSnippetExtractor.extractSnippet(twoHopNeighbor.plainText, normalizedQuery)
                                                .ifBlank { twoHopNeighbor.plainText.take(400).trim() }
                                            if (twoHopSnippet.isNotBlank()) {
                                                // 2-hop score decay factor: 0.50x
                                                val twoHopScore = seed.rawScore * link.confidence * secondLink.confidence * 0.50f
                                                if (twoHopScore >= 0.20f) {
                                                    graphExpandedCandidates.add(
                                                        EvidenceCandidate(
                                                            noteId = twoHopNeighbor.id,
                                                            noteTitle = "${twoHopNeighbor.title} (connected via [[${neighbor.title}]] from [[${seed.note.title}]])",
                                                            text = twoHopSnippet,
                                                            blockId = null,
                                                            startOffset = 0,
                                                            endOffset = twoHopSnippet.length,
                                                            score = twoHopScore,
                                                            matchType = "graph",
                                                            isGraphExpanded = true
                                                        )
                                                    )
                                                }
                                            }
                                        }
                                    }
                                } catch (e: Exception) {
                                    android.util.Log.w("RetrievalAgent", "2-hop graph expansion failed for note ${neighbor.id}", e)
                                }
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                android.util.Log.w("RetrievalAgent", "Graph expansion failed for note ${seed.note.id}", e)
            }
        }

        // ── 4B. Entity-Centric Graph Bridge (LightRAG-style dual graph) ─────
        // Bridge seed notes and query entities to co-mentioning notes via
        // entities + entity_mentions, even when no explicit note_links exist.
        if (entityDao != null && entityMentionDao != null && topSeedResults.isNotEmpty()) {
            try {
                val seedIds = topSeedResults.map { it.note.id }
                val seedMentions = entityMentionDao.getMentionsForNoteIdsSync(seedIds)
                val queryLower = normalizedQuery.lowercase()
                val allEntities = entityDao.getAllEntitiesSync()
                val entityById = allEntities.associateBy { it.id }

                val bridgeEntityIds = (seedMentions.map { it.entityId } +
                    allEntities.filter { it.canonicalName.length >= 2 && queryLower.contains(it.canonicalName.lowercase()) }
                        .map { it.id })
                    .distinct()
                    .take(8)

                if (bridgeEntityIds.isNotEmpty()) {
                    val coMentionNoteIds = entityMentionDao.getNoteIdsForEntitiesSync(bridgeEntityIds)
                    val topSeedScore = topSeedResults.first().rawScore
                    var entityHopsAdded = 0
                    for (coNoteId in coMentionNoteIds) {
                        if (entityHopsAdded >= 3) break
                        if (coNoteId in seedNoteIds || coNoteId in seenGraphNoteIds) continue
                        val neighbor = noteDao.getNoteById(coNoteId) ?: continue
                        if (neighbor.plainText.isBlank()) continue

                        if (!hasTopicalQueryOverlap(queryTermSet, neighbor.title, neighbor.plainText)) continue

                        val matchedEntityName = bridgeEntityIds
                            .mapNotNull { entityById[it]?.canonicalName }
                            .firstOrNull { neighbor.plainText.contains(it, ignoreCase = true) || neighbor.title.contains(it, ignoreCase = true) }
                            ?: "shared concept"

                        val snippet = smartSnippetExtractor.extractSnippet(neighbor.plainText, normalizedQuery)
                            .ifBlank { neighbor.plainText.take(400).trim() }
                        val entityScore = topSeedScore * 0.65f
                        if (snippet.isNotBlank() && entityScore >= 0.20f) {
                            seenGraphNoteIds.add(coNoteId)
                            entityHopsAdded++
                            graphExpandedCandidates.add(
                                EvidenceCandidate(
                                    noteId = neighbor.id,
                                    noteTitle = "${neighbor.title} (shared entity: $matchedEntityName)",
                                    text = snippet,
                                    blockId = null,
                                    startOffset = 0,
                                    endOffset = snippet.length,
                                    score = entityScore,
                                    matchType = "graph",
                                    isGraphExpanded = true,
                                    noteImageUrl = neighbor.imageUrl
                                )
                            )
                        }
                    }
                }
            } catch (e: Exception) {
                android.util.Log.w("RetrievalAgent", "Entity-bridge graph expansion failed", e)
            }
        }

        candidates.addAll(graphExpandedCandidates)

        return candidates.sortedByDescending { it.score }
            .distinctBy { "${it.noteId}:${it.text.hashCode()}" }
            .take(topK)
    }

    /**
     * Reciprocal Rank Fusion (k=60) across decomposed sub-query result lists,
     * preserving the highest-scoring passage metadata per note.
     */
    internal fun fuseMultiQueryResults(subLists: List<List<SearchResult>>): List<SearchResult> {
        if (subLists.isEmpty()) return emptyList()
        val rrfScores = LinkedHashMap<String, Float>()
        val bestResultByNote = LinkedHashMap<String, SearchResult>()

        for (list in subLists) {
            for ((rankIdx, res) in list.withIndex()) {
                val id = res.note.id
                rrfScores[id] = (rrfScores[id] ?: 0f) + (1.0f / (VectorSearch.RRF_K + rankIdx + 1))
                val existing = bestResultByNote[id]
                if (existing == null || res.rawScore > existing.rawScore) {
                    bestResultByNote[id] = res
                }
            }
        }

        val maxPossible = subLists.size.toFloat() / (VectorSearch.RRF_K + 1)
        return rrfScores.entries
            .sortedByDescending { it.value }
            .mapNotNull { (noteId, rrf) ->
                val base = bestResultByNote[noteId] ?: return@mapNotNull null
                val normalizedRrf = if (maxPossible > 0f) (rrf / maxPossible).coerceIn(0f, 1f) else base.rawScore
                val combined = maxOf(base.rawScore, normalizedRrf)
                base.copy(score = combined, rawScore = combined)
            }
    }

    companion object {
        /** Strong-semantic cutoff: above this, no lexical overlap is required. */
        const val DRIFT_STRONG_THRESHOLD = 0.50f

        /**
         * Relaxed cutoff for short queries (<=3 terms): with little text to
         * match on, e5 paraphrase scores run lower, so the no-overlap bar
         * drops to 0.40. No-overlap drift below the bar is still rejected.
         */
        const val DRIFT_STRONG_THRESHOLD_SHORT_QUERY = 0.40f

        fun driftStrongThreshold(queryTermCount: Int): Float =
            if (queryTermCount <= VectorSearch.SHORT_QUERY_MAX_TERMS) DRIFT_STRONG_THRESHOLD_SHORT_QUERY
            else DRIFT_STRONG_THRESHOLD

        /**
         * Drift gate for one search hit: non-semantic legs always pass;
         * semantic-only hits pass when strong or lexically overlapping the
         * note (title or body). Extracted for unit tests.
         */
        fun passesDriftGate(
            matchType: String,
            score: Float,
            queryTermSet: Set<String>,
            noteTitle: String,
            notePlainText: String,
            strongThreshold: Float
        ): Boolean {
            if (matchType != "semantic") return true
            if (score >= strongThreshold) return true
            val foldedPlain = Tokenizer.normalizeForMatch(notePlainText.lowercase())
            val foldedTitle = Tokenizer.normalizeForMatch(noteTitle.lowercase())
            return queryTermSet.any {
                Tokenizer.matchesToken(it, foldedPlain) ||
                    Tokenizer.matchesToken(it, foldedTitle)
            }
        }

        /**
         * Checks whether a candidate note has lexical query overlap in title or body.
         * Used to gate uncurated / rule-based graph connections from causing retrieval drift.
         */
        fun hasTopicalQueryOverlap(
            queryTermSet: Set<String>,
            noteTitle: String,
            notePlainText: String
        ): Boolean {
            if (queryTermSet.isEmpty()) return false
            val foldedPlain = Tokenizer.normalizeForMatch(notePlainText.lowercase())
            val foldedTitle = Tokenizer.normalizeForMatch(noteTitle.lowercase())
            return queryTermSet.any {
                Tokenizer.matchesToken(it, foldedPlain) ||
                    Tokenizer.matchesToken(it, foldedTitle)
            }
        }
    }
}
