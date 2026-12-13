package com.droiddeck.launcher.gameport.feature.auth

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): feature/auth/app/gameport/feature/auth/AuthViewModel.kt

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.droiddeck.launcher.gameport.core.model.AuthState
import com.droiddeck.launcher.gameport.core.steam.SteamAuthRepository
import com.droiddeck.launcher.gameport.di.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

@HiltViewModel
class AuthViewModel @Inject constructor(
    private val repository: SteamAuthRepository,
) : ViewModel() {
    val authState: StateFlow<AuthState> = repository.authState

    fun onSignInClicked() {
        viewModelScope.launch { repository.beginQrSignIn() }
    }

    fun onPasswordSignIn(accountName: String, password: String) {
        viewModelScope.launch { repository.beginCredentialsSignIn(accountName, password) }
    }

    fun onGuardCode(code: String) {
        repository.submitGuardCode(code)
    }

    fun onRetryClicked() {
        repository.resetSignIn()
    }

    fun onCancelClicked() {
        repository.cancelSignIn()
    }
}
