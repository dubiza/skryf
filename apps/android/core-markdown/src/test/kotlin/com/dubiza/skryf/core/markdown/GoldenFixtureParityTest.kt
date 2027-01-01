package com.dubiza.skryf.core.markdown

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class GoldenFixtureParityTest {

    private fun loadSuite(): JsonObject {
        val candidates = listOf(
            File("../../packages/core/fixtures/markdown-suite.json"),
            File("../../../packages/core/fixtures/markdown-suite.json"),
        )
        val fixtureFile = candidates.firstOrNull { it.exists() }
            ?: error("Could not locate packages/core/fixtures/markdown-suite.json from ${File(".").absolutePath}")
        return Json.parseToJsonElement(fixtureFile.readText()).jsonObject
    }

    @Test
    fun parseCasesMatchGoldenSuite() {
        val suite = loadSuite()
        for (item in suite["parseCases"]!!.jsonArray) {
            val tc = item.jsonObject
            val path = tc["path"]!!.jsonPrimitive.content
            val content = tc["content"]!!.jsonPrimitive.content
            val expected = tc["expected"]!!.jsonObject

            val parsed = parseMarkdownNote(path, content)
            assertEquals(expected["title"]!!.jsonPrimitive.content, parsed.title)
            assertEquals(expected["basename"]!!.jsonPrimitive.content, parsed.basename)
            assertEquals(expected["aliases"]!!.jsonArray.map { it.jsonPrimitive.content }, parsed.aliases)
            assertEquals(expected["tagsSorted"]!!.jsonArray.map { it.jsonPrimitive.content }, parsed.tags.sorted())
            assertEquals(
                expected["headings"]!!.jsonArray.map { it.jsonPrimitive.content },
                parsed.headings.map { "${it.level}:${it.text}" },
            )

            val expectedTasks = expected["tasks"]!!.jsonArray.map { it.jsonObject }
            assertEquals(expectedTasks.size, parsed.tasks.size)
            expectedTasks.zip(parsed.tasks).forEach { (exp, actual) ->
                assertEquals(exp["text"]!!.jsonPrimitive.content, actual.text)
                assertEquals(exp["completed"]!!.jsonPrimitive.boolean, actual.completed)
                assertEquals(exp["lineNumber"]!!.jsonPrimitive.int, actual.lineNumber)
            }

            val expectedLinks = expected["links"]!!.jsonArray.map { it.jsonObject }
            assertEquals(expectedLinks.size, parsed.links.size)
            expectedLinks.zip(parsed.links).forEach { (exp, actual) ->
                assertEquals(exp["target"]!!.jsonPrimitive.content, actual.targetRaw)
                assertEquals(exp["heading"]?.jsonPrimitive?.contentOrNull, actual.heading)
                assertEquals(exp["alias"]?.jsonPrimitive?.contentOrNull, actual.alias)
                assertEquals(exp["embed"]!!.jsonPrimitive.boolean, actual.isEmbed)
            }
        }
    }

    @Test
    fun resolveCasesMatchGoldenSuite() {
        val suite = loadSuite()
        for (item in suite["resolveCases"]!!.jsonArray) {
            val tc = item.jsonObject
            val index = buildKnownPathsIndex(tc["knownPaths"]!!.jsonArray.map { it.jsonPrimitive.content })
            for (qElem in tc["queries"]!!.jsonArray) {
                val q = qElem.jsonObject
                val actual = resolveWikiLinkTarget(
                    targetRaw = q["targetRaw"]!!.jsonPrimitive.content,
                    sourcePath = q["sourcePath"]!!.jsonPrimitive.content,
                    index = index,
                )
                val expected = if (q["expected"] is JsonNull) null else q["expected"]?.jsonPrimitive?.contentOrNull
                assertEquals(expected, actual)
            }
        }
    }

    @Test
    fun rewriteCasesMatchGoldenSuite() {
        val suite = loadSuite()
        for (item in suite["rewriteCases"]!!.jsonArray) {
            val tc = item.jsonObject
            val res = rewriteWikiLinksOnMove(
                markdownContent = tc["content"]!!.jsonPrimitive.content,
                oldPath = tc["oldPath"]!!.jsonPrimitive.content,
                newPath = tc["newPath"]!!.jsonPrimitive.content,
            )
            assertEquals(tc["expectedRewrittenCount"]!!.jsonPrimitive.int, res.rewrittenCount)
            for (snippet in tc["mustContain"]!!.jsonArray.map { it.jsonPrimitive.content }) {
                assertTrue("Expected rewrite output to contain '$snippet'\nGot:\n${res.content}", snippet in res.content)
            }
        }
    }

    @Test
    fun frontmatterPatchCasesMatchGoldenSuite() {
        val suite = loadSuite()
        for (item in suite["frontmatterPatchCases"]!!.jsonArray) {
            val tc = item.jsonObject
            val patch = buildMap<String, Any?> {
                for ((k, v) in tc["patch"]!!.jsonObject) {
                    put(
                        k,
                        when (v) {
                            is JsonNull -> null
                            is JsonPrimitive -> v.content
                            is JsonArray -> v.map { it.jsonPrimitive.content }
                            else -> v.toString()
                        },
                    )
                }
            }
            val updated = updateFrontmatterContent(tc["content"]!!.jsonPrimitive.content, patch)
            for (snippet in tc["mustContain"]!!.jsonArray.map { it.jsonPrimitive.content }) {
                assertTrue("Expected frontmatter output to contain '$snippet'\nGot:\n$updated", snippet in updated)
            }
            for (snippet in tc["mustNotContain"]!!.jsonArray.map { it.jsonPrimitive.content }) {
                assertFalse("Expected frontmatter output NOT to contain '$snippet'\nGot:\n$updated", snippet in updated)
            }
            assertTrue(updated.endsWith(tc["expectedBodySuffix"]!!.jsonPrimitive.content))
        }
    }

    @Test
    fun appendSectionCasesMatchGoldenSuite() {
        val suite = loadSuite()
        for (item in suite["appendSectionCases"]!!.jsonArray) {
            val tc = item.jsonObject
            val heading = if (tc["heading"] is JsonNull) null else tc["heading"]?.jsonPrimitive?.contentOrNull
            val out = appendToSectionOrEnd(
                markdownContent = tc["content"]!!.jsonPrimitive.content,
                textToAppend = tc["text"]!!.jsonPrimitive.content,
                heading = heading,
            )
            for (snippet in tc["mustContain"]!!.jsonArray.map { it.jsonPrimitive.content }) {
                assertTrue("Expected append output to contain '$snippet'\nGot:\n$out", snippet in out)
            }
        }
    }

    @Test
    fun mergeCasesMatchGoldenSuite() {
        val suite = loadSuite()
        for (item in suite["mergeCases"]!!.jsonArray) {
            val tc = item.jsonObject
            val res = threeWayMergeMarkdown(
                baseText = tc["base"]!!.jsonPrimitive.content,
                oursText = tc["ours"]!!.jsonPrimitive.content,
                theirsText = tc["theirs"]!!.jsonPrimitive.content,
            )
            assertEquals(tc["expectedClean"]!!.jsonPrimitive.boolean, res.clean)
            assertEquals(tc["expectedConflictCount"]!!.jsonPrimitive.int, res.conflictCount)
            for (snippet in tc["mustContain"]!!.jsonArray.map { it.jsonPrimitive.content }) {
                assertTrue("Expected merge output to contain '$snippet'\nGot:\n${res.merged}", snippet in res.merged)
            }
        }
    }

    @Test
    fun ftsSanitizeCasesMatchGoldenSuite() {
        val suite = loadSuite()
        for (item in suite["ftsSanitizeCases"]!!.jsonArray) {
            val tc = item.jsonObject
            val actual = sanitizeFtsQuery(tc["query"]!!.jsonPrimitive.content)
            val expected = if (tc["expected"] is JsonNull) null else tc["expected"]?.jsonPrimitive?.contentOrNull
            if (expected == null) assertNull(actual) else assertEquals(expected, actual)
        }
    }
}
