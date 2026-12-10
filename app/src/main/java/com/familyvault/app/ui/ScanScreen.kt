package com.familyvault.app.ui

import android.app.Activity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.familyvault.app.MainActivity
import com.familyvault.app.crypto.VaultCryptoManager
import com.familyvault.app.data.ExpiringDocument
import com.familyvault.app.data.SaveOutcome
import com.familyvault.app.data.VaultRepository
import com.familyvault.app.domain.ParsedDocumentPayload
import com.familyvault.app.scanner.EncryptedPageAttachment
import com.familyvault.app.scanner.ScanAndVoiceProcessor
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import com.familyvault.app.importer.ImportStagingStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Scan form state, kept above the tab so switching tabs doesn't lose a scan in progress. */
class ScanDraft {
    var name by mutableStateOf("")
    var subType by mutableStateOf("")
    var category by mutableStateOf("NATIONAL_ID")
    var number by mutableStateOf("")
    var authority by mutableStateOf("")
    var issue by mutableStateOf("")
    var expiry by mutableStateOf("")
    var tags by mutableStateOf("{}")
    var mobile by mutableStateOf<String?>(null)
    var rawText by mutableStateOf("")
    var pages by mutableStateOf<List<EncryptedPageAttachment>>(emptyList())
    var banner by mutableStateOf("Scan an ID card or certificate, or type the details below.")

    fun fill(p: ParsedDocumentPayload, newPages: List<EncryptedPageAttachment>) {
        name = p.extractedName; category = p.docCategory; subType = p.docSubType; number = p.documentNumber
        authority = p.issuingAuthority; issue = p.issueDate.orEmpty(); expiry = p.expiryDate.orEmpty()
        tags = p.extraAttributesJson; mobile = p.linkedMobile; rawText = p.rawText; pages = newPages
    }

    fun toPayload() = ParsedDocumentPayload(
        category,
        subType.ifBlank { "General Document" },
        authority.ifBlank { "Institutional Authority" },
        name.trim().ifBlank { "Unknown Member" },
        number.trim().ifBlank { "UNPARSED-NO" },
        issue.trim().ifBlank { null },
        expiry.trim().ifBlank { null },
        mobile,
        tags.ifBlank { "{}" },
        rawText.ifBlank { "$name $number" }
    )

    fun clear() {
        name = ""; subType = ""; category = "NATIONAL_ID"; number = ""; authority = ""; issue = ""; expiry = ""
        tags = "{}"; mobile = null; rawText = ""; pages = emptyList()
    }
}

