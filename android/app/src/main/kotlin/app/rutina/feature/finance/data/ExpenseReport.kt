package app.rutina.feature.finance.data

import app.rutina.feature.purchases.data.CategoryCatalog
import app.rutina.feature.purchases.data.PurchaseMonthRange
import app.rutina.feature.purchases.data.PurchaseSnapshot
import java.math.BigInteger
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

internal data class ExpensePeriod(
    val first: LocalDate,
    val last: LocalDate,
) {
    val months get() = PurchaseMonthRange(YearMonth.from(first), YearMonth.from(last))
}

internal data class ExpenseFilter(
    val category: Long? = null,
    val subcategory: Long? = null,
    val recipient: Long? = null,
    val family: Boolean = false,
)

internal data class ExpenseLine(
    val categoryId: Long,
    val parentId: Long?,
    val recipientId: Long?,
    val amount: BigInteger,
    val refund: Boolean,
)

internal data class ExpenseGroup(
    val categoryId: Long,
    val amount: BigInteger,
)

internal data class ExpenseReport(
    val total: BigInteger,
    val refunded: BigInteger,
    val groups: List<ExpenseGroup>,
)

internal data class ExpenseReportSource(
    val lines: List<ExpenseLine>,
    val refreshedAt: Instant,
    val homeTimeZone: ZoneId?,
) {
    fun calculate(filter: ExpenseFilter): ExpenseReport {
        val matching =
            lines.filter {
                (filter.category == null || filter.category == (it.parentId ?: it.categoryId)) &&
                    (filter.subcategory == null || filter.subcategory == it.categoryId) &&
                    (filter.recipient == null || filter.recipient == it.recipientId) &&
                    (!filter.family || it.recipientId == null)
            }
        val groups =
            matching
                .groupingBy(ExpenseLine::categoryId)
                .fold(BigInteger.ZERO) { total, line -> total + line.amount }
                .map { (id, amount) ->
                    ExpenseGroup(id, amount)
                }.sortedWith(compareByDescending<ExpenseGroup> { it.amount }.thenBy { it.categoryId })
        return ExpenseReport(
            matching.fold(BigInteger.ZERO) { total, line -> total + line.amount },
            matching.filter(ExpenseLine::refund).fold(BigInteger.ZERO) { total, line -> total - line.amount },
            groups,
        )
    }
}

internal fun PurchaseSnapshot.report(
    period: ExpensePeriod,
    current: YearMonth,
    catalog: CategoryCatalog?,
): ExpenseReportSource? {
    val finance = finances ?: return null
    if (!position.refundsCovered || position.generation != finance.generation) return null
    val requiredMonths = period.months.months(YearMonth.from(finance.balance.startsOn), current).toSet()
    val covered = position.periods.filter { it.month in requiredMonths }
    if (covered.size != requiredMonths.size) return null
    val updated = covered.minOfOrNull { it.refreshedAt } ?: refreshedAt ?: return null

    val categories =
        catalog
            ?.takeIf { it.cursor.generation == position.generation }
            ?.entries
            .orEmpty()
            .associateBy { it.id }
    val lines = mutableListOf<ExpenseLine>()
    for (expense in finance.expenses) {
        if (expense.date !in period.first..period.last) continue
        val category = categories[expense.categoryId] ?: return null
        if (category.parentId != null && category.parentId !in categories) return null
        lines += ExpenseLine(category.id, category.parentId, expense.recipientId, expense.amount.toBigInteger(), refund = false)
    }
    for (refund in finance.refunds) {
        if (refund.date !in period.first..period.last) continue
        val category = categories[refund.categoryId] ?: return null
        if (category.parentId != null && category.parentId !in categories) return null
        lines += ExpenseLine(category.id, category.parentId, refund.recipientId, -refund.amount.toBigInteger(), refund = true)
    }
    return ExpenseReportSource(lines, updated, position.homeTimeZone)
}
