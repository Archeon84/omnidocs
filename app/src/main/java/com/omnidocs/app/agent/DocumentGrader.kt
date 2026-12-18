package com.omnidocs.app.agent

import com.omnidocs.app.search.Tokenizer
import org.json.JSONArray
import javax.inject.Inject
import javax.inject.Singleton

data class GradingOutcome(
    val filteredCandidatesJson: String,
    val keptCount: Int,
    val droppedCount: Int,
    val averageScore: Float
)

/**
 * Pre-generation document/chunk relevance grader inspired by Agentic RAG (LangGraph grading node).
 *
 * Filters low-relevance or off-topic chunks before they consume scarce on-device `n_ctx`
 * tokens in [AnswerAgent], improving both answer precision and prefill latency.
 */
@Singleton
class DocumentGrader @Inject constructor() {

    fun gradeCandidatesJson(query: String, candidatesJson: String): GradingOutcome {
        val rawArray = try {
            JSONArray(candidatesJson)
        } catch (_: Exception) {
            return GradingOutcome("[]", 0, 0, 0f)
        }
        if (rawArray.length() == 0) {
            return GradingOutcome("[]", 0, 0, 0f)
        }

        val queryTerms = Tokenizer.tokenize(query).distinct()
        val kept = JSONArray()
        var droppedCount = 0
        var scoreSum = 0f

        for (i in 0 until rawArray.length()) {
            val obj = try {
                rawArray.getJSONObject(i)
            } catch (_: Exception) {
                droppedCount++
                continue
            }
            val score = obj.optDouble("score", 0.0).toFloat()
            val title = obj.optString("noteTitle", "")
            val text = obj.optString("text", "")
            val isGraphExpanded = obj.optBoolean("isGraphExpanded", false)

            if (isRelevant(queryTerms, title, text, score, isGraphExpanded)) {
                kept.put(obj)
                scoreSum += score
            } else {
                droppedCount++
            }
        }

        val keptCount = kept.length()
        val avgScore = if (keptCount > 0) scoreSum / keptCount else 0f
        return GradingOutcome(
            filteredCandidatesJson = kept.toString(),
            keptCount = keptCount,
            droppedCount = droppedCount,
            averageScore = avgScore
        )
    }

    internal fun isRelevant(
        queryTerms: List<String>,
        title: String,
        text: String,
        score: Float,
        isGraphExpanded: Boolean
    ): Boolean {
        if (text.isBlank()) return false

        // High-confidence retrieval hits always pass grading
        if (score >= HIGH_CONFIDENCE_PASS_SCORE) return true

        // Graph-expanded explicit/high-confidence neighbors pass at moderate score
        if (isGraphExpanded && score >= GRAPH_PASS_SCORE) return true

        if (queryTerms.isEmpty()) return score >= LOW_SCORE_CUTOFF

        val foldedTitle = Tokenizer.normalizeForMatch(title.lowercase())
        val foldedText = Tokenizer.normalizeForMatch(text.lowercase())

        val matchedTerms = queryTerms.count { term ->
            Tokenizer.matchesToken(term, foldedTitle) || Tokenizer.matchesToken(term, foldedText)
        }

        // Reject weak chunks that have zero lexical alignment with the query
        if (matchedTerms == 0) {
            return score >= SEMANTIC_NO_OVERLAP_PASS_SCORE
        }

        val coverage = matchedTerms.toFloat() / queryTerms.size.toFloat()
        return score >= LOW_SCORE_CUTOFF || coverage >= 0.5f
    }

    companion object {
        const val HIGH_CONFIDENCE_PASS_SCORE = 0.40f
        const val GRAPH_PASS_SCORE = 0.25f
        const val SEMANTIC_NO_OVERLAP_PASS_SCORE = 0.35f
        const val LOW_SCORE_CUTOFF = 0.10f
    }
}
