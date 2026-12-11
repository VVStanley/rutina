package app.rutina.feature.purchases.ui

import android.app.DatePickerDialog
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Tab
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.rutina.R
import app.rutina.core.ui.LabeledSelection
import app.rutina.feature.purchases.data.CategoryCatalog
import app.rutina.feature.purchases.data.Purchase
import app.rutina.feature.purchases.data.PurchaseDetails
import app.rutina.feature.purchases.data.PurchaseOption
import app.rutina.feature.purchases.data.PurchaseOptions
import java.math.BigDecimal
import java.text.NumberFormat
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Currency

@Composable
internal fun PurchaseScreen(
    viewModel: PurchaseViewModel,
    openCabinet: (() -> Unit)? = null,
    catalog: CategoryCatalog? = null,
    openCategories: (() -> Unit)? = null,
    createCategory: (() -> Unit)? = null,
    refreshCategories: (() -> Unit)? = null,
    openSetup: (() -> Unit)? = null,
    openRefund: ((Purchase, PurchaseDetails?) -> Unit)? = null,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val page = state.page
    val back: (() -> Unit)? =
        when (page) {
            PurchasePage.Home -> null
            PurchasePage.List -> viewModel::backFromList
            is PurchasePage.Form -> if (page.submitting) null else viewModel::closeForm
            is PurchasePage.Detail -> if (page.deletion is Deletion.Submitting) null else viewModel::closeDetail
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
                            PurchasePage.Home -> {
                                R.string.purchase_home
                            }

                            PurchasePage.List -> {
                                R.string.purchase_list
                            }

                            is PurchasePage.Form -> {
                                when {
                                    page.transition == PurchaseTransition.CONFIRM -> R.string.purchase_confirm_title
                                    page.transition == PurchaseTransition.UNCONFIRM -> R.string.purchase_unconfirm
                                    page.baseline == null -> R.string.purchase_new
                                    else -> R.string.purchase_edit_title
                                }
                            }

                            is PurchasePage.Detail -> {
                                R.string.purchase_detail
                            }
                        },
                    ),
                modifier = Modifier.semantics { heading() },
                style = MaterialTheme.typography.titleLarge,
            )
            if ((page == PurchasePage.Home || page == PurchasePage.List) && openCabinet != null) {
                TextButton(onClick = openCabinet) { Text(stringResource(R.string.home_cabinet)) }
            }
        }
        HorizontalDivider()
        if (state.cacheWriteFailed) {
            StatusText(R.string.purchase_cache_write_failed, Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
        }
        if (state.unavailable) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                StatusText(if (state.homeNotConfigured) R.string.purchase_home_not_configured else R.string.purchase_refresh_failed)
                val retry = if (state.homeNotConfigured) openSetup ?: viewModel::refresh else viewModel::refresh
                OutlinedButton(onClick = retry, enabled = !state.refreshing) {
                    Text(stringResource(R.string.purchase_refresh))
                }
            }
            return@Column
        }
        when (page) {
            PurchasePage.Home -> {
                PurchaseHome(state, viewModel, openCategories)
            }

            PurchasePage.List -> {
                PurchaseList(state, viewModel, openCategories, refreshCategories)
            }

            is PurchasePage.Form -> {
                PurchaseForm(page, viewModel, catalog, createCategory, refreshCategories)
            }

            is PurchasePage.Detail -> {
                val purchase = page.details?.purchase ?: state.purchases.find { it.id == page.id }
                PurchaseDetail(page, purchase, state.suspendedForm == null, viewModel, catalog, openRefund)
            }
        }
    }
}

