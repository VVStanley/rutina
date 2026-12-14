package app.rutina.feature.purchases.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.rutina.core.network.ErrorCode
import app.rutina.feature.auth.data.PurchaseHomeAccess
import app.rutina.feature.auth.data.SessionAccess
import app.rutina.feature.purchases.data.CategoryCatalog
import app.rutina.feature.purchases.data.ConfirmPurchase
import app.rutina.feature.purchases.data.ConfirmedPurchase
import app.rutina.feature.purchases.data.NewPurchase
import app.rutina.feature.purchases.data.Purchase
import app.rutina.feature.purchases.data.PurchaseDetails
import app.rutina.feature.purchases.data.PurchaseOperationResult
import app.rutina.feature.purchases.data.PurchaseOptions
import app.rutina.feature.purchases.data.PurchaseRepository
import app.rutina.feature.purchases.data.PurchaseResult
import app.rutina.feature.purchases.data.PurchaseSnapshot
import app.rutina.feature.purchases.data.PurchaseTask
import app.rutina.feature.purchases.data.orderedPurchases
import app.rutina.feature.purchases.data.recentPurchaseMonths
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.util.UUID

internal data class Draft(
    val name: String = "",
    val amount: String = "",
    val date: LocalDate? = null,
    val categoryId: Long? = null,
    val recipientId: Long? = null,
    val comment: String = "",
    val categoryGeneration: UUID? = null,
    val planned: Boolean = false,
    val dueOn: LocalDate? = null,
)

internal data class PendingPurchase(
    val id: UUID,
    val purchase: NewPurchase,
)

internal data class DraftReference(
    val draft: Draft,
    val options: PurchaseOptions?,
)

internal data class EditConflict(
    val latest: PurchaseDetails? = null,
    val loading: Boolean = false,
    val failed: Boolean = false,
)

internal sealed interface Deletion {
    data object Confirm : Deletion

    data class Submitting(
        val admitted: Boolean = false,
    ) : Deletion

    data class Unknown(
        val submissionId: UUID,
    ) : Deletion
}

internal enum class PurchaseTransition {
    CONFIRM,
    UNCONFIRM,
}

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
    DETAILS_FAILED,
    DETAILS_REFRESH_REQUIRED,
    EDIT_CONFLICT,
    EDIT_REFRESH_REQUIRED,
    EDIT_REMOVED,
    LINK_UNAVAILABLE,
    LINK_TASK_REMOVED,
    GENERATION_CHANGED,
    PURCHASE_REMOVED,
    DELETE_CHANGED,
    DELETE_FORBIDDEN,
    EDIT_SAVED_THEN_REMOVED,
    ALREADY_PURCHASED,
}

internal sealed interface PurchasePage {
    data object Home : PurchasePage

    data object List : PurchasePage

    data class Detail(
        val id: Long,
        val cached: Purchase? = null,
        val details: PurchaseDetails? = null,
        val loading: Boolean = false,
        val deletion: Deletion? = null,
        val message: PurchaseMessage? = null,
        val cachedGeneration: UUID? = null,
    ) : PurchasePage

