package com.familyvault.app.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import com.familyvault.app.MainActivity
import com.familyvault.app.data.VaultRepository
import java.io.File

private enum class Tab(val label: String, val icon: ImageVector) {
    ADD("Add", Icons.Default.Add),
    MEMBERS("Members", Icons.Default.Person),
    SEARCH("Search", Icons.Default.Search),
    ACTIVITY("Activity", Icons.Default.DateRange),
    SETTINGS("Settings", Icons.Default.Settings)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VaultApp(activity: MainActivity, repo: VaultRepository, onLock: () -> Unit) {
    var tab by rememberSaveable { mutableStateOf(Tab.ADD) }
    var importing by rememberSaveable { mutableStateOf(false) }
    val draft = remember { ScanDraft() }
    // Unsaved scanned pages are deleted from disk when the vault locks.
    DisposableEffect(Unit) {
        onDispose { draft.pages.forEach { File(it.encryptedFilePath).delete() } }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (importing) "FamilyVault • Import" else "FamilyVault • ${tab.label}") },
                actions = { TextButton(onClick = onLock) { Text("Lock") } }
            )
        },
        bottomBar = {
            NavigationBar {
                Tab.values().forEach { t ->
                    NavigationBarItem(
                        selected = tab == t,
                        onClick = { tab = t; importing = false },
                        icon = { Icon(t.icon, contentDescription = t.label) },
                        label = { Text(t.label) }
                    )
                }
            }
        }
    ) { pad ->
        val modifier = Modifier.padding(pad)
        if (importing) {
            ImportScreen(activity, repo, modifier, onClose = { importing = false })
        } else when (tab) {
            Tab.ADD -> ScanScreen(activity, repo, draft, modifier, onImportFolder = { importing = true })
            Tab.MEMBERS -> MembersScreen(repo, modifier)
            Tab.SEARCH -> SearchScreen(repo, modifier)
            Tab.ACTIVITY -> ActivityScreen(repo, modifier)
            Tab.SETTINGS -> SettingsScreen(activity, repo, modifier)
        }
    }
}