@Composable
private fun PurchaseHome(
    state: PurchaseState,
    viewModel: PurchaseViewModel,
    openCategories: (() -> Unit)?,
) {
    Column(
        modifier = Modifier.padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (state.refreshedAt == null) {
            val message =
                when {
                    state.refreshFailed -> R.string.purchase_refresh_failed
                    else -> R.string.purchase_loading
                }
            StatusText(message)
            if (!state.refreshing && state.refreshFailed) {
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
        if (openCategories != null) CategoryLink(openCategories)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PurchaseList(
    state: PurchaseState,
    viewModel: PurchaseViewModel,
    openCategories: (() -> Unit)?,
    refreshCategories: (() -> Unit)?,
) {
    var choosingMonth by remember { mutableStateOf(false) }
    val locale = LocalConfiguration.current.locales[0]
    val purchases = state.displayedPurchases
    val stamp = state.listStamp
    if (choosingMonth && !state.showingPlans) {
        val latest = state.currentMonth ?: YearMonth.now()
        PurchaseMonthDialog(state.selectedMonth ?: latest, latest, onDismiss = { choosingMonth = false }) { month ->
            choosingMonth = false
            viewModel.selectMonth(month)
        }
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (state.suspendedForm == null) {
            item {
                Button(onClick = viewModel::openForm, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.purchase_add))
                }
            }
        }
        item {
            PrimaryTabRow(selectedTabIndex = if (state.showingPlans) 0 else 1) {
                Tab(
                    selected = state.showingPlans,
                    onClick = { viewModel.showPlans(true) },
                    text = { Text(stringResource(R.string.purchase_planned_list)) },
                )
                Tab(
                    selected = !state.showingPlans,
                    onClick = { viewModel.showPlans(false) },
                    text = { Text(stringResource(R.string.purchase_bought_list)) },
                )
            }
            if (!state.showingPlans) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(onClick = { choosingMonth = true }) {
                        Text(state.selectedMonth?.formatMonth() ?: stringResource(R.string.purchase_choose_month))
                    }
                    if (state.selectedMonth != null) {
                        TextButton(onClick = { viewModel.selectMonth(null) }) { Text(stringResource(R.string.purchase_recent_months)) }
                    }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (stamp != null) {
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
                TextButton(onClick = {
                    viewModel.refresh()
                    refreshCategories?.invoke()
                }, enabled = !state.refreshing) {
                    Text(stringResource(R.string.purchase_refresh))
                }
            }
            if (state.refreshFailed) {
                StatusText(
                    if (stamp == null) R.string.purchase_refresh_failed else R.string.purchase_refresh_failed_cached,
                )
            }
            state.notice?.let { StatusText(it.resource()) }
            if (purchases.isEmpty()) {
                Text(
                    stringResource(
                        when {
                            state.refreshing && stamp == null -> R.string.purchase_loading
                            stamp == null && !state.showingPlans && state.selectedMonth != null -> R.string.purchase_month_not_loaded
                            stamp == null -> R.string.purchase_list_unknown
                            state.showingPlans -> R.string.purchase_planned_empty
                            else -> R.string.purchase_list_empty
                        },
                    ),
                )
            }
        }
        items(purchases, key = Purchase::id) { purchase ->
            OutlinedCard(onClick = { viewModel.openDetail(purchase.id) }, modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(purchase.name, style = MaterialTheme.typography.titleMedium)
                        val date = purchase.purchasedOn ?: purchase.dueOn
                        date?.let {
                            Text(
                                if (purchase.planned) {
                                    stringResource(R.string.purchase_field_value, stringResource(R.string.purchase_due), formatDate(it))
                                } else {
                                    formatDate(it)
                                },
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                    Text(purchase.amountKopecks?.let { formatRubles(it) } ?: stringResource(R.string.purchase_price_unknown))
                }
            }
        }
        if (openCategories != null) item { CategoryLink(openCategories) }
    }
}

@Composable
private fun CategoryLink(open: () -> Unit) {
    OutlinedButton(onClick = open, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.category_title)) }
}

@Composable
private fun PurchaseMonthDialog(
    initial: YearMonth,
    latest: YearMonth,
    onDismiss: () -> Unit,
    onChoose: (YearMonth) -> Unit,
) {
    var month by remember(initial, latest) { mutableStateOf(minOf(initial, latest)) }
    val previous = stringResource(R.string.purchase_previous_month)
    val next = stringResource(R.string.purchase_next_month)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.purchase_choose_month)) },
        text = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                TextButton(
                    onClick = { month = month.minusMonths(1) },
                    enabled = month > YearMonth.of(1, 1),
                    modifier = Modifier.semantics { contentDescription = previous },
                ) { Text("‹") }
                Text(month.formatMonth())
                TextButton(
                    onClick = { month = month.plusMonths(1) },
                    enabled = month < latest,
                    modifier = Modifier.semantics { contentDescription = next },
                ) { Text("›") }
            }
        },
        confirmButton = {
            TextButton(onClick = { onChoose(month) }) { Text(stringResource(R.string.purchase_show_month)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.purchase_cancel)) } },
    )
}

