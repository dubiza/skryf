package com.dubiza.skryf.core.markdown

import com.dubiza.skryf.core.model.MergeResult

private val MERGE_LINE_SPLIT_REGEX = Regex("\\r?\\n")

private data class LineEditHunk(
    val baseStart: Int,
    val baseEnd: Int,
    val lines: List<String>,
)

private fun splitLines(text: String): List<String> =
    if (text.isEmpty()) emptyList() else text.split(MERGE_LINE_SPLIT_REGEX)

private fun diffLines(base: List<String>, target: List<String>): List<LineEditHunk> {
    var prefix = 0
    val minLen = minOf(base.size, target.size)
    while (prefix < minLen && base[prefix] == target[prefix]) {
        prefix++
    }

    var baseEnd = base.size
    var targetEnd = target.size
    while (baseEnd > prefix && targetEnd > prefix && base[baseEnd - 1] == target[targetEnd - 1]) {
        baseEnd--
        targetEnd--
    }

    val bSlice = base.subList(prefix, baseEnd)
    val tSlice = target.subList(prefix, targetEnd)
    val m = bSlice.size
    val n = tSlice.size

    if (m == 0 && n == 0) return emptyList()
    if (m == 0 || n == 0) {
        return listOf(LineEditHunk(prefix, prefix + m, tSlice.toList()))
    }
    if (m.toLong() * n.toLong() > 250_000L) {
        return listOf(LineEditHunk(prefix, prefix + m, tSlice.toList()))
    }

    val dp = Array(m + 1) { IntArray(n + 1) }
    for (i in m - 1 downTo 0) {
        val row = dp[i]
        val nextRow = dp[i + 1]
        val bLine = bSlice[i]
        for (j in n - 1 downTo 0) {
            row[j] = if (bLine == tSlice[j]) {
                nextRow[j + 1] + 1
            } else {
                maxOf(nextRow[j], row[j + 1])
            }
        }
    }

    val hunks = mutableListOf<LineEditHunk>()
    var i = 0
    var j = 0
    var hunkBaseStart = -1
    var hunkTargetStart = -1

    fun flush(bEnd: Int, tEnd: Int) {
        if (hunkBaseStart != -1) {
            hunks.add(
                LineEditHunk(
                    baseStart = prefix + hunkBaseStart,
                    baseEnd = prefix + bEnd,
                    lines = tSlice.subList(hunkTargetStart, tEnd).toList(),
                ),
            )
            hunkBaseStart = -1
            hunkTargetStart = -1
        }
    }

    while (i < m && j < n) {
        if (bSlice[i] == tSlice[j]) {
            flush(i, j)
            i++
            j++
        } else {
            if (hunkBaseStart == -1) {
                hunkBaseStart = i
                hunkTargetStart = j
            }
            if (dp[i + 1][j] >= dp[i][j + 1]) {
                i++
            } else {
                j++
            }
        }
    }

    if (i < m || j < n) {
        if (hunkBaseStart == -1) {
            hunkBaseStart = i
            hunkTargetStart = j
        }
        flush(m, n)
    } else {
        flush(i, j)
    }

    return hunks
}

private fun hunksOverlap(a: LineEditHunk, b: LineEditHunk): Boolean {
    if (a.baseStart == a.baseEnd && b.baseStart == b.baseEnd) {
        return a.baseStart == b.baseStart
    }
    if (a.baseStart == a.baseEnd) {
        return a.baseStart in b.baseStart..b.baseEnd
    }
    if (b.baseStart == b.baseEnd) {
        return b.baseStart in a.baseStart..a.baseEnd
    }
    return a.baseStart < b.baseEnd && b.baseStart < a.baseEnd
}

/**
 * Dependency-free 3-way Markdown line merge mirroring @skryf/core `threeWayMergeMarkdown`.
 */
fun threeWayMergeMarkdown(baseText: String, oursText: String, theirsText: String): MergeResult {
    if (oursText == theirsText) return MergeResult(oursText, clean = true, conflictCount = 0)
    if (oursText == baseText) return MergeResult(theirsText, clean = true, conflictCount = 0)
    if (theirsText == baseText) return MergeResult(oursText, clean = true, conflictCount = 0)

    val newline = if ("\r\n" in oursText || "\r\n" in theirsText) "\r\n" else "\n"
    val base = splitLines(baseText)
    val ours = splitLines(oursText)
    val theirs = splitLines(theirsText)

    val oursHunks = diffLines(base, ours)
    val theirsHunks = diffLines(base, theirs)

    val output = mutableListOf<String>()
    var cursor = 0
    var oi = 0
    var ti = 0
    var conflictCount = 0

    while (oi < oursHunks.size || ti < theirsHunks.size) {
        val oh = oursHunks.getOrNull(oi)
        val th = theirsHunks.getOrNull(ti)

        if (oh != null && (th == null || oh.baseEnd < th.baseStart || (oh.baseEnd == th.baseStart && !hunksOverlap(oh, th)))) {
            output.addAll(base.subList(cursor, oh.baseStart))
            output.addAll(oh.lines)
            cursor = oh.baseEnd
            oi++
            continue
        }

        if (th != null && (oh == null || th.baseEnd < oh.baseStart || (th.baseEnd == oh.baseStart && !hunksOverlap(oh, th)))) {
            output.addAll(base.subList(cursor, th.baseStart))
            output.addAll(th.lines)
            cursor = th.baseEnd
            ti++
            continue
        }

        if (oh == null || th == null) break
        val startOi = oi
        val startTi = ti
        val regionStart = minOf(oh.baseStart, th.baseStart)
        var regionEnd = maxOf(oh.baseEnd, th.baseEnd)
        oi++
        ti++

        var expanded = true
        while (expanded) {
            expanded = false
            val nextOh = oursHunks.getOrNull(oi)
            if (nextOh != null && nextOh.baseStart <= regionEnd) {
                regionEnd = maxOf(regionEnd, nextOh.baseEnd)
                oi++
                expanded = true
            }
            val nextTh = theirsHunks.getOrNull(ti)
            if (nextTh != null && nextTh.baseStart <= regionEnd) {
                regionEnd = maxOf(regionEnd, nextTh.baseEnd)
                ti++
                expanded = true
            }
        }

        fun applySlice(hunks: List<LineEditHunk>): List<String> {
            val result = mutableListOf<String>()
            var pos = regionStart
            for (h in hunks) {
                result.addAll(base.subList(pos, h.baseStart))
                result.addAll(h.lines)
                pos = h.baseEnd
            }
            result.addAll(base.subList(pos, regionEnd))
            return result
        }

        val oursLines = applySlice(oursHunks.subList(startOi, oi))
        val theirsLines = applySlice(theirsHunks.subList(startTi, ti))

        output.addAll(base.subList(cursor, regionStart))
        if (oursLines == theirsLines) {
            output.addAll(oursLines)
        } else {
            conflictCount++
            output.add("<<<<<<< local")
            output.addAll(oursLines)
            output.add("=======")
            output.addAll(theirsLines)
            output.add(">>>>>>> remote")
        }
        cursor = regionEnd
    }

    output.addAll(base.subList(cursor, base.size))
    return MergeResult(
        merged = output.joinToString(newline),
        clean = conflictCount == 0,
        conflictCount = conflictCount,
    )
}
