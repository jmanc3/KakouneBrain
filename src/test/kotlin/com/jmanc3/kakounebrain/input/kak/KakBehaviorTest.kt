package com.jmanc3.kakounebrain.input.kak

import com.intellij.ide.DataManager
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUiKind
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.EditorKind
import com.intellij.openapi.editor.actionSystem.TypedAction
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.jmanc3.kakounebrain.KakOnFileOpen
import com.jmanc3.kakounebrain.KakPluginService
import com.jmanc3.kakounebrain.KakShortcutAction
import com.jmanc3.kakounebrain.KeyboardBindings
import com.jmanc3.kakounebrain.input.KakInput
import com.jmanc3.kakounebrain.input.implementation.other.State
import java.awt.event.InputEvent
import java.awt.event.KeyEvent

/**
 * End-to-end modal behavior tests driven purely through IntelliJ's Editor, TypedAction, and
 * KakShortcutAction (zero external Kakoune dependency).
 */
class KakBehaviorTest : BasePlatformTestCase() {

    private val openedEditors = mutableListOf<Editor>()

    private val ALT = InputEvent.ALT_DOWN_MASK
    private val CTRL = InputEvent.CTRL_DOWN_MASK
    private val SHIFT = InputEvent.SHIFT_DOWN_MASK

    override fun setUp() {
        super.setUp()
        KakPluginService.getInstance().setEnabled(true)
        KakPluginService.getInstance().activate()
    }

    override fun tearDown() {
        try {
            KakInput.getInstance()?.macro?.clear()
            KakInput.getInstance()?.registers?.clear()
            openedEditors.forEach { if (!it.isDisposed) EditorFactory.getInstance().releaseEditor(it) }
            openedEditors.clear()
        } finally {
            super.tearDown()
        }
    }

    private fun attach(text: String, offset: Int = 0): Editor {
        myFixture.configureByText("test.txt", text)
        val editor = EditorFactory.getInstance().createEditor(myFixture.editor.document, project, EditorKind.MAIN_EDITOR)
        openedEditors.add(editor)
        KakPluginService.getInstance().attachEditor(editor)
        KakOnFileOpen.setMode(editor, State.Mode.NORMAL)
        KakInput.getInstance().macro.clear()
        KakInput.getInstance().registers.clear()
        editor.caretModel.moveToOffset(offset)
        editor.selectionModel.removeSelection()
        stateOf(editor).kak.invalidateSelectionCache()
        return editor
    }

    private fun stateOf(editor: Editor): State = editor.getUserData(KakOnFileOpen.kakStateKey)!!

    private fun ctx(editor: Editor) = SimpleDataContext.builder()
        .setParent(DataManager.getInstance().getDataContext(editor.contentComponent))
        .add(CommonDataKeys.EDITOR, editor)
        .add(CommonDataKeys.HOST_EDITOR, editor)
        .add(CommonDataKeys.PROJECT, project)
        .build()

    private fun type(editor: Editor, chars: String) {
        val typed = TypedAction.getInstance()
        val c = ctx(editor)
        for (ch in chars) typed.actionPerformed(editor, ch, c)
    }

    private fun key(editor: Editor, keyCode: Int, modifiers: Int = 0) {
        val input = KakInput.getInstance()!!
        val st = stateOf(editor)
        val pending = input.hasPendingMenu(editor)
        val actionId = when {
            !pending && st.mode == State.Mode.INSERT && keyCode == KeyEvent.VK_ESCAPE && modifiers == 0 ->
                KeyboardBindings.KakAction.ESCAPE_INSERT_MODE
            else -> KeyboardBindings.KakAction.DISPATCH_KEY
        }
        val mode = if (pending) null else st.mode
        val delegate = ActionManager.getInstance().getAction(actionId)!!
        val proxy = KakShortcutAction(delegate, actionId, mode, pending)
        val event = KeyEvent(
            editor.contentComponent,
            KeyEvent.KEY_PRESSED,
            System.currentTimeMillis(),
            modifiers,
            keyCode,
            KeyEvent.CHAR_UNDEFINED,
        )
        val anEvent = AnActionEvent.createEvent(proxy, ctx(editor), null, "", ActionUiKind.NONE, event)
        ActionUtil.updateAction(proxy, anEvent)
        assertTrue("Expected shortcut enabled: code=$keyCode mods=$modifiers pending=$pending mode=${st.mode}", anEvent.presentation.isEnabled)
        ActionUtil.performAction(proxy, anEvent)
    }

    private fun esc(editor: Editor) = key(editor, KeyEvent.VK_ESCAPE)
    private fun ret(editor: Editor) = key(editor, KeyEvent.VK_ENTER)
    private fun bs(editor: Editor) = key(editor, KeyEvent.VK_BACK_SPACE)

