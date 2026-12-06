package com.agy.ui.webview;

import android.content.Context;
import android.graphics.Bitmap;
import android.net.http.SslError;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.util.Log;
import android.webkit.SslErrorHandler;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import com.agy.oauth.OAuthManager;
import com.agy.util.SensitiveDataRedactor;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Handles {@code window.open}: the popup is a transient, sandboxed WebView whose
 * valid {@code http(s)} navigations are handed off to the external browser (Google
 * blocks WebView OAuth) and whose WebView is always destroyed on redirect, close,
 * blocked scheme, TLS error, or idle timeout.
 */
public final class PopupWindowHandler {

    private static final String TAG = "WebViewHost";
    static final long POPUP_TIMEOUT_MS = 15_000L;

    enum PopupUrlAction {
        ALLOW_BLANK,
        OPEN_EXTERNAL,
        BLOCK
    }

    private final Context context;
    private final OAuthManager oauth;

    public PopupWindowHandler(Context context, OAuthManager oauth) {
        this.context = context;
        this.oauth = oauth;
    }

    /**
     * Pure-Java popup URL classification: allows {@code about:blank} as an initial
     * placeholder, forwards valid non-credential {@code http://}/{@code https://} URLs
     * to the external browser, and blocks {@code file://}, {@code javascript:},
     * {@code content://}, {@code data:}, {@code intent:}, control chars, and malformed URLs.
     */
    static PopupUrlAction classifyPopupUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isEmpty()) {
            return PopupUrlAction.BLOCK;
        }
        for (int i = 0; i < rawUrl.length(); i++) {
            char c = rawUrl.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                return PopupUrlAction.BLOCK;
            }
        }
        String trimmed = rawUrl.trim();
        if (trimmed.isEmpty()) {
            return PopupUrlAction.BLOCK;
        }
        if ("about:blank".equalsIgnoreCase(trimmed)) {
            return PopupUrlAction.ALLOW_BLANK;
        }
        int cut = trimmed.length();
        int q = trimmed.indexOf('?');
        if (q >= 0 && q < cut) {
            cut = q;
        }
        int h = trimmed.indexOf('#');
        if (h >= 0 && h < cut) {
            cut = h;
        }
        String prefix = trimmed.substring(0, cut);
        for (int i = 0; i < prefix.length(); i++) {
            if (prefix.charAt(i) <= 0x20) {
                return PopupUrlAction.BLOCK;
            }
        }
        try {
            URI uri = new URI(prefix);
            if (uri.isOpaque() || uri.getRawUserInfo() != null) {
                return PopupUrlAction.BLOCK;
            }
            String scheme = uri.getScheme();
            if (!("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))) {
                return PopupUrlAction.BLOCK;
            }
            String lower = prefix.toLowerCase(java.util.Locale.US);
            if (!(lower.startsWith("http://") || lower.startsWith("https://"))) {
                return PopupUrlAction.BLOCK;
            }
            String authority = uri.getRawAuthority();
            if (authority == null || authority.isEmpty() || authority.indexOf('@') >= 0) {
                return PopupUrlAction.BLOCK;
            }
            String host = uri.getHost();
            if (host == null || host.isEmpty()) {
                return PopupUrlAction.BLOCK;
            }
            return PopupUrlAction.OPEN_EXTERNAL;
        } catch (URISyntaxException e) {
            return PopupUrlAction.BLOCK;
        }
    }

    static void configurePopupSettings(WebSettings settings) {
        if (settings == null) {
            return;
        }
        settings.setJavaScriptEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setAllowFileAccessFromFileURLs(false);
        settings.setAllowUniversalAccessFromFileURLs(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        settings.setSupportMultipleWindows(false);
        settings.setJavaScriptCanOpenWindowsAutomatically(false);
        settings.setGeolocationEnabled(false);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            settings.setSafeBrowsingEnabled(true);
        }
    }

    public boolean handle(WebView parent, boolean isDialog, boolean isUserGesture,
                          Message resultMsg) {
        Log.i(TAG, "onCreateWindow isDialog=" + isDialog + " isUserGesture=" + isUserGesture);
        if (context == null || oauth == null
                || resultMsg == null || !(resultMsg.obj instanceof WebView.WebViewTransport)) {
            return false;
        }

        final WebView popup = new WebView(context);
        configurePopupSettings(popup.getSettings());

        final Handler mainHandler = new Handler(Looper.getMainLooper());
        final AtomicBoolean opened = new AtomicBoolean(false);
        final AtomicBoolean destroyed = new AtomicBoolean(false);
        final Runnable[] timeoutRef = new Runnable[1];

        final Runnable cleanup = new Runnable() {
            @Override
            public void run() {
                if (!destroyed.compareAndSet(false, true)) {
                    return;
                }
                Runnable timeout = timeoutRef[0];
                if (timeout != null) {
                    mainHandler.removeCallbacks(timeout);
                }
                try {
                    popup.stopLoading();
                } catch (Exception ignored) {
                }
                try {
                    popup.setWebChromeClient(null);
                    popup.setWebViewClient(null);
                    popup.destroy();
                } catch (Exception ignored) {
                }
            }
        };

        timeoutRef[0] = cleanup;
        mainHandler.postDelayed(cleanup, POPUP_TIMEOUT_MS);

        popup.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onCloseWindow(WebView window) {
                cleanup.run();
            }
        });

        popup.setWebViewClient(new WebViewClient() {
            private boolean interceptUrl(WebView v, String url, String source) {
                PopupUrlAction action = classifyPopupUrl(url);
                if (action == PopupUrlAction.ALLOW_BLANK) {
                    return false;
                }
                if (action == PopupUrlAction.OPEN_EXTERNAL) {
                    String sanitizedUrl = url.trim();
                    Log.i(TAG, "popup " + source + " -> external browser url="
                            + SensitiveDataRedactor.safeUrl(sanitizedUrl));
                    if (opened.compareAndSet(false, true)) {
                        oauth.openInBrowser(context, sanitizedUrl);
                    }
                    cleanup.run();
                    return true;
                }
                Log.w(TAG, "popup " + source + " blocked unsafe url="
                        + SensitiveDataRedactor.safeUrl(url));
                cleanup.run();
                return true;
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest request) {
                String url = request != null && request.getUrl() != null
                        ? request.getUrl().toString() : null;
                return interceptUrl(v, url, "shouldOverrideUrlLoading");
            }

            @Override
            @SuppressWarnings("deprecation")
            public boolean shouldOverrideUrlLoading(WebView v, String url) {
                return interceptUrl(v, url, "shouldOverrideUrlLoading(deprecated)");
            }

            @Override
            public void onPageStarted(WebView v, String url, Bitmap favicon) {
                interceptUrl(v, url, "onPageStarted");
            }

            @Override
            public void onReceivedSslError(WebView v, SslErrorHandler sslHandler, SslError error) {
                Log.w(TAG, "popup rejecting TLS error url="
                        + SensitiveDataRedactor.safeUrl(error != null ? error.getUrl() : null));
                if (sslHandler != null) {
                    sslHandler.cancel();
                }
                cleanup.run();
            }
        });

        ((WebView.WebViewTransport) resultMsg.obj).setWebView(popup);
        resultMsg.sendToTarget();
        return true;
    }
}
