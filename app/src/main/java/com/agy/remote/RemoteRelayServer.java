package com.agy.remote;

import android.content.Context;
import android.util.Log;

import com.agy.runtime.RuntimeConfig;
import com.agy.theme.ThemeColors;
import com.agy.theme.ThemeManager;
import com.agy.util.AssetReader;
import com.agy.util.MimeTypes;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Embedded loopback HTTP + RFC 6455 WebSocket server strictly on 127.0.0.1.
 *
 * Serves our bundled assets/web/ UI on an isolated origin (default port 45162)
 * with isRemoteControl=true and multiplexes all unary & streaming ConnectRPC
 * calls over a single WebSocket connection (/_agy_relay/ws) to Google's
 * Antigravity Remote Control Relay API via {@link RemoteRelayClient}.
 */
public final class RemoteRelayServer {

    private static final String TAG = "RemoteRelayServer";
    public static final int PRIMARY_PORT = 45162;
    public static final int FALLBACK_PORT = 45164;

    private final Context appContext;
    private final RemoteRelayClient relayClient;
    private final String relayToken;

    private final Set<RemoteRelayClient.CancelHandle> allActiveStreams =
            Collections.newSetFromMap(new ConcurrentHashMap<RemoteRelayClient.CancelHandle, Boolean>());
    private final Set<Socket> activeSockets =
            Collections.newSetFromMap(new ConcurrentHashMap<Socket, Boolean>());

    private ExecutorService connExecutor;
    private ExecutorService rpcExecutor;
    private ServerSocket serverSocket;
    private Thread acceptThread;
    private volatile boolean running = false;
    private volatile int boundPort = 0;

    private volatile String activeTargetUuid = "";
    private volatile String activeTargetName = "Desktop";
    private volatile String activeSessionId = "";
    private volatile String remoteBridgeToken = "";
    private volatile String hostThemeMode = "system";
    private volatile String resolvedTheme = "light";
    private volatile String systemTheme = "light";

    public RemoteRelayServer(Context appContext, RemoteRelayClient relayClient) {
        this.appContext = appContext.getApplicationContext();
        this.relayClient = relayClient;
        this.relayToken = generateHexToken(32);
    }