    private fun selectedTexts(editor: Editor): List<String> {
        val buf = KakEditorBridge.buffer(editor)
        val list = KakEditorBridge.readSelections(editor, stateOf(editor))
        return list.selections.map { buf.slice(it) }
    }

    private fun selList(editor: Editor): KakSelectionList =
        KakEditorBridge.readSelections(editor, stateOf(editor))

    private fun setSels(editor: Editor, vararg pairs: Pair<Int, Int>, main: Int = pairs.lastIndex) {
        val sels = pairs.map { KakSelection(it.first, it.second) }
        KakEditorBridge.writeSelections(editor, stateOf(editor), KakSelectionList(sels, main), recordHistory = false, scroll = false)
    }

    // ---- s, S, <a-s>, <a-S>, <a-k>, <a-K>, incsearch ----

    fun testSelectRegexBasicAndReplace() {
        val ed = attach("foo bar foo baz foo\n")
        type(ed, "%sfoo")
        // Live incsearch preview should already show all 3 matches.
        assertEquals(listOf("foo", "foo", "foo"), selectedTexts(ed))
        ret(ed)
        assertFalse(KakInput.getInstance().hasPendingMenu(ed))
        assertEquals(listOf("foo", "foo", "foo"), selectedTexts(ed))
        type(ed, "cqux")
        esc(ed)
        assertEquals("qux bar qux baz qux\n", ed.document.text)
    }

    fun testSelectRegexAbortRestoresSelectionsAndSearchRegister() {
        val ed = attach("alpha beta alpha\n")
        type(ed, "%salpha")
        ret(ed)
        assertEquals(listOf("alpha", "alpha"), selectedTexts(ed))
        assertEquals(listOf("alpha"), KakInput.getInstance().registers.get('/', KakEditorBridge.registerContext(ed, stateOf(ed))))

        // Start a new s prompt, preview 'beta', then abort with Escape.
        type(ed, "%sbeta")
        assertEquals(listOf("beta"), selectedTexts(ed))
        esc(ed)
        assertEquals(listOf("alpha beta alpha\n"), selectedTexts(ed))
        assertEquals(listOf("alpha"), KakInput.getInstance().registers.get('/', KakEditorBridge.registerContext(ed, stateOf(ed))))

        // Backspace on empty prompt also aborts.
        type(ed, "s")
        assertTrue(KakInput.getInstance().hasPendingMenu(ed))
        bs(ed)
        assertFalse(KakInput.getInstance().hasPendingMenu(ed))
        assertEquals(listOf("alpha beta alpha\n"), selectedTexts(ed))
    }

    fun testSelectRegexEmptyReusesSlashRegisterAndCaptureCount() {
        val ed = attach("a=1 b=22 c=333\n")
        type(ed, "%1s(\\w+)=(\\d+)")
        ret(ed)
        assertEquals(listOf("a", "b", "c"), selectedTexts(ed))

        // Capture register 2 should hold the numbers.
        type(ed, "\"2R")
        assertEquals("1=1 22=22 333=333\n", ed.document.text)

        // Reuse last regex in '/' with empty <ret> on second capture.
        type(ed, "%2s")
        ret(ed)
        assertEquals(listOf("1", "22", "333"), selectedTexts(ed))
    }

    fun testSelectRegexInvalidDoesNotCrashAndSingleCharScope() {
        val ed = attach("foo bar\n")
        // Single-char cursor 'f': sfoo finds nothing because 's' searches inside current selection.
        type(ed, "sfoo")
        ret(ed)
        assertEquals(listOf("f"), selectedTexts(ed))
        assertEquals("nothing selected", stateOf(ed).kak.statusMessage)

        type(ed, "%s[invalid")
        assertTrue(stateOf(ed).kak.activePrompt!!.isError)
        ret(ed)
        assertEquals(listOf("foo bar\n"), selectedTexts(ed))
        assertTrue(stateOf(ed).kak.statusIsError)
    }

    fun testSplitRegexAndAtBeginAndCapture() {
        val ed = attach("foo bar baz\n")
        setSels(ed, 0 to 10) // "foo bar baz"
        type(ed, "S ")
        ret(ed)
        assertEquals(listOf("foo", "bar", "baz"), selectedTexts(ed))

        type(ed, "%S\\w+")
        ret(ed)
        assertEquals(listOf(" ", " ", "\n"), selectedTexts(ed))
    }

