package com.omnidocs.app

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.fragment.app.FragmentActivity
import com.omnidocs.app.security.BiometricAuthManager
import com.omnidocs.app.security.SecurityPreferences
import com.omnidocs.app.ui.navigation.NotesNavHost
import com.omnidocs.app.ui.navigation.Screen
import com.omnidocs.app.ui.screens.security.AppLockScreen
import com.omnidocs.app.ui.screens.welcome.OnboardingPreferences
import com.omnidocs.app.ui.theme.NotesAppTheme
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/**
 * Payload extracted from an incoming `ACTION_SEND` or `ACTION_SEND_MULTIPLE` intent.
 */
data class ShareIntentPayload(
    val sharedText: String? = null,
    val sharedTitle: String? = null,
    val sharedUris: List<Uri> = emptyList(),
    val mimeType: String? = null
)

/**
 * Process-scoped ViewModel retaining App Lock unlock status and background timestamp
 * across configuration changes (e.g., screen rotation), while clearing on process death.
 */
class LockSessionViewModel : androidx.lifecycle.ViewModel() {
    val isUnlocked = mutableStateOf(false)
    var lastBackgroundTimestamp: Long = 0L
}

@AndroidEntryPoint
class MainActivity : FragmentActivity() {

    @Inject
    lateinit var biometricAuthManager: BiometricAuthManager

    @Inject
    lateinit var securityPreferences: SecurityPreferences

    @Inject
    lateinit var onboardingPreferences: OnboardingPreferences

    @Inject
    lateinit var ragAnswerCache: com.omnidocs.app.agent.RagAnswerCache

    private val lockSessionViewModel: LockSessionViewModel by lazy {
        androidx.lifecycle.ViewModelProvider(this)[LockSessionViewModel::class.java]
    }
    private val isUnlocked get() = lockSessionViewModel.isUnlocked
    private var authErrorMessage = mutableStateOf<String?>(null)
    private var lastBackgroundTimestamp: Long
        get() = lockSessionViewModel.lastBackgroundTimestamp
        set(value) { lockSessionViewModel.lastBackgroundTimestamp = value }
    private val lockGracePeriodMs = 15_000L

    private var pendingQuickAction = mutableStateOf<String?>(null)
    private var pendingSharePayload = mutableStateOf<ShareIntentPayload?>(null)

    private val notificationPermissionLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { _ -> }

