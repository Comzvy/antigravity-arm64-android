package com.agy.remote;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import com.agy.oauth.OAuthTokenStore;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Retrieves, caches, and refreshes the signed-in Google OAuth access token and
 * local Remote Control instance ID for Android's native Remote Desktop relay.
 *
 * Resolution order:
 *  1. Live in-memory token from local core (GetHubOAuthAccessToken with Hub auth secret).
 *  2. Unexpired persisted token from {@link OAuthTokenStore#tokenFile(Context)} or
 *     cached refreshed token in private SharedPreferences (keyed by refresh-token SHA-256).
 *  3. Direct OAuth2 refresh_token exchange against oauth2.googleapis.com/token using
 *     OAuth client credentials extracted from the local language_server binary.
 *  4. Core wake-up RPCs (GetUserStatus / GetAuthStatus) + retry.
 */
public final class RemoteAuthClient {

    private static final String TAG = "RemoteAuthClient";
    private static final long REFRESH_MARGIN_MS = 60_000L;
    private static final long DEFAULT_TTL_MS = 10 * 60_000L;
    private static final int CONNECT_TIMEOUT_MS = 5000;
    private static final int READ_TIMEOUT_MS = 10000;
    private static final String GOOGLE_TOKEN_ENDPOINT = "https://oauth2.googleapis.com/token";
    private static final String PREFS_NAME = "agy_remote_oauth_cache";
    private static final String PREF_RT_HASH = "refreshed_rt_hash";
    private static final String PREF_ACCESS_TOKEN = "refreshed_access_token";
    private static final String PREF_EXPIRY_MS = "refreshed_expiry_ms";
    private static final String PREF_CORE_FP = "core_fingerprint";
    private static final String PREF_PAIRS_JSON = "oauth_pairs_json";
    private static final String PREF_WINNING_ID = "winning_client_id";
    private static final String PREF_WINNING_SECRET = "winning_client_secret";
    private static final Object OAUTH_SCAN_LOCK = new Object();
    private static String cachedCoreFp = "";
    private static List<OAuthClientPair> cachedCorePairs;

    private static final Pattern CLIENT_ID_PATTERN =
            Pattern.compile("(\\d{12,13}-[a-z0-9]{32}\\.apps\\.googleusercontent\\.com)");
    private static final Pattern CLIENT_SECRET_PATTERN =
            Pattern.compile("(GOCSPX-[A-Za-z0-9_-]{28})");

    public interface CoreEndpointProvider {
        int getCorePort();
        String getCsrfToken();
        default String getHubAuthSecret() {
            return "";
        }
    }

    public static final class AuthRequiredException extends Exception {
        public AuthRequiredException(String message) {
            super(message);
        }
    }

    static final class OAuthClientPair {
        final String clientId;
        final String clientSecret;

        OAuthClientPair(String clientId, String clientSecret) {
            this.clientId = clientId;
            this.clientSecret = clientSecret;
        }
    }

    static final class RefreshResult {
        final TokenSnapshot token;
        final OAuthClientPair winningPair;

        RefreshResult(TokenSnapshot token, OAuthClientPair winningPair) {
            this.token = token;
            this.winningPair = winningPair;
        }
    }

    private final Context appContext;
    private final CoreEndpointProvider endpointProvider;
    private String cachedToken;
    private long cachedExpiryMs;
    private String cachedRefreshTokenHash = "";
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
        clearPersistedRefreshedToken();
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
        TokenSnapshot disk = readTokenFromStore();
        String rtHash = (disk != null && !disk.refreshToken.isEmpty())
                ? sha256Hex(disk.refreshToken) : "";
        if (!rtHash.equals(cachedRefreshTokenHash)) {
            cachedToken = null;
            cachedExpiryMs = 0L;
            lastRejectedToken = null;
            cachedRefreshTokenHash = rtHash;
        }

        if (!forceRefresh && cachedToken != null && !cachedToken.isEmpty()
                && (cachedExpiryMs - REFRESH_MARGIN_MS) > now) {
            return cachedToken;
        }

        // 1. Secondary/disk check: when disk has an unexpired token or refreshed cache,
        // prefer it if hub token might be stale after a seamless account switch.
        if (disk != null && !disk.accessToken.isEmpty()
                && (disk.expiryMs - REFRESH_MARGIN_MS) > now
                && (!forceRefresh || !disk.accessToken.equals(lastRejectedToken))) {
            cachedToken = disk.accessToken;
            cachedExpiryMs = disk.expiryMs;
            return cachedToken;
        }

        if (!forceRefresh && !rtHash.isEmpty()) {
            TokenSnapshot prefsSnap = readPersistedRefreshedToken(rtHash);
            if (prefsSnap != null && !prefsSnap.accessToken.isEmpty()
                    && (prefsSnap.expiryMs - REFRESH_MARGIN_MS) > now
                    && !prefsSnap.accessToken.equals(lastRejectedToken)) {
                cachedToken = prefsSnap.accessToken;
                cachedExpiryMs = prefsSnap.expiryMs;
                return cachedToken;
            }
        }

        // 2. Direct OAuth2 refresh_token exchange using OAuth client credentials from local core binary.
        if (disk != null && !disk.refreshToken.isEmpty()) {
            List<OAuthClientPair> pairs = loadOAuthClientPairs(appContext);
            if (!pairs.isEmpty()) {
                try {
                    RefreshResult refreshed = refreshWithOAuthEndpoint(
                            GOOGLE_TOKEN_ENDPOINT, disk.refreshToken, pairs);
                    if (refreshed != null && refreshed.token != null
                            && !refreshed.token.accessToken.isEmpty()
                            && !refreshed.token.accessToken.equals(lastRejectedToken)) {
                        cachedToken = refreshed.token.accessToken;
                        cachedExpiryMs = refreshed.token.expiryMs;
                        persistRefreshedToken(rtHash, cachedToken, cachedExpiryMs, refreshed.winningPair);
                        return cachedToken;
                    }
                } catch (AuthRequiredException e) {
                    cachedToken = null;
                    cachedExpiryMs = 0L;
                    clearPersistedRefreshedToken();
                    throw e;
                } catch (IOException e) {
                    Log.w(TAG, "Direct OAuth2 token refresh failed: " + e.getMessage());
                }
            }
        }

        // 3. Fallback: query live in-memory token from local core (GetHubOAuthAccessToken).
        TokenSnapshot hub = tryGetHubOAuthToken();
        if (hub != null && !hub.accessToken.isEmpty()
                && (!forceRefresh || !hub.accessToken.equals(lastRejectedToken)
                        || (hub.expiryMs - REFRESH_MARGIN_MS) > now)) {
            cachedToken = hub.accessToken;
            cachedExpiryMs = hub.expiryMs;
            return cachedToken;
        }

        // 4. Tertiary: nudge local core auth endpoints, then re-query Hub RPC and disk store.
        triggerCoreTokenRefresh();
        TokenSnapshot hubRetry = tryGetHubOAuthToken();
        if (hubRetry != null && !hubRetry.accessToken.isEmpty()
                && (!forceRefresh || !hubRetry.accessToken.equals(lastRejectedToken))) {
            cachedToken = hubRetry.accessToken;
            cachedExpiryMs = hubRetry.expiryMs;
            return cachedToken;
        }

        TokenSnapshot refreshedDisk = readTokenFromStore();
        if (refreshedDisk != null && !refreshedDisk.accessToken.isEmpty()) {
            boolean unexpired = (refreshedDisk.expiryMs - REFRESH_MARGIN_MS) > now;
            String prevDiskToken = disk != null ? disk.accessToken : "";
            boolean changedFromPrev = !refreshedDisk.accessToken.equals(prevDiskToken);
            boolean notRejected = !refreshedDisk.accessToken.equals(lastRejectedToken);
            if ((unexpired || changedFromPrev) && notRejected) {
                cachedToken = refreshedDisk.accessToken;
                cachedExpiryMs = refreshedDisk.expiryMs;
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
            HttpResult res = postLocalCore(url, csrf, "{}", null, null);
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

    private SharedPreferences getPrefs() {
        return appContext != null
                ? appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                : null;
    }

    private TokenSnapshot readPersistedRefreshedToken(String expectedRtHash) {
        SharedPreferences prefs = getPrefs();
        if (prefs == null || expectedRtHash == null || expectedRtHash.isEmpty()) {
            return null;
        }
        String storedHash = prefs.getString(PREF_RT_HASH, "");
        if (!expectedRtHash.equals(storedHash)) {
            return null;
        }
        String access = prefs.getString(PREF_ACCESS_TOKEN, "");
        long exp = prefs.getLong(PREF_EXPIRY_MS, 0L);
        if (access == null || access.isEmpty() || exp <= 0L) {
            return null;
        }
        return new TokenSnapshot(access, "", "", exp);
    }

    private void persistRefreshedToken(String rtHash, String accessToken, long expiryMs,
                                       OAuthClientPair winningPair) {
        SharedPreferences prefs = getPrefs();
        if (prefs == null) {
            return;
        }
        SharedPreferences.Editor ed = prefs.edit();
        if (rtHash != null && !rtHash.isEmpty()) {
            ed.putString(PREF_RT_HASH, rtHash);
            ed.putString(PREF_ACCESS_TOKEN, accessToken);
            ed.putLong(PREF_EXPIRY_MS, expiryMs);
        }
        if (winningPair != null) {
            ed.putString(PREF_WINNING_ID, winningPair.clientId);
            ed.putString(PREF_WINNING_SECRET, winningPair.clientSecret);
        }
        ed.apply();
    }

    private void clearPersistedRefreshedToken() {
        SharedPreferences prefs = getPrefs();
        if (prefs != null) {
            prefs.edit()
                    .remove(PREF_RT_HASH)
                    .remove(PREF_ACCESS_TOKEN)
                    .remove(PREF_EXPIRY_MS)
                    .apply();
        }
    }

    public static final class TokenRefreshOutcome {
        public final String accessToken;
        public final long expiryMs;
        public final String updatedTokenJson;

        public TokenRefreshOutcome(String accessToken, long expiryMs, String updatedTokenJson) {
            this.accessToken = accessToken != null ? accessToken : "";
            this.expiryMs = expiryMs;
            this.updatedTokenJson = updatedTokenJson != null ? updatedTokenJson : "";
        }
    }

    /**
     * Parses a persisted {@code jetski-standalone-oauth-token} JSON string and returns a valid
     * access token, refreshing it via {@code oauth2.googleapis.com/token} if expired or forced.
     */
    public static TokenRefreshOutcome refreshTokenFromStoreJson(Context appContext,
                                                                   String rawTokenJson,
                                                                   boolean forceRefresh)
            throws AuthRequiredException, IOException {
        if (rawTokenJson == null || rawTokenJson.trim().isEmpty()) {
            throw new AuthRequiredException("Missing Google OAuth token JSON");
        }
        try {
            JSONObject root = new JSONObject(rawTokenJson);
            JSONObject tokObj = root.optJSONObject("token");
            if (tokObj == null) {
                throw new AuthRequiredException("Invalid OAuth token JSON");
            }
            String access = tokObj.optString("access_token", "").trim();
            if (access.isEmpty()) {
                access = tokObj.optString("accessToken", "").trim();
            }
            String refresh = tokObj.optString("refresh_token", "").trim();
            if (refresh.isEmpty()) {
                refresh = tokObj.optString("refreshToken", "").trim();
            }
            long now = System.currentTimeMillis();
            long expiryMs = parseExpiryMillis(tokObj.opt("expiry"), 0L);
            if (!forceRefresh && !access.isEmpty() && (expiryMs - REFRESH_MARGIN_MS) > now) {
                return new TokenRefreshOutcome(access, expiryMs, rawTokenJson);
            }
            if (refresh.isEmpty()) {
                if (!access.isEmpty() && !forceRefresh) {
                    return new TokenRefreshOutcome(access, now + DEFAULT_TTL_MS, rawTokenJson);
                }
                throw new AuthRequiredException("Google OAuth refresh_token is missing");
            }
            List<OAuthClientPair> pairs = loadOAuthClientPairs(appContext);
            if (pairs.isEmpty()) {
                throw new IOException("No OAuth client credentials available in language_server");
            }
            RefreshResult refreshed = refreshWithOAuthEndpoint(GOOGLE_TOKEN_ENDPOINT, refresh, pairs);
            if (refreshed == null || refreshed.token == null || refreshed.token.accessToken.isEmpty()) {
                throw new IOException("OAuth token refresh returned empty access_token");
            }
            String newAccess = refreshed.token.accessToken;
            long newExpiryMs = refreshed.token.expiryMs;
            SimpleDateFormat iso = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
            iso.setTimeZone(TimeZone.getTimeZone("UTC"));
            tokObj.put("access_token", newAccess);
            tokObj.put("expiry", iso.format(new java.util.Date(newExpiryMs)));
            root.put("token", tokObj);

            Context ctx = appContext != null ? appContext.getApplicationContext() : null;
            if (ctx != null && refreshed.winningPair != null) {
                SharedPreferences prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
                prefs.edit()
                        .putString(PREF_WINNING_ID, refreshed.winningPair.clientId)
                        .putString(PREF_WINNING_SECRET, refreshed.winningPair.clientSecret)
                        .apply();
            }
            return new TokenRefreshOutcome(newAccess, newExpiryMs, root.toString());
        } catch (AuthRequiredException | IOException e) {
            throw e;
        } catch (Throwable t) {
            throw new IOException("Failed to parse or refresh OAuth token: " + t.getMessage(), t);
        }
    }

    static File resolveCoreBinary(Context appContext) {
        if (appContext == null) {
            return null;
        }
        Context app = appContext.getApplicationContext();
        if (app == null) {
            return null;
        }
        com.agy.runtime.RuntimePaths paths = new com.agy.runtime.RuntimePaths(app);
        File primary = new File(paths.getBinDir(), com.agy.runtime.RuntimePaths.CORE_NAME);
        if (primary.isFile() && primary.canRead()) {
            return primary;
        }
        File legacy = new File(app.getFilesDir(), "runtime/bin/language_server");
        if (legacy.isFile() && legacy.canRead()) {
            return legacy;
        }
        return null;
    }

    private static List<OAuthClientPair> loadOAuthClientPairs(Context appContext) {
        List<OAuthClientPair> ordered = new ArrayList<>();
        Context app = appContext != null ? appContext.getApplicationContext() : null;
        SharedPreferences prefs = app != null
                ? app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                : null;
        String winId = prefs != null ? prefs.getString(PREF_WINNING_ID, "") : "";
        String winSec = prefs != null ? prefs.getString(PREF_WINNING_SECRET, "") : "";
        if (winId != null && !winId.isEmpty() && winSec != null && !winSec.isEmpty()) {
            ordered.add(new OAuthClientPair(winId, winSec));
        }

        File coreBin = resolveCoreBinary(app);
        if (coreBin == null) {
            return ordered;
        }
        String fp = coreBin.getName() + ":" + coreBin.length() + ":" + coreBin.lastModified();
        List<OAuthClientPair> extracted;
        synchronized (OAUTH_SCAN_LOCK) {
            if (fp.equals(cachedCoreFp) && cachedCorePairs != null && !cachedCorePairs.isEmpty()) {
                extracted = cachedCorePairs;
            } else {
                extracted = null;
                if (prefs != null && fp.equals(prefs.getString(PREF_CORE_FP, ""))) {
                    extracted = deserializePairs(prefs.getString(PREF_PAIRS_JSON, ""));
                }
                if (extracted == null || extracted.isEmpty()) {
                    try (FileInputStream fis = new FileInputStream(coreBin)) {
                        extracted = extractOAuthClientPairs(fis);
                    } catch (IOException e) {
                        Log.w(TAG, "Failed scanning " + coreBin.getName() + " for OAuth client pairs: " + e.getMessage());
                        extracted = new ArrayList<>();
                    }
                    if (prefs != null && !extracted.isEmpty()) {
                        prefs.edit()
                                .putString(PREF_CORE_FP, fp)
                                .putString(PREF_PAIRS_JSON, serializePairs(extracted))
                                .apply();
                    }
                }
                if (!extracted.isEmpty()) {
                    cachedCoreFp = fp;
                    cachedCorePairs = extracted;
                }
            }
        }
        for (OAuthClientPair p : extracted) {
            if (!p.clientId.equals(winId) || !p.clientSecret.equals(winSec)) {
                ordered.add(p);
            }
        }
        return ordered;
    }

    private static String serializePairs(List<OAuthClientPair> pairs) {
        JSONArray arr = new JSONArray();
        for (OAuthClientPair p : pairs) {
            try {
                JSONObject o = new JSONObject();
                o.put("id", p.clientId);
                o.put("secret", p.clientSecret);
                arr.put(o);
            } catch (Throwable ignored) {
            }
        }
        return arr.toString();
    }

    private static List<OAuthClientPair> deserializePairs(String raw) {
        List<OAuthClientPair> out = new ArrayList<>();
        if (raw == null || raw.isEmpty()) {
            return out;
        }
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String id = o.optString("id", "").trim();
                String sec = o.optString("secret", "").trim();
                if (!id.isEmpty() && !sec.isEmpty()) {
                    out.add(new OAuthClientPair(id, sec));
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    /**
     * Streams a binary and extracts Google OAuth client IDs and client secrets
     * in order of appearance using bounded regexes and a 256-byte chunk overlap.
     */
    static List<OAuthClientPair> extractOAuthClientPairs(InputStream in) throws IOException {
        Set<String> ids = new LinkedHashSet<>();
        Set<String> secrets = new LinkedHashSet<>();
        byte[] chunk = new byte[256 * 1024];
        String tail = "";
        int n;
        while ((n = in.read(chunk)) != -1) {
            String text = tail + new String(chunk, 0, n, StandardCharsets.ISO_8859_1);
            Matcher idMatcher = CLIENT_ID_PATTERN.matcher(text);
            while (idMatcher.find()) {
                ids.add(idMatcher.group(1));
            }
            Matcher secMatcher = CLIENT_SECRET_PATTERN.matcher(text);
            while (secMatcher.find()) {
                secrets.add(secMatcher.group(1));
            }
            tail = text.length() > 256 ? text.substring(text.length() - 256) : text;
        }
        List<String> idList = new ArrayList<>(ids);
        List<String> secretList = new ArrayList<>(secrets);
        List<OAuthClientPair> pairs = new ArrayList<>();
        int matched = Math.min(idList.size(), secretList.size());
        for (int i = 0; i < matched; i++) {
            pairs.add(new OAuthClientPair(idList.get(i), secretList.get(i)));
        }
        for (int i = 0; i < idList.size(); i++) {
            for (int j = 0; j < secretList.size(); j++) {
                if (i != j) {
                    pairs.add(new OAuthClientPair(idList.get(i), secretList.get(j)));
                }
            }
        }
        return pairs;
    }

    static RefreshResult refreshWithOAuthEndpoint(String tokenEndpoint,
                                                  String refreshToken,
                                                  List<OAuthClientPair> pairs)
            throws AuthRequiredException, IOException {
        IOException lastError = null;
        for (OAuthClientPair pair : pairs) {
            if (pair == null || pair.clientId.isEmpty() || pair.clientSecret.isEmpty()) {
                continue;
            }
            String form = "grant_type=refresh_token"
                    + "&refresh_token=" + URLEncoder.encode(refreshToken, "UTF-8")
                    + "&client_id=" + URLEncoder.encode(pair.clientId, "UTF-8")
                    + "&client_secret=" + URLEncoder.encode(pair.clientSecret, "UTF-8");
            HttpResult res = postForm(tokenEndpoint, form);
            if (res.status >= 200 && res.status < 300 && res.body != null) {
                try {
                    JSONObject obj = new JSONObject(res.body);
                    String access = obj.optString("access_token", "").trim();
                    long expiresInSec = obj.optLong("expires_in", 3599L);
                    if (expiresInSec <= 0L) {
                        expiresInSec = 3599L;
                    }
                    if (!access.isEmpty()) {
                        long expiryMs = System.currentTimeMillis() + expiresInSec * 1000L;
                        return new RefreshResult(
                                new TokenSnapshot(access, refreshToken, "", expiryMs),
                                pair);
                    }
                } catch (Throwable t) {
                    lastError = new IOException("Invalid OAuth token response", t);
                }
            } else {
                String errCode = "";
                try {
                    if (res.body != null && !res.body.isEmpty()) {
                        errCode = new JSONObject(res.body).optString("error", "").trim();
                    }
                } catch (Throwable ignored) {
                }
                if ("invalid_grant".equals(errCode)) {
                    throw new AuthRequiredException(
                            "Your Google session expired or was revoked. Sign in again in Antigravity.");
                }
                if ("invalid_client".equals(errCode) || "unauthorized_client".equals(errCode)) {
                    continue;
                }
                lastError = new IOException("OAuth token endpoint returned HTTP " + res.status
                        + (errCode.isEmpty() ? "" : " (" + errCode + ")"));
            }
        }
        if (lastError != null) {
            throw lastError;
        }
        return null;
    }

    private static HttpResult postForm(String urlStr, String formBody) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        try {
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
            byte[] bytes = formBody.getBytes(StandardCharsets.UTF_8);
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

    private TokenSnapshot readTokenFromStore() {
        if (appContext == null) {
            return null;
        }
        File file = OAuthTokenStore.activeTokenFile(appContext);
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
            String refresh = tokObj.optString("refresh_token", "").trim();
            if (refresh.isEmpty()) {
                refresh = tokObj.optString("refreshToken", "").trim();
            }
            String authMethod = root.optString("auth_method", "").trim();
            if (access.isEmpty() && refresh.isEmpty()) {
                return null;
            }
            long fallbackExpiry = System.currentTimeMillis() + DEFAULT_TTL_MS;
            long expiryMs = parseExpiryMillis(tokObj.opt("expiry"), fallbackExpiry);
            return new TokenSnapshot(access, refresh, authMethod, expiryMs);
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
            postLocalCore(base + "GetUserStatus", csrf, "{}", null, null);
        } catch (Throwable t) {
            Log.d(TAG, "Core GetUserStatus wake-up failed: " + t.getMessage());
        }
        try {
            postLocalCore(base + "GetAuthStatus", csrf, "{}", null, null);
        } catch (Throwable t) {
            Log.d(TAG, "Core GetAuthStatus wake-up failed: " + t.getMessage());
        }
    }

    private TokenSnapshot tryGetHubOAuthToken() {
        int port = endpointProvider != null ? endpointProvider.getCorePort() : 0;
        String csrf = endpointProvider != null ? endpointProvider.getCsrfToken() : "";
        String hubSecret = endpointProvider != null ? endpointProvider.getHubAuthSecret() : "";
        if (port <= 0 || csrf == null || csrf.isEmpty()) {
            return null;
        }
        try {
            String url = "https://127.0.0.1:" + port
                    + "/exa.language_server_pb.LanguageServerService/GetHubOAuthAccessToken";
            HttpResult res = postLocalCore(url, csrf, "{}", null, hubSecret);
            if (res.status == 403) {
                res = postLocalCore(url, csrf, "{}", "https://127.0.0.1:" + port, hubSecret);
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
                    return new TokenSnapshot(token, "", "", expiryMs);
                }
            } else {
                Log.w(TAG, "GetHubOAuthAccessToken returned HTTP " + res.status);
            }
        } catch (Throwable t) {
            Log.w(TAG, "GetHubOAuthAccessToken unavailable: " + t.getMessage());
        }
        return null;
    }

    private static HttpResult postLocalCore(String urlStr, String csrf, String jsonBody,
                                            String originHeader, String hubAuthSecret)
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
            if (hubAuthSecret != null && !hubAuthSecret.isEmpty()) {
                conn.setRequestProperty("X-Codeium-Hub-Auth-Secret", hubAuthSecret);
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

    private static String sha256Hex(String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format(Locale.US, "%02x", b & 0xFF));
            }
            return sb.toString();
        } catch (Throwable t) {
            return String.valueOf(input.hashCode());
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
        // Normalize RFC 3339 fractional seconds & timezone suffix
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

    static final class TokenSnapshot {
        final String accessToken;
        final String refreshToken;
        final String authMethod;
        final long expiryMs;

        TokenSnapshot(String accessToken, String refreshToken, String authMethod, long expiryMs) {
            this.accessToken = accessToken != null ? accessToken : "";
            this.refreshToken = refreshToken != null ? refreshToken : "";
            this.authMethod = authMethod != null ? authMethod : "";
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
