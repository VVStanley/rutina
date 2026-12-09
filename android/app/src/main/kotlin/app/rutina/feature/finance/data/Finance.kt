package app.rutina.feature.finance.data

import org.json.JSONObject
import java.math.BigInteger
import java.time.LocalDate
import java.time.YearMonth
import java.util.UUID

internal sealed interface FinanceOperation {
    val date: LocalDate
}

internal data class Income(
    val id: Long,
    val amount: Long,
    override val date: LocalDate,
    val categoryId: Long,
    val comment: String?,
    val version: Long,
) : FinanceOperation

internal data class IncomeMonth(
    val month: YearMonth,
    val full: Boolean,
    val incomes: List<Income>,
    val removedIds: List<Long>,
)

internal data class Refund(
    val id: Long,
    val purchaseId: Long,
    val purchaseName: String,
    val purchaseAmount: Long,
    val purchasedOn: LocalDate,
    val categoryId: Long,
    val recipientId: Long?,
    val amount: Long,
    override val date: LocalDate,
    val version: Long,
    val recipientName: String? = null,
) : FinanceOperation

internal data class RefundMonth(
    val month: YearMonth,
    val full: Boolean,
    val refunds: List<Refund>,
    val removedIds: List<Long>,
)

internal data class FinanceBalance(
    val opening: Long,
    val openingVersion: Long,
    val current: BigInteger,
    val startsOn: LocalDate,
    val today: LocalDate,
    val canManage: Boolean,
)

internal data class FinanceSync(
    val balance: FinanceBalance,
    val months: List<IncomeMonth>,
    val refundMonths: List<RefundMonth>? = null,
)

internal data class FinanceExpense(
    val id: Long,
    val title: String,
    override val date: LocalDate,
    val amount: Long,
    val categoryId: Long?,
    val recipientId: Long?,
) : FinanceOperation

internal data class FinanceSnapshot(
    val balance: FinanceBalance,
    val generation: UUID,
    val incomes: List<Income>,
    val expenses: List<FinanceExpense>,
    val refunds: List<Refund> = emptyList(),
    val refundsCovered: Boolean? = null,
)

internal sealed interface FinanceChange {
    val generation: UUID

    data class Save(
        override val generation: UUID,
        val income: Income?,
        val amount: Long,
        val date: LocalDate,
        val category: Long,
        val comment: String,
    ) : FinanceChange

    data class Delete(
        override val generation: UUID,
        val income: Income,
    ) : FinanceChange

    data class Opening(
        override val generation: UUID,
        val version: Long,
        val amount: Long,
    ) : FinanceChange
}

internal fun FinanceChange.path(): String =
    when (this) {
        is FinanceChange.Save -> if (income == null) "/finance/incomes" else "/finance/incomes/${income.id}/edit"
        is FinanceChange.Delete -> "/finance/incomes/${income.id}/delete"
        is FinanceChange.Opening -> "/finance/opening-balance"
    }

internal fun FinanceChange.body(submission: UUID): JSONObject =
    JSONObject()
        .put("submission_id", submission.toString())
        .put("generation", generation.toString())
        .apply {
            when (val change = this@body) {
                is FinanceChange.Save -> {
                    put("version", change.income?.version)
                    put("amount_kopecks", change.amount)
                    put("received_on", change.date.toString())
                    put("category_id", change.category)
                    put("comment", change.comment)
                }

                is FinanceChange.Delete -> {
                    put("version", change.income.version)
                }

                is FinanceChange.Opening -> {
                    put("version", change.version)
                    put("amount_kopecks", change.amount)
                }
            }
        }
