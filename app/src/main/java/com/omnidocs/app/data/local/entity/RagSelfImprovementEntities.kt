package com.omnidocs.app.data.local.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Local telemetry and user feedback record for RAG Q&A rounds.
 * Enables offline self-improvement (adaptive fusion weights, score calibration,
 * and graph edge reinforcement) without leaving the device.
 */
@Entity(
    tableName = "rag_feedback",
    indices = [
        Index(value = ["jobId"]),
        Index(value = ["queryType"]),
        Index(value = ["createdAt"])
    ]
)
data class RagFeedbackEntity(
    @PrimaryKey val id: String,
    val jobId: String,
    val query: String,
    val queryType: String,
    val modelId: String,
    /** +1 = thumbs up, -1 = thumbs down, 0 = implicit system telemetry */
    val rating: Int = 0,
    val citationClickedNoteId: String? = null,
    val wasVerified: Boolean = false,
    val insufficientEvidence: Boolean = false,
    val bm25LegCount: Int = 0,
    val semanticLegCount: Int = 0,
    val graphLegCount: Int = 0,
    val topScore: Float = 0f,
    val createdAt: Long = System.currentTimeMillis()
)

/**
 * Persisted adaptive retrieval parameters learned per QueryType or embedding model.
 */
@Entity(tableName = "rag_adaptive_params")
data class RagAdaptiveParamEntity(
    /** e.g. "weight:SEMANTIC" or "floor:multilingual-e5-small_384" */
    @PrimaryKey val paramKey: String,
    val bm25Weight: Float = 0.5f,
    val semanticWeight: Float = 0.5f,
    val scoreFloor: Float = 0.15f,
    val sampleCount: Int = 0,
    val updatedAt: Long = System.currentTimeMillis()
)

/**
 * Personal query-to-note alias learned from implicit query reformulations.
 */
@Entity(tableName = "rag_learned_aliases")
data class RagLearnedAliasEntity(
    @PrimaryKey val aliasTerm: String,
    val targetTerm: String,
    val hitCount: Int = 1,
    val updatedAt: Long = System.currentTimeMillis()
)
