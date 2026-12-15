package app.rutina.feature.tasks.ui

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.text.format.DateFormat
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import app.rutina.R
import app.rutina.core.ui.LabeledSelection
import app.rutina.core.ui.MonthDialog
import app.rutina.core.ui.formatMonth
import app.rutina.feature.home.data.FamilyCard
import app.rutina.feature.tasks.data.TaskChange
import app.rutina.feature.tasks.data.TaskFields
import app.rutina.feature.tasks.data.TaskPriority
import app.rutina.feature.tasks.data.TaskRecord
import app.rutina.feature.tasks.data.TaskRepeat
import java.time.LocalDate
import java.time.LocalTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

@Composable
internal fun TaskScreen(
    state: TaskScreenState,
    viewModel: TaskViewModel,
    cards: List<FamilyCard>,
    canDelete: Boolean,
    linkedPurchases: @Composable (TaskRecord, Boolean) -> Unit = { _, _ -> },
    fromCalendar: Boolean = false,
    goHome: () -> Unit,
) {
    val back = {
        if (fromCalendar && state.editor == null && state.pending == null && !state.saving) {
            viewModel.close()
            goHome()
        } else if (!viewModel.closeLayer()) {
            goHome()
        }
    }
    BackHandler(onBack = back)
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (state.editor != null || state.selected != null || fromCalendar) {
                TextButton(onClick = back, enabled = !state.saving) { Text(stringResource(R.string.task_back)) }
            }
            val title =
                when {
                    state.editor?.original != null -> R.string.task_edit_title
                    state.editor != null -> R.string.task_new_title
                    state.selected != null -> R.string.task_detail
                    else -> R.string.task_title
                }
            Text(stringResource(title), style = MaterialTheme.typography.titleLarge)
        }
        if (state.loading || state.saving) LinearProgressIndicator(Modifier.fillMaxWidth())
        state.notice?.takeUnless { it == TaskNotice.REPEAT_DATE_REQUIRED }?.let {
            val color =
                if (it == TaskNotice.ALREADY_COMPLETED) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error
            Text(stringResource(it.label()), color = color, modifier = Modifier.padding(4.dp))
        }
        if (!state.online && !state.loading && state.list != null) Text(stringResource(R.string.task_offline))
        if (state.pending != null) {
            TextButton(onClick = viewModel::retry, enabled = !state.loading && !state.saving) {
                Text(stringResource(R.string.purchase_check_result))
            }
        }
        if (state.conflicted != null && state.comparison == null) {
            TextButton(onClick = viewModel::viewLatest, enabled = !state.loading && !state.saving) {
                Text(stringResource(R.string.task_view_latest))
            }
        }
        if (state.notice == TaskNotice.RESULT_UNAVAILABLE) {
            TextButton(onClick = viewModel::refresh, enabled = !state.loading && !state.saving) {
                Text(stringResource(R.string.purchase_refresh))
            }
        }
        when {
            state.comparison != null -> TaskCompare(state.comparison, cards, viewModel::resolveConflict)
            state.editor != null -> TaskForm(state, cards, viewModel)
            state.selected != null -> TaskDetails(state.selected, state, canDelete, viewModel, linkedPurchases)
            else -> TaskListView(state, viewModel)
        }
    }
}

