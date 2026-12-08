package com.agy.ui.webview;

import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Rect;
import android.view.ActionMode;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.webkit.WebView;

import com.agy.bridge.AndroidBridge;

/**
 * Enhances Android WebView's native floating text-selection {@link ActionMode}
 * with a localized {@code Paste} action ONLY while the user is interacting with
 * the terminal ({@link AndroidBridge#isTerminalContextActive()}).
 *
 * <p>Outside the terminal (e.g. Conversation), {@link #wrapCallback} returns the
 * original {@link ActionMode.Callback} untouched. Clipboard presence is checked
 * strictly via {@link ClipboardManager#hasPrimaryClip()} and
 * {@link ClipboardManager#getPrimaryClipDescription()} so Android 12+ never
 * emits a spurious "pasted from clipboard" notification before the user taps
 * Paste.
 */
final class TerminalActionMode {

    /** Private menu ID ("AGPT") avoiding collision with {@code android.R.id.*} and Chromium IDs. */
    static final int MENU_ID_TERMINAL_PASTE = 0x41475054;

    static final String PASTE_JS =
            "(function(){try{if(window.__agTerminalMobile"
                    + "&&typeof window.__agTerminalMobile.pasteFromClipboard==='function'){"
                    + "window.__agTerminalMobile.pasteFromClipboard();"
                    + "}}catch(e){}})();";

    /** Package-private state hook enabling pure-JVM unit tests without Android stubs. */
    interface StateProvider {
        boolean isTerminalContextActive();
        boolean hasClipboardText();
    }

    /** Marker preventing double-wrapping if a ROM delegates 1-arg to 2-arg startActionMode. */
    private interface TerminalCallbackMarker {
    }

    private TerminalActionMode() {
    }

    /**
     * Wraps {@code delegate} when terminal context is active, preserving
     * {@link ActionMode.Callback2#onGetContentRect} for floating toolbar positioning.
     * Returns {@code delegate} untouched outside terminal context.
     */
    static ActionMode.Callback wrapCallback(final Context context,
                                            final WebView webView,
                                            final AndroidBridge bridge,
                                            ActionMode.Callback delegate) {
        if (delegate == null || bridge == null || !bridge.isTerminalContextActive()) {
            return delegate;
        }
        if (delegate instanceof TerminalCallbackMarker) {
            return delegate;
        }
        final StateProvider state = new StateProvider() {
            @Override
            public boolean isTerminalContextActive() {
                return bridge.isTerminalContextActive();
            }

            @Override
            public boolean hasClipboardText() {
                return hasClipboardPlainText(context);
            }
        };
        final Runnable pasteAction = new Runnable() {
            @Override
            public void run() {
                dispatchTerminalPaste(webView);
            }
        };
        final String pasteTitle = resolveSystemLabel(context, android.R.string.paste, "Paste");
        final String copyTitle = resolveSystemLabel(context, android.R.string.copy, "Copy");
        if (delegate instanceof ActionMode.Callback2) {
            return new TerminalCallback2(
                    (ActionMode.Callback2) delegate, state, pasteAction, pasteTitle, copyTitle);
        }
        return new TerminalCallback(delegate, state, pasteAction, pasteTitle, copyTitle);
    }

    /** Package-private plain-interface wrapper for pure-JVM unit tests. */
    static ActionMode.Callback wrapPlainCallback(ActionMode.Callback delegate,
                                                 StateProvider state,
                                                 Runnable pasteAction,
                                                 String pasteTitle,
                                                 String copyTitle) {
        if (delegate == null || state == null || !state.isTerminalContextActive()) {
            return delegate;
        }
        if (delegate instanceof TerminalCallbackMarker) {
            return delegate;
        }
        return new TerminalCallback(delegate, state, pasteAction, pasteTitle, copyTitle);
    }

