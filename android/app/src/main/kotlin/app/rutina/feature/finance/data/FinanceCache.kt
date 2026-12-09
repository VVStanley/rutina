package app.rutina.feature.finance.data

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Query
import androidx.room.Upsert
import app.rutina.feature.purchases.data.PurchaseOwner
import app.rutina.feature.purchases.data.PurchaseSyncResponse
import java.time.LocalDate
import java.time.YearMonth
import java.util.UUID

@Entity(tableName = "finance_balance", primaryKeys = ["account_id", "home_id"])
internal data class FinanceBalanceRow(
    @ColumnInfo(name = "account_id") val accountId: Long,
    @ColumnInfo(name = "home_id") val homeId: Long,
    val generation: String,
    @ColumnInfo(name = "opening_balance_kopecks") val opening: Long,
    @ColumnInfo(name = "opening_balance_version") val openingVersion: Long,
    @ColumnInfo(name = "current_balance_kopecks") val current: String,
    @ColumnInfo(name = "accounting_starts_on_epoch_day") val startsOn: Long,
    @ColumnInfo(name = "today_epoch_day") val today: Long,
    @ColumnInfo(name = "can_manage") val canManage: Boolean,
    @ColumnInfo(name = "refunds_covered") val refundsCovered: Boolean? = null,
)

@Entity(tableName = "finance_operations", primaryKeys = ["account_id", "home_id", "is_income", "id"])
internal data class FinanceOperationRow(
    @ColumnInfo(name = "account_id") val accountId: Long,
    @ColumnInfo(name = "home_id") val homeId: Long,
    @ColumnInfo(name = "is_income") val income: Boolean,
    val id: Long,
    val month: String,
    @ColumnInfo(name = "operation_epoch_day") val epochDay: Long,
    @ColumnInfo(name = "amount_kopecks") val amount: Long,
    val title: String?,
    @ColumnInfo(name = "category_id") val categoryId: Long?,
    val version: Long?,
    val comment: String?,
    @ColumnInfo(name = "recipient_id") val recipientId: Long? = null,
)

@Entity(tableName = "finance_refunds", primaryKeys = ["account_id", "home_id", "id"])
internal data class RefundRow(
    @ColumnInfo(name = "account_id") val accountId: Long,
    @ColumnInfo(name = "home_id") val homeId: Long,
    val id: Long,
    val month: String,
    @ColumnInfo(name = "purchase_id") val purchaseId: Long,
    @ColumnInfo(name = "purchase_name") val purchaseName: String,
    @ColumnInfo(name = "purchase_kopecks") val purchaseAmount: Long,
    @ColumnInfo(name = "purchased_on_epoch_day") val purchasedOn: Long,
    @ColumnInfo(name = "category_id") val categoryId: Long,
    @ColumnInfo(name = "recipient_id") val recipientId: Long?,
    @ColumnInfo(name = "amount_kopecks") val amount: Long,
    @ColumnInfo(name = "received_on_epoch_day") val receivedOn: Long,
    val version: Long,
    @ColumnInfo(name = "recipient_name") val recipientName: String?,
) {
    fun refund(): Refund =
        Refund(
            id,
            purchaseId,
            purchaseName,
            purchaseAmount,
            LocalDate.ofEpochDay(purchasedOn),
            categoryId,
            recipientId,
            amount,
            LocalDate.ofEpochDay(receivedOn),
            version,
            recipientName,
        )
}

@Dao
internal interface FinanceCache {
    @Query("SELECT * FROM finance_balance WHERE account_id = :account AND home_id = :home")
    suspend fun balance(
        account: Long,
        home: Long,
    ): FinanceBalanceRow?

    @Query("SELECT * FROM finance_operations WHERE account_id = :account AND home_id = :home ORDER BY operation_epoch_day DESC, id DESC")
    suspend fun operations(
        account: Long,
        home: Long,
    ): List<FinanceOperationRow>

    @Query(
        "SELECT DISTINCT month FROM finance_operations WHERE account_id = :account AND home_id = :home " +
            "AND is_income = 0 AND category_id IS NULL",
    )
    suspend fun monthsWithoutExpenseCategories(
        account: Long,
        home: Long,
    ): List<String>

    @Query("DELETE FROM finance_operations WHERE account_id = :account AND home_id = :home AND month = :month")
    suspend fun clearMonth(
        account: Long,
        home: Long,
        month: String,
    )

    @Query("DELETE FROM finance_operations WHERE account_id = :account AND home_id = :home AND month = :month AND is_income = :income")
    suspend fun clearKind(
        account: Long,
        home: Long,
        month: String,
        income: Boolean,
    )

    @Query(
        "DELETE FROM finance_operations WHERE account_id = :account AND home_id = :home AND month = :month AND is_income = :income AND id IN (:ids)",
    )
    suspend fun remove(
        account: Long,
        home: Long,
        month: String,
        income: Boolean,
        ids: List<Long>,
    )