    fun testSplitLinesAndBoundaries() {
        val ed = attach("aa\nbb\ncc\ndd\n")
        type(ed, "%")
        key(ed, KeyEvent.VK_S, ALT)
        assertEquals(listOf("aa\n", "bb\n", "cc\n", "dd\n"), selectedTexts(ed))

        type(ed, "%2")
        key(ed, KeyEvent.VK_S, ALT)
        assertEquals(listOf("aa\nbb\n", "cc\ndd\n"), selectedTexts(ed))

        setSels(ed, 0 to 1, 3 to 4)
        key(ed, KeyEvent.VK_S, ALT or SHIFT)
        assertEquals(listOf("a", "a", "b", "b"), selectedTexts(ed))
    }

    fun testKeepMatchingAndNotMatching() {
        val ed = attach("foo\nbar\nfoobar\nbaz\n")
        type(ed, "%")
        key(ed, KeyEvent.VK_S, ALT)
        key(ed, KeyEvent.VK_K, ALT)
        type(ed, "foo")
        ret(ed)
        assertEquals(listOf("foo\n", "foobar\n"), selectedTexts(ed))

        key(ed, KeyEvent.VK_K, ALT or SHIFT)
        type(ed, "bar")
        ret(ed)
        assertEquals(listOf("foo\n"), selectedTexts(ed))
    }

    // ---- Basic motions, counts, line selection, direction, arrows ----

    fun testMotionsCountsStickyColumnAndLineSelection() {
        val ed = attach("abcdef\nxy\n123456\n")
        type(ed, "4l")
        assertEquals(listOf("e"), selectedTexts(ed))
        type(ed, "j")
        assertEquals(listOf("y"), selectedTexts(ed)) // avoids EOL
        type(ed, "j")
        assertEquals(listOf("5"), selectedTexts(ed)) // remembers col 4

        // Backspace trims count digit without editing buffer.
        type(ed, "12")
        bs(ed)
        type(ed, "k")
        assertEquals(listOf("y"), selectedTexts(ed))
        assertEquals("abcdef\nxy\n123456\n", ed.document.text)

        // l crosses newline.
        type(ed, "2l")
        assertEquals(listOf("1"), selectedTexts(ed))

        // x selects full line including newline; J extends full lines because target == MAX_COLUMN.
        type(ed, "ggxJ")
        assertEquals(listOf("abcdef\nxy\n"), selectedTexts(ed))

        // <a-x> trims partial lines.
        setSels(ed, 2 to 11) // "cdef\nxy\n12"
        key(ed, KeyEvent.VK_X, ALT)
        assertEquals(listOf("xy\n"), selectedTexts(ed))
    }

    fun testSemicolonFlipEnsureForwardAndEscapeInNormal() {
        val ed = attach("abcdef\n")
        setSels(ed, 1 to 4) // "bcde", cursor on 'e'
        // Escape in Normal mode does NOT destroy selection.
        esc(ed)
        assertEquals(listOf("bcde"), selectedTexts(ed))

        // <a-;> flips cursor to 'b'.
        key(ed, KeyEvent.VK_SEMICOLON, ALT)
        assertEquals(KakSelection(4, 1), selList(ed).main)

        // <a-:> restores forward direction.
        key(ed, KeyEvent.VK_SEMICOLON, ALT or SHIFT)
        assertEquals(KakSelection(1, 4), selList(ed).main)

        // ; reduces selection to cursor ('e').
        type(ed, ";")
        assertEquals(KakSelection(4, 4), selList(ed).main)
    }

    fun testWordAndBigWordMotions() {
        val ed = attach("foo.bar baz_1 qux\n")
        type(ed, "w")
        assertEquals(listOf("foo"), selectedTexts(ed))
        type(ed, "w")
        assertEquals(listOf("."), selectedTexts(ed))
        type(ed, "w")
        assertEquals(listOf("bar "), selectedTexts(ed))
        type(ed, "b")
        assertEquals(listOf("bar"), selectedTexts(ed))
        assertEquals(6 to 4, selList(ed).main.anchor to selList(ed).main.cursor)

        type(ed, "gh")
        key(ed, KeyEvent.VK_W, ALT)
        assertEquals(listOf("foo.bar "), selectedTexts(ed))
        key(ed, KeyEvent.VK_E, ALT)
        assertEquals(listOf("baz_1"), selectedTexts(ed))
        key(ed, KeyEvent.VK_E, ALT or SHIFT)
        assertEquals(listOf("baz_1 qux"), selectedTexts(ed))
    }

    fun testFindCharAndRepeatLastSelect() {
        val ed = attach("a=b=c=d\n")
        type(ed, "f=")
        assertEquals(listOf("a="), selectedTexts(ed))
        key(ed, KeyEvent.VK_PERIOD, ALT)
        assertEquals(listOf("=b="), selectedTexts(ed))
        type(ed, "F=")
        assertEquals(listOf("=b=c="), selectedTexts(ed))

        type(ed, "ght=")
        assertEquals(listOf("a"), selectedTexts(ed))
        type(ed, "2f=")
        assertEquals(listOf("a=b="), selectedTexts(ed))
        key(ed, KeyEvent.VK_F, ALT)
        type(ed, "a")
        assertEquals(listOf("a=b="), selectedTexts(ed))
        assertEquals(0, selList(ed).main.cursor)
    }