@Composable
private fun YearMonth.formatMonth(): String = format(DateTimeFormatter.ofPattern("LLLL yyyy", LocalConfiguration.current.locales[0]))

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PurchaseForm(
    form: PurchasePage.Form,
    viewModel: PurchaseViewModel,
    catalog: CategoryCatalog?,
    createCategory: (() -> Unit)?,
    refreshCategories: (() -> Unit)?,
) {
    if (form.conflict != null) {
        PurchaseConflict(form, form.conflict, viewModel)
        return
    }
    val draft = form.draft
    val options = form.options
    val editable = form.editable

    Column(
        modifier = Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (form.transition == null) {
            if (form.baseline == null) {
                PrimaryTabRow(selectedTabIndex = if (draft.planned) 0 else 1) {
                    Tab(
                        selected = draft.planned,
                        enabled = editable,
                        onClick = { viewModel.selectPlanned(true) },
                        text = { Text(stringResource(R.string.purchase_planned)) },
                    )
                    Tab(
                        selected = !draft.planned,
                        enabled = editable,
                        onClick = { viewModel.selectPlanned(false) },
                        text = { Text(stringResource(R.string.purchase_bought)) },
                    )
                }
            }
            DraftField(draft.name, { value -> viewModel.edit { it.copy(name = value) } }, R.string.purchase_name, editable)
        }
        if (form.transition == PurchaseTransition.UNCONFIRM) {
            Text(draft.name, style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.purchase_unconfirm_description))
        } else {
            if (form.transition == PurchaseTransition.CONFIRM) Text(draft.name, style = MaterialTheme.typography.titleMedium)
            DraftField(
                draft.amount,
                { value -> viewModel.edit { it.copy(amount = value) } },
                if (draft.planned) R.string.purchase_price else R.string.purchase_amount,
                editable,
                KeyboardOptions(keyboardType = KeyboardType.Decimal),
            )
            val selected = if (draft.planned) draft.dueOn else draft.date
            PurchaseDate(
                selected = selected,
                enabled = editable && options != null && !form.loadingOptions,
                label = if (draft.planned) R.string.purchase_due else R.string.purchase_date,
                onOpen = viewModel::openDatePicker,
            )
            if (draft.planned && draft.dueOn != null && editable) {
                TextButton(onClick = { viewModel.edit { it.copy(dueOn = null) } }) {
                    Text(stringResource(R.string.purchase_clear_due))
                }
            }
            if (form.datePickerOpen && options != null) {
                PurchaseDateDialog(options, selected, draft.planned, viewModel::finishDateSelection)
            }
        }
        if (form.transition == null) {
            if (options != null) {
                if (catalog != null) {
                    OptionPicker(
                        label = R.string.purchase_category,
                        placeholder = R.string.purchase_choose_category,
                        options = catalog.entries.map { PurchaseOption(it.id, catalog.path(it.id) ?: it.name) },
                        selectedId = draft.categoryId,
                        enabled = editable && !form.loadingOptions,
                    ) { id -> if (id != null) viewModel.selectCategory(id, catalog) }
                } else if (refreshCategories != null) {
                    TextButton(onClick = refreshCategories, enabled = editable) { Text(stringResource(R.string.category_not_loaded)) }
                }
            }
            if (form.baseline == null && createCategory != null) {
                OutlinedButton(onClick = createCategory, enabled = editable, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.purchase_create_category))
                }
            }
            if (options != null) {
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
        }
        form.message?.let { StatusText(it.resource()) }
        if (form.loadingOptions || form.submitting) StatusText(R.string.purchase_loading)
        EarlierDrafts(form)
        when {
            form.pending != null && form.message == PurchaseMessage.UNKNOWN_RESULT -> {
                Button(onClick = viewModel::checkResult, enabled = !form.submitting, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.purchase_check_result))
                }
            }

            form.uncertain && !form.submitting -> {
                Button(onClick = viewModel::updateListFromForm, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.purchase_refresh_list))
                }
                if (form.baseline == null) {
                    TextButton(onClick = viewModel::startNewAfterUnknown, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.purchase_start_new))
                    }
                }
            }

            form.message == PurchaseMessage.EDIT_REMOVED || form.message == PurchaseMessage.GENERATION_CHANGED -> {
                Button(onClick = viewModel::createFromRemoved, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.purchase_create_from_removed))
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
                    enabled =
                        editable && options != null && !form.loadingOptions &&
                            (!form.recipientNeedsChoice || form.transition != null),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        stringResource(
                            when (form.transition) {
                                PurchaseTransition.CONFIRM -> R.string.purchase_confirm
                                PurchaseTransition.UNCONFIRM -> R.string.purchase_unconfirm
                                null -> R.string.purchase_save
                            },
                        ),
                    )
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
internal fun PurchaseDate(
    selected: LocalDate?,
    enabled: Boolean,
    label: Int,
    onOpen: () -> Unit,
) {
    val title = stringResource(label)
    OutlinedButton(
        onClick = onOpen,
        modifier = Modifier.fillMaxWidth(),
        enabled = enabled,
    ) {
        val value = selected?.let { formatDate(it) }
        Text(if (value == null) title else stringResource(R.string.purchase_field_value, title, value))
    }
}

