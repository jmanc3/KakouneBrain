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
import com.intellij.openapi.command.CommandProcessor;
import com.intellij.openapi.editor.Caret;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.editor.RangeMarker;
import com.intellij.openapi.editor.actionSystem.ActionPlan;
import com.intellij.openapi.editor.actionSystem.TypedActionHandler;
import com.intellij.openapi.editor.actionSystem.TypedActionHandlerEx;
import com.intellij.openapi.project.DumbAware;
import com.intellij.openapi.util.TextRange;
import com.jmanc3.kakounebrain.KakOnFileOpen;
import com.jmanc3.kakounebrain.input.implementation.KakImplementationKt;
import com.jmanc3.kakounebrain.input.implementation.other.MenuRenderer;
import com.jmanc3.kakounebrain.input.implementation.other.PromptRenderer;
import com.jmanc3.kakounebrain.input.implementation.other.State;
import com.jmanc3.kakounebrain.input.kak.KakCommands;
import com.jmanc3.kakounebrain.input.kak.KakEditorBridge;
import com.jmanc3.kakounebrain.input.kak.KakKey;
import com.jmanc3.kakounebrain.input.kak.KakKeyMapper;
import com.jmanc3.kakounebrain.input.kak.KakRegisterManager;
import com.jmanc3.kakounebrain.input.macro.KakMacro;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import javax.swing.*;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.util.*;

/**
 * Central input router connecting IntelliJ's TypedAction and editor shortcuts to [KakCommands].
 * Also manages macro recording/playback, registers, and last-insert ('.') recording.
 */
public class KakInput implements TypedActionHandlerEx, DumbAware, Disposable {

    public static KakInput instance;

    public static KakInput getInstance() {
        return instance;
    }

    private static final Map<KeyStroke, String> STANDARD_KEY_TO_EDITOR_ACTION = new LinkedHashMap<>();
    private static final Map<String, KeyStroke> EDITOR_ACTION_TO_STANDARD_KEY = new LinkedHashMap<>();
    private static final Set<String> INSERT_MOVE_ACTIONS = Set.of(
            IdeActions.ACTION_EDITOR_MOVE_CARET_LEFT,
            IdeActions.ACTION_EDITOR_MOVE_CARET_RIGHT,
            IdeActions.ACTION_EDITOR_MOVE_CARET_UP,
            IdeActions.ACTION_EDITOR_MOVE_CARET_DOWN,
            IdeActions.ACTION_EDITOR_MOVE_LINE_START,
            IdeActions.ACTION_EDITOR_MOVE_LINE_END
    );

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

    public final MenuRenderer menuRenderer = new MenuRenderer();
    public final PromptRenderer promptRenderer = new PromptRenderer();
    public final KakMacro macro = new KakMacro();
    public final KakRegisterManager registers = new KakRegisterManager();

    private @Nullable CompletionData pendingCompletion;

    public KakInput(TypedActionHandler defaultInputHandler) {
        this.defaultInputHandler = defaultInputHandler;
    }

