package com.familyvault.app.ui

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.familyvault.app.MainActivity
import com.familyvault.app.data.VaultRepository
import com.familyvault.app.domain.ParsedDocumentPayload
import com.familyvault.app.importer.FolderScanWorker
import com.familyvault.app.importer.GroupKind
import com.familyvault.app.importer.ImportCommitItem
import com.familyvault.app.importer.ImportGroup
import com.familyvault.app.importer.ImportPlanner
import com.familyvault.app.importer.ImportStagingStore
import com.familyvault.app.importer.MemberRef
import com.familyvault.app.importer.MemberTarget
import com.familyvault.app.importer.StagedDocument
import com.familyvault.app.scanner.EncryptedPageAttachment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class ScanProgress(val running: Boolean, val done: Int, val total: Int, val staged: Int, val skipped: Int, val failed: Int, val error: String?)

/**
 * Folder import: pick a folder that has one sub-folder per family member, scan it in the
 * background, then review what was read before anything is saved to the vault.
 */
@Composable
fun ImportScreen(activity: MainActivity, repo: VaultRepository, modifier: Modifier, onClose: () -> Unit) {
    val ctx = activity.applicationContext
    val scope = rememberCoroutineScope()
    val store = remember { ImportStagingStore(ctx) }
    var treeUri by remember { mutableStateOf(store.treeUri) }
    var staged by remember { mutableStateOf<List<StagedDocument>>(emptyList()) }
    var members by remember { mutableStateOf<List<MemberRef>>(emptyList()) }
    var progress by remember { mutableStateOf(ScanProgress(false, 0, 0, 0, 0, 0, null)) }
    var banner by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var reloadTick by remember { mutableStateOf(0) }

    // User decisions on the review screen.
    val groupTargets = remember { mutableStateMapOf<String, MemberTarget?>() }
    val docTargets = remember { mutableStateMapOf<String, MemberTarget>() }
    val edits = remember { mutableStateMapOf<String, ParsedDocumentPayload>() }
    val excluded = remember { mutableStateListOf<String>() }
    val reviewed = remember { mutableStateListOf<String>() }

    var pickingFor by remember { mutableStateOf<Pair<String, List<MemberRef>>?>(null) } // (group key or "doc:<id>", suggestions)
    var editing by remember { mutableStateOf<StagedDocument?>(null) }
    var confirmDiscard by remember { mutableStateOf(false) }

    BackHandler { onClose() }

    LaunchedEffect(reloadTick) {
        val dir = repo.memberDirectory()
        members = dir.map { (m, names) -> MemberRef(m.memberId, m.canonicalName, names) }
        staged = withContext(Dispatchers.IO) { store.readAll() }
    }

    // Poll the background scan; reload staged results as they arrive.
    LaunchedEffect(Unit) {
        var lastStaged = -1
        var wasRunning = false
        while (true) {
            val info = withContext(Dispatchers.IO) {
                try { WorkManager.getInstance(ctx).getWorkInfosForUniqueWork(FolderScanWorker.WORK_NAME).get().firstOrNull() } catch (_: Throwable) { null }
            }
            val running = info?.state == WorkInfo.State.RUNNING || info?.state == WorkInfo.State.ENQUEUED
            val data = if (running) info?.progress else info?.outputData
            progress = ScanProgress(
                running = running,
                done = data?.getInt(FolderScanWorker.P_DONE, 0) ?: 0,
                total = data?.getInt(FolderScanWorker.P_TOTAL, 0) ?: 0,
                staged = data?.getInt(FolderScanWorker.P_STAGED, 0) ?: 0,
                skipped = data?.getInt(FolderScanWorker.P_SKIPPED, 0) ?: 0,
                failed = data?.getInt(FolderScanWorker.P_FAILED, 0) ?: 0,
                error = if (info?.state == WorkInfo.State.FAILED) info?.outputData?.getString(FolderScanWorker.KEY_ERROR) ?: "Scan failed" else null
            )
            if (progress.staged + progress.failed != lastStaged || (wasRunning && !running)) {
                lastStaged = progress.staged + progress.failed
                staged = withContext(Dispatchers.IO) { store.readAll() }
            }
            wasRunning = running
            delay(if (running) 1200 else 3000)
        }
    }

    val groups = remember(staged, members) { ImportPlanner.group(staged, members) }
    LaunchedEffect(groups) {
        groups.forEach { g -> if (!groupTargets.containsKey(g.key)) groupTargets[g.key] = g.defaultTarget }
    }
    val failedDocs = staged.filter { it.failed }

    fun targetFor(doc: StagedDocument, g: ImportGroup): MemberTarget? = docTargets[doc.id] ?: groupTargets[g.key]
    val included = groups.flatMap { g -> g.docs.filter { it.id !in excluded }.map { it to g } }
    val pending = groups.filter { g -> g.docs.any { it.id !in excluded && docTargets[it.id] == null } && groupTargets[g.key] == null }
    val needsReview = included.count { (d, _) -> d.needsReview && d.id !in reviewed }

    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        try {
            ctx.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: SecurityException) {
        }
        store.treeUri = uri
        treeUri = uri
        banner = "Folder selected. Tap \"Scan folder\" to read the documents."
    }

    fun startScan() {
        val uri = treeUri ?: return
        scope.launch {
            busy = true
            try {
                val hashes = repo.importedSourceHashes()
                withContext(Dispatchers.IO) { store.writeKnownSourceHashes(hashes) }
                FolderScanWorker.start(ctx, uri)
                banner = "Scanning in the background. You can leave this screen; you'll get a notification when it's done."
            } catch (t: Throwable) {
                banner = "Couldn't start the scan: ${t.localizedMessage}"
            } finally {
                busy = false
            }
        }
    }

    fun commit() {
        scope.launch {
            busy = true
            try {
                val items = included.mapNotNull { (d, g) ->
                    val target = targetFor(d, g) ?: return@mapNotNull null
                    val aliases = if (docTargets[d.id] == null) ImportPlanner.aliasesFor(g, target) else emptyList()
                    ImportCommitItem(d, edits[d.id] ?: d.payload, target, aliases)
                }
                val result = repo.commitImport(items, store)
                banner = result.summary()
                groupTargets.clear(); docTargets.clear(); edits.clear(); excluded.clear(); reviewed.clear()
                reloadTick++
            } catch (t: Throwable) {
                banner = "Import failed: ${t.localizedMessage}"
            } finally {
                busy = false
            }
        }
    }

    LazyColumn(modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onClose) { Text("< Back") }
                Text("Import documents folder", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            }
        }
        item {
            OutlinedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Pick the folder that has one sub-folder per family member (for example Documents/Family/Siraj, " +
                            "Documents/Family/Ayesha). Every photo and PDF is read on this phone; nothing is uploaded. " +
                            "You review everything before it is saved, and files already imported are skipped.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        "Folder: " + (treeUri?.let { folderLabel(it) } ?: "none selected"),
                        fontWeight = FontWeight.Bold
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            enabled = !progress.running,
                            onClick = { activity.beginExternalActivity(); folderPicker.launch(treeUri) }
                        ) { Text(if (treeUri == null) "Choose folder" else "Change folder") }
                        if (progress.running) {
                            OutlinedButton(onClick = { FolderScanWorker.cancel(ctx) }) { Text("Stop scan") }
                        } else {
                            Button(enabled = treeUri != null && !busy, onClick = { startScan() }) {
                                Text(if (staged.isEmpty()) "Scan folder" else "Scan again")
                            }
                        }
                    }
                    if (progress.running) {
                        if (progress.total > 0) {
                            LinearProgressIndicator(progress = { progress.done.toFloat() / progress.total }, modifier = Modifier.fillMaxWidth())
                            Text(
                                "Read ${progress.done} of ${progress.total} files • ${progress.staged} ready • ${progress.skipped} already imported or duplicate • ${progress.failed} unreadable",
                                style = MaterialTheme.typography.bodySmall
                            )
                        } else {
                            LinearProgressIndicator(Modifier.fillMaxWidth())
                            Text("Looking for documents…", style = MaterialTheme.typography.bodySmall)
                        }
                    } else if (progress.total > 0 && progress.error == null) {
                        Text(
                            "Last scan: ${progress.total} files, ${progress.staged} new, ${progress.skipped} skipped (already imported or duplicate), ${progress.failed} unreadable.",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    progress.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            }
        }
        banner?.let { b -> item { Text(b, color = MaterialTheme.colorScheme.secondary, style = MaterialTheme.typography.bodySmall) } }

        if (groups.isNotEmpty()) {
            item {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
                    Column(Modifier.padding(12.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("Review before saving", fontWeight = FontWeight.Bold)
                        Text("${included.size} document(s) for ${groups.size} person(s)", style = MaterialTheme.typography.bodySmall)
                        if (pending.isNotEmpty()) Text("${pending.size} name(s) need your answer below", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                        if (needsReview > 0) Text("$needsReview document(s) marked \"Check\" were hard to read; tap them to confirm the details", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }

        items(groups, key = { it.key }) { g ->
            GroupCard(
                g = g,
                target = groupTargets[g.key],
                groups = groups,
                groupTargets = groupTargets,
                docTargets = docTargets,
                edits = edits,
                excluded = excluded,
                reviewed = reviewed,
                onSetTarget = { groupTargets[g.key] = it },
                onPick = { pickingFor = g.key to g.suggestions.map { it.item } },
                onPickDoc = { d ->
                    val name = (edits[d.id] ?: d.payload).extractedName
                    pickingFor = "doc:${d.id}" to (listOfNotNull(ImportPlanner.exactMatch(name, members)) + ImportPlanner.suggestions(name, members).map { it.item }).distinct()
                },
                onEdit = { editing = it }
            )
        }

        if (failedDocs.isNotEmpty()) {
            item { Text("Couldn't read (${failedDocs.size})", fontWeight = FontWeight.Bold) }
            items(failedDocs, key = { "f" + it.id }) { d ->
                OutlinedCard(Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(10.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(d.relativePath, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Bold)
                            Text(d.error.orEmpty(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                        }
                        TextButton(onClick = { scope.launch { withContext(Dispatchers.IO) { store.remove(d, true) }; reloadTick++ } }) { Text("Dismiss") }
                    }
                }
            }
        }

        if (staged.isNotEmpty()) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(bottom = 24.dp)) {
                    Button(
                        enabled = !busy && !progress.running && pending.isEmpty() && included.isNotEmpty(),
                        onClick = { commit() },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text(if (busy) "Saving…" else "Save ${included.size} document(s) to vault", fontWeight = FontWeight.Bold) }
                    if (pending.isNotEmpty()) Text("Answer the highlighted name questions first.", style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(enabled = !busy && !progress.running, onClick = { confirmDiscard = true }, modifier = Modifier.fillMaxWidth()) {
                        Text("Discard scan results")
                    }
                }
            }
        }
    }

    pickingFor?.let { (key, suggested) ->
        val group = groups.firstOrNull { it.key == key }
        val doc = if (key.startsWith("doc:")) staged.firstOrNull { it.id == key.removePrefix("doc:") } else null
        val defaultNew = doc?.let { (edits[it.id] ?: it.payload).extractedName.takeIf { n -> n != "Unknown Member" } } ?: group?.displayName.orEmpty()
        MemberPickerDialog(
            title = if (doc != null) "Save \"${doc.fileName}\" to…" else "Save \"${group?.displayName?.ifBlank { "these files" }}\" to…",
            suggested = suggested,
            members = members,
            defaultNewName = defaultNew,
            onDismiss = { pickingFor = null },
            onPick = { t ->
                if (doc != null) docTargets[doc.id] = t else groupTargets[key] = t
                pickingFor = null
            }
        )
    }

    editing?.let { d ->
        ReviewDocumentDialog(
            repo = repo,
            doc = d,
            payload = edits[d.id] ?: d.payload,
            onDismiss = { editing = null },
            onSave = { p -> edits[d.id] = p; if (d.id !in reviewed) reviewed += d.id; editing = null }
        )
    }

    if (confirmDiscard) {
        ConfirmDialog(
            title = "Discard scan results?",
            message = "This removes the ${staged.size} scanned file(s) waiting for review. Your original folder is not touched, and you can scan it again.",
            confirmLabel = "Discard",
            destructive = true,
            onConfirm = {
                confirmDiscard = false
                scope.launch {
                    withContext(Dispatchers.IO) { store.clear() }
                    groupTargets.clear(); docTargets.clear(); edits.clear(); excluded.clear(); reviewed.clear()
                    banner = "Scan results discarded."
                    reloadTick++
                }
            },
            onDismiss = { confirmDiscard = false }
        )
    }
}

@Composable
private fun GroupCard(
    g: ImportGroup,
    target: MemberTarget?,
    groups: List<ImportGroup>,
    groupTargets: MutableMap<String, MemberTarget?>,
    docTargets: Map<String, MemberTarget>,
    edits: Map<String, ParsedDocumentPayload>,
    excluded: MutableList<String>,
    reviewed: List<String>,
    onSetTarget: (MemberTarget) -> Unit,
    onPick: () -> Unit,
    onPickDoc: (StagedDocument) -> Unit,
    onEdit: (StagedDocument) -> Unit
) {
    val pendingColors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer)
    Card(Modifier.fillMaxWidth(), colors = if (target == null) pendingColors else CardDefaults.cardColors()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            val title = when (g.kind) {
                GroupKind.FOLDER -> "Folder \"${g.displayName}\""
                GroupKind.NAME_ON_DOCUMENT -> "Name on documents: ${g.displayName}"
                GroupKind.UNASSIGNED -> "Files without a member folder or readable name"
            }
            Text("$title • ${g.docs.size} file(s)", fontWeight = FontWeight.Bold)

            when {
                target != null -> {
                    val label = when (target) {
                        is MemberTarget.Existing -> "Will be saved to existing member ${target.displayName}" +
                            if (g.exact?.id == target.memberId) " (same name)" else ""
                        is MemberTarget.New -> "Will create new member ${target.displayName}"
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(label, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                        TextButton(onClick = onPick) { Text("Change") }
                    }
                }
                g.suggestions.isNotEmpty() -> {
                    Text("\"${g.displayName}\" looks like a member you already have. Move these documents there?", style = MaterialTheme.typography.bodyMedium)
                    g.suggestions.forEach { c ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(c.name, fontWeight = FontWeight.Bold)
                                Text("${c.reason} • ${(c.score * 100).toInt()}% similar", style = MaterialTheme.typography.bodySmall)
                            }
                            Button(onClick = { onSetTarget(MemberTarget.Existing(c.item.id, c.item.name)) }) { Text("Move to ${c.item.name}") }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { onSetTarget(MemberTarget.New(g.displayName)) }) { Text("Different person") }
                        TextButton(onClick = onPick) { Text("Other…") }
                    }
                }
                else -> {
                    Text("Choose who these documents belong to.", style = MaterialTheme.typography.bodyMedium)
                    Button(onClick = onPick) { Text("Choose member") }
                }
            }

            // Similar folders in this same scan (e.g. "Siraj" and "Seeraj").
            g.similarGroupKeys.mapNotNull { k -> groups.firstOrNull { it.key == k } }.forEach { other ->
                val otherTarget = groupTargets[other.key]
                val alreadyTogether = target != null && otherTarget != null && sameTarget(target, otherTarget)
                if (!alreadyTogether) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "Looks like the same person as folder \"${other.displayName}\" in this scan.",
                            style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = {
                            val t = otherTarget ?: target ?: MemberTarget.New(other.displayName)
                            groupTargets[other.key] = t
                            onSetTarget(t)
                        }) { Text("Combine") }
                    }
                }
            }

            HorizontalDivider()
            g.docs.forEach { d ->
                val p = edits[d.id] ?: d.payload
                val include = d.id !in excluded
                val override = docTargets[d.id]
                val mismatch = ImportPlanner.nameMismatch(d.copy(payload = p), g)
                Row(verticalAlignment = Alignment.Top) {
                    Checkbox(checked = include, onCheckedChange = { if (it) excluded.remove(d.id) else excluded.add(d.id) })
                    Column(Modifier.weight(1f).padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        val flag = when {
                            d.id in reviewed -> "Checked"
                            d.needsReview -> "Check"
                            else -> "OK"
                        }
                        Text("${p.docSubType} • ${(d.score * 100).toInt()}% • $flag", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodyMedium,
                            color = if (d.needsReview && d.id !in reviewed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
                        Text("No. ${p.documentNumber} • ${p.extractedName}", style = MaterialTheme.typography.bodySmall)
                        p.expiryDate?.let { Text("Expiry $it", style = MaterialTheme.typography.bodySmall) }
                        Text(d.relativePath + " • ${d.pages.size} page(s)", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.secondary)
                        d.issues.filter { d.id !in reviewed }.take(3).forEach {
                            Text("• " + it.removePrefix("!"), style = MaterialTheme.typography.labelSmall,
                                color = if (it.startsWith("!")) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.secondary)
                        }
                        if (override != null) Text("Will be saved to ${override.displayName} instead", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
                        Row {
                            TextButton(onClick = { onEdit(d) }) { Text(if (d.needsReview) "Check details" else "View / edit") }
                            if (mismatch || override != null) TextButton(onClick = { onPickDoc(d) }) { Text("Move to…") }
                        }
                    }
                }
            }
        }
    }
}

