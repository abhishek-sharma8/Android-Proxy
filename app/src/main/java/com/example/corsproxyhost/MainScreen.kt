package com.example.corsproxyhost

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import android.view.WindowManager
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

internal val GREEN = Color(0xFF2E7D32)
internal val RED = Color(0xFFC62828)
internal val AMBER = Color(0xFFF9A825)
internal val GREY = Color(0xFF757575)

@Composable
fun MainScreen(settings: AppSettings, resumeTick: Int) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }

    val state by ProxyHub.state.collectAsState()
    val fwdStatus by ProxyHub.forward.collectAsState()
    val logLines by ProxyHub.log.collectAsState()
    val battery by rememberBattery()

    val active = state is ProxyState.Starting ||
        state is ProxyState.Running ||
        state is ProxyState.Restarting

    var port by remember { mutableStateOf(settings.port) }
    var secret by remember { mutableStateOf(settings.secret) }
    var secretVisible by remember { mutableStateOf(settings.secretVisible) }
    var allow by remember { mutableStateOf(settings.allow) }
    var dns by remember { mutableStateOf(settings.dns) }
    var autoStart by remember { mutableStateOf(settings.autoStart) }
    var allowScreenshots by remember { mutableStateOf(settings.allowScreenshots) }
    var threshold by remember { mutableStateOf(settings.tempThreshold.toString()) }
    var selfTestResult by remember { mutableStateOf<String?>(null) }
    var selfTesting by remember { mutableStateOf(false) }

    var fwdEnabled by remember { mutableStateOf(settings.fwdEnabled) }
    var fwdPort by remember { mutableStateOf(settings.fwdPort) }
    var fwdUser by remember { mutableStateOf(settings.fwdUser) }
    var fwdPass by remember { mutableStateOf(settings.fwdPass) }
    var fwdPassVisible by remember { mutableStateOf(false) }

    var tsEnabled by remember { mutableStateOf(settings.tsEnabled) }
    var tsHostname by remember { mutableStateOf(settings.tsHostname) }
    var tsAuthKey by remember { mutableStateOf(settings.tsAuthKey) }
    var tsKeyVisible by remember { mutableStateOf(false) }
    val tsStatus by ProxyHub.tailscale.collectAsState()

    // The auth key is only needed to register the node; erase it once the node is online.
    LaunchedEffect(tsStatus) {
        if (tsStatus is TailscaleStatus.Running && tsAuthKey.isNotEmpty()) {
            tsAuthKey = ""
            settings.tsAuthKey = ""
        }
    }
    var confirmNewSecret by remember { mutableStateOf(false) }
    var editSecret by remember { mutableStateOf(false) }
    var confirmNewPassword by remember { mutableStateOf(false) }

    val ignoringBatteryOptimizations = remember(resumeTick) { isIgnoringBatteryOptimizations(context) }

    val portValid = AppSettings.parsePort(port) != null
    val secretValid = AppSettings.isValidSecret(secret)
    val fwdValid = !fwdEnabled || (
        AppSettings.parsePort(fwdPort) != null &&
            AppSettings.isValidUser(fwdUser) &&
            AppSettings.isValidPassword(fwdPass)
        )
    val tsValid = !tsEnabled || (
        AppSettings.isValidTsHostname(tsHostname) && AppSettings.isValidTsAuthKey(tsAuthKey)
        )
    val canStart = portValid && secretValid && fwdValid && tsValid

    // Copies the real value (never the masked one) and marks it sensitive on Android 13+.
    val copy: (String, String) -> Unit = { text, message ->
        copySensitive(context, text)
        scope.launch {
            snackbar.currentSnackbarData?.dismiss()
            snackbar.showSnackbar(message)
        }
    }

    val setSecretVisible: (Boolean) -> Unit = {
        secretVisible = it
        settings.secretVisible = it
    }

    val secure = (secretVisible || fwdPassVisible || tsKeyVisible) && !allowScreenshots
    val activity = context.findActivity()
    SideEffect {
        val window = activity?.window
        if (window != null) {
            if (secure) {
                window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        containerColor = MaterialTheme.colorScheme.background,
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("CORS Proxy Host", style = MaterialTheme.typography.headlineMedium)

            StatusChip(state)

            Button(
                onClick = {
                    if (active) ProxyService.stop(context) else ProxyService.start(context)
                },
                enabled = active || canStart,
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (active) RED else GREEN,
                    contentColor = Color.White,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(72.dp),
            ) {
                Text(if (active) "Stop" else "Start", style = MaterialTheme.typography.headlineSmall)
            }

            SecretCard(
                secret = secret,
                port = port,
                visible = secretVisible,
                onToggleVisible = { setSecretVisible(!secretVisible) },
                editable = !active,
                onEdit = { editSecret = true },
                copy = copy,
            )

            // Address card
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Local address", style = MaterialTheme.typography.titleMedium)
                    val shownSecret = if (secretVisible) secret else "****"
                    Text(
                        text = "http://127.0.0.1:$port/$shownSecret/",
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    OutlinedButton(
                        onClick = { copy("http://127.0.0.1:$port/$secret/", "Address copied") },
                    ) {
                        Text("Copy")
                    }
                }
            }

            // Settings card
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Settings", style = MaterialTheme.typography.titleMedium)
                    if (active) {
                        Text("Stop the proxy to edit these.", style = MaterialTheme.typography.bodySmall)
                    }

                    OutlinedTextField(
                        value = port,
                        onValueChange = { input ->
                            val filtered = input.filter { it.isDigit() }.take(5)
                            port = filtered
                            settings.port = filtered
                        },
                        label = { Text("Port") },
                        singleLine = true,
                        enabled = !active,
                        isError = !portValid,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        supportingText = { if (!portValid) Text("Use a port from 1024 to 65535") },
                        modifier = Modifier.fillMaxWidth(),
                    )

                    OutlinedTextField(
                        value = secret,
                        onValueChange = { input ->
                            val filtered = input.filter { isSecretChar(it) }
                            secret = filtered
                            settings.secret = filtered
                        },
                        label = { Text("Secret path") },
                        singleLine = true,
                        enabled = !active,
                        isError = !secretValid,
                        visualTransformation = if (secretVisible) {
                            VisualTransformation.None
                        } else {
                            PasswordVisualTransformation()
                        },
                        supportingText = {
                            Text(
                                if (secretValid) {
                                    "At least ${AppSettings.MIN_SECRET_LENGTH} letters, digits, - or _"
                                } else {
                                    "Required: at least ${AppSettings.MIN_SECRET_LENGTH} letters, digits, - or _"
                                },
                            )
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { setSecretVisible(!secretVisible) }) {
                            Text(if (secretVisible) "Hide" else "Show")
                        }
                        OutlinedButton(
                            enabled = !active,
                            onClick = { confirmNewSecret = true },
                        ) {
                            Text("Generate random")
                        }
                    }

                    OutlinedTextField(
                        value = allow,
                        onValueChange = { input ->
                            allow = input
                            settings.allow = input
                        },
                        label = { Text("Allowed hosts (comma-separated, empty = any)") },
                        singleLine = true,
                        enabled = !active,
                        modifier = Modifier.fillMaxWidth(),
                    )

                    OutlinedTextField(
                        value = dns,
                        onValueChange = { input ->
                            dns = input
                            settings.dns = input
                        },
                        label = { Text("DNS server (ip:port)") },
                        singleLine = true,
                        enabled = !active,
                        modifier = Modifier.fillMaxWidth(),
                    )

                    SwitchRow(
                        label = "Start automatically after reboot",
                        checked = autoStart,
                        enabled = !active,
                        onCheckedChange = {
                            autoStart = it
                            settings.autoStart = it
                        },
                    )

                    SwitchRow(
                        label = "Allow screenshots",
                        checked = allowScreenshots,
                        enabled = true,
                        onCheckedChange = {
                            allowScreenshots = it
                            settings.allowScreenshots = it
                        },
                    )
                }
            }

            // Self test card
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Self test", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Fetches https://ifconfig.me/ip through the running proxy.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Button(
                        enabled = state is ProxyState.Running && !selfTesting,
                        onClick = {
                            selfTesting = true
                            selfTestResult = null
                            val testPort = AppSettings.parsePort(port) ?: 8080
                            val testSecret = secret
                            scope.launch {
                                selfTestResult = runSelfTest(testPort, testSecret)
                                selfTesting = false
                            }
                        },
                    ) {
                        Text(if (selfTesting) "Testing..." else "Self test")
                    }
                    selfTestResult?.let {
                        SelectionContainer {
                            Text(it, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }

            ForwardCard(
                active = active,
                status = fwdStatus,
                enabled = fwdEnabled,
                onEnabledChange = {
                    fwdEnabled = it
                    settings.fwdEnabled = it
                },
                port = fwdPort,
                onPortChange = {
                    fwdPort = it
                    settings.fwdPort = it
                },
                user = fwdUser,
                onUserChange = {
                    fwdUser = it
                    settings.fwdUser = it
                },
                password = fwdPass,
                onPasswordChange = {
                    fwdPass = it
                    settings.fwdPass = it
                },
                passwordVisible = fwdPassVisible,
                onTogglePasswordVisible = { fwdPassVisible = !fwdPassVisible },
                onGeneratePassword = { confirmNewPassword = true },
                copy = copy,
            )

            TailscaleCard(
                active = active,
                status = tsStatus,
                enabled = tsEnabled,
                onEnabledChange = {
                    tsEnabled = it
                    settings.tsEnabled = it
                },
                hostname = tsHostname,
                onHostnameChange = {
                    tsHostname = it
                    settings.tsHostname = it
                },
                authKey = tsAuthKey,
                onAuthKeyChange = {
                    tsAuthKey = it
                    settings.tsAuthKey = it
                },
                authKeyVisible = tsKeyVisible,
                onToggleAuthKeyVisible = { tsKeyVisible = !tsKeyVisible },
                secret = secret,
                secretVisible = secretVisible,
                fwdEnabled = fwdEnabled,
                copy = copy,
            )

            // Battery card
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Battery", style = MaterialTheme.typography.titleMedium)
                    val info = battery
                    Text(
                        if (info == null) {
                            "Reading battery..."
                        } else {
                            String.format(Locale.US, "Temperature: %.1f \u00B0C   Level: %d%%", info.tempC, info.level)
                        },
                    )
                    OutlinedTextField(
                        value = threshold,
                        onValueChange = { input ->
                            val filtered = input.filter { it.isDigit() }.take(2)
                            threshold = filtered
                            filtered.toIntOrNull()?.takeIf { it in 1..99 }?.let { settings.tempThreshold = it }
                        },
                        label = { Text("Alert threshold (\u00B0C)") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        supportingText = { Text("Alerts while the proxy runs; the proxy is never stopped.") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        if (ignoringBatteryOptimizations) {
                            "Battery optimization: disabled for this app"
                        } else {
                            "Battery optimization: enabled (Android may stop the proxy)"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    OutlinedButton(
                        enabled = !ignoringBatteryOptimizations,
                        onClick = { requestIgnoreBatteryOptimizations(context) },
                    ) {
                        Text("Disable battery optimization")
                    }
                }
            }

            // Log card
            val logText = logLines.joinToString("\n")
            val logScroll = rememberScrollState()
            LaunchedEffect(logText) {
                withFrameNanos { }
                logScroll.scrollTo(logScroll.maxValue)
            }
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Log", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                        TextButton(onClick = { copy(logText, "Log copied") }) { Text("Copy") }
                        TextButton(onClick = { ProxyHub.clearLog() }) { Text("Clear") }
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(280.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0xFF111111))
                            .verticalScroll(logScroll)
                            .padding(8.dp),
                    ) {
                        SelectionContainer {
                            Text(
                                text = if (logText.isEmpty()) "(no output yet)" else logText,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.sp,
                                lineHeight = 16.sp,
                                color = Color(0xFFDDDDDD),
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))
        }
    }

    if (editSecret) {
        var draft by remember { mutableStateOf(secret) }
        val draftValid = AppSettings.isValidSecret(draft)
        AlertDialog(
            onDismissRequest = { editSecret = false },
            properties = DialogProperties(
                securePolicy = if (allowScreenshots) SecureFlagPolicy.Inherit else SecureFlagPolicy.SecureOn,
            ),
            title = { Text("Edit secret path") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = draft,
                        onValueChange = { input -> draft = input.filter { isSecretChar(it) } },
                        label = { Text("Secret path") },
                        isError = !draftValid,
                        textStyle = LocalTextStyle.current.copy(fontFamily = FontFamily.Monospace),
                        supportingText = {
                            Text("At least ${AppSettings.MIN_SECRET_LENGTH} letters, digits, - or _")
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        "This changes your URL. Anything using the old URL will stop working.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = draftValid && !active,
                    onClick = {
                        secret = draft
                        settings.secret = draft
                        editSecret = false
                    },
                ) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { editSecret = false }) { Text("Cancel") }
            },
        )
    }

    if (confirmNewSecret) {
        AlertDialog(
            onDismissRequest = { confirmNewSecret = false },
            title = { Text("Generate a new secret path?") },
            text = { Text("This changes your URL. Anything using the old URL will stop working.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmNewSecret = false
                        if (!active) {
                            val generated = AppSettings.generateSecret()
                            secret = generated
                            settings.secret = generated
                        }
                    },
                ) { Text("Generate") }
            },
            dismissButton = {
                TextButton(onClick = { confirmNewSecret = false }) { Text("Cancel") }
            },
        )
    }

    if (confirmNewPassword) {
        AlertDialog(
            onDismissRequest = { confirmNewPassword = false },
            title = { Text("Generate a new password?") },
            text = {
                Text("This changes the forward proxy password. Anything using the old password will stop working.")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmNewPassword = false
                        if (!active) {
                            val generated = AppSettings.generatePassword()
                            fwdPass = generated
                            settings.fwdPass = generated
                        }
                    },
                ) { Text("Generate") }
            },
            dismissButton = {
                TextButton(onClick = { confirmNewPassword = false }) { Text("Cancel") }
            },
        )
    }
}

