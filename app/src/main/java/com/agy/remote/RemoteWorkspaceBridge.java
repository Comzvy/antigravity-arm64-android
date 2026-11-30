package com.agy.remote;

import android.content.Context;
import android.webkit.JavascriptInterface;

/**
 * Strictly scoped JavaScript bridge exposed ONLY to the Remote Desktop WebView
 * as {@code window.AgyRemoteBridge}.
 *
 * Intentionally exposes ONLY workspace switching, Desktop instance discovery,
 * and saved Remote Desktop metadata — NEVER local filesystem, shell, Shizuku,
 * or OAuth token APIs.
 */
public final class RemoteWorkspaceBridge {

    private final Context appContext;
    private final RemoteSessionHost sessionHost;
    private final String bridgeToken;

    public RemoteWorkspaceBridge(Context appContext, RemoteSessionHost sessionHost, String bridgeToken) {
        this.appContext = appContext.getApplicationContext();
        this.sessionHost = sessionHost;
        this.bridgeToken = bridgeToken != null ? bridgeToken : "";
    }

    private boolean isAuthorized(String token) {
        if (bridgeToken.isEmpty() || token == null || token.length() != bridgeToken.length()) {
            return false;
        }
        int diff = 0;
        for (int i = 0; i < bridgeToken.length(); i++) {
            diff |= bridgeToken.charAt(i) ^ token.charAt(i);
        }
        return diff == 0;
    }

    @JavascriptInterface
    public String getWorkspaceState(String token) {
        if (!isAuthorized(token)) {
            return "{\"ok\":false,\"error\":\"Unauthorized\"}";
        }
        return sessionHost.getWorkspaceStateJson();
    }

    @JavascriptInterface
    public void switchToLocal(String token) {
        if (!isAuthorized(token)) return;
        sessionHost.switchToLocal();
    }

    @JavascriptInterface
    public boolean connectDesktop(String token, String uuidOrUrl, String name) {
        if (!isAuthorized(token)) return false;
        String uuid = RemoteDesktopManager.extractInstanceId(uuidOrUrl);
        if (uuid.isEmpty()) return false;
        sessionHost.connectDesktop(uuid, name);
        return true;
    }

    @JavascriptInterface
    public void disconnectDesktop(String token) {
        if (!isAuthorized(token)) return;
        sessionHost.disconnectDesktop();
    }

    @JavascriptInterface
    public void fetchRemoteInstancesAsync(String token, String requestId) {
        if (!isAuthorized(token)) return;
        sessionHost.fetchInstancesAsync(requestId, true);
    }

    @JavascriptInterface
    public String getRemoteConfig(String token) {
        if (!isAuthorized(token)) {
            return "{\"ok\":false,\"error\":\"Unauthorized\"}";
        }
        return RemoteDesktopManager.getConfigJson(appContext);
    }

    @JavascriptInterface
    public String saveRemoteDesktop(String token, String json) {
        if (!isAuthorized(token)) {
            return "{\"ok\":false,\"error\":\"Unauthorized\"}";
        }
        return RemoteDesktopManager.saveDesktopJson(appContext, json);
    }

    @JavascriptInterface
    public String deleteRemoteDesktop(String token, String id) {
        if (!isAuthorized(token)) {
            return "{\"ok\":false,\"error\":\"Unauthorized\"}";
        }
        return RemoteDesktopManager.deleteDesktop(appContext, id);
    }
}
