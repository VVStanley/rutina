package app.rutina.feature.purchases.data

import app.rutina.feature.finance.data.FinanceSync
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneId
import java.util.UUID

internal data class PurchaseSyncCursor(
    val homeId: Long,
    val month: YearMonth,
    val generation: UUID,
    val revision: Long,
)

internal data class PurchasePlansCursor(
    val homeId: Long,
    val generation: UUID,
    val revision: Long,
)

internal data class PurchaseMonthRange(
    val first: YearMonth,
    val last: YearMonth,
) {
    operator fun contains(month: YearMonth): Boolean = month in first..last

    fun months(
        accountingStart: YearMonth,
        current: YearMonth,
    ): Sequence<YearMonth> = generateSequence(maxOf(first, accountingStart)) { it.plusMonths(1) }.takeWhile { it <= minOf(last, current) }
}

internal data class PurchaseSyncRequest(
    val cursors: List<PurchaseSyncCursor>,
    val retainedMonths: List<YearMonth>,
    val requestedMonth: YearMonth?,
    val plansCursor: PurchasePlansCursor? = null,
    val incomeCursors: List<PurchaseSyncCursor>? = null,
    val refundCursors: List<PurchaseSyncCursor>? = null,
    val requestedRange: PurchaseMonthRange? = null,
    val includeCategories: Boolean = false,
    val categoryCursor: CategoryCursor? = null,
    val taskLinks: List<TaskLinkCursor> = emptyList(),
) {
    fun accepts(
        response: PurchaseSyncResponse,
        homeId: Long,
    ): Boolean {
        if (response.homeId != homeId) return false
        val responseTasks = response.taskLinks.orEmpty().map(TaskLinkSnapshot::taskId)
        val requestedTasks = taskLinks.mapTo(mutableSetOf(), TaskLinkCursor::taskId)
        if (responseTasks.distinct().size != responseTasks.size || responseTasks.any { it !in requestedTasks }) return false
        if (response.plans?.full == false &&
            (plansCursor?.generation != response.generation || plansCursor.revision > response.revision)
        ) {
            return false
        }
        val categories = response.categories
        if (includeCategories) {
            if (categories == null || categories.cursor != CategoryCursor(homeId, response.generation, response.revision)) return false
            if (!categories.full &&
                (
                    categoryCursor == null || categoryCursor.homeId != homeId ||
                        categoryCursor.generation != response.generation || categoryCursor.revision > response.revision
                )
            ) {
                return false
            }
            if (refundCursors != null && response.finances?.refundMonths == null) return false
        }
        val current = response.currentMonth
        val finance = response.finances
        val rangeMonths =
            if (requestedRange == null) {
                emptyList()
            } else {
                val balance = finance?.balance ?: return false
                if (finance.refundMonths == null || YearMonth.from(balance.today) != current) return false
                requestedRange.months(YearMonth.from(balance.startsOn), current).toList()
            }
        val expected =
            recentPurchaseMonths(current) + retainedMonths.filter { it <= current } +
                listOfNotNull(requestedMonth?.takeIf { it <= current }) + rangeMonths
        val known = cursors.associateBy(PurchaseSyncCursor::month)
        if (incomeCursors != null) {
            if (finance == null || finance.months.map { it.month }.toSet() != expected ||
                finance.months.size != expected.size
            ) {
                return false
            }
            val incomeKnown = incomeCursors.associateBy(PurchaseSyncCursor::month)
            if (finance.months.any { month ->
                    val cursor = incomeKnown[month.month]
                    !month.full && (cursor?.generation != response.generation || cursor.revision > response.revision)
                }
            ) {
                return false
            }
        }
        val refundMonths = finance?.refundMonths
        if (refundMonths != null) {
            val refundKnown = refundCursors?.associateBy(PurchaseSyncCursor::month) ?: return false
            if (refundMonths.map { it.month }.toSet() != expected || refundMonths.size != expected.size) return false
            if (refundMonths.any { month ->
                    val cursor = refundKnown[month.month]
                    !month.full && (cursor?.generation != response.generation || cursor.revision > response.revision)
                }
            ) {
                return false
            }
        }
        return response.months.map(PurchaseSyncMonth::month).toSet() == expected &&
            response.months.size == expected.size &&
            response.months.all { result ->
                val cursor = known[result.month]
                result.full || (cursor?.generation == response.generation && cursor.revision <= response.revision)
            }
    }
}

