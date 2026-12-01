package app.rutina.feature.auth.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.rutina.feature.auth.data.AuthOutcome
import app.rutina.feature.auth.data.AuthRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal sealed interface AuthState {
    data object CheckingSession : AuthState

    data object SignedIn : AuthState

    data class RetrySession(
        val reason: AuthOutcome,
    ) : AuthState

    data class Form(
        val submitting: Boolean = false,
        val message: AuthOutcome? = null,
    ) : AuthState
}

internal class AuthViewModel(
    private val checkSession: suspend () -> AuthOutcome,
    private val signIn: suspend (String, String) -> AuthOutcome,
) : ViewModel() {
    private val mutableState = MutableStateFlow<AuthState>(AuthState.CheckingSession)
    val state: StateFlow<AuthState> = mutableState.asStateFlow()

    init {
        refreshSession()
    }

    fun retrySession() {
        if (mutableState.value is AuthState.RetrySession) refreshSession()
    }

    fun sessionRejected(reason: AuthOutcome) {
        mutableState.value = AuthState.Form(message = reason)
    }

    fun submit(
        email: String,
        password: String,
    ) {
        val form = mutableState.value as? AuthState.Form ?: return
        if (form.submitting || email.isBlank() || password.isEmpty()) return

        mutableState.value = AuthState.Form(submitting = true)
        viewModelScope.launch {
            val result = signIn(email, password)
            if (result == AuthOutcome.SIGNED_IN) {
                refreshSession()
            } else {
                mutableState.value = AuthState.Form(message = result)
            }
        }
    }

    private fun refreshSession() {
        mutableState.value = AuthState.CheckingSession
        viewModelScope.launch {
            val result = checkSession()
            mutableState.value =
                when (result) {
                    AuthOutcome.SIGNED_IN -> AuthState.SignedIn
                    AuthOutcome.NO_SESSION -> AuthState.Form()
                    AuthOutcome.INVALID_SESSION, AuthOutcome.INACTIVE_ACCOUNT -> AuthState.Form(message = result)
                    else -> AuthState.RetrySession(result)
                }
        }
    }

    companion object {
        fun factory(repository: AuthRepository): ViewModelProvider.Factory =
            viewModelFactory {
                initializer { AuthViewModel(repository::checkSession, repository::signIn) }
            }
    }
}
