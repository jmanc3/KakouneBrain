package com.jmanc3.kakounebrain.input.kak

import java.util.regex.Pattern

object ObjectFlags {
    const val TO_BEGIN = 1
    const val TO_END = 2
    const val INNER = 4
    const val NESTED = 8
    const val WHOLE = TO_BEGIN or TO_END
}

/**
 * Pure selection algorithms ported directly from Kakoune's src/selectors.cc and src/normal.cc.
 */
object KakSelectors {
    const val DEFAULT_MATCHING_PAIRS = "(){}[]<>"

    fun applySelect(
        list: KakSelectionList,
        mode: SelectMode,
        func: (KakSelection) -> KakSelection?,
    ): KakSelectionList? {
        if (mode == SelectMode.APPEND) {
            val main = list.main
            val res = func(main) ?: return list
            val withCaptures = if (res.captures.isEmpty()) res.copy(captures = main.captures) else res
            val next = list.selections.toMutableList()
            next.add(withCaptures)
            return KakSelectionList(next, next.size - 1).sortAndMergeOverlapping()
        }
        var mainIdx = list.mainIndex
        val result = ArrayList<KakSelection>(list.size)
        for (i in list.selections.indices) {
            val sel = list.selections[i]
            val res = func(sel)
            if (res == null) {
                if (i <= mainIdx && mainIdx != 0) mainIdx--
                continue
            }
            val updated = if (mode == SelectMode.EXTEND) {
                mergeSelections(sel, res)
            } else {
                res.copy(captures = if (res.captures.isNotEmpty()) res.captures else sel.captures)
            }
            result.add(updated)
        }
        if (result.isEmpty()) return null
        return KakSelectionList(result, mainIdx.coerceIn(result.indices)).sortAndMergeOverlapping()
    }

    fun selectToNextWord(buffer: KakBuffer, sel: KakSelection, wordType: WordType): KakSelection? {
        if (buffer.isEmpty) return null
        var begin = buffer.clamp(sel.cursor)
        val next = buffer.charNext(begin)
        if (next >= buffer.length) return null
        if (KakUnicode.categorize(buffer[begin], wordType) != KakUnicode.categorize(buffer[next], wordType)) {
            begin = next
        }
        while (begin < buffer.length && KakUnicode.isEol(buffer[begin])) {
            begin = buffer.charNext(begin)
        }
        if (begin >= buffer.length) return null
        var end = buffer.charNext(begin)
        when {
            KakUnicode.isWord(buffer[begin], wordType) -> {
                while (end < buffer.length && KakUnicode.isWord(buffer[end], wordType)) end = buffer.charNext(end)
            }
            wordType == WordType.WORD && KakUnicode.isPunctuation(buffer[begin]) -> {
                while (end < buffer.length && KakUnicode.isPunctuation(buffer[end])) end = buffer.charNext(end)
            }
        }
        while (end < buffer.length && KakUnicode.isHorizontalBlank(buffer[end])) {
            end = buffer.charNext(end)
        }
        return KakSelection(begin, buffer.charPrev(end))
    }

    fun selectToNextWordEnd(buffer: KakBuffer, sel: KakSelection, wordType: WordType): KakSelection? {
        if (buffer.isEmpty) return null
        var begin = buffer.clamp(sel.cursor)
        val next = buffer.charNext(begin)
        if (next >= buffer.length) return null
        if (KakUnicode.categorize(buffer[begin], wordType) != KakUnicode.categorize(buffer[next], wordType)) {
            begin = next
        }
        while (begin < buffer.length && KakUnicode.isEol(buffer[begin])) {
            begin = buffer.charNext(begin)
        }
        if (begin >= buffer.length) return null
        var end = begin
        while (end < buffer.length && KakUnicode.isHorizontalBlank(buffer[end])) {
            end = buffer.charNext(end)
        }
        if (end < buffer.length) {
            when {
                KakUnicode.isWord(buffer[end], wordType) -> {
                    while (end < buffer.length && KakUnicode.isWord(buffer[end], wordType)) end = buffer.charNext(end)
                }
                wordType == WordType.WORD && KakUnicode.isPunctuation(buffer[end]) -> {
                    while (end < buffer.length && KakUnicode.isPunctuation(buffer[end])) end = buffer.charNext(end)
                }
            }
        }
        return KakSelection(begin, if (end > begin) buffer.charPrev(end) else begin)
    }

