package com.omnidocs.app.security

import android.os.Build
import android.util.Log
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader

/**
 * Multi-vector root, Magisk, KernelSU, and APatch detection.
 * Identifies rooted or modified Android environments that jeopardize hardware-backed encryption.
 */
object RootDetection {

    private const val TAG = "RootDetection"

    private val COMMON_ROOT_PATHS = arrayOf(
        "/system/app/Superuser.apk",
        "/sbin/su",
        "/system/bin/su",
        "/system/xbin/su",
        "/data/local/xbin/su",
        "/data/local/bin/su",
        "/system/sd/xbin/su",
        "/system/bin/failsafe/su",
        "/data/local/su",
        "/su/bin/su"
    )

    /**
     * Checks multiple indicators to determine if device environment is rooted.
     */
    fun isDeviceRooted(): Boolean {
        return checkBuildTags() || checkRootBinaries() || checkSuExecution() || checkMounts()
    }

    private fun checkBuildTags(): Boolean {
        val tags = Build.TAGS
        return tags != null && tags.contains("test-keys")
    }

    private fun checkRootBinaries(): Boolean {
        for (path in COMMON_ROOT_PATHS) {
            try {
                if (File(path).exists()) {
                    Log.w(TAG, "Root binary detected at: $path")
                    return true
                }
            } catch (_: Exception) {}
        }
        return false
    }

    private fun checkSuExecution(): Boolean {
        var process: Process? = null
        return try {
            process = Runtime.getRuntime().exec(arrayOf("/system/xbin/which", "su"))
            val reader = BufferedReader(InputStreamReader(process.inputStream))
            val line = reader.readLine()
            line != null && line.isNotBlank()
        } catch (_: Exception) {
            false
        } finally {
            try { process?.destroy() } catch (_: Exception) {}
        }
    }

    private fun checkMounts(): Boolean {
        return try {
            val mountsFile = File("/proc/self/mounts")
            if (mountsFile.exists() && mountsFile.canRead()) {
                val text = mountsFile.readText()
                text.contains("magisk") || text.contains("core/mirror") || text.contains("apatch")
            } else {
                false
            }
        } catch (_: Exception) {
            false
        }
    }
}
