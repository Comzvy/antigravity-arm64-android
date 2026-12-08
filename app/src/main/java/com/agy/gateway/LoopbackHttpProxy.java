package com.agy.gateway;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Pure-Java loopback HTTP forward and {@code CONNECT} tunnel proxy using Android's
 * native {@link InetAddress#getByName(String)} DNS resolver.
 *
 * <p>Deliberately free of {@code android.*} imports so JVM unit tests run directly
 * without the Android runtime.
 */
public final class LoopbackHttpProxy {

    private static final int CONNECT_TIMEOUT_MS = 15_000;
    private static final int HTTP_READ_TIMEOUT_MS = 30_000;
    private static final int RELAY_BUFFER_SIZE = 16_384;
    private static final long ACTIVITY_NOTIFY_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(5L);

    private static final byte[] RESP_200_ESTABLISHED =
            "HTTP/1.1 200 Connection Established\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] RESP_400_BAD_REQUEST =
            "HTTP/1.1 400 Bad Request\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] RESP_403_FORBIDDEN =
            "HTTP/1.1 403 Forbidden\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] RESP_502_BAD_GATEWAY =
            "HTTP/1.1 502 Bad Gateway\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII);

    private static final Set<String> HOP_BY_HOP_HEADERS;
    static {
        Set<String> s = new HashSet<>();
        s.add("connection");
        s.add("keep-alive");
        s.add("proxy-authenticate");
        s.add("proxy-authorization");
        s.add("proxy-connection");
        s.add("te");
        s.add("trailer");
        s.add("transfer-encoding");
        s.add("upgrade");
        HOP_BY_HOP_HEADERS = Collections.unmodifiableSet(s);
    }

    private LoopbackHttpProxy() {
    }

    private static final class ParsedTarget {
        final String host;
        final int port;
        final String originTarget;

        ParsedTarget(String host, int port, String originTarget) {
            this.host = host;
            this.port = port;
            this.originTarget = originTarget;
        }
    }

    static final class ForbiddenTargetException extends IOException {
        ForbiddenTargetException(String message) {
            super(message);
        }
    }

    /** Testable socket connection hook used by {@link #connectUpstream}. */
    interface SocketConnector {
        Socket connect(InetAddress addr, int port, int connectTimeoutMs, int readTimeoutMs) throws IOException;
    }

    private static final SocketConnector DEFAULT_SOCKET_CONNECTOR = new SocketConnector() {
        @Override
        public Socket connect(InetAddress addr, int port, int connectTimeoutMs, int readTimeoutMs)
                throws IOException {
            Socket sock = new Socket();
            try {
                sock.connect(new InetSocketAddress(addr, port), connectTimeoutMs);
                if (readTimeoutMs > 0) {
                    sock.setSoTimeout(readTimeoutMs);
                }
                return sock;
            } catch (IOException e) {
                closeQuietly(sock);
                throw e;
            } catch (RuntimeException e) {
                closeQuietly(sock);
                throw new IOException("upstream connect failed: " + e.getMessage(), e);
            }
        }
    };

    /**
     * Handles an HTTP {@code CONNECT host:port} tunnel request.
     * Production traffic always blocks loopback, unspecified, link-local, and private IP targets.
     */
    public static void handleConnect(String target,
                                     Map<String, String> headers,
                                     Socket clientSocket,
                                     InputStream clientIn,
                                     OutputStream clientOut,
                                     int selfGatewayPort,
                                     ExecutorService executor) {
        handleConnect(target, headers, clientSocket, clientIn, clientOut, selfGatewayPort, executor, false, null);
    }

    /**
     * Handles an HTTP {@code CONNECT host:port} tunnel request with an optional
     * throttled callback invoked whenever tunnel payload bytes actively flow.
     */
    public static void handleConnect(String target,
                                     Map<String, String> headers,
                                     Socket clientSocket,
                                     InputStream clientIn,
                                     OutputStream clientOut,
                                     int selfGatewayPort,
                                     ExecutorService executor,
                                     Runnable onTrafficActivity) {
        handleConnect(target, headers, clientSocket, clientIn, clientOut, selfGatewayPort, executor, false,
                onTrafficActivity);
    }

    /** Package-private overload allowing loopback targets strictly in unit tests. */
    static void handleConnect(String target,
                              Map<String, String> headers,
                              Socket clientSocket,
                              InputStream clientIn,
                              OutputStream clientOut,
                              int selfGatewayPort,
                              ExecutorService executor,
                              boolean allowPrivateTargetsForTest) {
        handleConnect(target, headers, clientSocket, clientIn, clientOut, selfGatewayPort, executor,
                allowPrivateTargetsForTest, null);
    }

    static void handleConnect(String target,
                              Map<String, String> headers,
                              Socket clientSocket,
                              InputStream clientIn,
                              OutputStream clientOut,
                              int selfGatewayPort,
                              ExecutorService executor,
                              boolean allowPrivateTargetsForTest,
                              final Runnable onTrafficActivity) {
        ParsedTarget parsed = parseConnectTarget(target);
        if (parsed == null) {
            writeBytesQuietly(clientOut, RESP_400_BAD_REQUEST);
            return;
        }
        if (isSelfLoop(parsed.host, parsed.port, selfGatewayPort)) {
            writeBytesQuietly(clientOut, RESP_403_FORBIDDEN);
            return;
        }
        if (!allowPrivateTargetsForTest && isBlockedHostname(parsed.host)) {
            writeBytesQuietly(clientOut, RESP_403_FORBIDDEN);
            return;
        }

        InetAddress[] resolvedAddrs;
        try {
            resolvedAddrs = resolveAndValidateTargets(parsed.host, allowPrivateTargetsForTest);
        } catch (ForbiddenTargetException e) {
            writeBytesQuietly(clientOut, RESP_403_FORBIDDEN);
            return;
        } catch (IOException e) {
            writeBytesQuietly(clientOut, RESP_502_BAD_GATEWAY);
            return;
        }

        Socket upstream = null;
        try {
            upstream = connectUpstream(resolvedAddrs, parsed.port, 0, allowPrivateTargetsForTest);
        } catch (ForbiddenTargetException e) {
            closeQuietly(upstream);
            writeBytesQuietly(clientOut, RESP_403_FORBIDDEN);
            return;
        } catch (IOException e) {
            closeQuietly(upstream);
            writeBytesQuietly(clientOut, RESP_502_BAD_GATEWAY);
            return;
        }

        boolean established = false;
        final CountDownLatch startGate = new CountDownLatch(1);
        final AtomicBoolean startAborted = new AtomicBoolean(false);
        final AtomicBoolean ranInline = new AtomicBoolean(false);
        final Thread callerThread = Thread.currentThread();
        try {
            if (clientOut == null || clientIn == null) {
                return;
            }
            configureTunnelSockets(clientSocket, upstream);

            final Socket finalUpstream = upstream;
            final InputStream upstreamIn = upstream.getInputStream();
            final OutputStream upstreamOut = upstream.getOutputStream();

            Future<?> clientToUpstreamFuture = null;
            Thread fallbackThread = null;
            final Runnable c2uTask = new Runnable() {
                @Override
                public void run() {
                    if (Thread.currentThread() == callerThread) {
                        // A bidirectional CONNECT tunnel requires a distinct thread for client->upstream;
                        // running inline (direct executor / CallerRunsPolicy) before 200 would deadlock.
                        ranInline.set(true);
                        return;
                    }
                    try {
                        startGate.await();
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    if (startAborted.get()) {
                        return;
                    }
                    pumpStream(clientIn, upstreamOut, finalUpstream, clientSocket, onTrafficActivity);
                }
            };

            if (executor != null) {
                try {
                    clientToUpstreamFuture = executor.submit(new Callable<Void>() {
                        @Override
                        public Void call() {
                            c2uTask.run();
                            return null;
                        }
                    });
                } catch (RuntimeException rejected) {
                    writeBytesQuietly(clientOut, RESP_502_BAD_GATEWAY);
                    return;
                }
                if (ranInline.get()) {
                    writeBytesQuietly(clientOut, RESP_502_BAD_GATEWAY);
                    return;
                }
            } else {
                fallbackThread = new Thread(c2uTask, "LoopbackHttpProxy-C2U");
                fallbackThread.setDaemon(true);
                fallbackThread.start();
            }

            established = true;
            clientOut.write(RESP_200_ESTABLISHED);
            clientOut.flush();
            startGate.countDown();

            // Pump upstream -> client on current thread.
            pumpStream(upstreamIn, clientOut, clientSocket, finalUpstream, onTrafficActivity);

            // Wait for client -> upstream direction before closing sockets in finally.
            if (clientToUpstreamFuture != null) {
                try {
                    clientToUpstreamFuture.get();
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                } catch (Exception ignored) {
                }
            } else if (fallbackThread != null) {
                try {
                    fallbackThread.join();
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }
        } catch (IOException ignored) {
            if (!established) {
                writeBytesQuietly(clientOut, RESP_502_BAD_GATEWAY);
            }
        } finally {
            if (startGate.getCount() > 0) {
                startAborted.set(true);
                startGate.countDown();
            }
            closeQuietly(upstream);
            closeQuietly(clientSocket);
        }
    }

    /**
     * Handles an absolute-form plain {@code http://host[:port]/path} forward proxy request.
     * Production traffic always blocks loopback, unspecified, link-local, and private IP targets.
     */
    public static void handleHttpForward(String method,
                                         String urlStr,
                                         Map<String, String> headers,
                                         byte[] bodyBytes,
                                         OutputStream clientOut,
                                         int selfGatewayPort) {
        handleHttpForward(method, urlStr, headers, bodyBytes, clientOut, selfGatewayPort, false);
    }

    /** Package-private overload allowing loopback targets strictly in unit tests. */
    static void handleHttpForward(String method,
                                  String urlStr,
                                  Map<String, String> headers,
                                  byte[] bodyBytes,
                                  OutputStream clientOut,
                                  int selfGatewayPort,
                                  boolean allowPrivateTargetsForTest) {
        if (!isValidToken(method)) {
            writeBytesQuietly(clientOut, RESP_400_BAD_REQUEST);
            return;
        }
        ParsedTarget parsed = parseHttpUrl(urlStr);
        if (parsed == null) {
            writeBytesQuietly(clientOut, RESP_400_BAD_REQUEST);
            return;
        }
        if (isSelfLoop(parsed.host, parsed.port, selfGatewayPort)) {
            writeBytesQuietly(clientOut, RESP_403_FORBIDDEN);
            return;
        }
        if (!allowPrivateTargetsForTest && isBlockedHostname(parsed.host)) {
            writeBytesQuietly(clientOut, RESP_403_FORBIDDEN);
            return;
        }

        InetAddress[] resolvedAddrs;
        try {
            resolvedAddrs = resolveAndValidateTargets(parsed.host, allowPrivateTargetsForTest);
        } catch (ForbiddenTargetException e) {
            writeBytesQuietly(clientOut, RESP_403_FORBIDDEN);
            return;
        } catch (IOException e) {
            writeBytesQuietly(clientOut, RESP_502_BAD_GATEWAY);
            return;
        }

        Socket upstream = null;
        try {
            upstream = connectUpstream(resolvedAddrs, parsed.port, HTTP_READ_TIMEOUT_MS, allowPrivateTargetsForTest);
        } catch (ForbiddenTargetException e) {
            closeQuietly(upstream);
            writeBytesQuietly(clientOut, RESP_403_FORBIDDEN);
            return;
        } catch (IOException e) {
            closeQuietly(upstream);
            writeBytesQuietly(clientOut, RESP_502_BAD_GATEWAY);
            return;
        }

        boolean sentAnyBytes = false;
        try {
            OutputStream upstreamOut = upstream.getOutputStream();
            InputStream upstreamIn = upstream.getInputStream();

            byte[] requestHead = buildForwardRequestHead(method, parsed, headers, bodyBytes);
            upstreamOut.write(requestHead);
            if (bodyBytes != null && bodyBytes.length > 0) {
                upstreamOut.write(bodyBytes);
            }
            upstreamOut.flush();

            byte[] buf = new byte[RELAY_BUFFER_SIZE];
            int n;
            while ((n = upstreamIn.read(buf)) != -1) {
                if (clientOut != null) {
                    clientOut.write(buf, 0, n);
                    sentAnyBytes = true;
                }
            }
            if (clientOut != null) {
                clientOut.flush();
            }
        } catch (IOException e) {
            if (!sentAnyBytes) {
                writeBytesQuietly(clientOut, RESP_502_BAD_GATEWAY);
            }
        } finally {
            closeQuietly(upstream);
        }
    }

    static void configureTunnelSockets(Socket clientSocket, Socket upstream) throws IOException {
        if (clientSocket != null) {
            clientSocket.setSoTimeout(0);
            try {
                clientSocket.setTcpNoDelay(true);
            } catch (IOException ignored) {
            }
            try {
                clientSocket.setKeepAlive(true);
            } catch (IOException ignored) {
            }
        }
        if (upstream != null) {
            upstream.setSoTimeout(0);
            try {
                upstream.setTcpNoDelay(true);
            } catch (IOException ignored) {
            }
            com.agy.net.TcpKeepAlive.configure(upstream);
        }
    }

    static void validateResolvedAddresses(InetAddress[] addrs, boolean allowPrivateTargetsForTest)
            throws IOException {
        if (addrs == null || addrs.length == 0) {
            throw new IOException("No addresses resolved for host");
        }
        for (InetAddress addr : addrs) {
            if (addr == null) {
                throw new ForbiddenTargetException("Null resolved address");
            }
            if (!allowPrivateTargetsForTest && isBlockedAddress(addr)) {
                throw new ForbiddenTargetException("Blocked private/loopback target");
            }
        }
    }

    /**
     * Interleaves IPv6 and IPv4 addresses starting from the OS-preferred first address family
     * (RFC 8305-style dual-stack fallback) while deduplicating identical addresses.
     */
    static InetAddress[] orderDualStackAddresses(InetAddress[] addrs) {
        if (addrs == null || addrs.length <= 1) {
            return addrs;
        }
        Set<InetAddress> seen = new LinkedHashSet<>();
        List<InetAddress> primary = new ArrayList<>();
        List<InetAddress> secondary = new ArrayList<>();
        boolean firstIsV6 = addrs[0] instanceof Inet6Address;
        for (InetAddress addr : addrs) {
            if (addr == null || !seen.add(addr)) {
                continue;
            }
            if ((addr instanceof Inet6Address) == firstIsV6) {
                primary.add(addr);
            } else {
                secondary.add(addr);
            }
        }
        List<InetAddress> ordered = new ArrayList<>(primary.size() + secondary.size());
        int pi = 0;
        int si = 0;
        while (pi < primary.size() || si < secondary.size()) {
            if (pi < primary.size()) {
                ordered.add(primary.get(pi++));
            }
            if (si < secondary.size()) {
                ordered.add(secondary.get(si++));
            }
        }
        return ordered.toArray(new InetAddress[ordered.size()]);
    }

    private static InetAddress[] resolveAndValidateTargets(String host, boolean allowPrivateTargetsForTest)
            throws IOException {
        InetAddress[] addrs = InetAddress.getAllByName(host);
        validateResolvedAddresses(addrs, allowPrivateTargetsForTest);
        return orderDualStackAddresses(addrs);
    }

    static Socket connectUpstream(InetAddress[] resolvedAddrs,
                                  int port,
                                  int readTimeoutMs,
                                  boolean allowPrivateTargetsForTest) throws IOException {
        return connectUpstream(resolvedAddrs, port, readTimeoutMs, allowPrivateTargetsForTest,
                DEFAULT_SOCKET_CONNECTOR);
    }

    static Socket connectUpstream(InetAddress[] resolvedAddrs,
                                  int port,
                                  int readTimeoutMs,
                                  boolean allowPrivateTargetsForTest,
                                  SocketConnector connector) throws IOException {
        validateResolvedAddresses(resolvedAddrs, allowPrivateTargetsForTest);
        InetAddress[] candidates = orderDualStackAddresses(resolvedAddrs);
        SocketConnector dialer = connector != null ? connector : DEFAULT_SOCKET_CONNECTOR;
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(CONNECT_TIMEOUT_MS);
        IOException lastErr = null;
        for (int i = 0; i < candidates.length; i++) {
            InetAddress addr = candidates[i];
            // Defense-in-depth: re-verify SSRF rules on every candidate before dialing.
            if (!allowPrivateTargetsForTest && isBlockedAddress(addr)) {
                throw new ForbiddenTargetException("Blocked private/loopback target");
            }
            int remainingAttempts = candidates.length - i;
            long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
            if (remainingMs <= 0L) {
                break;
            }
            int attemptTimeoutMs;
            if (remainingAttempts == 1) {
                attemptTimeoutMs = (int) Math.min(CONNECT_TIMEOUT_MS, Math.max(1L, remainingMs));
            } else {
                long fairShare = Math.max(1L, remainingMs / remainingAttempts);
                attemptTimeoutMs = (int) Math.min(Math.min(fairShare, 5_000L), remainingMs);
                if (attemptTimeoutMs < 1) {
                    attemptTimeoutMs = 1;
                }
            }
            try {
                Socket sock = dialer.connect(addr, port, attemptTimeoutMs, readTimeoutMs);
                if (sock != null) {
                    return sock;
                }
                lastErr = new IOException("upstream connector returned null socket");
            } catch (ForbiddenTargetException fte) {
                throw fte;
            } catch (IOException e) {
                lastErr = e;
            }
        }
        throw lastErr != null ? lastErr : new IOException("All upstream addresses failed");
    }

    private static void pumpStream(InputStream in,
                                   OutputStream out,
                                   Socket dstSocket,
                                   Socket srcSocket,
                                   Runnable onTrafficActivity) {
        byte[] buf = new byte[RELAY_BUFFER_SIZE];
        long lastActivityNotifyNanos = 0L;
        try {
            int n;
            while ((n = in.read(buf)) != -1) {
                if (n > 0 && onTrafficActivity != null) {
                    long now = System.nanoTime();
                    if (lastActivityNotifyNanos == 0L
                            || now - lastActivityNotifyNanos >= ACTIVITY_NOTIFY_INTERVAL_NANOS) {
                        lastActivityNotifyNanos = now;
                        try {
                            onTrafficActivity.run();
                        } catch (Throwable ignored) {
                        }
                    }
                }
                out.write(buf, 0, n);
                out.flush();
            }
            if (dstSocket != null && !dstSocket.isClosed()) {
                try {
                    dstSocket.shutdownOutput();
                } catch (IOException ignored) {
                }
            }
        } catch (IOException e) {
            // Unblock peer pump thread on abnormal socket error/reset.
            closeQuietly(srcSocket);
            closeQuietly(dstSocket);
        }
    }

    private static byte[] buildForwardRequestHead(String method,
                                                  ParsedTarget parsed,
                                                  Map<String, String> headers,
                                                  byte[] bodyBytes) {
        Set<String> connectionTokens = collectConnectionTokens(headers);
        StringBuilder sb = new StringBuilder();
        sb.append(method).append(' ').append(parsed.originTarget).append(" HTTP/1.1\r\n");

        boolean hasHost = false;
        boolean wroteContentLength = false;
        boolean hadChunked = false;

        if (headers != null) {
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                String rawName = entry.getKey();
                String rawVal = entry.getValue();
                if (rawName == null || rawVal == null) {
                    continue;
                }
                String name = rawName.trim();
                if (!isValidToken(name)) {
                    continue;
                }
                String val = sanitizeHeaderValue(rawVal);
                String lower = name.toLowerCase(Locale.US);
                if ("transfer-encoding".equals(lower)
                        && val.toLowerCase(Locale.US).contains("chunked")) {
                    hadChunked = true;
                }
                if (HOP_BY_HOP_HEADERS.contains(lower) || connectionTokens.contains(lower)) {
                    continue;
                }
                if ("host".equals(lower)) {
                    if (val.isEmpty()) {
                        continue;
                    }
                    hasHost = true;
                }
                if ("content-length".equals(lower)) {
                    if (bodyBytes != null && bodyBytes.length > 0) {
                        continue;
                    }
                    wroteContentLength = true;
                }
                sb.append(name).append(": ").append(val).append("\r\n");
            }
        }

        if (!hasHost) {
            sb.append("Host: ").append(formatHostHeader(parsed.host, parsed.port)).append("\r\n");
        }
        if (bodyBytes != null && bodyBytes.length > 0) {
            sb.append("Content-Length: ").append(bodyBytes.length).append("\r\n");
        } else if (hadChunked && !wroteContentLength) {
            sb.append("Content-Length: 0\r\n");
        }
        sb.append("Connection: close\r\n\r\n");
        return sb.toString().getBytes(StandardCharsets.ISO_8859_1);
    }

    private static Set<String> collectConnectionTokens(Map<String, String> headers) {
        if (headers == null || headers.isEmpty()) {
            return Collections.emptySet();
        }
        Set<String> tokens = null;
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            String k = entry.getKey();
            String v = entry.getValue();
            if (k != null && v != null && "connection".equalsIgnoreCase(k.trim())) {
                String[] parts = v.split(",");
                for (String p : parts) {
                    String tok = p.trim().toLowerCase(Locale.US);
                    if (!tok.isEmpty()) {
                        if (tokens == null) {
                            tokens = new HashSet<>();
                        }
                        tokens.add(tok);
                    }
                }
            }
        }
        return tokens != null ? tokens : Collections.<String>emptySet();
    }

    private static ParsedTarget parseConnectTarget(String target) {
        if (target == null || target.isEmpty() || hasControlOrWhitespace(target)) {
            return null;
        }
        return parseAuthority(target, false);
    }

    private static ParsedTarget parseHttpUrl(String urlStr) {
        if (urlStr == null || urlStr.length() < 8 || hasControlOrWhitespace(urlStr)) {
            return null;
        }
        if (!urlStr.regionMatches(true, 0, "http://", 0, 7)) {
            return null;
        }
        String rest = urlStr.substring(7);
        int delim = -1;
        for (int i = 0; i < rest.length(); i++) {
            char c = rest.charAt(i);
            if (c == '/' || c == '?' || c == '#') {
                delim = i;
                break;
            }
        }
        String authority = delim >= 0 ? rest.substring(0, delim) : rest;
        if (authority.indexOf('@') >= 0) {
            return null;
        }
        String originTarget;
        if (delim < 0 || rest.charAt(delim) == '#') {
            originTarget = "/";
        } else {
            int hashIdx = rest.indexOf('#', delim);
            String pathAndQuery = hashIdx >= 0 ? rest.substring(delim, hashIdx) : rest.substring(delim);
            originTarget = pathAndQuery.startsWith("/") ? pathAndQuery : "/" + pathAndQuery;
        }
        ParsedTarget auth = parseAuthority(authority, true);
        if (auth == null) {
            return null;
        }
        return new ParsedTarget(auth.host, auth.port, originTarget);
    }

    private static ParsedTarget parseAuthority(String authority, boolean allowDefaultPort80) {
        if (authority == null || authority.isEmpty() || hasControlOrWhitespace(authority)) {
            return null;
        }
        String host;
        int port;
        if (authority.startsWith("[")) {
            int closeIdx = authority.indexOf(']');
            if (closeIdx <= 1) {
                return null;
            }
            host = authority.substring(1, closeIdx);
            if (closeIdx == authority.length() - 1) {
                if (!allowDefaultPort80) {
                    return null;
                }
                port = 80;
            } else {
                if (authority.charAt(closeIdx + 1) != ':') {
                    return null;
                }
                port = parsePort(authority.substring(closeIdx + 2));
                if (port < 0) {
                    return null;
                }
            }
        } else {
            if (authority.indexOf('[') >= 0 || authority.indexOf(']') >= 0) {
                return null;
            }
            int firstColon = authority.indexOf(':');
            int lastColon = authority.lastIndexOf(':');
            if (firstColon < 0) {
                if (!allowDefaultPort80) {
                    return null;
                }
                host = authority;
                port = 80;
            } else if (firstColon == 0 || firstColon != lastColon) {
                return null;
            } else {
                host = authority.substring(0, firstColon);
                port = parsePort(authority.substring(firstColon + 1));
                if (port < 0) {
                    return null;
                }
            }
        }

        if (!isValidHost(host)) {
            return null;
        }
        return new ParsedTarget(host, port, null);
    }

    private static int parsePort(String portStr) {
        if (portStr == null || portStr.isEmpty() || portStr.length() > 5) {
            return -1;
        }
        for (int i = 0; i < portStr.length(); i++) {
            char c = portStr.charAt(i);
            if (c < '0' || c > '9') {
                return -1;
            }
        }
        int port = Integer.parseInt(portStr);
        return (port >= 1 && port <= 65535) ? port : -1;
    }

    private static boolean isValidHost(String host) {
        if (host == null || host.isEmpty() || hasControlOrWhitespace(host)) {
            return false;
        }
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            if (c == '/' || c == '\\' || c == '?' || c == '#' || c == '@' || c == '[' || c == ']') {
                return false;
            }
        }
        return true;
    }

    private static boolean hasControlOrWhitespace(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c <= 0x20 || c == 0x7f || Character.isWhitespace(c)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isValidToken(String s) {
        if (s == null || s.isEmpty()) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c <= 0x20 || c >= 0x7f || "()<>@,;:\\\"/[]?={}".indexOf(c) >= 0) {
                return false;
            }
        }
        return true;
    }

    private static String sanitizeHeaderValue(String val) {
        StringBuilder sb = new StringBuilder(val.length());
        for (int i = 0; i < val.length(); i++) {
            char c = val.charAt(i);
            if (c == '\r' || c == '\n' || c == '\0') {
                sb.append(' ');
            } else {
                sb.append(c);
            }
        }
        return sb.toString().trim();
    }

    private static String formatHostHeader(String host, int port) {
        String h = host.indexOf(':') >= 0 ? "[" + host + "]" : host;
        return port == 80 ? h : h + ":" + port;
    }

    static boolean isBlockedHostname(String host) {
        if (host == null) {
            return true;
        }
        String norm = host.trim().toLowerCase(Locale.US);
        if (norm.startsWith("[") && norm.endsWith("]") && norm.length() >= 2) {
            norm = norm.substring(1, norm.length() - 1);
        }
        while (norm.endsWith(".")) {
            norm = norm.substring(0, norm.length() - 1);
        }
        if (norm.isEmpty()) {
            return true;
        }
        // RFC 6874 IPv6 zone IDs only exist for non-global (link-local) scopes.
        if (norm.indexOf('%') >= 0) {
            return true;
        }
        return "localhost".equals(norm)
                || norm.endsWith(".localhost")
                || "0.0.0.0".equals(norm)
                || "::".equals(norm)
                || "::1".equals(norm)
                || "0:0:0:0:0:0:0:0".equals(norm)
                || "0:0:0:0:0:0:0:1".equals(norm);
    }

    static boolean isBlockedAddress(InetAddress addr) {
        if (addr == null) {
            return true;
        }
        if (addr.isAnyLocalAddress()
                || addr.isLoopbackAddress()
                || addr.isLinkLocalAddress()
                || addr.isSiteLocalAddress()
                || addr.isMulticastAddress()) {
            return true;
        }
        byte[] bytes = addr.getAddress();
        if (bytes == null) {
            return true;
        }
        if (bytes.length == 4) {
            return isBlockedIpv4(bytes[0] & 0xFF, bytes[1] & 0xFF, bytes[2] & 0xFF, bytes[3] & 0xFF);
        }
        if (bytes.length == 16) {
            int b0 = bytes[0] & 0xFF;
            int b1 = bytes[1] & 0xFF;
            // fc00::/7 Unique Local Addresses (fc00:: - fdff::)
            if ((b0 & 0xFE) == 0xFC) {
                return true;
            }
            // fe80::/10 link-local and fec0::/10 deprecated site-local
            if (b0 == 0xFE && ((b1 & 0xC0) == 0x80 || (b1 & 0xC0) == 0xC0)) {
                return true;
            }
            // ff00::/8 multicast
            if (b0 == 0xFF) {
                return true;
            }
            boolean zeroFirst10 = true;
            for (int i = 0; i < 10; i++) {
                if (bytes[i] != 0) {
                    zeroFirst10 = false;
                    break;
                }
            }
            if (zeroFirst10) {
                int b10 = bytes[10] & 0xFF;
                int b11 = bytes[11] & 0xFF;
                if (b10 == 0xFF && b11 == 0xFF) {
                    // ::ffff:0:0/96 IPv4-mapped IPv6
                    return isBlockedIpv4(bytes[12] & 0xFF, bytes[13] & 0xFF, bytes[14] & 0xFF, bytes[15] & 0xFF);
                }
                if (b10 == 0 && b11 == 0) {
                    int b12 = bytes[12] & 0xFF;
                    int b13 = bytes[13] & 0xFF;
                    int b14 = bytes[14] & 0xFF;
                    int b15 = bytes[15] & 0xFF;
                    if (b12 == 0 && b13 == 0 && b14 == 0 && (b15 == 0 || b15 == 1)) {
                        return true;
                    }
                    return isBlockedIpv4(b12, b13, b14, b15);
                }
            }
            // NAT64 well-known prefix 64:ff9b::/96
            if (b0 == 0x00 && b1 == 0x64 && (bytes[2] & 0xFF) == 0xFF && (bytes[3] & 0xFF) == 0x9B) {
                boolean zeroMid = true;
                for (int i = 4; i < 12; i++) {
                    if (bytes[i] != 0) {
                        zeroMid = false;
                        break;
                    }
                }
                if (zeroMid) {
                    return isBlockedIpv4(bytes[12] & 0xFF, bytes[13] & 0xFF, bytes[14] & 0xFF, bytes[15] & 0xFF);
                }
            }
            return false;
        }
        return true;
    }

    private static boolean isBlockedIpv4(int b0, int b1, int b2, int b3) {
        if (b0 == 0) return true;                           // 0.0.0.0/8 (unspecified)
        if (b0 == 10) return true;                          // 10.0.0.0/8 (RFC 1918)
        if (b0 == 127) return true;                         // 127.0.0.0/8 (loopback)
        if (b0 == 169 && b1 == 254) return true;            // 169.254.0.0/16 (link-local / metadata)
        if (b0 == 172 && b1 >= 16 && b1 <= 31) return true; // 172.16.0.0/12 (RFC 1918)
        if (b0 == 192 && b1 == 168) return true;            // 192.168.0.0/16 (RFC 1918)
        if (b0 >= 224) return true;                         // 224.0.0.0/4 multicast & 240.0.0.0/4 reserved
        return false;
    }

    private static boolean isSelfLoop(String host, int port, int selfGatewayPort) {
        if (selfGatewayPort <= 0 || port != selfGatewayPort || host == null) {
            return false;
        }
        String norm = host.trim().toLowerCase(Locale.US);
        if (norm.startsWith("[") && norm.endsWith("]") && norm.length() >= 2) {
            norm = norm.substring(1, norm.length() - 1);
        }
        return "127.0.0.1".equals(norm)
                || "localhost".equals(norm)
                || "::1".equals(norm)
                || "0:0:0:0:0:0:0:1".equals(norm)
                || "::ffff:127.0.0.1".equals(norm)
                || "0.0.0.0".equals(norm)
                || "::".equals(norm);
    }

    private static void writeBytesQuietly(OutputStream out, byte[] data) {
        if (out == null || data == null) {
            return;
        }
        try {
            out.write(data);
            out.flush();
        } catch (IOException ignored) {
        }
    }

    private static void closeQuietly(Socket sock) {
        if (sock == null) {
            return;
        }
        try {
            sock.close();
        } catch (IOException ignored) {
        }
    }
}
