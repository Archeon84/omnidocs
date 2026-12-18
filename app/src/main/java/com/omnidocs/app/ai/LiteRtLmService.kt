package com.omnidocs.app.ai

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.util.Log
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.BackendType
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import com.google.ai.edge.litertlm.Modality
import com.google.ai.edge.litertlm.RepetitionPenaltyConfig
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.ThinkingConfig
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton

private typealias LiteRtModelInfo = com.google.ai.edge.litertlm.ModelInfo

private const val TAG = "LiteRtLmService"
private const val LOAD_TIMEOUT_MS = 60_000L
private const val GENERATE_TIMEOUT_MS = 240_000L

/** Runtime capabilities discovered via LiteRT-LM's pre-load ModelInfo API. */
data class RuntimeModelMetadata(
    val maxContextTokens: Int,
    val supportsGpu: Boolean,
    val supportsVision: Boolean,
    val supportsAudio: Boolean,
    val isDynamicContext: Boolean
)

internal object LiteRtModelPolicy {
    fun resolveEffectiveContextTokens(
        ramBudgetTokens: Int,
        modelMaxContextTokens: Int?,
        preferredMaxContextTokens: Int? = null
    ): Int {
        var effective = ramBudgetTokens
        if (modelMaxContextTokens != null && modelMaxContextTokens > 0) {
            effective = minOf(effective, modelMaxContextTokens)
        }
        if (preferredMaxContextTokens != null && preferredMaxContextTokens > 0) {
            effective = minOf(effective, preferredMaxContextTokens)
        }
        return effective
    }

    fun shouldAttemptGpuBackend(metadata: RuntimeModelMetadata?): Boolean {
        return metadata == null || metadata.supportsGpu
    }
}

internal data class ParsedLiteRtPrompt(
    val systemInstruction: String?,
    val history: List<Pair<String, String>>,
    val userMessage: String,
    val disableThinking: Boolean
)

/**
 * Extracts structured roles (`systemInstruction`, prior multi-turn `history`, final `userMessage`,
 * and `<think></think>` suppression) from prompts built by [PromptBuilder] so LiteRT-LM's
 * [Conversation] applies the model's native Jinja template cleanly without double-wrapping roles.
 */
internal object LiteRtPromptParser {
    private val CHATML_TURN_REGEX = Regex("""<\|im_start\|>(system|user|assistant)(?:\r?\n|$)""")
    private val GEMMA_TURN_REGEX = Regex("""<start_of_turn>(user|model)(?:\r?\n|$)""")
    private val LLAMA3_TURN_REGEX = Regex("""<\|start_header_id\|>(system|user|assistant)<\|end_header_id\|>(?:\r?\n\r?\n|\r?\n|$)""")
    private val PHI4_TURN_REGEX = Regex("""<\|(system|user|assistant)\|>(?:\r?\n|$)""")

    fun parse(rawPrompt: String, expectedFormat: PromptFormat? = null): ParsedLiteRtPrompt {
        val trimmed = rawPrompt.trim()
        if (trimmed.isEmpty()) {
            return ParsedLiteRtPrompt(null, emptyList(), "", false)
        }

        if (expectedFormat != null) {
            return when (expectedFormat) {
                PromptFormat.CHATML -> parseChatMl(trimmed)
                PromptFormat.GEMMA -> parseGemma(trimmed)
                PromptFormat.LLAMA3 -> parseRoleDelimited(trimmed, LLAMA3_TURN_REGEX, "<|eot_id|>")
                PromptFormat.PHI4 -> parseRoleDelimited(trimmed, PHI4_TURN_REGEX, "<|end|>")
            }
        }

        // Only auto-detect from leading turn markers so untrusted delimiter strings inside
        // user/document payloads can never hijack prompt format parsing.
        return when {
            trimmed.startsWith("<|im_start|>") -> parseChatMl(trimmed)
            trimmed.startsWith("<start_of_turn>") -> parseGemma(trimmed)
            trimmed.startsWith("<|start_header_id|>") -> parseRoleDelimited(trimmed, LLAMA3_TURN_REGEX, "<|eot_id|>")
            trimmed.startsWith("<|system|>") || trimmed.startsWith("<|user|>") -> parseRoleDelimited(trimmed, PHI4_TURN_REGEX, "<|end|>")
            else -> ParsedLiteRtPrompt(null, emptyList(), trimmed, false)
        }
    }

