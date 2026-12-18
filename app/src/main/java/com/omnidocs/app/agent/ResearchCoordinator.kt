package com.omnidocs.app.agent

import com.omnidocs.app.ai.ModelDownloadManager
import com.omnidocs.app.ai.ModelPreferences
import com.omnidocs.app.ai.resolveActiveModel
import com.omnidocs.app.data.local.NoteDao
import com.omnidocs.app.search.EmbeddingService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import javax.inject.Inject
import javax.inject.Singleton

data class GroundedResearchResult(
    val jobId: String,
    val question: String,
    val answer: String,
    val citations: List<Citation>,
    val confidence: String,
    val isVerified: Boolean,
    val insufficientEvidence: Boolean,
    val queryType: String,
    val durationMs: Long,
    val ruleBased: Boolean = false,
    /** True when generation was cut short (token/context/thermal/stall). */
    val answerIncomplete: Boolean = false,
    /** Native stop reason name (StopReason.name): "eos", "max_tokens", ... */
    val stopReason: String = "unknown",
    /** True when served directly from [RagAnswerCache] without re-running generation. */
    val fromCache: Boolean = false,
    /** Number of adaptive query-rewrite retrieval retries performed. */
    val rewriteAttempts: Int = 0
)

/**
 * Coordinator implementing Workflow 3: "Evidence-backed Ask" (Agentic Hybrid RAG).
 *
 * Orchestrates:
 *   Answer Cache -> History-Aware Query Rewrite -> Query Classifier + Adaptive Weights
 *   -> Hybrid Retrieval (with Metadata Filters & Graph RAG) -> Document Grader
 *   -> [Bounded Rewrite Retry if empty/unverified] -> Grounded Answer Generation
 *   -> Verification & Surgical Self-Correction -> Local Telemetry & Self-Improvement Feedback.
 */
