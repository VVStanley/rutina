package app.rutina.feature.finance.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.rutina.R
import app.rutina.core.ui.LabeledSelection
import app.rutina.feature.finance.data.FinanceChange
import app.rutina.feature.finance.data.FinanceExpense
import app.rutina.feature.finance.data.FinanceOperation
import app.rutina.feature.finance.data.FinanceSnapshot
import app.rutina.feature.finance.data.Income
import app.rutina.feature.finance.data.Refund
import app.rutina.feature.home.ui.OpeningBalanceField
import app.rutina.feature.home.ui.parseOpeningBalance
import app.rutina.feature.purchases.data.CategoryCatalog
import app.rutina.feature.purchases.data.PurchaseOption
import app.rutina.feature.purchases.data.PurchaseOptions
import app.rutina.feature.purchases.ui.OptionPicker
import app.rutina.feature.purchases.ui.PurchaseDateDialog
import app.rutina.feature.purchases.ui.formatDate
import java.math.BigDecimal
import java.math.BigInteger
import java.text.DateFormat
import java.text.NumberFormat
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Currency
import java.util.Date

@Composable
internal fun FinanceScreen(
    state: FinanceUiState,
    viewModel: FinanceViewModel,
    catalog: CategoryCatalog?,
    openCategories: () -> Unit,
    createCategory: (() -> Unit)? = null,
    openRefund: ((Refund, FinanceSnapshot) -> Unit)? = null,
    openReport: ((YearMonth?) -> Unit)? = null,
    close: () -> Unit,
) {
    val back = { if (!viewModel.back()) close() }
    val confirmedCatalog = catalog?.takeIf { it.cursor.generation == state.finance?.generation }
    BackHandler(onBack = back)
    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item {
            val title =
                when {
                    state.opening != null -> R.string.finance_opening_edit
                    state.editor?.original != null -> R.string.finance_income_edit
                    state.editor != null -> R.string.finance_add_income
                    state.selectedIncome != null -> R.string.finance_income
                    else -> R.string.finance_title
                }
            FinanceHeader(title, back, enabled = !state.busy)
            FinanceFeedback(state, viewModel, confirmedCatalog)
        }
        val opening = state.opening
        val editor = state.editor
        val income = state.income
        when {
            opening != null -> {
                item { OpeningEditor(opening, state, viewModel) }
            }

            editor != null -> {
                item { IncomeEditor(editor, state, viewModel, confirmedCatalog, openCategories, createCategory) }
            }

            state.selectedIncome != null -> {
                item {
                    if (income != null) {
                        IncomeDetails(income, state, viewModel, confirmedCatalog)
                    } else if (!state.generationChanged) {
                        Text(stringResource(R.string.finance_missing))
                    }
                }
            }

            else -> {
                item { FinanceOverview(state, viewModel) }
                val finance = state.finance
                val month = state.month
                if (finance != null && month != null && state.hasMonthOperations) {
                    val incomes = finance.incomes.filter { YearMonth.from(it.date) == month }
                    val expenses = finance.expenses.filter { YearMonth.from(it.date) == month }
                    val refunds = finance.refunds.filter { YearMonth.from(it.date) == month }
                    val spent = expenses.sumOf { it.amount.toBigInteger() } - refunds.sumOf { it.amount.toBigInteger() }
                    item {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            AmountSummary(
                                stringResource(R.string.finance_income_total),
                                money(incomes.sumOf { it.amount.toBigInteger() }),
                                Modifier.weight(1f),
                            )
                            AmountSummary(stringResource(R.string.finance_expense_total), money(spent), Modifier.weight(1f))
                        }
                        FinanceActions(state, viewModel, openCategories, openReport)
                        Text(stringResource(R.string.finance_operations), style = MaterialTheme.typography.titleMedium)
                        if (incomes.isEmpty() && expenses.isEmpty() &&
                            refunds.isEmpty()
                        ) {
                            Text(stringResource(R.string.finance_no_operations))
                        }
                    }
                    val operations = (incomes + expenses + refunds).sortedByDescending(FinanceOperation::date)
                    items(operations) { operation ->
                        val date = operation.date
                        when (operation) {
                            is Income -> {
                                val name = confirmedCatalog?.path(operation.categoryId) ?: stringResource(R.string.finance_income)
                                FinanceAmountRow(name, money(operation.amount.toBigInteger()), formatDate(date)) {
                                    viewModel.showIncome(operation.id)
                                }
                            }

                            is Refund -> {
                                FinanceAmountRow(
                                    stringResource(R.string.refund_operation, operation.purchaseName),
                                    money(operation.amount.toBigInteger()),
                                    formatDate(date),
                                ) { openRefund?.invoke(operation, finance) }
                            }

                            is FinanceExpense -> {
                                FinanceAmountRow(operation.title, money(operation.amount.toBigInteger()), formatDate(date))
                            }
                        }
                    }
                } else if (month != null) {
                    item {
                        Text(stringResource(R.string.finance_month_unavailable))
                        if (finance != null) FinanceActions(state, viewModel, openCategories, openReport)
                    }
                } else if (finance != null) {
                    item { FinanceActions(state, viewModel, openCategories, openReport) }
                }
            }
        }
    }
}

