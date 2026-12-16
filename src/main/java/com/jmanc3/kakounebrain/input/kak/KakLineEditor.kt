package com.jmanc3.kakounebrain.input.kak

enum class SpecialKey {
    ESCAPE,
    ENTER,
    BACKSPACE,
    DELETE,
    TAB,
    LEFT,
    RIGHT,
    UP,
    DOWN,
    HOME,
    END,
    PAGE_UP,
    PAGE_DOWN,
}

/**
 * Unified representation of a keyboard input event across TypedAction, KakShortcutAction, and KakMacro.
 */
data class KakKey(
    val ch: Char? = null,
    val special: SpecialKey? = null,
    val ctrl: Boolean = false,
    val alt: Boolean = false,
    val shift: Boolean = false,
) {
    val isPlainChar: Boolean get() = ch != null && special == null && !ctrl && !alt

    fun codepointChar(): Char? {
        if (ctrl || alt) return null
        if (ch != null) return ch
        return when (special) {
            SpecialKey.ENTER -> '\n'
            SpecialKey.TAB -> '\t'
            else -> null
        }
    }

    fun rawChar(): Char? {
        codepointChar()?.let { return it }
        if (ctrl && !alt && ch != null) {
            val upper = KakUnicode.toUpper(ch)
            if (upper in '@'..'_' || upper in 'A'..'Z') {
                return (upper.code - '@'.code).toChar()
            }
        }
        return null
    }

    companion object {
        fun char(c: Char) = KakKey(ch = c)
        fun alt(c: Char, shift: Boolean = false) = KakKey(ch = c, alt = true, shift = shift)
        fun ctrl(c: Char, shift: Boolean = false) = KakKey(ch = c, ctrl = true, shift = shift)
        fun special(s: SpecialKey, shift: Boolean = false, ctrl: Boolean = false, alt: Boolean = false) =
            KakKey(special = s, shift = shift, ctrl = ctrl, alt = alt)
    }
}

/**
 * Line editor for Kakoune's inline prompt mode (ported from LineEditor in src/input_handler.cc).
 */
