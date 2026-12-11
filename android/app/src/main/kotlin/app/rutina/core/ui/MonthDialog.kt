package app.rutina.core.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import app.rutina.R
import java.time.YearMonth
import java.time.format.DateTimeFormatter

@Composable
internal fun MonthDialog(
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
internal fun YearMonth.formatMonth(): String = format(DateTimeFormatter.ofPattern("LLLL yyyy", LocalConfiguration.current.locales[0]))