    fun testMatchingPairsAndLineBeginEnd() {
        val ed = attach("  (a [b] c)  \n")
        type(ed, "m")
        assertEquals(listOf("(a [b] c)"), selectedTexts(ed))
        type(ed, "m")
        assertEquals(listOf("(a [b] c)"), selectedTexts(ed))
        assertEquals(2, selList(ed).main.cursor)

        key(ed, KeyEvent.VK_L, ALT)
        assertEquals(listOf("(a [b] c)  "), selectedTexts(ed))
        key(ed, KeyEvent.VK_H, ALT)
        assertEquals(listOf("  (a [b] c)  "), selectedTexts(ed))
        assertEquals(0, selList(ed).main.cursor)
    }

    // ---- Search /, ?, <a-/>, n, N, <a-n>, <a-N>, *, <a-*> ----

    fun testSearchStarAndNextAppend() {
        val ed = attach("foo foobar foo bar\n")
        setSels(ed, 0 to 2) // "foo"
        type(ed, "*")
        assertEquals(listOf("\\bfoo\\b"), KakInput.getInstance().registers.get('/', KakEditorBridge.registerContext(ed, stateOf(ed))))

        type(ed, "n")
        assertEquals(11 to 13, selList(ed).main.anchor to selList(ed).main.cursor) // skips "foobar"
        assertEquals(listOf("foo"), selList(ed).main.captures)
        type(ed, "n")
        assertEquals(0 to 2, selList(ed).main.anchor to selList(ed).main.cursor) // wraps
        assertTrue(stateOf(ed).kak.statusMessage!!.contains("wrapped"))

        // Verbatim <a-*> matches inside "foobar".
        key(ed, KeyEvent.VK_8, ALT or SHIFT)
        type(ed, "N")
        assertEquals(2, selList(ed).size)
        assertEquals(4 to 6, selList(ed).main.anchor to selList(ed).main.cursor)

        // Reverse search <a-/>
        type(ed, ",ge")
        key(ed, KeyEvent.VK_SLASH, ALT)
        type(ed, "foo")
        ret(ed)
        assertEquals(11 to 13, selList(ed).main.anchor to selList(ed).main.cursor)

        // Extend search ?
        type(ed, "gh?bar")
        ret(ed)
        assertEquals(listOf("foo foobar"), selectedTexts(ed))
    }

    // ---- Insert mode entry, anchor preservation, repeat '.', <a-;> one-shot, no jk ----

    fun testInsertAppendAndLiteralJkAndCtrlC() {
        val ed = attach("foo bar\n")
        setSels(ed, 4 to 6) // "bar"
        type(ed, "ixy")
        esc(ed)
        assertEquals("foo xybar\n", ed.document.text)
        // Kakoune 'i' preserves "bar" selected backward with cursor on 'b'.
        assertEquals(listOf("bar"), selectedTexts(ed))
        assertEquals(6, selList(ed).main.cursor)

        // 'a' appends after selection, restores cursor back 1, selects "bar!"
        type(ed, "a!")
        key(ed, KeyEvent.VK_C, CTRL) // Ctrl+C exits insert mode
        assertEquals(State.Mode.NORMAL, stateOf(ed).mode)
        assertEquals("foo xybar!\n", ed.document.text)
        assertEquals(listOf("bar!"), selectedTexts(ed))

        // '.' repeats last insert ('a!') on "foo".
        type(ed, "ghw;h.")
        assertEquals("foo! xybar!\n", ed.document.text)

        // 'jk' dismisses Insert mode (removing 'j'), and '.' repeats without the stray 'j'.
        type(ed, "ghi!jk")
        assertEquals(State.Mode.NORMAL, stateOf(ed).mode)
        assertEquals("!foo! xybar!\n", ed.document.text)
        type(ed, ".")
        assertEquals("!!foo! xybar!\n", ed.document.text)
    }

    fun testOneShotNormalFromInsertAndInsertRegister() {
        val ed = attach("hello world\n")
        setSels(ed, 6 to 10) // "world"
        type(ed, "\"ay")
        type(ed, "gh")
        type(ed, "i")
        key(ed, KeyEvent.VK_R, CTRL)
        type(ed, "a")
        type(ed, " ")
        // One-shot <a-;> l moves right by 1 and returns to insert mode.
        key(ed, KeyEvent.VK_SEMICOLON, ALT)
        type(ed, "l")
        assertEquals(State.Mode.INSERT, stateOf(ed).mode)
        type(ed, "_")
        esc(ed)
        assertEquals("world h_ello world\n", ed.document.text)
    }

