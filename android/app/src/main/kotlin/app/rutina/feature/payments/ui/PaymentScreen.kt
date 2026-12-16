package app.rutina.feature.payments.ui

import android.app.DatePickerDialog
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.rutina.R
import app.rutina.core.ui.LabeledSelection
import app.rutina.core.ui.formatMonth
import app.rutina.feature.notes.ui.noteDate
import app.rutina.feature.payments.data.PayDraft
import app.rutina.feature.payments.data.Payment
import app.rutina.feature.payments.data.PaymentCadence
import app.rutina.feature.payments.data.PaymentSchedule
import app.rutina.feature.payments.data.PaymentWindow
import app.rutina.feature.payments.data.ScheduleDraft
import app.rutina.feature.purchases.ui.parseKopecks
import java.math.BigDecimal
import java.math.BigInteger
import java.text.NumberFormat
import java.time.LocalDate
import java.time.YearMonth
import java.util.Currency
import java.util.UUID

internal sealed interface PaymentPage {
    data class Summary(
        val window: PaymentWindow,
    ) : PaymentPage

    data object Schedules : PaymentPage

    data class Schedule(
        val id: Long,
        val parent: PaymentPage,
    ) : PaymentPage

    data class Detail(
        val scheduleId: Long,
        val month: YearMonth,
        val parent: PaymentPage?,
    ) : PaymentPage

    data object Create : PaymentPage
}

internal fun PaymentPage.back(): PaymentPage? =
    when (this) {
        is PaymentPage.Detail -> parent
        is PaymentPage.Schedule -> parent
        PaymentPage.Create -> PaymentPage.Schedules
        else -> null
    }

internal fun Payment.detail(parent: PaymentPage? = null): PaymentPage.Detail = PaymentPage.Detail(scheduleId, month, parent)

@Composable
internal fun PaymentScreen(
    page: PaymentPage,
    viewModel: PaymentViewModel,
    generation: UUID?,
    selected: LocalDate,
    today: LocalDate,
    navigate: (PaymentPage?) -> Unit,
    openPurchase: (Long, UUID) -> Unit,
    saved: (PaymentPage?) -> Unit,
) {
    val window =
        generateSequence(page, PaymentPage::back).filterIsInstance<PaymentPage.Summary>().firstOrNull()?.window
            ?: PaymentWindow(YearMonth.from(selected))
    val load = viewModel.load?.takeIf { it.window == window }
    val snapshot = load?.snapshot?.takeIf { it.plan.generation == generation }
    val data = snapshot?.plan
    val online = load?.online == true && generation != null && data != null
    var leavingUnchecked by remember { mutableStateOf(false) }
    val back = {
        if (!viewModel.busy) {
            if (viewModel.unknown || viewModel.conflicting) leavingUnchecked = true else navigate(page.back())
        }
    }
    val onSaved = { saved(if (page is PaymentPage.Create) PaymentPage.Schedules else page.back()) }
    LaunchedEffect(window, generation) { viewModel.load(window) }
    BackHandler(onBack = back)
    if (leavingUnchecked) {
        AlertDialog(
            onDismissRequest = { leavingUnchecked = false },
            title = { Text(stringResource(R.string.payment_leave_form)) },
            text = { Text(stringResource(viewModel.message ?: R.string.purchase_unknown)) },
            confirmButton = {
                TextButton(onClick = {
                    leavingUnchecked = false
                    viewModel.navigate(page.back(), discardUnchecked = true)
                }) { Text(stringResource(R.string.payment_leave_form)) }
            },
            dismissButton = {
                TextButton(onClick = { leavingUnchecked = false }) { Text(stringResource(R.string.purchase_cancel)) }
            },
        )
    }

    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = back, enabled = !viewModel.busy) { Text(stringResource(R.string.payment_back)) }
            TextButton(onClick = { viewModel.load(window) }, enabled = load?.loading != true && !viewModel.busy) {
                Text(stringResource(R.string.purchase_refresh))
            }
        }
        if (load == null || load.loading || viewModel.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (load?.unsupported == true) {
            Text(stringResource(R.string.payment_server_unavailable))
        } else if (load?.loading == false && !online) {
            Text(stringResource(if (snapshot != null) R.string.payment_offline else R.string.payment_not_downloaded))
        }
        viewModel.message?.let { Text(stringResource(it)) }
        if (viewModel.unknown) {
            Button(onClick = { viewModel.retry(onSaved) }, enabled = !viewModel.busy) {
                Text(stringResource(R.string.purchase_check_result))
            }
        }

        when (page) {
            is PaymentPage.Summary -> {
                PaymentSummary(
                    page,
                    snapshot?.complete == true,
                    data?.payments.orEmpty(),
                    today,
                    { navigate(it) },
                )
            }

            PaymentPage.Schedules -> {
                Text(stringResource(R.string.payment_schedules), style = MaterialTheme.typography.titleLarge)
                Button(onClick = { navigate(PaymentPage.Create) }, enabled = online) {
                    Text(stringResource(R.string.payment_create))
                }
                if (data?.schedules?.isEmpty() == true) Text(stringResource(R.string.payment_schedules_empty))
                data?.schedules.orEmpty().forEach { schedule ->
                    OutlinedCard(onClick = { navigate(PaymentPage.Schedule(schedule.id, page)) }) {
                        Text(schedule.name, Modifier.fillMaxWidth().padding(12.dp))
                    }
                }
            }

            is PaymentPage.Schedule -> {
                val schedule = data?.schedules?.find { it.id == page.id }
                if (schedule != null) {
                    ScheduleFacts(schedule)
                    Text(window.month.formatMonth(), style = MaterialTheme.typography.titleMedium)
                    val items = data.payments.orEmpty().filter { it.scheduleId == schedule.id }
                    if (items.isEmpty()) Text(stringResource(R.string.payment_period_empty))
                    items.forEach { payment ->
                        PaymentRow(payment, today) { navigate(payment.detail(page)) }
                    }
                }
            }

            is PaymentPage.Detail -> {
                val payment = data?.payments?.find { it.scheduleId == page.scheduleId && it.month == page.month }
                if (payment != null) {
                    PaymentDetail(
                        payment,
                        today,
                        generation,
                        online,
                        viewModel,
                        onSaved,
                        openPurchase,
                    ) { navigate(PaymentPage.Schedule(payment.scheduleId, page)) }
                } else if (snapshot?.complete == true) {
                    Text(stringResource(R.string.payment_missing))
                }
            }

            PaymentPage.Create -> {
                LaunchedEffect(Unit) { viewModel.loadOptions() }
                ScheduleForm(selected, generation, online, data?.schedules.orEmpty(), viewModel, onSaved)
            }
        }
    }
}

