package com.jmanc3.kakounebrain.input.kak

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JUnit 4 unit tests for KakouneBrain's pure-Kotlin Kakoune core (no IntelliJ fixture or
 * external binary required). Assertions match upstream Kakoune behavior, including upstream
 * regression fixtures.
 */
class KakSelectorsTest {

    // ---- Helpers ----

    private fun at(offset: Int, targetColumn: Int = -1): KakSelection =
        KakSelection(offset, offset, targetColumn)

    private fun sel(anchor: Int, cursor: Int, targetColumn: Int = -1): KakSelection =
        KakSelection(anchor, cursor, targetColumn)

    private fun assertRange(expectedAnchor: Int, expectedCursor: Int, actual: KakSelection?) {
        assertNotNull("Expected selection ($expectedAnchor, $expectedCursor) but was null", actual)
        assertEquals("anchor mismatch (actual=$actual)", expectedAnchor, actual!!.anchor)
        assertEquals("cursor mismatch (actual=$actual)", expectedCursor, actual.cursor)
    }

    private fun assertSlices(buf: KakBuffer, expected: List<String>, actual: List<KakSelection>) {
        assertEquals(expected, actual.map { buf.slice(it) })
    }

    private fun parseMarked(spec: String): Pair<KakBuffer, KakSelectionList> {
        val sb = StringBuilder(spec.length)
        val sels = ArrayList<KakSelection>()
        var i = 0
        while (i < spec.length) {
            if (spec[i] == '«') {
                val start = sb.length
                i++
                while (i < spec.length && spec[i] != '»') {
                    sb.append(spec[i++])
                }
                require(i < spec.length && spec[i] == '»') { "Unclosed « in: $spec" }
                val end = sb.length
                require(end > start) { "Empty «» marker in: $spec" }
                val cursor = if (
                    end >= 2 &&
                    Character.isLowSurrogate(sb[end - 1]) &&
                    Character.isHighSurrogate(sb[end - 2])
                ) end - 2 else end - 1
                sels.add(KakSelection(start, cursor))
                i++
            } else {
                sb.append(spec[i++])
            }
        }
        val buf = KakBuffer(sb.toString())
        val list = if (sels.isEmpty()) KakSelectionList.single(0) else KakSelectionList(sels, sels.lastIndex)
        return buf to list
    }

    private fun whole(buf: KakBuffer): KakSelectionList =
        KakSelectionList.single(KakSelection(0, buf.backOffset))

    private fun registerContext(
        bufferName: String = "test.txt",
        selectionsContent: List<String> = listOf("a"),
        selections: KakSelectionList = KakSelectionList.single(0),
        onSetCaptures: (Int, List<String>) -> Unit = { _, _ -> },
    ): KakRegisterManager.RegisterContext = object : KakRegisterManager.RegisterContext {
        override val bufferName: String = bufferName
        override val selectionsContent: List<String> = selectionsContent
        override val selections: KakSelectionList = selections
        override fun setCaptures(groupIndex: Int, values: List<String>) = onSetCaptures(groupIndex, values)
    }

    // ---- mergeSelections (upstream: src/normal.cc test_merge_selection) ----

    @Test
    fun testMergeSelectionUpstream() {
        assertRange(1, 4, mergeSelections(sel(1, 2), sel(3, 4)))
        assertRange(1, 2, mergeSelections(sel(1, 2), sel(1, 2)))
        assertRange(1, 0, mergeSelections(sel(1, 2), sel(0, 0)))
        assertRange(0, 3, mergeSelections(sel(1, 2), sel(0, 3)))
        assertRange(1, 2, mergeSelections(sel(1, 3), sel(4, 2)))
        assertRange(1, 1, mergeSelections(sel(1, 2), sel(1, 1)))
    }

    @Test
    fun testMergeSelectionBackwardAndCaptures() {
        // Backward + backward picks max anchor
        assertRange(6, 1, mergeSelections(sel(5, 3), sel(6, 1)))
        assertRange(6, 1, mergeSelections(sel(6, 4), sel(3, 1)))
        // Single-char (both forward and backward) + forward picks min anchor
        assertRange(1, 5, mergeSelections(at(3), sel(1, 5)))
        // Single-char + backward picks max anchor
        assertRange(5, 1, mergeSelections(at(3), sel(5, 1)))
        // Preserves existing captures when newSel has none; replaces otherwise
        val withOld = mergeSelections(
            KakSelection(1, 2, captures = listOf("old")),
            KakSelection(3, 4),
        )
        assertEquals(listOf("old"), withOld.captures)
        val withNew = mergeSelections(
            KakSelection(1, 2, captures = listOf("old")),
            KakSelection(3, 4, captures = listOf("new")),
        )
        assertEquals(listOf("new"), withNew.captures)
    }

    // ---- KakSelection & KakSelectionList ----

    @Test
    fun testSelectionListSortMergeAndRemove() {
        assertRange(2, 5, keepDirection(sel(5, 2), sel(0, 1)))
        assertRange(5, 2, keepDirection(sel(2, 5), sel(1, 0)))
        assertRange(2, 5, keepDirection(sel(2, 5), at(0)))

        assertTrue(sel(0, 2).overlaps(sel(2, 4)))
        assertTrue(sel(4, 2).overlaps(sel(0, 2)))
        assertFalse(sel(0, 2).overlaps(sel(3, 5)))

        val unsorted = KakSelectionList(listOf(sel(5, 7), sel(1, 2), sel(3, 4)), mainIndex = 0)
        val sorted = unsorted.sort()
        assertEquals(listOf(sel(1, 2), sel(3, 4), sel(5, 7)), sorted.selections)
        assertEquals(2, sorted.mainIndex)

        // Merging preserves earlier selection's direction and adjusts mainIndex
        val overlapping = KakSelectionList(listOf(sel(3, 1), sel(2, 5), sel(8, 9)), mainIndex = 2)
        val merged = overlapping.mergeOverlapping()
        assertEquals(listOf(sel(5, 1), sel(8, 9)), merged.selections)
        assertEquals(1, merged.mainIndex)

        val consec = KakSelectionList(listOf(sel(0, 1), sel(2, 3), sel(5, 5)), mainIndex = 1)
        val mergedConsec = consec.mergeConsecutive()
        assertEquals(listOf(sel(0, 3), sel(5, 5)), mergedConsec.selections)
        assertEquals(0, mergedConsec.mainIndex)

        val removed = KakSelectionList(listOf(at(0), at(2), at(4)), mainIndex = 2).removeAt(2)
        assertEquals(listOf(at(0), at(2)), removed.selections)
        assertEquals(1, removed.mainIndex)

        val removedBefore = KakSelectionList(listOf(at(0), at(2), at(4)), mainIndex = 2).removeAt(0)
        assertEquals(listOf(at(2), at(4)), removedBefore.selections)
        assertEquals(1, removedBefore.mainIndex)
    }

    // ---- KakBuffer & KakUnicode ----

    @Test
    fun testKakBufferTrailingNewlineAndNoTrailingNewline() {
        val empty = KakBuffer("")
        assertTrue(empty.isEmpty)
        assertEquals(1, empty.lineCount)
        assertEquals(0, empty.backOffset)
        assertEquals(0, empty.lineStart(0))
        assertEquals(0, empty.lineContentEnd(0))
        assertEquals(0, empty.lineLastOffset(0))
        assertFalse(empty.lineHasNewline(0))
        assertEquals("", empty.slice(at(0)))

        val singleNl = KakBuffer("\n")
        assertEquals(1, singleNl.lineCount)
        assertTrue(singleNl.endsWithNewline)
        assertEquals(0, singleNl.lineStart(0))
        assertEquals(0, singleNl.lineContentEnd(0))
        assertEquals(0, singleNl.lineLastOffset(0))
        assertTrue(singleNl.lineHasNewline(0))

        val withNl = KakBuffer("ab\ncd\n")
        assertEquals(2, withNl.lineCount)
        assertEquals(2, withNl.lineLastOffset(0))
        assertEquals(1, withNl.lineLastContentOffset(0))
        assertEquals(5, withNl.lineLastOffset(1))
        assertEquals(4, withNl.lineLastContentOffset(1))
        assertEquals(1, withNl.lineOf(5))

        val noNl = KakBuffer("ab\ncd")
        assertEquals(2, noNl.lineCount)
        assertFalse(noNl.endsWithNewline)
        assertTrue(noNl.lineHasNewline(0))
        assertFalse(noNl.lineHasNewline(1))
        assertEquals(4, noNl.lineLastOffset(1))
        assertEquals(4, noNl.lineLastContentOffset(1))
        assertTrue(noNl.isEow(5))
        assertFalse(withNl.isEow(6))
    }

    @Test
    fun testKakBufferTabsOffsetLineAndSurrogates() {
        val buf = KakBuffer("\tabc\nx\nabcdef\n")
        assertEquals(4, buf.displayColumn(1, tabstop = 4))
        assertEquals(0, buf.offsetAtColumn(0, 2, tabstop = 4))
        assertEquals(1, buf.offsetAtColumn(0, 4, tabstop = 4))

        // Preserves target column across shorter line and avoids EOL unless MAX_COLUMN
        val (off1, tc1) = buf.offsetLine(3, -1, 1, tabstop = 4) // 'c' at col 6 -> line 1 "x\n"
        assertEquals(5, off1) // 'x' (not '\n')
        assertEquals(6, tc1)
        val (off2, _) = buf.offsetLine(off1, tc1, 1, tabstop = 4) // line 2 "abcdef\n"
        assertEquals(12, off2) // 'f' (not '\n' at 13)
        val (offEol, _) = buf.offsetLine(off1, MAX_COLUMN, 1, tabstop = 4)
        assertEquals(13, offEol) // '\n'

        // Without trailing newline, last line still reaches final char
        val noNl = KakBuffer("abcd\nx")
        assertEquals(5 to 3, noNl.offsetLine(3, -1, 1, tabstop = 4))

        // Surrogate pairs
        val emoji = "\uD83D\uDE00"
        val sBuf = KakBuffer("a${emoji}b")
        assertEquals(3, sBuf.charNext(1))
        assertEquals(1, sBuf.charPrev(3))
        assertEquals(emoji, sBuf.slice(at(1)))
    }

