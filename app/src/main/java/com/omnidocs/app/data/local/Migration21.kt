package com.omnidocs.app.data.local

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Migration 20 -> 21: Add local RAG self-improvement tables:
 * - `rag_feedback`: explicit & implicit Q&A feedback and retrieval leg telemetry
 * - `rag_adaptive_params`: per-QueryType adaptive fusion weights & per-model score floors
 * - `rag_learned_aliases`: personal query-to-note vocabulary aliases
 */
val MIGRATION_20_21 = object : Migration(20, 21) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS `rag_feedback` (
                `id` TEXT NOT NULL,
                `jobId` TEXT NOT NULL,
                `query` TEXT NOT NULL,
                `queryType` TEXT NOT NULL,
                `modelId` TEXT NOT NULL,
                `rating` INTEGER NOT NULL DEFAULT 0,
                `citationClickedNoteId` TEXT,
                `wasVerified` INTEGER NOT NULL DEFAULT 0,
                `insufficientEvidence` INTEGER NOT NULL DEFAULT 0,
                `bm25LegCount` INTEGER NOT NULL DEFAULT 0,
                `semanticLegCount` INTEGER NOT NULL DEFAULT 0,
                `graphLegCount` INTEGER NOT NULL DEFAULT 0,
                `topScore` REAL NOT NULL DEFAULT 0.0,
                `createdAt` INTEGER NOT NULL,
                PRIMARY KEY(`id`)
            )"""
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_rag_feedback_jobId` ON `rag_feedback` (`jobId`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_rag_feedback_queryType` ON `rag_feedback` (`queryType`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_rag_feedback_createdAt` ON `rag_feedback` (`createdAt`)")

        db.execSQL(
            """CREATE TABLE IF NOT EXISTS `rag_adaptive_params` (
                `paramKey` TEXT NOT NULL,
                `bm25Weight` REAL NOT NULL DEFAULT 0.5,
                `semanticWeight` REAL NOT NULL DEFAULT 0.5,
                `scoreFloor` REAL NOT NULL DEFAULT 0.15,
                `sampleCount` INTEGER NOT NULL DEFAULT 0,
                `updatedAt` INTEGER NOT NULL,
                PRIMARY KEY(`paramKey`)
            )"""
        )

        db.execSQL(
            """CREATE TABLE IF NOT EXISTS `rag_learned_aliases` (
                `aliasTerm` TEXT NOT NULL,
                `targetTerm` TEXT NOT NULL,
                `hitCount` INTEGER NOT NULL DEFAULT 1,
                `updatedAt` INTEGER NOT NULL,
                PRIMARY KEY(`aliasTerm`)
            )"""
        )
    }
}