@Composable
private fun PaymentSummary(
    page: PaymentPage.Summary,
    complete: Boolean,
    payments: List<Payment>,
    today: LocalDate,
    navigate: (PaymentPage) -> Unit,
) {
    val window = page.window
    Text(stringResource(R.string.payment_summary), style = MaterialTheme.typography.titleLarge)
    Row {
        TextButton(onClick = { navigate(page.copy(window = window.copy(yearly = false))) }, enabled = window.yearly) {
            Text(stringResource(R.string.payment_month))
        }
        TextButton(onClick = { navigate(page.copy(window = window.copy(yearly = true))) }, enabled = !window.yearly) {
            Text(stringResource(R.string.payment_year))
        }
    }
    Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
        TextButton(
            onClick = { navigate(page.copy(window = window.copy(month = window.month.minusMonths(if (window.yearly) 12 else 1)))) },
            enabled = window.first > YearMonth.of(1, 1),
        ) { Text(stringResource(R.string.purchase_previous_month)) }
        Text(if (window.yearly) window.month.year.toString() else window.month.formatMonth())
        TextButton(
            onClick = { navigate(page.copy(window = window.copy(month = window.month.plusMonths(if (window.yearly) 12 else 1)))) },
            enabled = window.last < LocalDate.of(9999, 12, 31),
        ) { Text(stringResource(R.string.purchase_next_month)) }
    }
    if (!complete) Text(stringResource(R.string.payment_not_downloaded))
    val unpaid = payments.filter { it.purchasedOn == null && window.contains(it.dueOn) }.sortedBy(Payment::dueOn)
    val (overdue, upcoming) = unpaid.partition { it.overdue(today) }
    PaymentTotals(R.string.payment_upcoming, upcoming, today, complete) { navigate(it.detail(page)) }
    if (overdue.isNotEmpty()) PaymentTotals(R.string.payment_overdue, overdue, today, complete) { navigate(it.detail(page)) }
}

