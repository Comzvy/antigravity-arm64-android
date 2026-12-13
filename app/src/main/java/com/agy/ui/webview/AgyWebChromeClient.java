package com.agy.ui.webview;

import android.net.Uri;
import android.os.Message;
import android.util.Log;
import android.webkit.ConsoleMessage;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebView;

import com.agy.ui.MainActivity;
import com.agy.util.SensitiveDataRedactor;
import com.agy.util.TrustedCoreOrigin;

import java.net.URI;
import java.net.URISyntaxException;

/** Routes console output to logcat, popups to PopupWindowHandler, file chooser and media permissions to MainActivity. */
public final class AgyWebChromeClient extends WebChromeClient {

    private static final String TAG = "WebViewHost";

    public interface FileChooserCallback {
        boolean onShowFileChooser(WebView webView, ValueCallback<Uri[]> filePathCallback,
                                  FileChooserParams fileChooserParams);
    }

    private final PopupWindowHandler popupHandler;
    private final FileChooserCallback fileChooserCallback;
    private final boolean remoteRelayScoped;
    private final int scopedRemoteRelayPort;

    /** Upper bound for how long a pending chooser may keep content:// access enabled. */
    private static final long CHOOSER_ACCESS_TIMEOUT_MS = 5 * 60 * 1000L;

    /**
     * Identifies the most recent chooser request, so a stale timeout cannot revoke the
     * access granted to a newer one.
     */
    private int chooserGeneration;

    public AgyWebChromeClient(PopupWindowHandler popupHandler, FileChooserCallback fileChooserCallback) {
        this(popupHandler, fileChooserCallback, false, -1);
    }

    public AgyWebChromeClient(PopupWindowHandler popupHandler) {
        this(popupHandler, null, false, -1);
    }

    private AgyWebChromeClient(PopupWindowHandler popupHandler,
                               FileChooserCallback fileChooserCallback,
                               boolean remoteRelayScoped,
                               int scopedRemoteRelayPort) {
        this.popupHandler = popupHandler;
        this.fileChooserCallback = fileChooserCallback;
        this.remoteRelayScoped = remoteRelayScoped;
        this.scopedRemoteRelayPort = scopedRemoteRelayPort;
    }

    /**
     * Creates a WebChromeClient for the Remote Desktop relay WebView, scoped strictly
     * to {@code http://127.0.0.1:<remoteRelayPort>} instead of the local core HTTPS origin.
     */
    public static AgyWebChromeClient forRemoteRelayOrigin(PopupWindowHandler popupHandler,
                                                          FileChooserCallback fileChooserCallback,
                                                          int remoteRelayPort) {
        return new AgyWebChromeClient(popupHandler, fileChooserCallback, true, remoteRelayPort);
    }

    @Override
    public boolean onConsoleMessage(ConsoleMessage cm) {
        if (cm != null) {
            String msg = SensitiveDataRedactor.redactLine(cm.message());
            String src = SensitiveDataRedactor.safeUrl(cm.sourceId());
            int line = cm.lineNumber();
            ConsoleMessage.MessageLevel lvl = cm.messageLevel();
            String tag = "AGY_JS";
            if (lvl == ConsoleMessage.MessageLevel.ERROR) {
                Log.e(tag, "[" + src + ":" + line + "] " + msg);
            } else if (lvl == ConsoleMessage.MessageLevel.WARNING) {
                Log.w(tag, "[" + src + ":" + line + "] " + msg);
            } else {
                Log.i(tag, "[" + src + ":" + line + "] " + msg);
            }
        }
        return true;
    }

    @Override
    public boolean onCreateWindow(WebView parent, boolean isDialog, boolean isUserGesture,
                                  Message resultMsg) {
        return popupHandler.handle(parent, isDialog, isUserGesture, resultMsg);
    }

    @Override
    public boolean onShowFileChooser(WebView webView, ValueCallback<Uri[]> filePathCallback,
                                      FileChooserParams fileChooserParams) {
        // WebSettingsFactory keeps content:// access off by default; it is granted only for
        // the lifetime of one chooser request, because the picker hands back content:// URIs
        // that the page can only load while that access is enabled.
        final int generation = ++chooserGeneration;
        WebSettingsFactory.setFileChooserAccess(webView, true);
        scheduleChooserAccessReset(webView, generation);
        ValueCallback<Uri[]> scoped =
                new ScopedFileChooserCallback(webView, filePathCallback, this, generation);
        if (fileChooserCallback != null) {
            boolean handled = fileChooserCallback.onShowFileChooser(webView, scoped, fileChooserParams);
            if (!handled) {
                WebSettingsFactory.setFileChooserAccess(webView, false);
            }
            return handled;
        }
        boolean handled = super.onShowFileChooser(webView, scoped, fileChooserParams);
        if (!handled) {
            WebSettingsFactory.setFileChooserAccess(webView, false);
        }
        return handled;
    }

