package com.familyvault.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.familyvault.app.data.VaultRepository
import com.familyvault.app.data.local.DocumentEntity
import com.familyvault.app.data.local.FamilyMemberEntity
import com.familyvault.app.domain.ExpiryDates
import com.familyvault.app.domain.NameSimilarity
import kotlinx.coroutines.launch

@Composable
fun MembersScreen(repo: VaultRepository, modifier: Modifier) {
    val scope = rememberCoroutineScope()
    val members by rememberListFlow(repo) { repo.members() }
    val docs by rememberListFlow(repo) { repo.documents() }
    var selectedId by rememberSaveable { mutableStateOf<Long?>(null) }
    var editingMember by remember { mutableStateOf<FamilyMemberEntity?>(null) }
    var addingMember by remember { mutableStateOf(false) }
    var deletingMember by remember { mutableStateOf<FamilyMemberEntity?>(null) }
    var openDoc by remember { mutableStateOf<DocumentEntity?>(null) }
    var error by remember { mutableStateOf<String?>(null) }

    val context = LocalContext.current
    val mergePrefs = remember { context.getSharedPreferences("member_merge", android.content.Context.MODE_PRIVATE) }
    var dismissedPairs by remember { mutableStateOf(mergePrefs.getStringSet("not_same", emptySet()).orEmpty()) }
    var merging by remember { mutableStateOf<Pair<FamilyMemberEntity, FamilyMemberEntity>?>(null) } // from -> into
    val duplicatePairs = remember(members, dismissedPairs) { possibleDuplicates(members, dismissedPairs) }

    val selected = members.firstOrNull { it.memberId == selectedId }
    BackHandler(enabled = selected != null) { selectedId = null }

    LazyColumn(modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        error?.let { e -> item { Text(e, color = MaterialTheme.colorScheme.error) } }
        if (selected == null) {
            item {
                Button(onClick = { addingMember = true }, modifier = Modifier.fillMaxWidth()) { Text("Add family member") }
            }
            if (members.isEmpty()) item { Text("No members yet. Scan a document or add a member.") }
            items(duplicatePairs, key = { "dup-${it.a.memberId}-${it.b.memberId}" }) { pair ->
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer), modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Same person?", fontWeight = FontWeight.Bold)
                        Text(
                            "\"${pair.a.canonicalName}\" and \"${pair.b.canonicalName}\" look alike (${pair.reason.lowercase()}, ${(pair.score * 100).toInt()}%).",
                            style = MaterialTheme.typography.bodySmall
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Button(onClick = { merging = pair.b to pair.a }) { Text("Keep ${pair.a.canonicalName}") }
                            Button(onClick = { merging = pair.a to pair.b }) { Text("Keep ${pair.b.canonicalName}") }
                        }
                        TextButton(onClick = {
                            val next = dismissedPairs + pairKey(pair.a, pair.b)
                            mergePrefs.edit().putStringSet("not_same", next).apply()
                            dismissedPairs = next
                        }) { Text("Different people") }
                    }
                }
            }
            items(members, key = { it.memberId }) { m ->
                val count = docs.count { it.memberId == m.memberId }
                OutlinedCard(Modifier.fillMaxWidth().clickable { selectedId = m.memberId }) {
                    Column(Modifier.padding(12.dp)) {
                        Text(m.canonicalName, fontWeight = FontWeight.Bold)
                        Text(
                            "${m.relationshipRole}${m.bloodGroup?.let { " • Blood group $it" } ?: ""} • $count document(s)",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            }
        } else {
            item {
              Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = { selectedId = null }) { Text("< All members") }
                Text(selected.canonicalName, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                Text("${selected.relationshipRole}${selected.bloodGroup?.let { " • Blood group $it" } ?: ""}")
                Text("Added ${formatTimestamp(selected.createdAt)}", style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { editingMember = selected }) { Text("Edit") }
                    OutlinedButton(
                        onClick = { deletingMember = selected },
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)
                    ) { Text("Delete") }
                }
              }
            }
            val memberDocs = docs.filter { it.memberId == selected.memberId }
            if (memberDocs.isEmpty()) item { Text("No documents for this member yet.") }
            items(memberDocs, key = { it.docId }) { d ->
                val days = ExpiryDates.daysUntil(d.expiryDate)
                OutlinedCard(Modifier.fillMaxWidth().clickable { openDoc = d }) {
                    Column(Modifier.padding(12.dp)) {
                        Text("${d.docSubType} (v${d.versionNumber})", fontWeight = FontWeight.Bold)
                        Text("No. ${d.documentNumber}", style = MaterialTheme.typography.bodySmall)
                        if (days != null) {
                            Text(
                                expiryLabel(days),
                                style = MaterialTheme.typography.bodySmall,
                                color = if (days <= 30) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.secondary
                            )
                        }
                    }
                }
            }
        }
    }

    if (addingMember) {
        MemberDialog(null, onDismiss = { addingMember = false }) { name, rel, bg ->
            addingMember = false
            scope.launch {
                error = try { repo.addMember(name, rel, bg); null } catch (t: Throwable) { t.localizedMessage }
            }
        }
    }
    editingMember?.let { m ->
        MemberDialog(m, onDismiss = { editingMember = null }) { name, rel, bg ->
            editingMember = null
            scope.launch {
                error = try { repo.updateMember(m, name, rel, bg); null } catch (t: Throwable) { t.localizedMessage }
            }
        }
    }
    deletingMember?.let { m ->
        val count = docs.count { it.memberId == m.memberId }
        ConfirmDialog(
            title = "Delete ${m.canonicalName}?",
            message = "This permanently deletes the member and all $count of their documents and scanned pages.",
            confirmLabel = "Delete member",
            destructive = true,
            requireTyping = if (count > 0) "DELETE" else null,
            onConfirm = {
                deletingMember = null
                selectedId = null
                scope.launch { repo.deleteMember(m) }
            },
            onDismiss = { deletingMember = null }
        )
    }
    merging?.let { (from, into) ->
        val count = docs.count { it.memberId == from.memberId }
        ConfirmDialog(
            title = "Merge into ${into.canonicalName}?",
            message = "All $count document(s) of ${from.canonicalName} move to ${into.canonicalName}. " +
                "\"${from.canonicalName}\" is remembered as another spelling, so future scans with that name go to ${into.canonicalName} automatically.",
            confirmLabel = "Merge",
            onConfirm = {
                merging = null
                scope.launch {
                    error = try { repo.mergeMembers(from, into); null } catch (t: Throwable) { t.localizedMessage }
                }
            },
            onDismiss = { merging = null }
        )
    }
    openDoc?.let { d ->
        DocumentDetailDialog(repo, d, members.firstOrNull { it.memberId == d.memberId }?.canonicalName ?: "?") { openDoc = null }
    }
}

