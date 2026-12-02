package app.rutina.feature.auth.data

import android.util.Log
import app.rutina.core.network.ErrorCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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

// Each instance identifies the purchase operations allowed under one local session.
internal class SessionAccess(
    val rejection: AuthOutcome? = null,
)

internal class AuthRepository(
    private val requestLogin: suspend (String, String) -> AuthApiResult<LoginResponse>,
    private val requestSession: suspend (String, (String, ErrorCode) -> Unit) -> AuthApiResult<SessionResponse>,
    private val store: SessionStore,
    private val logError: (String) -> Unit,
) {
    constructor(api: AuthApiClient, store: SessionStore) : this(api::login, api::session, store, { Log.e(LOG_TAG, it) })

    private val mutableSessionAccess = MutableStateFlow(SessionAccess())
    val sessionAccess: StateFlow<SessionAccess> = mutableSessionAccess.asStateFlow()

    suspend fun signIn(
        email: String,
        password: String,
    ): AuthOutcome =
        withSessionStorage("sign_in", AuthOutcome.UNEXPECTED_FAILURE) {
            when (val response = requestLogin(email, password)) {
                is AuthApiResult.Success -> {
                    synchronized(store) {
                        if (store.save(response.data)) {
                            mutableSessionAccess.value = SessionAccess()
                            AuthOutcome.SIGNED_IN
                        } else {
                            AuthOutcome.DIFFERENT_ACCOUNT
                        }
                    }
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
        withSessionStorage("check_session", AuthOutcome.UNEXPECTED_FAILURE) {
            val session = store.read()
            val token = session.token ?: return@withSessionStorage AuthOutcome.NO_SESSION
            when (val response = requestSession(token, ::rejectSession)) {
                is AuthApiResult.Success -> {
                    if (store.confirmHome(token, response.data.accountId, response.data.homeId)) {
                        AuthOutcome.SIGNED_IN
                    } else {
                        store.setOfflineAccess(session, false)
                        AuthOutcome.UNEXPECTED_FAILURE
                    }
                }

                is AuthApiResult.Rejected -> {
                    if (response.error == AuthApiError.DATABASE_UNAVAILABLE) {
                        unavailableSession(token)
                    } else {
                        response.error.toOutcome()
                    }
                }

                AuthApiResult.Unavailable -> {
                    unavailableSession(token)
                }

                AuthApiResult.UnexpectedResponse -> {
                    AuthOutcome.UNEXPECTED_FAILURE
                }
            }
        }

    suspend fun recheckSession(token: String) {
        requestSession(token, ::rejectSession)
    }

    suspend fun storedToken(): String? = withSessionStorage("read_token", null) { store.read().token }

    suspend fun purchaseSession(): LocalSession? =
        withSessionStorage("read_purchase_access", null) {
            store.read().takeIf { it.token != null && it.homeId != null }
        }

    suspend fun setOfflineAccess(
        expected: LocalSession,
        allowed: Boolean,
    ): Boolean = withSessionStorage("set_offline_access", false) { store.setOfflineAccess(expected, allowed) }

    fun rejectSession(
        token: String,
        code: ErrorCode,
    ) {
        val reason =
            when (code) {
                ErrorCode.AUTH_INVALID_SESSION -> AuthOutcome.INVALID_SESSION
                ErrorCode.AUTH_INACTIVE_ACCOUNT -> AuthOutcome.INACTIVE_ACCOUNT
                else -> return
            }
        // Called synchronously on the HTTP I/O dispatcher before the result can be lost to cancellation.
        sessionStorage("invalidate_token", Unit) {
            store.invalidate(token) {
                mutableSessionAccess.value = SessionAccess(rejection = reason)
            }
        }
    }

    private fun unavailableSession(token: String): AuthOutcome {
        val current = store.read()
        return if (current.token == token && current.offlineAllowed) AuthOutcome.SIGNED_IN else AuthOutcome.SERVER_UNAVAILABLE
    }

    private suspend fun <Result> withSessionStorage(
        operation: String,
        onFailure: Result,
        action: suspend () -> Result,
    ): Result = withContext(Dispatchers.IO) { sessionStorage(operation, onFailure) { action() } }

    private inline fun <Result> sessionStorage(
        operation: String,
        onFailure: Result,
        action: () -> Result,
    ): Result =
        try {
            action()
        } catch (error: IOException) {
            storageFailure(operation, error)
            onFailure
        } catch (error: GeneralSecurityException) {
            storageFailure(operation, error)
            onFailure
        } catch (error: ProviderException) {
            storageFailure(operation, error)
            onFailure
        }

    private fun storageFailure(
        operation: String,
        error: Exception,
    ) {
        logError("event=auth_storage_failed operation=$operation exception_type=${error.javaClass.simpleName}")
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
