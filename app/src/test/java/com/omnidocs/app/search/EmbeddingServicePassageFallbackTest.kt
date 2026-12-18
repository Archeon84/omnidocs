package com.omnidocs.app.search

import com.omnidocs.app.ai.EmbeddingEngine
import com.omnidocs.app.ai.LlamaCppService
import com.omnidocs.app.ai.ModelDownloadManager
import com.omnidocs.app.ai.ModelInfo
import com.omnidocs.app.ai.ModelPreferences
import com.omnidocs.app.ai.NativeMemoryManager
import com.omnidocs.app.ai.NativeModelSlot
import com.omnidocs.app.ai.NoteBlockAdapter
import com.omnidocs.app.data.local.EmbeddingDao
import com.omnidocs.app.data.local.entity.EmbeddingEntity
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import java.io.File

class EmbeddingServicePassageFallbackTest {

    @Test
    fun embedAndStoreNotePassages_tagsFallbackVectorWithActualModelAndReleasesSlot() = runBlocking {
        val embeddingDao = mock(EmbeddingDao::class.java)
        val embeddingEngine = EmbeddingEngine()
        val modelDownloadManager = mock(ModelDownloadManager::class.java)
        val modelPreferences = mock(ModelPreferences::class.java)
        val llamaCppService = mock(LlamaCppService::class.java)
        val nativeMemoryManager = NativeMemoryManager(llamaCppService, embeddingEngine)

        val model = ModelInfo(
            id = "embeddinggemma_2_270m",
            name = "EmbeddingGemma 2",
            description = "Test",
            size = "157MB",
            downloadUrl = "https://huggingface.co/test",
            fileName = "missing.litertlm",
            isDownloaded = true
        )
        `when`(modelDownloadManager.getDownloadedEmbeddingModels()).thenReturn(listOf(model))
        `when`(modelPreferences.selectedEmbeddingModelId).thenReturn(flowOf(model.id))
        `when`(modelDownloadManager.getModelPath(model)).thenReturn(
            File(System.getProperty("java.io.tmpdir"), "nonexistent_embed_model.litertlm").absolutePath
        )
        `when`(embeddingDao.getEmbeddingsBySource("note", "note_1")).thenReturn(emptyList())

        val inserted = mutableListOf<EmbeddingEntity>()
        doAnswer { invocation ->
            @Suppress("UNCHECKED_CAST")
            inserted.addAll(invocation.getArgument<List<EmbeddingEntity>>(0))
            Unit
        }.`when`(embeddingDao).insertEmbeddings(org.mockito.ArgumentMatchers.anyList())

        val service = EmbeddingService(
            embeddingDao = embeddingDao,
            embeddingEngine = embeddingEngine,
            modelDownloadManager = modelDownloadManager,
            modelPreferences = modelPreferences,
            noteBlockAdapter = NoteBlockAdapter(),
            nativeMemoryManager = nativeMemoryManager
        )

        // Caller assumed a real model name, while engine failed to load and fell back to n-gram
        service.embedAndStoreNotePassages(
            noteId = "note_1",
            title = "Test Title",
            content = "First paragraph of sufficient length for chunking and embedding fallback verification.",
            modelName = "embeddinggemma_2_270m_768"
        )

        assertTrue(inserted.isNotEmpty())
        assertEquals(NGRAM_MODEL_NAME, inserted.first().modelName)
        assertTrue(inserted.first().id.endsWith(":$NGRAM_MODEL_NAME"))
        assertFalse(
            "Native EMBEDDINGS slot refcount must not leak on load failure",
            nativeMemoryManager.isSlotHeld(NativeModelSlot.EMBEDDINGS)
        )
    }
}
