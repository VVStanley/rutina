package app.rutina.feature.purchases.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.rutina.core.network.ErrorCode
import app.rutina.feature.auth.data.SessionAccess
import app.rutina.feature.purchases.data.ConfirmedPurchase
import app.rutina.feature.purchases.data.NewPurchase
import app.rutina.feature.purchases.data.Purchase
import app.rutina.feature.purchases.data.PurchaseOptions
import app.rutina.feature.purchases.data.PurchaseRepository
import app.rutina.feature.purchases.data.PurchaseResult
import app.rutina.feature.purchases.data.orderedPurchases
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

internal data class Draft(
    val name: String = "",
    val amount: String = "",
    val date: LocalDate? = null,
    val categoryId: Long? = null,
    val recipientId: Long? = null,
    val comment: String = "",
)

internal data class PendingPurchase(
    val id: UUID,
    val purchase: NewPurchase,
)

internal enum class PurchaseMessage {
    OPTIONS_FAILED,
    CONNECTION_FAILED,
    HOME_NOT_CONFIGURED,
    NAME_REQUIRED,
    AMOUNT_INVALID,
    DATE_INVALID,
    CATEGORY_REQUIRED,
    CATEGORY_UNAVAILABLE,
    RECIPIENT_UNAVAILABLE,
    SAVE_REJECTED,
    UNKNOWN_RESULT,
    RESULT_UNAVAILABLE,
}

internal sealed interface PurchasePage {
    data object Home : PurchasePage

    data object List : PurchasePage

    data class Detail(
        val id: Long,
    ) : PurchasePage

    data class Form(
        val returnsHome: Boolean = false,
        val draft: Draft = Draft(),
        val options: PurchaseOptions? = null,
        val loadingOptions: Boolean = false,
        val datePickerOpen: Boolean = false,
        val recipientNeedsChoice: Boolean = false,
        val submitting: Boolean = false,
        val pending: PendingPurchase? = null,
        val message: PurchaseMessage? = null,
    ) : PurchasePage {
        val uncertain: Boolean get() = pending != null || message == PurchaseMessage.RESULT_UNAVAILABLE
    }
}

internal data class PurchaseState(
    val page: PurchasePage = PurchasePage.Home,
    val suspendedForm: PurchasePage.Form? = null,
    val purchases: List<Purchase> = emptyList(),
    val refreshedAt: Instant? = null,
    val refreshing: Boolean = false,
    val refreshFailed: Boolean = false,
    val homeNotConfigured: Boolean = false,
    val cacheWriteFailed: Boolean = false,
)

