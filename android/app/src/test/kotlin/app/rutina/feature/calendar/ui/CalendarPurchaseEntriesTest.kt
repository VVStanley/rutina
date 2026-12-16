package app.rutina.feature.calendar.ui

import app.rutina.feature.payments.data.Payment
import app.rutina.feature.payments.data.PaymentPlan
import app.rutina.feature.payments.data.PaymentSnapshot
import app.rutina.feature.payments.data.occurrence
import app.rutina.feature.purchases.data.Purchase
import app.rutina.feature.purchases.data.PurchaseOption
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.YearMonth
import java.util.UUID

class CalendarPurchaseEntriesTest {
    private val month = YearMonth.of(2027, 1)
    private val dueOn = month.atDay(20)
    private val paidOn = month.atDay(10)
    private val paid = Payment(1, month, dueOn, "Internet", 100, "Home", null, paidOn, 17, 1, null)
    private val purchase = Purchase(17, "Internet", 100, paidOn, PurchaseOption(2, "Home"), null, null, dueOn, scheduleId = 1)

    @Test
    fun undonePaymentStaysOnDueDateAfterUnrelatedPurchaseRefresh() {
        val undone = paid.copy(purchasedOn = null, version = 2)
        val unrelated = purchase.copy(id = 18, name = "Tea", scheduleId = null)
        assertEquals(
            listOf(DayEntry.Shopping(unrelated, paidOn), DayEntry.Scheduled(undone)),
            calendarPurchaseEntries(month, snapshot(undone), listOf(unrelated), purchaseRevision = 11, purchaseCovered = true),
        )
    }

    @Test
    fun newerPurchaseReplacesOlderPlanAtCorrectedDateWithoutDuplicate() {
        val corrected = purchase.copy(purchasedOn = month.atDay(12))
        assertEquals(
            listOf(DayEntry.Shopping(corrected, month.atDay(12))),
            calendarPurchaseEntries(month, snapshot(paid), listOf(corrected), purchaseRevision = 11, purchaseCovered = true),
        )
    }

    @Test
    fun newerPlanReplacesOlderPurchaseAfterUndoWithoutDuplicate() {
        val undone = paid.copy(purchasedOn = null, version = 2)
        assertEquals(
            listOf(DayEntry.Scheduled(undone)),
            calendarPurchaseEntries(month, snapshot(undone), listOf(purchase), purchaseRevision = 9, purchaseCovered = true),
        )
    }

    @Test
    fun absenceFromNewerCoveredPurchasesHidesStalePaymentAfterMoveOrUndo() {
        val oldPlan = snapshot(paid)
        assertEquals(
            emptyList<DayEntry>(),
            calendarPurchaseEntries(month, oldPlan, emptyList(), purchaseRevision = 11, purchaseCovered = true),
        )
        assertEquals(
            listOf(DayEntry.Scheduled(paid)),
            calendarPurchaseEntries(month, oldPlan, emptyList(), purchaseRevision = 11, purchaseCovered = false),
        )
    }

    private fun snapshot(payment: Payment): PaymentSnapshot =
        PaymentSnapshot(
            PaymentPlan(1, UUID(0, 1), 10, "", paidOn, emptyList(), listOf(payment)),
            complete = true,
            paymentRevisions = mapOf(payment.occurrence to 10),
        )
}
