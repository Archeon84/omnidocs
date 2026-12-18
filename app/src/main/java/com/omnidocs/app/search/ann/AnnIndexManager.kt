package com.omnidocs.app.search.ann

import android.content.Context
import android.util.Log
import com.omnidocs.app.data.local.EmbeddingDao
import com.omnidocs.app.data.local.entity.EmbeddingEntity
import com.omnidocs.app.search.EmbeddingService
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.sqrt

data class AnnSearchResult(
    val key: Long,
    val similarity: Float
)

data class PassageSearchResult(
    val noteId: String,
    val chunkIndex: Int,
    val similarity: Float,
    val embeddingId: String
)

data class PassageMetadata(
    val noteId: String,
    val chunkIndex: Int,
    val embeddingId: String
)

interface AnnIndex {
    fun add(key: Long, vector: FloatArray): Boolean
    fun search(query: FloatArray, wanted: Int, cosineFloor: Float): List<AnnSearchResult>
    fun save(path: String): Boolean
    fun load(path: String): Boolean
    fun view(path: String): Boolean
    fun size(): Int
    fun contains(key: Long): Boolean
    fun clear()
    fun close()
}

/**
 * Native USearch HNSW index wrapper using JNI.
 */
class NativeUSearchIndex(
    val dimensions: Int,
    connectivity: Int = 16,
    expansionAdd: Int = 64,
    expansionSearch: Int = 32
) : AnnIndex {
    private var handle: Long = 0L

    init {
        handle = USearchNative.nativeInit(dimensions, connectivity, expansionAdd, expansionSearch)
        if (handle == 0L) {
            throw IllegalStateException("Failed to initialize native USearch index")
        }
    }

    override fun add(key: Long, vector: FloatArray): Boolean {
        if (handle == 0L) return false
        return USearchNative.nativeAdd(handle, key, vector)
    }

    override fun search(query: FloatArray, wanted: Int, cosineFloor: Float): List<AnnSearchResult> {
        if (handle == 0L || wanted <= 0) return emptyList()
        val outKeys = LongArray(wanted)
        val outDistances = FloatArray(wanted)
        val count = USearchNative.nativeSearch(handle, query, wanted, outKeys, outDistances)
        if (count <= 0) return emptyList()

        val results = ArrayList<AnnSearchResult>(count)
        for (i in 0 until count) {
            val sim = 1.0f - outDistances[i]
            if (sim >= cosineFloor) {
                results.add(AnnSearchResult(outKeys[i], sim))
            }
        }
        return results
    }

    override fun save(path: String): Boolean {
        if (handle == 0L) return false
        return USearchNative.nativeSave(handle, path)
    }

    override fun load(path: String): Boolean {
        if (handle == 0L) return false
        return USearchNative.nativeLoad(handle, path)
    }

    override fun view(path: String): Boolean {
        if (handle == 0L) return false
        return USearchNative.nativeView(handle, path)
    }

    override fun size(): Int {
        if (handle == 0L) return 0
        return USearchNative.nativeSize(handle)
    }

    override fun contains(key: Long): Boolean {
        if (handle == 0L) return false
        return USearchNative.nativeContains(handle, key)
    }

    override fun clear() {
        // Re-init with same dimensions
        if (handle != 0L) {
            USearchNative.nativeClose(handle)
            handle = USearchNative.nativeInit(dimensions, 16, 64, 32)
        }
    }

    override fun close() {
        if (handle != 0L) {
            USearchNative.nativeClose(handle)
            handle = 0L
        }
    }
}

/**
 * Pure-Kotlin in-memory fallback index for JVM unit tests or environments
 * without native library binaries.
 */
class KotlinMemoryIndex(val dimensions: Int) : AnnIndex {
    private val vectors = ConcurrentHashMap<Long, FloatArray>()

    override fun add(key: Long, vector: FloatArray): Boolean {
        vectors[key] = vector.copyOf()
        return true
    }

