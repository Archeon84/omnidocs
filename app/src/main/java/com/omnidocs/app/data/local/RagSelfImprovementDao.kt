package com.omnidocs.app.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.omnidocs.app.data.local.entity.RagAdaptiveParamEntity
import com.omnidocs.app.data.local.entity.RagFeedbackEntity
import com.omnidocs.app.data.local.entity.RagLearnedAliasEntity

@Dao
interface RagSelfImprovementDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertFeedback(feedback: RagFeedbackEntity)

    @Query("SELECT * FROM rag_feedback WHERE jobId = :jobId ORDER BY createdAt DESC LIMIT 1")
    suspend fun getFeedbackByJobId(jobId: String): RagFeedbackEntity?

    @Query("UPDATE rag_feedback SET rating = :rating WHERE jobId = :jobId")
    suspend fun updateRatingByJobId(jobId: String, rating: Int)

    @Query("UPDATE rag_feedback SET citationClickedNoteId = :noteId WHERE jobId = :jobId")
    suspend fun updateCitationClickByJobId(jobId: String, noteId: String)

    @Query("SELECT * FROM rag_feedback ORDER BY createdAt DESC LIMIT :limit")
    suspend fun getRecentFeedback(limit: Int = 50): List<RagFeedbackEntity>

    @Query("SELECT * FROM rag_adaptive_params WHERE paramKey = :key LIMIT 1")
    suspend fun getAdaptiveParam(key: String): RagAdaptiveParamEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAdaptiveParam(param: RagAdaptiveParamEntity)

    @Query("SELECT * FROM rag_adaptive_params")
    suspend fun getAllAdaptiveParams(): List<RagAdaptiveParamEntity>

    @Query("SELECT * FROM rag_learned_aliases ORDER BY hitCount DESC LIMIT :limit")
    suspend fun getLearnedAliases(limit: Int = 200): List<RagLearnedAliasEntity>

    @Query("SELECT * FROM rag_learned_aliases WHERE aliasTerm = :aliasTerm LIMIT 1")
    suspend fun getAlias(aliasTerm: String): RagLearnedAliasEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAlias(alias: RagLearnedAliasEntity)
}