@Singleton
class ResearchCoordinator(
    private val agentCoordinator: AgentCoordinator,
    private val queryClassifierAgent: QueryClassifierAgent,
    private val retrievalAgent: RetrievalAgent,
    private val answerAgent: AnswerAgent,
    private val verificationAgent: VerificationAgent,
    private val queryRewriter: QueryRewriter?,
    private val documentGrader: DocumentGrader?,
    private val contextualCompressor: ContextualCompressor?,
    private val ragAnswerCache: RagAnswerCache?,
    private val selfImprovementEngine: RagSelfImprovementEngine?,
    private val noteDao: NoteDao?,
    private val embeddingService: EmbeddingService?,
    private val modelPreferences: ModelPreferences?,
    private val modelDownloadManager: ModelDownloadManager?,
    @Suppress("UNUSED_PARAMETER") dummy: Unit?
) {
    @Inject
    constructor(
        agentCoordinator: AgentCoordinator,
        queryClassifierAgent: QueryClassifierAgent,
        retrievalAgent: RetrievalAgent,
        answerAgent: AnswerAgent,
        verificationAgent: VerificationAgent,
        queryRewriter: QueryRewriter,
        documentGrader: DocumentGrader,
        contextualCompressor: ContextualCompressor,
        ragAnswerCache: RagAnswerCache,
        selfImprovementEngine: RagSelfImprovementEngine,
        noteDao: NoteDao,
        embeddingService: EmbeddingService,
        modelPreferences: ModelPreferences,
        modelDownloadManager: ModelDownloadManager
    ) : this(
        agentCoordinator, queryClassifierAgent, retrievalAgent, answerAgent, verificationAgent,
        queryRewriter, documentGrader, contextualCompressor, ragAnswerCache, selfImprovementEngine,
        noteDao, embeddingService, modelPreferences, modelDownloadManager, null
    )

    /** Secondary constructor preserving compatibility with existing unit tests. */
    constructor(
        agentCoordinator: AgentCoordinator,
        queryClassifierAgent: QueryClassifierAgent,
        retrievalAgent: RetrievalAgent,
        answerAgent: AnswerAgent,
        verificationAgent: VerificationAgent
    ) : this(
        agentCoordinator, queryClassifierAgent, retrievalAgent, answerAgent, verificationAgent,
        null, DocumentGrader(), ContextualCompressor(), null, null, null, null, null, null, null
    )

    /**
     * Executes evidence-backed research Q&A with adaptive retrieval, document grading,
     * caching, self-correction, and local self-improvement telemetry.
     */
    suspend fun executeGroundedAsk(
        question: String,
        language: String = "en",
        privacyMode: PrivacyMode = PrivacyMode.LOCAL_ONLY,
        searchQuery: String = question,
        conversationHistory: List<Pair<String, String>> = emptyList(),
        bypassCache: Boolean = false,
        onAnswerToken: (String) -> Unit = {}
    ): GroundedResearchResult = withContext(Dispatchers.IO) {
        val startTime = System.currentTimeMillis()
        selfImprovementEngine?.ensureAliasesLoaded()

        val activeLlmId = try {
            if (modelPreferences != null && modelDownloadManager != null) {
                resolveActiveModel(modelPreferences, modelDownloadManager)?.id ?: "rule_based"
            } else "unknown"
        } catch (_: Exception) {
            "unknown"
        }
        val corpusWatermark = try {
            val maxUpdated = noteDao?.getMaxUpdatedAtSync() ?: 0L
            val maxDeleted = noteDao?.getMaxDeletedAtSync() ?: 0L
            val activeCount = noteDao?.countActiveNotesSync() ?: 0
            maxUpdated xor (maxDeleted * 31L) xor (activeCount.toLong() shl 40)
        } catch (_: Exception) {
            0L
        }
        val effectiveSearchQuery = queryRewriter?.rewriteWithHistory(searchQuery, conversationHistory)
            ?: searchQuery
        val preliminaryStrategy = try {
            queryClassifierAgent.classify(effectiveSearchQuery)
        } catch (_: Exception) {
            null
        }
        // Never serve stale cached answers for aggregate/time-sensitive queries (task counts, overdue checks)
        val allowAnswerCache = preliminaryStrategy?.isAggregateQuery != true

        // 0. Check Answer Cache for standalone non-aggregate queries
        if (allowAnswerCache && !bypassCache && conversationHistory.isEmpty() && ragAnswerCache != null) {
            val cached = ragAnswerCache.get(question, language, activeLlmId, corpusWatermark)
            if (cached != null) {
                return@withContext cached.copy(
                    durationMs = System.currentTimeMillis() - startTime,
                    fromCache = true
                )
            }
        }

        val job = agentCoordinator.createJob(
            jobType = "WORKFLOW_EVIDENCE_BACKED_ASK",
            inputRefsJson = "{\"question\":\"${escapeJsonString(question)}\"}"
        )
        val jobId = job.id

        try {
            // 1. History-aware query normalization & Query Classification (0% -> 20%)
            val classifyStart = System.currentTimeMillis()
            agentCoordinator.updateProgress(jobId, 15)

            val classifyInput = AgentInput(
                type = "CLASSIFY_QUERY",
                payload = mapOf("query" to effectiveSearchQuery)
            )
            val classifyResult = agentCoordinator.runAgent(jobId, queryClassifierAgent, classifyInput, privacyMode, isFinalStep = false)
            val classifySuccess = classifyResult as? AgentResult.Success
            val queryTypeStr = classifySuccess?.payload?.get("queryType") as? String ?: "MIXED"
            val queryTypeEnum = try { QueryType.valueOf(queryTypeStr) } catch (_: Exception) { QueryType.MIXED }
            val rawBm25Weight = classifySuccess?.payload?.get("bm25Weight")?.toString()?.toFloatOrNull() ?: 0.5f
            val rawSemanticWeight = classifySuccess?.payload?.get("semanticWeight")?.toString()?.toFloatOrNull() ?: 0.5f
            val useRrf = classifySuccess?.payload?.get("useRrf") as? Boolean ?: true
            val topK = (classifySuccess?.payload?.get("topK") as? Number)?.toInt() ?: 10
            val preferTaskNotes = classifySuccess?.payload?.get("preferTaskNotes") as? Boolean ?: false
            val preferEntityNotes = classifySuccess?.payload?.get("preferEntityNotes") as? Boolean ?: false
            val isGlobalSummary = classifySuccess?.payload?.get("isGlobalSummary") as? Boolean ?: false
            val isAggregateQuery = classifySuccess?.payload?.get("isAggregateQuery") as? Boolean ?: false
            val dateRangeStartMs = (classifySuccess?.payload?.get("dateRangeStartMs") as? Number)?.toLong()
            val dateRangeEndMs = (classifySuccess?.payload?.get("dateRangeEndMs") as? Number)?.toLong()

            // Apply learned adaptive fusion weights & per-model score floor if available
            val (bm25Weight, semanticWeight) = selfImprovementEngine?.getAdaptiveWeights(
                queryType = queryTypeEnum,
                defaultBm25 = rawBm25Weight,
                defaultSemantic = rawSemanticWeight
            ) ?: (rawBm25Weight to rawSemanticWeight)

            val activeEmbedModel = try {
                embeddingService?.activeModelName() ?: ""
            } catch (_: Exception) {
                ""
            }
            val calibratedFloor = if (activeEmbedModel.isNotBlank() && selfImprovementEngine != null) {
                val floor = selfImprovementEngine.getCalibratedScoreFloor(activeEmbedModel, -1f)
                if (floor > 0f) floor else null
            } else null

            val classifyMs = System.currentTimeMillis() - classifyStart
            ensureActive()

            // Helper to execute Retrieval + Document Grading for a given query
            data class RetrievalPass(
                val candidatesJson: String,
                val insufficientEvidence: Boolean,
                val bm25LegCount: Int,
                val semanticLegCount: Int,
                val graphLegCount: Int,
                val topScore: Float,
                val graphNoteIds: Set<String>,
                val gradedDropped: Int,
                val retrieveMs: Long,
                val gradeMs: Long
            )

            suspend fun runRetrievalAndGrading(
                queryForPass: String,
                passBm25: Float,
                passSemantic: Float,
                passUseRrf: Boolean
            ): RetrievalPass {
                val rStart = System.currentTimeMillis()
                val payload = mutableMapOf(
                    "query" to queryForPass,
                    "queryType" to queryTypeStr,
                    "bm25Weight" to passBm25.toString(),
                    "semanticWeight" to passSemantic.toString(),
                    "useRrf" to passUseRrf.toString(),
                    "topK" to topK.toString(),
                    "preferTaskNotes" to preferTaskNotes.toString(),
                    "preferEntityNotes" to preferEntityNotes.toString(),
                    "isGlobalSummary" to isGlobalSummary.toString(),
                    "isAggregateQuery" to isAggregateQuery.toString()
                )
                dateRangeStartMs?.let { payload["dateRangeStartMs"] = it.toString() }
                dateRangeEndMs?.let { payload["dateRangeEndMs"] = it.toString() }
                calibratedFloor?.let { payload["customScoreFloor"] = it.toString() }

                val rResult = agentCoordinator.runAgent(
                    jobId, retrievalAgent,
                    AgentInput(type = "RETRIEVE_EVIDENCE", payload = payload),
                    privacyMode, isFinalStep = false
                )
                val rMs = System.currentTimeMillis() - rStart
                val rSuccess = rResult as? AgentResult.Success
                val rawCandidatesJson = rSuccess?.payload?.get("candidatesJson") as? String ?: "[]"
                val rawInsufficient = rSuccess?.payload?.get("insufficientEvidence") as? Boolean ?: (rawCandidatesJson == "[]")
                val bm25Count = (rSuccess?.payload?.get("bm25LegCount") as? Number)?.toInt() ?: 0
                val semanticCount = (rSuccess?.payload?.get("semanticLegCount") as? Number)?.toInt() ?: 0
                val graphCount = (rSuccess?.payload?.get("graphLegCount") as? Number)?.toInt() ?: 0
                val topScore = (rSuccess?.payload?.get("topScore") as? Number)?.toFloat() ?: 0f
                val graphIdsJson = rSuccess?.payload?.get("graphNoteIdsJson") as? String ?: "[]"
                val graphIds = mutableSetOf<String>()
                try {
                    val arr = JSONArray(graphIdsJson)
                    for (i in 0 until arr.length()) {
                        val id = arr.optString(i)
                        if (id.isNotBlank()) graphIds.add(id)
                    }
                } catch (_: Exception) { /* ignore */ }

                val gStart = System.currentTimeMillis()
                val grader = documentGrader
                val graded = if (!rawInsufficient && grader != null) {
                    grader.gradeCandidatesJson(queryForPass, rawCandidatesJson)
                } else {
                    GradingOutcome(rawCandidatesJson, if (rawInsufficient) 0 else 1, 0, topScore)
                }
                val compressedJson = if (!rawInsufficient && graded.keptCount > 0 && contextualCompressor != null) {
                    contextualCompressor.compressCandidatesJson(queryForPass, graded.filteredCandidatesJson)
                } else {
                    graded.filteredCandidatesJson
                }
                val gMs = System.currentTimeMillis() - gStart

                return RetrievalPass(
                    candidatesJson = compressedJson,
                    insufficientEvidence = rawInsufficient || graded.keptCount == 0 || compressedJson == "[]",
                    bm25LegCount = bm25Count,
                    semanticLegCount = semanticCount,
                    graphLegCount = graphCount,
                    topScore = topScore,
                    graphNoteIds = graphIds,
                    gradedDropped = graded.droppedCount,
                    retrieveMs = rMs,
                    gradeMs = gMs
                )
            }

            // 2. Hybrid Retrieval + Document Grading + Bounded Adaptive Rewrite Retry (20% -> 50%)
            agentCoordinator.updateProgress(jobId, 40)
            var rewriteAttempts = 0
            var retrievalPass = runRetrievalAndGrading(effectiveSearchQuery, bm25Weight, semanticWeight, useRrf)

            if (retrievalPass.insufficientEvidence && queryRewriter != null) {
                val rewritten = queryRewriter.rewriteForRetry(effectiveSearchQuery)
                if (rewritten != null) {
                    rewriteAttempts++
                    agentCoordinator.recordEvent(
                        jobId = jobId,
                        agentId = "query_rewriter",
                        eventType = "QUERY_REWRITTEN",
                        safeMetadata = "{\"attempt\":$rewriteAttempts,\"reason\":\"insufficient_retrieval\"}"
                    )
                    // Broaden retrieval slightly on retry (favor semantic + RRF)
                    retrievalPass = runRetrievalAndGrading(
                        queryForPass = rewritten,
                        passBm25 = 0.4f,
                        passSemantic = 0.6f,
                        passUseRrf = true
                    )
                }
            }

            if (retrievalPass.insufficientEvidence) {
                agentCoordinator.markJobSucceeded(jobId)
                agentCoordinator.updateProgress(jobId, 100)
                agentCoordinator.recordEvent(
                    jobId = jobId,
                    agentId = "research_coordinator",
                    eventType = "RESEARCH_COMPLETED",
                    safeMetadata = "{\"citationsCount\":0,\"isVerified\":true,\"confidence\":\"LOW\",\"insufficientEvidence\":true,\"rewriteAttempts\":$rewriteAttempts,\"classifyMs\":$classifyMs,\"retrieveMs\":${retrievalPass.retrieveMs},\"gradeMs\":${retrievalPass.gradeMs},\"gradedDropped\":${retrievalPass.gradedDropped}}"
                )
                selfImprovementEngine?.recordQueryOutcome(
                    jobId = jobId,
                    query = question,
                    queryType = queryTypeStr,
                    modelId = activeEmbedModel.ifBlank { activeLlmId },
                    wasVerified = true,
                    insufficientEvidence = true,
                    bm25LegCount = retrievalPass.bm25LegCount,
                    semanticLegCount = retrievalPass.semanticLegCount,
                    graphLegCount = retrievalPass.graphLegCount,
                    topScore = retrievalPass.topScore,
                    citedNoteIds = emptySet(),
                    retrievedGraphNoteIds = retrievalPass.graphNoteIds
                )
                return@withContext GroundedResearchResult(
                    jobId = jobId,
                    question = question,
                    answer = "Insufficient evidence in your workspace to answer this question.",
                    citations = emptyList(),
                    confidence = "LOW",
                    isVerified = true,
                    insufficientEvidence = true,
                    queryType = queryTypeStr,
                    durationMs = System.currentTimeMillis() - startTime,
                    rewriteAttempts = rewriteAttempts
                )
            }

            ensureActive()

            // Helper to execute Answer Generation + Verification
            val historyJson = JSONArray()
            for ((role, text) in conversationHistory) {
                val obj = org.json.JSONObject()
                obj.put("role", role)
                obj.put("text", text)
                historyJson.put(obj)
            }

            data class AnswerVerifyPass(
                val answer: String,
                val citationsJson: String,
                val finalConfidence: String,
                val isVerified: Boolean,
                val insufficientEvidence: Boolean,
                val ruleBased: Boolean,
                val answerIncomplete: Boolean,
                val stopReason: String,
                val answerMs: Long,
                val verifyMs: Long
            )

            suspend fun runAnswerAndVerify(
                candidatesJson: String,
                streamTokens: Boolean
            ): AnswerVerifyPass {
                val aStart = System.currentTimeMillis()
                val answerInput = AgentInput(
                    type = "GENERATE_ANSWER",
                    payload = mapOf(
                        "query" to question,
                        "candidatesJson" to candidatesJson,
                        "language" to language,
                        "conversationHistoryJson" to historyJson.toString()
                    )
                )
                val answerResult = agentCoordinator.runAgent(
                    jobId, answerAgent, answerInput, privacyMode, isFinalStep = false,
                    onAnswerToken = if (streamTokens) onAnswerToken else ({})
                )
                val aMs = System.currentTimeMillis() - aStart
                val aSuccess = answerResult as? AgentResult.Success
                val answerText = aSuccess?.payload?.get("answer") as? String ?: "No answer could be generated."
                val citationsJson = aSuccess?.payload?.get("citationsJson") as? String ?: "[]"
                val rawConfidence = aSuccess?.payload?.get("confidence") as? String ?: "MEDIUM"
                val insufficient = aSuccess?.payload?.get("insufficientEvidence") as? Boolean ?: false
                val ruleBased = aSuccess?.payload?.get("ruleBased") as? Boolean ?: false
                val incomplete = aSuccess?.payload?.get("answerIncomplete") as? Boolean ?: false
                val stopReason = aSuccess?.payload?.get("stopReason") as? String ?: "unknown"

                ensureActive()

                val vStart = System.currentTimeMillis()
                val verifyResult = agentCoordinator.runAgent(
                    jobId, verificationAgent,
                    AgentInput(
                        type = "VERIFY_ANSWER",
                        payload = mapOf(
                            "answer" to answerText,
                            "citationsJson" to citationsJson,
                            "confidence" to rawConfidence
                        )
                    ),
                    privacyMode
                )
                val vMs = System.currentTimeMillis() - vStart
                val vSuccess = verifyResult as? AgentResult.Success
                val initialVerified = vSuccess?.payload?.get("isVerified") as? Boolean ?: false
                val correctedAnswer = vSuccess?.payload?.get("correctedAnswer") as? String
                val rawFinalConfidence = vSuccess?.payload?.get("finalConfidence") as? String ?: rawConfidence

                val (finalAns, finalConf, verified) = if (!initialVerified && !correctedAnswer.isNullOrBlank()) {
                    android.util.Log.i("ResearchCoordinator", "Surgical self-correction loop recovered verified answer")
                    Triple(correctedAnswer, "MEDIUM", true)
                } else {
                    Triple(answerText, rawFinalConfidence, initialVerified)
                }

                return AnswerVerifyPass(
                    answer = finalAns,
                    citationsJson = citationsJson,
                    finalConfidence = finalConf,
                    isVerified = verified,
                    insufficientEvidence = insufficient,
                    ruleBased = ruleBased,
                    answerIncomplete = incomplete,
                    stopReason = stopReason,
                    answerMs = aMs,
                    verifyMs = vMs
                )
            }

            // 3. Grounded Answer Generation + Verification (50% -> 90%)
            agentCoordinator.updateProgress(jobId, 70)
            var avPass = runAnswerAndVerify(retrievalPass.candidatesJson, streamTokens = true)

            // 4. Verification-triggered retrieval self-correction (max 1 bounded retry if budget unused)
            if (!avPass.isVerified && !avPass.insufficientEvidence && rewriteAttempts == 0 && queryRewriter != null) {
                val rewritten = queryRewriter.rewriteForRetry(effectiveSearchQuery)
                if (rewritten != null) {
                    rewriteAttempts++
                    agentCoordinator.recordEvent(
                        jobId = jobId,
                        agentId = "query_rewriter",
                        eventType = "QUERY_REWRITTEN",
                        safeMetadata = "{\"attempt\":$rewriteAttempts,\"reason\":\"verification_failed\"}"
                    )
                    val retryRetrieval = runRetrievalAndGrading(rewritten, 0.4f, 0.6f, true)
                    if (!retryRetrieval.insufficientEvidence) {
                        val retryAv = runAnswerAndVerify(retryRetrieval.candidatesJson, streamTokens = false)
                        if (retryAv.isVerified) {
                            retrievalPass = retryRetrieval
                            avPass = retryAv
                        }
                    }
                }
            }

            // Parse final citations
            val citations = mutableListOf<Citation>()
            try {
                val array = JSONArray(avPass.citationsJson)
                for (i in 0 until array.length()) {
                    val obj = array.getJSONObject(i)
                    citations.add(
                        Citation(
                            noteId = obj.optString("noteId"),
                            noteTitle = obj.optString("noteTitle"),
                            blockId = obj.optString("blockId").takeIf { it.isNotBlank() },
                            startOffset = if (obj.has("startOffset")) obj.getInt("startOffset") else null,
                            endOffset = if (obj.has("endOffset")) obj.getInt("endOffset") else null,
                            quoteSnippet = obj.optString("quoteSnippet"),
                            quoteHash = obj.optString("quoteHash"),
                            score = obj.optDouble("score", 0.0),
                            sourceIndex = obj.optInt("sourceIndex", 0)
                        )
                    )
                }
            } catch (e: Exception) {
                android.util.Log.w("ResearchCoordinator", "Failed to parse citationsJson", e)
            }

            val referencedIndices = parseReferencedSources(avPass.answer, Int.MAX_VALUE)
            val filteredCitations = if (avPass.isVerified && referencedIndices.isNotEmpty()) {
                citations.filter { it.sourceIndex in referencedIndices }
            } else citations

            val totalDurationMs = System.currentTimeMillis() - startTime
            agentCoordinator.markJobSucceeded(jobId)
            agentCoordinator.updateProgress(jobId, 100)
            agentCoordinator.recordEvent(
                jobId = jobId,
                agentId = "research_coordinator",
                eventType = "RESEARCH_COMPLETED",
                safeMetadata = "{\"citationsCount\":${filteredCitations.size},\"isVerified\":${avPass.isVerified},\"confidence\":\"${avPass.finalConfidence}\",\"rewriteAttempts\":$rewriteAttempts,\"classifyMs\":$classifyMs,\"retrieveMs\":${retrievalPass.retrieveMs},\"gradeMs\":${retrievalPass.gradeMs},\"gradedDropped\":${retrievalPass.gradedDropped},\"answerMs\":${avPass.answerMs},\"verifyMs\":${avPass.verifyMs},\"bm25LegCount\":${retrievalPass.bm25LegCount},\"semanticLegCount\":${retrievalPass.semanticLegCount},\"graphLegCount\":${retrievalPass.graphLegCount},\"topScore\":${retrievalPass.topScore},\"stopReason\":\"${escapeJsonString(avPass.stopReason)}\"}",
                durationMs = totalDurationMs
            )

            // 5. Feed implicit outcome & graph edge reinforcement to self-improvement engine
            selfImprovementEngine?.recordQueryOutcome(
                jobId = jobId,
                query = question,
                queryType = queryTypeStr,
                modelId = activeEmbedModel.ifBlank { activeLlmId },
                wasVerified = avPass.isVerified,
                insufficientEvidence = avPass.insufficientEvidence,
                bm25LegCount = retrievalPass.bm25LegCount,
                semanticLegCount = retrievalPass.semanticLegCount,
                graphLegCount = retrievalPass.graphLegCount,
                topScore = retrievalPass.topScore,
                citedNoteIds = filteredCitations.map { it.noteId }.toSet(),
                retrievedGraphNoteIds = retrievalPass.graphNoteIds
            )

            val result = GroundedResearchResult(
                jobId = jobId,
                question = question,
                answer = avPass.answer,
                citations = filteredCitations,
                confidence = avPass.finalConfidence,
                isVerified = avPass.isVerified,
                insufficientEvidence = avPass.insufficientEvidence,
                queryType = queryTypeStr,
                durationMs = totalDurationMs,
                ruleBased = avPass.ruleBased,
                answerIncomplete = avPass.answerIncomplete,
                stopReason = avPass.stopReason,
                fromCache = false,
                rewriteAttempts = rewriteAttempts
            )

            // 6. Populate Answer Cache for standalone verified/clean non-aggregate results
            if (allowAnswerCache && !isAggregateQuery && conversationHistory.isEmpty() && ragAnswerCache != null && avPass.isVerified) {
                ragAnswerCache.put(question, language, activeLlmId, corpusWatermark, result)
            }

            result
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.e("ResearchCoordinator", "Grounded ask failed", e)
            val message = e.message ?: e.javaClass.simpleName
            GroundedResearchResult(
                jobId = jobId,
                question = question,
                answer = "Error during research: $message",
                citations = emptyList(),
                confidence = "LOW",
                isVerified = false,
                insufficientEvidence = true,
                queryType = "ERROR",
                durationMs = System.currentTimeMillis() - startTime
            )
        } finally {
            agentCoordinator.clearJobCancellation(jobId)
        }
    }
}