    override fun search(query: FloatArray, wanted: Int, cosineFloor: Float): List<AnnSearchResult> {
        if (vectors.isEmpty() || wanted <= 0) return emptyList()

        val scored = ArrayList<AnnSearchResult>(vectors.size)
        for ((key, vec) in vectors) {
            val sim = cosineSimilarity(query, vec)
            if (sim >= cosineFloor) {
                scored.add(AnnSearchResult(key, sim))
            }
        }
        scored.sortByDescending { it.similarity }
        return if (scored.size > wanted) scored.subList(0, wanted) else scored
    }

    override fun save(path: String): Boolean = true
    override fun load(path: String): Boolean = true
    override fun view(path: String): Boolean = true
    override fun size(): Int = vectors.size
    override fun contains(key: Long): Boolean = vectors.containsKey(key)
    override fun clear() { vectors.clear() }
    override fun close() { vectors.clear() }

    private fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
        var dot = 0.0f
        var normA = 0.0f
        var normB = 0.0f
        val len = minOf(a.size, b.size)
        for (i in 0 until len) {
            dot += a[i] * b[i]
            normA += a[i] * a[i]
            normB += b[i] * b[i]
        }
        if (normA <= 0.0f || normB <= 0.0f) return 0.0f
        val sim = dot / (sqrt(normA) * sqrt(normB))
        return sim.coerceIn(-1.0f, 1.0f)
    }
}

/**
 * Central manager for ANN vector indexing on Android.
 * Integrates USearch native HNSW index with disk persistence (mmap)
 * and seamless fallback to pure Kotlin indexing in unit tests.
 */
