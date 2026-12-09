package com.familyvault.app.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.familyvault.app.data.VaultRepository
import com.familyvault.app.data.local.DocumentAttachmentEntity
import com.familyvault.app.data.local.DocumentEntity
import com.familyvault.app.domain.ExpiryDates
import kotlinx.coroutines.launch

@Composable
fun DocumentDetailDialog(repo: VaultRepository, doc: DocumentEntity, memberName: String, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    val pages by rememberListFlow(doc.docId) { repo.attachments(doc.docId) }
    val history by rememberListFlow(doc.docId) { repo.history(doc.docId) }
    var editing by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(doc.docId) { repo.recordDocumentViewed(doc) }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(doc.docSubType, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                Text("Member: $memberName")
                Field("Name on document", doc.nameOnDocument)
                Field("Document no.", doc.documentNumber)
                Field("Issuing authority", doc.issuingAuthority)
                doc.issueDate?.let { Field("Issue date", it) }
                doc.expiryDate?.let { exp ->
                    val days = ExpiryDates.daysUntil(exp)
                    Field("Expiry", exp + (days?.let { " (${expiryLabel(it)})" } ?: ""))
                }
                doc.linkedMobile?.let { Field("Linked mobile", it) }
                Field("Extra details", doc.extraAttributesJson)
                Field("Version", "v${doc.versionNumber} • updated ${formatTimestamp(doc.updatedAt)}")
                message?.let { Text(it, color = MaterialTheme.colorScheme.error) }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { editing = true }) { Text("Edit") }
                    OutlinedButton(
                        onClick = { confirmDelete = true },
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)
                    ) { Text("Delete") }
                    TextButton(onClick = onDismiss) { Text("Close") }
                }

                HorizontalDivider()
                val current = pages.filter { it.fileRole == VaultRepository.ROLE_CURRENT }
                val archived = pages.filter { it.fileRole != VaultRepository.ROLE_CURRENT }
                Text("Scanned pages (${current.size})", fontWeight = FontWeight.Bold)
                if (current.isEmpty()) Text("No pages attached.", style = MaterialTheme.typography.bodySmall)
                current.forEach { PageImage(repo, it) }
                if (archived.isNotEmpty()) {
                    Text("Older versions' pages (${archived.size})", fontWeight = FontWeight.Bold)
                    archived.forEach { a ->
                        Text(a.fileRole.replace("ARCHIVED_V", "Version "), style = MaterialTheme.typography.bodySmall)
                        PageImage(repo, a)
                    }
                }
                if (history.isNotEmpty()) {
                    HorizontalDivider()
                    Text("Version history", fontWeight = FontWeight.Bold)
                    history.forEach { h ->
                        Text(
                            "v${h.versionNumber}: no. ${h.oldDocumentNumber}" +
                                (h.oldExpiryDate?.let { ", expiry $it" } ?: "") +
                                " • replaced ${formatTimestamp(h.archivedAt)}",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            }
        }
    }

    if (editing) {
        EditDocumentDialog(doc, onDismiss = { editing = false }) { updated ->
            editing = false
            scope.launch {
                try {
                    repo.updateDocument(updated)
                    onDismiss()
                } catch (t: Throwable) {
                    message = "Could not save: ${t.localizedMessage}"
                }
            }
        }
    }
    if (confirmDelete) {
        ConfirmDialog(
            title = "Delete this document?",
            message = "${doc.docSubType} and its scanned pages will be permanently removed from the vault.",
            confirmLabel = "Delete",
            destructive = true,
            onConfirm = {
                confirmDelete = false
                scope.launch { repo.deleteDocument(doc); onDismiss() }
            },
            onDismiss = { confirmDelete = false }
        )
    }
}

@Composable
private fun Field(label: String, value: String) {
    Column {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.secondary)
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun PageImage(repo: VaultRepository, attachment: DocumentAttachmentEntity) {
    val state by produceState<Pair<Boolean, Bitmap?>>(Pair(false, null), attachment.attachmentId) {
        value = Pair(true, repo.loadPage(attachment))
    }
    val (loaded, bmp) = state
    when {
        !loaded -> Text("Decrypting page ${attachment.pageOrder}...", style = MaterialTheme.typography.bodySmall)
        bmp == null -> Text("Page ${attachment.pageOrder} could not be decrypted or failed its integrity check.", color = MaterialTheme.colorScheme.error)
        else -> Image(
            bitmap = bmp.asImageBitmap(),
            contentDescription = "Page ${attachment.pageOrder}",
            contentScale = ContentScale.FillWidth,
            modifier = Modifier.fillMaxWidth().heightIn(max = 900.dp)
        )
    }
}

@Composable
fun EditDocumentDialog(doc: DocumentEntity, onDismiss: () -> Unit, onSave: (DocumentEntity) -> Unit) {
    var subType by remember { mutableStateOf(doc.docSubType) }
    var name by remember { mutableStateOf(doc.nameOnDocument) }
    var number by remember { mutableStateOf(doc.documentNumber) }
    var authority by remember { mutableStateOf(doc.issuingAuthority) }
    var issue by remember { mutableStateOf(doc.issueDate.orEmpty()) }
    var expiry by remember { mutableStateOf(doc.expiryDate.orEmpty()) }
    var tags by remember { mutableStateOf(doc.extraAttributesJson) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Edit document") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedTextField(subType, { subType = it }, label = { Text("Document type") }, singleLine = true)
                OutlinedTextField(name, { name = it }, label = { Text("Name on document") }, singleLine = true)
                OutlinedTextField(number, { number = it }, label = { Text("Document no.") }, singleLine = true)
                OutlinedTextField(authority, { authority = it }, label = { Text("Issuing authority") }, singleLine = true)
                OutlinedTextField(issue, { issue = it }, label = { Text("Issue date") }, singleLine = true)
                OutlinedTextField(expiry, { expiry = it }, label = { Text("Expiry (dd/mm/yyyy)") }, singleLine = true)
                OutlinedTextField(tags, { tags = it }, label = { Text("Extra details") })
            }
        },
        confirmButton = {
            Button(onClick = {
                onSave(
                    doc.copy(
                        docSubType = subType.trim().ifBlank { doc.docSubType },
                        nameOnDocument = name.trim(),
                        documentNumber = number.trim().ifBlank { "UNPARSED-NO" },
                        issuingAuthority = authority.trim(),
                        issueDate = issue.trim().ifBlank { null },
                        expiryDate = expiry.trim().ifBlank { null },
                        extraAttributesJson = tags.ifBlank { "{}" }
                    )
                )
            }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}
