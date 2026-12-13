package com.agy.gateway;

import android.content.Context;
import android.system.Os;
import android.util.Log;

import com.agy.core.CoreServerService;
import com.agy.core.WakeLockHolder;
import com.agy.log.CrashRecorder;
import com.agy.log.LogRingBuffer;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Lightweight embedded HTTP Server listening strictly on 127.0.0.1:45160.
 * Zero external dependencies; exposes the Android System Gateway to the Linux/agent layer.
 */
public final class SystemGatewayServer {

    private static final String TAG = "SystemGateway";
    public static final int DEFAULT_PORT = 45160;
    public static final int FALLBACK_PORT_PRIMARY = 45166;
    public static final int FALLBACK_PORT_SECONDARY = 45168;
    // Reserved by RemoteRelayServer (PRIMARY_PORT=45162, FALLBACK_PORT=45164).
    private static final int RESERVED_REMOTE_RELAY_PRIMARY = 45162;
    private static final int RESERVED_REMOTE_RELAY_FALLBACK = 45164;
    private static final long START_READY_TIMEOUT_MS = 2000L;
    static final int CLIENT_INPUT_BUFFER_BYTES = 8192;
    public static final String HEADER_GATEWAY_TOKEN = "X-Agy-Gateway-Token";
    static final String HEADER_AUTHORIZATION = "Authorization";
    static final String HEADER_GOOG_API_KEY = "x-goog-api-key";
    private static final String BEARER_PREFIX = "Bearer ";
    private static final int MAX_TOKEN_FILE_BYTES = 4096;

    private static final Runnable TUNNEL_ACTIVITY_CALLBACK = new Runnable() {
        @Override
        public void run() {
            CoreServerService.pulseWakeLease(
                    WakeLockHolder.LEASE_TUNNEL_ACTIVITY,
                    WakeLockHolder.TUNNEL_ACTIVITY_LEASE_TIMEOUT_MS);
        }
    };

    private final Context context;
    private final File filesDir;
    private final String gatewayToken;
    /**
     * Token published in {@code logs/gateway.token} (0600) and required on every
     * non-CONNECT/non-{@code http://} route. {@code null} until {@link #start()} has
     * successfully published it: while {@code null} every gated request is rejected
     * (fail-closed) instead of being allowed through.
     */
    private volatile String publishedGatewayToken;
    private volatile int port;
    private final GatewayDispatcher dispatcher;
    private final LogRingBuffer logBuffer;
    private static final int EXECUTOR_CORE_POOL_SIZE = 4;
    private static final int EXECUTOR_MAX_POOL_SIZE = 32;
    private static final int EXECUTOR_QUEUE_CAPACITY = 64;
    private static final long EXECUTOR_KEEP_ALIVE_SEC = 60L;

    private final ExecutorService executor = createBoundedExecutor();
    private final ExecutorService tunnelPumpExecutor = createTunnelPumpExecutor();

    /**
     * Bounded queue that prefers scaling worker threads up to {@link #EXECUTOR_MAX_POOL_SIZE}
     * before buffering waiting connections. Prevents 4 long-lived {@code CONNECT} tunnels from
     * starving subsequent HTTPS/OAuth requests inside a 64-slot FIFO queue.
     */
    private static final class ScalingQueue extends LinkedBlockingQueue<Runnable> {
        private volatile ThreadPoolExecutor owner;

        ScalingQueue(int capacity) {
            super(capacity);
        }

        void setOwner(ThreadPoolExecutor owner) {
            this.owner = owner;
        }

        @Override
        public boolean offer(Runnable r) {
            ThreadPoolExecutor exec = owner;
            if (exec != null && exec.getPoolSize() < exec.getMaximumPoolSize()) {
                return false;
            }
            return super.offer(r);
        }

        boolean forceOffer(Runnable r) {
            return super.offer(r);
        }
    }

