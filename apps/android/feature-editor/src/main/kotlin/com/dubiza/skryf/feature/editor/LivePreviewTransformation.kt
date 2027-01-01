package com.dubiza.skryf.feature.editor

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.sp

enum class EditorMode {
    LIVE_PREVIEW,
    SOURCE,
    READING,
}

data class LivePreviewPalette(
    val text: Color = Color(0xFFE2E8F0),
    val syntaxMuted: Color = Color(0xFF64748B),
    val heading: Color = Color(0xFFF8FAFC),
    val wikilink: Color = Color(0xFF38BDF8),
    val wikilinkBg: Color = Color(0x2638BDF8),
    val tag: Color = Color(0xFFA78BFA),
    val tagBg: Color = Color(0x26A78BFA),
    val codeFg: Color = Color(0xFFFBBF24),
    val codeBg: Color = Color(0x26475569),
    val highlightBg: Color = Color(0x4DFDE047),
    val quoteAccent: Color = Color(0xFF38BDF8),
    val taskOpen: Color = Color(0xFF94A3B8),
    val taskDone: Color = Color(0xFF34D399),
    val frontmatterMuted: Color = Color(0xFF94A3B8),
)

private val HEADING_LINE_REGEX = Regex("^(#{1,6})([ \\t]+)(.*)$")
private val TASK_LINE_REGEX = Regex("^([ \\t]*)(?:[-*+]|\\d+\\.)[ \\t]+\\[([ xX])\\]([ \\t]+)(.*)$")
private val QUOTE_LINE_REGEX = Regex("^([ \\t]*>[ \\t]?)(.*)$")
private val FENCE_LINE_REGEX = Regex("^[ \\t]*(`{3,}|~{3,})")

private class LivePreviewBuilder(private val raw: String) {
    private val builder = AnnotatedString.Builder()
    private val origToTrans = IntArray(raw.length + 1)
    private val transToOrig = ArrayList<Int>(raw.length + 1)
    private var currentTransLen = 0

    fun emitVisibleRange(start: Int, end: Int, style: SpanStyle? = null) {
        if (start >= end) return
        val styleStart = currentTransLen
        for (i in start until end) {
            origToTrans[i] = currentTransLen
            transToOrig.add(i)
            builder.append(raw[i])
            currentTransLen++
        }
        if (style != null) {
            builder.addStyle(style, styleStart, currentTransLen)
        }
    }

    fun emitHiddenRange(start: Int, end: Int) {
        for (i in start until end) {
            origToTrans[i] = currentTransLen
        }
    }

    fun emitReplacement(start: Int, end: Int, replacement: String, style: SpanStyle? = null) {
        if (start >= end) return
        origToTrans[start] = currentTransLen
        val styleStart = currentTransLen
        for (ch in replacement) {
            transToOrig.add(start)
            builder.append(ch)
            currentTransLen++
        }
        if (style != null) {
            builder.addStyle(style, styleStart, currentTransLen)
        }
        for (i in (start + 1) until end) {
            origToTrans[i] = currentTransLen
        }
    }

    fun build(): TransformedText {
        origToTrans[raw.length] = currentTransLen
        transToOrig.add(raw.length)
        val rawLen = raw.length
        val transLen = currentTransLen
        val o2t = origToTrans
        val t2o = transToOrig.toIntArray()

        val mapping = object : OffsetMapping {
            override fun originalToTransformed(offset: Int): Int =
                o2t[offset.coerceIn(0, rawLen)]

            override fun transformedToOriginal(offset: Int): Int =
                t2o[offset.coerceIn(0, transLen)]
        }
        return TransformedText(builder.toAnnotatedString(), mapping)
    }
}

private fun findActiveLineSpan(text: String, selStart: Int, selEnd: Int): IntRange {
    val lo = minOf(selStart, selEnd).coerceIn(0, text.length)
    val hi = maxOf(selStart, selEnd).coerceIn(0, text.length)
    val lineStart = if (lo == 0) 0 else text.lastIndexOf('\n', lo - 1).let { if (it == -1) 0 else it + 1 }
    val lineEnd = text.indexOf('\n', hi).let { if (it == -1) text.length else it }
    return lineStart..lineEnd
}

