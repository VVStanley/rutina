package app.rutina.feature.purchases.ui

import android.app.DatePickerDialog
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.rutina.R
import app.rutina.feature.purchases.data.Purchase
import app.rutina.feature.purchases.data.PurchaseOption
import app.rutina.feature.purchases.data.PurchaseOptions
import java.math.BigDecimal
import java.text.NumberFormat
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Currency

@Composable
internal fun PurchaseScreen(viewModel: PurchaseViewModel) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val page = state.page
    val back: (() -> Unit)? =
        when (page) {
            PurchasePage.Home -> null
            PurchasePage.List -> viewModel::backFromList
            is PurchasePage.Form -> if (page.submitting) null else viewModel::closeForm
            is PurchasePage.Detail -> viewModel::closeDetail
        }
    BackHandler(enabled = page != PurchasePage.Home) { back?.invoke() }

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (back != null) {
                TextButton(onClick = back) { Text(stringResource(R.string.purchase_back)) }
            }
            Text(
                text =
                    stringResource(
                        when (page) {
                            PurchasePage.Home -> R.string.purchase_home
                            PurchasePage.List -> R.string.purchase_list
                            is PurchasePage.Form -> R.string.purchase_new
                            is PurchasePage.Detail -> R.string.purchase_detail
                        },
                    ),
                modifier = Modifier.semantics { heading() },
                style = MaterialTheme.typography.titleLarge,
            )
        }
        HorizontalDivider()
        when (page) {
            PurchasePage.Home -> {
                PurchaseHome(state, viewModel)
            }

            PurchasePage.List -> {
                PurchaseList(state, viewModel)
            }

            is PurchasePage.Form -> {
                PurchaseForm(page, viewModel)
            }

            is PurchasePage.Detail -> {
                val purchase = state.purchases.find { it.id == page.id }
                if (purchase != null) PurchaseDetail(purchase)
            }
        }
    }
}

@Composable
private fun PurchaseHome(
    state: PurchaseState,
    viewModel: PurchaseViewModel,
) {
    Column(
        modifier = Modifier.padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (state.refreshedAt == null) {
            val message =
                when {
                    state.homeNotConfigured -> R.string.purchase_home_not_configured
                    state.refreshFailed -> R.string.purchase_refresh_failed
                    else -> R.string.purchase_loading
                }
            StatusText(message)
            if (!state.refreshing && (state.homeNotConfigured || state.refreshFailed)) {
                OutlinedButton(onClick = viewModel::refresh) {
                    Text(stringResource(R.string.purchase_refresh))
                }
            }
        } else {
            Button(onClick = viewModel::openForm, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.purchase_add))
            }
            OutlinedButton(onClick = viewModel::openList, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.purchase_list))
            }
        }
    }
}

@Composable
private fun PurchaseList(
    state: PurchaseState,
    viewModel: PurchaseViewModel,
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val stamp = state.refreshedAt
                if (stamp != null) {
                    val locale = LocalConfiguration.current.locales[0]
                    val formatted =
                        DateTimeFormatter
                            .ofLocalizedDateTime(FormatStyle.SHORT)
                            .withLocale(locale)
                            .withZone(ZoneId.systemDefault())
                            .format(stamp)
                    Text(
                        text = stringResource(R.string.purchase_updated, formatted),
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                TextButton(onClick = viewModel::refresh, enabled = !state.refreshing) {
                    Text(stringResource(R.string.purchase_refresh))
                }
            }
            if (state.refreshFailed) {
                StatusText(
                    if (state.refreshedAt == null) R.string.purchase_refresh_failed else R.string.purchase_refresh_failed_cached,
                )
            }
            if (state.cacheWriteFailed) StatusText(R.string.purchase_cache_write_failed)
            if (state.homeNotConfigured) {
                StatusText(R.string.purchase_home_not_configured)
            } else {
                Text(
                    stringResource(R.string.purchase_bought_list),
                    modifier = Modifier.semantics { heading() },
                    style = MaterialTheme.typography.titleMedium,
                )
                if (state.purchases.isEmpty()) {
                    Text(
                        stringResource(
                            when {
                                state.refreshing && state.refreshedAt == null -> R.string.purchase_loading
                                state.refreshedAt == null -> R.string.purchase_list_unknown
                                else -> R.string.purchase_list_empty
                            },
                        ),
                    )
                }
            }
        }
        items(state.purchases, key = Purchase::id) { purchase ->
            Row(
                modifier = Modifier.fillMaxWidth().clickable { viewModel.openDetail(purchase.id) }.padding(vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(purchase.name, style = MaterialTheme.typography.titleMedium)
                    Text(formatDate(purchase.purchasedOn), style = MaterialTheme.typography.bodySmall)
                }
                Text(formatRubles(purchase.amountKopecks))
            }
            HorizontalDivider()
        }
        if (!state.homeNotConfigured && state.suspendedForm == null) {
            item {
                Button(onClick = viewModel::openForm, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.purchase_add))
                }
            }
        }
    }
}