@Composable
private fun PaymentTotals(
    title: Int,
    items: List<Payment>,
    today: LocalDate,
    complete: Boolean,
    open: (Payment) -> Unit,
) {
    Text(stringResource(title), style = MaterialTheme.typography.titleMedium)
    if (complete) {
        val amounts = items.mapNotNull(Payment::amount)
        if (amounts.isNotEmpty() ||
            items.isEmpty()
        ) {
            Text(money(amounts.fold(BigInteger.ZERO) { sum, amount -> sum + amount.toBigInteger() }))
        }
        if (amounts.size != items.size) Text(stringResource(R.string.payment_unknown_amounts))
        if (items.isEmpty()) Text(stringResource(R.string.payment_period_empty))
    }
    items.forEach { payment ->
        PaymentRow(payment, today) { open(payment) }
    }
}

@Composable
private fun PaymentRow(
    payment: Payment,
    today: LocalDate,
    open: () -> Unit,
) {
    OutlinedCard(onClick = open, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Text(payment.name)
            val status =
                when {
                    payment.purchasedOn != null -> R.string.payment_paid
                    payment.overdue(today) -> R.string.payment_overdue
                    else -> R.string.payment_due
                }
            Text(stringResource(R.string.purchase_field_value, stringResource(status), payment.dueOn.noteDate()))
            Text(payment.amount?.let { money(it.toBigInteger()) } ?: stringResource(R.string.payment_amount_unknown))
        }
    }
}

@Composable
private fun ScheduleFacts(schedule: PaymentSchedule) {
    Text(schedule.name, style = MaterialTheme.typography.titleLarge)
    Text(stringResource(schedule.cadence.label()))
    Fact(R.string.payment_first, schedule.firstOn.noteDate())
    schedule.endsOn?.let { Fact(R.string.payment_end, it.noteDate()) }
    Fact(R.string.payment_estimate, schedule.amount?.let { money(it.toBigInteger()) } ?: stringResource(R.string.payment_amount_unknown))
    Fact(R.string.purchase_category, schedule.category)
    Fact(R.string.purchase_recipient, schedule.recipient ?: stringResource(R.string.purchase_family))
}

