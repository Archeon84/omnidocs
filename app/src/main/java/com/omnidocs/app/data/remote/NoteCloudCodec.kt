package com.omnidocs.app.data.remote

import android.util.Log
import com.omnidocs.app.data.local.entity.NoteEntity
import com.omnidocs.app.security.IncomingUriValidator
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

private const val TAG = "NoteCloudCodec"

class CloudPassphraseRequiredException(message: String) : SecurityException(message)

object NoteCloudCodec {

    private const val ENVELOPE_VERSION = 2
    private const val PBKDF2_ITERATIONS = 600_000
    private const val MIN_PBKDF2_ITERATIONS = 10_000
    private const val MAX_PBKDF2_ITERATIONS = 2_000_000
    private const val KEY_LENGTH_BITS = 256
    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128

    private const val KEY_ID = "id"
    private const val KEY_TITLE = "title"
    private const val KEY_CONTENT = "content"
    private const val KEY_PLAIN_TEXT = "plainText"
    private const val KEY_IS_PINNED = "isPinned"
    private const val KEY_LANGUAGE = "language"
    private const val KEY_CREATED_AT = "createdAt"
    private const val KEY_UPDATED_AT = "updatedAt"
    private const val KEY_IMAGE_URL = "imageUrl"
    private const val KEY_ATTACHMENTS = "attachments"
    private const val KEY_IS_DELETED = "isDeleted"
    private const val KEY_DELETED_AT = "deletedAt"
    private const val KEY_TAGS = "tags"
    private const val KEY_RELATED_NOTES = "relatedNotes"

    fun encode(notes: List<NoteEntity>): String {
        val array = JSONArray()
        notes.forEach { note ->
            val obj = JSONObject().apply {
                put(KEY_ID, note.id)
                put(KEY_TITLE, note.title)
                put(KEY_CONTENT, note.content)
                put(KEY_PLAIN_TEXT, note.plainText)
                put(KEY_IS_PINNED, note.isPinned)
                put(KEY_LANGUAGE, note.language)
                put(KEY_CREATED_AT, note.createdAt)
                put(KEY_UPDATED_AT, note.updatedAt)
                put(KEY_IMAGE_URL, note.imageUrl ?: "")
                put(KEY_ATTACHMENTS, note.attachments)
                put(KEY_IS_DELETED, note.isDeleted)
                put(KEY_DELETED_AT, note.deletedAt ?: 0L)
                put(KEY_TAGS, note.tags)
                put(KEY_RELATED_NOTES, note.relatedNotes)
            }
            array.put(obj)
        }
        return array.toString()
    }

    /**
     * Lenient decode: one malformed row is skipped (logged) instead of
     * aborting the whole pull. A single bad note used to brick every sync
     * until the cloud file was hand-fixed.
     */
    fun decode(json: String): List<NoteEntity> {
        val array = JSONArray(json)
        val notes = mutableListOf<NoteEntity>()
        for (i in 0 until array.length()) {
            try {
                val o = array.getJSONObject(i)
                val id = o.optString(KEY_ID, "").trim()
                if (id.isEmpty()) {
                    Log.w(TAG, "Skipping cloud note at index $i: missing id")
                    continue
                }
                notes.add(
                    NoteEntity(
                        id = id,
                        title = o.optString(KEY_TITLE, ""),
                        content = o.optString(KEY_CONTENT, ""),
                        plainText = o.optString(KEY_PLAIN_TEXT, ""),
                        isPinned = o.optBoolean(KEY_IS_PINNED, false),
                        language = o.optString(KEY_LANGUAGE, "en").ifBlank { "en" },
                        createdAt = o.optLong(KEY_CREATED_AT, 0L),
                        updatedAt = o.optLong(KEY_UPDATED_AT, 0L),
                        imageUrl = IncomingUriValidator.sanitizeImportedImageUrl(
                            o.optString(KEY_IMAGE_URL, "").ifBlank { null }
                        ),
                        attachments = IncomingUriValidator.sanitizeAttachmentsJson(o.optString(KEY_ATTACHMENTS, "[]")),
                        isDeleted = o.optBoolean(KEY_IS_DELETED, false),
                        deletedAt = o.optLong(KEY_DELETED_AT, 0L).takeIf { it > 0L },
                        tags = o.optString(KEY_TAGS, "[]"),
                        relatedNotes = o.optString(KEY_RELATED_NOTES, "[]")
                    )
                )
            } catch (e: Exception) {
                Log.w(TAG, "Skipping malformed cloud note at index $i", e)
            }
        }
        return notes
    }

