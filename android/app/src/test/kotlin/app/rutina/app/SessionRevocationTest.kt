package app.rutina.app

import androidx.lifecycle.viewModelScope
import app.rutina.core.network.ApiClient
import app.rutina.core.network.ErrorCode
import app.rutina.feature.auth.data.AccountRole
import app.rutina.feature.auth.data.AuthApiClient
import app.rutina.feature.auth.data.AuthApiResult
import app.rutina.feature.auth.data.AuthOutcome
import app.rutina.feature.auth.data.AuthRepository
import app.rutina.feature.auth.data.LocalSession
import app.rutina.feature.auth.data.LoginResponse
import app.rutina.feature.auth.data.SessionResponse
import app.rutina.feature.auth.data.SessionStore
import app.rutina.feature.auth.data.replaceSessionFile
import app.rutina.feature.auth.ui.AuthState
import app.rutina.feature.auth.ui.AuthViewModel
import app.rutina.feature.purchases.data.Purchase
import app.rutina.feature.purchases.data.PurchaseApi
import app.rutina.feature.purchases.data.PurchaseCache
import app.rutina.feature.purchases.data.PurchaseCacheException
import app.rutina.feature.purchases.data.PurchaseCachePosition
import app.rutina.feature.purchases.data.PurchaseMonthRange
import app.rutina.feature.purchases.data.PurchaseOption
import app.rutina.feature.purchases.data.PurchaseOwner
import app.rutina.feature.purchases.data.PurchaseRemote
import app.rutina.feature.purchases.data.PurchaseRepository
import app.rutina.feature.purchases.data.PurchaseResult
import app.rutina.feature.purchases.data.PurchaseSnapshot
import app.rutina.feature.purchases.data.PurchaseSyncMonth
import app.rutina.feature.purchases.data.PurchaseSyncRequest
import app.rutina.feature.purchases.data.PurchaseSyncResponse
import app.rutina.feature.purchases.data.recentPurchaseMonths
import app.rutina.feature.purchases.ui.PurchaseState
import app.rutina.feature.purchases.ui.PurchaseViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.HttpURLConnection
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.spec.SecretKeySpec

