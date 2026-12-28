package com.dubiza.skryf.core.markdown

import com.dubiza.skryf.core.model.FrontmatterSplitResult
import com.dubiza.skryf.core.model.NoteChunk
import com.dubiza.skryf.core.model.ParsedHeading
import com.dubiza.skryf.core.model.ParsedMarkdownNote
import com.dubiza.skryf.core.model.ParsedTask
import com.dubiza.skryf.core.model.ParsedWikiLink
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings

private val FRONTMATTER_REGEX = Regex("^---[ \\t]*\\r?\\n([\\s\\S]*?)\\r?\\n---[ \\t]*(?:\\r?\\n|$)")
private val HEADING_REGEX = Regex("^(#{1,6})[ \\t]+(.+?)(?:[ \\t]+#+)?[ \\t]*$")
private val CHUNK_HEADING_REGEX = Regex("^(#{1,3})[ \\t]+(.+?)(?:[ \\t]+#+)?[ \\t]*$")
private val TASK_REGEX = Regex("^[ \\t]*(?:[-*+]|\\d+\\.)[ \\t]+\\[([ xX])\\][ \\t]+(.*)$")
internal val FENCE_REGEX = Regex("^[ \\t]*(`{3,}|~{3,})")
private val WIKILINK_REGEX = Regex("(!)?\\[\\[([^\\]\\r\\n]+?)\\]\\]")
private val URL_REGEX = Regex("https?://[^\\s)>]+")
private val INLINE_TAG_REGEX = Regex("(?:^|\\s)#([\\p{L}\\p{N}_/-]+)")
private val NUMERIC_ONLY_REGEX = Regex("^\\d+$")
private val FTS_TOKEN_REGEX = Regex("[\\p{L}\\p{N}_]+")
private val LINE_SPLIT_REGEX = Regex("\\r?\\n")

private const val MAX_SNIPPET_LENGTH = 180
private const val MAX_CHUNK_CHARS = 1200

fun getBasenameWithoutMd(filePath: String): String {
    val fileName = filePath.substringAfterLast('/')
    return if (fileName.lowercase().endsWith(".md")) {
        fileName.substring(0, fileName.length - 3)
    } else {
        fileName
    }
}

fun stripInlineCode(line: String): String {
    val result = StringBuilder(line.length)
    var i = 0
    while (i < line.length) {
        if (line[i] == '`') {
            var tickCount = 0
            val start = i
            while (i < line.length && line[i] == '`') {
                tickCount++
                i++
            }
            val closing = "`".repeat(tickCount)
            val closeIndex = line.indexOf(closing, i)
            if (closeIndex != -1) {
                repeat(closeIndex + tickCount - start) { result.append(' ') }
                i = closeIndex + tickCount
                continue
            }
            result.append(line, start, i)
        } else {
            result.append(line[i])
            i++
        }
    }
    return result.toString()
}

fun splitFrontmatter(content: String): FrontmatterSplitResult {
    val hasBom = content.startsWith('\uFEFF')
    val text = if (hasBom) content.substring(1) else content
    val match = FRONTMATTER_REGEX.find(text)
        ?: return FrontmatterSplitResult(emptyMap(), text, 0, null)

    val rawYaml = match.groupValues[1]
    val frontmatter: Map<String, Any?> = try {
        val loader = Load(LoadSettings.builder().build())
        val parsed = loader.loadFromString(rawYaml)
        if (parsed is Map<*, *>) {
            buildMap {
                for ((k, v) in parsed) {
                    if (k != null) put(k.toString(), v)
                }
            }
        } else {
            emptyMap()
        }
    } catch (_: Exception) {
        emptyMap()
    }

    val bodyOffset = match.value.length
    return FrontmatterSplitResult(
        frontmatter = frontmatter,
        body = text.substring(bodyOffset),
        bodyOffset = bodyOffset,
        rawYaml = rawYaml,
    )
}

private fun normalizeStringList(value: Any?): List<String> = when (value) {
    is List<*> -> value.filterIsInstance<String>().map { it.trim() }.filter { it.isNotEmpty() }
    is String -> value.split(Regex("[,\\s]+")).map { it.trim() }.filter { it.isNotEmpty() }
    else -> emptyList()
}

