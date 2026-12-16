package com.jmanc3.kakounebrain.input.macro

import com.intellij.ide.DataManager
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUiKind
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.IdeActions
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
import java.awt.event.KeyEvent
import javax.swing.KeyStroke

class KakMacroTest : BasePlatformTestCase() {

    private var mainEditor: Editor? = null

    override fun setUp() {
        super.setUp()
        KakPluginService.getInstance().setEnabled(true)
        KakPluginService.getInstance().activate()
    }

    override fun tearDown() {
        try {
            KakInput.getInstance()?.macro?.clear()
            mainEditor?.let { EditorFactory.getInstance().releaseEditor(it) }
            mainEditor = null
        } finally {
            super.tearDown()
        }
    }

    private fun attachEditor(text: String): Editor {
        myFixture.configureByText("test.txt", text)
        val editor = EditorFactory.getInstance().createEditor(myFixture.editor.document, project, EditorKind.MAIN_EDITOR)
        mainEditor = editor
        KakPluginService.getInstance().attachEditor(editor)
        assertNotNull("Editor should be attached to KakouneBrain", editor.getUserData(KakOnFileOpen.kakStateKey))
        KakOnFileOpen.setMode(editor, State.Mode.NORMAL)
        KakInput.getInstance().macro.clear()
        return editor
    }

    private fun editorContext(editor: Editor) = SimpleDataContext.builder()
        .setParent(DataManager.getInstance().getDataContext(editor.contentComponent))
        .add(CommonDataKeys.EDITOR, editor)
        .add(CommonDataKeys.HOST_EDITOR, editor)
        .add(CommonDataKeys.PROJECT, project)
        .build()

    private fun typeChars(editor: Editor, chars: String) {
        val typedAction = TypedAction.getInstance()
        val ctx = editorContext(editor)
        for (ch in chars) {
            typedAction.actionPerformed(editor, ch, ctx)
        }
    }

    private fun performIdeAction(editor: Editor, actionId: String) {
        val action = ActionManager.getInstance().getAction(actionId)
        assertNotNull("Action not found: $actionId", action)
        val event = AnActionEvent.createEvent(action, editorContext(editor), null, "", ActionUiKind.NONE, null)
        ActionUtil.updateAction(action, event)
        ActionUtil.performAction(action, event)
    }

    private fun pressKakShortcut(editor: Editor, actionId: String, mode: State.Mode, keyCode: Int, modifiers: Int = 0) {
        val delegate = ActionManager.getInstance().getAction(actionId)
        assertNotNull("Delegate action not found: $actionId", delegate)
        val proxy = KakShortcutAction(delegate, actionId, mode)
        val keyEvent = KeyEvent(
            editor.contentComponent,
            KeyEvent.KEY_PRESSED,
            System.currentTimeMillis(),
            modifiers,
            keyCode,
            KeyEvent.CHAR_UNDEFINED,
        )
        val event = AnActionEvent.createEvent(proxy, editorContext(editor), null, "", ActionUiKind.NONE, keyEvent)
        ActionUtil.updateAction(proxy, event)
        assertTrue("Shortcut should be enabled: $actionId", event.presentation.isEnabled)
        ActionUtil.performAction(proxy, event)
    }

    fun testNormalAndInsertMacroDoesNotDoubleExecuteOrRecordToggleQ() {
        val editor = attachEditor("foo\nbar\nbaz\n")
        editor.caretModel.moveToOffset(0)

        // Record: Q (start), A (end of line + insert), "!", jk (escape), j (next line), Q (stop)
        typeChars(editor, "QA!jkjQ")

        val recorded = KakInput.getInstance().macro.recordedKeys
        assertEquals(
            listOf('A', '!', 'j', 'k', 'j').map { KeyStroke.getKeyStroke(it) },
            recorded,
        )
        assertEquals("foo!\nbar\nbaz\n", editor.document.text)

        // Replay twice: once on "bar", once on "baz"
        typeChars(editor, "qq")
        assertEquals("foo!\nbar!\nbaz!\n", editor.document.text)
    }

    fun testCapitalQInInsertModeIsRecordedAndReplayed() {
        val editor = attachEditor("a\nb\n")
        editor.caretModel.moveToOffset(0)

        typeChars(editor, "QiQjkjghQ")
        assertEquals("Qa\nb\n", editor.document.text)

        typeChars(editor, "q")
        assertEquals("Qa\nQb\n", editor.document.text)
    }

    fun testOpenLineDoesNotDoubleRecordInternalEditorEnter() {
        val editor = attachEditor("one\ntwo\n")
        editor.caretModel.moveToOffset(0)

        // 'o' internally invokes EditorEnter; it must be recorded only once as 'o', not as 'o' + VK_ENTER.
        typeChars(editor, "QoXjkjQ")

        val recorded = KakInput.getInstance().macro.recordedKeys
        assertEquals(
            listOf('o', 'X', 'j', 'k', 'j').map { KeyStroke.getKeyStroke(it) },
            recorded,
        )
        assertEquals("one\nX\ntwo\n", editor.document.text)

        typeChars(editor, "q")
        assertEquals("one\nX\ntwo\nX\n", editor.document.text)
    }

    fun testStandardEditorKeysAndEscapeShortcutRecordAndReplay() {
        val editor = attachEditor("abc\ndef\n")
        editor.caretModel.moveToOffset(0)

        // Start macro, enter insert, type "xy", Backspace (deletes 'y'), Escape via KakShortcutAction, j, gh, stop
        typeChars(editor, "Qixy")
        performIdeAction(editor, IdeActions.ACTION_EDITOR_BACKSPACE)
        pressKakShortcut(editor, KeyboardBindings.KakAction.ESCAPE_INSERT_MODE, State.Mode.INSERT, KeyEvent.VK_ESCAPE)
        typeChars(editor, "jghQ")

        assertEquals("xabc\ndef\n", editor.document.text)
        assertEquals(
            listOf(
                KeyStroke.getKeyStroke('i'),
                KeyStroke.getKeyStroke('x'),
                KeyStroke.getKeyStroke('y'),
                KeyStroke.getKeyStroke(KeyEvent.VK_BACK_SPACE, 0),
                KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0),
                KeyStroke.getKeyStroke('j'),
                KeyStroke.getKeyStroke('g'),
                KeyStroke.getKeyStroke('h'),
            ),
            KakInput.getInstance().macro.recordedKeys,
        )

        typeChars(editor, "q")
        assertEquals("xabc\nxdef\n", editor.document.text)
    }

    fun testPendingMenuFindCommandRecordsAndReplays() {
        val editor = attachEditor("a=1\nb=2\n")
        editor.caretModel.moveToOffset(0)

        // Start macro, f= (find '='), c (cut '=' and insert), ':', jk (escape), j, g, h (line start), Q
        typeChars(editor, "Qf=c:jkjghQ")
        assertEquals("a:1\nb=2\n", editor.document.text)

        typeChars(editor, "q")
        assertEquals("a:1\nb:2\n", editor.document.text)
    }

    fun testKeyStackCountPlayback() {
        val editor = attachEditor("1\n2\n3\n")
        editor.caretModel.moveToOffset(0)

        typeChars(editor, "Qi-jkjghQ")
        assertEquals("-1\n2\n3\n", editor.document.text)

        // Replay with count = 2 directly via KakMacro
        assertTrue(KakInput.getInstance().macro.playback(editor, editorContext(editor), 2))
        assertEquals("-1\n-2\n-3\n", editor.document.text)
    }
}
