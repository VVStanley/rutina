package app.rutina.feature.purchases.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.rutina.R
import app.rutina.core.network.ErrorCode
import app.rutina.feature.purchases.data.CategoryEntry

@Composable
internal fun CategoryScreen(
    state: CategoryState,
    canDelete: Boolean,
    viewModel: CategoryViewModel,
) {
    BackHandler(onBack = viewModel::back)
    val draft = state.draft
    val selected = state.current
    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = viewModel::back, enabled = !state.busy) { Text(stringResource(R.string.purchase_back)) }
        Text(stringResource(R.string.category_title), style = MaterialTheme.typography.titleLarge)
        if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        val failure = state.error ?: state.draftIssue ?: ErrorCode.PURCHASE_RESULT_UNAVAILABLE.takeIf { state.resultUnavailable }
        failure?.let { Text(stringResource(it.categoryMessage()), color = MaterialTheme.colorScheme.error) }
        if (!state.busy && state.savedAwaitingRefresh) Text(stringResource(R.string.category_saved_refresh))
        if (!state.busy && !state.online && state.pending == null) {
            Text(stringResource(if (state.catalog == null) R.string.category_not_loaded else R.string.category_offline))
        }
        if (state.pending != null) {
            Text(stringResource(R.string.category_unknown))
            Button(onClick = viewModel::checkResult, enabled = !state.busy) { Text(stringResource(R.string.purchase_check_result)) }
        } else {
            TextButton(onClick = viewModel::refresh, enabled = !state.busy) { Text(stringResource(R.string.purchase_refresh)) }
        }
        when {
            draft != null -> CategoryForm(state, draft, viewModel)
            selected != null -> CategoryDetail(state, selected, canDelete, viewModel)
            else -> CategoryList(state, viewModel)
        }
    }
    state.confirmation?.let { command ->
        AlertDialog(
            onDismissRequest = viewModel::cancelDelete,
            title = { Text(stringResource(R.string.category_delete_title)) },
            text = { Text(stringResource(R.string.category_delete_body, command.entry.name)) },
            confirmButton = { TextButton(onClick = viewModel::delete) { Text(stringResource(R.string.purchase_delete)) } },
            dismissButton = { TextButton(onClick = viewModel::cancelDelete) { Text(stringResource(R.string.purchase_cancel)) } },
        )
    }
}

@Composable
private fun CategoryList(
    state: CategoryState,
    viewModel: CategoryViewModel,
) {
    if (state.catalog == null) return
    Button(onClick = {
        viewModel.add(null)
    }, enabled = state.editable, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.category_add)) }
    if (state.entries.isEmpty()) Text(stringResource(R.string.category_empty))
    val children = state.entries.groupBy(CategoryEntry::parentId)
    val roots = children[null].orEmpty()
    LazyColumn(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items(roots, key = CategoryEntry::id) { root ->
            OutlinedCard(Modifier.fillMaxWidth()) {
                TextButton(onClick = { viewModel.select(root.id) }, enabled = !state.busy, modifier = Modifier.fillMaxWidth()) {
                    Text(root.name, modifier = Modifier.fillMaxWidth(), fontWeight = FontWeight.SemiBold)
                }
                children[root.id].orEmpty().forEach { child ->
                    TextButton(
                        onClick = { viewModel.select(child.id) },
                        enabled = !state.busy,
                        modifier = Modifier.fillMaxWidth().padding(start = 20.dp),
                    ) { Text(child.name, modifier = Modifier.fillMaxWidth()) }
                }
            }
        }
    }
}

