package com.dubiza.skryf.feature.editor

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Lightbulb
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dubiza.skryf.core.markdown.splitFrontmatter

private sealed interface ReadingBlock {
    data class Heading(val level: Int, val text: String) : ReadingBlock
    data class Task(val lineNumber: Int, val completed: Boolean, val text: String) : ReadingBlock
    data class Callout(val kind: String, val title: String, val bodyLines: List<String>) : ReadingBlock
    data class Quote(val text: String) : ReadingBlock
    data class CodeBlock(val language: String, val code: String) : ReadingBlock
    data class Bullet(val text: String) : ReadingBlock
    data class Paragraph(val text: String) : ReadingBlock
    data object Divider : ReadingBlock
}

private fun parseReadingBlocks(markdown: String): List<ReadingBlock> {
    val split = splitFrontmatter(markdown)
    val textNoBom = if (markdown.startsWith('\uFEFF')) markdown.substring(1) else markdown
    val bodyLinesBefore = if (split.bodyOffset > 0) {
        textNoBom.substring(0, split.bodyOffset).split(Regex("\\r?\\n")).size - 1
    } else {
        0
    }
    val lines = split.body.split(Regex("\\r?\\n"))
    val blocks = mutableListOf<ReadingBlock>()

    var i = 0
    while (i < lines.size) {
        val line = lines[i]
        val lineNum = bodyLinesBefore + i + 1

        // Fenced code block
        val fenceMatch = Regex("^[ \\t]*(`{3,}|~{3,})(.*)$").find(line)
        if (fenceMatch != null) {
            val marker = fenceMatch.groupValues[1]
            val lang = fenceMatch.groupValues[2].trim()
            val fenceChar = marker[0]
            val codeLines = mutableListOf<String>()
            i++
            while (i < lines.size) {
                val inner = lines[i]
                val close = Regex("^[ \\t]*${Regex.escape(fenceChar.toString())}{${marker.length},}[ \\t]*$").matches(inner)
                if (close) {
                    i++
                    break
                }
                codeLines.add(inner)
                i++
            }
            blocks.add(ReadingBlock.CodeBlock(lang, codeLines.joinToString("\n")))
            continue
        }

        if (line.isBlank()) {
            i++
            continue
        }

        if (Regex("^[-*_]{3,}[ \\t]*$").matches(line.trim())) {
            blocks.add(ReadingBlock.Divider)
            i++
            continue
        }

        val headingMatch = Regex("^(#{1,6})[ \\t]+(.+?)(?:[ \\t]+#+)?[ \\t]*$").find(line)
        if (headingMatch != null) {
            blocks.add(ReadingBlock.Heading(headingMatch.groupValues[1].length, headingMatch.groupValues[2].trim()))
            i++
            continue
        }

        val calloutMatch = Regex("^>[ \\t]*\\[!([A-Za-z]+)\\][+-]?[ \\t]*(.*)$").find(line)
        if (calloutMatch != null) {
            val kind = calloutMatch.groupValues[1].uppercase()
            val title = calloutMatch.groupValues[2].trim().ifEmpty { kind }
            val bodyLines = mutableListOf<String>()
            i++
            while (i < lines.size && lines[i].trimStart().startsWith(">")) {
                bodyLines.add(lines[i].trimStart().removePrefix(">").trimStart())
                i++
            }
            blocks.add(ReadingBlock.Callout(kind, title, bodyLines))
            continue
        }

        if (line.trimStart().startsWith(">")) {
            val quoteLines = mutableListOf<String>()
            while (i < lines.size && lines[i].trimStart().startsWith(">")) {
                quoteLines.add(lines[i].trimStart().removePrefix(">").trimStart())
                i++
            }
            blocks.add(ReadingBlock.Quote(quoteLines.joinToString("\n")))
            continue
        }

        val taskMatch = Regex("^[ \\t]*(?:[-*+]|\\d+\\.)[ \\t]+\\[([ xX])\\][ \\t]+(.*)$").find(line)
        if (taskMatch != null) {
            blocks.add(ReadingBlock.Task(lineNum, taskMatch.groupValues[1].lowercase() == "x", taskMatch.groupValues[2]))
            i++
            continue
        }

        val bulletMatch = Regex("^[ \\t]*[-*+][ \\t]+(.*)$").find(line)
        if (bulletMatch != null) {
            blocks.add(ReadingBlock.Bullet(bulletMatch.groupValues[1]))
            i++
            continue
        }

        blocks.add(ReadingBlock.Paragraph(line))
        i++
    }
    return blocks
}

