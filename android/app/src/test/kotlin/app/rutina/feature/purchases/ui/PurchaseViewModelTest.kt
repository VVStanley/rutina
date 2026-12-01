package app.rutina.feature.purchases.ui

import app.rutina.core.network.ErrorCode
import app.rutina.feature.auth.data.AuthOutcome
import app.rutina.feature.auth.data.LocalSession
import app.rutina.feature.auth.data.SessionAccess
import app.rutina.feature.purchases.data.NewPurchase
import app.rutina.feature.purchases.data.Purchase
import app.rutina.feature.purchases.data.PurchaseCache
import app.rutina.feature.purchases.data.PurchaseOption
import app.rutina.feature.purchases.data.PurchaseOptions
import app.rutina.feature.purchases.data.PurchaseOwner
import app.rutina.feature.purchases.data.PurchaseRemote
import app.rutina.feature.purchases.data.PurchaseRepository
import app.rutina.feature.purchases.data.PurchaseResult
import app.rutina.feature.purchases.data.PurchaseSnapshot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class PurchaseViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val remote = FakeRemote()
    private val sessionAccess = MutableStateFlow(SessionAccess())
    private val cache = FakeCache()
    private var session = LocalSession(accountId = 7, token = "demo", homeId = 2)
    private lateinit var viewModel: PurchaseViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        viewModel = newViewModel()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun lostConfirmationChecksTheSameSubmissionAndIgnoresRepeatedTaps() =
        runTest(dispatcher) {
            viewModel.openForm()
            runCurrent()
            fillDraft()
            remote.createResults.add(PurchaseResult.Unknown)
            remote.createResults.add(PurchaseResult.Success(ITEM))

            viewModel.save()
            viewModel.save()
            runCurrent()
            val uncertain = currentForm()
            assertEquals(PurchaseMessage.UNKNOWN_RESULT, uncertain.message)
            assertTrue(uncertain.uncertain)
            assertEquals("125,40", uncertain.draft.amount)
            viewModel.edit { it.copy(name = "Changed during retry") }
            viewModel.save()
            viewModel.checkResult()
            viewModel.checkResult()
            runCurrent()

            assertEquals(1, remote.issues)
            assertEquals(2, remote.creates.size)
            assertEquals(remote.creates[0], remote.creates[1])
            assertEquals(12_540L, remote.creates[0].second.amountKopecks)
            assertEquals(PurchasePage.List, viewModel.state.value.page)
            assertEquals(listOf(ITEM), viewModel.state.value.purchases)
            assertNull(viewModel.state.value.refreshedAt)
        }

    @Test
    fun unavailableResultKeepsDraftAndRequiresAnExplicitNewAction() =
        runTest(dispatcher) {
            viewModel.openForm()
            runCurrent()
            fillDraft()
            remote.createResults.add(PurchaseResult.Unknown)
            remote.createResults.add(PurchaseResult.Rejected(ErrorCode.PURCHASE_RESULT_UNAVAILABLE))
            viewModel.save()
            runCurrent()
            viewModel.checkResult()
            runCurrent()

            assertEquals(PurchaseMessage.RESULT_UNAVAILABLE, currentForm().message)
            assertEquals("Household supplies", currentForm().draft.name)
            viewModel.save()
            viewModel.updateListFromForm()
            runCurrent()
            assertEquals(PurchasePage.List, viewModel.state.value.page)
            viewModel.backFromList()
            assertEquals(1, remote.issues)
            assertEquals(2, remote.creates.size)
            assertTrue(currentForm().uncertain)
            viewModel.startNewAfterUnknown()
            runCurrent()
            assertFalse(currentForm().uncertain)
            assertEquals("Household supplies", currentForm().draft.name)
        }

    @Test
    fun slowListCannotRemoveAConfirmedPurchaseAndRefreshFailurePreservesTimestamp() =
        runTest(dispatcher) {
            val slowList = CompletableDeferred<PurchaseResult<List<Purchase>>>()
            remote.listResult = { slowList.await() }
            viewModel.refresh()
            viewModel.refresh()
            runCurrent()
            assertEquals(1, remote.listCalls)

            viewModel.openForm()
            runCurrent()
            fillDraft()
            remote.createResults.add(PurchaseResult.Success(ITEM))
            viewModel.save()
            runCurrent()
            assertNull(viewModel.state.value.refreshedAt)

            slowList.complete(PurchaseResult.Success(emptyList()))
            runCurrent()
            assertEquals(listOf(ITEM), viewModel.state.value.purchases)
            assertEquals(STAMP, viewModel.state.value.refreshedAt)
            assertEquals(PurchaseSnapshot(listOf(ITEM), STAMP), cache.snapshot)
            remote.listResult = { PurchaseResult.Unavailable }
            viewModel.refresh()
            runCurrent()
            assertEquals(listOf(ITEM), viewModel.state.value.purchases)
            assertEquals(STAMP, viewModel.state.value.refreshedAt)
            assertTrue(viewModel.state.value.refreshFailed)
        }

    @Test
    fun purchaseConfirmedDuringSnapshotReplacementRemainsVisible() =
        runTest(dispatcher) {
            val replacing = CompletableDeferred<Unit>()
            val finishReplacement = CompletableDeferred<Unit>()
            cache.beforeReplace = {
                replacing.complete(Unit)
                finishReplacement.await()
            }
            viewModel.refresh()
            runCurrent()
            assertTrue(replacing.isCompleted)

            viewModel.openForm()
            runCurrent()
            fillDraft()
            remote.createResults.add(PurchaseResult.Success(ITEM))
            viewModel.save()
            runCurrent()
            assertEquals(1, remote.creates.size)
            assertTrue(currentForm().submitting)

            finishReplacement.complete(Unit)
            runCurrent()
            assertEquals(PurchasePage.List, viewModel.state.value.page)
            assertEquals(listOf(ITEM), viewModel.state.value.purchases)
            assertEquals(STAMP, viewModel.state.value.refreshedAt)
            assertFalse(viewModel.state.value.refreshing)
            assertEquals(PurchaseSnapshot(listOf(ITEM), STAMP), cache.snapshot)
        }

    @Test
    fun categoryIsReloadedWithoutDiscardingOtherFieldsAndRevokedAccessClearsState() =
        runTest(dispatcher) {
            viewModel.openForm()
            runCurrent()
            fillDraft()
            remote.options = OPTIONS.copy(categories = listOf(PurchaseOption(3, "New category")))
            remote.createResults.add(PurchaseResult.Rejected(ErrorCode.PURCHASE_CATEGORY_UNAVAILABLE))
            viewModel.save()
            runCurrent()

            val form = currentForm()
            assertEquals(PurchaseMessage.CATEGORY_UNAVAILABLE, form.message)
            assertNull(form.draft.categoryId)
            assertEquals("Household supplies", form.draft.name)
            assertEquals("Note", form.draft.comment)
            assertEquals(remote.options, form.options)

            remote.listResult = {
                sessionAccess.value = SessionAccess(rejection = AuthOutcome.INACTIVE_ACCOUNT)
                PurchaseResult.Rejected(ErrorCode.AUTH_INACTIVE_ACCOUNT)
            }
            viewModel.refresh()
            runCurrent()
            assertEquals(PurchaseState(), viewModel.state.value)
        }

    @Test
    fun openingDatePickerAfterMidnightUsesFreshHouseDateAndKeepsDraft() =
        runTest(dispatcher) {
            viewModel.openForm()
            runCurrent()
            fillDraft()
            val draft = currentForm().draft
            val refresh = CompletableDeferred<PurchaseResult<PurchaseOptions>>()
            remote.formResult = { refresh.await() }

            viewModel.openDatePicker()
            viewModel.openDatePicker()
            runCurrent()
            assertEquals(2, remote.formCalls)
            assertFalse(currentForm().datePickerOpen)
            assertEquals(draft, currentForm().draft)

            val nextDay = TODAY.plusDays(1)
            refresh.complete(PurchaseResult.Success(OPTIONS.copy(today = nextDay)))
            runCurrent()
            assertTrue(currentForm().datePickerOpen)
            assertEquals(nextDay, currentForm().options?.today)
            assertEquals(draft, currentForm().draft)

            viewModel.finishDateSelection(nextDay)
            viewModel.finishDateSelection()
            assertFalse(currentForm().datePickerOpen)
            assertEquals(draft.copy(date = nextDay), currentForm().draft)
        }

    @Test
    fun failedDateRefreshKeepsDraftAndPickerWaitsForFreshOptions() =
        runTest(dispatcher) {
            viewModel.openForm()
            runCurrent()
            fillDraft()
            val draft = currentForm().draft
            remote.formResult = { PurchaseResult.Unavailable }

            viewModel.openDatePicker()
            runCurrent()
            assertFalse(currentForm().datePickerOpen)
            assertEquals(PurchaseMessage.OPTIONS_FAILED, currentForm().message)
            assertEquals(draft, currentForm().draft)

            remote.formResult = { PurchaseResult.Success(OPTIONS) }
            viewModel.openDatePicker()
            runCurrent()
            assertTrue(currentForm().datePickerOpen)
            assertNull(currentForm().message)
            viewModel.finishDateSelection()
            assertFalse(currentForm().datePickerOpen)
            assertEquals(draft, currentForm().draft)
        }

    @Test
    fun rejectedRecipientRequiresAnExplicitChoiceEvenWhenSelectingFamily() =
        runTest(dispatcher) {
            remote.options = OPTIONS.copy(recipients = listOf(RECIPIENT))
            viewModel.openForm()
            runCurrent()
            fillDraft()
            viewModel.selectRecipient(RECIPIENT.id)
            val draft = currentForm().draft
            remote.options = OPTIONS
            remote.createResults.add(PurchaseResult.Rejected(ErrorCode.PURCHASE_RECIPIENT_UNAVAILABLE))

            viewModel.save()
            runCurrent()
            assertEquals(PurchaseMessage.RECIPIENT_UNAVAILABLE, currentForm().message)
            assertTrue(currentForm().recipientNeedsChoice)
            assertEquals(draft.copy(recipientId = null), currentForm().draft)
            viewModel.save()
            runCurrent()
            assertEquals(1, remote.issues)
            assertEquals(
                RECIPIENT.id,
                remote.creates
                    .single()
                    .second.recipientId,
            )

            viewModel.selectRecipient(null)
            assertFalse(currentForm().recipientNeedsChoice)
            assertNull(currentForm().message)
            remote.createResults.add(PurchaseResult.Success(ITEM))
            viewModel.save()
            runCurrent()
            assertEquals(2, remote.issues)
            assertNull(
                remote.creates
                    .last()
                    .second.recipientId,
            )
            assertEquals(PurchasePage.List, viewModel.state.value.page)
        }

    @Test
    fun amountParserUsesExactKopecksAndRejectsUnsupportedAmounts() {
        assertEquals(0L, parseKopecks("0"))
        assertEquals(12_350L, parseKopecks("123,5"))
        assertEquals(12_301L, parseKopecks("123.01"))
        assertEquals(Long.MAX_VALUE, parseKopecks("92233720368547758.07"))
        for (invalid in listOf("", "-1", "1,001", "92233720368547758.08")) {
            assertNull(parseKopecks(invalid))
        }
    }

    @Test
    fun failureBeforeSendingKeepsDraftAndRestartOnlyRefreshesTheList() =
        runTest(dispatcher) {
            viewModel.openForm()
            runCurrent()
            fillDraft()
            remote.createResults.add(PurchaseResult.Unavailable)

            viewModel.save()
            runCurrent()
            assertEquals(PurchaseMessage.CONNECTION_FAILED, currentForm().message)
            assertEquals("125,40", currentForm().draft.amount)
            assertNull(currentForm().pending)

            remote.createResults.add(PurchaseResult.Unknown)
            viewModel.save()
            runCurrent()
            assertTrue(currentForm().uncertain)

            val restarted = newViewModel()
            restarted.refresh()
            runCurrent()
            assertEquals(1, remote.listCalls)
            assertEquals(2, remote.creates.size)
            assertEquals(PurchasePage.Home, restarted.state.value.page)
        }

    @Test
    fun restartReadsCachedListOnlyAfterTheCurrentSessionIsAllowed() =
        runTest(dispatcher) {
            remote.listResult = { PurchaseResult.Success(listOf(ITEM)) }
            viewModel.refresh()
            runCurrent()
            assertTrue(session.offlineAllowed)

            remote.listResult = { PurchaseResult.Unavailable }
            val offline = newViewModel()
            offline.refresh()
            runCurrent()
            assertEquals(listOf(ITEM), offline.state.value.purchases)
            assertEquals(STAMP, offline.state.value.refreshedAt)
            assertTrue(offline.state.value.refreshFailed)

            session = session.copy(token = "new-demo", offlineAllowed = false)
            val signedInAgain = newViewModel()
            signedInAgain.refresh()
            runCurrent()
            assertEquals(emptyList<Purchase>(), signedInAgain.state.value.purchases)
            assertNull(signedInAgain.state.value.refreshedAt)
            assertEquals(listOf(ITEM), cache.snapshot.purchases)

            remote.listResult = { PurchaseResult.Success(emptyList()) }
            signedInAgain.refresh()
            runCurrent()
            assertEquals(STAMP, signedInAgain.state.value.refreshedAt)
            assertEquals(emptyList<Purchase>(), signedInAgain.state.value.purchases)
            assertTrue(session.offlineAllowed)
        }

    @Test
    fun delayedListAfterRejectedSessionCannotRestoreAccessAfterNewLogin() =
        runTest(dispatcher) {
            val response = CompletableDeferred<PurchaseResult<List<Purchase>>>()
            remote.listResult = { response.await() }
            viewModel.refresh()
            runCurrent()

            remote.formResult = {
                session = LocalSession(accountId = 7)
                sessionAccess.value = SessionAccess(rejection = AuthOutcome.INVALID_SESSION)
                PurchaseResult.Rejected(ErrorCode.AUTH_INVALID_SESSION)
            }
            viewModel.openForm()
            runCurrent()
            assertEquals(PurchaseState(), viewModel.state.value)

            session = LocalSession(accountId = 7, token = "new-demo", homeId = 2)
            sessionAccess.value = SessionAccess()
            response.complete(PurchaseResult.Success(listOf(ITEM)))
            runCurrent()
            assertEquals(PurchaseState(), viewModel.state.value)
            assertNull(cache.snapshot.refreshedAt)
            assertFalse(session.offlineAllowed)
        }

    private fun newViewModel(): PurchaseViewModel =
        PurchaseViewModel(
            PurchaseRepository(
                remote,
                cache,
                session = { session.takeIf { it.token != null } },
                setOfflineAccess = { expected, allowed ->
                    if (expected.token == session.token) {
                        session = session.copy(offlineAllowed = allowed)
                        true
                    } else {
                        false
                    }
                },
                logError = { error(it) },
                now = { STAMP },
            ),
            sessionAccess,
        )

    private fun currentForm(): PurchasePage.Form = viewModel.state.value.page as PurchasePage.Form

    private fun fillDraft() {
        viewModel.edit { it.copy(name = "Household supplies", amount = "125,40", categoryId = CATEGORY.id, comment = "Note") }
    }

    private class FakeRemote : PurchaseRemote {
        var options = OPTIONS
        var issues = 0
            private set
        var listCalls = 0
            private set
        var formCalls = 0
            private set
        val creates = mutableListOf<Pair<UUID, NewPurchase>>()
        val createResults = ArrayDeque<PurchaseResult<Purchase>>()
        var listResult: suspend () -> PurchaseResult<List<Purchase>> = { PurchaseResult.Success(emptyList()) }
        var formResult: suspend () -> PurchaseResult<PurchaseOptions> = { PurchaseResult.Success(options) }

        override suspend fun list(): PurchaseResult<List<Purchase>> {
            listCalls += 1
            return listResult()
        }

        override suspend fun form(): PurchaseResult<PurchaseOptions> {
            formCalls += 1
            return formResult()
        }

        override suspend fun issueSubmission(): PurchaseResult<UUID> {
            issues += 1
            return PurchaseResult.Success(UUID(0, issues.toLong()))
        }

        override suspend fun create(
            id: UUID,
            purchase: NewPurchase,
        ): PurchaseResult<Purchase> {
            creates.add(id to purchase)
            return createResults.removeFirst()
        }
    }

    private class FakeCache : PurchaseCache {
        var snapshot = PurchaseSnapshot(emptyList(), null)
            private set
        var beforeReplace: suspend () -> Unit = {}

        override suspend fun read(owner: PurchaseOwner): PurchaseSnapshot = snapshot

        override suspend fun replace(
            owner: PurchaseOwner,
            snapshot: PurchaseSnapshot,
        ) {
            beforeReplace()
            this.snapshot = snapshot
        }

        override suspend fun save(
            owner: PurchaseOwner,
            purchase: Purchase,
        ) {
            snapshot = snapshot.copy(purchases = listOf(purchase) + snapshot.purchases.filterNot { it.id == purchase.id })
        }
    }

    companion object {
        private val STAMP = Instant.parse("2026-11-29T02:00:00Z")
        private val TODAY = LocalDate.of(2026, 11, 29)
        private val CATEGORY = PurchaseOption(2, "Household")
        private val RECIPIENT = PurchaseOption(3, "Family member")
        private val OPTIONS = PurchaseOptions(TODAY.minusDays(1), TODAY, listOf(CATEGORY), emptyList())
        private val ITEM = Purchase(1, "Household supplies", 12_540, TODAY, CATEGORY, null, "Note")
    }
}
