package com.familyvault.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.familyvault.app.data.VaultRepository
import kotlinx.coroutines.launch

@Composable
fun ActivityScreen(repo: VaultRepository, modifier: Modifier) {
    val scope = rememberCoroutineScope()
    val entries by rememberListFlow(repo) { repo.auditLog(300) }
    var verifyResult by remember { mutableStateOf<String?>(null) }

    LazyColumn(modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    "Every unlock, lock, change, view, backup and restore is recorded here. " +
                        "Entries are chained with SHA-256, so editing or deleting an old entry is detectable.",
                    style = MaterialTheme.typography.bodySmall
                )
                OutlinedButton(onClick = {
                    scope.launch {
                        val (ok, n) = repo.verifyAuditChain()
                        verifyResult = if (ok) "Integrity check passed ($n entries)." else "WARNING: the activity log has been altered."
                    }
                }, modifier = Modifier.fillMaxWidth()) { Text("Verify log integrity") }
                verifyResult?.let {
                    Text(it, color = if (it.startsWith("WARNING")) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                }
            }
        }
        if (entries.isEmpty()) item { Text("No activity yet.") }
        items(entries, key = { it.logId }) { e ->
            OutlinedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(10.dp)) {
                    Text(e.action.replace('_', ' ').lowercase().replaceFirstChar { it.uppercase() }, fontWeight = FontWeight.Bold)
                    Text(e.details, style = MaterialTheme.typography.bodySmall)
                    Text("${formatTimestamp(e.timestamp)} • ${e.actor}", style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}
