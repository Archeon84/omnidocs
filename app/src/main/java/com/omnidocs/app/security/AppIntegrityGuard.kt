package com.omnidocs.app.security

import android.content.Context
import android.util.Log

enum class IntegrityViolation(val description: String) {
    NONE("Clean environment"),
    SIGNATURE_MISMATCH("APK signature does not match authorized release certificate"),
    ROOT_COMPROMISED("Device environment is rooted or running custom test firmware"),
    HOOKING_FRAMEWORK_DETECTED("Dynamic binary instrumentation or hooking framework (Frida/Xposed) active"),
    DEBUGGER_ATTACHED("Active debugger or tracer attached to application process")
}

data class IntegrityCheckResult(
    val isValid: Boolean,
    val violation: IntegrityViolation
)

/**
 * Unified gatekeeper evaluating application environment integrity and anti-tamper constraints.
 */
object AppIntegrityGuard {

    private const val TAG = "AppIntegrityGuard"

    @Volatile
    var lastCheckResult: IntegrityCheckResult = IntegrityCheckResult(true, IntegrityViolation.NONE)
        private set

    /**
     * Executes comprehensive integrity checks against signatures, root, hooking, and debuggers.
     *
     * @param context Application context
     * @param authorizedReleaseSignatures Set of authorized release certificate SHA-256 fingerprints.
     *                                    If empty, signature check is skipped (e.g. in development/tests).
     * @param allowRooted When true, logs warning but does not fail integrity check on root.
     */
    fun checkIntegrity(
        context: Context,
        authorizedReleaseSignatures: Set<String> = emptySet(),
        allowRooted: Boolean = true,
        isReleaseBuild: Boolean = false
    ): IntegrityCheckResult {
        // 1. Signature check
        if (authorizedReleaseSignatures.isNotEmpty()) {
            if (!AppSignatureVerifier.verifySignature(context, authorizedReleaseSignatures)) {
                Log.e(TAG, "Integrity check failed: ${IntegrityViolation.SIGNATURE_MISMATCH.description}")
                return IntegrityCheckResult(false, IntegrityViolation.SIGNATURE_MISMATCH).also { lastCheckResult = it }
            }
        }

        // 2. Anti-debugging check (enforced in release mode even when signature set is unconfigured)
        if (AntiDebugGuard.isDebuggerActive(
                context,
                flagDebuggableBuild = isReleaseBuild || authorizedReleaseSignatures.isNotEmpty()
            )
        ) {
            Log.e(TAG, "Integrity check failed: ${IntegrityViolation.DEBUGGER_ATTACHED.description}")
            return IntegrityCheckResult(false, IntegrityViolation.DEBUGGER_ATTACHED).also { lastCheckResult = it }
        }

        // 3. Dynamic hooking detection (Frida / Xposed / LSPosed)
        if (HookingDetection.isHookingDetected()) {
            Log.e(TAG, "Integrity check failed: ${IntegrityViolation.HOOKING_FRAMEWORK_DETECTED.description}")
            return IntegrityCheckResult(false, IntegrityViolation.HOOKING_FRAMEWORK_DETECTED).also { lastCheckResult = it }
        }

        // 4. Root detection
        if (!allowRooted && RootDetection.isDeviceRooted()) {
            Log.e(TAG, "Integrity check failed: ${IntegrityViolation.ROOT_COMPROMISED.description}")
            return IntegrityCheckResult(false, IntegrityViolation.ROOT_COMPROMISED).also { lastCheckResult = it }
        }

        return IntegrityCheckResult(true, IntegrityViolation.NONE).also { lastCheckResult = it }
    }
}
