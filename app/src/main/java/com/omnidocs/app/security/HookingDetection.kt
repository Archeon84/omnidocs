package com.omnidocs.app.security

import android.util.Log
import java.io.BufferedReader
import java.io.File
import java.io.FileReader
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Detects dynamic binary instrumentation and runtime method hooking frameworks
 * including Frida, Xposed, LSPosed, and Substrate.
 */
object HookingDetection {

    private const val TAG = "HookingDetection"

    /**
     * Checks if dynamic hooking frameworks (Frida, Xposed, LSPosed) are actively present.
     */
    fun isHookingDetected(): Boolean {
        return detectFridaServerPort() || detectInjectedLibraries() || detectXposedBridge()
    }

    /**
     * Checks default Frida server listening port (27042) off the calling thread
     * so invoking HookingDetection on the Android Main Thread never fails silently
     * with NetworkOnMainThreadException.
     */
    private fun detectFridaServerPort(): Boolean {
        var detected = false
        val probe = Thread({
            detected = try {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress("127.0.0.1", 27042), 100)
                    Log.w(TAG, "Frida server detected on port 27042")
                    true
                }
            } catch (_: Exception) {
                false
            }
        }, "FridaPortProbe").apply {
            isDaemon = true
            start()
        }
        try {
            probe.join(150)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        return detected
    }

    /**
     * Scans /proc/self/maps for injected agent libraries and gadgets.
     */
    private fun detectInjectedLibraries(): Boolean {
        val mapsFile = File("/proc/self/maps")
        if (!mapsFile.exists() || !mapsFile.canRead()) return false

        return try {
            BufferedReader(FileReader(mapsFile)).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    val l = line ?: continue
                    if (l.contains("frida-gadget", ignoreCase = true) ||
                        l.contains("frida-agent", ignoreCase = true) ||
                        l.contains("libfrida", ignoreCase = true) ||
                        l.contains("edxp.so", ignoreCase = true) ||
                        l.contains("lspd.so", ignoreCase = true) ||
                        l.contains("xposed.so", ignoreCase = true)
                    ) {
                        Log.w(TAG, "Injected hooking library detected in memory: $l")
                        return true
                    }
                }
                false
            }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Checks for the presence of the Xposed bridge in the system class loader.
     */
    private fun detectXposedBridge(): Boolean {
        return try {
            ClassLoader.getSystemClassLoader().loadClass("de.robv.android.xposed.XposedBridge")
            Log.w(TAG, "XposedBridge class detected in class loader")
            true
        } catch (_: ClassNotFoundException) {
            false
        } catch (_: Exception) {
            false
        }
    }
}
