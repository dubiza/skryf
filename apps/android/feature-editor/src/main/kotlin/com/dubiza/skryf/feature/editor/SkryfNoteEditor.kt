package com.dubiza.skryf.feature.editor

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dubiza.skryf.core.markdown.toggleTaskCheckboxAtLine
import com.dubiza.skryf.core.markdown.updateFrontmatterContent
import com.dubiza.skryf.core.model.NoteSummary

@Composable
fun SkryfNoteEditor(
    notePath: String,
    text: String,
    selection: TextRange,
    mode: EditorMode,
    allNotes: List<NoteSummary>,
    allTags: List<Pair<String, Int>>,
    onTextAndSelectionChange: (String, TextRange) -> Unit,
    onModeChange: (EditorMode) -> Unit,
    onWikiLinkClick: (String) -> Unit,
    onTagClick: (String) -> Unit,
    onVoiceCapture: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val palette = LivePreviewPalette(
        text = MaterialTheme.colorScheme.onSurface,
        heading = MaterialTheme.colorScheme.onSurface,
        syntaxMuted = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
        wikilink = MaterialTheme.colorScheme.primary,
        wikilinkBg = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
        tag = MaterialTheme.colorScheme.tertiary,
        tagBg = MaterialTheme.colorScheme.tertiary.copy(alpha = 0.14f),
        codeFg = MaterialTheme.colorScheme.secondary,
        codeBg = MaterialTheme.colorScheme.surfaceContainerHighest,
        quoteAccent = MaterialTheme.colorScheme.primary,
        frontmatterMuted = MaterialTheme.colorScheme.onSurfaceVariant,
    )

    var tfv by remember(notePath) { mutableStateOf(TextFieldValue(text = text, selection = selection)) }
    val undoStack = remember(notePath) { mutableStateListOf<TextFieldValue>() }
    val redoStack = remember(notePath) { mutableStateListOf<TextFieldValue>() }

    // Synchronize external updates (e.g. sync merge, frontmatter patch, conflict resolution) without dropping cursor
    LaunchedEffect(text) {
        if (text != tfv.text) {
            val clampedStart = tfv.selection.start.coerceIn(0, text.length)
            val clampedEnd = tfv.selection.end.coerceIn(0, text.length)
            tfv = TextFieldValue(text = text, selection = TextRange(clampedStart, clampedEnd))
        }
    }

    fun applyEdit(next: TextFieldValue, pushUndo: Boolean = true) {
        if (pushUndo && next.text != tfv.text) {
            undoStack.add(tfv)
            if (undoStack.size > 50) undoStack.removeAt(0)
            redoStack.clear()
        }
        tfv = next
        onTextAndSelectionChange(next.text, next.selection)
    }

    fun wrapSelection(prefix: String, suffix: String = prefix) {
        val s = tfv.selection.min.coerceIn(0, tfv.text.length)
        val e = tfv.selection.max.coerceIn(0, tfv.text.length)
        val selected = tfv.text.substring(s, e)
        val replaced = "$prefix$selected$suffix"
        val nextText = tfv.text.replaceRange(s, e, replaced)
        val nextCursor = if (s == e) s + prefix.length else s + replaced.length
        applyEdit(TextFieldValue(nextText, TextRange(nextCursor)))
    }

    fun transformCurrentLine(transform: (String) -> String) {
        val cursor = tfv.selection.start.coerceIn(0, tfv.text.length)
        val lineStart = if (cursor == 0) 0 else tfv.text.lastIndexOf('\n', cursor - 1).let { if (it == -1) 0 else it + 1 }
        val lineEnd = tfv.text.indexOf('\n', cursor).let { if (it == -1) tfv.text.length else it }
        val oldLine = tfv.text.substring(lineStart, lineEnd)
        val newLine = transform(oldLine)
        val nextText = tfv.text.replaceRange(lineStart, lineEnd, newLine)
        val delta = newLine.length - oldLine.length
        val nextCursor = (cursor + delta).coerceIn(lineStart, lineStart + newLine.length)
        applyEdit(TextFieldValue(nextText, TextRange(nextCursor)))
    }

    fun toggleTaskOnCurrentLine() {
        transformCurrentLine { line ->
            when {
                Regex("^[ \\t]*[-*+][ \\t]+\\[ \\][ \\t]+").containsMatchIn(line) ->
                    line.replaceFirst("[ ]", "[x]")
                Regex("^[ \\t]*[-*+][ \\t]+\\[[xX]\\][ \\t]+").containsMatchIn(line) ->
                    line.replaceFirst(Regex("\\[[xX]\\]"), "[ ]")
                else -> "- [ ] ${line.trimStart()}"
            }
        }
    }

    val autocomplete = remember(tfv.text, tfv.selection.start, mode) {
        if (mode == EditorMode.READING) null else detectActiveAutocomplete(tfv.text, tfv.selection.start)
    }

    val transformation = remember(tfv.selection.start, tfv.selection.end, tfv.composition, mode, palette) {
        LivePreviewVisualTransformation(
            selectionStart = tfv.selection.start,
            selectionEnd = tfv.selection.end,
            hasActiveComposition = tfv.composition != null,
            palette = palette,
            mode = mode,
        )
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .imePadding()
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                val mod = event.isCtrlPressed || event.isMetaPressed
                if (!mod) return@onPreviewKeyEvent false
                when (event.key) {
                    Key.B -> { wrapSelection("**"); true }
                    Key.I -> { wrapSelection("*"); true }
                    Key.K -> { wrapSelection("[[", "]]"); true }
                    Key.E -> {
                        onModeChange(if (mode == EditorMode.READING) EditorMode.LIVE_PREVIEW else EditorMode.READING)
                        true
                    }
                    Key.Enter -> { toggleTaskOnCurrentLine(); true }
                    else -> false
                }
            },
    ) {
        FrontmatterPropertiesHeader(
            markdownContent = tfv.text,
            onPatchFrontmatter = { patch ->
                val updated = updateFrontmatterContent(tfv.text, patch)
                applyEdit(TextFieldValue(updated, TextRange(0)))
            },
        )

        if (mode == EditorMode.READING) {
            MarkdownReadingView(
                markdown = tfv.text,
                onWikiLinkClick = onWikiLinkClick,
                onTagClick = onTagClick,
                onToggleTask = { lineNumber ->
                    val updated = toggleTaskCheckboxAtLine(tfv.text, lineNumber)
                    applyEdit(TextFieldValue(updated, tfv.selection))
                },
                palette = palette,
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
        } else {
            BasicTextField(
                value = tfv,
                onValueChange = { next ->
                    val textChanged = next.text != tfv.text
                    if (textChanged && next.composition == null) {
                        undoStack.add(tfv)
                        if (undoStack.size > 50) undoStack.removeAt(0)
                        redoStack.clear()
                    }
                    tfv = next
                    onTextAndSelectionChange(next.text, next.selection)
                },
                visualTransformation = transformation,
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                textStyle = TextStyle(
                    color = MaterialTheme.colorScheme.onSurface,
                    fontSize = 16.sp,
                    lineHeight = 25.sp,
                    fontFamily = if (mode == EditorMode.SOURCE) FontFamily.Monospace else FontFamily.Default,
                ),
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 12.dp),
            )
        }

        AutocompleteBar(
            autocomplete = autocomplete,
            notes = allNotes,
            tags = allTags,
            onInsertWikiLink = { trigger, note ->
                val cursor = tfv.selection.start.coerceIn(trigger.triggerStart, tfv.text.length)
                val insert = "[[${note.basename}]]"
                val nextText = tfv.text.replaceRange(trigger.triggerStart, cursor, insert)
                applyEdit(TextFieldValue(nextText, TextRange(trigger.triggerStart + insert.length)))
            },
            onInsertTag = { trigger, tag ->
                val cursor = tfv.selection.start.coerceIn(trigger.triggerStart, tfv.text.length)
                val insert = "#$tag "
                val nextText = tfv.text.replaceRange(trigger.triggerStart, cursor, insert)
                applyEdit(TextFieldValue(nextText, TextRange(trigger.triggerStart + insert.length)))
            },
        )

        MarkdownFormattingToolbar(
            mode = mode,
            canUndo = undoStack.isNotEmpty(),
            canRedo = redoStack.isNotEmpty(),
            onModeChange = onModeChange,
            onInsertWikiLink = { wrapSelection("[[", "]]") },
            onInsertTag = { wrapSelection("#", "") },
            onToggleTask = ::toggleTaskOnCurrentLine,
            onCycleHeading = {
                transformCurrentLine { line ->
                    when {
                        line.startsWith("### ") -> line.removePrefix("### ")
                        line.startsWith("## ") -> "### ${line.removePrefix("## ")}"
                        line.startsWith("# ") -> "## ${line.removePrefix("# ")}"
                        else -> "# $line"
                    }
                }
            },
            onWrapBold = { wrapSelection("**") },
            onWrapItalic = { wrapSelection("*") },
            onWrapCode = { wrapSelection("`") },
            onToggleQuote = {
                transformCurrentLine { line ->
                    if (line.startsWith("> ")) line.removePrefix("> ") else "> $line"
                }
            },
            onIndent = { transformCurrentLine { "  $it" } },
            onOutdent = { transformCurrentLine { it.removePrefix("  ").removePrefix("\t") } },
            onUndo = {
                if (undoStack.isNotEmpty()) {
                    val prev = undoStack.removeAt(undoStack.lastIndex)
                    redoStack.add(tfv)
                    tfv = prev
                    onTextAndSelectionChange(prev.text, prev.selection)
                }
            },
            onRedo = {
                if (redoStack.isNotEmpty()) {
                    val next = redoStack.removeAt(redoStack.lastIndex)
                    undoStack.add(tfv)
                    tfv = next
                    onTextAndSelectionChange(next.text, next.selection)
                }
            },
            onVoiceCapture = onVoiceCapture,
        )
    }
}