    @Test
    fun testKakUnicodeHorizontalBlank() {
        val expected = listOf(
            '\t', '\u000C', ' ', '\u00A0', '\u1680',
            '\u2000', '\u2001', '\u2002', '\u2003', '\u2004',
            '\u2005', '\u2006', '\u2007', '\u2008', '\u2009', '\u200A',
            '\u2028', '\u2029', '\u202F', '\u205F', '\u3000', '\uFEFF',
        )
        for (c in expected) {
            assertTrue("Expected horizontal blank for U+%04X".format(c.code), KakUnicode.isHorizontalBlank(c))
            assertTrue("Expected blank for U+%04X".format(c.code), KakUnicode.isBlank(c))
        }
        assertFalse(KakUnicode.isHorizontalBlank('\u000B'))
        assertFalse(KakUnicode.isHorizontalBlank('\u180E'))
        assertFalse(KakUnicode.isHorizontalBlank('\n'))
        assertFalse(KakUnicode.isHorizontalBlank('\r'))
        assertTrue(KakUnicode.isBlank('\u000B'))
        assertTrue(KakUnicode.isBlank('\n'))
        assertTrue(KakUnicode.isBlank('\r'))
        assertTrue(KakUnicode.isWord('_'))
        assertFalse(KakUnicode.isWord('_', extraWordChars = ""))
        assertEquals('a', KakUnicode.swapCase('A'))
        assertEquals('A', KakUnicode.swapCase('a'))
    }

    // ---- applySelect ----

    @Test
    fun testApplySelectModes() {
        val list = KakSelectionList(
            listOf(
                KakSelection(0, 0, captures = listOf("c0")),
                KakSelection(2, 2, captures = listOf("c1")),
                KakSelection(4, 4, captures = listOf("c2")),
            ),
            mainIndex = 2,
        )
        // Drop index 0 and 2 -> only index 1 stays, mainIndex clamped to 0, captures kept
        val replaced = KakSelectors.applySelect(list, SelectMode.REPLACE) { s ->
            if (s.cursor == 2) sel(2, 3) else null
        }
        assertNotNull(replaced)
        assertEquals(listOf(KakSelection(2, 3, captures = listOf("c1"))), replaced!!.selections)
        assertEquals(0, replaced.mainIndex)

        // All dropped -> null
        assertNull(KakSelectors.applySelect(list, SelectMode.REPLACE) { null })

        // APPEND appends from main and copies captures
        val appended = KakSelectors.applySelect(list, SelectMode.APPEND) { s ->
            sel(s.cursor + 2, s.cursor + 3)
        }!!
        assertEquals(4, appended.size)
        assertEquals(3, appended.mainIndex)
        assertEquals(listOf("c2"), appended.main.captures)

        // APPEND when func returns null leaves list unchanged
        assertEquals(list, KakSelectors.applySelect(list, SelectMode.APPEND) { null })
    }

    // ---- Word motions (w / W / e / E / b / B and Alt variants) ----

    @Test
    fun testSelectToNextWordUpstream() {
        run {
            val (buf, list) = parseMarked("foo «b»ar baz\n")
            val res = KakSelectors.selectToNextWord(buf, list.main, WordType.WORD)
            assertRange(4, 7, res)
            assertEquals("bar ", buf.slice(res!!))
        }
        run {
            val (buf, list) = parseMarked("«foo »bar baz\n")
            val res = KakSelectors.applySelect(list, SelectMode.EXTEND) {
                KakSelectors.selectToNextWord(buf, it, WordType.WORD)
            }!!
            assertSlices(buf, listOf("foo bar "), res.selections)
        }
        run {
            val (buf, list) = parseMarked("foo «b»ar-baz qux\n")
            val res = KakSelectors.selectToNextWord(buf, list.main, WordType.BIG_WORD)
            assertEquals("bar-baz ", buf.slice(res!!))
        }
        run {
            val (buf, list) = parseMarked("«foo »bar-baz qux\n")
            val res = KakSelectors.applySelect(list, SelectMode.EXTEND) {
                KakSelectors.selectToNextWord(buf, it, WordType.BIG_WORD)
            }!!
            assertSlices(buf, listOf("foo bar-baz "), res.selections)
        }
        // Punctuation vs word, crossing blank lines, EOF
        val buf = KakBuffer("a::  \n\nb")
        assertRange(1, 4, KakSelectors.selectToNextWord(buf, at(0), WordType.WORD))
        assertRange(7, 7, KakSelectors.selectToNextWord(buf, at(4), WordType.WORD))
        assertNull(KakSelectors.selectToNextWord(buf, at(7), WordType.WORD))
        assertNull(KakSelectors.selectToNextWord(KakBuffer("foo\n"), at(2), WordType.WORD))
        assertNull(KakSelectors.selectToNextWord(KakBuffer("foo"), at(2), WordType.WORD))
        assertRange(0, 5, KakSelectors.selectToNextWord(KakBuffer("foo   "), at(0), WordType.WORD))
    }

    @Test
    fun testSelectToNextWordEnd() {
        val buf = KakBuffer("foo  bar-baz\n\nqux")
        assertRange(0, 2, KakSelectors.selectToNextWordEnd(buf, at(0), WordType.WORD))
        assertRange(3, 7, KakSelectors.selectToNextWordEnd(buf, at(2), WordType.WORD))
        assertRange(3, 11, KakSelectors.selectToNextWordEnd(buf, at(2), WordType.BIG_WORD))
        assertRange(14, 16, KakSelectors.selectToNextWordEnd(buf, at(11), WordType.WORD))
        assertNull(KakSelectors.selectToNextWordEnd(buf, at(16), WordType.WORD))
        // Whitespace-only trailing run with and without newline
        assertRange(0, 2, KakSelectors.selectToNextWordEnd(KakBuffer("   \n"), at(0), WordType.WORD))
        assertRange(0, 2, KakSelectors.selectToNextWordEnd(KakBuffer("   "), at(0), WordType.WORD))
    }

    @Test
    fun testSelectToPreviousWordUpstream() {
        run {
            val (buf, list) = parseMarked("foo «b»ar baz\n")
            val res = KakSelectors.selectToPreviousWord(buf, list.main, WordType.WORD)
            assertRange(3, 0, res)
            assertEquals("foo ", buf.slice(res!!))
        }
        run {
            val (buf, list) = parseMarked("foo «b»ar baz\n")
            val res = KakSelectors.applySelect(list, SelectMode.EXTEND) {
                KakSelectors.selectToPreviousWord(buf, it, WordType.WORD)
            }!!
            assertRange(4, 0, res.main)
            assertEquals("foo b", buf.slice(res.main))
        }
        run {
            val (buf, list) = parseMarked("foo-bar «b»az\n")
            val res = KakSelectors.selectToPreviousWord(buf, list.main, WordType.BIG_WORD)
            assertEquals("foo-bar ", buf.slice(res!!))
            assertTrue(res.isBackward)
        }
        // Upstream regression: 844-prev-word-at-buffer-start (bb on "  «word»\n")
        run {
            val (buf, list) = parseMarked("  «word»\n")
            val s1 = KakSelectors.selectToPreviousWord(buf, list.main, WordType.WORD)!!
            assertRange(5, 2, s1)
            val s2 = KakSelectors.selectToPreviousWord(buf, s1, WordType.WORD)!!
            assertRange(1, 0, s2)
            assertEquals("  ", buf.slice(s2))
            assertNull(KakSelectors.selectToPreviousWord(buf, s2, WordType.WORD))
        }
        // Crossing blank lines
        val buf = KakBuffer("a\n\nb")
        assertRange(0, 0, KakSelectors.selectToPreviousWord(buf, at(3), WordType.WORD))
    }

    // ---- Line motions & trimPartialLines ----

