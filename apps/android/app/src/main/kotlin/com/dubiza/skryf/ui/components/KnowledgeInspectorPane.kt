package com.dubiza.skryf.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.AddLink
import androidx.compose.material.icons.outlined.VerticalSplit
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.dubiza.skryf.core.model.LocalGraphData
import com.dubiza.skryf.core.model.NoteDetail
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

@Composable
fun KnowledgeInspectorPane(
    detail: NoteDetail?,
    graph: LocalGraphData?,
    canSplitBeside: Boolean,
    onOpenNote: (String) -> Unit,
    onOpenBeside: (String) -> Unit,
    onLinkMention: (sourcePath: String, targetTitle: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (detail == null) {
        Column(modifier = modifier.padding(16.dp)) {
            Text("Select a note to inspect backlinks, mentions, outline, and local graph.", style = MaterialTheme.typography.bodyMedium)
        }
        return
    }

    Column(
        modifier = modifier
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text(detail.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        Text(detail.path, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

        // Interactive local graph preview
        if (graph != null && graph.nodes.size > 1) {
            Text("Local Graph", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            val nodeColor = MaterialTheme.colorScheme.secondary
            val centerColor = MaterialTheme.colorScheme.primary
            val edgeColor = MaterialTheme.colorScheme.outline
            Surface(
                shape = MaterialTheme.shapes.medium,
                tonalElevation = 2.dp,
                modifier = Modifier.fillMaxWidth().height(160.dp),
            ) {
                Canvas(modifier = Modifier.fillMaxWidth().height(160.dp).padding(12.dp)) {
                    val center = Offset(size.width / 2f, size.height / 2f)
                    val radius = minOf(size.width, size.height) * 0.36f
                    val outer = graph.nodes.filter { it.hop > 0 }
                    val positions = mutableMapOf(graph.centerPath to center)
                    outer.forEachIndexed { idx, node ->
                        val angle = (2.0 * PI * idx) / outer.size.coerceAtLeast(1)
                        positions[node.path] = Offset(
                            x = center.x + (radius * cos(angle)).toFloat(),
                            y = center.y + (radius * sin(angle)).toFloat(),
                        )
                    }
                    graph.edges.forEach { edge ->
                        val from = positions[edge.sourcePath] ?: return@forEach
                        val to = positions[edge.targetPath] ?: return@forEach
                        drawLine(color = edgeColor, start = from, end = to, strokeWidth = 2f)
                    }
                    graph.nodes.forEach { node ->
                        val pt = positions[node.path] ?: return@forEach
                        drawCircle(
                            color = if (node.hop == 0) centerColor else nodeColor,
                            radius = if (node.hop == 0) 14f else 9f,
                            center = pt,
                        )
                    }
                }
            }
        }

        HorizontalDivider()
        Text("Backlinks (${detail.backlinks.size})", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        if (detail.backlinks.isEmpty()) {
            Text("No incoming wikilinks yet.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            detail.backlinks.forEach { bl ->
                Surface(
                    shape = MaterialTheme.shapes.small,
                    tonalElevation = 1.dp,
                    modifier = Modifier.fillMaxWidth().clickable { onOpenNote(bl.sourcePath) },
                ) {
                    Row(
                        modifier = Modifier.padding(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(bl.sourceTitle, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                            Text(
                                "L${bl.lineNumber}: ${bl.snippet}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (canSplitBeside) {
                            IconButton(onClick = { onOpenBeside(bl.sourcePath) }) {
                                Icon(Icons.Outlined.VerticalSplit, contentDescription = "Open beside", modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                }
            }
        }

        HorizontalDivider()
        Text("Unlinked Mentions (${detail.unlinkedMentions.size})", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        if (detail.unlinkedMentions.isEmpty()) {
            Text("No unlinked mentions found.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            detail.unlinkedMentions.forEach { mention ->
                Surface(shape = MaterialTheme.shapes.small, tonalElevation = 1.dp, modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.padding(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f).clickable { onOpenNote(mention.sourcePath) }) {
                            Text(mention.sourceTitle, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                            Text(
                                mention.snippet,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        TextButton(onClick = { onLinkMention(mention.sourcePath, detail.basename) }) {
                            Icon(Icons.Outlined.AddLink, contentDescription = null, modifier = Modifier.size(16.dp))
                            Text("Link", modifier = Modifier.padding(start = 4.dp))
                        }
                    }
                }
            }
        }

        HorizontalDivider()
        Text("Outgoing Links (${detail.outgoingLinks.size})", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        detail.outgoingLinks.forEach { link ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onOpenNote(link.targetPath ?: link.targetRaw) }
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = link.alias ?: link.targetRaw,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (link.targetPath != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (canSplitBeside && link.targetPath != null) {
                    IconButton(onClick = { onOpenBeside(link.targetPath!!) }, modifier = Modifier.size(28.dp)) {
                        Icon(Icons.AutoMirrored.Outlined.OpenInNew, contentDescription = "Open beside", modifier = Modifier.size(16.dp))
                    }
                }
            }
        }

        HorizontalDivider()
        Text("Outline (${detail.headings.size})", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        detail.headings.forEach { h ->
            Text(
                text = h.text,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(start = ((h.level - 1) * 12).dp, top = 2.dp, bottom = 2.dp),
            )
        }
    }
}
