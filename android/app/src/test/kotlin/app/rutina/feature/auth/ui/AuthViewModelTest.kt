package app.rutina.feature.auth.ui

import app.rutina.feature.auth.data.AuthOutcome
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AuthViewModelTest {
    @Before
    fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun unavailableSessionCanBeRetriedAndOnlyServerRejectionReturnsToLogin() =
        runTest {
            val checks =
                ArrayDeque(
                    listOf(AuthOutcome.SERVER_UNAVAILABLE, AuthOutcome.SIGNED_IN, AuthOutcome.INVALID_SESSION),
                )
            val viewModel = AuthViewModel(checkSession = { checks.removeFirst() }, signIn = { _, _ -> error("unexpected login") })

            runCurrent()
            assertEquals(AuthState.RetrySession(AuthOutcome.SERVER_UNAVAILABLE), viewModel.state.value)

            viewModel.retrySession()
            viewModel.retrySession()
            runCurrent()
            assertEquals(AuthState.SignedIn, viewModel.state.value)

            viewModel.refreshAfterReturn()
            runCurrent()
            assertEquals(AuthState.Form(message = AuthOutcome.INVALID_SESSION), viewModel.state.value)
        }

    @Test
    fun inactiveAccountReturnsToLoginWithAccessSuspendedMessage() =
        runTest {
            val viewModel =
                AuthViewModel(checkSession = { AuthOutcome.INACTIVE_ACCOUNT }, signIn = { _, _ -> error("unexpected login") })

            runCurrent()
            assertEquals(AuthState.Form(message = AuthOutcome.INACTIVE_ACCOUNT), viewModel.state.value)
        }

    @Test
    fun pendingLoginIgnoresDoubleSubmitAndRejectionAllowsAnotherAttempt() =
        runTest {
            val firstResult = CompletableDeferred<AuthOutcome>()
            var attempts = 0
            val viewModel =
                AuthViewModel(checkSession = { AuthOutcome.NO_SESSION }) { _, _ ->
                    attempts += 1
                    if (attempts == 1) firstResult.await() else AuthOutcome.SIGNED_IN
                }
            runCurrent()
            assertEquals(AuthState.Form(), viewModel.state.value)

            viewModel.submit("member.one@example.test", "Demo member for home one")
            viewModel.submit("member.one@example.test", "Demo member for home one")
            runCurrent()
            assertEquals(AuthState.Form(submitting = true), viewModel.state.value)
            assertEquals(1, attempts)

            firstResult.complete(AuthOutcome.DIFFERENT_ACCOUNT)
            runCurrent()
            assertEquals(AuthState.Form(message = AuthOutcome.DIFFERENT_ACCOUNT), viewModel.state.value)

            viewModel.submit("admin.one@example.test", "Demo account for home one")
            runCurrent()
            assertEquals(AuthState.SignedIn, viewModel.state.value)
        }
}