    data class Form(
        val returnsHome: Boolean = false,
        val linkedTask: PurchaseTask? = null,
        val draft: Draft = Draft(),
        val options: PurchaseOptions? = null,
        val loadingOptions: Boolean = false,
        val datePickerOpen: Boolean = false,
        val recipientNeedsChoice: Boolean = false,
        val submitting: Boolean = false,
        val pending: PendingPurchase? = null,
        val message: PurchaseMessage? = null,
        val baseline: PurchaseDetails? = null,
        val conflict: EditConflict? = null,
        val earlierDraft: DraftReference? = null,
        val lastRejectedDraft: DraftReference? = null,
        val transition: PurchaseTransition? = null,
    ) : PurchasePage {
        val uncertain: Boolean get() = pending != null || message == PurchaseMessage.RESULT_UNAVAILABLE
        val editable: Boolean get() =
            !submitting && !uncertain && conflict == null &&
                message != PurchaseMessage.EDIT_REMOVED && message != PurchaseMessage.GENERATION_CHANGED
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
    val generationUnavailable: Boolean = false,
    val cacheWriteFailed: Boolean = false,
    val notice: PurchaseMessage? = null,
    val selectedMonth: YearMonth? = null,
    val currentMonth: YearMonth? = null,
    val periodStamps: Map<YearMonth, Instant> = emptyMap(),
    val syncGeneration: UUID? = null,
    val syncRevision: Long? = null,
    val plansRefreshedAt: Instant? = null,
    val showingPlans: Boolean = false,
) {
    val unavailable get() = homeNotConfigured || generationUnavailable

    val listStamp: Instant? get() =
        if (showingPlans) plansRefreshedAt else selectedMonth?.let(periodStamps::get) ?: refreshedAt.takeIf { selectedMonth == null }

    val displayedPurchases: List<Purchase> get() {
        val selected = selectedMonth
        val recent = currentMonth?.let(::recentPurchaseMonths)
        return when {
            showingPlans -> {
                purchases.filter(Purchase::planned).sortedWith(compareBy(nullsLast()) { it.dueOn })
            }

            selected != null && listStamp == null -> {
                emptyList()
            }

            selected != null -> {
                purchases.filter { it.purchasedOn?.let(YearMonth::from) == selected }
            }

            currentMonth != null -> {
                purchases.filter { purchase ->
                    purchase.purchasedOn?.let(YearMonth::from)?.let { it in recent.orEmpty() || it > currentMonth } == true
                }
            }

            else -> {
                purchases.filterNot(Purchase::planned)
            }
        }
    }
}

internal class PurchaseViewModel(
    private val repository: PurchaseRepository,
    private val sessionAccess: StateFlow<SessionAccess>,
    private val refreshCategories: (() -> Unit)? = null,
) : ViewModel() {
    private val mutableState = MutableStateFlow(PurchaseState())
    val state: StateFlow<PurchaseState> = mutableState.asStateFlow()

    private var listJob: Job? = null
    private var optionsJob: Job? = null
    private var detailsJob: Job? = null
    private var saveJob: Job? = null
    private var activeAccess = sessionAccess.value
    private var categoryCatalog: CategoryCatalog? = null

    init {
        viewModelScope.launch { sessionAccess.collect { synchronizeSession() } }
        viewModelScope.launch {
            repository.replacementGeneration.collect { generation ->
                val value = mutableState.value
                val details = value.page as? PurchasePage.Detail
                val form = (value.page as? PurchasePage.Form) ?: value.suspendedForm
                val visibleGeneration =
                    details?.details?.generation ?: details?.cachedGeneration ?: value.syncGeneration
                        ?: form?.linkedTask?.generation ?: form?.baseline?.generation ?: form?.draft?.categoryGeneration
                if (generation != null && visibleGeneration != null && visibleGeneration != generation &&
                    hasAccess() && !repository.homeAccess.value.blocked
                ) {
                    blockHome(generationChanged = true)
                }
            }
        }
        viewModelScope.launch {
            var epoch = repository.homeAccess.value.epoch
            repository.homeAccess.collect {
                val changed = epoch !== it.epoch
                epoch = it.epoch
                if (hasAccess() && (it.blocked || changed)) {
                    blockHome()
                    if (!it.blocked) refresh()
                }
            }
        }
    }

    fun refresh() {
        synchronizeSession()
        val current = mutableState.value
        if (!hasAccess() || current.refreshing) return
        val requestedMonth = current.selectedMonth.takeIf { current.page == PurchasePage.List }
        mutableState.update { it.copy(refreshing = true, refreshFailed = false) }
        listJob =
            viewModelScope.launch {
                repository.refresh(
                    loadCached = true,
                    onCached = { snapshot ->
                        if (hasAccess()) publishSnapshot(snapshot, fromNetwork = false)
                    },
                    requestedMonth = requestedMonth,
                ) { (result) ->
                    ensureActiveSession()
                    when (result) {
                        is PurchaseResult.Success -> {
                            publishSnapshot(result.value, fromNetwork = true)
                        }

                        PurchaseResult.Rejected(ErrorCode.PURCHASE_HOME_NOT_CONFIGURED) -> {
                            blockHome()
                            mutableState.update { it.copy(refreshing = false) }
                        }

                        else -> {
                            val generation = mutableState.value.syncGeneration
                            if (!repository.homeAccess.value.blocked && !repository.isCurrentGeneration(generation)) {
                                blockHome(generationChanged = true)
                            }
                            mutableState.update { it.copy(refreshing = false, refreshFailed = true) }
                        }
                    }
                }
                val latest = mutableState.value
                if (latest.page == PurchasePage.List && requestedMonth != latest.selectedMonth && !latest.unavailable) refresh()
            }
    }

    private fun publishSnapshot(
        snapshot: PurchaseSnapshot,
        fromNetwork: Boolean,
    ) {
        val previous = mutableState.value
        val next = previous.withSnapshot(snapshot)
        val generationChanged = previous.syncGeneration != null && previous.syncGeneration != next.syncGeneration
        val samePosition =
            previous.refreshedAt == next.refreshedAt && previous.periodStamps == next.periodStamps &&
                previous.syncGeneration == next.syncGeneration && previous.syncRevision == next.syncRevision &&
                previous.plansRefreshedAt == next.plansRefreshedAt
        // A failed Room write leaves the confirmed result in memory until the next applied exchange.
        if (!fromNetwork && previous.cacheWriteFailed && samePosition) return
        if (generationChanged && !previous.generationUnavailable) blockHome(generationChanged = true)
        mutableState.update {
            it.withSnapshot(snapshot).copy(
                page = it.page.afterListRefresh(next),
                refreshing = it.refreshing && !fromNetwork,
                homeNotConfigured = false,
                generationUnavailable = false,
                cacheWriteFailed = false,
            )
        }
        if (previous.unavailable || generationChanged) {
            resumeAfterHomeRefresh()
        } else if (fromNetwork) {
            val detail = detail()
            if (detail?.details?.purchase?.outsideLoadedMonths(next) == true && next.purchases.none { it.id == detail.id }) {
                loadDetails(keepVisible = true)
            }
        }
    }

    fun showPlans(show: Boolean) {
        mutableState.update { it.copy(showingPlans = show, notice = null) }
    }

    fun selectMonth(month: YearMonth?) {
        if (month == mutableState.value.selectedMonth) return
        mutableState.update { it.copy(selectedMonth = month) }
        refresh()
    }

    private fun blockHome(generationChanged: Boolean = false) {
        categoryCatalog = null
        optionsJob?.cancel()
        detailsJob?.cancel()
        saveJob?.cancel()
        mutableState.update { state ->
            state.copy(
                page =
                    when (val page = state.page) {
                        is PurchasePage.Form -> {
                            page.withoutHomeData(generationChanged)
                        }

                        is PurchasePage.Detail -> {
                            val cleared = page.withoutHomeData()
                            if (generationChanged && cleared.message == null) PurchasePage.List else cleared
                        }

                        else -> {
                            page
                        }
                    },
                suspendedForm = state.suspendedForm?.withoutHomeData(generationChanged),
                purchases = emptyList(),
                refreshedAt = null,
                periodStamps = emptyMap(),
                currentMonth = null,
                plansRefreshedAt = null,
                syncRevision = null,
                homeNotConfigured = !generationChanged,
                generationUnavailable = generationChanged,
                cacheWriteFailed = false,
                notice = null,
            )
        }
    }

    private fun resumeAfterHomeRefresh() {
        updateForm { it.requiringCurrentPurchase() }
        mutableState.update { it.copy(suspendedForm = it.suspendedForm?.requiringCurrentPurchase()) }
        refreshOptions()
        refreshDetails()
    }

    fun backFromList() {
        val resumed = mutableState.value.suspendedForm
        mutableState.update { it.copy(page = it.suspendedForm ?: PurchasePage.Home, suspendedForm = null, selectedMonth = null) }
        if (resumed != null && resumed.message == null && resumed.options == null) refreshOptions()
    }

    fun openList() {
        mutableState.update { it.copy(page = PurchasePage.List) }
        refresh()
    }

    fun openListAfterSetup() {
        if (mutableState.value.page == PurchasePage.Home) openList() else refresh()
    }

    fun updateListFromForm() {
        val form = form() ?: return
        if (form.message != PurchaseMessage.RESULT_UNAVAILABLE) return
        mutableState.update { it.copy(page = PurchasePage.List, suspendedForm = form) }
        refresh()
    }

    fun openDetail(
        id: Long,
        cached: Purchase? = null,
        generation: UUID? = null,
    ) {
        val current = mutableState.value
        if (!hasAccess() || current.homeNotConfigured ||
            (current.generationUnavailable && generation == null) ||
            (generation != null && !repository.isCurrentGeneration(generation))
        ) {
            return
        }
        mutableState.update { it.copy(page = PurchasePage.Detail(id, cached = cached, cachedGeneration = generation), notice = null) }
        if (current.generationUnavailable) refresh() else refreshDetails()
    }

    fun closeDetail() {
        val detail = detail() ?: return
        if (detail.deletion is Deletion.Submitting) return
        detailsJob?.cancel()
        mutableState.update { it.copy(page = PurchasePage.List) }
    }

    fun updateListAfterDelete() {
        if (detail()?.message != PurchaseMessage.RESULT_UNAVAILABLE) return
        closeDetail()
        refresh()
    }

    fun refreshDetails() = loadDetails()

    private fun loadDetails(
        afterRefresh: PurchaseMessage? = null,
        keepVisible: Boolean = false,
    ) {
        if (!hasAccess() || mutableState.value.unavailable) return
        val detail = detail() ?: return
        if (detail.loading || detail.deletion != null || detail.message == PurchaseMessage.RESULT_UNAVAILABLE) return
        updateDetail { it.copy(loading = true, details = it.details.takeIf { keepVisible }, message = null) }
        detailsJob =
            viewModelScope.launch {
                repository.details(detail.id) { (result, cacheWriteFailed) ->
                    ensureActiveSession()
                    val current = detail()
                    if (current?.id != detail.id || !current.loading) return@details
                    recordCacheWriteFailure(cacheWriteFailed)
                    when (result) {
                        is PurchaseResult.Success -> {
                            updateDisplayed(detail.id, result.value.purchase)
                            val retainedMessage =
                                detail.message.takeIf {
                                    keepVisible && detail.details == result.value &&
                                        it != PurchaseMessage.DETAILS_FAILED
                                }
                            updateDetail {
                                it.copy(
                                    cached = result.value.purchase,
                                    cachedGeneration = result.value.generation,
                                    details = result.value,
                                    loading = false,
                                    message =
                                        afterRefresh ?: retainedMessage,
                                )
                            }
                        }

                        PurchaseResult.Rejected(ErrorCode.PURCHASE_NOT_FOUND) -> {
                            updateDisplayed(detail.id, null)
                            updateDetail {
                                it.copy(
                                    cached = null,
                                    details = null,
                                    loading = false,
                                    message = PurchaseMessage.PURCHASE_REMOVED,
                                )
                            }
                        }

                        else -> {
                            updateDetail { it.copy(loading = false, message = PurchaseMessage.DETAILS_FAILED) }
                        }
                    }
                }
            }
    }

    fun openEdit() {
        if (!hasAccess() || mutableState.value.suspendedForm != null) return
        val page = detail() ?: return
        val details = page.details ?: return
        if (page.deletion != null) return
        mutableState.update { it.copy(page = PurchasePage.Form(draft = details.purchase.toDraft(), baseline = details)) }
        refreshOptions()
    }

    fun openTransition() {
        if (!hasAccess() || mutableState.value.suspendedForm != null) return
        val page = detail() ?: return
        val details = page.details ?: return
        if (page.deletion != null || details.generation == null) return
        val transition = if (details.purchase.planned) PurchaseTransition.CONFIRM else PurchaseTransition.UNCONFIRM
        mutableState.update {
            it.copy(
                page =
                    PurchasePage.Form(
                        draft = details.purchase.toDraft().copy(planned = false),
                        baseline = details,
                        transition = transition,
                    ),
            )
        }
        refreshOptions()
    }

    fun selectPlanned(planned: Boolean) {
        updateForm {
            if (!it.editable || it.baseline != null) return@updateForm it
            it.copy(
                draft = it.draft.copy(planned = planned, date = it.draft.date ?: it.options?.today),
                message = null,
            )
        }
    }

    fun askDelete() {
        if (!hasAccess()) return
        updateDetail {
            if (it.details?.canDelete == true && it.deletion == null) {
                it.copy(deletion = Deletion.Confirm, message = null)
            } else {
                it
            }
        }
    }

    fun cancelDelete() {
        updateDetail { if (it.deletion == Deletion.Confirm) it.copy(deletion = null) else it }
    }

    fun confirmDelete() {
        if (!hasAccess()) return
        val page = detail() ?: return
        val details = page.details ?: return
        if (page.deletion != Deletion.Confirm || !details.canDelete) return
        val home = repository.homeAccess.value
        updateDetail { it.copy(deletion = Deletion.Submitting()) }
        saveJob =
            viewModelScope.launch {
                val result = repository.issueSubmission(home)
                ensureActiveSession()
                if (repository.homeAccess.value !== home) return@launch
                when (result) {
                    is PurchaseResult.Success -> submitDelete(details, result.value, checking = false, home)
                    else -> updateDetail { it.copy(deletion = null, message = result.connectionMessage()) }
                }
            }
    }

    fun checkDeleteResult() {
        if (!hasAccess()) return
        val page = detail() ?: return
        val pending = page.deletion as? Deletion.Unknown ?: return
        val details = page.details ?: return
        val home = repository.homeAccess.value
        updateDetail { it.copy(deletion = Deletion.Submitting(admitted = true)) }
        saveJob = viewModelScope.launch { submitDelete(details, pending.submissionId, checking = true, home) }
    }

    private suspend fun submitDelete(
        details: PurchaseDetails,
        submissionId: UUID,
        checking: Boolean,
        home: PurchaseHomeAccess,
    ) = repository.delete(
        details.purchase.id,
        details.version,
        submissionId,
        details.generation,
        home,
        onAdmitted = { updateDetail { it.copy(deletion = Deletion.Submitting(admitted = true)) } },
    ) { (result, cacheWriteFailed) ->
        ensureActiveSession()
        recordCacheWriteFailure(cacheWriteFailed)
        when (result) {
            is PurchaseResult.Success -> {
                onSaved(result.value)
            }

            PurchaseResult.Unknown -> {
                deleteUnknown(submissionId)
            }

            PurchaseResult.Unavailable -> {
                if (checking) {
                    deleteUnknown(submissionId)
                } else {
                    updateDetail { it.copy(deletion = null, message = PurchaseMessage.DETAILS_FAILED) }
                }
            }

            is PurchaseResult.Rejected -> {
                val message =
                    when (result.code) {
                        ErrorCode.PURCHASE_VERSION_CONFLICT -> PurchaseMessage.DELETE_CHANGED
                        ErrorCode.PURCHASE_DELETE_FORBIDDEN -> PurchaseMessage.DELETE_FORBIDDEN
                        ErrorCode.PURCHASE_NOT_FOUND -> PurchaseMessage.PURCHASE_REMOVED
                        ErrorCode.PURCHASE_RESULT_UNAVAILABLE -> PurchaseMessage.RESULT_UNAVAILABLE
                        ErrorCode.PURCHASE_HOME_NOT_CONFIGURED -> PurchaseMessage.HOME_NOT_CONFIGURED
                        else -> PurchaseMessage.DETAILS_FAILED
                    }
                updateDetail { it.copy(details = null, deletion = null, message = message) }
                when (message) {
                    PurchaseMessage.DELETE_CHANGED -> loadDetails(message)
                    PurchaseMessage.PURCHASE_REMOVED -> updateDisplayed(details.purchase.id, null)
                    else -> Unit
                }
            }
        }
    }

    private fun deleteUnknown(submissionId: UUID) {
        updateDetail { it.copy(deletion = Deletion.Unknown(submissionId), message = PurchaseMessage.UNKNOWN_RESULT) }
    }

    fun openForm() = openFormForTask(null)

    fun openFormForTask(linkedTask: PurchaseTask?) {
        val state = mutableState.value
        val page = state.page
        if (state.homeNotConfigured || (state.generationUnavailable && linkedTask == null) ||
            (linkedTask != null && !repository.isCurrentGeneration(linkedTask.generation)) ||
            page is PurchasePage.Form || state.suspendedForm != null
        ) {
            return
        }
        mutableState.update {
            it.copy(
                page = PurchasePage.Form(returnsHome = page == PurchasePage.Home, linkedTask = linkedTask, draft = Draft(planned = true)),
            )
        }
        if (state.generationUnavailable) refresh() else refreshOptions()
    }

    fun closeForm() {
        val form = form() ?: return
        if (form.submitting) return
        optionsJob?.cancel()
        detailsJob?.cancel()
        val baseline = form.baseline
        if (baseline != null && form.message != PurchaseMessage.EDIT_REMOVED && !mutableState.value.unavailable) {
            openDetail(baseline.purchase.id, baseline.purchase)
            return
        }
        val previous = if (form.returnsHome) PurchasePage.Home else PurchasePage.List
        mutableState.update { it.copy(page = previous) }
    }

    fun edit(transform: (Draft) -> Draft) {
        updateForm {
            if (it.editable) it.copy(draft = transform(it.draft)) else it
        }
    }

    fun viewCurrentPurchase() {
        if (!hasAccess()) return
        val form = form() ?: return
        val conflict = form.conflict ?: return
        val baseline = form.baseline ?: return
        if (conflict.loading) return
        val id = baseline.purchase.id
        updateForm { it.copy(conflict = EditConflict(loading = true)) }
        detailsJob =
            viewModelScope.launch {
                repository.details(id) { (result, cacheWriteFailed) ->
                    ensureActiveSession()
                    recordCacheWriteFailure(cacheWriteFailed)
                    when (result) {
                        is PurchaseResult.Success -> {
                            updateDisplayed(id, result.value.purchase)
                            updateForm { it.copy(conflict = EditConflict(latest = result.value)) }
                        }

                        PurchaseResult.Rejected(ErrorCode.PURCHASE_NOT_FOUND) -> {
                            editRemoved(id)
                        }

                        else -> {
                            updateForm { it.copy(conflict = EditConflict(failed = true)) }
                        }
                    }
                }
            }
    }

    fun keepCurrentPurchase() {
        if (!hasAccess()) return
        val latest = form()?.conflict?.latest ?: return
        mutableState.update {
            it.copy(page = PurchasePage.Detail(latest.purchase.id, details = latest).afterListRefresh(it))
        }
    }

    fun editCurrentPurchase() {
        if (!hasAccess()) return
        val current = form() ?: return
        val latest = current.conflict?.latest ?: return
        val rejectedDraft = DraftReference(current.draft, current.options)
        val firstDraft = current.earlierDraft ?: rejectedDraft
        val transition = current.transition?.takeIf { latest.purchase.planned == (it == PurchaseTransition.CONFIRM) }
        val draft = latest.purchase.toDraft()
        updateForm {
            it.copy(
                baseline = latest,
                conflict = null,
                draft = if (transition == null) draft else draft.copy(planned = false),
                transition = transition,
                earlierDraft = firstDraft,
                lastRejectedDraft = rejectedDraft.takeUnless { it == firstDraft },
                message = null,
                options = null,
                recipientNeedsChoice = false,
            )
        }
        refreshOptions()
    }

    fun createFromRemoved() {
        if (!hasAccess()) return
        val form = form() ?: return
        if (form.message != PurchaseMessage.EDIT_REMOVED && form.message != PurchaseMessage.GENERATION_CHANGED) return
        mutableState.update {
            it.copy(
                page =
                    PurchasePage.Form(
                        draft = form.draft,
                        recipientNeedsChoice = form.recipientNeedsChoice,
                        earlierDraft = form.earlierDraft,
                        lastRejectedDraft = form.lastRejectedDraft,
                    ),
            )
        }
        refreshOptions()
    }

    fun refreshOptions() = loadOptions(openDatePicker = false)

    fun updateCategoryCatalog(catalog: CategoryCatalog?) {
        synchronizeSession()
        if (!hasAccess() || mutableState.value.unavailable) return
        categoryCatalog = catalog
        if (catalog != null) updateForm { it.withCatalog(catalog) }
    }

    fun selectCategory(
        id: Long,
        catalog: CategoryCatalog,
    ) {
        if (!hasAccess() || catalog.entries.none { it.id == id }) return
        updateForm {
            if (!it.editable) return@updateForm it
            it.copy(
                draft = it.draft.copy(categoryId = id, categoryGeneration = catalog.cursor.generation),
                message = it.message?.takeUnless { message -> message == PurchaseMessage.CATEGORY_UNAVAILABLE },
            )
        }
    }

    private fun PurchasePage.Form.withCatalog(catalog: CategoryCatalog): PurchasePage.Form {
        val generation = draft.categoryGeneration ?: baseline?.generation
        val id = draft.categoryId
        val unavailable =
            id != null && (
                (generation != null && generation != catalog.cursor.generation) ||
                    catalog.entries.none { it.id == id }
            )
        return if (editable && unavailable) {
            copy(draft = draft.copy(categoryId = null, categoryGeneration = null), message = PurchaseMessage.CATEGORY_UNAVAILABLE)
        } else {
            this
        }
    }

    fun openDatePicker() = loadOptions(openDatePicker = true)

    fun finishDateSelection(date: LocalDate? = null) {
        updateForm {
            if (!it.datePickerOpen) {
                it
            } else {
                it.copy(
                    datePickerOpen = false,
                    draft =
                        when {
                            date == null -> it.draft
                            it.draft.planned -> it.draft.copy(dueOn = date)
                            else -> it.draft.copy(date = date)
                        },
                )
            }
        }
    }

    fun selectRecipient(id: Long?) {
        updateForm { form ->
            if (!form.editable || form.loadingOptions) {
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
        if (!hasAccess() || mutableState.value.unavailable) return
        val current = form() ?: return
        if (current.loadingOptions || !current.editable || current.datePickerOpen) return
        updateForm { it.copy(loadingOptions = true) }
        optionsJob =
            viewModelScope.launch {
                repository.form { result ->
                    ensureActiveSession()
                    when (result) {
                        is PurchaseResult.Success -> {
                            updateForm { form ->
                                val options = result.value
                                val draft = form.draft
                                val recipientMissing =
                                    draft.recipientId?.let { id -> options.recipients.none { it.id == id } } == true
                                val datesAvailable = draft.planned || options.accountingStartsOn <= options.today
                                val message =
                                    form.message?.takeUnless {
                                        it == PurchaseMessage.OPTIONS_FAILED || it == PurchaseMessage.HOME_NOT_CONFIGURED
                                    }
                                form
                                    .copy(
                                        options = options,
                                        loadingOptions = false,
                                        datePickerOpen = openDatePicker && datesAvailable,
                                        recipientNeedsChoice = form.recipientNeedsChoice || recipientMissing,
                                        draft =
                                            draft.copy(
                                                date = draft.date ?: options.today.takeUnless { draft.planned },
                                                categoryId =
                                                    draft.categoryId?.takeIf { id ->
                                                        categoryCatalog != null || draft.categoryGeneration != null ||
                                                            options.categories.any { it.id == id }
                                                    },
                                                recipientId = if (recipientMissing) null else draft.recipientId,
                                            ),
                                        message =
                                            when {
                                                openDatePicker && !datesAvailable -> PurchaseMessage.DATE_INVALID
                                                recipientMissing && message == null -> PurchaseMessage.RECIPIENT_UNAVAILABLE
                                                else -> message
                                            },
                                    ).let { updated -> categoryCatalog?.let { updated.withCatalog(it) } ?: updated }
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
    }

    fun save() {
        if (!hasAccess() || mutableState.value.unavailable) return
        val current = form() ?: return
        val reconciled = categoryCatalog?.let { current.withCatalog(it) } ?: current
        if (reconciled !== current) {
            updateForm { reconciled }
            return
        }
        val options = current.options ?: return
        if (!current.editable || current.loadingOptions || current.datePickerOpen ||
            (current.recipientNeedsChoice && current.transition == null)
        ) {
            return
        }
        val draft = current.draft
        val amount = parseKopecks(draft.amount)
        val date = draft.date
        val category =
            if (current.transition == null) {
                draft.categoryId
            } else {
                current.baseline
                    ?.purchase
                    ?.category
                    ?.id
            }
        val unconfirming = current.transition == PurchaseTransition.UNCONFIRM
        when {
            draft.name.isBlank() -> {
                show(PurchaseMessage.NAME_REQUIRED)
            }

            !unconfirming && amount == null && (!draft.planned || draft.amount.isNotBlank()) -> {
                show(PurchaseMessage.AMOUNT_INVALID)
            }

            !unconfirming && !draft.planned && (date == null || date !in options.accountingStartsOn..options.today) -> {
                show(PurchaseMessage.DATE_INVALID)
            }

            category == null -> {
                show(PurchaseMessage.CATEGORY_REQUIRED)
            }

            else -> {
                val purchase =
                    NewPurchase(
                        draft.name.trim(),
                        amount,
                        date.takeUnless { draft.planned },
                        category,
                        draft.recipientId,
                        draft.comment.trim(),
                        categoryGeneration = draft.categoryGeneration,
                        dueOn = draft.dueOn.takeIf { draft.planned },
                        linkedTask = current.linkedTask,
                    )
                val home = repository.homeAccess.value
                updateForm { it.copy(submitting = true, message = null) }
                saveJob =
                    viewModelScope.launch {
                        val result = repository.issueSubmission(home)
                        ensureActiveSession()
                        if (repository.homeAccess.value !== home) return@launch
                        when (result) {
                            is PurchaseResult.Success -> submit(PendingPurchase(result.value, purchase), checking = false, home)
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
        val home = repository.homeAccess.value
        updateForm { it.copy(submitting = true) }
        saveJob = viewModelScope.launch { submit(pending, checking = true, home) }
    }

    fun startNewAfterUnknown() {
        updateForm {
            if (it.baseline == null && it.message == PurchaseMessage.RESULT_UNAVAILABLE) it.copy(message = null) else it
        }
        refreshOptions()
    }

    private suspend fun submit(
        pending: PendingPurchase,
        checking: Boolean,
        home: PurchaseHomeAccess,
    ) {
        val current = form() ?: return
        val baseline = current.baseline
        val transition = current.transition
        val onAdmitted: () -> Unit = { updateForm { it.copy(pending = pending) } }
        val onResult: (PurchaseOperationResult<ConfirmedPurchase>) -> Unit = { (result, cacheWriteFailed) ->
            ensureActiveSession()
            recordCacheWriteFailure(cacheWriteFailed)
            handleSubmitResult(result, baseline, pending, checking)
        }
        if (baseline != null && transition != null) {
            val generation = checkNotNull(baseline.generation)
            val confirmation =
                if (transition == PurchaseTransition.CONFIRM) {
                    ConfirmPurchase(checkNotNull(pending.purchase.amountKopecks), checkNotNull(pending.purchase.purchasedOn))
                } else {
                    null
                }
            repository.transition(baseline.purchase.id, baseline.version, pending.id, generation, confirmation, home, onAdmitted, onResult)
        } else if (baseline == null) {
            repository.create(pending.id, pending.purchase, home, onAdmitted, onResult)
        } else {
            repository.edit(
                baseline.purchase.id,
                baseline.version,
                pending.id,
                pending.purchase,
                baseline.generation,
                home,
                onAdmitted,
                onResult,
            )
        }
    }

    private fun handleSubmitResult(
        result: PurchaseResult<ConfirmedPurchase>,
        baseline: PurchaseDetails?,
        pending: PendingPurchase,
        checking: Boolean,
    ) {
        when (result) {
            is PurchaseResult.Success -> {
                val notice =
                    when {
                        result.value.purchase == null -> PurchaseMessage.EDIT_SAVED_THEN_REMOVED
                        result.value.alreadyPurchased -> PurchaseMessage.ALREADY_PURCHASED
                        else -> null
                    }
                onSaved(result.value, notice)
            }

            PurchaseResult.Unknown -> {
                unknown(pending)
            }

            PurchaseResult.Unavailable -> {
                if (checking) unknown(pending) else show(PurchaseMessage.CONNECTION_FAILED)
            }

            is PurchaseResult.Rejected -> {
                if (baseline != null && result.code == ErrorCode.PURCHASE_NOT_FOUND) {
                    editRemoved(baseline.purchase.id)
                    return
                }
                if (baseline != null && result.code == ErrorCode.PURCHASE_VERSION_CONFLICT) {
                    updateForm {
                        it.copy(
                            submitting = false,
                            pending = null,
                            message = PurchaseMessage.EDIT_CONFLICT,
                            conflict = EditConflict(),
                        )
                    }
                    return
                }
                val (message, reload) =
                    when {
                        result.routeMissing -> {
                            PurchaseMessage.LINK_UNAVAILABLE to false
                        }

                        result.code == ErrorCode.TASK_NOT_FOUND -> {
                            PurchaseMessage.LINK_TASK_REMOVED to false
                        }

                        else -> {
                            when (result.code) {
                                ErrorCode.PURCHASE_RESULT_UNAVAILABLE -> PurchaseMessage.RESULT_UNAVAILABLE to false
                                ErrorCode.PURCHASE_CATEGORY_UNAVAILABLE -> PurchaseMessage.CATEGORY_UNAVAILABLE to true
                                ErrorCode.PURCHASE_RECIPIENT_UNAVAILABLE -> PurchaseMessage.RECIPIENT_UNAVAILABLE to true
                                ErrorCode.PURCHASE_DATE_OUT_OF_RANGE -> PurchaseMessage.DATE_INVALID to true
                                ErrorCode.PURCHASE_HOME_NOT_CONFIGURED -> PurchaseMessage.HOME_NOT_CONFIGURED to false
                                else -> PurchaseMessage.SAVE_REJECTED to false
                            }
                        }
                    }
                updateForm {
                    val draft =
                        when (result.code) {
                            ErrorCode.PURCHASE_CATEGORY_UNAVAILABLE -> it.draft.copy(categoryId = null, categoryGeneration = null)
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
                if (result.code == ErrorCode.PURCHASE_CATEGORY_UNAVAILABLE && refreshCategories != null) {
                    refreshCategories.invoke()
                } else if (reload) {
                    refreshOptions()
                }
            }
        }
    }

    private fun onSaved(
        confirmed: ConfirmedPurchase,
        notice: PurchaseMessage? = null,
    ) {
        val month = confirmed.purchase?.purchasedOn?.let(YearMonth::from)
        val transition = form()?.transition
        val details = confirmed.details.takeIf { transition != null }
        val current = mutableState.value.currentMonth
        val needsRefresh = month != null && current != null && month > current
        mutableState.update {
            val purchase = confirmed.purchase?.takeUnless { purchase -> purchase.outsideLoadedMonths(it) }
            it.copy(
                page =
                    if (details !=
                        null
                    ) {
                        PurchasePage.Detail(
                            details.purchase.id,
                            cached = details.purchase,
                            details = details,
                            message = notice,
                            cachedGeneration = details.generation,
                        )
                    } else {
                        PurchasePage.List
                    },
                showingPlans = confirmed.purchase?.planned ?: it.showingPlans,
                selectedMonth = if (needsRefresh) null else it.selectedMonth,
                purchases = it.purchases.withPurchase(confirmed.purchaseId, purchase),
                notice = notice,
            )
        }
        if (needsRefresh) refresh()
    }

    private fun recordCacheWriteFailure(failed: Boolean) {
        if (failed) mutableState.update { it.copy(cacheWriteFailed = true) }
    }

    private fun editRemoved(purchaseId: Long) {
        updateDisplayed(purchaseId, null)
        updateForm { it.copy(submitting = false, pending = null, conflict = null, message = PurchaseMessage.EDIT_REMOVED) }
    }

    private fun updateDisplayed(
        purchaseId: Long,
        purchase: Purchase?,
    ) {
        mutableState.update { state ->
            state.copy(purchases = state.purchases.withPurchase(purchaseId, purchase?.takeUnless { it.outsideLoadedMonths(state) }))
        }
    }

    private fun unknown(pending: PendingPurchase) {
        updateForm { it.copy(pending = pending, submitting = false, message = PurchaseMessage.UNKNOWN_RESULT) }
    }

    private fun show(message: PurchaseMessage) {
        updateForm { it.copy(submitting = false, pending = null, message = message) }
    }

    private fun synchronizeSession() {
        val latest = sessionAccess.value
        if (latest === activeAccess) return
        activeAccess = latest
        categoryCatalog = null
        listJob?.cancel()
        optionsJob?.cancel()
        detailsJob?.cancel()
        saveJob?.cancel()
        mutableState.value = PurchaseState()
    }

    private fun hasAccess(): Boolean = sessionAccess.value === activeAccess && activeAccess.rejection == null

    private fun ensureActiveSession() {
        if (!hasAccess()) throw CancellationException("Purchase session ended")
    }

    private fun form(): PurchasePage.Form? = mutableState.value.page as? PurchasePage.Form

    private fun detail(): PurchasePage.Detail? = mutableState.value.page as? PurchasePage.Detail

    private fun updateForm(transform: (PurchasePage.Form) -> PurchasePage.Form) {
        mutableState.update { state ->
            val page = state.page as? PurchasePage.Form
            if (page == null) state else state.copy(page = transform(page))
        }
    }

    private fun updateDetail(transform: (PurchasePage.Detail) -> PurchasePage.Detail) {
        mutableState.update { state ->
            val page = state.page as? PurchasePage.Detail
            if (page == null) state else state.copy(page = transform(page))
        }
    }

    companion object {
        fun factory(
            repository: PurchaseRepository,
            sessionAccess: StateFlow<SessionAccess>,
            refreshCategories: () -> Unit,
        ): ViewModelProvider.Factory = viewModelFactory { initializer { PurchaseViewModel(repository, sessionAccess, refreshCategories) } }
    }
}

private fun PurchaseState.withSnapshot(snapshot: PurchaseSnapshot): PurchaseState =
    copy(
        purchases = snapshot.purchases,
        refreshedAt = snapshot.refreshedAt,
        currentMonth = snapshot.position.currentMonth,
        periodStamps = snapshot.position.periods.associate { it.month to it.refreshedAt },
        syncGeneration = snapshot.position.generation,
        syncRevision = snapshot.position.revision,
        plansRefreshedAt = snapshot.position.plansRefreshedAt,
    )

private fun PurchasePage.Form.requiringCurrentPurchase(): PurchasePage.Form =
    when {
        uncertain -> {
            copy(message = PurchaseMessage.RESULT_UNAVAILABLE)
        }

        message == PurchaseMessage.GENERATION_CHANGED -> {
            this
        }

        else -> {
            copy(
                message = PurchaseMessage.EDIT_REFRESH_REQUIRED.takeIf { baseline != null },
                conflict = baseline?.let { EditConflict() },
            )
        }
    }

private fun PurchasePage.Form.withoutHomeData(generationChanged: Boolean): PurchasePage.Form =
    copy(
        baseline = baseline.takeUnless { generationChanged },
        linkedTask = linkedTask.takeUnless { generationChanged },
        transition = transition.takeUnless { generationChanged },
        draft = if (generationChanged) draft.copy(categoryId = null, categoryGeneration = null, recipientId = null) else draft,
        recipientNeedsChoice = recipientNeedsChoice || (generationChanged && draft.recipientId != null),
        options = null,
        loadingOptions = false,
        datePickerOpen = false,
        submitting = false,
        pending = null,
        conflict = null,
        earlierDraft = earlierDraft?.copy(options = null),
        lastRejectedDraft = lastRejectedDraft?.copy(options = null),
        message =
            when {
                uncertain -> {
                    PurchaseMessage.RESULT_UNAVAILABLE
                }

                generationChanged && (linkedTask != null || baseline != null || message == PurchaseMessage.GENERATION_CHANGED) -> {
                    PurchaseMessage.GENERATION_CHANGED
                }

                generationChanged -> {
                    null
                }

                else -> {
                    PurchaseMessage.HOME_NOT_CONFIGURED
                }
            },
    )

private fun PurchasePage.Detail.withoutHomeData(): PurchasePage.Detail {
    val uncertain =
        deletion is Deletion.Unknown || (deletion as? Deletion.Submitting)?.admitted == true ||
            message == PurchaseMessage.RESULT_UNAVAILABLE
    return PurchasePage.Detail(id, message = PurchaseMessage.RESULT_UNAVAILABLE.takeIf { uncertain })
}

private fun Purchase.outsideLoadedMonths(state: PurchaseState): Boolean {
    val month = purchasedOn?.let(YearMonth::from) ?: return false
    val currentMonth = state.currentMonth ?: return false
    return month <= currentMonth && month !in state.periodStamps
}

private fun PurchasePage.afterListRefresh(state: PurchaseState): PurchasePage {
    if (this !is PurchasePage.Detail || deletion is Deletion.Submitting || deletion is Deletion.Unknown) return this
    val previous = details?.purchase ?: cached ?: return this
    val current = state.purchases.find { it.id == id }
    if (current == previous || (current == null && previous.outsideLoadedMonths(state))) return this
    return copy(
        cached = current,
        cachedGeneration = state.syncGeneration.takeIf { current != null },
        details = null,
        deletion = null,
        message =
            when {
                current == null -> PurchaseMessage.DETAILS_REFRESH_REQUIRED
                deletion == Deletion.Confirm -> PurchaseMessage.DELETE_CHANGED
                else -> null
            },
    )
}

private fun Purchase.toDraft(): Draft =
    Draft(
        name = name,
        amount = amountKopecks?.let { BigDecimal.valueOf(it, 2).toPlainString() }.orEmpty(),
        date = purchasedOn,
        planned = planned,
        dueOn = dueOn,
        categoryId = category.id,
        recipientId = recipient?.id,
        comment = comment.orEmpty(),
    )

private fun List<Purchase>.withPurchase(
    purchaseId: Long,
    purchase: Purchase?,
): List<Purchase> = orderedPurchases(listOfNotNull(purchase) + filterNot { it.id == purchaseId })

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