private fun buildRichInlineText(
    text: String,
    palette: LivePreviewPalette,
    onWikiLinkClick: (String) -> Unit,
    onTagClick: (String) -> Unit,
    strikethrough: Boolean = false,
): AnnotatedString = buildAnnotatedString {
    var i = 0
    val base = SpanStyle(
        textDecoration = if (strikethrough) TextDecoration.LineThrough else null,
    )
    while (i < text.length) {
        val ch = text[i]
        // Wikilink / embed
        val isEmbed = ch == '!' && i + 2 < text.length && text[i + 1] == '[' && text[i + 2] == '['
        val isWiki = ch == '[' && i + 1 < text.length && text[i + 1] == '['
        if ((isEmbed || isWiki) && (i == 0 || text[i - 1] != '\\')) {
            val openLen = if (isEmbed) 3 else 2
            val close = text.indexOf("]]", i + openLen)
            if (close != -1) {
                val inner = text.substring(i + openLen, close)
                val pipe = inner.indexOf('|')
                val targetWithHeading = (if (pipe != -1) inner.substring(0, pipe) else inner).trim()
                val target = targetWithHeading.substringBefore('#').trim().ifEmpty { targetWithHeading }
                val label = (if (pipe != -1) inner.substring(pipe + 1) else targetWithHeading).trim()
                withLink(
                    LinkAnnotation.Clickable(
                        tag = "wikilink:$target",
                        styles = TextLinkStyles(
                            style = SpanStyle(
                                color = palette.wikilink,
                                background = palette.wikilinkBg,
                                textDecoration = TextDecoration.Underline,
                                fontWeight = FontWeight.Medium,
                            ),
                        ),
                        linkInteractionListener = { onWikiLinkClick(target) },
                    ),
                ) {
                    append(label)
                }
                i = close + 2
                continue
            }
        }
        // Inline code
        if (ch == '`') {
            val close = text.indexOf('`', i + 1)
            if (close > i + 1) {
                withStyle(
                    SpanStyle(
                        color = palette.codeFg,
                        background = palette.codeBg,
                        fontFamily = FontFamily.Monospace,
                    ),
                ) {
                    append(text.substring(i + 1, close))
                }
                i = close + 1
                continue
            }
        }
        // Bold
        if (ch == '*' && i + 1 < text.length && text[i + 1] == '*') {
            val close = text.indexOf("**", i + 2)
            if (close > i + 2) {
                withStyle(base.merge(SpanStyle(fontWeight = FontWeight.Bold))) {
                    append(text.substring(i + 2, close))
                }
                i = close + 2
                continue
            }
        }
        // Italic
        if (ch == '*' && (i + 1 >= text.length || text[i + 1] != '*')) {
            val close = text.indexOf('*', i + 1)
            if (close > i + 1 && text[i + 1] != ' ') {
                withStyle(base.merge(SpanStyle(fontStyle = FontStyle.Italic))) {
                    append(text.substring(i + 1, close))
                }
                i = close + 1
                continue
            }
        }
        // Inline tag
        if (ch == '#' && (i == 0 || text[i - 1].isWhitespace()) && i + 1 < text.length && text[i + 1].isLetter()) {
            var j = i + 1
            while (j < text.length && (text[j].isLetterOrDigit() || text[j] == '_' || text[j] == '-' || text[j] == '/')) j++
            val tag = text.substring(i + 1, j).lowercase()
            withLink(
                LinkAnnotation.Clickable(
                    tag = "tag:$tag",
                    styles = TextLinkStyles(
                        style = SpanStyle(color = palette.tag, background = palette.tagBg, fontWeight = FontWeight.Medium),
                    ),
                    linkInteractionListener = { onTagClick(tag) },
                ),
            ) {
                append("#$tag")
            }
            i = j
            continue
        }
        withStyle(base) { append(ch) }
        i++
    }
}