    fun testOpenLineCountAndAltOpenAndIA() {
        val ed = attach("  hi\n")
        type(ed, "I>")
        esc(ed)
        type(ed, "A<")
        esc(ed)
        assertEquals("  >hi<\n", ed.document.text)

        type(ed, "2oX")
        esc(ed)
        assertEquals("  >hi<\n  X\n  X\n", ed.document.text)

        type(ed, "gg")
        key(ed, KeyEvent.VK_O, ALT)
        key(ed, KeyEvent.VK_O, ALT or SHIFT)
        assertEquals("\n  >hi<\n\n  X\n  X\n", ed.document.text)
        assertEquals(State.Mode.NORMAL, stateOf(ed).mode)
    }

    fun testOpenLineAutoIndentTrimAndBackslashBypass() {
        // 'o' preserves indentation on indented lines.
        val ed = attach("    foo\n", 4)
        type(ed, "obar")
        esc(ed)
        assertEquals("    foo\n    bar\n", ed.document.text)

        // 'o' followed immediately by Escape or 'jk' trims the untouched auto-inserted whitespace.
        type(ed, "o")
        assertEquals(State.Mode.INSERT, stateOf(ed).mode)
        assertEquals("    foo\n    bar\n    \n", ed.document.text)
        esc(ed)
        assertEquals("    foo\n    bar\n\n", ed.document.text)

        type(ed, "kojk")
        assertEquals(State.Mode.NORMAL, stateOf(ed).mode)
        assertEquals("    foo\n    bar\n\n\n", ed.document.text)

        // '\o' skips auto-indent.
        type(ed, "gg\\oraw")
        esc(ed)
        assertEquals("    foo\nraw\n    bar\n\n\n", ed.document.text)

        // 'O' above line 0 preserves indentation, and '\O' skips it.
        val ed2 = attach("    top\n", 4)
        type(ed2, "Oabove")
        esc(ed2)
        assertEquals("    above\n    top\n", ed2.document.text)

        type(ed2, "2O#")
        esc(ed2)
        assertEquals("    #\n    #\n    above\n    top\n", ed2.document.text)

        // '2O' leaves both opened lines selected (main on the second); ',' keeps only main.
        type(ed2, ",\\Oflat")
        esc(ed2)
        assertEquals("    #\nflat\n    #\n    above\n    top\n", ed2.document.text)

        // Multi-selection 'o' and '2o' across different indent levels (verifies offset snapshotting).
        val ed3 = attach("  a\n      b\n")
        setSels(ed3, 2 to 2, 10 to 10)
        type(ed3, "ox")
        esc(ed3)
        assertEquals("  a\n  x\n      b\n      x\n", ed3.document.text)

        val ed4 = attach("  a\n      b\n")
        setSels(ed4, 2 to 2, 10 to 10)
        type(ed4, "2ox")
        esc(ed4)
        assertEquals("  a\n  x\n  x\n      b\n      x\n      x\n", ed4.document.text)

        // Multi-selection 'O' where line 0 and a post-blank line both trigger indent fallback.
        val ed5 = attach("  a\n\n      b\n")
        setSels(ed5, 2 to 2, 11 to 11)
        type(ed5, "Oy")
        esc(ed5)
        assertEquals("  y\n  a\n\n      y\n      b\n", ed5.document.text)

        // 'o' on an indented line at EOF without a trailing newline preserves indentation.
        val ed6 = attach("    eof", 4)
        type(ed6, "onext")
        esc(ed6)
        assertEquals("    eof\n    next", ed6.document.text)
    }

    fun testJkDismissChordMultiCaretGuardsAndLiteralInsert() {
        // Multi-caret jk exits and removes 'j' at every caret.
        val ed = attach("foo 1 foo 2\n")
        type(ed, "%sfoo")
        ret(ed)
        type(ed, "cbarjk")
        assertEquals(State.Mode.NORMAL, stateOf(ed).mode)
        assertEquals("bar 1 bar 2\n", ed.document.text)

        // Non-adjacent j ... k (separated by caret move) does NOT dismiss.
        val ed2 = attach("ab\n", 0)
        type(ed2, "ij")
        ed2.caretModel.moveToOffset(0)
        type(ed2, "k")
        assertEquals(State.Mode.INSERT, stateOf(ed2).mode)
        assertEquals("kjab\n", ed2.document.text)

        // Raw insert j<c-v>k inserts literal "jk".
        val ed3 = attach("\n", 0)
        type(ed3, "ij")
        key(ed3, KeyEvent.VK_V, CTRL)
        type(ed3, "k")
        assertEquals(State.Mode.INSERT, stateOf(ed3).mode)
        esc(ed3)
        assertEquals("jk\n", ed3.document.text)

        // 'ijk' and 'ajk' keep the selection untouched.
        val ed4 = attach("hello\n")
        setSels(ed4, 1 to 3) // "ell"
        type(ed4, "ijk")
        assertEquals("hello\n", ed4.document.text)
        assertEquals(listOf("ell"), selectedTexts(ed4))
        type(ed4, "ajk")
        assertEquals("hello\n", ed4.document.text)
        assertEquals(listOf("ell"), selectedTexts(ed4))
    }

