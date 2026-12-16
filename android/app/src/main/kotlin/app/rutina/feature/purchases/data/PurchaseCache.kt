package app.rutina.feature.purchases.data

import android.database.sqlite.SQLiteException
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Upsert
import androidx.room.withTransaction
import app.rutina.feature.finance.data.FinanceCache
import app.rutina.feature.finance.data.FinanceSnapshot
import app.rutina.feature.finance.data.applyExchange
import app.rutina.feature.finance.data.read
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.util.UUID

internal data class PurchaseOwner(
    val accountId: Long,
    val homeId: Long,
)

internal data class PurchaseSnapshot(
    val purchases: List<Purchase>,
    val refreshedAt: Instant?,
    val position: PurchaseCachePosition = PurchaseCachePosition(),
    val finances: FinanceSnapshot? = null,
    val categories: CategoryCatalog? = null,
)

internal class PurchaseCacheException(
    override val cause: Throwable,
) : RuntimeException(cause)

internal interface PurchaseCache {
    suspend fun read(owner: PurchaseOwner): PurchaseSnapshot

    suspend fun taskPurchases(
        owner: PurchaseOwner,
        taskId: Long,
        now: Instant,
    ): TaskPurchases? = null

    suspend fun saveTaskPurchases(
        owner: PurchaseOwner,
        result: TaskPurchases,
        now: Instant,
    ) {}

    suspend fun position(owner: PurchaseOwner): PurchaseCachePosition

    suspend fun apply(
        owner: PurchaseOwner,
        response: PurchaseSyncResponse,
        viewedMonth: YearMonth?,
        now: Instant,
        viewedRange: PurchaseMonthRange? = null,
    )

    suspend fun viewed(
        owner: PurchaseOwner,
        month: YearMonth,
        now: Instant,
    )

    suspend fun reportViewed(
        owner: PurchaseOwner,
        range: PurchaseMonthRange,
        generation: UUID?,
        now: Instant,
    ) {
        val position = position(owner)
        if (generation == null || position.generation != generation) return
        position.periods.filter { it.month in range }.forEach { viewed(owner, it.month, now) }
    }

    suspend fun save(
        owner: PurchaseOwner,
        purchase: Purchase,
    )

    suspend fun remove(
        owner: PurchaseOwner,
        purchaseId: Long,
    )
}

@Entity(tableName = "cached_purchases", primaryKeys = ["account_id", "home_id", "purchase_id"])
internal data class CachedPurchase(
    @ColumnInfo(name = "account_id") val accountId: Long,
    @ColumnInfo(name = "home_id") val homeId: Long,
    @ColumnInfo(name = "purchase_id") val purchaseId: Long,
    val name: String,
    @ColumnInfo(name = "amount_kopecks") val amountKopecks: Long?,
    @ColumnInfo(name = "purchased_on_epoch_day") val purchasedOnEpochDay: Long?,
    @Embedded(prefix = "category_") val category: PurchaseOption,
    @Embedded(prefix = "recipient_") val recipient: PurchaseOption?,
    val comment: String?,
    @ColumnInfo(name = "due_on_epoch_day") val dueOnEpochDay: Long? = null,
    @ColumnInfo(name = "refund_id") val refundId: Long? = null,
    @ColumnInfo(name = "task_id") val taskId: Long? = null,
    @ColumnInfo(name = "linked_viewed_at") val linkedViewedAt: Long? = null,
    @ColumnInfo(name = "schedule_id") val scheduleId: Long? = null,
) {
    fun toPurchase(): Purchase =
        Purchase(
            purchaseId,
            name,
            amountKopecks,
            purchasedOnEpochDay?.let(LocalDate::ofEpochDay),
            category,
            recipient,
            comment,
            dueOnEpochDay?.let(LocalDate::ofEpochDay),
            refundId,
            taskId,
            scheduleId,
        )
}