@Composable
fun MarkdownReadingView(
    markdown: String,
    onWikiLinkClick: (String) -> Unit,
    onTagClick: (String) -> Unit,
    onToggleTask: (Int) -> Unit,
    modifier: Modifier = Modifier,
    palette: LivePreviewPalette = LivePreviewPalette(),
) {
    val blocks = remember(markdown) { parseReadingBlocks(markdown) }
    val clipboard = LocalClipboardManager.current

    Column(
        modifier = modifier
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        for (block in blocks) {
            when (block) {
                is ReadingBlock.Heading -> {
                    val style = when (block.level) {
                        1 -> MaterialTheme.typography.headlineMedium
                        2 -> MaterialTheme.typography.titleLarge
                        3 -> MaterialTheme.typography.titleMedium
                        else -> MaterialTheme.typography.titleSmall
                    }
                    Text(
                        text = buildRichInlineText(block.text, palette, onWikiLinkClick, onTagClick),
                        style = style.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(top = if (block.level <= 2) 8.dp else 4.dp),
                    )
                }

                is ReadingBlock.Task -> {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onToggleTask(block.lineNumber) },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = block.completed,
                            onCheckedChange = { onToggleTask(block.lineNumber) },
                        )
                        Text(
                            text = buildRichInlineText(
                                block.text,
                                palette,
                                onWikiLinkClick,
                                onTagClick,
                                strikethrough = block.completed,
                            ),
                            style = MaterialTheme.typography.bodyLarge,
                            color = if (block.completed) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }

                is ReadingBlock.Callout -> {
                    val accent = when (block.kind) {
                        "WARNING", "CAUTION", "DANGER" -> Color(0xFFF59E0B)
                        "TIP", "HINT" -> Color(0xFF34D399)
                        else -> Color(0xFF38BDF8)
                    }
                    val icon = when (block.kind) {
                        "WARNING", "CAUTION", "DANGER" -> Icons.Outlined.WarningAmber
                        "TIP", "HINT" -> Icons.Outlined.Lightbulb
                        else -> Icons.Outlined.Info
                    }
                    Surface(
                        color = accent.copy(alpha = 0.12f),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Icon(icon, contentDescription = null, tint = accent, modifier = Modifier.size(18.dp))
                                Text(block.title, style = MaterialTheme.typography.labelLarge, color = accent, fontWeight = FontWeight.Bold)
                            }
                            block.bodyLines.forEach { line ->
                                Text(
                                    text = buildRichInlineText(line, palette, onWikiLinkClick, onTagClick),
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            }
                        }
                    }
                }

                is ReadingBlock.Quote -> {
                    Row(modifier = Modifier.fillMaxWidth()) {
                        Box(
                            modifier = Modifier
                                .padding(end = 12.dp)
                                .background(palette.quoteAccent, RoundedCornerShape(2.dp))
                                .padding(horizontal = 2.dp, vertical = 14.dp),
                        )
                        Text(
                            text = buildRichInlineText(block.text, palette, onWikiLinkClick, onTagClick),
                            style = MaterialTheme.typography.bodyLarge.copy(fontStyle = FontStyle.Italic),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                is ReadingBlock.CodeBlock -> {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerHighest,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 12.dp, end = 4.dp, top = 4.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    block.language.ifEmpty { "code" },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                IconButton(
                                    onClick = { clipboard.setText(AnnotatedString(block.code)) },
                                    modifier = Modifier.size(32.dp),
                                ) {
                                    Icon(Icons.Outlined.ContentCopy, contentDescription = "Copy code", modifier = Modifier.size(16.dp))
                                }
                            }
                            Text(
                                text = block.code,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 13.sp,
                                color = palette.codeFg,
                                modifier = Modifier
                                    .horizontalScroll(rememberScrollState())
                                    .padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
                            )
                        }
                    }
                }

                is ReadingBlock.Bullet -> {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("•", style = MaterialTheme.typography.bodyLarge, color = palette.wikilink)
                        Text(
                            text = buildRichInlineText(block.text, palette, onWikiLinkClick, onTagClick),
                            style = MaterialTheme.typography.bodyLarge,
                        )
                    }
                }

                is ReadingBlock.Paragraph -> {
                    Text(
                        text = buildRichInlineText(block.text, palette, onWikiLinkClick, onTagClick),
                        style = MaterialTheme.typography.bodyLarge.copy(lineHeight = 24.sp),
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.clip(RoundedCornerShape(4.dp)),
                    )
                }

                ReadingBlock.Divider -> HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
            }
        }
    }
}
