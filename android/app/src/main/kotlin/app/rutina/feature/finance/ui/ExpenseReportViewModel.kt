package app.rutina.feature.finance.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.rutina.core.network.ErrorCode
import app.rutina.feature.finance.data.ExpenseFilter
import app.rutina.feature.finance.data.ExpensePeriod
import app.rutina.feature.finance.data.ExpenseReportSource
import app.rutina.feature.finance.data.report
import app.rutina.feature.home.data.FamilyCard
import app.rutina.feature.home.data.HomeData
import app.rutina.feature.home.data.HomeResult
import app.rutina.feature.purchases.data.CategoryCatalog
import app.rutina.feature.purchases.data.PurchaseRepository
import app.rutina.feature.purchases.data.PurchaseResult
import app.rutina.feature.purchases.data.PurchaseSnapshot
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.Month
import java.time.YearMonth
import java.time.ZoneId
import java.util.UUID

internal enum class ExpensePeriodMode { MONTH, YEAR, RANGE }

internal data class ExpenseReportSelection(
    val month: Month,
    val year: String,
    val first: LocalDate,
    val last: LocalDate,
    val mode: ExpensePeriodMode = ExpensePeriodMode.MONTH,
) {
    fun period(): ExpensePeriod? {
        if (mode == ExpensePeriodMode.RANGE) return ExpensePeriod(first, last).takeIf { first <= last }
        val selectedYear = year.takeIf { it.length == 4 }?.toIntOrNull()?.takeIf { it in 1..9999 } ?: return null
        val firstMonth = if (mode == ExpensePeriodMode.MONTH) month else Month.JANUARY
        val lastMonth = if (mode == ExpensePeriodMode.MONTH) month else Month.DECEMBER
        return ExpensePeriod(YearMonth.of(selectedYear, firstMonth).atDay(1), YearMonth.of(selectedYear, lastMonth).atEndOfMonth())
    }
}

internal data class ExpenseReportUiState(
    val selection: ExpenseReportSelection,
    val filter: ExpenseFilter = ExpenseFilter(),
    val catalog: CategoryCatalog? = null,
    val cards: List<FamilyCard> = emptyList(),
    val source: ExpenseReportSource? = null,
    val loading: Boolean = true,
    val refreshFailed: Boolean = false,
    val generation: UUID? = null,
)

