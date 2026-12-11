package app.rutina.feature.finance.ui

import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.rutina.R
import app.rutina.core.network.ErrorCode
import app.rutina.feature.auth.data.PurchaseHomeAccess
import app.rutina.feature.finance.data.FinanceSnapshot
import app.rutina.feature.finance.data.Refund
import app.rutina.feature.finance.data.RefundChange
import app.rutina.feature.finance.data.RefundDraft
import app.rutina.feature.purchases.data.Purchase
import app.rutina.feature.purchases.data.PurchaseCachePosition
import app.rutina.feature.purchases.data.PurchaseDetails
import app.rutina.feature.purchases.data.PurchaseRepository
import app.rutina.feature.purchases.data.PurchaseResult
import app.rutina.feature.purchases.data.PurchaseSnapshot
import app.rutina.feature.purchases.ui.parseKopecks
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.math.BigDecimal
import java.time.LocalDate
import java.time.YearMonth
import java.util.UUID

internal data class RefundInput(
    val amount: String,
    val date: LocalDate,
    val generation: UUID,
    val version: Long,
    val refundId: Long?,
)

internal data class PendingRefund(
    val id: UUID,
    val change: RefundChange,
)

internal data class RefundUiState(
    val purchaseId: Long,
    val purchaseName: String,
    val purchase: PurchaseDetails?,
    val finance: FinanceSnapshot?,
    val refundId: Long?,
    val refund: Refund?,
    val input: RefundInput? = null,
    val previousInput: RefundInput? = null,
    val online: Boolean = false,
    val busy: Boolean = false,
    val conflict: Boolean = false,
    val compared: Boolean = false,
    val removed: Boolean = false,
    val catalogRevision: Long? = null,
    val linkConfirmed: Boolean = false,
    val generationChanged: Boolean = false,
    val pending: PendingRefund? = null,
    val uncertainExpired: Boolean = false,
    val saved: Boolean = false,
    @param:StringRes val message: Int? = null,
) {
    val limit: Long? get() = refund?.purchaseAmount ?: purchase?.purchase?.amountKopecks
    val earliest: LocalDate? get() = refund?.purchasedOn ?: purchase?.purchase?.purchasedOn
    val today: LocalDate? get() = finance?.balance?.today

    fun replacementInput(): RefundInput? {
        val previous = input?.takeIf { it.refundId != null } ?: return null
        val baseline = purchase?.takeIf { !it.purchase.planned && it.purchase.refundId == null } ?: return null
        val generation = baseline.generation ?: return null
        if (!removed || !online || busy || refundId != null || (baseline.purchase.amountKopecks ?: 0) <= 0) return null
        if (generation != previous.generation || generation != finance?.generation) return null
        return previous.copy(generation = generation, version = baseline.version, refundId = null)
    }
}

