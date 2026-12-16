package com.jmanc3.kakounebrain.input.kak

import java.util.regex.MatchResult
import java.util.regex.Pattern
import java.util.regex.PatternSyntaxException

class KakRegexException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * Kakoune-flavored regex compilation and matching backed by java.util.regex.Pattern.
 *
 * Matches Kakoune's defaults (doc/pages/regex.asciidoc and src/regex_vm.cc):
 * - '.' matches newlines by default (DOTALL)
 * - '^' and '$' match '\n' line boundaries only (MULTILINE | UNIX_LINES)
 * - case-sensitive by default; Unicode-aware \w/\b/\d/\s and (?i) (UNICODE_CHARACTER_CLASS | UNICODE_CASE)
 * - supports single and combined (?i), (?I), (?s), (?S) modifiers (and (?flags:...))
 * - supports \N (non-newline) and \h / \H matching KakUnicode.isHorizontalBlank
 * - transparent bounds and non-anchoring bounds so ^, $, \b respect surrounding buffer context
 */
object KakRegex {
    private const val HORIZ_BLANK_CHARS =
        "\\t\\f \\u00A0\\uFEFF\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000"

    private const val COMPILE_FLAGS =
        Pattern.DOTALL or Pattern.MULTILINE or Pattern.UNIX_LINES or
            Pattern.UNICODE_CHARACTER_CLASS or Pattern.UNICODE_CASE

    fun compile(raw: String): Pattern {
        val translated = translate(raw)
        return try {
            Pattern.compile(translated, COMPILE_FLAGS)
        } catch (e: PatternSyntaxException) {
            throw KakRegexException("invalid regex: ${e.description}", e)
        }
    }

    /**
     * Translates Kakoune-specific inline flags (?[iIsS]+), \N, \h, and \H into Java regex syntax,
     * leaving \Q...\E literal runs intact and respecting [...] character classes (including leading ']').
     */
    fun translate(raw: String): String {
        val sb = StringBuilder(raw.length + 16)
        var i = 0
        var inQuote = false
        var inCharClass = false
        var charClassStart = false
        while (i < raw.length) {
            val c = raw[i]
            if (inQuote) {
                if (c == '\\' && i + 1 < raw.length && raw[i + 1] == 'E') {
                    sb.append("\\E")
                    inQuote = false
                    i += 2
                } else {
                    sb.append(c)
                    i++
                }
                continue
            }
            if (c == '\\' && i + 1 < raw.length) {
                charClassStart = false
                val next = raw[i + 1]
                when {
                    next == 'Q' -> {
                        sb.append("\\Q")
                        inQuote = true
                        i += 2
                    }
                    next == 'N' -> {
                        sb.append("[^\\n]")
                        i += 2
                    }
                    next == 'h' -> {
                        sb.append(if (inCharClass) HORIZ_BLANK_CHARS else "[$HORIZ_BLANK_CHARS]")
                        i += 2
                    }
                    next == 'H' -> {
                        sb.append("[^$HORIZ_BLANK_CHARS]")
                        i += 2
                    }
                    else -> {
                        sb.append(c).append(next)
                        i += 2
                    }
                }
                continue
            }
            if (c == '[' && !inCharClass) {
                inCharClass = true
                charClassStart = true
                sb.append(c)
                i++
                continue
            }
            if (inCharClass) {
                if (charClassStart && c == '^') {
                    sb.append(c)
                    i++
                    continue
                }
                if (c == ']' && !charClassStart) {
                    inCharClass = false
                }
                charClassStart = false
                sb.append(c)
                i++
                continue
            }
            if (c == '(' && i + 2 < raw.length && raw[i + 1] == '?') {
                var j = i + 2
                while (j < raw.length && raw[j] in "iIsS") j++
                if (j > i + 2 && j < raw.length && (raw[j] == ')' || raw[j] == ':')) {
                    var caseInsensitive: Boolean? = null
                    var dotAll: Boolean? = null
                    for (k in (i + 2) until j) {
                        when (raw[k]) {
                            'i' -> caseInsensitive = true
                            'I' -> caseInsensitive = false
                            's' -> dotAll = true
                            'S' -> dotAll = false
                        }
                    }
                    sb.append("(?")
                    if (caseInsensitive == true) sb.append('i')
                    if (dotAll == true) sb.append('s')
                    if (caseInsensitive == false || dotAll == false) {
                        sb.append('-')
                        if (caseInsensitive == false) sb.append('i')
                        if (dotAll == false) sb.append('s')
                    }
                    sb.append(raw[j])
                    i = j + 1
                    continue
                }
            }
            sb.append(c)
            i++
        }
        return sb.toString()
    }

    fun escapeLiteral(text: String): String {
        val special = "^$\\.*+?()[]{}|"
        val sb = StringBuilder(text.length + 8)
        for (c in text) {
            if (c in special) sb.append('\\')
            sb.append(c)
        }
        return sb.toString()
    }