@Entity(tableName = "task_purchase_views", primaryKeys = ["account_id", "home_id", "task_id"])
internal data class TaskPurchaseView(
    @ColumnInfo(name = "account_id") val accountId: Long,
    @ColumnInfo(name = "home_id") val homeId: Long,
    @ColumnInfo(name = "task_id") val taskId: Long,
    val generation: String,
    val name: String,
    @ColumnInfo(name = "viewed_at") val viewedAt: Long,
    val digest: String? = null,
)

@Entity(tableName = "purchase_cache_updates", primaryKeys = ["account_id", "home_id"])
internal data class PurchaseCacheUpdate(
    @ColumnInfo(name = "account_id") val accountId: Long,
    @ColumnInfo(name = "home_id") val homeId: Long,
    @ColumnInfo(name = "refreshed_at_epoch_ms") val refreshedAtEpochMs: Long,
)

@Entity(tableName = "purchase_sync_position", primaryKeys = ["account_id", "home_id"])
internal data class PurchaseSyncPositionRow(
    @ColumnInfo(name = "account_id") val accountId: Long,
    @ColumnInfo(name = "home_id") val homeId: Long,
    @ColumnInfo(name = "current_month") val currentMonth: String,
    val generation: String,
    val revision: Long,
    @ColumnInfo(name = "plans_refreshed_at_epoch_ms") val plansRefreshedAtEpochMs: Long? = null,
    @ColumnInfo(name = "home_time_zone") val homeTimeZone: String? = null,
    @ColumnInfo(name = "links_need_snapshot", defaultValue = "0") val linksNeedSnapshot: Boolean = false,
)

@Entity(tableName = "purchase_sync_periods", primaryKeys = ["account_id", "home_id", "month"])
internal data class PurchasePeriodRow(
    @ColumnInfo(name = "account_id") val accountId: Long,
    @ColumnInfo(name = "home_id") val homeId: Long,
    val month: String,
    @ColumnInfo(name = "refreshed_at_epoch_ms") val refreshedAtEpochMs: Long,
    @ColumnInfo(name = "last_viewed_at_epoch_ms") val lastViewedAtEpochMs: Long?,
) {
    fun period(): PurchasePeriod =
        PurchasePeriod(
            YearMonth.parse(month),
            Instant.ofEpochMilli(refreshedAtEpochMs),
            lastViewedAtEpochMs?.let(Instant::ofEpochMilli),
        )
}

@Dao
internal interface PurchaseCacheQueries {
    @Query(
        "SELECT * FROM cached_purchases WHERE account_id = :accountId AND home_id = :homeId " +
            "AND linked_viewed_at IS NULL ORDER BY purchased_on_epoch_day DESC, purchase_id DESC",
    )
    suspend fun list(
        accountId: Long,
        homeId: Long,
    ): List<CachedPurchase>

    @Query("SELECT * FROM cached_purchases WHERE account_id = :accountId AND home_id = :homeId AND task_id = :taskId")
    suspend fun linked(
        accountId: Long,
        homeId: Long,
        taskId: Long,
    ): List<CachedPurchase>

    @Query("SELECT * FROM cached_purchases WHERE account_id = :accountId AND home_id = :homeId AND purchase_id = :id")
    suspend fun purchase(
        accountId: Long,
        homeId: Long,
        id: Long,
    ): CachedPurchase?

    @Query("UPDATE cached_purchases SET task_id = NULL WHERE account_id = :accountId AND home_id = :homeId AND purchase_id = :id")
    suspend fun clearLink(
        accountId: Long,
        homeId: Long,
        id: Long,
    )

    @Query("SELECT * FROM task_purchase_views WHERE account_id = :accountId AND home_id = :homeId AND task_id = :taskId")
    suspend fun taskView(
        accountId: Long,
        homeId: Long,
        taskId: Long,
    ): TaskPurchaseView?

