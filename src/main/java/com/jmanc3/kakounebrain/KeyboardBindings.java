package com.jmanc3.kakounebrain;

import com.intellij.openapi.actionSystem.KeyboardShortcut;
import com.jmanc3.kakounebrain.input.implementation.KakCommand;
import com.jmanc3.kakounebrain.input.kak.KakKeyMapper;

import javax.swing.*;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;

/**
 * Registers KakouneBrain's editor-local action IDs and mode-scoped shortcut sets.
 */
public class KeyboardBindings {

    private static KeyboardShortcut sc(int keyCode, int modifiers) {
        return new KeyboardShortcut(KeyStroke.getKeyStroke(keyCode, modifiers), null);
    }

    private static KeyboardShortcut sc(int keyCode) {
        return new KeyboardShortcut(KeyStroke.getKeyStroke(keyCode, 0), null);
    }

    public interface KakAction {
        String DISPATCH_KEY = "KAK_DISPATCH_KEY";
        String CLOSE_MENU = "KAK_MENU_CLOSED";
        String ESCAPE_INSERT_MODE = "ESCAPE_INSERT_MODE";
        String NEXT_ITEM = "NEXT_ITEM";
        String PREVIOUS_ITEM = "PREVIOUS_ITEM";
    }

    public static Object[][] CustomKakActions = {
            {KakAction.DISPATCH_KEY, new KakCommand(KakAction.DISPATCH_KEY)},
            {KakAction.CLOSE_MENU, new KakCommand(KakAction.CLOSE_MENU)},
            {KakAction.ESCAPE_INSERT_MODE, new KakCommand(KakAction.ESCAPE_INSERT_MODE)},
            {KakAction.NEXT_ITEM, new KakCommand(KakAction.NEXT_ITEM)},
            {KakAction.PREVIOUS_ITEM, new KakCommand(KakAction.PREVIOUS_ITEM)},
    };

    /**
     * Shortcuts active across modes (when enabled by the action's update() check).
     */
    public static Object[][] GlobalShortcuts = {
            {KakAction.NEXT_ITEM, sc(KeyEvent.VK_N, InputEvent.CTRL_DOWN_MASK)},
            {KakAction.PREVIOUS_ITEM, sc(KeyEvent.VK_P, InputEvent.CTRL_DOWN_MASK)},
    };

    /**
     * Non-printable / modified shortcuts active only in Normal mode (when no prompt/menu is pending).
     */
    public static KeyboardShortcut[] NormalDispatchShortcuts = KakKeyMapper.normalDispatchShortcuts();

    /**
     * Shortcuts active in Insert mode (when no prompt/menu is pending).
     */
    public static Object[][] InsertShortcuts = {
            {KakAction.ESCAPE_INSERT_MODE, sc(KeyEvent.VK_ESCAPE)},
    };

    public static KeyboardShortcut[] InsertDispatchShortcuts = KakKeyMapper.insertDispatchShortcuts();

    /**
     * Shortcuts active whenever an inline prompt or next-key menu is open (highest priority).
     */
    public static KeyboardShortcut[] PendingDispatchShortcuts = KakKeyMapper.pendingDispatchShortcuts();
}
