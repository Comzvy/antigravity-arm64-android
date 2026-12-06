package com.agy.gateway;

import android.content.Context;
import android.system.Os;
import android.util.Log;

import com.agy.log.CrashRecorder;
import com.agy.log.LogRingBuffer;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Lightweight embedded HTTP Server listening strictly on 127.0.0.1:45160.
 * Zero external dependencies; exposes the Android System Gateway to the Linux/agent layer.
 */
public final class SystemGatewayServer {

    private static final String TAG = "SystemGateway";
    public static final int DEFAULT_PORT = 45160;
    public static final String HEADER_GATEWAY_TOKEN = "X-Agy-Gateway-Token";

    private final Context context;
    private final File filesDir;
    private final String gatewayToken;
    private int port;
    private final GatewayDispatcher dispatcher;
    private final LogRingBuffer logBuffer;
    private final ExecutorService executor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "AgyGatewayWorker");
        t.setDaemon(true);
        return t;
    });

    private volatile boolean running = false;
    private ServerSocket serverSocket;
    private Thread acceptThread;

    public SystemGatewayServer(Context context, LogRingBuffer logBuffer) {
        this(context, logBuffer, DEFAULT_PORT);
    }

    public SystemGatewayServer(Context context, LogRingBuffer logBuffer, int port) {
        this.context = context;
        this.filesDir = context != null ? context.getFilesDir() : null;
        this.gatewayToken = generateHexToken(32);
        this.port = port;
        this.logBuffer = logBuffer;
        this.dispatcher = new GatewayDispatcher(context, logBuffer);
    }

    /** Package-private constructor for unit testing without an Android Context. */
    SystemGatewayServer(File filesDir, LogRingBuffer logBuffer, GatewayDispatcher dispatcher, int port) {
        this.context = null;
        this.filesDir = filesDir;
        this.gatewayToken = generateHexToken(32);
        this.port = port;
        this.logBuffer = logBuffer;
        this.dispatcher = dispatcher;
    }

    public int getPort() {
        return port;
    }

    String getGatewayToken() {
        return gatewayToken;
    }

    public synchronized void start() {
        if (running) return;
        running = true;

        acceptThread = new Thread(() -> {
            try {
                try {
                    serverSocket = new ServerSocket();
                    serverSocket.setReuseAddress(true);
                    serverSocket.bind(new java.net.InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 50);
                    port = serverSocket.getLocalPort();
                } catch (IOException e) {
                    logWarn("Port " + port + " in use, trying fallback " + (port + 2));
                    port = port + 2;
                    serverSocket = new ServerSocket();
                    serverSocket.setReuseAddress(true);
                    serverSocket.bind(new java.net.InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 50);
                    port = serverSocket.getLocalPort();
                }
                logInfo("System Gateway listening on http://127.0.0.1:" + port + "/gateway");
                try {
                    File baseDir = filesDir != null ? filesDir : (context != null ? context.getFilesDir() : null);
                    if (baseDir != null) {
                        File logsDir = new File(baseDir, "logs");
                        if (!logsDir.exists()) logsDir.mkdirs();
                        // Write the 0600 gateway token atomically before publishing the port file.
                        File tokenFile = new File(logsDir, "gateway.token");
                        writeSecretFileAtomic(tokenFile, gatewayToken + "\n");
                        File pFile = new File(logsDir, "gateway.port");
                        com.agy.util.AtomicFileWriter.writeText(pFile, String.valueOf(port) + "\n");
                    }
                } catch (Throwable ignored) {}

                while (running && !serverSocket.isClosed()) {
                    try {
                        Socket client = serverSocket.accept();
                        client.setSoTimeout(3000);
                        executor.submit(() -> handleClient(client));
                    } catch (Exception e) {
                        if (!running) break;
                    }
                }
            } catch (Exception e) {
                logWarn("Gateway server bind failed on port " + port + ": " + e.getMessage());
            }
        }, "AgyGatewayServer");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    public synchronized void stop() {
        running = false;
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (Exception ignored) {}
        }
        if (acceptThread != null) {
            acceptThread.interrupt();
        }
        if (dispatcher != null) {
            dispatcher.releaseResources();
        }
        executor.shutdownNow();
        logInfo("System Gateway stopped.");
    }

    private void handleClient(Socket client) {
        try (Socket sock = client;
             java.io.InputStream in = sock.getInputStream();
             OutputStream out = sock.getOutputStream()) {

            // Read HTTP headers line by line from the raw stream
            String reqLine = readHeaderLine(in);
            if (reqLine == null) return;

            String[] parts = reqLine.split(" ");
            if (parts.length < 2) return;
            String method = parts[0].toUpperCase();
            String path = parts[1];

            int contentLength = 0;
            boolean isChunked = false;
            boolean hasNonEmptyOrigin = false;
            String providedGatewayToken = null;
            Map<String, String> headersMap = new LinkedHashMap<>();
            String line;
            while ((line = readHeaderLine(in)) != null && !line.isEmpty()) {
                int colonIdx = line.indexOf(':');
                if (colonIdx > 0) {
                    String hName = line.substring(0, colonIdx).trim();
                    String hVal = line.substring(colonIdx + 1).trim();
                    headersMap.put(hName, hVal);
                    if ("origin".equalsIgnoreCase(hName) && !hVal.isEmpty()) {
                        hasNonEmptyOrigin = true;
                    } else if (HEADER_GATEWAY_TOKEN.equalsIgnoreCase(hName)) {
                        providedGatewayToken = hVal;
                    }
                }
                String lowerLine = line.toLowerCase(Locale.US);
                if (lowerLine.startsWith("content-length:")) {
                    contentLength = Integer.parseInt(line.substring(15).trim());
                } else if (lowerLine.startsWith("transfer-encoding:") && lowerLine.contains("chunked")) {
                    isChunked = true;
                }
            }

            if (contentLength < 0) {
                throw new IOException("Invalid Content-Length: " + contentLength);
            }
            if (contentLength > MAX_BODY_BYTES) {
                throw new IOException("Payload too large: " + contentLength);
            }

            // Reject ANY request carrying a non-empty browser Origin header to block drive-by CSRF.
            if (hasNonEmptyOrigin || hasNonEmptyOriginHeader(headersMap)) {
                writeJsonHttpResponse(out, 403, "Forbidden", "{\"ok\":false,\"error\":\"forbidden origin\"}");
                return;
            }

            if ("CONNECT".equals(method)) {
                LoopbackHttpProxy.handleConnect(path, headersMap, sock, in, out, port, executor);
                return;
            }

            if (path.startsWith("http://")) {
                sock.setSoTimeout(30000);
                byte[] bodyBytes = readRequestBodyBytes(in, contentLength, isChunked);
                LoopbackHttpProxy.handleHttpForward(method, path, headersMap, bodyBytes, out, port);
                return;
            }

            if ("/cloudcode".equals(path) || path.startsWith("/cloudcode/")) {
                sock.setSoTimeout(180000);
                byte[] bodyBytes = readRequestBodyBytes(in, contentLength, isChunked);
                com.agy.ai.CloudCodeHybridProxy.handle(context, method, path, headersMap, bodyBytes, sock, out);
                return;
            }

            if ("GET".equals(method) && (path.startsWith("/v1/models") || path.startsWith("/models"))) {
                byte[] bodyBytes = com.agy.ai.AiModelManager.buildLocalModelsListJson(context)
                        .getBytes(StandardCharsets.UTF_8);
                String headers = "HTTP/1.1 200 OK\r\n"
                        + "Content-Type: application/json; charset=utf-8\r\n"
                        + "Content-Length: " + bodyBytes.length + "\r\n"
                        + "Connection: close\r\n\r\n";
                out.write(headers.getBytes(StandardCharsets.UTF_8));
                out.write(bodyBytes);
                out.flush();
                return;
            }

            if ("GET".equals(method) && path.startsWith("/v1beta/models")) {
                byte[] bodyBytes = com.agy.ai.AiModelManager.buildLocalGenAiModelsListJson(context)
                        .getBytes(StandardCharsets.UTF_8);
                String headers = "HTTP/1.1 200 OK\r\n"
                        + "Content-Type: application/json; charset=utf-8\r\n"
                        + "Content-Length: " + bodyBytes.length + "\r\n"
                        + "Connection: close\r\n\r\n";
                out.write(headers.getBytes(StandardCharsets.UTF_8));
                out.write(bodyBytes);
                out.flush();
                return;
            }

            if ("POST".equals(method) && (path.startsWith("/v1/chat/completions") || path.startsWith("/chat/completions")
                    || path.startsWith("/v1/messages") || path.startsWith("/messages")
                    || path.startsWith("/v1beta/"))) {
                sock.setSoTimeout(180000);
                String bodyStr = readRequestBody(in, contentLength, isChunked);
                try {
                    sock.setSoTimeout(0);
                    sock.setKeepAlive(true);
                } catch (Exception ignored) {
                }
                if (path.startsWith("/v1beta/")) {
                    com.agy.ai.AiModelManager.proxyNativeGenAi(context, path, bodyStr, out);
                } else if (path.startsWith("/v1/messages") || path.startsWith("/messages")) {
                    com.agy.ai.AiModelManager.proxyNativeAnthropicMessages(context, bodyStr, out);
                } else {
                    com.agy.ai.AiModelManager.proxyChatCompletions(context, bodyStr, out);
                }
                return;
            }

            if (isGatewayAuthRequiredPath(path)) {
                if (!constantTimeEquals(gatewayToken, providedGatewayToken)) {
                    writeJsonHttpResponse(out, 401, "Unauthorized", "{\"ok\":false,\"error\":\"unauthorized\"}");
                    return;
                }
            }

            if (path.startsWith("/gateway/status")) {
                writeJsonHttpResponse(out, 200, "OK",
                        "{\"ok\":true,\"status\":\"online\",\"port\":" + port + "}");
                return;
            }

            JSONObject responseJson = new JSONObject();
            if (path.startsWith("/gateway/logs")) {
                responseJson.put("ok", true);
                responseJson.put("logs", logBuffer != null
                        ? LogRingBuffer.toJsonArray(logBuffer.getRecent(50))
                        : new org.json.JSONArray());
            } else if (path.startsWith("/gateway/commands")) {
                responseJson.put("ok", true);
                responseJson.put("commands", dispatcher != null
                        ? com.agy.log.CommandHistory.toJsonArray(dispatcher.getCommandHistory().getRecent(20))
                        : new org.json.JSONArray());
            } else if (path.startsWith("/gateway/crash")) {
                JSONObject crash = CrashRecorder.getLatestCrash();
                responseJson.put("ok", true);
                responseJson.put("crash", crash != null ? crash : JSONObject.NULL);
            } else if ("POST".equals(method) && path.startsWith("/gateway")) {
                String bodyStr = readRequestBody(in, contentLength, isChunked);

                JSONObject req = !bodyStr.isEmpty() ? new JSONObject(bodyStr) : new JSONObject();
                String cmd = req.optString("command", "");
                JSONObject payload = req.optJSONObject("payload");
                if (dispatcher != null) {
                    responseJson = dispatcher.dispatch(cmd, payload);
                } else {
                    responseJson.put("ok", false);
                    responseJson.put("error", "dispatcher unavailable");
                }
            } else {
                responseJson.put("ok", false);
                responseJson.put("error", "not found");
            }

            writeJsonHttpResponse(out, 200, "OK", responseJson.toString());
        } catch (Exception e) {
            logDebug("client error: " + e.getMessage());
        }
    }

    private static final int MAX_HEADER_LINE_BYTES = 8192;
    static final int MAX_BODY_BYTES = 16 * 1024 * 1024;

    private static String readRequestBody(InputStream in, int contentLength, boolean isChunked) throws IOException {
        return new String(readRequestBodyBytes(in, contentLength, isChunked), StandardCharsets.UTF_8);
    }

    static byte[] readRequestBodyBytes(InputStream in, int contentLength, boolean isChunked) throws IOException {
        if (isChunked) {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            while (true) {
                String sizeLine = readHeaderLine(in);
                if (sizeLine == null) {
                    break;
                }
                int semi = sizeLine.indexOf(';');
                if (semi >= 0) {
                    sizeLine = sizeLine.substring(0, semi);
                }
                sizeLine = sizeLine.trim();
                if (sizeLine.isEmpty()) {
                    continue;
                }
                int chunkSize;
                try {
                    chunkSize = Integer.parseInt(sizeLine, 16);
                } catch (NumberFormatException e) {
                    throw new IOException("Invalid chunk size: " + sizeLine, e);
                }
                if (chunkSize < 0 || chunkSize > MAX_BODY_BYTES - baos.size()) {
                    throw new IOException("Chunked payload invalid or too large");
                }
                if (chunkSize == 0) {
                    // Drain optional trailing headers until empty line
                    String trailer;
                    while ((trailer = readHeaderLine(in)) != null && !trailer.isEmpty()) {
                        // discard
                    }
                    break;
                }
                byte[] buf = new byte[chunkSize];
                int read = 0;
                while (read < chunkSize) {
                    int r = in.read(buf, read, chunkSize - read);
                    if (r == -1) {
                        throw new IOException("Unexpected EOF in chunked body");
                    }
                    read += r;
                }
                baos.write(buf, 0, chunkSize);
                // Read trailing CRLF after chunk data
                readHeaderLine(in);
            }
            return baos.toByteArray();
        }
        if (contentLength <= 0) {
            return new byte[0];
        }
        if (contentLength > MAX_BODY_BYTES) {
            throw new IOException("Payload too large: " + contentLength);
        }
        byte[] payloadBytes = new byte[contentLength];
        int read = 0;
        while (read < contentLength) {
            int r = in.read(payloadBytes, read, contentLength - read);
            if (r == -1) break;
            read += r;
        }
        if (read < contentLength) {
            throw new IOException("Unexpected EOF while reading LLM body: expected " + contentLength + ", got " + read);
        }
        return payloadBytes;
    }

    static boolean isGatewayAuthRequiredPath(String path) {
        return path != null && path.startsWith("/gateway");
    }

    static boolean hasNonEmptyOriginHeader(Map<String, String> headers) {
        if (headers == null || headers.isEmpty()) {
            return false;
        }
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            String k = entry.getKey();
            String v = entry.getValue();
            if (k != null && "origin".equalsIgnoreCase(k.trim()) && v != null && !v.trim().isEmpty()) {
                return true;
            }
        }
        return false;
    }

    static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null || a.length() != b.length()) {
            return false;
        }
        int diff = 0;
        for (int i = 0; i < a.length(); i++) {
            diff |= a.charAt(i) ^ b.charAt(i);
        }
        return diff == 0;
    }

    static String generateHexToken(int byteCount) {
        byte[] bytes = new byte[byteCount];
        new SecureRandom().nextBytes(bytes);
        StringBuilder sb = new StringBuilder(byteCount * 2);
        for (byte b : bytes) {
            sb.append(String.format(Locale.US, "%02x", b & 0xFF));
        }
        return sb.toString();
    }

    static void writeSecretFileAtomic(File target, String content) {
        File dir = target.getParentFile();
        if (dir != null && !dir.exists() && !dir.mkdirs()) {
            return;
        }
        File tmp = new File(dir, target.getName() + ".tmp");
        try {
            if (tmp.exists()) {
                tmp.delete();
            }
            if (tmp.createNewFile()) {
                applyPrivateMode(tmp);
            }
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                applyPrivateMode(tmp);
                out.write(content.getBytes(StandardCharsets.UTF_8));
                out.flush();
                out.getFD().sync();
            }
            if (!tmp.renameTo(target)) {
                if (!(target.delete() && tmp.renameTo(target))) {
                    tmp.delete();
                    return;
                }
            }
            applyPrivateMode(target);
        } catch (Throwable ignored) {
            try {
                tmp.delete();
            } catch (Throwable ignored2) {
            }
        }
    }

    static void applyPrivateMode(File f) {
        if (f == null || !f.exists()) {
            return;
        }
        try {
            Os.chmod(f.getAbsolutePath(), 0600);
        } catch (Throwable ignored) {
        }
        try {
            f.setReadable(false, false);
            f.setReadable(true, true);
            f.setWritable(false, false);
            f.setWritable(true, true);
        } catch (Throwable ignored) {
        }
    }

    private static void writeJsonHttpResponse(OutputStream out, int code, String reason, String jsonBody)
            throws IOException {
        byte[] bytes = jsonBody.getBytes(StandardCharsets.UTF_8);
        String header = "HTTP/1.1 " + code + " " + reason + "\r\n"
                + "Content-Type: application/json; charset=utf-8\r\n"
                + "Content-Length: " + bytes.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(header.getBytes(StandardCharsets.UTF_8));
        out.write(bytes);
        out.flush();
    }

    private static void logInfo(String msg) {
        try {
            Log.i(TAG, msg);
        } catch (Throwable ignored) {
        }
    }

    private static void logWarn(String msg) {
        try {
            Log.w(TAG, msg);
        } catch (Throwable ignored) {
        }
    }

    private static void logDebug(String msg) {
        try {
            Log.d(TAG, msg);
        } catch (Throwable ignored) {
        }
    }

    private static String readHeaderLine(java.io.InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\r') {
                continue;
            }
            if (b == '\n') {
                break;
            }
            if (baos.size() >= MAX_HEADER_LINE_BYTES) {
                throw new IOException("HTTP header line exceeded limit of " + MAX_HEADER_LINE_BYTES + " bytes");
            }
            baos.write(b);
        }
        if (b == -1 && baos.size() == 0) {
            return null;
        }
        return baos.toString("UTF-8");
    }
}
