package com.omnidocs.app.security

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import java.security.MessageDigest

/**
 * Validates the APK's cryptographic signing certificate at runtime.
 * Protects against unauthorized repackaging, APK tampering, and re-signing attacks (e.g. apktool, MT Manager).
 */
object AppSignatureVerifier {

    private const val TAG = "AppSignatureVerifier"

    /**
     * Compute and return the SHA-256 fingerprint(s) of the APK's active signing certificates.
     */
    fun getInstalledSigningCertificates(context: Context): List<String> {
        val certHashes = mutableListOf<String>()
        try {
            val packageInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                context.packageManager.getPackageInfo(
                    context.packageName,
                    PackageManager.GET_SIGNING_CERTIFICATES
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(
                    context.packageName,
                    PackageManager.GET_SIGNATURES
                )
            }

            val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val signingInfo = packageInfo.signingInfo
                if (signingInfo?.hasMultipleSigners() == true) {
                    signingInfo.apkContentsSigners
                } else {
                    signingInfo?.signingCertificateHistory
                }
            } else {
                @Suppress("DEPRECATION")
                packageInfo.signatures
            } ?: return emptyList()

            val md = MessageDigest.getInstance("SHA-256")
            for (sig in signatures) {
                val digest = md.digest(sig.toByteArray())
                val hex = digest.joinToString("") { "%02x".format(it) }
                certHashes.add(hex)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to retrieve signing certificates", e)
        }
        return certHashes
    }

    /**
     * Verifies that at least one of the installed signing certificate SHA-256 hashes
     * matches the set of authorized signing fingerprints.
     */
    fun verifySignature(context: Context, authorizedHashes: Set<String>): Boolean {
        if (authorizedHashes.isEmpty()) return true
        val installedHashes = getInstalledSigningCertificates(context)
        if (installedHashes.isEmpty()) return false
        return installedHashes.any { installed ->
            authorizedHashes.any { auth -> installed.equals(auth, ignoreCase = true) }
        }
    }
}
