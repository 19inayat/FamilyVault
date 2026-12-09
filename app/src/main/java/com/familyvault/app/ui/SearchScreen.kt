package com.familyvault.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.familyvault.app.data.VaultRepository
import com.familyvault.app.data.local.DocumentEntity
import kotlinx.coroutines.delay

@Composable
fun SearchScreen(repo: VaultRepository, modifier: Modifier) {
    var query by rememberSaveable { mutableStateOf("") }
    var results by remember { mutableStateOf<List<DocumentEntity>>(emptyList()) }
    var openDoc by remember { mutableStateOf<DocumentEntity?>(null) }
    val members by rememberListFlow(repo) { repo.members() }
    val names = members.associate { it.memberId to it.canonicalName }

    LaunchedEffect(query) {
        delay(250) // debounce typing
        results = try { repo.search(query) } catch (_: Throwable) { emptyList() }
    }

    LazyColumn(modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            OutlinedTextField(
                query, { query = it },
                label = { Text("Search name, number, type, authority or scanned text") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = {}),
                modifier = Modifier.fillMaxWidth()
            )
        }
        if (query.isNotBlank() && results.isEmpty()) item { Text("No matches.") }
        items(results, key = { it.docId }) { d ->
            OutlinedCard(Modifier.fillMaxWidth().clickable { openDoc = d }) {
                Column(Modifier.padding(12.dp)) {
                    Text(d.docSubType, fontWeight = FontWeight.Bold)
                    Text("${names[d.memberId] ?: "?"} • No. ${d.documentNumber}", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }

    openDoc?.let { d -> DocumentDetailDialog(repo, d, names[d.memberId] ?: "?") { openDoc = null } }
}