    fun selectToPreviousWord(buffer: KakBuffer, sel: KakSelection, wordType: WordType): KakSelection? {
        if (buffer.isEmpty) return null
        var begin = buffer.clamp(sel.cursor)
        if (begin == 0) return null
        val prev = buffer.charPrev(begin)
        if (KakUnicode.categorize(buffer[begin], wordType) != KakUnicode.categorize(buffer[prev], wordType)) {
            begin = prev
        }
        while (begin > 0 && KakUnicode.isEol(buffer[begin])) {
            begin = buffer.charPrev(begin)
        }
        var end = begin
        var hitStart = false
        fun skipReverse(pred: (Char) -> Boolean): Boolean {
            while (pred(buffer[end])) {
                if (end == 0) return true
                end = buffer.charPrev(end)
            }
            return false
        }
        hitStart = skipReverse { KakUnicode.isHorizontalBlank(it) }
        if (!hitStart) {
            when {
                KakUnicode.isWord(buffer[end], wordType) -> hitStart = skipReverse { KakUnicode.isWord(it, wordType) }
                wordType == WordType.WORD && KakUnicode.isPunctuation(buffer[end]) ->
                    hitStart = skipReverse { KakUnicode.isPunctuation(it) }
            }
        }
        val finalEnd = if (hitStart) end else (if (end < begin) buffer.charNext(end) else end)
        return KakSelection(begin, finalEnd)
    }

    fun selectToLineEnd(buffer: KakBuffer, sel: KakSelection, onlyMove: Boolean): KakSelection {
        if (buffer.isEmpty) return KakSelection(0, 0, MAX_NON_EOL_COLUMN)
        val begin = buffer.clamp(sel.cursor)
        val line = buffer.lineOf(begin)
        var end = buffer.lineLastContentOffset(line)
        if (end < begin) end = begin // Do not go backward when cursor is on EOL
        return KakSelection(if (onlyMove) end else begin, end, MAX_NON_EOL_COLUMN)
    }

    fun selectToLineBegin(buffer: KakBuffer, sel: KakSelection, onlyMove: Boolean): KakSelection {
        if (buffer.isEmpty) return KakSelection(0, 0)
        val begin = buffer.clamp(sel.cursor)
        val end = buffer.lineStart(buffer.lineOf(begin))
        return KakSelection(if (onlyMove) end else begin, end)
    }

    fun selectToFirstNonBlank(buffer: KakBuffer, sel: KakSelection): KakSelection {
        if (buffer.isEmpty) return KakSelection(0, 0)
        val line = buffer.lineOf(sel.cursor)
        var pos = buffer.lineStart(line)
        val limit = buffer.lineLastOffset(line)
        while (pos < limit && KakUnicode.isHorizontalBlank(buffer[pos])) {
            pos = buffer.charNext(pos)
        }
        return KakSelection(pos, pos)
    }

    fun selectLines(buffer: KakBuffer, sel: KakSelection): KakSelection {
        if (buffer.isEmpty) return KakSelection(0, 0, MAX_COLUMN)
        val min = buffer.clamp(sel.min)
        val max = buffer.clamp(sel.max)
        val start = buffer.lineStart(buffer.lineOf(min))
        val end = buffer.lineLastOffset(buffer.lineOf(max))
        return if (sel.isForward) KakSelection(start, end, MAX_COLUMN) else KakSelection(end, start, MAX_COLUMN)
    }

    fun trimPartialLines(buffer: KakBuffer, sel: KakSelection): KakSelection? {
        if (buffer.isEmpty) return null
        var startLine = buffer.lineOf(sel.min)
        var endLine = buffer.lineOf(sel.max)
        if (buffer.clamp(sel.min) != buffer.lineStart(startLine)) startLine++
        if (buffer.clamp(sel.max) != buffer.lineLastOffset(endLine)) {
            if (endLine == 0) return null
            endLine--
        }
        if (startLine > endLine || startLine >= buffer.lineCount) return null
        val start = buffer.lineStart(startLine)
        val end = buffer.lineLastOffset(endLine)
        return if (sel.isForward) KakSelection(start, end, MAX_COLUMN) else KakSelection(end, start, MAX_COLUMN)
    }