@Singleton
class AnnIndexManager(
    private val context: Context?,
    @Suppress("UNUSED_PARAMETER") dummy: Unit?
) {
    @Inject
    constructor(@ApplicationContext context: Context) : this(context, null)

    /** Secondary constructor for testing in JVM without Android Context */
    constructor() : this(null, null)

    companion object {
        private const val TAG = "AnnIndexManager"

        /**
         * Deterministic 64-bit key generated from row ID using SHA-256 prefix.
         */
        fun computeKey(rowId: String): Long {
            val md = MessageDigest.getInstance("SHA-256")
            val bytes = md.digest(rowId.toByteArray(Charsets.UTF_8))
            var key = 0L
            for (i in 0..7) {
                key = (key shl 8) or (bytes[i].toLong() and 0xFF)
            }
            return if (key == 0L) 1L else key
        }
    }

    @Volatile
    private var currentIndex: AnnIndex? = null
    @Volatile
    private var activeModel: String = ""
    @Volatile
    private var activeDimensions: Int = 0

    private val keyToMetadata = ConcurrentHashMap<Long, PassageMetadata>()
    private val keyToStamp = ConcurrentHashMap<Long, String>()
    private val dirtyFlag = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Creates an ANN index matching the requested dimensions, preferring native USearch.
     */
    private fun createIndex(dimensions: Int): AnnIndex {
        return if (USearchNative.isNativeLoaded) {
            try {
                NativeUSearchIndex(dimensions)
            } catch (e: Throwable) {
                Log.w(TAG, "Native USearch init failed: ${e.message}. Using Kotlin fallback.", e)
                KotlinMemoryIndex(dimensions)
            }
        } else {
            KotlinMemoryIndex(dimensions)
        }
    }

    /**
     * Ensures the ANN index is initialized for [modelName] with given [dimensions].
     * Loads existing index from disk via mmap if available.
     */
    @Synchronized
    fun ensureInitialized(modelName: String, dimensions: Int): AnnIndex {
        if (currentIndex != null && activeModel == modelName && activeDimensions == dimensions) {
            return currentIndex!!
        }

        currentIndex?.close()
        keyToMetadata.clear()
        keyToStamp.clear()
        val index = createIndex(dimensions)
        currentIndex = index
        activeModel = modelName
        activeDimensions = dimensions

        // Try loading on-disk index into mutable RAM so incremental adds and
        // syncCorpus work (USearch view() maps the index read-only/immutable).
        val indexPath = getIndexPath(modelName)
        if (indexPath != null) {
            val graphFile = File("$indexPath.usearch")
            val vecFile = File("$indexPath.usearch.vec")
            val metaFile = File("$indexPath.meta")
            if (graphFile.exists() && vecFile.exists()) {
                val loaded = index.load(indexPath)
                if (loaded) {
                    loadSidecarMetadata(metaFile)
                    Log.i(TAG, "Successfully loaded ANN index from disk ($indexPath), size=${index.size()}")
                }
            }
        }

        return index
    }

    /**
     * Adds an embedding to the ANN index.
     */
    fun add(embedding: EmbeddingEntity, vector: FloatArray) {
        val index = ensureInitialized(embedding.modelName, vector.size)
        val key = computeKey(embedding.id)
        val metadata = PassageMetadata(
            noteId = embedding.sourceId,
            chunkIndex = embedding.chunkIndex,
            embeddingId = embedding.id
        )
        keyToMetadata[key] = metadata
        keyToStamp[key] = stampFor(embedding)
        index.add(key, vector)
    }

    /**
     * Search nearest neighbors for query embedding.
     */
    fun search(
        query: FloatArray,
        wanted: Int = 50,
        cosineFloor: Float = 0.15f,
        modelName: String? = null
    ): List<PassageSearchResult> {
        val resolvedModel = modelName ?: activeModel
        val index = currentIndex ?: run {
            if (resolvedModel.isNotBlank() && query.isNotEmpty()) {
                ensureInitialized(resolvedModel, query.size)
            } else return emptyList()
        }

        val rawResults = index.search(query, wanted, cosineFloor)
        if (rawResults.isEmpty()) return emptyList()

        val results = ArrayList<PassageSearchResult>(rawResults.size)
        for (hit in rawResults) {
            val meta = keyToMetadata[hit.key]
            if (meta != null) {
                results.add(
                    PassageSearchResult(
                        noteId = meta.noteId,
                        chunkIndex = meta.chunkIndex,
                        similarity = hit.similarity,
                        embeddingId = meta.embeddingId
                    )
                )
            }
        }
        return results
    }

    /**
     * Registers passage metadata without re-indexing if key is already indexed.
     */
    fun registerMetadata(embedding: EmbeddingEntity) {
        val key = computeKey(embedding.id)
        keyToMetadata[key] = PassageMetadata(
            noteId = embedding.sourceId,
            chunkIndex = embedding.chunkIndex,
            embeddingId = embedding.id
        )
        keyToStamp[key] = stampFor(embedding)
    }

    /** Marks the index dirty after note edits or deletions so the next search rebuilds cleanly. */
    fun markDirty() {
        dirtyFlag.set(true)
    }

    private fun stampFor(embedding: EmbeddingEntity): String =
        "${embedding.chunkHash}:${embedding.createdAt}"

    fun hasCurrentStamp(embedding: EmbeddingEntity): Boolean {
        val key = computeKey(embedding.id)
        return keyToMetadata.containsKey(key) && keyToStamp[key] == stampFor(embedding)
    }

    /**
     * Returns true when the live index is missing, dirty, has deleted/removed rows,
     * or contains any row whose `(chunkHash, createdAt)` stamp changed in Room.
     */
    fun needsSync(embeddings: List<EmbeddingEntity>): Boolean {
        if (embeddings.isEmpty()) return size() > 0 || keyToMetadata.isNotEmpty()
        if (dirtyFlag.get() || size() == 0) return true
        if (keyToMetadata.size != embeddings.size) return true
        return embeddings.any { !hasCurrentStamp(it) }
    }

    /**
     * Populates index and metadata map from stored DB embeddings.
     * Automatically rebuilds when existing keys were updated or deleted so stale
     * HNSW vectors never persist across edits, deletions, or app restarts.
     */
    @Synchronized
    fun syncCorpus(embeddings: List<EmbeddingEntity>, getVector: (EmbeddingEntity) -> FloatArray?) {
        if (embeddings.isEmpty()) {
            clear()
            return
        }

        val liveKeys = embeddings.map { computeKey(it.id) }.toSet()
        val hasDeletedKeys = keyToMetadata.keys.any { it !in liveKeys }
        val hasUpdatedRows = embeddings.any { entity ->
            val key = computeKey(entity.id)
            val existingStamp = keyToStamp[key]
            existingStamp != null && existingStamp != stampFor(entity)
        }
        val needsFullRebuild = dirtyFlag.get() || hasDeletedKeys || hasUpdatedRows

        if (needsFullRebuild) {
            currentIndex?.clear()
            keyToMetadata.clear()
            keyToStamp.clear()
            dirtyFlag.set(false)
            getIndexPath(activeModel)?.let { path ->
                File("$path.usearch").delete()
                File("$path.usearch.vec").delete()
                File("$path.meta").delete()
            }
        }

        var modified = false
        for (entity in embeddings) {
            val vec = getVector(entity) ?: continue
            val index = ensureInitialized(entity.modelName, vec.size)
            val key = computeKey(entity.id)
            val alreadyCurrent = !needsFullRebuild && index.contains(key) && hasCurrentStamp(entity)
            registerMetadata(entity)
            if (!alreadyCurrent) {
                if (index.add(key, vec)) {
                    modified = true
                }
            }
        }
        if (modified || needsFullRebuild) {
            persist()
        }
    }

    /**
     * Saves current index and sidecar metadata to disk.
     */
    fun persist(): Boolean {
        val index = currentIndex ?: return false
        val indexPath = getIndexPath(activeModel) ?: return false
        val dir = File(indexPath).parentFile
        if (dir != null && !dir.exists()) {
            dir.mkdirs()
        }
        val saved = index.save(indexPath)
        if (saved) {
            saveSidecarMetadata(File("$indexPath.meta"))
        }
        return saved
    }

    private fun saveSidecarMetadata(metaFile: File) {
        try {
            metaFile.bufferedWriter().use { writer ->
                for ((key, meta) in keyToMetadata) {
                    val stamp = keyToStamp[key] ?: ""
                    val safeNoteId = meta.noteId.replace('\t', ' ')
                    val safeEmbId = meta.embeddingId.replace('\t', ' ')
                    writer.write("$key\t$safeNoteId\t${meta.chunkIndex}\t$safeEmbId\t$stamp\n")
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to persist ANN sidecar metadata", e)
        }
    }

    private fun loadSidecarMetadata(metaFile: File) {
        if (!metaFile.exists()) return
        try {
            metaFile.forEachLine { line ->
                val parts = line.split('\t')
                if (parts.size >= 5) {
                    val key = parts[0].toLongOrNull() ?: return@forEachLine
                    val chunkIndex = parts[2].toIntOrNull() ?: 0
                    keyToMetadata[key] = PassageMetadata(
                        noteId = parts[1],
                        chunkIndex = chunkIndex,
                        embeddingId = parts[3]
                    )
                    if (parts[4].isNotBlank()) {
                        keyToStamp[key] = parts[4]
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to load ANN sidecar metadata", e)
            keyToMetadata.clear()
            keyToStamp.clear()
        }
    }

    private fun getIndexPath(modelName: String): String? {
        val ctx = context ?: return null
        val safeModel = modelName.replace(Regex("[^a-zA-Z0-9_-]"), "_")
        val dir = File(ctx.filesDir, "ann_indices")
        return File(dir, "notes_$safeModel").absolutePath
    }

    fun hasMetadata(embeddingId: String): Boolean =
        keyToMetadata.containsKey(computeKey(embeddingId))

    fun size(): Int = currentIndex?.size() ?: 0

    fun clear() {
        currentIndex?.clear()
        keyToMetadata.clear()
        keyToStamp.clear()
        dirtyFlag.set(false)
        if (activeModel.isNotBlank()) {
            getIndexPath(activeModel)?.let { path ->
                File("$path.usearch").delete()
                File("$path.usearch.vec").delete()
                File("$path.meta").delete()
            }
        }
    }
}