@Composable
internal fun SwitchRow(
    label: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, modifier = Modifier.weight(1f))
        Switch(checked = checked, enabled = enabled, onCheckedChange = onCheckedChange)
    }
}

@Composable
internal fun StatusPill(label: String, color: Color) {
    AssistChip(
        onClick = {},
        label = { Text(label) },
        colors = AssistChipDefaults.assistChipColors(
            containerColor = color,
            labelColor = Color.White,
        ),
    )
}

@Composable
private fun StatusChip(state: ProxyState) {
    val label: String
    val color: Color
    when (state) {
        is ProxyState.Stopped -> {
            label = "Stopped"
            color = GREY
        }
        is ProxyState.Starting -> {
            label = "Starting"
            color = AMBER
        }
        is ProxyState.Running -> {
            label = "Running"
            color = GREEN
        }
        is ProxyState.Restarting -> {
            label = "Restarting"
            color = AMBER
        }
        is ProxyState.Error -> {
            label = "Error"
            color = RED
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        StatusPill(label, color)
        if (state is ProxyState.Error) {
            Text(state.message, color = RED, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun rememberBattery(): State<BatteryInfo?> {
    val context = LocalContext.current
    val info = remember { mutableStateOf<BatteryInfo?>(null) }
    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                BatteryInfo.from(intent)?.let { info.value = it }
            }
        }
        // ACTION_BATTERY_CHANGED is a sticky system broadcast, so this returns the current value.
        val sticky = context.registerReceiver(receiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        if (sticky != null) BatteryInfo.from(sticky)?.let { info.value = it }
        onDispose { context.unregisterReceiver(receiver) }
    }
    return info
}

private fun isSecretChar(c: Char): Boolean =
    c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '-' || c == '_'

private fun Context.findActivity(): Activity? {
    var current: Context = this
    while (current is ContextWrapper) {
        if (current is Activity) return current
        current = current.baseContext
    }
    return null
}

private fun isIgnoringBatteryOptimizations(context: Context): Boolean {
    val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    return pm.isIgnoringBatteryOptimizations(context.packageName)
}

private fun requestIgnoreBatteryOptimizations(context: Context) {
    try {
        context.startActivity(
            Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:${context.packageName}"),
            ),
        )
    } catch (e: ActivityNotFoundException) {
        context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
    }
}

private suspend fun runSelfTest(port: Int, secret: String): String = withContext(Dispatchers.IO) {
    val target = URLEncoder.encode("https://ifconfig.me/ip", "UTF-8")
    val url = URL("http://127.0.0.1:$port/$secret/?url=$target")
    val connection = url.openConnection() as HttpURLConnection
    try {
        connection.connectTimeout = 5000
        connection.readTimeout = 20000
        connection.requestMethod = "GET"
        connection.setRequestProperty("User-Agent", "curl/8.0")
        val code = connection.responseCode
        val stream = if (code in 200..299) connection.inputStream else connection.errorStream
        val body = stream?.bufferedReader()?.use { it.readText() }?.trim().orEmpty().take(300)
        "HTTP $code: $body"
    } catch (e: Exception) {
        "Failed: ${e.javaClass.simpleName}: ${e.message}"
    } finally {
        connection.disconnect()
    }
}
