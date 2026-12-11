package app.rutina.feature.finance.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import app.rutina.R
import app.rutina.core.network.ErrorCode
import app.rutina.feature.finance.data.FinanceChange
import app.rutina.feature.finance.data.Income
import app.rutina.feature.home.ui.parseOpeningBalance
import app.rutina.feature.purchases.data.PurchaseCachePosition
import app.rutina.feature.purchases.data.PurchaseRepository
import app.rutina.feature.purchases.data.PurchaseResult
import app.rutina.feature.purchases.data.PurchaseSnapshot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.math.BigDecimal
import java.time.LocalDate
import java.time.YearMonth
import java.util.UUID

internal data class IncomeDraft(
    val original: Income?,
    val generation: UUID,
    val date: LocalDate,
    val amount: String = "",
    val categoryId: Long? = null,
    val comment: String = "",
)

internal data class OpeningDraft(
    val generation: UUID,
    val original: Long,
    val version: Long,
    val amount: String,
)

internal data class FinanceUiState(
    val snapshot: PurchaseSnapshot? = null,
    val selectedMonth: YearMonth? = null,
    val selectedIncome: Long? = null,
    val selectedIncomeDetails: Income? = null,
    val editor: IncomeDraft? = null,
    val opening: OpeningDraft? = null,
    val previousEditor: IncomeDraft? = null,
    val previousOpening: OpeningDraft? = null,
    val busy: Boolean = false,
    val online: Boolean = false,
    val retryResult: Boolean = false,
    val resultUnavailable: Boolean = false,
    val conflictGeneration: UUID? = null,
    val refreshFailed: Boolean = false,
    val conflictIncome: Income? = null,
    val conflictResolved: Boolean = false,
    val message: Int? = null,
) {
    val finance get() = snapshot?.finances
    val month get() = selectedMonth ?: snapshot?.position?.currentMonth
    val hasMonthOperations get() =
        finance?.refundsCovered != null && snapshot?.position?.periods?.any { it.month == month } == true
    val conflict get() = conflictGeneration != null
    val generationChanged get() = conflictGeneration != null && finance?.generation != conflictGeneration
    val cachedIncome get() = finance?.incomes?.find { it.id == selectedIncome }
    val income get() =
        when {
            generationChanged -> null
            conflict && conflictResolved -> conflictIncome
            else -> cachedIncome?.takeIf { it.version >= (selectedIncomeDetails?.version ?: 0) } ?: selectedIncomeDetails
        }

    fun updated(snapshot: PurchaseSnapshot): FinanceUiState {
        val generation = snapshot.finances?.generation
        val editorGeneration = editor?.generation ?: opening?.generation
        val differentGeneration = finance != null && generation != finance?.generation
        return copy(
            snapshot = snapshot,
            conflictGeneration = conflictGeneration ?: editorGeneration?.takeIf { generation != null && generation != it },
            selectedIncome = selectedIncome.takeUnless { differentGeneration },
            selectedIncomeDetails = income.takeUnless { differentGeneration },
            conflictResolved = conflictResolved && !differentGeneration,
            conflictIncome = conflictIncome.takeUnless { differentGeneration },
            previousEditor = previousEditor.takeUnless { differentGeneration },
            previousOpening = previousOpening.takeUnless { differentGeneration },
        )
    }
}

