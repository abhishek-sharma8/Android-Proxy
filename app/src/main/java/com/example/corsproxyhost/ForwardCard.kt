package com.example.corsproxyhost

import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/** Optional forward proxy: settings, status, copy buttons and self test. */
private fun isUserChar(c: Char): Boolean =
    c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '.' || c == '-' || c == '_'

@Composable
internal fun ForwardCard(
    active: Boolean,
    status: ForwardStatus,
    enabled: Boolean,
    onEnabledChange: (Boolean) -> Unit,
    port: String,
    onPortChange: (String) -> Unit,
    user: String,
    onUserChange: (String) -> Unit,
    password: String,
    onPasswordChange: (String) -> Unit,
    passwordVisible: Boolean,
    onTogglePasswordVisible: () -> Unit,
    onGeneratePassword: () -> Unit,
    copy: (text: String, message: String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var testing by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<ForwardSelfTest.Result?>(null) }

    val portValid = AppSettings.parsePort(port) != null
    val userValid = AppSettings.isValidUser(user)
    val passwordValid = AppSettings.isValidPassword(password)
    val hostPort = "127.0.0.1:$port"

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "Forward proxy",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                )
                when (status) {
                    is ForwardStatus.Off -> StatusPill("Off", GREY)
                    is ForwardStatus.Starting -> StatusPill("Starting", AMBER)
                    is ForwardStatus.Running -> StatusPill("Running", GREEN)
                    is ForwardStatus.Error -> StatusPill("Error", RED)
                }
            }
            if (status is ForwardStatus.Error) {
                Text(status.message, color = RED, style = MaterialTheme.typography.bodySmall)
            }

            SwitchRow(
                label = "Enable forward proxy",
                checked = enabled,
                enabled = true,
                onCheckedChange = onEnabledChange,
            )
            if (active) {
                Text(
                    "Changes apply the next time the proxy starts.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }

            OutlinedTextField(
                value = port,
                onValueChange = { input -> onPortChange(input.filter { it.isDigit() }.take(5)) },
                label = { Text("Forward port") },
                singleLine = true,
                enabled = !active,
                isError = !portValid,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                supportingText = { if (!portValid) Text("Use a port from 1024 to 65535") },
                modifier = Modifier.fillMaxWidth(),
            )

            OutlinedTextField(
                value = user,
                onValueChange = { input -> onUserChange(input.filter { isUserChar(it) }) },
                label = { Text("Username") },
                singleLine = true,
                enabled = !active,
                isError = !userValid,
                supportingText = { if (!userValid) Text("Required: letters, digits, . - and _ only") },
                modifier = Modifier.fillMaxWidth(),
            )

            OutlinedTextField(
                value = password,
                onValueChange = { input -> onPasswordChange(input.filter { AppSettings.isPasswordChar(it) }) },
                label = { Text("Password") },
                singleLine = true,
                enabled = !active,
                isError = !passwordValid,
                visualTransformation = if (passwordVisible) {
                    VisualTransformation.None
                } else {
                    PasswordVisualTransformation()
                },
                supportingText = {
                    Text(
                        if (passwordValid) {
                            "At least ${AppSettings.MIN_PASSWORD_LENGTH} characters, no spaces"
                        } else {
                            "Required: at least ${AppSettings.MIN_PASSWORD_LENGTH} characters, no spaces"
                        },
                    )
                },
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onTogglePasswordVisible) {
                    Text(if (passwordVisible) "Hide" else "Show")
                }
                OutlinedButton(enabled = !active, onClick = onGeneratePassword) {
                    Text("Generate random")
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(
                    onClick = { copy(hostPort, "Host:port copied") },
                    modifier = Modifier.weight(1f),
                ) { Text("Copy host:port") }
                OutlinedButton(
                    onClick = { copy(user, "Username copied") },
                    modifier = Modifier.weight(1f),
                ) { Text("Copy username") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(
                    onClick = { copy(password, "Password copied") },
                    modifier = Modifier.weight(1f),
                ) { Text("Copy password") }
                OutlinedButton(
                    onClick = { copy("http://${Uri.encode(user)}:${Uri.encode(password)}@$hostPort", "Proxy URL copied") },
                    modifier = Modifier.weight(1f),
                ) { Text("Copy proxy URL") }
            }

            Button(
                enabled = status is ForwardStatus.Running && !testing,
                onClick = {
                    testing = true
                    testResult = null
                    val testPort = AppSettings.parsePort(port) ?: AppSettings.DEFAULT_FWD_PORT.toInt()
                    val testUser = user
                    val testPass = password
                    scope.launch {
                        testResult = ForwardSelfTest.run(testPort, testUser, testPass)
                        testing = false
                    }
                },
            ) {
                Text(if (testing) "Testing..." else "Self test")
            }
            testResult?.let { result ->
                SelectionContainer {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            "With credentials: ${result.request}",
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            "Without credentials: ${result.withoutCredentials}",
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            }

            Text(
                "Listens on this phone only. To use it from elsewhere you need a separate tunnel that supports CONNECT.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}
