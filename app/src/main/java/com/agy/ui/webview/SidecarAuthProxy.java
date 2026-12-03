package com.agy.ui.webview;

import android.net.Uri;
import android.util.Log;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;

import com.agy.util.MimeTypes;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Authenticates GET/HEAD subresource and API requests from the WebView to local HTTP
 * sidecar gateways (e.g., Swarm, Device Hub, Compose Preview).
 *
 * <p>Because the main workbench loads from {@code https://127.0.0.1:<corePort>} while
 * sidecar gateways run on {@code http://localhost:<sidecarPort>}, Chromium treats the
 * iframe as cross-site and drops {@code SameSite=Strict} session cookies on subresources
 * ({@code /styles.css}, {@code /app.js}, {@code /preload.js}), causing 401 {@code text/plain}
 * errors under {@code nosniff}. Capturing the initial {@code ?token=} and {@code Set-Cookie}
 * per sidecar port and forwarding them over loopback restores native rendering.
 */
public final class SidecarAuthProxy {

    private static final String TAG = "WebViewHost";
    private static final int MAX_TRACKED_PORTS = 64;
    private static final int CONNECT_TIMEOUT_MS = 5000;
    private static final int READ_TIMEOUT_MS = 15000;

    private final ConcurrentHashMap<Integer, String> tokenByPort = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, String> cookieByPort = new ConcurrentHashMap<>();

    public WebResourceResponse intercept(WebResourceRequest request, int corePort, int gwPort) {
        if (request == null || request.getUrl() == null) {
            return null;
        }
        Uri uri = request.getUrl();
        if (!"http".equalsIgnoreCase(uri.getScheme())) {
            return null;
        }
        if (!isLoopbackSidecarHost(uri.getHost())) {
            return null;
        }
        int port = uri.getPort();
        if (!isAllowedSidecarPort(port, corePort, gwPort)) {
            return null;
        }

        String method = request.getMethod() != null
                ? request.getMethod().toUpperCase(Locale.US)
                : "GET";

        Map<String, String> reqHeaders = request.getRequestHeaders();
        String urlToken = null;
        try {
            urlToken = uri.getQueryParameter("token");
        } catch (Exception ignored) {
        }
        if (urlToken == null || urlToken.trim().isEmpty()) {
            urlToken = findHeaderCaseInsensitive(reqHeaders, "X-Sidecar-Token");
        }
        if (urlToken != null && !urlToken.trim().isEmpty()) {
            putBounded(tokenByPort, port, urlToken.trim());
        }

        if (!"GET".equals(method) && !"HEAD".equals(method)) {
            return null;
        }

        String knownToken = tokenByPort.get(port);
        if (knownToken == null || knownToken.isEmpty()) {
            return null;
        }

        HttpURLConnection conn = null;
        try {
            String targetUrl = uri.toString();
            String cookie = cookieByPort.get(port);
            if ((cookie == null || cookie.isEmpty())
                    && (urlToken == null || urlToken.trim().isEmpty())) {
                String encodedToken = java.net.URLEncoder.encode(knownToken, "UTF-8");
                targetUrl = targetUrl + (targetUrl.indexOf('?') >= 0 ? "&token=" : "?token=") + encodedToken;
            }
            conn = (HttpURLConnection) new URL(targetUrl).openConnection();
            conn.setRequestMethod(method);
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);

            copySafeRequestHeaders(reqHeaders, conn);
            conn.setRequestProperty("Accept-Encoding", "identity");
            conn.setRequestProperty("X-Sidecar-Token", knownToken);
            conn.setRequestProperty("Sec-Fetch-Site", "same-origin");
            conn.setRequestProperty("Referer", "http://" + uri.getHost() + ":" + port + "/");

            if (cookie != null && !cookie.isEmpty()) {
                conn.setRequestProperty("Cookie", cookie);
            }

            int status = conn.getResponseCode();
            String reason = sanitizeReasonPhrase(status, conn.getResponseMessage());

            captureSetCookies(conn, port);

            String[] ctParts = parseContentTypeHeader(conn.getContentType(), uri.getPath());
            String mime = ctParts[0];
            String encoding = ctParts[1];

            Map<String, String> respHeaders = buildSafeResponseHeaders(conn);

            if (!"HEAD".equals(method) && status >= 200 && status < 400
                    && "text/event-stream".equalsIgnoreCase(mime)) {
                final HttpURLConnection streamConn = conn;
                InputStream sseStream = new FilterInputStream(streamConn.getInputStream()) {
                    @Override
                    public void close() throws IOException {
                        try {
                            super.close();
                        } finally {
                            streamConn.disconnect();
                        }
                    }
                };
                conn = null;
                return new WebResourceResponse(mime, encoding, status, reason, respHeaders, sseStream);
            }

            byte[] body;
            if ("HEAD".equals(method) || status == 204 || status == 304) {
                body = new byte[0];
            } else {
                InputStream in = (status >= 200 && status < 400)
                        ? conn.getInputStream()
                        : conn.getErrorStream();
                body = readAllBytes(in);
            }

            respHeaders.put("Content-Length", String.valueOf(body.length));
            return new WebResourceResponse(mime, encoding, status, reason, respHeaders,
                    new ByteArrayInputStream(body));
        } catch (Exception e) {
            Log.w(TAG, "sidecar proxy failed for port " + port + ": " + e.getMessage());
            return null;
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    private void captureSetCookies(HttpURLConnection conn, int port) {
        Map<String, List<String>> hdrs = conn.getHeaderFields();
        if (hdrs == null) {
            return;
        }
        String current = cookieByPort.get(port);
        for (Map.Entry<String, List<String>> entry : hdrs.entrySet()) {
            String name = entry.getKey();
            if (name == null || !"set-cookie".equalsIgnoreCase(name)) {
                continue;
            }
            List<String> values = entry.getValue();
            if (values == null) {
                continue;
            }
            for (String raw : values) {
                String nv = extractCookieNameValue(raw);
                if (!nv.isEmpty()) {
                    current = mergeCookieHeader(current, nv);
                }
            }
        }
        if (current != null && !current.isEmpty()) {
            putBounded(cookieByPort, port, current);
        }
    }

    private static void putBounded(ConcurrentHashMap<Integer, String> map, int port, String val) {
        if (map.size() >= MAX_TRACKED_PORTS && !map.containsKey(port)) {
            map.clear();
        }
        map.put(port, val);
    }

    private static void copySafeRequestHeaders(Map<String, String> reqHeaders, HttpURLConnection conn) {
        if (reqHeaders == null) {
            return;
        }
        for (Map.Entry<String, String> entry : reqHeaders.entrySet()) {
            String k = entry.getKey();
            String v = entry.getValue();
            if (k == null || v == null) {
                continue;
            }
            String kl = k.toLowerCase(Locale.US);
            if ("accept".equals(kl) || "accept-language".equals(kl)
                    || "if-none-match".equals(kl) || "if-modified-since".equals(kl)
                    || "range".equals(kl) || "cache-control".equals(kl)
                    || "pragma".equals(kl)) {
                conn.setRequestProperty(k, v);
            }
        }
    }

    private static Map<String, String> buildSafeResponseHeaders(HttpURLConnection conn) {
        Map<String, String> out = new LinkedHashMap<>();
        Map<String, List<String>> hdrs = conn.getHeaderFields();
        if (hdrs == null) {
            return out;
        }
        for (Map.Entry<String, List<String>> entry : hdrs.entrySet()) {
            String k = entry.getKey();
            if (k == null) {
                continue;
            }
            String kl = k.toLowerCase(Locale.US);
            if ("set-cookie".equals(kl) || "transfer-encoding".equals(kl)
                    || "content-encoding".equals(kl) || "connection".equals(kl)
                    || "content-length".equals(kl)) {
                continue;
            }
            List<String> vals = entry.getValue();
            if (vals != null && !vals.isEmpty()) {
                String last = vals.get(vals.size() - 1);
                if (last != null) {
                    out.put(k, last);
                }
            }
        }
        return out;
    }

    private static String findHeaderCaseInsensitive(Map<String, String> headers, String target) {
        if (headers == null || target == null) {
            return null;
        }
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (entry.getKey() != null && target.equalsIgnoreCase(entry.getKey())) {
                return entry.getValue();
            }
        }
        return null;
    }

    private static byte[] readAllBytes(InputStream in) {
        if (in == null) {
            return new byte[0];
        }
        try (InputStream is = in; ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) != -1) {
                baos.write(buf, 0, n);
            }
            return baos.toByteArray();
        } catch (Exception ignored) {
            return new byte[0];
        }
    }

    // -------------------------------------------------------------------------
    // Pure-Java static helpers (covered by SidecarAuthProxyTest)
    // -------------------------------------------------------------------------

    public static boolean isLoopbackSidecarHost(String host) {
        if (host == null) {
            return false;
        }
        String h = host.trim().toLowerCase(Locale.US);
        return "localhost".equals(h) || "127.0.0.1".equals(h);
    }

    public static boolean isAllowedSidecarPort(int port, int corePort, int gwPort) {
        return port > 0 && port <= 65535 && port != corePort && port != gwPort;
    }

    /**
     * Splits a {@code Content-Type} header into {@code [pureMime, charsetOrNull]}.
     * Guarantees pure MIME (no {@code ; charset=...}) because Android {@link WebResourceResponse}
     * treats a parameterized MIME string as malformed.
     */
    public static String[] parseContentTypeHeader(String rawContentType, String fallbackPath) {
        String mime = "";
        String charset = null;
        if (rawContentType != null && !rawContentType.trim().isEmpty()) {
            String[] parts = rawContentType.split(";");
            mime = parts[0].trim().toLowerCase(Locale.US);
            for (int i = 1; i < parts.length; i++) {
                String param = parts[i].trim();
                if (param.toLowerCase(Locale.US).startsWith("charset=")) {
                    String cs = param.substring("charset=".length()).trim();
                    if (cs.startsWith("\"") && cs.endsWith("\"") && cs.length() >= 2) {
                        cs = cs.substring(1, cs.length() - 1).trim();
                    }
                    if (!cs.isEmpty()) {
                        charset = cs;
                    }
                }
            }
        }
        if (mime.isEmpty() || "application/octet-stream".equals(mime)) {
            if (fallbackPath != null && !fallbackPath.isEmpty()) {
                String guessed = MimeTypes.getMimeType(fallbackPath);
                if (!"application/octet-stream".equals(guessed) || mime.isEmpty()) {
                    mime = guessed;
                }
            }
        }
        if (mime.isEmpty()) {
            mime = "application/octet-stream";
        }
        if (charset == null && MimeTypes.isTextMime(mime)) {
            charset = "UTF-8";
        }
        return new String[]{mime, charset};
    }

    public static String extractCookieNameValue(String setCookieHeader) {
        if (setCookieHeader == null) {
            return "";
        }
        int semi = setCookieHeader.indexOf(';');
        String pair = (semi >= 0 ? setCookieHeader.substring(0, semi) : setCookieHeader).trim();
        int eq = pair.indexOf('=');
        if (eq <= 0) {
            return "";
        }
        String name = pair.substring(0, eq).trim();
        return name.isEmpty() ? "" : pair;
    }

    public static String mergeCookieHeader(String existing, String nameValue) {
        if (nameValue == null || nameValue.trim().isEmpty()) {
            return existing != null ? existing : "";
        }
        String cleanNew = nameValue.trim();
        int eq = cleanNew.indexOf('=');
        if (eq <= 0) {
            return existing != null ? existing : "";
        }
        String newName = cleanNew.substring(0, eq).trim();

        Map<String, String> merged = new LinkedHashMap<>();
        if (existing != null && !existing.trim().isEmpty()) {
            String[] parts = existing.split(";");
            for (String p : parts) {
                String trimmed = p.trim();
                int pEq = trimmed.indexOf('=');
                if (pEq > 0) {
                    String k = trimmed.substring(0, pEq).trim();
                    if (!k.isEmpty()) {
                        merged.put(k, trimmed);
                    }
                }
            }
        }
        merged.put(newName, cleanNew);

        StringBuilder sb = new StringBuilder();
        for (String val : merged.values()) {
            if (sb.length() > 0) {
                sb.append("; ");
            }
            sb.append(val);
        }
        return sb.toString();
    }

    public static String sanitizeReasonPhrase(int status, String rawReason) {
        if (rawReason != null) {
            String trimmed = rawReason.trim();
            if (!trimmed.isEmpty()) {
                return trimmed;
            }
        }
        if (status >= 200 && status < 300) {
            return "OK";
        }
        if (status >= 300 && status < 400) {
            return "Redirect";
        }
        return "Error";
    }
}
