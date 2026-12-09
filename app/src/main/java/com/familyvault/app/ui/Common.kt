package com.familyvault.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.Flow
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val timeFormat = DateTimeFormatter.ofPattern("dd MMM yyyy, HH:mm").withZone(ZoneId.systemDefault())

fun formatTimestamp(ms: Long): String = timeFormat.format(Instant.ofEpochMilli(ms))

fun expiryLabel(daysLeft: Long): String = when {
    daysLeft < 0 -> "Expired ${-daysLeft} day(s) ago"
    daysLeft == 0L -> "Expires today"
    else -> "Expires in $daysLeft day(s)"
}

@Composable
fun ConfirmDialog(
    title: String,
    message: String,
    confirmLabel: String,
    destructive: Boolean = false,
    requireTyping: String? = null,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    var typed by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(message)
                if (requireTyping != null) {
                    OutlinedTextField(
                        typed, { typed = it },
                        label = { Text("Type $requireTyping to confirm") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                enabled = requireTyping == null || typed.trim() == requireTyping,
                colors = if (destructive) ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                else ButtonDefaults.buttonColors()
            ) { Text(confirmLabel) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

/** Asks for a secret (PIN or password), optionally twice. Returns the value via [onSubmit]. */
@Composable
fun SecretEntryDialog(
    title: String,
    message: String,
    label: String,
    numeric: Boolean,
    confirm: Boolean,
    validate: (String) -> String?,
    onSubmit: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var first by remember { mutableStateOf("") }
    var second by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    val keyboard = KeyboardOptions(keyboardType = if (numeric) KeyboardType.NumberPassword else KeyboardType.Password)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(message)
                OutlinedTextField(
                    first, { first = it; error = null }, label = { Text(label) }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation(), keyboardOptions = keyboard,
                    modifier = Modifier.fillMaxWidth()
                )
                if (confirm) {
                    OutlinedTextField(
                        second, { second = it; error = null }, label = { Text("Repeat $label") }, singleLine = true,
                        visualTransformation = PasswordVisualTransformation(), keyboardOptions = keyboard,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            Button(onClick = {
                val problem = validate(first) ?: if (confirm && first != second) "The two entries don't match" else null
                if (problem != null) error = problem else onSubmit(first)
            }) { Text("OK") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

/** Collects a Room list flow, creating the flow only once per [key] (not on every recomposition). */
@Composable
fun <T> rememberListFlow(key: Any?, factory: () -> Flow<List<T>>): State<List<T>> {
    val flow = remember(key) { factory() }
    return flow.collectAsState(initial = emptyList())
}