@Composable
private fun TaskListView(
    state: TaskScreenState,
    viewModel: TaskViewModel,
) {
    var choosingMonth by remember { mutableStateOf(false) }
    val list = state.list
    val today = viewModel.today()
    if (choosingMonth) {
        val latest = YearMonth.from(today)
        MonthDialog(state.month ?: latest, latest, { choosingMonth = false }) {
            choosingMonth = false
            viewModel.selectMonth(it)
        }
    }
    LazyColumn(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            val colors =
                FilterChipDefaults.filterChipColors(
                    selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                    selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
                )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    !state.completed,
                    { viewModel.selectTab(false) },
                    { Text(stringResource(R.string.task_pending)) },
                    colors = colors,
                )
                FilterChip(
                    state.completed,
                    { viewModel.selectTab(true) },
                    { Text(stringResource(R.string.task_completed)) },
                    colors = colors,
                )
            }
        }
        item {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                list?.let {
                    val time = java.util.Date.from(it.updatedAt)
                    val context = LocalContext.current
                    val stamp = DateFormat.getDateFormat(context).format(time) + " " + DateFormat.getTimeFormat(context).format(time)
                    Text(stringResource(R.string.task_updated, stamp), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                }
                TextButton(onClick = viewModel::refresh, enabled = !state.loading) { Text(stringResource(R.string.purchase_refresh)) }
            }
        }
        if (state.completed) {
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { choosingMonth = true }) {
                        Text(state.month?.formatMonth() ?: stringResource(R.string.purchase_choose_month))
                    }
                    if (state.month != null) {
                        TextButton(onClick = { viewModel.selectMonth(null) }) { Text(stringResource(R.string.purchase_recent_months)) }
                    }
                }
            }
        }
        val visible = if (state.completed) list?.completed.orEmpty() else list?.pending.orEmpty()
        when {
            list == null || (state.completed && !list.completedCovered) -> {
                if (!state.loading) item { Text(stringResource(R.string.task_not_loaded)) }
            }

            visible.isEmpty() -> {
                item { Text(stringResource(R.string.task_empty)) }
            }

            state.completed -> {
                items(visible, key = TaskRecord::id) { TaskRow(it, today, viewModel::openDetails) }
            }

            else -> {
                val dated = visible.filter { it.fields.plannedOn != null }
                val undated = visible.filter { it.fields.plannedOn == null }
                if (dated.isNotEmpty()) item { SectionLabel(R.string.task_dated) }
                items(dated, key = TaskRecord::id) { TaskRow(it, today, viewModel::openDetails) }
                if (undated.isNotEmpty()) item { SectionLabel(R.string.task_undated) }
                items(undated, key = TaskRecord::id) { TaskRow(it, today, viewModel::openDetails) }
            }
        }
        item {
            Button(viewModel::startNew, modifier = Modifier.fillMaxWidth(), enabled = state.online && !state.loading) {
                Text(stringResource(R.string.task_add))
            }
        }
    }
}

@Composable
private fun SectionLabel(label: Int) {
    Text(stringResource(label), style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp))
}

@Composable
private fun TaskRow(
    task: TaskRecord,
    today: LocalDate,
    open: (TaskRecord) -> Unit,
) {
    val fields = task.fields
    val planned = plannedLabel(fields)
    val recipient = task.recipientName ?: stringResource(R.string.purchase_family)
    val completed = task.completedOn
    val whenText =
        when {
            completed != null -> stringResource(R.string.task_completed_on, completed.localLabel())
            planned != null && fields.plannedOn != null && fields.plannedOn < today -> stringResource(R.string.task_planned_past, planned)
            else -> planned
        }
    val repeat = fields.repeat?.let { stringResource(it.label()) }
    val priority = fields.priority
    val dotColor =
        when (priority) {
            TaskPriority.MINIMAL -> null
            TaskPriority.MEDIUM -> Color(0xFFFFCF31)
            TaskPriority.HIGH -> Color(0xFFD62828)
        }.takeIf { completed == null }
    val dotLabel = if (dotColor != null) stringResource(priority.label()) else null
    OutlinedCard(
        onClick = { open(task) },
        modifier = Modifier.fillMaxWidth().semantics { if (dotLabel != null) stateDescription = dotLabel },
    ) {
        Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(fields.name, style = MaterialTheme.typography.titleMedium)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (dotColor != null) Box(Modifier.size(10.dp).background(dotColor, CircleShape))
                    Text(
                        listOfNotNull(whenText, recipient, repeat).joinToString(" · "),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Text("›", style = MaterialTheme.typography.titleLarge)
        }
    }
}

