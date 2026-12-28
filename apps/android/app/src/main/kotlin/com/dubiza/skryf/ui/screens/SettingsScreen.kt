package com.dubiza.skryf.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.dubiza.skryf.core.model.AuthMode
import com.dubiza.skryf.core.model.StoredAuthSession
import com.dubiza.skryf.core.model.SyncStateSnapshot

@Composable
fun SettingsScreen(
    authSession: StoredAuthSession,
    syncState: SyncStateSnapshot,
    onStartOAuth: (serverUrl: String) -> Unit,
    onConnectPat: (serverUrl: String, pat: String) -> Unit,
    onSignOut: () -> Unit,
    onSyncNow: () -> Unit,
    onPickSafFolder: () -> Unit,
    onUnlinkSafFolder: () -> Unit,
    onRebuildIndex: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var serverUrl by remember(authSession.serverUrl) {
        mutableStateOf(authSession.serverUrl.ifEmpty { "https://" })
    }
    var patInput by remember { mutableStateOf("") }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("Settings & Sync", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Skryf Server Connection", style = MaterialTheme.typography.titleMedium)
                Text(
                    text = when (authSession.mode) {
                        AuthMode.OFFLINE_ONLY -> "Mode: Offline local vault (connect anytime)"
                        AuthMode.PERSONAL_ACCESS_TOKEN -> "Connected via PAT · ${authSession.serverUrl}"
                        AuthMode.OAUTH2_PKCE -> "Signed in via OAuth 2.1 · ${authSession.serverUrl}"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                OutlinedTextField(
                    value = serverUrl,
                    onValueChange = { serverUrl = it },
                    label = { Text("Worker URL") },
                    placeholder = { Text("https://skryf.yourdomain.com") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                Button(
                    onClick = { onStartOAuth(serverUrl) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Sign in with OAuth 2.1 (Browser)")
                }

                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

                OutlinedTextField(
                    value = patInput,
                    onValueChange = { patInput = it },
                    label = { Text("Personal Access Token (skryf_pat_...)") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = {
                            onConnectPat(serverUrl, patInput)
                            patInput = ""
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Connect with PAT")
                    }
                    if (authSession.mode != AuthMode.OFFLINE_ONLY) {
                        OutlinedButton(onClick = onSignOut, modifier = Modifier.weight(1f)) {
                            Text("Disconnect")
                        }
                    }
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Sync Status", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Cursor seq: ${syncState.lastSeq} · Pending ops: ${syncState.pendingOpsCount} · Conflicts: ${syncState.conflictCount}",
                    style = MaterialTheme.typography.bodySmall,
                )
                syncState.lastError?.let {
                    Text("Last error: $it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = onSyncNow,
                        enabled = !syncState.isSyncing && authSession.mode != AuthMode.OFFLINE_ONLY,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(if (syncState.isSyncing) "Syncing..." else "Sync Now")
                    }
                    OutlinedButton(onClick = onRebuildIndex, modifier = Modifier.weight(1f)) {
                        Text("Rebuild FTS5")
                    }
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Obsidian Mobile Shared Folder (Optional SAF)", style = MaterialTheme.typography.titleMedium)
                Text(
                    text = syncState.safFolderUri?.let { "Linked: $it" }
                        ?: "Notes live in fast app-managed POSIX storage by default. Link a shared folder to mirror plain .md files two-way with Obsidian Android.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = onPickSafFolder, modifier = Modifier.weight(1f)) {
                        Text(if (syncState.safFolderUri == null) "Link Folder" else "Change Folder")
                    }
                    if (syncState.safFolderUri != null) {
                        OutlinedButton(onClick = onUnlinkSafFolder, modifier = Modifier.weight(1f)) {
                            Text("Unlink")
                        }
                    }
                }
            }
        }
    }
}
