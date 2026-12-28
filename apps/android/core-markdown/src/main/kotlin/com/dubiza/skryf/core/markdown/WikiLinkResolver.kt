package com.dubiza.skryf.core.markdown

import com.dubiza.skryf.core.model.RewriteResult
import org.snakeyaml.engine.v2.api.Dump
import org.snakeyaml.engine.v2.api.DumpSettings
import org.snakeyaml.engine.v2.common.FlowStyle

private val WIKILINK_REWRITE_REGEX = Regex("(!)?\\[\\[([^\\]\\r\\n]+?)\\]\\]")
private val SECTION_HEADING_REGEX = Regex("^(#{1,6})[ \\t]+(.+?)(?:[ \\t]+#+)?[ \\t]*$")
private val LINE_SPLIT_REGEX = Regex("\\r?\\n")

fun stripMdExtension(filePath: String): String =
    if (filePath.lowercase().endsWith(".md")) filePath.substring(0, filePath.length - 3) else filePath

private fun getDirname(filePath: String): String {
    val idx = filePath.lastIndexOf('/')
    return if (idx == -1) "" else filePath.substring(0, idx)
}

private fun pathDistance(fromDir: String, candidatePath: String): Int {
    val fromParts = if (fromDir.isEmpty()) emptyList() else fromDir.split('/')
    val toDir = getDirname(candidatePath)
    val toParts = if (toDir.isEmpty()) emptyList() else toDir.split('/')
    var common = 0
    while (common < fromParts.size && common < toParts.size && fromParts[common] == toParts[common]) {
        common++
    }
    return (fromParts.size - common) + (toParts.size - common)
}

data class KnownPathsIndex(
    val byLowerPath: Map<String, String>,
    val byLowerNoExt: Map<String, String>,
    val byLowerBasename: Map<String, List<String>>,
)

fun buildKnownPathsIndex(paths: Iterable<String>): KnownPathsIndex {
    val byLowerPath = HashMap<String, String>()
    val byLowerNoExt = HashMap<String, String>()
    val byLowerBasename = HashMap<String, MutableList<String>>()

    for (p in paths) {
        byLowerPath[p.lowercase()] = p
        byLowerNoExt[stripMdExtension(p).lowercase()] = p
        val base = getBasenameWithoutMd(p).lowercase()
        byLowerBasename.getOrPut(base) { mutableListOf() }.add(p)
    }

    return KnownPathsIndex(byLowerPath, byLowerNoExt, byLowerBasename)
}

/**
 * Resolves an Obsidian [[wikilink]] target using Obsidian's precedence:
 * 1. Empty target ([[#Heading]]) -> sourcePath
 * 2. Exact path match (with or without .md, case-insensitive)
 * 3. Closest/shortest basename match across vault
 */
fun resolveWikiLinkTarget(
    targetRaw: String,
    sourcePath: String,
    index: KnownPathsIndex,
): String? {
    val trimmed = targetRaw.trim().trimStart('/')
    if (trimmed.isEmpty()) return sourcePath

    val lower = trimmed.lowercase()
    index.byLowerPath[lower]?.let { return it }
    index.byLowerNoExt[stripMdExtension(lower)]?.let { return it }

    val baseCandidates = index.byLowerBasename[getBasenameWithoutMd(lower)] ?: return null
    if (baseCandidates.isEmpty()) return null
    if (baseCandidates.size == 1) return baseCandidates[0]

    val sourceDir = getDirname(sourcePath)
    return baseCandidates.minWithOrNull(
        compareBy<String> { pathDistance(sourceDir, it) }
            .thenBy { it.length }
            .thenBy { it },
    )
}

/**
 * Rewrites Obsidian [[wikilinks]] and ![[embeds]] targeting `oldPath` to `newPath`,
 * preserving #Heading anchors, |Alias text, and ignoring code fences & inline code spans.
 */
