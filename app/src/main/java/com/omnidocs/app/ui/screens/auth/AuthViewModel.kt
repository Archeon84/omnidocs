package com.omnidocs.app.ui.screens.auth

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.ApiException
import com.omnidocs.app.data.remote.DriveService
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import javax.inject.Inject

@HiltViewModel
class AuthViewModel @Inject constructor(
    private val driveService: DriveService,
    @ApplicationContext private val context: Context
) : ViewModel() {

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private val _authSuccess = MutableSharedFlow<Unit>()
    val authSuccess: SharedFlow<Unit> = _authSuccess.asSharedFlow()

    private val _resolutionIntent = MutableSharedFlow<PendingIntent>()
    val resolutionIntent: SharedFlow<PendingIntent> = _resolutionIntent.asSharedFlow()

    fun startGoogleSignIn() {
        viewModelScope.launch {
            _isLoading.value = true
            _error.value = null
            try {
                val client = Identity.getAuthorizationClient(context)
                val result = client.authorize(DriveService.createAuthorizationRequest()).await()
                val pendingIntent = result.pendingIntent
                if (result.hasResolution() && pendingIntent != null) {
                    _resolutionIntent.emit(pendingIntent)
                } else if (result.accessToken != null) {
                    driveService.markSignedIn(result.accessToken)
                    _authSuccess.emit(Unit)
                    _isLoading.value = false
                } else {
                    _error.value = "Google Drive authorization did not return a token"
                    _isLoading.value = false
                }
            } catch (e: ApiException) {
                _error.value = "Google sign in failed with code: ${e.statusCode}"
                _isLoading.value = false
            } catch (e: Exception) {
                _error.value = "Google sign in error: ${e.message}"
                _isLoading.value = false
            }
        }
    }

    fun handleGoogleSignInResult(data: Intent?) {
        viewModelScope.launch {
            _isLoading.value = true
            _error.value = null
            try {
                val result = Identity.getAuthorizationClient(context)
                    .getAuthorizationResultFromIntent(data)
                if (result.accessToken != null) {
                    driveService.markSignedIn(result.accessToken)
                    _authSuccess.emit(Unit)
                    _isLoading.value = false
                } else {
                    _error.value = "Google sign in failed: No access token"
                    _isLoading.value = false
                }
            } catch (e: ApiException) {
                _error.value = "Google sign in failed with code: ${e.statusCode}"
                _isLoading.value = false
            } catch (e: Exception) {
                _error.value = "Google sign in error: ${e.message}"
                _isLoading.value = false
            }
        }
    }

    fun cancelPendingSignIn() {
        _isLoading.value = false
    }

    fun signOut() {
        driveService.signOut()
    }
}
