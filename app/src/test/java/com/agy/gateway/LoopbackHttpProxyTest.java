package com.agy.gateway;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Pure-JVM unit & loopback socket test suite for {@link LoopbackHttpProxy}.
 */
public final class LoopbackHttpProxyTest {

    private static int passed = 0;

    private static void assertEq(String label, Object expected, Object actual) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(label + ": expected <" + expected + "> but got <" + actual + ">");
        }
        passed++;
    }

    private static void assertTrue(String label, boolean cond) {
        if (!cond) {
            throw new AssertionError(label + ": expected true");
        }
        passed++;
    }

    private static void assertFalse(String label, boolean cond) {
        if (cond) {
            throw new AssertionError(label + ": expected false");
        }
        passed++;
    }

    private static void assertStartsWith(String label, String prefix, String actual) {
        if (actual == null || !actual.startsWith(prefix)) {
            throw new AssertionError(label + ": expected prefix <" + prefix + "> but got <" + actual + ">");
        }
        passed++;
    }

    private static void testInvalidConnectTargetsReturn400() {
        String[] badTargets = {
                null,
                "",
                "   ",
                "example.com",
                ":443",
                "example.com:",
                "example.com:0",
                "example.com:65536",
                "example.com:abc",
                "example.com:+443",
                "example.com:-1",
                "[::1]",
                "[]:443",
                "[::1:443",
                "::1:443",
                "bad host:443",
                "bad\nhost:443",
                "example.com/path:443"
        };
        for (String target : badTargets) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            LoopbackHttpProxy.handleConnect(target, null, null, null, out, 45160, null);
            String resp = new String(out.toByteArray(), StandardCharsets.US_ASCII);
            assertEq("400 on bad CONNECT target <" + target + ">",
                    "HTTP/1.1 400 Bad Request\r\nConnection: close\r\n\r\n", resp);
        }
    }

    private static void testInvalidForwardUrlsReturn400() {
        String[] badUrls = {
                null,
                "",
                "/cloudcode/v1",
                "https://example.com/foo",
                "ftp://example.com/foo",
                "http://",
                "http:///path",
                "http://example.com:0/foo",
                "http://example.com:70000/foo",
                "http://example.com:bad/foo",
                "http://bad host/foo",
                "http://[::1/foo",
                "http://user@example.com/foo"
        };
        for (String url : badUrls) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            LoopbackHttpProxy.handleHttpForward("GET", url, null, null, out, 45160);
            String resp = new String(out.toByteArray(), StandardCharsets.US_ASCII);
            assertEq("400 on bad HTTP URL <" + url + ">",
                    "HTTP/1.1 400 Bad Request\r\nConnection: close\r\n\r\n", resp);
        }
    }

    private static void testSelfLoopPreventionReturns403() {
        int selfPort = 45160;
        String[] connectLoops = {
                "127.0.0.1:45160",
                "localhost:45160",
                "LOCALHOST:45160",
                "[::1]:45160",
                "0.0.0.0:45160"
        };
        for (String target : connectLoops) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            LoopbackHttpProxy.handleConnect(target, null, null, null, out, selfPort, null);
            String resp = new String(out.toByteArray(), StandardCharsets.US_ASCII);
            assertEq("403 on CONNECT self-loop <" + target + ">",
                    "HTTP/1.1 403 Forbidden\r\nConnection: close\r\n\r\n", resp);
        }

        String[] forwardLoops = {
                "http://127.0.0.1:45160/gateway/status",
                "http://localhost:45160/v1/models",
                "http://[::1]:45160/cloudcode",
                "http://0.0.0.0:45160/test"
        };
        for (String url : forwardLoops) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            LoopbackHttpProxy.handleHttpForward("GET", url, null, null, out, selfPort);
            String resp = new String(out.toByteArray(), StandardCharsets.US_ASCII);
            assertEq("403 on HTTP self-loop <" + url + ">",
                    "HTTP/1.1 403 Forbidden\r\nConnection: close\r\n\r\n", resp);
        }
    }

    private static void testPrivateAndLoopbackSsrfBlocked403() throws Exception {
        String[] blockedConnectTargets = {
                "127.0.0.1:45170",
                "127.0.0.2:80",
                "127.255.255.254:8080",
                "localhost:45157",
                "LOCALHOST.:45170",
                "sub.localhost:80",
                "[::1]:45157",
                "[0:0:0:0:0:0:0:1]:45170",
                "0.0.0.0:80",
                "[::]:80",
                "10.0.0.1:80",
                "10.255.255.1:443",
                "172.16.0.1:80",
                "172.31.255.254:443",
                "192.168.1.1:80",
                "169.254.169.254:80",
                "[fc00::1]:443",
                "[fd12:3456::1]:80",
                "[fe80::1]:80",
                "[fe80::1%eth0]:80",
                "[::ffff:127.0.0.1]:45170",
                "[::ffff:10.0.0.1]:80",
                "[::ffff:169.254.169.254]:80"
        };
        for (String target : blockedConnectTargets) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            LoopbackHttpProxy.handleConnect(target, null, null, null, out, 45160, null);
            String resp = new String(out.toByteArray(), StandardCharsets.US_ASCII);
            assertEq("403 on CONNECT SSRF target <" + target + ">",
                    "HTTP/1.1 403 Forbidden\r\nConnection: close\r\n\r\n", resp);
        }

        String[] blockedForwardUrls = {
                "http://127.0.0.1:45170/json/version",
                "http://localhost:45157/",
                "http://10.0.0.1:80/admin",
                "http://172.16.0.5:8080/",
                "http://192.168.0.1/",
                "http://169.254.169.254/latest/meta-data/",
                "http://[::1]:45157/",
                "http://[fc00::1]:80/",
                "http://[fe80::1]:80/",
                "http://[::ffff:127.0.0.1]:45170/json"
        };
        for (String url : blockedForwardUrls) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            LoopbackHttpProxy.handleHttpForward("GET", url, null, null, out, 45160);
            String resp = new String(out.toByteArray(), StandardCharsets.US_ASCII);
            assertEq("403 on HTTP SSRF url <" + url + ">",
                    "HTTP/1.1 403 Forbidden\r\nConnection: close\r\n\r\n", resp);
        }

        // Verify public internet IPs are NOT blocked
        String[] allowedPublicIps = {
                "8.8.8.8",
                "1.1.1.1",
                "142.250.190.46",
                "172.15.255.255",
                "172.32.0.1",
                "192.167.255.255",
                "192.169.0.1",
                "2606:4700:4700::1111"
        };
        for (String ip : allowedPublicIps) {
            InetAddress addr = InetAddress.getByName(ip);
            assertFalse("public IP allowed <" + ip + ">", LoopbackHttpProxy.isBlockedAddress(addr));
        }

        // Verify IPv6 ULA & NAT64-mapped private addresses are blocked
        assertTrue("ULA fc00::1 blocked", LoopbackHttpProxy.isBlockedAddress(InetAddress.getByName("fc00::1")));
        assertTrue("ULA fdff::1 blocked", LoopbackHttpProxy.isBlockedAddress(InetAddress.getByName("fdff::1")));
        assertTrue("NAT64 127.0.0.1 blocked", LoopbackHttpProxy.isBlockedAddress(InetAddress.getByName("64:ff9b::7f00:1")));
        assertFalse("NAT64 8.8.8.8 allowed", LoopbackHttpProxy.isBlockedAddress(InetAddress.getByName("64:ff9b::808:808")));
    }

    private static void testConnectBadGateway502() throws Exception {
        int closedPort;
        try (ServerSocket tmp = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            closedPort = tmp.getLocalPort();
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        LoopbackHttpProxy.handleConnect("127.0.0.1:" + closedPort, null, null, null, out, 45160, null, true);
        String resp = new String(out.toByteArray(), StandardCharsets.US_ASCII);
        assertEq("502 on refused CONNECT upstream",
                "HTTP/1.1 502 Bad Gateway\r\nConnection: close\r\n\r\n", resp);

        ByteArrayOutputStream fwdOut = new ByteArrayOutputStream();
        LoopbackHttpProxy.handleHttpForward(
                "GET", "http://127.0.0.1:" + closedPort + "/test", null, null, fwdOut, 45160, true);
        String fwdResp = new String(fwdOut.toByteArray(), StandardCharsets.US_ASCII);
        assertEq("502 on refused HTTP forward upstream",
                "HTTP/1.1 502 Bad Gateway\r\nConnection: close\r\n\r\n", fwdResp);
    }

    private static void testConnectTunnelRoundTrip() throws Exception {
        ExecutorService executor = Executors.newCachedThreadPool();
        try (ServerSocket upstreamServer = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"));
             ServerSocket proxyServer = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {

            final int upstreamPort = upstreamServer.getLocalPort();
            final int proxyPort = proxyServer.getLocalPort();

            final AtomicReference<byte[]> upstreamReceived = new AtomicReference<>();
            final CountDownLatch upstreamDone = new CountDownLatch(1);

            Future<?> upstreamTask = executor.submit(() -> {
                try (Socket s = upstreamServer.accept();
                     InputStream in = s.getInputStream();
                     OutputStream out = s.getOutputStream()) {
                    // Server-speaks-first greeting, then reads until client half-close EOF, then echoes transformed reply
                    out.write("HELLO-UPSTREAM\n".getBytes(StandardCharsets.UTF_8));
                    out.flush();

                    ByteArrayOutputStream baos = new ByteArrayOutputStream();
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        baos.write(buf, 0, n);
                    }
                    byte[] req = baos.toByteArray();
                    upstreamReceived.set(req);

                    out.write("ECHO:".getBytes(StandardCharsets.UTF_8));
                    out.write(req);
                    out.flush();
                    s.shutdownOutput();
                } catch (Exception e) {
                    throw new RuntimeException(e);
                } finally {
                    upstreamDone.countDown();
                }
            });

            Future<?> proxyTask = executor.submit(() -> {
                try (Socket client = proxyServer.accept();
                     InputStream in = client.getInputStream();
                     OutputStream out = client.getOutputStream()) {
                    String reqLine = readLineAscii(in);
                    Map<String, String> headers = new LinkedHashMap<>();
                    String line;
                    while ((line = readLineAscii(in)) != null && !line.isEmpty()) {
                        int c = line.indexOf(':');
                        if (c > 0) {
                            headers.put(line.substring(0, c).trim(), line.substring(c + 1).trim());
                        }
                    }
                    String[] parts = reqLine.split(" ");
                    assertEq("CONNECT method", "CONNECT", parts[0]);
                    LoopbackHttpProxy.handleConnect(parts[1], headers, client, in, out, proxyPort, executor, true);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });

            try (Socket client = new Socket()) {
                client.connect(new InetSocketAddress("127.0.0.1", proxyPort), 5000);
                client.setSoTimeout(5000);
                OutputStream cOut = client.getOutputStream();
                InputStream cIn = client.getInputStream();

                String connectReq = "CONNECT 127.0.0.1:" + upstreamPort + " HTTP/1.1\r\n"
                        + "Host: 127.0.0.1:" + upstreamPort + "\r\n"
                        + "Proxy-Connection: keep-alive\r\n\r\n";
                cOut.write(connectReq.getBytes(StandardCharsets.US_ASCII));
                cOut.flush();

                String statusLine = readLineAscii(cIn);
                assertEq("CONNECT 200 status", "HTTP/1.1 200 Connection Established", statusLine);
                String blank = readLineAscii(cIn);
                assertEq("CONNECT blank terminator", "", blank);

                String greeting = readLineAscii(cIn);
                assertEq("upstream greeting over tunnel", "HELLO-UPSTREAM", greeting);

                byte[] payload = new byte[12000];
                for (int i = 0; i < payload.length; i++) {
                    payload[i] = (byte) (i * 31 + 7);
                }
                cOut.write(payload);
                cOut.flush();
                client.shutdownOutput();

                ByteArrayOutputStream respBuf = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = cIn.read(buf)) != -1) {
                    respBuf.write(buf, 0, n);
                }
                byte[] allResp = respBuf.toByteArray();
                byte[] expectedPrefix = "ECHO:".getBytes(StandardCharsets.UTF_8);
                assertEq("tunneled response length", expectedPrefix.length + payload.length, allResp.length);
                assertTrue("tunneled prefix matches",
                        Arrays.equals(expectedPrefix, Arrays.copyOfRange(allResp, 0, expectedPrefix.length)));
                assertTrue("tunneled binary payload matches",
                        Arrays.equals(payload, Arrays.copyOfRange(allResp, expectedPrefix.length, allResp.length)));
            }

            assertTrue("upstream finished", upstreamDone.await(5, TimeUnit.SECONDS));
            upstreamTask.get(5, TimeUnit.SECONDS);
            proxyTask.get(5, TimeUnit.SECONDS);
            assertTrue("upstream received bytes", upstreamReceived.get() != null);
        } finally {
            executor.shutdownNow();
        }
    }

    private static void testHttpForwardProxy() throws Exception {
        ExecutorService executor = Executors.newCachedThreadPool();
        try (ServerSocket upstreamServer = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            final int upstreamPort = upstreamServer.getLocalPort();
            final AtomicReference<String> rawCapturedRequest = new AtomicReference<>();

            Future<?> upstreamTask = executor.submit(() -> {
                try (Socket s = upstreamServer.accept();
                     InputStream in = s.getInputStream();
                     OutputStream out = s.getOutputStream()) {
                    s.setSoTimeout(5000);
                    StringBuilder head = new StringBuilder();
                    int contentLen = 0;
                    String line;
                    while ((line = readLineAscii(in)) != null && !line.isEmpty()) {
                        head.append(line).append("\r\n");
                        if (line.toLowerCase().startsWith("content-length:")) {
                            contentLen = Integer.parseInt(line.substring(15).trim());
                        }
                    }
                    head.append("\r\n");
                    byte[] body = new byte[contentLen];
                    int read = 0;
                    while (read < contentLen) {
                        int r = in.read(body, read, contentLen - read);
                        if (r == -1) break;
                        read += r;
                    }
                    rawCapturedRequest.set(head.toString() + new String(body, StandardCharsets.UTF_8));

                    byte[] respBody = "hello proxy".getBytes(StandardCharsets.UTF_8);
                    String resp = "HTTP/1.1 201 Created\r\n"
                            + "X-Upstream: yes\r\n"
                            + "Content-Length: " + respBody.length + "\r\n"
                            + "Connection: close\r\n\r\n";
                    out.write(resp.getBytes(StandardCharsets.US_ASCII));
                    out.write(respBody);
                    out.flush();
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });

            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("Proxy-Connection", "keep-alive");
            headers.put("Proxy-Authorization", "Basic dXNlcjpwYXNz");
            headers.put("Connection", "keep-alive, X-Custom-Hop");
            headers.put("X-Custom-Hop", "drop-me");
            headers.put("Transfer-Encoding", "chunked");
            headers.put("Content-Type", "application/json");
            headers.put("X-Trace-Id", "trace-42");

            byte[] reqBody = "{\"hello\":\"world\"}".getBytes(StandardCharsets.UTF_8);
            ByteArrayOutputStream clientOut = new ByteArrayOutputStream();
            LoopbackHttpProxy.handleHttpForward(
                    "POST",
                    "http://127.0.0.1:" + upstreamPort + "/items/create?dry=1#ignored",
                    headers,
                    reqBody,
                    clientOut,
                    45160,
                    true);

            upstreamTask.get(5, TimeUnit.SECONDS);

            String captured = rawCapturedRequest.get();
            assertStartsWith("origin-form request line", "POST /items/create?dry=1 HTTP/1.1\r\n", captured);
            assertTrue("synthesized Host header", captured.contains("Host: 127.0.0.1:" + upstreamPort + "\r\n"));
            assertTrue("forced Connection: close", captured.contains("Connection: close\r\n"));
            assertTrue("Content-Length matches body", captured.contains("Content-Length: " + reqBody.length + "\r\n"));
            assertTrue("preserved custom header", captured.contains("X-Trace-Id: trace-42\r\n"));
            assertFalse("stripped Proxy-Connection", captured.contains("Proxy-Connection"));
            assertFalse("stripped Proxy-Authorization", captured.contains("Proxy-Authorization"));
            assertFalse("stripped X-Custom-Hop", captured.contains("X-Custom-Hop"));
            assertFalse("stripped Transfer-Encoding", captured.contains("Transfer-Encoding"));
            assertTrue("forwarded body matches", captured.endsWith("\r\n\r\n{\"hello\":\"world\"}"));

            String respStr = new String(clientOut.toByteArray(), StandardCharsets.UTF_8);
            assertStartsWith("forwarded HTTP response status", "HTTP/1.1 201 Created\r\n", respStr);
            assertTrue("forwarded response header", respStr.contains("X-Upstream: yes\r\n"));
            assertTrue("forwarded response body", respStr.endsWith("\r\n\r\nhello proxy"));
        } finally {
            executor.shutdownNow();
        }
    }

    private static String readLineAscii(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\r') {
                continue;
            }
            if (b == '\n') {
                break;
            }
            baos.write(b);
        }
        if (b == -1 && baos.size() == 0) {
            return null;
        }
        return new String(baos.toByteArray(), StandardCharsets.US_ASCII);
    }

    private static void testTcpKeepAliveAndConnectTunnelSocketTuning() throws Exception {
        assertFalse("TcpKeepAlive.configure(null) returns false",
                com.agy.net.TcpKeepAlive.configure(null));
        try (Socket unconnected = new Socket()) {
            com.agy.net.TcpKeepAlive.configure(unconnected);
            assertTrue("unconnected socket SO_KEEPALIVE enabled", unconnected.getKeepAlive());
        }

        final java.util.List<String> sockOpts = new java.util.ArrayList<>();
        boolean linuxOk = com.agy.net.TcpKeepAlive.applyLinuxOptions(
                new com.agy.net.TcpKeepAlive.IntSockOptSetter() {
                    @Override
                    public void set(int level, int option, int value) {
                        sockOpts.add(level + ":" + option + "=" + value);
                    }
                });
        assertTrue("TcpKeepAlive.applyLinuxOptions succeeded", linuxOk);
        assertEq("4 Linux TCP options applied", 4, sockOpts.size());
        assertEq("opt[0] TCP_KEEPIDLE", "6:4=30", sockOpts.get(0));
        assertEq("opt[1] TCP_KEEPINTVL", "6:5=10", sockOpts.get(1));
        assertEq("opt[2] TCP_KEEPCNT", "6:6=3", sockOpts.get(2));
        assertEq("opt[3] TCP_USER_TIMEOUT", "6:18=60000", sockOpts.get(3));

        boolean userTimeoutErrOk = com.agy.net.TcpKeepAlive.applyLinuxOptions(
                new com.agy.net.TcpKeepAlive.IntSockOptSetter() {
                    @Override
                    public void set(int level, int option, int value) throws Exception {
                        if (option == 18) throw new IOException("ENOPROTOOPT");
                    }
                });
        assertTrue("TCP_USER_TIMEOUT failure tolerated", userTimeoutErrOk);

        boolean idleErrOk = com.agy.net.TcpKeepAlive.applyLinuxOptions(
                new com.agy.net.TcpKeepAlive.IntSockOptSetter() {
                    @Override
                    public void set(int level, int option, int value) throws Exception {
                        if (option == 4) throw new IOException("EPERM");
                    }
                });
        assertFalse("TCP_KEEPIDLE failure returns false", idleErrOk);

        try (ServerSocket ss1 = new ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"));
             ServerSocket ss2 = new ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"));
             Socket clientSock = new Socket("127.0.0.1", ss1.getLocalPort());
             Socket clientPeer = ss1.accept();
             Socket upstreamSock = new Socket("127.0.0.1", ss2.getLocalPort());
             Socket upstreamPeer = ss2.accept()) {
            clientSock.setSoTimeout(3000);
            upstreamSock.setSoTimeout(3000);

            LoopbackHttpProxy.configureTunnelSockets(clientSock, upstreamSock);

            assertEq("client socket infinite timeout", 0, clientSock.getSoTimeout());
            assertTrue("client socket TCP_NODELAY", clientSock.getTcpNoDelay());
            assertTrue("client socket SO_KEEPALIVE", clientSock.getKeepAlive());

            assertEq("upstream socket infinite timeout", 0, upstreamSock.getSoTimeout());
            assertTrue("upstream socket TCP_NODELAY", upstreamSock.getTcpNoDelay());
            assertTrue("upstream socket SO_KEEPALIVE", upstreamSock.getKeepAlive());

            int androidSdk = com.agy.net.TcpKeepAlive.getAndroidSdkInt();
            if (androidSdk >= 29) {
                Class<?> pfdClass = Class.forName("android.os.ParcelFileDescriptor");
                Object pfd = pfdClass.getMethod("fromSocket", Socket.class).invoke(null, upstreamSock);
                try {
                    Object fd = pfdClass.getMethod("getFileDescriptor").invoke(pfd);
                    Class<?> osClass = Class.forName("android.system.Os");
                    java.lang.reflect.Method getsockoptInt = osClass.getMethod(
                            "getsockoptInt", java.io.FileDescriptor.class, int.class, int.class);
                    assertEq("upstream TCP_KEEPIDLE", 30, getsockoptInt.invoke(null, fd, 6, 4));
                    assertEq("upstream TCP_KEEPINTVL", 10, getsockoptInt.invoke(null, fd, 6, 5));
                    assertEq("upstream TCP_KEEPCNT", 3, getsockoptInt.invoke(null, fd, 6, 6));
                    assertEq("upstream TCP_USER_TIMEOUT", 60_000, getsockoptInt.invoke(null, fd, 6, 18));
                } finally {
                    pfdClass.getMethod("close").invoke(pfd);
                }
            } else if (androidSdk >= 24) {
                Object fd = upstreamSock.getClass().getMethod("getFileDescriptor$").invoke(upstreamSock);
                Class<?> osClass = Class.forName("android.system.Os");
                java.lang.reflect.Method getsockoptInt = osClass.getMethod(
                        "getsockoptInt", java.io.FileDescriptor.class, int.class, int.class);
                assertEq("upstream TCP_KEEPIDLE (API 24-28)", 30, getsockoptInt.invoke(null, fd, 6, 4));
                assertEq("upstream TCP_KEEPINTVL (API 24-28)", 10, getsockoptInt.invoke(null, fd, 6, 5));
                assertEq("upstream TCP_KEEPCNT (API 24-28)", 3, getsockoptInt.invoke(null, fd, 6, 6));
                assertEq("upstream TCP_USER_TIMEOUT (API 24-28)", 60_000, getsockoptInt.invoke(null, fd, 6, 18));
            } else if (androidSdk == 0) {
                Class<?> eso = Class.forName("jdk.net.ExtendedSocketOptions");
                java.lang.reflect.Method getOpt = Socket.class.getMethod(
                        "getOption", Class.forName("java.net.SocketOption"));
                assertEq("upstream TCP_KEEPIDLE", 30,
                        getOpt.invoke(upstreamSock, eso.getField("TCP_KEEPIDLE").get(null)));
                assertEq("upstream TCP_KEEPINTERVAL", 10,
                        getOpt.invoke(upstreamSock, eso.getField("TCP_KEEPINTERVAL").get(null)));
                assertEq("upstream TCP_KEEPCOUNT", 3,
                        getOpt.invoke(upstreamSock, eso.getField("TCP_KEEPCOUNT").get(null)));
            }

            upstreamSock.getOutputStream().write(0x5A);
            upstreamSock.getOutputStream().flush();
            assertEq("upstream socket stays usable after tuning", 0x5A, upstreamPeer.getInputStream().read());
            clientSock.getOutputStream().write(0x3C);
            clientSock.getOutputStream().flush();
            assertEq("client socket stays usable after tuning", 0x3C, clientPeer.getInputStream().read());
        }
    }

    private static void testConnectExecutorRejectionSendsClean502() throws Exception {
        ExecutorService upstreamAcceptPool = Executors.newSingleThreadExecutor();
        ExecutorService rejectingExecutor = Executors.newSingleThreadExecutor();
        rejectingExecutor.shutdownNow();
        try (ServerSocket upstreamServer = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            final int upstreamPort = upstreamServer.getLocalPort();
            Future<?> acceptTask = upstreamAcceptPool.submit(() -> {
                try (Socket s = upstreamServer.accept()) {
                    s.setSoTimeout(3000);
                    s.getInputStream().read();
                } catch (IOException ignored) {
                }
            });

            ByteArrayOutputStream clientOut = new ByteArrayOutputStream();
            java.io.ByteArrayInputStream clientIn = new java.io.ByteArrayInputStream(new byte[0]);
            LoopbackHttpProxy.handleConnect(
                    "127.0.0.1:" + upstreamPort,
                    null,
                    null,
                    clientIn,
                    clientOut,
                    45160,
                    rejectingExecutor,
                    true);

            acceptTask.get(5, TimeUnit.SECONDS);
            String resp = new String(clientOut.toByteArray(), StandardCharsets.US_ASCII);
            assertEq("rejecting executor sends clean 502 only",
                    "HTTP/1.1 502 Bad Gateway\r\nConnection: close\r\n\r\n", resp);
            assertFalse("rejecting executor never emits 200 before 502",
                    resp.contains("200 Connection Established"));

            // Verify a direct same-thread ExecutorService (CallerRunsPolicy / Runnable::run) with a
            // real blocking client loopback socket does NOT deadlock waiting for client data before 200
            // and cleanly responds with 502 Bad Gateway (never 200).
            ExecutorService directExecutor = new java.util.concurrent.AbstractExecutorService() {
                private volatile boolean shutdown = false;
                @Override public void shutdown() { shutdown = true; }
                @Override public java.util.List<Runnable> shutdownNow() { shutdown = true; return java.util.Collections.emptyList(); }
                @Override public boolean isShutdown() { return shutdown; }
                @Override public boolean isTerminated() { return shutdown; }
                @Override public boolean awaitTermination(long timeout, TimeUnit unit) { return true; }
                @Override public void execute(Runnable command) { command.run(); }
            };
            ExecutorService proxyHelperPool = Executors.newFixedThreadPool(2);
            try (ServerSocket proxyServer = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
                final int proxyPort = proxyServer.getLocalPort();
                Future<?> upstreamAccept3 = proxyHelperPool.submit(() -> {
                    try (Socket s = upstreamServer.accept()) {
                        s.setSoTimeout(3000);
                        s.getInputStream().read();
                    } catch (IOException ignored) {
                    }
                });
                Future<?> proxyHandle = proxyHelperPool.submit(() -> {
                    try (Socket client = proxyServer.accept();
                         InputStream in = client.getInputStream();
                         OutputStream out = client.getOutputStream()) {
                        LoopbackHttpProxy.handleConnect(
                                "127.0.0.1:" + upstreamPort,
                                null,
                                client,
                                in,
                                out,
                                proxyPort,
                                directExecutor,
                                true);
                    } catch (IOException ignored) {
                    }
                });
                try (Socket client = new Socket()) {
                    client.connect(new InetSocketAddress("127.0.0.1", proxyPort), 3000);
                    client.setSoTimeout(3000);
                    // Client intentionally writes NOTHING (waiting for 200 Connection Established).
                    // If handleConnect ran c2uTask inline before sending 200, both sides would deadlock.
                    ByteArrayOutputStream got = new ByteArrayOutputStream();
                    byte[] buf = new byte[256];
                    int n;
                    while ((n = client.getInputStream().read(buf)) != -1) {
                        got.write(buf, 0, n);
                    }
                    String directResp = new String(got.toByteArray(), StandardCharsets.US_ASCII);
                    assertEq("direct same-thread executor sends clean 502 without deadlock",
                            "HTTP/1.1 502 Bad Gateway\r\nConnection: close\r\n\r\n", directResp);
                    assertFalse("direct same-thread executor never emits 200",
                            directResp.contains("200 Connection Established"));
                }
                proxyHandle.get(3, TimeUnit.SECONDS);
                upstreamAccept3.get(3, TimeUnit.SECONDS);
            } finally {
                proxyHelperPool.shutdownNow();
            }

            // Also verify failure while writing 200 does NOT emit a trailing 502 and unblocks worker cleanly
            ExecutorService livePool = Executors.newSingleThreadExecutor();
            try {
                Future<?> acceptTask2 = upstreamAcceptPool.submit(() -> {
                    try (Socket s = upstreamServer.accept()) {
                        s.setSoTimeout(3000);
                        s.getInputStream().read();
                    } catch (IOException ignored) {
                    }
                });
                final ByteArrayOutputStream partialCapture = new ByteArrayOutputStream();
                OutputStream failingAfterFirstByte = new OutputStream() {
                    @Override
                    public void write(int b) throws IOException {
                        partialCapture.write(b);
                        throw new IOException("broken pipe during 200");
                    }

                    @Override
                    public void write(byte[] b, int off, int len) throws IOException {
                        if (len > 0) {
                            partialCapture.write(b, off, Math.min(len, 8));
                        }
                        throw new IOException("broken pipe during 200");
                    }
                };
                LoopbackHttpProxy.handleConnect(
                        "127.0.0.1:" + upstreamPort,
                        null,
                        null,
                        new java.io.ByteArrayInputStream(new byte[0]),
                        failingAfterFirstByte,
                        45160,
                        livePool,
                        true);
                acceptTask2.get(5, TimeUnit.SECONDS);
                livePool.shutdown();
                assertTrue("c2u worker exits cleanly after failed 200 write",
                        livePool.awaitTermination(3, TimeUnit.SECONDS));
                String partial = new String(partialCapture.toByteArray(), StandardCharsets.US_ASCII);
                assertFalse("no 502 written after 200 write began", partial.contains("502"));
            } finally {
                livePool.shutdownNow();
            }
        } finally {
            upstreamAcceptPool.shutdownNow();
        }
    }

    private static void testDualStackFallbackAndSsrfOnEveryAddress() throws Exception {
        InetAddress v6a = InetAddress.getByName("2606:4700:4700::1111");
        InetAddress v6b = InetAddress.getByName("2606:4700:4700::1001");
        InetAddress v4a = InetAddress.getByName("1.1.1.1");
        InetAddress v4b = InetAddress.getByName("8.8.8.8");

        // 1. Interleaving orders alternate families immediately for fast IPv6->IPv4 / IPv4->IPv6 fallback
        InetAddress[] interleavedV6First = LoopbackHttpProxy.orderDualStackAddresses(
                new InetAddress[]{v6a, v6b, v4a, v6a});
        assertEq("deduplicated interleaved length", 3, interleavedV6First.length);
        assertEq("v6-first[0]", v6a, interleavedV6First[0]);
        assertEq("v6-first[1] falls back to v4 immediately", v4a, interleavedV6First[1]);
        assertEq("v6-first[2] second v6", v6b, interleavedV6First[2]);

        InetAddress[] interleavedV4First = LoopbackHttpProxy.orderDualStackAddresses(
                new InetAddress[]{v4a, v4b, v6a});
        assertEq("v4-first[0]", v4a, interleavedV4First[0]);
        assertEq("v4-first[1] falls back to v6", v6a, interleavedV4First[1]);
        assertEq("v4-first[2] second v4", v4b, interleavedV4First[2]);

        // 2. Dual-stack IPv6 -> IPv4 fallback succeeds when IPv6 fails to connect
        final java.util.List<InetAddress> attempted = new java.util.ArrayList<>();
        final Socket sentinelSock = new Socket();
        Socket connected = LoopbackHttpProxy.connectUpstream(
                new InetAddress[]{v6a, v4a},
                443,
                5000,
                false,
                new LoopbackHttpProxy.SocketConnector() {
                    @Override
                    public Socket connect(InetAddress addr, int port, int connectTimeoutMs, int readTimeoutMs)
                            throws IOException {
                        attempted.add(addr);
                        assertTrue("positive connect timeout", connectTimeoutMs > 0 && connectTimeoutMs <= 15_000);
                        if (addr.equals(v6a)) {
                            throw new IOException("ENETUNREACH");
                        }
                        return sentinelSock;
                    }
                });
        assertTrue("fallback returned connected socket", connected == sentinelSock);
        assertEq("attempted both v6 then v4", 2, attempted.size());
        assertEq("first attempt was IPv6", v6a, attempted.get(0));
        assertEq("second attempt was IPv4 fallback", v4a, attempted.get(1));

        // 3. SSRF MUST still be blocked if ANY resolved or fallback address is private/loopback/metadata
        InetAddress[][] mixedBlockedLists = new InetAddress[][]{
                new InetAddress[]{v6a, InetAddress.getByName("127.0.0.1")},
                new InetAddress[]{v4a, InetAddress.getByName("::1")},
                new InetAddress[]{v6a, InetAddress.getByName("10.0.0.1")},
                new InetAddress[]{v4a, InetAddress.getByName("169.254.169.254")},
                new InetAddress[]{v4a, InetAddress.getByName("::ffff:127.0.0.1")},
                new InetAddress[]{v6a, InetAddress.getByName("fc00::1")}
        };
        for (InetAddress[] mixed : mixedBlockedLists) {
            final int[] dialCalls = new int[]{0};
            boolean threwForbidden = false;
            try {
                LoopbackHttpProxy.connectUpstream(
                        mixed,
                        443,
                        5000,
                        false,
                        new LoopbackHttpProxy.SocketConnector() {
                            @Override
                            public Socket connect(InetAddress addr, int port, int connectTimeoutMs, int readTimeoutMs) {
                                dialCalls[0]++;
                                return new Socket();
                            }
                        });
            } catch (LoopbackHttpProxy.ForbiddenTargetException expected) {
                threwForbidden = true;
            }
            assertTrue("SSRF blocked mixed list ending with " + mixed[1], threwForbidden);
            assertEq("SSRF blocked before any dial for " + mixed[1], 0, dialCalls[0]);
        }

        // 4. Real loopback dual-stack socket fallback: server bound strictly to 127.0.0.1;
        //    passing [::1, 127.0.0.1] fails on ::1 and falls back cleanly to 127.0.0.1!
        ExecutorService acceptPool = Executors.newSingleThreadExecutor();
        try (ServerSocket ipv4OnlyServer = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            final int port = ipv4OnlyServer.getLocalPort();
            Future<?> acceptFut = acceptPool.submit(() -> {
                try (Socket s = ipv4OnlyServer.accept()) {
                    s.getOutputStream().write(0x42);
                    s.getOutputStream().flush();
                } catch (IOException ignored) {
                }
            });
            try (Socket live = LoopbackHttpProxy.connectUpstream(
                    new InetAddress[]{InetAddress.getByName("::1"), InetAddress.getByName("127.0.0.1")},
                    port,
                    3000,
                    true)) {
                assertEq("fallback connected to IPv4 loopback",
                        InetAddress.getByName("127.0.0.1"), live.getInetAddress());
                assertEq("read timeout applied on fallback socket", 3000, live.getSoTimeout());
                assertEq("fallback socket received upstream byte", 0x42, live.getInputStream().read());
            }
            acceptFut.get(3, TimeUnit.SECONDS);
        } finally {
            acceptPool.shutdownNow();
        }
    }

    private static void testConcurrentConnectTunnelsDoNotStarveGatewayPool() throws Exception {
        final int tunnelCount = 8; // Must exceed SystemGatewayServer corePoolSize (4)
        java.util.concurrent.ThreadPoolExecutor acceptPool = SystemGatewayServer.createBoundedExecutor();
        java.util.concurrent.ThreadPoolExecutor pumpPool = SystemGatewayServer.createTunnelPumpExecutor();
        ExecutorService upstreamPool = Executors.newCachedThreadPool();
        try (ServerSocket upstreamServer = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
             ServerSocket proxyServer = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))) {
            final int upstreamPort = upstreamServer.getLocalPort();
            final int proxyPort = proxyServer.getLocalPort();
            final CountDownLatch allTunnelsOpen = new CountDownLatch(tunnelCount);

            Thread upstreamAcceptor = new Thread(() -> {
                for (int i = 0; i < tunnelCount; i++) {
                    try {
                        final Socket us = upstreamServer.accept();
                        upstreamPool.submit(() -> {
                            try (Socket s = us;
                                 InputStream in = s.getInputStream();
                                 OutputStream out = s.getOutputStream()) {
                                s.setSoTimeout(5000);
                                String line = readLineAscii(in);
                                out.write(("ACK:" + line + "\n").getBytes(StandardCharsets.UTF_8));
                                out.flush();
                            } catch (IOException ignored) {
                            }
                        });
                    } catch (IOException ignored) {
                        break;
                    }
                }
            }, "TestUpstreamAccept");
            upstreamAcceptor.setDaemon(true);
            upstreamAcceptor.start();

            Thread proxyAcceptor = new Thread(() -> {
                for (int i = 0; i < tunnelCount; i++) {
                    try {
                        final Socket cs = proxyServer.accept();
                        acceptPool.submit(() -> {
                            try (Socket s = cs;
                                 InputStream in = s.getInputStream();
                                 OutputStream out = s.getOutputStream()) {
                                String req = readLineAscii(in);
                                String[] parts = req != null ? req.split(" ") : new String[0];
                                while (true) {
                                    String hdr = readLineAscii(in);
                                    if (hdr == null || hdr.isEmpty()) break;
                                }
                                LoopbackHttpProxy.handleConnect(
                                        parts.length >= 2 ? parts[1] : "",
                                        null, s, in, out, proxyPort, pumpPool, true, null);
                            } catch (IOException ignored) {
                            }
                        });
                    } catch (IOException ignored) {
                        break;
                    }
                }
            }, "TestProxyAccept");
            proxyAcceptor.setDaemon(true);
            proxyAcceptor.start();

            List<Socket> clients = new ArrayList<>();
            try {
                for (int i = 0; i < tunnelCount; i++) {
                    Socket c = new Socket(InetAddress.getByName("127.0.0.1"), proxyPort);
                    c.setSoTimeout(5000);
                    OutputStream cOut = c.getOutputStream();
                    InputStream cIn = c.getInputStream();
                    cOut.write(("CONNECT 127.0.0.1:" + upstreamPort + " HTTP/1.1\r\nHost: 127.0.0.1:"
                            + upstreamPort + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                    cOut.flush();
                    assertEq("concurrent tunnel #" + i + " 200",
                            "HTTP/1.1 200 Connection Established", readLineAscii(cIn));
                    assertEq("concurrent tunnel #" + i + " blank", "", readLineAscii(cIn));
                    clients.add(c);
                    allTunnelsOpen.countDown();
                }
                assertTrue("all 8 tunnels open simultaneously", allTunnelsOpen.await(5, TimeUnit.SECONDS));
                // Hold all 8 open simultaneously, then verify every single one pumps data!
                for (int i = 0; i < tunnelCount; i++) {
                    Socket c = clients.get(i);
                    OutputStream cOut = c.getOutputStream();
                    InputStream cIn = c.getInputStream();
                    cOut.write(("PING-" + i + "\n").getBytes(StandardCharsets.UTF_8));
                    cOut.flush();
                    assertEq("concurrent tunnel #" + i + " echo", "ACK:PING-" + i, readLineAscii(cIn));
                }
            } finally {
                for (Socket c : clients) {
                    try { c.close(); } catch (IOException ignored) {}
                }
            }
        } finally {
            acceptPool.shutdownNow();
            pumpPool.shutdownNow();
            upstreamPool.shutdownNow();
        }
    }

    public static void main(String[] args) throws Exception {
        testInvalidConnectTargetsReturn400();
        testInvalidForwardUrlsReturn400();
        testSelfLoopPreventionReturns403();
        testPrivateAndLoopbackSsrfBlocked403();
        testConnectBadGateway502();
        testConnectExecutorRejectionSendsClean502();
        testConnectTunnelRoundTrip();
        testHttpForwardProxy();
        testTcpKeepAliveAndConnectTunnelSocketTuning();
        testDualStackFallbackAndSsrfOnEveryAddress();
        testConcurrentConnectTunnelsDoNotStarveGatewayPool();
        System.out.println("LoopbackHttpProxyTest: ALL " + passed + " ASSERTIONS PASSED");
    }
}
