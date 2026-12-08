package com.agy.remote;

import com.agy.net.TcpKeepAlive;
import com.agy.runtime.RuntimeConfig;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLSocketFactory;

/**
 * Client for Google's Antigravity Remote Control Relay API:
 *   - POST /v1internal:listInstances
 *   - POST /v1internal:proxyCommand
 *   - POST /v1internal:streamProxyCommand?alt=sse
 *
 * Uses OAuth Bearer tokens from {@link RemoteAuthClient} and falls back
 * cleanly from daily-cloudcode-pa.googleapis.com to cloudcode-pa.googleapis.com.
 */
public final class RemoteRelayClient {

    public static final String[] DEFAULT_BASE_URLS = new String[]{
            "https://daily-cloudcode-pa.googleapis.com",
            "https://cloudcode-pa.googleapis.com",
            "https://antigravity.google.com"
    };

    private static final String PATH_LIST_INSTANCES =
            "/$rpc/devtools_jetski_boq_api_proto.ApiService/ListInstances";
    private static final String PATH_PROXY_COMMAND =
            "/$rpc/devtools_jetski_boq_api_proto.ApiService/ProxyCommand";
    private static final String PATH_STREAM_PROXY_COMMAND =
            "/$rpc/devtools_jetski_boq_api_proto.ApiService/StreamProxyCommand?alt=sse";

    private static final int CONNECT_TIMEOUT_MS = 12_000;
    private static final int UNARY_READ_TIMEOUT_MS = 60_000;
    /** 5-minute per-read idle timeout for SSE streams (paired with kernel TCP keepalive probes). */
    static final int STREAM_READ_TIMEOUT_MS = 300_000;

    private static volatile SSLSocketFactory keepAliveSslFactory;

    /**
     * Delegating SSLSocketFactory that enables {@code SO_KEEPALIVE} and tunes Linux kernel
     * keepalive probes ({@link TcpKeepAlive}) on every relay HTTPS socket so half-open
     * streaming connections fail promptly instead of hanging indefinitely.
     */
    static final class KeepAliveSSLSocketFactory extends SSLSocketFactory {
        private final SSLSocketFactory delegate;

        KeepAliveSSLSocketFactory(SSLSocketFactory delegate) {
            this.delegate = delegate;
        }

        private static Socket configureAndReturn(Socket s) {
            if (s != null) {
                TcpKeepAlive.configure(s);
            }
            return s;
        }

        @Override
        public String[] getDefaultCipherSuites() {
            return delegate.getDefaultCipherSuites();
        }

        @Override
        public String[] getSupportedCipherSuites() {
            return delegate.getSupportedCipherSuites();
        }

        @Override
        public Socket createSocket() throws IOException {
            return configureAndReturn(delegate.createSocket());
        }

        @Override
        public Socket createSocket(Socket s, String host, int port, boolean autoClose) throws IOException {
            boolean tuned = s != null && TcpKeepAlive.configure(s);
            Socket ssl = delegate.createSocket(s, host, port, autoClose);
            if (!tuned) {
                configureAndReturn(ssl);
            } else if (ssl != null) {
                try {
                    ssl.setKeepAlive(true);
                } catch (Exception ignored) {
                }
            }
            return ssl;
        }

        @Override
        public Socket createSocket(String host, int port) throws IOException {
            return configureAndReturn(delegate.createSocket(host, port));
        }

        @Override
        public Socket createSocket(String host, int port, InetAddress localHost, int localPort) throws IOException {
            return configureAndReturn(delegate.createSocket(host, port, localHost, localPort));
        }

        @Override
        public Socket createSocket(InetAddress host, int port) throws IOException {
            return configureAndReturn(delegate.createSocket(host, port));
        }

