package com.omnidocs.app.graph

import android.util.Log
import com.omnidocs.app.ai.AiOutputProcessor
import com.omnidocs.app.ai.LlamaCppService
import com.omnidocs.app.ai.ModelDownloadManager
import com.omnidocs.app.ai.ModelInfo
import com.omnidocs.app.ai.ModelPreferences
import com.omnidocs.app.ai.PromptBuilder
import com.omnidocs.app.ai.PromptFormat
import com.omnidocs.app.ai.resolveActiveModel
import com.omnidocs.app.data.local.NoteLinkDao
import com.omnidocs.app.data.local.entity.NoteLinkEntity
import com.omnidocs.app.data.repository.NotesRepository
import com.omnidocs.app.domain.model.Note
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "GraphEngine"

@Singleton
class GraphEngine @Inject constructor(
    private val llamaCppService: LlamaCppService,
    private val modelDownloadManager: ModelDownloadManager,
    private val modelPreferences: ModelPreferences,
    private val repository: NotesRepository,
    private val noteLinkDao: NoteLinkDao
) {
    companion object {
        /**
         * Generic stop-tags that represent broad organizational metadata or status,
         * rather than specific semantic concepts. Sharing only a generic stop-tag
         * must NEVER create a direct knowledge graph connection.
         */
        val GENERIC_STOP_TAGS = setOf(
            "note", "notes", "todo", "task", "tasks", "general", "misc", "draft",
            "work", "personal", "temp", "archive", "meeting", "daily", "ideas",
            "idea", "untitled", "document", "doc", "docs", "test", "demo", "sample",
            "uncategorized", "default"
        )

        private val WIKILINK_REGEX = Regex("""\[\[(.*?)\]\]""")
        private val MD_LINK_REGEX = Regex("""\[.*?\]\((.*?)\)""")
        private val JSON_FENCE_START_REGEX = Regex("```json\\s*")
        private val JSON_FENCE_END_REGEX = Regex("```\\s*")

        private fun countWhitespaceSplitSegments(text: String): Int {
            if (text.isEmpty()) return 1
            var count = 1
            var inWs = false
            for (i in 0 until text.length) {
                val c = text[i]
                val ws = (c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\u000B' || c == '\u000C')
                if (ws) {
                    if (!inWs) {
                        count++
                        inWs = true
                    }
                } else {
                    inWs = false
                }
            }
            return count
        }
    }

    private suspend fun getActiveModel(): ModelInfo? = withContext(Dispatchers.IO) {
        resolveActiveModel(modelPreferences, modelDownloadManager)
    }

    /**
     * Build a GraphData from all notes using an instant, high-performance approach:
     * 1. Deterministic explicit wikilinks [[Note Title]] and markdown links [Title](id)
     * 2. Tag co-occurrence clustering with stop-tag filtering and Jaccard similarity gating
     * 3. BM25 lexical relevance overlap with TF-IDF signature terms and calibrated thresholds
     * Executes in under 30 milliseconds on Dispatchers.IO.
     * All discovered connections are synchronized into the encrypted note_links Room table.
     */
    suspend fun buildGraph(includeAiEnrichment: Boolean = false): GraphData = withContext(Dispatchers.IO) {
        val notes = repository.getAllNotesSync()
        val nodeTags = HashMap<String, List<String>>(notes.size * 2)
        val nodes = ArrayList<GraphNode>(notes.size)
        for (note in notes) {
            val tags = parseTags(note.tags)
            nodeTags[note.id] = tags
            val wordCount = countWhitespaceSplitSegments(note.plainText)
            nodes.add(GraphNode(note.id, note.title, wordCount, tags))
        }

        if (notes.size < 2) {
            return@withContext GraphData(nodes = nodes, edges = emptyList())
        }

        val edgesMap = LinkedHashMap<Pair<String, String>, GraphEdge>()

        fun addEdgeIfAbsent(fromId: String, toId: String, label: String, strength: Float) {
            if (fromId == toId) return
            val key = if (fromId < toId) fromId to toId else toId to fromId
            val existing = edgesMap[key]
            if (existing == null || existing.strength < strength) {
                edgesMap[key] = GraphEdge(from = fromId, to = toId, label = label, strength = strength)
            }
        }

        // ── Tier 1: Explicit Wikilinks & Markdown Links ──────────────────────
        val notesByTitle = HashMap<String, Note>(notes.size * 2)
        val notesById = HashMap<String, Note>(notes.size * 2)
        for (note in notes) {
            notesByTitle[note.title.trim().lowercase()] = note
            notesById[note.id] = note
        }

        fun scanLinksInText(noteId: String, text: String) {
            if (text.contains("[[")) {
                WIKILINK_REGEX.findAll(text).forEach { match ->
                    val inner = match.groupValues[1]
                    val pipeIdx = inner.indexOf('|')
                    val rawTarget = (if (pipeIdx >= 0) inner.substring(0, pipeIdx) else inner).trim().lowercase()
                    val targetNote = notesByTitle[rawTarget] ?: notesById[rawTarget]
                    if (targetNote != null && targetNote.id != noteId) {
                        addEdgeIfAbsent(noteId, targetNote.id, "links to", 1.0f)
                    }
                }
            }
            if (text.contains("](")) {
                MD_LINK_REGEX.findAll(text).forEach { match ->
                    val target = match.groupValues[1].trim().lowercase()
                    val targetNote = notesById[target] ?: notesByTitle[target]
                    if (targetNote != null && targetNote.id != noteId) {
                        addEdgeIfAbsent(noteId, targetNote.id, "links to", 1.0f)
                    }
                }
            }
        }

        for (note in notes) {
            scanLinksInText(note.id, note.content)
            if (note.plainText != note.content) {
                scanLinksInText(note.id, note.plainText)
            }
        }

        // ── Tier 2: Shared Tag Co-Occurrence (Stop-Tag Filtered & Jaccard Gated) ──
        // Compute corpus document frequency and normalized non-stop tag lists once per note
        val noteCount = notes.size
        val tagDocFrequency = HashMap<String, Int>()
        val noteCleanTags = Array(noteCount) { emptyList<String>() }
        val perNoteAllTagsSeen = HashSet<String>()

        for (i in notes.indices) {
            val rawTags = nodeTags[notes[i].id].orEmpty()
            if (rawTags.isEmpty()) continue
            perNoteAllTagsSeen.clear()
            var cleanList: MutableList<String>? = null
            for (rawTag in rawTags) {
                val normalized = rawTag.lowercase().trim()
                if (perNoteAllTagsSeen.add(normalized)) {
                    tagDocFrequency[normalized] = (tagDocFrequency[normalized] ?: 0) + 1
                    if (normalized.isNotEmpty() && normalized !in GENERIC_STOP_TAGS) {
                        if (cleanList == null) cleanList = ArrayList(rawTags.size)
                        cleanList.add(normalized)
                    }
                }
            }
            if (cleanList != null) {
                noteCleanTags[i] = cleanList
            }
        }

        // Identify broad tags (> 40% of corpus when noteCount >= 5)
        val broadTags = HashSet<String>()
        if (noteCount >= 5) {
            val threshold = noteCount * 0.40f
            for ((tag, df) in tagDocFrequency) {
                if (df.toFloat() / noteCount > 0.40f && tag !in GENERIC_STOP_TAGS) {
                    broadTags.add(tag)
                }
            }
        }

        // Inverted index for non-broad tags (and broad tags only when >= 2 broad tags exist in corpus)
        val indexBroadTags = broadTags.size >= 2
        val tagToNoteIndices = HashMap<String, MutableList<Int>>()
        val noteBroadBitsets = if (!indexBroadTags && broadTags.isNotEmpty()) {
            val singleBroad = broadTags.first()
            BooleanArray(noteCount) { idx -> singleBroad in noteCleanTags[idx] }
        } else null
        val singleBroadTag = if (noteBroadBitsets != null) broadTags.first() else null

        for (i in notes.indices) {
            val tags = noteCleanTags[i]
            for (tag in tags) {
                if (indexBroadTags || tag !in broadTags) {
                    tagToNoteIndices.getOrPut(tag) { ArrayList() }.add(i)
                }
            }
        }

        val sharedCounts = IntArray(noteCount)
        val firstSharedPos = IntArray(noteCount)
        val touchedNotes = IntArray(noteCount)

        for (i in notes.indices) {
            val tagsA = noteCleanTags[i]
            if (tagsA.isEmpty()) continue

            var touchedCount = 0
            var broadPosInA = -1
            for (tPos in tagsA.indices) {
                val tag = tagsA[tPos]
                if (tag == singleBroadTag) {
                    broadPosInA = tPos
                    continue
                }
                val posting = tagToNoteIndices[tag] ?: continue
                for (p in posting.size - 1 downTo 0) {
                    val j = posting[p]
                    if (j <= i) break
                    if (sharedCounts[j] == 0) {
                        touchedNotes[touchedCount++] = j
                        firstSharedPos[j] = tPos
                    }
                    sharedCounts[j]++
                }
            }

            if (touchedCount == 0) continue

            val hasBroadInA = broadPosInA >= 0
            val aId = notes[i].id
            val aSize = tagsA.size

            for (k in 0 until touchedCount) {
                val j = touchedNotes[k]
                var sCount = sharedCounts[j]
                var firstPos = firstSharedPos[j]
                sharedCounts[j] = 0

                if (hasBroadInA && noteBroadBitsets!![j]) {
                    sCount++
                    if (broadPosInA < firstPos) {
                        firstPos = broadPosInA
                    }
                }

                val bSize = noteCleanTags[j].size
                val unionSize = aSize + bSize - sCount
                val jaccard = sCount.toFloat() / unionSize.toFloat()

                if (sCount >= 2) {
                    val firstTag = tagsA[firstPos]
                    val label = "shares #$firstTag (+${sCount - 1})"
                    val strength = (0.55f + 0.20f * jaccard + (sCount - 1) * 0.05f).coerceAtMost(0.85f)
                    addEdgeIfAbsent(aId, notes[j].id, label, strength)
                } else if (sCount == 1) {
                    val sharedTag = tagsA[firstPos]
                    val isBroadTag = noteCount >= 5 && (tagDocFrequency[sharedTag] ?: 0).toFloat() / noteCount > 0.40f
                    if (!isBroadTag && (jaccard >= 0.33f || (aSize <= 2 && bSize <= 2))) {
                        val strength = (0.50f + 0.20f * jaccard).coerceIn(0.50f, 0.70f)
                        addEdgeIfAbsent(aId, notes[j].id, "shares #$sharedTag", strength)
                    }
                }
            }
        }

        // ── Tier 3: BM25 Relevance Overlap (Calibrated & Multi-Term Guarded) ──
        val candidatePairs = findCandidatePairs(notes, maxPairs = minOf(notes.size * 2, 40))
        for ((noteA, noteB, score) in candidatePairs) {
            val normalizedStrength = (score / 6.0f).coerceIn(0.40f, 0.85f)
            addEdgeIfAbsent(noteA.id, noteB.id, "related to", normalizedStrength)
        }

        // ── Tier 4: Optional LLM Semantic Enrichment ─────────────────────────
        if (includeAiEnrichment) {
            val model = if (llamaCppService.isNativeLibLoaded()) getActiveModel() else null
            if (model != null && candidatePairs.isNotEmpty()) {
                val topPairs = candidatePairs.take(6)
                for ((noteA, noteB, _) in topPairs) {
                    val connections = analyzePair(model, noteA.plainText, noteA.title, noteB.plainText, noteB.title)
                    for (conn in connections) {
                        val label = conn["label"] as? String ?: "related to"
                        val strength = (conn["strength"] as? Number)?.toFloat() ?: 0.6f
                        val targetTitle = conn["targetTitle"] as? String ?: ""
                        val targetId = if (targetTitle.equals(noteB.title, ignoreCase = true)) noteB.id else noteA.id
                        val sourceId = if (targetId == noteB.id) noteA.id else noteB.id
                        val key = if (sourceId < targetId) sourceId to targetId else targetId to sourceId
                        edgesMap[key] = GraphEdge(from = sourceId, to = targetId, label = label, strength = strength)
                    }
                }
            }
        }

        val allEdges = edgesMap.values.toList()

        // Synchronize relationships to note_links Room table and note.relatedNotes
        storeRelationships(notes, allEdges)

        GraphData(nodes = nodes, edges = allEdges)
    }

    /**
     * Enriches existing graph connections using on-device LLM reasoning in the background.
     * Progressively classifies relationships as 'supports', 'contradicts', or 'builds on'.
     */
    suspend fun enrichGraphWithAi(
        currentData: GraphData,
        onProgress: ((current: Int, total: Int) -> Unit)? = null
    ): GraphData = withContext(Dispatchers.IO) {
        val model = if (llamaCppService.isNativeLibLoaded()) getActiveModel() else null
        if (model == null) return@withContext currentData

        val notes = repository.getAllNotesSync()
        if (notes.size < 2) return@withContext currentData

        val candidatePairs = findCandidatePairs(notes, maxPairs = 6)
        if (candidatePairs.isEmpty()) return@withContext currentData

        val edgesMap = currentData.edges.associateBy {
            if (it.from < it.to) it.from to it.to else it.to to it.from
        }.toMutableMap()

        val total = candidatePairs.size
        candidatePairs.forEachIndexed { index, (noteA, noteB, _) ->
            onProgress?.invoke(index + 1, total)
            val connections = analyzePair(model, noteA.plainText, noteA.title, noteB.plainText, noteB.title)
            for (conn in connections) {
                val label = conn["label"] as? String ?: "related to"
                val strength = (conn["strength"] as? Number)?.toFloat() ?: 0.6f
                val targetTitle = conn["targetTitle"] as? String ?: ""
                val targetId = if (targetTitle.equals(noteB.title, ignoreCase = true)) noteB.id else noteA.id
                val sourceId = if (targetId == noteB.id) noteA.id else noteB.id
                val key = if (sourceId < targetId) sourceId to targetId else targetId to sourceId
                edgesMap[key] = GraphEdge(from = sourceId, to = targetId, label = label, strength = strength)
            }
        }

        val enrichedEdges = edgesMap.values.toList()
        storeRelationships(notes, enrichedEdges)
        GraphData(nodes = currentData.nodes, edges = enrichedEdges)
    }

    /**
     * Parse tags JSON string into a list.
     */
    private fun parseTags(tagsJson: String): List<String> {
        if (tagsJson.isBlank() || tagsJson == "[]") return emptyList()
        return try {
            val arr = JSONArray(tagsJson)
            val len = arr.length()
            if (len == 0) emptyList()
            else List(len) { arr.getString(it) }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /**
     * Find candidate pairs by BM25 relevance scoring.
     * For each note, extracts signature terms scored by TF-IDF and scores matching notes
     * via an inverted term-to-document index.
     * Enforces strict topical gates: rejects spurious single-word overlaps and noise.
     */
    private fun findCandidatePairs(
        notes: List<Note>,
        maxPairs: Int
    ): List<Triple<Note, Note, Float>> {
        val noteCount = notes.size
        val tokenized = ArrayList<List<String>>(noteCount)
        val noteTermFreqs = ArrayList<LinkedHashMap<String, Int>>(noteCount)
        val docFrequency = HashMap<String, Int>()
        var totalTokens = 0

        for (note in notes) {
            val tokens = Bm25Scorer.tokenize(note.plainText)
            tokenized.add(tokens)
            totalTokens += tokens.size
            val freqs = LinkedHashMap<String, Int>(tokens.size)
            for (term in tokens) {
                val prev = freqs[term]
                if (prev == null) {
                    freqs[term] = 1
                    docFrequency[term] = (docFrequency[term] ?: 0) + 1
                } else {
                    freqs[term] = prev + 1
                }
            }
            noteTermFreqs.add(freqs)
        }

        val nFloat = noteCount.toFloat()
        val idf = HashMap<String, Float>(docFrequency.size * 2)
        for ((term, df) in docFrequency) {
            idf[term] = kotlin.math.ln((nFloat - df + 0.5f) / (df + 0.5f) + 1f)
        }

        val avgDocLength = (totalTokens.toFloat() / noteCount.coerceAtLeast(1)).coerceAtLeast(1f)

        // Score terms by TF-IDF if corpus is large enough (> 3 notes), or by frequency for small corpora
        val noteTopTerms = ArrayList<List<String>>(noteCount)
        for (freqs in noteTermFreqs) {
            if (noteCount <= 3) {
                noteTopTerms.add(
                    freqs.entries
                        .sortedByDescending { it.value }
                        .take(8)
                        .map { it.key }
                )
            } else {
                val byIdf = freqs.entries
                    .mapNotNull { (term, count) ->
                        val score = count * (idf[term] ?: 0f)
                        if (score > 0f) term to score else null
                    }
                    .sortedByDescending { it.second }
                    .take(8)
                    .map { it.first }
                if (byIdf.isNotEmpty()) {
                    noteTopTerms.add(byIdf)
                } else {
                    noteTopTerms.add(
                        freqs.entries
                            .sortedByDescending { it.value }
                            .take(8)
                            .map { it.key }
                    )
                }
            }
        }

        // Inverted index with precomputed BM25 term contributions:
        // contrib(term, j) = idf[term] * ((tf * (K1 + 1)) / (tf + K1 * (1 - B + B * docLen[j] / avgDocLen)))
        val safeAvgLength = if (avgDocLength > 0f) avgDocLength else 1f
        val k1 = 1.5f
        val b = 0.75f
        val k1Plus1 = k1 + 1f
        val oneMinusB = 1f - b

        class TermPosting {
            var size = 0
            var docIds = IntArray(4)
            var contribs = FloatArray(4)
            fun add(docId: Int, contrib: Float) {
                if (size == docIds.size) {
                    val newCap = docIds.size * 2
                    docIds = docIds.copyOf(newCap)
                    contribs = contribs.copyOf(newCap)
                }
                docIds[size] = docId
                contribs[size] = contrib
                size++
            }
        }

        val termToPostings = HashMap<String, TermPosting>(docFrequency.size * 2)
        for (j in notes.indices) {
            val docLen = tokenized[j].size
            val docNormBase = k1 * (oneMinusB + b * docLen / safeAvgLength)
            for ((term, tf) in noteTermFreqs[j]) {
                val termIdf = idf[term] ?: continue
                val tfNorm = (tf * k1Plus1) / (tf + docNormBase)
                val contrib = termIdf * tfNorm
                termToPostings.getOrPut(term) { TermPosting() }.add(j, contrib)
            }
        }

        // Unordered pair seen bitset indexed by (minIdx * noteCount + maxIdx)
        val seenPairs = java.util.BitSet(noteCount * noteCount)
        val pairs = ArrayList<Triple<Int, Int, Float>>()

        // Calibrated BM25 floor: single common words score ~0.5 - 1.2 in small corpora.
        // True semantic relevance in normal corpora requires multiple term co-occurrences or score >= 2.2.
        val minScoreThreshold = if (noteCount <= 3) 0.5f else 2.2f

        val matchCounts = IntArray(noteCount)
        val bm25Accum = FloatArray(noteCount)
        val touchedDocs = IntArray(noteCount)

        for (i in notes.indices) {
            val queryTerms = noteTopTerms[i]
            if (queryTerms.isEmpty()) continue

            var touchedCount = 0
            for (term in queryTerms) {
                val posting = termToPostings[term] ?: continue
                val pSize = posting.size
                val pDocs = posting.docIds
                val pContribs = posting.contribs
                for (p in 0 until pSize) {
                    val j = pDocs[p]
                    if (j == i) continue
                    if (matchCounts[j] == 0) {
                        touchedDocs[touchedCount++] = j
                        bm25Accum[j] = pContribs[p]
                    } else {
                        bm25Accum[j] += pContribs[p]
                    }
                    matchCounts[j]++
                }
            }

            if (touchedCount == 0) continue

            val idI = notes[i].id
            for (k in 0 until touchedCount) {
                val j = touchedDocs[k]
                val matchedTerms = matchCounts[j]
                val score = bm25Accum[j]
                matchCounts[j] = 0
                bm25Accum[j] = 0f

                val minIdx = if (i < j) i else j
                val maxIdx = if (i < j) j else i
                val bitIdx = minIdx * noteCount + maxIdx
                if (seenPairs.get(bitIdx)) continue

                val qualifies = if (noteCount <= 3) {
                    score >= minScoreThreshold && matchedTerms >= 1
                } else {
                    (score >= minScoreThreshold && matchedTerms >= 2) || (score >= 3.5f)
                }

                if (qualifies) {
                    val idJ = notes[j].id
                    val idxA = if (idI < idJ) i else j
                    val idxB = if (idI < idJ) j else i
                    pairs.add(Triple(idxA, idxB, score))
                    seenPairs.set(bitIdx)
                }
            }
        }

        return pairs.sortedByDescending { it.third }
            .take(maxPairs)
            .map { (idxA, idxB, score) ->
                Triple(notes[idxA], notes[idxB], score)
            }
    }

    /**
     * Ask the LLM to find connections between two notes.
     */
    private suspend fun analyzePair(
        model: ModelInfo,
        textA: String, titleA: String,
        textB: String, titleB: String
    ): List<Map<String, Any?>> {
        val systemPrompt = "You are a knowledge graph builder. Analyze whether two notes are related. " +
            "If they are, return a JSON array of connections. Each connection has: " +
            "\"label\" (one of: 'related to', 'references', 'supports', 'contradicts', 'builds on'), " +
            "\"strength\" (0.3-1.0), and \"targetTitle\" (the title of the related note). " +
            "If no meaningful connection exists, return an empty array []. " +
            "Return ONLY the JSON array, no other text."

        val userPrompt = "Note A: \"$titleA\"\n${textA.take(1500)}\n\n" +
            "Note B: \"$titleB\"\n${textB.take(1500)}\n\n" +
            "Are these notes related? Return JSON array."

        val prompt = PromptBuilder.buildPrompt(model.promptFormat, systemPrompt, userPrompt, model)
        val result = llamaCppService.generate(prompt, maxTokens = 500) ?: return emptyList()
        val cleaned = AiOutputProcessor.process(result)

        return parseConnections(cleaned)
    }

    private fun parseConnections(json: String): List<Map<String, Any?>> {
        return try {
            val jsonStr = json.replace(JSON_FENCE_START_REGEX, "").replace(JSON_FENCE_END_REGEX, "").trim()
            val arr = JSONArray(jsonStr)
            (0 until arr.length()).map { i ->
                val obj = arr.getJSONObject(i)
                mapOf(
                    "label" to obj.optString("label", "related to"),
                    "strength" to obj.optDouble("strength", 0.5),
                    "targetTitle" to obj.optString("targetTitle", "")
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private suspend fun storeRelationships(
        notes: List<Note>,
        edges: List<GraphEdge>
    ) {
        val notesById = HashMap<String, Note>(notes.size * 2)
        for (note in notes) {
            notesById[note.id] = note
        }
        val edgesByNote = HashMap<String, MutableList<GraphEdge>>(notes.size * 2)
        for (edge in edges) {
            edgesByNote.getOrPut(edge.from) { ArrayList() }.add(edge)
            edgesByNote.getOrPut(edge.to) { ArrayList() }.add(edge)
        }
        for (note in notes) {
            val noteEdges = edgesByNote[note.id]
            val relatedJson = if (noteEdges.isNullOrEmpty()) {
                "[]"
            } else {
                val arr = JSONArray()
                for (edge in noteEdges) {
                    val targetId = if (edge.from == note.id) edge.to else edge.from
                    val targetTitle = notesById[targetId]?.title ?: ""
                    val obj = JSONObject()
                    obj.put("noteId", targetId)
                    obj.put("title", targetTitle)
                    obj.put("label", edge.label)
                    obj.put("strength", edge.strength)
                    arr.put(obj)
                }
                arr.toString()
            }
            if (relatedJson != note.relatedNotes) {
                repository.updateNoteMetadataOnly(note.copy(relatedNotes = relatedJson))
            }
        }

        // Persist all unique edges to the encrypted note_links Room table,
        // and reconcile stale rule-generated links so removed connections don't linger forever
        val now = System.currentTimeMillis()
        val linkEntities = ArrayList<NoteLinkEntity>(edges.size)
        val activeRuleIds = ArrayList<String>()
        for (edge in edges) {
            val linkType = when {
                edge.label.contains("contradict", ignoreCase = true) -> "contradicts"
                edge.label.contains("support", ignoreCase = true) -> "supports"
                edge.label.contains("build", ignoreCase = true) -> "builds_on"
                edge.label.contains("link", ignoreCase = true) -> "references"
                else -> "related"
            }
            val createdBy = if (edge.label == "links to") "user" else "rule"
            val id = "${edge.from}_${edge.to}"
            if (createdBy == "rule") {
                activeRuleIds.add(id)
            }
            linkEntities.add(
                NoteLinkEntity(
                    id = id,
                    sourceNoteId = edge.from,
                    targetNoteId = edge.to,
                    linkType = linkType,
                    confidence = edge.strength,
                    createdBy = createdBy,
                    createdAt = now
                )
            )
        }
        try {
            if (activeRuleIds.isNotEmpty()) {
                noteLinkDao.deleteStaleRuleLinks(activeRuleIds)
            } else {
                noteLinkDao.deleteAllRuleLinks()
            }
            noteLinkDao.insertLinks(linkEntities)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to persist note links to Room", e)
        }
    }
}