    @Test
    fun testLineMotionsAndTrimPartialLines() {
        val buf = KakBuffer("  my line\n\nlast")
        val toEnd = KakSelectors.selectToLineEnd(buf, at(2), onlyMove = false)
        assertRange(2, 8, toEnd)
        assertEquals(MAX_NON_EOL_COLUMN, toEnd.targetColumn)
        assertRange(8, 8, KakSelectors.selectToLineEnd(buf, at(2), onlyMove = true))
        // Upstream regression: 699-to-eol-from-eol (cursor stays on '\n')
        assertRange(9, 9, KakSelectors.selectToLineEnd(buf, at(9), onlyMove = false))
        // Empty line
        assertRange(10, 10, KakSelectors.selectToLineEnd(buf, at(10), onlyMove = false))
        // Line without trailing newline
        assertRange(11, 14, KakSelectors.selectToLineEnd(buf, at(11), onlyMove = false))

        assertRange(5, 0, KakSelectors.selectToLineBegin(buf, at(5), onlyMove = false))
        assertRange(0, 0, KakSelectors.selectToLineBegin(buf, at(5), onlyMove = true))

        assertRange(2, 2, KakSelectors.selectToFirstNonBlank(buf, at(7)))
        assertRange(3, 3, KakSelectors.selectToFirstNonBlank(KakBuffer("   \n"), at(0)))
        assertRange(2, 2, KakSelectors.selectToFirstNonBlank(KakBuffer("   "), at(0)))

        val lined = KakSelectors.selectLines(buf, sel(6, 3))
        assertRange(9, 0, lined)
        assertEquals(MAX_COLUMN, lined.targetColumn)

        // Upstream: test/normal/trim-lines
        val (tBuf, tList) = parseMarked("one «line\ntwo lines\nthree» lines\n")
        val trimmed = KakSelectors.trimPartialLines(tBuf, tList.main)!!
        assertEquals("two lines\n", tBuf.slice(trimmed))
        assertEquals(MAX_COLUMN, trimmed.targetColumn)

        // Backward direction preserved
        val trimmedBack = KakSelectors.trimPartialLines(tBuf, sel(tList.main.max, tList.main.min))!!
        assertTrue(trimmedBack.isBackward)
        assertEquals("two lines\n", tBuf.slice(trimmedBack))

        // Partial single line -> null
        assertNull(KakSelectors.trimPartialLines(KakBuffer("hello\n"), sel(1, 3)))
        assertNull(KakSelectors.trimPartialLines(KakBuffer("hello\n"), sel(0, 4)))
        assertRange(0, 5, KakSelectors.trimPartialLines(KakBuffer("hello\n"), sel(0, 5)))
        // Without trailing newline
        assertRange(0, 4, KakSelectors.trimPartialLines(KakBuffer("hello"), sel(0, 4)))
    }

    // ---- selectTo & selectToReverse (f / t / F / T / <a-f> / <a-t>) ----

    @Test
    fun testSelectToAndReverseUpstream() {
        run {
            val (buf, list) = parseMarked("foo|«bar»|baz\n")
            assertEquals("r|", buf.slice(KakSelectors.selectTo(buf, list.main, '|', 1, inclusive = true)!!))
            assertEquals("r", buf.slice(KakSelectors.selectTo(buf, list.main, '|', 1, inclusive = false)!!))
            val extF = KakSelectors.applySelect(list, SelectMode.EXTEND) {
                KakSelectors.selectTo(buf, it, '|', 1, inclusive = true)
            }!!
            assertEquals("bar|", buf.slice(extF.main))

            val backF = KakSelectors.selectToReverse(buf, list.main, '|', 1, inclusive = true)!!
            assertRange(6, 3, backF)
            assertEquals("|bar", buf.slice(backF))
            val backT = KakSelectors.selectToReverse(buf, list.main, '|', 1, inclusive = false)!!
            assertRange(6, 4, backT)
            assertEquals("bar", buf.slice(backT))

            val extBackF = KakSelectors.applySelect(list, SelectMode.EXTEND) {
                KakSelectors.selectToReverse(buf, it, '|', 1, inclusive = true)
            }!!
            assertRange(4, 3, extBackF.main)
            assertEquals("|b", buf.slice(extBackF.main))
        }
        // Count = 0 treated as 1; count > 1
        val buf = KakBuffer("a-b-c")
        assertRange(0, 1, KakSelectors.selectTo(buf, at(0), '-', 0, inclusive = true))
        assertRange(0, 3, KakSelectors.selectTo(buf, at(0), '-', 2, inclusive = true))
        assertRange(0, 2, KakSelectors.selectTo(buf, at(0), '-', 2, inclusive = false))
        assertNull(KakSelectors.selectTo(buf, at(0), '-', 3, inclusive = true))
        assertRange(4, 1, KakSelectors.selectToReverse(buf, at(4), '-', 2, inclusive = true))
        assertNull(KakSelectors.selectToReverse(buf, at(4), '-', 3, inclusive = true))

        // Upstream regression: 809-alt-f-t-to-first-char
        val (fBuf, fList) = parseMarked("fooba«r»\n")
        assertEquals("foobar", fBuf.slice(KakSelectors.selectToReverse(fBuf, fList.main, 'f', 1, inclusive = true)!!))

        // Upstream regression: 4471-crash-on-alt-t-with-one-char-file
        assertNull(KakSelectors.selectToReverse(KakBuffer("\n"), at(0), '\n', 1, inclusive = false))
    }

    // ---- selectMatching (m / <a-m>) ----

    @Test
    fun testSelectMatchingUpstream() {
        val (buf, list) = parseMarked("add(a, «b») {\n    return a and b\n}\n")
        val res = KakSelectors.selectMatching(buf, list.main, forward = true)!!
        assertEquals("(a, b)", buf.slice(res))
        assertTrue(res.isBackward)

        // From opening brace
        val braces = KakSelectors.selectMatching(buf, at(10), forward = true)!!
        assertTrue(braces.isForward)
        assertEquals("{\n    return a and b\n}", buf.slice(braces))

        // Backward scan finds '(' and matches forward to ')'
        val back = KakSelectors.selectMatching(KakBuffer("foo(a, b) bar"), at(5), forward = false)!!
        assertRange(3, 8, back)

        // Nested and other pair kinds
        assertRange(0, 5, KakSelectors.selectMatching(KakBuffer("[[ab]]"), at(0), forward = true))
        assertRange(0, 4, KakSelectors.selectMatching(KakBuffer("<foo>"), at(0), forward = true))
        assertRange(0, 5, KakSelectors.selectMatching(KakBuffer("<a<b>>"), at(0), forward = true))
        assertNull(KakSelectors.selectMatching(KakBuffer("no pairs"), at(0), forward = true))
        assertNull(KakSelectors.selectMatching(KakBuffer("(unmatched"), at(0), forward = true))
        assertNull(KakSelectors.selectMatching(KakBuffer("unmatched)"), at(0), forward = true))
    }

    // ---- Text objects ----

    @Test
    fun testSelectWordObject() {
        val (buf, list) = parseMarked("foo «b»ar-baz qux")
        assertEquals("bar", buf.slice(KakSelectors.selectWordObject(buf, list.main, WordType.WORD, ObjectFlags.WHOLE)!!))
        assertEquals("bar-baz ", buf.slice(KakSelectors.selectWordObject(buf, list.main, WordType.BIG_WORD, ObjectFlags.WHOLE)!!))
        assertEquals("bar-baz", buf.slice(KakSelectors.selectWordObject(buf, list.main, WordType.BIG_WORD, ObjectFlags.WHOLE or ObjectFlags.INNER)!!))

        val (buf2, list2) = parseMarked("foo «b»ar baz")
        assertEquals("bar ", buf2.slice(KakSelectors.selectWordObject(buf2, list2.main, WordType.WORD, ObjectFlags.WHOLE)!!))
        assertEquals("bar", buf2.slice(KakSelectors.selectWordObject(buf2, list2.main, WordType.WORD, ObjectFlags.WHOLE or ObjectFlags.INNER)!!))
        assertRange(6, 4, KakSelectors.selectWordObject(buf2, at(6), WordType.WORD, ObjectFlags.TO_BEGIN))
        assertRange(4, 7, KakSelectors.selectWordObject(buf2, at(4), WordType.WORD, ObjectFlags.TO_END))
        assertNull(KakSelectors.selectWordObject(buf2, at(3), WordType.WORD, ObjectFlags.WHOLE))
    }

    @Test
    fun testFindSurroundingUpstream() {
        fun checkEqual(s: String, pos: Int, open: String, close: String, flags: Int, level: Int, expected: String) {
            val buf = KakBuffer(s)
            val res = KakSelectors.selectSurrounding(buf, at(pos), "\\Q$open\\E", "\\Q$close\\E", level, flags)
            if (expected.isEmpty()) {
                assertNull("Expected null for '$s'@$pos $open..$close, got $res", res)
            } else {
                assertNotNull("Expected '$expected' for '$s'@$pos $open..$close", res)
                assertEquals(expected, buf.slice(res!!))
            }
        }

        val s = "{foo [bar { baz[] }]}"
        checkEqual(s, 13, "{", "}", ObjectFlags.WHOLE, 0, "{ baz[] }")
        checkEqual(s, 13, "[", "]", ObjectFlags.WHOLE or ObjectFlags.INNER, 0, "bar { baz[] }")
        checkEqual(s, 5, "[", "]", ObjectFlags.WHOLE, 0, "[bar { baz[] }]")
        checkEqual(s, 10, "{", "}", ObjectFlags.WHOLE, 0, "{ baz[] }")
        checkEqual(s, 16, "[", "]", ObjectFlags.WHOLE or ObjectFlags.INNER, 0, "")
        checkEqual(s, 18, "[", "]", ObjectFlags.WHOLE, 0, "[bar { baz[] }]")
        checkEqual(s, 6, "[", "]", ObjectFlags.TO_BEGIN, 0, "[b")

        assertNull(
            KakSelectors.selectSurrounding(KakBuffer("[*][] foo"), at(6), "\\Q[\\E", "\\Q]\\E", 0, ObjectFlags.TO_BEGIN),
        )

        val s2 = "begin foo begin bar end end"
        checkEqual(s2, 6, "begin", "end", ObjectFlags.WHOLE, 0, s2)
        checkEqual(s2, 22, "begin", "end", ObjectFlags.WHOLE, 0, "begin bar end")
    }