/**
 * Builds a cursor-line & IME-composition-safe Live Preview `TransformedText`.
 * - Active cursor line(s), lines with active IME composition, and fenced code blocks use 1:1 raw mapping
 *   with syntax coloring so Gboard swipe/dictation and cursor handles never jump.
 * - Inactive lines collapse Markdown syntax delimiters while applying Obsidian-style typography.
 */
fun buildLivePreviewTransformedText(
    rawText: String,
    selectionStart: Int,
    selectionEnd: Int,
    hasActiveComposition: Boolean,
    palette: LivePreviewPalette,
    mode: EditorMode = EditorMode.LIVE_PREVIEW,
): TransformedText {
    if (rawText.isEmpty()) {
        return TransformedText(AnnotatedString(""), OffsetMapping.Identity)
    }

    val builder = LivePreviewBuilder(rawText)
    val activeSpan = findActiveLineSpan(rawText, selectionStart, selectionEnd)

    var inFence = false
    var fenceChar = ' '
    var fenceLength = 0
    var inFrontmatter = rawText.startsWith("---\n") || rawText.startsWith("---\r\n")
    var frontmatterFenceCount = 0

    var pos = 0
    while (pos < rawText.length) {
        val nlIdx = rawText.indexOf('\n', pos)
        val lineEnd = if (nlIdx == -1) rawText.length else nlIdx
        val hasNewline = nlIdx != -1
        val line = rawText.substring(pos, lineEnd)

        // Track YAML frontmatter fence on lines 0..closing ---
        if (inFrontmatter && (line.trim() == "---")) {
            frontmatterFenceCount++
            builder.emitVisibleRange(pos, lineEnd, SpanStyle(color = palette.frontmatterMuted, fontFamily = FontFamily.Monospace, fontSize = 12.sp))
            if (frontmatterFenceCount >= 2) {
                inFrontmatter = false
            }
            if (hasNewline) builder.emitVisibleRange(lineEnd, lineEnd + 1)
            pos = if (hasNewline) lineEnd + 1 else rawText.length
            continue
        }
        if (inFrontmatter) {
            builder.emitVisibleRange(pos, lineEnd, SpanStyle(color = palette.frontmatterMuted, fontFamily = FontFamily.Monospace, fontSize = 12.sp))
            if (hasNewline) builder.emitVisibleRange(lineEnd, lineEnd + 1)
            pos = if (hasNewline) lineEnd + 1 else rawText.length
            continue
        }

        val fenceMatch = FENCE_LINE_REGEX.find(line)
        var isFenceBoundary = false
        if (fenceMatch != null) {
            val marker = fenceMatch.groupValues[1]
            val ch = marker[0]
            if (!inFence) {
                inFence = true
                fenceChar = ch
                fenceLength = marker.length
                isFenceBoundary = true
            } else if (ch == fenceChar && marker.length >= fenceLength) {
                inFence = false
                isFenceBoundary = true
            }
        }

        val lineTouchesSelection = pos <= activeSpan.last && lineEnd >= activeSpan.first
        val revealRawSyntax = mode == EditorMode.SOURCE ||
            hasActiveComposition ||
            lineTouchesSelection ||
            inFence ||
            isFenceBoundary

        if (inFence || isFenceBoundary) {
            builder.emitVisibleRange(
                pos,
                lineEnd,
                SpanStyle(
                    color = if (isFenceBoundary) palette.syntaxMuted else palette.codeFg,
                    background = palette.codeBg,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 13.sp,
                ),
            )
        } else if (revealRawSyntax) {
            emitStyledLine(builder, rawText, pos, lineEnd, collapseSyntax = false, palette = palette)
        } else {
            emitStyledLine(builder, rawText, pos, lineEnd, collapseSyntax = true, palette = palette)
        }

        if (hasNewline) {
            builder.emitVisibleRange(lineEnd, lineEnd + 1)
            pos = lineEnd + 1
        } else {
            break
        }
    }

    return builder.build()
}