    fun selectTo(buffer: KakBuffer, sel: KakSelection, ch: Char, count: Int, inclusive: Boolean): KakSelection? {
        if (buffer.isEmpty) return null
        val begin = buffer.clamp(sel.cursor)
        var end = begin
        var remaining = count.coerceAtLeast(1)
        do {
            end = buffer.charNext(end)
            while (end < buffer.length && buffer[end] != ch) {
                end = buffer.charNext(end)
            }
            if (end >= buffer.length) return null
        } while (--remaining > 0)
        return KakSelection(begin, if (inclusive) end else buffer.charPrev(end))
    }

    fun selectToReverse(buffer: KakBuffer, sel: KakSelection, ch: Char, count: Int, inclusive: Boolean): KakSelection? {
        if (buffer.isEmpty) return null
        val begin = buffer.clamp(sel.cursor)
        if (begin == 0) return null
        var end = begin
        var remaining = count.coerceAtLeast(1)
        do {
            if (end == 0) return null
            end = buffer.charPrev(end)
            while (buffer[end] != ch) {
                if (end == 0) return null
                end = buffer.charPrev(end)
            }
        } while (--remaining > 0)
        return KakSelection(begin, if (inclusive) end else buffer.charNext(end))
    }

    fun selectMatching(buffer: KakBuffer, sel: KakSelection, forward: Boolean): KakSelection? {
        if (buffer.isEmpty) return null
        var it = buffer.clamp(sel.cursor)
        var matchIdx = -1
        if (forward) {
            while (it < buffer.length) {
                matchIdx = DEFAULT_MATCHING_PAIRS.indexOf(buffer[it])
                if (matchIdx >= 0) break
                it = buffer.charNext(it)
            }
        } else {
            while (true) {
                matchIdx = DEFAULT_MATCHING_PAIRS.indexOf(buffer[it])
                if (matchIdx >= 0 || it == 0) break
                it = buffer.charPrev(it)
            }
        }
        if (matchIdx < 0) return null
        val begin = it
        if (matchIdx % 2 == 0) {
            val opening = DEFAULT_MATCHING_PAIRS[matchIdx]
            val closing = DEFAULT_MATCHING_PAIRS[matchIdx + 1]
            var level = 0
            while (it < buffer.length) {
                when (buffer[it]) {
                    opening -> level++
                    closing -> if (--level == 0) return KakSelection(begin, it)
                }
                it = buffer.charNext(it)
            }
        } else {
            val opening = DEFAULT_MATCHING_PAIRS[matchIdx - 1]
            val closing = DEFAULT_MATCHING_PAIRS[matchIdx]
            var level = 0
            while (true) {
                when (buffer[it]) {
                    closing -> level++
                    opening -> if (--level == 0) return KakSelection(begin, it)
                }
                if (it == 0) break
                it = buffer.charPrev(it)
            }
        }
        return null
    }

    // ---- Text objects ----

    fun selectWordObject(buffer: KakBuffer, sel: KakSelection, wordType: WordType, flags: Int): KakSelection? {
        if (buffer.isEmpty) return null
        val isW: (Char) -> Boolean = { KakUnicode.isWord(it, wordType) }
        var first = buffer.clamp(sel.cursor)
        if (!isW(buffer[first])) return null
        var last = first
        if (flags and ObjectFlags.TO_BEGIN != 0) {
            while (first > 0 && isW(buffer[first])) first = buffer.charPrev(first)
            if (!isW(buffer[first])) first = buffer.charNext(first)
        }
        if (flags and ObjectFlags.TO_END != 0) {
            while (last < buffer.length && isW(buffer[last])) last = buffer.charNext(last)
            if (flags and ObjectFlags.INNER == 0) {
                while (last < buffer.length && KakUnicode.isHorizontalBlank(buffer[last])) last = buffer.charNext(last)
            }
            last = buffer.charPrev(last)
        }
        return if (flags and ObjectFlags.TO_END != 0) KakSelection(first, last) else KakSelection(last, first)
    }

    private fun findOpening(
        text: CharSequence,
        startPos: Int,
        opening: Pattern,
        closing: Pattern,
        initialLevel: Int,
        nestable: Boolean,
    ): Pair<Int, Int>? {
        var pos = startPos
        var level = initialLevel
        if (nestable) {
            val closeAtPos = KakRegex.findLastInRegion(text, closing, 0, pos)
            if (closeAtPos != null && closeAtPos.end() == pos) {
                pos = closeAtPos.start()
            }
        }
        while (pos >= 0) {
            val m = KakRegex.findLastInRegion(text, opening, 0, pos) ?: return null
            if (nestable) {
                level += KakRegex.countBackwardMatches(text, closing, m.end(), pos)
            }
            if (!nestable || level == 0) return m.start() to m.end()
            val nextPos = if (m.start() == m.end()) m.start() - 1 else m.start()
            if (nextPos >= pos) return null
            pos = nextPos
            level--
        }
        return null
    }