    /**
     * Synchronizes our terminal Paste menu item idempotently.
     *
     * @return {@code true} if {@code menu} was modified.
     */
    static boolean syncPasteMenuItem(Menu menu,
                                     boolean terminalActive,
                                     boolean hasClipboardText,
                                     String localizedPasteTitle,
                                     String localizedCopyTitle) {
        if (menu == null) {
            return false;
        }
        MenuItem existingCustom = menu.findItem(MENU_ID_TERMINAL_PASTE);
        if (!terminalActive || !hasClipboardText || hasOtherVisiblePasteItem(menu, localizedPasteTitle)) {
            if (existingCustom != null) {
                menu.removeItem(MENU_ID_TERMINAL_PASTE);
                return true;
            }
            return false;
        }
        if (existingCustom != null) {
            return false;
        }
        int order = resolvePasteOrder(menu, localizedCopyTitle);
        String label = (localizedPasteTitle != null && !localizedPasteTitle.trim().isEmpty())
                ? localizedPasteTitle : "Paste";
        MenuItem added = menu.add(Menu.NONE, MENU_ID_TERMINAL_PASTE, order, label);
        if (added != null) {
            added.setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS | MenuItem.SHOW_AS_ACTION_WITH_TEXT);
        }
        return true;
    }

    /**
     * Returns {@code true} if {@code menu} already contains a visible Paste action
     * (either {@code android.R.id.paste} or Chromium's private paste item matched by label).
     */
    static boolean hasOtherVisiblePasteItem(Menu menu, String localizedPasteTitle) {
        if (menu == null) {
            return false;
        }
        int size = menu.size();
        for (int i = 0; i < size; i++) {
            MenuItem item = menu.getItem(i);
            if (item == null || item.getItemId() == MENU_ID_TERMINAL_PASTE || !item.isVisible()) {
                continue;
            }
            if (item.getItemId() == android.R.id.paste) {
                return true;
            }
            CharSequence title = item.getTitle();
            if (matchesLabel(title, localizedPasteTitle) || matchesLabel(title, "Paste")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Computes insertion order so Paste lands immediately after Copy in Android's
     * floating toolbar (same order value inserts right after existing equal-order items).
     */
    static int resolvePasteOrder(Menu menu, String localizedCopyTitle) {
        if (menu == null) {
            return Menu.NONE;
        }
        int size = menu.size();
        for (int i = 0; i < size; i++) {
            MenuItem item = menu.getItem(i);
            if (item == null || item.getItemId() == MENU_ID_TERMINAL_PASTE || !item.isVisible()) {
                continue;
            }
            if (item.getItemId() == android.R.id.copy
                    || matchesLabel(item.getTitle(), localizedCopyTitle)
                    || matchesLabel(item.getTitle(), "Copy")) {
                return item.getOrder();
            }
        }
        return Menu.NONE;
    }

    static boolean matchesLabel(CharSequence title, String expected) {
        if (title == null || expected == null) {
            return false;
        }
        String actual = title.toString().trim();
        String target = expected.trim();
        return !actual.isEmpty() && !target.isEmpty() && actual.equalsIgnoreCase(target);
    }

    /**
     * Checks clipboard metadata only (never {@code getPrimaryClip()}) so Android 12–17
     * does not trigger a clipboard access toast when opening the selection toolbar.
     */
    static boolean hasClipboardPlainText(Context context) {
        if (context == null) {
            return false;
        }
        try {
            ClipboardManager cm = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null || !cm.hasPrimaryClip()) {
                return false;
            }
            ClipDescription desc = cm.getPrimaryClipDescription();
            boolean hasDesc = desc != null;
            boolean hasPlain = hasDesc && desc.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN);
            boolean hasHtml = hasDesc && desc.hasMimeType(ClipDescription.MIMETYPE_TEXT_HTML);
            return isClipboardTextMimeType(true, hasDesc, hasPlain, hasHtml);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Pure-Java MIME predicate for clipboard Paste visibility (testable without Android stubs). */
    static boolean isClipboardTextMimeType(boolean hasPrimaryClip,
                                           boolean hasDescription,
                                           boolean hasPlainText,
                                           boolean hasHtmlText) {
        if (!hasPrimaryClip) {
            return false;
        }
        if (!hasDescription) {
            return true;
        }
        return hasPlainText || hasHtmlText;
    }

    private static String resolveSystemLabel(Context context, int resId, String fallback) {
        if (context == null) {
            return fallback;
        }
        try {
            String label = context.getString(resId);
            return (label != null && !label.trim().isEmpty()) ? label : fallback;
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static void dispatchTerminalPaste(WebView webView) {
        if (webView == null) {
            return;
        }
        try {
            webView.evaluateJavascript(PASTE_JS, null);
        } catch (Throwable ignored) {
        }
    }

    /**
     * Dismisses the native ActionMode BEFORE queuing {@code PASTE_JS} so Chromium's
     * synchronous {@code onDestroyActionMode} / unselect IPC reaches Blink before
     * {@code pasteFromClipboard()} pastes and refocuses the terminal.
     */
    static void finishAndDispatchPaste(Runnable finishAction, Runnable pasteAction) {
        if (finishAction != null) {
            try {
                finishAction.run();
            } catch (Throwable ignored) {
            }
        }
        if (pasteAction != null) {
            pasteAction.run();
        }
    }

    private static final class TerminalCallback implements ActionMode.Callback, TerminalCallbackMarker {
        private final ActionMode.Callback delegate;
        private final StateProvider state;
        private final Runnable pasteAction;
        private final String pasteTitle;
        private final String copyTitle;

        TerminalCallback(ActionMode.Callback delegate,
                         StateProvider state,
                         Runnable pasteAction,
                         String pasteTitle,
                         String copyTitle) {
            this.delegate = delegate;
            this.state = state;
            this.pasteAction = pasteAction;
            this.pasteTitle = pasteTitle;
            this.copyTitle = copyTitle;
        }

        @Override
        public boolean onCreateActionMode(ActionMode mode, Menu menu) {
            boolean created = delegate.onCreateActionMode(mode, menu);
            if (created && menu != null) {
                syncPasteMenuItem(menu, state.isTerminalContextActive(),
                        state.hasClipboardText(), pasteTitle, copyTitle);
            }
            return created;
        }

        @Override
        public boolean onPrepareActionMode(ActionMode mode, Menu menu) {
            boolean prepared = delegate.onPrepareActionMode(mode, menu);
            boolean changed = menu != null && syncPasteMenuItem(
                    menu, state.isTerminalContextActive(),
                    state.hasClipboardText(), pasteTitle, copyTitle);
            return prepared || changed;
        }

        @Override
        public boolean onActionItemClicked(final ActionMode mode, MenuItem item) {
            if (item != null && item.getItemId() == MENU_ID_TERMINAL_PASTE) {
                Runnable finishAction = mode != null ? new Runnable() {
                    @Override
                    public void run() {
                        mode.finish();
                    }
                } : null;
                finishAndDispatchPaste(finishAction, pasteAction);
                return true;
            }
            return delegate.onActionItemClicked(mode, item);
        }

        @Override
        public void onDestroyActionMode(ActionMode mode) {
            delegate.onDestroyActionMode(mode);
        }
    }

    private static final class TerminalCallback2 extends ActionMode.Callback2 implements TerminalCallbackMarker {
        private final ActionMode.Callback2 delegate2;
        private final TerminalCallback inner;

        TerminalCallback2(ActionMode.Callback2 delegate2,
                          StateProvider state,
                          Runnable pasteAction,
                          String pasteTitle,
                          String copyTitle) {
            this.delegate2 = delegate2;
            this.inner = new TerminalCallback(delegate2, state, pasteAction, pasteTitle, copyTitle);
        }

        @Override
        public boolean onCreateActionMode(ActionMode mode, Menu menu) {
            return inner.onCreateActionMode(mode, menu);
        }

        @Override
        public boolean onPrepareActionMode(ActionMode mode, Menu menu) {
            return inner.onPrepareActionMode(mode, menu);
        }

        @Override
        public boolean onActionItemClicked(ActionMode mode, MenuItem item) {
            return inner.onActionItemClicked(mode, item);
        }

        @Override
        public void onDestroyActionMode(ActionMode mode) {
            inner.onDestroyActionMode(mode);
        }

        @Override
        public void onGetContentRect(ActionMode mode, View view, Rect outRect) {
            delegate2.onGetContentRect(mode, view, outRect);
        }
    }
}
