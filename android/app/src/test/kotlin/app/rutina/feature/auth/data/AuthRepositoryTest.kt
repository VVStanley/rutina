package app.rutina.feature.auth.data

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

class AuthRepositoryTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private var key: SecretKey? = null
    private val file: Path get() = temporaryFolder.root.toPath().resolve("rutina-session")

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
    fun inactiveAccountBlocksAccessAndPreservesLocalSession() =
        runTest {
            val store = createStore()
            store.save(LoginResponse(ACCOUNT_ID, FIRST_TOKEN))
            val previousFile = Files.readAllBytes(file)
            val rejection = AuthApiResult.Rejected(AuthApiError.INACTIVE_ACCOUNT)
            val inactive = repository(store, login = rejection, check = { rejection })

            assertEquals(AuthOutcome.INACTIVE_ACCOUNT, inactive.checkSession())
            assertEquals(AuthOutcome.INACTIVE_ACCOUNT, inactive.signIn(EMAIL, PASSWORD))
            assertArrayEquals(previousFile, Files.readAllBytes(file))
        }

    private fun createStore(path: Path = file): SessionStore =
        SessionStore(path, readKey = { key }, createKey = {
            KeyGenerator
                .getInstance("AES")
                .apply { init(256) }
                .generateKey()
                .also { key = it }
        })

    private fun repository(
        store: SessionStore,
        login: AuthApiResult<LoginResponse> = AuthApiResult.UnexpectedResponse,
        check: suspend (String) -> AuthApiResult<SessionResponse> = { error("unexpected session check") },
        logError: (String) -> Unit = { error(it) },
    ): AuthRepository = AuthRepository({ _, _ -> login }, check, store, logError)

    private fun success(
        token: String,
        accountId: Long = ACCOUNT_ID,
    ): AuthApiResult<LoginResponse> = AuthApiResult.Success(LoginResponse(accountId, token))

    private companion object {
        const val ACCOUNT_ID = 1L
        const val SAME_HOME_ACCOUNT_ID = 2L
        const val OTHER_HOME_ACCOUNT_ID = 3L
        const val EMAIL = "admin.one@example.test"
        const val PASSWORD = "Dummy login password"
        val FIRST_TOKEN = "A".repeat(TOKEN_LENGTH)
        val NEW_TOKEN = "B".repeat(TOKEN_LENGTH)
    }
}