    private fun findClosing(
        text: CharSequence,
        startPos: Int,
        opening: Pattern,
        closing: Pattern,
        initialLevel: Int,
        nestable: Boolean,
    ): Pair<Int, Int>? {
        var pos = startPos
        var level = initialLevel
        val closings = KakRegex.findAllInRegion(text, closing, pos, text.length)
        for (m in closings) {
            if (m.start() < pos) continue
            if (nestable) {
                level += KakRegex.findAllInRegion(text, opening, pos, m.start()).size
            }
            if (!nestable || level == 0) return m.start() to m.end()
            pos = m.end()
            level--
        }
        return null
    }

    private fun findSurrounding(
        buffer: KakBuffer,
        pos: Int,
        opening: Pattern,
        closing: Pattern,
        nestable: Boolean,
        flags: Int,
        initialLevel: Int,
    ): Pair<Int, Int>? {
        val text = buffer.text
        var first = pos
        var last = pos
        var level = initialLevel
        val toBegin = flags and ObjectFlags.TO_BEGIN != 0
        val toEnd = flags and ObjectFlags.TO_END != 0
        val inner = flags and ObjectFlags.INNER != 0

        if (toBegin) {
            val res = findOpening(text, buffer.charNext(first), opening, closing, level, nestable)
                ?: return null
            first = if (inner) res.second else res.first
            if (toEnd) {
                last = if (res.first == res.second) buffer.charNext(res.second) else res.second
                level = 0
            }
        } else {
            val m = KakRegex.findFirstInRegion(text, opening, pos, text.length)
            if (m != null && m.start() == pos) {
                last = if (m.start() == m.end()) buffer.charNext(m.end()) else m.end()
            }
        }

        if (toEnd) {
            val res = findClosing(text, last, opening, closing, level, nestable) ?: return null
            val boundary = if (inner) res.first else res.second
            if (boundary <= 0) return null
            last = buffer.charPrev(boundary)
        }
        if (first > last || first >= buffer.length || last < 0) return null
        return first to last
    }

    fun selectSurrounding(
        buffer: KakBuffer,
        sel: KakSelection,
        openRaw: String,
        closeRaw: String,
        level: Int,
        flags: Int,
    ): KakSelection? {
        if (buffer.isEmpty) return null
        val opening = KakRegex.compile(openRaw)
        val closing = KakRegex.compile(closeRaw)
        val nestable = openRaw != closeRaw
        val pos = buffer.clamp(sel.cursor)
        var res = findSurrounding(buffer, pos, opening, closing, nestable, flags, level)
        if (res != null && flags and ObjectFlags.INNER == 0 &&
            (res.first == buffer.clamp(sel.min) || flags and ObjectFlags.TO_BEGIN == 0) &&
            (res.second == buffer.clamp(sel.max) || flags and ObjectFlags.TO_END == 0)
        ) {
            res = findSurrounding(buffer, pos, opening, closing, nestable, flags, level + 1)
        }
        if (res == null) return null
        return if (flags and ObjectFlags.TO_END != 0) KakSelection(res.first, res.second) else KakSelection(res.second, res.first)
    }

    fun selectNumber(buffer: KakBuffer, sel: KakSelection, flags: Int): KakSelection? {
        if (buffer.isEmpty) return null
        val inner = flags and ObjectFlags.INNER != 0
        val isNum: (Char) -> Boolean = { (it in '0'..'9') || (!inner && it == '.') }
        var first = buffer.clamp(sel.cursor)
        var last = first
        if (!isNum(buffer[first]) && buffer[first] != '-') return null
        if (flags and ObjectFlags.TO_BEGIN != 0) {
            while (first > 0 && isNum(buffer[first])) first--
            if (!isNum(buffer[first]) && buffer[first] != '-' && first + 1 < buffer.length) first++
        }
        if (flags and ObjectFlags.TO_END != 0) {
            if (buffer[last] == '-') last++
            while (last < buffer.length && isNum(buffer[last])) last++
            if (last > 0) last--
        }
        if (first > last) return null
        return if (flags and ObjectFlags.TO_END != 0) KakSelection(first, last) else KakSelection(last, first)
    }