    /** Last-resort reset so a chooser whose callback never fires cannot leave access on. */
    private void scheduleChooserAccessReset(final WebView webView, final int generation) {
        if (webView == null) {
            return;
        }
        webView.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (generation == chooserGeneration) {
                    WebSettingsFactory.setFileChooserAccess(webView, false);
                }
            }
        }, CHOOSER_ACCESS_TIMEOUT_MS);
    }

    /**
     * Turns content:// access off again as soon as the picker delivers (or cancels).
     * A superseded request (one cancelled when a newer chooser opens) must not revoke the
     * access that the newer request granted, hence the generation check.
     */
    private static final class ScopedFileChooserCallback implements ValueCallback<Uri[]> {

        private final WebView webView;
        private final ValueCallback<Uri[]> delegate;
        private final AgyWebChromeClient owner;
        private final int generation;
        private boolean delivered;

        ScopedFileChooserCallback(WebView webView, ValueCallback<Uri[]> delegate,
                                  AgyWebChromeClient owner, int generation) {
            this.webView = webView;
            this.delegate = delegate;
            this.owner = owner;
            this.generation = generation;
        }

        @Override
        public void onReceiveValue(Uri[] value) {
            if (!delivered) {
                delivered = true;
                if (generation == owner.chooserGeneration) {
                    WebSettingsFactory.setFileChooserAccess(webView, false);
                }
            }
            if (delegate != null) {
                delegate.onReceiveValue(value);
            }
        }
    }

    /**
     * Pure-Java origin validation for WebView media permissions (usable on pure JVM tests
     * and Android runtime). Only the exact local core origin ({@code https://127.0.0.1:<port>})
     * with no userInfo is trusted; arbitrary {@code https://} iframes and other loopback ports
     * are denied.
     */
    public static boolean isTrustedOriginParts(String scheme, String host, String userInfo,
                                               int port, int expectedPort) {
        return expectedPort > 0
                && expectedPort <= 65535
                && "https".equalsIgnoreCase(scheme)
                && "127.0.0.1".equals(host)
                && userInfo == null
                && port == expectedPort;
    }

    /**
     * Pure-Java origin URL validator for {@link PermissionRequest#getOrigin()} string forms.
     * Rejects {@code null}, empty, control/whitespace characters, opaque URIs ({@code about:blank},
     * {@code file:}, {@code javascript:}), userInfo-bearing authorities, and non-matching
     * schemes/hosts/ports.
     */
    public static boolean isTrustedPermissionOriginUrl(String originUrl, int expectedPort) {
        if (originUrl == null || originUrl.isEmpty() || expectedPort <= 0 || expectedPort > 65535) {
            return false;
        }
        for (int i = 0; i < originUrl.length(); i++) {
            char c = originUrl.charAt(i);
            if (c <= 0x20 || c == 0x7F) {
                return false;
            }
        }
        try {
            URI uri = new URI(originUrl);
            if (uri.isOpaque() || uri.getRawUserInfo() != null) {
                return false;
            }
            if (!("127.0.0.1:" + expectedPort).equals(uri.getRawAuthority())) {
                return false;
            }
            return isTrustedOriginParts(uri.getScheme(), uri.getHost(), uri.getUserInfo(),
                    uri.getPort(), expectedPort);
        } catch (URISyntaxException e) {
            return false;
        }
    }

    /** Android runtime origin check combining {@link TrustedCoreOrigin} and exact authority checks. */
    public static boolean isTrustedPermissionOrigin(Uri origin, int expectedPort) {
        if (origin == null || expectedPort <= 0 || expectedPort > 65535) {
            return false;
        }
        if (!TrustedCoreOrigin.matches(origin, expectedPort)) {
            return false;
        }
        if (!("127.0.0.1:" + expectedPort).equals(origin.getEncodedAuthority())) {
            return false;
        }
        return isTrustedOriginParts(origin.getScheme(), origin.getHost(), origin.getUserInfo(),
                origin.getPort(), expectedPort);
    }

    /**
     * Pure-Java origin validation for the embedded Remote Desktop relay WebView
     * ({@code http://127.0.0.1:<expectedRelayPort>} with no userInfo).
     */
    public static boolean isTrustedRemoteRelayOriginParts(String scheme, String host, String userInfo,
                                                          int port, int expectedRelayPort) {
        return expectedRelayPort > 0
                && expectedRelayPort <= 65535
                && "http".equalsIgnoreCase(scheme)
                && "127.0.0.1".equals(host)
                && userInfo == null
                && port == expectedRelayPort;
    }

    /** Pure-Java origin URL validator for the Remote Desktop relay origin. */
    public static boolean isTrustedRemoteRelayOriginUrl(String originUrl, int expectedRelayPort) {
        if (originUrl == null || originUrl.isEmpty()
                || expectedRelayPort <= 0 || expectedRelayPort > 65535) {
            return false;
        }
        for (int i = 0; i < originUrl.length(); i++) {
            char c = originUrl.charAt(i);
            if (c <= 0x20 || c == 0x7F) {
                return false;
            }
        }
        try {
            URI uri = new URI(originUrl);
            if (uri.isOpaque() || uri.getRawUserInfo() != null) {
                return false;
            }
            if (!("127.0.0.1:" + expectedRelayPort).equals(uri.getRawAuthority())) {
                return false;
            }
            return isTrustedRemoteRelayOriginParts(uri.getScheme(), uri.getHost(), uri.getUserInfo(),
                    uri.getPort(), expectedRelayPort);
        } catch (URISyntaxException e) {
            return false;
        }
    }

    /** Android runtime origin validator for the Remote Desktop relay WebView. */
    public static boolean isTrustedRemoteRelayOrigin(Uri origin, int expectedRelayPort) {
        if (origin == null || expectedRelayPort <= 0 || expectedRelayPort > 65535) {
            return false;
        }
        if (!("127.0.0.1:" + expectedRelayPort).equals(origin.getEncodedAuthority())) {
            return false;
        }
        return isTrustedRemoteRelayOriginParts(origin.getScheme(), origin.getHost(), origin.getUserInfo(),
                origin.getPort(), expectedRelayPort);
    }

    /**
     * Pure-Java validator for {@link MainActivity}: trusts the local core HTTPS origin or,
     * only while the RemoteRelayServer is running, its exact bound loopback HTTP origin.
     */
    public static boolean isTrustedAppPermissionOriginUrl(String originUrl,
                                                          int coreHttpsPort,
                                                          int activeRemoteRelayPort) {
        return isTrustedPermissionOriginUrl(originUrl, coreHttpsPort)
                || (activeRemoteRelayPort > 0
                        && isTrustedRemoteRelayOriginUrl(originUrl, activeRemoteRelayPort));
    }

    /** Android runtime validator for {@link MainActivity} permission handling. */
    public static boolean isTrustedAppPermissionOrigin(Uri origin,
                                                       int coreHttpsPort,
                                                       int activeRemoteRelayPort) {
        return isTrustedPermissionOrigin(origin, coreHttpsPort)
                || (activeRemoteRelayPort > 0
                        && isTrustedRemoteRelayOrigin(origin, activeRemoteRelayPort));
    }

    private static void denyQuietly(PermissionRequest request) {
        try {
            request.deny();
        } catch (Throwable t) {
            Log.w(TAG, "onPermissionRequest deny failed: " + t.getMessage());
        }
    }

    @Override
    public void onPermissionRequest(final PermissionRequest request) {
        if (request == null) {
            return;
        }
        Uri origin = request.getOrigin();
        MainActivity act = MainActivity.activeActivity;
        if (act == null) {
            Log.w(TAG, "onPermissionRequest denied: no active MainActivity for origin="
                    + SensitiveDataRedactor.safeUrl(origin != null ? origin.toString() : null));
            denyQuietly(request);
            return;
        }
        if (remoteRelayScoped) {
            int activeRelayPort = act.getActiveRemoteRelayPort();
            if (scopedRemoteRelayPort <= 0
                    || activeRelayPort != scopedRemoteRelayPort
                    || !isTrustedRemoteRelayOrigin(origin, scopedRemoteRelayPort)) {
                Log.w(TAG, "onPermissionRequest denied untrusted remote origin="
                        + SensitiveDataRedactor.safeUrl(origin != null ? origin.toString() : null)
                        + " expectedRelayPort=" + scopedRemoteRelayPort
                        + " activeRelayPort=" + activeRelayPort);
                denyQuietly(request);
                return;
            }
        } else {
            int expectedPort = act.getTrustedCorePort();
            if (!isTrustedPermissionOrigin(origin, expectedPort)) {
                Log.w(TAG, "onPermissionRequest denied untrusted origin="
                        + SensitiveDataRedactor.safeUrl(origin != null ? origin.toString() : null)
                        + " expectedPort=" + expectedPort);
                denyQuietly(request);
                return;
            }
        }
        act.handleWebPermissionRequest(request);
    }

    @Override
    public void onPermissionRequestCanceled(PermissionRequest request) {
        super.onPermissionRequestCanceled(request);
        MainActivity act = MainActivity.activeActivity;
        if (act != null) {
            act.cancelWebPermissionRequest(request);
        }
    }
}
