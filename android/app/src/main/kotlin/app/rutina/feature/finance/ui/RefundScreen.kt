package app.rutina.feature.finance.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.rutina.R
import app.rutina.feature.finance.data.Refund
import app.rutina.feature.purchases.data.CategoryCatalog
import app.rutina.feature.purchases.data.PurchaseOptions
import app.rutina.feature.purchases.ui.PurchaseDateDialog
import app.rutina.feature.purchases.ui.formatDate
import java.math.BigDecimal
import java.text.NumberFormat
import java.util.Currency

@Composable
internal fun RefundScreen(
    state: RefundUiState,
    viewModel: RefundViewModel,
    catalog: CategoryCatalog?,
    close: () -> Unit,
    footer: @Composable () -> Unit,
) {
    var pickingDate by remember { mutableStateOf(false) }
    var confirming by remember { mutableStateOf<Refund?>(null) }
    val refund = state.refund
    val input = state.input
    val editable = state.online && !state.busy && !state.conflict && !state.removed && state.pending == null && !state.uncertainExpired
    val title =
        when {
            input == null || state.removed -> R.string.refund_title
            refund == null && state.refundId == null -> R.string.refund_add
            else -> R.string.refund_edit
        }
    Dialog(
        onDismissRequest = { if (!state.busy) close() },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
            Column {
                Column(
                    modifier =
                        Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    FinanceHeader(title, close, enabled = !state.busy)
                    val purchase = state.purchase?.purchase
                    val categoryId = refund?.categoryId ?: purchase?.category?.id
                    val confirmedCatalog =
                        catalog?.takeIf {
                            it.cursor.generation == state.finance?.generation &&
                                it.cursor.revision >= (state.catalogRevision ?: 0)
                        }
                    val categoryName =
                        categoryId?.let { confirmedCatalog?.path(it) }
                            ?: purchase?.category?.takeIf { it.id == categoryId }?.name
                    if (state.purchaseName.isNotEmpty()) {
                        OutlinedCard(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(state.purchaseName, style = MaterialTheme.typography.titleMedium)
                                categoryName?.let {
                                    Text(stringResource(R.string.purchase_field_value, stringResource(R.string.purchase_category), it))
                                }
                                if (refund != null || purchase != null) {
                                    val recipient = if (refund != null) refund.recipientName else purchase?.recipient?.name
                                    Text(
                                        stringResource(
                                            R.string.purchase_field_value,
                                            stringResource(R.string.purchase_recipient),
                                            recipient ?: stringResource(R.string.purchase_family),
                                        ),
                                    )
                                }
                            }
                        }
                    }
                    if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    state.message?.let { Text(stringResource(it)) }
                    if (refund != null) {
                        AmountSummary(
                            stringResource(R.string.refund_title),
                            refundMoney(refund.amount),
                            Modifier.fillMaxWidth(),
                            emphasized = true,
                        )
                        Text(formatDate(refund.date), style = MaterialTheme.typography.bodyMedium)
                    }
                    if (input != null) {
                        state.limit?.let {
                            AmountSummary(stringResource(R.string.refund_maximum), refundMoney(it), Modifier.fillMaxWidth())
                        }
                        OutlinedTextField(
                            value = input.amount,
                            onValueChange = { viewModel.changeInput(input.copy(amount = it)) },
                            label = { Text(stringResource(R.string.refund_amount)) },
                            modifier = Modifier.fillMaxWidth(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                            enabled = editable,
                            singleLine = true,
                        )
                        FinanceDateField(input.date, R.string.refund_date, editable) { pickingDate = true }
                        if (editable) {
                            Button(
                                onClick = viewModel::save,
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text(stringResource(R.string.purchase_save)) }
                        }
                    }
                    val previous = state.previousInput
                    if (previous != null) {
                        Text(stringResource(R.string.refund_previous, previous.amount, formatDate(previous.date)))
                    }
                    when {
                        state.pending != null -> {
                            Button(onClick = viewModel::checkResult, enabled = !state.busy) {
                                Text(stringResource(R.string.purchase_check_result))
                            }
                        }

                        state.generationChanged -> {
                            Unit
                        }

                        state.removed -> {
                            if (state.replacementInput() != null) {
                                Button(onClick = viewModel::createReplacement) {
                                    Text(stringResource(R.string.refund_create_replacement))
                                }
                            } else if (!state.online) {
                                TextButton(onClick = { viewModel.refresh() }, enabled = !state.busy) {
                                    Text(stringResource(R.string.purchase_refresh))
                                }
                            }
                        }

                        state.conflict -> {
                            if (!state.compared) {
                                Button(onClick = { viewModel.refresh() }, enabled = !state.busy) {
                                    Text(stringResource(R.string.refund_view_latest))
                                }
                            } else {
                                TextButton(onClick = viewModel::leaveComparison) {
                                    Text(stringResource(R.string.refund_keep_latest))
                                }
                                TextButton(onClick = viewModel::edit, enabled = state.online && !state.busy) {
                                    Text(stringResource(R.string.refund_edit_latest))
                                }
                            }
                        }

                        input == null && refund != null && editable -> {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TextButton(onClick = viewModel::edit) { Text(stringResource(R.string.purchase_edit)) }
                                if (state.finance?.balance?.canManage == true) {
                                    TextButton(onClick = { confirming = refund }) { Text(stringResource(R.string.purchase_delete)) }
                                }
                            }
                        }

                        input == null && refund == null && editable && (state.limit ?: 0) > 0 -> {
                            Button(onClick = viewModel::edit) { Text(stringResource(R.string.refund_add)) }
                        }

                        !state.online || state.uncertainExpired -> {
                            TextButton(
                                onClick = { viewModel.refresh() },
                                enabled = !state.busy,
                            ) { Text(stringResource(R.string.purchase_refresh)) }
                        }
                    }
                }
                footer()
            }
        }
    }
    val earliest = state.earliest
    val today = state.today
    if (pickingDate && input != null && earliest != null && today != null && earliest <= today) {
        PurchaseDateDialog(PurchaseOptions(earliest, today, emptyList(), emptyList()), input.date, false) { selected ->
            pickingDate = false
            selected?.let { viewModel.changeInput(input.copy(date = it)) }
        }
    }
    val confirmed = confirming
    if (confirmed != null) {
        AlertDialog(
            onDismissRequest = { confirming = null },
            title = { Text(stringResource(R.string.refund_delete_question)) },
            text = { Text(stringResource(R.string.refund_delete_description, refundMoney(confirmed.amount), formatDate(confirmed.date))) },
            confirmButton = {
                TextButton(onClick = {
                    confirming = null
                    viewModel.delete(confirmed)
                }) {
                    Text(stringResource(R.string.purchase_delete))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirming = null }) { Text(stringResource(R.string.purchase_cancel)) }
            },
        )
    }
}

internal fun refundMoney(amount: Long): String =
    NumberFormat.getCurrencyInstance().apply { currency = Currency.getInstance("RUB") }.format(BigDecimal.valueOf(amount, 2))