    private fun parseChatMl(prompt: String): ParsedLiteRtPrompt {
        val matches = CHATML_TURN_REGEX.findAll(prompt).toList()
        if (matches.isEmpty()) return ParsedLiteRtPrompt(null, emptyList(), prompt, false)

        var systemInstruction: String? = null
        val turns = mutableListOf<Pair<String, String>>()
        var disableThinking = false

        for (i in matches.indices) {
            val role = matches[i].groupValues[1].lowercase()
            val contentStart = matches[i].range.last + 1
            val rawEnd = if (i + 1 < matches.size) matches[i + 1].range.first else prompt.length
            val rawSlice = prompt.substring(contentStart, rawEnd)
            val isTrailingAssistant = (i == matches.lastIndex && role == "assistant")

            if (isTrailingAssistant) {
                if (rawSlice.contains("<think></think>")) {
                    disableThinking = true
                }
                continue
            }

            val cleaned = rawSlice.trimEnd().removeSuffix("<|im_end|>").trim()
            if (role == "system" && systemInstruction == null && turns.isEmpty()) {
                systemInstruction = cleaned.ifBlank { null }
            } else if (role == "user" || role == "assistant") {
                turns.add(role to cleaned)
            }
        }

        return finalizeTurns(systemInstruction, turns, prompt, disableThinking)
    }

    private fun parseGemma(prompt: String): ParsedLiteRtPrompt {
        val matches = GEMMA_TURN_REGEX.findAll(prompt).toList()
        if (matches.isEmpty()) return ParsedLiteRtPrompt(null, emptyList(), prompt, false)

        val turns = mutableListOf<Pair<String, String>>()
        for (i in matches.indices) {
            val rawRole = matches[i].groupValues[1].lowercase()
            val role = if (rawRole == "model") "assistant" else "user"
            val contentStart = matches[i].range.last + 1
            val rawEnd = if (i + 1 < matches.size) matches[i + 1].range.first else prompt.length
            val rawSlice = prompt.substring(contentStart, rawEnd)
            val isTrailingModel = (i == matches.lastIndex && role == "assistant" && !rawSlice.contains("<end_of_turn>"))
            if (isTrailingModel) continue

            val cleaned = rawSlice.trimEnd().removeSuffix("<end_of_turn>").trim()
            turns.add(role to cleaned)
        }

        return finalizeTurns(null, turns, prompt, disableThinking = false)
    }

    private fun parseRoleDelimited(prompt: String, headerRegex: Regex, endToken: String): ParsedLiteRtPrompt {
        val matches = headerRegex.findAll(prompt).toList()
        if (matches.isEmpty()) return ParsedLiteRtPrompt(null, emptyList(), prompt, false)

        var systemInstruction: String? = null
        val turns = mutableListOf<Pair<String, String>>()

        for (i in matches.indices) {
            val role = matches[i].groupValues[1].lowercase()
            val contentStart = matches[i].range.last + 1
            val rawEnd = if (i + 1 < matches.size) matches[i + 1].range.first else prompt.length
            val rawSlice = prompt.substring(contentStart, rawEnd)
            val isTrailingAssistant = (i == matches.lastIndex && role == "assistant" && !rawSlice.contains(endToken))
            if (isTrailingAssistant) continue

            val cleaned = rawSlice.trimEnd().removeSuffix(endToken).trim()
            if (role == "system" && systemInstruction == null && turns.isEmpty()) {
                systemInstruction = cleaned.ifBlank { null }
            } else if (role == "user" || role == "assistant") {
                turns.add(role to cleaned)
            }
        }

        return finalizeTurns(systemInstruction, turns, prompt, disableThinking = false)
    }

    private fun finalizeTurns(
        systemInstruction: String?,
        turns: List<Pair<String, String>>,
        fallback: String,
        disableThinking: Boolean
    ): ParsedLiteRtPrompt {
        if (turns.isEmpty()) {
            return ParsedLiteRtPrompt(systemInstruction, emptyList(), fallback, disableThinking)
        }
        val lastUserIdx = turns.indexOfLast { it.first == "user" }
        return if (lastUserIdx >= 0) {
            ParsedLiteRtPrompt(
                systemInstruction = systemInstruction,
                history = turns.subList(0, lastUserIdx),
                userMessage = turns[lastUserIdx].second,
                disableThinking = disableThinking
            )
        } else {
            ParsedLiteRtPrompt(
                systemInstruction = systemInstruction,
                history = turns,
                userMessage = "",
                disableThinking = disableThinking
            )
        }
    }
}

