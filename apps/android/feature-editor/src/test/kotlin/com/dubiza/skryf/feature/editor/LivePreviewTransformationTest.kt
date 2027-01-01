package com.dubiza.skryf.feature.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LivePreviewTransformationTest {

    private val palette = LivePreviewPalette()

    private fun assertOffsetMappingInvariants(raw: String, selStart: Int, selEnd: Int, composing: Boolean) {
        val result = buildLivePreviewTransformedText(
            rawText = raw,
            selectionStart = selStart,
            selectionEnd = selEnd,
            hasActiveComposition = composing,
            palette = palette,
        )
        val transLen = result.text.length
        val mapping = result.offsetMapping

        var prevTrans = -1
        for (i in 0..raw.length) {
            val mapped = mapping.originalToTransformed(i)
            assertTrue("originalToTransformed($i)=$mapped out of 0..$transLen", mapped in 0..transLen)
            assertTrue("originalToTransformed not monotonic at $i: $mapped < $prevTrans", mapped >= prevTrans)
            prevTrans = mapped
        }

        var prevOrig = -1
        for (j in 0..transLen) {
            val mapped = mapping.transformedToOriginal(j)
            assertTrue("transformedToOriginal($j)=$mapped out of 0..${raw.length}", mapped in 0..raw.length)
            assertTrue("transformedToOriginal not monotonic at $j: $mapped < $prevOrig", mapped >= prevOrig)
            prevOrig = mapped
        }
    }

    @Test
    fun collapsesInactiveLineSyntaxAndRevealsActiveCursorLine() {
        val doc = "# Heading One\nParagraph with **bold**, *italic*, `code`, ==hi==, ~~old~~, [[Projects/Alpha|Alpha]] and #tag/sub.\n- [ ] Open task\n- [x] Done task\n> Quote line\n"
        // Cursor directly on the Quote line -> Heading, Paragraph, and Tasks collapse syntax while Quote stays raw
        val quoteCursor = doc.indexOf("Quote")
        val transformed = buildLivePreviewTransformedText(doc, quoteCursor, quoteCursor, false, palette)
        val rendered = transformed.text.text

        assertFalse("Heading hashes should be hidden on inactive line", rendered.startsWith("# "))
        assertTrue(rendered.contains("Heading One"))
        assertFalse("Bold delimiters should collapse on inactive line", "**bold**" in rendered)
        assertTrue("Alias display text should remain", "Alpha" in rendered)
        assertFalse("Target prefix should hide behind alias", "Projects/Alpha|" in rendered)
        assertTrue("Open task checkbox glyph should render", "☐ " in rendered)
        assertTrue("Done task checkbox glyph should render", "☑ " in rendered)
        assertTrue("Active cursor line should reveal raw quote syntax", "> Quote line" in rendered)

        // Cursor on trailing empty line after '\n' -> Quote line is now inactive and renders bar glyph
        val endTransformed = buildLivePreviewTransformedText(doc, doc.length, doc.length, false, palette)
        assertTrue("Inactive quote line should render bar glyph", "▎ Quote line" in endTransformed.text.text)

        assertOffsetMappingInvariants(doc, doc.length, doc.length, false)
        assertOffsetMappingInvariants(doc, quoteCursor, quoteCursor, false)
        assertOffsetMappingInvariants(doc, 0, 0, false)
        assertOffsetMappingInvariants(doc, 25, 40, false)
    }

    @Test
    fun revealsFullRawSyntaxDuringActiveImeComposition() {
        val doc = "# Title\nSome **bold** [[Link]] text\n"
        val result = buildLivePreviewTransformedText(doc, 10, 10, hasActiveComposition = true, palette = palette)
        assertEquals(doc, result.text.text)
        assertOffsetMappingInvariants(doc, 10, 10, true)
    }

    @Test
    fun preservesOffsetsWithEmojisFrontmatterAndCodeFences() {
        val doc = "---\ntitle: Emoji 🚀\ntags:\n  - dev\n---\n\n# Rocket 🚀\n```kotlin\nval x = \"[[NotALink]]\"\n```\n- [ ] Launch 🎉\n"
        for (cursor in listOf(0, 15, doc.indexOf("Rocket"), doc.indexOf("kotlin"), doc.length)) {
            assertOffsetMappingInvariants(doc, cursor, cursor, false)
            assertOffsetMappingInvariants(doc, cursor, cursor, true)
        }
    }

    @Test
    fun detectsWikiLinkAndTagAutocompleteTriggers() {
        val wiki = detectActiveAutocomplete("See [[Proj", 10)
        assertTrue(wiki is ActiveAutocomplete.WikiLink)
        assertEquals("Proj", (wiki as ActiveAutocomplete.WikiLink).query)

        val tag = detectActiveAutocomplete("Note #mob", 9)
        assertTrue(tag is ActiveAutocomplete.Tag)
        assertEquals("mob", (tag as ActiveAutocomplete.Tag).query)
    }
}
