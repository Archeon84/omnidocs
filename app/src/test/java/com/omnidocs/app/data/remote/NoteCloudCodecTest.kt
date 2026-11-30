package com.omnidocs.app.data.remote

import com.omnidocs.app.data.local.entity.NoteEntity
import org.junit.Assert.*
import org.junit.Test

class NoteCloudCodecTest {

    private fun note(
        id: String = "note_1",
        title: String = "Title",
        content: String = "Content",
        isDeleted: Boolean = false,
        deletedAt: Long? = null,
        updatedAt: Long = 2000L,
        tags: String = "[\"tag1\"]",
        relatedNotes: String = "[]"
    ): NoteEntity {
        return NoteEntity(
            id = id,
            title = title,
            content = content,
            plainText = content,
            isPinned = false,
            language = "en",
            createdAt = 1000L,
            updatedAt = updatedAt,
            imageUrl = null,
            isDeleted = isDeleted,
            deletedAt = deletedAt,
            tags = tags,
            relatedNotes = relatedNotes
        )
    }

    @Test
    fun encodeDecode_roundTrip_preservesAllFields() {
        val notes = listOf(
            note(id = "n1", title = "T1", content = "C1", tags = "[\"a\"]", relatedNotes = "[]"),
            note(id = "n2", title = "T2", content = "C2", isDeleted = true, deletedAt = 5000L, tags = "[]", relatedNotes = "[\"n1\"]")
        )
        val json = NoteCloudCodec.encode(notes)
        val decoded = NoteCloudCodec.decode(json)
        assertEquals(2, decoded.size)
        assertEquals("n1", decoded[0].id)
        assertEquals("T1", decoded[0].title)
        assertEquals("C1", decoded[0].content)
        assertEquals("[\"a\"]", decoded[0].tags)
        assertEquals("[]", decoded[0].relatedNotes)
        assertEquals(false, decoded[0].isDeleted)
        assertNull(decoded[0].deletedAt)

        assertEquals("n2", decoded[1].id)
        assertEquals(true, decoded[1].isDeleted)
        assertEquals(5000L, decoded[1].deletedAt)
        assertEquals("[]", decoded[1].tags)
        assertEquals("[\"n1\"]", decoded[1].relatedNotes)
    }

    @Test
    fun decode_emptyArray_returnsEmptyList() {
        val decoded = NoteCloudCodec.decode("[]")
        assertTrue(decoded.isEmpty())
    }

    @Test
    fun decode_skipsMalformedRowKeepsGoodRows() {
        val json = """
            [{
                "id":"good",
                "title":"T",
                "content":"C",
                "plainText":"C",
                "isPinned":false,
                "language":"en",
                "createdAt":1,
                "updatedAt":2,
                "isDeleted":false
            },
            {"id":"", "title":12345},
            {"title":"no id at all"}]
        """.trimIndent()
        val decoded = NoteCloudCodec.decode(json)
        assertEquals(1, decoded.size)
        assertEquals("good", decoded[0].id)
    }

    @Test
    fun decode_missingOptionalFields_usesDefaults() {
        val json = """
            [{
                "id":"x",
                "title":"T",
                "content":"C",
                "plainText":"C",
                "isPinned":false,
                "language":"en",
                "createdAt":1,
                "updatedAt":2,
                "isDeleted":false
            }]
        """.trimIndent()
        val decoded = NoteCloudCodec.decode(json)
        assertEquals(1, decoded.size)
        assertEquals("[]", decoded[0].tags)
        assertEquals("[]", decoded[0].relatedNotes)
        assertNull(decoded[0].imageUrl)
        assertEquals("[]", decoded[0].attachments)
    }

    @Test
    fun encryptDecryptEnvelope_roundTrip_preservesNotes() {
        val notes = listOf(
            note(id = "n1", title = "Secret", content = "<p>Confidential</p>")
        )
        val rawJson = NoteCloudCodec.encode(notes)
        val encrypted = NoteCloudCodec.encryptEnvelope(rawJson, "StrongPassphrase123!")

        assertTrue(NoteCloudCodec.isEncryptedEnvelope(encrypted))
        assertFalse(encrypted.contains("Confidential"))

        val decrypted = NoteCloudCodec.decryptEnvelope(encrypted, "StrongPassphrase123!")
        val decoded = NoteCloudCodec.decode(decrypted)
        assertEquals(1, decoded.size)
        assertEquals("Secret", decoded[0].title)
        assertEquals("<p>Confidential</p>", decoded[0].content)
    }