@Composable
private fun PaymentDetail(
    item: Payment,
    today: LocalDate,
    generation: UUID?,
    online: Boolean,
    viewModel: PaymentViewModel,
    saved: () -> Unit,
    openPurchase: (Long, UUID) -> Unit,
    openSchedule: () -> Unit,
) {
    var form by remember(item.scheduleId, item.month) { mutableStateOf(false) }
    var undo by remember { mutableStateOf(false) }
    var amount by remember(item.scheduleId, item.month) {
        mutableStateOf(item.amount?.let { BigDecimal.valueOf(it, 2).toPlainString() }.orEmpty())
    }
    var date by remember(item.scheduleId, item.month) { mutableStateOf(today) }
    val canWrite = generation != null && online && !viewModel.busy && !viewModel.unknown && !viewModel.conflicting
    val actual = parseKopecks(amount)
    val savedOn = item.purchasedOn
    Text(item.name, style = MaterialTheme.typography.titleLarge)
    if (item.overdue(today)) Text(stringResource(R.string.payment_overdue))
    Fact(R.string.payment_due, item.dueOn.noteDate())
    Fact(
        if (savedOn == null) R.string.payment_estimate else R.string.purchase_actual_amount,
        item.amount?.let { money(it.toBigInteger()) } ?: stringResource(R.string.payment_amount_unknown),
    )
    if (savedOn != null) Fact(R.string.payment_paid, savedOn.noteDate())
    Fact(R.string.purchase_category, item.category)
    Fact(R.string.purchase_recipient, item.recipient ?: stringResource(R.string.purchase_family))
    if (viewModel.conflicting) {
        TextButton(onClick = viewModel::refresh) { Text(stringResource(R.string.payment_show_current)) }
        TextButton(onClick = viewModel::useCurrent, enabled = online && viewModel.conflictChecked && viewModel.load?.loading == false) {
            Text(stringResource(R.string.payment_use_current))
        }
    }
    if (savedOn == null) {
        if (!form) {
            Button(onClick = { form = true }, enabled = canWrite) { Text(stringResource(R.string.payment_confirm)) }
        } else {
            AmountInput(amount, !viewModel.busy && !viewModel.unknown, { amount = it })
            DateInput(R.string.payment_actual_date, date, today, !viewModel.busy && !viewModel.unknown) { date = it }
            Button(
                enabled = canWrite && actual != null,
                onClick = { if (actual != null && generation != null) viewModel.change(generation, item, PayDraft(actual, date), saved) },
            ) { Text(stringResource(R.string.purchase_save)) }
        }
    } else {
        if (item.refundId == null) {
            TextButton(onClick = { undo = true }, enabled = canWrite) { Text(stringResource(R.string.payment_undo)) }
        }
        val id = item.purchaseId
        if (id != null && generation != null) {
            TextButton(
                onClick = { openPurchase(id, generation) },
                enabled = !viewModel.busy && !viewModel.unknown && !viewModel.conflicting,
            ) {
                Text(stringResource(R.string.payment_open_purchase))
            }
        }
    }
    TextButton(
        onClick = openSchedule,
        enabled = !viewModel.busy && !viewModel.unknown && !viewModel.conflicting,
    ) { Text(stringResource(R.string.payment_open_schedule)) }

    val advance = viewModel.advanceOn
    if (advance != null) {
        AlertDialog(
            onDismissRequest = viewModel::dismissAdvance,
            title = { Text(stringResource(R.string.payment_confirm_advance)) },
            text = { Text(stringResource(R.string.payment_advance_explanation, advance.noteDate())) },
            confirmButton = {
                TextButton(
                    enabled = canWrite && actual != null,
                    onClick = {
                        if (actual != null && generation != null) viewModel.change(generation, item, PayDraft(actual, date, advance), saved)
                    },
                ) { Text(stringResource(R.string.payment_confirm_advance)) }
            },
            dismissButton = { TextButton(onClick = viewModel::dismissAdvance) { Text(stringResource(R.string.payment_back)) } },
        )
    }
    if (undo) {
        AlertDialog(
            onDismissRequest = { undo = false },
            title = { Text(stringResource(R.string.payment_undo)) },
            text = { Text(stringResource(R.string.purchase_unconfirm_description)) },
            confirmButton = {
                TextButton(onClick = {
                    undo = false
                    if (canWrite) viewModel.change(generation, item, null, saved)
                }) { Text(stringResource(R.string.payment_undo)) }
            },
            dismissButton = { TextButton(onClick = { undo = false }) { Text(stringResource(R.string.purchase_cancel)) } },
        )
    }
}

