package com.agy.browser;

import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Process;
import android.util.Log;

import com.agy.remote.RelayCodec;
import com.agy.remote.RelayWebSocket;
import com.agy.util.IoUtil;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Runs inside the :browser process on an ephemeral loopback port.
 * Bridges TCP HTTP/WebSocket CDP requests to the process's own
 * {@code @webview_devtools_remote_<pid>} abstract Unix socket, adding
 * /json/new, /json/close, /json/activate, and browser-level Target/Browser
 * WebSocket shims via {@link CdpWsInterceptor}.
 */
public final class AgentBrowserCdpAdapter {

    private static final String TAG = "AgentBrowserAdapter";

    public static final class LocalDevToolsClient {
        private final String socketName;

        public LocalDevToolsClient() {
            this.socketName = "webview_devtools_remote_" + Process.myPid();
        }

        public LocalSocket connect() throws IOException {
            LocalSocket sock = new LocalSocket();
            sock.connect(new LocalSocketAddress(socketName, LocalSocketAddress.Namespace.ABSTRACT));
            sock.setSoTimeout(5000);
            return sock;
        }

        public HttpResponse httpGet(String path) throws IOException {
            try (LocalSocket sock = connect()) {
                OutputStream out = sock.getOutputStream();
                InputStream in = sock.getInputStream();
                String req = "GET " + path + " HTTP/1.1\r\n"
                        + "Host: localhost\r\n"
                        + "Connection: close\r\n\r\n";
                out.write(req.getBytes(StandardCharsets.US_ASCII));
                out.flush();
                HttpHead head = readHttpHead(in);
                if (head == null) {
                    throw new IOException("Empty response from @" + socketName);
                }
                byte[] body = readHttpBody(in, head.headers);
                return new HttpResponse(head, body);
            }
        }

        public String httpGetBody(String path) throws IOException {
            HttpResponse resp = httpGet(path);
            return new String(resp.body, StandardCharsets.UTF_8);
        }
    }

    private static final class HttpHead {
        final String startLine;
        final Map<String, String> headers;
        final boolean hasNonEmptyOrigin;
        final int hostHeaderCount;

        HttpHead(String startLine, Map<String, String> headers,
                 boolean hasNonEmptyOrigin, int hostHeaderCount) {
            this.startLine = startLine;
            this.headers = headers;
            this.hasNonEmptyOrigin = hasNonEmptyOrigin;
            this.hostHeaderCount = hostHeaderCount;
        }
    }

    private static final class HttpResponse {
        final HttpHead head;
        final byte[] body;

        HttpResponse(HttpHead head, byte[] body) {
            this.head = head;
            this.body = body;
        }
    }

    private static final int MAX_BODY_BYTES = 16 * 1024 * 1024;

