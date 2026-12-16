package com.jmanc3.kakounebrain.input.kak

import com.intellij.openapi.actionSystem.KeyboardShortcut
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import javax.swing.KeyStroke

/**
 * Converts between Swing KeyStrokes and [KakKey], and builds all Kakoune shortcut tables
 * for Normal, Insert, and Pending (prompt / next-key) modes.
 */
object KakKeyMapper {
    const val MODIFIER_MASK: Int = InputEvent.SHIFT_DOWN_MASK or
        InputEvent.CTRL_DOWN_MASK or
        InputEvent.ALT_DOWN_MASK or
        InputEvent.META_DOWN_MASK or
        InputEvent.ALT_GRAPH_DOWN_MASK

    private const val ALT = InputEvent.ALT_DOWN_MASK
    private const val CTRL = InputEvent.CTRL_DOWN_MASK
    private const val SHIFT = InputEvent.SHIFT_DOWN_MASK

    fun fromKeyEvent(event: KeyEvent): KakKey? {
        val code = event.keyCode
        if (code == KeyEvent.VK_UNDEFINED) {
            val ch = event.keyChar
            if (ch != KeyEvent.CHAR_UNDEFINED) return KakKey.char(ch)
            return null
        }
        return fromKeyStroke(KeyStroke.getKeyStroke(code, event.modifiersEx and MODIFIER_MASK))
    }

    fun fromKeyStroke(stroke: KeyStroke): KakKey? {
        val mods = stroke.modifiers
        val ctrl = (mods and InputEvent.CTRL_DOWN_MASK) != 0
        val alt = (mods and InputEvent.ALT_DOWN_MASK) != 0
        val shift = (mods and InputEvent.SHIFT_DOWN_MASK) != 0

        if (stroke.keyChar != KeyEvent.CHAR_UNDEFINED && !ctrl && !alt) {
            return when (stroke.keyChar) {
                '\n', '\r' -> KakKey.special(SpecialKey.ENTER, shift = shift)
                '\t' -> KakKey.special(SpecialKey.TAB, shift = shift)
                '\b' -> KakKey.special(SpecialKey.BACKSPACE, shift = shift)
                '\u001B' -> KakKey.special(SpecialKey.ESCAPE)
                '\u007F' -> KakKey.special(SpecialKey.DELETE, shift = shift)
                else -> KakKey.char(stroke.keyChar)
            }
        }

        val code = stroke.keyCode
        val special = when (code) {
            KeyEvent.VK_ESCAPE -> SpecialKey.ESCAPE
            KeyEvent.VK_ENTER -> SpecialKey.ENTER
            KeyEvent.VK_BACK_SPACE -> SpecialKey.BACKSPACE
            KeyEvent.VK_DELETE -> SpecialKey.DELETE
            KeyEvent.VK_TAB -> SpecialKey.TAB
            KeyEvent.VK_LEFT -> SpecialKey.LEFT
            KeyEvent.VK_RIGHT -> SpecialKey.RIGHT
            KeyEvent.VK_UP -> SpecialKey.UP
            KeyEvent.VK_DOWN -> SpecialKey.DOWN
            KeyEvent.VK_HOME -> SpecialKey.HOME
            KeyEvent.VK_END -> SpecialKey.END
            KeyEvent.VK_PAGE_UP -> SpecialKey.PAGE_UP
            KeyEvent.VK_PAGE_DOWN -> SpecialKey.PAGE_DOWN
            else -> null
        }
        if (special != null) {
            return KakKey(special = special, ctrl = ctrl, alt = alt, shift = shift)
        }

        val ch: Char? = when (code) {
            in KeyEvent.VK_A..KeyEvent.VK_Z -> {
                val base = ('a'.code + (code - KeyEvent.VK_A)).toChar()
                if (shift) base.uppercaseChar() else base
            }
            KeyEvent.VK_0 -> if (shift) ')' else '0'
            KeyEvent.VK_1 -> if (shift) '!' else '1'
            KeyEvent.VK_2 -> if (shift) '@' else '2'
            KeyEvent.VK_3 -> if (shift) '#' else '3'
            KeyEvent.VK_4 -> if (shift) '$' else '4'
            KeyEvent.VK_5 -> if (shift) '%' else '5'
            KeyEvent.VK_6 -> if (shift) '^' else '6'
            KeyEvent.VK_7 -> if (shift) '&' else '7'
            KeyEvent.VK_8 -> if (shift) '*' else '8'
            KeyEvent.VK_9 -> if (shift) '(' else '9'
            KeyEvent.VK_SPACE -> ' '
            KeyEvent.VK_SEMICOLON -> if (shift) ':' else ';'
            KeyEvent.VK_COLON -> ':'
            KeyEvent.VK_COMMA -> if (shift) '<' else ','
            KeyEvent.VK_LESS -> '<'
            KeyEvent.VK_PERIOD -> if (shift) '>' else '.'
            KeyEvent.VK_GREATER -> '>'
            KeyEvent.VK_SLASH -> if (shift) '?' else '/'
            KeyEvent.VK_BACK_SLASH -> if (shift) '|' else '\\'
            KeyEvent.VK_BACK_QUOTE -> if (shift) '~' else '`'
            KeyEvent.VK_MINUS -> if (shift) '_' else '-'
            KeyEvent.VK_UNDERSCORE -> '_'
            KeyEvent.VK_EQUALS -> if (shift) '+' else '='
            KeyEvent.VK_PLUS -> '+'
            KeyEvent.VK_OPEN_BRACKET -> if (shift) '{' else '['
            KeyEvent.VK_BRACELEFT -> '{'
            KeyEvent.VK_CLOSE_BRACKET -> if (shift) '}' else ']'
            KeyEvent.VK_BRACERIGHT -> '}'
            KeyEvent.VK_QUOTE -> if (shift) '"' else '\''
            KeyEvent.VK_QUOTEDBL -> '"'
            KeyEvent.VK_ASTERISK -> '*'
            KeyEvent.VK_EXCLAMATION_MARK -> '!'
            KeyEvent.VK_AT -> '@'
            KeyEvent.VK_AMPERSAND -> '&'
            KeyEvent.VK_LEFT_PARENTHESIS -> '('
            KeyEvent.VK_RIGHT_PARENTHESIS -> ')'
            else -> null
        } ?: return null

        return KakKey(ch = ch, ctrl = ctrl, alt = alt, shift = shift)
    }

