package com.omnidocs.app.security

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Debug
import android.util.Log
import java.io.BufferedReader
import java.io.File
import java.io.FileReader

/**
 * Detects attached debuggers, JDWP sessions, and Linux ptrace tracer processes.
 */
object AntiDebugGuard {

    private const val TAG = "AntiDebugGuard"

    /**
     * Returns true if debugging or tracing is detected.
     */
    fun isDebuggerActive(context: Context, flagDebuggableBuild: Boolean = true): Boolean {
        return isDebuggerConnected() ||
            (flagDebuggableBuild && isDebuggableBuild(context)) ||
            isTracedByProcess()
    }

    private fun isDebuggerConnected(): Boolean {
        return Debug.isDebuggerConnected() || Debug.waitingForDebugger()
    }

    private fun isDebuggableBuild(context: Context): Boolean {
        return (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
    }

    /**
     * Reads /proc/self/status and checks if TracerPid is non-zero (meaning gdb, lldb, or frida is attached).
     */
    private fun isTracedByProcess(): Boolean {
        val statusFile = File("/proc/self/status")
        if (!statusFile.exists() || !statusFile.canRead()) return false

        return try {
            BufferedReader(FileReader(statusFile)).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    val l = line ?: continue
                    if (l.startsWith("TracerPid:", ignoreCase = true)) {
                        val pidStr = l.substringAfter(':').trim()
                        val pid = pidStr.toIntOrNull() ?: 0
                        if (pid > 0) {
                            Log.w(TAG, "Process is actively traced by TracerPid: $pid")
                            return true
                        }
                        break
                    }
                }
                false
            }
        } catch (_: Exception) {
            false
        }
    }
}