    fun selectSentence(buffer: KakBuffer, sel: KakSelection, count: Int, flags: Int): KakSelection? {
        if (buffer.isEmpty) return null
        val isEos: (Char) -> Boolean = { it == '.' || it == ';' || it == '!' || it == '?' }
        val toBegin = flags and ObjectFlags.TO_BEGIN != 0
        val toEnd = flags and ObjectFlags.TO_END != 0
        val inner = flags and ObjectFlags.INNER != 0
        var first = buffer.clamp(sel.cursor)
        var last = first
        for (i in 0..count.coerceAtLeast(0)) {
            if (!toEnd && first > 0) {
                var prev = first - 1
                while (prev > 0 && (KakUnicode.isHorizontalBlank(buffer[prev]) || KakUnicode.isEol(buffer[prev]))) prev--
                if (isEos(buffer[prev])) first = prev
            }
            if (i == 0) last = first
            if (toBegin) {
                var sawNonBlank = false
                while (first > 0) {
                    val cur = buffer[first]
                    val prev = buffer[first - 1]
                    if (!KakUnicode.isHorizontalBlank(cur)) sawNonBlank = true
                    if (KakUnicode.isEol(prev) && KakUnicode.isEol(cur) && first + 1 < buffer.length) {
                        first++
                        break
                    } else if (isEos(prev)) {
                        if (sawNonBlank) break
                        else if (toEnd) last = first - 1
                    }
                    first--
                }
                while (first < buffer.backOffset && KakUnicode.isHorizontalBlank(buffer[first])) first++
            }
            if (toEnd) {
                while (last < buffer.length) {
                    val cur = buffer[last]
                    if (isEos(cur) || (KakUnicode.isEol(cur) && (last + 1 == buffer.length || KakUnicode.isEol(buffer[last + 1])))) {
                        break
                    }
                    last++
                }
                if (!inner && last < buffer.length) {
                    last++
                    while (last < buffer.length && KakUnicode.isHorizontalBlank(buffer[last])) last++
                    last--
                }
                if (last >= buffer.length) last = buffer.backOffset
            }
        }
        if (first > last) return null
        return if (toEnd) KakSelection(first, last) else KakSelection(last, first)
    }

    fun selectParagraph(buffer: KakBuffer, sel: KakSelection, count: Int, flags: Int): KakSelection? {
        if (buffer.isEmpty) return null
        val toBegin = flags and ObjectFlags.TO_BEGIN != 0
        val toEnd = flags and ObjectFlags.TO_END != 0
        val inner = flags and ObjectFlags.INNER != 0
        var first = buffer.clamp(sel.cursor)
        var last = first
        for (i in 0..count.coerceAtLeast(0)) {
            if (!toEnd && first >= 2 && KakUnicode.isEol(buffer[first - 1]) && KakUnicode.isEol(buffer[first - 2])) {
                first--
            } else if (toEnd && first > 0 && first + 1 < buffer.length &&
                KakUnicode.isEol(buffer[first - 1]) && KakUnicode.isEol(buffer[first])
            ) {
                first++
            }
            if (i == 0) last = first
            if (toBegin && first > 0) {
                while (first > 0 && KakUnicode.isEol(buffer[first])) first--
                if (toEnd) last = first
                while (first > 0) {
                    if (KakUnicode.isEol(buffer[first - 1]) && KakUnicode.isEol(buffer[first])) {
                        first++
                        break
                    }
                    first--
                }
            }
            if (toEnd) {
                if (last < buffer.length && KakUnicode.isEol(buffer[last])) last++
                while (last < buffer.length) {
                    if (last > 0 && KakUnicode.isEol(buffer[last]) && KakUnicode.isEol(buffer[last - 1])) {
                        if (!inner) {
                            while (last < buffer.length && KakUnicode.isEol(buffer[last])) last++
                        }
                        break
                    }
                    last++
                }
                if (last > 0) last--
            }
        }
        first = buffer.clamp(first)
        last = buffer.clamp(last)
        if (first > last) return null
        return if (toEnd) KakSelection(first, last) else KakSelection(last, first)
    }

