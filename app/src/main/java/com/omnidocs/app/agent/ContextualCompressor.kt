package com.omnidocs.app.agent

import com.omnidocs.app.search.Tokenizer
import org.json.JSONArray
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Deterministic, zero-latency sentence-level contextual compressor (inspired by
 * `all-in-rag` Ch. 4 Contextual Compression).
 *
 * When total retrieved evidence exceeds [compressAboveTotalChars], long prose chunks
 * are distilled down to their section header + top query-relevant sentences (with ±1
 * neighbor sentences for narrative continuity), cutting mobile LLM prefill latency while
 * keeping Markdown pipe tables and short chunks untouched for exact verification.
 */
@Singleton
class ContextualCompressor @Inject constructor() {

    fun compressCandidatesJson(
        query: String,
        candidatesJson: String,
        compressAboveTotalChars: Int = DEFAULT_COMPRESS_ABOVE_TOTAL_CHARS,
        targetMaxCharsPerChunk: Int = DEFAULT_TARGET_CHUNK_CHARS
    ): String {
        val array = try {
            JSONArray(candidatesJson)
        } catch (_: Exception) {
            return candidatesJson
        }
        if (array.length() == 0) return candidatesJson

        var totalChars = 0
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            totalChars += obj.optString("text", "").length
        }
        if (totalChars <= compressAboveTotalChars) {
            return candidatesJson
        }

        val queryTerms = Tokenizer.tokenize(query).distinct()
        if (queryTerms.isEmpty()) return candidatesJson

        val compressedArray = JSONArray()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val matchType = obj.optString("matchType", "")
            // Never strip rows from pre-aggregated workspace indices or global topic-cluster digests
            if (matchType == "structured" || matchType == "cluster") {
                compressedArray.put(obj)
                continue
            }
            val text = obj.optString("text", "")
            val compressed = compressChunk(text, queryTerms, targetMaxCharsPerChunk)
            val copy = org.json.JSONObject(obj.toString())
            copy.put("text", compressed)
            compressedArray.put(copy)
        }
        return compressedArray.toString()
    }

    internal fun compressChunk(
        text: String,
        queryTerms: List<String>,
        targetMaxChars: Int = DEFAULT_TARGET_CHUNK_CHARS
    ): String {
        if (text.length <= targetMaxChars) return text
        // Preserve Markdown pipe tables intact so structured rows never lose columns
        if (text.lines().any { it.trim().startsWith("|") && it.trim().endsWith("|") }) {
            return text
        }

        val lines = text.replace("\r\n", "\n").lines()
        val leadingHeader = lines.firstOrNull()?.trim()?.takeIf { it.startsWith("#") }
        val bodyText = if (leadingHeader != null) {
            lines.drop(1).joinToString("\n").trim()
        } else {
            text.trim()
        }
        if (bodyText.isEmpty()) return text

        val sentences = bodyText.split(SENTENCE_SPLIT_REGEX)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (sentences.size <= 3) return text

        // Score each sentence by query-term density + small lead bonus
        val scores = DoubleArray(sentences.size)
        for (idx in sentences.indices) {
            val folded = Tokenizer.normalizeForMatch(sentences[idx].lowercase())
            val termHits = queryTerms.count { Tokenizer.matchesToken(it, folded) }
            val leadBonus = if (idx == 0) 0.25 else 0.0
            scores[idx] = termHits.toDouble() + leadBonus
        }

        // Rank sentences by score descending; always keep at least top hit + ±1 neighbor
        val rankedIndices = sentences.indices.sortedByDescending { scores[it] }
        val selectedIndices = sortedSetOf<Int>()
        val headerOverhead = if (leadingHeader != null) leadingHeader.length + 2 else 0
        var usedChars = headerOverhead

        for (idx in rankedIndices) {
            if (scores[idx] <= 0.0 && selectedIndices.isNotEmpty()) break
            val window = listOf(idx - 1, idx, idx + 1).filter { it in sentences.indices }
            for (w in window) {
                if (w !in selectedIndices) {
                    val addLen = sentences[w].length + 2
                    if (usedChars + addLen <= targetMaxChars || selectedIndices.isEmpty()) {
                        selectedIndices.add(w)
                        usedChars += addLen
                    }
                }
            }
            if (usedChars >= targetMaxChars) break
        }

        if (selectedIndices.isEmpty()) return text

        val distilled = selectedIndices.joinToString(" ") { sentences[it] }
        val result = if (leadingHeader != null) "$leadingHeader\n$distilled" else distilled
        return if (result.length < text.length) result else text
    }

    companion object {
        const val DEFAULT_COMPRESS_ABOVE_TOTAL_CHARS = 3200
        const val DEFAULT_TARGET_CHUNK_CHARS = 750
        private val SENTENCE_SPLIT_REGEX = Regex("(?<=[.!?。！？\\n])\\s+")
    }
}
