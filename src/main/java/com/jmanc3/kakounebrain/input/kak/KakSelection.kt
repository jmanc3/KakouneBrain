package com.jmanc3.kakounebrain.input.kak

import com.intellij.openapi.editor.Document

const val MAX_COLUMN: Int = Int.MAX_VALUE
const val MAX_NON_EOL_COLUMN: Int = MAX_COLUMN - 1

enum class WordType { WORD, BIG_WORD }

enum class CharCategory { BLANK, END_OF_LINE, WORD, PUNCTUATION }

enum class SelectMode { REPLACE, EXTEND, APPEND }

enum class Direction(val sign: Int) { BACKWARD(-1), FORWARD(1) }

/**
 * Character classification matching Kakoune's src/unicode.hh (with default extra_word_chars = {'_'}).
 */
object KakUnicode {
    fun isEol(c: Char): Boolean = c == '\n'

    fun isHorizontalBlank(c: Char): Boolean = when (c) {
        '\t', '\u000C', ' ',
        '\u00A0', '\uFEFF', '\u1680',
        '\u2000', '\u2001', '\u2002', '\u2003', '\u2004',
        '\u2005', '\u2006', '\u2007', '\u2008', '\u2009', '\u200A',
        '\u2028', '\u2029', '\u202F', '\u205F', '\u3000' -> true
        else -> false
    }

    fun isBlank(c: Char): Boolean =
        c == '\n' || c == '\r' || c == '\u000B' || c == '\u2028' || c == '\u2029' || isHorizontalBlank(c)

    fun isBasicAlpha(c: Char): Boolean = (c in 'a'..'z') || (c in 'A'..'Z')

    fun isBasicDigit(c: Char): Boolean = c in '0'..'9'

    fun isWord(c: Char, extraWordChars: String = "_"): Boolean {
        if (c.code < 128) {
            if (isBasicAlpha(c) || isBasicDigit(c)) return true
        } else if (Character.isLetterOrDigit(c)) {
            return true
        }
        return c in extraWordChars
    }

    fun isWord(c: Char, type: WordType, extraWordChars: String = "_"): Boolean = when (type) {
        WordType.WORD -> isWord(c, extraWordChars)
        WordType.BIG_WORD -> !isBlank(c)
    }

    fun isPunctuation(c: Char, extraWordChars: String = "_"): Boolean =
        !(isWord(c, extraWordChars) || isBlank(c))

    fun categorize(c: Char, type: WordType, extraWordChars: String = "_"): CharCategory = when {
        isEol(c) -> CharCategory.END_OF_LINE
        isHorizontalBlank(c) -> CharCategory.BLANK
        type == WordType.BIG_WORD || isWord(c, extraWordChars) -> CharCategory.WORD
        else -> CharCategory.PUNCTUATION
    }

    fun toLower(c: Char): Char = if (c in 'A'..'Z') (c.code - 'A'.code + 'a'.code).toChar() else c.lowercaseChar()

    fun toUpper(c: Char): Char = if (c in 'a'..'z') (c.code - 'a'.code + 'A'.code).toChar() else c.uppercaseChar()

    fun swapCase(c: Char): Char {
        val lower = toLower(c)
        return if (lower == c) toUpper(c) else lower
    }
}

/**
 * An inclusive selection [min, max] with explicit anchor and cursor (matching Kakoune's Selection).
 * When anchor == cursor, the selection covers the single character at that offset.
 */
data class KakSelection(
    val anchor: Int,
    val cursor: Int,
    val targetColumn: Int = -1,
    val captures: List<String> = emptyList(),
) {
    val min: Int get() = if (anchor <= cursor) anchor else cursor
    val max: Int get() = if (anchor <= cursor) cursor else anchor
    val isForward: Boolean get() = anchor <= cursor
    val isBackward: Boolean get() = cursor < anchor

    fun sameRangeAndDirection(other: KakSelection): Boolean =
        anchor == other.anchor && cursor == other.cursor

    fun overlaps(other: KakSelection): Boolean =
        if (min <= other.min) max >= other.min else min <= other.max
}

fun compareSelections(lhs: KakSelection, rhs: KakSelection): Int {
    val cmp = lhs.min.compareTo(rhs.min)
    return if (cmp != 0) cmp else lhs.max.compareTo(rhs.max)
}

fun keepDirection(res: KakSelection, ref: KakSelection): KakSelection {
    return if ((res.cursor < res.anchor) != (ref.cursor < ref.anchor)) {
        res.copy(anchor = res.cursor, cursor = res.anchor)
    } else {
        res
    }
}

