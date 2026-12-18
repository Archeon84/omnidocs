package com.omnidocs.app.agent

import android.content.Context
import android.net.Uri
import com.omnidocs.app.ai.AiOutputProcessor
import com.omnidocs.app.ai.LlamaCppService
import com.omnidocs.app.ai.VisionImageHelper
import com.omnidocs.app.docimport.ConversionOutcome
import com.omnidocs.app.docimport.DocumentConverterFactory
import com.omnidocs.app.ocr.OcrEngineFactory
import com.omnidocs.app.util.sanitizeForHtml
import dagger.hilt.android.qualifiers.ApplicationContext
import org.json.JSONArray
import org.json.JSONObject
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Agent responsible for extracting structured text, visual captions, and metadata from
 * source documents (PDF, DOCX, DOC, XLSX, PPTX, MD, HTML, TXT) and camera/scanned images.
 *
 * Implements [Agent] contract and delegates conversion to [DocumentConverterFactory],
 * [OcrEngineFactory], and optional multimodal VLM captioning via [LlamaCppService].
 */
@Singleton
class ExtractionAgent(
    private val appContext: Context,
    private val converterFactory: DocumentConverterFactory,
    private val ocrEngineFactory: OcrEngineFactory,
    private val llamaCppService: LlamaCppService?,
    @Suppress("UNUSED_PARAMETER") dummy: Unit?
) : Agent {

    @Inject
    constructor(
        @ApplicationContext appContext: Context,
        converterFactory: DocumentConverterFactory,
        ocrEngineFactory: OcrEngineFactory,
        llamaCppService: LlamaCppService
    ) : this(appContext, converterFactory, ocrEngineFactory, llamaCppService, null)

    /** Secondary constructor for tests without LlamaCppService. */
    constructor(
        appContext: Context,
        converterFactory: DocumentConverterFactory,
        ocrEngineFactory: OcrEngineFactory
    ) : this(appContext, converterFactory, ocrEngineFactory, null, null)

    override val id: String = "agent_extraction"

    override suspend fun execute(input: AgentInput, context: AgentContext): AgentResult {
        if (context.isCancelled()) {
            return AgentResult.PermanentFailure("Extraction cancelled by user")
        }

        val uriString = input.payload["uri"]
            ?: return AgentResult.PermanentFailure("Missing 'uri' in extraction input payload")
        val mimeType = input.payload["mimeType"] ?: "application/octet-stream"
        val fileName = input.payload["fileName"] ?: "document"
        val language = input.payload["language"] ?: "en"

        val uri = try {
            Uri.parse(uriString)
        } catch (e: Exception) {
            return AgentResult.PermanentFailure("Invalid URI format: $uriString", e)
        } ?: return AgentResult.PermanentFailure("Invalid URI format: $uriString")

        if (context.isCancelled()) {
            return AgentResult.PermanentFailure("Extraction cancelled before processing")
        }

        // Handle image OCR extraction with bounding boxes + optional VLM visual captioning
        if (mimeType.startsWith("image/") || mimeType == "image/jpeg" || mimeType == "image/png") {
            val ocrEngine = ocrEngineFactory.getEngine()
            val ocrResult = ocrEngine.recognizeText(uri, language)
            val visualCaption = generateVisualCaptionIfSupported(uri)
            val payload = buildImageExtractionPayload(
                fileName = fileName,
                mimeType = mimeType,
                ocrResult = ocrResult,
                visualCaption = visualCaption
            )
            if (payload != null) {
                return AgentResult.Success(payload = payload)
            }
        }

        // Standard document extraction via converter factory
        val converter = converterFactory.getConverter(mimeType, fileName)
        return when (val outcome = converter.convert(appContext, uri, fileName)) {
            is ConversionOutcome.Success -> {
                AgentResult.Success(
                    payload = mapOf(
                        "title" to outcome.result.title,
                        "htmlContent" to outcome.result.htmlContent,
                        "plainText" to outcome.result.plainText,
                        "characterCount" to outcome.result.plainText.length,
                        "mimeType" to mimeType,
                        "fileName" to fileName
                    )
                )
            }
            is ConversionOutcome.Failure -> {
                AgentResult.PermanentFailure("Extraction failed: ${outcome.message}")
            }
        }
    }

    private suspend fun generateVisualCaptionIfSupported(uri: Uri): String? {
        val service = llamaCppService ?: return null
        if (!service.isVisionSupportedForActiveModel()) return null
        val bytes = VisionImageHelper.loadScaledJpegBytesFromUri(appContext, uri) ?: return null
        val prompt = "Describe this image concisely for search indexing. Include chart axes/trends, diagram components, objects, or layout structure in 2-4 sentences."
        val raw = try {
            service.generateWithImage(prompt, bytes, maxTokens = 180)
        } catch (_: Exception) {
            null
        } ?: return null
        return AiOutputProcessor.process(raw).trim().takeIf { it.isNotBlank() }
    }

    internal fun buildImageExtractionPayload(
        fileName: String,
        mimeType: String,
        ocrResult: com.omnidocs.app.ocr.OcrResult?,
        visualCaption: String?
    ): Map<String, Any>? {
        val hasOcrText = ocrResult != null && ocrResult.text.isNotBlank()
        if (!hasOcrText && visualCaption.isNullOrBlank()) return null

        val blocksJsonArray = JSONArray()
        if (ocrResult != null) {
            for ((idx, block) in ocrResult.blocks.withIndex()) {
                val bboxObj = JSONObject().apply {
                    put("left", block.boundingBox.left.toDouble())
                    put("top", block.boundingBox.top.toDouble())
                    put("right", block.boundingBox.right.toDouble())
                    put("bottom", block.boundingBox.bottom.toDouble())
                }
                val blockObj = JSONObject().apply {
                    put("blockIndex", idx)
                    put("blockType", "ocr_block")
                    put("content", block.text)
                    put("confidence", block.confidence.toDouble())
                    put("boundingBoxJson", bboxObj.toString())
                }
                blocksJsonArray.put(blockObj)
            }
        }

        val plainTextBuilder = StringBuilder()
        val htmlBuilder = StringBuilder()
        if (!visualCaption.isNullOrBlank()) {
            blocksJsonArray.put(
                JSONObject().apply {
                    put("blockIndex", blocksJsonArray.length())
                    put("blockType", "visual_caption")
                    put("content", visualCaption)
                }
            )
            plainTextBuilder.appendLine("## Visual Summary")
            plainTextBuilder.appendLine(visualCaption)
            htmlBuilder.append("<h2>Visual Summary</h2><p>")
                .append(sanitizeForHtml(visualCaption))
                .append("</p>")
        }
        if (hasOcrText && ocrResult != null) {
            if (plainTextBuilder.isNotEmpty()) plainTextBuilder.appendLine()
            plainTextBuilder.append(ocrResult.text)
            htmlBuilder.append(ocrResult.html)
        }

        val combinedPlain = plainTextBuilder.toString().trim()
        val combinedHtml = htmlBuilder.toString().trim()

        return mapOf(
            "title" to fileName.substringBeforeLast("."),
            "htmlContent" to combinedHtml,
            "plainText" to combinedPlain,
            "characterCount" to combinedPlain.length,
            "mimeType" to mimeType,
            "fileName" to fileName,
            "blocksJson" to blocksJsonArray.toString()
        )
    }
}
