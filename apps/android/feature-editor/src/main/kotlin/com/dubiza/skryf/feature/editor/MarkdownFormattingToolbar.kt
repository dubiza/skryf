package com.dubiza.skryf.feature.editor

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.FormatIndentDecrease
import androidx.compose.material.icons.automirrored.outlined.FormatIndentIncrease
import androidx.compose.material.icons.automirrored.outlined.Redo
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material.icons.outlined.CheckBox
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.FormatBold
import androidx.compose.material.icons.outlined.FormatItalic
import androidx.compose.material.icons.outlined.FormatQuote
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Tag
import androidx.compose.material.icons.outlined.Title
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
fun MarkdownFormattingToolbar(
    mode: EditorMode,
    canUndo: Boolean,
    canRedo: Boolean,
    onModeChange: (EditorMode) -> Unit,
    onInsertWikiLink: () -> Unit,
    onInsertTag: () -> Unit,
    onToggleTask: () -> Unit,
    onCycleHeading: () -> Unit,
    onWrapBold: () -> Unit,
    onWrapItalic: () -> Unit,
    onWrapCode: () -> Unit,
    onToggleQuote: () -> Unit,
    onIndent: () -> Unit,
    onOutdent: () -> Unit,
    onUndo: () -> Unit,
    onRedo: () -> Unit,
    modifier: Modifier = Modifier,
    onVoiceCapture: (() -> Unit)? = null,
) {
    Surface(
        tonalElevation = 3.dp,
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 8.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            FilterChip(
                selected = mode == EditorMode.LIVE_PREVIEW,
                onClick = { onModeChange(EditorMode.LIVE_PREVIEW) },
                label = { Text("Live") },
            )
            FilterChip(
                selected = mode == EditorMode.SOURCE,
                onClick = { onModeChange(EditorMode.SOURCE) },
                label = { Text("Source") },
            )
            FilterChip(
                selected = mode == EditorMode.READING,
                onClick = { onModeChange(EditorMode.READING) },
                label = { Text("Read") },
            )
            VerticalDivider(modifier = Modifier.padding(horizontal = 4.dp).size(width = 1.dp, height = 24.dp))

            if (mode != EditorMode.READING) {
                IconButton(onClick = onUndo, enabled = canUndo) {
                    Icon(Icons.AutoMirrored.Outlined.Undo, contentDescription = "Undo")
                }
                IconButton(onClick = onRedo, enabled = canRedo) {
                    Icon(Icons.AutoMirrored.Outlined.Redo, contentDescription = "Redo")
                }
                IconButton(onClick = onInsertWikiLink) {
                    Icon(Icons.Outlined.Link, contentDescription = "Insert wikilink")
                }
                IconButton(onClick = onInsertTag) {
                    Icon(Icons.Outlined.Tag, contentDescription = "Insert tag")
                }
                IconButton(onClick = onToggleTask) {
                    Icon(Icons.Outlined.CheckBox, contentDescription = "Toggle task")
                }
                IconButton(onClick = onCycleHeading) {
                    Icon(Icons.Outlined.Title, contentDescription = "Cycle heading")
                }
                IconButton(onClick = onWrapBold) {
                    Icon(Icons.Outlined.FormatBold, contentDescription = "Bold")
                }
                IconButton(onClick = onWrapItalic) {
                    Icon(Icons.Outlined.FormatItalic, contentDescription = "Italic")
                }
                IconButton(onClick = onWrapCode) {
                    Icon(Icons.Outlined.Code, contentDescription = "Inline code")
                }
                IconButton(onClick = onToggleQuote) {
                    Icon(Icons.Outlined.FormatQuote, contentDescription = "Blockquote")
                }
                IconButton(onClick = onIndent) {
                    Icon(Icons.AutoMirrored.Outlined.FormatIndentIncrease, contentDescription = "Indent")
                }
                IconButton(onClick = onOutdent) {
                    Icon(Icons.AutoMirrored.Outlined.FormatIndentDecrease, contentDescription = "Outdent")
                }
            }
            if (onVoiceCapture != null) {
                IconButton(onClick = onVoiceCapture) {
                    Icon(Icons.Outlined.Mic, contentDescription = "Voice capture")
                }
            }
        }
    }
}
