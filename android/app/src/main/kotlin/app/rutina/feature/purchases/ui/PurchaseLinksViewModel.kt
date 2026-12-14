package app.rutina.feature.purchases.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.rutina.core.network.ErrorCode
import app.rutina.feature.purchases.data.PurchaseDetails
import app.rutina.feature.purchases.data.PurchaseLinkChange
import app.rutina.feature.purchases.data.PurchaseOption
import app.rutina.feature.purchases.data.PurchaseRepository
import app.rutina.feature.purchases.data.PurchaseResult
import app.rutina.feature.purchases.data.PurchaseTask
import app.rutina.feature.purchases.data.PurchaseVersion
import app.rutina.feature.purchases.data.TaskPurchases
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.UUID

internal enum class LinkNotice {
    UNAVAILABLE,
    UNSUPPORTED,
    REMOVED,
    CONFLICT,
    UNCONFIRMED,
    RESULT_UNAVAILABLE,
}

internal data class PendingLinks(
    val id: UUID,
    val change: PurchaseLinkChange,
)

internal data class LinkComparison(
    val entered: List<PurchaseDetails>,
    val latest: Map<Long, PurchaseDetails?>,
)

internal data class DetachPurchaseState(
    val entered: PurchaseDetails,
    val saving: Boolean = false,
    val pending: PendingLinks? = null,
    val notice: LinkNotice? = null,
    val comparison: LinkComparison? = null,
    val applied: Boolean = false,
    val comparisonFailed: Boolean = false,
)

internal data class PurchaseLinksState(
    val taskId: Long? = null,
    val loaded: TaskPurchases? = null,
    val choosing: Boolean = false,
    val choices: List<PurchaseDetails> = emptyList(),
    val nextAfter: Long? = null,
    val selected: Map<Long, PurchaseDetails> = emptyMap(),
    val comparison: LinkComparison? = null,
    val online: Boolean = false,
    val loading: Boolean = false,
    val choosingLoading: Boolean = false,
    val saving: Boolean = false,
    val pending: PendingLinks? = null,
    val notice: LinkNotice? = null,
    val comparisonFailed: Boolean = false,
    val detachments: Map<Long, DetachPurchaseState> = emptyMap(),
)

