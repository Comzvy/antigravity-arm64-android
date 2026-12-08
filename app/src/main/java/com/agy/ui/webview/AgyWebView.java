package com.agy.ui.webview;

import android.content.Context;
import android.view.ActionMode;
import android.webkit.WebView;

import com.agy.bridge.AndroidBridge;

/**
 * Host {@link WebView} subclass that delegates native text-selection
 * {@link ActionMode} callbacks through {@link TerminalActionMode} so long-pressing
 * inside the terminal exposes a native localized {@code Paste} button alongside
 * {@code Copy}, while leaving Conversation and all other views completely untouched.
 */
public class AgyWebView extends WebView {

    private final AndroidBridge bridge;

    public AgyWebView(Context context, AndroidBridge bridge) {
        super(context);
        this.bridge = bridge;
    }

    @Override
    public ActionMode startActionMode(ActionMode.Callback callback) {
        return super.startActionMode(
                TerminalActionMode.wrapCallback(getContext(), this, bridge, callback));
    }

    @Override
    public ActionMode startActionMode(ActionMode.Callback callback, int type) {
        return super.startActionMode(
                TerminalActionMode.wrapCallback(getContext(), this, bridge, callback), type);
    }
}
