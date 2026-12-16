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
            KakInput.getInstance()?.registers?.clear()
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
        KakInput.getInstance().registers.clear()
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

    private fun pressKakShortcut(
        editor: Editor,
        actionId: String,
        mode: State.Mode?,
        keyCode: Int,
        modifiers: Int = 0,
        pendingOnly: Boolean = false,
    ) {
        val delegate = ActionManager.getInstance().getAction(actionId)
        assertNotNull("Delegate action not found: $actionId", delegate)
        val proxy = KakShortcutAction(delegate, actionId, mode, pendingOnly)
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

    private fun pressEscape(editor: Editor) {
        pressKakShortcut(editor, KeyboardBindings.KakAction.ESCAPE_INSERT_MODE, State.Mode.INSERT, KeyEvent.VK_ESCAPE)
    }

    private fun pressPendingKey(editor: Editor, keyCode: Int, modifiers: Int = 0) {
        pressKakShortcut(editor, KeyboardBindings.KakAction.DISPATCH_KEY, null, keyCode, modifiers, pendingOnly = true)
    }

    fun testNormalAndInsertMacroDoesNotDoubleExecuteOrRecordToggleQ() {
        val editor = attachEditor("foo\nbar\nbaz\n")
        editor.caretModel.moveToOffset(0)

        typeChars(editor, "QA!")
        pressEscape(editor)
        typeChars(editor, "jQ")

        val recorded = KakInput.getInstance().macro.recordedKeys
        assertEquals(
            listOf(
                KeyStroke.getKeyStroke('A'),
                KeyStroke.getKeyStroke('!'),
                KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0),
                KeyStroke.getKeyStroke('j'),
            ),
            recorded,
        )
        assertEquals("foo!\nbar\nbaz\n", editor.document.text)

        typeChars(editor, "qq")
        assertEquals("foo!\nbar!\nbaz!\n", editor.document.text)
    }

    fun testCapitalQInInsertModeIsRecordedAndReplayed() {
        val editor = attachEditor("a\nb\n")
        editor.caretModel.moveToOffset(0)

        typeChars(editor, "QiQ")
        pressEscape(editor)
        typeChars(editor, "jghQ")
        assertEquals("Qa\nb\n", editor.document.text)

        typeChars(editor, "q")
        assertEquals("Qa\nQb\n", editor.document.text)
    }

    fun testOpenLineDoesNotDoubleRecordInternalEditorEnter() {
        val editor = attachEditor("one\ntwo\n")
        editor.caretModel.moveToOffset(0)

        typeChars(editor, "QoX")
        pressEscape(editor)
        typeChars(editor, "jQ")

        val recorded = KakInput.getInstance().macro.recordedKeys
        assertEquals(
            listOf(
                KeyStroke.getKeyStroke('o'),
                KeyStroke.getKeyStroke('X'),
                KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0),
                KeyStroke.getKeyStroke('j'),
            ),
            recorded,
        )
        assertEquals("one\nX\ntwo\n", editor.document.text)

        typeChars(editor, "q")
        assertEquals("one\nX\ntwo\nX\n", editor.document.text)
    }

    fun testStandardEditorKeysAndEscapeShortcutRecordAndReplay() {
        val editor = attachEditor("abc\ndef\n")
        editor.caretModel.moveToOffset(0)

        typeChars(editor, "Qixy")
        performIdeAction(editor, IdeActions.ACTION_EDITOR_BACKSPACE)
        pressEscape(editor)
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

    fun testPendingFindCommandRecordsAndReplays() {
        val editor = attachEditor("a=1\nb=2\n")
        editor.caretModel.moveToOffset(0)

        // Note: in Kakoune 'f=' selects "a=", so ';' collapses to '=' before 'c:'.
        typeChars(editor, "Qf=;c:")
        pressEscape(editor)
        typeChars(editor, "jghQ")
        assertEquals("a:1\nb=2\n", editor.document.text)

        typeChars(editor, "q")
        assertEquals("a:1\nb:2\n", editor.document.text)
    }

    fun testPromptCommandInMacroRecordsAndReplays() {
        val editor = attachEditor("foo 1\nfoo 2\n")
        editor.caretModel.moveToOffset(0)

        typeChars(editor, "Qxsfoo")
        pressPendingKey(editor, KeyEvent.VK_ENTER)
        typeChars(editor, "cbar")
        pressEscape(editor)
        typeChars(editor, "jghQ")
        assertEquals("bar 1\nfoo 2\n", editor.document.text)

        typeChars(editor, "q")
        assertEquals("bar 1\nbar 2\n", editor.document.text)
    }

    fun testJkDismissChordInMacroRecordsAndReplays() {
        val editor = attachEditor("foo\nbar\nbaz\n")
        editor.caretModel.moveToOffset(0)

        typeChars(editor, "QA!jkjQ")
        assertEquals(
            listOf('A', '!', 'j', 'k', 'j').map { KeyStroke.getKeyStroke(it) },
            KakInput.getInstance().macro.recordedKeys,
        )
        assertEquals("foo!\nbar\nbaz\n", editor.document.text)

        typeChars(editor, "qq")
        assertEquals("foo!\nbar!\nbaz!\n", editor.document.text)
    }

    fun testCountPrefixAndNamedRegisterMacros() {
        val editor = attachEditor("1\n2\n3\n")
        editor.caretModel.moveToOffset(0)

        typeChars(editor, "\"aQi-")
        pressEscape(editor)
        typeChars(editor, "jghQ")
        assertEquals("-1\n2\n3\n", editor.document.text)

        typeChars(editor, "2\"aq")
        assertEquals("-1\n-2\n-3\n", editor.document.text)
    }

    fun testRecursiveMacroIsBlocked() {
        val editor = attachEditor("abc\n")
        editor.caretModel.moveToOffset(0)

        KakInput.getInstance().macro.startRecording('a')
        KakInput.getInstance().macro.recordKeys(
            listOf(
                KeyStroke.getKeyStroke('l'),
                KeyStroke.getKeyStroke('"'),
                KeyStroke.getKeyStroke('a'),
                KeyStroke.getKeyStroke('q'),
            ),
        )
        KakInput.getInstance().macro.stopRecording()

        typeChars(editor, "\"aq")
        assertEquals(1, editor.caretModel.offset)
        val state = editor.getUserData(KakOnFileOpen.kakStateKey)!!
        assertEquals("recursive macros call detected", state.kak.statusMessage)
    }
}
