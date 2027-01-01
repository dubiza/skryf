package com.dubiza.skryf.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.CloudDone
import androidx.compose.material.icons.outlined.CloudUpload
import androidx.compose.material.icons.outlined.VerticalSplit
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.dubiza.skryf.core.model.NoteSummary

@Composable
fun VaultBrowserPane(
    notes: List<NoteSummary>,
    allTags: List<Pair<String, Int>>,
    selectedFolder: String?,
    selectedTag: String?,
    activeNotePath: String?,
    canSplitBeside: Boolean,
    onSelectFolder: (String?) -> Unit,
    onSelectTag: (String?) -> Unit,
    onOpenNote: (String) -> Unit,
    onOpenBeside: (String) -> Unit,
    onCreateNote: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var showNewNoteDialog by remember { mutableStateOf(false) }
    var newNotePath by remember { mutableStateOf("") }

    val folders = remember(notes) {
        notes.map { it.folder }.filter { it.isNotEmpty() }.distinct().sorted()
    }

    Column(modifier = modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text("Vault (${notes.size})", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            IconButton(onClick = { showNewNoteDialog = true }) {
                Icon(Icons.Outlined.Add, contentDescription = "New note")
            }
        }

        if (folders.isNotEmpty() || allTags.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                FilterChip(
                    selected = selectedFolder == null && selectedTag == null,
                    onClick = {
                        onSelectFolder(null)
                        onSelectTag(null)
                    },
                    label = { Text("All") },
                )
                folders.forEach { folder ->
                    FilterChip(
                        selected = selectedFolder == folder,
                        onClick = { onSelectFolder(if (selectedFolder == folder) null else folder) },
                        label = { Text(folder) },
                    )
                }
                allTags.take(8).forEach { (tag, count) ->
                    FilterChip(
                        selected = selectedTag == tag,
                        onClick = { onSelectTag(if (selectedTag == tag) null else tag) },
                        label = { Text("#$tag ($count)") },
                    )
                }
            }
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(horizontal = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            items(notes, key = { it.path }) { note ->
                val isSelected = note.path == activeNotePath
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    tonalElevation = if (isSelected) 4.dp else 1.dp,
                    color = if (isSelected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                    else MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onOpenNote(note.path) },
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = note.title,
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = buildString {
                                    if (note.folder.isNotEmpty()) append("${note.folder} · ")
                                    append("${note.wordCount} words")
                                    if (note.tags.isNotEmpty()) append(" · ${note.tags.take(2).joinToString(" ") { "#$it" }}")
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        when {
                            note.hasConflict -> Icon(
                                Icons.Outlined.WarningAmber,
                                contentDescription = "Conflict",
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(18.dp),
                            )
                            note.dirty -> Icon(
                                Icons.Outlined.CloudUpload,
                                contentDescription = "Pending sync",
                                tint = MaterialTheme.colorScheme.secondary,
                                modifier = Modifier.size(18.dp),
                            )
                            else -> Icon(
                                Icons.Outlined.CloudDone,
                                contentDescription = "Synced",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                                modifier = Modifier.size(16.dp),
                            )
                        }
                        if (canSplitBeside) {
                            IconButton(onClick = { onOpenBeside(note.path) }, modifier = Modifier.size(32.dp)) {
                                Icon(Icons.Outlined.VerticalSplit, contentDescription = "Open beside", modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                }
            }
        }
    }

    if (showNewNoteDialog) {
        AlertDialog(
            onDismissRequest = { showNewNoteDialog = false },
            title = { Text("New Note") },
            text = {
                OutlinedTextField(
                    value = newNotePath,
                    onValueChange = { newNotePath = it },
                    label = { Text("Path (e.g. Projects/Idea.md)") },
                    singleLine = true,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (newNotePath.isNotBlank()) {
                            onCreateNote(newNotePath.trim())
                            newNotePath = ""
                            showNewNoteDialog = false
                        }
                    },
                ) {
                    Text("Create")
                }
            },
            dismissButton = {
                TextButton(onClick = { showNewNoteDialog = false }) { Text("Cancel") }
            },
        )
    }
}