    @Test
    fun testSelectSurroundingFixturesAndRegressions() {
        // Around-parent expansion when selection already spans delimiters
        run {
            val (buf, list) = parseMarked("<foo «<foo>» >\n")
            val res = KakSelectors.selectSurrounding(buf, list.main, "\\Q<\\E", "\\Q>\\E", 0, ObjectFlags.WHOLE)!!
            assertEquals("<foo <foo> >", buf.slice(res))
        }
        run {
            val (buf, list) = parseMarked("{\n  \"foo\": «{ \"bar\" }»\n}\n")
            val res = KakSelectors.selectSurrounding(buf, list.main, "\\Q{\\E", "\\Q}\\E", 0, ObjectFlags.WHOLE)!!
            assertEquals("{\n  \"foo\": { \"bar\" }\n}", buf.slice(res))
        }
        // On-start / on-end partial object expands to parent
        run {
            val (buf, list) = parseMarked("(foo«(»bar))\n")
            val res = KakSelectors.selectSurrounding(buf, list.main, "\\Q(\\E", "\\Q)\\E", 0, ObjectFlags.TO_BEGIN)!!
            assertEquals("(foo(", buf.slice(res))
            assertTrue(res.isBackward)
        }
        run {
            val (buf, list) = parseMarked("(foo(bar«)»)\n")
            val res = KakSelectors.selectSurrounding(buf, list.main, "\\Q(\\E", "\\Q)\\E", 0, ObjectFlags.TO_END)!!
            assertEquals("))", buf.slice(res))
        }
        // Repeated end-extending parent (}B}B)
        run {
            val (buf, list) = parseMarked("{\n  \"foo\": { «bar» }\n}\n")
            val s1 = KakSelectors.applySelect(list, SelectMode.EXTEND) {
                KakSelectors.selectSurrounding(buf, it, "\\Q{\\E", "\\Q}\\E", 0, ObjectFlags.TO_END)
            }!!
            val s2 = KakSelectors.applySelect(s1, SelectMode.EXTEND) {
                KakSelectors.selectSurrounding(buf, it, "\\Q{\\E", "\\Q}\\E", 0, ObjectFlags.TO_END)
            }!!
            assertEquals("bar }\n}", buf.slice(s2.main))
        }
        // Non-nestable quotes & slashes (including upstream regression 1105)
        run {
            val (buf, list) = parseMarked("print 'aaa'; print «'»bbb'; print 'ccc';\n")
            val res = KakSelectors.selectSurrounding(buf, list.main, "'", "'", 0, ObjectFlags.WHOLE or ObjectFlags.INNER)!!
            assertEquals("bbb", buf.slice(res))
        }
        run {
            val (buf, list) = parseMarked("foo(/«b»ar/)\n")
            assertEquals("/bar/", buf.slice(KakSelectors.selectSurrounding(buf, list.main, "/", "/", 0, ObjectFlags.WHOLE)!!))
            assertEquals("bar", buf.slice(KakSelectors.selectSurrounding(buf, list.main, "/", "/", 0, ObjectFlags.WHOLE or ObjectFlags.INNER)!!))
        }
        // Empty braces / quotes -> all null
        run {
            val (buf, list) = parseMarked("«{»} {«{»}} {«}»} {{«}»}\n")
            assertNull(KakSelectors.applySelect(list, SelectMode.REPLACE) {
                KakSelectors.selectSurrounding(buf, it, "\\Q{\\E", "\\Q}\\E", 0, ObjectFlags.WHOLE or ObjectFlags.INNER)
            })
            assertNull(KakSelectors.selectSurrounding(KakBuffer("\"\""), at(0), "\"", "\"", 0, ObjectFlags.WHOLE or ObjectFlags.INNER))
        }
        // Upstream regression: 0-select-object-with-empty-begin-match (<a-i>c^,m)
        run {
            val (buf, list) = parseMarked("\nWhat is L«o»rem Ipsum?\n\nWhat is Lorem «I»psum?\n\nWhat is Lorem Ipsum«?»\n")
            val res = KakSelectors.applySelect(list, SelectMode.REPLACE) {
                KakSelectors.selectSurrounding(buf, it, "^", "m", 0, ObjectFlags.WHOLE or ObjectFlags.INNER)
            }!!
            assertSlices(buf, listOf("What is Lore", "\nWhat is Lorem Ipsu"), res.selections)
            assertEquals(1, res.mainIndex)
        }
        // Upstream regression: 2030-custom-selection-nesting
        run {
            val (buf, list) = parseMarked("aa aa «bb» cc cc\n")
            val s1 = KakSelectors.selectSurrounding(buf, list.main, "aa", "cc", 0, ObjectFlags.WHOLE)!!
            assertEquals("aa bb cc", buf.slice(s1))
            val s2 = KakSelectors.selectSurrounding(buf, s1, "aa", "cc", 0, ObjectFlags.WHOLE)!!
            assertEquals("aa aa bb cc cc", buf.slice(s2))
        }
        // Upstream regression: 2129-inside-parentheses
        run {
            val (buf, list) = parseMarked("((a+b)«/»(a-b))\n")
            val res = KakSelectors.selectSurrounding(buf, list.main, "\\(", "\\)", 0, ObjectFlags.WHOLE or ObjectFlags.INNER)!!
            assertEquals("(a+b)/(a-b)", buf.slice(res))
        }
        // Upstream regression: 2367-surround-with-tight-nesting
        run {
            val (buf, list) = parseMarked("«[»[a]b] [[c]d«]»\n")
            val res = KakSelectors.applySelect(list, SelectMode.REPLACE) {
                KakSelectors.selectSurrounding(buf, it, "\\[", "\\]", 0, ObjectFlags.WHOLE)
            }!!
            assertSlices(buf, listOf("[[a]b]", "[[c]d]"), res.selections)
        }
        // Starting on opening brace with TO_END
        run {
            val (buf, list) = parseMarked("unit/test/«{»cmd,in,out}\n")
            val res = KakSelectors.selectSurrounding(buf, list.main, "\\{", "\\}", 0, ObjectFlags.TO_END)!!
            assertEquals("{cmd,in,out}", buf.slice(res))
        }
    }

    // Regression: findOpening searches backward so overlapping openings resolve to the rightmost match.
    @Test
    fun testSelectSurroundingOverlappingOpeningFindsRightmost() {
        val buf = KakBuffer("ababa x z")
        val res = KakSelectors.selectSurrounding(buf, at(6), "aba", "z", 0, ObjectFlags.WHOLE)
        assertNotNull(res)
        assertEquals("aba x z", buf.slice(res!!))
    }

    // Regression: findSurrounding advances with buffer.charNext() so surrogate-pair delimiters stay intact.
    @Test
    fun testSelectSurroundingSurrogatePairDelimiter() {
        val open = "\uD83D\uDE00"
        val close = "\uD83D\uDE01"
        val buf = KakBuffer("${open}hi${close}")
        val res = KakSelectors.selectSurrounding(buf, at(0), open, close, 0, ObjectFlags.WHOLE)
        assertRange(0, 4, res)
        assertEquals("${open}hi${close}", buf.slice(res!!))
    }

    @Test
    fun testSelectNumber() {
        val buf = KakBuffer("x -3.14 y")
        assertEquals("-3.14", buf.slice(KakSelectors.selectNumber(buf, at(4), ObjectFlags.WHOLE)!!))
        assertNull(KakSelectors.selectNumber(buf, at(4), ObjectFlags.WHOLE or ObjectFlags.INNER))
        assertEquals("-3", buf.slice(KakSelectors.selectNumber(buf, at(2), ObjectFlags.WHOLE or ObjectFlags.INNER)!!))
        assertEquals("14", buf.slice(KakSelectors.selectNumber(buf, at(5), ObjectFlags.WHOLE or ObjectFlags.INNER)!!))
        assertRange(6, 2, KakSelectors.selectNumber(buf, at(6), ObjectFlags.TO_BEGIN))
        assertRange(2, 6, KakSelectors.selectNumber(buf, at(2), ObjectFlags.TO_END))
        assertNull(KakSelectors.selectNumber(buf, at(0), ObjectFlags.WHOLE))
        assertEquals("42", KakBuffer("42").slice(KakSelectors.selectNumber(KakBuffer("42"), at(1), ObjectFlags.WHOLE)!!))
    }

    @Test
    fun testSelectSentenceUpstream() {
        run {
            val (buf, list) = parseMarked("«First» sentence.  Second sentence.\n")
            assertEquals("First sentence.  ", buf.slice(KakSelectors.selectSentence(buf, list.main, 0, ObjectFlags.WHOLE)!!))
            assertEquals("First sentence.", buf.slice(KakSelectors.selectSentence(buf, list.main, 0, ObjectFlags.WHOLE or ObjectFlags.INNER)!!))
        }
        // object/end/sentence/count (<a-;>2]s -> count = 1)
        run {
            val buf = KakBuffer("a b c. d e. f g.\n")
            val res = KakSelectors.selectSentence(buf, at(0), 1, ObjectFlags.TO_END)!!
            assertEquals("a b c. d e. ", buf.slice(res))
        }
        // object/end/sentence/to-buffer-end (9]s stops at '.')
        run {
            val buf = KakBuffer("a b.\n\nc d.\n")
            assertEquals("a b.", buf.slice(KakSelectors.selectSentence(buf, at(0), 8, ObjectFlags.TO_END)!!))
        }
        // object/start/sentence/count (2[s)
        run {
            val (buf, list) = parseMarked("a b. c d. e «f»\n")
            assertEquals("c d. e f", buf.slice(KakSelectors.selectSentence(buf, list.main, 1, ObjectFlags.TO_BEGIN)!!))
        }
        // object/start/sentence/to-buffer-begin (9[s)
        run {
            val (buf, list) = parseMarked("a b.\n\nc d. «e» f.\n")
            assertEquals("a b.\n\nc d.", buf.slice(KakSelectors.selectSentence(buf, list.main, 8, ObjectFlags.TO_BEGIN)!!))
        }
        // Upstream regression: 3472-crash-on-to-sentence-start
        assertRange(2, 0, KakSelectors.selectSentence(KakBuffer("a\n\n"), at(2), 0, ObjectFlags.TO_BEGIN))
        // Cursor inside trailing spaces after period selects preceding sentence + spaces
        assertEquals("a.   ", KakBuffer("a.   b.\n").slice(KakSelectors.selectSentence(KakBuffer("a.   b.\n"), at(3), 0, ObjectFlags.WHOLE)!!))
        // No trailing newline
        assertRange(0, 4, KakSelectors.selectSentence(KakBuffer("hello"), at(2), 0, ObjectFlags.WHOLE))
    }

