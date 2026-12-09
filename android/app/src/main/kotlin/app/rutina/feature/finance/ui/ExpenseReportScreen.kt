package app.rutina.feature.finance.ui

import android.app.DatePickerDialog
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.rutina.R
import app.rutina.feature.finance.data.ExpenseFilter
import app.rutina.feature.purchases.data.PurchaseOption
import app.rutina.feature.purchases.ui.OptionPicker
import app.rutina.feature.purchases.ui.formatDate
import java.text.DateFormat
import java.time.LocalDate
import java.time.Month
import java.time.format.TextStyle
import java.util.Date
import java.util.TimeZone

private const val FAMILY_RECIPIENT = 0L

@Composable
internal fun ExpenseReportScreen(
    state: ExpenseReportUiState,
    timeZone: String?,
    updateSelection: (ExpenseReportSelection) -> Unit,
    updateFilter: (ExpenseFilter) -> Unit,
    refresh: () -> Unit,
    close: () -> Unit,
) {
    BackHandler(onBack = close)
    val locale = LocalConfiguration.current.locales[0]
    val catalog = state.catalog
    val categories = catalog?.entries.orEmpty()
    val filter = state.filter
    val source = state.source
    val report = remember(source, filter) { source?.calculate(filter) }
    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item {
            TextButton(onClick = close) { Text(stringResource(R.string.purchase_back)) }
            Text(stringResource(R.string.report_title), style = MaterialTheme.typography.titleLarge)
            OutlinedButton(onClick = refresh, enabled = !state.loading && state.selection.period() != null) {
                Text(stringResource(R.string.report_refresh))
            }
        }
        item { ExpensePeriodFields(state.selection, updateSelection) }
        item {
            OptionPicker(
                R.string.report_category,
                R.string.report_all_categories,
                categories.filter { it.parentId == null }.map { PurchaseOption(it.id, it.name) },
                filter.category,
                enabled = catalog != null,
                emptyOption = R.string.report_all_categories,
            ) { id ->
                val subcategory =
                    filter.subcategory.takeIf {
                        id == null ||
                            categories.any { it.id == filter.subcategory && it.parentId == id }
                    }
                updateFilter(filter.copy(category = id, subcategory = subcategory))
            }
            OptionPicker(
                R.string.report_subcategory,
                R.string.report_all_subcategories,
                categories.filter { it.parentId != null && (filter.category == null || it.parentId == filter.category) }.map {
                    PurchaseOption(it.id, catalog?.path(it.id) ?: it.name)
                },
                filter.subcategory,
                enabled = catalog != null,
                emptyOption = R.string.report_all_subcategories,
            ) { updateFilter(filter.copy(subcategory = it)) }
            val family = PurchaseOption(FAMILY_RECIPIENT, stringResource(R.string.report_family))
            OptionPicker(
                R.string.report_recipient,
                R.string.report_all_recipients,
                listOf(family) + state.cards.map { PurchaseOption(it.id, it.name) },
                if (filter.family) FAMILY_RECIPIENT else filter.recipient,
                enabled = true,
                emptyOption = R.string.report_all_recipients,
            ) { updateFilter(filter.copy(recipient = it.takeUnless { id -> id == FAMILY_RECIPIENT }, family = it == FAMILY_RECIPIENT)) }
        }
        item {
            if (state.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            when {
                state.selection.period() == null -> {
                    ReportStatus(R.string.report_invalid_period)
                }

                source == null && !state.loading -> {
                    ReportStatus(R.string.report_need_connection)
                }

                source != null && report != null -> {
                    if (state.refreshFailed) ReportStatus(R.string.purchase_refresh_failed)
                    val stamp = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, locale)
                    (timeZone ?: source.homeTimeZone?.id)?.let { stamp.timeZone = TimeZone.getTimeZone(it) }
                    Text(stringResource(R.string.purchase_updated, stamp.format(Date.from(source.refreshedAt))))
                    Text(stringResource(R.string.report_total), style = MaterialTheme.typography.titleMedium)
                    Text(money(report.total), style = MaterialTheme.typography.headlineSmall)
                    if (report.refunded.signum() > 0) Text(stringResource(R.string.report_refunded, money(report.refunded)))
                    if (report.groups.isEmpty()) {
                        ReportStatus(R.string.report_empty)
                    } else {
                        Text(stringResource(R.string.report_breakdown), style = MaterialTheme.typography.titleMedium)
                    }
                }
            }
        }
        items(report?.groups.orEmpty(), key = { it.categoryId }) { group ->
            val label = catalog?.path(group.categoryId) ?: stringResource(R.string.report_category)
            Text(stringResource(R.string.report_group, label, money(group.amount)))
        }
    }
}

@Composable
private fun ReportStatus(label: Int) {
    Text(stringResource(label), modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
}

@Composable
private fun ExpensePeriodFields(
    selection: ExpenseReportSelection,
    update: (ExpenseReportSelection) -> Unit,
) {
    val locale = LocalConfiguration.current.locales[0]
    val modes =
        ExpensePeriodMode.entries.map { mode ->
            val label =
                when (mode) {
                    ExpensePeriodMode.MONTH -> R.string.report_month
                    ExpensePeriodMode.YEAR -> R.string.report_year
                    ExpensePeriodMode.RANGE -> R.string.report_range
                }
            PurchaseOption(mode.ordinal.toLong(), stringResource(label))
        }
    OptionPicker(R.string.report_period, R.string.report_month, modes, selection.mode.ordinal.toLong(), enabled = true) { id ->
        if (id != null) update(selection.copy(mode = ExpensePeriodMode.entries[id.toInt()]))
    }
    if (selection.mode == ExpensePeriodMode.RANGE) {
        ReportDate(R.string.report_first_date, selection.first) { update(selection.copy(first = it)) }
        ReportDate(R.string.report_last_date, selection.last) { update(selection.copy(last = it)) }
    } else {
        if (selection.mode == ExpensePeriodMode.MONTH) {
            val months = Month.values().map { PurchaseOption(it.value.toLong(), it.getDisplayName(TextStyle.FULL_STANDALONE, locale)) }
            OptionPicker(R.string.report_month, R.string.report_month, months, selection.month.value.toLong(), enabled = true) { id ->
                if (id != null) update(selection.copy(month = Month.of(id.toInt())))
            }
        }
        OutlinedTextField(
            value = selection.year,
            onValueChange = { text -> if (text.length <= 4 && text.all { it in '0'..'9' }) update(selection.copy(year = text)) },
            label = { Text(stringResource(R.string.report_year)) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun ReportDate(
    label: Int,
    date: LocalDate,
    select: (LocalDate) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    OutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.purchase_field_value, stringResource(label), formatDate(date)))
    }
    if (open) {
        val context = LocalContext.current
        DisposableEffect(context, date) {
            val picker =
                DatePickerDialog(
                    context,
                    { _, year, month, day -> select(LocalDate.of(year, month + 1, day)) },
                    date.year,
                    date.monthValue - 1,
                    date.dayOfMonth,
                )
            picker.setOnDismissListener { open = false }
            picker.show()
            onDispose {
                picker.setOnDismissListener(null)
                picker.dismiss()
            }
        }
    }
}
