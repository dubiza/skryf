package com.dubiza.skryf.feature.editor

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Icon
import androidx.compose.material3.InputChip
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
import androidx.compose.ui.unit.dp
import com.dubiza.skryf.core.markdown.splitFrontmatter

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FrontmatterPropertiesHeader(
    markdownContent: String,
    onPatchFrontmatter: (Map<String, Any?>) -> Unit,
    modifier: Modifier = Modifier,
) {
    val split = remember(markdownContent) { splitFrontmatter(markdownContent) }
    val frontmatter = split.frontmatter
    var expanded by remember { mutableStateOf(false) }
    var newTag by remember { mutableStateOf("") }

    val tags = remember(frontmatter) {
        when (val raw = frontmatter["tags"] ?: frontmatter["tag"]) {
            is List<*> -> raw.filterIsInstance<String>()
            is String -> raw.split(',', ' ').map { it.trim() }.filter { it.isNotEmpty() }
            else -> emptyList()
        }
    }
    val aliases = remember(frontmatter) {
        when (val raw = frontmatter["aliases"] ?: frontmatter["alias"]) {
            is List<*> -> raw.filterIsInstance<String>()
            is String -> raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            else -> emptyList()
        }
    }
    val extraKeys = remember(frontmatter) {
        frontmatter.filterKeys { it !in setOf("tags", "tag", "aliases", "alias") }
    }

    if (frontmatter.isEmpty() && !expanded) {
        Row(
            modifier = modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = { expanded = true }) {
                Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                Text("Add properties", modifier = Modifier.padding(start = 4.dp), style = MaterialTheme.typography.labelMedium)
            }
        }
        return
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp),
        tonalElevation = 1.dp,
        shape = MaterialTheme.shapes.medium,
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Icon(Icons.Outlined.Tune, contentDescription = null, modifier = Modifier.size(16.dp))
                    Text(
                        text = if (tags.isEmpty()) "Properties (${frontmatter.size})" else "Properties · ${tags.joinToString(" ") { "#$it" }}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Icon(
                    if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                    contentDescription = if (expanded) "Collapse properties" else "Expand properties",
                )
            }

            AnimatedVisibility(visible = expanded) {
                Column(modifier = Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Tags", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        tags.forEach { tag ->
                            InputChip(
                                selected = false,
                                onClick = { },
                                label = { Text("#$tag") },
                                trailingIcon = {
                                    Icon(
                                        Icons.Outlined.Close,
                                        contentDescription = "Remove $tag",
                                        modifier = Modifier
                                            .size(14.dp)
                                            .clickable {
                                                val next = tags.filterNot { it == tag }
                                                onPatchFrontmatter(mapOf("tags" to next.ifEmpty { null }))
                                            },
                                    )
                                },
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedTextField(
                            value = newTag,
                            onValueChange = { newTag = it },
                            label = { Text("Add tag") },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        AssistChip(
                            onClick = {
                                val cleaned = newTag.trim().trimStart('#').lowercase()
                                if (cleaned.isNotEmpty() && cleaned !in tags) {
                                    onPatchFrontmatter(mapOf("tags" to (tags + cleaned)))
                                }
                                newTag = ""
                            },
                            label = { Text("Add") },
                        )
                    }
                    if (aliases.isNotEmpty()) {
                        Text(
                            "Aliases: ${aliases.joinToString(", ")}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    extraKeys.forEach { (key, value) ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(key, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(value?.toString().orEmpty(), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }
    }
}