internal class RefundViewModel(
    private val repository: PurchaseRepository,
    private val refreshCategories: (PurchaseCachePosition) -> Unit,
) : ViewModel() {
    private val current = MutableStateFlow<RefundUiState?>(null)
    val state = current.asStateFlow()
    private var job: Job? = null
    private var access: PurchaseHomeAccess? = null
    private var openedAfterReplacement: UUID? = null

    init {
        viewModelScope.launch {
            repository.replacementGeneration.collect {
                val value = current.value ?: return@collect
                if (retired(value)) current.value = value.withoutConfirmedData()
            }
        }
    }

    private fun retired(value: RefundUiState): Boolean {
        val generation = value.finance?.generation ?: value.purchase?.generation ?: openedAfterReplacement
        return !repository.isCurrentGeneration(generation)
    }

    private fun RefundUiState.withoutConfirmedData(): RefundUiState =
        copy(
            purchaseName = "",
            purchase = null,
            finance = null,
            refundId = null,
            refund = null,
            online = false,
            generationChanged = true,
            linkConfirmed = false,
            message =
                when {
                    pending != null -> R.string.refund_unknown
                    uncertainExpired -> R.string.refund_result_unavailable
                    else -> R.string.refund_generation_changed
                },
        )

    fun openPurchase(
        purchase: Purchase,
        details: PurchaseDetails?,
    ) {
        close()
        access = repository.homeAccess.value
        openedAfterReplacement = repository.replacementGeneration.value
        current.value = RefundUiState(purchase.id, purchase.name, details, null, purchase.refundId, null)
        refresh(start = purchase.refundId == null)
    }

    fun openRefund(
        refund: Refund,
        finance: FinanceSnapshot,
    ) {
        close()
        access = repository.homeAccess.value
        openedAfterReplacement = repository.replacementGeneration.value
        current.value = RefundUiState(refund.purchaseId, refund.purchaseName, null, finance, refund.id, refund)
        refresh()
    }

    fun close() {
        job?.cancel()
        job = null
        access = null
        openedAfterReplacement = null
        current.value = null
    }

    fun refresh(start: Boolean = false) {
        val value = current.value?.takeUnless { it.busy || it.pending != null || it.generationChanged } ?: return
        val expected = access ?: return
        current.value = value.copy(busy = true)
        job =
            viewModelScope.launch {
                val loaded = load(value, expected)
                if (access !== expected) return@launch
                val latest = if (retired(value)) loaded.withoutConfirmedData() else loaded
                current.value =
                    if (start && latest.refund == null && latest.refundId == null && latest.online &&
                        latest.finance?.refundsCovered == true
                    ) {
                        latest.copy(input = latest.newInput())
                    } else {
                        latest
                    }
            }
    }

    private suspend fun load(
        value: RefundUiState,
        expected: PurchaseHomeAccess,
    ): RefundUiState {
        var cached: PurchaseSnapshot? = null
        var online = false
        repository.refresh(loadCached = true, onCached = { cached = it }) {
            (it.result as? PurchaseResult.Success)?.value?.let { snapshot ->
                cached = snapshot
                online = true
                if (access === expected && snapshot.finances != null) refreshCategories(snapshot.position)
            }
        }
        if (retired(value)) return value.withoutConfirmedData().copy(busy = false)
        val local = cached
        val snapshot = local?.finances ?: value.finance
        val revision = local?.position?.revision
        val originalGeneration = value.finance?.generation ?: value.purchase?.generation
        if (snapshot != null && originalGeneration != null && snapshot.generation != originalGeneration) {
            return value.copy(
                purchase = null,
                finance = snapshot,
                refundId = null,
                refund = null,
                linkConfirmed = false,
                online = false,
                busy = false,
                conflict = true,
                compared = false,
                generationChanged = true,
                message = R.string.refund_generation_changed,
            )
        }
        val purchaseResult = if (online) repository.refundPurchase(value.purchaseId, expected) else PurchaseResult.Unavailable
        val purchase = (purchaseResult as? PurchaseResult.Success)?.value
        val purchaseDeleted = purchaseResult == PurchaseResult.Rejected(ErrorCode.PURCHASE_NOT_FOUND)
        val serverLink = purchase?.takeIf { snapshot?.refundsCovered == true && it.generation == snapshot.generation }
        val cachedPurchase =
            local?.takeIf { it.finances?.refundsCovered == true }?.purchases?.find { it.id == value.purchaseId }
        val cachedRefund = local?.finances?.refunds?.find { it.purchaseId == value.purchaseId }
        // Details and mutation receipts can arrive after the last exchange.
        val keepConfirmedLink = value.linkConfirmed && (revision == null || revision == value.catalogRevision)
        val linkedId =
            when {
                purchaseDeleted -> null
                serverLink != null -> serverLink.purchase.refundId
                keepConfirmedLink -> value.refundId
                cachedPurchase != null -> cachedPurchase.refundId
                cachedRefund != null -> cachedRefund.id
                else -> value.refundId
            }
        val refundResult =
            if (online && snapshot?.refundsCovered == true && linkedId != null) {
                repository.refundDetails(value.purchaseId, linkedId, snapshot.generation, expected)
            } else {
                PurchaseResult.Unavailable
            }
        val missing = refundResult == PurchaseResult.Rejected(ErrorCode.PURCHASE_NOT_FOUND)
        val cachedDetails = cachedRefund?.takeIf { it.id == linkedId }
        val previousDetails = value.refund?.takeIf { it.id == linkedId }
        val directDetails =
            previousDetails?.takeIf { details ->
                keepConfirmedLink && local?.finances?.refundsCovered == true &&
                    local.position.periods.any { it.month == YearMonth.from(details.date) } &&
                    details.version >= (cachedDetails?.version ?: 0)
            }
        val refund =
            when {
                refundResult is PurchaseResult.Success -> refundResult.value
                missing || purchaseDeleted -> null
                local == null -> previousDetails
                else -> directDetails ?: cachedDetails
            }
        val comparable =
            purchase != null && purchase.generation == snapshot?.generation &&
                (linkedId == null || refundResult is PurchaseResult.Success)
        val input = value.input
        val version = refund?.version ?: purchase?.version
        val changed = comparable && input != null && (input.version != version || input.refundId != linkedId)
        val originalRefundId = input?.refundId ?: value.refundId
        val linkRemoved = originalRefundId != null && originalRefundId != linkedId
        val removed =
            value.removed || purchaseDeleted || missing || linkRemoved
        val conflict = !removed && (value.conflict || changed)
        val message =
            when {
                removed && (linkRemoved || (purchase != null && originalRefundId != null && !missing)) -> R.string.refund_removed
                removed -> R.string.refund_missing
                snapshot?.refundsCovered == false && online -> R.string.refund_server_unsupported
                conflict && comparable -> R.string.refund_conflict
                !online || (linkedId != null && refund == null) -> R.string.refund_need_connection
                else -> null
            }
        return value.copy(
            purchaseName = purchase?.purchase?.name ?: refund?.purchaseName ?: cachedPurchase?.name ?: value.purchaseName,
            purchase = purchase,
            finance = snapshot,
            refundId = linkedId.takeUnless { missing },
            refund = refund,
            online = comparable && snapshot?.refundsCovered == true,
            busy = false,
            conflict = conflict,
            compared = conflict && comparable,
            removed = removed,
            catalogRevision = revision ?: value.catalogRevision,
            linkConfirmed = serverLink != null || purchaseDeleted || keepConfirmedLink,
            message = message,
        )
    }

    fun edit() {
        val value = current.value?.takeIf { it.online && !it.busy && !it.removed && it.pending == null } ?: return
        current.value =
            value.copy(
                input = value.newInput(),
                conflict = false,
                compared = false,
                previousInput = value.input ?: value.previousInput,
                message = null,
            )
    }

    fun createReplacement() {
        val value = current.value ?: return
        val input = value.replacementInput() ?: return
        current.value = value.copy(input = input, removed = false, message = null)
    }

    fun leaveComparison() {
        val value = current.value?.takeUnless { it.busy } ?: return
        current.value = value.copy(input = null, previousInput = null, conflict = false, compared = false, message = null)
    }

    fun changeInput(input: RefundInput) {
        val value = current.value?.takeIf { it.input != null && !it.busy && !it.conflict && !it.removed && it.pending == null } ?: return
        current.value = value.copy(input = input, message = null)
    }

    fun save() {
        val value = current.value ?: return
        val input = value.input ?: return
        val amount = parseKopecks(input.amount)
        val earliest = value.earliest ?: return
        val today = value.today ?: return
        val limit = value.limit ?: return
        if (amount == null || amount <= 0 || amount > limit) {
            current.value = value.copy(message = R.string.refund_amount_invalid)
            return
        }
        if (input.date !in earliest..today) {
            current.value = value.copy(message = R.string.refund_date_invalid)
            return
        }
        submit(RefundChange(value.purchaseId, input.refundId, input.generation, input.version, RefundDraft(amount, input.date)))
    }

    fun delete(refund: Refund) {
        val value = current.value?.takeIf { it.finance?.balance?.canManage == true } ?: return
        val generation = value.finance?.generation ?: return
        submit(RefundChange(refund.purchaseId, refund.id, generation, refund.version, null))
    }

    private fun submit(change: RefundChange) {
        val value =
            current.value?.takeIf { it.online && !it.busy && !it.conflict && !it.removed && it.pending == null && !it.uncertainExpired }
                ?: return
        val expected = access ?: return
        current.value = value.copy(busy = true, saved = false, message = null)
        job =
            viewModelScope.launch {
                val issue = repository.issueSubmission(expected)
                if (access !== expected) return@launch
                when {
                    retired(value) -> current.value = value.withoutConfirmedData()
                    issue is PurchaseResult.Success -> send(value, PendingRefund(issue.value, change), expected)
                    else -> current.value = value.copy(message = R.string.refund_need_connection, online = false)
                }
            }
    }

    fun checkResult() {
        val value = current.value?.takeUnless { it.busy } ?: return
        val pending = value.pending ?: return
        val expected = access ?: return
        current.value = value.copy(busy = true)
        job = viewModelScope.launch { send(value, pending, expected) }
    }

    private suspend fun send(
        value: RefundUiState,
        pending: PendingRefund,
        expected: PurchaseHomeAccess,
    ) {
        val result = repository.mutateRefund(pending.id, pending.change, expected)
        if (access !== expected) return
        val clean = value.copy(pending = null, busy = false, saved = false)
        val updated =
            when (result) {
                is PurchaseResult.Success -> {
                    val deleted = pending.change.draft == null
                    load(
                        clean.copy(
                            refundId = result.value.takeUnless { deleted },
                            refund = null,
                            linkConfirmed = true,
                            input = null,
                            previousInput = null,
                            conflict = false,
                        ),
                        expected,
                    ).copy(saved = true)
                }

                PurchaseResult.Unknown -> {
                    clean.copy(pending = pending, online = false, message = R.string.refund_unknown)
                }

                PurchaseResult.Unavailable -> {
                    clean.copy(
                        pending = value.pending,
                        online = false,
                        message = if (value.pending != null) R.string.refund_unknown else R.string.refund_need_connection,
                    )
                }

                is PurchaseResult.Rejected -> {
                    when (result.code) {
                        ErrorCode.FINANCE_VERSION_CONFLICT -> {
                            clean.copy(conflict = true, message = R.string.refund_conflict)
                        }

                        ErrorCode.PURCHASE_NOT_FOUND -> {
                            clean.copy(
                                refundId = null,
                                refund = null,
                                linkConfirmed = true,
                                online = false,
                                conflict = false,
                                removed = true,
                                message = R.string.refund_missing,
                            )
                        }

                        ErrorCode.PURCHASE_RESULT_UNAVAILABLE -> {
                            clean.copy(
                                uncertainExpired = true,
                                message = R.string.refund_result_unavailable,
                            )
                        }

                        ErrorCode.PURCHASE_DATE_OUT_OF_RANGE -> {
                            clean.copy(message = R.string.refund_date_invalid)
                        }

                        ErrorCode.INVALID_REQUEST -> {
                            clean.copy(message = R.string.refund_amount_invalid)
                        }

                        else -> {
                            clean.copy(online = false, message = R.string.refund_need_connection)
                        }
                    }
                }
            }
        if (access !== expected) return
        current.value = if (value.generationChanged || retired(value)) updated.withoutConfirmedData() else updated
    }

    private fun RefundUiState.newInput(): RefundInput? {
        val amount = refund?.amount ?: limit ?: return null
        val date = refund?.date ?: today ?: return null
        val generation = finance?.generation ?: return null
        val version = refund?.version ?: purchase?.version ?: return null
        return RefundInput(BigDecimal.valueOf(amount, 2).toPlainString(), date, generation, version, refundId)
    }

    companion object {
        fun factory(
            repository: PurchaseRepository,
            refreshCategories: (PurchaseCachePosition) -> Unit,
        ) = viewModelFactory {
            initializer { RefundViewModel(repository, refreshCategories) }
        }
    }
}