@Composable
private fun FinanceOverview(
    state: FinanceUiState,
    viewModel: FinanceViewModel,
) {
    val locale = LocalConfiguration.current.locales[0]
    val stamp =
        state.snapshot?.refreshedAt?.let {
            stringResource(
                R.string.purchase_updated,
                DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, locale).format(Date.from(it)),
            )
        }
    FinanceRefreshRow(stamp, R.string.purchase_refresh, enabled = !state.busy) { viewModel.refresh() }
    val balance = state.finance?.balance ?: return
    AmountSummary(stringResource(R.string.finance_current_balance), money(balance.current), Modifier.fillMaxWidth(), emphasized = true)
    val latest = YearMonth.from(balance.today)
    FinanceMonthField(state.month ?: latest, YearMonth.from(balance.startsOn), latest, !state.busy) { viewModel.refresh(it) }
}

@Composable
private fun FinanceMonthField(
    month: YearMonth,
    earliest: YearMonth,
    latest: YearMonth,
    enabled: Boolean,
    select: (YearMonth) -> Unit,
) {
    var choosing by remember { mutableStateOf(false) }
    val format = DateTimeFormatter.ofPattern("LLLL yyyy", LocalConfiguration.current.locales[0])
    LabeledSelection(
        stringResource(R.string.report_month),
        month.format(format),
        enabled = enabled,
        expanded = choosing,
    ) { choosing = true }
    if (choosing) {
        AlertDialog(
            onDismissRequest = { choosing = false },
            title = { Text(stringResource(R.string.purchase_choose_month)) },
            text = {
                LazyColumn(Modifier.heightIn(max = 320.dp)) {
                    items(ChronoUnit.MONTHS.between(earliest, latest).toInt() + 1) { index ->
                        val choice = latest.minusMonths(index.toLong())
                        DropdownMenuItem(
                            text = { Text(choice.format(format)) },
                            onClick = {
                                choosing = false
                                if (choice != month) select(choice)
                            },
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { choosing = false }) { Text(stringResource(R.string.purchase_cancel)) }
            },
        )
    }
}

@Composable
private fun FinanceActions(
    state: FinanceUiState,
    viewModel: FinanceViewModel,
    openCategories: () -> Unit,
    openReport: ((YearMonth?) -> Unit)?,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(
            onClick = { viewModel.editIncome(null) },
            enabled = state.online && !state.busy,
            modifier = Modifier.weight(1f),
        ) { Text(stringResource(R.string.finance_add_income), textAlign = TextAlign.Center) }
        if (openReport != null) {
            OutlinedButton(onClick = { openReport(state.month) }, modifier = Modifier.weight(1f)) {
                Text(stringResource(R.string.report_open), textAlign = TextAlign.Center)
            }
        }
    }
    TextButton(onClick = openCategories, enabled = !state.busy) { Text(stringResource(R.string.finance_categories)) }
}

@Composable
private fun FinanceFeedback(
    state: FinanceUiState,
    viewModel: FinanceViewModel,
    catalog: CategoryCatalog?,
) {
    if (state.refreshFailed && state.message != R.string.finance_refresh_failed) {
        Text(stringResource(R.string.finance_refresh_failed))
    }
    val resolvingConflict = state.conflict && !state.retryResult && !state.resultUnavailable
    if (resolvingConflict && state.generationChanged) {
        Text(stringResource(R.string.finance_generation_changed))
    } else {
        state.message?.let { Text(stringResource(it)) }
    }
    if (state.retryResult) {
        TextButton(onClick = viewModel::retryResult, enabled = !state.busy) { Text(stringResource(R.string.finance_check_result)) }
    }
    if (state.resultUnavailable && !state.busy) {
        TextButton(onClick = viewModel::refreshBalance) { Text(stringResource(R.string.purchase_refresh)) }
        if (state.online && state.editor?.original == null && state.editor != null) {
            TextButton(onClick = viewModel::allowNewIncome) {
                Text(stringResource(R.string.finance_create_from_draft))
            }
        }
    }
    val savedEditor = if (resolvingConflict) state.editor else state.previousEditor
    savedEditor?.let { previous ->
        Text(stringResource(R.string.finance_previous_draft))
        Text(previous.amount)
        Text(formatDate(previous.date))
        Text(
            previous.categoryId
                ?.takeIf { previous.generation == catalog?.cursor?.generation }
                ?.let { catalog?.path(it) }
                ?: stringResource(R.string.purchase_choose_category),
        )
        Text(previous.comment.ifEmpty { stringResource(R.string.finance_empty_comment) })
    }
    val savedOpening = if (resolvingConflict) state.opening else state.previousOpening
    savedOpening?.let { Text(stringResource(R.string.finance_previous_amount, it.amount)) }
    if (resolvingConflict) {
        val latest = state.conflictIncome
        if (!state.generationChanged && latest != null) {
            Text(stringResource(R.string.finance_latest_income, money(latest.amount.toBigInteger()), formatDate(latest.date)))
            Text(catalog?.path(latest.categoryId) ?: stringResource(R.string.finance_category_unavailable))
            Text(latest.comment ?: stringResource(R.string.finance_empty_comment))
        }
        if (state.opening != null) {
            state.finance?.let { Text(stringResource(R.string.finance_latest_opening, money(it.balance.opening.toBigInteger()))) }
        }
        if (state.online && !state.busy) {
            if (state.editor != null &&
                (state.generationChanged || (state.conflictResolved && latest == null))
            ) {
                TextButton(onClick = viewModel::startNewFromConflict) {
                    Text(stringResource(R.string.finance_create_from_draft))
                }
            } else if (!state.generationChanged && (latest != null || state.opening != null)) {
                val label =
                    if (state.editor == null && state.opening == null) {
                        R.string.finance_review_latest
                    } else {
                        R.string.finance_edit_latest
                    }
                TextButton(onClick = viewModel::useLatest) { Text(stringResource(label)) }
            }
            TextButton(onClick = viewModel::keepLatest) { Text(stringResource(R.string.finance_keep_latest)) }
        }
        TextButton(onClick = viewModel::refreshConflict, enabled = !state.busy) {
            Text(stringResource(R.string.purchase_refresh))
        }
    } else if (!state.online && !state.busy && !state.retryResult && !state.resultUnavailable &&
        (state.editor != null || state.opening != null || state.selectedIncome != null)
    ) {
        TextButton(onClick = viewModel::refreshBalance) { Text(stringResource(R.string.purchase_refresh)) }
    }
}

@Composable
private fun IncomeEditor(
    draft: IncomeDraft,
    state: FinanceUiState,
    viewModel: FinanceViewModel,
    catalog: CategoryCatalog?,
    openCategories: () -> Unit,
    createCategory: (() -> Unit)?,
) {
    val balance = state.finance?.balance ?: return
    val enabled = !state.busy && !state.retryResult && !state.resultUnavailable && !state.conflict
    var datePicker by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            OutlinedTextField(
                draft.amount,
                { viewModel.updateEditor(draft.copy(amount = it)) },
                label = { Text(stringResource(R.string.finance_amount)) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                singleLine = true,
                enabled = enabled,
                modifier = Modifier.weight(1f),
            )
            Box(Modifier.weight(1f)) {
                FinanceDateField(draft.date, R.string.finance_received_on, enabled) { datePicker = true }
            }
        }
        val choices =
            catalog?.takeIf { it.cursor.generation == draft.generation }?.entries.orEmpty().map {
                PurchaseOption(it.id, catalog?.path(it.id) ?: it.name)
            }
        OptionPicker(R.string.purchase_category, R.string.purchase_choose_category, choices, draft.categoryId, enabled) {
            viewModel.updateEditor(draft.copy(categoryId = it))
        }
        if (createCategory != null) {
            OutlinedButton(onClick = createCategory, enabled = enabled && state.online, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.purchase_create_category))
            }
        }
        TextButton(onClick = openCategories, enabled = enabled) { Text(stringResource(R.string.finance_categories)) }
        OutlinedTextField(
            draft.comment,
            { viewModel.updateEditor(draft.copy(comment = it)) },
            label = { Text(stringResource(R.string.purchase_optional_comment)) },
            enabled = enabled,
            modifier = Modifier.fillMaxWidth(),
        )
        Button(
            onClick = viewModel::saveIncome,
            modifier = Modifier.fillMaxWidth(),
            enabled =
                enabled && state.online && !state.conflict && choices.any { it.id == draft.categoryId },
        ) {
            Text(stringResource(R.string.purchase_save))
        }
    }
    if (datePicker) {
        PurchaseDateDialog(PurchaseOptions(balance.startsOn, balance.today, emptyList(), emptyList()), draft.date, false) {
            if (it != null) viewModel.updateEditor(draft.copy(date = it))
            datePicker = false
        }
    }
}

