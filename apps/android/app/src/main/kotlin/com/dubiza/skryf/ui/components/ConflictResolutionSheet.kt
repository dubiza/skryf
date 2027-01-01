package com.dubiza.skryf.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dubiza.skryf.core.model.ConflictInfo

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConflictResolutionSheet(
    conflict: ConflictInfo,
    sideBySide: Boolean,
    onKeepCurrent: () -> Unit,
    onUseConflictCopy: () -> Unit,
    onOpenBeside: () -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("Sync Conflict Detected", style = MaterialTheme.typography.titleLarge)
            Text(
                "Both copies were preserved safely. Compare below and pick which version to keep.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (sideBySide) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    DiffCard("Current Note (${conflict.notePath})", conflict.currentText, Modifier.weight(1f))
                    DiffCard("Conflict Copy (${conflict.conflictCopyPath})", conflict.conflictText, Modifier.weight(1f))
                }
            } else {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    DiffCard("Current Note (${conflict.notePath})", conflict.currentText, Modifier.fillMaxWidth())
                    DiffCard("Conflict Copy (${conflict.conflictCopyPath})", conflict.conflictText, Modifier.fillMaxWidth())
                }
            }

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onKeepCurrent, modifier = Modifier.weight(1f)) {
                    Text("Keep Current")
                }
                Button(onClick = onUseConflictCopy, modifier = Modifier.weight(1f)) {
                    Text("Use Copy")
                }
            }
            if (sideBySide) {
                OutlinedButton(onClick = onOpenBeside, modifier = Modifier.fillMaxWidth()) {
                    Text("Open Conflict Copy Beside")
                }
            }
        }
    }
}

@Composable
private fun DiffCard(title: String, body: String, modifier: Modifier = Modifier) {
    Card(modifier = modifier) {
        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            Text(
                text = body.take(1200),
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                lineHeight = 16.sp,
            )
        }
    }
}
