package com.dubiza.skryf.ui.components

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.AddTask
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.dubiza.skryf.core.model.NoteDetail

/**
 * Bottom-half flex/tabletop deck displayed below the horizontal fold when the device is half-opened.
 */
@Composable
fun TabletopCaptureDeck(
    note: NoteDetail?,
    isRecording: Boolean,
    onToggleRecording: () -> Unit,
    onQuickCapture: (text: String, asTask: Boolean) -> Unit,
    onToggleTask: (lineNumber: Int) -> Unit,
    onOpenDaily: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var captureText by remember { mutableStateOf("") }

    Surface(
        tonalElevation = 2.dp,
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Tabletop Capture Deck", style = MaterialTheme.typography.titleMedium)
                AssistChip(onClick = onOpenDaily, label = { Text("Today's Daily") })
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Button(
                    onClick = onToggleRecording,
                    colors = if (isRecording) {
                        ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                    } else {
                        ButtonDefaults.buttonColors()
                    },
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(
                        if (isRecording) Icons.Outlined.Stop else Icons.Outlined.Mic,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                    )
                    Text(
                        text = if (isRecording) "Stop & Transcribe" else "Voice Memo",
                        modifier = Modifier.padding(start = 8.dp),
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = captureText,
                    onValueChange = { captureText = it },
                    placeholder = { Text("Quick note or task for Daily...") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                FilledTonalButton(
                    onClick = {
                        if (captureText.isNotBlank()) {
                            onQuickCapture(captureText, true)
                            captureText = ""
                        }
                    },
                ) {
                    Icon(Icons.Outlined.AddTask, contentDescription = "Add task")
                }
                Button(
                    onClick = {
                        if (captureText.isNotBlank()) {
                            onQuickCapture(captureText, false)
                            captureText = ""
                        }
                    },
                ) {
                    Icon(Icons.AutoMirrored.Outlined.Send, contentDescription = "Append note")
                }
            }

            if (note != null && note.headings.isNotEmpty()) {
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    note.headings.forEach { h ->
                        AssistChip(onClick = { }, label = { Text(h.text) })
                    }
                }
            }

            if (note != null && note.tasks.isNotEmpty()) {
                Text("Tasks in ${note.title}", style = MaterialTheme.typography.labelLarge)
                note.tasks.take(6).forEach { task ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = task.completed,
                            onCheckedChange = { onToggleTask(task.lineNumber) },
                        )
                        Text(task.text, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        }
    }
}