@Composable
private fun TaskDetails(
    task: TaskRecord,
    state: TaskScreenState,
    canDelete: Boolean,
    viewModel: TaskViewModel,
    linkedPurchases: @Composable (TaskRecord, Boolean) -> Unit,
) {
    var confirmDelete by remember(task.id) { mutableStateOf(false) }
    val enabled =
        state.online && !state.loading && !state.saving && state.pending == null && state.conflicted == null &&
            state.notice != TaskNotice.RESULT_UNAVAILABLE
    val today = viewModel.today()
    val context = LocalContext.current
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        TaskFacts(task)
        linkedPurchases(task, enabled)
        state.previousEntry?.let {
            SectionLabel(R.string.task_entered_version)
            EnteredTask(it.change, task, emptyList())
        }
        if (task.completedOn == null) {
            Button(
                onClick = { showTaskDate(context, today, today, viewModel::complete) },
                modifier = Modifier.fillMaxWidth(),
                enabled = enabled,
            ) {
                Text(stringResource(R.string.task_complete))
            }
        } else {
            OutlinedButton(
                onClick = { showTaskDate(context, task.completedOn, today, viewModel::complete) },
                modifier = Modifier.fillMaxWidth(),
                enabled = enabled,
            ) { Text(stringResource(R.string.task_edit_completion_date)) }
            OutlinedButton(viewModel::uncomplete, modifier = Modifier.fillMaxWidth(), enabled = enabled) {
                Text(stringResource(R.string.task_uncomplete))
            }
        }
        OutlinedButton(viewModel::startEdit, modifier = Modifier.fillMaxWidth(), enabled = enabled) {
            Text(stringResource(R.string.purchase_edit))
        }
        if (canDelete) {
            TextButton(onClick = { confirmDelete = true }, enabled = enabled) {
                Text(stringResource(R.string.purchase_delete), color = if (enabled) MaterialTheme.colorScheme.error else Color.Unspecified)
            }
        }
    }
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(stringResource(R.string.task_delete_question)) },
            text = { Text(stringResource(R.string.task_delete_description, task.fields.name)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    viewModel.delete()
                }) {
                    Text(stringResource(R.string.purchase_delete), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text(stringResource(R.string.purchase_cancel)) } },
        )
    }
}

@Composable
private fun TaskFacts(task: TaskRecord) {
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(task.fields.name, style = MaterialTheme.typography.titleLarge)
            Text(stringResource(if (task.completedOn == null) R.string.task_pending else R.string.task_done))
            Text(
                stringResource(
                    R.string.purchase_field_value,
                    stringResource(R.string.task_plan_date),
                    plannedLabel(task.fields) ?: stringResource(R.string.task_undated),
                ),
            )
            Text(
                stringResource(
                    R.string.purchase_field_value,
                    stringResource(R.string.task_recipient),
                    task.recipientName ?: stringResource(R.string.purchase_family),
                ),
            )
            task.completedOn?.let { Text(stringResource(R.string.task_completed_on, it.localLabel())) }
            task.fields.repeat?.let {
                Text(
                    stringResource(
                        R.string.purchase_field_value,
                        stringResource(R.string.task_repeat),
                        stringResource(it.label()),
                    ),
                )
            }
            if (task.fields.comment.isNotBlank()) Text(task.fields.comment)
        }
    }
}