    @Query("SELECT * FROM task_purchase_views WHERE account_id = :accountId AND home_id = :homeId")
    suspend fun taskViews(
        accountId: Long,
        homeId: Long,
    ): List<TaskPurchaseView>

    @Query("DELETE FROM task_purchase_views WHERE account_id = :accountId AND home_id = :homeId AND task_id = :taskId")
    suspend fun removeTaskView(
        accountId: Long,
        homeId: Long,
        taskId: Long,
    )

    @Query(
        "SELECT p.* FROM cached_purchases p JOIN task_purchase_views v " +
            "ON v.account_id = p.account_id AND v.home_id = p.home_id AND v.task_id = p.task_id " +
            "WHERE p.account_id = :accountId AND p.home_id = :homeId " +
            "AND p.purchased_on_epoch_day >= :start AND p.purchased_on_epoch_day < :end",
    )
    suspend fun viewedLinksInPeriod(
        accountId: Long,
        homeId: Long,
        start: Long,
        end: Long,
    ): List<CachedPurchase>

    @Upsert
    suspend fun recordTaskView(view: TaskPurchaseView)

    @Query(
        "DELETE FROM task_purchase_views WHERE account_id = :accountId AND home_id = :homeId " +
            "AND (generation <> :generation OR viewed_at < :cutoff)",
    )
    suspend fun expireTaskViews(
        accountId: Long,
        homeId: Long,
        generation: String,
        cutoff: Long,
    )

    @Query("DELETE FROM cached_purchases WHERE account_id = :accountId AND home_id = :homeId AND linked_viewed_at < :cutoff")
    suspend fun expireLinkedPurchases(
        accountId: Long,
        homeId: Long,
        cutoff: Long,
    )

    @Query("SELECT refreshed_at_epoch_ms FROM purchase_cache_updates WHERE account_id = :accountId AND home_id = :homeId")
    suspend fun refreshedAt(
        accountId: Long,
        homeId: Long,
    ): Long?

    @Query("DELETE FROM cached_purchases WHERE account_id = :accountId AND home_id = :homeId")
    suspend fun clear(
        accountId: Long,
        homeId: Long,
    )

    @Query("DELETE FROM cached_purchases WHERE account_id = :accountId AND home_id = :homeId AND purchase_id = :purchaseId")
    suspend fun remove(
        accountId: Long,
        homeId: Long,
        purchaseId: Long,
    )

    @Upsert
    suspend fun upsert(purchases: List<CachedPurchase>)

    @Query("DELETE FROM purchase_cache_updates WHERE account_id = :accountId AND home_id = :homeId")
    suspend fun clearLegacyUpdate(
        accountId: Long,
        homeId: Long,
    )

    @Query("SELECT * FROM purchase_sync_position WHERE account_id = :accountId AND home_id = :homeId")
    suspend fun position(
        accountId: Long,
        homeId: Long,
    ): PurchaseSyncPositionRow?

    @Query("SELECT * FROM purchase_sync_periods WHERE account_id = :accountId AND home_id = :homeId")
    suspend fun periods(
        accountId: Long,
        homeId: Long,
    ): List<PurchasePeriodRow>

    @Query("DELETE FROM purchase_sync_periods WHERE account_id = :accountId AND home_id = :homeId AND month = :month")
    suspend fun forgetPeriod(
        accountId: Long,
        homeId: Long,
        month: String,
    )

    @Query(
        "UPDATE purchase_sync_periods SET last_viewed_at_epoch_ms = :stamp " +
            "WHERE account_id = :accountId AND home_id = :homeId AND month = :month",
    )
    suspend fun viewed(
        accountId: Long,
        homeId: Long,
        month: String,
        stamp: Long,
    )

    @Query(
        "UPDATE purchase_sync_periods SET last_viewed_at_epoch_ms = :stamp " +
            "WHERE account_id = :accountId AND home_id = :homeId AND month BETWEEN :first AND :last",
    )
    suspend fun rangeViewed(
        accountId: Long,
        homeId: Long,
        first: String,
        last: String,
        stamp: Long,
    )

