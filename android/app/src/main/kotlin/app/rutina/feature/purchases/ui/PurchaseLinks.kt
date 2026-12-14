package app.rutina.feature.purchases.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.rutina.R
import app.rutina.feature.purchases.data.Purchase
import app.rutina.feature.purchases.data.PurchaseDetails
import app.rutina.feature.purchases.data.PurchaseTask
import app.rutina.feature.tasks.data.RelatedTaskTarget
import java.util.UUID

@Composable
internal fun PurchasesInTask(
    taskId: Long,
    generation: UUID,
    enabled: Boolean,
    taskLoading: Boolean,
    viewModel: PurchaseLinksViewModel,
    create: (PurchaseTask) -> Unit,
    open: (Purchase, PurchaseTask) -> Unit,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val current =
        state.takeIf {
            it.taskId == taskId && it.loaded
                ?.target
                ?.generation
                ?.let { loaded -> loaded == generation } != false
        }
            ?: PurchaseLinksState()
    var menu by remember(taskId, generation) { mutableStateOf(false) }
    LaunchedEffect(taskId, generation, taskLoading) {
        if (!taskLoading) viewModel.open(taskId)
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.linked_purchases), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
        TextButton(
            onClick = { menu = true },
            enabled = enabled && current.online && !current.loading && !current.saving,
        ) { Text(stringResource(R.string.link_add)) }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.link_create)) },
                onClick = {
                    menu = false
                    current.loaded?.target?.let(create)
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.link_choose)) },
                onClick = {
                    menu = false
                    viewModel.choose()
                },
            )
        }
    }
    if (current.loading && !current.choosing) LinearProgressIndicator(Modifier.fillMaxWidth())
    val purchases = current.loaded?.purchases
    when {
        purchases == null && !current.loading -> {
            Text(stringResource(R.string.link_not_loaded))
        }

        purchases?.isEmpty() == true -> {
            Text(stringResource(R.string.link_empty))
        }

        purchases != null -> {
            val target = checkNotNull(current.loaded).target
            purchases.forEach { purchase ->
                OutlinedButton(onClick = { open(purchase, target) }, modifier = Modifier.fillMaxWidth()) {
                    val status = stringResource(if (purchase.planned) R.string.purchase_planned else R.string.purchase_bought)
                    Text(stringResource(R.string.link_purchase_row, purchase.name, status))
                }
            }
        }
    }
    if (current.loaded?.complete == false) Text(stringResource(R.string.link_partial))
    if (!current.choosing) {
        current.notice?.let { Text(stringResource(it.label())) }
        if (!current.online && !current.loading) {
            TextButton(onClick = viewModel::refresh) { Text(stringResource(R.string.purchase_refresh)) }
        }
    }
    if (current.choosing) ChoosePurchases(current, viewModel)
}

