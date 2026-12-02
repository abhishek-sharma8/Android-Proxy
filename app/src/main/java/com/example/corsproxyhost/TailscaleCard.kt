package com.example.corsproxyhost

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp

/** Public HTTPS access to both proxies through an embedded Tailscale Funnel node. */
@Composable
internal fun TailscaleCard(
    active: Boolean,
    status: TailscaleStatus,
    enabled: Boolean,
    onEnabledChange: (Boolean) -> Unit,
    hostname: String,
    onHostnameChange: (String) -> Unit,
    authKey: String,
    onAuthKeyChange: (String) -> Unit,
    authKeyVisible: Boolean,
    onToggleAuthKeyVisible: () -> Unit,
    secret: String,
    secretVisible: Boolean,
    fwdEnabled: Boolean,
    copy: (text: String, message: String) -> Unit,
) {
    val context = LocalContext.current
    val hostnameValid = AppSettings.isValidTsHostname(hostname)
    val keyValid = AppSettings.isValidTsAuthKey(authKey)

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Public access (Tailscale Funnel)",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                )
                when (status) {
                    is TailscaleStatus.Off -> StatusPill("Off", GREY)
                    is TailscaleStatus.Starting -> StatusPill("Starting", AMBER)
                    is TailscaleStatus.NeedsLogin -> StatusPill("Login needed", AMBER)
                    is TailscaleStatus.Running -> StatusPill("Running", GREEN)
                    is TailscaleStatus.Error -> StatusPill("Error", RED)
                }
            }
            if (status is TailscaleStatus.Error) {
                Text(status.message, color = RED, style = MaterialTheme.typography.bodySmall)
            }

            SwitchRow(
                label = "Publish through Tailscale Funnel",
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
                value = hostname,
                onValueChange = { input -> onHostnameChange(input.lowercase().filter { isHostChar(it) }.take(63)) },
                label = { Text("Machine name") },
                singleLine = true,
                enabled = !active,
                isError = !hostnameValid,
                supportingText = { Text("Lowercase letters, digits and - (becomes the first part of the public address)") },
                modifier = Modifier.fillMaxWidth(),
            )

            OutlinedTextField(
                value = authKey,
                onValueChange = { input -> onAuthKeyChange(input.filter { AppSettings.isPasswordChar(it) }) },
                label = { Text("Auth key (optional)") },
                singleLine = true,
                enabled = !active,
                isError = !keyValid,
                visualTransformation = if (authKeyVisible) {
                    VisualTransformation.None
                } else {
                    PasswordVisualTransformation()
                },
                supportingText = {
                    Text("Only needed the first time. Without one, a login link appears here. The key is erased once the node is online.")
                },
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedButton(onClick = onToggleAuthKeyVisible) {
                Text(if (authKeyVisible) "Hide key" else "Show key")
            }

            when (status) {
                is TailscaleStatus.NeedsLogin -> {
                    Text("Open this link and sign in to add the phone to your tailnet:", style = MaterialTheme.typography.bodySmall)
                    SelectionContainer {
                        Text(status.url, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { openUrl(context, status.url) }) { Text("Open login page") }
                        OutlinedButton(onClick = { copy(status.url, "Login link copied") }) { Text("Copy link") }
                    }
                }
                is TailscaleStatus.Running -> RunningInfo(status, secret, secretVisible, fwdEnabled, copy)
                else -> Unit
            }

            Text(
                "One-time setup in the Tailscale admin console: turn on MagicDNS and HTTPS certificates, " +
                    "and allow Funnel for this device in the access policy (the \"funnel\" node attribute). " +
                    "The CORS proxy is published on port 443 and the forward proxy on port 8443.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
private fun RunningInfo(
    status: TailscaleStatus.Running,
    secret: String,
    secretVisible: Boolean,
    fwdEnabled: Boolean,
    copy: (text: String, message: String) -> Unit,
) {
    val corsUrl = "https://${status.host}/$secret/"
    val shownUrl = "https://${status.host}/${if (secretVisible) secret else "****"}/"
    SelectionContainer {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("CORS proxy", style = MaterialTheme.typography.labelLarge)
            Text(shownUrl, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium)
        }
    }
    OutlinedButton(onClick = { copy(corsUrl, "Public CORS URL copied") }) { Text("Copy CORS URL") }

    if (!fwdEnabled) {
        Text("Forward proxy is off, so only the CORS proxy is published.", style = MaterialTheme.typography.bodySmall)
        return
    }
    if (!status.forward) {
        Text("Forward proxy is not published (see the log).", color = RED, style = MaterialTheme.typography.bodySmall)
        return
    }
    val hostPort = "${status.host}:$FORWARD_PUBLIC_PORT"
    SelectionContainer {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Forward proxy (HTTPS proxy)", style = MaterialTheme.typography.labelLarge)
            Text(hostPort, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium)
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
        OutlinedButton(
            onClick = { copy(hostPort, "Public proxy host:port copied") },
            modifier = Modifier.weight(1f),
        ) { Text("Copy host:port") }
        OutlinedButton(
            onClick = { copy(pacScript(hostPort), "PAC script copied") },
            modifier = Modifier.weight(1f),
        ) { Text("Copy PAC script") }
    }
    Text(
        "Browsers must use an HTTPS proxy: set a PAC script, or the proxy type HTTPS. " +
            "The username and password are the forward proxy credentials above.",
        style = MaterialTheme.typography.bodySmall,
    )
}

private const val FORWARD_PUBLIC_PORT = 8443

private fun pacScript(hostPort: String): String =
    "function FindProxyForURL(url, host) { return \"HTTPS $hostPort\"; }"

private fun isHostChar(c: Char): Boolean = c in 'a'..'z' || c in '0'..'9' || c == '-'

private fun openUrl(context: Context, url: String) {
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (e: ActivityNotFoundException) {
        // No browser installed; the link can still be copied.
    }
}
