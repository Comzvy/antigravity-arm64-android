package com.agy.remote;

import android.content.Context;
import android.webkit.JavascriptInterface;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Strictly scoped JavaScript bridge exposed ONLY to the Remote Desktop WebView
 * as {@code window.AgyRemoteBridge}.
 *
 * Intentionally exposes ONLY workspace switching, Desktop instance discovery,
 * saved Remote Desktop metadata, and redacted Remote BYOK orchestration —
 * NEVER local filesystem, shell, Shizuku, raw API keys, LAN bridge tokens,
 * or OAuth token APIs.
 */
public final class RemoteWorkspaceBridge {

    /** Package-private delegate interface enabling pure-JVM unit tests without MainActivity. */
    interface ByokBridgeDelegate {
        String getRemoteByokStateJson();
        String saveRemoteByokPrefsJson(String prefsJson);
        void enableRemoteByokAsync(String optionsJson, String requestId);
        void disableRemoteByokAsync(String requestId);
    }

    private final Context appContext;
    private final RemoteSessionHost sessionHost;
    private final ByokBridgeDelegate byokDelegate;
    private final String bridgeToken;

    public RemoteWorkspaceBridge(Context appContext, final RemoteSessionHost sessionHost, String bridgeToken) {
        this.appContext = appContext != null && appContext.getApplicationContext() != null
                ? appContext.getApplicationContext() : appContext;
        this.sessionHost = sessionHost;
        this.byokDelegate = new ByokBridgeDelegate() {
            @Override
            public String getRemoteByokStateJson() {
                return sessionHost != null ? sessionHost.getRemoteByokStateJson() : "{\"ok\":false,\"error\":\"Unavailable\"}";
            }

            @Override
            public String saveRemoteByokPrefsJson(String prefsJson) {
                return sessionHost != null ? sessionHost.saveRemoteByokPrefsJson(prefsJson) : "{\"ok\":false,\"error\":\"Unavailable\"}";
            }

            @Override
            public void enableRemoteByokAsync(String optionsJson, String requestId) {
                if (sessionHost != null) {
                    sessionHost.enableRemoteByokAsync(optionsJson, requestId);
                }
            }

            @Override
            public void disableRemoteByokAsync(String requestId) {
                if (sessionHost != null) {
                    sessionHost.disableRemoteByokAsync(requestId);
                }
            }
        };
        this.bridgeToken = bridgeToken != null ? bridgeToken : "";
    }

    /** Package-private constructor for pure-JVM unit tests. */
    RemoteWorkspaceBridge(ByokBridgeDelegate byokDelegate, String bridgeToken) {
        this.appContext = null;
        this.sessionHost = null;
        this.byokDelegate = byokDelegate;
        this.bridgeToken = bridgeToken != null ? bridgeToken : "";
    }

    private boolean isAuthorized(String token) {
        if (bridgeToken.isEmpty() || token == null || token.isEmpty()) {
            return false;
        }
        return MessageDigest.isEqual(
                bridgeToken.getBytes(StandardCharsets.UTF_8),
                token.getBytes(StandardCharsets.UTF_8));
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

    @JavascriptInterface
    public String getRemoteByokState(String token) {
        if (!isAuthorized(token)) {
            return "{\"ok\":false,\"error\":\"Unauthorized\"}";
        }
        return byokDelegate != null
                ? byokDelegate.getRemoteByokStateJson()
                : "{\"ok\":false,\"error\":\"Unavailable\"}";
    }

    @JavascriptInterface
    public String saveRemoteByokPrefs(String token, String prefsJson) {
        if (!isAuthorized(token)) {
            return "{\"ok\":false,\"error\":\"Unauthorized\"}";
        }
        return byokDelegate != null
                ? byokDelegate.saveRemoteByokPrefsJson(prefsJson)
                : "{\"ok\":false,\"error\":\"Unavailable\"}";
    }

    @JavascriptInterface
    public void enableRemoteByokAsync(String token, String optionsJson, String requestId) {
        if (!isAuthorized(token)) return;
        if (byokDelegate != null) {
            byokDelegate.enableRemoteByokAsync(optionsJson, requestId);
        }
    }

    @JavascriptInterface
    public void disableRemoteByokAsync(String token, String requestId) {
        if (!isAuthorized(token)) return;
        if (byokDelegate != null) {
            byokDelegate.disableRemoteByokAsync(requestId);
        }
    }
}