@Composable
private fun ChoosePurchases(
    state: PurchaseLinksState,
    viewModel: PurchaseLinksViewModel,
) {
    val conflict = state.notice == LinkNotice.CONFLICT
    val snapshot = state.comparison
    val busy = state.loading || state.choosingLoading || state.saving
    AlertDialog(
        onDismissRequest = viewModel::closeChoice,
        title = { Text(stringResource(R.string.link_choose)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                state.notice?.let { Text(stringResource(it.label())) }
                if (state.comparisonFailed) Text(stringResource(R.string.purchase_refresh_failed))
                state.loaded?.let { Text(stringResource(R.string.link_target, it.target.task.name)) }
                if (!conflict && !busy && state.online && state.choices.isEmpty() && state.notice == null) {
                    Text(stringResource(R.string.link_no_choices))
                }
                LazyColumn(Modifier.heightIn(max = 320.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (snapshot != null) {
                        items(snapshot.entered, key = { "comparison-${it.purchase.id}" }) { original ->
                            LinkComparisonItem(original, snapshot.latest[original.purchase.id])
                        }
                    }
                    if (!conflict) {
                        items(state.choices, key = { it.purchase.id }) { choice ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(
                                    checked = choice.purchase.id in state.selected,
                                    enabled = !busy && state.pending == null,
                                    onCheckedChange = { viewModel.toggle(choice) },
                                )
                                Text(choice.purchase.name)
                            }
                        }
                        if (state.nextAfter != null) {
                            item {
                                TextButton(onClick = viewModel::moreChoices, enabled = !busy && state.pending == null) {
                                    Text(stringResource(R.string.link_more))
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            when {
                state.pending != null -> {
                    TextButton(onClick = viewModel::checkResult, enabled = !busy) {
                        Text(stringResource(R.string.purchase_check_result))
                    }
                }

                conflict && snapshot == null -> {
                    TextButton(onClick = viewModel::compareSelection, enabled = !busy) {
                        Text(stringResource(R.string.purchase_view_current))
                    }
                }

                conflict && snapshot != null -> {
                    TextButton(onClick = viewModel::editCurrentSelection, enabled = !busy) {
                        Text(stringResource(R.string.purchase_edit_current))
                    }
                }

                state.notice != null && state.notice != LinkNotice.UNSUPPORTED -> {
                    TextButton(onClick = viewModel::retryChoices, enabled = !busy) { Text(stringResource(R.string.purchase_refresh)) }
                }

                state.notice == null -> {
                    TextButton(
                        onClick = viewModel::attach,
                        enabled = !busy && state.online && state.selected.isNotEmpty(),
                    ) {
                        Text(stringResource(R.string.link_attach))
                    }
                }
            }
        },
        dismissButton = {
            if (conflict && snapshot != null) {
                TextButton(onClick = viewModel::keepCurrentSelection, enabled = !busy) {
                    Text(stringResource(R.string.purchase_keep_current))
                }
            } else {
                TextButton(onClick = viewModel::closeChoice, enabled = !state.saving) {
                    Text(stringResource(R.string.purchase_cancel))
                }
            }
        },
    )
}

@Composable
private fun LinkComparisonFacts(comparison: LinkComparison) {
    LazyColumn(Modifier.heightIn(max = 275.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items(comparison.entered, key = { it.purchase.id }) { original ->
            LinkComparisonItem(original, comparison.latest[original.purchase.id])
        }
    }
}

@Composable
private fun LinkComparisonItem(
    original: PurchaseDetails,
    latest: PurchaseDetails?,
) {
    Text(stringResource(R.string.link_entered), style = MaterialTheme.typography.titleSmall)
    LinkPurchaseFacts(original)
    Text(stringResource(R.string.link_current), style = MaterialTheme.typography.titleSmall)
    if (latest == null) {
        Text(stringResource(R.string.purchase_removed))
    } else {
        LinkPurchaseFacts(latest)
    }
}

@Composable
private fun LinkPurchaseFacts(details: PurchaseDetails) {
    PurchaseFacts(details.purchase)
    val name = details.taskName
    when {
        name != null -> Text(stringResource(R.string.link_task_name, name))
        details.purchase.taskId == null -> Text(stringResource(R.string.link_no_task))
        else -> Text(stringResource(R.string.link_related_task))
    }
}

@Composable
internal fun RelatedTask(
    purchase: Purchase,
    details: PurchaseDetails?,
    generation: UUID?,
    viewModel: PurchaseLinksViewModel,
    openTask: (RelatedTaskTarget) -> Unit,
    refreshPurchase: () -> Unit,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val detachment = state.detachments[purchase.id]
    val busy = state.detachments.values.any(DetachPurchaseState::saving)
    LaunchedEffect(detachment?.applied) {
        if (detachment?.applied == true) {
            viewModel.dismissDetach(purchase.id)
            refreshPurchase()
        }
    }
    val taskId = purchase.taskId
    if (taskId != null && generation != null) {
        OutlinedButton(onClick = { openTask(RelatedTaskTarget(taskId, generation)) }, enabled = !busy) {
            val name = details?.taskName
            Text(if (name == null) stringResource(R.string.link_related_task) else stringResource(R.string.link_task_name, name))
        }
    }
    if (details?.generation != null && taskId != null && detachment == null) {
        TextButton(onClick = { viewModel.detach(details) }, enabled = !busy) {
            Text(stringResource(R.string.link_detach))
        }
    }
    if (detachment == null || detachment.applied) return
    if (detachment.saving) LinearProgressIndicator(Modifier.fillMaxWidth())
    detachment.notice?.let { Text(stringResource(it.label())) }
    if (detachment.comparisonFailed) Text(stringResource(R.string.purchase_refresh_failed))
    val snapshot = detachment.comparison
    when {
        detachment.pending != null -> {
            TextButton(onClick = { viewModel.retryDetach(purchase.id) }, enabled = !busy) {
                Text(stringResource(R.string.purchase_check_result))
            }
        }

        detachment.notice == LinkNotice.CONFLICT && snapshot == null -> {
            TextButton(onClick = { viewModel.compareDetach(purchase.id) }, enabled = !busy) {
                Text(stringResource(R.string.purchase_view_current))
            }
        }

        snapshot != null -> {
            LinkComparisonFacts(snapshot)
            val canDetach = snapshot.latest[purchase.id]?.purchase?.taskId == detachment.entered.purchase.taskId
            if (canDetach && detachment.notice == LinkNotice.CONFLICT) {
                TextButton(onClick = { viewModel.editCurrentDetach(purchase.id) }, enabled = !busy) {
                    Text(stringResource(R.string.purchase_edit_current))
                }
            } else if (canDetach) {
                TextButton(onClick = { viewModel.confirmCurrentDetach(purchase.id) }, enabled = !busy) {
                    Text(stringResource(R.string.link_detach))
                }
            }
        }
    }
    if (!busy) {
        TextButton(onClick = {
            viewModel.dismissDetach(purchase.id)
            refreshPurchase()
        }) {
            Text(stringResource(if (snapshot != null) R.string.purchase_keep_current else R.string.purchase_refresh))
        }
    }
}

private fun LinkNotice.label(): Int =
    when (this) {
        LinkNotice.UNAVAILABLE -> R.string.purchase_connection_failed
        LinkNotice.UNSUPPORTED -> R.string.link_unsupported
        LinkNotice.REMOVED -> R.string.link_task_removed
        LinkNotice.CONFLICT -> R.string.link_conflict
        LinkNotice.UNCONFIRMED -> R.string.purchase_unknown
        LinkNotice.RESULT_UNAVAILABLE -> R.string.purchase_result_unavailable
    }