@Composable
private fun TaskForm(
    state: TaskScreenState,
    cards: List<FamilyCard>,
    viewModel: TaskViewModel,
) {
    val editor = state.editor ?: return
    val needsCopy = state.notice == TaskNotice.REMOVED || state.notice == TaskNotice.RESULT_UNAVAILABLE
    val fields = editor.draft
    val enabled =
        !state.saving && state.pending == null && state.conflicted == null &&
            state.list?.generation == editor.generation
    val context = LocalContext.current
    val dateLabel =
        stringResource(
            if (editor.original == null && fields.repeat != null) R.string.task_first_date else R.string.task_plan_date,
        )
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedTextField(
            value = fields.name,
            onValueChange = { viewModel.changeDraft(fields.copy(name = it)) },
            modifier = Modifier.fillMaxWidth(),
            enabled = enabled,
            singleLine = true,
            label = { Text(stringResource(R.string.purchase_name)) },
        )
        LabeledSelection(
            if (fields.repeat != null) stringResource(R.string.task_required_field, dateLabel) else dateLabel,
            fields.plannedOn?.localLabel() ?: stringResource(R.string.task_undated),
            enabled = enabled,
            dropdown = false,
        ) { showTaskDate(context, fields.plannedOn ?: viewModel.today(), null) { viewModel.changeDraft(fields.copy(plannedOn = it)) } }
        if (state.notice == TaskNotice.REPEAT_DATE_REQUIRED) {
            Text(stringResource(R.string.task_repeat_date_required), color = MaterialTheme.colorScheme.error)
        }
        if (fields.plannedOn != null) {
            ButtonRow(
                first = stringResource(R.string.task_clear_date),
                second = fields.plannedAt?.localLabel() ?: stringResource(R.string.task_set_time),
                enabled = enabled,
                onFirst = { viewModel.changeDraft(fields.copy(plannedOn = null, plannedAt = null)) },
                onSecond = {
                    val initial = fields.plannedAt ?: LocalTime.of(12, 0)
                    TimePickerDialog(
                        context,
                        { _, hour, minute -> viewModel.changeDraft(fields.copy(plannedAt = LocalTime.of(hour, minute))) },
                        initial.hour,
                        initial.minute,
                        DateFormat.is24HourFormat(context),
                    ).show()
                },
            )
            if (fields.plannedAt !=
                null
            ) {
                TextButton(onClick = { viewModel.changeDraft(fields.copy(plannedAt = null)) }, enabled = enabled) {
                    Text(stringResource(R.string.task_clear_time))
                }
            }
        }
        val family = stringResource(R.string.purchase_family)
        val recipient = cards.firstOrNull { it.id == fields.recipientId }?.name
        val originalName = editor.original?.takeIf { it.fields.recipientId == fields.recipientId }?.recipientName
        TaskSelection(
            R.string.task_recipient,
            recipient ?: originalName ?: if (fields.recipientId == null) family else stringResource(R.string.task_recipient_missing),
            listOf<Pair<Long?, String>>(null to family) + cards.map { it.id to it.name },
            enabled,
        ) { viewModel.changeDraft(fields.copy(recipientId = it)) }
        TaskSelection(
            R.string.task_priority,
            stringResource(fields.priority.label()),
            TaskPriority.entries.map { it to stringResource(it.label()) },
            enabled,
        ) { viewModel.changeDraft(fields.copy(priority = it)) }
        TaskSelection(
            R.string.task_repeat,
            stringResource(fields.repeat.label()),
            listOf<Pair<TaskRepeat?, String>>(null to stringResource(R.string.task_repeat_none)) +
                TaskRepeat.entries.map { it to stringResource(it.label()) },
            enabled && editor.original?.completedOn == null,
        ) { viewModel.changeDraft(fields.copy(repeat = it)) }
        if (fields.repeat != null && editor.original?.completedOn == null) {
            Text(stringResource(R.string.task_repeat_explanation), style = MaterialTheme.typography.bodySmall)
        }
        OutlinedTextField(
            value = fields.comment,
            onValueChange = { viewModel.changeDraft(fields.copy(comment = it)) },
            modifier = Modifier.fillMaxWidth(),
            enabled = enabled,
            label = { Text(stringResource(R.string.purchase_comment)) },
        )
        if (needsCopy) {
            Button(viewModel::copyToNew, modifier = Modifier.fillMaxWidth(), enabled = state.online && !state.loading) {
                Text(stringResource(R.string.task_copy_to_new))
            }
        } else {
            Button(viewModel::save, modifier = Modifier.fillMaxWidth(), enabled = enabled && !state.loading) {
                Text(stringResource(R.string.purchase_save))
            }
        }
        val previous = state.previousEntry
        if (previous != null && editor.original != null) {
            SectionLabel(R.string.task_entered_version)
            EnteredTask(previous.change, editor.original, cards)
        }
    }
}

@Composable
private fun ButtonRow(
    first: String,
    second: String,
    enabled: Boolean,
    onFirst: () -> Unit,
    onSecond: () -> Unit,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onFirst, enabled = enabled) { Text(first) }
        OutlinedButton(onSecond, enabled = enabled) { Text(second) }
    }
}

@Composable
private fun <T> TaskSelection(
    label: Int,
    value: String,
    items: List<Pair<T, String>>,
    enabled: Boolean,
    onChoose: (T) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        LabeledSelection(stringResource(label), value, enabled, expanded && enabled) { expanded = true }
        DropdownMenu(expanded && enabled, { expanded = false }) {
            items.forEach { (id, name) ->
                DropdownMenuItem(text = { Text(name) }, onClick = {
                    expanded = false
                    onChoose(id)
                })
            }
        }
    }
}

