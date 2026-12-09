package app.rutina.feature.finance.data

import app.rutina.feature.purchases.data.CategoryCatalog
import app.rutina.feature.purchases.data.CategoryCursor
import app.rutina.feature.purchases.data.CategoryEntry
import app.rutina.feature.purchases.data.Purchase
import app.rutina.feature.purchases.data.PurchaseCachePosition
import app.rutina.feature.purchases.data.PurchaseOption
import app.rutina.feature.purchases.data.PurchaseOwner
import app.rutina.feature.purchases.data.PurchasePeriod
import app.rutina.feature.purchases.data.PurchaseSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.util.UUID

class ExpenseReportTest {
    private val generation = UUID.randomUUID()
    private val january = LocalDate.of(2026, 1, 20)
    private val february = LocalDate.of(2026, 2, 5)
    private val current = YearMonth.from(february)
    private val stamp = Instant.parse("2026-02-06T06:00:00Z")
    private val older = stamp.minusSeconds(60)
    private val catalog =
        CategoryCatalog(
            CategoryCursor(1, generation, 2),
            listOf(CategoryEntry(1, null, "Home", 1), CategoryEntry(2, 1, "Food", 1), CategoryEntry(3, 1, "Clothing", 1)),
        )
    private val food = Purchase(1, "Food", 10_000, january, PurchaseOption(2, "Food"), null, null)
    private val clothing = Purchase(2, "Clothing", 4_025, february, PurchaseOption(3, "Clothing"), PurchaseOption(10, "Child"), null)
    private val direct = Purchase(3, "Home", 1_000, february, PurchaseOption(1, "Home"), null, null)
    private val plan = direct.copy(id = 4, purchasedOn = null, amountKopecks = 50_000, dueOn = february)
    private val refund = Refund(1, food.id, food.name, 10_000, january, 2, null, 10_000, february, 1)
    private val snapshot =
        PurchaseSnapshot(
            listOf(food, clothing, direct, plan),
            older,
            PurchaseCachePosition(
                currentMonth = current,
                generation = generation,
                periods = listOf(PurchasePeriod(YearMonth.from(january), older, null), PurchasePeriod(current, stamp, null)),
                financeEnabled = true,
                financeCovered = true,
                refundsCovered = true,
            ),
            FinanceSnapshot(
                FinanceBalance(100_000, 1, 114_975.toBigInteger(), january.withDayOfMonth(1), february, true),
                generation,
                listOf(Income(1, 20_000, february, 1, null, 1)),
                listOf(food, clothing, direct).map { expense(it) },
                listOf(refund),
            ),
        )

    @Test
    fun matchesInclusiveDatesAndCombinedFiltersWithoutCountingPlansOrIncome() {
        val source = checkNotNull(snapshot.report(ExpensePeriod(january, february), current, catalog))
        assertEquals(older, source.refreshedAt)
        assertEquals(5_025.toBigInteger(), source.calculate(ExpenseFilter()).total)
        assertEquals(1_000.toBigInteger(), source.calculate(ExpenseFilter(family = true)).total)
        assertEquals(4_025.toBigInteger(), source.calculate(ExpenseFilter(category = 1, subcategory = 3, recipient = 10)).total)
        assertTrue(source.calculate(ExpenseFilter(subcategory = 3, family = true)).groups.isEmpty())
        val zeroWithActivity = source.calculate(ExpenseFilter(subcategory = 2))
        assertEquals(BigInteger.ZERO, zeroWithActivity.total)
        assertEquals(10_000.toBigInteger(), zeroWithActivity.refunded)
        assertEquals(listOf(ExpenseGroup(2, BigInteger.ZERO)), zeroWithActivity.groups)

        val januaryOnly = checkNotNull(snapshot.report(ExpensePeriod(january, february.minusDays(1)), current, catalog))
        assertEquals(10_000.toBigInteger(), januaryOnly.calculate(ExpenseFilter(category = 1)).total)
        val februaryOnly =
            checkNotNull(snapshot.copy(purchases = listOf(clothing, direct)).report(ExpensePeriod(february, february), current, catalog))
        assertEquals((-4_975).toBigInteger(), februaryOnly.calculate(ExpenseFilter(category = 1)).total)
    }

