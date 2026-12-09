package com.familyvault.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.familyvault.app.security.AppLockManager

@Composable
fun LockScreen(
    status: String,
    busy: Boolean,
    systemAuthAvailable: Boolean,
    pinSet: Boolean,
    vaultError: String?,
    onSystemAuth: () -> Unit,
    onPinEntered: (String) -> Unit,
    onPinCreated: (String) -> Unit,
    onRetry: () -> Unit,
    onEraseVault: () -> Unit
) {
    var showPinEntry by remember { mutableStateOf(false) }
    var pin by remember { mutableStateOf("") }
    var newPin by remember { mutableStateOf("") }
    var newPin2 by remember { mutableStateOf("") }
    var setupError by remember { mutableStateOf<String?>(null) }
    var confirmErase by remember { mutableStateOf(false) }
    val pinKeyboard = KeyboardOptions(keyboardType = KeyboardType.NumberPassword)

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(Icons.Default.Lock, null, Modifier.size(72.dp), tint = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.height(16.dp))
        Text("FamilyVault", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(8.dp))
        Text(status, style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.height(24.dp))

        when {
            busy -> CircularProgressIndicator()

            vaultError != null -> {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Default.Warning, null)
                        Text("The vault could not be opened", fontWeight = FontWeight.Bold)
                        Text(vaultError)
                        Text(
                            "Nothing has been deleted. If this keeps happening (for example after a phone reset), " +
                                "you can erase this vault and then restore your latest backup from Settings."
                        )
                    }
                }
                Spacer(Modifier.height(16.dp))
                Button(onClick = onRetry, modifier = Modifier.fillMaxWidth()) { Text("Try again") }
                OutlinedButton(
                    onClick = { confirmErase = true },
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)
                ) { Text("Erase vault and start fresh") }
            }

            !systemAuthAvailable && !pinSet -> {
                Text(
                    "This phone has no screen lock or fingerprint set up. Create an app PIN to protect the vault.",
                    style = MaterialTheme.typography.bodyMedium
                )
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    newPin, { newPin = it.filter(Char::isDigit).take(12); setupError = null },
                    label = { Text("New PIN (6-12 digits)") }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation(), keyboardOptions = pinKeyboard,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    newPin2, { newPin2 = it.filter(Char::isDigit).take(12); setupError = null },
                    label = { Text("Repeat PIN") }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation(), keyboardOptions = pinKeyboard,
                    modifier = Modifier.fillMaxWidth()
                )
                setupError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                Spacer(Modifier.height(12.dp))
                Button(onClick = {
                    setupError = when {
                        !AppLockManager.isValidPinFormat(newPin) -> "PIN must be 6 to 12 digits"
                        newPin != newPin2 -> "The PINs don't match"
                        else -> null
                    }
                    if (setupError == null) onPinCreated(newPin)
                }, modifier = Modifier.fillMaxWidth()) { Text("Create PIN and open vault") }
            }

            systemAuthAvailable && !showPinEntry -> {
                Button(onClick = onSystemAuth, modifier = Modifier.fillMaxWidth()) { Text("Unlock with fingerprint / screen lock") }
                if (pinSet) {
                    TextButton(onClick = { showPinEntry = true }) { Text("Use app PIN instead") }
                }
            }

            else -> {
                OutlinedTextField(
                    pin, { pin = it.filter(Char::isDigit).take(12) },
                    label = { Text("App PIN") }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation(), keyboardOptions = pinKeyboard,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(12.dp))
                Button(
                    onClick = { onPinEntered(pin); pin = "" },
                    enabled = pin.length >= 6,
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Unlock") }
                if (systemAuthAvailable) {
                    TextButton(onClick = { showPinEntry = false }) { Text("Use fingerprint / screen lock") }
                }
            }
        }
    }

    if (confirmErase) {
        ConfirmDialog(
            title = "Erase the vault?",
            message = "This permanently deletes every member, document and scanned page stored on this phone. " +
                "It cannot be undone. You can restore a backup file afterwards.",
            confirmLabel = "Erase everything",
            destructive = true,
            requireTyping = "ERASE",
            onConfirm = { confirmErase = false; onEraseVault() },
            onDismiss = { confirmErase = false }
        )
    }
}