    @Test
    fun testSelectParagraphUpstream() {
        val (buf, list) = parseMarked("a\nb\n\n«c»\nd\n\ne\nf\n")
        assertEquals("c\nd\n\n", buf.slice(KakSelectors.selectParagraph(buf, list.main, 0, ObjectFlags.WHOLE)!!))
        assertEquals("c\nd\n", buf.slice(KakSelectors.selectParagraph(buf, list.main, 0, ObjectFlags.WHOLE or ObjectFlags.INNER)!!))
        val toStart = KakSelectors.selectParagraph(buf, list.main, 0, ObjectFlags.TO_BEGIN)!!
        assertEquals("a\nb\n\n", buf.slice(toStart))
        assertTrue(toStart.isBackward)

        // object/end/paragraph/count (2]p)
        run {
            val (b, l) = parseMarked("«a»\nb\n\nc\nd\n\ne\n")
            assertEquals("a\nb\n\nc\nd\n\n", b.slice(KakSelectors.selectParagraph(b, l.main, 1, ObjectFlags.TO_END)!!))
        }
        // object/end/paragraph/to-buffer-end (9]p)
        run {
            val (b, l) = parseMarked("«a»\nb\n\nc\n")
            assertEquals("a\nb\n\nc\n", b.slice(KakSelectors.selectParagraph(b, l.main, 8, ObjectFlags.TO_END)!!))
        }
        // object/start/paragraph/count (2[p)
        run {
            val (b, l) = parseMarked("a\n\nb\nc\n\nd\n«e»\nf\n")
            assertEquals("b\nc\n\nd\ne", b.slice(KakSelectors.selectParagraph(b, l.main, 1, ObjectFlags.TO_BEGIN)!!))
        }
        // Upstream regression: 3489-crash-on-paragraph-begin
        assertRange(1, 0, KakSelectors.selectParagraph(KakBuffer("\n\n"), at(1), 0, ObjectFlags.TO_BEGIN or ObjectFlags.INNER))
        // No trailing newline
        val noNl = KakBuffer("a\n\nb")
        assertEquals("a\n\n", noNl.slice(KakSelectors.selectParagraph(noNl, at(0), 0, ObjectFlags.WHOLE)!!))
        assertEquals("b", noNl.slice(KakSelectors.selectParagraph(noNl, at(3), 0, ObjectFlags.WHOLE)!!))
    }

    @Test
    fun testSelectWhitespacesUpstream() {
        val (buf, list) = parseMarked("wo«r»d\nfoo « » bar\nbaz« »qux\n")
        val kept = KakSelectors.applySelect(list, SelectMode.REPLACE) {
            KakSelectors.selectWhitespaces(buf, it, ObjectFlags.WHOLE)
        }!!
        assertSlices(buf, listOf("   ", " "), kept.selections)

        val ml = KakBuffer("a \t\n  b")
        assertEquals(" \t\n  ", ml.slice(KakSelectors.selectWhitespaces(ml, at(2), ObjectFlags.WHOLE)!!))
        assertEquals(" \t", ml.slice(KakSelectors.selectWhitespaces(ml, at(2), ObjectFlags.WHOLE or ObjectFlags.INNER)!!))
        assertNull(KakSelectors.selectWhitespaces(ml, at(3), ObjectFlags.WHOLE or ObjectFlags.INNER))
    }

    @Test
    fun testSelectIndentUpstream() {
        run {
            val (buf, list) = parseMarked("\n  foo(«b»ar)\n\n")
            assertEquals("\n  foo(bar)\n\n", buf.slice(KakSelectors.selectIndent(buf, list.main, ObjectFlags.WHOLE, 4)!!))
            assertEquals("  foo(bar)\n", buf.slice(KakSelectors.selectIndent(buf, list.main, ObjectFlags.WHOLE or ObjectFlags.INNER, 4)!!))
        }
        // Upstream regression: 1233-corrent-cursor-handling-for-indent-objects (]i)
        run {
            val (buf, list) = parseMarked("    foo\n    «b»ar\n    baz\n")
            assertEquals("bar\n    baz\n", buf.slice(KakSelectors.selectIndent(buf, list.main, ObjectFlags.TO_END, 4)!!))
        }
        // Upstream regression: 1904-select-empty-line-indent-gets-whole-buffer
        run {
            val buf = KakBuffer("foo():\n    foo\n\n    bar\n")
            val res = KakSelectors.selectIndent(buf, at(buf.lineStart(2)), ObjectFlags.WHOLE or ObjectFlags.INNER, 4)!!
            assertEquals("    foo\n\n    bar\n", buf.slice(res))
        }
        // Tab expansion matches spaces with tabstop = 4
        run {
            val buf = KakBuffer("root\n\ta\n    b\n  c")
            val res = KakSelectors.selectIndent(buf, at(buf.lineStart(1)), ObjectFlags.WHOLE, 4)!!
            assertEquals("\ta\n    b\n", buf.slice(res))
        }
    }

    @Test
    fun testSelectArgumentUpstream() {
        run {
            val (buf, list) = parseMarked("something(first, \"someth«i»ng\", another);\n")
            assertEquals(" \"something\",", buf.slice(KakSelectors.selectArgument(buf, list.main, 0, ObjectFlags.WHOLE)!!))
            assertEquals("\"something\"", buf.slice(KakSelectors.selectArgument(buf, list.main, 0, ObjectFlags.WHOLE or ObjectFlags.INNER)!!))
            // First arg includes trailing comma + whitespace; last arg includes leading comma
            assertEquals("first, ", buf.slice(KakSelectors.selectArgument(buf, at(10), 0, ObjectFlags.WHOLE)!!))
            assertEquals("first", buf.slice(KakSelectors.selectArgument(buf, at(10), 0, ObjectFlags.WHOLE or ObjectFlags.INNER)!!))
            assertEquals(", another", buf.slice(KakSelectors.selectArgument(buf, at(34), 0, ObjectFlags.WHOLE)!!))
            assertEquals("another", buf.slice(KakSelectors.selectArgument(buf, at(34), 0, ObjectFlags.WHOLE or ObjectFlags.INNER)!!))
        }
        // Multi-level (2<a-a>u / 2<a-i>u -> level = 1)
        run {
            val (buf, list) = parseMarked("somehing (with some parens, (and« »some, blub and), other stuff)\n")
            assertEquals(" (and some, blub and),", buf.slice(KakSelectors.selectArgument(buf, list.main, 1, ObjectFlags.WHOLE)!!))
            assertEquals("(and some, blub and)", buf.slice(KakSelectors.selectArgument(buf, list.main, 1, ObjectFlags.WHOLE or ObjectFlags.INNER)!!))
        }
        // Start / end / end-extending
        run {
            val (buf, list) = parseMarked("something (with a p«a»ren, and some stuff)\n")
            assertEquals("with a pa", buf.slice(KakSelectors.selectArgument(buf, list.main, 0, ObjectFlags.TO_BEGIN)!!))
        }
        run {
            val (buf, list) = parseMarked("somehing (with some parens, and« »some, other stuff)\n")
            assertEquals(" some,", buf.slice(KakSelectors.selectArgument(buf, list.main, 0, ObjectFlags.TO_END)!!))
        }
        run {
            val (buf, list) = parseMarked("something (with a paren, and «some» stuff, and more)\n")
            val ext = KakSelectors.applySelect(list, SelectMode.EXTEND) {
                KakSelectors.selectArgument(buf, it, 0, ObjectFlags.TO_END)
            }!!
            assertEquals("some stuff,", buf.slice(ext.main))
        }
    }