@Composable
internal fun PurchaseDateDialog(
    options: PurchaseOptions,
    selected: LocalDate?,
    planned: Boolean,
    onFinish: (LocalDate?) -> Unit,
) {
    val context = LocalContext.current
    DisposableEffect(context, options, selected, planned) {
        val initial = selected ?: options.today
        val date = if (planned) initial else initial.coerceIn(options.accountingStartsOn, options.today)
        val zone = ZoneId.systemDefault()
        val picker =
            DatePickerDialog(
                context,
                { _, year, month, day -> onFinish(LocalDate.of(year, month + 1, day)) },
                date.year,
                date.monthValue - 1,
                date.dayOfMonth,
            )
        if (!planned) {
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
        }
        picker.setOnDismissListener { onFinish(null) }
        picker.show()
        onDispose {
            picker.setOnDismissListener(null)
            picker.dismiss()
        }
    }
}

@Composable
internal fun OptionPicker(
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
    Box {
        LabeledSelection(stringResource(label), value, enabled = enabled, expanded = expanded && enabled) { expanded = true }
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
private fun PurchaseDetail(
    page: PurchasePage.Detail,
    cached: Purchase?,
    canEdit: Boolean,
    viewModel: PurchaseViewModel,
    catalog: CategoryCatalog?,
    openRefund: ((Purchase, PurchaseDetails?) -> Unit)?,
) {
    Column(
        modifier = Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val details = page.details
        cached?.let {
            OutlinedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    PurchaseFacts(it, catalog?.path(it.category.id))
                }
            }
        }
        page.message?.let { StatusText(it.resource()) }
        if (page.loading || page.deletion is Deletion.Submitting) StatusText(R.string.purchase_loading)
        when (page.deletion) {
            Deletion.Confirm -> {
                if (details != null) {
                    AlertDialog(
                        onDismissRequest = viewModel::cancelDelete,
                        title = { Text(stringResource(R.string.purchase_delete_question)) },
                        text = { Text(stringResource(R.string.purchase_delete_description, details.purchase.name)) },
                        confirmButton = {
                            TextButton(onClick = viewModel::confirmDelete) {
                                Text(stringResource(R.string.purchase_delete), color = MaterialTheme.colorScheme.error)
                            }
                        },
                        dismissButton = {
                            TextButton(onClick = viewModel::cancelDelete) { Text(stringResource(R.string.purchase_cancel)) }
                        },
                    )
                }
            }

            is Deletion.Unknown -> {
                Button(onClick = viewModel::checkDeleteResult, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.purchase_check_result))
                }
            }

            is Deletion.Submitting -> {
                Unit
            }

            null -> {
                if (cached != null && !cached.planned && openRefund != null && !page.loading &&
                    (cached.refundId != null || (details != null && canEdit && (cached.amountKopecks ?: 0) > 0))
                ) {
                    OutlinedButton(onClick = { openRefund(cached, details) }, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(if (cached.refundId != null) R.string.refund_title else R.string.refund_add))
                    }
                }
                if (cached?.refundId != null) Text(stringResource(R.string.refund_purchase_locked))
                PurchaseDetailActions(page, hasPurchase = cached != null, canEdit = canEdit, viewModel = viewModel)
            }
        }
    }
}

