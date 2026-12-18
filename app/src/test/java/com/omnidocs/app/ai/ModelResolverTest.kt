package com.omnidocs.app.ai

import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.mockito.Mockito.*

class ModelResolverTest {

    private val qwenModel = ModelInfo(
        id = "noteflow_qwen3_5_0_8b",
        name = "NoteFlow Qwen 3.5 0.8B",
        description = "Light",
        size = "754MB",
        downloadUrl = "http://example.com/noteflow",
        fileName = "noteflow-qwen3.5-0.8b-rag-v4.litertlm",
        minRamGb = 3,
        isDownloaded = true
    )

    private val gemmaModel = ModelInfo(
        id = "gemma_4_e2b",
        name = "Gemma 4 E2B",
        description = "Heavy",
        size = "1.1GB",
        downloadUrl = "http://example.com/gemma",
        fileName = "gemma.litertlm",
        minRamGb = 6,
        isDownloaded = true
    )

    @Test
    fun resolveActiveModel_prefersSelectedWhenDownloaded() = runBlocking {
        val modelPrefs = mock(ModelPreferences::class.java)
        val downloadMgr = mock(ModelDownloadManager::class.java)

        `when`(modelPrefs.selectedModelId).thenReturn(flowOf("noteflow_qwen3_5_0_8b"))
        `when`(modelPrefs.getDefaultModelId()).thenReturn("gemma_4_e2b")
        `when`(downloadMgr.getDownloadedModels()).thenReturn(listOf(qwenModel, gemmaModel))

        val resolved = resolveActiveModel(modelPrefs, downloadMgr)
        assertNotNull(resolved)
        assertEquals("noteflow_qwen3_5_0_8b", resolved?.id)
    }

    @Test
    fun resolveActiveModel_fallsBackToDefaultWhenSelectedNotDownloaded() = runBlocking {
        val modelPrefs = mock(ModelPreferences::class.java)
        val downloadMgr = mock(ModelDownloadManager::class.java)

        `when`(modelPrefs.selectedModelId).thenReturn(flowOf("missing_model"))
        `when`(modelPrefs.getDefaultModelId()).thenReturn("noteflow_qwen3_5_0_8b")
        `when`(downloadMgr.getDownloadedModels()).thenReturn(listOf(qwenModel))

        val resolved = resolveActiveModel(modelPrefs, downloadMgr)
        assertNotNull(resolved)
        assertEquals("noteflow_qwen3_5_0_8b", resolved?.id)
    }

    @Test
    fun resolveActiveModel_fallsBackToAnyDownloadedWhenDefaultNotDownloaded() = runBlocking {
        val modelPrefs = mock(ModelPreferences::class.java)
        val downloadMgr = mock(ModelDownloadManager::class.java)

        `when`(modelPrefs.selectedModelId).thenReturn(flowOf("missing_model"))
        `when`(modelPrefs.getDefaultModelId()).thenReturn("gemma_4_e2b")
        // Only NoteFlow Qwen 3.5 is downloaded
        `when`(downloadMgr.getDownloadedModels()).thenReturn(listOf(qwenModel))

        val resolved = resolveActiveModel(modelPrefs, downloadMgr)
        assertNotNull(resolved)
        assertEquals("noteflow_qwen3_5_0_8b", resolved?.id)
    }

    @Test
    fun resolveActiveModel_returnsNullWhenNothingDownloaded() = runBlocking {
        val modelPrefs = mock(ModelPreferences::class.java)
        val downloadMgr = mock(ModelDownloadManager::class.java)

        `when`(modelPrefs.selectedModelId).thenReturn(flowOf("noteflow_qwen3_5_0_8b"))
        `when`(modelPrefs.getDefaultModelId()).thenReturn("noteflow_qwen3_5_0_8b")
        `when`(downloadMgr.getDownloadedModels()).thenReturn(emptyList())

        val resolved = resolveActiveModel(modelPrefs, downloadMgr)
        assertNull(resolved)
    }
}