    @Test
    fun testNestedObjectSelectorsUpstream() {
        run {
            val buf = KakBuffer("foo bar-baz foo_bar\nfoo.bar b\u00e0z\n")
            assertSlices(
                buf,
                listOf("foo ", "bar", "baz ", "foo_bar", "foo", "bar ", "b\u00e0z"),
                KakSelectors.selectNestedWords(buf, whole(buf), WordType.WORD, ObjectFlags.WHOLE),
            )
            assertSlices(
                buf,
                listOf("foo ", "bar-baz ", "foo_bar", "foo.bar ", "b\u00e0z"),
                KakSelectors.selectNestedWords(buf, whole(buf), WordType.BIG_WORD, ObjectFlags.WHOLE),
            )
        }
        run {
            val buf = KakBuffer("1 23 456- -789 . -. 1.23 -5.67 1. .89\n")
            assertSlices(
                buf,
                listOf("1", "23", "456", "-789", "1.23", "-5.67", "1.", ".89"),
                KakSelectors.selectNestedNumbers(buf, whole(buf), ObjectFlags.WHOLE),
            )
            assertSlices(
                buf,
                listOf("1", "23", "456", "-789", "1", "23", "-5", "67", "1", "89"),
                KakSelectors.selectNestedNumbers(buf, whole(buf), ObjectFlags.WHOLE or ObjectFlags.INNER),
            )
        }
        run {
            val buf = KakBuffer("foo bar baz; foo qux.\nfoo baz\nbar ? Qux !\n")
            assertSlices(
                buf,
                listOf("foo bar baz; ", "foo qux.", "foo baz\nbar ? ", "Qux !"),
                KakSelectors.selectNestedSentences(buf, whole(buf), ObjectFlags.WHOLE),
            )
            assertSlices(
                buf,
                listOf("foo bar baz;", "foo qux.", "foo baz\nbar ?", "Qux !"),
                KakSelectors.selectNestedSentences(buf, whole(buf), ObjectFlags.WHOLE or ObjectFlags.INNER),
            )
        }
        run {
            val buf = KakBuffer("foo bar baz\nfoo bar\n\nbaz qux foo\n\n\nfoo\n")
            assertSlices(
                buf,
                listOf("foo bar baz\nfoo bar\n\n", "baz qux foo\n\n\n", "foo\n"),
                KakSelectors.selectNestedParagraphs(buf, whole(buf), ObjectFlags.WHOLE),
            )
            assertSlices(
                buf,
                listOf("foo bar baz\nfoo bar\n", "baz qux foo\n", "foo\n"),
                KakSelectors.selectNestedParagraphs(buf, whole(buf), ObjectFlags.WHOLE or ObjectFlags.INNER),
            )
        }
        run {
            val buf = KakBuffer("foo bar  baz\nqux\n")
            assertSlices(buf, listOf(" ", "  ", "\n", "\n"), KakSelectors.selectNestedWhitespaces(buf, whole(buf), ObjectFlags.WHOLE))
            assertSlices(buf, listOf(" ", "  "), KakSelectors.selectNestedWhitespaces(buf, whole(buf), ObjectFlags.WHOLE or ObjectFlags.INNER))
        }
        run {
            val buf = KakBuffer("foo(), bar(baz(), qux(foo{})), 10, {}")
            assertSlices(
                buf,
                listOf("foo(),", " bar(baz(), qux(foo{})),", " 10,", " {}"),
                KakSelectors.selectNestedArguments(buf, whole(buf), ObjectFlags.WHOLE),
            )
            assertSlices(
                buf,
                listOf("foo()", "bar(baz(), qux(foo{}))", "10", "{}"),
                KakSelectors.selectNestedArguments(buf, whole(buf), ObjectFlags.WHOLE or ObjectFlags.INNER),
            )
        }
        run {
            val buf = KakBuffer("{ foo }{ bar } {} { foo { bar } baz } } { { qux } }\n")
            assertSlices(
                buf,
                listOf("{ foo }", "{ bar }", "{}", "{ foo { bar } baz }", "{ qux }"),
                KakSelectors.regexSelectNested(buf, whole(buf), "\\Q{\\E", "\\Q}\\E", 0, ObjectFlags.WHOLE),
            )
            assertSlices(
                buf,
                listOf(" foo ", " bar ", " foo { bar } baz ", " qux "),
                KakSelectors.regexSelectNested(buf, whole(buf), "\\Q{\\E", "\\Q}\\E", 0, ObjectFlags.WHOLE or ObjectFlags.INNER),
            )
        }
        run {
            val buf = KakBuffer("\"foo\"\"bar\" \"\" \"foo\" \"qux\n")
            assertSlices(
                buf,
                listOf("foo", "bar", "foo", "qux\n"),
                KakSelectors.regexSelectNested(buf, whole(buf), "\"", "\"", 0, ObjectFlags.WHOLE or ObjectFlags.INNER),
            )
        }
    }

    // ---- KakRegex ----

    @Test
    fun testRegexModifiersAndEscapes() {
        // DOTALL & MULTILINE & case-sensitive by default
        assertTrue(KakRegex.compile("a.b").matcher("a\nb").matches())
        assertFalse(KakRegex.compile("foo").matcher("FOO").matches())
        assertTrue(KakRegex.compile("^bar$").matcher("foo\nbar\nbaz\n").find())

        // (?i) / (?I)
        val ci = KakRegex.compile("(?i)foo(?I)bar")
        assertTrue(ci.matcher("FOObar").matches())
        assertFalse(ci.matcher("FOOBAR").matches())

        // (?S) / (?s)
        val noDot = KakRegex.compile("(?S)a.b(?s)c.d")
        assertFalse(noDot.matcher("a\nbc\nd").matches())
        assertTrue(noDot.matcher("axbc\nd").matches())

        // \N matches non-newline
        assertTrue(KakRegex.compile("a\\Nb").matcher("axb").matches())
        assertFalse(KakRegex.compile("a\\Nb").matcher("a\nb").matches())

        // \Q...\E and [...] remain intact
        assertEquals("\\Q(?S)\\N\\E", KakRegex.translate("\\Q(?S)\\N\\E"))
        assertEquals("[(?I)(?S)]", KakRegex.translate("[(?I)(?S)]"))

        // escapeLiteral
        assertEquals("a\\.b\\[c\\]\\(d\\)\\+\\*", KakRegex.escapeLiteral("a.b[c](d)+*"))
    }

    @Test(expected = KakRegexException::class)
    fun testRegexInvalidThrows() {
        KakRegex.compile("[unclosed")
    }

    // Regression: KakRegex.translate handles combined inline modifiers like (?iS) and (?IS).
    @Test
    fun testRegexCombinedInlineModifiers() {
        val p = KakRegex.compile("(?iS)a.b")
        assertTrue(p.matcher("AXB").matches())
        assertFalse(p.matcher("A\nB").matches())
        val p2 = KakRegex.compile("(?i)(?IS)a.b")
        assertTrue(p2.matcher("axb").matches())
        assertFalse(p2.matcher("AXB").matches())
        assertFalse(p2.matcher("a\nb").matches())
    }

    // Regression: KakRegex.compile enables UNICODE_CHARACTER_CLASS/UNICODE_CASE and UNIX_LINES.
    @Test
    fun testRegexUnicodeCaseAndUnixLines() {
        assertTrue(KakRegex.compile("(?i)\u00e9").matcher("\u00c9").matches())
        assertTrue(KakRegex.compile("(?S).").matcher("\r").matches())
        assertTrue(KakRegex.compile("(?S).").matcher("\u2028").matches())
    }

    // Regression: \h matches Kakoune's Unicode is_horizontal_blank class (incl. \f, U+2028, U+2029, U+FEFF; excl. U+180E).
    @Test
    fun testSelectHorizontalWhitespaceUpstream() {
        val p = KakRegex.compile("\\h")
        val chars = "\t\u000B\u000C \u00A0\u1680\u180E\u2000\u2028\u2029\u202F\u205F\u3000\uFEFF"
        val buf = KakBuffer(chars)
        val matched = KakRegex.selectMatches(buf, whole(buf), p).map { buf.slice(it) }
        assertEquals(
            listOf("\t", "\u000C", " ", "\u00A0", "\u1680", "\u2000", "\u2028", "\u2029", "\u202F", "\u205F", "\u3000", "\uFEFF"),
            matched,
        )
    }

    @Test
    fun testPatternFromSelections() {
        val buf = KakBuffer("foo foobar a.b\nfoo\n")
        assertEquals("\\bfoo\\b", KakRegex.patternFromSelections(buf, KakSelectionList.single(sel(0, 2)), smart = true))
        assertEquals("foo", KakRegex.patternFromSelections(buf, KakSelectionList.single(sel(0, 2)), smart = false))
        assertEquals("\\bfoo", KakRegex.patternFromSelections(buf, KakSelectionList.single(sel(4, 6)), smart = true))
        // Deduplicates and escapes literals
        val multi = KakSelectionList(listOf(sel(0, 2), sel(15, 17), sel(11, 13)))
        assertEquals("\\bfoo\\b|\\ba\\.b\\b", KakRegex.patternFromSelections(buf, multi, smart = true))

        // Upstream regression: 2420-discrepancy-in-star-behaviour
        val (b2, _) = parseMarked("a\n\na\n")
        val pat = KakRegex.patternFromSelections(b2, KakSelectionList.single(sel(3, 4)), smart = true)
        assertEquals("\\ba\n", pat)
        val hit = KakRegex.findNextMatch(b2, sel(3, 4), KakRegex.compile(pat), forward = true)!!
        assertRange(0, 1, hit.selection)
        assertTrue(hit.wrapped)
    }

    // Regression: \b emitted by patternFromSelections matches non-ASCII Unicode words (upstream #595).
    @Test
    fun testSmartSearchUnicodeUpstream595() {
        val (buf, list) = parseMarked("«\u0434» \u00e9 \u0434 \u2026 \u00e9 \u2026\n")
        val pat = KakRegex.patternFromSelections(buf, list, smart = true)
        val res = KakRegex.findNextMatch(buf, list.main, KakRegex.compile(pat), forward = true)
        assertNotNull("Expected match for $pat", res)
        assertRange(4, 4, res!!.selection)
        assertFalse(res.wrapped)
    }