    /**
     * Exact port of use_selection_as_search_pattern in src/normal.cc.
     */
    fun patternFromSelections(buffer: KakBuffer, selections: KakSelectionList, smart: Boolean): String {
        if (buffer.isEmpty) return ""
        val seen = LinkedHashSet<String>()
        for (sel in selections.selections) {
            val beg = buffer.clamp(sel.min)
            val end = buffer.charNext(buffer.clamp(sel.max))
            val content = buffer.text.subSequence(beg, end).toString()
            val prefix = if (smart && buffer.isBow(beg)) "\\b" else ""
            val suffix = if (smart && buffer.isEow(end)) "\\b" else ""
            seen.add(prefix + escapeLiteral(content) + suffix)
        }
        return seen.joinToString("|")
    }

    data class SearchResult(val selection: KakSelection, val wrapped: Boolean)

    private fun extractCaptures(buffer: KakBuffer, result: MatchResult): List<String> {
        val count = result.groupCount()
        val list = ArrayList<String>(count + 1)
        for (g in 0..count) {
            val s = result.start(g)
            val e = result.end(g)
            list.add(if (s >= 0 && e >= s) buffer.text.subSequence(s, e).toString() else "")
        }
        return list
    }

    fun findNextMatch(
        buffer: KakBuffer,
        sel: KakSelection,
        pattern: Pattern,
        forward: Boolean,
    ): SearchResult? {
        if (buffer.isEmpty) return null
        val text = buffer.text
        var wrapped = false
        val match: MatchResult? = if (forward) {
            val startPos = buffer.charNext(buffer.clamp(sel.max))
            val m1 = if (startPos < buffer.length) {
                val matcher = pattern.matcher(text).region(startPos, buffer.length)
                    .useTransparentBounds(true).useAnchoringBounds(false)
                if (matcher.find()) matcher.toMatchResult() else null
            } else null
            if (m1 != null) {
                m1
            } else {
                wrapped = true
                val matcher = pattern.matcher(text).region(0, buffer.length)
                    .useTransparentBounds(true).useAnchoringBounds(false)
                if (matcher.find()) matcher.toMatchResult() else null
            }
        } else {
            val limit = buffer.clamp(sel.min)
            val m1 = if (limit > 0) findLastInRegion(text, pattern, 0, limit, rejectEmptyAtEnd = true) else null
            if (m1 != null) {
                m1
            } else {
                wrapped = true
                findLastInRegion(text, pattern, 0, buffer.length, rejectEmptyAtEnd = true)
            }
        }
        if (match == null || match.start() >= buffer.length) return null
        val captures = extractCaptures(buffer, match)
        val begin = match.start()
        val rawEnd = match.end()
        val end = if (begin == rawEnd) begin else buffer.charPrev(rawEnd)
        val resultSel = if (forward) {
            KakSelection(begin, end, -1, captures)
        } else {
            KakSelection(end, begin, -1, captures)
        }
        return SearchResult(resultSel, wrapped)
    }

    /**
     * Finds the rightmost-ending match in [regionStart, regionEnd] (breaking ties by earliest start,
     * matching Kakoune's backward regex search semantics on overlapping matches).
     */
    fun findLastInRegion(
        text: CharSequence,
        pattern: Pattern,
        regionStart: Int,
        regionEnd: Int,
        rejectEmptyAtEnd: Boolean = false,
    ): MatchResult? {
        if (regionStart > regionEnd) return null
        val matcher = pattern.matcher(text)
            .useTransparentBounds(true).useAnchoringBounds(false)
        var best: MatchResult? = null
        var bestEnd = -1
        var searchFrom = regionStart
        while (searchFrom <= regionEnd) {
            // Note: Matcher.find(int) resets the region to the full text; re-apply region() and call find().
            matcher.region(searchFrom, regionEnd)
            if (!matcher.find()) break
            val s = matcher.start()
            val e = matcher.end()
            if (!(rejectEmptyAtEnd && s == regionEnd && e == regionEnd)) {
                if (best == null || e > bestEnd) {
                    best = matcher.toMatchResult()
                    bestEnd = e
                    if (e == regionEnd) break
                }
            }
            if (s >= regionEnd) break
            searchFrom = s + 1
        }
        return best
    }

    fun countBackwardMatches(
        text: CharSequence,
        pattern: Pattern,
        regionStart: Int,
        regionEnd: Int,
    ): Int {
        var count = 0
        var pos = regionEnd
        while (pos >= regionStart) {
            val m = findLastInRegion(text, pattern, regionStart, pos) ?: break
            count++
            val nextPos = if (m.start() == m.end()) m.start() - 1 else m.start()
            if (nextPos >= pos || nextPos < regionStart) break
            pos = nextPos
        }
        return count
    }

    fun findAllInRegion(
        text: CharSequence,
        pattern: Pattern,
        regionStart: Int,
        regionEnd: Int,
    ): List<MatchResult> {
        if (regionStart > regionEnd) return emptyList()
        val matcher = pattern.matcher(text).region(regionStart, regionEnd)
            .useTransparentBounds(true).useAnchoringBounds(false)
        val results = ArrayList<MatchResult>()
        while (matcher.find()) {
            results.add(matcher.toMatchResult())
        }
        return results
    }