    @Query(
        "DELETE FROM cached_purchases WHERE account_id = :accountId AND home_id = :homeId " +
            "AND purchased_on_epoch_day >= :start AND purchased_on_epoch_day < :end",
    )
    suspend fun clearPeriod(
        accountId: Long,
        homeId: Long,
        start: Long,
        end: Long,
    )

    @Query(
        "DELETE FROM cached_purchases WHERE account_id = :accountId AND home_id = :homeId " +
            "AND purchased_on_epoch_day >= :start",
    )
    suspend fun clearFrom(
        accountId: Long,
        homeId: Long,
        start: Long,
    )

    @Query(
        "DELETE FROM cached_purchases WHERE account_id = :accountId AND home_id = :homeId " +
            "AND purchased_on_epoch_day >= :start AND purchased_on_epoch_day < :end AND purchase_id IN (:ids)",
    )
    suspend fun removeFromPeriod(
        accountId: Long,
        homeId: Long,
        start: Long,
        end: Long,
        ids: List<Long>,
    )

    @Query(
        "DELETE FROM cached_purchases WHERE account_id = :accountId AND home_id = :homeId " +
            "AND purchased_on_epoch_day IS NULL",
    )
    suspend fun clearPlans(
        accountId: Long,
        homeId: Long,
    )

    @Query(
        "DELETE FROM cached_purchases WHERE account_id = :accountId AND home_id = :homeId " +
            "AND purchased_on_epoch_day IS NULL AND purchase_id IN (:ids)",
    )
    suspend fun removePlans(
        accountId: Long,
        homeId: Long,
        ids: List<Long>,
    )

    @Upsert
    suspend fun recordPosition(position: PurchaseSyncPositionRow)

    @Upsert
    suspend fun recordPeriods(periods: List<PurchasePeriodRow>)
}