    public synchronized int start() throws IOException {
        if (running && boundPort > 0 && serverSocket != null && !serverSocket.isClosed()) {
            return boundPort;
        }
        serverSocket = bindLoopbackSocket();
        boundPort = serverSocket.getLocalPort();
        running = true;

        connExecutor = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "AgyRelayConn");
            t.setDaemon(true);
            return t;
        });
        rpcExecutor = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "AgyRelayRpc");
            t.setDaemon(true);
            return t;
        });

        acceptThread = new Thread(new Runnable() {
            @Override
            public void run() {
                while (running && serverSocket != null && !serverSocket.isClosed()) {
                    try {
                        final Socket sock = serverSocket.accept();
                        sock.setTcpNoDelay(true);
                        activeSockets.add(sock);
                        ExecutorService exec = connExecutor;
                        if (exec != null && !exec.isShutdown()) {
                            exec.submit(new Runnable() {
                                @Override
                                public void run() {
                                    handleConnection(sock);
                                }
                            });
                        } else {
                            closeQuietly(sock);
                        }
                    } catch (IOException e) {
                        if (!running) break;
                    }
                }
            }
        }, "AgyRelayAccept");
        acceptThread.setDaemon(true);
        acceptThread.start();

        Log.i(TAG, "RemoteRelayServer listening on http://127.0.0.1:" + boundPort);
        return boundPort;
    }

    public synchronized void stop() {
        running = false;
        cancelAllActiveStreams();
        for (Socket s : activeSockets) {
            closeQuietly(s);
        }
        activeSockets.clear();
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (Throwable ignored) {
            }
            serverSocket = null;
        }
        if (acceptThread != null) {
            acceptThread.interrupt();
            acceptThread = null;
        }
        if (connExecutor != null) {
            connExecutor.shutdownNow();
            connExecutor = null;
        }
        if (rpcExecutor != null) {
            rpcExecutor.shutdownNow();
            rpcExecutor = null;
        }
        boundPort = 0;
    }

    public boolean isRunning() {
        return running && boundPort > 0;
    }

    public int getPort() {
        return boundPort;
    }

    public String getOrigin() {
        return boundPort > 0 ? ("http://127.0.0.1:" + boundPort) : "";
    }

    public String getRelayToken() {
        return relayToken;
    }

    public void setActiveTarget(String uuid, String name, String sessionId,
                                String bridgeToken, ThemeManager theme) {
        this.activeTargetUuid = uuid != null ? uuid.trim() : "";
        this.activeTargetName = (name != null && !name.trim().isEmpty()) ? name.trim() : "Desktop";
        this.activeSessionId = sessionId != null ? sessionId : "";
        this.remoteBridgeToken = bridgeToken != null ? bridgeToken : "";
        updateTheme(theme);
    }

    public void updateTheme(ThemeManager theme) {
        if (theme == null) return;
        int mode = theme.mode();
        if (mode == ThemeColors.MODE_DARK) {
            this.hostThemeMode = "dark";
        } else if (mode == ThemeColors.MODE_LIGHT) {
            this.hostThemeMode = "light";
        } else {
            this.hostThemeMode = "system";
        }
        this.resolvedTheme = theme.getTheme();
        this.systemTheme = theme.getSystemTheme();
    }

    public void cancelAllActiveStreams() {
        for (RemoteRelayClient.CancelHandle h : allActiveStreams) {
            try {
                h.cancel();
            } catch (Throwable ignored) {
            }
        }
        allActiveStreams.clear();
    }

    private ServerSocket bindLoopbackSocket() throws IOException {
        int[] candidates = new int[]{PRIMARY_PORT, FALLBACK_PORT, 0};
        IOException last = null;
        for (int port : candidates) {
            try {
                ServerSocket ss = new ServerSocket();
                ss.setReuseAddress(true);
                ss.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 64);
                return ss;
            } catch (IOException e) {
                last = e;
            }
        }
        throw last != null ? last : new IOException("Cannot bind RemoteRelayServer loopback socket");
    }

    private void handleConnection(Socket sock) {
        try {
            sock.setSoTimeout(15_000);
            InputStream in = new BufferedInputStream(sock.getInputStream(), 16 * 1024);
            OutputStream out = sock.getOutputStream();

            String requestLine = readAsciiLine(in);
            if (requestLine == null || requestLine.isEmpty()) {
                return;
            }
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) {
                writeSimpleHttp(out, 400, "Bad Request", "text/plain", "Bad Request");
                return;
            }
            String method = parts[0];
            String rawTarget = parts[1];

            Map<String, String> headers = new HashMap<>();
            String line;
            while ((line = readAsciiLine(in)) != null && !line.isEmpty()) {
                int colon = line.indexOf(':');
                if (colon > 0) {
                    String k = line.substring(0, colon).trim().toLowerCase(Locale.US);
                    String v = line.substring(colon + 1).trim();
                    headers.put(k, v);
                }
            }

            String path = rawTarget;
            String query = "";
            int qIdx = rawTarget.indexOf('?');
            if (qIdx >= 0) {
                path = rawTarget.substring(0, qIdx);
                query = rawTarget.substring(qIdx + 1);
            }

            if ("/_agy_relay/ws".equals(path)) {
                handleWebSocketUpgrade(sock, in, out, headers, query);
                return;
            }
            if ("/_agy_relay/health".equals(path)) {
                writeSimpleHttp(out, 200, "OK", "application/json", "{\"ok\":true}");
                return;
            }
            if (!"GET".equalsIgnoreCase(method) && !"HEAD".equalsIgnoreCase(method)) {
                writeSimpleHttp(out, 405, "Method Not Allowed", "text/plain", "Method Not Allowed");
                return;
            }
            boolean headOnly = "HEAD".equalsIgnoreCase(method);
            if ("/".equals(path) || "/index.html".equals(path)) {
                serveInjectedIndexHtml(out, headOnly);
            } else {
                serveStaticAsset(out, path, headOnly);
            }
        } catch (Throwable t) {
            Log.d(TAG, "Connection closed: " + t.getMessage());
        } finally {
            activeSockets.remove(sock);
            closeQuietly(sock);
        }
    }

    private void handleWebSocketUpgrade(Socket sock, InputStream in, OutputStream out,
                                        Map<String, String> headers, String query) throws IOException {
        String token = extractQueryParam(query, "token");
        if (!constantTimeEquals(relayToken, token)) {
            writeSimpleHttp(out, 403, "Forbidden", "text/plain", "Unauthorized relay token");
            return;
        }
        String upgrade = headers.get("upgrade");
        if (upgrade == null || !"websocket".equalsIgnoreCase(upgrade.trim())) {
            writeSimpleHttp(out, 400, "Bad Request", "text/plain", "Expected WebSocket upgrade");
            return;
        }
        if (!RelayWebSocket.performServerHandshake(out, headers)) {
            writeSimpleHttp(out, 400, "Bad Request", "text/plain", "Missing Sec-WebSocket-Key");
            return;
        }

        // Long-lived multiplexed WebSocket: disable idle read timeout.
        sock.setSoTimeout(0);
        final Object writeLock = new Object();
        final ConcurrentHashMap<Integer, RemoteRelayClient.CancelHandle> connStreams =
                new ConcurrentHashMap<>();

        try {
            while (running && !sock.isClosed()) {
                RelayWebSocket.Frame frame = RelayWebSocket.readFrame(in);
                if (frame == null) {
                    break;
                }
                if (frame.opcode == RelayWebSocket.OP_CLOSE) {
                    synchronized (writeLock) {
                        try {
                            RelayWebSocket.writeCloseFrame(out, 1000, "bye");
                        } catch (Throwable ignored) {
                        }
                    }
                    break;
                }
                if (frame.opcode == RelayWebSocket.OP_PING) {
                    synchronized (writeLock) {
                        RelayWebSocket.writePongFrame(out, frame.payload);
                    }
                    continue;
                }
                if (frame.opcode == RelayWebSocket.OP_PONG) {
                    continue;
                }
                if (frame.opcode == RelayWebSocket.OP_TEXT) {
                    dispatchWsMessage(frame.text(), out, writeLock, connStreams);
                }
            }
        } finally {
            for (RemoteRelayClient.CancelHandle h : connStreams.values()) {
                try {
                    h.cancel();
                } catch (Throwable ignored) {
                }
                allActiveStreams.remove(h);
            }
            connStreams.clear();
        }
    }

    private void dispatchWsMessage(String text, final OutputStream out, final Object writeLock,
                                   final ConcurrentHashMap<Integer, RemoteRelayClient.CancelHandle> connStreams) {
        final JSONObject msg;
        try {
            msg = new JSONObject(text);
        } catch (Exception e) {
            return;
        }
        final String type = msg.optString("type", "");
        final int id = msg.optInt("id", -1);
        if (id < 0) {
            return;
        }
        if ("cancel".equals(type)) {
            RemoteRelayClient.CancelHandle h = connStreams.remove(id);
            if (h != null) {
                allActiveStreams.remove(h);
                h.cancel();
            }
            return;
        }

        final String targetUuid = msg.optString("targetUuid", activeTargetUuid).trim();
        final String rpcPath = msg.optString("path", "").trim();
        final Map<String, String> reqHeaders = jsonObjectToMap(msg.optJSONObject("headers"));
        final byte[] bodyBytes = RelayCodec.base64Decode(msg.optString("bodyB64", ""));

        ExecutorService exec = rpcExecutor;
        if (exec == null || exec.isShutdown()) {
            return;
        }

        if ("unary".equals(type)) {
            exec.submit(new Runnable() {
                @Override
                public void run() {
                    RemoteRelayClient.UnaryResult res =
                            relayClient.proxyCommand(targetUuid, rpcPath, reqHeaders, bodyBytes);
                    if (res.ok) {
                        sendWsData(out, writeLock, id, res.payload, res.headers);
                    } else {
                        sendWsError(out, writeLock, id, res.status, res.canonicalCode, res.errorText);
                    }
                }
            });
        } else if ("stream".equals(type)) {
            final RemoteRelayClient.CancelHandle handle = new RemoteRelayClient.CancelHandle();
            connStreams.put(id, handle);
            allActiveStreams.add(handle);
            exec.submit(new Runnable() {
                @Override
                public void run() {
                    try {
                        relayClient.streamProxyCommand(targetUuid, rpcPath, reqHeaders, bodyBytes,
                                new RemoteRelayClient.StreamListener() {
                                    @Override
                                    public void onChunk(byte[] payload, Map<String, String> headers) throws IOException {
                                        if (handle.isCancelled()) return;
                                        sendWsDataOrThrow(out, writeLock, id, payload, headers);
                                    }

                                    @Override
                                    public void onDone() throws IOException {
                                        if (handle.isCancelled()) return;
                                        sendWsDone(out, writeLock, id);
                                    }

                                    @Override
                                    public void onError(int status, int canonicalCode, String errorText) {
                                        if (handle.isCancelled()) return;
                                        sendWsError(out, writeLock, id, status, canonicalCode, errorText);
                                    }
                                }, handle);
                    } finally {
                        connStreams.remove(id, handle);
                        allActiveStreams.remove(handle);
                    }
                }
            });
        }
    }

    private static void sendWsData(OutputStream out, Object writeLock, int id,
                                   byte[] chunk, Map<String, String> headers) {
        try {
            sendWsDataOrThrow(out, writeLock, id, chunk, headers);
        } catch (Throwable ignored) {
        }
    }

    private static void sendWsDataOrThrow(OutputStream out, Object writeLock, int id,
                                          byte[] chunk, Map<String, String> headers) throws IOException {
        try {
            JSONObject obj = new JSONObject();
            obj.put("type", "data");
            obj.put("id", id);
            obj.put("chunkB64", RelayCodec.base64Encode(chunk));
            if (headers != null && !headers.isEmpty()) {
                JSONObject hObj = new JSONObject();
                for (Map.Entry<String, String> e : headers.entrySet()) {
                    hObj.put(e.getKey(), e.getValue());
                }
                obj.put("headers", hObj);
            }
            String json = obj.toString();
            synchronized (writeLock) {
                RelayWebSocket.writeTextFrame(out, json);
            }
        } catch (IOException ioe) {
            throw ioe;
        } catch (Exception e) {
            throw new IOException("Failed to serialize WS data frame", e);
        }
    }

    private static void sendWsDone(OutputStream out, Object writeLock, int id) {
        try {
            JSONObject obj = new JSONObject();
            obj.put("type", "done");
            obj.put("id", id);
            synchronized (writeLock) {
                RelayWebSocket.writeTextFrame(out, obj.toString());
            }
        } catch (Throwable ignored) {
        }
    }

    private static void sendWsError(OutputStream out, Object writeLock, int id,
                                    int status, int canonicalCode, String errorText) {
        try {
            JSONObject obj = new JSONObject();
            obj.put("type", "error");
            obj.put("id", id);
            obj.put("status", status);
            if (canonicalCode >= 1 && canonicalCode <= 16) {
                obj.put("canonicalCode", canonicalCode);
            }
            obj.put("errorText", errorText != null ? errorText : ("HTTP " + status));
            synchronized (writeLock) {
                RelayWebSocket.writeTextFrame(out, obj.toString());
            }
        } catch (Throwable ignored) {
        }
    }

    private void serveInjectedIndexHtml(OutputStream out, boolean headOnly) throws IOException {
        String html = readWebIndexHtml();
        if (html == null) {
            writeSimpleHttp(out, 500, "Internal Server Error", "text/plain", "web/index.html missing");
            return;
        }
        String origin = "http://127.0.0.1:" + boundPort;
        String wsUrl = "ws://127.0.0.1:" + boundPort + "/_agy_relay/ws?token=" + relayToken;
        String csp = "default-src 'self' " + origin + " https: data: blob:; "
                + "script-src 'self' 'unsafe-inline' 'unsafe-eval' blob: data:; "
                + "style-src 'self' 'unsafe-inline' https:; "
                + "img-src 'self' " + origin + " https: data: blob:; "
                + "font-src 'self' https: data:; "
                + "media-src 'self' https: data: blob:; "
                + "connect-src 'self' " + origin + " http://localhost:* http://127.0.0.1:* ws://127.0.0.1:" + boundPort + " https: wss: ws:; "
                + "frame-src 'self' https: http://localhost:* http://127.0.0.1:* data: blob:; "
                + "worker-src 'self' blob: data:; object-src 'none'; base-uri 'self'";

        String boot;
        try {
            JSONObject config = new JSONObject();
            config.put("productName", "antigravity-app");
            config.put("isRemoteControl", true);
            config.put("appVersion", RuntimeConfig.APP_VERSION_NAME);
            config.put("coreVersion", RuntimeConfig.CORE_VERSION);
            config.put("theme", resolvedTheme);

            JSONObject target = new JSONObject();
            target.put("uuid", activeTargetUuid);
            target.put("name", activeTargetName);
            target.put("sessionId", activeSessionId);
            target.put("wsUrl", wsUrl);
            target.put("relayOrigin", origin);

            boot = "<meta http-equiv=\"Content-Security-Policy\" content=\"" + csp + "\">"
                    + "<script>(function(){"
                    + "window.__APP_CONFIG__=" + config.toString() + ";"
                    + "window.__AG_REMOTE_TARGET__=" + target.toString() + ";"
                    + "window.__AG_REMOTE_BRIDGE_TOKEN__=" + JSONObject.quote(remoteBridgeToken) + ";"
                    + "window.__AG_HOST_THEME__=" + JSONObject.quote(hostThemeMode) + ";"
                    + "window.__AG_RESOLVED_THEME__=" + JSONObject.quote(resolvedTheme) + ";"
                    + "window.__AG_SYSTEM_THEME__=" + JSONObject.quote(systemTheme) + ";"
                    + "})();</script>";
        } catch (Exception e) {
            boot = "";
        }

        String injected;
        int headIdx = html.indexOf("<head>");
        if (headIdx >= 0) {
            int at = headIdx + "<head>".length();
            injected = html.substring(0, at) + "\n" + boot + html.substring(at);
        } else {
            injected = boot + html;
        }
        String nonce = relayToken.length() >= 8 ? relayToken.substring(0, 8) : "1";
        injected = injected.replace("./generated/patches/remote_desktop.js",
                "./generated/patches/remote_desktop.js?v=" + nonce);

        byte[] bytes = injected.getBytes(StandardCharsets.UTF_8);
        String header = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: text/html; charset=UTF-8\r\n"
                + "Cache-Control: no-store\r\n"
                + "Content-Length: " + bytes.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(header.getBytes(StandardCharsets.US_ASCII));
        if (!headOnly) {
            out.write(bytes);
        }
        out.flush();
    }

    private void serveStaticAsset(OutputStream out, String path, boolean headOnly) throws IOException {
        String relPath = path.startsWith("/") ? path.substring(1) : path;
        if (relPath.isEmpty() || relPath.contains("..")) {
            writeSimpleHttp(out, 404, "Not Found", "text/plain", "Not Found");
            return;
        }
        File webDir = new File(appContext.getFilesDir(), "web");
        File target = new File(webDir, relPath);
        try {
            String canonicalWeb = webDir.getCanonicalPath();
            String canonicalTarget = target.getCanonicalPath();
            if (!canonicalTarget.startsWith(canonicalWeb + File.separator)
                    && !canonicalTarget.equals(canonicalWeb)) {
                writeSimpleHttp(out, 403, "Forbidden", "text/plain", "Forbidden");
                return;
            }
        } catch (IOException e) {
            writeSimpleHttp(out, 404, "Not Found", "text/plain", "Not Found");
            return;
        }
        if (!target.isFile() || !target.canRead()) {
            writeSimpleHttp(out, 404, "Not Found", "text/plain", "Not Found");
            return;
        }

        String mime = MimeTypes.getMimeType(target.getName());
        String contentType = MimeTypes.isTextMime(mime) ? (mime + "; charset=UTF-8") : mime;
        boolean noCache = relPath.startsWith("generated/")
                || relPath.endsWith(".js")
                || relPath.endsWith(".css")
                || relPath.endsWith(".html");
        String cacheHeader = noCache
                ? "no-cache, no-store, must-revalidate"
                : "public, max-age=31536000, immutable";
        long len = target.length();
        String header = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: " + contentType + "\r\n"
                + "Cache-Control: " + cacheHeader + "\r\n"
                + "Content-Length: " + len + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(header.getBytes(StandardCharsets.US_ASCII));
        if (!headOnly) {
            try (InputStream fis = new BufferedInputStream(new FileInputStream(target), 64 * 1024)) {
                byte[] buf = new byte[32 * 1024];
                int n;
                while ((n = fis.read(buf)) != -1) {
                    out.write(buf, 0, n);
                }
            }
        }
        out.flush();
    }

    private String readWebIndexHtml() {
        File diskIndex = new File(new File(appContext.getFilesDir(), "web"), "index.html");
        if (diskIndex.isFile() && diskIndex.canRead()) {
            try (InputStream in = new FileInputStream(diskIndex)) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) != -1) {
                    bos.write(buf, 0, n);
                }
                return new String(bos.toByteArray(), StandardCharsets.UTF_8);
            } catch (IOException ignored) {
            }
        }
        return AssetReader.readString(appContext, "web/index.html");
    }

    private static void writeSimpleHttp(OutputStream out, int code, String reason,
                                        String contentType, String body) throws IOException {
        byte[] bytes = body != null ? body.getBytes(StandardCharsets.UTF_8) : new byte[0];
        String resp = "HTTP/1.1 " + code + " " + reason + "\r\n"
                + "Content-Type: " + contentType + "; charset=UTF-8\r\n"
                + "Content-Length: " + bytes.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(resp.getBytes(StandardCharsets.US_ASCII));
        out.write(bytes);
        out.flush();
    }

    private static String readAsciiLine(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(128);
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') {
                break;
            }
            if (b != '\r') {
                bos.write(b);
                if (bos.size() > 8192) {
                    throw new IOException("HTTP header line too long");
                }
            }
        }
        if (b == -1 && bos.size() == 0) {
            return null;
        }
        return new String(bos.toByteArray(), StandardCharsets.US_ASCII);
    }

    private static String extractQueryParam(String query, String key) {
        if (query == null || query.isEmpty() || key == null) return "";
        String[] pairs = query.split("&");
        for (String pair : pairs) {
            int eq = pair.indexOf('=');
            if (eq > 0 && key.equals(pair.substring(0, eq))) {
                try {
                    return URLDecoder.decode(pair.substring(eq + 1), "UTF-8");
                } catch (Exception e) {
                    return pair.substring(eq + 1);
                }
            }
        }
        return "";
    }

    private static Map<String, String> jsonObjectToMap(JSONObject obj) {
        Map<String, String> map = new HashMap<>();
        if (obj == null) return map;
        Iterator<String> keys = obj.keys();
        while (keys.hasNext()) {
            String k = keys.next();
            if (k != null) {
                map.put(k.toLowerCase(Locale.US), obj.optString(k, ""));
            }
        }
        return map;
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null || a.length() != b.length()) return false;
        int diff = 0;
        for (int i = 0; i < a.length(); i++) {
            diff |= a.charAt(i) ^ b.charAt(i);
        }
        return diff == 0;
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

    private static void closeQuietly(Socket s) {
        if (s == null) return;
        try {
            s.close();
        } catch (Throwable ignored) {
        }
    }
}