        @Override
        public Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort)
                throws IOException {
            return configureAndReturn(delegate.createSocket(address, port, localAddress, localPort));
        }
    }

    static SSLSocketFactory getKeepAliveSslFactory() {
        SSLSocketFactory cached = keepAliveSslFactory;
        if (cached != null) {
            return cached;
        }
        synchronized (RemoteRelayClient.class) {
            if (keepAliveSslFactory != null) {
                return keepAliveSslFactory;
            }
            keepAliveSslFactory = new KeepAliveSSLSocketFactory(HttpsURLConnection.getDefaultSSLSocketFactory());
            return keepAliveSslFactory;
        }
    }

    public interface TokenSource {
        String getAccessToken(boolean forceRefresh)
                throws RemoteAuthClient.AuthRequiredException, IOException;
        String getSelfInstanceId();
        void invalidate();
        default boolean hasLocalAuthSession() {
            return true;
        }
    }

    public static final class CancelHandle {
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private volatile HttpURLConnection activeConn;

        public boolean isCancelled() {
            return cancelled.get();
        }

        void attach(HttpURLConnection conn) {
            this.activeConn = conn;
            if (cancelled.get() && conn != null) {
                try {
                    conn.disconnect();
                } catch (Throwable ignored) {
                }
            }
        }

        public void cancel() {
            cancelled.set(true);
            HttpURLConnection c = activeConn;
            if (c != null) {
                try {
                    c.disconnect();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    public static final class UnaryResult {
        public final boolean ok;
        public final int status;
        public final int canonicalCode;
        public final String errorText;
        public final byte[] payload;
        public final Map<String, String> headers;

        private UnaryResult(boolean ok, int status, int canonicalCode, String errorText,
                            byte[] payload, Map<String, String> headers) {
            this.ok = ok;
            this.status = status;
            this.canonicalCode = canonicalCode;
            this.errorText = errorText;
            this.payload = payload != null ? payload : new byte[0];
            this.headers = headers != null ? headers : new HashMap<String, String>();
        }

        public static UnaryResult success(byte[] payload, Map<String, String> headers) {
            return new UnaryResult(true, 200, 0, null, payload, headers);
        }

        public static UnaryResult error(int status, int canonicalCode, String errorText) {
            return new UnaryResult(false, status, canonicalCode, errorText, null, null);
        }
    }

    public interface StreamListener {
        void onChunk(byte[] payload, Map<String, String> headers) throws IOException;
        void onDone() throws IOException;
        void onError(int status, int canonicalCode, String errorText) throws IOException;
    }

    private final TokenSource tokenSource;
    private final String[] baseUrls;
    private final String userAgent;
    private volatile int preferredBaseIdx = 0;

    public RemoteRelayClient(final RemoteAuthClient authClient) {
        this(new TokenSource() {
            @Override
            public String getAccessToken(boolean forceRefresh)
                    throws RemoteAuthClient.AuthRequiredException, IOException {
                return authClient.getAccessToken(forceRefresh);
            }

            @Override
            public String getSelfInstanceId() {
                return authClient.getSelfInstanceId();
            }

            @Override
            public void invalidate() {
                authClient.invalidate();
            }

            @Override
            public boolean hasLocalAuthSession() {
                return authClient.hasLocalAuthSession();
            }
        }, DEFAULT_BASE_URLS, "antigravity/" + RuntimeConfig.CORE_VERSION);
    }

    public RemoteRelayClient(TokenSource tokenSource, String[] baseUrls, String userAgent) {
        this.tokenSource = tokenSource;
        this.baseUrls = (baseUrls != null && baseUrls.length > 0) ? baseUrls : DEFAULT_BASE_URLS;
        this.userAgent = (userAgent != null && !userAgent.isEmpty())
                ? userAgent : "antigravity/" + RuntimeConfig.CORE_VERSION;
    }

    public JSONObject listInstances() {
        JSONObject out = new JSONObject();
        try {
            String token = tokenSource.getAccessToken(false);
            RawHttpResponse res = postWithFallbackAndAuthRetry(
                    PATH_LIST_INSTANCES, "{}", token, UNARY_READ_TIMEOUT_MS);
            if (res.status == 401) {
                boolean hasSession = tokenSource.hasLocalAuthSession();
                out.put("ok", false);
                out.put("status", 401);
                out.put("authRequired", !hasSession);
                out.put("error", hasSession
                        ? "Google session token was rejected by the Remote Control relay (HTTP 401). Tap Refresh or re-sign in if this persists."
                        : "Sign in with Google in Antigravity Android first to use Remote Desktop.");
                out.put("instances", new JSONArray());
                return out;
            }
            if (res.status < 200 || res.status >= 300) {
                ErrorInfo err = parseGoogleError(res.status, res.body);
                out.put("ok", false);
                out.put("status", res.status);
                out.put("error", err.message);
                out.put("instances", new JSONArray());
                return out;
            }

            String selfId = tokenSource.getSelfInstanceId();
            JSONObject parsed = new JSONObject(res.body != null && !res.body.isEmpty() ? res.body : "{}");
            JSONArray rawList = parsed.optJSONArray("instances");
            JSONArray filtered = new JSONArray();
            List<JSONObject> liveProbeCandidates = new ArrayList<>();
            if (rawList != null) {
                for (int i = 0; i < rawList.length(); i++) {
                    JSONObject inst = rawList.optJSONObject(i);
                    if (inst == null) continue;
                    String uuid = inst.optString("uuid", "").trim();
                    if (uuid.isEmpty()) continue;
                    if (selfId != null && !selfId.isEmpty() && selfId.equals(uuid)) {
                        continue; // Exclude this Android device itself
                    }
                    JSONObject meta = inst.optJSONObject("metadata");
                    String name = meta != null ? meta.optString("name", "").trim() : "";
                    if (name.isEmpty()) {
                        String shortId = uuid.length() > 8 ? uuid.substring(0, 8) : uuid;
                        name = "Desktop (" + shortId + ")";
                    }
                    String version = meta != null ? meta.optString("version", "") : "";
                    String rawStatus = inst.optString("status", "");
                    String normalizedStatus = normalizeInstanceStatus(rawStatus);
                    String lastUpdated = inst.optString("statusLastUpdatedAt",
                            inst.optString("status_last_updated_at", ""));

                    JSONObject item = new JSONObject();
                    item.put("uuid", uuid);
                    item.put("name", name);
                    item.put("version", version);
                    item.put("status", normalizedStatus);
                    item.put("rawStatus", rawStatus);
                    item.put("statusLastUpdatedAt", lastUpdated);
                    item.put("supportsChunking", meta != null && meta.optBoolean("supportsChunking", false));
                    filtered.put(item);
                    if ("online".equals(normalizedStatus) || "idle".equals(normalizedStatus)) {
                        liveProbeCandidates.add(item);
                    }
                }
            }

            // Active live ping so Refresh immediately detects a Desktop whose internet just dropped
            // without waiting for server-side heartbeat expiry.
            if (!liveProbeCandidates.isEmpty()) {
                probeLiveCandidates(liveProbeCandidates);
            }

            out.put("ok", true);
            out.put("instances", filtered);
            return out;
        } catch (RemoteAuthClient.AuthRequiredException e) {
            try {
                out.put("ok", false);
                out.put("authRequired", true);
                out.put("error", e.getMessage());
                out.put("instances", new JSONArray());
            } catch (Throwable ignored) {
            }
            return out;
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("error", t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName());
                out.put("instances", new JSONArray());
            } catch (Throwable ignored) {
            }
            return out;
        }
    }

    public static final class ReachabilityResult {
        public final boolean reachable;
        public final boolean offline;
        public final boolean authRequired;
        public final String status;
        public final String resolvedName;
        public final String error;

        public ReachabilityResult(boolean reachable, boolean offline, boolean authRequired,
                                  String status, String resolvedName, String error) {
            this.reachable = reachable;
            this.offline = offline;
            this.authRequired = authRequired;
            this.status = status != null ? status : "unknown";
            this.resolvedName = resolvedName != null ? resolvedName : "";
            this.error = error != null ? error : "";
        }
    }

    private void probeLiveCandidates(List<JSONObject> candidates) {
        int poolSize = Math.min(candidates.size(), 5);
        ExecutorService pool = Executors.newFixedThreadPool(poolSize);
        try {
            List<Future<Boolean>> futures = new ArrayList<>(candidates.size());
            for (final JSONObject item : candidates) {
                final String uuid = item.optString("uuid", "");
                futures.add(pool.submit(new Callable<Boolean>() {
                    @Override
                    public Boolean call() {
                        return isInstanceRespondingLive(uuid);
                    }
                }));
            }
            long deadlineMs = System.currentTimeMillis() + 5000L;
            for (int i = 0; i < candidates.size(); i++) {
                boolean alive = false;
                try {
                    long rem = Math.max(50L, deadlineMs - System.currentTimeMillis());
                    alive = futures.get(i).get(rem, TimeUnit.MILLISECONDS);
                } catch (Throwable ignored) {
                    alive = false;
                }
                if (!alive) {
                    try {
                        candidates.get(i).put("status", "offline");
                    } catch (Throwable ignored) {
                    }
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private boolean isInstanceRespondingLive(String uuid) {
        UnaryResult res = proxyCommandWithTimeout(
                uuid,
                "/exa.language_server_pb.LanguageServerService/GetRemoteControlInfo",
                null,
                "{}".getBytes(StandardCharsets.UTF_8),
                4000);
        if (res.ok) {
            return true;
        }
        return res.status != 404
                && res.status != 408
                && res.status != 502
                && res.status != 503
                && res.status != 504
                && res.canonicalCode != 4
                && res.canonicalCode != 5
                && res.canonicalCode != 14;
    }

    /**
     * Pre-flight reachability check before opening the Remote Desktop WebView.
     * Prevents transitioning to a blank WebView when the target Desktop is offline
     * or unreachable, and resolves the Desktop's real hostname when available.
     */
    public ReachabilityResult checkInstanceReachable(String targetUuid) {
        if (targetUuid == null || targetUuid.trim().isEmpty()) {
            return new ReachabilityResult(false, true, false, "offline", "",
                    "Invalid Desktop ID.");
        }
        String uuid = targetUuid.trim();
        JSONObject list = listInstances();
        if (list.optBoolean("authRequired", false)) {
            return new ReachabilityResult(false, false, true, "unknown", "",
                    list.optString("error", "Sign in with Google in Antigravity Android first."));
        }
        if (list.optBoolean("ok", false)) {
            JSONArray arr = list.optJSONArray("instances");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject item = arr.optJSONObject(i);
                    if (item == null) continue;
                    if (uuid.equals(item.optString("uuid", "").trim())) {
                        String st = item.optString("status", "unknown");
                        String nm = item.optString("name", "");
                        if ("online".equals(st) || "idle".equals(st)) {
                            return new ReachabilityResult(true, false, false, st, nm, "");
                        }
                        return new ReachabilityResult(false, true, false, "offline", nm,
                                "Desktop \"" + (nm.isEmpty() ? uuid : nm)
                                        + "\" is offline. Open Antigravity on your Desktop and enable Remote Control.");
                    }
                }
            }
            return new ReachabilityResult(false, true, false, "offline", "",
                    "Desktop not found or offline. Make sure Desktop is signed in with the same Google account and Remote Control is enabled.");
        }
        return new ReachabilityResult(false, true, false, "unknown", "",
                list.optString("error", "Failed to reach Remote Desktop server."));
    }

    public UnaryResult proxyCommand(String targetUuid, String rpcPath,
                                    Map<String, String> reqHeaders, byte[] reqBody) {
        return proxyCommandWithTimeout(targetUuid, rpcPath, reqHeaders, reqBody, UNARY_READ_TIMEOUT_MS);
    }

    private UnaryResult proxyCommandWithTimeout(String targetUuid, String rpcPath,
                                                Map<String, String> reqHeaders, byte[] reqBody,
                                                int readTimeoutMs) {
        if (targetUuid == null || targetUuid.trim().isEmpty()) {
            return UnaryResult.error(400, 3, "Missing targetInstanceUuid");
        }
        if (rpcPath == null || rpcPath.trim().isEmpty()) {
            return UnaryResult.error(400, 3, "Missing rpcPath");
        }
        try {
            String token = tokenSource.getAccessToken(false);
            String payloadJson = buildProxyRequestJson(targetUuid.trim(), rpcPath.trim(), reqHeaders, reqBody, false);
            RawHttpResponse res = postWithFallbackAndAuthRetry(
                    PATH_PROXY_COMMAND, payloadJson, token, readTimeoutMs);
            if (res.status < 200 || res.status >= 300) {
                ErrorInfo err = parseGoogleError(res.status, res.body);
                return UnaryResult.error(res.status, err.canonicalCode, err.message);
            }

            JSONObject obj = new JSONObject(res.body != null && !res.body.isEmpty() ? res.body : "{}");
            String payloadB64 = obj.optString("payload", "");
            byte[] decoded = RelayCodec.base64Decode(payloadB64);
            Map<String, String> respHeaders = jsonToHeaderMap(obj.optJSONObject("headers"));

            // Check if Desktop language_server returned a non-2xx ConnectRPC unary error inside headers
            String upstreamErrStatus = RelayCodec.extractUpstreamErrorStatus(respHeaders);
            if (upstreamErrStatus != null) {
                int code = 500;
                try {
                    code = Integer.parseInt(upstreamErrStatus);
                } catch (NumberFormatException ignored) {
                }
                ErrorInfo err = parseConnectOrRawError(code, decoded);
                return UnaryResult.error(code, err.canonicalCode, err.message);
            }
            return UnaryResult.success(decoded, respHeaders);
        } catch (RemoteAuthClient.AuthRequiredException e) {
            return UnaryResult.error(401, 16, e.getMessage());
        } catch (Throwable t) {
            String msg = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
            return UnaryResult.error(503, 14, msg);
        }
    }

    public void streamProxyCommand(String targetUuid, String rpcPath,
                                   Map<String, String> reqHeaders, byte[] reqBody,
                                   StreamListener listener, CancelHandle cancelHandle) {
        if (cancelHandle == null) {
            cancelHandle = new CancelHandle();
        }
        if (targetUuid == null || targetUuid.trim().isEmpty()) {
            safeOnError(listener, 400, 3, "Missing targetInstanceUuid");
            return;
        }
        if (rpcPath == null || rpcPath.trim().isEmpty()) {
            safeOnError(listener, 400, 3, "Missing rpcPath");
            return;
        }
        try {
            String token = tokenSource.getAccessToken(false);
            String reqJson = buildProxyRequestJson(targetUuid.trim(), rpcPath.trim(), reqHeaders, reqBody, true);
            byte[] reqBytes = reqJson.getBytes(StandardCharsets.UTF_8);

            boolean retriedAuth = false;
            final AtomicBoolean responseCommitted = new AtomicBoolean(false);
            int startIdx = preferredBaseIdx;
            for (int attempt = 0; attempt < baseUrls.length; attempt++) {
                if (cancelHandle.isCancelled()) {
                    return;
                }
                int idx = (startIdx + attempt) % baseUrls.length;
                String baseUrl = baseUrls[idx];
                String fullUrl = baseUrl + PATH_STREAM_PROXY_COMMAND;

                HttpURLConnection conn = null;
                try {
                    conn = openPost(fullUrl, token, reqBytes, STREAM_READ_TIMEOUT_MS, true);
                    cancelHandle.attach(conn);
                    int status = conn.getResponseCode();
                    if (status == 401 && !retriedAuth) {
                        retriedAuth = true;
                        conn.disconnect();
                        tokenSource.invalidate();
                        token = tokenSource.getAccessToken(true);
                        attempt--; // retry same host with refreshed token
                        continue;
                    }
                    if ((status == 401 || status == 404) && attempt + 1 < baseUrls.length) {
                        conn.disconnect();
                        continue;
                    }
                    if (status < 200 || status >= 300) {
                        String errBody = readStreamUtf8(conn.getErrorStream());
                        ErrorInfo err = parseGoogleError(status, errBody);
                        safeOnError(listener, status, err.canonicalCode, err.message);
                        return;
                    }

                    preferredBaseIdx = idx;
                    String contentType = conn.getContentType();
                    boolean isSse = contentType != null
                            && contentType.toLowerCase(Locale.US).contains("text/event-stream");
                    final StreamListener targetListener = listener;
                    final CancelHandle handle = cancelHandle;
                    RelayCodec.ChunkHandler chunkHandler = new RelayCodec.ChunkHandler() {
                        @Override
                        public void onJsonObject(String json) throws IOException {
                            if (handle.isCancelled()) {
                                return;
                            }
                            try {
                                JSONObject obj = new JSONObject(json);
                                if (obj.has("error") && obj.optJSONObject("error") != null) {
                                    ErrorInfo err = parseGoogleError(500, json);
                                    responseCommitted.set(true);
                                    try {
                                        if (targetListener != null) {
                                            targetListener.onError(500, err.canonicalCode, err.message);
                                        }
                                    } finally {
                                        handle.cancel();
                                    }
                                    return;
                                }
                                String payloadB64 = obj.optString("payload", "");
                                byte[] chunk = RelayCodec.base64Decode(payloadB64);
                                Map<String, String> headers = jsonToHeaderMap(obj.optJSONObject("headers"));
                                if (chunk.length > 0 || !headers.isEmpty()) {
                                    responseCommitted.set(true);
                                    if (targetListener != null) {
                                        targetListener.onChunk(chunk, headers);
                                    }
                                }
                            } catch (IOException ioe) {
                                throw ioe;
                            } catch (Exception ignored) {
                            }
                        }
                    };

                    try (InputStream in = conn.getInputStream()) {
                        if (isSse) {
                            RelayCodec.parseSseStream(in, chunkHandler);
                        } else {
                            RelayCodec.parseJsonArrayStream(in, chunkHandler);
                        }
                    }
                    if (!cancelHandle.isCancelled()) {
                        responseCommitted.set(true);
                        if (listener != null) {
                            listener.onDone();
                        }
                    }
                    return;
                } catch (IOException ioe) {
                    if (cancelHandle.isCancelled()) {
                        return;
                    }
                    // Never retry another relay host after response headers/chunks have been
                    // flushed to the listener, or already-delivered chunks would be duplicated.
                    if (!responseCommitted.get() && attempt + 1 < baseUrls.length) {
                        continue;
                    }
                    String msg = ioe.getMessage() != null ? ioe.getMessage() : "Stream connection lost";
                    safeOnError(listener, 503, 14, msg);
                    return;
                } finally {
                    if (conn != null) {
                        try {
                            conn.disconnect();
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }
        } catch (RemoteAuthClient.AuthRequiredException e) {
            safeOnError(listener, 401, 16, e.getMessage());
        } catch (Throwable t) {
            if (!cancelHandle.isCancelled()) {
                String msg = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
                safeOnError(listener, 503, 14, msg);
            }
        }
    }

    private RawHttpResponse postWithFallbackAndAuthRetry(String path, String jsonBody,
                                                         String initialToken, int readTimeoutMs)
            throws RemoteAuthClient.AuthRequiredException, IOException {
        byte[] reqBytes = jsonBody.getBytes(StandardCharsets.UTF_8);
        String token = initialToken;
        boolean retriedAuth = false;
        IOException lastIo = null;
        int startIdx = preferredBaseIdx;

        for (int attempt = 0; attempt < baseUrls.length; attempt++) {
            int idx = (startIdx + attempt) % baseUrls.length;
            String fullUrl = baseUrls[idx] + path;
            HttpURLConnection conn = null;
            try {
                conn = openPost(fullUrl, token, reqBytes, readTimeoutMs, false);
                int status = conn.getResponseCode();
                InputStream is = status >= 200 && status < 400
                        ? conn.getInputStream() : conn.getErrorStream();
                String body = readStreamUtf8(is);

                if (status == 401 && !retriedAuth) {
                    retriedAuth = true;
                    tokenSource.invalidate();
                    token = tokenSource.getAccessToken(true);
                    attempt--;
                    continue;
                }
                if ((status == 401 || status == 404) && attempt + 1 < baseUrls.length) {
                    continue;
                }
                if (status >= 200 && status < 300) {
                    preferredBaseIdx = idx;
                }
                return new RawHttpResponse(status, body);
            } catch (IOException ioe) {
                lastIo = ioe;
            } finally {
                if (conn != null) {
                    try {
                        conn.disconnect();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        throw lastIo != null ? lastIo : new IOException("Relay request failed");
    }

    private HttpURLConnection openPost(String fullUrl, String token, byte[] reqBytes,
                                       int readTimeoutMs, boolean sse)
            throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(fullUrl).openConnection();
        if (conn instanceof HttpsURLConnection) {
            ((HttpsURLConnection) conn).setSSLSocketFactory(getKeepAliveSslFactory());
        }
        conn.setRequestMethod("POST");
        int connTimeout = readTimeoutMs > 0 ? Math.min(CONNECT_TIMEOUT_MS, readTimeoutMs) : CONNECT_TIMEOUT_MS;
        conn.setConnectTimeout(connTimeout);
        conn.setReadTimeout(readTimeoutMs);
        conn.setUseCaches(false);
        conn.setDoOutput(true);
        conn.setRequestProperty("Authorization", "Bearer " + token);
        conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
        conn.setRequestProperty("Cache-Control", "no-cache, no-store");
        if (sse) {
            conn.setRequestProperty("Accept", "text/event-stream");
        }
        conn.setRequestProperty("User-Agent", userAgent);
        conn.setFixedLengthStreamingMode(reqBytes.length);
        try (OutputStream os = conn.getOutputStream()) {
            os.write(reqBytes);
            os.flush();
        }
        return conn;
    }

    private static String buildProxyRequestJson(String targetUuid, String rpcPath,
                                                Map<String, String> reqHeaders,
                                                byte[] reqBody, boolean streaming) {
        try {
            JSONObject obj = new JSONObject();
            obj.put("targetInstanceUuid", targetUuid);
            obj.put("rpcPath", rpcPath);
            if (reqBody != null && reqBody.length > 0) {
                obj.put("payload", RelayCodec.base64Encode(reqBody));
            }
            JSONObject hdrs = new JSONObject();
            boolean hasContentType = false;
            if (reqHeaders != null) {
                for (Map.Entry<String, String> e : reqHeaders.entrySet()) {
                    if (e.getKey() == null || e.getValue() == null) continue;
                    String lk = e.getKey().toLowerCase(Locale.US);
                    if ("content-type".equals(lk)) {
                        hasContentType = true;
                    }
                    hdrs.put(lk, e.getValue());
                }
            }
            if (!hasContentType) {
                hdrs.put("content-type", streaming ? "application/connect+proto" : "application/json");
            }
            hdrs.put("x-is-streaming", streaming ? "true" : "false");
            obj.put("headers", hdrs);
            return obj.toString();
        } catch (Exception e) {
            throw new IllegalStateException("Failed to build ProxyCommandRequest JSON", e);
        }
    }

    private static Map<String, String> jsonToHeaderMap(JSONObject obj) {
        Map<String, String> out = new HashMap<>();
        if (obj == null) {
            return out;
        }
        Iterator<String> keys = obj.keys();
        while (keys.hasNext()) {
            String k = keys.next();
            if (k != null) {
                out.put(k.toLowerCase(Locale.US), obj.optString(k, ""));
            }
        }
        return out;
    }

    private static String normalizeInstanceStatus(String raw) {
        if (raw == null) return "unknown";
        String u = raw.trim().toUpperCase(Locale.US);
        if (u.contains("CONNECTED") && !u.contains("DISCONNECTED")) return "online";
        if (u.contains("IDLE")) return "idle";
        if (u.contains("DISCONNECTED")) return "offline";
        return "unknown";
    }

    private static ErrorInfo parseGoogleError(int httpStatus, String body) {
        String message = "HTTP " + httpStatus;
        String statusStr = "";
        if (body != null && !body.trim().isEmpty()) {
            try {
                JSONObject root = new JSONObject(body);
                JSONObject err = root.optJSONObject("error");
                if (err != null) {
                    String m = err.optString("message", "").trim();
                    if (!m.isEmpty()) message = m;
                    statusStr = err.optString("status", "");
                } else {
                    String m = root.optString("message", "").trim();
                    if (!m.isEmpty()) message = m;
                    String c = root.optString("code", "").trim();
                    int cc = RelayCodec.mapConnectCodeToCanonical(c);
                    if (cc > 0) {
                        return new ErrorInfo(message, cc);
                    }
                }
            } catch (Exception ignored) {
                String snippet = body.trim();
                if (snippet.length() > 240) snippet = snippet.substring(0, 240);
                message = snippet;
            }
        }
        int canonical = RelayCodec.mapGoogleStatusToCanonical(statusStr, httpStatus);
        return new ErrorInfo(message, canonical);
    }

    private static ErrorInfo parseConnectOrRawError(int httpStatus, byte[] decodedPayload) {
        String text = decodedPayload != null && decodedPayload.length > 0
                ? new String(decodedPayload, StandardCharsets.UTF_8) : "";
        if (!text.trim().isEmpty()) {
            try {
                JSONObject obj = new JSONObject(text);
                String codeStr = obj.optString("code", "");
                String msg = obj.optString("message", "").trim();
                int cc = RelayCodec.mapConnectCodeToCanonical(codeStr);
                if (cc > 0) {
                    return new ErrorInfo(msg.isEmpty() ? codeStr : msg, cc);
                }
                if (!msg.isEmpty()) {
                    return new ErrorInfo(msg, RelayCodec.mapHttpStatusToCanonical(httpStatus));
                }
            } catch (Exception ignored) {
            }
        }
        return new ErrorInfo(text.isEmpty() ? ("HTTP " + httpStatus) : text,
                RelayCodec.mapHttpStatusToCanonical(httpStatus));
    }

    private static String readStreamUtf8(InputStream in) throws IOException {
        if (in == null) {
            return "";
        }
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

    private static void safeOnError(StreamListener listener, int status, int canonicalCode, String msg) {
        if (listener == null) return;
        try {
            listener.onError(status, canonicalCode, msg);
        } catch (Throwable ignored) {
        }
    }

    private static final class RawHttpResponse {
        final int status;
        final String body;

        RawHttpResponse(int status, String body) {
            this.status = status;
            this.body = body;
        }
    }

    private static final class ErrorInfo {
        final String message;
        final int canonicalCode;

        ErrorInfo(String message, int canonicalCode) {
            this.message = message;
            this.canonicalCode = canonicalCode;
        }
    }
}
