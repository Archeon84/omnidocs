package com.omnidocs.app.ai

import android.content.Context
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "AiService"
private const val SUMMARY_MAX_TOKENS = 600
private const val PROOFREAD_MAX_TOKENS = 2048
private const val REWRITE_MAX_TOKENS = 2048
private const val SUMMARY_MAX_INPUT_CHARS = 3500
private const val PROOFREAD_MAX_INPUT_CHARS = 12000
private const val REWRITE_MAX_INPUT_CHARS = 12000

/**
 * Main AI orchestrator. Routes summarization, proofreading, and rewriting
 * requests through the on-device llama.cpp engine ([LlamaCppService]).
 *
 * Model priority: selected local model → first downloaded local model → none.
 * The active model is displayed in the editor's AI status indicator.
 */
@Singleton
class AiService @Inject constructor(
    @ApplicationContext private val context: Context,
    private val modelDownloadManager: ModelDownloadManager,
    private val llamaCppService: LlamaCppService,
    private val modelPreferences: ModelPreferences
) {
    /**
     * Check if any chat-compatible model is downloaded and ready for inference.
     */
    private fun isAnyModelDownloaded(): Boolean {
        return isAnyModelDownloaded(modelDownloadManager)
    }

    /**
     * Get the currently selected model info, or null if none downloaded.
     */
    private suspend fun getActiveModel(): ModelInfo? {
        return resolveActiveModel(modelPreferences, modelDownloadManager)
    }

    /**
     * Map language code to full readable language name for prompt clarity.
     */
    private fun getLanguageName(code: String): String {
        return when (code.lowercase()) {
            "en" -> "English"
            "ms" -> "Bahasa Melayu"
            "zh" -> "Chinese"
            "ja" -> "Japanese"
            "ko" -> "Korean"
            "ar" -> "Arabic"
            "hi" -> "Hindi"
            "fr" -> "French"
            "de" -> "German"
            "es" -> "Spanish"
            "ru" -> "Russian"
            "id" -> "Indonesian"
            "th" -> "Thai"
            "vi" -> "Vietnamese"
            else -> "English"
        }
    }

    /**
     * Build a prompt using the active model's prompt format.
     */
    private suspend fun buildPrompt(
        text: String,
        language: String,
        task: String
    ): String? {
        val model = getActiveModel() ?: return null
        val langName = getLanguageName(language)
        val langInstruction = if (language != "en") "\nWrite the output in $langName." else ""

        val (systemPrompt, userPrompt) = when (task) {
            "summarize" -> Pair(
                "You are an expert note summarizer. Produce a clean, factual summary.\n\n" +
                "Rules:\n" +
                "• Group bullet points (`• `) under bold headings (e.g. **Key Insights**, **Action Items**)\n" +
                "• Preserve names, figures, dates, and conclusions accurately\n" +
                "• End with a one-line `**Key Takeaway**: ...`\n" +
                "• Target 100-200 words unless the source is shorter\n" +
                "• Output only the structured summary with no preamble$langInstruction",
                "Summarize the following text in $langName:\n\n${truncateText(text, task, model)}"
            )
            "proofread" -> Pair(
                "You are an expert proofreader. Fix spelling, grammar, punctuation, and typos while preserving meaning, tone, and paragraph structure.\n\n" +
                "Rules:\n" +
                "• Output ONLY the corrected text directly\n" +
                "• Keep all paragraphs and details intact; do not summarize or omit sections\n" +
                "• Do not list edits or add commentary$langInstruction",
                "Correct all mistakes in the text below. Output only the corrected text in $langName:\n\n${truncateText(text, task, model)}"
            )
            "rewrite" -> Pair(
                "You are a professional editor. Rewrite the text to improve clarity, flow, and conciseness while preserving all facts, meaning, and paragraph structure.\n\n" +
                "Rules:\n" +
                "• Output ONLY the rewritten text directly\n" +
                "• Keep all paragraphs and details intact; do not summarize or omit sections\n" +
                "• Do not explain your edits or add preamble$langInstruction",
                "Rewrite the following text for clarity and flow in $langName. Output only the rewritten text:\n\n${truncateText(text, task, model)}"
            )
            else -> return null
        }

        return PromptBuilder.buildPrompt(model.promptFormat, systemPrompt, userPrompt, model)
    }

    private fun truncateText(text: String, task: String, model: ModelInfo? = null): String {
        val isCompact = model?.ragPromptProfile == RagPromptProfile.COMPACT_SUB_1B
        val maxChars = when (task) {
            "summarize" -> if (isCompact) 2800 else SUMMARY_MAX_INPUT_CHARS
            "proofread" -> if (isCompact) 5500 else PROOFREAD_MAX_INPUT_CHARS
            "rewrite" -> if (isCompact) 5500 else REWRITE_MAX_INPUT_CHARS
            else -> SUMMARY_MAX_INPUT_CHARS
        }
        if (text.length <= maxChars) return text
        val sub = text.take(maxChars)
        val boundary = sub.lastIndexOfAny(charArrayOf('\n', '.', '!', '?'))
        return if (boundary > maxChars / 2) sub.substring(0, boundary + 1).trim() else sub.trim()
    }

    suspend fun summarize(text: String, language: String): String? {
        val downloaded = isAnyModelDownloaded()
        Log.d(TAG, "Summarize called. Any model downloaded: $downloaded")
        if (!downloaded) {
            Log.d(TAG, "No model downloaded - AI features unavailable")
            return null
        }
        return try {
            val prompt = buildPrompt(text, language, "summarize") ?: return null
            val model = getActiveModel()
            Log.d(TAG, "Running summarize with ${model?.name ?: "unknown"} (lang=$language)")
            val result = llamaCppService.generate(
                prompt = prompt,
                maxTokens = SUMMARY_MAX_TOKENS,
                applyThermalBudget = false
            )
            val processed = result?.let { AiOutputProcessor.process(it) }
            Log.d(TAG, "Summarize result: ${processed?.take(50)}...")
            processed
        } catch (e: Exception) {
            Log.e(TAG, "Summarize error", e)
            null
        }
    }

    suspend fun proofread(text: String, language: String): String? {
        val downloaded = isAnyModelDownloaded()
        Log.d(TAG, "Proofread called. Any model downloaded: $downloaded")
        if (!downloaded) {
            Log.d(TAG, "No model downloaded - AI features unavailable")
            return null
        }
        return try {
            val prompt = buildPrompt(text, language, "proofread") ?: return null
            val model = getActiveModel()
            Log.d(TAG, "Running proofread with ${model?.name ?: "unknown"} (lang=$language)")
            val maxOut = if (model?.ragPromptProfile == RagPromptProfile.COMPACT_SUB_1B) 1280 else PROOFREAD_MAX_TOKENS
            val result = llamaCppService.generate(
                prompt = prompt,
                maxTokens = maxOut,
                applyThermalBudget = false
            )
            val processed = result?.let { AiOutputProcessor.processForTextTransform(it) }
            Log.d(TAG, "Proofread result: ${processed?.take(50)}...")
            processed
        } catch (e: Exception) {
            Log.e(TAG, "Proofread error", e)
            null
        }
    }

    suspend fun rewrite(text: String, language: String): String? {
        val downloaded = isAnyModelDownloaded()
        Log.d(TAG, "Rewrite called. Any model downloaded: $downloaded")
        if (!downloaded) {
            Log.d(TAG, "No model downloaded - AI features unavailable")
            return null
        }
        return try {
            val prompt = buildPrompt(text, language, "rewrite") ?: return null
            val model = getActiveModel()
            Log.d(TAG, "Running rewrite with ${model?.name ?: "unknown"} (lang=$language)")
            val maxOut = if (model?.ragPromptProfile == RagPromptProfile.COMPACT_SUB_1B) 1280 else REWRITE_MAX_TOKENS
            val result = llamaCppService.generate(
                prompt = prompt,
                maxTokens = maxOut,
                applyThermalBudget = false
            )
            val processed = result?.let { AiOutputProcessor.processForTextTransform(it) }
            Log.d(TAG, "Rewrite result: ${processed?.take(50)}...")
            processed
        } catch (e: Exception) {
            Log.e(TAG, "Rewrite error", e)
            null
        }
    }

    fun isSupportedLanguage(language: String): Boolean {
        return language == "en" || isAnyModelDownloaded()
    }

    fun stopCurrentGeneration() {
        llamaCppService.stopGeneration()
    }

    /**
     * Returns a display string describing the current AI model status.
     * Shows the active local model name, not "Gemini Nano".
     */
    fun getAiStatus(): String {
        return if (isAnyModelDownloaded()) {
            val models = modelDownloadManager.getDownloadedModels().filter { it.isDownloaded }
            if (models.isNotEmpty()) "${models.first().name} (Offline)"
            else "Models available (not downloaded)"
        } else {
            "No AI model — download one in Settings"
        }
    }
}