    private fun ks(code: Int, mods: Int = 0): KeyboardShortcut =
        KeyboardShortcut(KeyStroke.getKeyStroke(code, mods), null)

    @JvmStatic
    fun normalDispatchShortcuts(): Array<KeyboardShortcut> {
        val list = ArrayList<KeyboardShortcut>()
        fun add(code: Int, mods: Int = 0) { list.add(ks(code, mods)) }

        // Special navigation & editing-blocking keys in Normal mode.
        add(KeyEvent.VK_ESCAPE)
        add(KeyEvent.VK_BACK_SPACE)
        add(KeyEvent.VK_BACK_SPACE, SHIFT)
        add(KeyEvent.VK_ENTER)
        add(KeyEvent.VK_ENTER, SHIFT)
        add(KeyEvent.VK_TAB)
        add(KeyEvent.VK_TAB, SHIFT)
        add(KeyEvent.VK_DELETE)
        add(KeyEvent.VK_LEFT)
        add(KeyEvent.VK_RIGHT)
        add(KeyEvent.VK_UP)
        add(KeyEvent.VK_DOWN)
        add(KeyEvent.VK_LEFT, SHIFT)
        add(KeyEvent.VK_RIGHT, SHIFT)
        add(KeyEvent.VK_UP, SHIFT)
        add(KeyEvent.VK_DOWN, SHIFT)
        add(KeyEvent.VK_HOME)
        add(KeyEvent.VK_END)
        add(KeyEvent.VK_HOME, SHIFT)
        add(KeyEvent.VK_END, SHIFT)
        add(KeyEvent.VK_PAGE_UP)
        add(KeyEvent.VK_PAGE_DOWN)

        // Ctrl normal-mode commands.
        for (code in intArrayOf(
            KeyEvent.VK_B, KeyEvent.VK_C, KeyEvent.VK_D, KeyEvent.VK_F,
            KeyEvent.VK_I, KeyEvent.VK_J, KeyEvent.VK_K, KeyEvent.VK_L,
            KeyEvent.VK_O, KeyEvent.VK_S, KeyEvent.VK_U,
        )) {
            add(code, CTRL)
        }

        // Alt letter normal-mode commands (both plain and shifted where used).
        for (code in intArrayOf(
            KeyEvent.VK_A, KeyEvent.VK_B, KeyEvent.VK_C, KeyEvent.VK_D, KeyEvent.VK_E,
            KeyEvent.VK_F, KeyEvent.VK_H, KeyEvent.VK_I, KeyEvent.VK_J, KeyEvent.VK_K,
            KeyEvent.VK_L, KeyEvent.VK_M, KeyEvent.VK_N, KeyEvent.VK_O, KeyEvent.VK_P,
            KeyEvent.VK_R, KeyEvent.VK_S, KeyEvent.VK_T, KeyEvent.VK_U, KeyEvent.VK_W,
            KeyEvent.VK_X, KeyEvent.VK_Z,
        )) {
            add(code, ALT)
            add(code, ALT or SHIFT)
        }

        // Alt punctuation normal-mode commands (US shifted + direct layout keycodes).
        val altPunct = arrayOf(
            KeyEvent.VK_SEMICOLON to ALT,
            KeyEvent.VK_SEMICOLON to (ALT or SHIFT),
            KeyEvent.VK_COLON to ALT,
            KeyEvent.VK_COMMA to ALT,
            KeyEvent.VK_COMMA to (ALT or SHIFT),
            KeyEvent.VK_LESS to ALT,
            KeyEvent.VK_PERIOD to ALT,
            KeyEvent.VK_PERIOD to (ALT or SHIFT),
            KeyEvent.VK_GREATER to ALT,
            KeyEvent.VK_SLASH to ALT,
            KeyEvent.VK_SLASH to (ALT or SHIFT),
            KeyEvent.VK_BACK_SLASH to (ALT or SHIFT),
            KeyEvent.VK_BACK_QUOTE to ALT,
            KeyEvent.VK_MINUS to (ALT or SHIFT),
            KeyEvent.VK_UNDERSCORE to ALT,
            KeyEvent.VK_EQUALS to (ALT or SHIFT),
            KeyEvent.VK_PLUS to ALT,
            KeyEvent.VK_OPEN_BRACKET to ALT,
            KeyEvent.VK_OPEN_BRACKET to (ALT or SHIFT),
            KeyEvent.VK_BRACELEFT to ALT,
            KeyEvent.VK_CLOSE_BRACKET to ALT,
            KeyEvent.VK_CLOSE_BRACKET to (ALT or SHIFT),
            KeyEvent.VK_BRACERIGHT to ALT,
            KeyEvent.VK_1 to (ALT or SHIFT),
            KeyEvent.VK_EXCLAMATION_MARK to ALT,
            KeyEvent.VK_2 to (ALT or SHIFT),
            KeyEvent.VK_AT to ALT,
            KeyEvent.VK_7 to (ALT or SHIFT),
            KeyEvent.VK_AMPERSAND to ALT,
            KeyEvent.VK_8 to (ALT or SHIFT),
            KeyEvent.VK_ASTERISK to ALT,
            KeyEvent.VK_9 to (ALT or SHIFT),
            KeyEvent.VK_LEFT_PARENTHESIS to ALT,
            KeyEvent.VK_0 to (ALT or SHIFT),
            KeyEvent.VK_RIGHT_PARENTHESIS to ALT,
        )
        for ((code, mods) in altPunct) add(code, mods)

        return list.toTypedArray()
    }

