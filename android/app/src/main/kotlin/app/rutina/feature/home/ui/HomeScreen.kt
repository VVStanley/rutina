package app.rutina.feature.home.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.rutina.R
import app.rutina.feature.home.data.FamilyCard
import app.rutina.feature.home.data.FamilyCardKind

@Composable
internal fun HomeScreen(
    state: HomeUiState,
    viewModel: HomeViewModel,
    editOpening: (() -> Unit)? = null,
) {
    val home = state.home
    val setup = home != null && home.accountingStartsOn == null
    val canManage = home?.canManage == true
    val canWrite = state.connected && canManage && !state.busy
    var balance by rememberSaveable { mutableStateOf("") }
    var cardName by rememberSaveable { mutableStateOf("") }
    var cardKind by rememberSaveable { mutableStateOf(FamilyCardKind.PERSON) }
    var addCard by rememberSaveable { mutableStateOf(false) }
    var removing by remember { mutableStateOf<FamilyCard?>(null) }

    BackHandler(enabled = state.cabinet && !setup, onBack = viewModel::closeCabinet)
    LaunchedEffect(state.lastAddedCard) {
        if (state.lastAddedCard != null && viewModel.consumeAddedCard(state.lastAddedCard)) {
            addCard = false
            cardName = ""
        }
    }
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (state.cabinet && !setup) {
            TextButton(onClick = viewModel::closeCabinet) { Text(stringResource(R.string.purchase_back)) }
        }
        Text(
            stringResource(if (setup) R.string.home_setup_title else R.string.home_cabinet),
            style = MaterialTheme.typography.titleLarge,
        )
        if (home?.timeZone != null) Text(stringResource(R.string.home_time_zone, home.timeZone))
        state.notice?.let { HomeNoticeText(it) }
        if (setup && canManage) {
            OutlinedTextField(
                value = balance,
                onValueChange = { balance = it },
                label = { Text(stringResource(R.string.home_opening_balance)) },
                singleLine = true,
                enabled = !state.busy,
                modifier = Modifier.fillMaxWidth(),
            )
            Button(onClick = { viewModel.setup(balance) }, enabled = canWrite && balance.isNotBlank() && home.timeZone != null) {
                Text(stringResource(R.string.home_complete_setup))
            }
        } else if (setup) {
            Text(stringResource(R.string.home_awaiting_setup))
        }

        if (!setup && state.cabinet && editOpening != null) {
            Button(onClick = editOpening, enabled = state.connected) {
                Text(stringResource(R.string.finance_opening_edit))
            }
        }
        Text(stringResource(R.string.home_family), style = MaterialTheme.typography.titleMedium)
        state.cards.forEach { card ->
            Column {
                Text(card.name)
                card.kind?.let { Text(stringResource(cardKindLabel(it))) }
                if (card.hasAccount) Text(stringResource(R.string.home_linked_account))
                if (canManage) {
                    TextButton(onClick = { removing = card }, enabled = canWrite && !card.hasAccount) {
                        Text(stringResource(R.string.home_delete_card))
                    }
                }
            }
        }
        val pending = state.pendingCard
        if (canManage && (addCard || pending != null)) {
            OutlinedTextField(
                value = pending?.name ?: cardName,
                onValueChange = { cardName = it },
                label = { Text(stringResource(R.string.home_card_name)) },
                enabled = canWrite && pending == null,
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FamilyCardKind.entries.forEach { kind ->
                    FilterChip(
                        selected = (pending?.kind ?: cardKind) == kind,
                        onClick = { cardKind = kind },
                        label = { Text(stringResource(cardKindLabel(kind))) },
                        enabled = canWrite && pending == null,
                    )
                }
            }
            Button(
                onClick = {
                    viewModel.addCard(pending?.name ?: cardName, pending?.kind ?: cardKind)
                },
                enabled = canWrite && (pending != null || cardName.isNotBlank()),
            ) { Text(stringResource(if (pending == null) R.string.home_add_card else R.string.home_retry_card)) }
            if (pending == null) {
                TextButton(onClick = {
                    addCard = false
                    cardName = ""
                }) {
                    Text(stringResource(R.string.home_cancel))
                }
            }
        } else if (canManage) {
            OutlinedButton(onClick = { addCard = true }, enabled = canWrite) {
                Text(stringResource(R.string.home_add_card))
            }
        }
        OutlinedButton(onClick = viewModel::refresh, enabled = !state.busy) {
            Text(stringResource(R.string.purchase_refresh))
        }
    }

    removing?.let { card ->
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text(stringResource(R.string.home_delete_card)) },
            text = { Text(stringResource(R.string.home_confirm_delete, card.name)) },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.removeCard(card.id)
                    removing = null
                }, enabled = canWrite) {
                    Text(stringResource(R.string.home_delete_card))
                }
            },
            dismissButton = {
                TextButton(onClick = { removing = null }) { Text(stringResource(R.string.home_cancel)) }
            },
        )
    }
}

@Composable
internal fun HomeNoticeText(notice: HomeNotice) {
    Text(
        stringResource(
            when (notice) {
                HomeNotice.UNAVAILABLE -> R.string.home_unavailable
                HomeNotice.OUTCOME_UNKNOWN -> R.string.home_outcome_unknown
                HomeNotice.INVALID_BALANCE -> R.string.home_invalid_balance
                HomeNotice.ALREADY_CONFIGURED -> R.string.home_already_configured
                HomeNotice.TIME_ZONE_MISSING -> R.string.home_time_zone_missing
                HomeNotice.FAMILY_FORBIDDEN -> R.string.home_family_forbidden
                HomeNotice.CARD_IN_USE -> R.string.home_card_in_use
                HomeNotice.CARD_CHANGED -> R.string.home_card_changed
            },
        ),
    )
}

private fun cardKindLabel(kind: FamilyCardKind): Int =
    when (kind) {
        FamilyCardKind.PERSON -> R.string.home_person
        FamilyCardKind.PET -> R.string.home_pet
    }