    fun testDeindentWhitespaceOnlyLineAndEmptyPasteAndShiftEnter() {
        // Regression: '<' on a whitespace-only line matching indentWidth must not double-delete next line.
        val ed = attach("    \nnext\n", 0)
        type(ed, "<")
        assertEquals("\nnext\n", ed.document.text)

        // Also at EOF without trailing newline.
        val edEof = attach("    ", 0)
        type(edEof, "<")
        assertEquals("", edEof.document.text)

        // Empty '"' register paste is a no-op that preserves selection.
        val ed2 = attach("hello\n")
        setSels(ed2, 1 to 3)
        type(ed2, "p")
        assertEquals(listOf("ell"), selectedTexts(ed2))
        type(ed2, "P")
        assertEquals(listOf("ell"), selectedTexts(ed2))

        // Shift+Enter in Normal mode does not mutate the buffer.
        key(ed2, KeyEvent.VK_ENTER, SHIFT)
        assertEquals("hello\n", ed2.document.text)
        assertEquals(State.Mode.NORMAL, stateOf(ed2).mode)
    }

    fun testInsertUndoGroupingAndSelectionUndoAfterInsert() {
        val ed = attach("foo bar\n")
        setSels(ed, 0 to 2) // "foo"
        type(ed, "cqux")
        esc(ed)
        assertEquals("qux bar\n", ed.document.text)

        // Single 'u' reverts both 'c' deletion and typed "qux" (even after moving away), and 'U' redoes it.
        type(ed, "lu")
        assertEquals("foo bar\n", ed.document.text)
        type(ed, "U")
        assertEquals("qux bar\n", ed.document.text)
        type(ed, "u")
        assertEquals("foo bar\n", ed.document.text)

        // Extra 'U'/'u' when redo is unavailable must not throw.
        type(ed, "U")
        type(ed, "U")
        assertEquals("qux bar\n", ed.document.text)
        type(ed, "u")
        assertEquals("foo bar\n", ed.document.text)

        // 'o' + typing + <esc> also undoes in a single 'u'.
        type(ed, "gho")
        type(ed, "second")
        esc(ed)
        assertEquals("foo bar\nsecond\n", ed.document.text)
        type(ed, "u")
        assertEquals("foo bar\n", ed.document.text)

        // Counted '2p' undoes in a single 'u'.
        setSels(ed, 0 to 2) // "foo"
        type(ed, "y2p")
        assertEquals("foofoofoo bar\n", ed.document.text)
        type(ed, "u")
        assertEquals("foo bar\n", ed.document.text)

        // '<c-u>' splits an insert session's undo group.
        type(ed, "ghiAA")
        key(ed, KeyEvent.VK_U, CTRL)
        type(ed, "BB")
        esc(ed)
        assertEquals("AABBfoo bar\n", ed.document.text)
        type(ed, "u")
        assertEquals("AAfoo bar\n", ed.document.text)
        type(ed, "u")
        assertEquals("foo bar\n", ed.document.text)

        // '<a-u>' after 'o' restores pre-insert selection.
        setSels(ed, 4 to 6) // "bar"
        type(ed, "oZ")
        esc(ed)
        assertEquals(listOf("\n"), selectedTexts(ed))
        key(ed, KeyEvent.VK_U, ALT)
        assertEquals(listOf("bar"), selectedTexts(ed))

        // 'o' + 'jk' (with auto-indent + exit-time trim) undoes in a single 'u'.
        val edIndent = attach("    foo\n", 4)
        type(edIndent, "ojk")
        assertEquals("    foo\n\n", edIndent.document.text)
        type(edIndent, "u")
        assertEquals("    foo\n", edIndent.document.text)
    }

    // ---- Delete, change, replace char, yank/paste, R, <a-p>, <a-R> ----

    fun testDeleteChangeBlackholeAndReplaceChar() {
        val ed = attach("foo bar baz\n")
        setSels(ed, 0 to 2)
        type(ed, "d")
        assertEquals(" bar baz\n", ed.document.text)

        // <a-d> deletes without overwriting '"' register.
        setSels(ed, 1 to 3) // "bar"
        key(ed, KeyEvent.VK_D, ALT)
        assertEquals("  baz\n", ed.document.text)
        type(ed, "p")
        assertEquals("  foobaz\n", ed.document.text)
        assertEquals(listOf("foo"), selectedTexts(ed))

        // r replaces every char in selection.
        type(ed, "r*")
        assertEquals("  ***baz\n", ed.document.text)
        assertEquals(listOf("***"), selectedTexts(ed))

        // Change on last char of file without trailing newline.
        val ed2 = attach("abc", 2)
        type(ed2, "cZ")
        esc(ed2)
        assertEquals("abZ", ed2.document.text)
    }

