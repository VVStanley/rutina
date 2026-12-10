package app.rutina.feature.finance.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.rutina.R
import app.rutina.core.ui.LabeledSelection
import app.rutina.feature.purchases.ui.formatDate
import java.time.LocalDate

@Composable
internal fun FinanceHeader(
    title: Int,
    back: () -> Unit,
    enabled: Boolean = true,
) {
    Column {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = back, enabled = enabled) { Text(stringResource(R.string.purchase_back)) }
            Text(
                stringResource(title),
                modifier = Modifier.weight(1f).semantics { heading() },
                style = MaterialTheme.typography.titleLarge,
            )
        }
        HorizontalDivider()
    }
}

@Composable
internal fun FinanceRefreshRow(
    stamp: String?,
    refreshLabel: Int,
    enabled: Boolean,
    refresh: () -> Unit,
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            stamp.orEmpty(),
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        TextButton(onClick = refresh, enabled = enabled, contentPadding = PaddingValues(horizontal = 8.dp)) {
            Text(stringResource(refreshLabel))
        }
    }
}

@Composable
internal fun FinanceDateField(
    date: LocalDate,
    label: Int,
    enabled: Boolean = true,
    onOpen: () -> Unit,
) {
    LabeledSelection(stringResource(label), formatDate(date), enabled = enabled, dropdown = false, onOpen = onOpen)
}

@Composable
internal fun AmountSummary(
    label: String,
    amount: String,
    modifier: Modifier = Modifier,
    emphasized: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = modifier,
        color = if (emphasized) colors.primaryContainer else colors.surfaceContainerLowest,
        contentColor = if (emphasized) colors.onPrimaryContainer else colors.onSurface,
        shape = MaterialTheme.shapes.medium,
        border = if (emphasized) null else BorderStroke(1.dp, colors.outlineVariant),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(label, style = MaterialTheme.typography.labelLarge)
            Text(
                amount,
                style = if (emphasized) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

@Composable
internal fun FinanceAmountRow(
    title: String,
    amount: String,
    date: String? = null,
    open: (() -> Unit)? = null,
) {
    Column {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .then(if (open == null) Modifier else Modifier.clickable(role = Role.Button, onClick = open))
                    .padding(vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(3f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = MaterialTheme.typography.bodyLarge)
                date?.let {
                    Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                }
            }
            Text(
                amount,
                modifier = Modifier.weight(2f),
                style = MaterialTheme.typography.titleSmall,
                textAlign = TextAlign.End,
            )
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    }
}
