package com.jmanc3.kakounebrain.input;

import com.intellij.codeInsight.lookup.LookupElement;
import com.intellij.codeInsight.lookup.LookupEx;
import com.intellij.codeInsight.lookup.LookupManager;
import com.intellij.codeInsight.lookup.impl.LookupImpl;
import com.intellij.codeInsight.lookup.impl.actions.ChooseItemAction;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.actionSystem.*;
import com.intellij.openapi.actionSystem.ex.AnActionListener;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.WriteIntentReadAction;
import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.editor.RangeMarker;
import com.intellij.openapi.editor.actionSystem.ActionPlan;
import com.intellij.openapi.editor.actionSystem.TypedActionHandler;
import com.intellij.openapi.editor.actionSystem.TypedActionHandlerEx;
import com.intellij.openapi.project.DumbAware;
import com.intellij.openapi.util.TextRange;
import com.jmanc3.kakounebrain.KakOnFileOpen;
import com.jmanc3.kakounebrain.KeyboardBindings;
import com.jmanc3.kakounebrain.input.implementation.KakFunctions;
import com.jmanc3.kakounebrain.input.implementation.KakImplementationKt;
import com.jmanc3.kakounebrain.input.implementation.MacroRenderer;
import com.jmanc3.kakounebrain.input.implementation.other.MenuRenderer;
import com.jmanc3.kakounebrain.input.implementation.other.State;
import com.jmanc3.kakounebrain.input.macro.KakMacro;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import javax.swing.*;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;

/**
 * Handles what happens when input is received
 */
public class KakInput implements TypedActionHandlerEx, DumbAware, Disposable {

    public static KakInput instance;

    public static KakInput getInstance() {
        return instance;
    }

    private static final Map<KeyStroke, String> STANDARD_KEY_TO_EDITOR_ACTION = new LinkedHashMap<>();
    private static final Map<String, KeyStroke> EDITOR_ACTION_TO_STANDARD_KEY = new LinkedHashMap<>();

