package com.jmanc3.kakounebrain.input.implementation.other;

import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.editor.colors.EditorFontType;
import com.intellij.openapi.editor.event.VisibleAreaListener;
import com.intellij.ui.JBColor;

import javax.swing.*;
import java.awt.*;

/**
 * Renders Kakoune's inline prompt (search, select, split, keep, command, pipe) and
 * bottom-left status/recording/count badge directly on top of the editor without stealing focus.
 */
public class PromptRenderer extends JComponent {

    private static final Color NORMAL_BG = new JBColor(new Color(255, 188, 33), new Color(255, 188, 33));
    private static final Color ERROR_BG = new JBColor(new Color(230, 80, 80), new Color(200, 60, 60));
    private static final Color HINT_FG = new JBColor(new Color(90, 90, 90), new Color(70, 70, 70));

    private Editor editor;
    private VisibleAreaListener visibleAreaListener;
    private boolean isPrompt;
    private boolean isError;
    private String label = "";
    private String text = "";
    private String hint = "";
    private int cursorPos = 0;

    private int textW = 0;
    private int lineHeight = 0;
    private int lineAscent = 0;

    private static final int OFFSET_FROM_WALL = 20;
    private static final int OUTER_PAD = 5;
    private static final int BORDER = 2;
    private static final int INNER_PAD = 8;

    public PromptRenderer() {
        setOpaque(false);
    }

    public void showPrompt(Editor editor, String label, String text, int cursorPos, String defaultHint, boolean isError) {
        if (editor == null || editor.isDisposed()) return;
        this.isPrompt = true;
        this.isError = isError;
        this.label = label == null ? "" : label;
        this.text = text == null ? "" : text;
        this.hint = defaultHint == null ? "" : defaultHint;
        this.cursorPos = Math.max(0, Math.min(cursorPos, this.text.length()));
        attach(editor);
    }

    public void showStatus(Editor editor, String message, boolean isError) {
        if (editor == null || editor.isDisposed()) return;
        this.isPrompt = false;
        this.isError = isError;
        this.label = "";
        this.text = message == null ? "" : message;
        this.hint = "";
        this.cursorPos = 0;
        attach(editor);
    }

    private void detachListener() {
        if (editor != null && visibleAreaListener != null && !editor.isDisposed()) {
            editor.getScrollingModel().removeVisibleAreaListener(visibleAreaListener);
        }
        visibleAreaListener = null;
    }

    private void attach(Editor editor) {
        detachListener();
        if (getParent() != null) getParent().remove(this);
        this.editor = editor;
        JComponent content = editor.getContentComponent();
        content.remove(this);
        content.add(this);
        visibleAreaListener = event -> {
            setBounds(0, 0, content.getWidth(), content.getHeight());
            content.repaint();
        };
        editor.getScrollingModel().addVisibleAreaListener(visibleAreaListener);

        Font font = editor.getColorsScheme().getFont(EditorFontType.PLAIN);
        FontMetrics fm = editor.getComponent().getFontMetrics(font);
        lineHeight = fm.getHeight();
        lineAscent = fm.getAscent();
        String displayed = isPrompt
                ? (label + " " + (text.isEmpty() ? hint : text) + " ")
                : text;
        textW = Math.max(fm.stringWidth(displayed), isPrompt ? fm.stringWidth(label + "   ") : 0);

        setBounds(0, 0, content.getWidth(), content.getHeight());
        content.repaint();
    }

    public boolean isForEditor(Editor editor) {
        return editor != null && this.editor == editor;
    }

    public void hideIt(Editor editor) {
        if (isForEditor(editor)) clear();
    }

    public void clear() {
        detachListener();
        Container parent = getParent();
        if (parent != null) {
            parent.remove(this);
            parent.revalidate();
            parent.repaint();
        }
        editor = null;
        isPrompt = false;
        isError = false;
        label = "";
        text = "";
        hint = "";
        cursorPos = 0;
        setBounds(0, 0, 0, 0);
    }

    @Override
    protected void paintChildren(Graphics g) {
        if (editor == null || (!isPrompt && text.isEmpty())) return;
        Container parent = getParent();
        if (parent == null || parent.getParent() == null) return;
        super.paintChildren(g);

        Color bg = isError ? ERROR_BG : NORMAL_BG;
        int boxW = textW + (OUTER_PAD + BORDER + INNER_PAD) * 2;
        int boxH = lineHeight + (OUTER_PAD + BORDER + INNER_PAD) * 2;
        int boxX = OFFSET_FROM_WALL - parent.getX();
        int boxY = parent.getParent().getHeight() - OFFSET_FROM_WALL - boxH - parent.getY();

        g.setColor(Color.BLACK);
        g.fillRect(boxX + 2, boxY + 2, boxW, boxH);
        g.setColor(bg);
        g.fillRect(boxX, boxY, boxW, boxH);

        boxX += OUTER_PAD;
        boxY += OUTER_PAD;
        boxW -= OUTER_PAD * 2;
        boxH -= OUTER_PAD * 2;
        g.setColor(Color.BLACK);
        g.fillRect(boxX, boxY, boxW, boxH);

        boxX += BORDER;
        boxY += BORDER;
        boxW -= BORDER * 2;
        boxH -= BORDER * 2;
        g.setColor(bg);
        g.fillRect(boxX, boxY, boxW, boxH);

        int textX = boxX + INNER_PAD;
        int baselineY = boxY + INNER_PAD + lineAscent;
        ((Graphics2D) g).setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        Font font = editor.getColorsScheme().getFont(EditorFontType.PLAIN);
        g.setFont(font);
        FontMetrics fm = g.getFontMetrics(font);

        if (!isPrompt) {
            g.setColor(isError ? Color.WHITE : Color.BLACK);
            g.drawString(text, textX, baselineY);
            return;
        }

        String prefix = label.isEmpty() ? "" : label + " ";
        g.setColor(isError ? Color.WHITE : Color.BLACK);
        g.drawString(prefix, textX, baselineY);
        int inputX = textX + fm.stringWidth(prefix);

        if (text.isEmpty() && !hint.isEmpty()) {
            g.setColor(isError ? new Color(255, 220, 220) : HINT_FG);
            g.drawString(hint, inputX, baselineY);
        } else {
            g.drawString(text, inputX, baselineY);
        }

        int cursorX = inputX + fm.stringWidth(text.substring(0, cursorPos));
        int charW = cursorPos < text.length() ? fm.charWidth(text.charAt(cursorPos)) : fm.charWidth(' ');
        g.setColor(Color.BLACK);
        g.fillRect(cursorX, boxY + INNER_PAD, Math.max(charW, 2), lineHeight);
        if (cursorPos < text.length()) {
            g.setColor(bg);
            g.drawString(String.valueOf(text.charAt(cursorPos)), cursorX, baselineY);
        }
    }
}
