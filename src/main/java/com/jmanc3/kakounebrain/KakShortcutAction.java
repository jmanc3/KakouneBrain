package com.jmanc3.kakounebrain;

import com.intellij.openapi.actionSystem.*;
import com.intellij.openapi.actionSystem.ex.ActionUtil;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.project.DumbAware;
import com.jmanc3.kakounebrain.input.KakInput;
import com.jmanc3.kakounebrain.input.implementation.other.State;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import javax.swing.*;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;

/** A proxy keeps editor-local shortcuts off the delegate's global ShortcutSet. */
public final class KakShortcutAction extends AnAction implements DumbAware {
    private final AnAction delegate;
    private final State.Mode mode;
    private final String actionId;
    private final boolean pendingOnly;

    public KakShortcutAction(AnAction delegate) {
        this(delegate, null, null, false);
    }

    public KakShortcutAction(AnAction delegate, String actionId, State.Mode mode) {
        this(delegate, actionId, mode, false);
    }

    public KakShortcutAction(AnAction delegate, String actionId, @Nullable State.Mode mode, boolean pendingOnly) {
        getTemplatePresentation().copyFrom(delegate.getTemplatePresentation());
        this.delegate = delegate;
        this.actionId = actionId;
        this.mode = mode;
        this.pendingOnly = pendingOnly;
    }

    @Override
    public @NotNull ActionUpdateThread getActionUpdateThread() {
        return ActionUpdateThread.EDT;
    }

    @Override
    public void update(@NotNull AnActionEvent event) {
        Editor editor = event.getData(CommonDataKeys.EDITOR);
        State state = editor == null ? null : editor.getUserData(KakOnFileOpen.kakStateKey);
        KakInput input = KakInput.getInstance();
        if (state == null || input == null) {
            event.getPresentation().setEnabled(false);
            return;
        }
        boolean hasPending = input.hasPendingMenu(editor);
        if (pendingOnly) {
            if (!hasPending) {
                event.getPresentation().setEnabled(false);
                return;
            }
        } else if (mode != null) {
            if (hasPending && !KeyboardBindings.KakAction.CLOSE_MENU.equals(actionId)) {
                event.getPresentation().setEnabled(false);
                return;
            }
            if (mode != State.Mode.ALL && state.mode != mode) {
                event.getPresentation().setEnabled(false);
                return;
            }
        }
        ActionUtil.updateAction(delegate, event);
    }

    private static final int KEY_MODIFIER_MASK = InputEvent.SHIFT_DOWN_MASK
            | InputEvent.CTRL_DOWN_MASK
            | InputEvent.ALT_DOWN_MASK
            | InputEvent.META_DOWN_MASK
            | InputEvent.ALT_GRAPH_DOWN_MASK;

    @Override
    public void actionPerformed(@NotNull AnActionEvent event) {
        KakInput input = KakInput.getInstance();
        if (input == null) {
            ActionUtil.performAction(delegate, event);
            return;
        }
        Editor editor = event.getData(CommonDataKeys.EDITOR);
        boolean attached = editor != null && editor.getUserData(KakOnFileOpen.kakStateKey) != null;
        input.executeShortcut(editor, attached, extractKeyStroke(event), () -> ActionUtil.performAction(delegate, event));
    }

    private @Nullable KeyStroke extractKeyStroke(@NotNull AnActionEvent event) {
        if (event.getInputEvent() instanceof KeyEvent keyEvent && keyEvent.getKeyCode() != KeyEvent.VK_UNDEFINED) {
            return KeyStroke.getKeyStroke(keyEvent.getKeyCode(), keyEvent.getModifiersEx() & KEY_MODIFIER_MASK);
        }
        for (Shortcut shortcut : getShortcutSet().getShortcuts()) {
            if (shortcut instanceof KeyboardShortcut keyboardShortcut) {
                return keyboardShortcut.getFirstKeyStroke();
            }
        }
        return null;
    }

    public int priority() {
        return (pendingOnly || KeyboardBindings.KakAction.CLOSE_MENU.equals(actionId)) ? 0 : 1;
    }
}