    public static ThreadPoolExecutor createBoundedExecutor() {
        ScalingQueue queue = new ScalingQueue(EXECUTOR_QUEUE_CAPACITY);
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                EXECUTOR_CORE_POOL_SIZE,
                EXECUTOR_MAX_POOL_SIZE,
                EXECUTOR_KEEP_ALIVE_SEC,
                TimeUnit.SECONDS,
                queue,
                r -> {
                    Thread t = new Thread(r, "AgyGatewayWorker");
                    t.setDaemon(true);
                    return t;
                },
                new RejectedExecutionHandler() {
                    @Override
                    public void rejectedExecution(Runnable r, ThreadPoolExecutor exec) {
                        if (exec.isShutdown() || !queue.forceOffer(r)) {
                            throw new RejectedExecutionException("Gateway worker pool saturated");
                        }
                    }
                });
        queue.setOwner(pool);
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    /**
     * Dedicated bounded pool for {@code CONNECT} client-to-upstream pumps so tunnel relay
     * threads never contend with or deadlock against {@link #executor} accept workers.
     */
    public static ThreadPoolExecutor createTunnelPumpExecutor() {
        return new ThreadPoolExecutor(
                0,
                EXECUTOR_MAX_POOL_SIZE * 2,
                EXECUTOR_KEEP_ALIVE_SEC,
                TimeUnit.SECONDS,
                new SynchronousQueue<>(),
                r -> {
                    Thread t = new Thread(r, "AgyGatewayTunnelPump");
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.AbortPolicy());
    }

    private volatile boolean running = false;
    private volatile boolean ready = false;
    private volatile ServerSocket serverSocket;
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

    public boolean isReady() {
        return ready;
    }

    String getGatewayToken() {
        return gatewayToken;
    }

    static boolean isReservedPort(int candidate) {
        return candidate == RESERVED_REMOTE_RELAY_PRIMARY
                || candidate == RESERVED_REMOTE_RELAY_FALLBACK;
    }

    /**
     * Builds the ordered list of loopback port candidates for the gateway.
     * Avoids RemoteRelayServer's reserved ports (45162/45164) and terminates
     * with ephemeral port 0 so startup never collides or fails on port contention.
     */
    static int[] buildBindPortCandidates(int preferredPort) {
        if (preferredPort <= 0) {
            return new int[]{0};
        }
        int[] raw = new int[]{
                preferredPort,
                FALLBACK_PORT_PRIMARY,
                FALLBACK_PORT_SECONDARY,
                0
        };
        int[] unique = new int[raw.length];
        int count = 0;
        for (int candidate : raw) {
            if (isReservedPort(candidate)) {
                continue;
            }
            boolean duplicate = false;
            for (int i = 0; i < count; i++) {
                if (unique[i] == candidate) {
                    duplicate = true;
                    break;
                }
            }
            if (!duplicate) {
                unique[count++] = candidate;
            }
        }
        int[] result = new int[count];
        System.arraycopy(unique, 0, result, 0, count);
        return result;
    }

    private ServerSocket bindLoopbackSocket(int preferredPort) throws IOException {
        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        int[] candidates = buildBindPortCandidates(preferredPort);
        IOException lastError = null;
        for (int i = 0; i < candidates.length; i++) {
            int candidate = candidates[i];
            ServerSocket socket = new ServerSocket();
            try {
                socket.setReuseAddress(true);
                socket.bind(new InetSocketAddress(loopback, candidate), 50);
                return socket;
            } catch (IOException e) {
                lastError = e;
                try {
                    socket.close();
                } catch (IOException ignored) {
                }
                if (i + 1 < candidates.length) {
                    int next = candidates[i + 1];
                    logWarn("Port " + candidate + " in use, trying fallback "
                            + (next == 0 ? "ephemeral" : String.valueOf(next)));
                }
            }
        }
        throw lastError != null ? lastError
                : new IOException("No available loopback port for System Gateway");
    }

    private void publishGatewayState(int boundPort) {
        try {
            File baseDir = filesDir != null ? filesDir : (context != null ? context.getFilesDir() : null);
            if (baseDir != null) {
                File logsDir = new File(baseDir, "logs");
                if (!logsDir.exists()) logsDir.mkdirs();
                // Write the 0600 gateway token atomically before publishing the port file.
                File tokenFile = new File(logsDir, "gateway.token");
                writeSecretFileAtomic(tokenFile, gatewayToken + "\n");
                // Fail-closed: the request gate only trusts the token that is actually readable
                // from the 0600 file. If it cannot be read back, every gated route is rejected.
                publishedGatewayToken = readPublishedToken(baseDir);
                if (publishedGatewayToken == null) {
                    logWarn("gateway.token is unreadable; every authenticated gateway route will be rejected");
                }
                File pFile = new File(logsDir, "gateway.port");
                com.agy.util.AtomicFileWriter.writeText(pFile, String.valueOf(boundPort) + "\n");
            }
        } catch (Throwable t) {
            logWarn("Failed to publish gateway state files: " + t.getMessage());
        }
    }

    /**
     * Reads back the token written to {@code logs/gateway.token}, so request authentication is
     * anchored on the same 0600 file the CLI bridge reads. Returns {@code null} when the file is
     * missing, empty or unreadable; callers must treat that as "deny" (fail-closed).
     */
    private static String readPublishedToken(File baseDir) {
        if (baseDir == null) {
            return null;
        }
        File tokenFile = new File(new File(baseDir, "logs"), "gateway.token");
        if (!tokenFile.isFile()) {
            return null;
        }
        try (InputStream in = new FileInputStream(tokenFile)) {
            ByteArrayOutputStream baos = new ByteArrayOutputStream(128);
            byte[] buf = new byte[128];
            int n;
            while ((n = in.read(buf)) != -1) {
                baos.write(buf, 0, n);
                if (baos.size() > MAX_TOKEN_FILE_BYTES) {
                    return null;
                }
            }
            String token = new String(baos.toByteArray(), StandardCharsets.UTF_8).trim();
            return token.isEmpty() ? null : token;
        } catch (Throwable ignored) {
            return null;
        }
    }

    public synchronized void start() {
        if (running) return;
        running = true;
        ready = false;
        final int requestedPort = this.port;
        final CountDownLatch readyLatch = new CountDownLatch(1);

        acceptThread = new Thread(() -> {
            ServerSocket boundSocket;
            try {
                boundSocket = bindLoopbackSocket(requestedPort);
                serverSocket = boundSocket;
                int boundPort = boundSocket.getLocalPort();
                port = boundPort;
                logInfo("System Gateway listening on http://127.0.0.1:" + boundPort + "/gateway");
                publishGatewayState(boundPort);
                ready = true;
            } catch (Exception e) {
                running = false;
                ready = false;
                logWarn("Gateway server bind failed on port " + requestedPort + ": " + e.getMessage());
                return;
            } finally {
                readyLatch.countDown();
            }

            while (running && !boundSocket.isClosed()) {
                try {
                    Socket client = boundSocket.accept();
                    client.setSoTimeout(3000);
                    try {
                        executor.submit(() -> handleClient(client));
                    } catch (RejectedExecutionException ree) {
                        logWarn("Gateway worker pool saturated; rejecting connection");
                        try {
                            writeJsonHttpResponse(client.getOutputStream(), 503, "Service Unavailable",
                                    "{\"ok\":false,\"error\":\"Gateway busy\"}");
                        } catch (Exception ignored) {
                        } finally {
                            try {
                                client.close();
                            } catch (Exception ignored) {
                            }
                        }
                    }
                } catch (Exception e) {
                    if (!running) break;
                }
            }
        }, "AgyGatewayServer");
        acceptThread.setDaemon(true);
        acceptThread.start();

        try {
            if (!readyLatch.await(START_READY_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                logWarn("Timed out waiting " + START_READY_TIMEOUT_MS
                        + "ms for System Gateway bind and state publish");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public synchronized void stop() {
        running = false;
        ready = false;
        ServerSocket sock = serverSocket;
        if (sock != null) {
            try {
                sock.close();
            } catch (Exception ignored) {}
        }
        if (acceptThread != null) {
            acceptThread.interrupt();
        }
        if (dispatcher != null) {
            dispatcher.releaseResources();
        }
        executor.shutdownNow();
        tunnelPumpExecutor.shutdownNow();
        logInfo("System Gateway stopped.");
    }

    static BufferedInputStream wrapClientInput(InputStream raw) {
        if (raw instanceof BufferedInputStream) {
            return (BufferedInputStream) raw;
        }
        return new BufferedInputStream(raw, CLIENT_INPUT_BUFFER_BYTES);
    }

    private void handleClient(Socket client) {
        try (Socket sock = client;
             BufferedInputStream in = wrapClientInput(sock.getInputStream());
             OutputStream out = sock.getOutputStream()) {
            try {

            // Read HTTP headers line by line from the single buffered stream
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
            String providedBearerToken = null;
            String providedApiKeyToken = null;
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
                    } else if (HEADER_AUTHORIZATION.equalsIgnoreCase(hName)) {
                        // Core-side clients pass the same token as a Bearer credential.
                        if (hVal.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length())) {
                            providedBearerToken = hVal.substring(BEARER_PREFIX.length()).trim();
                        }
                    } else if (HEADER_GOOG_API_KEY.equalsIgnoreCase(hName)) {
                        // Native GenAI wire protocol sends the gateway key here.
                        providedApiKeyToken = hVal;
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
                LoopbackHttpProxy.handleConnect(
                        path, headersMap, sock, in, out, port, tunnelPumpExecutor, TUNNEL_ACTIVITY_CALLBACK);
                return;
            }

            if (path.startsWith("http://")) {
                sock.setSoTimeout(30000);
                byte[] bodyBytes = readRequestBodyBytes(in, contentLength, isChunked);
                CoreServerService.acquireWakeLease(
                        WakeLockHolder.LEASE_GATEWAY_REQUEST,
                        WakeLockHolder.GATEWAY_REQUEST_LEASE_TIMEOUT_MS);
                try {
                    LoopbackHttpProxy.handleHttpForward(method, path, headersMap, bodyBytes, out, port);
                } finally {
                    CoreServerService.releaseWakeLease(WakeLockHolder.LEASE_GATEWAY_REQUEST);
                }
                return;
            }

            // Authenticate BEFORE any route dispatch so model discovery and inference cannot be
            // reached without the 0600 gateway token. CONNECT and absolute-URI (http://) proxying
            // above are deliberately exempt: they are transport, not gateway routes.
            if (isGatewayAuthRequiredPath(path)
                    && !isAuthorizedGatewayRequest(providedGatewayToken, providedBearerToken, providedApiKeyToken)) {
                writeJsonHttpResponse(out, 401, "Unauthorized", "{\"ok\":false,\"error\":\"unauthorized\"}");
                return;
            }

            if ("/cloudcode".equals(path) || path.startsWith("/cloudcode/")) {
                sock.setSoTimeout(180000);
                byte[] bodyBytes = readRequestBodyBytes(in, contentLength, isChunked);
                CoreServerService.acquireWakeLease(
                        WakeLockHolder.LEASE_AI_STREAM,
                        WakeLockHolder.STREAM_LEASE_TIMEOUT_MS);
                try {
                    com.agy.ai.CloudCodeHybridProxy.handle(context, method, path, headersMap, bodyBytes, sock, out);
                } finally {
                    CoreServerService.releaseWakeLease(WakeLockHolder.LEASE_AI_STREAM);
                }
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
                CoreServerService.acquireWakeLease(
                        WakeLockHolder.LEASE_AI_STREAM,
                        WakeLockHolder.STREAM_LEASE_TIMEOUT_MS);
                try {
                    if (path.startsWith("/v1beta/")) {
                        com.agy.ai.AiModelManager.proxyNativeGenAi(context, path, bodyStr, out);
                    } else if (path.startsWith("/v1/messages") || path.startsWith("/messages")) {
                        com.agy.ai.AiModelManager.proxyNativeAnthropicMessages(context, bodyStr, out);
                    } else {
                        com.agy.ai.AiModelManager.proxyChatCompletions(context, bodyStr, out);
                    }
                } finally {
                    CoreServerService.releaseWakeLease(WakeLockHolder.LEASE_AI_STREAM);
                }
                return;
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

            int httpStatus = responseJson.optInt("status", 200);
            if (httpStatus == 400) {
                writeJsonHttpResponse(out, 400, "Bad Request", responseJson.toString());
            } else {
                writeJsonHttpResponse(out, 200, "OK", responseJson.toString());
            }
            } catch (OutOfMemoryError | StackOverflowError err) {
                logWarn("Gateway critical error (" + err.getClass().getSimpleName() + "): " + err.getMessage());
                try {
                    writeJsonHttpResponse(out, 503, "Service Unavailable",
                            "{\"ok\":false,\"error\":\"Gateway resource limit exceeded: "
                                    + err.getClass().getSimpleName() + "\"}");
                } catch (Throwable ignored) {
                }
            }
        } catch (Exception e) {
            logDebug("client error: " + e.getMessage());
        } catch (OutOfMemoryError | StackOverflowError err) {
            logWarn("Gateway client stream error (" + err.getClass().getSimpleName() + "): " + err.getMessage());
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

    /**
     * True for every route that requires {@link #HEADER_GATEWAY_TOKEN}: all gateway routes plus the
     * inference/model-discovery surfaces ({@code /v1/*}, {@code /v1beta/*} and their bare aliases).
     * CONNECT and absolute-URI {@code http://} proxying never reach this check.
     */
    static boolean isGatewayAuthRequiredPath(String path) {
        if (path == null) {
            return false;
        }
        String p = path;
        int query = p.indexOf('?');
        if (query >= 0) {
            p = p.substring(0, query);
        }
        return p.startsWith("/gateway")
                || p.equals("/v1") || p.startsWith("/v1/")
                || p.equals("/v1beta") || p.startsWith("/v1beta/")
                || p.startsWith("/models")
                || p.startsWith("/chat/completions")
                || p.startsWith("/messages");
    }

    /**
     * Fail-closed request authorization: the expected token is the one actually readable from
     * {@code logs/gateway.token}. While that file is unreadable nothing is authorized.
     */
    boolean isAuthorizedGatewayRequest(String headerToken, String bearerToken, String apiKeyToken) {
        String expected = publishedGatewayToken;
        if (expected == null || expected.isEmpty()) {
            return false;
        }
        return matchesGatewayToken(expected, headerToken)
                || matchesGatewayToken(expected, bearerToken)
                || matchesGatewayToken(expected, apiKeyToken);
    }

    /** Constant-time comparison of a presented token against the expected one. */
    static boolean matchesGatewayToken(String expected, String provided) {
        if (expected == null || provided == null) {
            return false;
        }
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                provided.getBytes(StandardCharsets.UTF_8));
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

    static String readHeaderLine(java.io.InputStream in) throws IOException {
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
