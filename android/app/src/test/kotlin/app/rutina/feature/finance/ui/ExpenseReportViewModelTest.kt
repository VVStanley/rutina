package app.rutina.feature.finance.ui

import app.rutina.feature.auth.data.LocalSession
import app.rutina.feature.auth.data.PurchaseAccessEpoch
import app.rutina.feature.auth.data.PurchaseHomeAccess
import app.rutina.feature.auth.data.SessionAccess
import app.rutina.feature.finance.data.ExpenseFilter
import app.rutina.feature.finance.data.FinanceBalance
import app.rutina.feature.finance.data.FinanceExpense
import app.rutina.feature.finance.data.FinanceSnapshot
import app.rutina.feature.finance.data.FinanceSync
import app.rutina.feature.finance.data.IncomeMonth
import app.rutina.feature.finance.data.RefundMonth
import app.rutina.feature.home.data.ConfirmedHome
import app.rutina.feature.home.data.FamilyCard
import app.rutina.feature.home.data.FamilyCardDraft
import app.rutina.feature.home.data.FamilyCardKind
import app.rutina.feature.home.data.HomeData
import app.rutina.feature.home.data.HomeResult
import app.rutina.feature.purchases.data.CategoryCatalog
import app.rutina.feature.purchases.data.CategoryCursor
import app.rutina.feature.purchases.data.CategoryEntry
import app.rutina.feature.purchases.data.CategorySync
import app.rutina.feature.purchases.data.NewPurchase
import app.rutina.feature.purchases.data.Purchase
import app.rutina.feature.purchases.data.PurchaseCache
import app.rutina.feature.purchases.data.PurchaseCacheException
import app.rutina.feature.purchases.data.PurchaseCachePosition
import app.rutina.feature.purchases.data.PurchaseMonthRange
import app.rutina.feature.purchases.data.PurchaseOption
import app.rutina.feature.purchases.data.PurchaseOwner
import app.rutina.feature.purchases.data.PurchasePeriod
import app.rutina.feature.purchases.data.PurchaseRemote
import app.rutina.feature.purchases.data.PurchaseRepository
import app.rutina.feature.purchases.data.PurchaseResult
import app.rutina.feature.purchases.data.PurchaseSnapshot
import app.rutina.feature.purchases.data.PurchaseSyncMonth
import app.rutina.feature.purchases.data.PurchaseSyncRequest
import app.rutina.feature.purchases.data.PurchaseSyncResponse
import app.rutina.feature.purchases.ui.PurchaseViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneOffset
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class ExpenseReportViewModelTest {
    @Test
    fun changingPeriodCancelsOldLoadAndFilterAndManualRefreshShareNewLoad() =
        withMain {
            val fixture = Fixture()
            val obsolete = CompletableDeferred<PurchaseResult<PurchaseSyncResponse>>()
            val latest = CompletableDeferred<PurchaseResult<PurchaseSyncResponse>>()
            fixture.remote.replies.add { obsolete.await() }
            fixture.remote.replies.add { latest.await() }
            val model = fixture.open()
            runCurrent()

            val selection = checkNotNull(model.state.value).selection.copy(month = CURRENT.minusMonths(1).month)
            model.select(selection, ZoneOffset.UTC)
            runCurrent()
            model.filter(ExpenseFilter(recipient = CARD.id), ZoneOffset.UTC)
            repeat(2) { model.refresh(ZoneOffset.UTC) }
            latest.complete(PurchaseResult.Success(response()))
            obsolete.complete(PurchaseResult.Success(response()))
            runCurrent()

            val state = checkNotNull(model.state.value)
            assertEquals(2, fixture.remote.requests.size)
            assertEquals(
                selection.period()?.months,
                fixture.remote.requests
                    .last()
                    .requestedRange,
            )
            assertEquals(CARD.id, state.filter.recipient)
            assertEquals(300.toBigInteger(), state.source?.calculate(state.filter)?.total)
            assertFalse(state.loading)
        }

    @Test
    fun incompleteBackgroundReplyLeavesThePreviousReportAvailableWhenReopenedOffline() =
        withMain {
            val fixture = Fixture()
            fixture.remote.replies.add { PurchaseResult.Success(response(categories = null)) }
            assertTrue(fixture.repository.retryBackgroundRefresh())
            assertEquals(0, fixture.cache.writes)
            val model = fixture.open()
            runCurrent()
            val before = checkNotNull(model.state.value)
            assertEquals(700.toBigInteger(), before.source?.calculate(before.filter)?.total)
            assertTrue(before.refreshFailed)
            model.close()

            val reopened = fixture.open()
            runCurrent()
            assertEquals(before.source, reopened.state.value?.source)
            assertEquals(
                CATEGORY.id,
                reopened.state.value
                    ?.catalog
                    ?.entries
                    ?.first()
                    ?.id,
            )
        }

    @Test
    fun confirmedGenerationChangeDisallowsOldReportEvenWhenNewCacheWriteFails() =
        withMain {
            val fixture = Fixture()
            fixture.cache.failApply = true
            fixture.remote.replies.add { PurchaseResult.Success(response(generation = UUID(0, 2))) }
            val model = fixture.open()
            runCurrent()
            assertNull(model.state.value?.source)
            assertFalse(fixture.session.offlineAllowed)

            model.close()
            val reopened = fixture.open()
            runCurrent()
            assertNull(reopened.state.value?.source)
        }

    @Test
    fun generationChangeDuringFamilyRequestDiscardsTheOlderReport() =
        withMain {
            val fixture = Fixture()
            fixture.remote.replies.add { PurchaseResult.Success(response()) }
            val gate = CompletableDeferred<HomeResult<List<FamilyCard>>>()
            fixture.family.reply = { gate.await() }
            val model = fixture.open()
            runCurrent()

            fixture.remote.replies.add { PurchaseResult.Success(response(generation = UUID(0, 2))) }
            assertFalse(fixture.repository.retryBackgroundRefresh())
            gate.complete(HomeResult.Success(listOf(CARD)))
            runCurrent()
            val state = checkNotNull(model.state.value)
            assertFalse(state.loading)
            assertNull(state.source)
            assertNull(state.catalog)
        }

    @Test
    fun failedBackgroundReplacementClearsPublishedSnapshotsUntilRecovery() =
        withMain {
            val fixture = Fixture()
            fixture.remote.replies.add { PurchaseResult.Success(response()) }
            val report = fixture.open()
            runCurrent()
            val purchases = PurchaseViewModel(fixture.repository, MutableStateFlow(SessionAccess()))
            fixture.remote.replies.add { PurchaseResult.Success(response()) }
            purchases.openList()
            runCurrent()
            assertTrue(
                purchases.state.value.purchases
                    .isNotEmpty(),
            )
            val finance = FinanceViewModel(fixture.repository)
            fixture.remote.replies.add { PurchaseResult.Success(response()) }
            finance.refresh()
            runCurrent()
            finance.editIncome(null)
            val draft = checkNotNull(finance.state.value.editor).copy(amount = "12,30", comment = "Draft")
            finance.updateEditor(draft)
            assertEquals(
                GENERATION,
                finance.state.value.finance
                    ?.generation,
            )
            assertTrue(report.state.value?.source != null)

            fixture.cache.failApply = true
            val replacement = UUID(0, 2)
            fixture.remote.replies.add { PurchaseResult.Success(response(generation = replacement)) }
            assertTrue(fixture.repository.retryBackgroundRefresh())
            runCurrent()

            assertFalse(fixture.session.offlineAllowed)
            assertNull(finance.state.value.finance)
            assertEquals(draft, finance.state.value.editor)
            assertNull(report.state.value?.source)
            assertNull(report.state.value?.catalog)
            assertEquals(emptyList<FamilyCard>(), report.state.value?.cards)
            assertTrue(
                purchases.state.value.purchases
                    .isEmpty(),
            )
            assertTrue(purchases.state.value.generationUnavailable)
            finance.refresh()
            report.refresh(ZoneOffset.UTC)
            runCurrent()
            assertNull(finance.state.value.finance)
            assertNull(report.state.value?.source)

            fixture.cache.failApply = false
            fixture.remote.replies.add { PurchaseResult.Success(response(generation = replacement)) }
            finance.refresh()
            runCurrent()
            fixture.remote.replies.add { PurchaseResult.Success(response(generation = replacement)) }
            report.refresh(ZoneOffset.UTC)
            runCurrent()
            fixture.remote.replies.add { PurchaseResult.Success(response(generation = replacement)) }
            purchases.refresh()
            runCurrent()

            assertEquals(
                replacement,
                finance.state.value.finance
                    ?.generation,
            )
            assertEquals(draft, finance.state.value.editor)
            assertTrue(finance.state.value.generationChanged)
            assertEquals(replacement, report.state.value?.generation)
            assertTrue(report.state.value?.source != null)
            assertEquals(replacement, purchases.state.value.syncGeneration)
            assertFalse(purchases.state.value.generationUnavailable)
        }

    @Test
    fun revocationDuringFamilyRequestDiscardsTheReport() =
        withMain {
            val fixture = Fixture()
            fixture.remote.replies.add { PurchaseResult.Success(response()) }
            val gate = CompletableDeferred<HomeResult<List<FamilyCard>>>()
            fixture.family.reply = { gate.await() }
            val model = fixture.open()
            runCurrent()
            assertTrue(checkNotNull(model.state.value).loading)

            fixture.access.value = PurchaseHomeAccess(blocked = true)
            gate.complete(HomeResult.Success(listOf(CARD)))
            runCurrent()
            val state = checkNotNull(model.state.value)
            assertFalse(state.loading)
            assertNull(state.source)
            assertNull(state.catalog)
            assertTrue(state.cards.isEmpty())
        }

    @Test
    fun removedRecipientIsClearedOnlyAfterFinanceCatchesUpAndCategoryIsClearedWithIt() =
        withMain {
            val fixture = Fixture()
            fixture.remote.replies.add { PurchaseResult.Success(response()) }
            val model = fixture.open()
            runCurrent()
            val filter = ExpenseFilter(category = CATEGORY.id, recipient = CARD.id)
            fixture.family.reply = { HomeResult.Success(emptyList()) }
            fixture.remote.replies.add { PurchaseResult.Success(response()) }
            fixture.remote.replies.add { PurchaseResult.Unavailable }
            model.filter(filter, ZoneOffset.UTC)
            runCurrent()

            val stale = checkNotNull(model.state.value)
            assertEquals(3, fixture.remote.requests.size)
            assertEquals(filter, stale.filter)
            assertEquals(listOf(CARD), stale.cards)
            assertEquals(700.toBigInteger(), stale.source?.calculate(filter)?.total)
            assertTrue(stale.refreshFailed)

            fixture.remote.replies.add { PurchaseResult.Success(response()) }
            val next = CategoryEntry(2, null, "Новая категория", 1)
            fixture.remote.replies.add { PurchaseResult.Success(response(category = next, recipient = null, revision = 2)) }
            model.refresh(ZoneOffset.UTC)
            runCurrent()
            val current = checkNotNull(model.state.value)
            assertEquals(5, fixture.remote.requests.size)
            assertEquals(ExpenseFilter(), current.filter)
            assertEquals(listOf(next), current.catalog?.entries)
            assertTrue(current.cards.isEmpty())
            assertEquals(700.toBigInteger(), current.source?.calculate(current.filter)?.total)
            assertFalse(current.refreshFailed)
        }

    private class Fixture {
        val cache = Cache()
        val remote = Remote()
        val family = Family()
        val access = MutableStateFlow(PurchaseHomeAccess())
        var session = LocalSession(1, "test-token", 1, offlineAllowed = true, categoryOfflineAllowed = true)
        private val generation = MutableStateFlow<UUID?>(null)
        val repository =
            PurchaseRepository(
                remote,
                cache,
                { session },
                { _, allowed, _ ->
                    session = session.copy(offlineAllowed = allowed, categoryOfflineAllowed = allowed)
                    true
                },
                {},
                access,
                replacementGeneration = generation,
                confirmGeneration = { _, _, confirmed ->
                    if (cache.position(PurchaseOwner(1, 1)).generation != confirmed) {
                        session = session.copy(offlineAllowed = false, categoryOfflineAllowed = false)
                    }
                    generation.value = confirmed
                    true
                },
                now = { STAMP },
            )

        suspend fun open(): ExpenseReportViewModel =
            ExpenseReportViewModel(repository, family).also {
                it.open(CURRENT, ZoneOffset.UTC)
                it.refresh(ZoneOffset.UTC)
            }
    }

    private class Family : HomeData {
        var reply: suspend () -> HomeResult<List<FamilyCard>> = { HomeResult.Success(listOf(CARD)) }

        override suspend fun refreshReportFamily(epoch: PurchaseAccessEpoch) = reply()

        override suspend fun cachedFamily() = listOf(CARD)

        override suspend fun state() = error("Unexpected home state request")

        override suspend fun setup(amount: Long) = error("Unexpected home setup")

        override suspend fun add(draft: FamilyCardDraft) = error("Unexpected family change")

        override suspend fun remove(id: Long) = error("Unexpected family change")

        override suspend fun refreshFamily(home: ConfirmedHome) = error("Unexpected family refresh")
    }

    private class Remote : PurchaseRemote {
        val requests = mutableListOf<PurchaseSyncRequest>()
        val replies = ArrayDeque<suspend () -> PurchaseResult<PurchaseSyncResponse>>()

        override suspend fun sync(sync: PurchaseSyncRequest): PurchaseResult<PurchaseSyncResponse> {
            requests += sync
            return replies.removeFirstOrNull()?.invoke() ?: PurchaseResult.Unavailable
        }

        override suspend fun form() = error("Unexpected form request")

        override suspend fun issueSubmission() = error("Unexpected submission request")

        override suspend fun create(
            id: UUID,
            purchase: NewPurchase,
        ) = error("Unexpected purchase creation")

        override suspend fun details(purchaseId: Long) = error("Unexpected purchase details")

        override suspend fun edit(
            purchaseId: Long,
            expectedVersion: Long,
            id: UUID,
            purchase: NewPurchase,
            expectedGeneration: UUID?,
        ) = error("Unexpected purchase edit")

        override suspend fun delete(
            purchaseId: Long,
            expectedVersion: Long,
            id: UUID,
            expectedGeneration: UUID?,
        ) = error("Unexpected purchase deletion")
    }

    private class Cache : PurchaseCache {
        private var value = snapshot(response())
        var writes = 0
            private set
        var failApply = false

        override suspend fun read(owner: PurchaseOwner) = value

        override suspend fun position(owner: PurchaseOwner) = value.position

        override suspend fun apply(
            owner: PurchaseOwner,
            response: PurchaseSyncResponse,
            viewedMonth: YearMonth?,
            now: Instant,
            viewedRange: PurchaseMonthRange?,
        ) {
            if (failApply) throw PurchaseCacheException(IllegalStateException("Controlled cache failure"))
            writes++
            value = snapshot(response)
        }

        override suspend fun viewed(
            owner: PurchaseOwner,
            month: YearMonth,
            now: Instant,
        ) = Unit

        override suspend fun save(
            owner: PurchaseOwner,
            purchase: Purchase,
        ) = error("Unexpected purchase save")

        override suspend fun remove(
            owner: PurchaseOwner,
            purchaseId: Long,
        ) = error("Unexpected purchase removal")
    }

    private fun withMain(block: suspend TestScope.() -> Unit) =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            try {
                block()
            } finally {
                Dispatchers.resetMain()
            }
        }

    private companion object {
        val CURRENT: YearMonth = YearMonth.of(2026, 11)
        val STAMP: Instant = Instant.parse("2026-11-30T06:00:00Z")
        val GENERATION = UUID(0, 1)
        val CATEGORY = CategoryEntry(1, null, "Категория", 1)
        val CARD = FamilyCard(4, "Участник", FamilyCardKind.PERSON, false)
        val MONTHS = listOf(CURRENT, CURRENT.minusMonths(1), CURRENT.minusMonths(2))
        val BALANCE = FinanceBalance(2_000, 1, 1_000.toBigInteger(), MONTHS.last().atDay(1), CURRENT.atEndOfMonth(), true)

        fun response(
            category: CategoryEntry = CATEGORY,
            recipient: FamilyCard? = CARD,
            generation: UUID = GENERATION,
            revision: Long = 1,
            categories: CategorySync? = CategorySync(CategoryCursor(1, generation, revision), true, listOf(category), emptyList()),
        ): PurchaseSyncResponse {
            val items =
                MONTHS.take(2).zip(listOf(700L, 300L)).mapIndexed { index, (month, amount) ->
                    Purchase(
                        index + 1L,
                        "Расход",
                        amount,
                        month.atDay(1),
                        PurchaseOption(category.id, category.name),
                        recipient?.let { PurchaseOption(it.id, it.name) },
                        null,
                    )
                }
            return PurchaseSyncResponse(
                1,
                CURRENT,
                generation,
                revision,
                STAMP,
                MONTHS.map { month ->
                    PurchaseSyncMonth(month, true, items.filter { it.purchasedOn?.let(YearMonth::from) == month }, emptyList())
                },
                finances =
                    FinanceSync(
                        BALANCE,
                        MONTHS.map { IncomeMonth(it, true, emptyList(), emptyList()) },
                        MONTHS.map { RefundMonth(it, true, emptyList(), emptyList()) },
                    ),
                categories = categories,
            )
        }

        fun snapshot(response: PurchaseSyncResponse): PurchaseSnapshot {
            val items = response.months.flatMap(PurchaseSyncMonth::purchases)
            val categories = checkNotNull(response.categories)
            return PurchaseSnapshot(
                items,
                STAMP,
                PurchaseCachePosition(
                    CURRENT,
                    response.generation,
                    response.revision,
                    MONTHS.map { PurchasePeriod(it, STAMP, null) },
                    financeEnabled = true,
                    financeCovered = true,
                    refundsCovered = true,
                    categoriesEnabled = true,
                    categoryCursor = categories.cursor,
                ),
                FinanceSnapshot(
                    BALANCE,
                    response.generation,
                    emptyList(),
                    items.map {
                        FinanceExpense(
                            it.id,
                            it.name,
                            checkNotNull(it.purchasedOn),
                            checkNotNull(it.amountKopecks),
                            it.category.id,
                            it.recipient?.id,
                        )
                    },
                    emptyList(),
                ),
                CategoryCatalog(categories.cursor, categories.entries),
            )
        }
    }
}