fun rewriteWikiLinksOnMove(
    markdownContent: String,
    oldPath: String,
    newPath: String,
): RewriteResult {
    val oldNoExt = stripMdExtension(oldPath)
    val newNoExt = stripMdExtension(newPath)
    val oldBase = getBasenameWithoutMd(oldPath)
    val newBase = getBasenameWithoutMd(newPath)
    val oldLowerPath = oldPath.lowercase()
    val oldLowerNoExt = oldNoExt.lowercase()
    val oldLowerBase = oldBase.lowercase()
    val newIsMarkdown = newPath.lowercase().endsWith(".md")
    val isSameBasename = oldLowerBase == newBase.lowercase()

    val newline = if ("\r\n" in markdownContent) "\r\n" else "\n"
    val lines = markdownContent.split(LINE_SPLIT_REGEX)
    var inFence = false
    var fenceChar = ' '
    var fenceLength = 0
    var rewrittenCount = 0

    val updatedLines = lines.map { line ->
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
            return@map line
        }

        if (inFence) return@map line

        val masked = stripInlineCode(line)
        val replacements = mutableListOf<Triple<Int, Int, String>>()

        for (match in WIKILINK_REWRITE_REGEX.findAll(masked)) {
            val start = match.range.first
            if (start > 0 && masked[start - 1] == '\\') continue

            val prefix = match.groupValues[1]
            val inner = match.groupValues[2]
            val pipeIndex = inner.indexOf('|')
            val aliasPart = if (pipeIndex != -1) inner.substring(pipeIndex) else ""
            val beforePipe = if (pipeIndex != -1) inner.substring(0, pipeIndex) else inner

            val hashIndex = beforePipe.indexOf('#')
            val headingPart = if (hashIndex != -1) beforePipe.substring(hashIndex) else ""
            val rawTarget = (if (hashIndex != -1) beforePipe.substring(0, hashIndex) else beforePipe).trim()
            if (rawTarget.isEmpty()) continue

            val normalizedTarget = rawTarget.trimStart('/')
            val targetLower = normalizedTarget.lowercase()
            val targetLowerNoExt = stripMdExtension(targetLower)

            val matchesExactPath = targetLower == oldLowerPath || targetLowerNoExt == oldLowerNoExt
            val matchesBasename = '/' !in normalizedTarget && targetLowerNoExt == oldLowerBase

            if (!matchesExactPath && !matchesBasename) continue

            val nextTarget = when {
                matchesExactPath && '/' in normalizedTarget ->
                    if (newIsMarkdown && !targetLower.endsWith(".md")) newNoExt else newPath
                isSameBasename -> continue
                else -> if (newIsMarkdown) newBase else newPath
            }

            val nextValue = "$prefix[[$nextTarget$headingPart$aliasPart]]"
            val end = match.range.last + 1
            if (nextValue != line.substring(start, end)) {
                replacements.add(Triple(start, end, nextValue))
            }
        }

        if (replacements.isEmpty()) return@map line

        val sb = StringBuilder(line)
        for (r in replacements.indices.reversed()) {
            val (start, end, value) = replacements[r]
            sb.replace(start, end, value)
            rewrittenCount++
        }
        sb.toString()
    }

    return RewriteResult(
        content = updatedLines.joinToString(newline),
        rewrittenCount = rewrittenCount,
    )
}

/**
 * Patches YAML frontmatter keys cleanly (null deletes a key) while preserving body prose byte-for-byte.
 */
fun updateFrontmatterContent(
    markdownContent: String,
    patch: Map<String, Any?>,
): String {
    val hasBom = markdownContent.startsWith('\uFEFF')
    val bom = if (hasBom) "\uFEFF" else ""
    val split = splitFrontmatter(markdownContent)
    val next = LinkedHashMap<String, Any?>(split.frontmatter)

    for ((key, value) in patch) {
        if (value == null) {
            next.remove(key)
        } else {
            next[key] = value
        }
    }

    if (next.isEmpty()) {
        return "$bom${split.body}"
    }

    val dumpSettings = DumpSettings.builder()
        .setDefaultFlowStyle(FlowStyle.BLOCK)
        .setBestLineBreak("\n")
        .setWidth(Int.MAX_VALUE)
        .build()
    val yamlBlock = Dump(dumpSettings).dumpToString(next).trimEnd()
    val separator = if (split.body.startsWith("\n") || split.body.startsWith("\r\n")) "" else "\n"
    return "$bom---\n$yamlBlock\n---$separator${split.body}"
}

