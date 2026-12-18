package com.omnidocs.app.util

import android.content.Context
import java.io.File

/**
 * Removes stale plaintext export files from FileProvider-exposed cache subdirectories
 * (`cacheDir/exports` and `cacheDir/shared_notes`) so unencrypted exports do not
 * accumulate indefinitely on disk after sharing.
 */
object ExportCacheCleaner {
    const val DEFAULT_MAX_AGE_MS: Long = 15L * 60L * 1000L // 15 minutes

    fun pruneStaleExports(
        context: Context,
        maxAgeMs: Long = DEFAULT_MAX_AGE_MS,
        nowMs: Long = System.currentTimeMillis()
    ) {
        pruneDir(File(context.cacheDir, "exports"), maxAgeMs, nowMs)
        pruneDir(File(context.cacheDir, "shared_notes"), maxAgeMs, nowMs)
    }

    internal fun pruneDir(
        dir: File,
        maxAgeMs: Long = DEFAULT_MAX_AGE_MS,
        nowMs: Long = System.currentTimeMillis()
    ) {
        if (!dir.isDirectory) return
        dir.listFiles()?.forEach { file ->
            if (file.isFile && (nowMs - file.lastModified()) >= maxAgeMs) {
                file.delete()
            }
        }
    }
}
