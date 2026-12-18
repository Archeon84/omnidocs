package com.omnidocs.app.ui.screens.editor

import androidx.lifecycle.ViewModel
import com.omnidocs.app.ai.AiService
import com.omnidocs.app.ai.AutoTagger
import com.omnidocs.app.ai.EvidenceExtractor
import com.omnidocs.app.ai.NoteIntelligenceService
import com.omnidocs.app.data.local.ClaimDao
import com.omnidocs.app.data.local.ContentBlockDao
import com.omnidocs.app.data.local.NoteVersionDao
import com.omnidocs.app.data.local.RecordingDao
import com.omnidocs.app.data.repository.NotesRepository
import com.omnidocs.app.voice.AudioPlaybackController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito.anyList
import org.mockito.Mockito.anyString
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`

@OptIn(ExperimentalCoroutinesApi::class)
class EditorViewModelLifecycleTest {

    private val testDispatcher = StandardTestDispatcher()

    private lateinit var repository: NotesRepository
    private lateinit var aiService: AiService
    private lateinit var autoTagger: AutoTagger
    private lateinit var noteIntelligenceService: NoteIntelligenceService
    private lateinit var evidenceExtractor: EvidenceExtractor
    private lateinit var recordingDao: RecordingDao
    private lateinit var audioPlaybackController: AudioPlaybackController
    private lateinit var contentBlockDao: ContentBlockDao
    private lateinit var claimDao: ClaimDao
    private lateinit var noteVersionDao: NoteVersionDao
    private lateinit var viewModel: EditorViewModel

    @Before
    fun setup() {
        Dispatchers.setMain(testDispatcher)
        repository = mock(NotesRepository::class.java)
        aiService = mock(AiService::class.java)
        `when`(aiService.getAiStatus()).thenReturn("No AI model")
        autoTagger = mock(AutoTagger::class.java)
        noteIntelligenceService = mock(NoteIntelligenceService::class.java)
        evidenceExtractor = mock(EvidenceExtractor::class.java)
        recordingDao = mock(RecordingDao::class.java)
        audioPlaybackController = mock(AudioPlaybackController::class.java)
        `when`(audioPlaybackController.currentPlayingKey).thenReturn(MutableStateFlow(null))
        `when`(audioPlaybackController.playbackPositionMs).thenReturn(MutableStateFlow(0L))
        `when`(audioPlaybackController.playbackDurationMs).thenReturn(MutableStateFlow(0L))
        `when`(audioPlaybackController.isPaused).thenReturn(MutableStateFlow(false))
        contentBlockDao = mock(ContentBlockDao::class.java)
        claimDao = mock(ClaimDao::class.java)
        noteVersionDao = mock(NoteVersionDao::class.java)

        viewModel = EditorViewModel(
            repository = repository,
            aiService = aiService,
            autoTagger = autoTagger,
            noteIntelligenceService = noteIntelligenceService,
            evidenceExtractor = evidenceExtractor,
            recordingDao = recordingDao,
            audioPlaybackController = audioPlaybackController,
            contentBlockDao = contentBlockDao,
            claimDao = claimDao,
            noteVersionDao = noteVersionDao
        )
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun invokeOnCleared(vm: EditorViewModel) {
        val method = ViewModel::class.java.getDeclaredMethod("onCleared")
        method.isAccessible = true
        method.invoke(vm)
    }

    @Test
    fun `onCleared does not stop global LLM when no intelligence or preview job is active`() = runTest {
        runCurrent()
        invokeOnCleared(viewModel)

        verify(noteIntelligenceService, never()).stopIntelligence()
        verify(aiService, never()).stopCurrentGeneration()
        verify(audioPlaybackController).stop()
    }

    @Test
    fun `stopIntelligence and dismissAiPreview do not stop global LLM when idle`() = runTest {
        runCurrent()
        viewModel.stopIntelligence()
        viewModel.dismissAiPreview()

        verify(noteIntelligenceService, never()).stopIntelligence()
        verify(aiService, never()).stopCurrentGeneration()
    }

    @Test
    fun `onCleared stops intelligence when askAboutNote stream is actively running`() = runTest {
        `when`(
            noteIntelligenceService.askAboutNoteStream(
                noteContent = anyString(),
                question = anyString(),
                language = anyString(),
                conversationHistory = anyList()
            )
        ).thenReturn(
            flow {
                kotlinx.coroutines.awaitCancellation()
            }
        )

        viewModel.updateContent("Sample note content", fromWebView = false)
        viewModel.askAboutNote("What does this say?")
        runCurrent()

        invokeOnCleared(viewModel)

        verify(noteIntelligenceService).stopIntelligence()
    }
}