    @Test(expected = CloudPassphraseRequiredException::class)
    fun decryptEnvelope_missingPassphrase_throws() {
        val encrypted = NoteCloudCodec.encryptEnvelope("[]", "StrongPassphrase123!")
        NoteCloudCodec.decryptEnvelope(encrypted, null)
    }

    @Test(expected = javax.crypto.AEADBadTagException::class)
    fun decryptEnvelope_wrongPassphrase_failsAuthentication() {
        val encrypted = NoteCloudCodec.encryptEnvelope("""[{"id":"1"}]""", "CorrectPassphrase123!")
        NoteCloudCodec.decryptEnvelope(encrypted, "WrongPassphrase456!")
    }

    @Test(expected = CloudPassphraseRequiredException::class)
    fun decryptEnvelope_unencryptedPayloadWithPassphrase_rejectsDowngrade() {
        val rawPlaintext = NoteCloudCodec.encode(listOf(note(id = "n1", title = "Tampered")))
        NoteCloudCodec.decryptEnvelope(rawPlaintext, "StrongPassphrase123!")
    }

    @Test(expected = CloudPassphraseRequiredException::class)
    fun decryptEnvelope_unencryptedPayloadWhenEncryptionRequired_rejectsDowngrade() {
        val rawPlaintext = NoteCloudCodec.encode(listOf(note(id = "n1", title = "Tampered")))
        NoteCloudCodec.decryptEnvelope(rawPlaintext, passphrase = null, requireEncrypted = true)
    }

    @Test
    fun decryptEnvelope_unencryptedPayloadLegacyOptional_allowsWhenNotRequired() {
        val rawPlaintext = NoteCloudCodec.encode(listOf(note(id = "n1", title = "Legacy")))
        val result = NoteCloudCodec.decryptEnvelope(rawPlaintext, passphrase = null, requireEncrypted = false)
        assertEquals(rawPlaintext, result)
    }

    @Test(expected = SecurityException::class)
    fun decryptEnvelope_excessivePbkdf2Iterations_throwsSecurityException() {
        val tampered = """{"enc_v":2,"alg":"AES-256-GCM+PBKDF2","iter":50000000,"salt":"AAAA","iv":"AAAA","ct":"AAAA"}"""
        NoteCloudCodec.decryptEnvelope(tampered, "StrongPassphrase123!")
    }

    @Test(expected = SecurityException::class)
    fun decryptEnvelope_tooLowPbkdf2Iterations_throwsSecurityException() {
        val tampered = """{"enc_v":2,"alg":"AES-256-GCM+PBKDF2","iter":100,"salt":"AAAA","iv":"AAAA","ct":"AAAA"}"""
        NoteCloudCodec.decryptEnvelope(tampered, "StrongPassphrase123!")
    }

    @Test
    fun decode_stripsRemoteAndDangerousImageUrls() {
        val json = """
            [
              {"id":"1","title":"HTTP","content":"","plainText":"","isPinned":false,"language":"en","createdAt":1,"updatedAt":2,"imageUrl":"http://127.0.0.1:8080/leak.png"},
              {"id":"2","title":"HTTPS","content":"","plainText":"","isPinned":false,"language":"en","createdAt":1,"updatedAt":2,"imageUrl":"https://attacker.example/pixel.png"},
              {"id":"3","title":"FILE","content":"","plainText":"","isPinned":false,"language":"en","createdAt":1,"updatedAt":2,"imageUrl":"file:///data/data/com.omnidocs.app/files/secret.jpg"},
              {"id":"4","title":"JS","content":"","plainText":"","isPinned":false,"language":"en","createdAt":1,"updatedAt":2,"imageUrl":"javascript:alert(1)"},
              {"id":"5","title":"DATA","content":"","plainText":"","isPinned":false,"language":"en","createdAt":1,"updatedAt":2,"imageUrl":"data:image/png;base64,AAAA"},
              {"id":"6","title":"PRIVATE","content":"","plainText":"","isPinned":false,"language":"en","createdAt":1,"updatedAt":2,"imageUrl":"/data/user/0/com.omnidocs.app/files/secret.jpg"},
              {"id":"7","title":"SAFE","content":"","plainText":"","isPinned":false,"language":"en","createdAt":1,"updatedAt":2,"imageUrl":"content://media/external/images/media/42"}
            ]
        """.trimIndent()

        val decoded = NoteCloudCodec.decode(json)
        assertEquals(7, decoded.size)
        for (i in 0..5) {
            assertNull("Expected unsafe imageUrl stripped for ${decoded[i].title}", decoded[i].imageUrl)
        }
        assertEquals("content://media/external/images/media/42", decoded[6].imageUrl)
    }
}
