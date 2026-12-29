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
 * them. This invisible view takes the keyboard instead, keeps the text the keyboard
 * writes, and hands the Rust side each change to it as letters deleted and typed, which
 * egui's text fields take as IME input.
 *
 * Its own copy of the text (the connection's Editable) starts empty each time the
 * keyboard opens, so what the keyboard reads back is what was typed since. It's emptied
 * again when the field is tapped or searched from, as the field's text may have changed
 * without the keyboard (cleared with its ✕, a search run): composing on old text the
 * field no longer has put words together wrong, and Telex's tones on the wrong letters.
 */
final class KeyboardView extends View {
    // The kinds nativeIme passes, as src/android/platform.rs reads them.
    static final int COMMIT = 0, COMPOSE = 1, DELETE = 2, ENTER = 3;

    static native void nativeIme(int kind, String text, int before, int after);

    private final InputMethodManager imm;

    KeyboardView(Context context) {
        super(context);
        imm = (InputMethodManager) context.getSystemService(Context.INPUT_METHOD_SERVICE);
        takesFocus(false);
    }

    /**
     * It can only have the window's focus while a text field wants the keyboard. As the
     * window's one view that takes focus, Android gave it back whenever the app came to the
     * front, and the keyboard opened over whatever page was up.
     */
    private void takesFocus(boolean on) {
        setFocusable(on);
        setFocusableInTouchMode(on);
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

    /**
     * The field's text changed without the keyboard (cleared with its ✕, a search run,
     * a tap that may have moved the cursor): start the keyboard over on an empty copy,
     * as Android's own text boxes do when their text is set. Only while the keyboard is
     * on this view; posted, as the keyboard may be in the middle of a call to us.
     */
    private void forget() {
        post(() -> {
            if (wanted && hasFocus()) imm.restartInput(this);
        });
    }

    /** Whether a text field wants the keyboard: a late retry of show() checks it. */
    private boolean wanted;

    /**
     * A text field took focus, or the app was tapped while one has it. Either way the
     * keyboard starts over on an empty copy of the text, without the focus going anywhere
     * (dropping it and taking it back had Laban Key close). Asked again a moment later, as
     * some keyboards drop a show that comes while they're still settling.
     */
    void show() {
        wanted = true;
        takesFocus(true);
        if (!hasFocus()) {
            requestFocus();
            imm.restartInput(this);
        } else {
            forget();
        }
        imm.showSoftInput(this, 0);
        postDelayed(() -> {
            if (wanted && hasFocus()) imm.showSoftInput(this, 0);
        }, 200);
    }

    void hide() {
        wanted = false;
        imm.hideSoftInputFromWindow(getWindowToken(), 0);
        clearFocus();
        takesFocus(false);
    }

    private static final class Connection extends BaseInputConnection {
        private final KeyboardView view;
        /** The copy of the text as the field was last given it. */
        private String shown = "";
        /** Inside a keyboard's batch edit: the field is told once it ends. */
        private int batch;

        Connection(KeyboardView view) {
            super(view, true);
            this.view = view;
        }

        /**
         * Give the field what changed in the copy since it was last told: the letters past
         * the part both still share are deleted, and the new ones typed. Whichever way a
         * keyboard edits (commits, composing, Telex putting a tone on a letter typed
         * earlier, replaceText on newer Android), the field ends up with the same text.
         */
        void sync() {
            if (batch > 0) return;
            Editable e = getEditable();
            if (e == null) return;
            String now = e.toString();
            if (now.equals(shown)) return;
            int same = 0, max = Math.min(now.length(), shown.length());
            while (same < max && now.charAt(same) == shown.charAt(same)) same++;
            // Never half a character outside the Basic Multilingual Plane (emoji).
            if (same > 0 && Character.isHighSurrogate(now.charAt(same - 1))) same--;
            int gone = shown.codePointCount(same, shown.length());
            if (gone > 0) nativeIme(DELETE, "", gone, 0);
            String typed = now.substring(same);
            if (!typed.isEmpty()) nativeIme(COMMIT, typed, 0, 0);
            shown = now;
        }

        @Override
        public boolean beginBatchEdit() {
            batch++;
            return super.beginBatchEdit();
        }

        @Override
        public boolean endBatchEdit() {
            boolean more = super.endBatchEdit();
            batch = Math.max(0, batch - 1);
            sync();
            return more;
        }

        @Override
        public boolean commitText(CharSequence text, int newCursorPosition) {
            boolean ok = super.commitText(text, newCursorPosition);
            sync();
            return ok;
        }

        @Override
        public boolean setComposingText(CharSequence text, int newCursorPosition) {
            boolean ok = super.setComposingText(text, newCursorPosition);
            sync();
            return ok;
        }

        @Override
        public boolean finishComposingText() {
            boolean ok = super.finishComposingText();
            sync();
            return ok;
        }

        @Override
        public boolean setComposingRegion(int start, int end) {
            boolean ok = super.setComposingRegion(start, end);
            sync();
            return ok;
        }

        @Override
        public boolean deleteSurroundingText(int beforeLength, int afterLength) {
            boolean ok = super.deleteSurroundingText(beforeLength, afterLength);
            sync();
            return ok;
        }

        @Override
        public boolean deleteSurroundingTextInCodePoints(int beforeLength, int afterLength) {
            boolean ok = super.deleteSurroundingTextInCodePoints(beforeLength, afterLength);
            sync();
            return ok;
        }

        @Override
        public boolean replaceText(int start, int end, CharSequence text, int newCursorPosition, android.view.inputmethod.TextAttribute textAttribute) {
            boolean ok = super.replaceText(start, end, text, newCursorPosition, textAttribute);
            sync();
            return ok;
        }

        @Override
        public boolean commitCompletion(android.view.inputmethod.CompletionInfo text) {
            boolean ok = super.commitCompletion(text);
            sync();
            return ok;
        }

        /** The keyboard's Search (or Enter) key. */
        @Override
        public boolean performEditorAction(int actionCode) {
            sync();
            nativeIme(ENTER, "", 0, 0);
            view.forget();
            return true;
        }

        /**
         * Key presses (Backspace, and letters from keyboards that send them) go to the
         * Rust side as they did; the copy here follows, for what the keyboard reads back,
         * and counts as given to the field already.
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
                    shown = e.toString();
                }
            }
            return super.sendKeyEvent(event);
        }
    }
}
