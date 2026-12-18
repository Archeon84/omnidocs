package com.omnidocs.app.data.remote

import android.content.Context
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.ClearTokenRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import com.omnidocs.app.data.local.NoteDao
import com.omnidocs.app.data.local.entity.NoteEntity
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import android.util.Log
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class DriveService @Inject constructor(
    @ApplicationContext private val context: Context,
    private val noteDao: NoteDao
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .connectionPool(okhttp3.ConnectionPool(5, 5, TimeUnit.MINUTES)) // Reuse connections across requests
        .build()

    private val folderName = "OmniDocs"
    private val fileName = "notes.json"
    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private val TAG = "DriveService"
    private val MULTIPART_BOUNDARY = "OmniDocsBoundary"

    private val keyStoreManager: com.omnidocs.app.security.KeyStoreManager by lazy {
        com.omnidocs.app.security.KeyStoreManager()
    }

    fun hasCloudPassphrase(): Boolean {
        return try {
            val prefs = context.getSharedPreferences(DRIVE_PREFS, Context.MODE_PRIVATE)
            !prefs.getString(KEY_CLOUD_PASSPHRASE_ENC, null).isNullOrBlank()
        } catch (_: Exception) {
            false
        }
    }

    fun setCloudPassphrase(passphrase: String) {
        require(passphrase.length >= 8) { "Cloud encryption passphrase must be at least 8 characters" }
        val enc = keyStoreManager.encryptString(passphrase)
        context.getSharedPreferences(DRIVE_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_CLOUD_PASSPHRASE_ENC, enc)
            .apply()
    }

    fun clearCloudPassphrase() {
        try {
            context.getSharedPreferences(DRIVE_PREFS, Context.MODE_PRIVATE)
                .edit()
                .remove(KEY_CLOUD_PASSPHRASE_ENC)
                .apply()
        } catch (_: Exception) {}
    }

    private fun getCloudPassphrase(): String? {
        return try {
            val prefs = context.getSharedPreferences(DRIVE_PREFS, Context.MODE_PRIVATE)
            val enc = prefs.getString(KEY_CLOUD_PASSPHRASE_ENC, null) ?: return null
            keyStoreManager.decryptString(enc)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to decrypt stored cloud passphrase", e)
            null
        }
    }

    private fun buildMultipartUploadBody(metadata: String, content: String): String {
        return buildString {
            append("--$MULTIPART_BOUNDARY\r\n")
            append("Content-Type: application/json; charset=UTF-8\r\n\r\n")
            append(metadata)
            append("\r\n--$MULTIPART_BOUNDARY\r\n")
            append("Content-Type: application/json; charset=UTF-8\r\n\r\n")
            append(content)
            append("\r\n--$MULTIPART_BOUNDARY--\r\n")
        }
    }

    @Volatile
    private var lastAccessToken: String? = null

    private suspend fun getAccessToken(): String? = withContext(Dispatchers.IO) {
        if (!isSignedIn()) return@withContext null
        try {
            val result = Identity.getAuthorizationClient(context)
                .authorize(createAuthorizationRequest())
                .await()
            if (result.hasResolution()) {
                Log.w(TAG, "Drive authorization requires interactive resolution")
                null
            } else {
                result.accessToken?.also { lastAccessToken = it }
            }
        } catch (e: IOException) {
            Log.e(TAG, "Network error", e)
            null
        } catch (e: Exception) {
            Log.e(TAG, "Unexpected token retrieval error", e)
            null
        }
    }

    private suspend fun makeRequest(url: String, method: String = "GET", body: String? = null, contentType: String? = null): String? {
        return withContext(Dispatchers.IO) {
            try {
                val token = getAccessToken()
                if (token == null) {
                    return@withContext null
                }

                val requestBuilder = Request.Builder()
                    .url(url)
                    .addHeader("Authorization", "Bearer $token")

                val mediaType = if (contentType != null) contentType.toMediaType() else jsonType

                when (method) {
                    "POST" -> {
                        requestBuilder.post((body ?: "{}").toRequestBody(mediaType))
                    }
                    "PUT" -> {
                        requestBuilder.put((body ?: "{}").toRequestBody(mediaType))
                    }
                    "PATCH" -> {
                        requestBuilder.patch((body ?: "{}").toRequestBody(mediaType))
                    }
                    "DELETE" -> {
                        requestBuilder.delete()
                    }
                }

                client.newCall(requestBuilder.build()).execute().use { response ->
                    if (response.code == 401) {
                        try {
                            Identity.getAuthorizationClient(context)
                                .clearToken(ClearTokenRequest.builder().setToken(token).build())
                                .await()
                        } catch (e: Exception) {
                            Log.w(TAG, "Failed to clear expired token", e)
                        }
                    }
                    if (response.isSuccessful) {
                        response.body?.string()
                    } else {
                        null
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "makeRequest failed", e)
                null
            }
        }
    }

    suspend fun syncToCloud(): Boolean = withContext(Dispatchers.IO) {
        try {
            // Include all notes (including soft-deleted) so the cloud copy stays accurate
            val notes = noteDao.getAllNotesIncludeDeleted()

            // Incremental optimisation: skip upload when nothing changed since last sync
            if (notes.all { it.isSynced }) {
                Log.d(TAG, "No unsynced changes — skipping upload")
                return@withContext true
            }

            val passphrase = getCloudPassphrase()
                ?: throw CloudPassphraseRequiredException("Set a cloud encryption passphrase before syncing to Google Drive")

            val plaintextJson = NoteCloudCodec.encode(notes)
            val contentString = NoteCloudCodec.encryptEnvelope(plaintextJson, passphrase)

            // Find or create folder
            val folderId = findOrCreateFolder()

            // Find or create file
            val fileId = findFile(folderId)

            val result = if (fileId != null) {
                // Update existing file
                makeRequest(
                    "https://www.googleapis.com/upload/drive/v3/files/$fileId?uploadType=media",
                    "PATCH",
                    contentString,
                    "application/json"
                )
            } else {
                // Create new file with multipart/related upload
                val metadata = JSONObject().apply {
                    put("name", fileName)
                    put("mimeType", "application/json")
                    put("parents", JSONArray().apply { put(folderId) })
                }

                val multipartBody = buildMultipartUploadBody(metadata.toString(), contentString)
                makeRequest(
                    "https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart",
                    "POST",
                    multipartBody,
                    "multipart/related; boundary=$MULTIPART_BOUNDARY"
                )
            }

            if (result != null) {
                // Only mark rows that are byte-identical to the uploaded snapshot.
                // Anything edited mid-upload keeps isSynced=0 and rides the next pass;
                // the old code marked everything, silently dropping those edits.
                val snapshot = notes.associate { it.id to it.updatedAt }
                val current = snapshot.keys.chunked(500).flatMap { chunk ->
                    noteDao.getNotesByIdsIncludeDeleted(chunk)
                }
                val unchanged = current
                    .filter { snapshot[it.id] == it.updatedAt }
                    .map { it.id }
                if (unchanged.isNotEmpty()) {
                    for (chunk in unchanged.chunked(500)) {
                        noteDao.markAsSynced(chunk)
                    }
                }
                true
            } else {
                false
            }
        } catch (e: Exception) {
            Log.e(TAG, "syncToCloud failed", e)
            false
        }
    }

    suspend fun readNotesFromCloud(passphraseOverride: String? = null): String? = withContext(Dispatchers.IO) {
        try {
            val folderId = findOrCreateFolder()
            val fileId = findFile(folderId)
            if (fileId != null) {
                val raw = makeRequest(
                    "https://www.googleapis.com/drive/v3/files/$fileId?alt=media"
                ) ?: return@withContext null
                val passphrase = passphraseOverride ?: getCloudPassphrase()
                NoteCloudCodec.decryptEnvelope(
                    payload = raw,
                    passphrase = passphrase,
                    requireEncrypted = !passphrase.isNullOrBlank() || hasCloudPassphrase()
                )
            } else {
                null
            }
        } catch (e: CloudPassphraseRequiredException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "readNotesFromCloud failed", e)
            null
        }
    }

    suspend fun syncFromCloud(passphraseOverride: String? = null): Boolean = withContext(Dispatchers.IO) {
        try {
            val folderId = findOrCreateFolder()
            val fileId = findFile(folderId)

            if (fileId != null) {
                val raw = makeRequest(
                    "https://www.googleapis.com/drive/v3/files/$fileId?alt=media"
                )

                if (raw != null) {
                    val passphrase = passphraseOverride ?: getCloudPassphrase()
                    val decrypted = NoteCloudCodec.decryptEnvelope(
                        payload = raw,
                        passphrase = passphrase,
                        requireEncrypted = !passphrase.isNullOrBlank() || hasCloudPassphrase()
                    )
                    val cloudNotes = NoteCloudCodec.decode(decrypted)
                    for (remote in cloudNotes) {
                        applyRemoteNote(remote)
                    }
                    true
                } else {
                    false
                }
            } else {
                true // No file to restore from
            }
        } catch (e: CloudPassphraseRequiredException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "syncFromCloud failed", e)
            false
        }
    }

    /**
     * Merge a single remote note into the local database with last-write-wins semantics.
     *
     * - No local copy: insert remote as synced.
     * - Either side deleted: the side with the newer effective timestamp wins.
     * - Local has unsynced edits newer than remote: keep local, do NOT overwrite.
     * - Otherwise (remote newer or equal): accept remote as synced.
     */
    internal suspend fun applyRemoteNote(remote: NoteEntity) {
        val local = noteDao.getNoteByIdIncludeDeleted(remote.id) ?: run {
            noteDao.insertNote(remote.copy(isSynced = true))
            return
        }
        // Local wins ties (matches SyncQueueManager): same-millisecond edits
        // and skewed clocks otherwise flap or destroy offline work.
        if (local.isDeleted || remote.isDeleted) {
            val localEffective = local.deletedAt ?: local.updatedAt
            val remoteEffective = remote.deletedAt ?: remote.updatedAt
            if (remoteEffective > localEffective) {
                noteDao.insertNote(remote.copy(isSynced = true))
            }
            return
        }
        if (!local.isSynced && local.updatedAt >= remote.updatedAt) {
            // Local unsynced edit is newer: preserve it; it will be pushed on next syncToCloud.
            Log.d(TAG, "applyRemoteNote: keeping newer local edit for ${remote.id}")
            return
        }
        noteDao.insertNote(remote.copy(isSynced = true))
    }

    private suspend fun findOrCreateFolder(): String {
        val query = "mimeType='application/vnd.google-apps.folder' and name='$folderName' and trashed=false"
        val result = makeRequest(
            "https://www.googleapis.com/drive/v3/files?q=${java.net.URLEncoder.encode(query, "UTF-8")}&fields=files(id)"
        )

        if (result != null) {
            val json = JSONObject(result)
            val files = json.getJSONArray("files")
            if (files.length() > 0) {
                return files.getJSONObject(0).getString("id")
            }
        }

        // Create folder
        val metadata = JSONObject().apply {
            put("name", folderName)
            put("mimeType", "application/vnd.google-apps.folder")
        }

        val createResult = makeRequest(
            "https://www.googleapis.com/drive/v3/files",
            "POST",
            metadata.toString()
        )

        if (createResult != null) {
            val json = JSONObject(createResult)
            return json.getString("id")
        }

        throw Exception("Failed to create folder")
    }

    private suspend fun findFile(folderId: String): String? {
        val query = "name='$fileName' and '$folderId' in parents and trashed=false"
        val result = makeRequest(
            "https://www.googleapis.com/drive/v3/files?q=${java.net.URLEncoder.encode(query, "UTF-8")}&fields=files(id)"
        )

        if (result != null) {
            val json = JSONObject(result)
            val files = json.getJSONArray("files")
            if (files.length() > 0) {
                return files.getJSONObject(0).getString("id")
            }
        }

        return null
    }

    fun markSignedIn(accessToken: String? = null) {
        if (!accessToken.isNullOrBlank()) {
            lastAccessToken = accessToken
        }
        try {
            context.getSharedPreferences(DRIVE_PREFS, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_DRIVE_SIGNED_IN, true)
                .apply()
        } catch (_: Exception) {}
    }

    fun isSignedIn(): Boolean {
        return try {
            context.getSharedPreferences(DRIVE_PREFS, Context.MODE_PRIVATE)
                ?.getBoolean(KEY_DRIVE_SIGNED_IN, false) == true
        } catch (_: Exception) {
            false
        }
    }

    fun signOut() {
        clearCloudPassphrase()
        val tokenToClear = lastAccessToken
        lastAccessToken = null
        try {
            context.getSharedPreferences(DRIVE_PREFS, Context.MODE_PRIVATE)
                .edit()
                .remove(KEY_DRIVE_SIGNED_IN)
                .apply()
        } catch (_: Exception) {}
        kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
            try {
                val authClient = Identity.getAuthorizationClient(context)
                val resolvedToken = tokenToClear ?: run {
                    // Cold-start sign-out: probe silently for any GMS-cached token without prompting UI
                    val authRes = authClient.authorize(createAuthorizationRequest()).await()
                    if (!authRes.hasResolution()) authRes.accessToken else null
                }
                if (!resolvedToken.isNullOrBlank()) {
                    authClient.clearToken(ClearTokenRequest.builder().setToken(resolvedToken).build()).await()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Best-effort Drive token cleanup on sign-out failed", e)
            }
        }
    }

    companion object {
        private const val DRIVE_PREFS = "drive_sync_prefs"
        private const val KEY_CLOUD_PASSPHRASE_ENC = "cloud_sync_passphrase_enc"
        private const val KEY_DRIVE_SIGNED_IN = "drive_signed_in"

        fun createAuthorizationRequest(): AuthorizationRequest {
            return AuthorizationRequest.builder()
                .setRequestedScopes(listOf(Scope("https://www.googleapis.com/auth/drive.file")))
                .build()
        }
    }
}