private fun normalizeAliasList(value: Any?): List<String> = when (value) {
    is List<*> -> value.filterIsInstance<String>().map { it.trim() }.filter { it.isNotEmpty() }
    is String -> value.split(',').map { it.trim() }.filter { it.isNotEmpty() }
    else -> emptyList()
}

private fun normalizeTag(raw: String): String? {
    val trimmed = raw.trimStart('#').trimEnd('/').trim().lowercase()
    if (trimmed.isEmpty()) return null
    if (NUMERIC_ONLY_REGEX.matches(trimmed)) return null
    return trimmed
}

private fun makeSnippet(line: String): String {
    val clean = line.trim().replace(Regex("\\s+"), " ")
    return if (clean.length <= MAX_SNIPPET_LENGTH) clean else "${clean.substring(0, MAX_SNIPPET_LENGTH - 1)}…"
}

fun extractWikiLinksFromLine(line: String, lineNumber: Int): List<ParsedWikiLink> {
    val links = mutableListOf<ParsedWikiLink>()
    val sanitized = stripInlineCode(line)

    for (match in WIKILINK_REGEX.findAll(sanitized)) {
        val startIndex = match.range.first
        if (startIndex > 0 && sanitized[startIndex - 1] == '\\') continue

        val isEmbed = match.groupValues[1] == "!"
        val fullInner = match.groupValues[2].trim()
        if (fullInner.isEmpty()) continue

        val pipeIndex = fullInner.indexOf('|')
        val targetAndHeading = if (pipeIndex != -1) fullInner.substring(0, pipeIndex).trim() else fullInner
        val alias = if (pipeIndex != -1) fullInner.substring(pipeIndex + 1).trim().ifEmpty { null } else null

        val hashIndex = targetAndHeading.indexOf('#')
        val targetRaw = if (hashIndex != -1) targetAndHeading.substring(0, hashIndex).trim() else targetAndHeading
        val heading = if (hashIndex != -1) targetAndHeading.substring(hashIndex + 1).trim().ifEmpty { null } else null

        links.add(
            ParsedWikiLink(
                raw = match.value,
                targetRaw = targetRaw,
                heading = heading,
                alias = alias,
                isEmbed = isEmbed,
                lineNumber = lineNumber,
                snippet = makeSnippet(line),
            ),
        )
    }
    return links
}

fun extractInlineTagsFromLine(line: String): List<String> {
    val sanitized = stripInlineCode(line)
    val stripped = sanitized
        .replace(WIKILINK_REGEX, " ")
        .replace(URL_REGEX, " ")

    val tags = mutableListOf<String>()
    for (match in INLINE_TAG_REGEX.findAll(stripped)) {
        val normalized = normalizeTag(match.groupValues[1])
        if (normalized != null) tags.add(normalized)
    }
    return tags
}