    private final AgentBrowserTabManager tabManager;
    private final LocalDevToolsClient localClient = new LocalDevToolsClient();
    private final String adapterToken;
    private final ExecutorService executor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "AgyBrowserAdapter");
        t.setDaemon(true);
        return t;
    });

    private volatile boolean running;
    private volatile int port = -1;
    private ServerSocket serverSocket;
    private Thread acceptThread;

    public AgentBrowserCdpAdapter(AgentBrowserTabManager tabManager) {
        this.tabManager = tabManager;
        this.adapterToken = CdpJsonUtil.generateHexToken(32);
    }

    public String getAdapterToken() {
        return adapterToken;
    }

    public LocalDevToolsClient getLocalClient() {
        return localClient;
    }

    public synchronized int start() throws IOException {
        if (running && serverSocket != null && !serverSocket.isClosed()) {
            return port;
        }
        serverSocket = new ServerSocket();
        serverSocket.setReuseAddress(true);
        serverSocket.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 50);
        port = serverSocket.getLocalPort();
        running = true;

        acceptThread = new Thread(() -> {
            while (running && !serverSocket.isClosed()) {
                try {
                    Socket client = serverSocket.accept();
                    executor.submit(() -> handleClient(client));
                } catch (IOException e) {
                    if (!running) {
                        break;
                    }
                }
            }
        }, "AgyBrowserAdapterAccept");
        acceptThread.setDaemon(true);
        acceptThread.start();
        Log.i(TAG, "Listening on 127.0.0.1:" + port);
        return port;
    }

    public synchronized void stop() {
        running = false;
        IoUtil.closeQuietly(serverSocket);
        if (acceptThread != null) {
            acceptThread.interrupt();
        }
        executor.shutdownNow();
    }

    public int getPort() {
        return port;
    }

    private void handleClient(Socket client) {
        try {
            client.setSoTimeout(5000);
            InputStream clientIn = client.getInputStream();
            OutputStream clientOut = client.getOutputStream();

            HttpHead req = readHttpHead(clientIn);
            if (req == null) {
                return;
            }
            String[] parts = req.startLine.split(" ");
            if (parts.length < 2) {
                writeTextResponse(clientOut, 400, "Bad Request", "text/plain", "Bad Request");
                return;
            }
            String method = parts[0].toUpperCase(Locale.US);
            String fullPath = parts[1];
            int qIdx = fullPath.indexOf('?');
            String path = qIdx >= 0 ? fullPath.substring(0, qIdx) : fullPath;
            String query = qIdx >= 0 ? fullPath.substring(qIdx + 1) : "";

            // Reject ANY HTTP or WebSocket request carrying a non-empty browser Origin header (CSWSH/CSRF).
            if (req.hasNonEmptyOrigin) {
                writeTextResponse(clientOut, 403, "Forbidden", "text/plain", "Forbidden: Origin header not allowed");
                return;
            }
            // Validate Host header strictly matches 127.0.0.1[:port] or localhost[:port] (DNS rebinding).
            String rawHost = getHeaderIgnoreCase(req.headers, "host");
            if (req.hostHeaderCount != 1 || !CdpJsonUtil.isAllowedLoopbackHostHeader(rawHost)) {
                writeTextResponse(clientOut, 403, "Forbidden", "text/plain", "Forbidden: invalid Host header");
                return;
            }
            String advertisedHost = rawHost.trim();

            boolean isWs = "websocket".equalsIgnoreCase(getHeaderIgnoreCase(req.headers, "upgrade"));
            String providedToken = getHeaderIgnoreCase(req.headers, CdpLoopbackProxyCore.HEADER_ADAPTER_TOKEN);
            boolean hasValidHeaderToken = CdpJsonUtil.constantTimeEquals(adapterToken, providedToken);
            boolean isSecretBrowserWsPath = isWs
                    && CdpJsonUtil.constantTimeEquals("/devtools/browser/" + adapterToken, path);
            if (!hasValidHeaderToken && !isSecretBrowserWsPath) {
                writeTextResponse(clientOut, 403, "Forbidden", "text/plain", "Forbidden: unauthorized CDP adapter request");
                return;
            }

            if (isWs) {
                if ("/devtools/browser".equals(path) || "/devtools/browser/".equals(path) || isSecretBrowserWsPath) {
                    handleBrowserWebSocket(client, clientIn, clientOut, req.headers);
                } else if (path.startsWith("/devtools/page/")) {
                    handlePageWebSocket(client, clientIn, clientOut, fullPath, req.headers);
                } else {
                    writeTextResponse(clientOut, 404, "Not Found", "text/plain", "Unknown CDP WS path");
                }
                return;
            }

            if ("/json/version".equals(path)) {
                handleJsonVersion(clientOut, advertisedHost);
            } else if ("/json".equals(path) || "/json/list".equals(path)) {
                handleJsonList(clientOut, advertisedHost);
            } else if ("/json/new".equals(path)) {
                handleJsonNew(clientOut, query, advertisedHost);
            } else if (path.startsWith("/json/close/")) {
                String id = path.substring("/json/close/".length());
                boolean ok = tabManager.closeTabByTargetId(id, localClient);
                writeTextResponse(clientOut, ok ? 200 : 404, ok ? "OK" : "Not Found",
                        "text/plain", ok ? "Target is closing" : "No such target id");
            } else if (path.startsWith("/json/activate/")) {
                String id = path.substring("/json/activate/".length());
                tabManager.activateTabByTargetId(id, localClient);
                writeTextResponse(clientOut, 200, "OK", "text/plain", "Target activated");
            } else if ("/json/protocol".equals(path)) {
                HttpResponse resp = localClient.httpGet("/json/protocol");
                writeJsonResponse(clientOut, resp.head.startLine, new String(resp.body, StandardCharsets.UTF_8));
            } else {
                writeTextResponse(clientOut, 404, "Not Found", "text/plain", "Not Found");
            }
        } catch (IOException e) {
            try {
                writeTextResponse(client.getOutputStream(), 502, "Bad Gateway",
                        "text/plain", e.getMessage() != null ? e.getMessage() : "CDP adapter error");
            } catch (IOException ignored) {
            }
        } finally {
            IoUtil.closeQuietly(client);
        }
    }

    private void handleJsonVersion(OutputStream clientOut, String advertisedHost) throws IOException {
        HttpResponse resp = localClient.httpGet("/json/version");
        String body = new String(resp.body, StandardCharsets.UTF_8);
        String rewritten = CdpJsonUtil.rewriteWebSocketHost(body, advertisedHost);
        if (!CdpJsonUtil.hasTopLevelKey(rewritten, "webSocketDebuggerUrl")) {
            try {
                JSONObject obj = new JSONObject(rewritten);
                obj.put("webSocketDebuggerUrl", "ws://" + advertisedHost + "/devtools/browser");
                rewritten = obj.toString();
            } catch (Exception ignored) {
            }
        }
        writeJsonResponse(clientOut, resp.head.startLine, rewritten);
    }

    private void handleJsonList(OutputStream clientOut, String advertisedHost) throws IOException {
        tabManager.ensureAtLeastOneTab();
        HttpResponse resp = localClient.httpGet("/json/list");
        tabManager.syncMissingTargetIds(localClient);
        String body = new String(resp.body, StandardCharsets.UTF_8);
        String rewritten = CdpJsonUtil.rewriteWebSocketHost(body, advertisedHost);
        writeJsonResponse(clientOut, resp.head.startLine, rewritten);
    }

    private void handleJsonNew(OutputStream clientOut, String query, String advertisedHost) throws IOException {
        String url = "about:blank";
        if (query != null && !query.isEmpty()) {
            try {
                url = URLDecoder.decode(query, "UTF-8");
            } catch (Exception ignored) {
                url = query;
            }
            if (url.isEmpty()) {
                url = "about:blank";
            }
        }
        if (!CdpJsonUtil.isAllowedNavigationUrl(url)) {
            writeTextResponse(clientOut, 403, "Forbidden", "text/plain", "Disallowed URL scheme");
            return;
        }
        String newId = tabManager.createTargetAndAwaitId(url, localClient);
        String listBody = localClient.httpGetBody("/json/list");
        String foundJson = null;
        try {
            JSONArray arr = new JSONArray(listBody);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject obj = arr.optJSONObject(i);
                if (obj != null && newId.equals(obj.optString("id", ""))) {
                    foundJson = obj.toString();
                    break;
                }
            }
        } catch (Exception ignored) {
        }
        if (foundJson == null) {
            foundJson = "{\"id\":" + CdpJsonUtil.escapeString(newId)
                    + ",\"type\":\"page\",\"url\":" + CdpJsonUtil.escapeString(url)
                    + ",\"webSocketDebuggerUrl\":\"ws://" + advertisedHost + "/devtools/page/" + newId + "\"}";
        } else {
            foundJson = CdpJsonUtil.rewriteWebSocketHost(foundJson, advertisedHost);
        }
        writeJsonResponse(clientOut, "HTTP/1.1 200 OK", foundJson);
    }

    private void handleBrowserWebSocket(
            Socket client,
            InputStream clientIn,
            OutputStream clientOut,
            Map<String, String> clientHeaders) throws IOException {
        tabManager.ensureAtLeastOneTab();
        tabManager.syncMissingTargetIds(localClient);

        LocalSocket upstream = null;
        try {
            upstream = localClient.connect();
            OutputStream upstreamOut = upstream.getOutputStream();
            InputStream upstreamIn = upstream.getInputStream();

            byte[] keyBytes = new byte[16];
            ThreadLocalRandom.current().nextBytes(keyBytes);
            String wsKey = RelayCodec.base64Encode(keyBytes);

            String upgradeReq = "GET /devtools/browser HTTP/1.1\r\n"
                    + "Host: localhost\r\n"
                    + "Upgrade: websocket\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Sec-WebSocket-Key: " + wsKey + "\r\n"
                    + "Sec-WebSocket-Version: 13\r\n\r\n";
            upstreamOut.write(upgradeReq.getBytes(StandardCharsets.US_ASCII));
            upstreamOut.flush();

            HttpHead upstreamResp = readHttpHead(upstreamIn);
            if (upstreamResp == null || !upstreamResp.startLine.contains(" 101")) {
                writeTextResponse(clientOut, 502, "Bad Gateway", "text/plain",
                        "Upstream /devtools/browser rejected WebSocket upgrade");
                return;
            }
            if (!RelayWebSocket.performServerHandshake(clientOut, clientHeaders)) {
                writeTextResponse(clientOut, 400, "Bad Request", "text/plain", "Missing Sec-WebSocket-Key");
                return;
            }

            client.setSoTimeout(0);
            upstream.setSoTimeout(0);

            CdpWsInterceptor.TabActions actions = new CdpWsInterceptor.TabActions() {
                @Override
                public String createTarget(String url) throws IOException {
                    return tabManager.createTargetAndAwaitId(url, localClient);
                }

                @Override
                public boolean closeTarget(String targetId) {
                    return tabManager.closeTabByTargetId(targetId, localClient);
                }

                @Override
                public void activateTarget(String targetId) {
                    tabManager.activateTabByTargetId(targetId, localClient);
                }

                @Override
                public int[] getViewportSize() {
                    return tabManager.getViewportSize();
                }

                @Override
                public void resizeViewport(int width, int height) {
                    tabManager.resizeViewport(width, height);
                }
            };

            CdpWsInterceptor.bridgeBrowserWebSocket(
                    clientIn, clientOut, upstreamIn, upstreamOut, actions, executor);
        } finally {
            IoUtil.closeQuietly(upstream);
            IoUtil.closeQuietly(client);
        }
    }

    private void handlePageWebSocket(
            Socket client,
            InputStream clientIn,
            OutputStream clientOut,
            String path,
            Map<String, String> headers) throws IOException {
        LocalSocket upstream = null;
        try {
            upstream = localClient.connect();
            OutputStream upstreamOut = upstream.getOutputStream();
            InputStream upstreamIn = upstream.getInputStream();

            StringBuilder reqBuf = new StringBuilder();
            reqBuf.append("GET ").append(path).append(" HTTP/1.1\r\n");
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                String k = entry.getKey();
                if ("origin".equalsIgnoreCase(k) && entry.getValue() != null && !entry.getValue().trim().isEmpty()) {
                    writeTextResponse(clientOut, 403, "Forbidden", "text/plain", "Forbidden: Origin header not allowed");
                    return;
                }
                if ("host".equalsIgnoreCase(k) || CdpLoopbackProxyCore.HEADER_ADAPTER_TOKEN.equalsIgnoreCase(k)) {
                    continue;
                }
                reqBuf.append(k).append(": ").append(entry.getValue()).append("\r\n");
            }
            reqBuf.append("Host: localhost\r\n\r\n");
            upstreamOut.write(reqBuf.toString().getBytes(StandardCharsets.US_ASCII));
            upstreamOut.flush();

            HttpHead respHead = readHttpHead(upstreamIn);
            if (respHead == null) {
                writeTextResponse(clientOut, 502, "Bad Gateway", "text/plain", "Empty WS upgrade response");
                return;
            }
            StringBuilder outHead = new StringBuilder();
            outHead.append(respHead.startLine).append("\r\n");
            for (Map.Entry<String, String> entry : respHead.headers.entrySet()) {
                outHead.append(entry.getKey()).append(": ").append(entry.getValue()).append("\r\n");
            }
            outHead.append("\r\n");
            clientOut.write(outHead.toString().getBytes(StandardCharsets.US_ASCII));
            clientOut.flush();

            if (!respHead.startLine.contains(" 101")) {
                return;
            }

            client.setSoTimeout(0);
            upstream.setSoTimeout(0);

            final LocalSocket upstreamRef = upstream;
            Future<?> pump = executor.submit(() -> {
                try {
                    pipeWithFlush(upstreamIn, clientOut);
                } catch (IOException ignored) {
                } finally {
                    IoUtil.closeQuietly(client);
                    IoUtil.closeQuietly(upstreamRef);
                }
            });
            try {
                pipeWithFlush(clientIn, upstreamOut);
            } finally {
                pump.cancel(true);
            }
        } finally {
            IoUtil.closeQuietly(upstream);
            IoUtil.closeQuietly(client);
        }
    }

    private static void pipeWithFlush(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[16 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
            out.flush();
        }
    }

    private static void writeJsonResponse(OutputStream out, String statusLine, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        String line = (statusLine != null && !statusLine.isEmpty()) ? statusLine : "HTTP/1.1 200 OK";
        String head = line + "\r\n"
                + "Content-Type: application/json; charset=UTF-8\r\n"
                + "Content-Length: " + bytes.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.US_ASCII));
        out.write(bytes);
        out.flush();
    }

    private static void writeTextResponse(
            OutputStream out, int code, String reason, String contentType, String bodyText) throws IOException {
        byte[] bytes = (bodyText != null ? bodyText : "").getBytes(StandardCharsets.UTF_8);
        String head = "HTTP/1.1 " + code + " " + reason + "\r\n"
                + "Content-Type: " + contentType + "; charset=utf-8\r\n"
                + "Content-Length: " + bytes.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.US_ASCII));
        out.write(bytes);
        out.flush();
    }

    private static HttpHead readHttpHead(InputStream in) throws IOException {
        String startLine = readHeaderLine(in);
        if (startLine == null || startLine.isEmpty()) {
            return null;
        }
        Map<String, String> headers = new LinkedHashMap<>();
        boolean hasNonEmptyOrigin = false;
        int hostHeaderCount = 0;
        String line;
        while ((line = readHeaderLine(in)) != null && !line.isEmpty()) {
            int colon = line.indexOf(':');
            if (colon > 0) {
                String k = line.substring(0, colon).trim();
                String v = line.substring(colon + 1).trim();
                headers.put(k, v);
                if ("origin".equalsIgnoreCase(k) && !v.isEmpty()) {
                    hasNonEmptyOrigin = true;
                } else if ("host".equalsIgnoreCase(k)) {
                    hostHeaderCount++;
                }
            }
        }
        return new HttpHead(startLine, headers, hasNonEmptyOrigin, hostHeaderCount);
    }

    private static byte[] readHttpBody(InputStream in, Map<String, String> headers) throws IOException {
        String te = getHeaderIgnoreCase(headers, "transfer-encoding");
        if (te != null && te.toLowerCase(Locale.US).contains("chunked")) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            while (true) {
                String sizeLine = readHeaderLine(in);
                if (sizeLine == null) {
                    throw new EOFException("Unexpected EOF in chunked body");
                }
                int semi = sizeLine.indexOf(';');
                String hex = (semi >= 0 ? sizeLine.substring(0, semi) : sizeLine).trim();
                if (hex.isEmpty()) {
                    continue;
                }
                int len;
                try {
                    len = Integer.parseInt(hex, 16);
                } catch (NumberFormatException e) {
                    throw new IOException("Invalid chunk size: " + hex, e);
                }
                if (len < 0 || len > MAX_BODY_BYTES - out.size()) {
                    throw new IOException("Chunked payload invalid or too large");
                }
                if (len == 0) {
                    String trailer;
                    while ((trailer = readHeaderLine(in)) != null && !trailer.isEmpty()) {
                    }
                    break;
                }
                byte[] chunk = new byte[len];
                int read = IoUtil.readFully(in, chunk);
                if (read < len) {
                    throw new EOFException("Truncated chunk");
                }
                out.write(chunk);
                readHeaderLine(in);
            }
            return out.toByteArray();
        }
        String cl = getHeaderIgnoreCase(headers, "content-length");
        if (cl != null && !cl.isEmpty()) {
            try {
                int len = Integer.parseInt(cl.trim());
                if (len == 0) {
                    return new byte[0];
                }
                if (len > 0) {
                    byte[] buf = new byte[len];
                    int read = IoUtil.readFully(in, buf);
                    if (read == len) {
                        return buf;
                    }
                    byte[] trimmed = new byte[read];
                    System.arraycopy(buf, 0, trimmed, 0, read);
                    return trimmed;
                }
            } catch (NumberFormatException ignored) {
            }
        }
        return IoUtil.readAllBytes(in);
    }

    private static String getHeaderIgnoreCase(Map<String, String> headers, String key) {
        for (Map.Entry<String, String> e : headers.entrySet()) {
            if (key.equalsIgnoreCase(e.getKey())) {
                return e.getValue();
            }
        }
        return null;
    }

    private static String readHeaderLine(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(128);
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') {
                break;
            }
            if (b != '\r') {
                baos.write(b);
            }
        }
        if (b == -1 && baos.size() == 0) {
            return null;
        }
        return new String(baos.toByteArray(), StandardCharsets.US_ASCII);
    }
}
