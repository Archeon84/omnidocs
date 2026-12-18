package com.omnidocs.app.agent

import java.time.LocalDate
import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Singleton

enum class QueryType {
    EXACT,
    SEMANTIC,
    TASK,
    ENTITY,
    DATE,
    MIXED
}

data class RetrievalStrategy(
    val queryType: QueryType,
    val bm25Weight: Float,
    val semanticWeight: Float,
    val useRrf: Boolean = true,
    val topK: Int = 10,
    val dateRangeStartMs: Long? = null,
    val dateRangeEndMs: Long? = null,
    val preferTaskNotes: Boolean = false,
    val preferEntityNotes: Boolean = false,
    val isGlobalSummary: Boolean = false,
    val isAggregateQuery: Boolean = false
)

/**
 * Agent responsible for analyzing the user's query intent,
 * selecting the optimal retrieval strategy, and configuring fusion parameters
 * and structured metadata filters.
 */
@Singleton
class QueryClassifierAgent @Inject constructor() : Agent {

    override val id: String = "agent_query_classifier"

    override suspend fun execute(input: AgentInput, context: AgentContext): AgentResult {
        if (context.isCancelled()) {
            return AgentResult.PermanentFailure("Query classification cancelled by user")
        }

        val query = input.payload["query"] ?: ""
        if (query.isBlank()) {
            return AgentResult.PermanentFailure("Query is blank")
        }

        val strategy = classify(query)

        val payload = mutableMapOf<String, Any>(
            "queryType" to strategy.queryType.name,
            "bm25Weight" to strategy.bm25Weight,
            "semanticWeight" to strategy.semanticWeight,
            "useRrf" to strategy.useRrf,
            "topK" to strategy.topK,
            "preferTaskNotes" to strategy.preferTaskNotes,
            "preferEntityNotes" to strategy.preferEntityNotes,
            "isGlobalSummary" to strategy.isGlobalSummary,
            "isAggregateQuery" to strategy.isAggregateQuery
        )
        strategy.dateRangeStartMs?.let { payload["dateRangeStartMs"] = it }
        strategy.dateRangeEndMs?.let { payload["dateRangeEndMs"] = it }

        return AgentResult.Success(payload = payload)
    }