fun parseMarkdownNote(filePath: String, content: String): ParsedMarkdownNote {
    val (frontmatter, body, bodyOffset) = splitFrontmatter(content)
    val basename = getBasenameWithoutMd(filePath)

    val tagSet = LinkedHashSet<String>()
    for (t in normalizeStringList(frontmatter["tags"] ?: frontmatter["tag"])) {
        normalizeTag(t)?.let(tagSet::add)
    }

    val aliases = normalizeAliasList(frontmatter["aliases"] ?: frontmatter["alias"]).distinct()

    val headings = mutableListOf<ParsedHeading>()
    val links = mutableListOf<ParsedWikiLink>()
    val tasks = mutableListOf<ParsedTask>()

    val textNoBom = if (content.startsWith('\uFEFF')) content.substring(1) else content
    val bodyLinesBefore = if (bodyOffset > 0) {
        textNoBom.substring(0, bodyOffset).split(LINE_SPLIT_REGEX).size - 1
    } else {
        0
    }

    val lines = body.split(LINE_SPLIT_REGEX)
    var inFence = false
    var fenceChar = ' '
    var fenceLength = 0
    var charOffset = bodyOffset
    var wordCount = 0

    for (i in lines.indices) {
        val line = lines[i]
        val lineNumber = bodyLinesBefore + i + 1
        val nextOffset = charOffset + line.length + 1

        val fenceMatch = FENCE_REGEX.find(line)
        if (fenceMatch != null) {
            val marker = fenceMatch.groupValues[1]
            val ch = marker[0]
            if (!inFence) {
                inFence = true
                fenceChar = ch
                fenceLength = marker.length
                charOffset = nextOffset
                continue
            } else if (ch == fenceChar && marker.length >= fenceLength) {
                inFence = false
                fenceChar = ' '
                fenceLength = 0
                charOffset = nextOffset
                continue
            }
        }

        if (inFence) {
            charOffset = nextOffset
            continue
        }

        val trimmed = line.trim()
        if (trimmed.isNotEmpty()) {
            wordCount += trimmed.split(Regex("\\s+")).count { it.isNotEmpty() }
        }

        val headingMatch = HEADING_REGEX.find(line)
        if (headingMatch != null) {
            val level = headingMatch.groupValues[1].length
            val text = headingMatch.groupValues[2].trim()
            headings.add(ParsedHeading(level = level, text = text, line = lineNumber, offset = charOffset))
            links.addAll(extractWikiLinksFromLine(text, lineNumber))
            charOffset = nextOffset
            continue
        }

        val taskMatch = TASK_REGEX.find(line)
        if (taskMatch != null) {
            tasks.add(
                ParsedTask(
                    completed = taskMatch.groupValues[1].lowercase() == "x",
                    text = taskMatch.groupValues[2].trim(),
                    lineNumber = lineNumber,
                ),
            )
        }

        links.addAll(extractWikiLinksFromLine(line, lineNumber))
        for (tag in extractInlineTagsFromLine(line)) {
            tagSet.add(tag)
        }

        charOffset = nextOffset
    }

    val frontmatterTitle = (frontmatter["title"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
    val h1 = headings.firstOrNull { it.level == 1 }?.text
    val title = frontmatterTitle ?: h1 ?: basename

    return ParsedMarkdownNote(
        path = filePath,
        basename = basename,
        title = title,
        frontmatter = frontmatter,
        body = body,
        bodyOffset = bodyOffset,
        headings = headings,
        links = links,
        tags = tagSet.toList(),
        aliases = aliases,
        tasks = tasks,
        wordCount = wordCount,
    )
}

fun chunkNoteForEmbeddings(
    notePath: String,
    parsed: ParsedMarkdownNote,
    content: String,
): List<NoteChunk> {
    val (_, body, bodyOffset) = splitFrontmatter(content)
    val textNoBom = if (content.startsWith('\uFEFF')) content.substring(1) else content
    val startLineOffset = if (bodyOffset > 0) {
        textNoBom.substring(0, bodyOffset).split(LINE_SPLIT_REGEX).size - 1
    } else {
        0
    }

    data class Section(val heading: String, val startLine: Int, val endLine: Int, val lines: List<String>)

    val lines = body.split(LINE_SPLIT_REGEX)
    val sections = mutableListOf<Section>()
    val headingStack = ArrayDeque<Pair<Int, String>>()
    var currentHeading = parsed.title
    var currentStartLine = startLineOffset + 1
    val currentLines = mutableListOf<String>()
    var inFence = false
    var fenceChar = ' '
    var fenceLength = 0

    fun flushSection(endLine: Int) {
        val joined = currentLines.joinToString("\n").trim()
        if (joined.isEmpty()) return
        sections.add(Section(currentHeading, currentStartLine, maxOf(currentStartLine, endLine), currentLines.toList()))
    }

    for (i in lines.indices) {
        val line = lines[i]
        val lineNumber = startLineOffset + i + 1

        val fenceMatch = FENCE_REGEX.find(line)
        if (fenceMatch != null) {
            val marker = fenceMatch.groupValues[1]
            val ch = marker[0]
            if (!inFence) {
                inFence = true
                fenceChar = ch
                fenceLength = marker.length
            } else if (ch == fenceChar && marker.length >= fenceLength) {
                inFence = false
            }
            currentLines.add(line)
            continue
        }

        if (!inFence) {
            val headingMatch = CHUNK_HEADING_REGEX.find(line)
            if (headingMatch != null) {
                flushSection(lineNumber - 1)
                val level = headingMatch.groupValues[1].length
                val text = headingMatch.groupValues[2].trim()
                while (headingStack.isNotEmpty() && headingStack.last().first >= level) {
                    headingStack.removeLast()
                }
                headingStack.addLast(level to text)
                currentHeading = headingStack.joinToString(" > ") { it.second }
                currentStartLine = lineNumber
                currentLines.clear()
                currentLines.add(line)
                continue
            }
        }
        currentLines.add(line)
    }
    flushSection(startLineOffset + lines.size)

    if (sections.isEmpty()) {
        val fallback = body.trim()
        if (fallback.isEmpty()) return emptyList()
        sections.add(Section(parsed.title, startLineOffset + 1, startLineOffset + lines.size, listOf(fallback)))
    }

    val chunks = mutableListOf<NoteChunk>()
    for (section in sections) {
        val fullText = section.lines.joinToString("\n").trim()
        if (fullText.length <= MAX_CHUNK_CHARS) {
            chunks.add(
                NoteChunk(
                    index = chunks.size,
                    heading = section.heading,
                    startLine = section.startLine,
                    endLine = section.endLine,
                    text = fullText,
                    embeddingText = "$notePath | ${section.heading}\n$fullText",
                ),
            )
            continue
        }

        var buffer = ""
        var chunkStart = section.startLine
        var cursorLine = section.startLine
        val paragraphs = fullText.split(Regex("\\n{2,}"))

        for (para in paragraphs) {
            val paraLineCount = para.split('\n').size
            if (buffer.isNotEmpty() && buffer.length + para.length + 2 > MAX_CHUNK_CHARS) {
                chunks.add(
                    NoteChunk(
                        index = chunks.size,
                        heading = section.heading,
                        startLine = chunkStart,
                        endLine = maxOf(chunkStart, cursorLine - 1),
                        text = buffer,
                        embeddingText = "$notePath | ${section.heading}\n$buffer",
                    ),
                )
                buffer = ""
                chunkStart = cursorLine
            }
            if (para.length > MAX_CHUNK_CHARS) {
                var pos = 0
                while (pos < para.length) {
                    val slice = para.substring(pos, minOf(pos + MAX_CHUNK_CHARS, para.length))
                    chunks.add(
                        NoteChunk(
                            index = chunks.size,
                            heading = section.heading,
                            startLine = cursorLine,
                            endLine = cursorLine + paraLineCount - 1,
                            text = slice,
                            embeddingText = "$notePath | ${section.heading}\n$slice",
                        ),
                    )
                    pos += MAX_CHUNK_CHARS
                }
            } else {
                buffer = if (buffer.isNotEmpty()) "$buffer\n\n$para" else para
            }
            cursorLine += paraLineCount + 1
        }
        if (buffer.isNotEmpty()) {
            chunks.add(
                NoteChunk(
                    index = chunks.size,
                    heading = section.heading,
                    startLine = chunkStart,
                    endLine = section.endLine,
                    text = buffer,
                    embeddingText = "$notePath | ${section.heading}\n$buffer",
                ),
            )
        }
    }
    return chunks
}

/**
 * Safely converts arbitrary user/agent search input into an FTS5 MATCH string,
 * mirroring @skryf/core `sanitizeFtsQuery`.
 */
fun sanitizeFtsQuery(rawQuery: String): String? {
    val tokens = FTS_TOKEN_REGEX.findAll(rawQuery)
        .map { it.value.trim() }
        .filter { it.isNotEmpty() }
        .take(16)
        .toList()
    if (tokens.isEmpty()) return null
    return tokens.mapIndexed { idx, token ->
        val escaped = token.replace("\"", "\"\"")
        if (idx == tokens.lastIndex && token.length >= 3) "\"$escaped\"*" else "\"$escaped\""
    }.joinToString(" ")
}
