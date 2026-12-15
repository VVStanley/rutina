package app.rutina.feature.notes.ui

import android.app.DatePickerDialog
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.rutina.R
import app.rutina.feature.notes.data.Note
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.UUID

@Composable
internal fun NotesScreen(
    model: NoteViewModel,
    generation: UUID?,
    today: LocalDate,
    canManage: Boolean,
    fromCalendar: Boolean,
    back: () -> Unit,
) {
    val state = model.state
    val list = state.list?.takeIf { it.generation == generation }
    val selected = list?.entries?.firstOrNull { it.id == state.selected }
    val editor = state.editor.takeIf { list != null && !state.reviewingList }
    val available = state.online && !state.loading && !state.writing && state.pending == null && list != null && !state.reviewingList
    val navigateBack: () -> Unit = {
        val returnToCalendar = fromCalendar && state.editor == null && state.selected != null && !state.writing
        if (!model.back() || returnToCalendar) back()
    }
    var delete by remember(selected) { mutableStateOf(false) }

    BackHandler(onBack = navigateBack)
    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row {
            TextButton(onClick = navigateBack) { Text(stringResource(R.string.note_back)) }
            TextButton(onClick = model::refresh, enabled = !state.loading && !state.writing) {
                Text(stringResource(R.string.purchase_refresh))
            }
        }
        val title =
            when {
                editor != null -> if (editor.original == null) R.string.note_new else R.string.note_edit
                state.selected != null -> R.string.note_title
                else -> R.string.notes_title
            }
        Text(stringResource(title), style = MaterialTheme.typography.titleLarge)
        if (!state.online && !state.loading) Text(stringResource(R.string.note_offline))
        val currentGeneration = list?.generation
        if (currentGeneration != null) {
            NoteNotice(state, model, currentGeneration)
        }
        when {
            editor != null && currentGeneration != null -> {
                NoteForm(
                    editor,
                    available && state.problem in setOf(null, NoteProblem.CONNECTION),
                    today,
                    model,
                ) {
                    model.save(currentGeneration)
                }
            }

            selected != null && currentGeneration != null -> {
                NoteDetails(selected)
                Row {
                    TextButton(onClick = { model.edit(selected) }, enabled = available) { Text(stringResource(R.string.note_edit)) }
                    if (canManage) {
                        val canDelete = available && state.problem !in setOf(NoteProblem.CONFLICT, NoteProblem.UNVERIFIED)
                        TextButton(onClick = { delete = true }, enabled = canDelete) {
                            Text(stringResource(R.string.purchase_delete))
                        }
                    }
                }
                if (delete) {
                    AlertDialog(
                        onDismissRequest = { delete = false },
                        title = { Text(stringResource(R.string.note_confirm_delete)) },
                        text = { Text(selected.text, maxLines = 3, overflow = TextOverflow.Ellipsis) },
                        confirmButton = {
                            TextButton(
                                onClick = {
                                    delete = false
                                    model.delete(currentGeneration, selected)
                                },
                                enabled = available,
                            ) { Text(stringResource(R.string.purchase_delete)) }
                        },
                        dismissButton = {
                            TextButton(onClick = { delete = false }) { Text(stringResource(R.string.purchase_cancel)) }
                        },
                    )
                }
            }

            state.selected != null && list != null -> {
                Text(stringResource(R.string.note_deleted))
            }

            list != null -> {
                if (!state.reviewingList) {
                    Button(onClick = model::create, enabled = available) { Text(stringResource(R.string.note_new)) }
                }
                if (list.entries.isEmpty()) Text(stringResource(R.string.note_empty))
                list.entries.forEach { note ->
                    TextButton(onClick = { model.open(note.id) }, modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.fillMaxWidth()) {
                            Text(note.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            note.date?.let { Text(it.noteDate(), style = MaterialTheme.typography.bodySmall) }
                        }
                    }
                    HorizontalDivider()
                }
            }
        }
    }
}

@Composable
private fun NoteDetails(note: Note) {
    Text(note.text)
    Text(
        stringResource(R.string.note_author, note.author ?: stringResource(R.string.note_author_missing)),
        style = MaterialTheme.typography.bodySmall,
    )
    note.date?.let { Text(it.noteDate(), style = MaterialTheme.typography.bodySmall) }
}