@Composable
private fun PurchaseForm(
    form: PurchasePage.Form,
    viewModel: PurchaseViewModel,
) {
    val draft = form.draft
    val options = form.options
    val editable = !form.submitting && !form.uncertain

    Column(
        modifier = Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        DraftField(draft.name, { value -> viewModel.edit { it.copy(name = value) } }, R.string.purchase_name, editable)
        DraftField(
            draft.amount,
            { value -> viewModel.edit { it.copy(amount = value) } },
            R.string.purchase_amount,
            editable,
            KeyboardOptions(keyboardType = KeyboardType.Decimal),
        )
        PurchaseDate(
            selected = draft.date,
            enabled = editable && options != null && !form.loadingOptions,
            onOpen = viewModel::openDatePicker,
        )
        if (form.datePickerOpen && options != null) {
            PurchaseDateDialog(options, draft.date, viewModel::finishDateSelection)
        }
        if (options != null) {
            OptionPicker(
                label = R.string.purchase_category,
                placeholder = R.string.purchase_choose_category,
                options = options.categories,
                selectedId = draft.categoryId,
                enabled = editable && !form.loadingOptions,
            ) { id -> viewModel.edit { it.copy(categoryId = id) } }
            OptionPicker(
                label = R.string.purchase_recipient,
                placeholder = if (form.recipientNeedsChoice) R.string.purchase_choose_recipient else R.string.purchase_family,
                options = options.recipients,
                selectedId = draft.recipientId,
                enabled = editable && !form.loadingOptions,
                emptyOption = R.string.purchase_family,
                onSelect = viewModel::selectRecipient,
            )
        }
        DraftField(
            draft.comment,
            { value -> viewModel.edit { it.copy(comment = value) } },
            R.string.purchase_optional_comment,
            editable,
            singleLine = false,
        )
        form.message?.let { StatusText(it.resource()) }
        if (form.loadingOptions || form.submitting) StatusText(R.string.purchase_loading)
        when {
            form.pending != null -> {
                Button(onClick = viewModel::checkResult, enabled = !form.submitting, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.purchase_check_result))
                }
            }

            form.uncertain -> {
                Button(onClick = viewModel::updateListFromForm, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.purchase_refresh_list))
                }
                TextButton(onClick = viewModel::startNewAfterUnknown, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.purchase_start_new))
                }
            }

            options == null && !form.loadingOptions -> {
                OutlinedButton(onClick = viewModel::refreshOptions, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.purchase_refresh))
                }
            }

            else -> {
                Button(
                    onClick = viewModel::save,
                    enabled = editable && options != null && !form.loadingOptions && !form.recipientNeedsChoice,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.purchase_save))
                }
            }
        }
    }
}

@Composable
private fun DraftField(
    value: String,
    onChange: (String) -> Unit,
    label: Int,
    enabled: Boolean,
    keyboard: KeyboardOptions = KeyboardOptions.Default,
    singleLine: Boolean = true,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(stringResource(label)) },
        enabled = enabled,
        singleLine = singleLine,
        keyboardOptions = keyboard,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun PurchaseDate(
    selected: LocalDate?,
    enabled: Boolean,
    onOpen: () -> Unit,
) {
    val label = stringResource(R.string.purchase_date)
    OutlinedButton(
        onClick = onOpen,
        modifier = Modifier.fillMaxWidth(),
        enabled = enabled,
    ) {
        val value = selected?.let { formatDate(it) }
        Text(if (value == null) label else stringResource(R.string.purchase_field_value, label, value))
    }
}