@Singleton
class LiteRtLmService @Inject constructor(
    @ApplicationContext private val context: Context,
    private val modelDownloadManager: ModelDownloadManager,
    private val modelPreferences: ModelPreferences,
    private val thermalBudgetManager: ThermalBudgetManager? = null,
    private val nativeMemoryManager: Provider<NativeMemoryManager>? = null,
    private val deviceCapabilityManager: DeviceCapabilityManager? = null
) : ComponentCallbacks2 {

    private var engine: Engine? = null

    @Volatile
    private var modelLoaded = false

    @Volatile
    private var loadedModelId: String? = null

    @Volatile
    private var isLoadingModel = false

    private val modelMutex = Mutex()
    // Lock order: inferenceMutex -> modelMutex (never reversed; Mutex is non-reentrant).
    // Serializes all Conversation inference and ensures unloadModel() never closes
    // the Engine while a native Conversation is still running.
    private val inferenceMutex = Mutex()
    // Guards Conversation.cancelProcess() vs Conversation.close() against racing.
    private val conversationLock = Any()

    @Volatile
    private var activeConversation: Conversation? = null

    @Volatile
    private var activeJob: Job? = null

    @Volatile
    private var lastStreamThermalCapped = false

    @Volatile
    private var lastPromptTruncated = false

    @Volatile
    private var lastStopReasonCode: Int = StopReason.UNKNOWN

    @Volatile
    private var loadedModelMetadata: RuntimeModelMetadata? = null

    @Volatile
    private var loadedModelInfo: ModelInfo? = null

    @Volatile
    private var loadedMaxContextTokens: Int = 4096

    init {
        context.registerComponentCallbacks(this)
        Log.d(TAG, "LiteRtLmService initialized with Google LiteRT-LM runtime")
    }

    fun isNativeLibLoaded(): Boolean = true

    fun isReady(): Boolean = modelLoaded && engine?.isInitialized() == true

    fun isModelLoaded(modelId: String): Boolean = isReady() && loadedModelId == modelId

    fun wasLastStreamCapped(): Boolean = lastStreamThermalCapped

    fun wasPromptTruncated(): Boolean = lastPromptTruncated

    fun lastStopReason(): Int = lastStopReasonCode

    fun getLoadedModelMetadata(): RuntimeModelMetadata? = loadedModelMetadata

    /**
     * Returns the active context window ceiling (in tokens) for [model],
     * matching the value used to initialize LiteRT-LM's KV cache.
     */
    fun getEffectiveMaxContextTokens(model: ModelInfo? = null): Int {
        if (modelLoaded && (model == null || model.id == loadedModelId)) {
            return loadedMaxContextTokens
        }
        val targetModel = model ?: loadedModelInfo
        return LiteRtModelPolicy.resolveEffectiveContextTokens(
            ramBudgetTokens = computeMaxContextTokens(targetModel),
            modelMaxContextTokens = if (targetModel?.id == loadedModelId) loadedModelMetadata?.maxContextTokens else null,
            preferredMaxContextTokens = targetModel?.preferredMaxContextTokens
        )
    }

    /**
     * Inspect `.litertlm` bundle capabilities before allocating the inference engine.
     * Returns null for legacy `.task` models or unreadable files.
     */
    fun inspectModelMetadata(modelPath: String): RuntimeModelMetadata? {
        return try {
            LiteRtModelInfo.from(modelPath).use { info ->
                val modalities = info.inputModalities()
                val textBackends = info.supportedBackends(Modality.TEXT)
                RuntimeModelMetadata(
                    maxContextTokens = info.maxContextTokens(),
                    supportsGpu = BackendType.GPU in textBackends,
                    supportsVision = modalities.vision,
                    supportsAudio = modalities.audio,
                    isDynamicContext = info.isDynamicContext()
                )
            }
        } catch (e: Throwable) {
            Log.d(TAG, "ModelInfo introspection unavailable for $modelPath: ${e.message}")
            null
        }
    }

    /**
     * Compute maximum safe context tokens based on device RAM.
     * Flagship devices (>=10GB RAM) allow 8,192 tokens.
     * Mid-tier devices (6-8GB RAM) use 6,144 tokens.
     * Budget devices (<6GB RAM) clamp to 4,096 tokens to avoid Low Memory Killer (LMK).
     * Hardware-constrained devices further clamp to 2,048 tokens.
     */
    fun computeMaxContextTokens(model: ModelInfo? = null): Int {
        val baseTokens = try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val memInfo = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(memInfo)
            val totalRamGb = memInfo.totalMem / (1024L * 1024L * 1024L)
            when {
                totalRamGb >= 10 -> 8192
                totalRamGb >= 6 -> 6144
                else -> 4096
            }
        } catch (_: Exception) {
            4096
        }

        if (model != null && deviceCapabilityManager != null) {
            if (!deviceCapabilityManager.isModelSafeForHardware(model)) {
                Log.w(TAG, "Hardware constraint detected for ${model.name}; clamping context to 2048")
                return minOf(baseTokens, 2048)
            }
        }
        return baseTokens
    }

    suspend fun loadModel(modelId: String? = null): Boolean {
        return inferenceMutex.withLock {
            loadModelLocked(modelId)
        }
    }

    private suspend fun loadModelLocked(modelId: String? = null): Boolean {
        if (isLoadingModel) {
            Log.w(TAG, "loadModel already in progress, skipping")
            return false
        }

        if (modelLoaded) {
            val requestedId = modelId ?: resolveActiveModel(modelPreferences, modelDownloadManager)?.id
            if (requestedId == null || requestedId == loadedModelId) {
                Log.d(TAG, "Model $loadedModelId already resident in LiteRT-LM")
                return true
            }
            Log.d(TAG, "Switching resident model $loadedModelId -> $requestedId")
            unloadModelLocked()
        }

        isLoadingModel = true
        return try {
            val slotManager = nativeMemoryManager?.get()
            val loadBlock: suspend () -> Boolean = {
                modelMutex.withLock {
                    if (modelLoaded) return@withLock true

                    val model = if (modelId != null) {
                        modelDownloadManager.getDownloadedModels().find {
                            it.id == modelId && it.isDownloaded
                        }
                    } else {
                        resolveActiveModel(modelPreferences, modelDownloadManager)
                    } ?: run {
                        Log.e(TAG, "No downloaded LiteRT model found (requested: $modelId)")
                        return@withLock false
                    }

                    val modelPath = modelDownloadManager.getModelPath(model)
                    val file = File(modelPath)
                    if (!file.exists() || file.length() == 0L) {
                        Log.e(TAG, "LiteRT model file missing or empty: $modelPath")
                        return@withLock false
                    }

                    Log.d(TAG, "Loading LiteRT model: ${model.name} from $modelPath (${file.length() / 1024 / 1024}MB)")

                    val runtimeMeta = inspectModelMetadata(modelPath)
                    val maxTokens = LiteRtModelPolicy.resolveEffectiveContextTokens(
                        ramBudgetTokens = computeMaxContextTokens(model),
                        modelMaxContextTokens = runtimeMeta?.maxContextTokens,
                        preferredMaxContextTokens = model.preferredMaxContextTokens
                    )
                    if (runtimeMeta != null) {
                        Log.d(
                            TAG,
                            "ModelInfo: maxCtx=${runtimeMeta.maxContextTokens} (clamped=$maxTokens), " +
                                "gpu=${runtimeMeta.supportsGpu}, vision=${runtimeMeta.supportsVision}, " +
                                "audio=${runtimeMeta.supportsAudio}, dynamicCtx=${runtimeMeta.isDynamicContext}"
                        )
                    }
                    val attemptGpu = LiteRtModelPolicy.shouldAttemptGpuBackend(runtimeMeta)
                    val cacheDir = File(context.cacheDir, "litertlm").apply { mkdirs() }.absolutePath

                    val initialized = withContext(Dispatchers.IO) {
                        withTimeoutOrNull(LOAD_TIMEOUT_MS) {
                            var eng: Engine? = null
                            var gpuInitialized = false
                            if (attemptGpu) {
                                try {
                                    val isQwen35Model = modelPath.contains("qwen3.5", ignoreCase = true) ||
                                        modelPath.contains("qwen3_5", ignoreCase = true)
                                    val preferredActivation = if (isQwen35Model) {
                                        com.google.ai.edge.litertlm.ActivationDataType.FLOAT32
                                    } else {
                                        null
                                    }
                                    // 1. Attempt GPU acceleration first for maximum mobile performance
                                    Log.d(
                                        TAG,
                                        "Attempting LiteRT-LM initialization with GPU backend " +
                                            "(maxTokens=$maxTokens, activation=${preferredActivation ?: "default"})..."
                                    )
                                    val gpuConfig = EngineConfig(
                                        modelPath = modelPath,
                                        backend = Backend.GPU(),
                                        maxNumTokens = maxTokens,
                                        cacheDir = cacheDir,
                                        activationDataType = preferredActivation
                                    )
                                    val gpuEng = Engine(gpuConfig)
                                    eng = gpuEng
                                    gpuEng.initialize()

                                    // Probe GPU execution with a multi-token test to verify OpenCL numerical stability
                                    val probeConv = gpuEng.createConversation()
                                    val probeText = StringBuilder()
                                    try {
                                        probeConv.sendMessageAsync("Hello", maxOutputToken = 8).collect { msg ->
                                            probeText.append(msg.toString())
                                        }
                                    } finally {
                                        try { probeConv.close() } catch (_: Exception) {}
                                    }
                                    val trimmedProbe = probeText.toString().trim()
                                    val isDegenerateProbe = trimmedProbe.isEmpty() ||
                                        (trimmedProbe.length >= 3 && trimmedProbe.all { it == trimmedProbe[0] && !it.isLetterOrDigit() })
                                    if (isDegenerateProbe) {
                                        throw IllegalStateException(
                                            "GPU probe produced degenerate output (${trimmedProbe.take(24)}); falling back to CPU"
                                        )
                                    }

                                    engine = gpuEng
                                    gpuInitialized = true
                                    Log.d(TAG, "GPU backend initialized and verified successfully (probeChars=${trimmedProbe.length})")
                                } catch (gpuError: Throwable) {
                                    try { eng?.close() } catch (_: Exception) {}
                                    eng = null
                                    Log.w(TAG, "GPU backend failed verification: ${gpuError.message}. Falling back to CPU backend...", gpuError)
                                }
                            } else {
                                Log.d(TAG, "ModelInfo indicates GPU backend unsupported for ${model.id}; using CPU backend directly")
                            }

                            if (gpuInitialized) {
                                true
                            } else {
                                try {
                                    val cpuConfig = EngineConfig(
                                        modelPath = modelPath,
                                        backend = Backend.CPU(),
                                        maxNumTokens = maxTokens,
                                        cacheDir = cacheDir
                                    )
                                    val cpuEng = Engine(cpuConfig)
                                    cpuEng.initialize()
                                    engine = cpuEng
                                    Log.d(TAG, "CPU backend initialized successfully")
                                    true
                                } catch (cpuError: Throwable) {
                                    Log.e(TAG, "LiteRT-LM CPU initialization also failed: ${cpuError.message}", cpuError)
                                    false
                                }
                            }
                        }
                    } ?: false

                    modelLoaded = initialized
                    loadedModelId = if (initialized) model.id else null
                    loadedModelMetadata = if (initialized) runtimeMeta else null
                    loadedModelInfo = if (initialized) model else null
                    if (initialized) {
                        loadedMaxContextTokens = maxTokens
                    }
                    Log.d(TAG, "LiteRT-LM model load result for ${model.id}: $initialized")
                    initialized
                }
            }

            val success = if (slotManager != null) {
                slotManager.acquireSlot(NativeModelSlot.GENERATIVE_LLM, NativeMemoryManager.OWNER_LLM)
                val ok = loadBlock()
                if (!ok) {
                    slotManager.releaseSlot(NativeModelSlot.GENERATIVE_LLM, NativeMemoryManager.OWNER_LLM)
                }
                ok
            } else {
                loadBlock()
            }
            success
        } catch (e: Throwable) {
            Log.e(TAG, "Error loading LiteRT-LM model", e)
            false
        } finally {
            isLoadingModel = false
        }
    }

    suspend fun isVisionSupportedForActiveModel(): Boolean {
        loadedModelMetadata?.let { return it.supportsVision }
        val active = loadedModelInfo ?: resolveActiveModel(modelPreferences, modelDownloadManager) ?: return false
        val path = modelDownloadManager.getModelPath(active)
        if (!File(path).exists()) return false
        return inspectModelMetadata(path)?.supportsVision == true
    }

    suspend fun generate(
        prompt: String,
        maxTokens: Int = 128,
        applyThermalBudget: Boolean = true,
        modelId: String? = null
    ): String? = generate(prompt, maxTokens, applyThermalBudget, modelId, null, null)

    suspend fun generate(
        prompt: String,
        maxTokens: Int,
        applyThermalBudget: Boolean,
        modelId: String?,
        temperature: Float?,
        topP: Float?
    ): String? {
        val effectiveMaxTokens = if (applyThermalBudget) {
            thermalBudgetManager?.getBudgetedMaxTokens(maxTokens) ?: maxTokens
        } else {
            maxTokens
        }

        if (effectiveMaxTokens <= 0) {
            Log.w(TAG, "Thermal budget is 0, skipping generation")
            return null
        }

        return withContext(Dispatchers.IO) {
            inferenceMutex.withLock {
                withTimeoutOrNull(GENERATE_TIMEOUT_MS) {
                    val sb = StringBuilder()
                    try {
                        prepareAndRunConversation(
                            prompt = prompt,
                            maxOutputToken = effectiveMaxTokens,
                            modelId = modelId,
                            temperature = temperature,
                            topP = topP,
                            throwOnLoadFailure = false,
                            onText = { text -> sb.append(text) }
                        )
                        sb.toString().ifBlank { null }
                    } catch (e: CancellationException) {
                        Log.d(TAG, "Generation cancelled")
                        null
                    } catch (e: Throwable) {
                        if (lastStopReasonCode == StopReason.USER) {
                            Log.d(TAG, "Generation stopped by user")
                        } else {
                            Log.e(TAG, "Generation error in LiteRT-LM", e)
                        }
                        null
                    }
                }
            }
        }
    }

    suspend fun generateWithImage(
        prompt: String,
        imageBytes: ByteArray,
        maxTokens: Int = 256,
        applyThermalBudget: Boolean = true,
        modelId: String? = null
    ): String? {
        if (imageBytes.isEmpty()) return null
        val effectiveMaxTokens = if (applyThermalBudget) {
            thermalBudgetManager?.getBudgetedMaxTokens(maxTokens) ?: maxTokens
        } else {
            maxTokens
        }
        if (effectiveMaxTokens <= 0) {
            Log.w(TAG, "Thermal budget is 0, skipping multimodal generation")
            return null
        }
        return withContext(Dispatchers.IO) {
            inferenceMutex.withLock {
                withTimeoutOrNull(GENERATE_TIMEOUT_MS) {
                    val sb = StringBuilder()
                    try {
                        prepareAndRunConversation(
                            prompt = prompt,
                            maxOutputToken = effectiveMaxTokens,
                            modelId = modelId,
                            temperature = null,
                            topP = null,
                            throwOnLoadFailure = false,
                            imageBytes = imageBytes,
                            onText = { text -> sb.append(text) }
                        )
                        sb.toString().ifBlank { null }
                    } catch (e: CancellationException) {
                        null
                    } catch (e: Throwable) {
                        Log.e(TAG, "Multimodal generation error in LiteRT-LM", e)
                        null
                    }
                }
            }
        }
    }

    fun generateFlow(
        prompt: String,
        maxTokens: Int = 2048,
        modelId: String? = null,
        temperature: Float? = null,
        topP: Float? = null
    ): Flow<String> = generateFlowInternal(prompt, maxTokens, modelId, temperature, topP, imageBytes = null)

    fun generateFlowWithImage(
        prompt: String,
        imageBytes: ByteArray,
        maxTokens: Int = 2048,
        modelId: String? = null,
        temperature: Float? = null,
        topP: Float? = null
    ): Flow<String> = generateFlowInternal(prompt, maxTokens, modelId, temperature, topP, imageBytes = imageBytes)

    private fun generateFlowInternal(
        prompt: String,
        maxTokens: Int = 2048,
        modelId: String? = null,
        temperature: Float? = null,
        topP: Float? = null,
        imageBytes: ByteArray? = null
    ): Flow<String> = callbackFlow<String> {
        lastStreamThermalCapped = false
        lastPromptTruncated = false
        lastStopReasonCode = StopReason.UNKNOWN

        val effectiveMaxTokens = thermalBudgetManager?.getBudgetedMaxTokens(maxTokens) ?: maxTokens
        if (effectiveMaxTokens < maxTokens) {
            lastStreamThermalCapped = true
        }

        val job = launch(Dispatchers.IO) {
            inferenceMutex.withLock {
                try {
                    prepareAndRunConversation(
                        prompt = prompt,
                        maxOutputToken = effectiveMaxTokens,
                        modelId = modelId,
                        temperature = temperature,
                        topP = topP,
                        throwOnLoadFailure = true,
                        imageBytes = imageBytes,
                        onText = { text -> trySend(text) }
                    )
                    lastStopReasonCode = StopReason.EOS
                } catch (e: ModelLoadException) {
                    close(e.cause ?: e)
                    return@withLock
                } catch (e: CancellationException) {
                    lastStopReasonCode = StopReason.USER
                    Log.d(TAG, "Streaming cancelled by caller")
                } catch (e: Throwable) {
                    if (lastStopReasonCode == StopReason.USER) {
                        Log.d(TAG, "Streaming stopped by user")
                    } else {
                        lastStopReasonCode = StopReason.EXCEPTION
                        Log.e(TAG, "Streaming error", e)
                    }
                } finally {
                    close()
                }
            }
        }

        activeJob = job

        awaitClose {
            cancelActiveConversation()
            job.cancel()
            if (activeJob === job) {
                activeJob = null
            }
        }
    }.flowOn(Dispatchers.IO)

    private class ModelLoadException(message: String) : IllegalStateException(message)

    /**
     * Ensures the requested model is loaded, constructs a configured [Conversation],
     * and executes [runConversation] while guaranteeing safe native cleanup.
     */
    private suspend fun prepareAndRunConversation(
        prompt: String,
        maxOutputToken: Int,
        modelId: String?,
        temperature: Float?,
        topP: Float?,
        throwOnLoadFailure: Boolean,
        imageBytes: ByteArray? = null,
        onText: (String) -> Unit
    ): Boolean {
        if (modelId != null && modelLoaded && loadedModelId != modelId) {
            if (!loadModelLocked(modelId)) {
                if (throwOnLoadFailure) throw ModelLoadException("Failed to switch model to $modelId")
                return false
            }
        }

        if (!modelLoaded) {
            if (!loadModelLocked(modelId)) {
                if (throwOnLoadFailure) throw ModelLoadException("Failed to load model for generation")
                return false
            }
        }

        val currentEngine = engine ?: run {
            if (throwOnLoadFailure) throw ModelLoadException("Engine is null")
            return false
        }

        val activeModel = loadedModelInfo ?: resolveActiveModel(modelPreferences, modelDownloadManager)
        val parsed = LiteRtPromptParser.parse(prompt, expectedFormat = activeModel?.promptFormat)
        val disableThinking = parsed.disableThinking || (activeModel?.isThinkingModel == true)
        val conversation = createConfiguredConversation(
            currentEngine = currentEngine,
            parsed = parsed,
            model = activeModel,
            temperature = temperature,
            topP = topP,
            disableThinking = disableThinking
        )

        val extraCtx: Map<String, Any> = if (disableThinking) {
            mapOf("enable_thinking" to false)
        } else {
            emptyMap()
        }
        val repPenalty = activeModel?.repetitionPenalty?.let {
            RepetitionPenaltyConfig(repetitionPenalty = it, windowSize = 64)
        }
        val thinkingCfg = if (disableThinking) ThinkingConfig(enableThinking = false) else null

        var enteredRun = false
        try {
            enteredRun = true
            val effectiveImageBytes = if (imageBytes != null && imageBytes.isNotEmpty() && loadedModelMetadata?.supportsVision == true) {
                imageBytes
            } else {
                null
            }
            runConversation(
                conversation = conversation,
                userMessage = parsed.userMessage,
                extraCtx = extraCtx,
                repPenalty = repPenalty,
                maxOutputToken = maxOutputToken,
                thinkingCfg = thinkingCfg,
                imageBytes = effectiveImageBytes,
                onText = onText
            )
            return true
        } finally {
            if (!enteredRun) {
                synchronized(conversationLock) {
                    try {
                        if (conversation.isAlive) conversation.close()
                    } catch (_: Exception) {}
                }
            }
        }
    }

    private fun cancelActiveConversation() {
        synchronized(conversationLock) {
            val conv = activeConversation
            if (conv != null && conv.isAlive) {
                try {
                    conv.cancelProcess()
                } catch (_: Throwable) {}
            }
        }
    }

    /**
     * Drives a [Conversation] using LiteRT-LM's callback API and guarantees
     * [Conversation.close] never runs while the native worker thread is still
     * executing [Conversation.sendMessageAsync]. Calling `close()` mid-flight
     * deletes the native `Session` (`[conv + 0x4d8] = nullptr`) and triggers a
     * SIGSEGV in `liblitertlm_jni.so`.
     */
    private suspend fun runConversation(
        conversation: Conversation,
        userMessage: String,
        extraCtx: Map<String, Any>,
        repPenalty: RepetitionPenaltyConfig?,
        maxOutputToken: Int,
        thinkingCfg: ThinkingConfig?,
        imageBytes: ByteArray? = null,
        onText: (String) -> Unit
    ) {
        val callbackDone = CompletableDeferred<Unit>()
        val streamError = AtomicReference<Throwable?>(null)
        val callback = object : MessageCallback {
            override fun onMessage(message: Message) {
                val text = message.contents.contents
                    .filterIsInstance<Content.Text>()
                    .joinToString("") { it.text }
                if (text.isNotEmpty()) {
                    onText(text)
                }
            }

            override fun onDone() {
                callbackDone.complete(Unit)
            }

            override fun onError(throwable: Throwable) {
                streamError.set(throwable)
                callbackDone.complete(Unit)
            }
        }

        synchronized(conversationLock) {
            activeConversation = conversation
        }
        try {
            if (imageBytes != null && imageBytes.isNotEmpty()) {
                val contents = Contents.of(Content.ImageBytes(imageBytes), Content.Text(userMessage))
                conversation.sendMessageAsync(
                    contents = contents,
                    callback = callback,
                    extraContext = extraCtx,
                    repetitionPenaltyConfig = repPenalty,
                    maxOutputToken = maxOutputToken,
                    thinkingConfig = thinkingCfg
                )
            } else {
                conversation.sendMessageAsync(
                    text = userMessage,
                    callback = callback,
                    extraContext = extraCtx,
                    repetitionPenaltyConfig = repPenalty,
                    maxOutputToken = maxOutputToken,
                    thinkingConfig = thinkingCfg
                )
            }
            callbackDone.await()
            streamError.get()?.let { throw it }
        } catch (e: CancellationException) {
            synchronized(conversationLock) {
                try {
                    if (conversation.isAlive) conversation.cancelProcess()
                } catch (_: Throwable) {}
            }
            throw e
        } finally {
            withContext(NonCancellable) {
                if (!callbackDone.isCompleted) {
                    synchronized(conversationLock) {
                        try {
                            if (conversation.isAlive) conversation.cancelProcess()
                        } catch (_: Throwable) {}
                    }
                    withTimeoutOrNull(5_000L) {
                        callbackDone.await()
                    }
                }
                synchronized(conversationLock) {
                    if (activeConversation === conversation) {
                        activeConversation = null
                    }
                    if (callbackDone.isCompleted) {
                        try {
                            if (conversation.isAlive) conversation.close()
                        } catch (_: Exception) {}
                    } else {
                        Log.w(TAG, "Timed out waiting for native callback after cancelProcess; skipping close to avoid native UAF")
                    }
                }
            }
        }
    }

    fun stopGeneration() {
        try {
            lastStopReasonCode = StopReason.USER
            cancelActiveConversation()
            activeJob?.cancel(CancellationException("Stopped by user"))
            activeJob = null
            Log.d(TAG, "stopGeneration invoked: conversation cancellation requested")
        } catch (e: Exception) {
            Log.w(TAG, "Error stopping generation", e)
        }
    }

    suspend fun unloadModel() {
        stopGeneration()
        inferenceMutex.withLock {
            unloadModelLocked()
        }
    }

    private suspend fun unloadModelLocked() {
        try {
            modelMutex.withLock {
                stopGeneration()
                try {
                    engine?.close()
                    engine = null
                    modelLoaded = false
                    loadedModelId = null
                    loadedModelMetadata = null
                    loadedModelInfo = null
                    Log.d(TAG, "LiteRT-LM engine closed and freed")
                } catch (e: Exception) {
                    Log.e(TAG, "Error closing LiteRT-LM engine", e)
                }
            }
        } finally {
            try {
                nativeMemoryManager?.get()?.releaseSlot(
                    NativeModelSlot.GENERATIVE_LLM,
                    NativeMemoryManager.OWNER_LLM
                )
            } catch (e: Exception) {
                Log.w(TAG, "Error releasing native slot", e)
            }
        }
    }

    private fun createConfiguredConversation(
        currentEngine: Engine,
        parsed: ParsedLiteRtPrompt,
        model: ModelInfo?,
        temperature: Float?,
        topP: Float?,
        disableThinking: Boolean
    ): Conversation {
        val sysInstruction = parsed.systemInstruction?.takeIf { it.isNotBlank() }?.let { Contents.of(it) }
        val initialMessages = parsed.history.map { (role, text) ->
            if (role == "user") Message.user(text) else Message.model(text)
        }
        val resolvedTemp = temperature ?: model?.recommendedTemperature
        val resolvedTopP = topP ?: model?.recommendedTopP
        val resolvedTopK = model?.recommendedTopK
        val sampler = if (resolvedTemp != null || resolvedTopP != null || resolvedTopK != null) {
            SamplerConfig(
                topK = resolvedTopK ?: 40,
                topP = (resolvedTopP ?: 0.95f).toDouble(),
                temperature = (resolvedTemp ?: 0.7f).toDouble(),
                seed = 0
            )
        } else {
            null
        }
        val thinkingCfg = if (disableThinking) ThinkingConfig(enableThinking = false) else null
        val extraCtx: Map<String, Any> = if (disableThinking) {
            mapOf("enable_thinking" to false)
        } else {
            emptyMap()
        }

        return currentEngine.createConversation(
            ConversationConfig(
                systemInstruction = sysInstruction,
                initialMessages = initialMessages,
                samplerConfig = sampler,
                extraContext = extraCtx,
                thinkingConfig = thinkingCfg
            )
        )
    }

    override fun onTrimMemory(level: Int) {
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
            level >= ComponentCallbacks2.TRIM_MEMORY_MODERATE) {
            Log.w(TAG, "System memory pressure level $level. Evicting model to prevent LMK kill.")
            CoroutineScope(Dispatchers.IO).launch {
                unloadModel()
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {}

    override fun onLowMemory() {
        Log.w(TAG, "onLowMemory triggered. Forcibly releasing model resources.")
        CoroutineScope(Dispatchers.IO).launch {
            unloadModel()
        }
    }
}