internal data class PurchaseSyncMonth(
    val month: YearMonth,
    val full: Boolean,
    val purchases: List<Purchase>,
    val removedIds: List<Long>,
)

internal data class PurchaseSyncPlans(
    val full: Boolean,
    val purchases: List<Purchase>,
    val removedIds: List<Long>,
)

internal data class PurchaseSyncResponse(
    val homeId: Long,
    val currentMonth: YearMonth,
    val generation: UUID,
    val revision: Long,
    val refreshedAt: Instant,
    val months: List<PurchaseSyncMonth>,
    val plans: PurchaseSyncPlans? = null,
    val finances: FinanceSync? = null,
    val homeTimeZone: ZoneId? = null,
    val categories: CategorySync? = null,
    val taskLinks: List<TaskLinkSnapshot>? = null,
)

internal data class PurchasePeriod(
    val month: YearMonth,
    val refreshedAt: Instant,
    val lastViewedAt: Instant?,
)

internal data class PurchaseCachePosition(
    val currentMonth: YearMonth? = null,
    val generation: UUID? = null,
    val revision: Long? = null,
    val periods: List<PurchasePeriod> = emptyList(),
    val plansRefreshedAt: Instant? = null,
    val financeEnabled: Boolean = false,
    val financeCovered: Boolean = false,
    val refundsCovered: Boolean = false,
    val homeTimeZone: ZoneId? = null,
    val monthsWithoutExpenseCategories: Set<YearMonth> = emptySet(),
    val categoriesEnabled: Boolean = false,
    val categoryCursor: CategoryCursor? = null,
    val taskLinks: List<TaskLinkCursor> = emptyList(),
) {
    fun request(
        owner: PurchaseOwner,
        allowDelta: Boolean,
        requestedMonth: YearMonth?,
        now: Instant,
        requestedRange: PurchaseMonthRange? = null,
        allowCategoryDelta: Boolean = allowDelta,
    ): PurchaseSyncRequest {
        val recent = currentMonth?.let(::recentPurchaseMonths).orEmpty()
        val retained =
            periods.filter { period ->
                period.month == requestedMonth || period.lastViewedAt?.isAfter(now.minusSeconds(ARCHIVE_LIFETIME_SECONDS)) == true
            }
        val covered = periods.filter { it.month in recent || requestedRange?.contains(it.month) == true } + retained
        val cursors =
            if (allowDelta && generation != null && revision != null && (!financeEnabled || financeCovered)) {
                covered
                    .distinctBy(PurchasePeriod::month)
                    .filterNot {
                        requestedRange?.contains(it.month) == true && it.month in monthsWithoutExpenseCategories
                    }.map { PurchaseSyncCursor(owner.homeId, it.month, generation, revision) }
            } else {
                emptyList()
            }
        return PurchaseSyncRequest(
            cursors = cursors,
            incomeCursors = cursors.takeIf { financeEnabled },
            refundCursors = (if (refundsCovered) cursors else emptyList()).takeIf { financeEnabled },
            retainedMonths = retained.map(PurchasePeriod::month),
            requestedMonth = requestedMonth,
            requestedRange = requestedRange,
            includeCategories = categoriesEnabled,
            categoryCursor = categoryCursor.takeIf { allowCategoryDelta },
            taskLinks = if (allowDelta) taskLinks else taskLinks.map { it.copy(digest = null) },
            plansCursor =
                if (allowDelta && generation != null && revision != null && plansRefreshedAt != null) {
                    PurchasePlansCursor(owner.homeId, generation, revision)
                } else {
                    null
                },
        )
    }
}

private const val ARCHIVE_LIFETIME_SECONDS = 7 * 24 * 60 * 60L

internal fun recentPurchaseMonths(current: YearMonth): Set<YearMonth> = setOf(current, current.minusMonths(1), current.minusMonths(2))
