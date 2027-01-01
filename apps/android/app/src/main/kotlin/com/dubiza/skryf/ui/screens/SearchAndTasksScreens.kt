package com.dubiza.skryf.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.VerticalSplit
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.dubiza.skryf.core.model.NoteSummary
import com.dubiza.skryf.core.model.OfflineSearchHit
import com.dubiza.skryf.core.model.OpenTaskEntry

@Composable
fun SearchPane(
    query: String,
    onlineHybrid: Boolean,
    canSearchOnline: Boolean,
    results: List<OfflineSearchHit>,
    canSplitBeside: Boolean,
    onQueryChange: (String) -> Unit,
    onToggleOnlineHybrid: (Boolean) -> Unit,
    onOpenNote: (String) -> Unit,
    onOpenBeside: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxSize().padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        OutlinedTextField(
            value = query,
            onValueChange = onQueryChange,
            leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
            placeholder = { Text(if (onlineHybrid) "Hybrid semantic + FTS5 search..." else "Instant offline FTS5 search...") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        if (canSearchOnline) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = !onlineHybrid,
                    onClick = { onToggleOnlineHybrid(false) },
                    label = { Text("Offline FTS5") },
                )
                FilterChip(
                    selected = onlineHybrid,
                    onClick = { onToggleOnlineHybrid(true) },
                    label = { Text("Hybrid AI (Online)") },
                )
            }
        }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(results, key = { it.path }) { hit ->
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    tonalElevation = 1.dp,
                    modifier = Modifier.fillMaxWidth().clickable { onOpenNote(hit.path) },
                ) {
                    Row(modifier = Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(hit.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                            Text(
                                hit.snippet,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                "${hit.path} · ${hit.source}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        if (canSplitBeside) {
                            IconButton(onClick = { onOpenBeside(hit.path) }) {
                                Icon(Icons.Outlined.VerticalSplit, contentDescription = "Open beside")
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun TasksAndOrphansPane(
    openTasks: List<OpenTaskEntry>,
    orphans: List<NoteSummary>,
    onToggleTask: (path: String, lineNumber: Int) -> Unit,
    onOpenNote: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        modifier = modifier.fillMaxSize().padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            Text("Open Tasks (${openTasks.size})", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        }
        if (openTasks.isEmpty()) {
            item {
                Text("All caught up — zero open tasks.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else {
            items(openTasks, key = { "${it.path}:${it.lineNumber}" }) { task ->
                Surface(shape = MaterialTheme.shapes.small, tonalElevation = 1.dp, modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = false,
                            onCheckedChange = { onToggleTask(task.path, task.lineNumber) },
                        )
                        Column(modifier = Modifier.weight(1f).clickable { onOpenNote(task.path) }) {
                            Text(task.text, style = MaterialTheme.typography.bodyMedium)
                            Text(
                                "${task.noteTitle} · L${task.lineNumber}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }

        item {
            Text(
                "Orphan Notes (${orphans.size})",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(top = 12.dp),
            )
        }
        items(orphans, key = { it.path }) { orphan ->
            Surface(
                shape = MaterialTheme.shapes.small,
                tonalElevation = 1.dp,
                modifier = Modifier.fillMaxWidth().clickable { onOpenNote(orphan.path) },
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text(orphan.title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                    Text(orphan.path, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}