@OptIn(ExperimentalCoroutinesApi::class)
class SessionRevocationTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val modelScopes = mutableListOf<CoroutineScope>()
    private val key = SecretKeySpec(ByteArray(32) { 5 }, "AES")
    private val file get() = folder.root.toPath().resolve("session")

    @Before
    fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher())
    }

    @After
    fun tearDown() =
        runTest {
            try {
                modelScopes.forEach { it.coroutineContext.job.cancelAndJoin() }
            } finally {
                Dispatchers.resetMain()
            }
        }

    @Test
    fun closingFormAfterRecognizingExpiredSessionStillRevokesAccess() =
        runTest {
            assertFormRevocation(ErrorCode.AUTH_INVALID_SESSION, AuthOutcome.INVALID_SESSION, pauseAfterWrite = false)
        }

    @Test
    fun closingFormAfterWritingRevocationStillClosesFamilyScreens() =
        runTest {
            assertFormRevocation(ErrorCode.AUTH_INACTIVE_ACCOUNT, AuthOutcome.INACTIVE_ACCOUNT, pauseAfterWrite = true)
        }

    @Test
    fun cancelingSessionCheckAfterParsingRejectionStillRevokesAccess() =
        runTest {
            val barrier = ResponseBarrier()
            val store = sessionStore()
            allowOfflineReading(store)
            val api = client(ErrorCode.AUTH_INVALID_SESSION, onDisconnect = barrier::pause)
            val auth = authRepository(store, AuthApiClient(api))
            val check = launch { auth.checkSession() }

            try {
                barrier.reached.await()
                check.cancel()
            } finally {
                barrier.release.countDown()
            }
            check.join()

            assertEquals(AuthOutcome.INVALID_SESSION, auth.sessionAccess.value.rejection)
            assertEquals(AuthOutcome.NO_SESSION, authRepository(sessionStore()).checkSession())
        }

    @Test
    fun restartedSessionAllowsPurchaseRequestsOnlyAfterApplyingFullSnapshots() =
        runTest {
            val store = sessionStore()
            allowOfflineReading(store)
            authRepository(store).rejectSession(TOKEN, ErrorCode.PURCHASE_HOME_NOT_CONFIGURED)
            val auth =
                AuthRepository(
                    { _, _ -> error("Unexpected login") },
                    { _, _ -> AuthApiResult.Success(SessionResponse(ACCOUNT_ID, HOME_ID, AccountRole.ADMINISTRATOR, Instant.MAX)) },
                    sessionStore(),
                    { error(it) },
                )
            assertEquals(AuthOutcome.SIGNED_IN, auth.checkSession())
            val api =
                PurchaseApi(
                    ApiClient("http://session.test") { error("Unexpected HTTP request") },
                    auth::storedToken,
                    auth::recheckSession,
                ) { token, code ->
                    auth.rejectSession(token, code)
                }
            val submission = UUID(0L, 1L)
            var serverAvailable = false
            val remote =
                object : PurchaseRemote by api {
                    override suspend fun sync(sync: PurchaseSyncRequest): PurchaseResult<PurchaseSyncResponse> {
                        assertTrue(sync.cursors.isEmpty())
                        if (!serverAvailable) return PurchaseResult.Unavailable
                        val month = YearMonth.of(2026, 11)
                        return PurchaseResult.Success(
                            PurchaseSyncResponse(
                                HOME_ID,
                                month,
                                UUID(0L, 2L),
                                0,
                                checkNotNull(SNAPSHOT.refreshedAt),
                                recentPurchaseMonths(month).map { PurchaseSyncMonth(it, true, emptyList(), emptyList()) },
                            ),
                        )
                    }

                    override suspend fun issueSubmission(): PurchaseResult<UUID> = PurchaseResult.Success(submission)
                }
            val cache = OfflineCache { assertTrue(auth.purchaseHomeAccess.value.blocked) }
            val purchases =
                PurchaseRepository(
                    remote,
                    cache,
                    auth::purchaseSession,
                    auth::setOfflineAccess,
                    { error(it) },
                    auth.purchaseHomeAccess,
                    auth.homeGeneration,
                    auth::confirmGeneration,
                )
            val denied = PurchaseResult.Rejected(ErrorCode.PURCHASE_HOME_NOT_CONFIGURED)
            purchases.form { assertEquals(denied, it) }
            assertEquals(denied, purchases.issueSubmission(auth.purchaseHomeAccess.value))
            purchases.refresh(loadCached = true, onCached = { error("Previously denied cache") }) {
                assertEquals(PurchaseResult.Unavailable, it.result)
            }
            assertTrue(auth.purchaseHomeAccess.value.blocked)

            serverAvailable = true
            purchases.refresh(loadCached = false, onCached = {}) { assertTrue(it.result is PurchaseResult.Success) }
            assertEquals(PurchaseResult.Success(submission), purchases.issueSubmission(auth.purchaseHomeAccess.value))
            assertEquals(
                LocalSession(ACCOUNT_ID, TOKEN, HOME_ID, offlineAllowed = true, generation = UUID(0, 2)),
                sessionStore().read(),
            )
        }

    @Test
    fun purchaseExchangeClosesTasksBeforeItsCacheWriteAndAfterRestart() =
        runTest {
            val store = sessionStore()
            allowOfflineReading(store)
            val auth = authRepository(store)
            val first = UUID(0, 1)
            val second = UUID(0, 2)
            val epoch = auth.purchaseHomeAccess.value.epoch
            assertTrue(auth.confirmGeneration(checkNotNull(auth.purchaseSession()), epoch, first))
            val current = checkNotNull(auth.purchaseSession())
            assertTrue(auth.setTaskOfflineAccess(current, epoch, true))
            assertTrue(auth.setOfflineAccess(current, true, auth.purchaseHomeAccess.value, includeCategories = true))
            assertTrue(auth.allowOfflineFamily(current, epoch))
            val api =
                PurchaseApi(
                    ApiClient("http://session.test") { error("Unexpected HTTP request") },
                    auth::storedToken,
                    auth::recheckSession,
                    auth::rejectSession,
                )
            val remote =
                object : PurchaseRemote by api {
                    override suspend fun sync(sync: PurchaseSyncRequest): PurchaseResult<PurchaseSyncResponse> {
                        val month = YearMonth.of(2026, 11)
                        return PurchaseResult.Success(
                            PurchaseSyncResponse(
                                HOME_ID,
                                month,
                                second,
                                0,
                                checkNotNull(SNAPSHOT.refreshedAt),
                                recentPurchaseMonths(month).map { PurchaseSyncMonth(it, true, emptyList(), emptyList()) },
                            ),
                        )
                    }
                }
            val cache =
                OfflineCache(SNAPSHOT.copy(position = SNAPSHOT.position.copy(generation = first))) {
                    assertEquals(second, auth.homeGeneration.value)
                    assertFalse(sessionStore().read().taskOfflineAllowed)
                    throw PurchaseCacheException(IllegalStateException("test cache failure"))
                }
            val purchases =
                PurchaseRepository(
                    remote,
                    cache,
                    auth::purchaseSession,
                    auth::setOfflineAccess,
                    { assertTrue("operation=apply" in it) },
                    auth.purchaseHomeAccess,
                    auth.homeGeneration,
                    auth::confirmGeneration,
                )
            purchases.refresh(loadCached = false, onCached = {}) { assertEquals(PurchaseResult.Unavailable, it.result) }
            assertEquals(
                LocalSession(ACCOUNT_ID, TOKEN, HOME_ID, generation = second),
                authRepository(sessionStore()).purchaseSession(),
            )
        }

    private suspend fun assertFormRevocation(
        code: ErrorCode,
        reason: AuthOutcome,
        pauseAfterWrite: Boolean,
    ) {
        val barrier = ResponseBarrier()
        var pauseWrite = false
        val store = sessionStore { if (pauseWrite) barrier.pause() }
        allowOfflineReading(store)
        val auth = authRepository(store)
        val authUi = AuthViewModel(auth::checkSession, auth::signIn, auth.sessionAccess).also { modelScopes += it.viewModelScope }
        authUi.state.first { it == AuthState.SignedIn }

        val api =
            PurchaseApi(client(code), auth::storedToken, auth::recheckSession) { token, error ->
                if (!pauseAfterWrite) barrier.pause()
                auth.rejectSession(token, error)
            }
        val remote =
            object : PurchaseRemote by api {
                override suspend fun sync(sync: PurchaseSyncRequest): PurchaseResult<PurchaseSyncResponse> = PurchaseResult.Unavailable
            }
        val cache = OfflineCache()
        val purchases =
            PurchaseRepository(
                remote,
                cache,
                auth::purchaseSession,
                auth::setOfflineAccess,
                { error(it) },
                auth.purchaseHomeAccess,
                auth.homeGeneration,
                auth::confirmGeneration,
            )
        val purchaseUi = PurchaseViewModel(purchases, auth.sessionAccess).also { modelScopes += it.viewModelScope }
        purchaseUi.refresh()
        purchaseUi.state.first { it.refreshFailed }
        assertEquals(SNAPSHOT.purchases, purchaseUi.state.value.purchases)

        pauseWrite = pauseAfterWrite
        try {
            purchaseUi.openForm()
            barrier.reached.await()
            purchaseUi.closeForm()
        } finally {
            barrier.release.countDown()
        }

        authUi.state.first { it == AuthState.Form(message = reason) }
        purchaseUi.state.first { it == PurchaseState() }
        assertEquals(LocalSession(accountId = ACCOUNT_ID), sessionStore().read())
        assertEquals(AuthOutcome.NO_SESSION, authRepository(sessionStore()).checkSession())
        assertEquals(SNAPSHOT, cache.read(PurchaseOwner(ACCOUNT_ID, HOME_ID)))
    }

    private fun sessionStore(onWrite: () -> Unit = {}): SessionStore =
        SessionStore(file, { key }, { key }, { error("Unexpected key removal") }) { path, write ->
            replaceSessionFile(path, write)
            onWrite()
        }

    private fun allowOfflineReading(store: SessionStore) {
        assertTrue(store.save(LoginResponse(ACCOUNT_ID, TOKEN)))
        assertTrue(store.confirmHome(TOKEN, ACCOUNT_ID, HOME_ID))
        assertTrue(store.setOfflineAccess(store.read(), true))
    }

    private fun authRepository(
        store: SessionStore,
        api: AuthApiClient? = null,
    ): AuthRepository =
        AuthRepository(
            { _, _ -> error("Unexpected login") },
            if (api == null) {
                { _, _ -> AuthApiResult.Unavailable }
            } else {
                api::session
            },
            store,
            { error(it) },
        )

    private fun client(
        code: ErrorCode,
        onDisconnect: () -> Unit = {},
    ): ApiClient =
        ApiClient("http://session.test") { uri ->
            object : HttpURLConnection(uri.toURL()) {
                override fun connect() = Unit

                override fun usingProxy(): Boolean = false

                override fun disconnect() = onDisconnect()

                override fun getResponseCode(): Int = if (code == ErrorCode.AUTH_INVALID_SESSION) HTTP_UNAUTHORIZED else HTTP_FORBIDDEN

                override fun getContentType(): String = "application/json"

                override fun getErrorStream() = """{"code":"${code.wireName}"}""".byteInputStream()
            }
        }

    private class ResponseBarrier {
        val reached = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)

        fun pause() {
            reached.complete(Unit)
            check(release.await(10, TimeUnit.SECONDS)) { "Timed out waiting to finish the response" }
        }
    }

    private class OfflineCache(
        initial: PurchaseSnapshot = SNAPSHOT,
        private val onApply: () -> Unit = { error("Unexpected cache replacement") },
    ) : PurchaseCache {
        private var current = initial

        override suspend fun read(owner: PurchaseOwner): PurchaseSnapshot = current

        override suspend fun position(owner: PurchaseOwner): PurchaseCachePosition = current.position

        override suspend fun viewed(
            owner: PurchaseOwner,
            month: YearMonth,
            now: Instant,
        ): Unit = error("Unexpected period view")

        override suspend fun apply(
            owner: PurchaseOwner,
            response: PurchaseSyncResponse,
            viewedMonth: YearMonth?,
            now: Instant,
            viewedRange: PurchaseMonthRange?,
        ) {
            onApply()
            current = current.copy(position = current.position.copy(generation = response.generation))
        }

        override suspend fun save(
            owner: PurchaseOwner,
            purchase: Purchase,
        ): Unit = error("Unexpected cache write")

        override suspend fun remove(
            owner: PurchaseOwner,
            purchaseId: Long,
        ): Unit = error("Unexpected cache removal")
    }

    private companion object {
        const val ACCOUNT_ID = 7L
        const val HOME_ID = 8L
        val TOKEN = "A".repeat(43)
        val SNAPSHOT =
            PurchaseSnapshot(
                listOf(Purchase(10, "Demo purchase", 1030, LocalDate.of(2026, 11, 29), PurchaseOption(1, "Demo category"), null, null)),
                Instant.parse("2026-11-29T07:00:00Z"),
            )
    }
}