    fun selectWhitespaces(buffer: KakBuffer, sel: KakSelection, flags: Int): KakSelection? {
        if (buffer.isEmpty) return null
        val inner = flags and ObjectFlags.INNER != 0
        val isWs: (Char) -> Boolean = { it == ' ' || it == '\t' || (!inner && it == '\n') }
        var first = buffer.clamp(sel.cursor)
        var last = first
        if (!isWs(buffer[first])) return null
        if (flags and ObjectFlags.TO_BEGIN != 0) {
            while (first > 0 && isWs(buffer[first])) first--
            if (!isWs(buffer[first])) first++
        }
        if (flags and ObjectFlags.TO_END != 0) {
            while (last < buffer.length && isWs(buffer[last])) last++
            last--
        }
        return if (flags and ObjectFlags.TO_END != 0) KakSelection(first, last) else KakSelection(last, first)
    }

    fun selectIndent(buffer: KakBuffer, sel: KakSelection, flags: Int, tabstop: Int): KakSelection? {
        if (buffer.isEmpty) return null
        val ts = tabstop.coerceAtLeast(1)
        fun isEmptyLine(l: Int): Boolean = buffer.lineContentEnd(l) == buffer.lineStart(l)
        fun lineIndent(l: Int): Int {
            var indent = 0
            val end = buffer.lineContentEnd(l)
            for (i in buffer.lineStart(l) until end) {
                when (buffer[i]) {
                    ' ' -> indent++
                    '\t' -> indent = (indent / ts + 1) * ts
                    else -> break
                }
            }
            return indent
        }
        fun isOnlyWs(l: Int): Boolean {
            for (i in buffer.lineStart(l) until buffer.lineContentEnd(l)) {
                val c = buffer[i]
                if (c != ' ' && c != '\t') return false
            }
            return true
        }
        val pos = buffer.clamp(sel.cursor)
        val line = buffer.lineOf(pos)
        var targetIndent = 0
        var found = false
        for (l in line downTo 0) {
            if (!isEmptyLine(l)) {
                targetIndent = lineIndent(l)
                found = true
                break
            }
        }
        if (!found) {
            for (l in (line + 1) until buffer.lineCount) {
                if (!isEmptyLine(l)) {
                    targetIndent = lineIndent(l)
                    break
                }
            }
        }
        val toBegin = flags and ObjectFlags.TO_BEGIN != 0
        val toEnd = flags and ObjectFlags.TO_END != 0
        var beginLine = line - 1
        if (toBegin) {
            while (beginLine >= 0 && (isEmptyLine(beginLine) || lineIndent(beginLine) >= targetIndent)) beginLine--
        }
        beginLine++
        var endLine = line + 1
        if (toEnd) {
            while (endLine < buffer.lineCount && (isEmptyLine(endLine) || lineIndent(endLine) >= targetIndent)) endLine++
        }
        endLine--
        if (flags and ObjectFlags.INNER != 0) {
            while (beginLine < endLine && isOnlyWs(beginLine)) beginLine++
            while (beginLine < endLine && isOnlyWs(endLine)) endLine--
        }
        val first = if (toBegin) buffer.lineStart(beginLine) else pos
        val last = if (toEnd) buffer.lineLastOffset(endLine) else pos
        return if (toEnd) KakSelection(first, last) else KakSelection(last, first)
    }

    fun selectArgument(buffer: KakBuffer, sel: KakSelection, level: Int, flags: Int): KakSelection? {
        if (buffer.isEmpty) return null
        fun classify(c: Char): Int = when (c) {
            '(', '[', '{' -> 1
            ')', ']', '}' -> 2
            ',', ';' -> 3
            else -> 0
        }
        var pos = buffer.clamp(sel.cursor)
        val cls = classify(buffer[pos])
        if ((cls == 1 || cls == 3) && pos > 0) pos--

        var firstArg = false
        var begin = pos
        var lev = level
        while (begin > 0) {
            when (classify(buffer[begin])) {
                2 -> lev++
                1 -> if (lev-- == 0) {
                    firstArg = true
                    begin++
                    break
                }
                3 -> if (lev == 0) {
                    begin++
                    break
                }
            }
            begin--
        }
        if (begin == 0 && classify(buffer[0]) == 1 && lev == 0) {
            firstArg = true
            begin++
        } else if (begin == 0 && classify(buffer[0]) == 3 && lev == 0) {
            begin++
        }

        val inner = flags and ObjectFlags.INNER != 0
        var lastArg = false
        var end = pos
        lev = level
        while (end < buffer.length) {
            when (classify(buffer[end])) {
                1 -> lev++
                2 -> if (end != pos && lev-- == 0) {
                    lastArg = true
                    end--
                    break
                }
                3 -> if (lev == 0) {
                    if (firstArg && !inner) {
                        while (end + 1 < buffer.length && KakUnicode.isBlank(buffer[end + 1])) end++
                    }
                    break
                }
            }
            end++
        }

        if (inner) {
            if (!lastArg && end > 0) end--
            while (begin < end && begin < buffer.length && KakUnicode.isBlank(buffer[begin])) begin++
            while (end > begin && end < buffer.length && KakUnicode.isBlank(buffer[end])) end--
        } else if (!firstArg && lastArg && begin > 0) {
            begin--
        }
        if (end >= buffer.length) end = buffer.backOffset
        if (begin > end) return null
        val toBegin = flags and ObjectFlags.TO_BEGIN != 0
        val toEnd = flags and ObjectFlags.TO_END != 0
        return if (toBegin && !toEnd) KakSelection(pos, begin) else KakSelection(if (toBegin) begin else pos, end)
    }