@Composable
private fun PurchaseDetailActions(
    page: PurchasePage.Detail,
    hasPurchase: Boolean,
    canEdit: Boolean,
    viewModel: PurchaseViewModel,
) {
    val details = page.details
    when {
        page.loading -> {
            Unit
        }

        details != null -> {
            if (canEdit) {
                if (details.generation != null && details.purchase.refundId == null) {
                    Button(onClick = viewModel::openTransition, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(if (details.purchase.planned) R.string.purchase_mark_bought else R.string.purchase_unconfirm))
                    }
                }
                OutlinedButton(onClick = viewModel::openEdit, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.purchase_edit))
                }
            }
            if (details.canDelete) {
                OutlinedButton(onClick = viewModel::askDelete, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.purchase_delete), color = MaterialTheme.colorScheme.error)
                }
            }
        }

        page.message == PurchaseMessage.RESULT_UNAVAILABLE -> {
            OutlinedButton(onClick = viewModel::updateListAfterDelete, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.purchase_refresh_list))
            }
        }

        hasPurchase || page.message in
            setOf(
                PurchaseMessage.DETAILS_FAILED,
                PurchaseMessage.DETAILS_REFRESH_REQUIRED,
            ) -> {
            OutlinedButton(onClick = viewModel::refreshDetails, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.purchase_refresh))
            }
        }
    }
}

@Composable
private fun PurchaseConflict(
    form: PurchasePage.Form,
    conflict: EditConflict,
    viewModel: PurchaseViewModel,
) {
    Column(
        modifier = Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        StatusText(form.message?.resource() ?: R.string.purchase_edit_conflict)
        val latest = conflict.latest
        if (latest != null) {
            Text(stringResource(R.string.purchase_current), style = MaterialTheme.typography.titleMedium)
            PurchaseFacts(latest.purchase)
        }
        val currentInput = DraftReference(form.draft, form.options)
        DraftFacts(R.string.purchase_your_input, currentInput)
        EarlierDrafts(form, currentInput)
        if (conflict.failed) StatusText(R.string.purchase_current_failed)
        if (latest == null) {
            if (conflict.loading) StatusText(R.string.purchase_loading)
            Button(onClick = viewModel::viewCurrentPurchase, enabled = !conflict.loading, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.purchase_view_current))
            }
        } else {
            Button(onClick = viewModel::editCurrentPurchase, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.purchase_edit_current))
            }
            OutlinedButton(onClick = viewModel::keepCurrentPurchase, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.purchase_keep_current))
            }
        }
    }
}

