package com.omnidocs.app.ui.screens.privacy

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.omnidocs.app.data.local.*
import com.omnidocs.app.data.remote.DriveService
import com.omnidocs.app.search.ann.AnnIndexManager
import com.omnidocs.app.security.BiometricAuthManager
import com.omnidocs.app.security.SecurityPreferences
import com.omnidocs.app.voice.AudioPlaybackController
import com.omnidocs.app.voice.RecordingStorage
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Inject

data class PrivacyStats(
    val totalNotes: Int = 0,
    val totalSourceDocs: Int = 0,
    val totalContentBlocks: Int = 0,
    val totalEmbeddings: Int = 0,
    val totalRecordings: Int = 0,
    val audioStorageBytes: Long = 0L,
    val totalAiJobs: Int = 0,
    val localExecutionPercentage: Float = 100f,
    val isKeyStoreHardwareSecured: Boolean = true
)

@HiltViewModel
class PrivacyDashboardViewModel @Inject constructor(
    private val noteDao: NoteDao,
    private val sourceDocumentDao: SourceDocumentDao,
    private val contentBlockDao: ContentBlockDao,
    private val embeddingDao: EmbeddingDao,
    private val recordingDao: RecordingDao,
    private val agentJobDao: AgentJobDao,
    private val recordingStorage: RecordingStorage,
    private val notesDatabase: NotesDatabase,
    private val workspaceExportService: com.omnidocs.app.export.WorkspaceExportService? = null,
    val securityPreferences: SecurityPreferences? = null,
    private val biometricAuthManager: BiometricAuthManager? = null,
    private val annIndexManager: AnnIndexManager? = null,
    private val driveService: DriveService? = null,
    @ApplicationContext private val appContext: Context? = null,
    private val ragAnswerCache: com.omnidocs.app.agent.RagAnswerCache? = null,
    private val embeddingService: com.omnidocs.app.search.EmbeddingService? = null
) : ViewModel() {

    fun canAuthenticate(): Boolean = biometricAuthManager?.canAuthenticate() == true

    private val _stats = MutableStateFlow(PrivacyStats())
    val stats: StateFlow<PrivacyStats> = _stats.asStateFlow()

    private val _isWiping = MutableStateFlow(false)
    val isWiping: StateFlow<Boolean> = _isWiping.asStateFlow()

    init {
        loadPrivacyStats()
    }

    fun loadPrivacyStats() {
        viewModelScope.launch {
            val notes = noteDao.getAllNotesSync().size
            val sourceDocs = try { sourceDocumentDao.countSourceDocuments() } catch (_: Exception) { 0 }
            val contentBlocks = try { contentBlockDao.countContentBlocks() } catch (_: Exception) { 0 }
            val embeddings = embeddingDao.countEmbeddingsByType("note") + embeddingDao.countEmbeddingsByType("content_block")
            val audioBytes = recordingStorage.getStorageUsed()
            val activeJobsCount = agentJobDao.countActiveJobs()

            _stats.value = PrivacyStats(
                totalNotes = notes,
                totalSourceDocs = sourceDocs,
                totalContentBlocks = contentBlocks,
                totalEmbeddings = embeddings,
                totalRecordings = recordingStorage.listRecordings().size,
                audioStorageBytes = audioBytes,
                totalAiJobs = activeJobsCount,
                localExecutionPercentage = 100f,
                isKeyStoreHardwareSecured = true
            )
        }
    }

    fun securePurgeRecordings() {
        viewModelScope.launch {
            _isWiping.value = true
            try {
                val files = recordingStorage.listRecordings()
                files.forEach { recordingStorage.deleteRecording(it.name) }
                appContext?.let { AudioPlaybackController.purgeCachedAudio(it) }
                loadPrivacyStats()
            } finally {
                _isWiping.value = false
            }
        }
    }

    fun exportAllData(context: android.content.Context) {
        viewModelScope.launch {
            workspaceExportService?.exportAndShareWorkspace(context)
        }
    }

    fun deleteAllNotesAndData() {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            _isWiping.value = true
            try {
                notesDatabase.clearAllTables()
                annIndexManager?.clear()
                ragAnswerCache?.invalidateAll()
                embeddingService?.clearCaches()
                val files = recordingStorage.listRecordings()
                files.forEach { recordingStorage.deleteRecording(it.name) }
                appContext?.let { ctx ->
                    listOf(
                        File(ctx.filesDir, "attachments"),
                        File(ctx.filesDir, "chat_attachments"),
                        File(ctx.filesDir, "ann_indices"),
                        File(ctx.cacheDir, "exports"),
                        File(ctx.cacheDir, "shared_notes"),
                        ctx.getExternalFilesDir(null)?.let { File(it, "exports") }
                    ).filterNotNull().forEach { dir ->
                        if (dir.exists()) dir.deleteRecursively()
                    }
                    AudioPlaybackController.purgeCachedAudio(ctx)
                    ctx.getSharedPreferences("local_backup_prefs", Context.MODE_PRIVATE)
                        .edit().clear().apply()
                }
                driveService?.signOut()
                loadPrivacyStats()
            } finally {
                _isWiping.value = false
            }
        }
    }
}