/**
 * Exact port of merge_selections in Kakoune's src/normal.cc.
 */
fun mergeSelections(sel: KakSelection, newSel: KakSelection): KakSelection {
    var anchor = sel.anchor
    val forward = sel.cursor >= sel.anchor
    val newForward = newSel.cursor > newSel.anchor
    if (forward && newForward) anchor = minOf(anchor, newSel.anchor)

    val backward = sel.cursor <= sel.anchor
    val newBackward = newSel.cursor < newSel.anchor
    if (backward && newBackward) anchor = maxOf(anchor, newSel.anchor)

    val captures = if (newSel.captures.isNotEmpty()) newSel.captures else sel.captures
    return KakSelection(anchor, newSel.cursor, newSel.targetColumn, captures)
}

/**
 * Ordered, non-empty list of Kakoune selections with a tracked main index.
 */
data class KakSelectionList(
    val selections: List<KakSelection>,
    val mainIndex: Int = (selections.size - 1).coerceAtLeast(0),
) {
    init {
        require(selections.isNotEmpty()) { "KakSelectionList cannot be empty" }
        require(mainIndex in selections.indices) { "mainIndex $mainIndex out of bounds for size ${selections.size}" }
    }

    val size: Int get() = selections.size
    val main: KakSelection get() = selections[mainIndex]

    fun sameRanges(other: KakSelectionList): Boolean {
        if (size != other.size) return false
        for (i in selections.indices) {
            if (!selections[i].sameRangeAndDirection(other.selections[i])) return false
        }
        return true
    }

    fun sort(): KakSelectionList {
        if (size == 1) return this
        val indexed = selections.mapIndexed { idx, sel -> idx to sel }
            .sortedWith { a, b ->
                val cmp = compareSelections(a.second, b.second)
                if (cmp != 0) cmp else a.first.compareTo(b.first)
            }
        val newMain = indexed.indexOfFirst { it.first == mainIndex }.coerceAtLeast(0)
        return KakSelectionList(indexed.map { it.second }, newMain)
    }

    fun mergeOverlapping(): KakSelectionList = mergeWith { a, b -> a.overlaps(b) }

    fun mergeConsecutive(): KakSelectionList = mergeWith { a, b -> a.max + 1 >= b.min }

    fun mergeConsecutive(buffer: KakBuffer): KakSelectionList = mergeWith { a, b -> buffer.charNext(a.max) >= b.min }

    fun sortAndMergeOverlapping(): KakSelectionList = sort().mergeOverlapping()

    fun mergeWith(predicate: (KakSelection, KakSelection) -> Boolean): KakSelectionList {
        if (size == 1) return this
        val sorted = sort()
        val result = ArrayList<KakSelection>(sorted.size)
        var main = sorted.mainIndex
        result.add(sorted.selections[0])
        for (j in 1 until sorted.size) {
            val lastIdx = result.size - 1
            val prev = result[lastIdx]
            val cur = sorted.selections[j]
            if (predicate(prev, cur)) {
                val newMin = minOf(prev.min, cur.min)
                val newMax = maxOf(prev.max, cur.max)
                val merged = if (prev.isForward) {
                    prev.copy(anchor = newMin, cursor = newMax)
                } else {
                    prev.copy(anchor = newMax, cursor = newMin)
                }
                result[lastIdx] = merged
                if (lastIdx < main) main--
            } else {
                result.add(cur)
            }
        }
        return KakSelectionList(result, main.coerceIn(result.indices))
    }

    fun removeAt(index: Int): KakSelectionList {
        require(size > 1) { "Cannot remove the only selection" }
        val next = selections.toMutableList()
        next.removeAt(index)
        var newMain = mainIndex
        if (index < newMain || newMain == next.size) newMain--
        return KakSelectionList(next, newMain.coerceIn(next.indices))
    }

    fun clamp(buffer: KakBuffer): KakSelectionList {
        return KakSelectionList(
            selections.map { it.copy(anchor = buffer.clamp(it.anchor), cursor = buffer.clamp(it.cursor)) },
            mainIndex,
        )
    }

    companion object {
        fun single(offset: Int, targetColumn: Int = -1): KakSelectionList =
            KakSelectionList(listOf(KakSelection(offset, offset, targetColumn)), 0)

        fun single(sel: KakSelection): KakSelectionList =
            KakSelectionList(listOf(sel), 0)
    }
}

