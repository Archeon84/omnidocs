package com.omnidocs.app.security

import android.content.Context
import android.net.Uri
import android.os.Build
import java.io.File
import java.util.Locale

/**
 * Validates URIs arriving via external entrypoints (`ACTION_SEND`, `ACTION_SEND_MULTIPLE`,
 * file imports) to prevent co-located apps from smuggling `file://` URIs into OmniDocs's
 * own private data directories or `content://` URIs targeting OmniDocs's own `FileProvider`.
 */
object IncomingUriValidator {

    fun isSafeIncomingShareUri(context: Context, uri: Uri): Boolean {
        val packageName = context.packageName ?: return false
        val selfAuthority = "$packageName.fileprovider"
        val privateRoots = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                context.dataDir?.let { add(it.canonicalPathSafe()) }
            }
            context.filesDir?.let { add(it.canonicalPathSafe()) }
            context.cacheDir?.let { add(it.canonicalPathSafe()) }
            context.noBackupFilesDir?.let { add(it.canonicalPathSafe()) }
            context.codeCacheDir?.let { add(it.canonicalPathSafe()) }
            context.filesDir?.parentFile?.let { add(it.canonicalPathSafe()) }
        }.filter { it.isNotBlank() }.distinct()

        return isSafeExternalUri(
            scheme = uri.scheme,
            authority = uri.authority,
            path = uri.path,
            selfFileProviderAuthority = selfAuthority,
            packageName = packageName,
            privateRoots = privateRoots
        )
    }

    internal fun isSafeExternalUri(
        scheme: String?,
        authority: String?,
        path: String?,
        selfFileProviderAuthority: String,
        packageName: String,
        privateRoots: List<String>
    ): Boolean {
        val normalizedScheme = scheme?.trim()?.lowercase(Locale.ROOT) ?: return false
        val normalizedPkg = packageName.trim().lowercase(Locale.ROOT)
        val normalizedSelfAuthority = selfFileProviderAuthority.trim().lowercase(Locale.ROOT)

        return when (normalizedScheme) {
            "content" -> {
                val normalizedAuthority = authority?.trim()?.lowercase(Locale.ROOT)
                if (normalizedAuthority.isNullOrEmpty()) return false
                if (normalizedAuthority == normalizedSelfAuthority) return false
                if (normalizedPkg.isNotEmpty() &&
                    (normalizedAuthority == normalizedPkg || normalizedAuthority.startsWith("$normalizedPkg."))
                ) {
                    return false
                }
                true
            }
            "file" -> {
                val rawPath = path?.trim()
                if (rawPath.isNullOrEmpty()) return false

                // Resolve lexical traversal segments cleanly on both POSIX and Windows JVMs.
                val posixPath = normalizePosixPath(rawPath) ?: return false
                if (normalizedPkg.isNotEmpty() && isAndroidAppDataPosixPath(posixPath, normalizedPkg)) {
                    return false
                }

                val canonicalCandidate = try {
                    File(rawPath).canonicalPath
                } catch (_: Exception) {
                    return false
                }

                for (root in privateRoots) {
                    val normalizedRootPosix = normalizePosixPath(root)
                    if (normalizedRootPosix != null && isUnderPath(posixPath, normalizedRootPosix, '/')) {
                        return false
                    }
                    if (isUnderPath(canonicalCandidate, root, File.separatorChar)) {
                        return false
                    }
                }
                true
            }
            else -> false
        }
    }

    private fun File.canonicalPathSafe(): String {
        return try {
            canonicalPath
        } catch (_: Exception) {
            absolutePath
        }
    }

    internal fun normalizePosixPath(rawPath: String): String? {
        val unix = rawPath.replace('\\', '/')
        val segments = ArrayDeque<String>()
        for (part in unix.split('/')) {
            when (part) {
                "", "." -> Unit
                ".." -> if (segments.isNotEmpty()) segments.removeLast()
                else -> segments.addLast(part)
            }
        }
        return "/" + segments.joinToString("/")
    }

    private fun isAndroidAppDataPosixPath(posixPath: String, packageName: String): Boolean {
        val lower = posixPath.lowercase(Locale.ROOT)
        val dataPrefix = "/data/data/$packageName"
        if (isUnderPath(lower, dataPrefix, '/')) return true

        val userPrefix = "/data/user/"
        if (lower.startsWith(userPrefix)) {
            val remainder = lower.removePrefix(userPrefix)
            val slashIdx = remainder.indexOf('/')
            if (slashIdx > 0) {
                val pkgSegment = remainder.substring(slashIdx + 1)
                if (pkgSegment == packageName || pkgSegment.startsWith("$packageName/")) {
                    return true
                }
            }
        }

        val userDePrefix = "/data/user_de/"
        if (lower.startsWith(userDePrefix)) {
            val remainder = lower.removePrefix(userDePrefix)
            val slashIdx = remainder.indexOf('/')
            if (slashIdx > 0) {
                val pkgSegment = remainder.substring(slashIdx + 1)
                if (pkgSegment == packageName || pkgSegment.startsWith("$packageName/")) {
                    return true
                }
            }
        }
        return false
    }

    private val uriSchemeRegex = Regex("^([a-zA-Z][a-zA-Z0-9+.-]+):(.*)$")

    /**
     * Validates an `imageUrl` loaded from an untrusted source (cloud sync JSON or backup JSON).
     * Rejects remote network schemes (`http`, `https`, `ftp`, etc.), script/data URIs, `file://`
     * URIs, path traversal (`..`), and Android/system paths outside safe `content://` references.
     */
    fun sanitizeImportedImageUrl(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (trimmed.contains('\u0000') ||
            trimmed.contains('\\') ||
            trimmed.contains("..") ||
            Regex("^[a-zA-Z]:.*").matches(trimmed)
        ) {
            return null
        }
        val schemeMatch = uriSchemeRegex.matchEntire(trimmed)
        if (schemeMatch != null) {
            val scheme = schemeMatch.groupValues[1].lowercase(Locale.ROOT)
            if (scheme != "content") return null
            val rest = schemeMatch.groupValues[2]
            if (!rest.startsWith("//")) return null
            val authority = rest.removePrefix("//").substringBefore('/')
            if (authority.isBlank()) return null
            return trimmed
        }
        val posix = normalizePosixPath(trimmed)?.lowercase(Locale.ROOT) ?: return null
        val blockedPrefixes = listOf("/data/", "/proc/", "/sys/", "/dev/", "/etc/", "/system/", "/vendor/")
        if (blockedPrefixes.any { posix.startsWith(it) }) {
            return null
        }
        return trimmed
    }

    /**
     * Validates whether [imageUrl] is safe to load in the local OCR inspector UI (`AsyncImage`).
     * Never permits remote HTTP(S)/FTP or script/data fetches; only local files inside the app's
     * own `filesDir`/`cacheDir` or non-empty `content://` URIs are accepted.
     */
    fun isSafeInspectorImageUrl(context: Context, imageUrl: String?): Boolean {
        val allowedRoots = buildList {
            context.filesDir?.let { add(it.canonicalPathSafe()) }
            context.cacheDir?.let { add(it.canonicalPathSafe()) }
        }.filter { it.isNotBlank() }
        return isSafeInspectorImageTarget(imageUrl, allowedRoots)
    }

    internal fun isSafeInspectorImageTarget(imageUrl: String?, allowedRoots: List<String>): Boolean {
        val trimmed = imageUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        if (trimmed.contains('\u0000')) return false

        val schemeMatch = uriSchemeRegex.matchEntire(trimmed)
        if (schemeMatch != null) {
            val scheme = schemeMatch.groupValues[1].lowercase(Locale.ROOT)
            return when (scheme) {
                "content" -> {
                    val rest = schemeMatch.groupValues[2]
                    if (!rest.startsWith("//")) return false
                    val authority = rest.removePrefix("//").substringBefore('/')
                    authority.isNotBlank() && !trimmed.contains("..")
                }
                "file" -> {
                    val rawPath = try {
                        java.net.URI(trimmed).path
                    } catch (_: Exception) {
                        null
                    } ?: return false
                    isExistingFileUnderAllowedRoots(File(rawPath), allowedRoots)
                }
                else -> false
            }
        }
        return isExistingFileUnderAllowedRoots(File(trimmed), allowedRoots)
    }

    private fun isExistingFileUnderAllowedRoots(file: File, allowedRoots: List<String>): Boolean {
        if (!file.exists() || !file.isFile) return false
        val canonical = file.canonicalPathSafe()
        if (canonical.isBlank()) return false
        return allowedRoots.any { root -> isUnderPath(canonical, root, File.separatorChar) }
    }

    private fun isUnderPath(candidate: String, root: String, separator: Char): Boolean {
        if (root.isEmpty()) return false
        val trimmedRoot = root.trimEnd(separator)
        if (trimmedRoot.isEmpty()) return false
        return candidate == trimmedRoot || candidate.startsWith("$trimmedRoot$separator")
    }

    /**
     * Sanitizes a `notes.attachments` JSON array restored from backup or cloud sync,
     * stripping any attachment entries carrying unsafe `file://`, `http(s)://`, or
     * path-traversing URIs.
     */
    fun sanitizeAttachmentsJson(rawJson: String): String {
        if (rawJson.isBlank() || rawJson.trim() == "[]") return "[]"
        return try {
            val arr = org.json.JSONArray(rawJson)
            val clean = org.json.JSONArray()
            for (i in 0 until arr.length()) {
                when (val item = arr.opt(i)) {
                    is org.json.JSONObject -> {
                        val uri = item.optString("uri", "").ifBlank { item.optString("path", "") }
                        if (uri.isBlank() || sanitizeImportedImageUrl(uri) != null) {
                            clean.put(item)
                        }
                    }
                    is String -> {
                        if (sanitizeImportedImageUrl(item) != null) {
                            clean.put(item)
                        }
                    }
                }
            }
            clean.toString()
        } catch (_: Exception) {
            "[]"
        }
    }
}
