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
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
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
    static final int CONNECT_TIMEOUT_MS = 5000;
    static final int READ_TIMEOUT_MS = 15000;
    /** 5-minute streaming read timeout so idle SSE sidecar streams do not drop at 15s. */
    static final int SSE_READ_TIMEOUT_MS = 300_000;
    /** Hard 16 MiB cap for buffered non-SSE sidecar responses to prevent JVM OOM. */
    static final int MAX_RESPONSE_BYTES = 16 * 1024 * 1024;
    static final int OVERSIZED_RESPONSE_STATUS = 502;
    static final String SWIPE_BRIDGE_PATH = "/__ag_sidecar_swipe.js";
    static final String SWIPE_BRIDGE_SCRIPT_TAG = "<script src=\"" + SWIPE_BRIDGE_PATH + "\"></script>";

    static final class ResponseTooLargeException extends IOException {
        final int limitBytes;

        ResponseTooLargeException(int limitBytes) {
            super("Sidecar response exceeded " + limitBytes + " byte limit");
            this.limitBytes = limitBytes;
        }
    }

    /**
     * Self-contained same-origin script injected into loopback sidecar HTML documents
     * (Swarm, Device Hub, Compose Preview, etc.) so horizontal rightward swipes inside
     * cross-origin plugin iframes cleanly close the enclosing right side panel without
     * interfering with inputs, sliders, or horizontally scrollable regions.
     */
    static final String SIDECAR_SWIPE_BRIDGE_JS = "(function(){\n"
            + "  if (window.__agSidecarSwipeInstalled || window.parent === window) return;\n"
            + "  window.__agSidecarSwipeInstalled = true;\n"
            + "  var cleanup = null;\n"
            + "  var holdTimer = null;\n"
            + "  function clearHold() { if (holdTimer !== null) { clearTimeout(holdTimer); holdTimer = null; } }\n"
            + "  function reset() { clearHold(); if (cleanup) { cleanup(); cleanup = null; } }\n"
            + "  function closePanel() {\n"
            + "    try { window.parent.postMessage({ type: 'toggle-aux-pane', payload: { open: false } }, '*'); } catch (_) {}\n"
            + "    try { window.parent.postMessage({ type: '__ag_sidecar_swipe', direction: 'right' }, '*'); } catch (_) {}\n"
            + "  }\n"
            + "  window.addEventListener('touchstart', function(ev) {\n"
            + "    reset();\n"
            + "    if (!ev.touches || ev.touches.length !== 1) return;\n"
            + "    var touch = ev.touches[0];\n"
            + "    var target = touch.target || ev.target;\n"
            + "    if (!(target instanceof Element)) target = target && target.parentElement;\n"
            + "    if (!(target instanceof Element)) return;\n"
            + "    var vw = window.innerWidth || (document.documentElement ? document.documentElement.clientWidth : 0);\n"
            + "    if (vw <= 0) return;\n"
            + "    if (touch.clientX < 8 || touch.clientX > vw - 24) return;\n"
            + "    if (target.closest('input, textarea, select, [contenteditable]:not([contenteditable=\"false\"]), [role=\"textbox\"], [role=\"slider\"]')) return;\n"
            + "    var id = touch.identifier;\n"
            + "    var startTime = performance.now();\n"
            + "    var startX = touch.clientX;\n"
            + "    var startY = touch.clientY;\n"
            + "    var lastX = startX;\n"
            + "    var lastDir = 0;\n"
            + "    var maxDist = 0;\n"
            + "    var locked = false;\n"
            + "    var fired = false;\n"
            + "    var samples = [{ x: startX, t: startTime }];\n"
            + "    function findTouch(list) {\n"
            + "      if (!list) return null;\n"
            + "      for (var i = 0; i < list.length; i++) {\n"
            + "        if (list[i].identifier === id) return list[i];\n"
            + "      }\n"
            + "      return null;\n"
            + "    }\n"
            + "    function record(x) {\n"
            + "      var now = performance.now();\n"
            + "      var step = x - lastX;\n"
            + "      if (step !== 0) lastDir = step > 0 ? 1 : -1;\n"
            + "      lastX = x;\n"
            + "      if (samples.length === 1 && Math.abs(x - startX) <= 22) {\n"
            + "        samples[0].t = Math.max(samples[0].t, now - 16);\n"
            + "      }\n"
            + "      samples.push({ x: x, t: now });\n"
            + "      while (samples.length > 2 && now - samples[0].t > 120) samples.shift();\n"
            + "      var d = x - startX;\n"
            + "      if (d > maxDist) maxDist = d;\n"
            + "    }\n"
            + "    function shouldTrigger() {\n"
            + "      var dist = lastX - startX;\n"
            + "      if (dist >= 64 && maxDist - dist <= 24) return true;\n"
            + "      if (lastDir !== 1) return false;\n"
            + "      var now = performance.now();\n"
            + "      while (samples.length > 1 && now - samples[0].t > 120) samples.shift();\n"
            + "      var s0 = samples[0];\n"
            + "      var dt = now - s0.t;\n"
            + "      var recent = lastX - s0.x;\n"
            + "      return dist >= 48 && recent >= 48 && dt >= 16 && (recent / dt) >= 0.5;\n"
            + "    }\n"
            + "    function trigger() { fired = true; holdTimer = null; closePanel(); }\n"
            + "    function isBlockedByScrollOrTouchAction(el) {\n"
            + "      for (var cur = el; cur && cur !== document.documentElement; cur = cur.parentElement) {\n"
            + "        var st = window.getComputedStyle(cur);\n"
            + "        if (st.touchAction && st.touchAction !== 'auto' && st.touchAction !== 'manipulation' && !/pan-(x|left|right)/.test(st.touchAction)) {\n"
            + "          return true;\n"
            + "        }\n"
            + "        if (cur instanceof HTMLElement && (st.overflowX === 'auto' || st.overflowX === 'scroll')) {\n"
            + "          var maxScroll = cur.scrollWidth - cur.clientWidth;\n"
            + "          if (maxScroll > 1) {\n"
            + "            var isRtl = st.direction === 'rtl';\n"
            + "            var minLeft = isRtl ? -maxScroll : 0;\n"
            + "            if (cur.scrollLeft > minLeft + 1) return true;\n"
            + "          }\n"
            + "        }\n"
            + "      }\n"
            + "      return false;\n"
            + "    }\n"
            + "    function onMove(e) {\n"
            + "      var pt = e.touches && e.touches.length === 1 ? findTouch(e.touches) : null;\n"
            + "      if (!pt) { reset(); return; }\n"
            + "      if (fired) { if (e.cancelable) e.preventDefault(); return; }\n"
            + "      if (!locked) {\n"
            + "        var dx = pt.clientX - startX;\n"
            + "        var dy = pt.clientY - startY;\n"
            + "        if (Math.hypot(dx, dy) < 11) {\n"
            + "          if (performance.now() - startTime > 450) reset();\n"
            + "          return;\n"
            + "        }\n"
            + "        if (performance.now() - startTime > 450 || dx <= 0 || Math.abs(dx) <= 1.5 * Math.abs(dy) || e.defaultPrevented || isBlockedByScrollOrTouchAction(target)) {\n"
            + "          reset();\n"
            + "          return;\n"
            + "        }\n"
            + "        locked = true;\n"
            + "      }\n"
            + "      if (e.cancelable) e.preventDefault();\n"
            + "      record(pt.clientX);\n"
            + "      var dist = lastX - startX;\n"
            + "      if (dist >= 64 && maxDist - dist <= 24) {\n"
            + "        if (holdTimer === null) holdTimer = setTimeout(trigger, 220);\n"
            + "      } else {\n"
            + "        clearHold();\n"
            + "      }\n"
            + "    }\n"
            + "    function onEnd(e) {\n"
            + "      if (findTouch(e.touches)) return;\n"
            + "      reset();\n"
            + "      if (!fired && locked) {\n"
            + "        var pt = findTouch(e.changedTouches);\n"
            + "        if (pt && pt.clientX - lastX > 0) record(pt.clientX);\n"
            + "        if (shouldTrigger()) closePanel();\n"
            + "      }\n"
            + "    }\n"
            + "    function onCancel(e) { if (!findTouch(e.touches)) reset(); }\n"
            + "    function onContextMenu() { if (!fired) reset(); }\n"
            + "    window.addEventListener('touchmove', onMove, { passive: false });\n"
            + "    window.addEventListener('touchend', onEnd);\n"
            + "    window.addEventListener('touchcancel', onCancel);\n"
            + "    window.addEventListener('contextmenu', onContextMenu, true);\n"
            + "    cleanup = function() {\n"
            + "      window.removeEventListener('touchmove', onMove);\n"
            + "      window.removeEventListener('touchend', onEnd);\n"
            + "      window.removeEventListener('touchcancel', onCancel);\n"
            + "      window.removeEventListener('contextmenu', onContextMenu, true);\n"
            + "    };\n"
            + "  }, { capture: true, passive: true });\n"
            + "})();\n";

    private final ConcurrentHashMap<Integer, String> tokenByPort = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, String> cookieByPort = new ConcurrentHashMap<>();
    /** Ports the UI has actually opened a sidecar on (seeded by a token-bearing navigation). */
    private final java.util.Set<Integer> registeredSidecarPorts = ConcurrentHashMap.newKeySet();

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
        boolean hasPresentedToken = urlToken != null && !urlToken.trim().isEmpty();
        boolean alreadyRegistered = registeredSidecarPorts.contains(port);

        // Allowlist: a port becomes a sidecar target only after this WebView presented a sidecar
        // token to it AND that port answered like a real sidecar gateway (session cookie). Any
        // other loopback service on the device is never proxied, even if a script in the trusted
        // origin crafts a request to it.
        if (!alreadyRegistered && !hasPresentedToken) {
            return null;
        }
        if (hasPresentedToken) {
            putBounded(tokenByPort, port, urlToken.trim());
        }

        if (!"GET".equals(method) && !"HEAD".equals(method)) {
            return null;
        }

        if (isSwipeBridgePath(uri.getPath())) {
            byte[] jsBytes = "HEAD".equals(method)
                    ? new byte[0]
                    : SIDECAR_SWIPE_BRIDGE_JS.getBytes(StandardCharsets.UTF_8);
            Map<String, String> jsHeaders = new LinkedHashMap<>();
            jsHeaders.put("Cache-Control", "no-store");
            jsHeaders.put("Content-Length", String.valueOf(jsBytes.length));
            return new WebResourceResponse("application/javascript", "UTF-8", 200, "OK",
                    jsHeaders, new ByteArrayInputStream(jsBytes));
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
            conn = openSidecarConnection(targetUrl, method, reqHeaders, knownToken, cookie,
                    uri.getHost(), port, uri.getPath());

            int status = conn.getResponseCode();
            String reason = sanitizeReasonPhrase(status, conn.getResponseMessage());

            boolean capturedCookie = captureSetCookies(conn, port);
            // Register only after the port answered a token-bearing request like a real sidecar:
            // it issued a session cookie, or it served a document navigation with the token
            // (the way sidecar iframes are opened). A port that rejects the token, or is not an
            // HTML sidecar UI, is never added to the allowlist.
            boolean tokenAcceptedDocument = status >= 200 && status < 400
                    && isLikelyHtmlNavigation(reqHeaders, uri.getPath());
            if (!alreadyRegistered && hasPresentedToken && (capturedCookie || tokenAcceptedDocument)) {
                registerSidecarPort(port);
            }

            String[] ctParts = parseContentTypeHeader(conn.getContentType(), uri.getPath());
            String mime = ctParts[0];
            String encoding = ctParts[1];

            Map<String, String> respHeaders = buildSafeResponseHeaders(conn);

            if (!"HEAD".equals(method) && status >= 200 && status < 400
                    && "text/event-stream".equalsIgnoreCase(mime)) {
                applySseResponseTimeoutIfNeeded(conn, mime);
                final HttpURLConnection streamConn = conn;
                InputStream rawSse = streamConn.getInputStream();
                InputStream sseStream = new FilterInputStream(rawSse) {
                    private long lastLeasePulseNanos = 0L;

                    private void pulseIfActive() {
                        long now = System.nanoTime();
                        if (lastLeasePulseNanos == 0L || now - lastLeasePulseNanos >= 5_000_000_000L) {
                            lastLeasePulseNanos = now;
                            com.agy.core.CoreServerService.pulseWakeLease(
                                    com.agy.core.WakeLockHolder.LEASE_SIDECAR_SSE,
                                    com.agy.core.WakeLockHolder.TUNNEL_ACTIVITY_LEASE_TIMEOUT_MS);
                        }
                    }

                    @Override
                    public int read() throws IOException {
                        int b = super.read();
                        if (b != -1) {
                            pulseIfActive();
                        }
                        return b;
                    }

                    @Override
                    public int read(byte[] b, int off, int len) throws IOException {
                        int n = super.read(b, off, len);
                        if (n > 0) {
                            pulseIfActive();
                        }
                        return n;
                    }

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
                if (isContentLengthOversized(conn.getContentLengthLong())) {
                    Log.w(TAG, "sidecar response Content-Length exceeded cap on port " + port);
                    return buildOversizedErrorResponse();
                }
                InputStream in = (status >= 200 && status < 400)
                        ? conn.getInputStream()
                        : conn.getErrorStream();
                try {
                    body = readAllBytesBounded(in, MAX_RESPONSE_BYTES);
                } catch (ResponseTooLargeException tooLarge) {
                    Log.w(TAG, "sidecar response exceeded cap on port " + port + ": " + tooLarge.getMessage());
                    return buildOversizedErrorResponse();
                }
                String ce = conn.getContentEncoding();
                boolean plainEncoding = ce == null || ce.trim().isEmpty()
                        || "identity".equalsIgnoreCase(ce.trim());
                if (status >= 200 && status < 300 && plainEncoding && "text/html".equalsIgnoreCase(mime)) {
                    body = injectSwipeBridgeIntoHtml(body, encoding);
                    removeHeaderIgnoreCase(respHeaders, "etag");
                    removeHeaderIgnoreCase(respHeaders, "last-modified");
                    respHeaders.put("Cache-Control", "no-store");
                }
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

    private void registerSidecarPort(int port) {
        if (registeredSidecarPorts.size() >= MAX_TRACKED_PORTS) {
            registeredSidecarPorts.clear();
        }
        registeredSidecarPorts.add(port);
    }

    private boolean captureSetCookies(HttpURLConnection conn, int port) {
        Map<String, List<String>> hdrs = conn.getHeaderFields();
        if (hdrs == null) {
            return false;
        }
        boolean captured = false;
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
                    captured = true;
                }
            }
        }
        if (current != null && !current.isEmpty()) {
            putBounded(cookieByPort, port, current);
        }
        return captured;
    }

    private static void putBounded(ConcurrentHashMap<Integer, String> map, int port, String val) {
        if (map.size() >= MAX_TRACKED_PORTS && !map.containsKey(port)) {
            map.clear();
        }
        map.put(port, val);
    }

    private static boolean isLikelyHtmlNavigation(Map<String, String> reqHeaders, String path) {
        String accept = findHeaderCaseInsensitive(reqHeaders, "Accept");
        if (accept != null && accept.toLowerCase(Locale.US).contains("text/html")) {
            return true;
        }
        if (path == null || path.isEmpty() || "/".equals(path) || path.endsWith("/")) {
            return true;
        }
        String lower = path.toLowerCase(Locale.US);
        return lower.endsWith(".html") || lower.endsWith(".htm");
    }

    private static void removeHeaderIgnoreCase(Map<String, String> headers, String target) {
        if (headers == null || target == null) {
            return;
        }
        java.util.Iterator<String> it = headers.keySet().iterator();
        while (it.hasNext()) {
            String k = it.next();
            if (k != null && target.equalsIgnoreCase(k)) {
                it.remove();
            }
        }
    }

    private static void copySafeRequestHeaders(Map<String, String> reqHeaders, HttpURLConnection conn,
                                               boolean allowConditionalCache) {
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
                    || "range".equals(kl) || "cache-control".equals(kl)
                    || "pragma".equals(kl) || "last-event-id".equals(kl)) {
                conn.setRequestProperty(k, v);
            } else if (allowConditionalCache
                    && ("if-none-match".equals(kl) || "if-modified-since".equals(kl))) {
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

    private static WebResourceResponse buildOversizedErrorResponse() {
        byte[] msg = "Sidecar upstream response exceeded maximum size limit".getBytes(StandardCharsets.UTF_8);
        Map<String, String> hdrs = new LinkedHashMap<>();
        hdrs.put("Cache-Control", "no-store");
        hdrs.put("Content-Length", String.valueOf(msg.length));
        return new WebResourceResponse("text/plain", "UTF-8", OVERSIZED_RESPONSE_STATUS, "Bad Gateway",
                hdrs, new ByteArrayInputStream(msg));
    }

    static HttpURLConnection openSidecarConnection(String targetUrl,
                                                   String method,
                                                   Map<String, String> reqHeaders,
                                                   String knownToken,
                                                   String cookie,
                                                   String host,
                                                   int port,
                                                   String path) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(targetUrl).openConnection();
        conn.setRequestMethod(method);
        conn.setInstanceFollowRedirects(false);
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(resolveReadTimeoutMs(reqHeaders, null));

        boolean likelyHtmlNav = isLikelyHtmlNavigation(reqHeaders, path);
        copySafeRequestHeaders(reqHeaders, conn, !likelyHtmlNav);
        conn.setRequestProperty("Accept-Encoding", "identity");
        if (knownToken != null && !knownToken.isEmpty()) {
            conn.setRequestProperty("X-Sidecar-Token", knownToken);
        }
        conn.setRequestProperty("Sec-Fetch-Site", "same-origin");
        conn.setRequestProperty("Referer", "http://" + host + ":" + port + "/");

        if (cookie != null && !cookie.isEmpty()) {
            conn.setRequestProperty("Cookie", cookie);
        }
        return conn;
    }

    static void applySseResponseTimeoutIfNeeded(HttpURLConnection conn, String responseMime) {
        if (conn != null && "text/event-stream".equalsIgnoreCase(responseMime)) {
            try {
                conn.setReadTimeout(SSE_READ_TIMEOUT_MS);
            } catch (Exception ignored) {
            }
        }
    }

    public static boolean isSseRequest(Map<String, String> reqHeaders) {
        if (reqHeaders == null || reqHeaders.isEmpty()) {
            return false;
        }
        String accept = findHeaderCaseInsensitive(reqHeaders, "Accept");
        if (accept != null && accept.toLowerCase(Locale.US).contains("text/event-stream")) {
            return true;
        }
        String lastEventId = findHeaderCaseInsensitive(reqHeaders, "Last-Event-ID");
        return lastEventId != null && !lastEventId.trim().isEmpty();
    }

    public static int resolveReadTimeoutMs(Map<String, String> reqHeaders, String responseMime) {
        if (isSseRequest(reqHeaders) || "text/event-stream".equalsIgnoreCase(responseMime)) {
            return SSE_READ_TIMEOUT_MS;
        }
        return READ_TIMEOUT_MS;
    }

    static boolean isContentLengthOversized(long contentLength) {
        return isContentLengthOversized(contentLength, MAX_RESPONSE_BYTES);
    }

    static boolean isContentLengthOversized(long contentLength, int maxBytes) {
        return contentLength > maxBytes;
    }

    static byte[] readAllBytesBounded(InputStream in, int maxBytes) throws IOException {
        if (in == null) {
            return new byte[0];
        }
        if (maxBytes < 0) {
            throw new IllegalArgumentException("maxBytes must be >= 0");
        }
        try (InputStream is = in; ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int total = 0;
            int n;
            while ((n = is.read(buf)) != -1) {
                if (n == 0) {
                    continue;
                }
                if (n > maxBytes - total) {
                    throw new ResponseTooLargeException(maxBytes);
                }
                baos.write(buf, 0, n);
                total += n;
            }
            return baos.toByteArray();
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

    /**
     * Ports this app itself listens on (core HTTPS, system gateway, remote relay, BYOK desktop
     * bridge, CDP router, ...). None of them may ever be treated as a sidecar target.
     */
    private static final int[] APP_RESERVED_PORTS = {
            45157, 45158, 45159, 45161, 45162, 45164, 45166, 45168, 45169, 45170
    };

    /**
     * Cheap pre-filter for a sidecar target: a valid, non-privileged loopback port that is not one
     * of this app's own listeners. The authoritative allowlist is the per-WebView set of ports the
     * UI has actually opened (see {@link #intercept}); this only rejects obvious non-sidecars.
     */
    public static boolean isAllowedSidecarPort(int port, int corePort, int gwPort) {
        if (port <= 0 || port > 65535 || port == corePort || port == gwPort) {
            return false;
        }
        for (int reserved : APP_RESERVED_PORTS) {
            if (port == reserved) {
                return false;
            }
        }
        return true;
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

    public static boolean isSwipeBridgePath(String path) {
        return SWIPE_BRIDGE_PATH.equals(path);
    }

    /**
     * Injects the same-origin {@code /__ag_sidecar_swipe.js} script tag into a sidecar HTML
     * response before {@code </head>} (or {@code </body>} / EOF). Idempotent if already present.
     */
    public static byte[] injectSwipeBridgeIntoHtml(byte[] htmlBytes, String charsetName) {
        if (htmlBytes == null || htmlBytes.length == 0) {
            return htmlBytes;
        }
        Charset cs = StandardCharsets.UTF_8;
        if (charsetName != null && !charsetName.trim().isEmpty()) {
            try {
                cs = Charset.forName(charsetName.trim());
            } catch (Exception ignored) {
            }
        }
        String html = new String(htmlBytes, cs);
        if (html.contains(SWIPE_BRIDGE_PATH)) {
            return htmlBytes;
        }
        String lower = html.toLowerCase(Locale.US);
        int pos = lower.indexOf("</head>");
        if (pos < 0) {
            pos = lower.indexOf("</body>");
        }
        String injected = pos >= 0
                ? (html.substring(0, pos) + SWIPE_BRIDGE_SCRIPT_TAG + html.substring(pos))
                : (html + SWIPE_BRIDGE_SCRIPT_TAG);
        return injected.getBytes(cs);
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
