package com.omnidocs.app.ui.screens.localchat

import android.content.Context
import com.omnidocs.app.docimport.DocumentConverterFactory
import com.omnidocs.app.ocr.OcrEngineFactory
import com.omnidocs.app.stt.SttEngineFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito.mock
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ChatAttachmentProcessorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var docConverterFactory: DocumentConverterFactory
    private lateinit var ocrEngineFactory: OcrEngineFactory
    private lateinit var sttEngineFactory: SttEngineFactory
    private lateinit var processor: ChatAttachmentProcessor

    @Before
    fun setup() {
        context = mock(Context::class.java)
        docConverterFactory = mock(DocumentConverterFactory::class.java)
        ocrEngineFactory = mock(OcrEngineFactory::class.java)
        sttEngineFactory = mock(SttEngineFactory::class.java)
        processor = ChatAttachmentProcessor(
            context = context,
            documentConverterFactory = docConverterFactory,
            ocrEngineFactory = ocrEngineFactory,
            sttEngineFactory = sttEngineFactory
        )
    }

    @Test
    fun `determineAttachmentType identifies image files by MIME and extension`() {
        assertEquals("image", processor.determineAttachmentType("image/jpeg", "photo.jpg"))
        assertEquals("image", processor.determineAttachmentType("image/png", "screenshot.png"))
        assertEquals("image", processor.determineAttachmentType("application/octet-stream", "diagram.webp"))
        assertEquals("image", processor.determineAttachmentType("image/heic", "camera.heic"))
    }

    @Test
    fun `determineAttachmentType identifies audio files by MIME and extension`() {
        assertEquals("audio", processor.determineAttachmentType("audio/wav", "voice.wav"))
        assertEquals("audio", processor.determineAttachmentType("audio/mpeg", "interview.mp3"))
        assertEquals("audio", processor.determineAttachmentType("audio/mp4", "meeting.m4a"))
        assertEquals("audio", processor.determineAttachmentType("application/octet-stream", "sound.ogg"))
        assertEquals("audio", processor.determineAttachmentType("audio/flac", "lecture.flac"))
    }

    @Test
    fun `determineAttachmentType identifies document files by default and extension`() {
        assertEquals("document", processor.determineAttachmentType("application/pdf", "contract.pdf"))
        assertEquals("document", processor.determineAttachmentType("application/vnd.openxmlformats-officedocument.wordprocessingml.document", "spec.docx"))
        assertEquals("document", processor.determineAttachmentType("text/plain", "notes.txt"))
        assertEquals("document", processor.determineAttachmentType("text/markdown", "README.md"))
        assertEquals("document", processor.determineAttachmentType("text/csv", "data.csv"))
    }

    @Test
    fun `tryParseWavFile rejects zero or invalid sampleRate and channels without OOM`() {
        val badRateFile = tempFolder.newFile("zero_rate.wav").apply {
            writeBytes(buildWavHeader(sampleRate = 0, channels = 1, pcmBytes = ByteArray(64)))
        }
        val badChannelsFile = tempFolder.newFile("zero_channels.wav").apply {
            writeBytes(buildWavHeader(sampleRate = 16000, channels = 0, pcmBytes = ByteArray(64)))
        }
        val negativeRateFile = tempFolder.newFile("neg_rate.wav").apply {
            writeBytes(buildWavHeader(sampleRate = -16000, channels = 1, pcmBytes = ByteArray(64)))
        }

        assertNull(processor.tryParseWavFile(badRateFile))
        assertNull(processor.tryParseWavFile(badChannelsFile))
        assertNull(processor.tryParseWavFile(negativeRateFile))
        assertEquals(0, processor.resampleAndDownmixTo16kMono(ByteArray(32), srcSampleRate = 0, channels = 1).size)
        assertEquals(0, processor.resampleAndDownmixTo16kMono(ByteArray(32), srcSampleRate = 16000, channels = 0).size)
    }

    @Test
    fun `tryParseWavFile parses valid 16kHz mono 16-bit PCM WAV cleanly`() {
        val pcm = ByteArray(320) { 1 }
        val validFile = tempFolder.newFile("valid.wav").apply {
            writeBytes(buildWavHeader(sampleRate = 16000, channels = 1, pcmBytes = pcm))
        }
        val parsed = processor.tryParseWavFile(validFile)
        assertNotNull(parsed)
        assertEquals(320, parsed!!.size)
    }

    private fun buildWavHeader(sampleRate: Int, channels: Int, pcmBytes: ByteArray): ByteArray {
        val header = ByteBuffer.allocate(44 + pcmBytes.size).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(Charsets.US_ASCII))
        header.putInt(36 + pcmBytes.size)
        header.put("WAVE".toByteArray(Charsets.US_ASCII))
        header.put("fmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16)
        header.putShort(1)
        header.putShort(channels.toShort())
        header.putInt(sampleRate)
        header.putInt(sampleRate * channels * 2)
        header.putShort((channels * 2).toShort())
        header.putShort(16)
        header.put("data".toByteArray(Charsets.US_ASCII))
        header.putInt(pcmBytes.size)
        header.put(pcmBytes)
        return header.array()
    }
}