@Composable
private fun MemberDialog(existing: FamilyMemberEntity?, onDismiss: () -> Unit, onSave: (String, String, String?) -> Unit) {
    var name by remember { mutableStateOf(existing?.canonicalName.orEmpty()) }
    var relationship by remember { mutableStateOf(existing?.relationshipRole ?: "Family Member") }
    var blood by remember { mutableStateOf(existing?.bloodGroup.orEmpty()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (existing == null) "Add member" else "Edit member") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedTextField(name, { name = it }, label = { Text("Full name") }, singleLine = true)
                OutlinedTextField(relationship, { relationship = it }, label = { Text("Relationship (e.g. Father, Spouse)") }, singleLine = true)
                OutlinedTextField(blood, { blood = it.uppercase().take(3) }, label = { Text("Blood group (optional)") }, singleLine = true)
            }
        },
        confirmButton = {
            Button(enabled = name.isNotBlank(), onClick = { onSave(name, relationship, blood.ifBlank { null }) }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

private data class DuplicatePair(val a: FamilyMemberEntity, val b: FamilyMemberEntity, val score: Double, val reason: String)

private fun pairKey(a: FamilyMemberEntity, b: FamilyMemberEntity) =
    "${minOf(a.memberId, b.memberId)}-${maxOf(a.memberId, b.memberId)}"

private fun possibleDuplicates(members: List<FamilyMemberEntity>, dismissed: Set<String>): List<DuplicatePair> {
    val out = mutableListOf<DuplicatePair>()
    for (i in members.indices) for (j in i + 1 until members.size) {
        val a = members[i]; val b = members[j]
        if (pairKey(a, b) in dismissed) continue
        val m = NameSimilarity.compare(a.canonicalName, b.canonicalName) ?: continue
        if (m.score >= NameSimilarity.SUGGEST_THRESHOLD) out += DuplicatePair(a, b, m.score, m.reason)
    }
    return out.sortedByDescending { it.score }.take(5)
}