    public void install() {
        KakInput.instance = this;
        active = true;
        var connection = ApplicationManager.getApplication().getMessageBus().connect(this);
        connection.subscribe(AnActionListener.TOPIC, new AnActionListener() {
            @Override
            public void beforeActionPerformed(@NotNull AnAction action, @NotNull AnActionEvent event) {
                if (!active || macro.isExecutingMacro()) return;
                if (!(action instanceof ChooseItemAction)) return;

                Editor editor = getAttachedEditor(event);
                if (editor == null) return;
                State state = editor.getUserData(KakOnFileOpen.kakStateKey);
                boolean recordInsert = state != null && state.mode == State.Mode.INSERT
                        && state.kak.getInsertSession() != null && state.kak.getInsertSession().getRecordForRepeat();
                if (!macro.isRecording() && !recordInsert) return;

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
                    if (macro.isRecording()) macro.recordKeys(backspaces);
                    if (recordInsert) {
                        for (KeyStroke bs : backspaces) KakCommands.INSTANCE.recordInsertKey(editor, bs);
                    }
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
                        if (active && !macro.isExecutingMacro() && result.isPerformed()) {
                            List<KeyStroke> keys = completion.extractKeys();
                            if (macro.isRecording()) macro.recordKeys(keys);
                            for (KeyStroke k : keys) KakCommands.INSTANCE.recordInsertKey(completion.editor, k);
                        }
                    } finally {
                        completion.dispose();
                    }
                    return;
                }

                if (!active || !result.isPerformed()) return;
                Editor editor = getAttachedEditor(event);
                if (editor == null) return;

                String actionId = ActionManager.getInstance().getId(action);
                if (actionId == null) return;

                State state = editor.getUserData(KakOnFileOpen.kakStateKey);
                if (state != null && state.mode == State.Mode.INSERT && INSERT_MOVE_ACTIONS.contains(actionId)) {
                    KakCommands.INSTANCE.dropInsertAnchors(editor);
                }

                if (handleKeyDepth > 0 || macro.isExecutingMacro()) return;
                KeyStroke standardKey = EDITOR_ACTION_TO_STANDARD_KEY.get(actionId);
                if (standardKey != null) {
                    if (macro.isRecording()) {
                        macro.recordKeyStroke(standardKey);
                    }
                    if (state != null && state.mode == State.Mode.INSERT && !state.kak.hasPendingInput()) {
                        KakCommands.INSTANCE.recordInsertKey(editor, standardKey);
                    }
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

    public boolean hasPendingMenu(@Nullable Editor editor) {
        return active && KakCommands.INSTANCE.hasPendingInput(editor);
    }

    public void cancelPendingMenu(@Nullable Editor editor) {
        if (editor != null) {
            KakCommands.INSTANCE.cancelPending(editor);
        }
    }

    public void executeShortcut(boolean attached, @Nullable KeyStroke keyStroke, @NotNull Runnable action) {
        executeShortcut(null, attached, keyStroke, action);
    }

    public void executeShortcut(@Nullable Editor editor, boolean attached, @Nullable KeyStroke keyStroke, @NotNull Runnable action) {
        boolean shouldRecordMacro = active && attached && handleKeyDepth == 0 && macro.isRecording()
                && !macro.isExecutingMacro() && keyStroke != null;
        boolean inInsertBefore = false;
        if (active && editor != null && handleKeyDepth == 0 && !macro.isExecutingMacro() && keyStroke != null) {
            State st = editor.getUserData(KakOnFileOpen.kakStateKey);
            inInsertBefore = st != null && (st.kak.getInsertSession() != null || st.kak.getSuspendedInsertSession() != null);
        }
        handleKeyDepth++;
        try {
            action.run();
        } finally {
            handleKeyDepth--;
        }
        if (shouldRecordMacro && macro.isRecording()) {
            macro.recordKeyStroke(keyStroke);
        }
        if (inInsertBefore && editor != null && keyStroke != null) {
            State st = editor.getUserData(KakOnFileOpen.kakStateKey);
            // If the shortcut exited insert mode (e.g. Escape/Ctrl+C), insertSession is now null so it isn't appended.
            if (st != null && (st.kak.getInsertSession() != null || st.kak.getSuspendedInsertSession() != null)) {
                KakCommands.INSTANCE.recordInsertKey(editor, keyStroke);
            }
        }
    }

    public void handleMacroKey(@NotNull Editor editor, @NotNull KeyStroke keyStroke, @NotNull DataContext context) {
        if (!active || editor.isDisposed()) return;
        State state = editor.getUserData(KakOnFileOpen.kakStateKey);
        if (state == null) return;

        int mods = keyStroke.getModifiers();
        boolean ctrl = (mods & InputEvent.CTRL_DOWN_MASK) != 0;
        boolean alt = (mods & InputEvent.ALT_DOWN_MASK) != 0;

        if (keyStroke.getKeyChar() != KeyEvent.CHAR_UNDEFINED && !ctrl && !alt) {
            execute(editor, keyStroke.getKeyChar(), context);
            return;
        }

        handleKeyDepth++;
        try {
            KakKey kakKey = KakKeyMapper.INSTANCE.fromKeyStroke(keyStroke);
            if (state.mode == State.Mode.NORMAL || state.kak.hasPendingInput()) {
                if (kakKey != null) {
                    WriteIntentReadAction.run(() -> KakCommands.INSTANCE.handleKey(editor, state, kakKey, context));
                }
                return;
            }
            // Insert mode: try Kakoune insert special keys first (Esc, Ctrl+C, Ctrl+R, Ctrl+V, Ctrl+U, Alt+;).
            if (kakKey != null) {
                boolean handled = WriteIntentReadAction.compute(() -> KakCommands.INSTANCE.handleKey(editor, state, kakKey, context));
                if (handled) return;
            }
            String actionId = STANDARD_KEY_TO_EDITOR_ACTION.get(keyStroke);
            if (actionId != null) {
                if (INSERT_MOVE_ACTIONS.contains(actionId)) {
                    KakCommands.INSTANCE.dropInsertAnchors(editor);
                }
                KakImplementationKt.executeAction(editor, actionId);
            }
        } finally {
            handleKeyDepth--;
        }
    }

    @Override
    public void dispose() {
        active = false;
        disposePendingCompletion();
        menuRenderer.clear();
        promptRenderer.clear();
        macro.clear();
        registers.clear();
        if (instance == this) instance = null;
    }

    @Override
    public void beforeExecute(@NotNull Editor editor, char c, @NotNull DataContext context, @NotNull ActionPlan plan) {
        State state = editor.getUserData(KakOnFileOpen.kakStateKey);
        if (active && state != null && (state.mode == State.Mode.NORMAL || state.kak.hasPendingInput())) {
            // Suppress predictive typing in Normal / Prompt / Next-Key modes.
        } else if (defaultInputHandler instanceof TypedActionHandlerEx extended) {
            extended.beforeExecute(editor, c, context, plan);
        }
    }

    @Override
    public void execute(@NotNull Editor editor, char charTyped, @NotNull DataContext context) {
        State state = editor.getUserData(KakOnFileOpen.kakStateKey);
        if (!active || state == null) {
            defaultInputHandler.execute(editor, charTyped, context);
            return;
        }

        boolean shouldRecordMacro = handleKeyDepth == 0 && macro.isRecording() && !macro.isExecutingMacro();
        boolean inInsertBefore = handleKeyDepth == 0 && !macro.isExecutingMacro()
                && (state.kak.getInsertSession() != null || state.kak.getSuspendedInsertSession() != null);
        boolean exitedViaJk = false;
        handleKeyDepth++;
        try {
            if (state.mode == State.Mode.NORMAL || state.kak.hasPendingInput()) {
                state.resetTyping();
                KakKey kakKey = new KakKey(charTyped, null, false, false, false);
                WriteIntentReadAction.run(() -> KakCommands.INSTANCE.handleKey(editor, state, kakKey, context));
            } else {
                exitedViaJk = handleInsertChar(editor, state, charTyped, context);
            }
        } finally {
            handleKeyDepth--;
        }

        // Recorded after execution so toggling recording (Q) never records itself.
        if (shouldRecordMacro && macro.isRecording()) {
            macro.recordKeyStroke(KeyStroke.getKeyStroke(charTyped));
        }
        if (!exitedViaJk && inInsertBefore
                && (state.kak.getInsertSession() != null || state.kak.getSuspendedInsertSession() != null)) {
            KakCommands.INSTANCE.recordInsertKey(editor, KeyStroke.getKeyStroke(charTyped));
        }
    }

    private boolean handleInsertChar(@NotNull Editor editor, @NotNull State state, char charTyped, @NotNull DataContext context) {
        Document document = editor.getDocument();
        List<Caret> caretsBefore = editor.getCaretModel().getAllCarets();
        int[] beforeOffsets = new int[caretsBefore.size()];
        boolean anySelection = false;
        for (int i = 0; i < caretsBefore.size(); i++) {
            beforeOffsets[i] = caretsBefore.get(i).getOffset();
            if (caretsBefore.get(i).hasSelection()) anySelection = true;
        }

        boolean matchesJk = charTyped == 'k'
                && !anySelection
                && state.pendingJOffsets != null
                && state.pendingJStamp == document.getModificationStamp()
                && state.pendingJOffsets.length == beforeOffsets.length
                && beforeOffsets.length > 0;
        if (matchesJk) {
            CharSequence chars = document.getCharsSequence();
            for (int i = 0; i < beforeOffsets.length; i++) {
                int off = beforeOffsets[i];
                if (off != state.pendingJOffsets[i] || off < 1 || off > chars.length() || chars.charAt(off - 1) != 'j') {
                    matchesJk = false;
                    break;
                }
            }
        }
        state.resetTyping();

        var session = state.kak.getInsertSession();
        String groupId = session != null ? session.getUndoGroupId() : null;

        if (matchesJk) {
            // Drop the verified 'j' (never inserting 'k') and exit Insert mode; also pop 'j' from '.' repeat.
            KakCommands.INSTANCE.popLastInsertKey(editor, KeyStroke.getKeyStroke('j'));
            int[] sorted = beforeOffsets.clone();
            Arrays.sort(sorted);
            KakEditorBridge.INSTANCE.runWrite(editor, "Exit insert mode", groupId, () -> {
                for (int i = sorted.length - 1; i >= 0; i--) {
                    int off = sorted[i];
                    if (off >= 1 && off <= document.getTextLength() && document.getCharsSequence().charAt(off - 1) == 'j') {
                        document.deleteString(off - 1, off);
                    }
                }
                return kotlin.Unit.INSTANCE;
            });
            KakCommands.INSTANCE.exitInsertMode(editor, state, true);
            return true;
        }

        CommandProcessor processor = CommandProcessor.getInstance();
        if (groupId != null && !processor.isCommandInProgress()) {
            processor.executeCommand(editor.getProject(),
                    () -> defaultInputHandler.execute(editor, charTyped, context),
                    "Insert",
                    groupId);
        } else {
            defaultInputHandler.execute(editor, charTyped, context);
        }

        if (charTyped == 'j' && !anySelection && beforeOffsets.length > 0 && !editor.isDisposed()) {
            List<Caret> caretsAfter = editor.getCaretModel().getAllCarets();
            if (caretsAfter.size() == beforeOffsets.length) {
                CharSequence chars = document.getCharsSequence();
                int[] afterOffsets = new int[caretsAfter.size()];
                boolean allAdvanced = true;
                for (int i = 0; i < caretsAfter.size(); i++) {
                    int after = caretsAfter.get(i).getOffset();
                    // Each earlier caret's 'j' insertion shifts subsequent sorted carets right by 1.
                    if (after != beforeOffsets[i] + i + 1 || after > chars.length() || chars.charAt(after - 1) != 'j') {
                        allAdvanced = false;
                        break;
                    }
                    afterOffsets[i] = after;
                }
                if (allAdvanced) {
                    state.pendingJOffsets = afterOffsets;
                    state.pendingJStamp = document.getModificationStamp();
                }
            }
        }
        return false;
    }

    /**
     * Synthesizes keystrokes for accepted IDE autocomplete items so macros and '.' replay the full inserted text.
     */
    private static final class CompletionData {
        final Editor editor;
        private final RangeMarker startMarker;
        private final int originalStartOffset;
        private final int originalDocumentLength;

        CompletionData(Editor editor, RangeMarker startMarker, int originalStartOffset, int originalDocumentLength) {
            this.editor = editor;
            this.startMarker = startMarker;
            this.originalStartOffset = originalStartOffset;
            this.originalDocumentLength = originalDocumentLength;
        }

        List<KeyStroke> extractKeys() {
            if (editor.isDisposed() || !startMarker.isValid()) return List.of();

            int startOffset = startMarker.getStartOffset();
            int caretOffset = editor.getCaretModel().getPrimaryCaret().getOffset();
            int completedCharCount = editor.getDocument().getTextLength()
                    - originalDocumentLength - (startOffset - originalStartOffset);
            if (completedCharCount <= 0) return List.of();

            int endOffset = Math.min(editor.getDocument().getTextLength(), startOffset + completedCharCount);
            if (endOffset <= startOffset) return List.of();

            String completedText = editor.getDocument().getText(new TextRange(startOffset, endOffset));
            List<KeyStroke> keys = new ArrayList<>(completedText.length());
            for (int i = 0; i < completedText.length(); i++) {
                keys.add(KeyStroke.getKeyStroke(completedText.charAt(i)));
            }

            int caretShift = completedCharCount - (caretOffset - startOffset);
            if (caretShift > 0) {
                KeyStroke leftArrow = KeyStroke.getKeyStroke(KeyEvent.VK_LEFT, 0);
                for (int i = 0; i < caretShift; i++) keys.add(leftArrow);
            }
            return keys;
        }

        void dispose() {
            startMarker.dispose();
        }
    }
}
