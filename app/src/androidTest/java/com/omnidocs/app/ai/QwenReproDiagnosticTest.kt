package com.omnidocs.app.ai

import android.content.Context
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.ai.edge.litertlm.ActivationDataType
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.Modality
import com.google.ai.edge.litertlm.RepetitionPenaltyConfig
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.ThinkingConfig
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class QwenReproDiagnosticTest {

    companion object {
        private const val TAG = "QwenReproDiag"
    }

    private fun testEngine(
        label: String,
        modelPath: String,
        cacheDir: String,
        backend: Backend,
        activationDataType: ActivationDataType?,
        useConfiguredConv: Boolean
    ): String {
        val t0 = System.currentTimeMillis()
        val eng = Engine(
            EngineConfig(
                modelPath = modelPath,
                backend = backend,
                maxNumTokens = 4096,
                cacheDir = cacheDir,
                activationDataType = activationDataType
            )
        )
        return try {
            eng.initialize()
            val sysPrompt = "Answer using ONLY the provided Note Sources. Always cite using [N]."
            val userMsg = """
                |Note Sources:
                |[1] Title: NoteFlow Welcome
                |Content: Welcome to NoteFlow. You can talk with your notes using semantic search and AI Q&A.
                |
                |Question: talk with your notes
            """.trimMargin()

            val conv = if (useConfiguredConv) {
                eng.createConversation(
                    ConversationConfig(
                        systemInstruction = Contents.of(sysPrompt),
                        samplerConfig = SamplerConfig(topK = 20, topP = 0.85, temperature = 0.2, seed = 0),
                        extraContext = mapOf("enable_thinking" to false),
                        thinkingConfig = ThinkingConfig(enableThinking = false)
                    )
                )
            } else {
                eng.createConversation()
            }
            try {
                // First check short 1-token probe vs 20-token short prompt
                val sb = StringBuilder()
                runBlocking {
                    val flow = if (useConfiguredConv) {
                        conv.sendMessageAsync(
                            userMsg,
                            extraContext = mapOf("enable_thinking" to false),
                            repetitionPenaltyConfig = RepetitionPenaltyConfig(repetitionPenalty = 1.08f, windowSize = 64),
                            maxOutputToken = 48,
                            thinkingConfig = ThinkingConfig(enableThinking = false)
                        )
                    } else {
                        conv.sendMessageAsync(userMsg, maxOutputToken = 48)
                    }
                    flow.collect { msg ->
                        sb.append(msg.toString())
                    }
                }
                val dt = System.currentTimeMillis() - t0
                val result = sb.toString().replace("\n", "\\n")
                Log.i(TAG, "RESULT [$label] (${dt}ms): $result")
                result
            } finally {
                conv.close()
            }
        } catch (t: Throwable) {
            Log.e(TAG, "ERROR [$label]: ${t.message}", t)
            "ERROR: ${t.javaClass.simpleName}: ${t.message}"
        } finally {
            try { eng.close() } catch (_: Exception) {}
        }
    }

    @Test
    fun diagnoseBackendAndConfig() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val modelFile = File(ctx.filesDir, "models/noteflow-qwen3.5-0.8b-rag-v4.litertlm")
        assertTrue("Model not found at ${modelFile.absolutePath}", modelFile.exists())
        val cacheDir = File(ctx.cacheDir, "litertlm_diag").apply { mkdirs() }.absolutePath

        val info = com.google.ai.edge.litertlm.ModelInfo.from(modelFile.absolutePath)
        Log.i(
            TAG,
            "ModelInfo: type=${info.modelType} maxCtx=${info.maxContextTokens()} dyn=${info.isDynamicContext()} " +
                "textBackends=${info.supportedBackends(Modality.TEXT)} minVer=${info.minRuntimeVersion()}"
        )
        info.close()

        val rGpuConfigured = testEngine("GPU_CONFIGURED", modelFile.absolutePath, cacheDir, Backend.GPU(), null, true)
        val rGpuBare = testEngine("GPU_BARE", modelFile.absolutePath, cacheDir, Backend.GPU(), null, false)
        val rGpuFp32 = testEngine("GPU_FP32_CONFIGURED", modelFile.absolutePath, cacheDir, Backend.GPU(), ActivationDataType.FLOAT32, true)
        val rCpuConfigured = testEngine("CPU_CONFIGURED", modelFile.absolutePath, cacheDir, Backend.CPU(), null, true)

        Log.i(TAG, "SUMMARY GPU_CONFIGURED => $rGpuConfigured")
        Log.i(TAG, "SUMMARY GPU_BARE => $rGpuBare")
        Log.i(TAG, "SUMMARY GPU_FP32 => $rGpuFp32")
        Log.i(TAG, "SUMMARY CPU_CONFIGURED => $rCpuConfigured")
    }
}