internal class PurchaseLinksViewModel(
    private val repository: PurchaseRepository,
) : ViewModel() {
    private val mutableState = MutableStateFlow(PurchaseLinksState())
    val state = mutableState.asStateFlow()
    private var loadJob: Job? = null
    private var chooseJob: Job? = null
    private var writeJob: Job? = null
    private var detachJob: Job? = null

    init {
        viewModelScope.launch {
            repository.replacementGeneration.collect { generation ->
                val current = state.value
                if (generation != null) {
                    val active = current.detachments.filterValues { it.entered.generation == generation }
                    if ((current.detachments - active.keys).values.any(DetachPurchaseState::saving)) detachJob?.cancel()
                    mutableState.value = current.copy(detachments = active)
                }
                if (generation != null && current.loaded
                        ?.target
                        ?.generation
                        ?.let { it != generation } == true
                ) {
                    chooseJob?.cancel()
                    writeJob?.cancel()
                    // The active card load can be the operation that discovered the new generation.
                    mutableState.value =
                        PurchaseLinksState(
                            taskId = current.taskId,
                            loading = current.loading,
                            detachments = state.value.detachments,
                        )
                    if (!current.loading) refresh()
                }
            }
        }
    }

    fun clear() {
        loadJob?.cancel()
        chooseJob?.cancel()
        writeJob?.cancel()
        detachJob?.cancel()
        mutableState.value = PurchaseLinksState()
    }

    fun open(taskId: Long) {
        if (state.value.taskId != taskId) {
            loadJob?.cancel()
            chooseJob?.cancel()
            writeJob?.cancel()
            mutableState.value = PurchaseLinksState(taskId = taskId, detachments = state.value.detachments)
        }
        refresh()
    }

    fun refresh() {
        val current = state.value
        val taskId = current.taskId ?: return
        if (current.loading || current.saving || current.pending != null) return
        mutableState.value = current.copy(loading = true)
        loadJob =
            viewModelScope.launch {
                repository.taskPurchases(taskId, onCached = { cached ->
                    val latest = state.value
                    if (latest.taskId == taskId) mutableState.value = latest.copy(loaded = cached)
                }) { response ->
                    val latest = state.value
                    if (latest.taskId != taskId) return@taskPurchases
                    val result = response.result
                    val failure = result.linkNotice().takeUnless { result is PurchaseResult.Success }
                    mutableState.value =
                        latest.copy(
                            loaded =
                                (result as? PurchaseResult.Success)?.value ?: latest.loaded.takeUnless { failure == LinkNotice.REMOVED },
                            online = result is PurchaseResult.Success,
                            loading = false,
                            notice = if (latest.choosing) latest.notice else failure,
                        )
                }
            }
    }

    fun choose() {
        if (state.value.saving || state.value.pending != null) return
        mutableState.value = state.value.copy(choosing = true, selected = emptyMap(), notice = null)
        loadChoices(0)
    }

    fun closeChoice() {
        if (state.value.saving) return
        chooseJob?.cancel()
        mutableState.value =
            state.value.copy(
                choosing = false,
                choosingLoading = false,
                selected = emptyMap(),
                choices = emptyList(),
                nextAfter = null,
                pending = null,
                notice = null,
                comparison = null,
                comparisonFailed = false,
            )
        refresh()
    }

    fun retryChoices() = loadChoices(0)

    fun moreChoices() {
        state.value.nextAfter?.let(::loadChoices)
    }

    private fun loadChoices(after: Long) {
        val current = state.value
        val target = current.loaded?.target ?: return
        if (!current.choosing || current.saving || current.pending != null || current.choosingLoading) return
        mutableState.value = current.copy(choosingLoading = true, notice = null)
        chooseJob =
            viewModelScope.launch {
                repository.taskPurchaseChoices(target.task.id, after, target.generation) { response ->
                    val latest = state.value
                    if (!latest.choosing || latest.loaded?.target?.generation != target.generation ||
                        latest.taskId != target.task.id
                    ) {
                        return@taskPurchaseChoices
                    }
                    val result = response.result
                    mutableState.value =
                        if (result is PurchaseResult.Success) {
                            val choices = if (after == 0L) result.value.choices else latest.choices + result.value.choices
                            latest.copy(
                                choices = choices.distinctBy { it.purchase.id },
                                nextAfter = result.value.nextAfter,
                                choosingLoading = false,
                            )
                        } else {
                            val notice = result.linkNotice()
                            latest.copy(
                                choosingLoading = false,
                                notice = if (notice == LinkNotice.CONFLICT && latest.selected.isEmpty()) LinkNotice.UNAVAILABLE else notice,
                            )
                        }
                }
            }
    }

    fun toggle(details: PurchaseDetails) {
        val current = state.value
        if (current.saving || current.pending != null || current.notice == LinkNotice.CONFLICT) return
        val id = details.purchase.id
        val changed = if (id in current.selected) current.selected - id else current.selected + (id to details)
        mutableState.value = current.copy(selected = changed)
    }

    fun attach() {
        val current = state.value
        val loaded = current.loaded ?: return
        if (!current.online || current.selected.isEmpty() || current.notice != null) return
        val selected = current.selected.values.map { PurchaseVersion(it.purchase.id, it.version) }
        submit(PurchaseLinkChange(loaded.target, selected, attach = true))
    }

    fun compareSelection() {
        val current = state.value
        val target = current.loaded?.target ?: return
        val entered = current.selected.values.toList()
        if (current.choosingLoading || current.notice != LinkNotice.CONFLICT || entered.isEmpty()) return
        mutableState.value = current.copy(choosingLoading = true, comparisonFailed = false)
        chooseJob =
            viewModelScope.launch {
                repository.compareTaskLinkPurchases(entered.map { it.purchase.id }, target.generation) { response ->
                    val latest = state.value
                    if (!latest.choosing || latest.loaded?.target?.generation != target.generation ||
                        latest.taskId != target.task.id
                    ) {
                        return@compareTaskLinkPurchases
                    }
                    val comparison = (response.result as? PurchaseResult.Success)?.value?.let { LinkComparison(entered, it) }
                    mutableState.value =
                        latest.copy(choosingLoading = false, comparison = comparison, comparisonFailed = comparison == null)
                }
            }
    }

    fun editCurrentSelection() {
        val current = state.value
        val comparison = current.comparison ?: return
        val selectable =
            comparison.latest.values
                .filterNotNull()
                .filter { it.purchase.taskId == null }
        mutableState.value =
            current.copy(
                selected = selectable.associateBy { it.purchase.id },
                choices = current.choices.filterNot { it.purchase.id in comparison.latest } + selectable,
                notice = null,
            )
    }

    fun keepCurrentSelection() = closeChoice()

    fun checkResult() {
        val pending = state.value.pending ?: return
        submit(pending.change, pending)
    }

    private fun submit(
        change: PurchaseLinkChange,
        retry: PendingLinks? = null,
    ) {
        val current = state.value
        if (current.saving || (current.pending != null && retry == null)) return
        mutableState.value = current.copy(saving = true, notice = null)
        val home = repository.homeAccess.value
        writeJob =
            viewModelScope.launch {
                val pending =
                    retry ?: when (val issued = repository.issueSubmission(home)) {
                        is PurchaseResult.Success -> {
                            PendingLinks(issued.value, change)
                        }

                        else -> {
                            mutableState.value = state.value.copy(saving = false, notice = issued.linkNotice())
                            return@launch
                        }
                    }
                repository.changeTaskLinks(pending.id, change, home) { response ->
                    val latest = state.value
                    when (val result = response.result) {
                        is PurchaseResult.Success -> {
                            mutableState.value = latest.copy(saving = false, pending = null)
                            closeChoice()
                        }

                        PurchaseResult.Unknown -> {
                            mutableState.value =
                                latest.copy(
                                    saving = false,
                                    pending = pending,
                                    notice = LinkNotice.UNCONFIRMED,
                                )
                        }

                        PurchaseResult.Unavailable -> {
                            mutableState.value =
                                latest.copy(
                                    saving = false,
                                    pending = retry,
                                    notice = if (retry == null) LinkNotice.UNAVAILABLE else LinkNotice.UNCONFIRMED,
                                )
                        }

                        is PurchaseResult.Rejected -> {
                            mutableState.value =
                                latest.copy(
                                    saving = false,
                                    pending = null,
                                    notice = result.linkNotice(),
                                    comparison = null,
                                )
                        }
                    }
                }
            }
    }

    fun detach(details: PurchaseDetails) {
        if (state.value.detachments[details.purchase.id] != null) return
        submitDetach(DetachPurchaseState(details))
    }

    fun dismissDetach(purchaseId: Long) {
        val current = state.value
        if (current.detachments[purchaseId]?.saving == true) return
        mutableState.value = current.copy(detachments = current.detachments - purchaseId)
    }

    fun retryDetach(purchaseId: Long) {
        val current = state.value.detachments[purchaseId] ?: return
        if (current.pending != null) submitDetach(current)
    }

    fun compareDetach(purchaseId: Long) {
        val current = state.value.detachments[purchaseId] ?: return
        val generation = current.entered.generation ?: return
        if (detachJob?.isActive == true || current.notice != LinkNotice.CONFLICT) return
        val entered = current.entered
        publishDetach(current.copy(saving = true))
        detachJob =
            viewModelScope.launch {
                repository.compareTaskLinkPurchases(listOf(purchaseId), generation) { response ->
                    val latest = state.value.detachments[purchaseId] ?: return@compareTaskLinkPurchases
                    val comparison = (response.result as? PurchaseResult.Success)?.value?.let { LinkComparison(listOf(entered), it) }
                    publishDetach(latest.copy(saving = false, comparison = comparison, comparisonFailed = comparison == null))
                }
            }
    }

    fun editCurrentDetach(purchaseId: Long) {
        val current = state.value.detachments[purchaseId] ?: return
        val actual = current.comparison?.latest?.get(purchaseId) ?: return
        if (actual.purchase.taskId != current.entered.purchase.taskId) return
        publishDetach(current.copy(entered = actual, notice = null))
    }

    fun confirmCurrentDetach(purchaseId: Long) {
        val current = state.value.detachments[purchaseId] ?: return
        if (current.notice == null && current.comparison != null) submitDetach(current)
    }

    private fun publishDetach(detachment: DetachPurchaseState) {
        val current = state.value
        mutableState.value = current.copy(detachments = current.detachments + (detachment.entered.purchase.id to detachment))
    }

    private fun submitDetach(detachment: DetachPurchaseState) {
        if (detachJob?.isActive == true) return
        val details = detachment.entered
        val taskId = details.purchase.taskId ?: return
        val generation = details.generation ?: return
        val change =
            detachment.pending?.change ?: PurchaseLinkChange(
                PurchaseTask(PurchaseOption(taskId, details.taskName.orEmpty()), generation),
                listOf(PurchaseVersion(details.purchase.id, details.version)),
                attach = false,
            )
        val home = repository.homeAccess.value
        publishDetach(detachment.copy(saving = true, notice = null))
        detachJob =
            viewModelScope.launch {
                val pending =
                    detachment.pending ?: when (val issued = repository.issueSubmission(home)) {
                        is PurchaseResult.Success -> {
                            PendingLinks(issued.value, change)
                        }

                        else -> {
                            publishDetach(detachment.copy(saving = false, notice = issued.linkNotice()))
                            return@launch
                        }
                    }
                repository.changeTaskLinks(pending.id, change, home) { response ->
                    val latest = state.value.detachments[details.purchase.id] ?: return@changeTaskLinks
                    val result = response.result
                    val next =
                        when (result) {
                            is PurchaseResult.Success -> {
                                latest.copy(saving = false, pending = null, applied = true)
                            }

                            PurchaseResult.Unknown -> {
                                latest.copy(saving = false, pending = pending, notice = LinkNotice.UNCONFIRMED)
                            }

                            PurchaseResult.Unavailable -> {
                                latest.copy(
                                    saving = false,
                                    pending = detachment.pending,
                                    notice = if (detachment.pending == null) LinkNotice.UNAVAILABLE else LinkNotice.UNCONFIRMED,
                                )
                            }

                            is PurchaseResult.Rejected -> {
                                latest.copy(
                                    saving = false,
                                    pending = null,
                                    notice = result.linkNotice(),
                                    comparison = null,
                                    comparisonFailed = false,
                                )
                            }
                        }
                    publishDetach(next)
                }
            }
    }

    companion object {
        fun factory(repository: PurchaseRepository): ViewModelProvider.Factory =
            viewModelFactory { initializer { PurchaseLinksViewModel(repository) } }
    }
}

private fun PurchaseResult<*>.linkNotice(): LinkNotice =
    when {
        this is PurchaseResult.Rejected && routeMissing -> LinkNotice.UNSUPPORTED

        this is PurchaseResult.Rejected && code == ErrorCode.TASK_NOT_FOUND -> LinkNotice.REMOVED

        this is PurchaseResult.Rejected && code in
            setOf(
                ErrorCode.PURCHASE_VERSION_CONFLICT,
                ErrorCode.PURCHASE_NOT_FOUND,
            )
        -> LinkNotice.CONFLICT

        this is PurchaseResult.Rejected && code == ErrorCode.PURCHASE_RESULT_UNAVAILABLE -> LinkNotice.RESULT_UNAVAILABLE

        else -> LinkNotice.UNAVAILABLE
    }
