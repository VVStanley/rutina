package app.rutina.feature.home.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import app.rutina.R

@Composable
internal fun OpeningBalanceField(
    value: String,
    onValueChange: (String) -> Unit,
    enabled: Boolean,
    isError: Boolean = false,
) {
    val amount = value.trim()
    val negative = amount.startsWith('-')
    val changeSign = stringResource(R.string.home_change_balance_sign)
    OutlinedTextField(
        value = amount.removePrefix("-"),
        onValueChange = { digits ->
            onValueChange(if (negative && !digits.trimStart().startsWith('-')) "-$digits" else digits)
        },
        label = { Text(stringResource(R.string.home_opening_balance)) },
        prefix = if (negative) ({ Text("−") }) else null,
        trailingIcon = {
            TextButton(
                onClick = { onValueChange(if (negative) amount.drop(1) else "-$amount") },
                enabled = enabled,
                modifier = Modifier.semantics { contentDescription = changeSign },
            ) { Text(if (negative) "+" else "−") }
        },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        enabled = enabled,
        isError = isError,
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
}
