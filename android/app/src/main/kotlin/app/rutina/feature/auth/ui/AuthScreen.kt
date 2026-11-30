package app.rutina.feature.auth.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import app.rutina.R
import app.rutina.feature.auth.data.AuthOutcome

@Composable
internal fun AuthScreen(
    state: AuthState,
    viewModel: AuthViewModel,
) {
    Column {
        Text(
            text = stringResource(R.string.auth_title),
            style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp).semantics { heading() },
        )
        HorizontalDivider()
        Column(
            modifier = Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            when (state) {
                AuthState.SignedIn -> {
                    Unit
                }

                AuthState.CheckingSession -> {
                    AuthMessage(R.string.auth_checking_session)
                }

                is AuthState.Form -> {
                    LoginForm(state, viewModel::submit)
                }

                is AuthState.RetrySession -> {
                    val message =
                        if (state.reason == AuthOutcome.SERVER_UNAVAILABLE) {
                            R.string.auth_check_offline
                        } else {
                            R.string.auth_check_failed
                        }
                    AuthMessage(message)
                    Button(onClick = viewModel::retrySession, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.auth_retry))
                    }
                }
            }
        }
    }
}

@Composable
private fun LoginForm(
    state: AuthState.Form,
    onSubmit: (String, String) -> Unit,
) {
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    val focus = LocalFocusManager.current
    val canSubmit = !state.submitting && email.isNotBlank() && password.isNotEmpty()
    val submit = {
        if (canSubmit) {
            val submittedPassword = password
            password = ""
            focus.clearFocus()
            onSubmit(email.trim(), submittedPassword)
        }
    }

    OutlinedTextField(
        value = email,
        onValueChange = { email = it },
        label = { Text(stringResource(R.string.auth_email)) },
        singleLine = true,
        enabled = !state.submitting,
        modifier = Modifier.fillMaxWidth().semantics { contentType = ContentType.Username },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Next),
    )
    OutlinedTextField(
        value = password,
        onValueChange = { password = it },
        label = { Text(stringResource(R.string.auth_password)) },
        singleLine = true,
        enabled = !state.submitting,
        modifier = Modifier.fillMaxWidth().semantics { contentType = ContentType.Password },
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { submit() }),
    )
    val message = state.message
    if (message != null) {
        AuthMessage(message.loginMessage(), error = message !in setOf(AuthOutcome.INVALID_SESSION, AuthOutcome.SERVER_UNAVAILABLE))
    }
    Button(onClick = submit, enabled = canSubmit, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Text(stringResource(if (state.submitting) R.string.auth_signing_in else R.string.auth_sign_in))
    }
}

@Composable
private fun AuthMessage(
    message: Int,
    error: Boolean = false,
) {
    Text(
        text = stringResource(message),
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
    )
}

private fun AuthOutcome.loginMessage(): Int =
    when (this) {
        AuthOutcome.INVALID_CREDENTIALS -> R.string.auth_invalid_credentials
        AuthOutcome.INVALID_SESSION -> R.string.auth_invalid_session
        AuthOutcome.INACTIVE_ACCOUNT -> R.string.auth_inactive_account
        AuthOutcome.RATE_LIMITED -> R.string.auth_rate_limited
        AuthOutcome.DIFFERENT_ACCOUNT -> R.string.auth_different_account
        AuthOutcome.SERVER_UNAVAILABLE -> R.string.auth_sign_in_offline
        else -> R.string.auth_sign_in_failed
    }