@Composable
private fun EarlierDrafts(
    form: PurchasePage.Form,
    currentInput: DraftReference? = null,
) {
    form.earlierDraft?.takeUnless { it == currentInput }?.let { DraftFacts(R.string.purchase_earlier_input, it) }
    form.lastRejectedDraft?.takeUnless { it == currentInput }?.let { DraftFacts(R.string.purchase_last_rejected_input, it) }
}

@Composable
private fun PurchaseFacts(
    purchase: Purchase,
    categoryPath: String? = null,
) {
    Text(purchase.name, style = MaterialTheme.typography.headlineSmall, modifier = Modifier.semantics { heading() })
    Text(stringResource(if (purchase.planned) R.string.purchase_planned else R.string.purchase_bought))
    Fact(
        if (purchase.planned) R.string.purchase_price else R.string.purchase_actual_amount,
        purchase.amountKopecks?.let { formatRubles(it) } ?: stringResource(R.string.purchase_price_unknown),
    )
    purchase.purchasedOn?.let { Fact(R.string.purchase_date, formatDate(it)) }
    purchase.dueOn?.takeIf { purchase.planned }?.let { Fact(R.string.purchase_due, formatDate(it)) }
    Fact(R.string.purchase_category, categoryPath ?: purchase.category.name)
    Fact(R.string.purchase_recipient, purchase.recipient?.name ?: stringResource(R.string.purchase_family))
    purchase.comment?.let { Fact(R.string.purchase_comment, it) }
}

@Composable
private fun DraftFacts(
    title: Int,
    reference: DraftReference,
) {
    val draft = reference.draft
    val options = reference.options
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(title), style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
            Fact(R.string.purchase_name, draft.name)
            Fact(
                if (draft.planned) R.string.purchase_price else R.string.purchase_amount,
                draft.amount.ifBlank { stringResource(R.string.purchase_price_unknown) },
            )
            if (draft.planned) {
                draft.dueOn?.let { Fact(R.string.purchase_due, formatDate(it)) }
            } else {
                draft.date?.let { Fact(R.string.purchase_date, formatDate(it)) }
            }
            options?.categories?.find { it.id == draft.categoryId }?.let { Fact(R.string.purchase_category, it.name) }
            val recipient = options?.recipients?.find { it.id == draft.recipientId }
            Fact(R.string.purchase_recipient, recipient?.name ?: stringResource(R.string.purchase_family))
            if (draft.comment.isNotBlank()) Fact(R.string.purchase_comment, draft.comment)
        }
    }
}

@Composable
private fun Fact(
    label: Int,
    value: String,
) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(label), modifier = Modifier.weight(2f), style = MaterialTheme.typography.labelLarge)
        Text(value, modifier = Modifier.weight(3f))
    }
}

@Composable
internal fun formatDate(date: LocalDate): String =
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
private fun StatusText(
    message: Int,
    modifier: Modifier = Modifier,
) {
    Text(stringResource(message), modifier = modifier.semantics { liveRegion = LiveRegionMode.Polite })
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
        PurchaseMessage.DETAILS_FAILED -> R.string.purchase_details_failed
        PurchaseMessage.DETAILS_REFRESH_REQUIRED -> R.string.purchase_details_refresh_required
        PurchaseMessage.EDIT_CONFLICT -> R.string.purchase_edit_conflict
        PurchaseMessage.EDIT_REFRESH_REQUIRED -> R.string.purchase_edit_refresh_required
        PurchaseMessage.EDIT_REMOVED -> R.string.purchase_edit_removed
        PurchaseMessage.GENERATION_CHANGED -> R.string.purchase_generation_changed
        PurchaseMessage.PURCHASE_REMOVED -> R.string.purchase_removed
        PurchaseMessage.DELETE_CHANGED -> R.string.purchase_delete_changed
        PurchaseMessage.DELETE_FORBIDDEN -> R.string.purchase_delete_forbidden
        PurchaseMessage.ALREADY_PURCHASED -> R.string.purchase_already_bought
        PurchaseMessage.EDIT_SAVED_THEN_REMOVED -> R.string.purchase_edit_saved_then_removed
    }
