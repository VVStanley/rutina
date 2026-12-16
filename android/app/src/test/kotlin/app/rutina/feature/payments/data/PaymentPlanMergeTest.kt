package app.rutina.feature.payments.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.YearMonth
import java.util.UUID

class PaymentPlanMergeTest {
    private val january = PaymentWindow(YearMonth.of(2027, 1))
    private val march = PaymentWindow(YearMonth.of(2027, 3))
    private val year = january.copy(yearly = true)
    private val nextYear = PaymentWindow(YearMonth.of(2028, 1), yearly = true)
    private val schedule = PaymentSchedule(1, "Internet", PaymentCadence.MONTHLY, march.month.atDay(15), null, 100, "Home", null)
    private val due = Payment(1, march.month, schedule.firstOn, schedule.name, 100, "Home", null, null, null, 0, null)
    private val paid = due.copy(purchasedOn = january.month.atDay(10), purchaseId = 5, version = 1)
    private val undone = paid.copy(purchasedOn = null, version = 2)

    @Test
    fun newerYearUpdatesDownloadedMonthsAndNewerMonthUpdatesDownloadedYear() {
        val oldMonth = copy(march, 1, due)
        val newYear = copy(year, 2, paid)
        val month = checkNotNull(mergePaymentPlans(march, listOf(oldMonth, newYear)))
        assertTrue(month.complete)
        assertEquals(listOf(paid), month.plan.payments)

        val canceled = copy(march, 3, undone)
        val updatedYear = checkNotNull(mergePaymentPlans(year, listOf(oldMonth, newYear, canceled)))
        assertTrue(updatedYear.complete)
        assertEquals(listOf(undone), updatedYear.plan.payments)
        assertEquals(2L, updatedYear.coverageRevision)
        assertEquals(3L, updatedYear.paymentRevisions[undone.occurrence])

        val updatedJanuary = checkNotNull(mergePaymentPlans(january, listOf(newYear, canceled)))
        assertTrue(updatedJanuary.complete)
        assertEquals(emptyList<Payment>(), updatedJanuary.plan.payments)
    }

    @Test
    fun earlyPaymentAndUndoUpdateBothCalendarYears() {
        val laterDue = due.copy(month = nextYear.month, dueOn = nextYear.month.atDay(15))
        val earlierPaid = laterDue.copy(purchasedOn = january.month.atDay(10), purchaseId = 5, version = 1)
        val known = listOf(copy(year, 1), copy(nextYear, 1, laterDue), copy(january, 2, earlierPaid))
        assertEquals(listOf(earlierPaid), mergePaymentPlans(nextYear, known)?.plan?.payments)
        assertEquals(listOf(earlierPaid), mergePaymentPlans(year, known)?.plan?.payments)

        val earlierWindowAfterUndo = known.take(2) + listOf(copy(january, 2, earlierPaid), copy(year, 3))
        val uncertainDueWindow = checkNotNull(mergePaymentPlans(nextYear, earlierWindowAfterUndo))
        assertFalse(uncertainDueWindow.complete)
        assertEquals(emptyList<Payment>(), uncertainDueWindow.plan.payments)

        val confirmedUndo = laterDue.copy(purchaseId = 5, version = 2)
        val refreshed = known + copy(nextYear, 3, confirmedUndo)
        assertEquals(listOf(confirmedUndo), mergePaymentPlans(nextYear, refreshed)?.plan?.payments)
        assertEquals(emptyList<Payment>(), mergePaymentPlans(year, refreshed)?.plan?.payments)
    }

    @Test
    fun newerCatalogIsSharedWithoutClaimingMissingMonthsAreComplete() {
        val future = schedule.copy(id = 2, firstOn = nextYear.month.atDay(1))
        val newer =
            copy(nextYear, 2).let {
                it.copy(snapshot = it.snapshot.copy(plan = it.snapshot.plan.copy(schedules = listOf(schedule, future))))
            }
        val known = listOf(copy(january, 1), newer)
        val month = checkNotNull(mergePaymentPlans(january, known))
        assertTrue(month.complete)
        assertEquals(listOf(schedule, future), month.plan.schedules)
        assertFalse(checkNotNull(mergePaymentPlans(year, known)).complete)
        assertFalse(checkNotNull(mergePaymentPlans(march, known)).complete)
    }

    private fun copy(
        window: PaymentWindow,
        revision: Long,
        vararg payments: Payment,
    ): DownloadedPaymentPlan =
        DownloadedPaymentPlan(
            window,
            PaymentSnapshot(
                PaymentPlan(1, UUID(0, 1), revision, "", january.month.atDay(1), listOf(schedule), payments.toList()),
                complete = true,
            ),
        )
}
