package com.omnidocs.app.agent

import com.omnidocs.app.data.local.ActionItemDao
import com.omnidocs.app.data.local.EntityDao
import com.omnidocs.app.data.local.NoteDao
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Safe, parameterized structured-query resolver for aggregate/count/list questions
 * ("how many overdue tasks?", "list all my pending action items", "how many notes do I have?",
 * "latest notes", "list all projects/people") — a mobile-safe alternative to free-form Text2SQL
 * from `all-in-rag` Ch. 4 (`13_text2sql.md`).
 *
 * Queries Room DAOs directly and returns a high-confidence [EvidenceCandidate] so
 * [AnswerAgent] has exact counts and lists rather than incomplete top-K text chunks.
 */
@Singleton
class StructuredWorkspaceQueryService @Inject constructor(
    private val noteDao: NoteDao,
    private val actionItemDao: ActionItemDao,
    private val entityDao: EntityDao
) {
    private val dateFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd")
        .withZone(ZoneId.systemDefault())

    suspend fun resolveAggregateEvidence(
        query: String,
        queryType: QueryType,
        nowMs: Long = System.currentTimeMillis()
    ): List<EvidenceCandidate> {
        val lower = query.lowercase()
        val results = mutableListOf<EvidenceCandidate>()

        val asksAboutTasks = queryType == QueryType.TASK ||
            TASK_INTENT_REGEX.containsMatchIn(lower)
        val asksAboutEntities = ENTITY_LIST_REGEX.containsMatchIn(lower)
        val asksAboutNotes = NOTE_AGGREGATE_REGEX.containsMatchIn(lower)

        if (asksAboutTasks) {
            buildTaskAggregateCandidate(lower, nowMs)?.let { results.add(it) }
        }
        if (asksAboutEntities) {
            buildEntityAggregateCandidate(lower)?.let { results.add(it) }
        }
        if (asksAboutNotes || (!asksAboutTasks && !asksAboutEntities && COUNT_OR_LATEST_REGEX.containsMatchIn(lower))) {
            buildNoteAggregateCandidate(lower)?.let { results.add(it) }
        }

        return results
    }

    private suspend fun buildTaskAggregateCandidate(lowerQuery: String, nowMs: Long): EvidenceCandidate? {
        val allTasks = try {
            actionItemDao.getAllActionItemsSync()
        } catch (_: Exception) {
            return null
        }

        val pending = allTasks.filter { it.status == "pending" || it.status == "in_progress" }
        val completed = allTasks.filter { it.status == "completed" }
        val overdue = pending.filter { it.dueAt != null && it.dueAt < nowMs }

        val targetItems = when {
            lowerQuery.contains("overdue") -> overdue
            lowerQuery.contains("completed") || lowerQuery.contains("done") -> completed
            else -> pending
        }

        val leadNoteId = targetItems.firstOrNull { it.noteId.isNotBlank() }?.noteId
            ?: allTasks.firstOrNull { it.noteId.isNotBlank() }?.noteId
            ?: "__workspace_index__"

        val summary = buildString {
            appendLine("Structured Task Summary:")
            appendLine("- Total tasks: ${allTasks.size}")
            appendLine("- Active/pending tasks: ${pending.size}")
            appendLine("- Overdue tasks: ${overdue.size}")
            appendLine("- Completed tasks: ${completed.size}")
            if (targetItems.isNotEmpty()) {
                appendLine("Matching tasks:")
                for (task in targetItems.take(MAX_LIST_ITEMS)) {
                    val dueStr = task.dueAt?.let { " (due ${dateFormatter.format(Instant.ofEpochMilli(it))})" } ?: ""
                    val ownerStr = task.owner?.takeIf { it.isNotBlank() }?.let { " [owner: $it]" } ?: ""
                    appendLine("- ${task.title} [${task.status}, ${task.priority}]$dueStr$ownerStr")
                }
                if (targetItems.size > MAX_LIST_ITEMS) {
                    appendLine("- ...and ${targetItems.size - MAX_LIST_ITEMS} more")
                }
            }
        }.trim()

        return EvidenceCandidate(
            noteId = leadNoteId,
            noteTitle = "Structured Workspace Index (Tasks)",
            text = summary,
            score = STRUCTURED_CANDIDATE_SCORE,
            matchType = "structured"
        )
    }

    private suspend fun buildNoteAggregateCandidate(lowerQuery: String): EvidenceCandidate? {
        val allNotes = try {
            noteDao.getAllNotesSync()
        } catch (_: Exception) {
            return null
        }
        if (allNotes.isEmpty()) return null

        val pinned = allNotes.filter { it.isPinned }
        val sortedRecent = allNotes.sortedByDescending { it.updatedAt }
        val leadNoteId = sortedRecent.first().id

        val summary = buildString {
            appendLine("Structured Workspace Notes Summary:")
            appendLine("- Total active notes: ${allNotes.size}")
            appendLine("- Pinned notes: ${pinned.size}")
            val listTarget = if (lowerQuery.contains("pinned")) pinned else sortedRecent
            val label = if (lowerQuery.contains("pinned")) "Pinned notes" else "Most recently updated notes"
            if (listTarget.isNotEmpty()) {
                appendLine("$label:")
                for (n in listTarget.take(MAX_LIST_ITEMS)) {
                    val dateStr = dateFormatter.format(Instant.ofEpochMilli(n.updatedAt))
                    appendLine("- ${n.title.ifBlank { "Untitled" }} (updated $dateStr)")
                }
            }
        }.trim()

        return EvidenceCandidate(
            noteId = leadNoteId,
            noteTitle = "Structured Workspace Index (Notes)",
            text = summary,
            score = STRUCTURED_CANDIDATE_SCORE,
            matchType = "structured"
        )
    }

    private suspend fun buildEntityAggregateCandidate(lowerQuery: String): EvidenceCandidate? {
        val allEntities = try {
            entityDao.getAllEntitiesSync()
        } catch (_: Exception) {
            return null
        }
        if (allEntities.isEmpty()) return null

        val requestedType = when {
            lowerQuery.contains("person") || lowerQuery.contains("people") -> "person"
            lowerQuery.contains("project") -> "project"
            lowerQuery.contains("organization") || lowerQuery.contains("company") || lowerQuery.contains("companies") -> "organization"
            lowerQuery.contains("place") || lowerQuery.contains("location") -> "place"
            else -> null
        }
        val filtered = if (requestedType != null) {
            allEntities.filter { it.entityType.equals(requestedType, ignoreCase = true) }
        } else {
            allEntities
        }
        val items = if (filtered.isNotEmpty()) filtered else allEntities

        val leadNoteId = try {
            noteDao.getAllNotesSync().firstOrNull()?.id ?: "__workspace_index__"
        } catch (_: Exception) {
            "__workspace_index__"
        }

        val summary = buildString {
            appendLine("Structured Knowledge Graph Entities (${items.size}):")
            for (ent in items.take(MAX_LIST_ITEMS)) {
                appendLine("- ${ent.canonicalName} (${ent.entityType})")
            }
            if (items.size > MAX_LIST_ITEMS) {
                appendLine("- ...and ${items.size - MAX_LIST_ITEMS} more")
            }
        }.trim()

        return EvidenceCandidate(
            noteId = leadNoteId,
            noteTitle = "Structured Workspace Index (Entities)",
            text = summary,
            score = STRUCTURED_CANDIDATE_SCORE,
            matchType = "structured"
        )
    }

    companion object {
        private const val MAX_LIST_ITEMS = 12
        private const val STRUCTURED_CANDIDATE_SCORE = 0.96f

        private val TASK_INTENT_REGEX = Regex(
            """(?i)\b(task|tasks|todo|todos|action item|action items|overdue|pending|deadline|deadlines)\b"""
        )
        private val NOTE_AGGREGATE_REGEX = Regex(
            """(?i)\b(how many notes|total notes|count.*notes|latest notes|most recent notes|pinned notes|all my notes)\b"""
        )
        private val ENTITY_LIST_REGEX = Regex(
            """(?i)\b(list all|all the|how many)\s+(people|persons|projects|organizations|companies|entities|clients)\b"""
        )
        private val COUNT_OR_LATEST_REGEX = Regex(
            """(?i)\b(how many|count|total|latest|most recent|pinned)\b"""
        )
    }
}