    // ---- Nested object selectors (<a-i>/<a-a> shifted: <a-I>/<a-A>) ----

    private inline fun forEachSelRange(
        buffer: KakBuffer,
        list: KakSelectionList,
        cb: (MutableList<KakSelection>, Int, Int) -> Unit,
    ): List<KakSelection> {
        if (buffer.isEmpty) return emptyList()
        val res = ArrayList<KakSelection>()
        for (sel in list.selections) {
            cb(res, buffer.clamp(sel.min), buffer.charNext(buffer.clamp(sel.max)))
        }
        return res
    }

    fun selectNestedWords(buffer: KakBuffer, list: KakSelectionList, wordType: WordType, flags: Int): List<KakSelection> {
        val isW: (Char) -> Boolean = { KakUnicode.isWord(it, wordType) }
        val inner = flags and ObjectFlags.INNER != 0
        return forEachSelRange(buffer, list) { res, beg, end ->
            var it = beg
            while (it < end) {
                while (it < end && !isW(buffer[it])) it = buffer.charNext(it)
                if (it >= end) break
                val start = it
                while (it < end && isW(buffer[it])) it = buffer.charNext(it)
                if (!inner) {
                    while (it < end && KakUnicode.isHorizontalBlank(buffer[it])) it = buffer.charNext(it)
                }
                res.add(KakSelection(start, buffer.charPrev(it)))
            }
        }
    }

    fun selectNestedNumbers(buffer: KakBuffer, list: KakSelectionList, flags: Int): List<KakSelection> {
        val inner = flags and ObjectFlags.INNER != 0
        val isNum: (Char) -> Boolean = { (it in '0'..'9') || (!inner && it == '.') }
        return forEachSelRange(buffer, list) { res, beg, end ->
            var it = beg
            while (it < end) {
                while (it < end && buffer[it] != '-' && !isNum(buffer[it])) it++
                if (it >= end) break
                val start = it
                if (buffer[it] == '-') it++
                while (it < end && isNum(buffer[it])) it++
                if (it == start) {
                    it++
                } else if ((start until it).any { buffer[it] in '0'..'9' }) {
                    res.add(KakSelection(start, it - 1))
                }
            }
        }
    }

    fun selectNestedSentences(buffer: KakBuffer, list: KakSelectionList, flags: Int): List<KakSelection> {
        val isEos: (Char) -> Boolean = { it == '.' || it == ';' || it == '!' || it == '?' }
        val inner = flags and ObjectFlags.INNER != 0
        return forEachSelRange(buffer, list) { res, beg, end ->
            var it = beg
            while (it < end) {
                while (it < end && (buffer[it] == ' ' || buffer[it] == '\n' || buffer[it] == '\t')) it++
                if (it >= end) break
                val start = it
                while (it < end && !isEos(buffer[it])) it++
                if (it < end) {
                    it++
                    if (!inner) while (it < end && buffer[it] == ' ') it++
                }
                res.add(KakSelection(start, it - 1))
            }
        }
    }

    fun selectNestedParagraphs(buffer: KakBuffer, list: KakSelectionList, flags: Int): List<KakSelection> {
        val inner = flags and ObjectFlags.INNER != 0
        return forEachSelRange(buffer, list) { res, beg, end ->
            var it = beg
            while (it < end) {
                while (it < end && buffer[it] == '\n') it++
                if (it >= end) break
                val start = it
                var consecutive = 0
                while (it < end) {
                    if (buffer[it] == '\n') {
                        consecutive++
                        if (consecutive == 2 && inner) break
                    } else if (consecutive >= 2) {
                        break
                    } else {
                        consecutive = 0
                    }
                    it++
                }
                if (it > start) res.add(KakSelection(start, it - 1))
            }
        }
    }

