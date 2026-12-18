package com.omnidocs.app.agent

import com.omnidocs.app.data.local.NoteLinkDao
import com.omnidocs.app.data.local.RagSelfImprovementDao
import com.omnidocs.app.data.local.entity.RagAdaptiveParamEntity
import com.omnidocs.app.data.local.entity.RagFeedbackEntity
import com.omnidocs.app.data.local.entity.RagLearnedAliasEntity
import com.omnidocs.app.search.Tokenizer
import com.omnidocs.app.vocabulary.VocabularyDictionaryService
import kotlinx.coroutines.flow.first
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Closed-loop local self-improvement engine for OmniDocs Hybrid RAG.
 *
 * Operates 100% offline using implicit telemetry and explicit user feedback to adapt:
 * 1. Per-[QueryType] BM25 vs. Semantic fusion weights (online EMA bandit).
 * 2. Per-embedding-model retrieval score floors (calibrated from verified vs. abstained runs).
 * 3. Personal query-to-note vocabulary aliases (learned from query reformulations).
 * 4. Knowledge graph edge confidence (`note_links.confidence` reinforcement & decay).
 */
@Singleton
class RagSelfImprovementEngine @Inject constructor(
    private val dao: RagSelfImprovementDao,
    private val noteLinkDao: NoteLinkDao,
    private val vocabularyDictionaryService: VocabularyDictionaryService
) {
    private val aliasesLoaded = AtomicBoolean(false)

    /**
     * Loads persisted personal aliases into [VocabularyDictionaryService] once per process.
     */
    suspend fun ensureAliasesLoaded() {
        if (!aliasesLoaded.compareAndSet(false, true)) return
        try {
            val aliases = dao.getLearnedAliases(limit = 200)
            for (alias in aliases) {
                vocabularyDictionaryService.registerCustomTerm(alias.aliasTerm, alias.targetTerm)
            }
        } catch (_: Exception) {
            aliasesLoaded.set(false)
        }
    }

    /**
     * Returns adaptive (bm25Weight, semanticWeight) for [queryType], falling back to
     * defaults until at least [MIN_SAMPLES_FOR_WEIGHT_ADAPTATION] observations exist.
     */
    suspend fun getAdaptiveWeights(
        queryType: QueryType,
        defaultBm25: Float,
        defaultSemantic: Float
    ): Pair<Float, Float> {
        val param = try {
            dao.getAdaptiveParam(weightKey(queryType.name))
        } catch (_: Exception) {
            null
        } ?: return defaultBm25 to defaultSemantic

        if (param.sampleCount < MIN_SAMPLES_FOR_WEIGHT_ADAPTATION) {
            return defaultBm25 to defaultSemantic
        }
        val b = param.bm25Weight.coerceIn(MIN_WEIGHT, MAX_WEIGHT)
        val s = (1f - b).coerceIn(MIN_WEIGHT, MAX_WEIGHT)
        return b to s
    }

    /**
     * Returns calibrated retrieval score floor for [modelName], or [defaultFloor]
     * if insufficient observations exist.
     */
    suspend fun getCalibratedScoreFloor(
        modelName: String,
        defaultFloor: Float
    ): Float {
        if (modelName.isBlank()) return defaultFloor
        val param = try {
            dao.getAdaptiveParam(floorKey(modelName))
        } catch (_: Exception) {
            null
        } ?: return defaultFloor

        if (param.sampleCount < MIN_SAMPLES_FOR_FLOOR_CALIBRATION) {
            return defaultFloor
        }
        return param.scoreFloor.coerceIn(MIN_CALIBRATED_FLOOR, MAX_CALIBRATED_FLOOR)
    }

    /**
     * Records an implicit RAG execution outcome and updates adaptive parameters & graph edges.
     */
    suspend fun recordQueryOutcome(
        jobId: String,
        query: String,
        queryType: String,
        modelId: String,
        wasVerified: Boolean,
        insufficientEvidence: Boolean,
        bm25LegCount: Int,
        semanticLegCount: Int,
        graphLegCount: Int,
        topScore: Float,
        citedNoteIds: Set<String>,
        retrievedGraphNoteIds: Set<String>
    ) {
        val now = System.currentTimeMillis()
        try {
            dao.insertFeedback(
                RagFeedbackEntity(
                    id = UUID.randomUUID().toString(),
                    jobId = jobId,
                    query = query.take(256),
                    queryType = queryType,
                    modelId = modelId,
                    rating = 0,
                    wasVerified = wasVerified,
                    insufficientEvidence = insufficientEvidence,
                    bm25LegCount = bm25LegCount,
                    semanticLegCount = semanticLegCount,
                    graphLegCount = graphLegCount,
                    topScore = topScore,
                    createdAt = now
                )
            )

            // 1. Implicit weight update on clear verified outcomes
            if (wasVerified && !insufficientEvidence && (bm25LegCount > 0 || semanticLegCount > 0)) {
                updateAdaptiveWeights(
                    queryType = queryType,
                    bm25LegCount = bm25LegCount,
                    semanticLegCount = semanticLegCount,
                    isPositive = true,
                    learningRate = IMPLICIT_LEARNING_RATE
                )
            }

            // 2. Per-model score floor calibration
            if (modelId.isNotBlank() && topScore > 0f) {
                updateScoreFloor(
                    modelId = modelId,
                    topScore = topScore,
                    wasVerified = wasVerified,
                    insufficientEvidence = insufficientEvidence
                )
            }

            // 3. Graph edge reinforcement / decay
            if (retrievedGraphNoteIds.isNotEmpty()) {
                reinforceGraphEdges(
                    citedNoteIds = citedNoteIds,
                    retrievedGraphNoteIds = retrievedGraphNoteIds,
                    isPositive = wasVerified && !insufficientEvidence
                )
            }
        } catch (_: Exception) {
            // Self-improvement telemetry is best-effort and must never break Q&A
        }
    }

    /**
     * Records explicit user thumbs-up (+1) or thumbs-down (-1) feedback for a Q&A round.
     */
    suspend fun recordExplicitFeedback(jobId: String, rating: Int) {
        val clamped = rating.coerceIn(-1, 1)
        if (clamped == 0) return
        try {
            dao.updateRatingByJobId(jobId, clamped)
            val feedback = dao.getFeedbackByJobId(jobId) ?: return
            updateAdaptiveWeights(
                queryType = feedback.queryType,
                bm25LegCount = feedback.bm25LegCount,
                semanticLegCount = feedback.semanticLegCount,
                isPositive = clamped > 0,
                learningRate = EXPLICIT_LEARNING_RATE
            )
        } catch (_: Exception) {
            // Best-effort
        }
    }

    /**
     * Records when a user clicks a citation to jump to a note (strong positive relevance signal).
     */
    suspend fun recordCitationClick(jobId: String, noteId: String) {
        if (noteId.isBlank()) return
        try {
            dao.updateCitationClickByJobId(jobId, noteId)
            val feedback = dao.getFeedbackByJobId(jobId)
            if (feedback != null) {
                updateAdaptiveWeights(
                    queryType = feedback.queryType,
                    bm25LegCount = feedback.bm25LegCount,
                    semanticLegCount = feedback.semanticLegCount,
                    isPositive = true,
                    learningRate = CITATION_CLICK_LEARNING_RATE
                )
            }
            reinforceGraphEdges(
                citedNoteIds = setOf(noteId),
                retrievedGraphNoteIds = setOf(noteId),
                isPositive = true
            )
        } catch (_: Exception) {
            // Best-effort
        }
    }

    /**
     * Learns a personal query alias when a user rephrases a failed/insufficient query
     * into a successful query shortly afterwards.
     *
     * Returns the learned (aliasTerm -> targetTerm) pair, or null if no clean alias was detected.
     */
    suspend fun recordQueryReformulation(
        failedQuery: String,
        succeededQuery: String
    ): Pair<String, String>? {
        fun surfaceTerms(q: String): List<String> = q
            .lowercase()
            .split(Regex("[^\\p{L}\\p{N}_]+"))
            .filter { it.length >= 2 && !Tokenizer.isStopWord(it) }
            .distinct()

        val failedTerms = surfaceTerms(failedQuery)
        val succeededTerms = surfaceTerms(succeededQuery)
        if (failedTerms.isEmpty() || succeededTerms.isEmpty()) return null

        val failedOnly = failedTerms.filter { it !in succeededTerms }
        val succeededOnly = succeededTerms.filter { it !in failedTerms }

        // Require a crisp 1-to-(1..2) substitution so we don't learn noisy unrelated queries
        if (failedOnly.size != 1 || succeededOnly.isEmpty() || succeededOnly.size > 2) {
            return null
        }

        val aliasTerm = failedOnly.first().uppercase()
        val targetTerm = succeededOnly.joinToString(" ")
        if (aliasTerm.equals(targetTerm, ignoreCase = true)) return null

        return try {
            val existing = dao.getAlias(aliasTerm)
            val hitCount = (existing?.hitCount ?: 0) + 1
            dao.upsertAlias(
                RagLearnedAliasEntity(
                    aliasTerm = aliasTerm,
                    targetTerm = targetTerm,
                    hitCount = hitCount,
                    updatedAt = System.currentTimeMillis()
                )
            )
            vocabularyDictionaryService.registerCustomTerm(aliasTerm, targetTerm)
            aliasTerm to targetTerm
        } catch (_: Exception) {
            null
        }
    }

    internal suspend fun updateAdaptiveWeights(
        queryType: String,
        bm25LegCount: Int,
        semanticLegCount: Int,
        isPositive: Boolean,
        learningRate: Float
    ) {
        val total = bm25LegCount + semanticLegCount
        if (total <= 0) return

        val key = weightKey(queryType)
        val existing = dao.getAdaptiveParam(key)
        val currentBm25 = existing?.bm25Weight ?: 0.5f

        val bm25Share = bm25LegCount.toFloat() / total.toFloat()
        // On positive outcome, move toward the leg share that succeeded;
        // on negative outcome, move away from the dominant leg share.
        val targetBm25 = if (isPositive) bm25Share else (1f - bm25Share)
        val updatedBm25 = (currentBm25 * (1f - learningRate) + targetBm25 * learningRate)
            .coerceIn(MIN_WEIGHT, MAX_WEIGHT)
        val updatedSemantic = (1f - updatedBm25).coerceIn(MIN_WEIGHT, MAX_WEIGHT)

        dao.upsertAdaptiveParam(
            RagAdaptiveParamEntity(
                paramKey = key,
                bm25Weight = updatedBm25,
                semanticWeight = updatedSemantic,
                scoreFloor = existing?.scoreFloor ?: 0.15f,
                sampleCount = (existing?.sampleCount ?: 0) + 1,
                updatedAt = System.currentTimeMillis()
            )
        )
    }

    private suspend fun updateScoreFloor(
        modelId: String,
        topScore: Float,
        wasVerified: Boolean,
        insufficientEvidence: Boolean
    ) {
        val key = floorKey(modelId)
        val existing = dao.getAdaptiveParam(key)
        val currentFloor = existing?.scoreFloor ?: 0.15f

        // If a low-scoring hit produced a verified answer, gently nudge floor down;
        // if a high-scoring hit was still unverified or abstained, gently nudge floor up.
        val targetFloor = when {
            wasVerified && !insufficientEvidence && topScore < currentFloor + 0.05f ->
                (topScore * 0.85f).coerceIn(MIN_CALIBRATED_FLOOR, MAX_CALIBRATED_FLOOR)
            (!wasVerified || insufficientEvidence) && topScore > currentFloor ->
                (topScore * 0.90f).coerceIn(MIN_CALIBRATED_FLOOR, MAX_CALIBRATED_FLOOR)
            else -> currentFloor
        }
        val updatedFloor = (currentFloor * 0.92f + targetFloor * 0.08f)
            .coerceIn(MIN_CALIBRATED_FLOOR, MAX_CALIBRATED_FLOOR)

        dao.upsertAdaptiveParam(
            RagAdaptiveParamEntity(
                paramKey = key,
                bm25Weight = existing?.bm25Weight ?: 0.5f,
                semanticWeight = existing?.semanticWeight ?: 0.5f,
                scoreFloor = updatedFloor,
                sampleCount = (existing?.sampleCount ?: 0) + 1,
                updatedAt = System.currentTimeMillis()
            )
        )
    }

    internal suspend fun reinforceGraphEdges(
        citedNoteIds: Set<String>,
        retrievedGraphNoteIds: Set<String>,
        isPositive: Boolean
    ) {
        for (graphNoteId in retrievedGraphNoteIds) {
            val links = try {
                noteLinkDao.getLinksForNote(graphNoteId).first()
            } catch (_: Exception) {
                emptyList()
            }
            val wasCited = graphNoteId in citedNoteIds
            for (link in links) {
                // Never decay explicit human-authored wikilinks
                val isUserLink = link.createdBy == "user" || link.linkType == "references"
                val newConfidence = when {
                    wasCited && isPositive -> (link.confidence + GRAPH_BOOST_STEP).coerceAtMost(GRAPH_MAX_CONFIDENCE)
                    !wasCited && !isUserLink -> (link.confidence - GRAPH_DECAY_STEP).coerceAtLeast(GRAPH_MIN_CONFIDENCE)
                    else -> continue
                }
                if (newConfidence != link.confidence) {
                    noteLinkDao.updateLinkConfidence(link.id, newConfidence)
                }
            }
        }
    }

    companion object {
        const val MIN_WEIGHT = 0.15f
        const val MAX_WEIGHT = 0.85f
        const val MIN_CALIBRATED_FLOOR = 0.06f
        const val MAX_CALIBRATED_FLOOR = 0.35f
        const val MIN_SAMPLES_FOR_WEIGHT_ADAPTATION = 2
        const val MIN_SAMPLES_FOR_FLOOR_CALIBRATION = 5

        const val IMPLICIT_LEARNING_RATE = 0.05f
        const val CITATION_CLICK_LEARNING_RATE = 0.08f
        const val EXPLICIT_LEARNING_RATE = 0.12f

        const val GRAPH_BOOST_STEP = 0.04f
        const val GRAPH_DECAY_STEP = 0.03f
        const val GRAPH_MAX_CONFIDENCE = 0.98f
        const val GRAPH_MIN_CONFIDENCE = 0.45f

        fun weightKey(queryType: String): String = "weight:$queryType"
        fun floorKey(modelId: String): String = "floor:$modelId"
    }
}
