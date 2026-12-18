package com.omnidocs.app.ai

import android.util.Log
import com.omnidocs.app.data.repository.NotesRepository
import com.omnidocs.app.domain.model.Note
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "AutoTagger"

@Singleton
class AutoTagger private constructor(
    private val llamaCppService: LlamaCppService,
    private val repository: NotesRepository,
    private val modelPreferences: ModelPreferences?,
    private val modelDownloadManager: ModelDownloadManager?,
    @Suppress("UNUSED_PARAMETER") marker: Unit?
) {
    @Inject
    constructor(
        llamaCppService: LlamaCppService,
        repository: NotesRepository,
        modelPreferences: ModelPreferences,
        modelDownloadManager: ModelDownloadManager
    ) : this(llamaCppService, repository, modelPreferences, modelDownloadManager, null)

    constructor(
        llamaCppService: LlamaCppService,
        repository: NotesRepository
    ) : this(llamaCppService, repository, null, null, null)
    // Fire-and-forget scope for post-save auto-tagging. Outlives the ViewModel so
    // navigation doesn't cancel the slow offline-LLM call.
    private val taggingScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Fire-and-forget tagging for a newly created note. Runs off the ViewModel
     * scope so a back-navigation never cancels it, and the slow offline-LLM call
     * never blocks save/navigation.
     */
    fun tagNoteAsync(note: Note) {
        taggingScope.launch {
            try {
                val tags = generateTags(note.title, note.content)
                repository.updateNote(note.copy(tags = tags))
            } catch (e: Exception) {
                Log.e(TAG, "Tag generation failed", e)
            }
        }
    }

    suspend fun generateTags(title: String, content: String): String {
        if (content.length < 50) return "[]"

        return try {
            val plainText = android.text.Html.fromHtml(content, android.text.Html.FROM_HTML_MODE_LEGACY).toString()
            val truncated = plainText.take(600)

            val systemPrompt = "You are a note tagging assistant. Analyze the note and generate 2-5 concise lowercase tags. " +
                "Return ONLY a JSON array of lowercase strings (e.g., [\"programming\", \"tutorial\"]), nothing else."
            val userPrompt = "Title: $title\nContent: $truncated"

            val activeModel = if (modelPreferences != null && modelDownloadManager != null) {
                resolveActiveModel(modelPreferences, modelDownloadManager)
            } else {
                null
            }
            val prompt = if (activeModel != null) {
                PromptBuilder.buildPrompt(activeModel.promptFormat, systemPrompt, userPrompt, activeModel)
            } else {
                "$systemPrompt\n\n$userPrompt"
            }

            val result = llamaCppService.generate(prompt, maxTokens = 100) ?: return "[]"
            val cleaned = AiOutputProcessor.process(result)
            val tags = parseTags(cleaned)
            Log.d(TAG, "Generated ${tags.size} tags")
            org.json.JSONArray(tags).toString()
        } catch (e: Exception) {
            Log.e(TAG, "Tag generation failed", e)
            "[]"
        }
    }

    private fun parseTags(raw: String): List<String> {
        return try {
            val cleaned = raw.trim()
                .removePrefix("```json")
                .removePrefix("```")
                .removeSuffix("```")
                .trim()
            val array = org.json.JSONArray(cleaned)
            (0 until array.length()).map { array.getString(it).lowercase() }
        } catch (e: Exception) {
            emptyList()
        }
    }
}