package com.omnidocs.app.agent

import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Local in-memory LRU cache for grounded RAG answers, keyed by normalized query,
 * language, active model ID, and the workspace corpus watermark (`MAX(notes.updatedAt)`).
 *
 * Automatically invalidates whenever any note is edited or created (watermark advances)
 * or when the user switches the active LLM model, avoiding redundant on-device generation
 * and thermal overhead for repeated queries.
 */
@Singleton
class RagAnswerCache @Inject constructor() {

    private data class CacheKey(
        val normalizedQuery: String,
        val language: String,
        val modelId: String,
        val corpusWatermark: Long
    )

    private data class CacheEntry(
        val result: GroundedResearchResult,
        val cachedAtMs: Long
    )

    private val lock = Any()
    private val cache = object : LinkedHashMap<CacheKey, CacheEntry>(MAX_ENTRIES + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CacheKey, CacheEntry>?): Boolean {
            return size > MAX_ENTRIES
        }
    }

    fun get(
        query: String,
        language: String,
        modelId: String,
        corpusWatermark: Long,
        nowMs: Long = System.currentTimeMillis()
    ): GroundedResearchResult? {
        val key = CacheKey(normalizeKey(query), language.lowercase(Locale.ROOT), modelId, corpusWatermark)
        synchronized(lock) {
            val entry = cache[key] ?: return null
            if (nowMs - entry.cachedAtMs > TTL_MS) {
                cache.remove(key)
                return null
            }
            return entry.result
        }
    }

    fun put(
        query: String,
        language: String,
        modelId: String,
        corpusWatermark: Long,
        result: GroundedResearchResult,
        nowMs: Long = System.currentTimeMillis()
    ) {
        // Never cache error results, incomplete generations, or unverified failures
        if (result.queryType == "ERROR" || result.answerIncomplete) return
        val key = CacheKey(normalizeKey(query), language.lowercase(Locale.ROOT), modelId, corpusWatermark)
        synchronized(lock) {
            cache[key] = CacheEntry(result, nowMs)
        }
    }

    fun invalidateAll() {
        synchronized(lock) {
            cache.clear()
        }
    }

    fun size(): Int = synchronized(lock) { cache.size }

    companion object {
        const val MAX_ENTRIES = 64
        const val TTL_MS = 30 * 60 * 1000L // 30 minutes

        internal fun normalizeKey(query: String): String =
            query.trim().lowercase(Locale.ROOT).replace(Regex("\\s+"), " ")
    }
}