@Composable
private fun ScheduleForm(
    selected: LocalDate,
    generation: UUID?,
    online: Boolean,
    schedules: List<PaymentSchedule>,
    viewModel: PaymentViewModel,
    saved: () -> Unit,
) {
    val submitted = viewModel.submittedSchedule
    var name by remember { mutableStateOf(submitted?.name.orEmpty()) }
    var amount by remember { mutableStateOf(submitted?.amount?.let { BigDecimal.valueOf(it, 2).toPlainString() }.orEmpty()) }
    var first by remember { mutableStateOf(submitted?.first ?: selected) }
    var end by remember { mutableStateOf(submitted?.ends) }
    var cadence by remember { mutableStateOf(submitted?.cadence ?: PaymentCadence.MONTHLY) }
    var categoryId by remember { mutableStateOf(submitted?.categoryId) }
    var recipientId by remember { mutableStateOf(submitted?.recipientId) }
    val options = viewModel.options
    val category = options?.categories?.find { it.id == categoryId }
    val recipient = options?.recipients?.find { it.id == recipientId }
    val editable = !viewModel.busy && !viewModel.unknown
    val cents = parseKopecks(amount)
    Text(stringResource(R.string.payment_create), style = MaterialTheme.typography.titleLarge)
    if (viewModel.conflicting) {
        TextButton(onClick = viewModel::refresh) { Text(stringResource(R.string.payment_refresh_schedules)) }
        if (viewModel.conflictChecked) {
            if (schedules.isEmpty()) Text(stringResource(R.string.payment_schedules_empty))
            schedules.forEach { Text("${it.name} · ${it.firstOn.noteDate()}") }
        }
        TextButton(
            onClick = viewModel::useCurrent,
            enabled = online && viewModel.conflictChecked && viewModel.load?.loading == false,
        ) { Text(stringResource(R.string.payment_start_new_schedule)) }
    }
    OutlinedTextField(name, { name = it }, label = { Text(stringResource(R.string.purchase_name)) }, singleLine = true, enabled = editable)
    Choice(
        R.string.payment_cadence,
        stringResource(cadence.label()),
        PaymentCadence.entries.map { it to stringResource(it.label()) },
        editable,
    ) { cadence = it }
    DateInput(R.string.payment_first, first, first, editable) { first = it }
    DateInput(R.string.payment_end, end, first, editable) { end = it }
    if (end != null) TextButton(onClick = { end = null }, enabled = editable) { Text(stringResource(R.string.payment_clear_end)) }
    AmountInput(amount, editable, { amount = it }, R.string.payment_estimate)
    if (options == null) {
        TextButton(onClick = viewModel::loadOptions, enabled = editable) { Text(stringResource(R.string.purchase_options_failed)) }
    } else {
        Choice(
            R.string.purchase_category,
            category?.name ?: stringResource(R.string.purchase_choose_category),
            options.categories.map { it to it.name },
            editable,
        ) { categoryId = it.id }
        val family = stringResource(R.string.purchase_family)
        Choice(
            R.string.purchase_recipient,
            recipient?.name ?: family,
            listOf(null to family) + options.recipients.map { it to it.name },
            editable,
        ) { recipientId = it?.id }
    }
    val ends = end
    if (ends != null && ends < first) Text(stringResource(R.string.payment_date_invalid))
    val validCategoryId = category?.id
    val validRecipient = recipientId == null || recipient != null
    Button(
        enabled =
            editable && online && generation != null && !viewModel.conflicting && options != null &&
                name.isNotBlank() && validCategoryId != null && validRecipient && (amount.isBlank() || cents != null) &&
                (ends == null || ends >= first),
        onClick = {
            if (generation != null && validCategoryId != null) {
                viewModel.create(generation, ScheduleDraft(name.trim(), cadence, first, ends, cents, validCategoryId, recipient?.id), saved)
            }
        },
    ) { Text(stringResource(R.string.purchase_save)) }
}

@Composable
private fun AmountInput(
    value: String,
    enabled: Boolean,
    change: (String) -> Unit,
    label: Int = R.string.purchase_amount,
) {
    OutlinedTextField(
        value,
        change,
        label = { Text(stringResource(label)) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        singleLine = true,
        enabled = enabled,
        isError = value.isNotBlank() && parseKopecks(value) == null,
    )
}

@Composable
private fun DateInput(
    label: Int,
    date: LocalDate?,
    fallback: LocalDate,
    enabled: Boolean,
    select: (LocalDate) -> Unit,
) {
    val context = LocalContext.current
    LabeledSelection(
        stringResource(label),
        date?.noteDate() ?: stringResource(R.string.payment_no_end),
        enabled,
        dropdown = false,
    ) {
        val shown = date ?: fallback
        DatePickerDialog(
            context,
            { _, year, month, day -> select(LocalDate.of(year, month + 1, day)) },
            shown.year,
            shown.monthValue - 1,
            shown.dayOfMonth,
        ).show()
    }
}

@Composable
private fun <T> Choice(
    label: Int,
    selected: String,
    values: List<Pair<T, String>>,
    enabled: Boolean,
    choose: (T) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        LabeledSelection(stringResource(label), selected, enabled, expanded) { expanded = true }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            values.forEach { (value, text) ->
                DropdownMenuItem(text = { Text(text) }, onClick = {
                    expanded = false
                    choose(value)
                })
            }
        }
    }
}

@Composable
private fun Fact(
    label: Int,
    value: String,
) {
    Text(stringResource(R.string.purchase_field_value, stringResource(label), value))
}

@Composable
private fun money(kopecks: BigInteger): String =
    NumberFormat
        .getCurrencyInstance(LocalConfiguration.current.locales[0])
        .apply {
            currency = Currency.getInstance("RUB")
            minimumFractionDigits = 2
            maximumFractionDigits = 2
        }.format(BigDecimal(kopecks, 2))

private fun PaymentCadence.label(): Int = if (this == PaymentCadence.MONTHLY) R.string.payment_monthly else R.string.payment_yearly