    fun isEncryptedEnvelope(payload: String): Boolean {
        val trimmed = payload.trimStart()
        if (!trimmed.startsWith("{")) return false
        return try {
            val obj = JSONObject(trimmed)
            obj.optString("alg") == "AES-256-GCM" && obj.has("ct") && obj.has("salt") && obj.has("iv")
        } catch (_: Exception) {
            false
        }
    }

    fun encryptEnvelope(plaintextJson: String, passphrase: String): String {
        require(passphrase.isNotBlank()) { "Cloud sync passphrase must not be blank" }
        val rng = SecureRandom()
        val salt = ByteArray(SALT_BYTES).also { rng.nextBytes(it) }
        val iv = ByteArray(IV_BYTES).also { rng.nextBytes(it) }

        val keySpec = PBEKeySpec(passphrase.toCharArray(), salt, PBKDF2_ITERATIONS, KEY_LENGTH_BITS)
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val secretKey = SecretKeySpec(factory.generateSecret(keySpec).encoded, "AES")

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey, GCMParameterSpec(TAG_BITS, iv))
        val ciphertext = cipher.doFinal(plaintextJson.toByteArray(Charsets.UTF_8))

        val encoder = Base64.getEncoder()
        return JSONObject().apply {
            put("v", ENVELOPE_VERSION)
            put("alg", "AES-256-GCM")
            put("kdf", "PBKDF2-SHA256")
            put("iter", PBKDF2_ITERATIONS)
            put("salt", encoder.encodeToString(salt))
            put("iv", encoder.encodeToString(iv))
            put("ct", encoder.encodeToString(ciphertext))
        }.toString()
    }

    /**
     * Decrypts a v2 encrypted envelope payload back into raw JSON, or rejects unencrypted payloads
     * when [requireEncrypted] is true (default whenever a passphrase is supplied) to prevent
     * silent encryption-downgrade attacks.
     */
    fun decryptEnvelope(
        payload: String,
        passphrase: String?,
        requireEncrypted: Boolean = !passphrase.isNullOrBlank()
    ): String {
        if (!isEncryptedEnvelope(payload)) {
            if (requireEncrypted) {
                throw CloudPassphraseRequiredException(
                    "Unencrypted cloud backup rejected when sync encryption is enabled"
                )
            }
            return payload
        }
        if (passphrase.isNullOrBlank()) {
            throw CloudPassphraseRequiredException("Encrypted cloud backup requires your sync passphrase")
        }
        val obj = JSONObject(payload.trim())
        val iter = obj.optInt("iter", PBKDF2_ITERATIONS)
        if (iter < MIN_PBKDF2_ITERATIONS || iter > MAX_PBKDF2_ITERATIONS) {
            throw SecurityException("PBKDF2 iteration count out of allowed range: $iter")
        }
        val decoder = Base64.getDecoder()
        val salt = decoder.decode(obj.getString("salt"))
        val iv = decoder.decode(obj.getString("iv"))
        val ciphertext = decoder.decode(obj.getString("ct"))

        val keySpec = PBEKeySpec(passphrase.toCharArray(), salt, iter, KEY_LENGTH_BITS)
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val secretKey = SecretKeySpec(factory.generateSecret(keySpec).encoded, "AES")

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(TAG_BITS, iv))
        val plaintext = cipher.doFinal(ciphertext)
        return String(plaintext, Charsets.UTF_8)
    }
}