    @JvmStatic
    fun insertDispatchShortcuts(): Array<KeyboardShortcut> = arrayOf(
        ks(KeyEvent.VK_C, CTRL),
        ks(KeyEvent.VK_R, CTRL),
        ks(KeyEvent.VK_V, CTRL),
        ks(KeyEvent.VK_U, CTRL),
        ks(KeyEvent.VK_SEMICOLON, ALT),
    )

    @JvmStatic
    fun pendingDispatchShortcuts(): Array<KeyboardShortcut> {
        val list = ArrayList<KeyboardShortcut>()
        fun add(code: Int, mods: Int = 0) { list.add(ks(code, mods)) }

        for (code in intArrayOf(
            KeyEvent.VK_ESCAPE, KeyEvent.VK_ENTER, KeyEvent.VK_BACK_SPACE, KeyEvent.VK_DELETE,
            KeyEvent.VK_TAB, KeyEvent.VK_LEFT, KeyEvent.VK_RIGHT, KeyEvent.VK_UP, KeyEvent.VK_DOWN,
            KeyEvent.VK_HOME, KeyEvent.VK_END,
        )) {
            add(code)
        }
        add(KeyEvent.VK_BACK_SPACE, SHIFT)
        add(KeyEvent.VK_BACK_SPACE, ALT)
        add(KeyEvent.VK_TAB, SHIFT)

        for (code in intArrayOf(
            KeyEvent.VK_A, KeyEvent.VK_B, KeyEvent.VK_C, KeyEvent.VK_D, KeyEvent.VK_E,
            KeyEvent.VK_F, KeyEvent.VK_H, KeyEvent.VK_K, KeyEvent.VK_N, KeyEvent.VK_P,
            KeyEvent.VK_R, KeyEvent.VK_U, KeyEvent.VK_V, KeyEvent.VK_W, KeyEvent.VK_Y,
        )) {
            add(code, CTRL)
        }
        add(KeyEvent.VK_W, CTRL or SHIFT)

        for (code in KeyEvent.VK_A..KeyEvent.VK_Z) {
            add(code, ALT)
            add(code, ALT or SHIFT)
        }
        add(KeyEvent.VK_SEMICOLON, ALT)
        add(KeyEvent.VK_QUOTE, ALT)
        add(KeyEvent.VK_QUOTE, ALT or SHIFT)
        add(KeyEvent.VK_QUOTEDBL, ALT)
        add(KeyEvent.VK_PERIOD, ALT)
        add(KeyEvent.VK_SLASH, ALT)
        add(KeyEvent.VK_3, ALT or SHIFT)
        for (code in KeyEvent.VK_0..KeyEvent.VK_9) add(code, ALT)

        return list.toTypedArray()
    }
}
