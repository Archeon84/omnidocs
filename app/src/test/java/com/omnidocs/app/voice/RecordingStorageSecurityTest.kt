package com.omnidocs.app.voice

import android.content.Context
import com.omnidocs.app.data.backup.LocalBackupService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import java.io.File

class RecordingStorageSecurityTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var appRoot: File
    private lateinit var filesDir: File
    private lateinit var storage: RecordingStorage

    @Before
    fun setUp() {
        appRoot = tempFolder.newFolder("app_private")
        filesDir = File(appRoot, "files").apply { mkdirs() }
        val mockContext = mock(Context::class.java)
        `when`(mockContext.filesDir).thenReturn(filesDir)
        storage = RecordingStorage(mockContext)
    }

    @Test
    fun `path traversal storageKeys cannot read hash or delete files outside recordingsDir`() {
        val sharedPrefsDir = File(appRoot, "shared_prefs").apply { mkdirs() }
        val sensitiveFile = File(sharedPrefsDir, "crypto_prefs.xml").apply {
            writeText("SECRET_KEY_MATERIAL")
        }
        val siblingInFiles = File(filesDir, "adjacent.db").apply {
            writeText("DB_CONTENT")
        }

        val traversalKeys = listOf(
            "../../shared_prefs/crypto_prefs.xml",
            "../adjacent.db",
            "..\\adjacent.db",
            "subdir/nested.pcm",
            "subdir\\nested.pcm",
            ".",
            "..",
            "",
            "   "
        )

        for (key in traversalKeys) {
            assertNull("getRecordingFile should reject '$key'", storage.getRecordingFile(key))
            assertNull("computeHash should reject '$key'", storage.computeHash(key))
            assertFalse("deleteRecording should reject '$key'", storage.deleteRecording(key))
        }

        assertTrue("Target file outside recordings must survive deleteRecording", sensitiveFile.exists())
        assertTrue("Sibling file in filesDir must survive deleteRecording", siblingInFiles.exists())
    }

    @Test
    fun `valid storageKeys including soft-deleted trash suffix resolve and delete safely`() {
        val payload = byteArrayOf(1, 2, 3, 4, 5)
        val savedKey = storage.saveAudioWithKey(payload, "rec-123.pcm")
        assertEquals("rec-123.pcm", savedKey)

        assertNotNull(storage.getRecordingFile("rec-123.pcm"))
        assertNotNull(storage.computeHash("rec-123.pcm"))

        val trashKey = "rec-456.pcm.trash"
        storage.saveAudioWithKey(payload, trashKey)
        assertNotNull(storage.getRecordingFile(trashKey))
        assertTrue(storage.deleteRecording(trashKey))
        assertNull(storage.getRecordingFile(trashKey))
    }

    @Test
    fun `LocalBackupService validates storageKey and rejects dot or traversal names`() {
        assertTrue(LocalBackupService.isValidStorageKey("abc-123.pcm"))
        assertTrue(LocalBackupService.isValidStorageKey("abc-123.pcm.trash"))

        val badKeys = listOf(
            "",
            ".",
            "..",
            "../shared_prefs/prefs.xml",
            "..\\shared_prefs\\prefs.xml",
            "nested/abc.pcm",
            "nested\\abc.pcm",
            "a..b.pcm"
        )
        for (bad in badKeys) {
            assertFalse("Expected unsafe storageKey to be rejected: '$bad'", LocalBackupService.isValidStorageKey(bad))
        }

        assertEquals("", LocalBackupService.safeFileName("."))
        assertEquals("", LocalBackupService.safeFileName(".."))
        assertEquals("note.pcm", LocalBackupService.safeFileName("audio/note.pcm"))
    }

    @Test
    fun `AudioPlaybackController purges cached wav playback files per-key and globally`() {
        val cacheDir = tempFolder.newFolder("wav_cache")
        val mockContext = mock(Context::class.java)
        `when`(mockContext.cacheDir).thenReturn(cacheDir)

        val wavForKey = AudioPlaybackController.wavCacheFileForKey(mockContext, "secret-rec.pcm").apply {
            parentFile?.mkdirs()
            writeBytes(byteArrayOf(1, 2, 3))
        }
        val legacyWav = File(cacheDir, "legacy.wav").apply { writeBytes(byteArrayOf(4, 5)) }
        val otherFile = File(cacheDir, "keep.txt").apply { writeText("ok") }

        AudioPlaybackController.purgeCachedAudioForKey(mockContext, "secret-rec.pcm")
        assertFalse(wavForKey.exists())
        assertTrue(legacyWav.exists())
        assertTrue(otherFile.exists())

        val anotherWav = AudioPlaybackController.wavCacheFileForKey(mockContext, "second.pcm").apply {
            parentFile?.mkdirs()
            writeBytes(byteArrayOf(6, 7))
        }
        AudioPlaybackController.purgeCachedAudio(mockContext)
        assertFalse(anotherWav.exists())
        assertFalse(legacyWav.exists())
        assertTrue(otherFile.exists())
    }
}
