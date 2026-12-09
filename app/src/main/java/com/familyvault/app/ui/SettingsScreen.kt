package com.familyvault.app.ui

import android.Manifest
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.familyvault.app.BuildConfig
import com.familyvault.app.MainActivity
import com.familyvault.app.data.BackupManager
import com.familyvault.app.data.VaultRepository
import com.familyvault.app.security.AppLockManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate

@Composable
fun SettingsScreen(activity: MainActivity, repo: VaultRepository, modifier: Modifier) {
    val scope = rememberCoroutineScope()
    val lock = activity.lockManager
    val backup = remember(repo) { BackupManager(activity.applicationContext, repo) }

    var autoLock by remember { mutableIntStateOf(lock.autoLockMinutes) }
    var pinSet by remember { mutableStateOf(lock.isPinSet) }
    var reminders by remember { mutableStateOf(lock.remindersEnabled) }
    var message by remember { mutableStateOf<String?>(null) }
    var working by remember { mutableStateOf(false) }

    var askNewPin by remember { mutableStateOf(false) }
    var askBackupPassword by remember { mutableStateOf(false) }
    var pendingBackupPassword by remember { mutableStateOf<String?>(null) }
    var restoreUri by remember { mutableStateOf<Uri?>(null) }
    var restorePassword by remember { mutableStateOf<String?>(null) }

    val notifPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) message = "Notifications are blocked, so expiry reminders can't be shown. Allow them in Android settings."
    }

    val createBackupFile = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val pw = pendingBackupPassword
        pendingBackupPassword = null
        if (uri == null || pw == null) return@rememberLauncherForActivityResult
        working = true
        scope.launch {
            message = try {
                "Backup saved: " + backup.export(uri, pw.toCharArray()) +
                    ". Keep the file and its password safe; without the password it cannot be opened."
            } catch (t: Throwable) {
                "Backup failed: ${t.localizedMessage}"
            }
            working = false
        }
    }

    val openBackupFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        restoreUri = uri
    }

    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        message?.let { Text(it, color = MaterialTheme.colorScheme.secondary) }
        if (working) CircularProgressIndicator()

        Text("Auto-lock", fontWeight = FontWeight.Bold)
        Text("The vault always locks when you leave the app. It also locks after this much inactivity:", style = MaterialTheme.typography.bodySmall)
        listOf(1, 2, 5, 15).forEach { m ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                RadioButton(selected = autoLock == m, onClick = { autoLock = m; lock.autoLockMinutes = m })
                Text("$m minute${if (m > 1) "s" else ""}")
            }
        }

        HorizontalDivider()
        Text("App PIN", fontWeight = FontWeight.Bold)
        Text(
            if (pinSet) "An app PIN is set. It can be used instead of fingerprint / screen lock."
            else "No app PIN. Set one so you can still unlock if fingerprint isn't available.",
            style = MaterialTheme.typography.bodySmall
        )
        Row {
            Button(onClick = { askNewPin = true }) { Text(if (pinSet) "Change PIN" else "Set PIN") }
            if (pinSet) {
                Spacer(Modifier.width(8.dp))
                OutlinedButton(onClick = {
                    lock.clearPin()
                    pinSet = false
                    scope.launch { repo.audit("APP_PIN_REMOVED", "SECURITY", null, "App PIN removed") }
                    message = "App PIN removed."
                }) { Text("Remove PIN") }
            }
        }

        HorizontalDivider()
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Expiry reminders", fontWeight = FontWeight.Bold)
                Text(
                    "A notification 30, 7 and 1 day(s) before a document expires. It never shows names or numbers.",
                    style = MaterialTheme.typography.bodySmall
                )
            }
            Switch(checked = reminders, onCheckedChange = { on ->
                reminders = on
                lock.remindersEnabled = on
                if (on && Build.VERSION.SDK_INT >= 33) notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            })
        }

        HorizontalDivider()
        Text("Backup and restore", fontWeight = FontWeight.Bold)
        Text(
            "The vault only lives on this phone. A backup is a single password-protected file " +
                "(AES-256) you can keep on a computer or cloud drive and restore on a new phone.",
            style = MaterialTheme.typography.bodySmall
        )
        Button(onClick = { askBackupPassword = true }, enabled = !working, modifier = Modifier.fillMaxWidth()) {
            Text("Create encrypted backup")
        }
        OutlinedButton(
            onClick = { activity.beginExternalActivity(); openBackupFile.launch(arrayOf("*/*")) },
            enabled = !working,
            modifier = Modifier.fillMaxWidth()
        ) { Text("Restore from backup") }

        HorizontalDivider()
        Text("About", fontWeight = FontWeight.Bold)
        Text("FamilyVault ${BuildConfig.VERSION_NAME} (build ${BuildConfig.VERSION_CODE})", style = MaterialTheme.typography.bodySmall)
        Text(
            "Records are stored in an SQLCipher-encrypted database whose key is protected by this phone's secure hardware. " +
                "Screenshots are blocked inside the app.",
            style = MaterialTheme.typography.bodySmall
        )
    }

    if (askNewPin) {
        SecretEntryDialog(
            title = if (pinSet) "Change app PIN" else "Set app PIN",
            message = "Use 6 to 12 digits.",
            label = "PIN",
            numeric = true,
            confirm = true,
            validate = { if (AppLockManager.isValidPinFormat(it)) null else "PIN must be 6 to 12 digits" },
            onSubmit = { pin ->
                askNewPin = false
                scope.launch {
                    withContext(Dispatchers.Default) { lock.setPin(pin) }
                    repo.audit("APP_PIN_SET", "SECURITY", null, if (pinSet) "App PIN changed" else "App PIN created")
                    pinSet = true
                    message = "App PIN saved."
                }
            },
            onDismiss = { askNewPin = false }
        )
    }

    if (askBackupPassword) {
        SecretEntryDialog(
            title = "Backup password",
            message = "Choose a password for this backup file (at least ${BackupManager.MIN_PASSWORD} characters). " +
                "It cannot be recovered if you forget it.",
            label = "Password",
            numeric = false,
            confirm = true,
            validate = { if (it.length >= BackupManager.MIN_PASSWORD) null else "Use at least ${BackupManager.MIN_PASSWORD} characters" },
            onSubmit = { pw ->
                askBackupPassword = false
                pendingBackupPassword = pw
                activity.beginExternalActivity()
                createBackupFile.launch("FamilyVault-backup-${LocalDate.now()}.fvbk")
            },
            onDismiss = { askBackupPassword = false }
        )
    }

    restoreUri?.let { uri ->
        if (restorePassword == null) {
            SecretEntryDialog(
                title = "Backup password",
                message = "Enter the password used when this backup was created.",
                label = "Password",
                numeric = false,
                confirm = false,
                validate = { if (it.isNotEmpty()) null else "Enter the password" },
                onSubmit = { restorePassword = it },
                onDismiss = { restoreUri = null }
            )
        } else {
            ConfirmDialog(
                title = "Replace the current vault?",
                message = "Everything currently in the vault will be replaced by the backup's contents. " +
                    "The activity log is kept. Consider creating a backup of the current vault first.",
                confirmLabel = "Restore",
                destructive = true,
                requireTyping = "RESTORE",
                onConfirm = {
                    val pw = restorePassword
                    restoreUri = null
                    restorePassword = null
                    if (pw != null) {
                        working = true
                        scope.launch {
                            message = try {
                                "Restored " + backup.restore(uri, pw.toCharArray()) + "."
                            } catch (t: Throwable) {
                                "Restore failed: ${t.localizedMessage}"
                            }
                            working = false
                        }
                    }
                },
                onDismiss = { restoreUri = null; restorePassword = null }
            )
        }
    }
}
