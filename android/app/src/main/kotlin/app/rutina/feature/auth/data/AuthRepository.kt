package app.rutina.feature.auth.data

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.ProviderException

private const val LOG_TAG = "RutinaAuth"

internal enum class AuthOutcome {
    SIGNED_IN,
    NO_SESSION,
    INVALID_SESSION,
    INVALID_CREDENTIALS,
    INACTIVE_ACCOUNT,
    RATE_LIMITED,
    DIFFERENT_ACCOUNT,
    SERVER_UNAVAILABLE,
    UNEXPECTED_FAILURE,
}

internal class AuthRepository(
    private val requestLogin: suspend (String, String) -> AuthApiResult<LoginResponse>,
    private val requestSession: suspend (String) -> AuthApiResult<SessionResponse>,
    private val store: SessionStore,
    private val logError: (String) -> Unit,
) {
    constructor(api: AuthApiClient, store: SessionStore) : this(api::login, api::session, store, { Log.e(LOG_TAG, it) })

    suspend fun signIn(
        email: String,
        password: String,
    ): AuthOutcome =
        withSessionStorage("sign_in") {
            when (val response = requestLogin(email, password)) {
                is AuthApiResult.Success -> {
                    if (store.save(response.data)) AuthOutcome.SIGNED_IN else AuthOutcome.DIFFERENT_ACCOUNT
                }

                is AuthApiResult.Rejected -> {
                    response.error.toOutcome()
                }

                AuthApiResult.Unavailable -> {
                    AuthOutcome.SERVER_UNAVAILABLE
                }

                AuthApiResult.UnexpectedResponse -> {
                    AuthOutcome.UNEXPECTED_FAILURE
                }
            }
        }

    suspend fun checkSession(): AuthOutcome =
        withSessionStorage("check_session") {
            val session = store.read()
            val token = session.token ?: return@withSessionStorage AuthOutcome.NO_SESSION
            when (val response = requestSession(token)) {
                is AuthApiResult.Success -> {
                    if (response.data.accountId == session.accountId) {
                        AuthOutcome.SIGNED_IN
                    } else {
                        AuthOutcome.UNEXPECTED_FAILURE
                    }
                }

                is AuthApiResult.Rejected -> {
                    if (response.error == AuthApiError.INVALID_SESSION) store.invalidate(token)
                    response.error.toOutcome()
                }

                AuthApiResult.Unavailable -> {
                    AuthOutcome.SERVER_UNAVAILABLE
                }

                AuthApiResult.UnexpectedResponse -> {
                    AuthOutcome.UNEXPECTED_FAILURE
                }
            }
        }

    private suspend fun withSessionStorage(
        operation: String,
        action: suspend () -> AuthOutcome,
    ): AuthOutcome =
        withContext(Dispatchers.IO) {
            try {
                action()
            } catch (error: IOException) {
                storageFailure(operation, error)
            } catch (error: GeneralSecurityException) {
                storageFailure(operation, error)
            } catch (error: ProviderException) {
                storageFailure(operation, error)
            }
        }

    private fun storageFailure(
        operation: String,
        error: Exception,
    ): AuthOutcome {
        logError("event=auth_storage_failed operation=$operation exception_type=${error.javaClass.simpleName}")
        return AuthOutcome.UNEXPECTED_FAILURE
    }
}

private fun AuthApiError.toOutcome(): AuthOutcome =
    when (this) {
        AuthApiError.INVALID_CREDENTIALS -> AuthOutcome.INVALID_CREDENTIALS
        AuthApiError.INVALID_SESSION -> AuthOutcome.INVALID_SESSION
        AuthApiError.INACTIVE_ACCOUNT -> AuthOutcome.INACTIVE_ACCOUNT
        AuthApiError.RATE_LIMITED -> AuthOutcome.RATE_LIMITED
        AuthApiError.DATABASE_UNAVAILABLE -> AuthOutcome.SERVER_UNAVAILABLE
        AuthApiError.INTERNAL_ERROR, AuthApiError.INVALID_REQUEST -> AuthOutcome.UNEXPECTED_FAILURE
    }