private fun emitStyledLine(
    builder: LivePreviewBuilder,
    rawText: String,
    lineStart: Int,
    lineEnd: Int,
    collapseSyntax: Boolean,
    palette: LivePreviewPalette,
) {
    val line = rawText.substring(lineStart, lineEnd)

    // 1. Headings (# .. ######)
    val headingMatch = HEADING_LINE_REGEX.find(line)
    if (headingMatch != null) {
        val level = headingMatch.groupValues[1].length
        val prefixLen = headingMatch.groupValues[1].length + headingMatch.groupValues[2].length
        val headingSize = when (level) {
            1 -> 24.sp
            2 -> 20.sp
            3 -> 18.sp
            4 -> 16.sp
            else -> 15.sp
        }
        val headingStyle = SpanStyle(
            color = palette.heading,
            fontWeight = FontWeight.Bold,
            fontSize = headingSize,
        )
        if (collapseSyntax) {
            builder.emitHiddenRange(lineStart, lineStart + prefixLen)
        } else {
            builder.emitVisibleRange(
                lineStart,
                lineStart + prefixLen,
                SpanStyle(color = palette.syntaxMuted, fontWeight = FontWeight.Bold, fontSize = headingSize),
            )
        }
        emitInlineMarkdown(builder, rawText, lineStart + prefixLen, lineEnd, collapseSyntax, palette, headingStyle)
        return
    }

    // 2. Task checklist items (`- [ ]` / `- [x]`)
    val taskMatch = TASK_LINE_REGEX.find(line)
    if (taskMatch != null) {
        val indent = taskMatch.groupValues[1]
        val completed = taskMatch.groupValues[2].lowercase() == "x"
        val bodyRelStart = taskMatch.groups[4]!!.range.first
        val markerRelStart = indent.length
        builder.emitVisibleRange(lineStart, lineStart + markerRelStart)
        if (collapseSyntax) {
            val glyph = if (completed) "☑ " else "☐ "
            val glyphColor = if (completed) palette.taskDone else palette.taskOpen
            builder.emitReplacement(
                lineStart + markerRelStart,
                lineStart + bodyRelStart,
                glyph,
                SpanStyle(color = glyphColor, fontWeight = FontWeight.SemiBold),
            )
        } else {
            builder.emitVisibleRange(
                lineStart + markerRelStart,
                lineStart + bodyRelStart,
                SpanStyle(color = if (completed) palette.taskDone else palette.syntaxMuted, fontFamily = FontFamily.Monospace),
            )
        }
        val bodyBaseStyle = if (completed) {
            SpanStyle(color = palette.syntaxMuted, textDecoration = TextDecoration.LineThrough)
        } else {
            SpanStyle(color = palette.text)
        }
        emitInlineMarkdown(builder, rawText, lineStart + bodyRelStart, lineEnd, collapseSyntax, palette, bodyBaseStyle)
        return
    }

    // 3. Blockquotes (`> `)
    val quoteMatch = QUOTE_LINE_REGEX.find(line)
    if (quoteMatch != null) {
        val prefixLen = quoteMatch.groupValues[1].length
        if (collapseSyntax) {
            builder.emitReplacement(lineStart, lineStart + prefixLen, "▎ ", SpanStyle(color = palette.quoteAccent, fontWeight = FontWeight.Bold))
        } else {
            builder.emitVisibleRange(lineStart, lineStart + prefixLen, SpanStyle(color = palette.quoteAccent, fontWeight = FontWeight.Bold))
        }
        emitInlineMarkdown(
            builder,
            rawText,
            lineStart + prefixLen,
            lineEnd,
            collapseSyntax,
            palette,
            SpanStyle(color = palette.text.copy(alpha = 0.85f), fontStyle = FontStyle.Italic),
        )
        return
    }

    emitInlineMarkdown(builder, rawText, lineStart, lineEnd, collapseSyntax, palette, SpanStyle(color = palette.text))
}