class KakLineEditor(
    initial: String = "",
    val emptyText: String = "",
) {
    private val buf = StringBuilder(initial)
    var cursorPos: Int = initial.length
        private set
    private var clipboard: String = ""

    val line: String get() = buf.toString()

    fun reset(newLine: String) {
        buf.setLength(0)
        buf.append(newLine)
        cursorPos = buf.length
    }

    fun insert(c: Char) {
        buf.insert(cursorPos, c)
        cursorPos++
    }

    fun insert(str: String) {
        buf.insert(cursorPos, str)
        cursorPos += str.length
    }

    fun handleKey(key: KakKey): Boolean {
        val text = buf.toString()
        fun eraseMove(target: Int) {
            val start = minOf(cursorPos, target)
            val end = maxOf(cursorPos, target)
            clipboard = buf.substring(start, end)
            buf.delete(start, end)
            cursorPos = start
        }

        return when {
            key == KakKey.special(SpecialKey.LEFT) || key == KakKey.ctrl('b') -> {
                if (cursorPos > 0) cursorPos--
                true
            }
            key == KakKey.special(SpecialKey.RIGHT) || key == KakKey.ctrl('f') -> {
                if (cursorPos < buf.length) cursorPos++
                true
            }
            key == KakKey.special(SpecialKey.HOME) || key == KakKey.ctrl('a') -> {
                cursorPos = 0
                true
            }
            key == KakKey.special(SpecialKey.END) || key == KakKey.ctrl('e') -> {
                cursorPos = buf.length
                true
            }
            key == KakKey.special(SpecialKey.BACKSPACE) ||
                key == KakKey.special(SpecialKey.BACKSPACE, shift = true) ||
                key == KakKey.ctrl('h') -> {
                if (cursorPos > 0) {
                    buf.deleteCharAt(cursorPos - 1)
                    cursorPos--
                }
                true
            }
            key == KakKey.special(SpecialKey.DELETE) || key == KakKey.ctrl('d') -> {
                if (cursorPos < buf.length) buf.deleteCharAt(cursorPos)
                true
            }
            key == KakKey.alt('f') -> { cursorPos = toNextWordBegin(cursorPos, text, WordType.WORD); true }
            key == KakKey.alt('F', shift = true) || key == KakKey.alt('F') -> {
                cursorPos = toNextWordBegin(cursorPos, text, WordType.BIG_WORD); true
            }
            key == KakKey.alt('b') -> { cursorPos = toPrevWordBegin(cursorPos, text, WordType.WORD); true }
            key == KakKey.alt('B', shift = true) || key == KakKey.alt('B') -> {
                cursorPos = toPrevWordBegin(cursorPos, text, WordType.BIG_WORD); true
            }
            key == KakKey.alt('e') -> { cursorPos = toNextWordEnd(cursorPos, text, WordType.WORD); true }
            key == KakKey.alt('E', shift = true) || key == KakKey.alt('E') -> {
                cursorPos = toNextWordEnd(cursorPos, text, WordType.BIG_WORD); true
            }
            key == KakKey.ctrl('k') -> { eraseMove(buf.length); true }
            key == KakKey.ctrl('u') -> { eraseMove(0); true }
            key == KakKey.ctrl('w') || key == KakKey.special(SpecialKey.BACKSPACE, alt = true) -> {
                eraseMove(toPrevWordBegin(cursorPos, text, WordType.WORD)); true
            }
            key == KakKey.ctrl('W', shift = true) || key == KakKey.ctrl('W') -> {
                eraseMove(toPrevWordBegin(cursorPos, text, WordType.BIG_WORD)); true
            }
            key == KakKey.alt('d') -> { eraseMove(toNextWordBegin(cursorPos, text, WordType.WORD)); true }
            key == KakKey.alt('D', shift = true) || key == KakKey.alt('D') -> {
                eraseMove(toNextWordBegin(cursorPos, text, WordType.BIG_WORD)); true
            }
            key == KakKey.ctrl('y') -> { insert(clipboard); true }
            key.ch != null && !key.ctrl && !key.alt -> { insert(key.ch); true }
            key == KakKey.special(SpecialKey.TAB) -> { insert('\t'); true }
            else -> false
        }
    }

    companion object {
        private fun toNextWordBegin(start: Int, line: String, type: WordType): Int {
            var pos = start
            val len = line.length
            if (pos >= len) return pos
            if (type == WordType.WORD && KakUnicode.isPunctuation(line[pos])) {
                while (pos < len && KakUnicode.isPunctuation(line[pos])) pos++
            } else if (KakUnicode.isWord(line[pos], type)) {
                while (pos < len && KakUnicode.isWord(line[pos], type)) pos++
            }
            while (pos < len && KakUnicode.isHorizontalBlank(line[pos])) pos++
            return pos
        }

        private fun toNextWordEnd(start: Int, line: String, type: WordType): Int {
            var pos = start
            val len = line.length
            if (pos + 1 >= len) return pos
            pos++
            while (pos < len && KakUnicode.isHorizontalBlank(line[pos])) pos++
            if (pos < len) {
                if (type == WordType.WORD && KakUnicode.isPunctuation(line[pos])) {
                    while (pos < len && KakUnicode.isPunctuation(line[pos])) pos++
                } else if (KakUnicode.isWord(line[pos], type)) {
                    while (pos < len && KakUnicode.isWord(line[pos], type)) pos++
                }
            }
            return (pos - 1).coerceAtLeast(0)
        }

        private fun toPrevWordBegin(start: Int, line: String, type: WordType): Int {
            var pos = start
            if (pos == 0) return 0
            pos--
            while (pos > 0 && KakUnicode.isHorizontalBlank(line[pos])) pos--
            if (type == WordType.WORD && KakUnicode.isPunctuation(line[pos])) {
                while (pos > 0 && KakUnicode.isPunctuation(line[pos])) pos--
                if (!KakUnicode.isPunctuation(line[pos])) pos++
            } else if (KakUnicode.isWord(line[pos], type)) {
                while (pos > 0 && KakUnicode.isWord(line[pos], type)) pos--
                if (!KakUnicode.isWord(line[pos], type)) pos++
            }
            return pos
        }
    }
}

enum class PromptEvent { CHANGE, VALIDATE, ABORT }