internal class ExpenseReportViewModel(
    private val purchases: PurchaseRepository,
    private val home: HomeData,
) : ViewModel() {
    private val current = MutableStateFlow<ExpenseReportUiState?>(null)
    val state = current.asStateFlow()
    private var loading: Job? = null

    init {
        viewModelScope.launch {
            purchases.replacementGeneration.collect {
                val value = current.value ?: return@collect
                if (value.generation != null && !purchases.isCurrentGeneration(value.generation)) {
                    current.value = value.withoutSnapshot()
                }
            }
        }
    }

    suspend fun open(
        month: YearMonth?,
        homeZone: ZoneId?,
    ) {
        val selected = month ?: homeZone?.let(YearMonth::now) ?: purchases.cachedReportMonth() ?: YearMonth.now()
        val year = selected.year.toString().padStart(4, '0')
        current.value = ExpenseReportUiState(ExpenseReportSelection(selected.month, year, selected.atDay(1), selected.atEndOfMonth()))
    }

    fun close() {
        loading?.cancel()
        loading = null
        current.value = null
    }

    fun select(
        selection: ExpenseReportSelection,
        homeZone: ZoneId?,
    ) {
        val previous = current.value ?: return
        if (selection.period() == previous.selection.period()) {
            current.value = previous.copy(selection = selection)
            return
        }
        loading?.cancel()
        loading = null
        current.value = previous.copy(selection = selection, source = null, loading = false)
        refresh(homeZone)
    }

    fun filter(
        filter: ExpenseFilter,
        homeZone: ZoneId?,
    ) {
        val previous = current.value ?: return
        if (filter == previous.filter) return
        current.value = previous.copy(filter = filter)
        refresh(homeZone)
    }

    fun refresh(homeZone: ZoneId?) {
        val selected = current.value ?: return
        val period = selected.selection.period() ?: return
        if (loading?.isActive == true) return
        current.value = selected.copy(loading = true, refreshFailed = false)
        loading = viewModelScope.launch { load(period, homeZone) }
    }

    private suspend fun load(
        period: ExpensePeriod,
        homeZone: ZoneId?,
    ) {
        val access = purchases.homeAccess.value
        var cached: PurchaseSnapshot? = null
        val result = exchange(period, onCached = { cached = it })
        var fresh = (result as? PurchaseResult.Success)?.value
        val canUseCache =
            when (result) {
                is PurchaseResult.Rejected -> result.code == ErrorCode.DATABASE_UNAVAILABLE
                PurchaseResult.Unknown, PurchaseResult.Unavailable -> true
                is PurchaseResult.Success -> false
            }
        var snapshot = fresh ?: cached.takeIf { canUseCache }
        var source = snapshot?.let { buildSource(it, period, homeZone, fresh != null) }
        val familyGeneration = fresh?.position?.generation
        val familyResult = if (fresh == null) HomeResult.Unavailable else home.refreshReportFamily(access.epoch)
        val cards =
            when (familyResult) {
                is HomeResult.Success -> familyResult.value
                is HomeResult.Rejected -> if (familyResult.code == ErrorCode.DATABASE_UNAVAILABLE) home.cachedFamily() else emptyList()
                HomeResult.Unavailable -> home.cachedFamily()
            }
        var refreshFailed = fresh == null || familyResult !is HomeResult.Success
        val recipient = current.value?.filter?.recipient
        if (familyResult is HomeResult.Success && recipient != null &&
            cards.none { it.id == recipient } && source?.lines?.any { it.recipientId == recipient } == true &&
            purchases.homeAccess.value.epoch === access.epoch && !purchases.homeAccess.value.blocked
        ) {
            val followUp = exchange(period)
            val updated = (followUp as? PurchaseResult.Success)?.value
            if (updated != null) {
                fresh = updated
                snapshot = updated
                source = buildSource(updated, period, homeZone, confirmed = true)
            } else {
                refreshFailed = true
            }
        }
        val sourceGeneration = snapshot?.position?.generation
        if (snapshot != null && !purchases.canPublishReport(snapshot, access)) {
            snapshot = null
            source = null
            refreshFailed = true
        }
        currentCoroutineContext().ensureActive()
        val previous = current.value ?: return
        if (previous.selection.period() != period) return
        if (purchases.homeAccess.value.epoch !== access.epoch || purchases.homeAccess.value.blocked) {
            current.value = previous.copy(source = null, catalog = null, cards = emptyList(), loading = false)
            return
        }
        val generation = snapshot?.position?.generation
        if ((sourceGeneration != null && !purchases.isCurrentGeneration(sourceGeneration)) ||
            (familyGeneration != null && !purchases.isCurrentGeneration(familyGeneration))
        ) {
            current.value = previous.withoutSnapshot().copy(loading = false)
            return
        }
        val catalog = snapshot?.let { copy -> copy.categories?.takeIf { it.cursor.generation == copy.position.generation } }
        val freshCatalog = catalog.takeIf { snapshot === fresh }
        val filter =
            if (previous.generation != null && !purchases.isCurrentGeneration(previous.generation)) {
                ExpenseFilter(family = previous.filter.family)
            } else {
                previous.filter
            }
        val checkedFilter =
            filter.copy(
                category = filter.category.takeUnless { id -> freshCatalog != null && freshCatalog.entries.none { it.id == id } },
                subcategory = filter.subcategory.takeUnless { id -> freshCatalog != null && freshCatalog.entries.none { it.id == id } },
                recipient =
                    filter.recipient.takeUnless { id ->
                        familyResult is HomeResult.Success && cards.none { it.id == id } &&
                            source?.lines?.any { it.recipientId == id } != true
                    },
            )
        val retainedCard =
            previous.cards.find {
                it.id == checkedFilter.recipient && cards.none { card -> card.id == it.id } &&
                    source?.lines?.any { line -> line.recipientId == it.id } == true
            }
        current.value =
            previous.copy(
                source = source,
                catalog = catalog,
                cards = cards + listOfNotNull(retainedCard),
                filter = checkedFilter,
                loading = false,
                refreshFailed = refreshFailed || retainedCard != null,
                generation = generation,
            )
        if (snapshot != null && snapshot !== fresh && source != null) purchases.reportViewed(period.months, snapshot, access)
    }

    private fun ExpenseReportUiState.withoutSnapshot(): ExpenseReportUiState =
        copy(
            source = null,
            catalog = null,
            cards = emptyList(),
            filter = ExpenseFilter(family = filter.family),
            generation = null,
            refreshFailed = true,
        )

    private suspend fun exchange(
        period: ExpensePeriod,
        onCached: ((PurchaseSnapshot) -> Unit)? = null,
    ): PurchaseResult<PurchaseSnapshot> {
        var result: PurchaseResult<PurchaseSnapshot> = PurchaseResult.Unavailable
        purchases.refresh(loadCached = onCached != null, requestedRange = period.months, onCached = onCached ?: {}) {
            result = it.result
        }
        return result
    }

    private fun buildSource(
        snapshot: PurchaseSnapshot,
        period: ExpensePeriod,
        homeZone: ZoneId?,
        confirmed: Boolean,
    ): ExpenseReportSource? {
        val month =
            snapshot.position.currentMonth?.takeIf { confirmed }
                ?: (homeZone ?: snapshot.position.homeTimeZone)?.let(YearMonth::now)
                ?: YearMonth.now()
        return snapshot.report(period, month, snapshot.categories)
    }

    companion object {
        fun factory(
            purchases: PurchaseRepository,
            home: HomeData,
        ): ViewModelProvider.Factory = viewModelFactory { initializer { ExpenseReportViewModel(purchases, home) } }
    }
}