private fun emitInlineMarkdown(
    builder: LivePreviewBuilder,
    raw: String,
    start: Int,
    end: Int,
    collapseSyntax: Boolean,
    palette: LivePreviewPalette,
    baseStyle: SpanStyle,
) {
    var i = start
    while (i < end) {
        val ch = raw[i]

        // Inline code: `code`
        if (ch == '`') {
            val close = raw.indexOf('`', i + 1)
            if (close != -1 && close < end && close > i + 1) {
                val style = baseStyle.merge(
                    SpanStyle(color = palette.codeFg, background = palette.codeBg, fontFamily = FontFamily.Monospace),
                )
                if (collapseSyntax) {
                    builder.emitHiddenRange(i, i + 1)
                    builder.emitVisibleRange(i + 1, close, style)
                    builder.emitHiddenRange(close, close + 1)
                } else {
                    builder.emitVisibleRange(i, i + 1, SpanStyle(color = palette.syntaxMuted))
                    builder.emitVisibleRange(i + 1, close, style)
                    builder.emitVisibleRange(close, close + 1, SpanStyle(color = palette.syntaxMuted))
                }
                i = close + 1
                continue
            }
        }

        // Wikilink or embed: [[target|alias]] or ![[embed]]
        val isEmbed = ch == '!' && i + 2 < end && raw[i + 1] == '[' && raw[i + 2] == '['
        val isWiki = ch == '[' && i + 1 < end && raw[i + 1] == '['
        if ((isEmbed || isWiki) && (i == 0 || raw[i - 1] != '\\')) {
            val openLen = if (isEmbed) 3 else 2
            val close = raw.indexOf("]]", i + openLen)
            if (close != -1 && close < end) {
                val innerStart = i + openLen
                val inner = raw.substring(innerStart, close)
                val pipeIdx = inner.indexOf('|')
                val linkStyle = baseStyle.merge(
                    SpanStyle(
                        color = palette.wikilink,
                        background = palette.wikilinkBg,
                        textDecoration = TextDecoration.Underline,
                    ),
                )
                if (collapseSyntax) {
                    if (pipeIdx != -1) {
                        builder.emitHiddenRange(i, innerStart + pipeIdx + 1)
                        builder.emitVisibleRange(innerStart + pipeIdx + 1, close, linkStyle)
                        builder.emitHiddenRange(close, close + 2)
                    } else {
                        builder.emitHiddenRange(i, innerStart)
                        builder.emitVisibleRange(innerStart, close, linkStyle)
                        builder.emitHiddenRange(close, close + 2)
                    }
                } else {
                    builder.emitVisibleRange(i, innerStart, SpanStyle(color = palette.syntaxMuted))
                    builder.emitVisibleRange(innerStart, close, linkStyle)
                    builder.emitVisibleRange(close, close + 2, SpanStyle(color = palette.syntaxMuted))
                }
                i = close + 2
                continue
            }
        }

        // Bold: **text**
        if (ch == '*' && i + 1 < end && raw[i + 1] == '*') {
            val close = raw.indexOf("**", i + 2)
            if (close != -1 && close < end && close > i + 2) {
                val style = baseStyle.merge(SpanStyle(fontWeight = FontWeight.Bold))
                if (collapseSyntax) {
                    builder.emitHiddenRange(i, i + 2)
                    builder.emitVisibleRange(i + 2, close, style)
                    builder.emitHiddenRange(close, close + 2)
                } else {
                    builder.emitVisibleRange(i, i + 2, SpanStyle(color = palette.syntaxMuted))
                    builder.emitVisibleRange(i + 2, close, style)
                    builder.emitVisibleRange(close, close + 2, SpanStyle(color = palette.syntaxMuted))
                }
                i = close + 2
                continue
            }
        }

        // Strikethrough: ~~text~~
        if (ch == '~' && i + 1 < end && raw[i + 1] == '~') {
            val close = raw.indexOf("~~", i + 2)
            if (close != -1 && close < end && close > i + 2) {
                val style = baseStyle.merge(SpanStyle(textDecoration = TextDecoration.LineThrough))
                if (collapseSyntax) {
                    builder.emitHiddenRange(i, i + 2)
                    builder.emitVisibleRange(i + 2, close, style)
                    builder.emitHiddenRange(close, close + 2)
                } else {
                    builder.emitVisibleRange(i, i + 2, SpanStyle(color = palette.syntaxMuted))
                    builder.emitVisibleRange(i + 2, close, style)
                    builder.emitVisibleRange(close, close + 2, SpanStyle(color = palette.syntaxMuted))
                }
                i = close + 2
                continue
            }
        }

        // Highlight: ==text==
        if (ch == '=' && i + 1 < end && raw[i + 1] == '=') {
            val close = raw.indexOf("==", i + 2)
            if (close != -1 && close < end && close > i + 2) {
                val style = baseStyle.merge(SpanStyle(background = palette.highlightBg))
                if (collapseSyntax) {
                    builder.emitHiddenRange(i, i + 2)
                    builder.emitVisibleRange(i + 2, close, style)
                    builder.emitHiddenRange(close, close + 2)
                } else {
                    builder.emitVisibleRange(i, i + 2, SpanStyle(color = palette.syntaxMuted))
                    builder.emitVisibleRange(i + 2, close, style)
                    builder.emitVisibleRange(close, close + 2, SpanStyle(color = palette.syntaxMuted))
                }
                i = close + 2
                continue
            }
        }

        // Italic: *text*
        if (ch == '*' && (i + 1 >= end || raw[i + 1] != '*')) {
            val close = raw.indexOf('*', i + 1)
            if (close != -1 && close < end && close > i + 1 && raw[i + 1] != ' ') {
                val style = baseStyle.merge(SpanStyle(fontStyle = FontStyle.Italic))
                if (collapseSyntax) {
                    builder.emitHiddenRange(i, i + 1)
                    builder.emitVisibleRange(i + 1, close, style)
                    builder.emitHiddenRange(close, close + 1)
                } else {
                    builder.emitVisibleRange(i, i + 1, SpanStyle(color = palette.syntaxMuted))
                    builder.emitVisibleRange(i + 1, close, style)
                    builder.emitVisibleRange(close, close + 1, SpanStyle(color = palette.syntaxMuted))
                }
                i = close + 1
                continue
            }
        }

        // Inline tag: #tag/subtag
        if (ch == '#' && (i == start || raw[i - 1].isWhitespace()) && i + 1 < end && raw[i + 1].isLetter()) {
            var j = i + 1
            while (j < end && (raw[j].isLetterOrDigit() || raw[j] == '_' || raw[j] == '-' || raw[j] == '/')) {
                j++
            }
            if (j > i + 1) {
                val tagStyle = baseStyle.merge(
                    SpanStyle(color = palette.tag, background = palette.tagBg, fontWeight = FontWeight.Medium),
                )
                builder.emitVisibleRange(i, j, tagStyle)
                i = j
                continue
            }
        }

        // Plain character (preserves UTF-16 surrogate pairs cleanly since each code unit maps 1:1)
        builder.emitVisibleRange(i, i + 1, baseStyle)
        i++
    }
}

class LivePreviewVisualTransformation(
    private val selectionStart: Int,
    private val selectionEnd: Int,
    private val hasActiveComposition: Boolean,
    private val palette: LivePreviewPalette,
    private val mode: EditorMode,
) : VisualTransformation {
    override fun filter(text: AnnotatedString): TransformedText =
        buildLivePreviewTransformedText(
            rawText = text.text,
            selectionStart = selectionStart,
            selectionEnd = selectionEnd,
            hasActiveComposition = hasActiveComposition,
            palette = palette,
            mode = mode,
        )
}
