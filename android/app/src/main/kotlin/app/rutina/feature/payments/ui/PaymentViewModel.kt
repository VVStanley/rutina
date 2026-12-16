package app.rutina.feature.payments.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.rutina.R
import app.rutina.core.network.ErrorCode
import app.rutina.feature.auth.data.PurchaseAccessEpoch
import app.rutina.feature.auth.data.SessionAccess
import app.rutina.feature.payments.data.PayDraft
import app.rutina.feature.payments.data.Payment
import app.rutina.feature.payments.data.PaymentRepository
import app.rutina.feature.payments.data.PaymentSnapshot
import app.rutina.feature.payments.data.PaymentWindow
import app.rutina.feature.payments.data.ScheduleDraft
import app.rutina.feature.purchases.data.PurchaseOptions
import app.rutina.feature.purchases.data.PurchaseRepository
import app.rutina.feature.purchases.data.PurchaseResult
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.YearMonth
import java.util.UUID

internal data class PaymentLoad(
    val window: PaymentWindow,
    val snapshot: PaymentSnapshot? = null,
    val online: Boolean = false,
    val loading: Boolean = false,
    val unsupported: Boolean = false,
)

internal class PaymentViewModel(
    private val payments: PaymentRepository,
    private val purchases: PurchaseRepository,
) : ViewModel() {
    var load by mutableStateOf<PaymentLoad?>(null)
        private set
    var options by mutableStateOf<PurchaseOptions?>(null)
        private set
    var busy by mutableStateOf(false)
        private set
    var message by mutableStateOf<Int?>(null)
        private set
    var advanceOn by mutableStateOf<LocalDate?>(null)
        private set
    var conflicting by mutableStateOf(false)
        private set
    var conflictChecked by mutableStateOf(false)
        private set
    var unknown by mutableStateOf(false)
        private set

    private sealed interface Operation {
        data class Create(
            val draft: ScheduleDraft,
        ) : Operation

        data class Change(
            val payment: Payment,
            val draft: PayDraft?,
        ) : Operation
    }

    private data class Pending(
        val generation: UUID,
        val operation: Operation,
        val id: UUID,
    )

    private var pending: Pending? = null
    var page by mutableStateOf<PaymentPage?>(null)
        private set
    private var access: Pair<SessionAccess, PurchaseAccessEpoch>? = null
    private var generation: UUID? = null
    private var observing: Job? = null
    private var refreshing: Job? = null
    private var writing: Job? = null
    private var loadingOptions: Job? = null

    fun bind(
        session: SessionAccess,
        epoch: PurchaseAccessEpoch,
        generation: UUID?,
    ) {
        if (isBound(session, epoch, generation)) return
        access = session to epoch
        this.generation = generation
        clear()
    }

    fun isBound(
        session: SessionAccess,
        epoch: PurchaseAccessEpoch,
        generation: UUID?,
    ): Boolean = access?.first === session && access?.second === epoch && this.generation == generation

    fun navigate(
        target: PaymentPage?,
        discardUnchecked: Boolean = false,
    ) {
        if ((unknown || conflicting) && !discardUnchecked) return
        clearForm()
        page = target
        if (discardUnchecked) refresh()
    }

    var submittedSchedule by mutableStateOf<ScheduleDraft?>(null)
        private set

    fun load(window: PaymentWindow) {
        val sameWindow = load?.window == window
        if (sameWindow && refreshing?.isActive == true) return
        refreshing?.cancel()
        if (!sameWindow) {
            observing?.cancel()
            load = PaymentLoad(window)
            observing =
                viewModelScope.launch {
                    payments.observe(window).collect { cached -> load = load?.copy(snapshot = cached) }
                }
        }
        val checkConflict = conflicting
        load = load?.copy(loading = true)
        refreshing =
            viewModelScope.launch {
                val remote = payments.refresh(window)
                val online = remote is PurchaseResult.Success
                val missing = remote is PurchaseResult.Rejected && remote.routeMissing
                load = load?.copy(loading = false, online = online, unsupported = missing)
                if (checkConflict && conflicting) conflictChecked = online
            }
    }

    fun loadOptions() {
        loadingOptions?.cancel()
        loadingOptions = viewModelScope.launch { purchases.form { if (it is PurchaseResult.Success) options = it.value } }
    }

    private fun clear() {
        refreshing?.cancel()
        observing?.cancel()
        writing?.cancel()
        loadingOptions?.cancel()
        page = null
        load = null
        options = null
        busy = false
        clearForm()
    }

    private fun clearForm() {
        pending = null
        submittedSchedule = null
        message = null
        advanceOn = null
        conflicting = false
        conflictChecked = false
        unknown = false
    }

    fun dismissAdvance() {
        advanceOn = null
    }

    fun refresh() {
        load?.window?.let(::load)
    }

    fun useCurrent() {
        if (!conflictChecked || load?.loading != false) return
        conflicting = false
        conflictChecked = false
        message = null
        pending = null
    }

    fun create(
        generation: UUID,
        draft: ScheduleDraft,
        saved: () -> Unit,
    ) {
        if (!busy && !conflicting && !unknown) {
            submittedSchedule = draft
            submit(generation, Operation.Create(draft), saved)
        }
    }

    fun change(
        generation: UUID,
        payment: Payment,
        draft: PayDraft?,
        saved: () -> Unit,
    ) = submit(generation, Operation.Change(payment, draft), saved)

    fun retry(saved: () -> Unit) {
        val command = pending ?: return
        submit(command.generation, command.operation, saved)
    }

    private fun submit(
        generation: UUID,
        operation: Operation,
        saved: () -> Unit,
    ) {
        if (busy || conflicting || this.generation != generation || (unknown && pending?.operation != operation)) return
        busy = true
        message = null
        advanceOn = null
        val submittedAccess = access
        writing =
            viewModelScope.launch {
                try {
                    val previous = pending
                    val id =
                        previous?.takeIf { it.operation == operation && it.generation == generation }?.id
                            ?: when (val issued = payments.issue(generation)) {
                                is PurchaseResult.Success -> {
                                    issued.value
                                }

                                else -> {
                                    showFailure(issued, submitted = false)
                                    return@launch
                                }
                            }
                    pending = Pending(generation, operation, id)
                    when (operation) {
                        is Operation.Create -> {
                            when (val result = payments.create(generation, id, operation.draft)) {
                                is PurchaseResult.Success -> finish(saved)
                                else -> showFailure(result)
                            }
                        }

                        is Operation.Change -> {
                            when (val result = payments.change(generation, id, operation.payment, operation.draft)) {
                                is PurchaseResult.Success -> {
                                    if (result.value.confirmAdvance) {
                                        pending = null
                                        unknown = false
                                        advanceOn = result.value.payment.dueOn
                                    } else {
                                        finish(saved, result.value.alreadyPaid)
                                    }
                                }

                                else -> {
                                    showFailure(result)
                                }
                            }
                        }
                    }
                } finally {
                    if (access === submittedAccess) busy = false
                }
            }
    }

    private fun finish(
        saved: () -> Unit,
        alreadyPaid: Boolean = false,
    ) {
        clearForm()
        if (alreadyPaid) {
            message = R.string.payment_already_paid
            refresh()
        } else {
            saved()
        }
    }

    private fun showFailure(
        result: PurchaseResult<*>,
        submitted: Boolean = true,
    ) {
        message =
            when (result) {
                is PurchaseResult.Rejected -> {
                    when (result.code) {
                        ErrorCode.PURCHASE_VERSION_CONFLICT -> {
                            conflicting = true
                            R.string.purchase_edit_conflict
                        }

                        ErrorCode.PURCHASE_RESULT_UNAVAILABLE -> {
                            conflicting = true
                            R.string.payment_result_unavailable
                        }

                        ErrorCode.PURCHASE_DATE_OUT_OF_RANGE -> {
                            R.string.payment_date_invalid
                        }

                        ErrorCode.PURCHASE_CATEGORY_UNAVAILABLE -> {
                            R.string.purchase_category_unavailable
                        }

                        ErrorCode.PURCHASE_RECIPIENT_UNAVAILABLE -> {
                            R.string.payment_recipient_invalid
                        }

                        else -> {
                            R.string.purchase_save_rejected
                        }
                    }
                }

                PurchaseResult.Unknown -> {
                    if (submitted) R.string.purchase_unknown else R.string.purchase_refresh_failed
                }

                else -> {
                    R.string.purchase_refresh_failed
                }
            }
        unknown = (submitted && result == PurchaseResult.Unknown) || (unknown && result == PurchaseResult.Unavailable)
        if (!unknown) pending = null
    }

    companion object {
        fun factory(
            payments: PaymentRepository,
            purchases: PurchaseRepository,
        ) = viewModelFactory { initializer { PaymentViewModel(payments, purchases) } }
    }
}
