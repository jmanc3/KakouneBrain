package com.jmanc3.kakounebrain.input.implementation

import com.intellij.codeInsight.lookup.LookupManager
import com.intellij.ide.DataManager
import com.intellij.ide.actions.UndoRedoAction
import com.intellij.injected.editor.EditorWindow
import com.intellij.openapi.actionSystem.*
import com.intellij.openapi.actionSystem.ex.ActionManagerEx
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.WriteIntentReadAction
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.impl.text.TextEditorProvider
import com.intellij.openapi.project.DumbAware
import com.intellij.psi.PsiDocumentManager
import com.jmanc3.kakounebrain.KakOnFileOpen
import com.jmanc3.kakounebrain.KeyboardBindings.KakAction
import com.jmanc3.kakounebrain.input.KakInput
import com.jmanc3.kakounebrain.input.implementation.other.State
import com.jmanc3.kakounebrain.input.kak.KakCommands
import com.jmanc3.kakounebrain.input.kak.KakKeyMapper
import java.awt.event.KeyEvent

class KakCommand(val type: String) : AnAction(), DumbAware {

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        val editor = CommonDataKeys.EDITOR.getData(e.dataContext)
        val state = editor?.getUserData(KakOnFileOpen.kakStateKey)
        val input = KakInput.getInstance()
        if (editor == null || editor.isDisposed || state == null || input == null) {
            e.presentation.isEnabled = false
            return
        }
        when (type) {
            KakAction.NEXT_ITEM, KakAction.PREVIOUS_ITEM -> {
                e.presentation.isEnabled = LookupManager.getActiveLookup(editor) != null
            }
            KakAction.CLOSE_MENU -> {
                e.presentation.isEnabled = input.hasPendingMenu(editor)
            }
            KakAction.ESCAPE_INSERT_MODE -> {
                e.presentation.isEnabled = state.mode == State.Mode.INSERT &&
                    !input.hasPendingMenu(editor) &&
                    LookupManager.getActiveLookup(editor) == null
            }
            KakAction.DISPATCH_KEY -> {
                val keyEvent = e.inputEvent as? KeyEvent
                if (keyEvent != null && !input.hasPendingMenu(editor)) {
                    // Let IntelliJ dismiss active completion popups on Escape/Enter/Tab before modal handling.
                    val code = keyEvent.keyCode
                    if ((code == KeyEvent.VK_ESCAPE || code == KeyEvent.VK_ENTER || code == KeyEvent.VK_TAB) &&
                        LookupManager.getActiveLookup(editor) != null
                    ) {
                        e.presentation.isEnabled = false
                        return
                    }
                    // Keep Ctrl+C available for system clipboard copy when idle in Normal mode.
                    if (state.mode == State.Mode.NORMAL && code == KeyEvent.VK_C && keyEvent.isControlDown &&
                        !keyEvent.isAltDown && !keyEvent.isShiftDown &&
                        state.kak.pendingParams.count == 0 && state.kak.pendingParams.reg == '\u0000' &&
                        !state.kak.hooksDisabled
                    ) {
                        e.presentation.isEnabled = false
                        return
                    }
                }
                e.presentation.isEnabled = true
            }
            else -> e.presentation.isEnabled = true
        }
    }

    override fun actionPerformed(e: AnActionEvent) {
        ApplicationManager.getApplication().assertIsDispatchThread()
        WriteIntentReadAction.run {
            val editor = CommonDataKeys.EDITOR.getData(e.dataContext) ?: return@run
            if (editor.isDisposed) return@run
            val state = editor.getUserData(KakOnFileOpen.kakStateKey) ?: return@run
            when (type) {
                KakAction.ESCAPE_INSERT_MODE -> KakCommands.exitInsertMode(editor, state, saveLastInsert = true)
                KakAction.CLOSE_MENU -> KakCommands.cancelPending(editor)
                KakAction.NEXT_ITEM -> executeAction(editor, "EditorDown", false)
                KakAction.PREVIOUS_ITEM -> executeAction(editor, "EditorUp", false)
                KakAction.DISPATCH_KEY -> {
                    val keyEvent = e.inputEvent as? KeyEvent ?: return@run
                    val kakKey = KakKeyMapper.fromKeyEvent(keyEvent) ?: return@run
                    KakCommands.handleKey(editor, state, kakKey, e.dataContext)
                }
            }
        }
    }
}

fun executeAction(editor: Editor, actionId: String) {
    executeAction(editor, actionId, true)
}

private fun createEditorContext(editor: Editor): DataContext {
    val hostEditor = if (editor is EditorWindow) editor.delegate else editor
    val parent = DataManager.getInstance().getDataContext(editor.contentComponent)
    val builder = SimpleDataContext.builder()
        .setParent(parent)
        .add(CommonDataKeys.HOST_EDITOR, hostEditor)
        .add(CommonDataKeys.EDITOR, editor)
    if (parent.getData(PlatformCoreDataKeys.FILE_EDITOR) == null &&
        FileDocumentManager.getInstance().getFile(hostEditor.document) != null
    ) {
        builder.add(PlatformCoreDataKeys.FILE_EDITOR, TextEditorProvider.getInstance().getTextEditor(hostEditor))
    }
    val project = editor.project
    if (project != null && !project.isDisposed) {
        builder.add(CommonDataKeys.PROJECT, project)
        PsiDocumentManager.getInstance(project).getCachedPsiFile(editor.document)?.let {
            builder.add(CommonDataKeys.PSI_FILE, it)
        }
    }
    return builder.build()
}

fun executeAction(editor: Editor, actionId: String, assertActionIsEnabled: Boolean) {
    ApplicationManager.getApplication().assertIsDispatchThread()
    if (editor.isDisposed) return
    WriteIntentReadAction.run {
        val action = ActionManagerEx.getInstanceEx().getAction(actionId) ?: return@run
        val event = AnActionEvent.createEvent(action, createEditorContext(editor), null, "", ActionUiKind.NONE, null)
        if (action is UndoRedoAction) {
            ActionUtil.updateAction(action, event)
            if (!event.presentation.isEnabled) return@run
        }
        ActionUtil.performAction(action, event)
    }
}
