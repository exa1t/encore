package com.ytmrs.app;

import android.content.Context;
import android.text.Editable;
import android.text.InputType;
import android.text.Selection;
import android.view.KeyEvent;
import android.view.View;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;

/**
 * What the on-screen keyboard types into. NativeActivity gives a keyboard no text box,
 * only key presses, so a keyboard that composes words (Vietnamese Telex in Laban Key,
 * Korean, Japanese, word predictions) or types letters no key press makes ("ế") lost
 * them. This invisible view takes the keyboard instead and hands the Rust side what it
 * commits and composes, which egui's text fields take as IME input.
 *
 * Its own copy of the text (the connection's Editable) starts empty each time the
 * keyboard opens, so what the keyboard reads back is what was typed since.
 */
final class KeyboardView extends View {
    // The kinds nativeIme passes, as src/android/platform.rs reads them.
    static final int COMMIT = 0, COMPOSE = 1, DELETE = 2, ENTER = 3;

    static native void nativeIme(int kind, String text, int before, int after);

    private final InputMethodManager imm;

    KeyboardView(Context context) {
        super(context);
        imm = (InputMethodManager) context.getSystemService(Context.INPUT_METHOD_SERVICE);
        setFocusable(true);
        setFocusableInTouchMode(true);
    }

    @Override
    public boolean onCheckIsTextEditor() {
        return true;
    }

    @Override
    public InputConnection onCreateInputConnection(EditorInfo info) {
        info.inputType = InputType.TYPE_CLASS_TEXT;
        info.imeOptions = EditorInfo.IME_ACTION_SEARCH | EditorInfo.IME_FLAG_NO_EXTRACT_UI | EditorInfo.IME_FLAG_NO_FULLSCREEN;
        info.initialSelStart = 0;
        info.initialSelEnd = 0;
        return new Connection(this);
    }

    /** A text field took focus, or was tapped again after the keyboard was put away. */
    void show() {
        requestFocus();
        imm.restartInput(this);
        imm.showSoftInput(this, 0);
    }

    void hide() {
        imm.hideSoftInputFromWindow(getWindowToken(), 0);
        clearFocus();
    }

    private static final class Connection extends BaseInputConnection {
        Connection(View view) {
            super(view, true);
        }

        @Override
        public boolean commitText(CharSequence text, int newCursorPosition) {
            nativeIme(COMMIT, text.toString(), 0, 0);
            return super.commitText(text, newCursorPosition);
        }

        @Override
        public boolean setComposingText(CharSequence text, int newCursorPosition) {
            nativeIme(COMPOSE, text.toString(), 0, 0);
            return super.setComposingText(text, newCursorPosition);
        }

        /** The word being composed is kept as it is. */
        @Override
        public boolean finishComposingText() {
            Editable e = getEditable();
            int start = getComposingSpanStart(e), end = getComposingSpanEnd(e);
            if (start >= 0 && end >= 0 && start != end) {
                nativeIme(COMMIT, e.subSequence(Math.min(start, end), Math.max(start, end)).toString(), 0, 0);
            }
            return super.finishComposingText();
        }

        /** Text already typed becomes the word being composed again (Telex adding a tone). */
        @Override
        public boolean setComposingRegion(int start, int end) {
            Editable e = getEditable();
            int a = Math.max(0, Math.min(start, end)), b = Math.min(e.length(), Math.max(start, end));
            int cursor = Selection.getSelectionEnd(e);
            if (a < b && cursor >= 0) {
                nativeIme(DELETE, "", Math.max(0, cursor - a), Math.max(0, b - cursor));
                nativeIme(COMPOSE, e.subSequence(a, b).toString(), 0, 0);
            }
            return super.setComposingRegion(start, end);
        }

        @Override
        public boolean deleteSurroundingText(int beforeLength, int afterLength) {
            nativeIme(DELETE, "", beforeLength, afterLength);
            return super.deleteSurroundingText(beforeLength, afterLength);
        }

        /** The keyboard's Search (or Enter) key. */
        @Override
        public boolean performEditorAction(int actionCode) {
            nativeIme(ENTER, "", 0, 0);
            return true;
        }

        /**
         * Key presses (Backspace, and letters from keyboards that send them) go to the
         * Rust side as they did; the copy here follows, for what the keyboard reads back.
         */
        @Override
        public boolean sendKeyEvent(KeyEvent event) {
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                Editable e = getEditable();
                int start = Selection.getSelectionStart(e), end = Selection.getSelectionEnd(e);
                if (start >= 0 && end >= 0) {
                    int a = Math.min(start, end), b = Math.max(start, end);
                    if (event.getKeyCode() == KeyEvent.KEYCODE_DEL) {
                        if (a == b && a > 0) a--;
                        e.delete(a, b);
                    } else if (event.getUnicodeChar() != 0) {
                        e.replace(a, b, String.valueOf((char) event.getUnicodeChar()));
                    }
                }
            }
            return super.sendKeyEvent(event);
        }
    }
}
