package dev.edgecompanion.core.sources.storage

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PdfTextRulesTest {
    private fun pages(vararg text: String) = text.mapIndexed { index, value -> PdfRawPage(index + 1, value) }

    @Test fun normalizationIsDeterministicAndRemovesControls() {
        assertEquals("a b\nc\n\nd", PdfTextRules.normalizePage("  a b  \r\nc\r\r\r\u0000d\u0007 "))
        assertEquals("x�y�", PdfTextRules.normalizePage("x\uD800y\uDC00"))
        assertEquals("😀 ok", PdfTextRules.normalizePage("😀 ok\u0085"))
        assertEquals("one\ntwo\n\nthree", PdfTextRules.normalizePage("one two\u000C\u000Cthree"))
        assertEquals("", PdfTextRules.normalizePage(" \n\t\r\n "))
    }

    @Test fun pdfTextV1DropsNelButPreservesOtherVersionedNoncharacters() {
        assertEquals("pdf-text-v1", PdfLimits.NORMALIZATION)
        assertEquals("ab\uFDD0\uDBFF\uDFFEc", PdfTextRules.normalizePage("a\u0085b\uFDD0\uDBFF\uDFFE\uFFFE\uFFFFc"))
    }

    @Test fun pageSpansPointIntoTheRevisionTextAndKeepNoTextPages() {
        val revision = PdfTextRules.assemble(pages("First page.", "   ", "Third\r\npage."))
        assertEquals("First page.\n\nThird\npage.", revision.text)
        assertEquals(listOf(2), revision.noTextPages)
        val (first, second, third) = revision.pages
        assertEquals("First page.", revision.text.substring(first.startUtf16, first.endUtf16))
        assertEquals(PdfPageStatus.NO_TEXT, second.status)
        assertEquals(second.startUtf16, second.endUtf16)
        assertEquals("Third\npage.", revision.text.substring(third.startUtf16, third.endUtf16))
        assertEquals(listOf(1, 2, 3), revision.pages.map { it.number })
    }

    @Test fun allPagesWithoutTextIsNeverSuccess() {
        assertEquals(ImportFailure.NO_TEXT_LAYER,
            assertFailsWith<ImportException> { PdfTextRules.assemble(pages("", " \n ", "\u0000")) }.failure)
        assertEquals(ImportFailure.MALFORMED, assertFailsWith<ImportException> { PdfTextRules.assemble(emptyList()) }.failure)
    }

    @Test fun pageAndTextLimitsAreEnforced() {
        val tooMany = (1..PdfLimits.PAGES + 1).map { PdfRawPage(it, "p$it") }
        assertEquals(ImportFailure.TOO_MANY_PAGES, assertFailsWith<ImportException> { PdfTextRules.assemble(tooMany) }.failure)
        PdfTextRules.assemble(tooMany.take(PdfLimits.PAGES))
        val exact = PdfTextRules.assemble(pages("a".repeat(10), "b".repeat(8)), maxUtf16Units = 20)
        assertEquals(20, exact.text.length)
        assertEquals(ImportFailure.TEXT_LIMIT, assertFailsWith<ImportException> {
            PdfTextRules.assemble(pages("a".repeat(10), "b".repeat(9)), maxUtf16Units = 20) }.failure)
    }

    @Test fun chunksStayInsideOnePageAndKeepSurrogatePairs() {
        val emoji = "😀"
        val revision = PdfTextRules.assemble(pages("abc" + emoji + "def", "", "ghijk"))
        val chunks = PdfTextRules.chunks(revision, 4)
        chunks.forEach { (page, range) ->
            val span = revision.pages.single { it.number == page }
            assertTrue(range.first >= span.startUtf16 && range.last < span.endUtf16)
            assertFalse(revision.text[range.last].isHighSurrogate())
        }
        assertEquals(revision.pages.filter { it.status == PdfPageStatus.TEXT }.sumOf { it.endUtf16 - it.startUtf16 },
            chunks.sumOf { it.second.count() })
        assertEquals(setOf(1, 3), chunks.map { it.first }.toSet())
    }

    /** The layout observed on API 37: one glyph per CRLF line, spaces dropped (see the results doc). */
    private fun glyphPerLine(vararg lines: String) =
        lines.joinToString("") { line -> line.filterNot { it.isWhitespace() } }.map { it.toString() }.joinToString("\r\n")
    private fun degraded(raw: String) = PdfTextRules.searchDegraded(PdfTextRules.normalizePage(raw))
    private fun mixedGlyphs(count: Int) = (0 until count).map { if (it % 2 == 0) "A" else "b" }

    @Test fun singleGlyphPdfiumLayoutIsSearchDegradedAndKeepsEveryGlyph() {
        assertEquals("single-glyph-lines-v1", PdfTextRules.SEARCH_DEGRADED_RULE)
        val split = glyphPerLine("Gamma synthetic page three.", "Second line.")
        val revision = PdfTextRules.assemble(pages("Alpha synthetic page one.", split, "", split))
        assertEquals(listOf(2, 4), revision.degradedSearchPages)
        assertEquals(listOf(3), revision.noTextPages)
        assertEquals(PdfPageStatus.TEXT, revision.pages[0].status)
        val page = revision.pages[1]
        // The text is kept exactly as extracted; only the status changes.
        assertEquals(PdfTextRules.normalizePage(split), revision.text.substring(page.startUtf16, page.endUtf16))
        assertEquals("GammasyntheticpagethreeSecondline",
            revision.text.substring(page.startUtf16, page.endUtf16).filter { it.isLetter() })
        // Punctuation that stays on its glyph's line ("e.") is still a glyph line.
        assertTrue(degraded(split.replace("e\r\n.", "e.")))
        // Degraded pages are still chunked for keyword search and inspection.
        assertEquals(setOf(1, 2, 4), PdfTextRules.chunks(revision, 8).map { it.first }.toSet())
    }

    @Test fun normalSyntheticFixturePagesAreNeverFlagged() {
        val dense = (1..60).joinToString("\n") { "p1 l$it synthetic ".padEnd(80, 'x') }
        val fixtures = listOf("First page.", "Third\r\npage.", "Alpha synthetic page one.",
            "Gamma synthetic page three.\nSecond line.\nThird line.", "Gamma synthetic page three.\nSecond line.",
            "Raw synthetic text", "Alpha synthetic orchard.", "Gamma synthetic telescope.", dense,
            "abc😀def", "ghijk", "a".repeat(10))
        val revision = PdfTextRules.assemble(fixtures.mapIndexed { index, text -> PdfRawPage(index + 1, text) })
        assertTrue(revision.degradedSearchPages.isEmpty())
        assertTrue(revision.pages.all { it.status == PdfPageStatus.TEXT })
    }

    @Test fun lookalikeLayoutsWithoutSplitCasedWordsAreNotFlagged() {
        // Digit columns, single-letter indexes and uncased scripts have no upper- and lower-case glyph pair.
        assertFalse(degraded((0 until 40).joinToString("\n") { (it % 10).toString() }))
        assertFalse(degraded(('A'..'Z').joinToString("\n")))
        assertFalse(degraded(('a'..'z').joinToString("\n")))
        assertFalse(degraded("日本語のテキストを縦に書いた合成ページです".map { it.toString() }.joinToString("\n")))
        // A bulleted list: half the lines are glyph lines.
        assertFalse(degraded((1..20).joinToString("\n") { "•\nSynthetic item $it" }))
        // Two letters or three code points on a line are not a glyph line.
        assertFalse(degraded((1..20).joinToString("\n") { if (it % 2 == 0) "Ab" else "cd" }))
        assertFalse(degraded((1..20).joinToString("\n") { if (it % 2 == 0) "A.)" else "b.)" }))
    }

    @Test fun degradedThresholdsAreInclusiveBoundaries() {
        assertEquals(12, PdfTextRules.MIN_GLYPH_LINES)
        assertEquals(90, PdfTextRules.GLYPH_LINE_PERCENT)
        assertFalse(degraded(mixedGlyphs(11).joinToString("\n")))
        assertTrue(degraded(mixedGlyphs(12).joinToString("\n")))
        // 18 of 20 non-blank lines is exactly 90%; 17 of 19 is below it. Blank lines are not counted.
        assertTrue(degraded((mixedGlyphs(18) + listOf("Synthetic words", "More words")).joinToString("\n\n")))
        assertFalse(degraded((mixedGlyphs(17) + listOf("Synthetic words", "More words")).joinToString("\n")))
    }

    @Test fun magicCheckIsAHintOnly() {
        assertTrue(PdfTextRules.looksLikePdf("%PDF-1.7\n".encodeToByteArray()))
        assertTrue(PdfTextRules.looksLikePdf(("junk".repeat(10) + "%PDF-1.4").encodeToByteArray()))
        assertFalse(PdfTextRules.looksLikePdf("hello world".encodeToByteArray()))
        assertFalse(PdfTextRules.looksLikePdf(ByteArray(0)))
    }
}