@Composable
private fun NoteForm(
    editor: NoteEditor,
    saveEnabled: Boolean,
    today: LocalDate,
    model: NoteViewModel,
    save: () -> Unit,
) {
    val draft = editor.draft
    val context = LocalContext.current
    val inputEnabled = !model.state.writing && model.state.pending == null
    OutlinedTextField(
        value = draft.text,
        onValueChange = { model.update(draft.copy(text = it)) },
        label = { Text(stringResource(R.string.note_text)) },
        modifier = Modifier.fillMaxWidth(),
        minLines = 3,
        enabled = inputEnabled,
    )
    Row {
        TextButton(
            enabled = inputEnabled,
            onClick = {
                val date = draft.date ?: today
                DatePickerDialog(
                    context,
                    { _, year, month, day -> model.update(draft.copy(date = LocalDate.of(year, month + 1, day))) },
                    date.year,
                    date.monthValue - 1,
                    date.dayOfMonth,
                ).show()
            },
        ) { Text(draft.date?.noteDate() ?: stringResource(R.string.note_optional_date)) }
        if (draft.date != null) {
            TextButton(onClick = { model.update(draft.copy(date = null)) }, enabled = inputEnabled) {
                Text(stringResource(R.string.task_clear_date))
            }
        }
    }
    Text(stringResource(R.string.note_date_hint), style = MaterialTheme.typography.bodySmall)
    editor.previousDraft?.let {
        Text(stringResource(R.string.note_your_draft))
        Text(it.text)
        it.date?.let { date -> Text(date.noteDate()) }
    }
    Button(onClick = save, enabled = saveEnabled && draft.text.isNotBlank()) {
        Text(stringResource(R.string.purchase_save))
    }
}

@Composable
private fun NoteNotice(
    state: NoteState,
    model: NoteViewModel,
    generation: UUID,
) {
    val problem = state.problem ?: return
    Text(
        stringResource(
            when (problem) {
                NoteProblem.CONNECTION -> R.string.note_offline
                NoteProblem.UNKNOWN -> R.string.purchase_unknown
                NoteProblem.CONFLICT -> R.string.note_conflict
                NoteProblem.DELETED -> R.string.note_deleted
                NoteProblem.UNVERIFIED -> R.string.home_outcome_unknown
                NoteProblem.GENERATION_CHANGED -> R.string.note_generation_changed
            },
        ),
    )
    if (state.pending != null) {
        TextButton(
            onClick = model::retry,
            enabled = !state.writing && !state.loading,
        ) { Text(stringResource(R.string.purchase_check_result)) }
    }
    if (problem == NoteProblem.CONFLICT && state.latest == null) {
        TextButton(onClick = { model.compare(generation) }, enabled = !state.writing && !state.loading) {
            Text(stringResource(R.string.note_view_latest))
        }
    }
    state.latest?.let { latest ->
        Text(stringResource(R.string.note_latest))
        NoteDetails(latest)
        state.editor?.draft?.let { draft ->
            Text(stringResource(R.string.note_your_draft))
            Text(draft.text)
            draft.date?.let { Text(it.noteDate()) }
        }
        Row {
            TextButton(onClick = { model.resolve(false) }) { Text(stringResource(R.string.note_keep_latest)) }
            TextButton(onClick = { model.resolve(true) }) { Text(stringResource(R.string.note_edit_latest)) }
        }
    }
    if (problem == NoteProblem.UNVERIFIED && state.editor != null) {
        if (state.reviewingList) {
            if (state.selected == null) {
                TextButton(onClick = model::copyToNew, enabled = state.online && !state.loading) {
                    Text(stringResource(R.string.note_copy_draft))
                }
            }
        } else {
            TextButton(onClick = model::reviewList) { Text(stringResource(R.string.note_review_list)) }
        }
    }
    if (problem == NoteProblem.DELETED && state.editor != null) {
        TextButton(onClick = model::copyToNew) { Text(stringResource(R.string.note_new)) }
    }
    if (problem == NoteProblem.GENERATION_CHANGED && state.editor != null) {
        TextButton(onClick = model::copyToNew, enabled = state.online && !state.loading) {
            Text(stringResource(R.string.note_copy_draft))
        }
    }
}

@Composable
internal fun LocalDate.noteDate(): String =
    format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(LocalConfiguration.current.locales[0]))