    fun selectNestedWhitespaces(buffer: KakBuffer, list: KakSelectionList, flags: Int): List<KakSelection> {
        val inner = flags and ObjectFlags.INNER != 0
        val isWs: (Char) -> Boolean = { it == ' ' || it == '\t' || (!inner && it == '\n') }
        return forEachSelRange(buffer, list) { res, beg, end ->
            var it = beg
            while (it < end) {
                while (it < end && !isWs(buffer[it])) it++
                if (it >= end) break
                val start = it
                while (it < end && isWs(buffer[it])) it++
                res.add(KakSelection(start, it - 1))
            }
        }
    }

    fun selectNestedArguments(buffer: KakBuffer, list: KakSelectionList, flags: Int): List<KakSelection> {
        val inner = flags and ObjectFlags.INNER != 0
        val isWs: (Char) -> Boolean = { it == ' ' || it == '\t' || it == '\n' }
        return forEachSelRange(buffer, list) { res, beg, end ->
            var it = beg
            var start = beg
            var level = 0
            while (it < end) {
                when (buffer[it]) {
                    '(', '[', '{' -> { level++; it++ }
                    ')', ']', '}' -> { level--; it++ }
                    ',', ';' -> {
                        if (level == 0) {
                            val argEnd = if (inner) it - 1 else it
                            if (start <= argEnd) res.add(KakSelection(start, argEnd))
                            it++
                            while (inner && it < end && isWs(buffer[it])) it++
                            start = it
                        } else {
                            it++
                        }
                    }
                    else -> it++
                }
            }
            if (start < it) res.add(KakSelection(start, it - 1))
        }
    }

    fun regexSelectNested(
        buffer: KakBuffer,
        list: KakSelectionList,
        openRaw: String,
        closeRaw: String,
        count: Int,
        flags: Int,
    ): List<KakSelection> {
        val inner = flags and ObjectFlags.INNER != 0
        val opening = KakRegex.compile(openRaw)
        if (openRaw == closeRaw) {
            return forEachSelRange(buffer, list) { res, beg, end ->
                var start: Int? = null
                for (m in KakRegex.findAllInRegion(buffer.text, opening, beg, end)) {
                    if (start == null) {
                        start = if (inner) m.end() else m.start()
                    } else {
                        val boundary = if (inner) m.start() else m.end()
                        if (boundary > 0) {
                            val endCoord = buffer.charPrev(boundary)
                            if (start <= endCoord) res.add(KakSelection(start, endCoord))
                        }
                        start = null
                    }
                }
                if (start != null && start < end) res.add(KakSelection(start, buffer.charPrev(end)))
            }
        }
        val closing = KakRegex.compile(closeRaw)
        return forEachSelRange(buffer, list) { res, beg, end ->
            val opens = KakRegex.findAllInRegion(buffer.text, opening, beg, end)
            val closes = KakRegex.findAllInRegion(buffer.text, closing, beg, end)
            var oi = 0
            var ci = 0
            var start: Int? = null
            var level = -count - 1
            while (oi < opens.size && ci < closes.size) {
                val prevOi = oi
                val prevCi = ci
                while (oi < opens.size && (ci == closes.size || opens[oi].start() < closes[ci].start())) {
                    if (++level == 0) start = if (inner) opens[oi].end() else opens[oi].start()
                    oi++
                }
                while (ci < closes.size && (oi == opens.size || closes[ci].start() < opens[oi].start())) {
                    if (level-- == 0 && start != null) {
                        val boundary = if (inner) closes[ci].start() else closes[ci].end()
                        if (boundary > 0) {
                            val endCoord = buffer.charPrev(boundary)
                            if (start <= endCoord) res.add(KakSelection(start, endCoord))
                        }
                        start = null
                    }
                    ci++
                }
                if (oi == prevOi && ci == prevCi) {
                    // Equal start offset for open and close (e.g. '^' and '$' on an empty line): avoid infinite loop.
                    oi++
                    ci++
                }
            }
            if (start != null && start < end) res.add(KakSelection(start, buffer.charPrev(end)))
        }
    }
}