/**
 * Appends text under a specific Markdown heading (creating it if absent) or at EOF.
 */
fun appendToSectionOrEnd(
    markdownContent: String,
    textToAppend: String,
    heading: String? = null,
): String {
    val addition = textToAppend.replace(Regex("\\r?\\n$"), "")
    if (addition.isEmpty()) return markdownContent

    val newline = if ("\r\n" in markdownContent) "\r\n" else "\n"
    if (heading.isNullOrBlank()) {
        val trimmedEnd = markdownContent.trimEnd()
        return if (trimmedEnd.isEmpty()) "$addition$newline" else "$trimmedEnd$newline$addition$newline"
    }

    val cleanHeading = heading.trim().replace(Regex("^#{1,6}\\s+"), "").trim()
    val targetLower = cleanHeading.lowercase()
    val lines = markdownContent.split(LINE_SPLIT_REGEX)

    var inFence = false
    var fenceChar = ' '
    var fenceLength = 0
    var foundIndex = -1
    var foundLevel = 0

    for (i in lines.indices) {
        val line = lines[i]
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
            continue
        }
        if (inFence) continue

        val hMatch = SECTION_HEADING_REGEX.find(line) ?: continue
        val level = hMatch.groupValues[1].length
        val text = hMatch.groupValues[2].trim()

        if (foundIndex == -1) {
            if (text.lowercase() == targetLower) {
                foundIndex = i
                foundLevel = level
            }
        } else if (level <= foundLevel) {
            var insertAt = i
            while (insertAt > foundIndex + 1 && lines[insertAt - 1].isBlank()) {
                insertAt--
            }
            val nextLines = buildList {
                addAll(lines.subList(0, insertAt))
                add(addition)
                add("")
                addAll(lines.subList(i, lines.size))
            }
            return nextLines.joinToString(newline)
        }
    }

    if (foundIndex != -1) {
        val trimmed = lines.toMutableList()
        while (trimmed.size > foundIndex + 1 && trimmed.last().isBlank()) {
            trimmed.removeAt(trimmed.lastIndex)
        }
        trimmed.add(addition)
        return "${trimmed.joinToString(newline)}$newline"
    }

    val trimmedEnd = markdownContent.trimEnd()
    return if (trimmedEnd.isEmpty()) {
        "## $cleanHeading$newline$newline$addition$newline"
    } else {
        "$trimmedEnd$newline$newline## $cleanHeading$newline$newline$addition$newline"
    }
}

/**
 * Toggles a Markdown task checkbox on a 1-based line number (`- [ ]` <-> `- [x]`).
 */
fun toggleTaskCheckboxAtLine(markdownContent: String, lineNumber: Int): String {
    val newline = if ("\r\n" in markdownContent) "\r\n" else "\n"
    val lines = markdownContent.split(LINE_SPLIT_REGEX).toMutableList()
    val idx = lineNumber - 1
    if (idx !in lines.indices) return markdownContent

    val line = lines[idx]
    val checkboxRegex = Regex("^([ \\t]*(?:[-*+]|\\d+\\.)[ \\t]+\\[)([ xX])(\\].*)$")
    val match = checkboxRegex.find(line) ?: return markdownContent
    val nextMark = if (match.groupValues[2].lowercase() == "x") " " else "x"
    lines[idx] = "${match.groupValues[1]}$nextMark${match.groupValues[3]}"
    return lines.joinToString(newline)
}
