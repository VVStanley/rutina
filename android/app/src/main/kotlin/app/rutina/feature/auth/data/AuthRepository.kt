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
import java.util.UUID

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

// Recovery opens the same epoch. Each new denial retires all results from the previous one.
internal class PurchaseAccessEpoch

internal class PurchaseHomeAccess(
    val blocked: Boolean = false,
    val epoch: PurchaseAccessEpoch = PurchaseAccessEpoch(),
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
    private val mutablePurchaseHomeAccess = MutableStateFlow(PurchaseHomeAccess())
    val purchaseHomeAccess: StateFlow<PurchaseHomeAccess> = mutablePurchaseHomeAccess.asStateFlow()
    private val mutableHomeGeneration = MutableStateFlow<UUID?>(null)
    val homeGeneration: StateFlow<UUID?> = mutableHomeGeneration.asStateFlow()

    suspend fun signIn(
        email: String,
        password: String,
    ): AuthOutcome =
        withSessionStorage("sign_in", AuthOutcome.UNEXPECTED_FAILURE) {
            when (val response = requestLogin(email, password)) {
                is AuthApiResult.Success -> {
                    synchronized(store) {
                        if (store.save(response.data)) {
                            mutableHomeGeneration.value = null
                            updatePurchaseHomeAccess(PurchaseHomeAccess())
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
            val session = readPurchaseAccess()
            val token = session.token ?: return@withSessionStorage AuthOutcome.NO_SESSION
            when (val response = requestSession(token, ::rejectSession)) {
                is AuthApiResult.Success -> {
                    synchronized(store) {
                        val previousHome = store.read().homeId
                        if (store.confirmHome(token, response.data.accountId, response.data.homeId)) {
                            if (previousHome != null && previousHome != response.data.homeId) {
                                mutableHomeGeneration.value = null
                                updatePurchaseHomeAccess(PurchaseHomeAccess())
                                mutableSessionAccess.value = SessionAccess()
                            }
                            AuthOutcome.SIGNED_IN
                        } else {
                            store.setOfflineAccess(session, false)
                            AuthOutcome.UNEXPECTED_FAILURE
                        }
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
            readPurchaseAccess().takeIf { it.token != null && it.homeId != null }
        }

    private fun readPurchaseAccess(): LocalSession =
        synchronized(store) {
            store.read().also { session ->
                mutableHomeGeneration.value = session.generation
                if (session.purchasesBlocked && !purchaseHomeAccess.value.blocked) {
                    updatePurchaseHomeAccess(PurchaseHomeAccess(blocked = true))
                }
            }
        }

    suspend fun confirmGeneration(
        expected: LocalSession,
        epoch: PurchaseAccessEpoch,
        generation: UUID,
    ): Boolean =
        withSessionStorage("confirm_home_generation", false) {
            synchronized(store) {
                if (purchaseHomeAccess.value.epoch !== epoch || sessionAccess.value.rejection != null) return@synchronized false
                try {
                    store.confirmGeneration(expected, generation)
                } finally {
                    if (readPurchaseAccess().token == null) {
                        mutableSessionAccess.value = SessionAccess(rejection = AuthOutcome.INVALID_SESSION)
                    }
                }
            }
        }

    suspend fun setOfflineAccess(
        expected: LocalSession,
        allowed: Boolean,
        homeAccess: PurchaseHomeAccess,
        includeCategories: Boolean = false,
    ): Boolean =
        withSessionStorage("set_offline_access", false) {
            synchronized(store) {
                if (mutablePurchaseHomeAccess.value !== homeAccess) return@synchronized false
                store.setOfflineAccess(expected, allowed, includeCategories = includeCategories).also { saved ->
                    if (saved && allowed && homeAccess.blocked) updatePurchaseHomeAccess(PurchaseHomeAccess(epoch = homeAccess.epoch))
                }
            }
        }

    suspend fun allowOfflineFamily(
        expected: LocalSession,
        epoch: PurchaseAccessEpoch,
        isCurrentGeneration: () -> Boolean = { true },
    ): Boolean =
        withSessionStorage("allow_offline_family", false) {
            synchronized(store) {
                if (purchaseHomeAccess.value.epoch !== epoch || !isCurrentGeneration()) return@synchronized false
                store.setFamilyOfflineAccess(expected, true)
            }
        }

    suspend fun setTaskOfflineAccess(
        expected: LocalSession,
        epoch: PurchaseAccessEpoch,
        allowed: Boolean,
    ): Boolean =
        withSessionStorage("set_task_offline_access", false) {
            synchronized(store) {
                if (purchaseHomeAccess.value.epoch !== epoch) return@synchronized false
                store.setTaskOfflineAccess(expected, allowed)
            }
        }

    fun denyOfflineFamily(token: String) {
        sessionStorage("deny_offline_family", Unit) {
            synchronized(store) {
                val current = store.read()
                if (current.token == token) store.setFamilyOfflineAccess(current, false)
            }
        }
    }

    fun rejectSession(
        token: String,
        code: ErrorCode,
    ) {
        if (code == ErrorCode.PURCHASE_HOME_NOT_CONFIGURED) {
            sessionStorage("restrict_purchase_cache", Unit) {
                synchronized(store) {
                    val current = store.read()
                    if (current.token == token && current.homeId != null) {
                        // Do not publish old results during the write or acknowledge the block before it is durable.
                        synchronized(purchaseHomeAccess) {
                            try {
                                store.setOfflineAccess(current, false, purchasesBlocked = true)
                            } finally {
                                mutablePurchaseHomeAccess.value = PurchaseHomeAccess(blocked = true)
                            }
                        }
                    }
                }
            }
            return
        }
        val reason =
            when (code) {
                ErrorCode.AUTH_INVALID_SESSION -> AuthOutcome.INVALID_SESSION
                ErrorCode.AUTH_INACTIVE_ACCOUNT -> AuthOutcome.INACTIVE_ACCOUNT
                else -> return
            }
        // Called synchronously on the HTTP I/O dispatcher before the result can be lost to cancellation.
        sessionStorage("invalidate_token", Unit) {
            store.invalidate(token) {
                mutableHomeGeneration.value = null
                updatePurchaseHomeAccess(PurchaseHomeAccess())
                mutableSessionAccess.value = SessionAccess(rejection = reason)
            }
        }
    }

    private fun updatePurchaseHomeAccess(access: PurchaseHomeAccess) {
        synchronized(purchaseHomeAccess) { mutablePurchaseHomeAccess.value = access }
    }

    private fun unavailableSession(token: String): AuthOutcome {
        val current = store.read()
        val hasOfflineAccess =
            current.offlineAllowed || current.familyOfflineAllowed || current.categoryOfflineAllowed ||
                current.taskOfflineAllowed
        return if (current.token == token && hasOfflineAccess) {
            AuthOutcome.SIGNED_IN
        } else {
            AuthOutcome.SERVER_UNAVAILABLE
        }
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