    fun classify(query: String, nowMs: Long = System.currentTimeMillis()): RetrievalStrategy {
        val trimmed = query.trim()
        val lower = trimmed.lowercase()

        val isAggregate = AGGREGATE_QUERY_REGEX.containsMatchIn(lower)
        val isGlobalSummary = GLOBAL_SUMMARY_REGEX.containsMatchIn(lower)

        // 1. Exact Match (quoted strings or code/identifier tokens)
        if ((trimmed.startsWith("\"") && trimmed.endsWith("\"")) || trimmed.contains("`") || trimmed.contains("::")) {
            return RetrievalStrategy(
                queryType = QueryType.EXACT,
                bm25Weight = 0.9f,
                semanticWeight = 0.1f,
                useRrf = false,
                topK = 10
            )
        }

        // 2. Task Query
        val taskKeywords = listOf("todo", "task", "action item", "due", "deadline", "assigned", "action items", "perlu", "tugas")
        if (taskKeywords.any { lower.contains(it) }) {
            return RetrievalStrategy(
                queryType = QueryType.TASK,
                bm25Weight = 0.7f,
                semanticWeight = 0.3f,
                useRrf = true,
                topK = 15,
                preferTaskNotes = true,
                isAggregateQuery = isAggregate
            )
        }

        // 3. Date / Time Query
        val datePatterns = listOf(
            Regex("\\b(today|yesterday|tomorrow|last week|this week|this month|january|february|march|april|may|june|july|august|september|october|november|december)\\b", RegexOption.IGNORE_CASE),
            Regex("\\b\\d{4}-\\d{2}-\\d{2}\\b"),
            Regex("\\b\\d{1,2}/\\d{1,2}/\\d{2,4}\\b")
        )
        if (datePatterns.any { it.containsMatchIn(lower) }) {
            val (startMs, endMs) = extractDateRangeMs(lower, nowMs)
            return RetrievalStrategy(
                queryType = QueryType.DATE,
                bm25Weight = 0.6f,
                semanticWeight = 0.4f,
                useRrf = true,
                topK = 12,
                dateRangeStartMs = startMs,
                dateRangeEndMs = endMs,
                isAggregateQuery = isAggregate
            )
        }

        // 4. Entity / Person / Place
        val entityKeywords = listOf("who is", "what is", "where is", "siapa", "apakah", "client", "project")
        if (entityKeywords.any { lower.startsWith(it) } || isAggregate && lower.contains("entities")) {
            return RetrievalStrategy(
                queryType = QueryType.ENTITY,
                bm25Weight = 0.5f,
                semanticWeight = 0.5f,
                useRrf = true,
                topK = 10,
                preferEntityNotes = true,
                isAggregateQuery = isAggregate
            )
        }

        // 5. Semantic Question vs Mixed
        val isQuestion = lower.startsWith("how") || lower.startsWith("why") || lower.startsWith("explain") || lower.endsWith("?")
        return if (isQuestion || isGlobalSummary) {
            RetrievalStrategy(
                queryType = QueryType.SEMANTIC,
                bm25Weight = 0.3f,
                semanticWeight = 0.7f,
                useRrf = true,
                topK = if (isGlobalSummary) 12 else 10,
                isGlobalSummary = isGlobalSummary,
                isAggregateQuery = isAggregate
            )
        } else {
            RetrievalStrategy(
                queryType = QueryType.MIXED,
                bm25Weight = 0.5f,
                semanticWeight = 0.5f,
                useRrf = true,
                topK = 10,
                isGlobalSummary = isGlobalSummary,
                isAggregateQuery = isAggregate
            )
        }
    }

    internal fun extractDateRangeMs(lowerQuery: String, nowMs: Long): Pair<Long?, Long?> {
        val dayMs = 24L * 60 * 60 * 1000
        return when {
            Regex("\\btoday\\b").containsMatchIn(lowerQuery) -> (nowMs - dayMs) to (nowMs + dayMs)
            Regex("\\byesterday\\b").containsMatchIn(lowerQuery) -> (nowMs - 2 * dayMs) to nowMs
            Regex("\\b(this week|last week)\\b").containsMatchIn(lowerQuery) -> (nowMs - 8 * dayMs) to (nowMs + dayMs)
            Regex("\\bthis month\\b").containsMatchIn(lowerQuery) -> (nowMs - 32 * dayMs) to (nowMs + dayMs)
            else -> {
                val isoMatch = Regex("\\b(\\d{4})-(\\d{2})-(\\d{2})\\b").find(lowerQuery)
                if (isoMatch != null) {
                    try {
                        val date = LocalDate.of(
                            isoMatch.groupValues[1].toInt(),
                            isoMatch.groupValues[2].toInt(),
                            isoMatch.groupValues[3].toInt()
                        )
                        val zone = ZoneId.systemDefault()
                        // Allow +/- 1 day padding so notes created around the mentioned date match
                        val start = date.minusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
                        val end = date.plusDays(2).atStartOfDay(zone).toInstant().toEpochMilli()
                        start to end
                    } catch (_: Exception) {
                        null to null
                    }
                } else {
                    null to null
                }
            }
        }
    }

    companion object {
        private val AGGREGATE_QUERY_REGEX = Regex(
            """(?i)\b(how many|count|total|list all|all my|overdue|pending|completed|latest|most recent|pinned)\b"""
        )
        private val GLOBAL_SUMMARY_REGEX = Regex(
            """(?i)\b(main themes|key themes|topics across|across all my notes|summarize all|overall summary|workspace overview|big picture|all my notes about|what do my notes cover)\b"""
        )
    }
}