@Composable
private fun PurchaseDateDialog(
    options: PurchaseOptions,
    selected: LocalDate?,
    onFinish: (LocalDate?) -> Unit,
) {
    val context = LocalContext.current
    DisposableEffect(context, options, selected) {
        val date = (selected ?: options.today).coerceIn(options.accountingStartsOn, options.today)
        val zone = ZoneId.systemDefault()
        val picker =
            DatePickerDialog(
                context,
                { _, year, month, day -> onFinish(LocalDate.of(year, month + 1, day)) },
                date.year,
                date.monthValue - 1,
                date.dayOfMonth,
            )
        picker.datePicker.minDate =
            options.accountingStartsOn
                .atStartOfDay(zone)
                .toInstant()
                .toEpochMilli()
        picker.datePicker.maxDate =
            options.today
                .atStartOfDay(zone)
                .toInstant()
                .toEpochMilli()
        picker.setOnDismissListener { onFinish(null) }
        picker.show()
        onDispose {
            picker.setOnDismissListener(null)
            picker.dismiss()
        }
    }
}

@Composable
private fun OptionPicker(
    label: Int,
    placeholder: Int,
    options: List<PurchaseOption>,
    selectedId: Long?,
    enabled: Boolean,
    emptyOption: Int? = null,
    onSelect: (Long?) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val value = options.find { it.id == selectedId }?.name ?: stringResource(placeholder)
    Column {
        OutlinedButton(onClick = { expanded = true }, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.purchase_field_value, stringResource(label), value))
        }
        DropdownMenu(expanded = expanded && enabled, onDismissRequest = { expanded = false }) {
            if (emptyOption != null) {
                DropdownMenuItem(
                    text = { Text(stringResource(emptyOption)) },
                    onClick = {
                        expanded = false
                        onSelect(null)
                    },
                )
            }
            for (option in options) {
                DropdownMenuItem(
                    text = { Text(option.name) },
                    onClick = {
                        expanded = false
                        onSelect(option.id)
                    },
                )
            }
        }
    }
}

@Composable
private fun PurchaseDetail(purchase: Purchase) {
    Column(
        modifier = Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(purchase.name, style = MaterialTheme.typography.headlineSmall, modifier = Modifier.semantics { heading() })
        Text(stringResource(R.string.purchase_bought))
        Fact(R.string.purchase_actual_amount, formatRubles(purchase.amountKopecks))
        Fact(R.string.purchase_date, formatDate(purchase.purchasedOn))
        Fact(R.string.purchase_category, purchase.category.name)
        Fact(R.string.purchase_recipient, purchase.recipient?.name ?: stringResource(R.string.purchase_family))
        val comment = purchase.comment
        if (comment != null) Fact(R.string.purchase_comment, comment)
    }
}

@Composable
private fun Fact(
    label: Int,
    value: String,
) {
    Column {
        Text(stringResource(label), style = MaterialTheme.typography.labelMedium)
        Text(value)
    }
}

@Composable
private fun formatDate(date: LocalDate): String =
    DateTimeFormatter
        .ofLocalizedDate(FormatStyle.MEDIUM)
        .withLocale(LocalConfiguration.current.locales[0])
        .format(date)

@Composable
private fun formatRubles(kopecks: Long): String =
    NumberFormat
        .getCurrencyInstance(LocalConfiguration.current.locales[0])
        .apply {
            currency = Currency.getInstance("RUB")
            minimumFractionDigits = 2
            maximumFractionDigits = 2
        }.format(BigDecimal.valueOf(kopecks, 2))

@Composable
private fun StatusText(message: Int) {
    Text(stringResource(message), modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
}

private fun PurchaseMessage.resource(): Int =
    when (this) {
        PurchaseMessage.OPTIONS_FAILED -> R.string.purchase_options_failed
        PurchaseMessage.CONNECTION_FAILED -> R.string.purchase_connection_failed
        PurchaseMessage.HOME_NOT_CONFIGURED -> R.string.purchase_home_not_configured
        PurchaseMessage.NAME_REQUIRED -> R.string.purchase_name_required
        PurchaseMessage.AMOUNT_INVALID -> R.string.purchase_amount_invalid
        PurchaseMessage.DATE_INVALID -> R.string.purchase_date_invalid
        PurchaseMessage.CATEGORY_REQUIRED -> R.string.purchase_category_required
        PurchaseMessage.CATEGORY_UNAVAILABLE -> R.string.purchase_category_unavailable
        PurchaseMessage.RECIPIENT_UNAVAILABLE -> R.string.purchase_recipient_unavailable
        PurchaseMessage.SAVE_REJECTED -> R.string.purchase_save_rejected
        PurchaseMessage.UNKNOWN_RESULT -> R.string.purchase_unknown
        PurchaseMessage.RESULT_UNAVAILABLE -> R.string.purchase_result_unavailable
    }