    @Query("SELECT * FROM finance_refunds WHERE account_id = :account AND home_id = :home")
    suspend fun refunds(
        account: Long,
        home: Long,
    ): List<RefundRow>

    @Query("DELETE FROM finance_refunds WHERE account_id = :account AND home_id = :home")
    suspend fun clearRefunds(
        account: Long,
        home: Long,
    )

    @Query("DELETE FROM finance_refunds WHERE account_id = :account AND home_id = :home AND month = :month")
    suspend fun clearRefundMonth(
        account: Long,
        home: Long,
        month: String,
    )

    @Query("DELETE FROM finance_refunds WHERE account_id = :account AND home_id = :home AND month = :month AND id IN (:ids)")
    suspend fun removeRefunds(
        account: Long,
        home: Long,
        month: String,
        ids: List<Long>,
    )

    @Upsert
    suspend fun upsertRefunds(rows: List<RefundRow>)

    @Upsert
    suspend fun upsertBalance(row: FinanceBalanceRow)

    @Upsert
    suspend fun upsertOperations(rows: List<FinanceOperationRow>)
}

internal suspend fun FinanceCache.read(owner: PurchaseOwner): FinanceSnapshot? {
    val balance = balance(owner.accountId, owner.homeId) ?: return null
    val rows = operations(owner.accountId, owner.homeId)
    return FinanceSnapshot(
        FinanceBalance(
            balance.opening,
            balance.openingVersion,
            balance.current.toBigInteger(),
            LocalDate.ofEpochDay(balance.startsOn),
            LocalDate.ofEpochDay(balance.today),
            balance.canManage,
        ),
        UUID.fromString(balance.generation),
        rows.filter(FinanceOperationRow::income).map {
            Income(it.id, it.amount, LocalDate.ofEpochDay(it.epochDay), checkNotNull(it.categoryId), it.comment, checkNotNull(it.version))
        },
        rows.filterNot(FinanceOperationRow::income).map {
            FinanceExpense(it.id, checkNotNull(it.title), LocalDate.ofEpochDay(it.epochDay), it.amount, it.categoryId, it.recipientId)
        },
        refunds(owner.accountId, owner.homeId).map(RefundRow::refund),
        balance.refundsCovered,
    )
}

internal suspend fun FinanceCache.applyExchange(
    owner: PurchaseOwner,
    response: PurchaseSyncResponse,
    expired: Set<YearMonth>,
) {
    val finances = response.finances ?: return
    val account = owner.accountId
    val home = owner.homeId
    expired.forEach { clearMonth(account, home, it.toString()) }
    for (period in finances.months) {
        if (period.full) clearKind(account, home, period.month.toString(), true)
        for (ids in period.removedIds.chunked(500)) remove(account, home, period.month.toString(), true, ids)
    }
    for (period in response.months) {
        if (period.full) clearKind(account, home, period.month.toString(), false)
        for (ids in period.removedIds.chunked(500)) remove(account, home, period.month.toString(), false, ids)
    }
    upsertOperations(
        finances.months.flatMap { period ->
            period.incomes.map {
                FinanceOperationRow(
                    account,
                    home,
                    true,
                    it.id,
                    period.month.toString(),
                    it.date.toEpochDay(),
                    it.amount,
                    null,
                    it.categoryId,
                    it.version,
                    it.comment,
                )
            }
        } +
            response.months.flatMap { period ->
                period.purchases.map {
                    FinanceOperationRow(
                        account,
                        home,
                        false,
                        it.id,
                        period.month.toString(),
                        checkNotNull(it.purchasedOn).toEpochDay(),
                        checkNotNull(it.amountKopecks),
                        it.name,
                        it.category.id,
                        null,
                        null,
                        it.recipient?.id,
                    )
                }
            },
    )
    val refundMonths = finances.refundMonths
    if (refundMonths == null || balance(account, home)?.generation != response.generation.toString()) {
        clearRefunds(account, home)
    }
    expired.forEach { clearRefundMonth(account, home, it.toString()) }
    for (period in refundMonths.orEmpty()) {
        val month = period.month.toString()
        if (period.full) clearRefundMonth(account, home, month)
        for (ids in period.removedIds.chunked(500)) removeRefunds(account, home, month, ids)
    }
    upsertRefunds(
        refundMonths.orEmpty().flatMap { period ->
            period.refunds.map {
                RefundRow(
                    account,
                    home,
                    it.id,
                    period.month.toString(),
                    it.purchaseId,
                    it.purchaseName,
                    it.purchaseAmount,
                    it.purchasedOn.toEpochDay(),
                    it.categoryId,
                    it.recipientId,
                    it.amount,
                    it.date.toEpochDay(),
                    it.version,
                    it.recipientName,
                )
            }
        },
    )
    val balance = finances.balance
    upsertBalance(
        FinanceBalanceRow(
            account,
            home,
            response.generation.toString(),
            balance.opening,
            balance.openingVersion,
            balance.current.toString(),
            balance.startsOn.toEpochDay(),
            balance.today.toEpochDay(),
            balance.canManage,
            refundMonths != null,
        ),
    )
}
