package com.agy.remote;

import android.annotation.SuppressLint;
import android.content.ComponentCallbacks2;
import android.graphics.Bitmap;
import android.net.Uri;
import android.util.Log;
import android.view.View;
import android.webkit.DownloadListener;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebStorage;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.Toast;

import com.agy.bridge.AndroidBridge;
import com.agy.oauth.OAuthManager;
import com.agy.theme.ThemeColors;
import com.agy.theme.ThemeManager;
import com.agy.ui.MainActivity;
import com.agy.ui.download.FileDownloader;
import com.agy.ui.lifecycle.BackNavigator;
import com.agy.ui.webview.AgyWebChromeClient;
import com.agy.ui.webview.PopupWindowHandler;
import com.agy.ui.webview.WebSettingsFactory;
import com.agy.util.ViewParams;

import org.json.JSONObject;

import java.security.SecureRandom;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Dual-WebView Native Remote Desktop Workspace Host.
 *
 * Hosts a full-screen isolated WebView running our own bundled assets/web/ UI
 * on http://127.0.0.1:45162 with isRemoteControl=true, multiplexed through
 * {@link RemoteRelayServer} to Google's Antigravity Remote Control Relay API.
 *
 * Zero browser toolbar and zero external browser redirects: Desktop projects
 * and conversations appear natively inside the Antigravity app, strictly
 * separated from the local Android WebView workspace.
 */
public final class RemoteSessionHost {

    private static final String TAG = "RemoteSessionHost";

    private final MainActivity activity;
    private final ThemeManager themeManager;
    private final OAuthManager oauthManager;
    private final AgyWebChromeClient.FileChooserCallback fileChooserCallback;