    @Test
    fun requiresCompleteCoverageButAllowsConfirmedEmptyMonthsAndFutureDates() {
        val period = ExpensePeriod(january, LocalDate.of(2026, 12, 31))
        assertNotNull(snapshot.report(period, current, catalog))
        assertNull(snapshot.report(period, current.plusMonths(1), catalog))
        assertNull(snapshot.copy(position = snapshot.position.copy(refundsCovered = false)).report(period, current, catalog))
        assertNull(
            snapshot
                .copy(
                    position = snapshot.position.copy(periods = snapshot.position.periods.takeLast(1)),
                ).report(period, current, catalog),
        )
        assertNull(snapshot.report(period, current, catalog.copy(cursor = catalog.cursor.copy(generation = UUID.randomUUID()))))
        val empty = checkNotNull(snapshot.report(ExpensePeriod(february.plusDays(1), period.last), current, catalog))
        assertTrue(empty.calculate(ExpenseFilter()).groups.isEmpty())
    }

    @Test
    fun directPurchaseRemovalOrEditDoesNotChangeTheSyncedReport() {
        val period = ExpensePeriod(january, february)
        val synced = snapshot.report(period, current, catalog)
        assertNotNull(synced)
        assertEquals(synced, snapshot.copy(purchases = emptyList()).report(period, current, catalog))
        val changed = food.copy(category = clothing.category, recipient = clothing.recipient)
        assertEquals(synced, snapshot.copy(purchases = listOf(changed)).report(period, current, catalog))
    }

    @Test
    fun legacyExpenseNeedsAFullSnapshotOnlyForItsMonth() {
        val oldMonth = YearMonth.from(january)
        val period = ExpensePeriod(january, february)
        val position = snapshot.position.copy(revision = 2, monthsWithoutExpenseCategories = setOf(oldMonth))
        val finance = checkNotNull(snapshot.finances)
        val legacy = snapshot.copy(position = position, finances = finance.copy(expenses = listOf(expense(food).copy(categoryId = null))))
        assertNull(legacy.report(period, current, catalog))
        val request = position.request(PurchaseOwner(1, 1), true, null, stamp, period.months)
        assertEquals(listOf(current), request.cursors.map { it.month })
        assertEquals(listOf(current), request.refundCursors?.map { it.month })
    }

    @Test
    fun accumulatesExactlyBeyondLongAndClassifiesRefundsAfterConfirmedEdit() {
        val finance = checkNotNull(snapshot.finances)
        val updated = finance.copy(refunds = listOf(refund.copy(categoryId = 3, recipientId = 10)))
        val feb = ExpensePeriod(february, february)
        val source = checkNotNull(snapshot.copy(finances = updated).report(feb, current, catalog))
        assertEquals((-5_975).toBigInteger(), source.calculate(ExpenseFilter(subcategory = 3, recipient = 10)).total)
        val large = expense(direct).copy(amount = Long.MAX_VALUE)
        val exact =
            checkNotNull(
                snapshot.copy(finances = updated.copy(expenses = listOf(large, large.copy(id = 4)))).report(feb, current, catalog),
            )
        assertEquals(Long.MAX_VALUE.toBigInteger() * 2.toBigInteger() - 10_000.toBigInteger(), exact.calculate(ExpenseFilter()).total)
    }

    private fun expense(purchase: Purchase): FinanceExpense =
        FinanceExpense(
            purchase.id,
            purchase.name,
            checkNotNull(purchase.purchasedOn),
            checkNotNull(purchase.amountKopecks),
            purchase.category.id,
            purchase.recipient?.id,
        )
}