internal class FinanceViewModel(
    private val repository: PurchaseRepository,
    private val refreshCategories: (PurchaseCachePosition) -> Unit = {},
) : ViewModel() {
    private val current = MutableStateFlow(FinanceUiState())
    val state = current.asStateFlow()
    private var pending: Pair<UUID, FinanceChange>? = null

    init {
        viewModelScope.launch {
            repository.homeAccess.collect {
                if (it.blocked) clear()
            }
        }
        viewModelScope.launch {
            repository.replacementGeneration.collect { discardRetiredSnapshot() }
        }
    }

    private fun discardRetiredSnapshot() {
        val value = current.value
        val generation = value.snapshot?.position?.generation ?: return
        if (repository.isCurrentGeneration(generation)) return
        current.value =
            value.copy(
                snapshot = null,
                selectedIncome = null,
                selectedIncomeDetails = null,
                online = false,
                conflictGeneration = value.conflictGeneration ?: value.editor?.generation ?: value.opening?.generation,
                conflictIncome = null,
                conflictResolved = false,
                refreshFailed = true,
            )
    }

    fun clear() {
        pending = null
        current.value = FinanceUiState()
    }

    fun refresh(month: YearMonth? = current.value.selectedMonth) {
        if (current.value.busy) return
        current.value = current.value.copy(selectedMonth = month, busy = true)
        viewModelScope.launch { refreshData(month) }
    }

    fun refreshVisible() {
        val value = current.value
        if (value.editor == null && value.opening == null && value.selectedIncome == null && !value.conflict) {
            refresh()
        } else {
            refreshBalance()
        }
    }

    fun refreshBalance() {
        if (current.value.busy) return
        current.value = current.value.copy(busy = true)
        viewModelScope.launch { refreshData(null) }
    }

    fun refreshConflict() {
        val value = current.value
        if (value.busy) return
        current.value = value.copy(busy = true)
        viewModelScope.launch { fetchConflict(current.value) }
    }

    private suspend fun fetchConflict(value: FinanceUiState) {
        val generation = value.conflictGeneration ?: return
        val id = value.editor?.original?.id ?: value.selectedIncome
        refreshData(null, keepBusy = id != null)
        if (id == null) return
        val access = repository.homeAccess.value
        val updated = current.value
        val result =
            if (updated.online && updated.finance?.generation == generation) {
                repository.incomeDetails(id, generation, access)
            } else {
                PurchaseResult.Unavailable
            }
        if (repository.homeAccess.value.epoch !== access.epoch) return
        current.value =
            current.value.copy(
                busy = false,
                conflictIncome = (result as? PurchaseResult.Success)?.value,
                conflictResolved = result is PurchaseResult.Success || result == PurchaseResult.Rejected(ErrorCode.INCOME_NOT_FOUND),
            )
    }

    private suspend fun refreshData(
        month: YearMonth?,
        keepBusy: Boolean = false,
    ) {
        val access = repository.homeAccess.value
        repository.refresh(loadCached = true, requestedMonth = month, onCached = { snapshot ->
            current.value = current.value.updated(snapshot)
        }) { outcome ->
            if (repository.homeAccess.value.blocked || repository.homeAccess.value.epoch !== access.epoch) {
                clear()
            } else {
                discardRetiredSnapshot()
                val snapshot = (outcome.result as? PurchaseResult.Success)?.value
                val previous = current.value
                val updated = if (snapshot != null) previous.updated(snapshot) else previous
                current.value =
                    updated.copy(
                        online = snapshot?.finances != null,
                        refreshFailed = snapshot == null,
                        message = previous.message.takeUnless { snapshot != null && it == R.string.finance_refresh_failed },
                    )
                if (snapshot?.finances != null) refreshCategories(snapshot.position)
            }
        }
        if (keepBusy) return
        val value = current.value
        val id = value.selectedIncome
        val generation = value.finance?.generation
        val cached = value.cachedIncome
        if (value.online && !value.conflict && value.editor == null && id != null && generation != null &&
            (cached == null || cached != value.income)
        ) {
            val result = repository.incomeDetails(id, generation, access)
            if (repository.homeAccess.value.blocked || repository.homeAccess.value.epoch !== access.epoch) return
            current.value =
                when (result) {
                    is PurchaseResult.Success -> {
                        current.value.copy(selectedIncomeDetails = result.value)
                    }

                    PurchaseResult.Rejected(ErrorCode.INCOME_NOT_FOUND) -> {
                        current.value.copy(selectedIncome = null, selectedIncomeDetails = null, message = R.string.finance_missing)
                    }

                    else -> {
                        current.value.copy(online = false, refreshFailed = true)
                    }
                }
        }
        current.value = current.value.copy(busy = false)
    }

    fun showIncome(id: Long) {
        current.value =
            current.value.copy(
                selectedIncome = id,
                selectedIncomeDetails = null,
                message = null,
                conflictGeneration = null,
                conflictResolved = false,
                conflictIncome = null,
            )
    }

    fun editIncome(income: Income?) {
        val finance = current.value.finance ?: return
        current.value =
            current.value.copy(
                editor = income?.draft(finance.generation) ?: IncomeDraft(null, finance.generation, finance.balance.today),
                previousEditor = null,
                selectedIncome = income?.id,
                selectedIncomeDetails = income,
                message = null,
                conflictGeneration = null,
            )
    }

    fun updateEditor(draft: IncomeDraft) {
        current.value = current.value.copy(editor = draft, message = null)
    }

    fun editOpening() {
        val finance = current.value.finance ?: return
        if (!finance.balance.canManage) return
        val balance = finance.balance
        current.value =
            current.value.copy(
                previousOpening = null,
                opening = OpeningDraft(finance.generation, balance.opening, balance.openingVersion, moneyInput(balance.opening)),
                message = null,
                conflictGeneration = null,
            )
    }

    fun updateOpening(amount: String) {
        current.value = current.value.copy(opening = current.value.opening?.copy(amount = amount), message = null)
    }

    fun saveIncome() {
        val draft = current.value.editor ?: return
        val amount = parseOpeningBalance(draft.amount)?.takeIf { it > 0L }
        if (amount == null || draft.categoryId == null) {
            current.value = current.value.copy(message = R.string.finance_invalid_income)
            return
        }
        val previous = current.value.finance?.balance ?: return
        if (draft.date !in previous.startsOn..previous.today) {
            current.value = current.value.copy(message = R.string.finance_invalid_date)
            return
        }
        submit(FinanceChange.Save(draft.generation, draft.original, amount, draft.date, draft.categoryId, draft.comment))
    }

    fun deleteIncome(change: FinanceChange.Delete) {
        if (current.value.finance
                ?.balance
                ?.canManage == true
        ) {
            submit(change)
        }
    }

    fun confirmOpening(
        draft: OpeningDraft,
        amount: Long,
    ) {
        submit(FinanceChange.Opening(draft.generation, draft.version, amount))
    }

    fun allowNewIncome() {
        val value = current.value
        val editor = value.editor ?: return
        val generation = value.finance?.generation ?: return
        if (!value.resultUnavailable || !value.online || value.busy || editor.original != null) return
        current.value =
            value.copy(
                editor = editor.copy(generation = generation, categoryId = editor.categoryId.takeIf { editor.generation == generation }),
                resultUnavailable = false,
                conflictGeneration = null,
                message = null,
            )
    }

    fun retryResult() {
        val (id, command) = pending ?: return
        submit(command, id)
    }

    fun useLatest() {
        val value = current.value
        val finance = value.finance ?: return
        if (!value.online || value.busy || value.retryResult || value.resultUnavailable || !value.conflict ||
            value.generationChanged
        ) {
            return
        }
        val latest = value.conflictIncome
        val editor = value.editor
        val opening = value.opening
        if (editor != null && latest == null) return
        val balance = finance.balance
        current.value =
            value.copy(
                editor = latest?.takeIf { editor != null }?.draft(finance.generation),
                previousEditor = editor,
                selectedIncomeDetails = latest,
                opening =
                    opening?.copy(
                        original = balance.opening,
                        version = balance.openingVersion,
                        amount = moneyInput(balance.opening),
                    ),
                previousOpening = opening,
                message = null,
                conflictGeneration = null,
                conflictIncome = null,
                conflictResolved = false,
            )
    }

    fun startNewFromConflict() {
        val value = current.value
        val editor = value.editor ?: return
        val generation = value.finance?.generation ?: return
        if (!value.online || value.busy || value.retryResult || value.resultUnavailable || !value.conflict ||
            (!value.generationChanged && (!value.conflictResolved || value.conflictIncome != null))
        ) {
            return
        }
        current.value =
            value.copy(
                editor =
                    editor.copy(
                        original = null,
                        generation = generation,
                        categoryId = editor.categoryId.takeUnless { value.generationChanged },
                    ),
                selectedIncome = null,
                selectedIncomeDetails = null,
                conflictGeneration = null,
                conflictIncome = null,
                conflictResolved = false,
                message = null,
            )
    }

    fun keepLatest() {
        val value = current.value
        if (!value.conflict || value.busy || value.retryResult || value.resultUnavailable) return
        current.value =
            value.copy(
                editor = null,
                opening = null,
                selectedIncome = null,
                selectedIncomeDetails = null,
                previousEditor = null,
                previousOpening = null,
                conflictGeneration = null,
                conflictResolved = false,
                conflictIncome = null,
                message = null,
            )
    }

    fun back(): Boolean {
        val value = current.value
        if (value.busy) return true
        pending = null
        val clean =
            value.copy(
                resultUnavailable = false,
                previousEditor = null,
                previousOpening = null,
                message = null,
                retryResult = false,
                conflictGeneration = null,
                conflictResolved = false,
                conflictIncome = null,
            )
        current.value =
            when {
                value.opening != null -> clean.copy(opening = null)
                value.editor != null -> clean.copy(editor = null)
                value.selectedIncome != null -> clean.copy(selectedIncome = null, selectedIncomeDetails = null)
                else -> return false
            }
        return true
    }

    private fun submit(
        change: FinanceChange,
        originalId: UUID? = null,
    ) {
        val value = current.value
        if (value.busy || (originalId == null && (!value.online || value.retryResult || value.resultUnavailable || value.conflict))) return
        val access = repository.homeAccess.value
        current.value = value.copy(busy = true, message = null)
        viewModelScope.launch {
            val submission = originalId ?: (repository.issueSubmission(access) as? PurchaseResult.Success)?.value
            if (repository.homeAccess.value.epoch !== access.epoch) return@launch
            if (submission == null) {
                current.value = current.value.copy(busy = false, message = R.string.finance_refresh_failed)
                return@launch
            }
            val result = repository.mutateFinance(submission, change, access)
            if (repository.homeAccess.value.epoch !== access.epoch) return@launch
            pending =
                if (result == PurchaseResult.Unknown || (originalId != null && result == PurchaseResult.Unavailable)) {
                    submission to change
                } else {
                    null
                }
            current.value = current.value.copy(retryResult = pending != null)
            when (result) {
                is PurchaseResult.Success -> {
                    current.value =
                        current.value.copy(
                            editor = null,
                            selectedIncome = null,
                            selectedIncomeDetails = null,
                            opening = null,
                            previousEditor = null,
                            previousOpening = null,
                            conflictGeneration = null,
                            conflictResolved = false,
                            conflictIncome = null,
                        )
                    refreshData(value.selectedMonth.takeUnless { change is FinanceChange.Opening })
                }

                is PurchaseResult.Rejected -> {
                    val conflict = result.code == ErrorCode.FINANCE_VERSION_CONFLICT || result.code == ErrorCode.INCOME_NOT_FOUND
                    current.value =
                        current.value.copy(
                            busy = conflict,
                            conflictGeneration = change.generation.takeIf { conflict },
                            conflictResolved = false,
                            conflictIncome = null,
                            resultUnavailable = result.code == ErrorCode.PURCHASE_RESULT_UNAVAILABLE,
                            message =
                                when (result.code) {
                                    ErrorCode.FINANCE_VERSION_CONFLICT -> R.string.finance_conflict
                                    ErrorCode.INCOME_NOT_FOUND -> R.string.finance_missing
                                    ErrorCode.PURCHASE_CATEGORY_UNAVAILABLE -> R.string.finance_category_unavailable
                                    ErrorCode.PURCHASE_DATE_OUT_OF_RANGE -> R.string.finance_invalid_date
                                    ErrorCode.PURCHASE_RESULT_UNAVAILABLE -> R.string.finance_result_unavailable
                                    ErrorCode.AUTH_HOME_FORBIDDEN -> R.string.finance_forbidden
                                    else -> R.string.finance_refresh_failed
                                },
                        )
                    if (conflict) fetchConflict(current.value)
                }

                PurchaseResult.Unknown -> {
                    current.value = current.value.copy(busy = false, message = R.string.finance_unknown)
                }

                PurchaseResult.Unavailable -> {
                    current.value =
                        current.value.copy(
                            busy = false,
                            online = false,
                            message = if (pending == null) R.string.finance_refresh_failed else R.string.finance_unknown,
                        )
                }
            }
        }
    }

    companion object {
        fun factory(
            repository: PurchaseRepository,
            refreshCategories: (PurchaseCachePosition) -> Unit,
        ): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = FinanceViewModel(repository, refreshCategories) as T
            }
    }
}

private fun Income.draft(generation: UUID): IncomeDraft =
    IncomeDraft(this, generation, date, moneyInput(amount), categoryId, comment.orEmpty())

private fun moneyInput(amount: Long): String = BigDecimal.valueOf(amount, 2).toPlainString()