/**
 * Kakoune-compatible view over an IntelliJ Document (or raw CharSequence in pure unit tests).
 *
 * Unlike Kakoune's Buffer, IntelliJ Documents may be empty or lack a trailing '\n'.
 * When text ends with '\n', the final '\n' terminates the last Kakoune line (no extra phantom line),
 * matching Kakoune's line_count and back_coord.
 */
class KakBuffer(
    val text: CharSequence,
    private val document: Document? = null,
) {
    val length: Int get() = text.length
    val isEmpty: Boolean get() = text.isEmpty()
    val backOffset: Int get() = (length - 1).coerceAtLeast(0)
    val endsWithNewline: Boolean get() = length > 0 && text[length - 1] == '\n'

    private val lineStarts: IntArray? = if (document == null) computeLineStarts(text) else null

    /**
     * Number of Kakoune lines (always >= 1). A trailing '\n' ends the last line rather than starting a new one.
     */
    val lineCount: Int
        get() {
            if (isEmpty) return 1
            val raw = document?.lineCount ?: lineStarts!!.size
            return if (endsWithNewline) (raw - 1).coerceAtLeast(1) else raw
        }

    operator fun get(offset: Int): Char = text[offset]

    fun clamp(offset: Int): Int = if (isEmpty) 0 else offset.coerceIn(0, backOffset)

    fun clampLine(line: Int): Int = line.coerceIn(0, lineCount - 1)

    fun lineOf(offset: Int): Int {
        if (isEmpty) return 0
        val clamped = clamp(offset)
        if (document != null) {
            return document.getLineNumber(clamped).coerceAtMost(lineCount - 1)
        }
        val starts = lineStarts!!
        var lo = 0
        var hi = lineCount - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (starts[mid] <= clamped) lo = mid + 1 else hi = mid - 1
        }
        return hi.coerceIn(0, lineCount - 1)
    }

    /** First offset of [line]. */
    fun lineStart(line: Int): Int {
        val l = clampLine(line)
        if (isEmpty) return 0
        return document?.getLineStartOffset(l) ?: lineStarts!![l]
    }

    /** Exclusive end offset of [line] excluding its trailing '\n'. */
    fun lineContentEnd(line: Int): Int {
        val l = clampLine(line)
        if (isEmpty) return 0
        if (document != null) return document.getLineEndOffset(l)
        val end = lineEndExcl(l)
        return if (end > lineStart(l) && text[end - 1] == '\n') end - 1 else end
    }

    /** Whether [line] has a trailing '\n' in the underlying text. */
    fun lineHasNewline(line: Int): Boolean {
        val l = clampLine(line)
        if (isEmpty) return false
        return lineContentEnd(l) < length && text[lineContentEnd(l)] == '\n'
    }

    /** Exclusive end offset of [line] including its trailing '\n' if present. */
    fun lineEndExcl(line: Int): Int {
        val l = clampLine(line)
        if (isEmpty) return 0
        if (document != null) return document.getLineEndOffset(l) + document.getLineSeparatorLength(l)
        val starts = lineStarts!!
        return if (l + 1 < lineCount) starts[l + 1] else length
    }

    /** Last valid inclusive offset on [line] (the '\n' offset if the line has a newline, else last char, else lineStart). */
    fun lineLastOffset(line: Int): Int {
        val start = lineStart(line)
        val end = lineEndExcl(line)
        return if (end > start) end - 1 else start
    }

    /** Last non-newline inclusive offset on [line] (or lineStart if the line is empty/only '\n'). */
    fun lineLastContentOffset(line: Int): Int {
        val start = lineStart(line)
        val contentEnd = lineContentEnd(line)
        return if (contentEnd > start) charPrev(contentEnd) else start
    }

    fun charNext(offset: Int): Int {
        if (offset >= length) return length
        return if (Character.isHighSurrogate(text[offset]) && offset + 1 < length && Character.isLowSurrogate(text[offset + 1])) {
            offset + 2
        } else {
            offset + 1
        }
    }

    fun charPrev(offset: Int): Int {
        if (offset <= 0) return 0
        val prev = offset - 1
        return if (prev > 0 && Character.isLowSurrogate(text[prev]) && Character.isHighSurrogate(text[prev - 1])) {
            prev - 1
        } else {
            prev
        }
    }

    fun slice(sel: KakSelection): String {
        if (isEmpty) return ""
        val min = clamp(sel.min)
        val max = clamp(sel.max)
        return text.subSequence(min, charNext(max)).toString()
    }

    fun isBol(offset: Int): Boolean = offset == 0 || (offset <= length && text[offset - 1] == '\n')

    fun isEol(offset: Int): Boolean = offset >= length || text[offset] == '\n'

    fun isBow(offset: Int, extraWordChars: String = "_"): Boolean {
        if (isEmpty || offset >= length) return false
        if (offset == 0) return KakUnicode.isWord(text[0], extraWordChars)
        return !KakUnicode.isWord(text[offset - 1], extraWordChars) && KakUnicode.isWord(text[offset], extraWordChars)
    }

    fun isEow(offset: Int, extraWordChars: String = "_"): Boolean {
        if (isEmpty || offset <= 0) return false
        if (offset >= length) return KakUnicode.isWord(text[length - 1], extraWordChars)
        return KakUnicode.isWord(text[offset - 1], extraWordChars) && !KakUnicode.isWord(text[offset], extraWordChars)
    }

    /** Visual/tab-expanded column of [offset] on its line (0-based). */
    fun displayColumn(offset: Int, tabstop: Int): Int {
        val ts = tabstop.coerceAtLeast(1)
        val clamped = clamp(offset)
        val line = lineOf(clamped)
        var col = 0
        var i = lineStart(line)
        while (i < clamped) {
            col = if (text[i] == '\t') (col / ts + 1) * ts else col + 1
            i = charNext(i)
        }
        return col
    }

    /**
     * Offset on [line] reaching [targetCol], or lineEndExcl(line) if the line is strictly shorter
     * (matching get_byte_to_column in Kakoune).
     */
    fun offsetAtColumnOrEnd(line: Int, targetCol: Int, tabstop: Int): Int {
        val ts = tabstop.coerceAtLeast(1)
        val l = clampLine(line)
        val end = lineEndExcl(l)
        var col = 0
        var i = lineStart(l)
        while (i < end && col < targetCol) {
            col = if (text[i] == '\t') (col / ts + 1) * ts else col + 1
            if (col > targetCol) return i
            i = charNext(i)
        }
        return i
    }

    /** Offset on [line] clamped to [lineLastOffset(line)]. */
    fun offsetAtColumn(line: Int, targetCol: Int, tabstop: Int): Int {
        val off = offsetAtColumnOrEnd(line, targetCol, tabstop)
        return off.coerceAtMost(lineLastOffset(line))
    }

    /** Move [offset] horizontally by [delta] characters, crossing line boundaries (matching Buffer::offset_coord CharCount). */
    fun offsetChar(offset: Int, delta: Int): Int {
        if (isEmpty) return 0
        var pos = clamp(offset)
        if (delta > 0) {
            repeat(delta) {
                val next = charNext(pos)
                if (next > backOffset) return pos
                pos = next
            }
        } else if (delta < 0) {
            repeat(-delta) {
                if (pos <= 0) return 0
                pos = charPrev(pos)
            }
        }
        return pos
    }

    /**
     * Move vertically by [deltaLines], preserving [targetColumn] (matching Buffer::offset_coord LineCount).
     * Returns Pair(newOffset, newTargetColumn).
     */
    fun offsetLine(offset: Int, targetColumn: Int, deltaLines: Int, tabstop: Int): Pair<Int, Int> {
        if (isEmpty) return 0 to 0
        val clamped = clamp(offset)
        val curLine = lineOf(clamped)
        val column = if (targetColumn == -1) displayColumn(clamped, tabstop) else targetColumn
        val avoidEol = targetColumn < MAX_COLUMN
        val newLine = clampLine(curLine + deltaLines)
        val lastOff = lineLastOffset(newLine)
        val hasNl = lineHasNewline(newLine)
        val maxCol = displayColumn(lastOff, tabstop)
        val limitCol = if (avoidEol && hasNl) (maxCol - 1).coerceAtLeast(0) else maxCol
        val finalCol = column.coerceIn(0, limitCol)
        val newOff = offsetAtColumn(newLine, finalCol, tabstop)
        return newOff to column
    }

    companion object {
        private fun computeLineStarts(text: CharSequence): IntArray {
            if (text.isEmpty()) return intArrayOf(0)
            val list = ArrayList<Int>()
            list.add(0)
            for (i in text.indices) {
                if (text[i] == '\n') list.add(i + 1)
            }
            return list.toIntArray()
        }
    }
}