    @Test
    fun testFindNextMatchUpstream() {
        val (buf, list) = parseMarked("foo «bar» baz\n")
        val word = KakRegex.compile("[a-z]+")

        val fwd = KakRegex.findNextMatch(buf, list.main, word, forward = true)!!
        assertEquals("baz", buf.slice(fwd.selection))
        assertFalse(fwd.wrapped)
        assertEquals("bar baz", buf.slice(mergeSelections(list.main, fwd.selection)))

        val wrap = KakRegex.findNextMatch(buf, fwd.selection, word, forward = true)!!
        assertEquals("foo", buf.slice(wrap.selection))
        assertTrue(wrap.wrapped)

        val rev = KakRegex.findNextMatch(buf, list.main, word, forward = false)!!
        assertRange(2, 0, rev.selection)
        assertEquals("foo", buf.slice(rev.selection))
        assertFalse(rev.wrapped)
        assertEquals("foo b", buf.slice(mergeSelections(list.main, rev.selection)))

        val revWrap = KakRegex.findNextMatch(buf, rev.selection, word, forward = false)!!
        assertEquals("baz", buf.slice(revWrap.selection))
        assertTrue(revWrap.wrapped)

        // Upstream regression: 1902-regex-lookbehind-ignore-before-current-pos
        val lbBuf = KakBuffer("XXX\n")
        val lbPat = KakRegex.compile("(?<=X)X")
        val m1 = KakRegex.findNextMatch(lbBuf, at(0), lbPat, forward = true)!!
        assertRange(1, 1, m1.selection)
        val m2 = KakRegex.findNextMatch(lbBuf, m1.selection, lbPat, forward = true)!!
        assertRange(2, 2, m2.selection)

        // Captures populated
        val cap = KakRegex.findNextMatch(KakBuffer("a=42"), at(0), KakRegex.compile("=(\\d+)"), forward = true)!!
        assertEquals(listOf("=42", "42"), cap.selection.captures)

        // Zero-width reverse search skips initial null at limit
        val lines = KakBuffer("foo\nbar\n")
        val bol = KakRegex.findNextMatch(lines, at(4), KakRegex.compile("^"), forward = false)!!
        assertRange(0, 0, bol.selection)
        assertFalse(bol.wrapped)

        // No match
        assertNull(KakRegex.findNextMatch(buf, list.main, KakRegex.compile("zzz"), forward = true))
        assertNull(KakRegex.findNextMatch(buf, list.main, KakRegex.compile("zzz"), forward = false))
    }

    // Regression: findLastInRegion picks the rightmost overlapping match (upstream search-reverse-rightmost).
    @Test
    fun testSearchReverseRightmostUpstream() {
        run {
            val (buf, list) = parseMarked("abcdefg«h»\n")
            val res = KakRegex.findNextMatch(buf, list.main, KakRegex.compile("..."), forward = false)!!
            assertRange(6, 4, res.selection)
            assertEquals("efg", buf.slice(res.selection))
        }
        run {
            val (buf, list) = parseMarked("ababa«b»\n")
            val res = KakRegex.findNextMatch(buf, list.main, KakRegex.compile("(ab|baba)"), forward = false)!!
            assertRange(4, 1, res.selection)
            assertEquals("baba", buf.slice(res.selection))
        }
    }

    @Test
    fun testSelectMatchesAndSplitOnMatchesUpstream() {
        run {
            val (buf, list) = parseMarked("«foo bar»\n")
            assertSlices(buf, listOf("foo"), KakRegex.selectMatches(buf, list, KakRegex.compile("foo")))
        }
        // Capture group + direction preserved
        run {
            val buf = KakBuffer("k1=v1 k2=v2")
            val rev = KakSelectionList.single(sel(10, 0))
            val res = KakRegex.selectMatches(buf, rev, KakRegex.compile("\\w+=(\\w+)"), captureIdx = 1)
            assertSlices(buf, listOf("v1", "v2"), res)
            assertTrue(res.all { it.isBackward })
            assertEquals(listOf("k1=v1", "v1"), res[0].captures)
        }
        // Upstream regression: 4519-regex-alternation-priority
        run {
            val buf = KakBuffer("foobar\n")
            assertSlices(buf, listOf("foo"), KakRegex.selectMatches(buf, whole(buf), KakRegex.compile("foobaz|foo|foobar")))
        }
        // Upstream regression: 3757-crash-on-capture-group-select
        run {
            val buf = KakBuffer("foo\nbar\n")
            val sels = KakSelectionList(listOf(sel(0, 3), sel(4, 7)))
            assertSlices(buf, listOf("\n"), KakRegex.selectMatches(buf, sels, KakRegex.compile("foo(.*)|"), captureIdx = 1))
        }
        // Upstream: test/normal/split & split-at-begin
        run {
            val (buf, list) = parseMarked("«foo bar baz»\n")
            assertSlices(buf, listOf("foo", "bar", "baz"), KakRegex.splitOnMatches(buf, list, KakRegex.compile(" ")))
        }
        run {
            val buf = KakBuffer("foo bar baz\n")
            assertSlices(buf, listOf(" ", " ", "\n"), KakRegex.splitOnMatches(buf, whole(buf), KakRegex.compile("\\w+")))
        }
        // Consecutive delimiters emit single delimiter char (matching selectors.cc:1214)
        run {
            val buf = KakBuffer("a  b")
            assertSlices(buf, listOf("a", " ", "b"), KakRegex.splitOnMatches(buf, whole(buf), KakRegex.compile(" ")))
        }
        // Upstream regression: 787-crash-after-S
        run {
            val buf = KakBuffer("x\n")
            assertTrue(KakRegex.splitOnMatches(buf, KakSelectionList.single(at(0)), KakRegex.compile(".")).isEmpty())
        }
        // Backward direction preserved
        run {
            val buf = KakBuffer("a,b")
            val res = KakRegex.splitOnMatches(buf, KakSelectionList.single(sel(2, 0)), KakRegex.compile(","))
            assertSlices(buf, listOf("a", "b"), res)
            assertRange(0, 0, res[0])
            assertRange(2, 2, res[1])
        }
    }

    @Test(expected = KakRegexException::class)
    fun testSelectMatchesInvalidCaptureThrows() {
        KakRegex.selectMatches(KakBuffer("abc"), KakSelectionList.single(sel(0, 2)), KakRegex.compile("a(b)c"), captureIdx = 2)
    }

    @Test(expected = KakRegexException::class)
    fun testSplitOnMatchesInvalidCaptureThrows() {
        KakRegex.splitOnMatches(KakBuffer("abc"), KakSelectionList.single(sel(0, 2)), KakRegex.compile("abc"), captureIdx = 1)
    }

    @Test
    fun testMatchesSelectionBasic() {
        val buf = KakBuffer("non-empty\n\nfoo\n")
        val emptyLine = KakRegex.compile("^$")
        assertTrue(KakRegex.matchesSelection(buf, at(10), emptyLine))
        // Mid-line selection does not satisfy ^
        assertFalse(KakRegex.matchesSelection(buf, sel(1, 3), KakRegex.compile("^on")))
        assertTrue(KakRegex.matchesSelection(buf, sel(0, 3), KakRegex.compile("^non")))
    }

    // Regression: matchesSelection sets NotEndOfLine at selEnd even when buffer[selEnd] == '\n' (upstream #921).
    @Test
    fun testMatchesSelectionKeepEmptyLineUpstream921() {
        val buf = KakBuffer("non-empty\nnon-empty\n\n")
        val emptyLine = KakRegex.compile("^$")
        assertFalse(KakRegex.matchesSelection(buf, sel(0, 9), emptyLine))
        assertFalse(KakRegex.matchesSelection(buf, sel(10, 19), emptyLine))
        assertTrue(KakRegex.matchesSelection(buf, at(20), emptyLine))

        // Selection excluding trailing '\n' does not match '$' or 'foo$' in keep (<a-k>)
        val fBuf = KakBuffer("foo\n")
        assertFalse(KakRegex.matchesSelection(fBuf, sel(0, 2), KakRegex.compile("$")))
        assertFalse(KakRegex.matchesSelection(fBuf, sel(0, 2), KakRegex.compile("foo$")))
    }

    // ---- Empty buffer safety ----

    @Test
    fun testEmptyBufferAllSelectorsSafe() {
        val buf = KakBuffer("")
        val s = at(0)
        val list = KakSelectionList.single(0)
        val pat = KakRegex.compile("a")

        assertNull(KakSelectors.selectToNextWord(buf, s, WordType.WORD))
        assertNull(KakSelectors.selectToNextWordEnd(buf, s, WordType.WORD))
        assertNull(KakSelectors.selectToPreviousWord(buf, s, WordType.WORD))
        assertRange(0, 0, KakSelectors.selectToLineEnd(buf, s, onlyMove = false))
        assertRange(0, 0, KakSelectors.selectToLineBegin(buf, s, onlyMove = false))
        assertRange(0, 0, KakSelectors.selectToFirstNonBlank(buf, s))
        assertRange(0, 0, KakSelectors.selectLines(buf, s))
        assertNull(KakSelectors.trimPartialLines(buf, s))
        assertNull(KakSelectors.selectTo(buf, s, 'a', 1, inclusive = true))
        assertNull(KakSelectors.selectToReverse(buf, s, 'a', 1, inclusive = true))
        assertNull(KakSelectors.selectMatching(buf, s, forward = true))
        assertNull(KakSelectors.selectWordObject(buf, s, WordType.WORD, ObjectFlags.WHOLE))
        assertNull(KakSelectors.selectSurrounding(buf, s, "\\(", "\\)", 0, ObjectFlags.WHOLE))
        assertNull(KakSelectors.selectNumber(buf, s, ObjectFlags.WHOLE))
        assertNull(KakSelectors.selectSentence(buf, s, 0, ObjectFlags.WHOLE))
        assertNull(KakSelectors.selectParagraph(buf, s, 0, ObjectFlags.WHOLE))
        assertNull(KakSelectors.selectWhitespaces(buf, s, ObjectFlags.WHOLE))
        assertNull(KakSelectors.selectIndent(buf, s, ObjectFlags.WHOLE, 4))
        assertNull(KakSelectors.selectArgument(buf, s, 0, ObjectFlags.WHOLE))
        assertTrue(KakSelectors.selectNestedWords(buf, list, WordType.WORD, ObjectFlags.WHOLE).isEmpty())
        assertTrue(KakSelectors.selectNestedNumbers(buf, list, ObjectFlags.WHOLE).isEmpty())
        assertTrue(KakSelectors.selectNestedSentences(buf, list, ObjectFlags.WHOLE).isEmpty())
        assertTrue(KakSelectors.selectNestedParagraphs(buf, list, ObjectFlags.WHOLE).isEmpty())
        assertTrue(KakSelectors.selectNestedWhitespaces(buf, list, ObjectFlags.WHOLE).isEmpty())
        assertTrue(KakSelectors.selectNestedArguments(buf, list, ObjectFlags.WHOLE).isEmpty())
        assertTrue(KakSelectors.regexSelectNested(buf, list, "\\(", "\\)", 0, ObjectFlags.WHOLE).isEmpty())
        assertNull(KakRegex.findNextMatch(buf, s, pat, forward = true))
        assertNull(KakRegex.findNextMatch(buf, s, pat, forward = false))
        assertTrue(KakRegex.selectMatches(buf, list, pat).isEmpty())
        assertTrue(KakRegex.splitOnMatches(buf, list, pat).isEmpty())
        assertFalse(KakRegex.matchesSelection(buf, s, KakRegex.compile(".*")))
        assertEquals("", KakRegex.patternFromSelections(buf, list, smart = true))
    }

