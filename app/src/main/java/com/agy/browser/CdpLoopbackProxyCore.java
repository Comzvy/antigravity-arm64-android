package com.agy.browser;

import com.agy.util.IoUtil;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Pure-JVM loopback CDP router.
 * Prefers an external Chrome CDP endpoint (e.g. adb-forwarded 127.0.0.1:9222)
 * when available, otherwise lazily resolves the built-in :browser WebView backend.
 */
public final class CdpLoopbackProxyCore {

    public interface BackendResolver {
        int ensureBuiltinBackendPort() throws IOException;
    }

    private static final class BackendTarget {
        final int port;
        final String mode;
        final String externalBrowserWsPath;

        BackendTarget(int port, String mode, String externalBrowserWsPath) {
            this.port = port;
            this.mode = mode;
            this.externalBrowserWsPath = externalBrowserWsPath;
        }
    }

    private static final class HttpMessageHead {
        final String startLine;
        final Map<String, String> headers;

        HttpMessageHead(String startLine, Map<String, String> headers) {
            this.startLine = startLine;
            this.headers = headers;
        }
    }

    private final File filesDir;
    private final File cacheDir;
    private final int preferredPort;
    private final BackendResolver backendResolver;
    private final ExecutorService executor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "AgyCdpRouter");
        t.setDaemon(true);
        return t;
    });

    private volatile boolean running;
    private volatile int actualPort = -1;
    private volatile String activeBackendMode = "idle";
    private ServerSocket serverSocket;
    private Thread acceptThread;

    public CdpLoopbackProxyCore(
            File filesDir,
            File cacheDir,
            int preferredPort,
            BackendResolver backendResolver) {
        this.filesDir = filesDir;
        this.cacheDir = cacheDir;
        this.preferredPort = preferredPort;
        this.backendResolver = backendResolver;
    }

    public synchronized int start() throws IOException {
        if (running && serverSocket != null && !serverSocket.isClosed()) {
            return actualPort;
        }
        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        try {
            serverSocket = new ServerSocket();
            serverSocket.setReuseAddress(true);
            serverSocket.bind(new InetSocketAddress(loopback, preferredPort), 50);
        } catch (IOException busy) {
            serverSocket = new ServerSocket();
            serverSocket.setReuseAddress(true);
            serverSocket.bind(new InetSocketAddress(loopback, 0), 50);
        }
        actualPort = serverSocket.getLocalPort();
        running = true;

        CdpConfigSeeder.writeDevToolsActivePort(filesDir, actualPort);
        CdpConfigSeeder.ensureCd4aConfig(filesDir, cacheDir);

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
        }, "AgyCdpAccept");
        acceptThread.setDaemon(true);
        acceptThread.start();
        return actualPort;
    }

    public synchronized void stop() {
        running = false;
        activeBackendMode = "idle";
        IoUtil.closeQuietly(serverSocket);
        if (acceptThread != null) {
            acceptThread.interrupt();
        }
        executor.shutdownNow();
        CdpConfigSeeder.removeDevToolsActivePort(filesDir);
    }

    public int getPort() {
        return actualPort;
    }

    public String getActiveBackendMode() {
        return activeBackendMode;
    }

    private void handleClient(Socket client) {
        Socket upstream = null;
        try {
            client.setSoTimeout(5000);
            InputStream clientIn = client.getInputStream();
            OutputStream clientOut = client.getOutputStream();

            HttpMessageHead req = readHttpHead(clientIn);
            if (req == null) {
                return;
            }
            String[] parts = req.startLine.split(" ");
            if (parts.length < 2) {
                writeSimpleError(clientOut, 400, "Bad Request");
                return;
            }
            String method = parts[0].toUpperCase(Locale.US);
            String path = parts[1];
            String version = parts.length >= 3 ? parts[2] : "HTTP/1.1";

            boolean isWsUpgrade = "websocket".equalsIgnoreCase(getHeaderIgnoreCase(req.headers, "upgrade"));
            byte[] bodyBytes = new byte[0];
            if (!isWsUpgrade) {
                int contentLen = parseContentLength(req.headers);
                if (contentLen > 1024 * 1024) {
                    writeSimpleError(clientOut, 413, "Payload Too Large");
                    return;
                }
                if (contentLen > 0) {
                    bodyBytes = new byte[contentLen];
                    int read = IoUtil.readFully(clientIn, bodyBytes);
                    if (read < contentLen) {
                        return;
                    }
                }
            }

            BackendTarget target = resolveBackend();
            activeBackendMode = target.mode;

            upstream = new Socket();
            upstream.connect(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), target.port), 2000);
            upstream.setSoTimeout(5000);

            if (isWsUpgrade) {
                String upstreamPath = path;
                if (target.externalBrowserWsPath != null && matchesBrowserWsPath(path)) {
                    upstreamPath = target.externalBrowserWsPath;
                }
                forwardWebSocket(client, clientIn, clientOut, upstream, method, upstreamPath, version, req.headers, target.port);
                upstream = null; // forwardWebSocket owns socket closing
                return;
            }

            forwardHttp(clientOut, upstream, method, path, version, req.headers, bodyBytes, target.port);
        } catch (IOException e) {
            try {
                writeSimpleError(client.getOutputStream(), 502,
                        "CDP backend unavailable: " + (e.getMessage() != null ? e.getMessage() : "io error"));
            } catch (IOException ignored) {
            }
        } finally {
            IoUtil.closeQuietly(upstream);
            IoUtil.closeQuietly(client);
        }
    }

    private BackendTarget resolveBackend() throws IOException {
        int extPort = CdpConfigSeeder.readExternalCdpPort(filesDir, CdpConfigSeeder.DEFAULT_EXTERNAL_CDP_PORT);
        if (extPort > 0 && extPort != actualPort) {
            String extBrowserWsPath = probeExternalCdp(extPort);
            if (extBrowserWsPath != null) {
                return new BackendTarget(extPort, "external", extBrowserWsPath);
            }
        }
        int builtinPort = backendResolver.ensureBuiltinBackendPort();
        return new BackendTarget(builtinPort, "builtin", null);
    }

    private static String probeExternalCdp(int port) {
        try (Socket sock = new Socket()) {
            sock.connect(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 150);
            sock.setSoTimeout(500);
            OutputStream out = sock.getOutputStream();
            out.write(("GET /json/version HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            out.flush();

            InputStream in = sock.getInputStream();
            HttpMessageHead resp = readHttpHead(in);
            if (resp == null || !resp.startLine.contains(" 200")) {
                return null;
            }
            byte[] body = readHttpBody(in, resp.headers);
            String json = new String(body, StandardCharsets.UTF_8);
            if (!json.contains("webSocketDebuggerUrl")) {
                return null;
            }
            return CdpJsonUtil.extractWsPathFromVersionJson(json);
        } catch (IOException e) {
            return null;
        }
    }

    private void forwardWebSocket(
            Socket client,
            InputStream clientIn,
            OutputStream clientOut,
            Socket upstream,
            String method,
            String upstreamPath,
            String version,
            Map<String, String> headers,
            int targetPort) throws IOException {
        try {
            OutputStream upstreamOut = upstream.getOutputStream();
            InputStream upstreamIn = upstream.getInputStream();

            StringBuilder reqBuf = new StringBuilder();
            reqBuf.append(method).append(' ').append(upstreamPath).append(' ').append(version).append("\r\n");
            boolean sentHost = false;
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                String k = entry.getKey();
                if ("host".equalsIgnoreCase(k)) {
                    reqBuf.append("Host: 127.0.0.1:").append(targetPort).append("\r\n");
                    sentHost = true;
                } else {
                    reqBuf.append(k).append(": ").append(entry.getValue()).append("\r\n");
                }
            }
            if (!sentHost) {
                reqBuf.append("Host: 127.0.0.1:").append(targetPort).append("\r\n");
            }
            reqBuf.append("\r\n");
            upstreamOut.write(reqBuf.toString().getBytes(StandardCharsets.US_ASCII));
            upstreamOut.flush();

            HttpMessageHead respHead = readHttpHead(upstreamIn);
            if (respHead == null) {
                writeSimpleError(clientOut, 502, "Empty WebSocket upgrade response");
                return;
            }
            writeHttpHead(clientOut, respHead);
            if (!respHead.startLine.contains(" 101")) {
                byte[] errBody = readHttpBody(upstreamIn, respHead.headers);
                if (errBody.length > 0) {
                    clientOut.write(errBody);
                    clientOut.flush();
                }
                return;
            }

            client.setSoTimeout(0);
            upstream.setSoTimeout(0);

            Future<?> pump = executor.submit(() -> {
                try {
                    pipeWithFlush(upstreamIn, clientOut);
                } catch (IOException ignored) {
                } finally {
                    IoUtil.closeQuietly(client);
                    IoUtil.closeQuietly(upstream);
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

    private void forwardHttp(
            OutputStream clientOut,
            Socket upstream,
            String method,
            String path,
            String version,
            Map<String, String> headers,
            byte[] bodyBytes,
            int targetPort) throws IOException {
        OutputStream upstreamOut = upstream.getOutputStream();
        InputStream upstreamIn = upstream.getInputStream();

        StringBuilder reqBuf = new StringBuilder();
        reqBuf.append(method).append(' ').append(path).append(' ').append(version).append("\r\n");
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            String k = entry.getKey();
            if ("host".equalsIgnoreCase(k)
                    || "connection".equalsIgnoreCase(k)
                    || "accept-encoding".equalsIgnoreCase(k)) {
                continue;
            }
            reqBuf.append(k).append(": ").append(entry.getValue()).append("\r\n");
        }
        reqBuf.append("Host: 127.0.0.1:").append(targetPort).append("\r\n");
        reqBuf.append("Connection: close\r\n");
        reqBuf.append("\r\n");

        upstreamOut.write(reqBuf.toString().getBytes(StandardCharsets.US_ASCII));
        if (bodyBytes.length > 0) {
            upstreamOut.write(bodyBytes);
        }
        upstreamOut.flush();

        HttpMessageHead respHead = readHttpHead(upstreamIn);
        if (respHead == null) {
            writeSimpleError(clientOut, 502, "Empty response from CDP backend");
            return;
        }
        byte[] respBody = readHttpBody(upstreamIn, respHead.headers);
        boolean isJsonEndpoint = path.equals("/json") || path.startsWith("/json/") || path.startsWith("/json?");
        if (isJsonEndpoint && respHead.startLine.contains(" 200") && respBody.length > 0) {
            String bodyStr = new String(respBody, StandardCharsets.UTF_8);
            String rewritten = CdpJsonUtil.rewriteWebSocketHost(bodyStr, "127.0.0.1:" + actualPort);
            respBody = rewritten.getBytes(StandardCharsets.UTF_8);
        }

        StringBuilder outHead = new StringBuilder();
        outHead.append(respHead.startLine).append("\r\n");
        for (Map.Entry<String, String> entry : respHead.headers.entrySet()) {
            String k = entry.getKey();
            if ("content-length".equalsIgnoreCase(k)
                    || "transfer-encoding".equalsIgnoreCase(k)
                    || "connection".equalsIgnoreCase(k)) {
                continue;
            }
            outHead.append(k).append(": ").append(entry.getValue()).append("\r\n");
        }
        outHead.append("Content-Length: ").append(respBody.length).append("\r\n");
        outHead.append("Connection: close\r\n");
        outHead.append("\r\n");

        clientOut.write(outHead.toString().getBytes(StandardCharsets.US_ASCII));
        if (respBody.length > 0) {
            clientOut.write(respBody);
        }
        clientOut.flush();
    }

    private static boolean matchesBrowserWsPath(String path) {
        if (path == null) {
            return false;
        }
        int q = path.indexOf('?');
        String clean = q >= 0 ? path.substring(0, q) : path;
        return "/devtools/browser".equals(clean) || "/devtools/browser/".equals(clean);
    }

    private static void pipeWithFlush(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[16 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
            out.flush();
        }
    }

    private static HttpMessageHead readHttpHead(InputStream in) throws IOException {
        String startLine = readHeaderLine(in);
        if (startLine == null || startLine.isEmpty()) {
            return null;
        }
        Map<String, String> headers = new LinkedHashMap<>();
        String line;
        while ((line = readHeaderLine(in)) != null && !line.isEmpty()) {
            int colon = line.indexOf(':');
            if (colon > 0) {
                String k = line.substring(0, colon).trim();
                String v = line.substring(colon + 1).trim();
                headers.put(k, v);
            }
        }
        return new HttpMessageHead(startLine, headers);
    }

    private static void writeHttpHead(OutputStream out, HttpMessageHead head) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append(head.startLine).append("\r\n");
        for (Map.Entry<String, String> entry : head.headers.entrySet()) {
            sb.append(entry.getKey()).append(": ").append(entry.getValue()).append("\r\n");
        }
        sb.append("\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    private static byte[] readHttpBody(InputStream in, Map<String, String> headers) throws IOException {
        String te = getHeaderIgnoreCase(headers, "transfer-encoding");
        if (te != null && te.toLowerCase(Locale.US).contains("chunked")) {
            return readChunkedBody(in);
        }
        int contentLen = parseContentLength(headers);
        if (contentLen == 0) {
            return new byte[0];
        }
        if (contentLen > 0) {
            byte[] buf = new byte[contentLen];
            int read = IoUtil.readFully(in, buf);
            if (read == contentLen) {
                return buf;
            }
            byte[] trimmed = new byte[read];
            System.arraycopy(buf, 0, trimmed, 0, read);
            return trimmed;
        }
        return IoUtil.readAllBytes(in);
    }

    private static byte[] readChunkedBody(InputStream in) throws IOException {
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
            int chunkLen = Integer.parseInt(hex, 16);
            if (chunkLen == 0) {
                String trailer;
                while ((trailer = readHeaderLine(in)) != null && !trailer.isEmpty()) {
                    // consume trailers
                }
                break;
            }
            byte[] chunk = new byte[chunkLen];
            int read = IoUtil.readFully(in, chunk);
            if (read < chunkLen) {
                throw new EOFException("Truncated chunk");
            }
            out.write(chunk);
            readHeaderLine(in); // trailing CRLF
        }
        return out.toByteArray();
    }

    private static int parseContentLength(Map<String, String> headers) {
        String v = getHeaderIgnoreCase(headers, "content-length");
        if (v == null || v.isEmpty()) {
            return -1;
        }
        try {
            return Integer.parseInt(v.trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static String getHeaderIgnoreCase(Map<String, String> headers, String key) {
        if (headers == null) {
            return null;
        }
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (key.equalsIgnoreCase(entry.getKey())) {
                return entry.getValue();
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

    private static void writeSimpleError(OutputStream out, int status, String msg) throws IOException {
        byte[] body = msg.getBytes(StandardCharsets.UTF_8);
        String reason = status == 400 ? "Bad Request" : (status == 413 ? "Payload Too Large" : "Bad Gateway");
        String head = "HTTP/1.1 " + status + " " + reason + "\r\n"
                + "Content-Type: text/plain; charset=utf-8\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }
}
