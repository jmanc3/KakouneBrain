package com.jmanc3.kakounebrain.input.macro

import javax.swing.KeyStroke

/**
 * Stack of keystroke frames used for macro playback (modeled after IdeaVim's KeyStack).
 * Supports nested macro playback and repeated counts without losing position in outer frames.
 */
class KakKeyStack {
    private val stack = ArrayDeque<Frame>()

    fun hasStroke(): Boolean = stack.isNotEmpty() && stack.first().hasStroke()

    fun isEmpty(): Boolean = stack.none { it.hasStroke() }

    fun feedStroke(): KeyStroke = stack.first().feed()

    fun addKeys(keyStrokes: List<KeyStroke>) {
        stack.addFirst(Frame(keyStrokes))
    }

    fun resetFirst() {
        if (stack.isNotEmpty()) {
            stack.first().resetPointer()
        }
    }

    fun removeFirst() {
        if (stack.isNotEmpty()) {
            stack.removeFirst()
        }
    }

    fun clear() {
        stack.clear()
    }

    private class Frame(
        val keys: List<KeyStroke>,
        var pointer: Int = 0,
    ) {
        fun hasStroke(): Boolean = pointer < keys.size

        fun feed(): KeyStroke {
            val key = keys[pointer]
            pointer += 1
            return key
        }

        fun resetPointer() {
            pointer = 0
        }
    }
}