    // ---- KakLineEditor & KakKey ----

    @Test
    fun testKakLineEditorMovementWordEditsAndKillYank() {
        val ed = KakLineEditor("foo bar-baz qux")
        assertEquals(15, ed.cursorPos)

        assertTrue(ed.handleKey(KakKey.ctrl('a')))
        assertEquals(0, ed.cursorPos)
        assertTrue(ed.handleKey(KakKey.alt('f')))
        assertEquals(4, ed.cursorPos) // start of "bar"
        assertTrue(ed.handleKey(KakKey.alt('e')))
        assertEquals(6, ed.cursorPos) // end of "bar" ('r')
        assertTrue(ed.handleKey(KakKey.alt('f')))
        assertEquals(7, ed.cursorPos) // '-'
        assertTrue(ed.handleKey(KakKey.alt('b')))
        assertEquals(4, ed.cursorPos)
        assertTrue(ed.handleKey(KakKey.alt('F', shift = true)))
        assertEquals(12, ed.cursorPos) // start of "qux"
        assertTrue(ed.handleKey(KakKey.alt('B', shift = true)))
        assertEquals(4, ed.cursorPos)

        // Kill word forward (Alt-d), then yank (Ctrl-y)
        assertTrue(ed.handleKey(KakKey.alt('d')))
        assertEquals("foo -baz qux", ed.line)
        assertEquals(4, ed.cursorPos)
        assertTrue(ed.handleKey(KakKey.ctrl('e')))
        assertTrue(ed.handleKey(KakKey.ctrl('y')))
        assertEquals("foo -baz quxbar", ed.line)

        // Kill to end (Ctrl-k) and kill to start (Ctrl-u)
        assertTrue(ed.handleKey(KakKey.ctrl('w')))
        assertEquals("foo -baz ", ed.line)
        assertTrue(ed.handleKey(KakKey.ctrl('W', shift = true)))
        assertEquals("foo ", ed.line)
        assertTrue(ed.handleKey(KakKey.ctrl('y')))
        assertEquals("foo -baz ", ed.line)

        assertTrue(ed.handleKey(KakKey.ctrl('b')))
        assertTrue(ed.handleKey(KakKey.ctrl('k')))
        assertEquals("foo -baz", ed.line)
        assertTrue(ed.handleKey(KakKey.special(SpecialKey.LEFT)))
        assertTrue(ed.handleKey(KakKey.ctrl('u')))
        assertEquals("z", ed.line)
        assertEquals(0, ed.cursorPos)
        assertTrue(ed.handleKey(KakKey.ctrl('y')))
        assertEquals("foo -baz", ed.line)

        // Delete / Backspace / reset preserves clipboard
        assertTrue(ed.handleKey(KakKey.ctrl('d')))
        assertEquals("foo -ba", ed.line)
        assertTrue(ed.handleKey(KakKey.ctrl('h')))
        assertEquals("foo -b", ed.line)
        assertTrue(ed.handleKey(KakKey.special(SpecialKey.TAB)))
        assertEquals("foo -b\t", ed.line)

        assertFalse(ed.handleKey(KakKey.special(SpecialKey.ENTER)))
        assertFalse(ed.handleKey(KakKey.special(SpecialKey.ESCAPE)))

        ed.reset("hi")
        assertEquals(2, ed.cursorPos)
        assertTrue(ed.handleKey(KakKey.ctrl('y')))
        assertEquals("hifoo -ba", ed.line)
    }

    @Test
    fun testKakKeyConversions() {
        assertEquals('x', KakKey.char('x').codepointChar())
        assertEquals('\n', KakKey.special(SpecialKey.ENTER).codepointChar())
        assertEquals('\t', KakKey.special(SpecialKey.TAB).codepointChar())
        assertNull(KakKey.ctrl('a').codepointChar())
        assertEquals('\u0001', KakKey.ctrl('a').rawChar())
        assertEquals('\u0000', KakKey.ctrl('@').rawChar())
        assertNull(KakKey.alt('a').rawChar())
    }

    // ---- KakRegisterManager ----

    @Test
    fun testKakRegisterManagerStaticHistoryNullDynamicAndCaseInsensitivity() {
        val regs = KakRegisterManager()
        val captured = HashMap<Int, List<String>>()
        val sels = KakSelectionList(
            listOf(
                KakSelection(0, 0, captures = listOf("m0", "g0")),
                KakSelection(2, 2, captures = listOf("m1", "g1")),
                KakSelection(4, 4, captures = listOf("m2")),
            ),
            mainIndex = 2,
        )
        val ctx = registerContext(
            bufferName = "dir/file.kt",
            selectionsContent = listOf("one", "two", "three"),
            selections = sels,
            onSetCaptures = { idx, vals -> captured[idx] = vals },
        )

        // Unset static register returns [""]
        assertEquals(listOf(""), regs.get('a', ctx))

        // Case-insensitive static register + main clamping
        regs.set('A', listOf("first", "second"), ctx)
        assertEquals(listOf("first", "second"), regs.get('a', ctx))
        assertEquals("second", regs.getMain('a', ctx))

        // Null register discards writes
        regs.set('_', listOf("ignored"), ctx)
        assertEquals(listOf(""), regs.get('_', ctx))
        assertEquals("", regs.getMain('_', ctx))

        // Dynamic registers
        assertEquals(listOf("dir/file.kt"), regs.get('%', ctx))
        assertEquals(listOf("one", "two", "three"), regs.get('.', ctx))
        assertEquals(listOf("1", "2", "3"), regs.get('#', ctx))
        assertEquals(listOf("g0", "g1", ""), regs.get('1', ctx))
        regs.set('2', listOf("x", "y"), ctx)
        assertEquals(listOf("x", "y"), captured[2])

        // History register: reverse chronological, deduplicated, getMain always returns front
        regs.setSingle('/', "first")
        regs.setSingle('/', "second")
        regs.setSingle('/', "first")
        assertEquals(listOf("first", "second"), regs.get('/', ctx))
        assertEquals("first", regs.getMain('/', ctx))

        // Batch set iterates in reverse so first element ends up at front
        regs.set('/', listOf("head", "next"))
        assertEquals(listOf("head", "next", "first", "second"), regs.get('/', ctx))

        // Save / restore preserves order and strips empty entries on restore
        val savedHist = regs.save('/')
        regs.set('/', listOf("new"), restoring = false)
        regs.restore('/', listOf("keep1", "", "keep2"))
        assertEquals(listOf("keep1", "keep2"), regs.get('/', ctx))
        regs.restore('/', savedHist)
        assertEquals(listOf("head", "next", "first", "second"), regs.get('/', ctx))

        // History limit (1000)
        val many = (1..1050).map { "e$it" }
        regs.set(':', many)
        val colon = regs.get(':', ctx)
        assertEquals(KakRegisterManager.HISTORY_LIMIT, colon.size)
        assertEquals("e1", colon.first())
        assertEquals("e1000", colon.last())

        // Named resolution & classification
        assertEquals('/', regs.resolveName("slash"))
        assertEquals('"', regs.resolveName("dquote"))
        assertEquals('_', regs.resolveName("underscore"))
        assertEquals('a', regs.resolveName("A"))
        assertNull(regs.resolveName("unknown"))
        assertTrue(regs.isValid('Z'))
        assertFalse(regs.isValid('!'))
        assertTrue(regs.isMarkRegister('^'))
        assertTrue(regs.isMarkRegister('M'))
        assertFalse(regs.isMarkRegister('"'))
        assertTrue(regs.isMacroRegister('@'))
        assertTrue(regs.isMacroRegister('q'))
        assertFalse(regs.isMacroRegister('/'))

        // Static save / restore (including null for unset) and clear
        val savedB = regs.save('b')
        assertNull(savedB)
        regs.setSingle('b', "temp")
        regs.restore('b', savedB)
        assertEquals(listOf(""), regs.get('b', ctx))
        regs.clear()
        assertEquals(listOf(""), regs.get('a', ctx))
        assertEquals(listOf(""), regs.get('/', ctx))
    }
}