    private val deviceCredentialLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            isUnlocked.value = true
            authErrorMessage.value = null
        } else {
            authErrorMessage.value = "Device credential verification cancelled"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        // Protect note contents and encrypted workspace from screen recording
        // and caching in Android recent apps switcher snapshots.
        window.setFlags(
            android.view.WindowManager.LayoutParams.FLAG_SECURE,
            android.view.WindowManager.LayoutParams.FLAG_SECURE
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (androidx.core.content.ContextCompat.checkSelfPermission(
                    this,
                    android.Manifest.permission.POST_NOTIFICATIONS
                ) != android.content.pm.PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        if (savedInstanceState == null) {
            parseIncomingIntent(intent)
        }

        setContent {
            val appLockEnabled by securityPreferences.isAppLockEnabled.collectAsState()
            val hasCompletedOnboarding by onboardingPreferences.hasCompletedOnboarding.collectAsState()
            val unlocked by isUnlocked
            val errorMsg by authErrorMessage
            val quickAction by pendingQuickAction
            val sharePayload by pendingSharePayload

            val isReleaseBuild = remember {
                (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) == 0
            }
            val integrityResult = remember {
                com.omnidocs.app.security.AppIntegrityGuard.lastCheckResult
            }

            LaunchedEffect(appLockEnabled) {
                if ((!isReleaseBuild || integrityResult.isValid) &&
                    appLockEnabled && !unlocked && biometricAuthManager.canAuthenticate()
                ) {
                    triggerBiometricAuth()
                }
            }

            NotesAppTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    androidx.compose.foundation.layout.Box(modifier = Modifier.fillMaxSize()) {
                        if (isReleaseBuild && !integrityResult.isValid) {
                            AppLockScreen(
                                onUnlockClick = { finishAffinity() },
                                errorMessage = "Security check failed: ${integrityResult.violation.description}. App access is blocked."
                            )
                        } else if (!appLockEnabled || unlocked) {
                            val startDestination = remember {
                                if (onboardingPreferences.hasCompletedOnboarding.value ||
                                    pendingQuickAction.value != null ||
                                    pendingSharePayload.value != null
                                ) {
                                    Screen.Home.route
                                } else {
                                    Screen.Welcome.route
                                }
                            }
                            NotesNavHost(
                                startDestination = startDestination,
                                pendingQuickAction = quickAction,
                                onConsumeQuickAction = { pendingQuickAction.value = null },
                                pendingSharePayload = sharePayload,
                                onConsumeSharePayload = { pendingSharePayload.value = null }
                            )
                        } else {
                            AppLockScreen(
                                onUnlockClick = { triggerBiometricAuth() },
                                errorMessage = errorMsg
                            )
                        }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        parseIncomingIntent(intent)
    }

    private fun parseIncomingIntent(intent: Intent?) {
        if (intent == null) return
        when (intent.action) {
            Intent.ACTION_VIEW -> {
                val data = intent.data ?: return
                if (data.scheme == "omnidocs") {
                    val validatedAction = parseOmnidocsDeepLink(data.host, data.lastPathSegment)
                    if (validatedAction != null) {
                        pendingQuickAction.value = validatedAction
                    }
                }
            }
            Intent.ACTION_SEND -> {
                val text = intent.getStringExtra(Intent.EXTRA_TEXT)
                val subject = intent.getStringExtra(Intent.EXTRA_SUBJECT)
                    ?: intent.getStringExtra(Intent.EXTRA_TITLE)
                val streamUri: Uri? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }?.takeIf {
                    com.omnidocs.app.security.IncomingUriValidator.isSafeIncomingShareUri(this, it)
                }
                if (!text.isNullOrBlank() || streamUri != null) {
                    pendingSharePayload.value = ShareIntentPayload(
                        sharedText = text,
                        sharedTitle = subject,
                        sharedUris = listOfNotNull(streamUri),
                        mimeType = intent.type
                    )
                }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val uris: List<Uri> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java) ?: emptyList()
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM) ?: emptyList()
                }.filter {
                    com.omnidocs.app.security.IncomingUriValidator.isSafeIncomingShareUri(this, it)
                }
                val subject = intent.getStringExtra(Intent.EXTRA_SUBJECT)
                    ?: intent.getStringExtra(Intent.EXTRA_TITLE)
                if (uris.isNotEmpty()) {
                    pendingSharePayload.value = ShareIntentPayload(
                        sharedText = intent.getStringExtra(Intent.EXTRA_TEXT),
                        sharedTitle = subject,
                        sharedUris = uris,
                        mimeType = intent.type
                    )
                }
            }
        }
    }

    private fun triggerBiometricAuth() {
        authErrorMessage.value = null
        if (!biometricAuthManager.canAuthenticate()) {
            val keyguardManager = getSystemService(android.content.Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager
            if (keyguardManager?.isDeviceSecure == true) {
                @Suppress("DEPRECATION")
                val confirmIntent = keyguardManager.createConfirmDeviceCredentialIntent(
                    "Unlock OmniDocs",
                    "Verify your device credentials to access your private notes"
                )
                if (confirmIntent != null) {
                    deviceCredentialLauncher.launch(confirmIntent)
                    return
                }
            }
            // Fail closed: never bypass App Lock when appLockEnabled is true and
            // device credentials are unavailable.
            authErrorMessage.value = "Device screen lock or biometrics required to unlock OmniDocs"
            return
        }
        biometricAuthManager.authenticate(
            activity = this,
            onSuccess = {
                isUnlocked.value = true
                authErrorMessage.value = null
            },
            onError = { error ->
                authErrorMessage.value = error
            }
        )
    }

    override fun onStop() {
        super.onStop()
        lastBackgroundTimestamp = System.currentTimeMillis()
        if (securityPreferences.isAppLockEnabled.value) {
            ragAnswerCache.invalidateAll()
        }
    }

    override fun onResume() {
        super.onResume()
        com.omnidocs.app.widget.OmniDocsWidgetManager.notifyDataChanged(this)
        if (securityPreferences.isAppLockEnabled.value) {
            val now = System.currentTimeMillis()
            if (lastBackgroundTimestamp > 0L && (now - lastBackgroundTimestamp > lockGracePeriodMs)) {
                isUnlocked.value = false
                ragAnswerCache.invalidateAll()
            }
            if (!isUnlocked.value && biometricAuthManager.canAuthenticate()) {
                triggerBiometricAuth()
            }
        }
    }

    companion object {
        private val ALLOWED_QUICK_ACTIONS = setOf(
            "new_note", "voice_capture", "ocr_scan", "ask", "study", "tasks", "home"
        )
        private val SAFE_NOTE_ID_REGEX = Regex("^[a-zA-Z0-9_-]{1,128}$")

        /**
         * Validates `omnidocs://` deep-link host and path segment against strict allowlists.
         */
        internal fun parseOmnidocsDeepLink(host: String?, lastPathSegment: String?): String? {
            val segment = lastPathSegment?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return when (host) {
                "quick_action" -> if (segment in ALLOWED_QUICK_ACTIONS) segment else null
                "note" -> if (SAFE_NOTE_ID_REGEX.matches(segment)) "open_note:$segment" else null
                else -> null
            }
        }
    }
}
