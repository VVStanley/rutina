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
import app.rutina.feature.purchases.data.CategoryData
import app.rutina.feature.purchases.data.PurchaseRepository
import app.rutina.feature.purchases.data.PurchaseResult
import app.rutina.feature.purchases.data.PurchaseSnapshot
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.Month
import java.time.YearMonth
import java.time.ZoneId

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
)

internal class ExpenseReportViewModel(
    private val purchases: PurchaseRepository,
    private val categories: CategoryData,
    private val home: HomeData,
) : ViewModel() {
    private val current = MutableStateFlow<ExpenseReportUiState?>(null)
    val state = current.asStateFlow()
    private var loading: Job? = null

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
        var result: PurchaseResult<PurchaseSnapshot> = PurchaseResult.Unavailable
        purchases.refresh(loadCached = true, requestedRange = period.months, onCached = { cached = it }) { result = it.result }
        val fresh = (result as? PurchaseResult.Success)?.value
        val categoryResult = fresh?.let { categories.refresh(it.position) }
        val freshCatalog = (categoryResult as? PurchaseResult.Success)?.value
        val canUseCache =
            when (val failure = categoryResult ?: result) {
                is PurchaseResult.Rejected -> failure.code == ErrorCode.DATABASE_UNAVAILABLE
                PurchaseResult.Unknown, PurchaseResult.Unavailable -> true
                is PurchaseResult.Success -> false
            }
        val snapshot =
            when {
                freshCatalog != null -> fresh
                canUseCache -> cached?.takeIf { fresh == null || it.position.generation == fresh.position.generation }
                else -> null
            }
        val catalog = freshCatalog ?: if (canUseCache) categories.cached() else null
        val familyResult = if (fresh == null) HomeResult.Unavailable else home.refreshReportFamily(access.epoch)
        val cards =
            when (familyResult) {
                is HomeResult.Success -> familyResult.value
                is HomeResult.Rejected -> if (familyResult.code == ErrorCode.DATABASE_UNAVAILABLE) home.cachedFamily() else emptyList()
                HomeResult.Unavailable -> home.cachedFamily()
            }
        val previous = current.value ?: return
        if (purchases.homeAccess.value.epoch !== access.epoch || purchases.homeAccess.value.blocked) {
            current.value = previous.copy(source = null, catalog = null, cards = emptyList(), loading = false)
            return
        }
        val month =
            fresh?.position?.currentMonth ?: (homeZone ?: snapshot?.position?.homeTimeZone)?.let(YearMonth::now) ?: YearMonth.now()
        val source = snapshot?.report(period, month, catalog)
        val filter = previous.filter
        val checkedFilter =
            filter.copy(
                category = filter.category.takeUnless { id -> freshCatalog != null && freshCatalog.entries.none { it.id == id } },
                subcategory = filter.subcategory.takeUnless { id -> freshCatalog != null && freshCatalog.entries.none { it.id == id } },
                recipient = filter.recipient.takeUnless { id -> familyResult is HomeResult.Success && cards.none { it.id == id } },
            )
        current.value =
            previous.copy(
                source = source,
                catalog = catalog,
                cards = cards,
                filter = checkedFilter,
                loading = false,
                refreshFailed = freshCatalog == null || familyResult !is HomeResult.Success,
            )
        if (snapshot != null && snapshot !== fresh && source != null) purchases.reportViewed(period.months, snapshot, access)
    }

    companion object {
        fun factory(
            purchases: PurchaseRepository,
            categories: CategoryData,
            home: HomeData,
        ): ViewModelProvider.Factory = viewModelFactory { initializer { ExpenseReportViewModel(purchases, categories, home) } }
    }
}
