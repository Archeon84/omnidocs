package com.omnidocs.app.ai

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "LongDocSynthesizer"

fun interface LlmTextGenerator {
    suspend fun generate(prompt: String, maxTokens: Int): String?
}

/**
 * Hierarchical Map-Reduce synthesizer for long documents (5,000+ words).
 *
 * Prevents mobile memory exhaustion (LMK kills) and long prefill latency by
 * decomposing multi-thousand-word notes into structured semantic batches,
 * running local extractions/summaries, and reducing them into a cohesive result.
 */
@Singleton
class LongDocumentSynthesizer(
    private val llmTextGenerator: LlmTextGenerator,
    private val noteBlockAdapter: NoteBlockAdapter,
    private val modelPreferences: ModelPreferences,
    private val modelDownloadManager: ModelDownloadManager
) {
    @Inject
    constructor(
        liteRtLmService: LiteRtLmService,
        noteBlockAdapter: NoteBlockAdapter,
        modelPreferences: ModelPreferences,
        modelDownloadManager: ModelDownloadManager
    ) : this(
        llmTextGenerator = LlmTextGenerator { prompt, maxTokens ->
            liteRtLmService.generate(prompt, maxTokens = maxTokens)
        },
        noteBlockAdapter = noteBlockAdapter,
        modelPreferences = modelPreferences,
        modelDownloadManager = modelDownloadManager
    )

    companion object {
        /** Threshold in estimated words where Map-Reduce triggers. */
        const val LONG_DOC_WORD_THRESHOLD = 1500

        /** Earlier Map-Reduce threshold for compact sub-1B models (keeps prefill fast & focused). */
        const val COMPACT_DOC_WORD_THRESHOLD = 900

        /** Token budget per map-batch to ensure fast mobile prefill (<2s). */
        const val MAP_BATCH_TOKEN_BUDGET = 1200

        /** Smaller map-batch budget for sub-1B models to avoid context dilution. */
        const val COMPACT_MAP_BATCH_TOKEN_BUDGET = 800
    }

    /**
     * Summarize a long document (supports 5,000+ words) using Hierarchical Map-Reduce.
     */
    suspend fun summarizeDocument(
        title: String,
        content: String,
        onProgress: ((Float) -> Unit)? = null
    ): String? = withContext(Dispatchers.IO) {
        if (content.isBlank()) return@withContext null

        val wordCount = content.split(Regex("\\s+")).count { it.isNotBlank() }
        val model = resolveActiveModel(modelPreferences, modelDownloadManager)
        val isCompact = model?.ragPromptProfile == RagPromptProfile.COMPACT_SUB_1B
        val wordThreshold = if (isCompact) COMPACT_DOC_WORD_THRESHOLD else LONG_DOC_WORD_THRESHOLD
        val mapBudget = if (isCompact) COMPACT_MAP_BATCH_TOKEN_BUDGET else MAP_BATCH_TOKEN_BUDGET

        // Fast path for short notes
        if (wordCount < wordThreshold) {
            val userPrompt = "Document Title: $title\n\nContent:\n$content\n\nTask: Provide a concise, well-structured summary with key takeaways."
            val fullPrompt = PromptBuilder.buildPrompt(
                format = model?.promptFormat ?: PromptFormat.GEMMA,
                systemPrompt = "You are an expert document summarizer. Output a clear, factual executive summary with bullet points and **bold** key terms.",
                userPrompt = userPrompt,
                model = model
            )
            onProgress?.invoke(0.5f)
            val result = llmTextGenerator.generate(fullPrompt, 600)
            onProgress?.invoke(1.0f)
            return@withContext result
        }

        // Long document path (5,000+ words): Hierarchical Chunking
        Log.d(TAG, "Summarizing long document ($wordCount words) using Hierarchical Map-Reduce")
        val segments = noteBlockAdapter.chunkText(noteId = "doc", noteTitle = title, text = content)
        if (segments.isEmpty()) return@withContext null

        // 1. Group segments into batches sized for the active model
        val batches = mutableListOf<List<SourceSegment>>()
        var currentBatch = mutableListOf<SourceSegment>()
        var currentTokens = 0

        for (segment in segments) {
            if (currentTokens + segment.tokenEstimate > mapBudget && currentBatch.isNotEmpty()) {
                batches.add(currentBatch.toList())
                currentBatch.clear()
                currentTokens = 0
            }
            currentBatch.add(segment)
            currentTokens += segment.tokenEstimate
        }
        if (currentBatch.isNotEmpty()) {
            batches.add(currentBatch)
        }

        Log.d(TAG, "Split document into ${batches.size} batches for map phase")

        // 2. Map Phase: Extract intermediate section summaries
        val intermediateSummaries = mutableListOf<String>()
        for ((idx, batch) in batches.withIndex()) {
            val batchText = batch.joinToString("\n\n") { seg ->
                val header = seg.headerContext?.let { "[$it]\n" } ?: ""
                "$header${seg.content}"
            }

            val mapUserPrompt = "Section of '$title':\n$batchText\n\nTask: Extract key facts, data points, decisions, and takeaways from this section concisely."
            val mapPrompt = PromptBuilder.buildPrompt(
                format = model?.promptFormat ?: PromptFormat.GEMMA,
                systemPrompt = "You are an analytical assistant. Summarize section facts without filler.",
                userPrompt = mapUserPrompt,
                model = model
            )

            val sectionSummary = llmTextGenerator.generate(mapPrompt, 350)
            if (!sectionSummary.isNullOrBlank()) {
                intermediateSummaries.add(sectionSummary.trim())
            }

            val progress = ((idx + 1).toFloat() / (batches.size + 1).toFloat())
            onProgress?.invoke(progress)
        }

        if (intermediateSummaries.isEmpty()) return@withContext null

        // 3. Reduce Phase: Synthesize into global executive summary
        val aggregatedContext = intermediateSummaries.mapIndexed { idx, s ->
            "### Part ${idx + 1}\n$s"
        }.joinToString("\n\n")

        val reduceUserPrompt = """Document: $title (Total ~${wordCount} words)
Key points extracted from across the entire document:
$aggregatedContext

Task: Synthesize these parts into a comprehensive, coherent executive summary of the entire document.
Structure:
- **Overview**: 2-3 sentences capturing the core premise and conclusion.
- **Key Findings & Decisions**: Bulleted list with bold key terms.
- **Action Items / Next Steps** (if applicable)."""

        val reducePrompt = PromptBuilder.buildPrompt(
            format = model?.promptFormat ?: PromptFormat.GEMMA,
            systemPrompt = "You are an executive document intelligence assistant. Provide a polished, well-structured synthesis.",
            userPrompt = reduceUserPrompt,
            model = model
        )

        onProgress?.invoke(0.95f)
        val finalSummary = llmTextGenerator.generate(reducePrompt, 800)
        onProgress?.invoke(1.0f)
        finalSummary
    }

    /**
     * Extract action items across a long document (5,000+ words).
     */
    suspend fun extractActionItems(
        title: String,
        content: String
    ): String? = withContext(Dispatchers.IO) {
        if (content.isBlank()) return@withContext null

        val wordCount = content.split(Regex("\\s+")).count { it.isNotBlank() }
        val model = resolveActiveModel(modelPreferences, modelDownloadManager)

        val segments = noteBlockAdapter.chunkText(noteId = "doc", noteTitle = title, text = content)
        if (segments.isEmpty()) return@withContext null

        val mapBudget = if (model?.ragPromptProfile == RagPromptProfile.COMPACT_SUB_1B) {
            COMPACT_MAP_BATCH_TOKEN_BUDGET
        } else {
            MAP_BATCH_TOKEN_BUDGET
        }

        val batches = mutableListOf<List<SourceSegment>>()
        var currentBatch = mutableListOf<SourceSegment>()
        var currentTokens = 0

        for (segment in segments) {
            if (currentTokens + segment.tokenEstimate > mapBudget && currentBatch.isNotEmpty()) {
                batches.add(currentBatch.toList())
                currentBatch.clear()
                currentTokens = 0
            }
            currentBatch.add(segment)
            currentTokens += segment.tokenEstimate
        }
        if (currentBatch.isNotEmpty()) batches.add(currentBatch)

        val extractedTasks = mutableListOf<String>()
        for (batch in batches) {
            val batchText = batch.joinToString("\n\n") { it.content }
            val prompt = PromptBuilder.buildPrompt(
                format = model?.promptFormat ?: PromptFormat.GEMMA,
                systemPrompt = "Extract any actionable tasks, deadlines, or assignees from the text. Return as bullet points. If none, output NONE.",
                userPrompt = batchText,
                model = model
            )
            val res = llmTextGenerator.generate(prompt, 250)
            if (!res.isNullOrBlank() && !res.contains("NONE", ignoreCase = true)) {
                extractedTasks.add(res.trim())
            }
        }

        if (extractedTasks.isEmpty()) return@withContext null

        // Consolidate into deduplicated task list
        val consolidatePrompt = PromptBuilder.buildPrompt(
            format = model?.promptFormat ?: PromptFormat.GEMMA,
            systemPrompt = "Consolidate and deduplicate this list of extracted tasks into a clean checklist with Markdown checkboxes (- [ ]).",
            userPrompt = extractedTasks.joinToString("\n"),
            model = model
        )
        llmTextGenerator.generate(consolidatePrompt, 500)
    }
}
