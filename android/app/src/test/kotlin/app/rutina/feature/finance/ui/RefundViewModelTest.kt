package app.rutina.feature.finance.ui

import app.rutina.R
import app.rutina.core.network.ErrorCode
import app.rutina.feature.auth.data.LocalSession
import app.rutina.feature.auth.data.PurchaseHomeAccess
import app.rutina.feature.finance.data.FinanceBalance
import app.rutina.feature.finance.data.FinanceSnapshot
import app.rutina.feature.finance.data.FinanceSync
import app.rutina.feature.finance.data.IncomeMonth
import app.rutina.feature.finance.data.Refund
import app.rutina.feature.finance.data.RefundChange
import app.rutina.feature.finance.data.RefundMonth
import app.rutina.feature.purchases.data.NewPurchase
import app.rutina.feature.purchases.data.Purchase
import app.rutina.feature.purchases.data.PurchaseCache
import app.rutina.feature.purchases.data.PurchaseCachePosition
import app.rutina.feature.purchases.data.PurchaseDetails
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
import app.rutina.feature.purchases.data.recentPurchaseMonths
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class RefundViewModelTest {
    @Test
    fun offlineRefreshShowsConfirmedDeletionAndKeepsDraft() =
        runTest {
            withMain {
                val fixture = Fixture(snapshot(1))
                fixture.remote.connect(fixture.cache.value, PURCHASE, REFUND)
                fixture.open()
                testScheduler.advanceUntilIdle()
                fixture.model.edit()
                val draft = checkNotNull(fixture.state.input).copy(amount = "3.20")
                fixture.model.changeInput(draft)

                fixture.backgroundExchange(snapshot(2, purchases = listOf(PURCHASE.copy(refundId = null)), refunds = emptyList()))
                fixture.model.refresh()
                testScheduler.advanceUntilIdle()
                assertNull(fixture.state.refund)
                assertNull(fixture.state.refundId)
                assertEquals(draft, fixture.state.input)
                assertTrue(fixture.state.removed)
                assertFalse(fixture.state.online)
                assertEquals(R.string.refund_removed, fixture.state.message)
                assertNull(fixture.state.replacementInput())
            }
        }

    @Test
    fun offlineRefreshUsesAmountAndDateFromNewExchange() =
        runTest {
            withMain {
                val fixture = Fixture(snapshot(1))
                fixture.open()
                testScheduler.advanceUntilIdle()
                val edited = REFUND.copy(amount = 2500, version = 2)
                fixture.backgroundExchange(snapshot(2, refunds = listOf(edited)))
                fixture.model.refresh()
                testScheduler.advanceUntilIdle()
                assertEquals(edited, fixture.state.refund)

                val moved = edited.copy(date = DAY.minusMonths(1), version = 3)
                fixture.backgroundExchange(snapshot(3, refunds = listOf(moved)))
                fixture.model.refresh()
                testScheduler.advanceUntilIdle()
                assertEquals(moved, fixture.state.refund)
            }
        }

    @Test
    fun moveToUnloadedMonthHidesFormerDateAndKeepsLink() =
        runTest {
            withMain {
                val oldPurchase = PURCHASE.copy(purchasedOn = DAY.minusMonths(5))
                val original = REFUND.copy(purchasedOn = checkNotNull(oldPurchase.purchasedOn))
                val archive = period(YearMonth.from(original.purchasedOn), Instant.EPOCH)
                val fixture = Fixture(snapshot(1, listOf(oldPurchase), listOf(original), archives = listOf(archive)))
                fixture.open(original)
                testScheduler.advanceUntilIdle()

                // The refund moved to an unloaded month between the purchase and the original refund dates.
                fixture.backgroundExchange(snapshot(2, listOf(oldPurchase), emptyList(), archives = listOf(archive)))
                fixture.model.refresh()
                testScheduler.advanceUntilIdle()
                assertEquals(original.id, fixture.state.refundId)
                assertNull(fixture.state.refund)
                assertFalse(fixture.state.removed)
                assertEquals(R.string.refund_need_connection, fixture.state.message)
            }
        }

    @Test
    fun retainedArchiveCanBeReadUntilEvictedAtTheSameRevision() =
        runTest {
            withMain {
                val archiveDate = DAY.minusMonths(4)
                val archived = REFUND.copy(date = archiveDate, purchasedOn = archiveDate.minusMonths(1))
                val viewed = Instant.EPOCH.minusSeconds(6 * 86400L)
                val archive = period(YearMonth.from(archiveDate), viewed)
                val fixture = Fixture(snapshot(1, emptyList(), listOf(archived), archives = listOf(archive)))
                fixture.remote.connect(fixture.cache.value, PURCHASE.copy(purchasedOn = archived.purchasedOn), archived)
                fixture.open(archived)
                testScheduler.advanceUntilIdle()
                fixture.remote.response = null
                fixture.model.refresh()
                testScheduler.advanceUntilIdle()
                assertEquals(archived, fixture.state.refund)

                fixture.now = Instant.EPOCH.plusSeconds(2 * 86400L)
                fixture.backgroundExchange(snapshot(1, emptyList(), emptyList()))
                fixture.model.refresh()
                testScheduler.advanceUntilIdle()
                assertNull(fixture.state.refund)
                assertFalse(fixture.state.removed)
                assertEquals(R.string.refund_need_connection, fixture.state.message)
            }
        }

    @Test
    fun differentGenerationDiscardsOldCard() =
        runTest {
            withMain {
                val fixture = Fixture(snapshot(5))
                fixture.open()
                testScheduler.advanceUntilIdle()

                fixture.backgroundExchange(snapshot(1, refunds = emptyList(), generation = UUID(0, 2)))
                testScheduler.advanceUntilIdle()
                assertNull(fixture.state.refund)
                assertNull(fixture.state.refundId)
                assertNull(fixture.state.finance)
                assertTrue(fixture.state.generationChanged)
            }
        }

    @Test
    fun lateSubmissionIdCannotBringBackOldRefundAfterReplacement() =
        runTest {
            withMain {
                val fixture = Fixture(snapshot(1))
                fixture.remote.connect(fixture.cache.value, PURCHASE, REFUND)
                fixture.open()
                testScheduler.advanceUntilIdle()
                fixture.model.edit()
                val draft = checkNotNull(fixture.state.input).copy(amount = "3.20")
                fixture.model.changeInput(draft)
                val issue = CompletableDeferred<PurchaseResult<UUID>>()
                fixture.remote.issueReply = { issue.await() }
                fixture.model.save()
                testScheduler.runCurrent()
                assertTrue(fixture.state.busy)

                fixture.backgroundExchange(snapshot(1, refunds = emptyList(), generation = UUID(0, 2)))
                issue.complete(PurchaseResult.Success(UUID(0, 3)))
                testScheduler.advanceUntilIdle()

                assertNull(fixture.state.refund)
                assertNull(fixture.state.finance)
                assertEquals(draft, fixture.state.input)
                assertTrue(fixture.state.generationChanged)
                assertFalse(fixture.state.busy)
            }
        }

    @Test
    fun confirmedDeletionIsNotReversedByCacheWhenExchangeFails() =
        runTest {
            withMain {
                val fixture = Fixture(snapshot(1))
                fixture.remote.connect(fixture.cache.value, PURCHASE, REFUND)
                fixture.open()
                testScheduler.advanceUntilIdle()
                assertTrue(fixture.state.online)

                fixture.remote.response = null
                fixture.model.delete(REFUND)
                testScheduler.advanceUntilIdle()
                assertTrue(fixture.state.saved)
                assertNull(fixture.state.refund)
                assertNull(fixture.state.refundId)
                fixture.model.refresh()
                testScheduler.advanceUntilIdle()
                assertNull(fixture.state.refund)
                assertNull(fixture.state.refundId)
            }
        }

    @Test
    fun serverNotFoundIsNotReversedByAnOfflineRefresh() =
        runTest {
            withMain {
                val fixture = Fixture(snapshot(1))
                fixture.remote.connect(fixture.cache.value, PURCHASE, REFUND)
                fixture.remote.refundResult = PurchaseResult.Rejected(ErrorCode.PURCHASE_NOT_FOUND)
                fixture.open()
                testScheduler.advanceUntilIdle()
                assertTrue(fixture.state.removed)

                fixture.remote.response = null
                fixture.model.refresh()
                testScheduler.advanceUntilIdle()
                assertNull(fixture.state.refund)
                assertNull(fixture.state.refundId)
                assertTrue(fixture.state.removed)
            }
        }

    @Test
    fun directDetailsNewerThanLastExchangeRemainReadableOffline() =
        runTest {
            withMain {
                val fixture = Fixture(snapshot(1))
                val edited = REFUND.copy(amount = 2500, version = 2)
                fixture.remote.connect(fixture.cache.value, PURCHASE, edited)
                fixture.open()
                testScheduler.advanceUntilIdle()
                assertEquals(edited, fixture.state.refund)

                fixture.remote.response = null
                fixture.model.refresh()
                testScheduler.advanceUntilIdle()
                assertEquals(edited, fixture.state.refund)
                assertFalse(fixture.state.online)
            }
        }

    private class Fixture(
        initial: PurchaseSnapshot,
    ) {
        val cache = Cache(initial)
        val remote = Remote()
        var now: Instant = Instant.EPOCH
        private val session = LocalSession(accountId = 7, token = "demo", homeId = 2, offlineAllowed = true)
        private val generation = MutableStateFlow<UUID?>(null)
        private val repository =
            PurchaseRepository(
                remote,
                cache,
                { session },
                { _, _, _ -> true },
                {},
                MutableStateFlow(PurchaseHomeAccess()),
                replacementGeneration = generation,
                confirmGeneration = { _, _, confirmed ->
                    generation.value = confirmed
                    true
                },
                now = { now },
            )
        val model = RefundViewModel(repository) {}
        val state get() = checkNotNull(model.state.value)

        fun open(refund: Refund = REFUND) = model.openRefund(refund, checkNotNull(cache.value.finances))

        suspend fun backgroundExchange(fresh: PurchaseSnapshot) {
            cache.next = fresh
            remote.response = syncResponse(fresh.position)
            assertFalse(repository.retryBackgroundRefresh())
            assertEquals(fresh, cache.value)
            remote.response = null
        }
    }

    private class Cache(
        initial: PurchaseSnapshot,
    ) : PurchaseCache {
        var value = initial
            private set
        var next = initial

        override suspend fun read(owner: PurchaseOwner) = value

        override suspend fun position(owner: PurchaseOwner) = value.position

        override suspend fun apply(
            owner: PurchaseOwner,
            response: PurchaseSyncResponse,
            viewedMonth: YearMonth?,
            now: Instant,
            viewedRange: PurchaseMonthRange?,
        ) {
            value = next
        }

        override suspend fun viewed(
            owner: PurchaseOwner,
            month: YearMonth,
            now: Instant,
        ) = error("unused")

        override suspend fun save(
            owner: PurchaseOwner,
            purchase: Purchase,
        ) = error("unused")

        override suspend fun remove(
            owner: PurchaseOwner,
            purchaseId: Long,
        ) = error("unused")
    }

    private class Remote : PurchaseRemote {
        var response: PurchaseSyncResponse? = null
        private var purchase: PurchaseDetails? = null
        var refundResult: PurchaseResult<Refund> = PurchaseResult.Unavailable
        var issueReply: suspend () -> PurchaseResult<UUID> = { PurchaseResult.Success(UUID(0, 3)) }

        fun connect(
            cached: PurchaseSnapshot,
            purchase: Purchase,
            refund: Refund,
        ) {
            response = syncResponse(cached.position)
            this.purchase = PurchaseDetails(purchase, 2, true, cached.position.generation)
            refundResult = PurchaseResult.Success(refund)
        }

        override suspend fun sync(sync: PurchaseSyncRequest) = response?.let { PurchaseResult.Success(it) } ?: PurchaseResult.Unavailable

        override suspend fun details(purchaseId: Long) = PurchaseResult.Success(checkNotNull(purchase))

        override suspend fun refundDetails(
            purchaseId: Long,
            refundId: Long,
            generation: UUID,
        ) = refundResult

        override suspend fun issueSubmission() = issueReply()

        override suspend fun mutateRefund(
            id: UUID,
            change: RefundChange,
        ): PurchaseResult<Long> {
            assertNull(change.draft)
            return PurchaseResult.Success(checkNotNull(change.refundId))
        }

        override suspend fun form() = error("unused")

        override suspend fun create(
            id: UUID,
            purchase: NewPurchase,
        ) = error("unused")

        override suspend fun edit(
            purchaseId: Long,
            expectedVersion: Long,
            id: UUID,
            purchase: NewPurchase,
            expectedGeneration: UUID?,
        ) = error("unused")

        override suspend fun delete(
            purchaseId: Long,
            expectedVersion: Long,
            id: UUID,
            expectedGeneration: UUID?,
        ) = error("unused")
    }

    private suspend fun TestScope.withMain(block: suspend () -> Unit) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            block()
        } finally {
            Dispatchers.resetMain()
        }
    }

    private companion object {
        val DAY: LocalDate = LocalDate.of(2026, 11, 30)
        val MONTH: YearMonth = YearMonth.from(DAY)
        val GENERATION = UUID(0, 1)
        val BALANCE = FinanceBalance(0, 1, 0.toBigInteger(), DAY.minusYears(1), DAY, true)
        val REFUND = Refund(9, 7, "Demo", 5000, DAY.minusMonths(2), 1, null, 1000, DAY, 1)
        val PURCHASE = Purchase(7, "Demo", 5000, REFUND.purchasedOn, PurchaseOption(1, "Category"), null, null, refundId = REFUND.id)

        fun period(
            month: YearMonth,
            viewed: Instant? = null,
        ) = PurchasePeriod(month, Instant.EPOCH, viewed)

        fun snapshot(
            revision: Long,
            purchases: List<Purchase> = listOf(PURCHASE),
            refunds: List<Refund> = listOf(REFUND),
            generation: UUID = GENERATION,
            archives: List<PurchasePeriod> = emptyList(),
        ) = PurchaseSnapshot(
            purchases,
            Instant.EPOCH,
            PurchaseCachePosition(
                MONTH,
                generation,
                revision,
                recentPurchaseMonths(MONTH).map { period(it) } + archives,
                financeEnabled = true,
                financeCovered = true,
                refundsCovered = true,
            ),
            FinanceSnapshot(BALANCE, generation, emptyList(), emptyList(), refunds, true),
        )

        fun syncResponse(position: PurchaseCachePosition): PurchaseSyncResponse {
            val months = position.periods.map(PurchasePeriod::month)
            return PurchaseSyncResponse(
                2,
                MONTH,
                checkNotNull(position.generation),
                checkNotNull(position.revision),
                Instant.EPOCH,
                months.map { PurchaseSyncMonth(it, true, emptyList(), emptyList()) },
                finances =
                    FinanceSync(
                        BALANCE,
                        months.map { IncomeMonth(it, true, emptyList(), emptyList()) },
                        months.map { RefundMonth(it, true, emptyList(), emptyList()) },
                    ),
            )
        }
    }
}
