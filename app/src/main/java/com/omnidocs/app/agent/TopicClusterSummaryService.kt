package com.omnidocs.app.agent

import com.omnidocs.app.data.local.EntityDao
import com.omnidocs.app.data.local.NoteDao
import com.omnidocs.app.data.local.entity.NoteEntity
import com.omnidocs.app.graph.GraphEngine
import com.omnidocs.app.search.Tokenizer
import org.json.JSONArray
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Generates lightweight global topic-cluster summaries from `notes.tags` and `entities`
 * for broad workspace-level questions (e.g., "What are the main themes across my notes?"),
 * adapting GraphRAG's global/community-level retrieval (`all-in-rag` Ch. 7 & 9) to mobile.
 */
@Singleton
class TopicClusterSummaryService @Inject constructor(
    private val noteDao: NoteDao,
    private val entityDao: EntityDao? = null
) {

    suspend fun buildGlobalClusterEvidence(
        query: String,
        maxClusters: Int = DEFAULT_MAX_CLUSTERS
    ): List<EvidenceCandidate> {
        val allNotes = try {
            noteDao.getAllNotesSync()
        } catch (_: Exception) {
            return emptyList()
        }
        if (allNotes.isEmpty()) return emptyList()

        val queryTerms = Tokenizer.tokenize(query).toSet()

        // Optional focus filter: if the user asked "main themes in my meeting notes",
        // narrow to notes matching the non-generic qualifier when enough match.
        val focusTerms = queryTerms.filter { it !in GENERIC_GLOBAL_QUERY_TERMS }
        val scopedNotes = if (focusTerms.isNotEmpty()) {
            val matched = allNotes.filter { note ->
                val folded = "${note.title} ${note.tags} ${note.plainText.take(400)}".lowercase()
                focusTerms.any { folded.contains(it) }
            }
            if (matched.isNotEmpty()) matched else allNotes
        } else {
            allNotes
        }

        // Group notes by meaningful non-stop tags
        val tagBuckets = LinkedHashMap<String, MutableList<NoteEntity>>()
        val uncategorized = mutableListOf<NoteEntity>()

        for (note in scopedNotes) {
            val tags = parseTags(note.tags)
                .map { it.trim().lowercase() }
                .filter { it.isNotBlank() && it !in GraphEngine.GENERIC_STOP_TAGS }
                .distinct()
            if (tags.isEmpty()) {
                uncategorized.add(note)
            } else {
                for (tag in tags) {
                    tagBuckets.getOrPut(tag) { mutableListOf() }.add(note)
                }
            }
        }

        val sortedClusters = tagBuckets.entries
            .sortedByDescending { it.value.size }
            .take(maxClusters)

        val candidates = mutableListOf<EvidenceCandidate>()
        for ((idx, entry) in sortedClusters.withIndex()) {
            val clusterTag = entry.key
            val notesInCluster = entry.value.sortedByDescending { it.updatedAt }
            val leadNote = notesInCluster.first()
            val summaryText = formatClusterSummary(clusterTag, notesInCluster)
            val score = (0.88f - idx * 0.04f).coerceAtLeast(0.55f)
            candidates.add(
                EvidenceCandidate(
                    noteId = leadNote.id,
                    noteTitle = "Topic Cluster: #$clusterTag (${notesInCluster.size} notes)",
                    text = summaryText,
                    score = score,
                    matchType = "cluster"
                )
            )
        }

        // Fallback when notes have few tags: group recent notes + top entities into a workspace digest
        if (candidates.isEmpty() || (uncategorized.isNotEmpty() && candidates.size < maxClusters)) {
            val digestNotes = if (candidates.isEmpty()) scopedNotes else uncategorized
            val sorted = digestNotes.sortedByDescending { it.updatedAt }
            val lead = sorted.first()
            val topEntities = try {
                entityDao?.getAllEntitiesSync()?.take(8)?.map { it.canonicalName }.orEmpty()
            } catch (_: Exception) {
                emptyList()
            }
            val digestText = buildString {
                appendLine("Workspace Digest (${sorted.size} notes):")
                if (topEntities.isNotEmpty()) {
                    appendLine("Key entities: ${topEntities.joinToString(", ")}")
                }
                for (note in sorted.take(MAX_NOTES_PER_CLUSTER)) {
                    val title = note.title.ifBlank { "Untitled" }
                    val gist = firstSentenceOrSnippet(note.plainText)
                    if (gist.isNotBlank()) {
                        appendLine("- $title: $gist")
                    } else {
                        appendLine("- $title")
                    }
                }
            }.trim()

            candidates.add(
                EvidenceCandidate(
                    noteId = lead.id,
                    noteTitle = "Workspace Topic Overview (${sorted.size} notes)",
                    text = digestText,
                    score = 0.72f,
                    matchType = "cluster"
                )
            )
        }

        return candidates.take(maxClusters)
    }

    private fun formatClusterSummary(tag: String, notes: List<NoteEntity>): String {
        return buildString {
            appendLine("Topic #$tag covers ${notes.size} note(s):")
            for (note in notes.take(MAX_NOTES_PER_CLUSTER)) {
                val title = note.title.ifBlank { "Untitled" }
                val gist = firstSentenceOrSnippet(note.plainText)
                if (gist.isNotBlank()) {
                    appendLine("- $title: $gist")
                } else {
                    appendLine("- $title")
                }
            }
        }.trim()
    }

    private fun firstSentenceOrSnippet(plainText: String): String {
        val cleaned = plainText.replace(Regex("\\s+"), " ").trim()
        if (cleaned.isEmpty()) return ""
        val sentenceEnd = cleaned.indexOfAny(charArrayOf('.', '!', '?'))
        return if (sentenceEnd in 15..140) {
            cleaned.substring(0, sentenceEnd + 1)
        } else {
            cleaned.take(120)
        }
    }

    private fun parseTags(tagsJson: String): List<String> {
        if (tagsJson.isBlank() || tagsJson == "[]") return emptyList()
        return try {
            val arr = JSONArray(tagsJson)
            (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
        } catch (_: Exception) {
            tagsJson.split(',').map { it.trim() }.filter { it.isNotBlank() }
        }
    }

    companion object {
        private const val DEFAULT_MAX_CLUSTERS = 4
        private const val MAX_NOTES_PER_CLUSTER = 4
        private val GENERIC_GLOBAL_QUERY_TERMS = setOf(
            "main", "theme", "themes", "topic", "topics", "across", "all", "note", "notes",
            "summarize", "summary", "overall", "workspace", "overview", "big", "picture",
            "cover", "what", "are", "the", "my", "key"
        )
    }
}