    fun testPasteLinewiseAndMultiSelectionAndPasteAll() {
        val ed = attach("one\ntwo\n")
        type(ed, "xdp")
        assertEquals("two\none\n", ed.document.text)
        assertEquals(listOf("one\n"), selectedTexts(ed))
        type(ed, "P")
        assertEquals("two\none\none\n", ed.document.text)

        val ed2 = attach("-foo-bar-baz-\n")
        setSels(ed2, 1 to 3, 5 to 7, 9 to 11)
        type(ed2, "y")
        key(ed2, KeyEvent.VK_P, ALT)
        assertEquals("-foofoobarbaz-barfoobarbaz-bazfoobarbaz-\n", ed2.document.text)
        assertEquals(9, selList(ed2).size)
    }

    // ---- Case, indent, join, align, copy indent, tabs, trim, rotate, duplicate, copy-lines ----

    fun testCaseIndentJoinAlignTrimRotateAndMultiSel() {
        val ed = attach("AbC\n")
        setSels(ed, 0 to 2)
        type(ed, "`")
        assertEquals("abc\n", ed.document.text)
        type(ed, "~")
        assertEquals("ABC\n", ed.document.text)
        key(ed, KeyEvent.VK_BACK_QUOTE, ALT)
        assertEquals("abc\n", ed.document.text)

        val ed2 = attach("a\n\nb\n")
        type(ed2, "%>")
        assertEquals("    a\n\n    b\n", ed2.document.text)
        type(ed2, "%<")
        assertEquals("a\n\nb\n", ed2.document.text)
        type(ed2, "%")
        key(ed2, KeyEvent.VK_PERIOD, ALT or SHIFT) // <a->>
        assertEquals("    a\n    \n    b\n", ed2.document.text)

        // Join lines
        val ed3 = attach("a\n  b\n    c\n")
        type(ed3, "xJ")
        key(ed3, KeyEvent.VK_J, ALT or SHIFT)
        assertEquals("a b\n    c\n", ed3.document.text)
        assertEquals(listOf(" "), selectedTexts(ed3))

        // Align & trim & rotate content
        val ed4 = attach("a=1\nlong=2\n")
        type(ed4, "%s=")
        ret(ed4)
        type(ed4, "&")
        assertEquals("a   =1\nlong=2\n", ed4.document.text)

        val ed5 = attach("  foo  \n")
        setSels(ed5, 0 to 6)
        type(ed5, "_")
        assertEquals(listOf("foo"), selectedTexts(ed5))

        val ed6 = attach("one two three\n")
        type(ed6, "%s\\w+")
        ret(ed6)
        key(ed6, KeyEvent.VK_0, ALT or SHIFT) // <a-)>
        assertEquals("three one two\n", ed6.document.text)

        // Rotate main, keep (,), remove (<a-,>), C, <a-C>
        val ed7 = attach("aa\nbb\ncc\n")
        type(ed7, "2C")
        assertEquals(listOf("a", "b", "c"), selectedTexts(ed7))
        assertEquals(2, selList(ed7).mainIndex)
        type(ed7, ")")
        assertEquals(0, selList(ed7).mainIndex)
        type(ed7, "(")
        assertEquals(2, selList(ed7).mainIndex)
        key(ed7, KeyEvent.VK_COMMA, ALT)
        assertEquals(listOf("a", "b"), selectedTexts(ed7))
        type(ed7, "1,")
        assertEquals(listOf("a"), selectedTexts(ed7))
        assertEquals(0, selList(ed7).main.cursor)
    }

    fun testMergeConsecutiveAndDuplicate() {
        val ed = attach("abcd\n")
        setSels(ed, 0 to 1, 2 to 3)
        key(ed, KeyEvent.VK_MINUS, ALT or SHIFT) // <a-_>
        assertEquals(listOf("abcd"), selectedTexts(ed))

        setSels(ed, 0 to 0)
        type(ed, "+")
        assertEquals(2, selList(ed).size)
        key(ed, KeyEvent.VK_EQUALS, ALT or SHIFT) // <a-+>
        assertEquals(1, selList(ed).size)
    }

    // ---- Objects, marks, selection undo, jump list, goto, view, prompt editing, shell, ex ----