@Composable
private fun IncomeDetails(
    income: Income,
    state: FinanceUiState,
    viewModel: FinanceViewModel,
    catalog: CategoryCatalog?,
) {
    val finance = state.finance ?: return
    var confirmation by remember { mutableStateOf<FinanceChange.Delete?>(null) }
    val enabled = state.online && !state.busy && !state.retryResult && !state.resultUnavailable && !state.conflict
    AmountSummary(
        catalog?.path(income.categoryId) ?: stringResource(R.string.finance_income),
        money(income.amount.toBigInteger()),
        Modifier.fillMaxWidth(),
        emphasized = true,
    )
    Text(formatDate(income.date))
    income.comment?.let { Text(it) }
    TextButton(onClick = { viewModel.editIncome(income) }, enabled = enabled) { Text(stringResource(R.string.purchase_edit)) }
    if (finance.balance.canManage) {
        TextButton(onClick = {
            confirmation = FinanceChange.Delete(finance.generation, income)
        }, enabled = enabled) { Text(stringResource(R.string.purchase_delete)) }
    }
    confirmation?.let { confirmed ->
        FinanceConfirm(
            R.string.finance_delete_question,
            stringResource(
                R.string.finance_delete_income,
                money(confirmed.income.amount.toBigInteger()),
                formatDate(confirmed.income.date),
            ),
            R.string.purchase_delete,
            cancel = { confirmation = null },
        ) {
            confirmation = null
            viewModel.deleteIncome(confirmed)
        }
    }
}

