package com.jmanc3.kakounebrain.input.implementation.other;

import com.intellij.openapi.editor.CaretVisualAttributes;
import com.intellij.ui.JBColor;
import com.jmanc3.kakounebrain.input.kak.KakEditorState;

import java.awt.*;

public class State {

    public static final CaretVisualAttributes NORMAL_CARET = new CaretVisualAttributes(JBColor.RED,
            CaretVisualAttributes.Weight.HEAVY, CaretVisualAttributes.Shape.BLOCK, 1F);
    public static final CaretVisualAttributes SECONDARY_NORMAL_CARET = new CaretVisualAttributes(
            new JBColor(new Color(0, 120, 215), new Color(80, 170, 255)),
            CaretVisualAttributes.Weight.NORMAL, CaretVisualAttributes.Shape.BLOCK, 1F);
    public static final CaretVisualAttributes INSERT_CARET = new CaretVisualAttributes(JBColor.GREEN,
            CaretVisualAttributes.Weight.HEAVY, CaretVisualAttributes.Shape.BLOCK, 1F);
    public static final CaretVisualAttributes SECONDARY_INSERT_CARET = new CaretVisualAttributes(
            new JBColor(new Color(0, 160, 120), new Color(80, 210, 170)),
            CaretVisualAttributes.Weight.NORMAL, CaretVisualAttributes.Shape.BLOCK, 1F);

    public enum Mode {
        NORMAL,
        INSERT,
        ALL
    }

    public Mode mode = Mode.NORMAL;

    public Mode savedMode = Mode.NORMAL;

    /** Offset of the last document modification, or -1 if none yet (used by g.). */
    public int previousTextChange = -1;

    /** Tracks an adjacent 'j' typed across carets in Insert mode for the 'jk' dismiss chord. */
    public int[] pendingJOffsets = null;
    public long pendingJStamp = -1;

    public final KakEditorState kak = new KakEditorState();

    public void resetTyping() {
        pendingJOffsets = null;
        pendingJStamp = -1;
    }

    public void dispose() {
        kak.dispose();
    }
}
