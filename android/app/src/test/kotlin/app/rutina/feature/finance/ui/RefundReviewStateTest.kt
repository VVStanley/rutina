package app.rutina.feature.finance.ui

import app.rutina.feature.finance.data.FinanceBalance
import app.rutina.feature.finance.data.FinanceSnapshot
import app.rutina.feature.purchases.data.Purchase
import app.rutina.feature.purchases.data.PurchaseCachePosition
import app.rutina.feature.purchases.data.PurchaseDetails
import app.rutina.feature.purchases.data.PurchaseOption
import app.rutina.feature.purchases.data.PurchasePeriod
import app.rutina.feature.purchases.data.PurchaseSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.util.UUID

class RefundReviewStateTest {
    @Test
    fun replacementKeepsDraftFieldsAndUsesCurrentPurchaseVersion() {
        val draft = RefundInput("17.35", DAY.minusDays(1), GENERATION, 2, 9)
        val state = removedRefund(draft)
        assertEquals(draft.copy(version = PURCHASE.version, refundId = null), state.replacementInput())
    }

    @Test
    fun replacementRequiresAConfirmedAvailablePurchaseInTheSameGeneration() {
        val draft = RefundInput("17.35", DAY, GENERATION, 2, 9)
        val state = removedRefund(draft)
        assertNull(state.copy(online = false).replacementInput())
        assertNull(state.copy(removed = false).replacementInput())
        assertNull(state.copy(purchase = null).replacementInput())
        assertNull(state.copy(purchase = PURCHASE.copy(purchase = PURCHASE.purchase.copy(refundId = 3))).replacementInput())
        assertNull(state.copy(purchase = PURCHASE.copy(generation = UUID(0, 3))).replacementInput())
    }

    @Test
    fun aPreviouslyLoadedLegacyMonthRemainsReadableOffline() {
        val month = YearMonth.from(DAY)
        val position =
            PurchaseCachePosition(
                currentMonth = month,
                periods = listOf(PurchasePeriod(month, Instant.EPOCH, null)),
            )
        val cached =
            PurchaseSnapshot(
                purchases = emptyList(),
                refreshedAt = Instant.EPOCH,
                position = position,
                finances = FINANCE.copy(refundsCovered = false),
            )
        val state = FinanceUiState(snapshot = cached, online = false)
        assertTrue(state.hasMonthOperations)
        assertFalse(state.copy(selectedMonth = month.minusMonths(1)).hasMonthOperations)
        val awaitingFirstExchange = cached.copy(finances = FINANCE)
        assertFalse(state.copy(snapshot = awaitingFirstExchange).hasMonthOperations)
    }

    private fun removedRefund(input: RefundInput): RefundUiState =
        RefundUiState(
            purchaseId = PURCHASE.purchase.id,
            purchaseName = PURCHASE.purchase.name,
            purchase = PURCHASE,
            finance = FINANCE,
            refundId = null,
            refund = null,
            input = input,
            online = true,
            removed = true,
        )

    private companion object {
        val GENERATION = UUID(0, 1)
        val DAY: LocalDate = LocalDate.of(2026, 11, 30)
        val PURCHASE =
            PurchaseDetails(
                Purchase(1, "Household", 3200, DAY.minusDays(2), PurchaseOption(2, "Supplies"), null, null),
                version = 5,
                canDelete = true,
                generation = GENERATION,
            )
        val FINANCE =
            FinanceSnapshot(
                FinanceBalance(0, 1, 0.toBigInteger(), DAY.minusDays(3), DAY, true),
                GENERATION,
                emptyList(),
                emptyList(),
            )
    }
}