internal class RoomPurchaseCache(
    private val database: RoomDatabase,
    private val queries: PurchaseCacheQueries,
    private val finance: FinanceCache? = null,
    private val categories: CategoryCache? = null,
) : PurchaseCache {
    override suspend fun read(owner: PurchaseOwner): PurchaseSnapshot =
        access {
            database.withTransaction {
                val purchases = queries.list(owner.accountId, owner.homeId)
                val position = readPosition(owner)
                val recent = position.currentMonth?.let(::recentPurchaseMonths).orEmpty()
                val stamp =
                    if (position.currentMonth == null) {
                        queries.refreshedAt(owner.accountId, owner.homeId)?.let(Instant::ofEpochMilli)
                    } else {
                        position.periods.filter { it.month in recent }.minOfOrNull(PurchasePeriod::refreshedAt)
                    }
                PurchaseSnapshot(
                    purchases.map(CachedPurchase::toPurchase),
                    stamp,
                    position,
                    finance?.read(owner),
                    categories?.catalog(owner.accountId, owner.homeId),
                )
            }
        }

    override suspend fun taskPurchases(
        owner: PurchaseOwner,
        taskId: Long,
        now: Instant,
    ): TaskPurchases? =
        access {
            database.withTransaction {
                val position = readPosition(owner)
                val generation = position.generation ?: return@withTransaction null
                val view = queries.taskView(owner.accountId, owner.homeId, taskId)?.takeIf { it.generation == generation.toString() }
                val cached = queries.linked(owner.accountId, owner.homeId, taskId)
                if (view == null && cached.isEmpty()) return@withTransaction null
                if (view != null) queries.recordTaskView(view.copy(viewedAt = now.toEpochMilli()))
                queries.upsert(cached.filter { it.linkedViewedAt != null }.map { it.copy(linkedViewedAt = now.toEpochMilli()) })
                val purchases = orderedPurchases(cached.map(CachedPurchase::toPurchase))
                markLinkedMonthsViewed(owner, position, purchases, now)
                TaskPurchases(
                    PurchaseTask(PurchaseOption(taskId, view?.name.orEmpty()), generation),
                    purchases,
                    emptyList(),
                    complete = view != null,
                    digest = view?.digest,
                )
            }
        }

    override suspend fun saveTaskPurchases(
        owner: PurchaseOwner,
        result: TaskPurchases,
        now: Instant,
    ) = access {
        database.withTransaction {
            val position = readPosition(owner)
            if (position.generation != result.target.generation) return@withTransaction
            val task = result.target.task
            val snapshot = TaskLinkSnapshot(task.id, task.name, result.digest, result.purchases)
            applyTaskLinks(owner, position, snapshot, now)
            markLinkedMonthsViewed(owner, position, result.purchases, now)
        }
    }

    private suspend fun applyTaskLinks(
        owner: PurchaseOwner,
        position: PurchaseCachePosition,
        snapshot: TaskLinkSnapshot,
        viewedAt: Instant,
    ) {
        val ids = snapshot.purchases.mapTo(mutableSetOf(), Purchase::id)
        for (old in queries.linked(owner.accountId, owner.homeId, snapshot.taskId)) {
            if (old.purchaseId in ids) continue
            if (old.linkedViewedAt == null) {
                queries.clearLink(owner.accountId, owner.homeId, old.purchaseId)
            } else {
                queries.remove(owner.accountId, owner.homeId, old.purchaseId)
            }
        }

        val name = snapshot.taskName
        if (name == null) {
            queries.removeTaskView(owner.accountId, owner.homeId, snapshot.taskId)
            return
        }
        val periods = position.periods.mapTo(mutableSetOf(), PurchasePeriod::month)
        queries.upsert(
            snapshot.purchases.map {
                val month = it.purchasedOn?.let(YearMonth::from)
                val isTargeted = month != null && month !in periods
                it.cachedFor(owner).copy(linkedViewedAt = viewedAt.toEpochMilli().takeIf { isTargeted })
            },
        )
        queries.recordTaskView(
            TaskPurchaseView(
                owner.accountId,
                owner.homeId,
                snapshot.taskId,
                checkNotNull(position.generation).toString(),
                name,
                viewedAt.toEpochMilli(),
                snapshot.digest,
            ),
        )
    }

    override suspend fun position(owner: PurchaseOwner): PurchaseCachePosition =
        access {
            database.withTransaction {
                val legacyMonths = finance?.monthsWithoutExpenseCategories(owner.accountId, owner.homeId).orEmpty()
                readPosition(owner, forExchange = true).copy(
                    monthsWithoutExpenseCategories = legacyMonths.map(YearMonth::parse).toSet(),
                    categoriesEnabled = categories != null,
                    categoryCursor = categories?.position(owner.accountId, owner.homeId)?.cursor(),
                    taskLinks = queries.taskViews(owner.accountId, owner.homeId).map { TaskLinkCursor(it.taskId, it.digest) },
                )
            }
        }

    private suspend fun markLinkedMonthsViewed(
        owner: PurchaseOwner,
        position: PurchaseCachePosition,
        purchases: List<Purchase>,
        now: Instant,
    ) {
        val recent = position.currentMonth?.let(::recentPurchaseMonths).orEmpty()
        val months = purchases.mapNotNull { it.purchasedOn?.let(YearMonth::from) }.toSet() - recent
        for (month in months) queries.viewed(owner.accountId, owner.homeId, month.toString(), now.toEpochMilli())
    }

    private suspend fun readPosition(
        owner: PurchaseOwner,
        forExchange: Boolean = false,
    ): PurchaseCachePosition {
        val position = queries.position(owner.accountId, owner.homeId) ?: return PurchaseCachePosition(financeEnabled = finance != null)
        val balance = finance?.balance(owner.accountId, owner.homeId)
        return PurchaseCachePosition(
            YearMonth.parse(position.currentMonth),
            UUID.fromString(position.generation),
            position.revision.takeUnless { forExchange && position.linksNeedSnapshot },
            queries.periods(owner.accountId, owner.homeId).map(PurchasePeriodRow::period),
            position.plansRefreshedAtEpochMs?.let(Instant::ofEpochMilli),
            financeEnabled = finance != null,
            financeCovered = balance?.generation == position.generation,
            refundsCovered = balance?.refundsCovered == true && balance.generation == position.generation,
            homeTimeZone = position.homeTimeZone?.let(ZoneId::of),
        )
    }

    override suspend fun apply(
        owner: PurchaseOwner,
        response: PurchaseSyncResponse,
        viewedMonth: YearMonth?,
        now: Instant,
        viewedRange: PurchaseMonthRange?,
    ) = access {
        database.withTransaction {
            val position = readPosition(owner)
            if (position.generation == response.generation && (position.revision ?: 0) > response.revision) {
                return@withTransaction
            }
            val previous = position.periods.associateBy(PurchasePeriod::month)
            val keep = response.months.map(PurchaseSyncMonth::month).toSet()
            val linkedCutoff = now.minus(Duration.ofDays(7)).toEpochMilli()
            queries.expireTaskViews(owner.accountId, owner.homeId, response.generation.toString(), linkedCutoff)
            queries.expireLinkedPurchases(
                owner.accountId,
                owner.homeId,
                if (position.generation ==
                    response.generation
                ) {
                    linkedCutoff
                } else {
                    Long.MAX_VALUE
                },
            )
            if (position.currentMonth == null) {
                queries.clear(owner.accountId, owner.homeId)
                queries.clearLegacyUpdate(owner.accountId, owner.homeId)
            } else {
                queries.clearFrom(owner.accountId, owner.homeId, position.currentMonth.plusMonths(1).start())
            }
            val taskViews = queries.taskViews(owner.accountId, owner.homeId).associateBy(TaskPurchaseView::taskId)
            for (month in previous.keys - keep) {
                val retained = queries.viewedLinksInPeriod(owner.accountId, owner.homeId, month.start(), month.plusMonths(1).start())
                clearPeriod(owner, month)
                queries.upsert(retained.mapNotNull { row -> taskViews[row.taskId]?.let { row.copy(linkedViewedAt = it.viewedAt) } })
                queries.forgetPeriod(owner.accountId, owner.homeId, month.toString())
            }
            for (period in response.months) {
                val month = period.month
                if (period.full) clearPeriod(owner, month)
                for (ids in period.removedIds.chunked(DELETE_BATCH_SIZE)) {
                    queries.removeFromPeriod(owner.accountId, owner.homeId, month.start(), month.plusMonths(1).start(), ids)
                }
            }
            val plans = response.plans
            if (plans == null || plans.full) queries.clearPlans(owner.accountId, owner.homeId)
            for (ids in plans?.removedIds.orEmpty().chunked(DELETE_BATCH_SIZE)) {
                queries.removePlans(owner.accountId, owner.homeId, ids)
            }
            val purchases = response.months.flatMap(PurchaseSyncMonth::purchases) + plans?.purchases.orEmpty()
            queries.upsert(purchases.map { it.cachedFor(owner) })
            finance?.applyExchange(owner, response, previous.keys - keep)
            response.categories?.let { categories?.apply(owner.accountId, it) }
            val recent = recentPurchaseMonths(response.currentMonth)
            queries.recordPeriods(
                response.months.map { period ->
                    val month = period.month
                    val viewed =
                        if (month !in recent && (month == viewedMonth || viewedRange?.contains(month) == true)) {
                            now
                        } else {
                            previous[month]?.lastViewedAt
                        }
                    PurchasePeriodRow(
                        owner.accountId,
                        owner.homeId,
                        month.toString(),
                        response.refreshedAt.toEpochMilli(),
                        viewed?.toEpochMilli(),
                    )
                },
            )
            queries.recordPosition(
                PurchaseSyncPositionRow(
                    owner.accountId,
                    owner.homeId,
                    response.currentMonth.toString(),
                    response.generation.toString(),
                    response.revision,
                    response.refreshedAt.toEpochMilli().takeIf { plans != null },
                    (response.homeTimeZone ?: position.homeTimeZone)?.id,
                ),
            )
            if (response.generation == position.generation) {
                val updated = readPosition(owner)
                val snapshots = response.taskLinks
                if (snapshots == null) {
                    // A server without this extension cannot confirm the completeness of these views.
                    taskViews.keys.forEach { queries.removeTaskView(owner.accountId, owner.homeId, it) }
                } else {
                    for (snapshot in snapshots) {
                        val view = taskViews[snapshot.taskId] ?: continue
                        applyTaskLinks(owner, updated, snapshot, Instant.ofEpochMilli(view.viewedAt))
                    }
                }
            }
        }
    }

    override suspend fun viewed(
        owner: PurchaseOwner,
        month: YearMonth,
        now: Instant,
    ) = access {
        database.withTransaction {
            val position = readPosition(owner)
            val current = position.currentMonth ?: return@withTransaction
            if (month < current.minusMonths(2)) queries.viewed(owner.accountId, owner.homeId, month.toString(), now.toEpochMilli())
        }
    }

    override suspend fun reportViewed(
        owner: PurchaseOwner,
        range: PurchaseMonthRange,
        generation: UUID?,
        now: Instant,
    ) = access {
        database.withTransaction {
            val position = readPosition(owner)
            val current = position.currentMonth ?: return@withTransaction
            if (position.generation != generation) return@withTransaction
            val last = minOf(range.last, current.minusMonths(3))
            if (last >= range.first) {
                queries.rangeViewed(owner.accountId, owner.homeId, range.first.toString(), last.toString(), now.toEpochMilli())
            }
        }
    }

    override suspend fun save(
        owner: PurchaseOwner,
        purchase: Purchase,
    ) = access {
        database.withTransaction {
            val position = readPosition(owner)
            val month = purchase.purchasedOn?.let(YearMonth::from)
            if (month == null || position.currentMonth == null || month > position.currentMonth ||
                position.periods.any { it.month == month }
            ) {
                queries.upsert(listOf(purchase.cachedFor(owner)))
            } else {
                val previous = queries.purchase(owner.accountId, owner.homeId, purchase.id)
                if (previous?.linkedViewedAt != null && purchase.taskId != null) {
                    queries.upsert(listOf(purchase.cachedFor(owner).copy(linkedViewedAt = previous.linkedViewedAt)))
                } else {
                    queries.remove(owner.accountId, owner.homeId, purchase.id)
                }
            }
        }
    }

    override suspend fun remove(
        owner: PurchaseOwner,
        purchaseId: Long,
    ) = access {
        queries.remove(owner.accountId, owner.homeId, purchaseId)
    }

    private suspend fun clearPeriod(
        owner: PurchaseOwner,
        month: YearMonth,
    ) {
        queries.clearPeriod(owner.accountId, owner.homeId, month.start(), month.plusMonths(1).start())
    }

    private suspend fun <T> access(action: suspend () -> T): T =
        try {
            action()
        } catch (error: SQLiteException) {
            throw PurchaseCacheException(error)
        }
}

private const val DELETE_BATCH_SIZE = 500

private fun YearMonth.start(): Long = atDay(1).toEpochDay()

private fun Purchase.cachedFor(owner: PurchaseOwner): CachedPurchase =
    CachedPurchase(
        owner.accountId,
        owner.homeId,
        id,
        name,
        amountKopecks,
        purchasedOn?.toEpochDay(),
        category,
        recipient,
        comment,
        dueOn?.toEpochDay(),
        refundId,
        taskId,
        scheduleId = scheduleId,
    )
