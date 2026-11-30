package com.agy.remote;

import android.content.Context;
import android.util.Log;

import com.agy.oauth.OAuthTokenStore;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Retrieves and caches the signed-in Google OAuth access token and local
 * Remote Control instance ID for Android's native Remote Desktop relay.
 *
 * Reads the persisted OAuth token from {@link OAuthTokenStore#tokenFile(Context)}
 * (triggering a local core refresh call if expired), and also supports
 * GetHubOAuthAccessToken when available.
 */
public final class RemoteAuthClient {

    private static final String TAG = "RemoteAuthClient";
    private static final long REFRESH_MARGIN_MS = 60_000L;
    private static final long DEFAULT_TTL_MS = 10 * 60_000L;
    private static final int CONNECT_TIMEOUT_MS = 5000;
    private static final int READ_TIMEOUT_MS = 10000;

    public interface CoreEndpointProvider {
        int getCorePort();
        String getCsrfToken();
    }

    public static final class AuthRequiredException extends Exception {
        public AuthRequiredException(String message) {
            super(message);
        }
    }

    private final Context appContext;
    private final CoreEndpointProvider endpointProvider;
    private String cachedToken;
    private long cachedExpiryMs;
    private String lastRejectedToken;
    private String cachedSelfInstanceId;
    private long selfInstanceFetchedAtMs;

    public RemoteAuthClient(Context context, CoreEndpointProvider endpointProvider) {
        this.appContext = context != null ? context.getApplicationContext() : null;
        this.endpointProvider = endpointProvider;
    }

    public synchronized void invalidate() {
        if (cachedToken != null && !cachedToken.isEmpty()) {
            lastRejectedToken = cachedToken;
        }
        cachedToken = null;
        cachedExpiryMs = 0L;
    }

    public boolean hasLocalAuthSession() {
        if (cachedToken != null && !cachedToken.isEmpty()) {
            return true;
        }
        return OAuthTokenStore.hasToken(appContext);
    }

    public synchronized String getAccessToken(boolean forceRefresh)
            throws AuthRequiredException, IOException {
        long now = System.currentTimeMillis();
        if (!forceRefresh && cachedToken != null && !cachedToken.isEmpty()
                && (cachedExpiryMs - REFRESH_MARGIN_MS) > now) {
            return cachedToken;
        }

        // 1. Primary: query live in-memory token from local core (GetHubOAuthAccessToken).
        //    language_server refreshes OAuth tokens in memory without rewriting disk.
        TokenSnapshot hub = tryGetHubOAuthToken();
        if (hub != null && !hub.accessToken.isEmpty()
                && (!forceRefresh || !hub.accessToken.equals(lastRejectedToken)
                        || (hub.expiryMs - REFRESH_MARGIN_MS) > now)) {
            cachedToken = hub.accessToken;
            cachedExpiryMs = hub.expiryMs;
            return cachedToken;
        }

        // 2. Secondary: read unexpired persisted token from OAuthTokenStore.
        TokenSnapshot disk = readTokenFromStore();
        if (disk != null && !disk.accessToken.isEmpty()
                && (disk.expiryMs - REFRESH_MARGIN_MS) > now
                && (!forceRefresh || !disk.accessToken.equals(lastRejectedToken))) {
            cachedToken = disk.accessToken;
            cachedExpiryMs = disk.expiryMs;
            return cachedToken;
        }

        // 3. Tertiary: nudge local core auth endpoints, then re-query Hub RPC and disk store.
        triggerCoreTokenRefresh();
        TokenSnapshot hubRetry = tryGetHubOAuthToken();
        if (hubRetry != null && !hubRetry.accessToken.isEmpty()
                && (!forceRefresh || !hubRetry.accessToken.equals(lastRejectedToken))) {
            cachedToken = hubRetry.accessToken;
            cachedExpiryMs = hubRetry.expiryMs;
            return cachedToken;
        }

        TokenSnapshot refreshed = readTokenFromStore();
        if (refreshed != null && !refreshed.accessToken.isEmpty()) {
            boolean unexpired = (refreshed.expiryMs - REFRESH_MARGIN_MS) > now;
            String prevDiskToken = disk != null ? disk.accessToken : "";
            boolean changedFromPrev = !refreshed.accessToken.equals(prevDiskToken);
            boolean notRejected = !refreshed.accessToken.equals(lastRejectedToken);
            if ((unexpired || changedFromPrev) && notRejected) {
                cachedToken = refreshed.accessToken;
                cachedExpiryMs = refreshed.expiryMs;
                return cachedToken;
            }
        }

        cachedToken = null;
        cachedExpiryMs = 0L;
        if (!OAuthTokenStore.hasToken(appContext)) {
            throw new AuthRequiredException(
                    "Sign in with Google in Antigravity Android first to use Remote Desktop.");
        }
        throw new IOException(
                "Unable to refresh your Google session token from the local core. Tap Refresh or restart Antigravity.");
    }

    /**
     * Best-effort lookup of this Android device's own Remote Control instance ID
     * so discovery filters Android itself out of the Desktop list.
     */
    public synchronized String getSelfInstanceId() {
        long now = System.currentTimeMillis();
        if (cachedSelfInstanceId != null && (now - selfInstanceFetchedAtMs) < 30_000L) {
            return cachedSelfInstanceId;
        }
        int port = endpointProvider != null ? endpointProvider.getCorePort() : 0;
        String csrf = endpointProvider != null ? endpointProvider.getCsrfToken() : "";
        if (port <= 0 || csrf == null || csrf.isEmpty()) {
            return cachedSelfInstanceId != null ? cachedSelfInstanceId : "";
        }
        try {
            String url = "https://127.0.0.1:" + port
                    + "/exa.language_server_pb.LanguageServerService/GetRemoteControlInfo";
            HttpResult res = postLocalCore(url, csrf, "{}", null);
            if (res.status >= 200 && res.status < 300 && res.body != null) {
                JSONObject obj = new JSONObject(res.body);
                String id = obj.optString("instanceId", "").trim();
                if (id.isEmpty()) {
                    id = obj.optString("instance_id", "").trim();
                }
                cachedSelfInstanceId = id;
                selfInstanceFetchedAtMs = now;
                return id;
            }
        } catch (Throwable t) {
            Log.d(TAG, "GetRemoteControlInfo unavailable: " + t.getMessage());
        }
        return cachedSelfInstanceId != null ? cachedSelfInstanceId : "";
    }

    private TokenSnapshot readTokenFromStore() {
        if (appContext == null) {
            return null;
        }
        File file = OAuthTokenStore.tokenFile(appContext);
        if (file == null || !file.isFile() || file.length() == 0) {
            return null;
        }
        try (FileInputStream fis = new FileInputStream(file)) {
            String raw = readAllUtf8(fis);
            if (raw == null || raw.trim().isEmpty()) {
                return null;
            }
            JSONObject root = new JSONObject(raw);
            JSONObject tokObj = root.optJSONObject("token");
            if (tokObj == null) {
                return null;
            }
            String access = tokObj.optString("access_token", "").trim();
            if (access.isEmpty()) {
                access = tokObj.optString("accessToken", "").trim();
            }
            if (access.isEmpty()) {
                return null;
            }
            long fallbackExpiry = System.currentTimeMillis() + DEFAULT_TTL_MS;
            long expiryMs = parseExpiryMillis(tokObj.opt("expiry"), fallbackExpiry);
            return new TokenSnapshot(access, expiryMs);
        } catch (Throwable t) {
            Log.w(TAG, "Failed to read persisted OAuth token: " + t.getMessage());
            return null;
        }
    }

    private void triggerCoreTokenRefresh() {
        int port = endpointProvider != null ? endpointProvider.getCorePort() : 0;
        String csrf = endpointProvider != null ? endpointProvider.getCsrfToken() : "";
        if (port <= 0 || csrf == null || csrf.isEmpty()) {
            return;
        }
        String base = "https://127.0.0.1:" + port + "/exa.language_server_pb.LanguageServerService/";
        try {
            postLocalCore(base + "GetUserStatus", csrf, "{}", null);
        } catch (Throwable t) {
            Log.d(TAG, "Core GetUserStatus wake-up failed: " + t.getMessage());
        }
        try {
            postLocalCore(base + "GetAuthStatus", csrf, "{}", null);
        } catch (Throwable t) {
            Log.d(TAG, "Core GetAuthStatus wake-up failed: " + t.getMessage());
        }
    }

    private TokenSnapshot tryGetHubOAuthToken() {
        int port = endpointProvider != null ? endpointProvider.getCorePort() : 0;
        String csrf = endpointProvider != null ? endpointProvider.getCsrfToken() : "";
        if (port <= 0 || csrf == null || csrf.isEmpty()) {
            return null;
        }
        try {
            String url = "https://127.0.0.1:" + port
                    + "/exa.language_server_pb.LanguageServerService/GetHubOAuthAccessToken";
            HttpResult res = postLocalCore(url, csrf, "{}", null);
            if (res.status == 403) {
                res = postLocalCore(url, csrf, "{}", "https://127.0.0.1:" + port);
            }
            if (res.status >= 200 && res.status < 300 && res.body != null) {
                JSONObject obj = new JSONObject(res.body);
                String token = obj.optString("accessToken", "").trim();
                if (token.isEmpty()) {
                    token = obj.optString("access_token", "").trim();
                }
                if (!token.isEmpty()) {
                    long expiryMs = parseExpiryMillis(obj.opt("expiry"),
                            System.currentTimeMillis() + DEFAULT_TTL_MS);
                    return new TokenSnapshot(token, expiryMs);
                }
            } else {
                Log.w(TAG, "GetHubOAuthAccessToken returned HTTP " + res.status);
            }
        } catch (Throwable t) {
            Log.w(TAG, "GetHubOAuthAccessToken unavailable: " + t.getMessage());
        }
        return null;
    }

    private static HttpResult postLocalCore(String urlStr, String csrf, String jsonBody, String originHeader)
            throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        try {
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("Connect-Protocol-Version", "1");
            conn.setRequestProperty("X-Codeium-Csrf-Token", csrf);
            if (originHeader != null && !originHeader.isEmpty()) {
                conn.setRequestProperty("Origin", originHeader);
            }
            byte[] bytes = jsonBody.getBytes(StandardCharsets.UTF_8);
            conn.setFixedLengthStreamingMode(bytes.length);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(bytes);
            }
            int code = conn.getResponseCode();
            InputStream stream = code >= 200 && code < 400 ? conn.getInputStream() : conn.getErrorStream();
            String body = stream != null ? readAllUtf8(stream) : "";
            return new HttpResult(code, body);
        } finally {
            conn.disconnect();
        }
    }

    private static String readAllUtf8(InputStream in) throws IOException {
        try (InputStream is = in) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = is.read(buf)) != -1) {
                bos.write(buf, 0, n);
            }
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    static long parseExpiryMillis(Object expiryVal, long fallbackMs) {
        if (expiryVal == null || expiryVal == JSONObject.NULL) {
            return fallbackMs;
        }
        if (expiryVal instanceof Number) {
            long n = ((Number) expiryVal).longValue();
            return n > 10_000_000_000L ? n : n * 1000L;
        }
        if (expiryVal instanceof JSONObject) {
            long sec = ((JSONObject) expiryVal).optLong("seconds", 0L);
            if (sec > 0L) {
                return sec * 1000L;
            }
            return fallbackMs;
        }
        String s = String.valueOf(expiryVal).trim();
        if (s.isEmpty()) {
            return fallbackMs;
        }
        // Normalize RFC 3339 fractional seconds & timezone suffix (e.g. 2026-11-30T05:12:35.377498827Z or +07:00)
        int dot = s.indexOf('.');
        if (dot > 0) {
            int tzStart = -1;
            for (int i = dot + 1; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c == 'Z' || c == '+' || c == '-') {
                    tzStart = i;
                    break;
                }
            }
            if (tzStart > dot) {
                s = s.substring(0, dot) + s.substring(tzStart);
            }
        }
        try {
            if (s.endsWith("Z")) {
                SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
                fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
                return fmt.parse(s).getTime();
            }
            // Handle numeric offset like +07:00 -> +0700 for Java 8 SimpleDateFormat
            if (s.length() >= 6 && (s.charAt(s.length() - 6) == '+' || s.charAt(s.length() - 6) == '-')
                    && s.charAt(s.length() - 3) == ':') {
                s = s.substring(0, s.length() - 3) + s.substring(s.length() - 2);
            }
            SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.US);
            return fmt.parse(s).getTime();
        } catch (ParseException ignored) {
            return fallbackMs;
        }
    }

    private static final class TokenSnapshot {
        final String accessToken;
        final long expiryMs;

        TokenSnapshot(String accessToken, long expiryMs) {
            this.accessToken = accessToken;
            this.expiryMs = expiryMs;
        }
    }

    private static final class HttpResult {
        final int status;
        final String body;

        HttpResult(int status, String body) {
            this.status = status;
            this.body = body;
        }
    }
}