private fun sameTarget(a: MemberTarget, b: MemberTarget): Boolean = when {
    a is MemberTarget.Existing && b is MemberTarget.Existing -> a.memberId == b.memberId
    a is MemberTarget.New && b is MemberTarget.New -> a.displayName.equals(b.displayName, ignoreCase = true)
    else -> false
}

private fun folderLabel(uri: Uri): String = try {
    DocumentsContract.getTreeDocumentId(uri).substringAfter(':').ifBlank { "Internal storage" }
} catch (_: Throwable) {
    uri.lastPathSegment ?: uri.toString()
}

@Composable
private fun MemberPickerDialog(
    title: String,
    suggested: List<MemberRef>,
    members: List<MemberRef>,
    defaultNewName: String,
    onDismiss: () -> Unit,
    onPick: (MemberTarget) -> Unit
) {
    var newName by remember { mutableStateOf(defaultNewName) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (suggested.isNotEmpty()) {
                    Text("Best matches", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.secondary)
                    suggested.forEach { m -> TextButton(onClick = { onPick(MemberTarget.Existing(m.id, m.name)) }) { Text(m.name, fontWeight = FontWeight.Bold) } }
                    HorizontalDivider()
                }
                val rest = members.filter { m -> suggested.none { it.id == m.id } }
                if (rest.isNotEmpty()) {
                    Text("All members", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.secondary)
                    rest.forEach { m -> TextButton(onClick = { onPick(MemberTarget.Existing(m.id, m.name)) }) { Text(m.name) } }
                    HorizontalDivider()
                }
                Text("Or create a new member", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.secondary)
                OutlinedTextField(newName, { newName = it }, label = { Text("Full name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            }
        },
        confirmButton = {
            Button(enabled = newName.isNotBlank(), onClick = { onPick(MemberTarget.New(newName.trim())) }) { Text("Create new") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@Composable
private fun ReviewDocumentDialog(
    repo: VaultRepository,
    doc: StagedDocument,
    payload: ParsedDocumentPayload,
    onDismiss: () -> Unit,
    onSave: (ParsedDocumentPayload) -> Unit
) {
    var subType by remember { mutableStateOf(payload.docSubType) }
    var name by remember { mutableStateOf(payload.extractedName) }
    var number by remember { mutableStateOf(payload.documentNumber) }
    var authority by remember { mutableStateOf(payload.issuingAuthority) }
    var issue by remember { mutableStateOf(payload.issueDate.orEmpty()) }
    var expiry by remember { mutableStateOf(payload.expiryDate.orEmpty()) }
    var showText by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Check details") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(doc.relativePath, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.secondary)
                doc.issues.forEach {
                    Text("• " + it.removePrefix("!"), style = MaterialTheme.typography.bodySmall,
                        color = if (it.startsWith("!")) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.secondary)
                }
                doc.pages.firstOrNull()?.let { StagedPageImage(repo, it) }
                OutlinedTextField(subType, { subType = it }, label = { Text("Document type") }, singleLine = true)
                OutlinedTextField(name, { name = it }, label = { Text("Name on document") }, singleLine = true)
                OutlinedTextField(number, { number = it }, label = { Text("Document no.") }, singleLine = true)
                OutlinedTextField(authority, { authority = it }, label = { Text("Issuing authority") }, singleLine = true)
                OutlinedTextField(issue, { issue = it }, label = { Text("Issue date") }, singleLine = true)
                OutlinedTextField(expiry, { expiry = it }, label = { Text("Expiry (dd/mm/yyyy)") }, singleLine = true)
                TextButton(onClick = { showText = !showText }) { Text(if (showText) "Hide text read from the file" else "Show text read from the file") }
                if (showText) Text(payload.rawText.take(3000), style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            Button(onClick = {
                onSave(
                    payload.copy(
                        docSubType = subType.trim().ifBlank { payload.docSubType },
                        extractedName = name.trim().ifBlank { payload.extractedName },
                        documentNumber = number.trim().ifBlank { "UNPARSED-NO" },
                        issuingAuthority = authority.trim(),
                        issueDate = issue.trim().ifBlank { null },
                        expiryDate = expiry.trim().ifBlank { null }
                    )
                )
            }) { Text("Looks right") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@Composable
private fun StagedPageImage(repo: VaultRepository, page: EncryptedPageAttachment) {
    val state by produceState<Pair<Boolean, Bitmap?>>(Pair(false, null), page.encryptedFilePath) {
        value = Pair(true, repo.loadStagedPage(page))
    }
    val (loaded, bmp) = state
    when {
        !loaded -> Text("Decrypting preview…", style = MaterialTheme.typography.bodySmall)
        bmp == null -> Text("Preview unavailable", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        else -> Image(
            bitmap = bmp.asImageBitmap(),
            contentDescription = "Scanned page",
            contentScale = ContentScale.FillWidth,
            modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp)
        )
    }
}