@Composable
fun ScanScreen(activity: MainActivity, repo: VaultRepository, draft: ScanDraft, modifier: Modifier, onImportFolder: () -> Unit) {
    val scope = rememberCoroutineScope()
    val crypto = remember { VaultCryptoManager(activity.applicationContext) }
    var mismatch by remember { mutableStateOf<SaveOutcome.NeedsConfirmation?>(null) }
    var expiring by remember { mutableStateOf<List<ExpiringDocument>>(emptyList()) }
    var saving by remember { mutableStateOf(false) }
    val docs by rememberListFlow(repo) { repo.documents() }

    var waitingForReview by remember { mutableStateOf(0) }
    LaunchedEffect(docs) {
        expiring = repo.expiringDocuments(withinDays = 60)
        waitingForReview = withContext(Dispatchers.IO) { ImportStagingStore(activity).ids().size }
    }

    val scannerLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { res ->
        if (res.resultCode != Activity.RESULT_OK) return@rememberLauncherForActivityResult
        val uris = GmsDocumentScanningResult.fromActivityResultIntent(res.data)?.pages?.map { it.imageUri }.orEmpty()
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        draft.banner = "Reading ${uris.size} page(s)..."
        scope.launch {
            try {
                if (draft.pages.isNotEmpty()) repo.discardPages(draft.pages)
                val out = ScanAndVoiceProcessor.processScannedDocumentPages(activity, uris, crypto)
                draft.fill(out.parsedPayload, out.attachments)
                val p = out.parsedPayload
                draft.banner = "Detected ${p.docSubType} for '${p.extractedName}'. Check the details, then save."
            } catch (t: Throwable) {
                draft.banner = "Scan error: ${t.localizedMessage}"
            }
        }
    }

    fun handleOutcome(outcome: SaveOutcome) {
        when (outcome) {
            is SaveOutcome.Saved -> {
                draft.clear()
                draft.banner = "Saved to ${outcome.memberName}: ${outcome.message}"
            }
            is SaveOutcome.NeedsConfirmation -> mismatch = outcome
        }
    }

    LazyColumn(
        modifier.fillMaxSize().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        if (expiring.isNotEmpty()) {
            item {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer)) {
                    Column(Modifier.padding(12.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("Expiring soon", fontWeight = FontWeight.Bold)
                        expiring.take(5).forEach { e ->
                            Text("${e.memberName}: ${e.document.docSubType} • ${expiryLabel(e.daysLeft)}", style = MaterialTheme.typography.bodySmall)
                        }
                        if (expiring.size > 5) Text("+${expiring.size - 5} more", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
        item {
            Button(
                onClick = {
                    val opts = GmsDocumentScannerOptions.Builder()
                        .setGalleryImportAllowed(true)
                        .setPageLimit(4)
                        .setResultFormats(GmsDocumentScannerOptions.RESULT_FORMAT_JPEG)
                        .setScannerMode(GmsDocumentScannerOptions.SCANNER_MODE_FULL)
                        .build()
                    GmsDocumentScanning.getClient(opts).getStartScanIntent(activity)
                        .addOnSuccessListener {
                            activity.beginExternalActivity()
                            scannerLauncher.launch(IntentSenderRequest.Builder(it).build())
                        }
                        .addOnFailureListener { draft.banner = "Scanner unavailable: ${it.localizedMessage}" }
                },
                modifier = Modifier.fillMaxWidth()
            ) { Text("Scan ID card or certificate", fontWeight = FontWeight.Bold) }
        }
        item {
            OutlinedButton(onClick = onImportFolder, modifier = Modifier.fillMaxWidth()) {
                Text(if (waitingForReview > 0) "Import folder • $waitingForReview file(s) waiting for review" else "Import existing documents folder")
            }
        }
        item { Text(draft.banner, color = MaterialTheme.colorScheme.secondary, style = MaterialTheme.typography.bodySmall) }
        item {
            OutlinedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(draft.name, { draft.name = it }, label = { Text("Holder name") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(draft.subType, { draft.subType = it }, label = { Text("Document type") }, modifier = Modifier.weight(1f), singleLine = true)
                        OutlinedTextField(draft.number, { draft.number = it }, label = { Text("Document no.") }, modifier = Modifier.weight(1f), singleLine = true)
                    }
                    OutlinedTextField(draft.authority, { draft.authority = it }, label = { Text("Issuing authority") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(draft.issue, { draft.issue = it }, label = { Text("Issue date") }, modifier = Modifier.weight(1f), singleLine = true)
                        OutlinedTextField(draft.expiry, { draft.expiry = it }, label = { Text("Expiry (dd/mm/yyyy)") }, modifier = Modifier.weight(1f), singleLine = true)
                    }
                    OutlinedTextField(draft.tags, { draft.tags = it }, label = { Text("Extra details (blood group, IFSC, etc.)") }, modifier = Modifier.fillMaxWidth())
                    if (draft.pages.isNotEmpty()) Text("${draft.pages.size} encrypted page(s) ready to attach", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        item {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = {
                        scope.launch { repo.discardPages(draft.pages); draft.clear(); draft.banner = "Form cleared." }
                    },
                    modifier = Modifier.weight(1f)
                ) { Text("Clear") }
                Button(
                    enabled = !saving && (draft.name.isNotBlank() || draft.number.isNotBlank()),
                    onClick = {
                        saving = true
                        scope.launch {
                            try {
                                handleOutcome(repo.saveDocument(draft.toPayload(), draft.pages))
                            } catch (t: Throwable) {
                                draft.banner = "Save failed: ${t.localizedMessage}"
                            } finally {
                                saving = false
                            }
                        }
                    },
                    modifier = Modifier.weight(2f)
                ) { Text("Save to vault") }
            }
        }
        item { Text("Recently updated", fontWeight = FontWeight.Bold) }
        items(docs.take(10), key = { it.docId }) { d ->
            Text("• ${d.docSubType} • ${d.nameOnDocument} (v${d.versionNumber})", style = MaterialTheme.typography.bodySmall)
        }
    }

    mismatch?.let { m ->
        AlertDialog(
            onDismissRequest = { mismatch = null },
            icon = { Icon(Icons.Default.Warning, null) },
            title = { Text("Is this the same person?") },
            text = {
                Text(
                    "Scanned name: '${m.alert.extractedRawName}'\nExisting member: '${m.alert.candidateMember.canonicalName}'\n" +
                        "Why: ${m.alert.matchReason}"
                )
            },
            confirmButton = {
                Button(onClick = {
                    mismatch = null
                    scope.launch {
                        try {
                            handleOutcome(repo.saveToExistingMember(m.alert, m.payload, draft.pages))
                        } catch (t: Throwable) {
                            draft.banner = "Save failed: ${t.localizedMessage}"
                        }
                    }
                }) { Text("Same person") }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = { mismatch = null }) { Text("Cancel") }
                    OutlinedButton(onClick = {
                        mismatch = null
                        scope.launch {
                            try {
                                handleOutcome(repo.saveAsNewMember(m.alert.extractedRawName, m.payload, draft.pages))
                            } catch (t: Throwable) {
                                draft.banner = "Save failed: ${t.localizedMessage}"
                            }
                        }
                    }) { Text("New person") }
                }
            }
        )
    }
}