    fun findFirstInRegion(
        text: CharSequence,
        pattern: Pattern,
        regionStart: Int,
        regionEnd: Int,
    ): MatchResult? {
        if (regionStart > regionEnd) return null
        val matcher = pattern.matcher(text).region(regionStart, regionEnd)
            .useTransparentBounds(true).useAnchoringBounds(false)
        return if (matcher.find()) matcher.toMatchResult() else null
    }

    /**
     * Exact port of select_matches in src/selectors.cc.
     */
    fun selectMatches(
        buffer: KakBuffer,
        selections: KakSelectionList,
        pattern: Pattern,
        captureIdx: Int = 0,
    ): List<KakSelection> {
        if (buffer.isEmpty) return emptyList()
        val result = ArrayList<KakSelection>()
        val probe = pattern.matcher("")
        if (captureIdx < 0 || captureIdx > probe.groupCount()) {
            throw KakRegexException("invalid capture number")
        }
        for (sel in selections.selections) {
            val selBeg = buffer.clamp(sel.min)
            val selEnd = buffer.charNext(buffer.clamp(sel.max))
            val matcher = pattern.matcher(buffer.text).region(selBeg, selEnd)
                .useTransparentBounds(true).useAnchoringBounds(false)
            while (matcher.find()) {
                val capStart = matcher.start(captureIdx)
                val capEnd = matcher.end(captureIdx)
                if (capStart < 0 || capStart >= selEnd) continue
                val captures = extractCaptures(buffer, matcher.toMatchResult())
                val endIncl = if (capStart == capEnd) capStart else buffer.charPrev(capEnd)
                result.add(keepDirection(KakSelection(capStart, endIncl, -1, captures), sel))
            }
        }
        result.sortWith(::compareSelections)
        return result
    }

    /**
     * Exact port of split_on_matches in src/selectors.cc.
     */
    fun splitOnMatches(
        buffer: KakBuffer,
        selections: KakSelectionList,
        pattern: Pattern,
        captureIdx: Int = 0,
    ): List<KakSelection> {
        if (buffer.isEmpty) return emptyList()
        val probe = pattern.matcher("")
        if (captureIdx < 0 || captureIdx > probe.groupCount()) {
            throw KakRegexException("invalid capture number")
        }
        val result = ArrayList<KakSelection>()
        for (sel in selections.selections) {
            val selBeg = buffer.clamp(sel.min)
            val selMax = buffer.clamp(sel.max)
            val selEnd = buffer.charNext(selMax)
            var begin = selBeg
            val matcher = pattern.matcher(buffer.text).region(selBeg, selEnd)
                .useTransparentBounds(true).useAnchoringBounds(false)
            while (matcher.find()) {
                val capStart = matcher.start(captureIdx)
                val capEnd = matcher.end(captureIdx)
                if (capStart < 0 || capStart >= buffer.length) continue
                if (capStart != selBeg) {
                    val partEnd = if (begin == capStart) capStart else buffer.charPrev(capStart)
                    if (begin <= partEnd && partEnd < buffer.length) {
                        result.add(keepDirection(KakSelection(begin, partEnd), sel))
                    }
                }
                begin = capEnd
            }
            if (begin <= selMax) {
                result.add(keepDirection(KakSelection(begin, selMax), sel))
            }
        }
        return result
    }

    /**
     * Exact semantics of keep (<a-k>/<a-K>) in src/normal.cc:1296-1299:
     * subject is [selBeg, selEnd) with bol/bow/eow reflecting surrounding buffer, and eol = false
     * (so '$' does not match at selEnd even when followed by '\n' or EOF).
     */
    fun matchesSelection(buffer: KakBuffer, sel: KakSelection, pattern: Pattern): Boolean {
        if (buffer.isEmpty) return false
        val selBeg = buffer.clamp(sel.min)
        val selEnd = buffer.charNext(buffer.clamp(sel.max))
        if (selEnd < buffer.length && buffer[selEnd] != '\n') {
            val matcher = pattern.matcher(buffer.text).region(selBeg, selEnd)
                .useTransparentBounds(true).useAnchoringBounds(false)
            return matcher.find()
        }
        // Replace the trailing '\n' / EOF boundary with a non-newline sentinel that preserves is_eow
        // while keeping eol = false at selEnd (and keep the preceding char for is_bol / is_bow).
        val hasPrefix = selBeg > 0
        val prefixChar = if (hasPrefix) buffer[selBeg - 1] else '\u0000'
        val sb = StringBuilder((if (hasPrefix) 1 else 0) + (selEnd - selBeg) + 1)
        if (hasPrefix) sb.append(prefixChar)
        sb.append(buffer.text, selBeg, selEnd)
        sb.append(' ')
        val regionStart = if (hasPrefix) 1 else 0
        val regionEnd = regionStart + (selEnd - selBeg)
        val matcher = pattern.matcher(sb).region(regionStart, regionEnd)
            .useTransparentBounds(true).useAnchoringBounds(false)
        return matcher.find()
    }
}