@Composable
private fun TaskCompare(
    comparison: TaskComparison,
    cards: List<FamilyCard>,
    resolve: (Boolean) -> Unit,
) {
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SectionLabel(R.string.task_current_version)
        TaskFacts(comparison.current)
        SectionLabel(R.string.task_entered_version)
        EnteredTask(comparison.entered.change, comparison.current, cards)
        Button(onClick = { resolve(true) }) { Text(stringResource(R.string.task_edit_latest)) }
        TextButton(onClick = { resolve(false) }) { Text(stringResource(R.string.task_keep_latest)) }
    }
}

@Composable
private fun EnteredTask(
    change: TaskChange,
    current: TaskRecord,
    cards: List<FamilyCard>,
) {
    when (change) {
        is TaskChange.Save -> {
            TaskFacts(
                current.copy(fields = change.fields, recipientName = cards.firstOrNull { it.id == change.fields.recipientId }?.name),
            )
            Text(stringResource(change.fields.priority.label()))
        }

        is TaskChange.Mark -> {
            Text(
                when {
                    !change.completed -> stringResource(R.string.task_uncomplete)
                    change.date != null -> stringResource(R.string.task_completed_on, change.date.localLabel())
                    else -> stringResource(R.string.task_complete)
                },
            )
        }

        TaskChange.Delete -> {
            Text(stringResource(R.string.purchase_delete))
        }
    }
}

@Composable
private fun plannedLabel(fields: TaskFields): String? =
    fields.plannedOn?.let { date -> listOfNotNull(date.localLabel(), fields.plannedAt?.localLabel()).joinToString(", ") }

@Composable
private fun LocalDate.localLabel(): String =
    format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(LocalConfiguration.current.locales[0]))

@Composable
private fun LocalTime.localLabel(): String =
    format(DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(LocalConfiguration.current.locales[0]))

private fun showTaskDate(
    context: android.content.Context,
    initial: LocalDate,
    max: LocalDate?,
    onChoose: (LocalDate) -> Unit,
) {
    val date = if (max == null) initial else minOf(initial, max)
    val picker =
        DatePickerDialog(
            context,
            { _, year, month, day -> onChoose(LocalDate.of(year, month + 1, day)) },
            date.year,
            date.monthValue - 1,
            date.dayOfMonth,
        )
    if (max != null) picker.datePicker.maxDate = max.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
    picker.show()
}

private fun TaskPriority.label(): Int =
    when (this) {
        TaskPriority.MINIMAL -> R.string.task_priority_minimal
        TaskPriority.MEDIUM -> R.string.task_priority_medium
        TaskPriority.HIGH -> R.string.task_priority_high
    }

private fun TaskRepeat?.label(): Int =
    when (this) {
        null -> R.string.task_repeat_none
        TaskRepeat.ONE_MONTH -> R.string.task_repeat_one_month
        TaskRepeat.TWO_MONTHS -> R.string.task_repeat_two_months
        TaskRepeat.THREE_MONTHS -> R.string.task_repeat_three_months
        TaskRepeat.SIX_MONTHS -> R.string.task_repeat_six_months
        TaskRepeat.ONE_YEAR -> R.string.task_repeat_one_year
    }

private fun TaskNotice.label(): Int =
    when (this) {
        TaskNotice.REFRESH_FAILED -> R.string.purchase_refresh_failed
        TaskNotice.CONNECTION_REQUIRED -> R.string.task_connection_required
        TaskNotice.UNKNOWN_RESULT -> R.string.task_unknown_result
        TaskNotice.RESULT_UNAVAILABLE -> R.string.task_result_unavailable
        TaskNotice.INVALID_FIELDS -> R.string.task_invalid_fields
        TaskNotice.RECIPIENT_MISSING -> R.string.task_recipient_missing
        TaskNotice.DATE_INVALID -> R.string.task_date_invalid
        TaskNotice.REPEAT_DATE_REQUIRED -> R.string.task_repeat_date_required
        TaskNotice.NEXT_REPEAT_CHANGED -> R.string.task_next_repeat_changed
        TaskNotice.REPEAT_UNAVAILABLE -> R.string.task_repeat_unavailable
        TaskNotice.ALREADY_COMPLETED -> R.string.task_already_completed
        TaskNotice.CONFLICT -> R.string.task_conflict
        TaskNotice.GENERATION_CHANGED -> R.string.task_generation_changed
        TaskNotice.REMOVED -> R.string.task_removed
        TaskNotice.REJECTED -> R.string.task_rejected
    }