    private final RemoteAuthClient authClient;
    private final RemoteRelayClient relayClient;
    private final RemoteRelayServer relayServer;
    private final RemoteByokCoordinator byokCoordinator;
    private final String remoteBridgeToken;
    private final RemoteWorkspaceBridge workspaceBridge;
    private final ExecutorService bgExecutor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "AgyRemoteBg");
        t.setDaemon(true);
        return t;
    });

    private FrameLayout rootLayout;
    private FrameLayout remoteContainer;
    private WebView remoteWebView;

    private volatile String activeWorkspace = "local"; // "local" | "desktop"
    private volatile String connectedUuid = "";
    private volatile String connectedName = "";
    private volatile String activeSessionId = "";

    public RemoteSessionHost(MainActivity activity,
                             ThemeManager themeManager,
                             OAuthManager oauthManager,
                             final AndroidBridge androidBridge,
                             AgyWebChromeClient.FileChooserCallback fileChooserCallback) {
        this.activity = activity;
        this.themeManager = themeManager;
        this.oauthManager = oauthManager;
        this.fileChooserCallback = fileChooserCallback;

        this.authClient = new RemoteAuthClient(activity, new RemoteAuthClient.CoreEndpointProvider() {
            @Override
            public int getCorePort() {
                return androidBridge != null ? androidBridge.getEnginePort() : 0;
            }

            @Override
            public String getCsrfToken() {
                return androidBridge != null ? androidBridge.getCsrfToken() : "";
            }

            @Override
            public String getHubAuthSecret() {
                return androidBridge != null ? androidBridge.getHubAuthSecret() : "";
            }
        });
        this.relayClient = new RemoteRelayClient(this.authClient);
        this.relayServer = new RemoteRelayServer(activity, this.relayClient);
        this.byokCoordinator = new RemoteByokCoordinator(activity, this.relayClient,
                new RemoteByokCoordinator.StateCallback() {
                    @Override
                    public String getConnectedDesktopUuid() {
                        return connectedUuid;
                    }

                    @Override
                    public void onByokStateChanged(String stateJson, boolean triggerUserStatusRefresh) {
                        dispatchRemoteByokStateChanged(stateJson, triggerUserStatusRefresh);
                    }

                    @Override
                    public void onByokRequestResult(String requestId, String stateJson, boolean triggerUserStatusRefresh) {
                        dispatchRemoteByokResult(requestId, stateJson);
                    }
                });
        this.remoteBridgeToken = generateHexToken(24);
        this.workspaceBridge = new RemoteWorkspaceBridge(activity, this, this.remoteBridgeToken);
    }

    public void attachTo(FrameLayout root) {
        if (remoteContainer != null || root == null) {
            return;
        }
        this.rootLayout = root;
        remoteContainer = new FrameLayout(activity);
        remoteContainer.setVisibility(View.GONE);
        remoteContainer.setClickable(true);
        remoteContainer.setFocusable(true);
        if (themeManager != null) {
            remoteContainer.setBackgroundColor(themeManager.getBackgroundColor());
        }
        root.addView(remoteContainer, ViewParams.full());
    }

    public boolean isShowing() {
        return "desktop".equals(activeWorkspace)
                && remoteContainer != null
                && remoteContainer.getVisibility() == View.VISIBLE;
    }

    public boolean isDesktopConnected() {
        return !connectedUuid.isEmpty();
    }

    /** Returns the bound loopback port while the RemoteRelayServer is running, else -1. */
    public int getActiveRelayPort() {
        return relayServer != null && relayServer.isRunning() ? relayServer.getPort() : -1;
    }

    /** Returns the Remote Desktop WebView when currently visible, else null. */
    public WebView getActiveWebView() {
        return isShowing() ? remoteWebView : null;
    }

    public String getWorkspaceStateJson() {
        try {
            JSONObject obj = new JSONObject();
            obj.put("ok", true);
            obj.put("activeWorkspace", activeWorkspace);
            obj.put("connected", !connectedUuid.isEmpty());
            obj.put("uuid", connectedUuid);
            obj.put("name", connectedName);
            obj.put("sessionId", activeSessionId);
            return obj.toString();
        } catch (Exception e) {
            return "{\"ok\":true,\"activeWorkspace\":\"local\",\"connected\":false,\"uuid\":\"\",\"name\":\"\"}";
        }
    }

    /**
     * Fetches discovered Desktop instances asynchronously and delivers the JSON
     * payload to {@code window.__onAgRemoteInstancesResult(requestId, data)} on
     * the requesting WebView.
     */
    public void fetchInstancesAsync(final String requestId, final boolean fromRemoteWebView) {
        bgExecutor.submit(new Runnable() {
            @Override
            public void run() {
                final JSONObject res = relayClient.listInstances();
                final String reqId = requestId != null ? requestId : "";
                activity.runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        WebView target = fromRemoteWebView ? remoteWebView : activity.getWebView();
                        if (target == null) return;
                        try {
                            String js = "window.__onAgRemoteInstancesResult&&window.__onAgRemoteInstancesResult("
                                    + JSONObject.quote(reqId) + "," + res.toString() + ");";
                            target.evaluateJavascript(js, null);
                        } catch (Throwable ignored) {
                        }
                    }
                });
            }
        });
    }

    /**
     * Connects to (or instantaneously switches to) a Desktop Antigravity instance
     * directly inside the native app workspace after verifying it is online.
     */
    public void connectDesktop(final String uuidOrUrl, final String name) {
        final String uuid = RemoteDesktopManager.extractInstanceId(uuidOrUrl);
        if (uuid.isEmpty()) {
            broadcastConnectResult(false, "", "", true, false, "Invalid Desktop Remote Control ID.");
            return;
        }
        final String fallbackName = (name != null && !name.trim().isEmpty())
                ? name.trim()
                : ("Desktop (" + (uuid.length() > 8 ? uuid.substring(0, 8) : uuid) + ")");

        // Instant 0ms switch when already connected to the exact same Desktop PC
        if (uuid.equals(connectedUuid) && remoteWebView != null && relayServer.isRunning()) {
            activity.runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    connectedName = fallbackName;
                    showDesktopWebView();
                    broadcastWorkspaceState();
                    byokCoordinator.broadcastCurrentState();
                    broadcastConnectResult(true, uuid, connectedName, false, false, "");
                }
            });
            return;
        }

        // Pre-flight online check + start loopback relay server on background thread
        bgExecutor.submit(new Runnable() {
            @Override
            public void run() {
                try {
                    RemoteRelayClient.ReachabilityResult probe = relayClient.checkInstanceReachable(uuid);
                    if (!probe.reachable) {
                        Log.w(TAG, "Refusing connect to unreachable/offline desktop " + uuid + ": " + probe.error);
                        broadcastConnectResult(false, uuid,
                                !probe.resolvedName.isEmpty() ? probe.resolvedName : fallbackName,
                                probe.offline, probe.authRequired, probe.error);
                        return;
                    }

                    final String displayName = !probe.resolvedName.isEmpty()
                            ? probe.resolvedName : fallbackName;
                    RemoteDesktopManager.saveOrTouchDesktop(activity, uuid, displayName,
                            uuidOrUrl != null && uuidOrUrl.startsWith("http") ? uuidOrUrl : null);
                    RemoteDesktopManager.setLastRemoteUuid(activity, uuid);

                    final String prevUuid = connectedUuid;
                    final boolean switchingDifferentPc = !prevUuid.isEmpty() && !prevUuid.equals(uuid);
                    if (switchingDifferentPc) {
                        // Reset previous Desktop's CloudCodeURL & stop LAN bridge BEFORE switching target
                        byokCoordinator.resetOnDisconnectOrSwitch(prevUuid);
                    }
                    relayServer.cancelAllActiveStreams();
                    final int port = relayServer.start();
                    final String origin = "http://127.0.0.1:" + port;
                    final String sessionId = "agy-rc-" + UUID.randomUUID().toString();

                    relayServer.setActiveTarget(uuid, displayName, sessionId, remoteBridgeToken, themeManager);

                    activity.runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            if (remoteContainer == null) {
                                return;
                            }
                            if (switchingDifferentPc) {
                                // Clear remote origin storage so Desktop A's drafts/state never bleed into Desktop B.
                                try {
                                    WebStorage.getInstance().deleteOrigin(origin);
                                } catch (Throwable ignored) {
                                }
                                destroyRemoteWebViewOnly();
                            }

                            connectedUuid = uuid;
                            connectedName = displayName;
                            activeSessionId = sessionId;

                            if (remoteWebView == null) {
                                remoteWebView = createNativeRemoteWebView(port);
                                remoteContainer.removeAllViews();
                                remoteContainer.addView(remoteWebView, ViewParams.full());
                            }
                            if (themeManager != null) {
                                themeManager.applyToWebView(remoteWebView);
                            }

                            showDesktopWebView();
                            String hostTheme = resolveHostThemeParam();
                            String url = origin + "/?boot=" + Uri.encode(relayServer.getBootToken())
                                    + "&hostTheme=" + hostTheme + "&target=" + Uri.encode(uuid);
                            remoteWebView.loadUrl(url);
                            broadcastWorkspaceState();
                            broadcastConnectResult(true, uuid, displayName, false, false, "");
                            byokCoordinator.onDesktopConnected(uuid);
                        }
                    });
                } catch (final Throwable t) {
                    Log.e(TAG, "Failed to start native Remote Desktop session", t);
                    broadcastConnectResult(false, uuid, fallbackName, true, false,
                            "Failed to connect to Desktop: " + t.getMessage());
                }
            }
        });
    }

    private void broadcastConnectResult(final boolean ok, final String uuid, final String name,
                                        final boolean offline, final boolean authRequired,
                                        final String error) {
        activity.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                try {
                    JSONObject ev = new JSONObject();
                    ev.put("ok", ok);
                    ev.put("uuid", uuid != null ? uuid : "");
                    ev.put("name", name != null ? name : "");
                    ev.put("offline", offline);
                    ev.put("authRequired", authRequired);
                    ev.put("error", error != null ? error : "");
                    String js = "window.__onAgRemoteConnectResult&&window.__onAgRemoteConnectResult("
                            + ev.toString() + ");";
                    WebView localWv = activity.getWebView();
                    if (localWv != null) {
                        localWv.evaluateJavascript(js, null);
                    }
                    if (remoteWebView != null) {
                        remoteWebView.evaluateJavascript(js, null);
                    }
                } catch (Throwable ignored) {
                }
                if (!ok && error != null && !error.isEmpty()) {
                    Toast.makeText(activity, error, Toast.LENGTH_LONG).show();
                }
            }
        });
    }

    /** Switches instantly back to the local Android workspace while keeping the Desktop WebView warm. */
    public void switchToLocal() {
        activity.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                activeWorkspace = "local";
                if (remoteContainer != null) {
                    remoteContainer.setVisibility(View.GONE);
                }
                if (remoteWebView != null) {
                    remoteWebView.onPause();
                }
                WebView localWv = activity.getWebView();
                if (localWv != null) {
                    localWv.setVisibility(View.VISIBLE);
                    localWv.onResume();
                }
                broadcastWorkspaceState();
            }
        });
    }

    /** Disconnects the active Desktop session, resets Remote BYOK, cancels streams, frees WebView RAM, and returns to Android. */
    public void disconnectDesktop() {
        final String prevUuid = connectedUuid;
        byokCoordinator.resetOnDisconnectOrSwitch(prevUuid);
        relayServer.cancelAllActiveStreams();
        activity.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                connectedUuid = "";
                connectedName = "";
                activeSessionId = "";
                activeWorkspace = "local";
                if (remoteContainer != null) {
                    remoteContainer.setVisibility(View.GONE);
                }
                destroyRemoteWebViewOnly();
                WebView localWv = activity.getWebView();
                if (localWv != null) {
                    localWv.setVisibility(View.VISIBLE);
                    localWv.onResume();
                }
                broadcastWorkspaceState();
            }
        });
    }

    /** Backwards-compatible alias for older callers. */
    public void connect(String rawUrl, String name) {
        connectDesktop(rawUrl, name);
    }

    /** Backwards-compatible alias for older callers. */
    public void disconnect() {
        disconnectDesktop();
    }

    public boolean onBackPressed() {
        if (!isShowing() || remoteWebView == null) {
            return false;
        }
        return BackNavigator.handle(activity, remoteWebView, new Runnable() {
            @Override
            public void run() {
                activity.moveTaskToBack(true);
            }
        });
    }

    public void onPause() {
        if (remoteWebView != null && isShowing()) {
            remoteWebView.onPause();
        }
    }

    public void onResume() {
        if (remoteWebView != null && isShowing()) {
            remoteWebView.onResume();
            try {
                remoteWebView.evaluateJavascript(
                        "window.dispatchEvent(new Event('agy:host-resume'));", null);
            } catch (Throwable ignored) {
            }
        }
    }

    public void onTrimMemory(int level) {
        // Free hidden Remote WebView under memory pressure while user is on Android workspace.
        if (!isShowing() && remoteWebView != null
                && level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            Log.i(TAG, "onTrimMemory(" + level + "): freeing hidden Remote WebView");
            relayServer.cancelAllActiveStreams();
            activity.runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (!isShowing()) {
                        destroyRemoteWebViewOnly();
                    }
                }
            });
        }
    }

    public void setDesktopMode(final boolean enabled) {
        activity.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (remoteWebView != null) {
                    WebSettingsFactory.applyDesktopMode(remoteWebView, enabled);
                    remoteWebView.reload();
                }
            }
        });
    }

    public void applyTheme(ThemeManager theme) {
        if (theme == null) return;
        relayServer.updateTheme(theme);
        if (remoteContainer != null) {
            remoteContainer.setBackgroundColor(theme.getBackgroundColor());
        }
        if (remoteWebView != null) {
            theme.applyToWebView(remoteWebView);
            String resolved = theme.getTheme();
            String system = theme.getSystemTheme();
            try {
                remoteWebView.evaluateJavascript(
                        "window.__AG_RESOLVED_THEME__='" + resolved + "';"
                                + "window.__AG_SYSTEM_THEME__='" + system + "';"
                                + "window.__agOnSystemThemeChanged&&window.__agOnSystemThemeChanged();",
                        null);
            } catch (Throwable ignored) {
            }
        }
    }

    public void destroy() {
        final String prevUuid = connectedUuid;
        byokCoordinator.destroy(prevUuid);
        relayServer.stop();
        bgExecutor.shutdownNow();
        destroyRemoteWebViewOnly();
        remoteContainer = null;
        rootLayout = null;
    }

    public String getRemoteByokStateJson() {
        return byokCoordinator.getStateJson();
    }

    public String saveRemoteByokPrefsJson(String prefsJson) {
        return byokCoordinator.savePrefsJson(prefsJson);
    }

    public void enableRemoteByokAsync(String optionsJson, String requestId) {
        byokCoordinator.enableAsync(optionsJson, requestId);
    }

    public void disableRemoteByokAsync(String requestId) {
        byokCoordinator.disableAsync(requestId);
    }

    private void dispatchRemoteByokStateChanged(final String stateJson,
                                                final boolean triggerUserStatusRefresh) {
        activity.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                WebView target = remoteWebView;
                if (target == null) {
                    return;
                }
                try {
                    StringBuilder js = new StringBuilder();
                    js.append("window.__onAgRemoteByokStateChanged&&window.__onAgRemoteByokStateChanged(")
                            .append(stateJson)
                            .append(");");
                    if (triggerUserStatusRefresh) {
                        js.append("window.__agUserStatusRefresh&&window.__agUserStatusRefresh();");
                    }
                    target.evaluateJavascript(js.toString(), null);
                } catch (Throwable ignored) {
                }
            }
        });
    }

    private void dispatchRemoteByokResult(final String requestId, final String stateJson) {
        activity.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                WebView target = remoteWebView;
                if (target == null) {
                    return;
                }
                try {
                    String js = "window.__onAgRemoteByokResult&&window.__onAgRemoteByokResult("
                            + JSONObject.quote(requestId != null ? requestId : "") + ","
                            + stateJson + ");";
                    target.evaluateJavascript(js, null);
                } catch (Throwable ignored) {
                }
            }
        });
    }

    private void showDesktopWebView() {
        activeWorkspace = "desktop";
        WebView localWv = activity.getWebView();
        if (localWv != null) {
            localWv.onPause();
            localWv.setVisibility(View.INVISIBLE);
        }
        if (remoteContainer != null) {
            remoteContainer.setVisibility(View.VISIBLE);
            remoteContainer.bringToFront();
        }
        if (remoteWebView != null) {
            remoteWebView.onResume();
        }
    }

    private void broadcastWorkspaceState() {
        final String stateJson = getWorkspaceStateJson();
        final String js = "window.__onAgWorkspaceState&&window.__onAgWorkspaceState(" + stateJson + ");";
        WebView localWv = activity.getWebView();
        if (localWv != null) {
            try {
                localWv.evaluateJavascript(js, null);
            } catch (Throwable ignored) {
            }
        }
        if (remoteWebView != null) {
            try {
                remoteWebView.evaluateJavascript(js, null);
            } catch (Throwable ignored) {
            }
        }
    }

    private void destroyRemoteWebViewOnly() {
        if (remoteContainer != null) {
            remoteContainer.removeAllViews();
        }
        if (remoteWebView != null) {
            try {
                remoteWebView.stopLoading();
                remoteWebView.setWebChromeClient(null);
                remoteWebView.setWebViewClient(null);
                remoteWebView.setDownloadListener(null);
                remoteWebView.removeJavascriptInterface("AgyRemoteBridge");
                remoteWebView.destroy();
            } catch (Throwable ignored) {
            }
            remoteWebView = null;
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private WebView createNativeRemoteWebView(final int relayPort) {
        final WebView wv = new WebView(activity);
        try {
            wv.clearCache(true);
        } catch (Throwable ignored) {
        }
        WebSettingsFactory.configure(wv);
        if (themeManager != null) {
            themeManager.applyToWebView(wv);
        }
        // Strictly scoped bridge ONLY — never exposes local AndroidBridge!
        wv.addJavascriptInterface(workspaceBridge, "AgyRemoteBridge");

        wv.setWebViewClient(new WebViewClient() {
            private boolean isTrustedRelayOrigin(Uri uri) {
                if (uri == null) return false;
                String scheme = uri.getScheme();
                String host = uri.getHost();
                int p = uri.getPort();
                return "http".equalsIgnoreCase(scheme)
                        && "127.0.0.1".equals(host)
                        && p == relayPort;
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                if (request == null || request.getUrl() == null) return true;
                Uri uri = request.getUrl();
                if (!request.isForMainFrame()) {
                    String scheme = uri.getScheme();
                    return !"https".equalsIgnoreCase(scheme)
                            && !"http".equalsIgnoreCase(scheme)
                            && !"about".equalsIgnoreCase(scheme);
                }
                if (isTrustedRelayOrigin(uri)) {
                    return false;
                }
                String scheme = uri.getScheme();
                if (("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                        && oauthManager != null) {
                    oauthManager.openInBrowser(activity, uri.toString());
                }
                return true;
            }

            @Override
            public void onPageStarted(WebView view, String url, Bitmap favicon) {
                if (url == null || url.isEmpty() || "about:blank".equals(url)) return;
                try {
                    Uri uri = Uri.parse(url);
                    if (!isTrustedRelayOrigin(uri)) {
                        view.stopLoading();
                    }
                } catch (Throwable ignored) {
                    view.stopLoading();
                }
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                broadcastWorkspaceState();
                byokCoordinator.broadcastCurrentState();
            }
        });

        wv.setWebChromeClient(AgyWebChromeClient.forRemoteRelayOrigin(
                new PopupWindowHandler(activity, oauthManager), fileChooserCallback, relayPort));

        wv.setDownloadListener(new DownloadListener() {
            @Override
            public void onDownloadStart(String url, String userAgent, String contentDisposition,
                                        String mimetype, long contentLength) {
                FileDownloader.handleDownload(activity, wv, url, userAgent,
                        contentDisposition, mimetype, contentLength);
            }
        });

        return wv;
    }

    private String resolveHostThemeParam() {
        if (themeManager == null) return "system";
        int mode = themeManager.mode();
        if (mode == ThemeColors.MODE_DARK) return "dark";
        if (mode == ThemeColors.MODE_LIGHT) return "light";
        return "system";
    }

    private static String generateHexToken(int byteCount) {
        byte[] bytes = new byte[byteCount];
        new SecureRandom().nextBytes(bytes);
        StringBuilder sb = new StringBuilder(byteCount * 2);
        for (byte b : bytes) {
            sb.append(String.format(Locale.US, "%02x", b & 0xFF));
        }
        return sb.toString();
    }
}