    static {
        registerStandardKey(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), IdeActions.ACTION_EDITOR_ENTER);
        registerStandardKey(KeyStroke.getKeyStroke(KeyEvent.VK_BACK_SPACE, 0), IdeActions.ACTION_EDITOR_BACKSPACE);
        registerStandardKey(KeyStroke.getKeyStroke(KeyEvent.VK_BACK_SPACE, InputEvent.CTRL_DOWN_MASK), "EditorDeleteToWordStart");
        registerStandardKey(KeyStroke.getKeyStroke(KeyEvent.VK_DELETE, 0), IdeActions.ACTION_EDITOR_DELETE);
        registerStandardKey(KeyStroke.getKeyStroke(KeyEvent.VK_DELETE, InputEvent.CTRL_DOWN_MASK), "EditorDeleteToWordEnd");
        registerStandardKey(KeyStroke.getKeyStroke(KeyEvent.VK_TAB, 0), IdeActions.ACTION_EDITOR_TAB);
        registerStandardKey(KeyStroke.getKeyStroke(KeyEvent.VK_TAB, InputEvent.SHIFT_DOWN_MASK), IdeActions.ACTION_EDITOR_UNINDENT_SELECTION);
        registerStandardKey(KeyStroke.getKeyStroke(KeyEvent.VK_LEFT, 0), IdeActions.ACTION_EDITOR_MOVE_CARET_LEFT);
        registerStandardKey(KeyStroke.getKeyStroke(KeyEvent.VK_RIGHT, 0), IdeActions.ACTION_EDITOR_MOVE_CARET_RIGHT);
        registerStandardKey(KeyStroke.getKeyStroke(KeyEvent.VK_UP, 0), IdeActions.ACTION_EDITOR_MOVE_CARET_UP);
        registerStandardKey(KeyStroke.getKeyStroke(KeyEvent.VK_DOWN, 0), IdeActions.ACTION_EDITOR_MOVE_CARET_DOWN);
        registerStandardKey(KeyStroke.getKeyStroke(KeyEvent.VK_HOME, 0), IdeActions.ACTION_EDITOR_MOVE_LINE_START);
        registerStandardKey(KeyStroke.getKeyStroke(KeyEvent.VK_END, 0), IdeActions.ACTION_EDITOR_MOVE_LINE_END);
    }

    private static void registerStandardKey(KeyStroke keyStroke, String actionId) {
        STANDARD_KEY_TO_EDITOR_ACTION.put(keyStroke, actionId);
        EDITOR_ACTION_TO_STANDARD_KEY.put(actionId, keyStroke);
    }

    private final TypedActionHandler defaultInputHandler;
    private boolean active;
    private int handleKeyDepth = 0;

    private final KakFunctions kakFunctions;

    public MenuRenderer menuRenderer = new MenuRenderer();
    public MacroRenderer macroRenderer = new MacroRenderer();
    public final KakMacro macro = new KakMacro();

    private @Nullable CompletionData pendingCompletion;

    public KakInput(TypedActionHandler defaultInputHandler) {
        this.defaultInputHandler = defaultInputHandler;
        kakFunctions = new KakFunctions();
    }

    public void install() {
        KakInput.instance = this;
        active = true;
        var connection = ApplicationManager.getApplication().getMessageBus().connect(this);
        connection.subscribe(AnActionListener.TOPIC, new AnActionListener() {
            @Override
            public void beforeActionPerformed(@NotNull AnAction action, @NotNull AnActionEvent event) {
                if (!active || !macro.isRecording() || macro.isExecutingMacro()) return;
                if (!(action instanceof ChooseItemAction)) return;

                Editor editor = getAttachedEditor(event);
                if (editor == null) return;

                LookupEx lookup = LookupManager.getActiveLookup(editor);
                LookupElement item = lookup == null ? null : lookup.getCurrentItem();
                if (!(lookup instanceof LookupImpl lookupImpl) || item == null) return;

                int caretOffset = editor.getCaretModel().getPrimaryCaret().getOffset();
                int prefixLength = lookupImpl.itemMatcher(item).getPrefix().length()
                        + lookupImpl.getAdditionalPrefix().length();
                int startOffset = Math.max(0, caretOffset - prefixLength);
                int documentLength = editor.getDocument().getTextLength();
                int charsToRemove = caretOffset - startOffset;

                if (charsToRemove > 0) {
                    KeyStroke backspace = KeyStroke.getKeyStroke(KeyEvent.VK_BACK_SPACE, 0);
                    List<KeyStroke> backspaces = new ArrayList<>(charsToRemove);
                    for (int i = 0; i < charsToRemove; i++) backspaces.add(backspace);
                    macro.recordKeys(backspaces);
                }

                RangeMarker startMarker = editor.getDocument().createRangeMarker(startOffset, startOffset);
                startMarker.setGreedyToLeft(true);
                disposePendingCompletion();
                pendingCompletion = new CompletionData(editor, startMarker, startOffset, documentLength - charsToRemove);
            }

            @Override
            public void afterActionPerformed(@NotNull AnAction action, @NotNull AnActionEvent event, @NotNull AnActionResult result) {
                CompletionData completion = pendingCompletion;
                if (completion != null) {
                    pendingCompletion = null;
                    try {
                        if (active && macro.isRecording() && !macro.isExecutingMacro() && result.isPerformed()) {
                            completion.recordCompletion(macro);
                        }
                    } finally {
                        completion.dispose();
                    }
                    return;
                }

                if (!active || !macro.isRecording() || macro.isExecutingMacro() || handleKeyDepth > 0 || !result.isPerformed()) {
                    return;
                }

                Editor editor = getAttachedEditor(event);
                if (editor == null) return;

                String actionId = ActionManager.getInstance().getId(action);
                if (actionId == null) return;

                KeyStroke standardKey = EDITOR_ACTION_TO_STANDARD_KEY.get(actionId);
                if (standardKey != null) {
                    macro.recordKeyStroke(standardKey);
                }
            }
        });
    }

    private static @Nullable Editor getAttachedEditor(@NotNull AnActionEvent event) {
        Editor editor = event.getData(CommonDataKeys.HOST_EDITOR);
        if (editor == null) editor = event.getData(CommonDataKeys.EDITOR);
        if (editor == null || editor.isDisposed()) return null;
        return editor.getUserData(KakOnFileOpen.kakStateKey) != null ? editor : null;
    }

    private void disposePendingCompletion() {
        if (pendingCompletion != null) {
            pendingCompletion.dispose();
            pendingCompletion = null;
        }
    }

    public Callable<Boolean> someoneWantsKeyPress = null;

    public char c;

    public boolean hasPendingMenu(Editor editor) {
        return active && someoneWantsKeyPress != null && menuRenderer.isForEditor(editor);
    }

    public void cancelPendingMenu(Editor editor) {
        if (menuRenderer.isForEditor(editor)) cancelPendingMenu();
    }

    private void cancelPendingMenu() {
        someoneWantsKeyPress = null;
        menuRenderer.clear();
    }

    public void executeShortcut(boolean attached, @Nullable KeyStroke keyStroke, @NotNull Runnable action) {
        boolean shouldRecord = active && attached && handleKeyDepth == 0 && macro.isRecording()
                && !macro.isExecutingMacro() && keyStroke != null;
        handleKeyDepth++;
        try {
            action.run();
        } finally {
            handleKeyDepth--;
        }
        if (shouldRecord && macro.isRecording()) {
            macro.recordKeyStroke(keyStroke);
        }
    }

    public void handleMacroKey(@NotNull Editor editor, @NotNull KeyStroke keyStroke, @NotNull DataContext context) {
        if (!active || editor.isDisposed()) return;
        State state = editor.getUserData(KakOnFileOpen.kakStateKey);
        if (state == null) return;

        if (keyStroke.getKeyChar() != KeyEvent.CHAR_UNDEFINED) {
            execute(editor, keyStroke.getKeyChar(), context);
            return;
        }

        String actionId = resolveShortcutAction(editor, state.mode, keyStroke);
        if (actionId == null) {
            actionId = STANDARD_KEY_TO_EDITOR_ACTION.get(keyStroke);
        }
        if (actionId != null) {
            handleKeyDepth++;
            try {
                KakImplementationKt.executeAction(editor, actionId);
            } finally {
                handleKeyDepth--;
            }
        }
    }

    private @Nullable String resolveShortcutAction(@NotNull Editor editor, @NotNull State.Mode mode, @NotNull KeyStroke keyStroke) {
        if (hasPendingMenu(editor)) {
            return findShortcutAction(KeyboardBindings.GlobalShortcuts, keyStroke, KeyboardBindings.KakAction.CLOSE_MENU);
        }
        if (mode == State.Mode.NORMAL) {
            String actionId = findShortcutAction(KeyboardBindings.NormalShortcuts, keyStroke, null);
            if (actionId != null) return actionId;
        } else if (mode == State.Mode.INSERT) {
            String actionId = findShortcutAction(KeyboardBindings.InsertShortcuts, keyStroke, null);
            if (actionId != null) return actionId;
        }
        return findShortcutAction(KeyboardBindings.GlobalShortcuts, keyStroke, null);
    }

    private static @Nullable String findShortcutAction(Object[][] bindings, @NotNull KeyStroke keyStroke, @Nullable String onlyActionId) {
        for (Object[] binding : bindings) {
            String actionId = (String) binding[0];
            if (onlyActionId != null && !onlyActionId.equals(actionId)) continue;
            if (binding[1] instanceof KeyboardShortcut shortcut && keyStroke.equals(shortcut.getFirstKeyStroke())) {
                return actionId;
            }
        }
        return null;
    }

    @Override
    public void dispose() {
        active = false;
        disposePendingCompletion();
        cancelPendingMenu();
        macroRenderer.clear();
        macro.clear();
        if (instance == this) instance = null;
    }

    @Override
    public void beforeExecute(@NotNull Editor editor, char c, @NotNull DataContext context, @NotNull ActionPlan plan) {
        State state = editor.getUserData(KakOnFileOpen.kakStateKey);
        if (active && state != null && (state.mode == State.Mode.NORMAL || hasPendingMenu(editor))) {
            kakFunctions.hanledBefore(editor, c, context, plan);
        } else if (defaultInputHandler instanceof TypedActionHandlerEx extended) {
            extended.beforeExecute(editor, c, context, plan);
        }
    }

    @Override
    public void execute(@NotNull Editor editor, char charTyped, @NotNull DataContext context) {
        if (someoneWantsKeyPress != null && !hasPendingMenu(editor)) cancelPendingMenu();
        State state = editor.getUserData(KakOnFileOpen.kakStateKey);
        if (!active || state == null) {
            defaultInputHandler.execute(editor, charTyped, context);
            return;
        }

        boolean shouldRecord = handleKeyDepth == 0 && macro.isRecording() && !macro.isExecutingMacro();
        handleKeyDepth++;
        try {
            c = charTyped;
            boolean menuConsumed = false;
            if (hasPendingMenu(editor)) {
                try {
                    menuConsumed = WriteIntentReadAction.computeThrowable(() -> someoneWantsKeyPress.call());
                } catch (Exception exception) {
                    cancelPendingMenu();
                    throw new RuntimeException(exception);
                }
            }
            if (!menuConsumed) {
                if (state.mode == State.Mode.NORMAL) {
                    state.resetTyping();
                    kakFunctions.handled(editor, charTyped, context);
                } else {
                    var document = editor.getDocument();
                    int offset = editor.getCaretModel().getOffset();
                    boolean escape = charTyped == 'k' && state.pendingJOffset == offset
                            && state.pendingJStamp == document.getModificationStamp()
                            && editor.getCaretModel().getCaretCount() == 1 && !editor.getSelectionModel().hasSelection();
                    state.resetTyping();
                    defaultInputHandler.execute(editor, charTyped, context);
                    int after = editor.getCaretModel().getOffset();
                    if (escape && after == offset + 1 && after >= 2
                            && "jk".contentEquals(document.getCharsSequence().subSequence(after - 2, after))) {
                        // Delete only the verified chord; never undo or replace unrelated document content.
                        WriteCommandAction.runWriteCommandAction(editor.getProject(), "Exit insert mode", null, () -> {
                            document.deleteString(after - 2, after);
                            editor.getCaretModel().moveToOffset(after - 2);
                            KakOnFileOpen.setMode(editor, State.Mode.NORMAL);
                        });
                    } else if (charTyped == 'j' && after == offset + 1 && editor.getCaretModel().getCaretCount() == 1
                            && document.getCharsSequence().charAt(after - 1) == 'j') {
                        state.pendingJOffset = after;
                        state.pendingJStamp = document.getModificationStamp();
                    }
                }
            }
        } finally {
            handleKeyDepth--;
        }

        // Recorded after execution so toggling recording (Q) never records itself.
        if (shouldRecord && macro.isRecording()) {
            macro.recordKeyStroke(KeyStroke.getKeyStroke(charTyped));
        }
    }

    /**
     * Synthesizes keystrokes for accepted IDE autocomplete items so macros replay the full inserted text
     * even with autocompletion disabled during playback (modeled after IdeaVim's IdeaSpecifics.CompletionData).
     */
    private static final class CompletionData {
        private final Editor editor;
        private final RangeMarker startMarker;
        private final int originalStartOffset;
        private final int originalDocumentLength;

        CompletionData(Editor editor, RangeMarker startMarker, int originalStartOffset, int originalDocumentLength) {
            this.editor = editor;
            this.startMarker = startMarker;
            this.originalStartOffset = originalStartOffset;
            this.originalDocumentLength = originalDocumentLength;
        }

        void recordCompletion(KakMacro macro) {
            if (editor.isDisposed() || !startMarker.isValid()) return;

            int startOffset = startMarker.getStartOffset();
            int caretOffset = editor.getCaretModel().getPrimaryCaret().getOffset();
            int completedCharCount = editor.getDocument().getTextLength()
                    - originalDocumentLength - (startOffset - originalStartOffset);
            if (completedCharCount <= 0) return;

            int endOffset = Math.min(editor.getDocument().getTextLength(), startOffset + completedCharCount);
            if (endOffset <= startOffset) return;

            String completedText = editor.getDocument().getText(new TextRange(startOffset, endOffset));
            List<KeyStroke> keys = new ArrayList<>(completedText.length());
            for (int i = 0; i < completedText.length(); i++) {
                keys.add(KeyStroke.getKeyStroke(completedText.charAt(i)));
            }
            macro.recordKeys(keys);

            int caretShift = completedCharCount - (caretOffset - startOffset);
            if (caretShift > 0) {
                KeyStroke leftArrow = KeyStroke.getKeyStroke(KeyEvent.VK_LEFT, 0);
                List<KeyStroke> leftKeys = new ArrayList<>(caretShift);
                for (int i = 0; i < caretShift; i++) leftKeys.add(leftArrow);
                macro.recordKeys(leftKeys);
            }
        }

        void dispose() {
            startMarker.dispose();
        }
    }
}