@Composable
private fun CategoryDetail(
    state: CategoryState,
    entry: CategoryEntry,
    canDelete: Boolean,
    viewModel: CategoryViewModel,
) {
    val hasChildren = state.entries.any { it.parentId == entry.id }
    Text(state.catalog?.path(entry.id) ?: entry.name, style = MaterialTheme.typography.titleMedium)
    Button(onClick = { viewModel.rename(entry) }, enabled = state.editable) { Text(stringResource(R.string.category_rename)) }
    if (entry.parentId == null) {
        TextButton(onClick = { viewModel.add(entry.id) }, enabled = state.editable) { Text(stringResource(R.string.category_add_child)) }
    }
    if (canDelete) {
        TextButton(onClick = { viewModel.confirmDelete(entry) }, enabled = state.editable && !hasChildren) {
            Text(stringResource(R.string.purchase_delete))
        }
        if (hasChildren && state.error != ErrorCode.CATEGORY_HAS_CHILDREN) Text(stringResource(R.string.category_has_children))
    }
}

@Composable
private fun CategoryForm(
    state: CategoryState,
    draft: CategoryDraft,
    viewModel: CategoryViewModel,
) {
    Text(
        stringResource(
            when {
                draft.original != null -> R.string.category_rename
                draft.parentId != null -> R.string.category_add_child
                else -> R.string.category_add
            },
        ),
        style = MaterialTheme.typography.titleMedium,
    )
    OutlinedTextField(
        value = draft.name,
        onValueChange = viewModel::edit,
        label = { Text(stringResource(R.string.category_name)) },
        enabled = !state.busy && state.pending == null,
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    draft.previousInput?.takeUnless { it == draft.name }?.let { Text(stringResource(R.string.category_previous_input, it)) }
    when (state.draftIssue) {
        ErrorCode.CATEGORY_PARENT_INVALID -> {
            Text(stringResource(R.string.category_select_parent))
            LazyColumn {
                items(state.entries.filter { it.parentId == null }, key = CategoryEntry::id) { parent ->
                    TextButton(onClick = { viewModel.selectParent(parent) }, enabled = state.editable) { Text(parent.name) }
                }
            }
        }

        ErrorCode.CATEGORY_VERSION_CONFLICT -> {
            val actual = state.current
            if (actual != null && (actual.version != draft.original?.version || state.catalog?.cursor?.generation != draft.generation)) {
                Text(stringResource(R.string.category_current_name, actual.name))
                TextButton(
                    onClick = { viewModel.rebase(false) },
                    enabled = !state.busy,
                ) { Text(stringResource(R.string.category_keep_current)) }
                TextButton(
                    onClick = { viewModel.rebase(true) },
                    enabled = state.editable,
                ) { Text(stringResource(R.string.category_edit_current)) }
            } else if (actual == null && state.online) {
                Text(stringResource(R.string.category_removed))
                TextButton(
                    onClick = { viewModel.rebase(true) },
                    enabled = state.editable,
                ) { Text(stringResource(R.string.category_create_new)) }
            }
        }

        ErrorCode.CATEGORY_NOT_FOUND -> {
            TextButton(
                onClick = { viewModel.rebase(true) },
                enabled = state.editable,
            ) { Text(stringResource(R.string.category_create_new)) }
        }

        else -> {
            Button(onClick = viewModel::save, enabled = state.editable && draft.name.isNotBlank() && !state.resultUnavailable) {
                Text(stringResource(R.string.purchase_save))
            }
            if (state.resultUnavailable && draft.original == null) {
                TextButton(onClick = viewModel::createAsNew, enabled = state.editable && draft.name.isNotBlank()) {
                    Text(stringResource(R.string.category_create_new))
                }
            }
        }
    }
}

private fun ErrorCode.categoryMessage(): Int =
    when (this) {
        ErrorCode.CATEGORY_NOT_FOUND -> R.string.category_removed
        ErrorCode.CATEGORY_VERSION_CONFLICT -> R.string.category_conflict
        ErrorCode.CATEGORY_PARENT_INVALID -> R.string.category_parent_invalid
        ErrorCode.CATEGORY_HAS_CHILDREN -> R.string.category_has_children
        ErrorCode.CATEGORY_IN_USE -> R.string.category_in_use
        ErrorCode.PURCHASE_RESULT_UNAVAILABLE -> R.string.category_result_unavailable
        ErrorCode.AUTH_HOME_FORBIDDEN -> R.string.category_forbidden
        else -> R.string.category_not_loaded
    }
