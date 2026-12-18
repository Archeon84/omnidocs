package com.omnidocs.app.agent

import com.omnidocs.app.search.Tokenizer
import com.omnidocs.app.vocabulary.VocabularyDictionaryService
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Deterministic, zero-latency on-device query rewriter for OmniDocs Agentic RAG.
 *
 * Handles two cases without burning mobile LLM tokens:
 * 1. Conversation-aware disambiguation (resolving short follow-ups & anaphoric pronouns).
 * 2. Adaptive retry rewriting when initial retrieval yields empty or low-relevance evidence
 *    (acronym/personal-alias expansion, filler stripping, and core keyword extraction).
 */
@Singleton
class QueryRewriter @Inject constructor(
    private val vocabularyDictionaryService: VocabularyDictionaryService
) {

    /**
     * Resolves short follow-up questions or anaphoric references ("it", "that", "they")
     * against the most recent turn in [conversationHistory].
     */
    fun rewriteWithHistory(
        query: String,
        conversationHistory: List<Pair<String, String>>
    ): String {
        val trimmed = query.trim()
        if (trimmed.isBlank() || conversationHistory.isEmpty()) return trimmed

        val words = trimmed.split(Regex("\\s+")).filter { it.isNotBlank() }
        val needsContext = words.size <= 3 || ANAPHORIC_REGEX.containsMatchIn(trimmed)
        if (!needsContext) return trimmed

        // Avoid double-prepending if the caller already injected history keywords
        val existingTerms = Tokenizer.tokenize(trimmed).toSet()
        val recentText = conversationHistory.takeLast(2).joinToString(" ") { it.second }
        val salient = Tokenizer.tokenize(recentText)
            .filter { it.length > 2 && it !in existingTerms }
            .distinct()
            .take(4)

        return if (salient.isNotEmpty()) {
            "${salient.joinToString(" ")} $trimmed"
        } else {
            trimmed
        }
    }

    /**
     * Produces a broadened/cleaned query for a bounded retrieval retry when the initial
     * retrieval returned insufficient evidence or failed document grading.
     *
     * Returns `null` if no meaningful rewrite differs from [originalQuery].
     */
    fun rewriteForRetry(originalQuery: String): String? {
        val trimmed = originalQuery.trim()
        if (trimmed.isBlank()) return null

        // 1. Expand known acronyms & user-learned personal aliases in place, and strip quotes/backticks
        val unquoted = trimmed
            .replace("\"", " ")
            .replace("`", " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        val expanded = vocabularyDictionaryService.normalizeTranscript(
            text = unquoted,
            expandAcronymsInPlace = true
        ).replace(Regex("[()]+"), " ").replace(Regex("\\s+"), " ").trim()

        if (expanded.isNotBlank() && !expanded.equals(trimmed, ignoreCase = true)) {
            return expanded
        }

        // 2. Strip conversational question wrappers and retain core content terms
        val stripped = CONVERSATIONAL_PREFIX_REGEX.replace(unquoted, "").trim(' ', '?', '.', '!', ',')
        if (stripped.isNotBlank() && !stripped.equals(trimmed, ignoreCase = true)) {
            return stripped
        }

        // 3. Fallback: extract distilled content tokens (removes stopwords/punctuation)
        val coreTerms = Tokenizer.tokenize(unquoted).distinct()
        val distilled = coreTerms.joinToString(" ")
        if (distilled.isNotBlank() && !distilled.equals(trimmed, ignoreCase = true)) {
            return distilled
        }

        return null
    }

    /**
     * Splits compound / comparison questions into up to 3 focused sub-queries so
     * multi-topic retrieval doesn't penalize notes that cover only one side.
     */
    fun decomposeCompoundQuery(query: String): List<String> =
        Companion.decomposeCompoundQuery(query)

    companion object {
        private val ANAPHORIC_REGEX = Regex(
            """(?i)\b(it|its|they|them|their|this|that|these|those|she|her|he|him|his)\b"""
        )
        private val CONVERSATIONAL_PREFIX_REGEX = Regex(
            """(?i)^(?:can you |could you |please |tell me |what did i write about |what are my |what is |who is |where is |how do i |explain |find |search for |show me )+"""
        )
        private val COMPARE_PREFIX_REGEX = Regex(
            """(?i)^(?:compare|comparison of|contrast|difference between|differences between|how do|relate)\s+"""
        )
        private val COMPOUND_SPLIT_REGEX = Regex(
            """(?i)\s+(?:vs\.?|versus|compared to|compared with|and also|as well as|and)\s+|\s*;\s*"""
        )

        /**
         * Pure helper decomposing multi-part / comparison queries into distinct sub-queries.
         * Returns emptyList() when the query is already single-topic.
         */
        fun decomposeCompoundQuery(query: String): List<String> {
            val trimmed = query.trim().trimEnd('?', '.', '!')
            if (trimmed.length < 12) return emptyList()

            val cleaned = COMPARE_PREFIX_REGEX.replace(trimmed, "").trim()
            val hasExplicitCompare = cleaned.length < trimmed.length ||
                Regex("""(?i)\b(vs\.?|versus|compared to|compared with|and also|as well as)\b""").containsMatchIn(trimmed)
            val hasMultiClauseAnd = Regex("""(?i)\band\b""").containsMatchIn(cleaned) &&
                Tokenizer.tokenize(cleaned).size >= 4

            if (!hasExplicitCompare && !hasMultiClauseAnd) return emptyList()

            val parts = cleaned.split(COMPOUND_SPLIT_REGEX)
                .map { part ->
                    part.replace(Regex("""(?i)^(?:between|with|the|about)\s+"""), "")
                        .replace(Regex("""(?i)\s+(?:relate|differ|work together)$"""), "")
                        .trim(' ', ',', '?', '.', '!')
                }
                .filter { part -> Tokenizer.tokenize(part).isNotEmpty() }
                .distinctBy { it.lowercase() }

            return if (parts.size >= 2) parts.take(3) else emptyList()
        }
    }
}