    fun testTextObjectsIncludingNestedAndCustom() {
        val ed = attach("{foo (bar baz) \"hi\"}\n", 7) // on 'a' of "bar"
        key(ed, KeyEvent.VK_I, ALT)
        type(ed, "w")
        assertEquals(listOf("bar"), selectedTexts(ed))

        key(ed, KeyEvent.VK_A, ALT)
        type(ed, "b")
        assertEquals(listOf("(bar baz)"), selectedTexts(ed))

        key(ed, KeyEvent.VK_I, ALT)
        type(ed, "B")
        assertEquals(listOf("foo (bar baz) \"hi\""), selectedTexts(ed))

        type(ed, "%")
        key(ed, KeyEvent.VK_I, ALT or SHIFT) // <a-I>
        type(ed, "b")
        assertEquals(listOf("bar baz"), selectedTexts(ed))

        // Custom object <a-i>c
        val ed2 = attach("begin hello end\n", 8)
        key(ed2, KeyEvent.VK_I, ALT)
        type(ed2, "cbegin,end")
        ret(ed2)
        assertEquals(listOf(" hello "), selectedTexts(ed2))
    }

    fun testMarksAndCombineAndSelectionUndoAndJumpList() {
        val ed = attach("aaa bbb ccc\n")
        setSels(ed, 0 to 2) // "aaa"
        type(ed, "Z")
        setSels(ed, 8 to 10) // "ccc"
        key(ed, KeyEvent.VK_Z, ALT)
        type(ed, "a") // append
        assertEquals(listOf("aaa", "ccc"), selectedTexts(ed))

        // Selection undo <a-u> and redo <a-U>
        key(ed, KeyEvent.VK_U, ALT)
        assertEquals(listOf("ccc"), selectedTexts(ed))
        key(ed, KeyEvent.VK_U, ALT or SHIFT)
        assertEquals(listOf("aaa", "ccc"), selectedTexts(ed))

        // Jump list: <c-s>, gg, <c-o>, <c-i>
        type(ed, "z")
        assertEquals(listOf("aaa"), selectedTexts(ed))
        type(ed, "ge")
        assertEquals(11, selList(ed).main.cursor)
        key(ed, KeyEvent.VK_O, CTRL)
        assertEquals(listOf("aaa"), selectedTexts(ed))
        key(ed, KeyEvent.VK_I, CTRL)
        assertEquals(11, selList(ed).main.cursor)
    }

    fun testGotoAndLockedViewAndExCommandAndShellPipe() {
        val ed = attach("l1\n  l2\nl3\n")
        type(ed, "2g")
        assertEquals(3, selList(ed).main.cursor)
        type(ed, "gi")
        assertEquals(5, selList(ed).main.cursor)
        type(ed, "gl")
        assertEquals(6, selList(ed).main.cursor)
        type(ed, "Gh")
        assertEquals(KakSelection(6, 3), selList(ed).main)

        // Locked view mode stays open until Escape.
        type(ed, "Vj")
        assertTrue(KakInput.getInstance().hasPendingMenu(ed))
        esc(ed)
        assertFalse(KakInput.getInstance().hasPendingMenu(ed))

        // Ex command :echo and :reg
        type(ed, ":echo hello")
        ret(ed)
        assertEquals("hello", stateOf(ed).kak.statusMessage)

        type(ed, ":reg b world")
        ret(ed)
        assertEquals(listOf("world"), KakInput.getInstance().registers.get('b', KakEditorBridge.registerContext(ed, stateOf(ed))))

        // Shell pipe '|' (uses system /bin/sh, no kakoune binary).
        setSels(ed, 0 to 1) // "l1"
        type(ed, "|tr a-z A-Z")
        ret(ed)
        assertEquals("L1\n  l2\nl3\n", ed.document.text)

        // Shell keep '$'
        val ed2 = attach("10\n2\n30\n")
        type(ed2, "%s\\d+")
        ret(ed2)
        type(ed2, "\$grep 0")
        ret(ed2)
        assertEquals(listOf("10", "30"), selectedTexts(ed2))
    }

    fun testEmptyBufferAndDynamicRegistersAndLifecycle() {
        val ed = attach("")
        type(ed, "hjkli")
        type(ed, "hi")
        esc(ed)
        assertEquals("hi", ed.document.text)

        val ed2 = attach("a b c\n")
        type(ed2, "%s\\w+")
        ret(ed2)
        type(ed2, "\"#R")
        assertEquals("1 2 3\n", ed2.document.text)

        // Disable and re-enable cleanly without leaking state.
        val service = KakPluginService.getInstance()
        service.setEnabled(false)
        assertNull(ed2.getUserData(KakOnFileOpen.kakStateKey))
        service.setEnabled(true)
        assertNotNull(ed2.getUserData(KakOnFileOpen.kakStateKey))
    }
}
