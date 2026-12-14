package app.rutina.feature.purchases.ui

import app.rutina.R
import app.rutina.core.network.ErrorCode
import app.rutina.feature.auth.data.AuthOutcome
import app.rutina.feature.auth.data.LocalSession
import app.rutina.feature.auth.data.PurchaseHomeAccess
import app.rutina.feature.auth.data.SessionAccess
import app.rutina.feature.finance.data.FinanceBalance
import app.rutina.feature.finance.data.FinanceChange
import app.rutina.feature.finance.data.FinanceSnapshot
import app.rutina.feature.finance.data.FinanceSync
import app.rutina.feature.finance.data.Income
import app.rutina.feature.finance.data.IncomeMonth
import app.rutina.feature.finance.ui.FinanceViewModel
import app.rutina.feature.purchases.data.CategoryCatalog
import app.rutina.feature.purchases.data.CategoryCursor
import app.rutina.feature.purchases.data.CategoryEntry
import app.rutina.feature.purchases.data.ConfirmPurchase
import app.rutina.feature.purchases.data.EditedPurchase
import app.rutina.feature.purchases.data.NewPurchase
import app.rutina.feature.purchases.data.Purchase
import app.rutina.feature.purchases.data.PurchaseCache
import app.rutina.feature.purchases.data.PurchaseCacheException
import app.rutina.feature.purchases.data.PurchaseCachePosition
import app.rutina.feature.purchases.data.PurchaseChoices
import app.rutina.feature.purchases.data.PurchaseDetails
import app.rutina.feature.purchases.data.PurchaseLinkChange
import app.rutina.feature.purchases.data.PurchaseMonthRange
import app.rutina.feature.purchases.data.PurchaseOption
import app.rutina.feature.purchases.data.PurchaseOptions
import app.rutina.feature.purchases.data.PurchaseOwner
import app.rutina.feature.purchases.data.PurchasePeriod
import app.rutina.feature.purchases.data.PurchaseRemote
import app.rutina.feature.purchases.data.PurchaseRepository
import app.rutina.feature.purchases.data.PurchaseResult
import app.rutina.feature.purchases.data.PurchaseSnapshot
import app.rutina.feature.purchases.data.PurchaseSyncMonth
import app.rutina.feature.purchases.data.PurchaseSyncRequest
import app.rutina.feature.purchases.data.PurchaseSyncResponse
import app.rutina.feature.purchases.data.PurchaseTask
import app.rutina.feature.purchases.data.TaskPurchases
import app.rutina.feature.purchases.data.recentPurchaseMonths
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.math.BigInteger
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class PurchaseViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val remote = FakeRemote()
    private val sessionAccess = MutableStateFlow(SessionAccess())
    private val cache = FakeCache()
    private val cacheErrors = mutableListOf<String>()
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
    fun newPurchaseDefaultsToPlanAndKeepsUnknownPrice() =
        runTest(dispatcher) {
            viewModel.openForm()
            runCurrent()
            assertTrue(currentForm().draft.planned)
            viewModel.edit { it.copy(name = "Plan", categoryId = CATEGORY.id) }
            val plan = ITEM.copy(name = "Plan", amountKopecks = null, purchasedOn = null)
            remote.createResults.add(PurchaseResult.Success(plan))

            viewModel.save()
            runCurrent()

            val submitted = remote.creates.single().second
            assertNull(submitted.amountKopecks)
            assertNull(submitted.purchasedOn)
            assertTrue(viewModel.state.value.showingPlans)
            assertEquals(listOf(plan), viewModel.state.value.displayedPurchases)
        }

    @Test
    fun archivedConfirmationKeepsOpenDetailUntilServerReportsDeletion() =
        runTest(dispatcher) {
            val archiveDate = TODAY.minusMonths(5)
            val plan = ITEM.copy(purchasedOn = null)
            val bought = PurchaseDetails(ITEM.copy(purchasedOn = archiveDate), 2, true, remote.generation)
            remote.options = OPTIONS.copy(accountingStartsOn = archiveDate)
            cache.emulatePositions = true
            viewModel.openList()
            runCurrent()

            remote.detailResult = PurchaseResult.Success(PurchaseDetails(plan, 1, true, remote.generation))
            viewModel.openDetail(plan.id)
            runCurrent()
            viewModel.openTransition()
            runCurrent()
            viewModel.edit { it.copy(date = archiveDate) }
            remote.transitionResult = PurchaseResult.Success(EditedPurchase(bought))
            viewModel.save()
            runCurrent()

            assertEquals(bought, currentDetail().details)
            assertTrue(cache.snapshot.purchases.isEmpty())
            assertEquals(emptyList<Purchase>(), viewModel.state.value.purchases)

            remote.listResult = { PurchaseResult.Unavailable }
            viewModel.refresh()
            runCurrent()
            assertEquals(bought, currentDetail().details)

            remote.listResult = { PurchaseResult.Success(emptyList()) }
            remote.detailResult = PurchaseResult.Unavailable
            viewModel.refresh()
            runCurrent()
            assertEquals(bought, currentDetail().details)
            assertEquals(PurchaseMessage.DETAILS_FAILED, currentDetail().message)

            val updated = bought.copy(purchase = bought.purchase.copy(amountKopecks = 5000), version = 3)
            remote.detailResult = PurchaseResult.Success(updated)
            viewModel.refresh()
            runCurrent()
            assertEquals(updated, currentDetail().details)
            assertNull(currentDetail().message)
            assertEquals(emptyList<Purchase>(), viewModel.state.value.purchases)

            remote.detailResult = PurchaseResult.Rejected(ErrorCode.PURCHASE_NOT_FOUND)
            viewModel.refresh()
            runCurrent()
            assertNull(currentDetail().details)
            assertEquals(PurchaseMessage.PURCHASE_REMOVED, currentDetail().message)
        }

    @Test
    fun lostConfirmationChecksTheSameSubmissionAndIgnoresRepeatedTaps() =
        runTest(dispatcher) {
            viewModel.openForm()
            viewModel.selectPlanned(false)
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
            viewModel.selectPlanned(false)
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
            viewModel.selectPlanned(false)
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
            assertEquals(PurchaseSnapshot(listOf(ITEM), STAMP, PurchaseCachePosition(generation = remote.generation)), cache.snapshot)
            remote.listResult = { PurchaseResult.Unavailable }
            viewModel.refresh()
            runCurrent()
            assertEquals(listOf(ITEM), viewModel.state.value.purchases)
            assertEquals(STAMP, viewModel.state.value.refreshedAt)
            assertTrue(viewModel.state.value.refreshFailed)
        }

    @Test
    fun creationWaitsForSnapshotReplacementAndRemainsVisible() =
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
            viewModel.selectPlanned(false)
            runCurrent()
            fillDraft()
            remote.createResults.add(PurchaseResult.Success(ITEM))
            viewModel.save()
            runCurrent()
            assertEquals(0, remote.creates.size)
            assertTrue(currentForm().submitting)

            finishReplacement.complete(Unit)
            runCurrent()
            assertEquals(1, remote.creates.size)
            assertEquals(PurchasePage.List, viewModel.state.value.page)
            assertEquals(listOf(ITEM), viewModel.state.value.purchases)
            assertEquals(STAMP, viewModel.state.value.refreshedAt)
            assertFalse(viewModel.state.value.refreshing)
            assertEquals(PurchaseSnapshot(listOf(ITEM), STAMP, PurchaseCachePosition(generation = remote.generation)), cache.snapshot)
        }

    @Test
    fun overlappingBackgroundAndScreenRefreshUseOneExchange() =
        runTest(dispatcher) {
            val pending = CompletableDeferred<PurchaseResult<List<Purchase>>>()
            val repo = newRepository()
            val screen = PurchaseViewModel(repo, sessionAccess)
            remote.listResult = { pending.await() }

            val background = launch { assertFalse(repo.retryBackgroundRefresh()) }
            runCurrent()
            screen.refresh()
            runCurrent()
            assertEquals(1, remote.listCalls)

            pending.complete(PurchaseResult.Success(listOf(ITEM)))
            runCurrent()
            background.join()
            assertEquals(1, remote.listCalls)
            assertEquals(listOf(ITEM), screen.state.value.purchases)
            assertEquals(STAMP, screen.state.value.refreshedAt)
        }

    @Test
    fun categoryIsReloadedWithoutDiscardingOtherFieldsAndRevokedAccessClearsState() =
        runTest(dispatcher) {
            viewModel.openForm()
            viewModel.selectPlanned(false)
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
    fun catalogRefreshClearsRemovedOrReusedCategoryWithoutReloadingForm() =
        runTest(dispatcher) {
            viewModel.openForm()
            viewModel.selectPlanned(false)
            runCurrent()
            fillDraft()
            val root = CategoryEntry(CATEGORY.id, null, CATEGORY.name, 1)
            val catalog = CategoryCatalog(CategoryCursor(2, UUID(0, 1), 1), listOf(root))
            viewModel.updateCategoryCatalog(catalog)
            viewModel.selectCategory(root.id, catalog)
            val draft = currentForm().draft
            val formCalls = remote.formCalls

            viewModel.updateCategoryCatalog(catalog.copy(entries = emptyList()))
            assertEquals(draft.copy(categoryId = null, categoryGeneration = null), currentForm().draft)
            assertEquals(PurchaseMessage.CATEGORY_UNAVAILABLE, currentForm().message)
            assertEquals(formCalls, remote.formCalls)

            viewModel.updateCategoryCatalog(catalog)
            viewModel.selectCategory(root.id, catalog)
            val restored = catalog.copy(cursor = catalog.cursor.copy(generation = UUID(0, 2)))
            viewModel.updateCategoryCatalog(restored)
            assertNull(currentForm().draft.categoryId)

            viewModel.selectCategory(root.id, restored)
            remote.createResults.add(PurchaseResult.Success(ITEM))
            viewModel.save()
            runCurrent()
            assertEquals(
                restored.cursor.generation,
                remote.creates
                    .single()
                    .second.categoryGeneration,
            )
        }

    @Test
    fun staleCategoryRefusalRefreshesOnlyCatalogWhenAvailable() =
        runTest(dispatcher) {
            var categoryRefreshes = 0
            viewModel = PurchaseViewModel(newRepository(), sessionAccess) { categoryRefreshes++ }
            viewModel.openForm()
            viewModel.selectPlanned(false)
            runCurrent()
            fillDraft()
            val formCalls = remote.formCalls
            remote.createResults.add(PurchaseResult.Rejected(ErrorCode.PURCHASE_CATEGORY_UNAVAILABLE))

            viewModel.save()
            runCurrent()

            assertEquals(1, categoryRefreshes)
            assertEquals(formCalls, remote.formCalls)
            assertNull(currentForm().draft.categoryId)
            assertEquals("Note", currentForm().draft.comment)
        }

    @Test
    fun openingDatePickerAfterMidnightUsesFreshHouseDateAndKeepsDraft() =
        runTest(dispatcher) {
            viewModel.openForm()
            viewModel.selectPlanned(false)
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
            viewModel.selectPlanned(false)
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
            viewModel.selectPlanned(false)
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
            viewModel.selectPlanned(false)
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
            viewModel.selectPlanned(false)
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

    @Test
    fun editWaitsForListAndCannotOverwriteItsNewerPurchase() =
        runTest(dispatcher) {
            openLoadedEdit()
            val latest = ITEM.copy(amountKopecks = 30_000)
            val pendingList = CompletableDeferred<PurchaseResult<List<Purchase>>>()
            remote.listResult = { pendingList.await() }
            viewModel.refresh()
            runCurrent()

            remote.editResult = PurchaseResult.Rejected(ErrorCode.PURCHASE_VERSION_CONFLICT)
            viewModel.edit { it.copy(comment = "My change") }
            viewModel.save()
            runCurrent()
            assertTrue(remote.edits.isEmpty())

            pendingList.complete(PurchaseResult.Success(listOf(latest)))
            runCurrent()
            assertEquals(1L, remote.edits.single().first)
            assertEquals(PurchaseMessage.EDIT_CONFLICT, currentForm().message)
            assertPurchases(listOf(latest))
        }

    @Test
    fun listAfterDelayedEditKeepsNewerServerFields() =
        runTest(dispatcher) {
            verifyRefreshWaitsForEdit(listOf(ITEM.copy(amountKopecks = 30_000, comment = "Another edit")))
        }

    @Test
    fun listAfterDelayedEditKeepsServerDeletion() =
        runTest(dispatcher) {
            verifyRefreshWaitsForEdit(emptyList())
        }

    private fun TestScope.verifyRefreshWaitsForEdit(latest: List<Purchase>) {
        openLoadedEdit()
        val changed = ITEM.copy(comment = "My change")
        val pendingEdit = CompletableDeferred<PurchaseResult<EditedPurchase>>()
        remote.editReply = { pendingEdit.await() }
        viewModel.edit { it.copy(comment = changed.comment.orEmpty()) }
        viewModel.save()
        runCurrent()
        assertEquals(1L, remote.edits.single().first)

        remote.listResult = { PurchaseResult.Success(latest) }
        viewModel.refresh()
        runCurrent()
        assertEquals(1, remote.listCalls)
        assertPurchases(listOf(ITEM))

        pendingEdit.complete(PurchaseResult.Success(EditedPurchase(PurchaseDetails(changed, 2, true))))
        runCurrent()
        assertEquals(2, remote.listCalls)
        assertEquals(PurchasePage.List, viewModel.state.value.page)
        assertPurchases(latest)
    }

    @Test
    fun failedDetailCacheSaveReportsWarningUntilTheListIsUpdated() =
        runTest(dispatcher) {
            verifyDetailCacheFailure(removed = false)
        }

    @Test
    fun failedDetailCacheRemovalReportsWarningUntilTheListIsUpdated() =
        runTest(dispatcher) {
            verifyDetailCacheFailure(removed = true)
        }

    private fun TestScope.verifyDetailCacheFailure(removed: Boolean) {
        remote.listResult = { PurchaseResult.Success(listOf(ITEM)) }
        viewModel.openList()
        runCurrent()
        val updated = ITEM.copy(comment = "Updated on another phone")
        cache.failRemove = removed
        cache.failSave = !removed
        remote.detailResult =
            if (removed) {
                PurchaseResult.Rejected(ErrorCode.PURCHASE_NOT_FOUND)
            } else {
                PurchaseResult.Success(PurchaseDetails(updated, 2, false))
            }
        viewModel.openDetail(ITEM.id)
        runCurrent()
        val expected = if (removed) emptyList() else listOf(updated)
        assertEquals(1, cacheErrors.size)
        assertEquals(expected, viewModel.state.value.purchases)
        assertEquals(listOf(ITEM), cache.snapshot.purchases)
        assertTrue(viewModel.state.value.cacheWriteFailed)

        remote.listResult = { PurchaseResult.Unavailable }
        val restarted = newViewModel()
        restarted.openList()
        runCurrent()
        assertEquals(listOf(ITEM), restarted.state.value.purchases)

        remote.listResult = { PurchaseResult.Success(expected) }
        viewModel.refresh()
        runCurrent()
        assertPurchases(expected)
        assertFalse(viewModel.state.value.cacheWriteFailed)
    }

    @Test
    fun confirmedEditWithFailedCacheSaveStillClosesFormAndWarns() =
        runTest(dispatcher) {
            openLoadedEdit()
            val changed = ITEM.copy(comment = "Saved on the server")
            viewModel.edit { it.copy(comment = changed.comment.orEmpty()) }
            cache.failSave = true
            remote.editResult = PurchaseResult.Success(EditedPurchase(PurchaseDetails(changed, 2, true)))
            viewModel.save()
            runCurrent()
            assertEquals(PurchasePage.List, viewModel.state.value.page)
            assertEquals(listOf(changed), viewModel.state.value.purchases)
            assertEquals(listOf(ITEM), cache.snapshot.purchases)
            assertEquals(1, cacheErrors.size)
            assertTrue(viewModel.state.value.cacheWriteFailed)
        }

    @Test
    fun failedCacheRemovalAfterEditNotFoundKeepsDraftAndWarns() =
        runTest(dispatcher) {
            openLoadedEdit()
            val comment = "Keep this edit"
            viewModel.edit { it.copy(comment = comment) }
            cache.failRemove = true
            remote.editResult = PurchaseResult.Rejected(ErrorCode.PURCHASE_NOT_FOUND)
            viewModel.save()
            runCurrent()
            assertEquals(PurchaseMessage.EDIT_REMOVED, currentForm().message)
            assertEquals(comment, currentForm().draft.comment)
            assertTrue(
                viewModel.state.value.purchases
                    .isEmpty(),
            )
            assertEquals(listOf(ITEM), cache.snapshot.purchases)
            assertEquals(1, cacheErrors.size)
            assertTrue(viewModel.state.value.cacheWriteFailed)
        }

    @Test
    fun failedCacheRemovalAfterDeleteNotFoundReportsBothOutcomes() =
        runTest(dispatcher) {
            openLoadedDetail()
            cache.failRemove = true
            remote.deleteResult = PurchaseResult.Rejected(ErrorCode.PURCHASE_NOT_FOUND)
            viewModel.askDelete()
            viewModel.confirmDelete()
            runCurrent()
            assertEquals(PurchaseMessage.PURCHASE_REMOVED, currentDetail().message)
            assertTrue(
                viewModel.state.value.purchases
                    .isEmpty(),
            )
            assertEquals(listOf(ITEM), cache.snapshot.purchases)
            assertEquals(1, cacheErrors.size)
            assertTrue(viewModel.state.value.cacheWriteFailed)
        }

    @Test
    fun listRequestedDuringDetailReadRemovesTheDeletedPurchaseFromTheCardAndCache() =
        runTest(dispatcher) {
            remote.listResult = { PurchaseResult.Success(listOf(ITEM)) }
            viewModel.openList()
            runCurrent()

            val delayedDetails = CompletableDeferred<PurchaseResult<PurchaseDetails>>()
            remote.detailsResult = { delayedDetails.await() }
            viewModel.openDetail(ITEM.id)
            runCurrent()
            remote.listResult = { PurchaseResult.Success(emptyList()) }
            viewModel.refresh()
            runCurrent()
            assertEquals(1, remote.listCalls)

            delayedDetails.complete(PurchaseResult.Success(PurchaseDetails(ITEM, 1, false)))
            runCurrent()
            assertEquals(2, remote.listCalls)
            assertTrue(
                viewModel.state.value.purchases
                    .isEmpty(),
            )
            assertTrue(cache.snapshot.purchases.isEmpty())
            assertNull(currentDetail().details)
            assertEquals(PurchaseMessage.DETAILS_REFRESH_REQUIRED, currentDetail().message)

            remote.detailsResult = { PurchaseResult.Rejected(ErrorCode.PURCHASE_NOT_FOUND) }
            viewModel.refreshDetails()
            runCurrent()
            assertEquals(PurchaseMessage.PURCHASE_REMOVED, currentDetail().message)
        }

    @Test
    fun detailRequestedDuringListRefreshUsesTheUpdatedPurchase() =
        runTest(dispatcher) {
            val pendingList = CompletableDeferred<PurchaseResult<List<Purchase>>>()
            remote.listResult = { pendingList.await() }
            remote.detailResult = PurchaseResult.Success(PurchaseDetails(ITEM, 1, false))
            viewModel.openList()
            runCurrent()
            viewModel.openDetail(ITEM.id)
            runCurrent()
            assertEquals(0, remote.detailCalls)

            val updated = ITEM.copy(amountKopecks = 20_000)
            val details = PurchaseDetails(updated, 2, false)
            remote.detailResult = PurchaseResult.Success(details)
            pendingList.complete(PurchaseResult.Success(listOf(updated)))
            runCurrent()
            assertEquals(1, remote.detailCalls)
            assertEquals(listOf(updated), viewModel.state.value.purchases)
            assertEquals(listOf(updated), cache.snapshot.purchases)
            assertEquals(details, currentDetail().details)
        }

    @Test
    fun refreshedListClosesConfirmationForThePreviousVersion() =
        runTest(dispatcher) {
            remote.detailResult = PurchaseResult.Success(PurchaseDetails(ITEM, 1, true))
            viewModel.openDetail(ITEM.id)
            runCurrent()
            viewModel.askDelete()
            assertEquals(Deletion.Confirm, currentDetail().deletion)

            val updated = ITEM.copy(amountKopecks = 20_000)
            remote.listResult = { PurchaseResult.Success(listOf(updated)) }
            viewModel.refresh()
            runCurrent()
            viewModel.confirmDelete()

            assertEquals(listOf(updated), viewModel.state.value.purchases)
            assertEquals(PurchaseMessage.DELETE_CHANGED, currentDetail().message)
            assertNull(currentDetail().details)
            assertNull(currentDetail().deletion)
            assertEquals(0, remote.issues)
            assertTrue(remote.deletes.isEmpty())
        }

    @Test
    fun anotherPurchaseCanBeViewedButCannotReplaceTheSuspendedEdit() =
        runTest(dispatcher) {
            val other = ITEM.copy(id = 2)
            remote.listResult = { PurchaseResult.Success(listOf(ITEM, other)) }
            remote.detailResult = PurchaseResult.Success(PurchaseDetails(ITEM, 1, false))
            viewModel.openDetail(ITEM.id)
            runCurrent()
            viewModel.openEdit()
            runCurrent()
            viewModel.edit { it.copy(comment = "Keep this edit") }
            remote.editResult = PurchaseResult.Unknown
            viewModel.save()
            runCurrent()
            remote.editResult = PurchaseResult.Rejected(ErrorCode.PURCHASE_RESULT_UNAVAILABLE)
            viewModel.checkResult()
            runCurrent()
            assertEquals(PurchaseMessage.RESULT_UNAVAILABLE, currentForm().message)
            viewModel.updateListFromForm()
            runCurrent()

            remote.detailResult = PurchaseResult.Success(PurchaseDetails(other, 1, false))
            viewModel.openDetail(other.id)
            runCurrent()
            assertEquals(other, currentDetail().details?.purchase)
            viewModel.openEdit()
            assertEquals(other.id, currentDetail().id)
            viewModel.closeDetail()
            viewModel.backFromList()
            assertEquals(ITEM.id, currentForm().baseline?.purchase?.id)
            assertEquals("Keep this edit", currentForm().draft.comment)
            assertNull(viewModel.state.value.suspendedForm)
        }

    @Test
    fun conflictingEditKeepsInputAndRebasesOnlyAfterChoosingTheCurrentVersion() =
        runTest(dispatcher) {
            remote.detailResult = PurchaseResult.Success(PurchaseDetails(ITEM, 1, false))
            viewModel.openDetail(ITEM.id)
            runCurrent()
            viewModel.openEdit()
            runCurrent()
            viewModel.edit { it.copy(comment = "My change") }
            remote.editResult = PurchaseResult.Rejected(ErrorCode.PURCHASE_VERSION_CONFLICT)
            viewModel.save()
            runCurrent()
            assertEquals(PurchaseMessage.EDIT_CONFLICT, currentForm().message)
            assertEquals("My change", currentForm().draft.comment)
            assertEquals(1L, remote.edits.single().first)

            remote.detailResult = PurchaseResult.Unavailable
            viewModel.viewCurrentPurchase()
            runCurrent()
            assertTrue(currentForm().conflict?.failed == true)
            assertEquals("My change", currentForm().draft.comment)

            val changed = ITEM.copy(amountKopecks = 20_000)
            remote.detailResult = PurchaseResult.Success(PurchaseDetails(changed, 2, false))
            viewModel.viewCurrentPurchase()
            runCurrent()
            assertEquals(changed, currentForm().conflict?.latest?.purchase)
            viewModel.editCurrentPurchase()
            runCurrent()
            assertEquals("200.00", currentForm().draft.amount)
            assertEquals("My change", currentForm().earlierDraft?.draft?.comment)
            assertEquals(ITEM.comment, currentForm().draft.comment)

            viewModel.edit { it.copy(comment = "My updated change") }
            viewModel.save()
            runCurrent()
            assertEquals(2L, remote.edits.last().first)
            assertEquals("My updated change", currentForm().draft.comment)
            val third = changed.copy(comment = "Newest")
            remote.detailResult = PurchaseResult.Success(PurchaseDetails(third, 3, false))
            viewModel.viewCurrentPurchase()
            runCurrent()
            viewModel.keepCurrentPurchase()
            assertEquals(third, (viewModel.state.value.page as PurchasePage.Detail).details?.purchase)
            assertEquals(2, remote.edits.size)
        }

    @Test
    fun removedEditedPurchaseRequiresAnExplicitNewDraftAndSave() =
        runTest(dispatcher) {
            remote.detailResult = PurchaseResult.Success(PurchaseDetails(ITEM, 1, false))
            viewModel.openDetail(ITEM.id)
            runCurrent()
            viewModel.openEdit()
            runCurrent()
            viewModel.edit { it.copy(comment = "Keep this") }
            remote.editResult = PurchaseResult.Rejected(ErrorCode.PURCHASE_NOT_FOUND)
            viewModel.save()
            runCurrent()
            assertEquals(PurchaseMessage.EDIT_REMOVED, currentForm().message)
            assertEquals("Keep this", currentForm().draft.comment)
            assertTrue(cache.snapshot.purchases.isEmpty())
            assertTrue(remote.creates.isEmpty())

            viewModel.createFromRemoved()
            runCurrent()
            assertNull(currentForm().baseline)
            assertEquals("Keep this", currentForm().draft.comment)
            assertTrue(remote.creates.isEmpty())
        }

    @Test
    fun deletionRequiresAdminConfirmationAgainAfterConflictAndReplaysTheOriginalRequest() =
        runTest(dispatcher) {
            remote.detailResult = PurchaseResult.Success(PurchaseDetails(ITEM, 1, false))
            viewModel.openDetail(ITEM.id)
            runCurrent()
            viewModel.askDelete()
            viewModel.confirmDelete()
            runCurrent()
            assertNull(currentDetail().deletion)
            assertTrue(remote.deletes.isEmpty())

            remote.detailResult = PurchaseResult.Success(PurchaseDetails(ITEM, 1, true))
            viewModel.refreshDetails()
            runCurrent()
            viewModel.askDelete()
            assertEquals(Deletion.Confirm, currentDetail().deletion)
            viewModel.cancelDelete()
            viewModel.confirmDelete()
            runCurrent()
            assertEquals(0, remote.issues)

            val changed = ITEM.copy(amountKopecks = 20_000)
            remote.detailResult = PurchaseResult.Success(PurchaseDetails(changed, 2, true))
            remote.deleteResult = PurchaseResult.Rejected(ErrorCode.PURCHASE_VERSION_CONFLICT)
            viewModel.askDelete()
            viewModel.confirmDelete()
            runCurrent()
            assertEquals(1L, remote.deletes.single().first)
            assertEquals(PurchaseMessage.DELETE_CHANGED, currentDetail().message)
            assertEquals(changed, currentDetail().details?.purchase)
            assertNull(currentDetail().deletion)

            remote.deleteResult = PurchaseResult.Unknown
            viewModel.askDelete()
            viewModel.confirmDelete()
            runCurrent()
            assertTrue(currentDetail().deletion is Deletion.Unknown)
            assertEquals(2L, remote.deletes.last().first)
            assertEquals(listOf(changed), cache.snapshot.purchases)

            remote.deleteResult = PurchaseResult.Success(Unit)
            viewModel.checkDeleteResult()
            runCurrent()
            assertEquals(remote.deletes[1], remote.deletes[2])
            assertEquals(2, remote.issues)
            assertEquals(PurchasePage.List, viewModel.state.value.page)
            assertTrue(cache.snapshot.purchases.isEmpty())
        }

    @Test
    fun firstAndLastRejectedInputsSurviveRebaseAndCreationAfterRemoval() =
        runTest(dispatcher) {
            openLoadedEdit()
            viewModel.edit { it.copy(comment = "First comment", name = "My name") }
            val original = currentForm().draft
            remote.editResult = PurchaseResult.Rejected(ErrorCode.PURCHASE_VERSION_CONFLICT)
            for (version in 2L..3L) {
                val rejectedDraft = currentForm().draft
                viewModel.save()
                runCurrent()
                assertEquals(PurchaseMessage.EDIT_CONFLICT, currentForm().message)
                val latest = ITEM.copy(amountKopecks = 10_000 * version)
                remote.detailResult = PurchaseResult.Success(PurchaseDetails(latest, version, true))
                viewModel.viewCurrentPurchase()
                runCurrent()
                viewModel.editCurrentPurchase()
                runCurrent()
                assertEquals(original, currentForm().earlierDraft?.draft)
                assertEquals(rejectedDraft.takeUnless { it == original }, currentForm().lastRejectedDraft?.draft)
                if (version == 2L) viewModel.edit { it.copy(name = original.name, comment = "Comment added after first conflict") }
            }
            assertEquals(ITEM.comment, currentForm().draft.comment)
            assertEquals("Comment added after first conflict", currentForm().lastRejectedDraft?.draft?.comment)
            val lastAttempt = currentForm().draft
            val lastRejected = currentForm().lastRejectedDraft
            remote.editResult = PurchaseResult.Rejected(ErrorCode.PURCHASE_NOT_FOUND)
            viewModel.save()
            runCurrent()
            assertEquals(PurchaseMessage.EDIT_REMOVED, currentForm().message)
            assertEquals(original, currentForm().earlierDraft?.draft)
            assertEquals(lastRejected, currentForm().lastRejectedDraft)
            viewModel.createFromRemoved()
            runCurrent()
            assertEquals(lastAttempt, currentForm().draft)
            assertEquals(original, currentForm().earlierDraft?.draft)
            assertEquals(lastRejected, currentForm().lastRejectedDraft)
            assertNull(currentForm().baseline)
            assertTrue(remote.creates.isEmpty())
        }

    @Test
    fun editRetryKeepsOriginalVersionSubmissionAndFields() =
        runTest(dispatcher) {
            openLoadedEdit()
            viewModel.edit { it.copy(comment = "With the original payload") }
            remote.editResult = PurchaseResult.Unknown
            viewModel.save()
            runCurrent()
            assertEquals(PurchaseMessage.UNKNOWN_RESULT, currentForm().message)
            val submission = currentForm().pending?.id
            assertEquals(submission, remote.editSubmissions.single())

            val current = ITEM.copy(comment = "Already edited again")
            remote.editResult = PurchaseResult.Success(EditedPurchase(PurchaseDetails(current, 3, true)))
            viewModel.checkResult()
            runCurrent()
            assertEquals(1, remote.issues)
            assertEquals(listOf(submission, submission), remote.editSubmissions)
            assertEquals(remote.edits.first(), remote.edits.last())
            assertEquals(PurchasePage.List, viewModel.state.value.page)
            assertPurchases(listOf(current))
        }

    @Test
    fun revokedAccessDuringEditDiscardsDraftAndLateReply() =
        runTest(dispatcher) {
            openLoadedEdit()
            val pendingEdit = CompletableDeferred<PurchaseResult<EditedPurchase>>()
            remote.editReply = { pendingEdit.await() }
            viewModel.edit { it.copy(comment = "Local draft") }
            viewModel.save()
            runCurrent()
            assertTrue(currentForm().submitting)

            revokeAccess()
            pendingEdit.complete(PurchaseResult.Success(EditedPurchase(PurchaseDetails(ITEM.copy(comment = "Late"), 2, true))))
            runCurrent()
            assertEquals(PurchaseState(), viewModel.state.value)
            assertEquals(listOf(ITEM), cache.snapshot.purchases)
        }

    @Test
    fun revokedAccessWhileCheckingDeletionDiscardsPendingResult() =
        runTest(dispatcher) {
            openLoadedDetail()
            remote.deleteResult = PurchaseResult.Unknown
            viewModel.askDelete()
            viewModel.confirmDelete()
            runCurrent()
            assertTrue(currentDetail().deletion is Deletion.Unknown)

            val pendingDelete = CompletableDeferred<PurchaseResult<Unit>>()
            remote.deleteReply = { pendingDelete.await() }
            viewModel.checkDeleteResult()
            runCurrent()
            assertEquals(Deletion.Submitting(admitted = true), currentDetail().deletion)

            revokeAccess()
            pendingDelete.complete(PurchaseResult.Success(Unit))
            runCurrent()
            assertEquals(PurchaseState(), viewModel.state.value)
            assertEquals(listOf(ITEM), cache.snapshot.purchases)
        }

    private fun TestScope.openLoadedDetail() {
        remote.listResult = { PurchaseResult.Success(listOf(ITEM)) }
        viewModel.openList()
        runCurrent()
        remote.detailResult = PurchaseResult.Success(PurchaseDetails(ITEM, 1, true))
        viewModel.openDetail(ITEM.id)
        runCurrent()
    }

    private fun TestScope.openLoadedEdit() {
        openLoadedDetail()
        viewModel.openEdit()
        runCurrent()
    }

    private fun assertPurchases(expected: List<Purchase>) {
        assertEquals(expected, viewModel.state.value.purchases)
        assertEquals(expected, cache.snapshot.purchases)
    }

    private fun TestScope.revokeAccess() {
        session = LocalSession(accountId = session.accountId)
        sessionAccess.value = SessionAccess(AuthOutcome.INVALID_SESSION)
        runCurrent()
    }

    @Test
    fun reviewBackgroundRecoveryIsVisibleOnOfflineReturn() =
        runTest(dispatcher) {
            val permissions = MutableStateFlow(PurchaseHomeAccess())
            val repository = newRepository(permissions)
            viewModel = PurchaseViewModel(repository, sessionAccess)
            remote.listResult = { PurchaseResult.Success(listOf(ITEM)) }
            viewModel.openList()
            runCurrent()
            session = session.copy(offlineAllowed = false)
            permissions.value = PurchaseHomeAccess(blocked = true)
            runCurrent()
            assertTrue(viewModel.state.value.homeNotConfigured)
            assertFalse(repository.retryBackgroundRefresh())
            assertTrue(session.offlineAllowed)
            assertFalse(permissions.value.blocked)
            remote.listResult = { PurchaseResult.Unavailable }
            viewModel.refresh()
            runCurrent()
            assertEquals(listOf(ITEM), viewModel.state.value.purchases)
            assertFalse("A successful background full sync should unlock the cached screen", viewModel.state.value.homeNotConfigured)
        }

    @Test
    fun lateSnapshotCannotReopenPurchasesAfterHomeAccessIsBlocked() =
        runTest(dispatcher) {
            val permissions = MutableStateFlow(PurchaseHomeAccess())
            val repository = newRepository(permissions)
            viewModel = PurchaseViewModel(repository, sessionAccess)
            val readStarted = CompletableDeferred<Unit>()
            val finishRead = CompletableDeferred<Unit>()
            cache.beforeRead = {
                readStarted.complete(Unit)
                finishRead.await()
            }
            remote.listResult = { PurchaseResult.Success(listOf(ITEM)) }
            viewModel.openList()
            runCurrent()
            assertTrue(readStarted.isCompleted)

            remote.formResult = {
                session = session.copy(offlineAllowed = false, purchasesBlocked = true)
                permissions.value = PurchaseHomeAccess(blocked = true)
                PurchaseResult.Rejected(ErrorCode.PURCHASE_HOME_NOT_CONFIGURED)
            }
            val formRequest = launch { repository.form { error("Late form result") } }
            runCurrent()
            assertTrue(formRequest.isCompleted)
            assertTrue(viewModel.state.value.homeNotConfigured)

            finishRead.complete(Unit)
            runCurrent()
            assertTrue(viewModel.state.value.homeNotConfigured)
            assertTrue(
                viewModel.state.value.purchases
                    .isEmpty(),
            )
            assertFalse(viewModel.state.value.refreshing)
        }

    @Test
    fun detailsAreNotPublishedIfAccessIsBlockedDuringTheCacheWrite() =
        runTest(dispatcher) {
            val permissions = MutableStateFlow(PurchaseHomeAccess())
            val repository = newRepository(permissions)
            val writeStarted = CompletableDeferred<Unit>()
            val finishWrite = CompletableDeferred<Unit>()
            cache.beforeSave = {
                writeStarted.complete(Unit)
                finishWrite.await()
            }
            remote.detailResult = PurchaseResult.Success(PurchaseDetails(ITEM, 1L, true))
            val request = launch { repository.details(ITEM.id) { error("Late details result") } }
            runCurrent()
            assertTrue(writeStarted.isCompleted)

            permissions.value = PurchaseHomeAccess(blocked = true)
            finishWrite.complete(Unit)
            runCurrent()
            assertTrue(request.isCompleted)
        }

    @Test
    fun offlineReturnUsesBackgroundSnapshotAndForgetsTheRemovedArchiveMonth() =
        runTest(dispatcher) {
            val repository = newRepository()
            viewModel = PurchaseViewModel(repository, sessionAccess)
            cache.emulatePositions = true
            val removed = ITEM.copy(id = ITEM.id + 1)
            val archiveMonth = YearMonth.from(TODAY).minusMonths(3)
            val archive = ITEM.copy(id = ITEM.id + 2, purchasedOn = archiveMonth.atDay(1))
            val changed = ITEM.copy(amountKopecks = checkNotNull(ITEM.amountKopecks) + 10)
            remote.listResult = { PurchaseResult.Success(listOf(ITEM, removed, archive)) }
            viewModel.openList()
            runCurrent()
            viewModel.selectMonth(archiveMonth)
            runCurrent()
            assertEquals(listOf(archive), viewModel.state.value.displayedPurchases)

            remote.generation = UUID(0, 2)
            remote.stamp = STAMP.plusSeconds(60)
            remote.listResult = { PurchaseResult.Success(listOf(changed)) }
            assertFalse(repository.retryBackgroundRefresh())
            remote.listResult = { PurchaseResult.Unavailable }
            viewModel.refresh()
            runCurrent()

            val state = viewModel.state.value
            assertTrue(state.refreshFailed)
            assertEquals(listOf(changed), state.purchases)
            assertEquals(remote.stamp, state.refreshedAt)
            assertEquals(remote.generation, state.syncGeneration)
            assertFalse(archiveMonth in state.periodStamps)
            assertNull(state.listStamp)
            assertTrue(state.displayedPurchases.isEmpty())
        }

    @Test
    fun reviewFirstPurchaseInNewMonthAppearsAfterSave() =
        runTest(dispatcher) {
            cache.emulatePositions = true
            viewModel.openList()
            runCurrent()
            assertEquals(YearMonth.of(2026, 11), viewModel.state.value.currentMonth)
            val december = LocalDate.of(2026, 12, 1)
            remote.options = OPTIONS.copy(today = december)
            viewModel.openForm()
            viewModel.selectPlanned(false)
            runCurrent()
            fillDraft()
            val saved = ITEM.copy(purchasedOn = december)
            remote.createResults.add(PurchaseResult.Success(saved))
            remote.listResult = { PurchaseResult.Unavailable }
            viewModel.save()
            runCurrent()
            assertEquals(
                december,
                remote.creates
                    .single()
                    .second.purchasedOn,
            )
            assertEquals(PurchasePage.List, viewModel.state.value.page)
            assertEquals(listOf(saved), viewModel.state.value.displayedPurchases)
            assertEquals(2, remote.listCalls)
        }

    @Test
    fun reviewGenerationChangePreservesUnknownCreateResult() =
        runTest(dispatcher) {
            cache.emulatePositions = true
            viewModel.openList()
            runCurrent()
            viewModel.openForm()
            viewModel.selectPlanned(false)
            runCurrent()
            fillDraft()
            remote.createResults.add(PurchaseResult.Unknown)
            viewModel.save()
            runCurrent()
            assertTrue(currentForm().uncertain)
            remote.generation = UUID(0, 2)
            remote.listResult = { PurchaseResult.Success(listOf(ITEM)) }
            viewModel.refresh()
            runCurrent()
            assertEquals(listOf(ITEM), viewModel.state.value.purchases)
            assertTrue("A changed generation does not prove the uncertain create was rolled back", currentForm().uncertain)
        }

    @Test
    fun denialWhileIssuingSubmissionKeepsTheDraftReadyToSaveAfterRecovery() =
        runTest(dispatcher) {
            val permissions = MutableStateFlow(PurchaseHomeAccess())
            val repository = newRepository(permissions)
            viewModel = PurchaseViewModel(repository, sessionAccess)
            viewModel.openForm()
            viewModel.selectPlanned(false)
            runCurrent()
            fillDraft()
            val draft = currentForm().draft
            remote.issueReply = {
                permissions.value = PurchaseHomeAccess(blocked = true)
                PurchaseResult.Rejected(ErrorCode.PURCHASE_HOME_NOT_CONFIGURED)
            }

            viewModel.save()
            runCurrent()
            assertTrue(remote.creates.isEmpty())
            assertTrue(viewModel.state.value.homeNotConfigured)
            assertEquals(PurchaseMessage.HOME_NOT_CONFIGURED, currentForm().message)

            viewModel.refresh()
            runCurrent()
            assertFalse(viewModel.state.value.homeNotConfigured)
            assertFalse(currentForm().uncertain)
            assertEquals(draft, currentForm().draft)
            assertEquals(OPTIONS, currentForm().options)
            assertTrue(remote.creates.isEmpty())
        }

    @Test
    fun offlineReturnPreservesUnknownDeleteWarningAfterBackgroundGenerationChange() =
        runTest(dispatcher) {
            val repository = newRepository()
            viewModel = PurchaseViewModel(repository, sessionAccess)
            cache.emulatePositions = true
            remote.listResult = { PurchaseResult.Success(listOf(ITEM)) }
            viewModel.openList()
            runCurrent()
            remote.detailResult = PurchaseResult.Success(PurchaseDetails(ITEM, 1, true))
            viewModel.openDetail(ITEM.id)
            runCurrent()
            remote.deleteResult = PurchaseResult.Unknown
            viewModel.askDelete()
            viewModel.confirmDelete()
            runCurrent()
            assertEquals(PurchaseMessage.UNKNOWN_RESULT, currentDetail().message)

            remote.generation = UUID(0, 2)
            assertFalse(repository.retryBackgroundRefresh())
            remote.listResult = { PurchaseResult.Unavailable }
            viewModel.refresh()
            runCurrent()

            assertEquals(remote.generation, viewModel.state.value.syncGeneration)
            assertNull(currentDetail().details)
            assertEquals(PurchaseMessage.RESULT_UNAVAILABLE, currentDetail().message)
            viewModel.refreshDetails()
            viewModel.checkDeleteResult()
            runCurrent()
            assertEquals(PurchaseMessage.RESULT_UNAVAILABLE, currentDetail().message)
            assertEquals(1, remote.detailCalls)
            assertEquals(1, remote.deletes.size)
        }

    @Test
    fun financeRetryReusesSubmissionAndConfirmedSaveSurvivesFailedRefresh() =
        runTest(dispatcher) {
            val finance = FinanceViewModel(newRepository())
            remote.incomes = emptyList()
            finance.refresh()
            runCurrent()
            finance.editIncome(null)
            val draft = checkNotNull(finance.state.value.editor).copy(amount = "33,10", categoryId = 3, comment = "Draft")
            finance.updateEditor(draft)
            remote.financeReply = { PurchaseResult.Unknown }
            finance.saveIncome()
            runCurrent()
            assertTrue(finance.state.value.retryResult)
            assertEquals(draft, finance.state.value.editor)
            remote.financeReply = { PurchaseResult.Success(Unit) }
            remote.listResult = { PurchaseResult.Unavailable }

            finance.retryResult()
            runCurrent()

            assertEquals(1, remote.issues)
            assertEquals(2, remote.financeCommands.size)
            assertEquals(remote.financeCommands[0], remote.financeCommands[1])
            assertFalse(finance.state.value.retryResult)
            assertNull(finance.state.value.editor)
            assertTrue(finance.state.value.refreshFailed)
        }

    @Test
    fun financeAccessDeniedDuringMutationDiscardsTheLateSuccess() =
        runTest(dispatcher) {
            val permissions = MutableStateFlow(PurchaseHomeAccess())
            val finance = FinanceViewModel(newRepository(permissions))
            remote.incomes = emptyList()
            finance.refresh()
            runCurrent()
            finance.editIncome(null)
            finance.updateEditor(checkNotNull(finance.state.value.editor).copy(amount = "33,10", categoryId = 3))
            val reply = CompletableDeferred<PurchaseResult<Unit>>()
            remote.financeReply = { reply.await() }
            finance.saveIncome()
            runCurrent()
            assertEquals(1, remote.financeCommands.size)
            permissions.value = PurchaseHomeAccess(blocked = true)
            runCurrent()
            reply.complete(PurchaseResult.Success(Unit))
            runCurrent()

            assertNull(finance.state.value.finance)
            assertNull(finance.state.value.editor)
            assertFalse(finance.state.value.retryResult)
            assertEquals(1, remote.listCalls)
        }

    @Test
    fun financeConflictOpensCurrentIncomeAndKeepsPreviousInput() =
        runTest(dispatcher) {
            val finance = FinanceViewModel(newRepository())
            val original = Income(1, 100, TODAY, 3, "Old comment", 1)
            val latest = original.copy(categoryId = 4, version = 2)
            remote.incomes = listOf(original)
            finance.refresh()
            runCurrent()
            finance.editIncome(original)
            finance.updateEditor(checkNotNull(finance.state.value.editor).copy(comment = "My comment"))
            remote.incomes = listOf(latest)
            remote.incomeDetails = PurchaseResult.Success(latest)

            finance.saveIncome()
            runCurrent()

            assertTrue(finance.state.value.conflict)
            assertEquals(latest, finance.state.value.conflictIncome)
            finance.useLatest()
            val draft = checkNotNull(finance.state.value.editor)
            assertEquals(latest, draft.original)
            assertEquals(latest.categoryId, draft.categoryId)
            assertEquals(latest.comment, draft.comment)
            assertEquals(
                "My comment",
                finance.state.value.previousEditor
                    ?.comment,
            )
        }

    @Test
    fun financeConflictDoesNotRebindIncomeOrCategoryInAnotherGeneration() =
        runTest(dispatcher) {
            val finance = FinanceViewModel(newRepository())
            val original = Income(1, 100, TODAY, 3, "My original income", 1)
            remote.incomes = listOf(original)
            finance.refresh()
            runCurrent()
            finance.editIncome(original)

            remote.generation = UUID(0, 2)
            remote.incomes = listOf(original.copy(comment = "Different income"))

            finance.saveIncome()
            runCurrent()

            assertTrue(finance.state.value.generationChanged)
            assertEquals(0, remote.incomeLookupCalls)
            finance.useLatest()
            assertEquals(
                original,
                finance.state.value.editor
                    ?.original,
            )
            finance.startNewFromConflict()
            val draft = checkNotNull(finance.state.value.editor)
            assertEquals(remote.generation, draft.generation)
            assertEquals(original.comment, draft.comment)
            assertNull(draft.original)
            assertNull(draft.categoryId)
        }

    @Test
    fun selectedIncomeFollowsExchangeAfterDeleteConflict() =
        runTest(dispatcher) {
            val finance = FinanceViewModel(newRepository())
            val original = Income(1, 10000, TODAY, 3, null, 1)
            val moved = original.copy(amount = 20000, date = TODAY.minusMonths(4), version = 2)
            remote.incomes = listOf(original)
            finance.refresh()
            runCurrent()
            finance.showIncome(original.id)
            remote.incomes = listOf(moved)
            remote.incomeDetails = PurchaseResult.Success(moved)

            finance.deleteIncome(FinanceChange.Delete(remote.generation, original))
            runCurrent()
            finance.useLatest()
            assertEquals(moved, finance.state.value.income)

            val updatedOutsideWindow = moved.copy(amount = 25000, version = 3)
            remote.incomes = listOf(updatedOutsideWindow)
            remote.incomeDetails = PurchaseResult.Success(updatedOutsideWindow)
            finance.refreshVisible()
            runCurrent()
            assertEquals(updatedOutsideWindow, finance.state.value.income)
            assertEquals(2, remote.incomeLookupCalls)

            val inWindow = updatedOutsideWindow.copy(amount = 30000, date = TODAY, version = 4)
            remote.incomes = listOf(inWindow)
            finance.refreshVisible()
            runCurrent()
            assertEquals(inWindow, finance.state.value.income)
            assertEquals(2, remote.incomeLookupCalls)

            remote.incomes = emptyList()
            remote.incomeDetails = PurchaseResult.Rejected(ErrorCode.INCOME_NOT_FOUND)
            finance.refreshVisible()
            runCurrent()
            assertNull(finance.state.value.income)
            assertNull(finance.state.value.selectedIncome)
            assertEquals(R.string.finance_missing, finance.state.value.message)

            remote.incomes = listOf(inWindow)
            finance.refreshVisible()
            runCurrent()
            finance.showIncome(inWindow.id)
            remote.generation = UUID(0, 2)
            finance.refreshVisible()
            runCurrent()
            assertNull(finance.state.value.income)
            assertNull(finance.state.value.selectedIncome)
            assertEquals(3, remote.incomeLookupCalls)
        }

    @Test
    fun financeExchangeRequestsCatalogRefreshAndKeepsTheOpenDraft() =
        runTest(dispatcher) {
            cache.emulatePositions = true
            val positions = mutableListOf<PurchaseCachePosition>()
            val finance = FinanceViewModel(newRepository(), positions::add)
            remote.incomes = emptyList()
            finance.refresh()
            runCurrent()
            assertEquals(listOf(remote.generation), positions.map { it.generation })
            finance.editIncome(null)
            val draft = checkNotNull(finance.state.value.editor).copy(amount = "330", categoryId = 3, comment = "Draft")
            finance.updateEditor(draft)

            finance.refreshVisible()
            runCurrent()

            assertEquals(listOf(remote.generation, remote.generation), positions.map { it.generation })
            assertEquals(draft, finance.state.value.editor)
        }

    @Test
    fun financeRefreshClearsNetworkErrorWithoutRevisitingPreviouslySelectedArchive() =
        runTest(dispatcher) {
            val finance = FinanceViewModel(newRepository())
            remote.incomes = emptyList()
            val archive = YearMonth.from(TODAY).minusMonths(3)

            finance.refresh(archive)
            runCurrent()
            remote.listResult = { PurchaseResult.Unavailable }
            finance.refreshBalance()
            runCurrent()
            assertTrue(finance.state.value.refreshFailed)

            remote.listResult = { PurchaseResult.Success(emptyList()) }
            finance.refreshBalance()
            runCurrent()

            assertFalse(finance.state.value.refreshFailed)
            assertTrue(finance.state.value.online)
            assertEquals(archive, finance.state.value.selectedMonth)
            assertEquals(listOf(archive, null, null), remote.requestedMonths)
        }

    @Test
    fun unknownDetachRemainsAvailableForItsOwnPurchaseAndReusesSubmission() =
        runTest(dispatcher) {
            val links = PurchaseLinksViewModel(newRepository())
            val original = PurchaseDetails(ITEM.copy(taskId = 42), 5, true, remote.generation, "Filter")
            remote.linkReplies.add(PurchaseResult.Unknown)
            remote.linkReplies.add(PurchaseResult.Success(Unit))
            links.detach(original)
            runCurrent()
            val sent = remote.linkCommands.single()

            links.open(99)
            runCurrent()
            assertEquals(
                sent.first,
                links.state.value.detachments[ITEM.id]
                    ?.pending
                    ?.id,
            )
            assertEquals(
                LinkNotice.UNCONFIRMED,
                links.state.value.detachments[ITEM.id]
                    ?.notice,
            )
            links.retryDetach(ITEM.id)
            runCurrent()

            assertEquals(listOf(sent, sent), remote.linkCommands)
            assertTrue(
                links.state.value.detachments[ITEM.id]
                    ?.applied == true,
            )
            links.dismissDetach(ITEM.id)
            assertTrue(
                links.state.value.detachments
                    .isEmpty(),
            )
        }

    @Test
    fun taskLinkLoadSurvivesItsOwnGenerationReplacement() =
        runTest(dispatcher) {
            cache.emulatePositions = true
            val links = PurchaseLinksViewModel(newRepository())
            links.open(42)
            runCurrent()
            assertEquals(
                remote.generation,
                links.state.value.loaded
                    ?.target
                    ?.generation,
            )

            cache.beforeReplace = { yield() }
            remote.generation = UUID(0, 2)
            links.refresh()
            runCurrent()

            assertEquals(42L, links.state.value.taskId)
            assertEquals(
                remote.generation,
                links.state.value.loaded
                    ?.target
                    ?.generation,
            )
            assertTrue(links.state.value.online)
            assertFalse(links.state.value.loading)
        }

    @Test
    fun attachmentConflictKeepsEnteredDetailsUntilMemberChoosesCurrentVersion() =
        runTest(dispatcher) {
            cache.emulatePositions = true
            val links = PurchaseLinksViewModel(newRepository())
            val entered = PurchaseDetails(ITEM, 2, true, remote.generation)
            val latest = entered.copy(purchase = ITEM.copy(amountKopecks = 3_600), version = 3)
            remote.availableChoices = listOf(entered)
            remote.detailResult = PurchaseResult.Success(latest)
            remote.linkReplies.add(PurchaseResult.Rejected(ErrorCode.PURCHASE_VERSION_CONFLICT))
            remote.linkReplies.add(PurchaseResult.Success(Unit))
            links.open(42)
            runCurrent()
            links.choose()
            runCurrent()
            links.toggle(entered)
            links.attach()
            runCurrent()

            assertEquals(LinkNotice.CONFLICT, links.state.value.notice)
            links.compareSelection()
            runCurrent()
            assertEquals(LinkComparison(listOf(entered), mapOf(ITEM.id to latest)), links.state.value.comparison)
            assertEquals(entered, links.state.value.selected[ITEM.id])
            links.editCurrentSelection()
            assertEquals(latest, links.state.value.selected[ITEM.id])
            links.attach()
            runCurrent()

            assertEquals(
                listOf(2L, 3L),
                remote.linkCommands.map {
                    it.second.purchases
                        .single()
                        .version
                },
            )
            assertFalse(links.state.value.choosing)
        }

    private fun newViewModel(): PurchaseViewModel = PurchaseViewModel(newRepository(), sessionAccess)

    private fun newRepository(
        permissions: MutableStateFlow<PurchaseHomeAccess> = MutableStateFlow(PurchaseHomeAccess()),
    ): PurchaseRepository {
        val generation = MutableStateFlow<UUID?>(null)
        return PurchaseRepository(
            remote,
            cache,
            session = { session.takeIf { it.token != null } },
            setOfflineAccess = { expected, allowed, home ->
                if (expected.token == session.token) {
                    session = session.copy(offlineAllowed = allowed, purchasesBlocked = false)
                    if (allowed && permissions.value.blocked) permissions.value = PurchaseHomeAccess(epoch = home.epoch)
                    true
                } else {
                    false
                }
            },
            logError = {
                check(cache.failSave || cache.failRemove) { it }
                cacheErrors.add(it)
            },
            homeAccess = permissions,
            replacementGeneration = generation,
            confirmGeneration = { _, _, confirmed ->
                if (generation.value != null && generation.value != confirmed) {
                    session = session.copy(offlineAllowed = false, categoryOfflineAllowed = false)
                }
                generation.value = confirmed
                true
            },
            now = { STAMP },
        )
    }

    private fun currentForm(): PurchasePage.Form = viewModel.state.value.page as PurchasePage.Form

    private fun currentDetail(): PurchasePage.Detail = viewModel.state.value.page as PurchasePage.Detail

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
        var detailCalls = 0
            private set
        val creates = mutableListOf<Pair<UUID, NewPurchase>>()
        val createResults = ArrayDeque<PurchaseResult<Purchase>>()
        var generation = UUID(0, 1)
        var incomes: List<Income>? = null
        var incomeDetails: PurchaseResult<Income> = PurchaseResult.Unavailable
        var incomeLookupCalls = 0
            private set
        val requestedMonths = mutableListOf<YearMonth?>()
        val financeCommands = mutableListOf<Pair<UUID, FinanceChange>>()
        var financeReply: suspend () -> PurchaseResult<Unit> = { PurchaseResult.Rejected(ErrorCode.FINANCE_VERSION_CONFLICT) }

        var stamp = STAMP
        var issueReply: suspend () -> PurchaseResult<UUID> = { PurchaseResult.Success(UUID(0, issues.toLong())) }
        var listResult: suspend () -> PurchaseResult<List<Purchase>> = { PurchaseResult.Success(emptyList()) }
        var formResult: suspend () -> PurchaseResult<PurchaseOptions> = { PurchaseResult.Success(options) }
        var editResult: PurchaseResult<EditedPurchase> = PurchaseResult.Unavailable
        var editReply: suspend () -> PurchaseResult<EditedPurchase> = { editResult }
        var detailResult: PurchaseResult<PurchaseDetails> = PurchaseResult.Unavailable
        var detailsResult: suspend () -> PurchaseResult<PurchaseDetails> = { detailResult }
        var transitionResult: PurchaseResult<EditedPurchase> = PurchaseResult.Unavailable
        var deleteResult: PurchaseResult<Unit> = PurchaseResult.Unavailable
        var deleteReply: suspend () -> PurchaseResult<Unit> = { deleteResult }
        val edits = mutableListOf<Pair<Long, NewPurchase>>()
        val editSubmissions = mutableListOf<UUID>()
        val deletes = mutableListOf<Pair<Long, UUID>>()
        val linkReplies = ArrayDeque<PurchaseResult<Unit>>()
        val linkCommands = mutableListOf<Pair<UUID, PurchaseLinkChange>>()
        var availableChoices: List<PurchaseDetails> = emptyList()

        override suspend fun taskPurchases(
            taskId: Long,
            digest: String?,
        ): PurchaseResult<TaskPurchases> =
            PurchaseResult.Success(TaskPurchases(PurchaseTask(PurchaseOption(taskId, "Task"), generation), emptyList(), emptyList()))

        override suspend fun taskPurchaseChoices(
            taskId: Long,
            after: Long,
        ): PurchaseResult<PurchaseChoices> = PurchaseResult.Success(PurchaseChoices(generation, availableChoices, null))

        override suspend fun changeTaskLinks(
            id: UUID,
            change: PurchaseLinkChange,
        ): PurchaseResult<Unit> {
            linkCommands.add(id to change)
            return linkReplies.removeFirst()
        }

        override suspend fun sync(sync: PurchaseSyncRequest): PurchaseResult<PurchaseSyncResponse> {
            listCalls += 1
            requestedMonths.add(sync.requestedMonth)
            return when (val result = listResult()) {
                is PurchaseResult.Success -> {
                    val current = YearMonth.from(TODAY)
                    val months = recentPurchaseMonths(current) + listOfNotNull(sync.requestedMonth)
                    PurchaseResult.Success(
                        PurchaseSyncResponse(
                            2,
                            current,
                            generation,
                            0,
                            stamp,
                            months.map { month ->
                                PurchaseSyncMonth(
                                    month,
                                    true,
                                    result.value.filter { it.purchasedOn?.let(YearMonth::from) == month },
                                    emptyList(),
                                )
                            },
                            finances =
                                incomes?.let { entries ->
                                    FinanceSync(
                                        FinanceBalance(0, 1, BigInteger.ZERO, TODAY.minusYears(1), TODAY, true),
                                        months.map { month ->
                                            IncomeMonth(month, true, entries.filter { YearMonth.from(it.date) == month }, emptyList())
                                        },
                                    )
                                },
                        ),
                    )
                }

                PurchaseResult.Unavailable -> {
                    PurchaseResult.Unavailable
                }

                PurchaseResult.Unknown -> {
                    PurchaseResult.Unknown
                }

                is PurchaseResult.Rejected -> {
                    result
                }
            }
        }

        override suspend fun incomeDetails(
            id: Long,
            generation: UUID,
        ): PurchaseResult<Income> {
            incomeLookupCalls += 1
            return incomeDetails
        }

        override suspend fun mutateFinance(
            id: UUID,
            change: FinanceChange,
        ): PurchaseResult<Unit> {
            financeCommands.add(id to change)
            return financeReply()
        }

        override suspend fun form(): PurchaseResult<PurchaseOptions> {
            formCalls += 1
            return formResult()
        }

        override suspend fun issueSubmission(): PurchaseResult<UUID> {
            issues += 1
            return issueReply()
        }

        override suspend fun create(
            id: UUID,
            purchase: NewPurchase,
        ): PurchaseResult<Purchase> {
            creates.add(id to purchase)
            return createResults.removeFirst()
        }

        override suspend fun details(purchaseId: Long): PurchaseResult<PurchaseDetails> {
            detailCalls += 1
            return detailsResult()
        }

        override suspend fun edit(
            purchaseId: Long,
            expectedVersion: Long,
            id: UUID,
            purchase: NewPurchase,
            expectedGeneration: UUID?,
        ): PurchaseResult<EditedPurchase> {
            edits.add(expectedVersion to purchase)
            editSubmissions.add(id)
            return editReply()
        }

        override suspend fun transition(
            purchaseId: Long,
            expectedVersion: Long,
            id: UUID,
            generation: UUID,
            confirmation: ConfirmPurchase?,
        ): PurchaseResult<EditedPurchase> = transitionResult

        override suspend fun delete(
            purchaseId: Long,
            expectedVersion: Long,
            id: UUID,
            expectedGeneration: UUID?,
        ): PurchaseResult<Unit> {
            deletes.add(expectedVersion to id)
            return deleteReply()
        }
    }

    private class FakeCache : PurchaseCache {
        var snapshot = PurchaseSnapshot(emptyList(), null)
            private set
        var beforeReplace: suspend () -> Unit = {}
        var beforeRead: suspend () -> Unit = {}
        var beforeSave: suspend () -> Unit = {}
        var emulatePositions = false
        var failSave = false
        var failRemove = false

        override suspend fun read(owner: PurchaseOwner): PurchaseSnapshot {
            beforeRead()
            return snapshot
        }

        override suspend fun position(owner: PurchaseOwner): PurchaseCachePosition = snapshot.position

        override suspend fun apply(
            owner: PurchaseOwner,
            response: PurchaseSyncResponse,
            viewedMonth: YearMonth?,
            now: Instant,
            viewedRange: PurchaseMonthRange?,
        ) {
            beforeReplace()
            val position =
                if (emulatePositions) {
                    PurchaseCachePosition(
                        response.currentMonth,
                        response.generation,
                        response.revision,
                        response.months.map { PurchasePeriod(it.month, response.refreshedAt, null) },
                    )
                } else {
                    PurchaseCachePosition(generation = response.generation)
                }
            val finances =
                response.finances?.let {
                    FinanceSnapshot(it.balance, response.generation, it.months.flatMap(IncomeMonth::incomes), emptyList())
                }
            snapshot = PurchaseSnapshot(response.months.flatMap(PurchaseSyncMonth::purchases), response.refreshedAt, position, finances)
        }

        override suspend fun viewed(
            owner: PurchaseOwner,
            month: YearMonth,
            now: Instant,
        ) = Unit

        override suspend fun save(
            owner: PurchaseOwner,
            purchase: Purchase,
        ) {
            beforeSave()
            if (failSave) throw PurchaseCacheException(IllegalStateException("Test cache save failed"))
            val month = purchase.purchasedOn?.let(YearMonth::from)
            val currentMonth = snapshot.position.currentMonth
            if (month != null && currentMonth != null && month <= currentMonth && snapshot.position.periods.none { it.month == month }) {
                remove(owner, purchase.id)
                return
            }
            snapshot = snapshot.copy(purchases = listOf(purchase) + snapshot.purchases.filterNot { it.id == purchase.id })
        }

        override suspend fun remove(
            owner: PurchaseOwner,
            purchaseId: Long,
        ) {
            if (failRemove) throw PurchaseCacheException(IllegalStateException("Test cache remove failed"))
            snapshot = snapshot.copy(purchases = snapshot.purchases.filterNot { it.id == purchaseId })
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
