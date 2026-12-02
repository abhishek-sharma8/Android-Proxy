package com.example.corsproxyhost

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Always-visible card with the secret path. The copy buttons always use the real value. */
@Composable
internal fun SecretCard(
    secret: String,
    port: String,
    visible: Boolean,
    onToggleVisible: () -> Unit,
    editable: Boolean,
    onEdit: () -> Unit,
    copy: (text: String, message: String) -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "Secret path",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = onToggleVisible) {
                    Icon(
                        painter = painterResource(
                            if (visible) R.drawable.ic_visibility_off else R.drawable.ic_visibility,
                        ),
                        contentDescription = if (visible) "Hide secret" else "Show secret",
                    )
                }
            }

            // Long values wrap onto further lines; nothing is truncated or ellipsized.
            if (visible) {
                SelectionContainer {
                    Text(
                        text = secret.ifEmpty { "(not set)" },
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 22.sp,
                        lineHeight = 30.sp,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            } else {
                Text(
                    text = "\u2022".repeat(secret.length.coerceAtLeast(8)),
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 22.sp,
                    lineHeight = 30.sp,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            val hasSecret = secret.isNotEmpty()
            OutlinedButton(
                enabled = hasSecret,
                onClick = { copy(secret, "Secret copied") },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Copy secret")
            }
            OutlinedButton(
                enabled = hasSecret,
                onClick = { copy("/$secret/", "URL path copied") },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Copy URL path")
            }
            OutlinedButton(
                enabled = hasSecret,
                onClick = { copy("http://127.0.0.1:$port/$secret/", "Full local URL copied") },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Copy full local URL")
            }
            OutlinedButton(
                enabled = editable,
                onClick = onEdit,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(if (editable) "Edit secret" else "Edit secret (stop the proxy first)")
            }
        }
    }
}
