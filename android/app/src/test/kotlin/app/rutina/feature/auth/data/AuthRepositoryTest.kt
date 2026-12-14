package app.rutina.feature.auth.data

import app.rutina.core.network.ApiClient
import app.rutina.core.network.ErrorCode
import app.rutina.feature.home.data.CachedFamilyCard
import app.rutina.feature.home.data.HomeApi
import app.rutina.feature.home.data.HomeCache
import app.rutina.feature.home.data.HomeRepository
import app.rutina.feature.home.data.HomeResult
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.DataOutputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

class AuthRepositoryTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private var key: SecretKey? = null
    private val file: Path get() = temporaryFolder.root.toPath().resolve("rutina-session")

    @Test
    fun lateRejectionForPreviousTokenLeavesTheNewSessionActive() =
        runTest {
            val store = createStore()
            assertTrue(store.save(LoginResponse(ACCOUNT_ID, FIRST_TOKEN)))
            val repository = repository(store, login = success(NEW_TOKEN))
            repository.rejectSession(FIRST_TOKEN, ErrorCode.AUTH_INVALID_SESSION)
            assertEquals(AuthOutcome.INVALID_SESSION, repository.sessionAccess.value.rejection)
            assertEquals(AuthOutcome.SIGNED_IN, repository.signIn(EMAIL, PASSWORD))
            val access = repository.sessionAccess.value

            repository.rejectSession(FIRST_TOKEN, ErrorCode.AUTH_INACTIVE_ACCOUNT)

            assertSame(access, repository.sessionAccess.value)
            assertEquals(LocalSession(ACCOUNT_ID, NEW_TOKEN), store.read())
        }

    @Test
    fun confirmedRejectionPersistsWhenTheCurrentTokenCannotBeReadAgain() {
        val store = createStore()
        assertTrue(store.save(LoginResponse(ACCOUNT_ID, FIRST_TOKEN)))
        assertTrue(store.confirmHome(FIRST_TOKEN, ACCOUNT_ID, HOME_ID))
        assertTrue(store.setOfflineAccess(store.read(), true))
        val repository = repository(store)
        val previousKey = key

        key = null
        assertEquals(LocalSession(accountId = ACCOUNT_ID), store.read())
        repository.rejectSession(FIRST_TOKEN, ErrorCode.AUTH_INVALID_SESSION)
        key = previousKey

        assertEquals(AuthOutcome.INVALID_SESSION, repository.sessionAccess.value.rejection)
        assertEquals(LocalSession(accountId = ACCOUNT_ID), createStore().read())
    }

    @Test
    fun firstLoginPersistsBindingAndSameAccountReplacesToken() =
        runTest {
            val store = createStore()
            assertEquals(AuthOutcome.SIGNED_IN, repository(store, login = success(FIRST_TOKEN)).signIn(EMAIL, PASSWORD))
            assertEquals(LocalSession(ACCOUNT_ID, FIRST_TOKEN), createStore().read())

            assertEquals(AuthOutcome.SIGNED_IN, repository(store, login = success(NEW_TOKEN)).signIn(EMAIL, PASSWORD))
            assertEquals(LocalSession(ACCOUNT_ID, NEW_TOKEN), createStore().read())
        }

    @Test
    fun expiredSessionKeepsBindingAndRejectsOtherAccountsUntilOriginalAccountSignsIn() =
        runTest {
            val store = createStore()
            store.save(LoginResponse(ACCOUNT_ID, FIRST_TOKEN))
            val expired =
                repository(store, check = { token ->
                    assertEquals(FIRST_TOKEN, token)
                    AuthApiResult.Rejected(AuthApiError.INVALID_SESSION)
                })
            assertEquals(AuthOutcome.INVALID_SESSION, expired.checkSession())
            assertEquals(LocalSession(accountId = ACCOUNT_ID), createStore().read())
            val boundFile = Files.readAllBytes(file)

            for (otherAccountId in listOf(SAME_HOME_ACCOUNT_ID, OTHER_HOME_ACCOUNT_ID)) {
                val otherAccount = repository(store, login = success(NEW_TOKEN, otherAccountId))
                assertEquals(AuthOutcome.DIFFERENT_ACCOUNT, otherAccount.signIn(EMAIL, PASSWORD))
                assertArrayEquals(boundFile, Files.readAllBytes(file))
            }

            assertEquals(AuthOutcome.SIGNED_IN, repository(store, login = success(NEW_TOKEN)).signIn(EMAIL, PASSWORD))
            assertEquals(LocalSession(ACCOUNT_ID, NEW_TOKEN), createStore().read())
        }

    @Test
    fun taskCopyEnablesOfflineEntryAndKnownHomeDenialRevokesIt() =
        runTest {
            val store = createStore()
            store.save(LoginResponse(ACCOUNT_ID, FIRST_TOKEN))
            store.confirmHome(FIRST_TOKEN, ACCOUNT_ID, HOME_ID)
            val offline = repository(store, check = { AuthApiResult.Unavailable })
            val binding = store.read()
            val epoch = offline.purchaseHomeAccess.value.epoch
            assertEquals(AuthOutcome.SERVER_UNAVAILABLE, offline.checkSession())
            assertTrue(offline.setTaskOfflineAccess(binding, epoch, true))
            assertEquals(binding.copy(taskOfflineAllowed = true), createStore().read())
            assertEquals(AuthOutcome.SIGNED_IN, offline.checkSession())

            offline.rejectSession(FIRST_TOKEN, ErrorCode.PURCHASE_HOME_NOT_CONFIGURED)
            assertFalse(createStore().read().taskOfflineAllowed)
            assertFalse(offline.setTaskOfflineAccess(binding, epoch, true))
            assertEquals(AuthOutcome.SERVER_UNAVAILABLE, offline.checkSession())
        }

    @Test
    fun unavailableApiKeepsSavedBindingAndToken() =
        runTest {
            val store = createStore()
            store.save(LoginResponse(ACCOUNT_ID, FIRST_TOKEN))
            val previousFile = Files.readAllBytes(file)
            val failures = listOf(AuthApiResult.Unavailable, AuthApiResult.Rejected(AuthApiError.DATABASE_UNAVAILABLE))
            for (failure in failures) {
                val unavailable = repository(store, login = failure, check = { failure })
                assertEquals(AuthOutcome.SERVER_UNAVAILABLE, unavailable.checkSession())
                assertEquals(AuthOutcome.SERVER_UNAVAILABLE, unavailable.signIn(EMAIL, PASSWORD))
                assertArrayEquals(previousFile, Files.readAllBytes(file))
            }
        }

    @Test
    fun sessionResponseForDifferentAccountDoesNotConfirmAccess() =
        runTest {
            val store = createStore()
            store.save(LoginResponse(ACCOUNT_ID, FIRST_TOKEN))
            val previousFile = Files.readAllBytes(file)
            val otherAccount = SessionResponse(OTHER_HOME_ACCOUNT_ID, 2L, AccountRole.ADMINISTRATOR, Instant.MAX)
            val inconsistent = repository(store, check = { AuthApiResult.Success(otherAccount) })

            assertEquals(AuthOutcome.UNEXPECTED_FAILURE, inconsistent.checkSession())
            assertArrayEquals(previousFile, Files.readAllBytes(file))
        }

    @Test
    fun unexpectedLoginResponseDoesNotCreateSession() =
        runTest {
            val store = createStore()
            val unexpected = repository(store, login = AuthApiResult.UnexpectedResponse)

            assertEquals(AuthOutcome.UNEXPECTED_FAILURE, unexpected.signIn(EMAIL, PASSWORD))
            assertEquals(LocalSession(), store.read())
            assertFalse(Files.exists(file))
        }

    @Test
    fun failedSessionWriteDoesNotConfirmLogin() =
        runTest {
            val missingDirectory = temporaryFolder.root.toPath().resolve("missing")
            val unwritableFile = missingDirectory.resolve("rutina-session")
            val log = mutableListOf<String>()
            val login = repository(createStore(unwritableFile), login = success(FIRST_TOKEN), logError = { log.add(it) })

            assertEquals(AuthOutcome.UNEXPECTED_FAILURE, login.signIn(EMAIL, PASSWORD))
            assertFalse(Files.exists(unwritableFile))
            assertEquals(listOf("event=auth_storage_failed operation=sign_in exception_type=NoSuchFileException"), log)
        }

    @Test
    fun inactiveAccountRemovesOfflineAccessAndPreservesBinding() =
        runTest {
            val store = createStore()
            store.save(LoginResponse(ACCOUNT_ID, FIRST_TOKEN))
            store.confirmHome(FIRST_TOKEN, ACCOUNT_ID, HOME_ID)
            store.setOfflineAccess(store.read(), true)
            val rejection = AuthApiResult.Rejected(AuthApiError.INACTIVE_ACCOUNT)
            val inactive = repository(store, login = rejection, check = { rejection })

            assertEquals(AuthOutcome.INACTIVE_ACCOUNT, inactive.checkSession())
            assertEquals(AuthOutcome.INACTIVE_ACCOUNT, inactive.signIn(EMAIL, PASSWORD))
            assertEquals(LocalSession(accountId = ACCOUNT_ID), createStore().read())
        }

    @Test
    fun offlineAccessRequiresAnAppliedSnapshotForTheCurrentSession() =
        runTest {
            val store = createStore()
            store.save(LoginResponse(ACCOUNT_ID, FIRST_TOKEN))
            val confirmed = AuthApiResult.Success(SessionResponse(ACCOUNT_ID, HOME_ID, AccountRole.ADMINISTRATOR, Instant.MAX))
            val online = repository(store, check = { confirmed })
            assertEquals(AuthOutcome.SIGNED_IN, online.checkSession())
            val firstSession = checkNotNull(online.purchaseSession())
            assertFalse(firstSession.offlineAllowed)
            assertTrue(online.setOfflineAccess(firstSession, true, online.purchaseHomeAccess.value))

            val restarted = repository(createStore(), check = { AuthApiResult.Unavailable })
            assertEquals(AuthOutcome.SIGNED_IN, restarted.checkSession())
            assertTrue(checkNotNull(restarted.purchaseSession()).offlineAllowed)

            val expired = repository(store, check = { AuthApiResult.Rejected(AuthApiError.INVALID_SESSION) })
            assertEquals(AuthOutcome.INVALID_SESSION, expired.checkSession())
            assertEquals(AuthOutcome.NO_SESSION, restarted.checkSession())
            assertEquals(AuthOutcome.SIGNED_IN, repository(store, login = success(NEW_TOKEN)).signIn(EMAIL, PASSWORD))
            assertEquals(AuthOutcome.SIGNED_IN, online.checkSession())
            assertFalse(online.setOfflineAccess(firstSession, true, online.purchaseHomeAccess.value))
            assertEquals(AuthOutcome.SERVER_UNAVAILABLE, restarted.checkSession())
            assertTrue(online.setOfflineAccess(checkNotNull(online.purchaseSession()), true, online.purchaseHomeAccess.value))
            assertEquals(AuthOutcome.SIGNED_IN, restarted.checkSession())
        }

    @Test
    fun familySnapshotAllowsOfflineRestartWithoutAPurchaseSnapshot() =
        runTest {
            val store = createStore()
            store.save(LoginResponse(ACCOUNT_ID, FIRST_TOKEN))
            store.confirmHome(FIRST_TOKEN, ACCOUNT_ID, HOME_ID)
            val online = repository(store)
            val original = checkNotNull(online.purchaseSession())
            assertTrue(online.allowOfflineFamily(original, online.purchaseHomeAccess.value.epoch))

            val restarted = repository(createStore(), check = { AuthApiResult.Unavailable })
            assertEquals(AuthOutcome.SIGNED_IN, restarted.checkSession())
            assertEquals(original.copy(familyOfflineAllowed = true), restarted.purchaseSession())
            online.denyOfflineFamily(FIRST_TOKEN)
            assertEquals(AuthOutcome.SERVER_UNAVAILABLE, restarted.checkSession())
        }

    @Test
    fun jointSnapshotAllowsOfflineRestartAndIsRevokedWithHomeAccess() =
        runTest {
            val store = createStore()
            store.save(LoginResponse(ACCOUNT_ID, FIRST_TOKEN))
            store.confirmHome(FIRST_TOKEN, ACCOUNT_ID, HOME_ID)
            val online = repository(store)
            val original = checkNotNull(online.purchaseSession())
            val access = online.purchaseHomeAccess.value
            assertTrue(online.setOfflineAccess(original, true, access, includeCategories = true))

            val restarted = repository(createStore(), check = { AuthApiResult.Unavailable })
            assertEquals(AuthOutcome.SIGNED_IN, restarted.checkSession())
            assertEquals(original.copy(offlineAllowed = true, categoryOfflineAllowed = true), restarted.purchaseSession())

            online.rejectSession(FIRST_TOKEN, ErrorCode.PURCHASE_HOME_NOT_CONFIGURED)
            assertFalse(online.setOfflineAccess(original, true, access, includeCategories = true))
            assertEquals(AuthOutcome.SERVER_UNAVAILABLE, restarted.checkSession())
            assertEquals(original.copy(purchasesBlocked = true), restarted.purchaseSession())
        }

    @Test
    fun homeRestrictionRevokesFamilyAndRejectsAnEarlierFamilyResponse() =
        runTest {
            val store = createStore()
            store.save(LoginResponse(ACCOUNT_ID, FIRST_TOKEN))
            store.confirmHome(FIRST_TOKEN, ACCOUNT_ID, HOME_ID)
            val online = repository(store)
            val session = checkNotNull(online.purchaseSession())
            val epoch = online.purchaseHomeAccess.value.epoch
            assertTrue(online.allowOfflineFamily(session, epoch))

            online.rejectSession(FIRST_TOKEN, ErrorCode.PURCHASE_HOME_NOT_CONFIGURED)
            assertFalse(online.allowOfflineFamily(session, epoch))
            assertEquals(session.copy(purchasesBlocked = true), createStore().read())

            assertTrue(online.allowOfflineFamily(session, online.purchaseHomeAccess.value.epoch))
            assertEquals(session.copy(purchasesBlocked = true, familyOfflineAllowed = true), createStore().read())
            assertTrue(online.setOfflineAccess(session, true, online.purchaseHomeAccess.value))
            assertEquals(session.copy(offlineAllowed = true, familyOfflineAllowed = true), createStore().read())
            online.denyOfflineFamily(FIRST_TOKEN)
            assertEquals(session.copy(offlineAllowed = true), createStore().read())
        }

    @Test
    fun staleHomeConfirmationCannotRestoreFamilyAccessAfterRestrictionAndRestart() =
        runTest {
            val store = createStore()
            store.save(LoginResponse(ACCOUNT_ID, FIRST_TOKEN))
            store.confirmHome(FIRST_TOKEN, ACCOUNT_ID, HOME_ID)
            val online = repository(store)
            val restarted = repository(createStore(), check = { AuthApiResult.Unavailable })
            var configured = true
            var familyRequests = 0
            val client =
                ApiClient("http://unused.invalid") { uri ->
                    val body =
                        when (uri.path) {
                            "/home" -> {
                                val balance = if (configured) "0" else "null"
                                val start = if (configured) "\"2026-12-03\"" else "null"
                                """{"time_zone":"UTC","opening_balance_kopecks":$balance,"accounting_starts_on":$start,"can_manage":true}"""
                            }

                            "/home/family" -> {
                                familyRequests++
                                """{"cards":[{"id":5,"name":"QA","kind":"person","has_account":true}]}"""
                            }

                            else -> {
                                error("Unexpected route")
                            }
                        }
                    object : HttpURLConnection(uri.toURL()) {
                        override fun connect() = Unit

                        override fun disconnect() = Unit

                        override fun usingProxy(): Boolean = false

                        override fun getResponseCode(): Int = HTTP_OK

                        override fun getInputStream() = ByteArrayInputStream(body.toByteArray())
                    }
                }
            val cache =
                object : HomeCache {
                    var saved = emptyList<CachedFamilyCard>()

                    override suspend fun cards(
                        accountId: Long,
                        homeId: Long,
                    ): List<CachedFamilyCard> = saved

                    override suspend fun deleteCards(
                        accountId: Long,
                        homeId: Long,
                    ) {
                        saved = emptyList()
                    }

                    override suspend fun deleteCard(
                        accountId: Long,
                        homeId: Long,
                        cardId: Long,
                    ): Unit = error("Unexpected deletion")

                    override suspend fun saveCards(cards: List<CachedFamilyCard>) {
                        saved = cards
                    }
                }
            val home =
                HomeRepository(
                    HomeApi(client, online::rejectSession, online::denyOfflineFamily),
                    online::purchaseSession,
                    cache,
                    online.purchaseHomeAccess,
                    online::allowOfflineFamily,
                    { online.rejectSession(it, ErrorCode.PURCHASE_HOME_NOT_CONFIGURED) },
                    { error("Unexpected cache failure") },
                )
            val beforeDenial = (home.state() as HomeResult.Success).value
            assertTrue(home.refreshFamily(beforeDenial) is HomeResult.Success)
            assertTrue(createStore().read().familyOfflineAllowed)

            configured = false
            online.rejectSession(FIRST_TOKEN, ErrorCode.PURCHASE_HOME_NOT_CONFIGURED)
            assertEquals(HomeResult.Unavailable, home.refreshFamily(beforeDenial))
            assertEquals(1, familyRequests)
            assertEquals(AuthOutcome.SERVER_UNAVAILABLE, restarted.checkSession())
            assertTrue(createStore().read().purchasesBlocked)
            assertFalse(createStore().read().familyOfflineAllowed)

            val unconfigured = (home.state() as HomeResult.Success).value
            assertTrue(home.refreshFamily(unconfigured) is HomeResult.Success)
            assertTrue(home.cachedFamily().isEmpty())
            assertFalse(createStore().read().familyOfflineAllowed)

            configured = true
            val confirmed = (home.state() as HomeResult.Success).value
            assertTrue(home.refreshFamily(confirmed) is HomeResult.Success)
            assertTrue(createStore().read().purchasesBlocked)
            assertEquals(AuthOutcome.SIGNED_IN, restarted.checkSession())
            assertEquals(listOf("QA"), home.cachedFamily().map { it.name })
        }

    @Test
    fun firstLaunchAfterUpdatingReadsTheLegacyBindingAndToken() =
        runTest {
            val store = createStore()
            store.save(LoginResponse(ACCOUNT_ID, FIRST_TOKEN))
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, checkNotNull(key))
            cipher.updateAAD(ByteBuffer.allocate(Long.SIZE_BYTES).putLong(ACCOUNT_ID).array())
            DataOutputStream(Files.newOutputStream(file)).use { writer ->
                writer.writeInt(1)
                writer.writeLong(ACCOUNT_ID)
                writer.writeBoolean(true)
                writer.write(cipher.iv)
                writer.write(cipher.doFinal(FIRST_TOKEN.toByteArray()))
            }

            assertEquals(LocalSession(ACCOUNT_ID, FIRST_TOKEN), createStore().read())
            val online =
                repository(store, check = {
                    assertEquals(FIRST_TOKEN, it)
                    AuthApiResult.Success(SessionResponse(ACCOUNT_ID, HOME_ID, AccountRole.ADMINISTRATOR, Instant.MAX))
                })
            assertEquals(AuthOutcome.SIGNED_IN, online.checkSession())
            assertEquals(LocalSession(ACCOUNT_ID, FIRST_TOKEN, HOME_ID), createStore().read())
        }

    @Test
    fun olderSessionFilesKeepTheTokenAndRespectTheirPurchaseAccess() =
        runTest {
            val store = createStore()
            store.save(LoginResponse(ACCOUNT_ID, FIRST_TOKEN))
            for ((version, value) in listOf(2 to 0, 2 to 1, 3 to 0, 3 to 1, 3 to 2, 6 to 29)) {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, checkNotNull(key))
                val access = value.toByte()
                val binding = ByteBuffer.allocate(Int.SIZE_BYTES + 2 * Long.SIZE_BYTES + 1)
                cipher.updateAAD(
                    binding
                        .putInt(version)
                        .putLong(ACCOUNT_ID)
                        .putLong(HOME_ID)
                        .put(access)
                        .array(),
                )
                DataOutputStream(Files.newOutputStream(file)).use { writer ->
                    writer.writeInt(version)
                    writer.writeLong(ACCOUNT_ID)
                    writer.writeLong(HOME_ID)
                    writer.writeByte(access.toInt())
                    writer.writeBoolean(true)
                    writer.write(cipher.iv)
                    writer.write(cipher.doFinal(FIRST_TOKEN.toByteArray()))
                }
                val blocked = value == 2 || (version == 2 && value == 0)
                assertEquals(
                    LocalSession(
                        ACCOUNT_ID,
                        FIRST_TOKEN,
                        HOME_ID,
                        offlineAllowed = value and 1 != 0,
                        purchasesBlocked = blocked,
                        familyOfflineAllowed = value and 4 != 0,
                        categoryOfflineAllowed = value and 8 != 0,
                        taskOfflineAllowed = value and 16 != 0,
                    ),
                    createStore().read(),
                )
            }
        }

    @Test
    fun replacementClosesAllCopiesAcrossRestartAndOnlyTheCurrentGenerationCanReopenThem() =
        runTest {
            val store = createStore()
            store.save(LoginResponse(ACCOUNT_ID, FIRST_TOKEN))
            store.confirmHome(FIRST_TOKEN, ACCOUNT_ID, HOME_ID)
            val first = UUID(0, 1)
            val second = UUID(0, 2)
            val auth = repository(store)
            val epoch = auth.purchaseHomeAccess.value.epoch
            assertTrue(auth.confirmGeneration(checkNotNull(auth.purchaseSession()), epoch, first))
            val before = checkNotNull(auth.purchaseSession())
            assertTrue(auth.setOfflineAccess(before, true, auth.purchaseHomeAccess.value, includeCategories = true))
            assertTrue(auth.allowOfflineFamily(before, epoch))
            assertTrue(auth.setTaskOfflineAccess(before, epoch, true))

            assertTrue(auth.confirmGeneration(before, epoch, second))
            assertEquals(second, auth.homeGeneration.value)
            assertFalse(auth.confirmGeneration(before, epoch, first))
            assertFalse(auth.setOfflineAccess(before, true, auth.purchaseHomeAccess.value, includeCategories = true))
            assertFalse(auth.setTaskOfflineAccess(before, epoch, true))
            assertFalse(auth.allowOfflineFamily(before, epoch))
            val restarted = repository(createStore())
            val current = checkNotNull(restarted.purchaseSession())
            assertEquals(LocalSession(ACCOUNT_ID, FIRST_TOKEN, HOME_ID, generation = second), current)
            assertEquals(second, restarted.homeGeneration.value)

            assertTrue(restarted.setTaskOfflineAccess(current, restarted.purchaseHomeAccess.value.epoch, true))
            assertEquals(current.copy(taskOfflineAllowed = true), createStore().read())
        }

    @Test
    fun aDelayedGenerationReplyCannotChangeTheReplacementSession() =
        runTest {
            val store = createStore()
            store.save(LoginResponse(ACCOUNT_ID, FIRST_TOKEN))
            store.confirmHome(FIRST_TOKEN, ACCOUNT_ID, HOME_ID)
            val auth = repository(store, login = success(NEW_TOKEN))
            val previous = checkNotNull(auth.purchaseSession())
            val epoch = auth.purchaseHomeAccess.value.epoch
            assertEquals(AuthOutcome.SIGNED_IN, auth.signIn(EMAIL, PASSWORD))
            assertTrue(store.confirmHome(NEW_TOKEN, ACCOUNT_ID, HOME_ID))
            assertFalse(auth.confirmGeneration(previous, epoch, UUID(0, 1)))
            assertEquals(LocalSession(ACCOUNT_ID, NEW_TOKEN, HOME_ID), auth.purchaseSession())
        }

    @Test
    fun failedSessionFileReplacementCannotRestoreRevokedAccessAfterRestart() =
        runTest {
            var failWrite = false
            val store =
                createStore(writeFile = { path, write ->
                    if (failWrite) throw IOException("Session file cannot be replaced")
                    replaceSessionFile(path, write)
                })
            store.save(LoginResponse(ACCOUNT_ID, FIRST_TOKEN))
            store.confirmHome(FIRST_TOKEN, ACCOUNT_ID, HOME_ID)
            assertTrue(store.setOfflineAccess(store.read(), true))
            val previouslyAllowed = Files.readAllBytes(file)
            failWrite = true

            val expired = repository(store, check = { AuthApiResult.Rejected(AuthApiError.INVALID_SESSION) })
            assertEquals(AuthOutcome.INVALID_SESSION, expired.checkSession())
            assertArrayEquals(previouslyAllowed, Files.readAllBytes(file))

            val restartedStore = createStore()
            val restarted = repository(restartedStore, check = { AuthApiResult.Unavailable })
            assertEquals(AuthOutcome.NO_SESSION, restarted.checkSession())
            assertEquals(LocalSession(accountId = ACCOUNT_ID), restartedStore.read())

            val differentAccount = repository(restartedStore, login = success(NEW_TOKEN, SAME_HOME_ACCOUNT_ID))
            assertEquals(AuthOutcome.DIFFERENT_ACCOUNT, differentAccount.signIn(EMAIL, PASSWORD))
            val originalAccount = repository(restartedStore, login = success(NEW_TOKEN))
            assertEquals(AuthOutcome.SIGNED_IN, originalAccount.signIn(EMAIL, PASSWORD))
            assertEquals(LocalSession(ACCOUNT_ID, NEW_TOKEN), createStore().read())
        }

    private fun createStore(
        path: Path = file,
        writeFile: (Path, (FileOutputStream) -> Unit) -> Unit = ::replaceSessionFile,
    ): SessionStore =
        SessionStore(
            file = path,
            readKey = { key },
            createKey = {
                KeyGenerator
                    .getInstance("AES")
                    .apply { init(256) }
                    .generateKey()
                    .also { key = it }
            },
            deleteKey = { key = null },
            writeFile = writeFile,
        )

    private fun repository(
        store: SessionStore,
        login: AuthApiResult<LoginResponse> = AuthApiResult.UnexpectedResponse,
        check: suspend (String) -> AuthApiResult<SessionResponse> = { error("unexpected session check") },
        logError: (String) -> Unit = { error(it) },
    ): AuthRepository =
        AuthRepository(
            { _, _ -> login },
            { token, onRejected ->
                check(token).also { if (it is AuthApiResult.Rejected) onRejected(token, it.error.code) }
            },
            store,
            logError,
        )

    private fun success(
        token: String,
        accountId: Long = ACCOUNT_ID,
    ): AuthApiResult<LoginResponse> = AuthApiResult.Success(LoginResponse(accountId, token))

    private companion object {
        const val ACCOUNT_ID = 1L
        const val HOME_ID = 7L
        const val SAME_HOME_ACCOUNT_ID = 2L
        const val OTHER_HOME_ACCOUNT_ID = 3L
        const val EMAIL = "admin.one@example.test"
        const val PASSWORD = "Dummy login password"
        val FIRST_TOKEN = "A".repeat(TOKEN_LENGTH)
        val NEW_TOKEN = "B".repeat(TOKEN_LENGTH)
    }

    @Test
    fun purchaseBlockIsPublishedAfterReplacingTheSessionFile() =
        runTest {
            lateinit var auth: AuthRepository
            var denying = false
            var observedWrite = false
            val store =
                createStore(writeFile = { path, write ->
                    if (denying) {
                        observedWrite = true
                        assertFalse(auth.purchaseHomeAccess.value.blocked)
                    }
                    replaceSessionFile(path, write)
                })
            store.save(LoginResponse(ACCOUNT_ID, FIRST_TOKEN))
            store.confirmHome(FIRST_TOKEN, ACCOUNT_ID, HOME_ID)
            store.setOfflineAccess(store.read(), true)
            auth = repository(store)

            denying = true
            auth.rejectSession(FIRST_TOKEN, ErrorCode.PURCHASE_HOME_NOT_CONFIGURED)

            assertTrue(observedWrite)
            assertTrue(auth.purchaseHomeAccess.value.blocked)
            val persisted = createStore().read()
            assertEquals(FIRST_TOKEN, persisted.token)
            assertTrue(persisted.purchasesBlocked)
            assertFalse(persisted.offlineAllowed)
        }

    @Test
    fun unconfiguredHomeKeepsTheSessionAndRejectsARefreshStartedBeforeRestriction() =
        runTest {
            val store = createStore()
            store.save(LoginResponse(ACCOUNT_ID, FIRST_TOKEN))
            store.confirmHome(FIRST_TOKEN, ACCOUNT_ID, HOME_ID)
            store.setOfflineAccess(store.read(), true)
            val repository = repository(store)
            val access = repository.sessionAccess.value
            val signedIn = store.read()
            val earlier = repository.purchaseHomeAccess.value

            repository.rejectSession(FIRST_TOKEN, ErrorCode.PURCHASE_HOME_NOT_CONFIGURED)

            assertSame(access, repository.sessionAccess.value)
            val blocked = signedIn.copy(offlineAllowed = false, purchasesBlocked = true)
            assertEquals(blocked, createStore().read())
            assertTrue(repository.purchaseHomeAccess.value.blocked)
            assertFalse(repository.setOfflineAccess(signedIn, true, earlier))
            val offline = repository(createStore(), check = { AuthApiResult.Unavailable })
            assertEquals(AuthOutcome.SERVER_UNAVAILABLE, offline.checkSession())
            val online =
                repository(createStore(), check = {
                    AuthApiResult.Success(SessionResponse(ACCOUNT_ID, HOME_ID, AccountRole.ADMINISTRATOR, Instant.MAX))
                })
            assertEquals(AuthOutcome.SIGNED_IN, online.checkSession())
            assertEquals(blocked, online.purchaseSession())
            assertTrue(online.purchaseHomeAccess.value.blocked)
            assertTrue(online.setOfflineAccess(blocked, true, online.purchaseHomeAccess.value))
            assertFalse(online.purchaseHomeAccess.value.blocked)
            assertEquals(signedIn, createStore().read())
        }
}
