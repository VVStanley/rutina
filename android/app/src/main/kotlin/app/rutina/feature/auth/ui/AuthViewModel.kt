package app.rutina.feature.auth.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.rutina.feature.auth.data.AuthOutcome
import app.rutina.feature.auth.data.AuthRepository
import app.rutina.feature.auth.data.SessionAccess
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
    private val sessionAccess: StateFlow<SessionAccess>,
) : ViewModel() {
    private val mutableState = MutableStateFlow<AuthState>(AuthState.CheckingSession)
    val state: StateFlow<AuthState> = mutableState.asStateFlow()
    private var sessionCheckJob: Job? = null

    init {
        refreshSession()
        viewModelScope.launch {
            sessionAccess.collect {
                val reason = it.rejection
                if (reason != null && mutableState.value !is AuthState.Form) {
                    sessionCheckJob?.cancel()
                    mutableState.value = AuthState.Form(message = reason)
                }
            }
        }
    }

    fun retrySession() {
        if (mutableState.value is AuthState.RetrySession) refreshSession()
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
        sessionCheckJob =
            viewModelScope.launch {
                val expected = sessionAccess.value
                val result = checkSession()
                currentCoroutineContext().ensureActive()
                val current = sessionAccess.value
                if (current !== expected && current.rejection == null) {
                    refreshSession()
                    return@launch
                }
                val outcome = current.rejection ?: result
                mutableState.value =
                    when (outcome) {
                        AuthOutcome.SIGNED_IN -> AuthState.SignedIn
                        AuthOutcome.NO_SESSION -> AuthState.Form()
                        AuthOutcome.INVALID_SESSION, AuthOutcome.INACTIVE_ACCOUNT -> AuthState.Form(message = outcome)
                        else -> AuthState.RetrySession(outcome)
                    }
            }
    }

    companion object {
        fun factory(repository: AuthRepository): ViewModelProvider.Factory =
            viewModelFactory {
                initializer { AuthViewModel(repository::checkSession, repository::signIn, repository.sessionAccess) }
            }
    }
}