internal class PurchaseViewModel(
    private val repository: PurchaseRepository,
    private val sessionAccess: StateFlow<SessionAccess>,
) : ViewModel() {
    private val mutableState = MutableStateFlow(PurchaseState())
    val state: StateFlow<PurchaseState> = mutableState.asStateFlow()

    private var listJob: Job? = null
    private var optionsJob: Job? = null
    private var saveJob: Job? = null
    private var activeAccess = sessionAccess.value

    init {
        viewModelScope.launch { sessionAccess.collect { synchronizeSession() } }
    }

    fun refresh() {
        synchronizeSession()
        if (!hasAccess() || mutableState.value.refreshing) return
        mutableState.update { it.copy(refreshing = true, refreshFailed = false) }
        listJob =
            viewModelScope.launch {
                if (mutableState.value.refreshedAt == null) {
                    repository.cached()?.let { snapshot ->
                        ensureActiveSession()
                        mutableState.update {
                            it.copy(purchases = orderedPurchases(it.purchases + snapshot.purchases), refreshedAt = snapshot.refreshedAt)
                        }
                    }
                }
                val result =
                    repository.refresh { snapshot ->
                        if (hasAccess()) {
                            mutableState.update {
                                it.copy(
                                    purchases = snapshot.purchases,
                                    refreshedAt = snapshot.refreshedAt,
                                    homeNotConfigured = false,
                                    cacheWriteFailed = false,
                                )
                            }
                        }
                    }
                ensureActiveSession()
                when (result) {
                    is PurchaseResult.Success -> {
                        mutableState.update { it.copy(refreshing = false) }
                    }

                    else -> {
                        val notConfigured = result == PurchaseResult.Rejected(ErrorCode.PURCHASE_HOME_NOT_CONFIGURED)
                        mutableState.update {
                            it.copy(
                                purchases = if (notConfigured) emptyList() else it.purchases,
                                refreshedAt = if (notConfigured) null else it.refreshedAt,
                                refreshing = false,
                                refreshFailed = !notConfigured,
                                homeNotConfigured = notConfigured,
                            )
                        }
                    }
                }
            }
    }

    fun backFromList() {
        mutableState.update { it.copy(page = it.suspendedForm ?: PurchasePage.Home, suspendedForm = null) }
    }

    fun openList() {
        mutableState.update { it.copy(page = PurchasePage.List) }
        refresh()
    }

    fun updateListFromForm() {
        val form = form() ?: return
        if (form.message != PurchaseMessage.RESULT_UNAVAILABLE) return
        mutableState.update { it.copy(page = PurchasePage.List, suspendedForm = form) }
        refresh()
    }

    fun openDetail(id: Long) {
        mutableState.update { it.copy(page = PurchasePage.Detail(id)) }
    }

    fun closeDetail() {
        mutableState.update { it.copy(page = PurchasePage.List) }
    }

    fun openForm() {
        val page = mutableState.value.page
        if (page is PurchasePage.Form) return
        mutableState.update { it.copy(page = PurchasePage.Form(returnsHome = page == PurchasePage.Home)) }
        refreshOptions()
    }

    fun closeForm() {
        val form = form() ?: return
        if (form.submitting) return
        optionsJob?.cancel()
        val previous = if (form.returnsHome) PurchasePage.Home else PurchasePage.List
        mutableState.update { it.copy(page = previous) }
    }

    fun edit(transform: (Draft) -> Draft) {
        updateForm {
            if (it.uncertain || it.submitting) it else it.copy(draft = transform(it.draft))
        }
    }

    fun refreshOptions() = loadOptions(openDatePicker = false)

    fun openDatePicker() = loadOptions(openDatePicker = true)

    fun finishDateSelection(date: LocalDate? = null) {
        updateForm {
            if (!it.datePickerOpen) {
                it
            } else {
                it.copy(
                    datePickerOpen = false,
                    draft = it.draft.copy(date = date ?: it.draft.date),
                )
            }
        }
    }

    fun selectRecipient(id: Long?) {
        updateForm { form ->
            if (form.uncertain || form.submitting || form.loadingOptions) {
                form
            } else {
                form.copy(
                    draft = form.draft.copy(recipientId = id),
                    recipientNeedsChoice = false,
                    message = form.message?.takeUnless { it == PurchaseMessage.RECIPIENT_UNAVAILABLE },
                )
            }
        }
    }

    private fun loadOptions(openDatePicker: Boolean) {
        if (!hasAccess()) return
        val current = form() ?: return
        if (current.loadingOptions || current.submitting || current.uncertain || current.datePickerOpen) return
        updateForm { it.copy(loadingOptions = true) }
        optionsJob =
            viewModelScope.launch {
                val result = repository.form()
                ensureActiveSession()
                when (result) {
                    is PurchaseResult.Success -> {
                        updateForm { form ->
                            val options = result.value
                            val draft = form.draft
                            val recipientMissing =
                                draft.recipientId?.let { id -> options.recipients.none { it.id == id } } == true
                            val datesAvailable = options.accountingStartsOn <= options.today
                            val message =
                                form.message?.takeUnless {
                                    it == PurchaseMessage.OPTIONS_FAILED || it == PurchaseMessage.HOME_NOT_CONFIGURED
                                }
                            form.copy(
                                options = options,
                                loadingOptions = false,
                                datePickerOpen = openDatePicker && datesAvailable,
                                recipientNeedsChoice = form.recipientNeedsChoice || recipientMissing,
                                draft =
                                    draft.copy(
                                        date = draft.date ?: options.today,
                                        categoryId = draft.categoryId?.takeIf { id -> options.categories.any { it.id == id } },
                                        recipientId = if (recipientMissing) null else draft.recipientId,
                                    ),
                                message =
                                    when {
                                        openDatePicker && !datesAvailable -> PurchaseMessage.DATE_INVALID
                                        recipientMissing && message == null -> PurchaseMessage.RECIPIENT_UNAVAILABLE
                                        else -> message
                                    },
                            )
                        }
                    }

                    else -> {
                        val message = result.optionsMessage()
                        updateForm {
                            it.copy(
                                loadingOptions = false,
                                options = it.options.takeIf { openDatePicker && message == PurchaseMessage.OPTIONS_FAILED },
                                message = message,
                            )
                        }
                    }
                }
            }
    }

    fun save() {
        if (!hasAccess()) return
        val current = form() ?: return
        val options = current.options ?: return
        if (current.submitting || current.loadingOptions || current.uncertain || current.datePickerOpen || current.recipientNeedsChoice) {
            return
        }
        val draft = current.draft
        val amount = parseKopecks(draft.amount)
        val date = draft.date
        val category = draft.categoryId
        when {
            draft.name.isBlank() -> {
                show(PurchaseMessage.NAME_REQUIRED)
            }

            amount == null -> {
                show(PurchaseMessage.AMOUNT_INVALID)
            }

            date == null || date !in options.accountingStartsOn..options.today -> {
                show(PurchaseMessage.DATE_INVALID)
            }

            category == null -> {
                show(PurchaseMessage.CATEGORY_REQUIRED)
            }

            else -> {
                val purchase = NewPurchase(draft.name.trim(), amount, date, category, draft.recipientId, draft.comment.trim())
                updateForm { it.copy(submitting = true, message = null) }
                saveJob =
                    viewModelScope.launch {
                        val result = repository.issueSubmission()
                        ensureActiveSession()
                        when (result) {
                            is PurchaseResult.Success -> submit(PendingPurchase(result.value, purchase), checking = false)
                            else -> show(result.connectionMessage())
                        }
                    }
            }
        }
    }

    fun checkResult() {
        if (!hasAccess()) return
        val current = form() ?: return
        val pending = current.pending ?: return
        if (current.submitting) return
        updateForm { it.copy(submitting = true) }
        saveJob = viewModelScope.launch { submit(pending, checking = true) }
    }

    fun startNewAfterUnknown() {
        updateForm {
            if (it.message == PurchaseMessage.RESULT_UNAVAILABLE) it.copy(message = null) else it
        }
        refreshOptions()
    }

    private suspend fun submit(
        pending: PendingPurchase,
        checking: Boolean,
    ) {
        val result = repository.create(pending.id, pending.purchase)
        ensureActiveSession()
        when (result) {
            is PurchaseResult.Success -> {
                onSaved(result.value)
            }

            PurchaseResult.Unknown -> {
                unknown(pending)
            }

            PurchaseResult.Unavailable -> {
                if (checking) unknown(pending) else show(PurchaseMessage.CONNECTION_FAILED)
            }

            is PurchaseResult.Rejected -> {
                val (message, reload) =
                    when (result.code) {
                        ErrorCode.PURCHASE_RESULT_UNAVAILABLE -> PurchaseMessage.RESULT_UNAVAILABLE to false
                        ErrorCode.PURCHASE_CATEGORY_UNAVAILABLE -> PurchaseMessage.CATEGORY_UNAVAILABLE to true
                        ErrorCode.PURCHASE_RECIPIENT_UNAVAILABLE -> PurchaseMessage.RECIPIENT_UNAVAILABLE to true
                        ErrorCode.PURCHASE_DATE_OUT_OF_RANGE -> PurchaseMessage.DATE_INVALID to true
                        ErrorCode.PURCHASE_HOME_NOT_CONFIGURED -> PurchaseMessage.HOME_NOT_CONFIGURED to false
                        else -> PurchaseMessage.SAVE_REJECTED to false
                    }
                updateForm {
                    val draft =
                        when (result.code) {
                            ErrorCode.PURCHASE_CATEGORY_UNAVAILABLE -> it.draft.copy(categoryId = null)
                            ErrorCode.PURCHASE_RECIPIENT_UNAVAILABLE -> it.draft.copy(recipientId = null)
                            else -> it.draft
                        }
                    it.copy(
                        draft = draft,
                        recipientNeedsChoice = it.recipientNeedsChoice || result.code == ErrorCode.PURCHASE_RECIPIENT_UNAVAILABLE,
                        submitting = false,
                        pending = null,
                        message = message,
                    )
                }
                if (reload) refreshOptions()
            }
        }
    }

    private fun onSaved(confirmed: ConfirmedPurchase) {
        mutableState.update {
            it.copy(
                page = PurchasePage.List,
                purchases = orderedPurchases(listOf(confirmed.purchase) + it.purchases),
                cacheWriteFailed = it.cacheWriteFailed || !confirmed.cached,
            )
        }
    }

    private fun unknown(pending: PendingPurchase) {
        updateForm { it.copy(pending = pending, submitting = false, message = PurchaseMessage.UNKNOWN_RESULT) }
    }

    private fun show(message: PurchaseMessage) {
        updateForm { it.copy(submitting = false, message = message) }
    }

    private fun synchronizeSession() {
        val latest = sessionAccess.value
        if (latest === activeAccess) return
        activeAccess = latest
        listJob?.cancel()
        optionsJob?.cancel()
        saveJob?.cancel()
        mutableState.value = PurchaseState()
    }

    private fun hasAccess(): Boolean = sessionAccess.value === activeAccess && activeAccess.rejection == null

    private suspend fun ensureActiveSession() {
        currentCoroutineContext().ensureActive()
        if (!hasAccess()) throw CancellationException("Purchase session ended")
    }

    private fun form(): PurchasePage.Form? = mutableState.value.page as? PurchasePage.Form

    private fun updateForm(transform: (PurchasePage.Form) -> PurchasePage.Form) {
        mutableState.update { state ->
            val page = state.page as? PurchasePage.Form
            if (page == null) state else state.copy(page = transform(page))
        }
    }

    companion object {
        fun factory(
            repository: PurchaseRepository,
            sessionAccess: StateFlow<SessionAccess>,
        ): ViewModelProvider.Factory = viewModelFactory { initializer { PurchaseViewModel(repository, sessionAccess) } }
    }
}

private fun PurchaseResult<*>.optionsMessage(): PurchaseMessage =
    if (this == PurchaseResult.Rejected(ErrorCode.PURCHASE_HOME_NOT_CONFIGURED)) {
        PurchaseMessage.HOME_NOT_CONFIGURED
    } else {
        PurchaseMessage.OPTIONS_FAILED
    }

private fun PurchaseResult<*>.connectionMessage(): PurchaseMessage =
    if (this == PurchaseResult.Rejected(ErrorCode.PURCHASE_HOME_NOT_CONFIGURED)) {
        PurchaseMessage.HOME_NOT_CONFIGURED
    } else {
        PurchaseMessage.CONNECTION_FAILED
    }

private val amountPattern = Regex("[0-9]+(?:[,.][0-9]{1,2})?")

internal fun parseKopecks(input: String): Long? {
    val amount = input.trim()
    if (!amount.matches(amountPattern)) return null
    val rubles = amount.substringBefore('.').substringBefore(',')
    val fraction = amount.drop(rubles.length).drop(1).padEnd(2, '0')
    return (rubles + fraction).trimStart('0').ifEmpty { "0" }.toLongOrNull()
}