@Composable
private fun OpeningEditor(
    draft: OpeningDraft,
    state: FinanceUiState,
    viewModel: FinanceViewModel,
) {
    val balance = state.finance?.balance ?: return
    var confirmation by remember { mutableStateOf<Pair<OpeningDraft, Long>?>(null) }
    val amount = parseOpeningBalance(draft.amount)
    val enabled = !state.busy && !state.retryResult && !state.resultUnavailable && !state.conflict
    Text(stringResource(R.string.finance_accounting_start, formatDate(balance.startsOn)))
    OpeningBalanceField(
        draft.amount,
        viewModel::updateOpening,
        enabled = enabled,
        isError = draft.amount.isNotBlank() && amount == null,
    )
    Button(
        onClick = { if (amount != null) confirmation = draft to amount },
        enabled = enabled && state.online && !state.conflict && amount != null && amount != draft.original,
    ) { Text(stringResource(R.string.purchase_save)) }
    confirmation?.let { (original, next) ->
        FinanceConfirm(
            R.string.finance_opening_question,
            stringResource(R.string.finance_confirm_opening, money(original.original.toBigInteger()), money(next.toBigInteger())),
            R.string.finance_confirm,
            cancel = { confirmation = null },
        ) {
            confirmation = null
            viewModel.confirmOpening(original, next)
        }
    }
}

@Composable
private fun FinanceConfirm(
    title: Int,
    description: String,
    action: Int,
    cancel: () -> Unit,
    confirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = cancel,
        title = { Text(stringResource(title)) },
        text = { Text(description) },
        dismissButton = { TextButton(onClick = cancel) { Text(stringResource(R.string.purchase_cancel)) } },
        confirmButton = { TextButton(onClick = confirm) { Text(stringResource(action)) } },
    )
}

@Composable
internal fun money(amount: BigInteger): String =
    NumberFormat
        .getCurrencyInstance(LocalConfiguration.current.locales[0])
        .apply {
            currency = Currency.getInstance("RUB")
            minimumFractionDigits = 2
            maximumFractionDigits = 2
        }.format(BigDecimal(amount, 2))
