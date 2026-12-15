package com.agy.gateway;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Pure-JVM security & protocol unit test suite for {@link SystemGatewayServer}.
 */
public final class SystemGatewayServerTest {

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

    private static void assertContains(String label, String needle, String haystack) {
        if (haystack == null || !haystack.contains(needle)) {
            throw new AssertionError(label + ": expected <" + needle + "> in <" + haystack + ">");
        }
        passed++;
    }

    private static void testChunkedDecoderBounds() throws Exception {
        // 1. Valid multi-chunk body
        String validChunked = "5\r\nhello\r\n6;ext=1\r\n world\r\n0\r\nX-Trailer: ok\r\n\r\n";
        byte[] decoded = SystemGatewayServer.readRequestBodyBytes(
                new ByteArrayInputStream(validChunked.getBytes(StandardCharsets.US_ASCII)), 0, true);
        assertEq("valid chunked decode", "hello world", new String(decoded, StandardCharsets.UTF_8));

        // 2. Negative chunk size must throw IOException (not NegativeArraySizeException)
        String[] badChunked = {
                "-1\r\n\r\n",
                "-10\r\n0123456789abcdef\r\n0\r\n\r\n",
                "-80000000\r\n0\r\n\r\n",
                // Integer overflow attempt: 16 bytes read + 0x7fffffff would wrap negative in int addition
                "10\r\n0123456789abcdef\r\n7fffffff\r\nabcd\r\n0\r\n\r\n",
                // Exceeds 16 MiB limit
                "1000001\r\nabcd\r\n0\r\n\r\n",
                // Non-hex garbage
                "zzzz\r\n0\r\n\r\n"
        };
        for (int i = 0; i < badChunked.length; i++) {
            boolean threwIo = false;
            try {
                SystemGatewayServer.readRequestBodyBytes(
                        new ByteArrayInputStream(badChunked[i].getBytes(StandardCharsets.US_ASCII)), 0, true);
            } catch (IOException expected) {
                threwIo = true;
            }
            assertTrue("bad chunked payload #" + i + " throws IOException", threwIo);
        }
    }

    private static void testOriginAndAuthHelpers() {
        assertTrue("gateway root requires auth", SystemGatewayServer.isGatewayAuthRequiredPath("/gateway"));
        assertTrue("gateway status requires auth", SystemGatewayServer.isGatewayAuthRequiredPath("/gateway/status"));
        assertTrue("gateway logs requires auth", SystemGatewayServer.isGatewayAuthRequiredPath("/gateway/logs"));
        assertTrue("gateway commands requires auth", SystemGatewayServer.isGatewayAuthRequiredPath("/gateway/commands?limit=5"));
        assertTrue("gateway crash requires auth", SystemGatewayServer.isGatewayAuthRequiredPath("/gateway/crash"));
        // V1: inference and model-discovery routes are gated exactly like /gateway*.
        assertTrue("/v1/models requires gateway token", SystemGatewayServer.isGatewayAuthRequiredPath("/v1/models"));
        assertTrue("/models requires gateway token", SystemGatewayServer.isGatewayAuthRequiredPath("/models"));
        assertTrue("/v1/chat/completions requires gateway token",
                SystemGatewayServer.isGatewayAuthRequiredPath("/v1/chat/completions"));
        assertTrue("/chat/completions requires gateway token",
                SystemGatewayServer.isGatewayAuthRequiredPath("/chat/completions"));
        assertTrue("/v1/messages requires gateway token", SystemGatewayServer.isGatewayAuthRequiredPath("/v1/messages"));
        assertTrue("/messages requires gateway token", SystemGatewayServer.isGatewayAuthRequiredPath("/messages"));
        assertTrue("/v1beta/models requires gateway token",
                SystemGatewayServer.isGatewayAuthRequiredPath("/v1beta/models"));
        assertTrue("/v1beta/models/gemini:generateContent requires gateway token",
                SystemGatewayServer.isGatewayAuthRequiredPath("/v1beta/models/gemini-2.5-flash:generateContent"));
        assertTrue("query string does not bypass the gate",
                SystemGatewayServer.isGatewayAuthRequiredPath("/v1/models?pageSize=100"));
        assertFalse("/cloudcode/s1 does not require gateway token", SystemGatewayServer.isGatewayAuthRequiredPath("/cloudcode/s1"));
        // Bare /v1 is the inference surface root, so it is gated as well.
        assertTrue("bare /v1 requires gateway token",
                SystemGatewayServer.isGatewayAuthRequiredPath("/v1"));
        assertTrue("bare /v1beta requires gateway token",
                SystemGatewayServer.isGatewayAuthRequiredPath("/v1beta"));

        Map<String, String> clean = new LinkedHashMap<>();
        clean.put("Host", "127.0.0.1:45160");
        assertFalse("no origin allowed", SystemGatewayServer.hasNonEmptyOriginHeader(clean));

        Map<String, String> withOrigin = new LinkedHashMap<>();
        withOrigin.put("Origin", "https://evil.example");
        assertTrue("non-empty Origin detected", SystemGatewayServer.hasNonEmptyOriginHeader(withOrigin));

        Map<String, String> lowerOrigin = new LinkedHashMap<>();
        lowerOrigin.put("origin", "null");
        assertTrue("lowercase Origin: null detected", SystemGatewayServer.hasNonEmptyOriginHeader(lowerOrigin));

        String t1 = SystemGatewayServer.generateHexToken(32);
        String t2 = SystemGatewayServer.generateHexToken(32);
        assertEq("256-bit hex length", 64, t1.length());
        assertFalse("random tokens differ", t1.equals(t2));
        assertTrue("constantTimeEquals match", SystemGatewayServer.constantTimeEquals(t1, new String(t1)));
        assertFalse("constantTimeEquals mismatch", SystemGatewayServer.constantTimeEquals(t1, t2));
        assertFalse("constantTimeEquals null", SystemGatewayServer.constantTimeEquals(t1, null));

        // V1: MessageDigest.isEqual based comparison, including the unequal-length case.
        assertTrue("matchesGatewayToken match", SystemGatewayServer.matchesGatewayToken(t1, new String(t1)));
        assertFalse("matchesGatewayToken mismatch", SystemGatewayServer.matchesGatewayToken(t1, t2));
        assertFalse("matchesGatewayToken null provided", SystemGatewayServer.matchesGatewayToken(t1, null));
        assertFalse("matchesGatewayToken null expected", SystemGatewayServer.matchesGatewayToken(null, t1));
        assertFalse("matchesGatewayToken prefix", SystemGatewayServer.matchesGatewayToken(t1, t1.substring(1)));
        assertFalse("matchesGatewayToken empty", SystemGatewayServer.matchesGatewayToken(t1, ""));
    }

    private static void testFallbackPortCandidatesAvoidRemoteRelay() throws Exception {
        int[] checkedPreferred = {45160, 45161, 45162, 45164, 45166, 45168, 50000};
        for (int preferred : checkedPreferred) {
            int[] candidates = SystemGatewayServer.buildBindPortCandidates(preferred);
            assertTrue("candidates non-empty for " + preferred, candidates.length >= 2);
            assertEq("last candidate is ephemeral 0 for " + preferred, 0, candidates[candidates.length - 1]);
            for (int c : candidates) {
                assertFalse("candidate for " + preferred + " never collides with 45162", c == 45162);
                assertFalse("candidate for " + preferred + " never collides with 45164", c == 45164);
            }
        }

        int[] defaultCandidates = SystemGatewayServer.buildBindPortCandidates(SystemGatewayServer.DEFAULT_PORT);
        assertEq("default candidates exact sequence",
                "[45160, 45166, 45168, 0]", Arrays.toString(defaultCandidates));

        int[] ephemeralCandidates = SystemGatewayServer.buildBindPortCandidates(0);
        assertEq("ephemeral candidates exact sequence", "[0]", Arrays.toString(ephemeralCandidates));

        // Verify live fallback + synchronous bind & state file publish before start() returns
        File tmpDir = createTempDir("agy-gw-fallback-");
        File logsDir = new File(tmpDir, "logs");
        assertTrue("mkdir logs", logsDir.mkdirs());
        File portFile = new File(logsDir, "gateway.port");
        File tokenFile = new File(logsDir, "gateway.token");
        // Seed a stale port from a prior run to ensure start() overwrites it synchronously.
        Files.write(portFile.toPath(), "45162\n".getBytes(StandardCharsets.UTF_8));

        ServerSocket blocker = new ServerSocket();
        SystemGatewayServer server = null;
        try {
            blocker.setReuseAddress(true);
            blocker.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 10);
            int occupiedPort = blocker.getLocalPort();

            server = new SystemGatewayServer(tmpDir, null, null, occupiedPort);
            server.start();

            // ZERO polling: start() must complete bind + token/port publish before returning.
            assertTrue("server ready immediately after start()", server.isReady());
            assertTrue("gateway.token written before start() returns", tokenFile.isFile());
            assertTrue("gateway.port written before start() returns", portFile.isFile());

            int boundPort = server.getPort();
            assertTrue("fallback bound port > 0", boundPort > 0);
            assertFalse("fallback port differs from occupied port", boundPort == occupiedPort);
            assertFalse("fallback port never collides with 45162", boundPort == 45162);
            assertFalse("fallback port never collides with 45164", boundPort == 45164);

            int writtenPort = Integer.parseInt(
                    new String(Files.readAllBytes(portFile.toPath()), StandardCharsets.UTF_8).trim());
            String writtenToken = new String(Files.readAllBytes(tokenFile.toPath()), StandardCharsets.UTF_8).trim();
            assertEq("gateway.port immediately matches bound fallback port", boundPort, writtenPort);
            assertEq("gateway.token immediately matches server token", server.getGatewayToken(), writtenToken);

            // Confirm bound socket is actively accepting requests immediately after start() returns.
            String resp = sendRawHttp(boundPort,
                    "GET /gateway/status HTTP/1.1\r\nHost: 127.0.0.1:" + boundPort
                            + "\r\nX-Agy-Gateway-Token: " + writtenToken + "\r\n\r\n");
            assertContains("fallback server serves 200 OK immediately", "HTTP/1.1 200 OK", resp);
        } finally {
            if (server != null) server.stop();
            try { blocker.close(); } catch (IOException ignored) {}
            deleteRecursive(tmpDir);
        }
    }

    private static void testLiveGatewayAuthAndOriginBlocking() throws Exception {
        File tmpDir = createTempDir("agy-gw-test-");
        SystemGatewayServer server = new SystemGatewayServer(tmpDir, null, null, 0);
        try {
            server.start();
            File tokenFile = new File(tmpDir, "logs/gateway.token");
            File portFile = new File(tmpDir, "logs/gateway.port");
            assertTrue("server isReady() immediately after start()", server.isReady());
            assertTrue("gateway.port written immediately before start() returns", portFile.isFile());
            assertTrue("gateway.token written immediately before start() returns", tokenFile.isFile());

            int port = Integer.parseInt(new String(Files.readAllBytes(portFile.toPath()), StandardCharsets.UTF_8).trim());
            String token = new String(Files.readAllBytes(tokenFile.toPath()), StandardCharsets.UTF_8).trim();
            assertEq("token file matches server token", server.getGatewayToken(), token);
            assertEq("token length is 64 hex chars", 64, token.length());
            assertTrue("bound port > 0", port > 0);

            // 1. Unauthenticated /gateway* requests return 401
            String[] protectedReqs = {
                    "GET /gateway/status HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\n\r\n",
                    "GET /gateway/logs HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\n\r\n",
                    "GET /gateway/commands HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\n\r\n",
                    "GET /gateway/crash HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\n\r\n",
                    "POST /gateway HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\nContent-Length: 2\r\n\r\n{}"
            };
            for (String rawReq : protectedReqs) {
                String resp = sendRawHttp(port, rawReq);
                assertContains("401 without token", "HTTP/1.1 401 Unauthorized", resp);
            }

            // 1b. V1: /v1* inference and model-discovery routes must 401 without the token,
            // and must be reachable (not 401) once the correct token is presented.
            String[] v1Protected = {
                    "GET /v1/models HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\n\r\n",
                    "GET /v1beta/models HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\n\r\n",
                    "POST /v1/chat/completions HTTP/1.1\r\nHost: 127.0.0.1:" + port
                            + "\r\nContent-Length: 2\r\n\r\n{}",
                    "POST /v1/messages HTTP/1.1\r\nHost: 127.0.0.1:" + port
                            + "\r\nContent-Length: 2\r\n\r\n{}",
                    "POST /v1beta/models/gemini-2.5-flash:generateContent HTTP/1.1\r\nHost: 127.0.0.1:" + port
                            + "\r\nContent-Length: 2\r\n\r\n{}"
            };
            for (String rawReq : v1Protected) {
                String resp = sendRawHttp(port, rawReq);
                assertContains("v1 route 401 without token", "HTTP/1.1 401 Unauthorized", resp);
                assertFalse("v1 route leaks no model list", resp.contains("\"object\":\"list\""));
            }

            // Wrong token is rejected on the v1 surfaces too.
            String badV1 = sendRawHttp(port,
                    "GET /v1/models HTTP/1.1\r\nHost: 127.0.0.1:" + port
                            + "\r\nX-Agy-Gateway-Token: deadbeef\r\n\r\n");
            assertContains("v1 401 on wrong token", "HTTP/1.1 401 Unauthorized", badV1);

            // Bearer form of the same token is accepted (core-side clients).
            String bearerV1 = sendRawHttp(port,
                    "GET /gateway/status HTTP/1.1\r\nHost: 127.0.0.1:" + port
                            + "\r\nAuthorization: Bearer " + token + "\r\n\r\n");
            assertContains("200 with bearer token", "HTTP/1.1 200 OK", bearerV1);

            // Valid gateway token header (as injected via AGY_LLM_GATEWAY_HEADERS) reaches
            // model-discovery routes; missing/wrong credentials stay fail-closed (401).
            String modelsOk = sendRawHttp(port,
                    "GET /v1/models HTTP/1.1\r\nHost: 127.0.0.1:" + port
                            + "\r\nX-Agy-Gateway-Token: " + token + "\r\n\r\n");
            assertContains("200 on /v1/models with gateway header", "HTTP/1.1 200 OK", modelsOk);
            assertContains("/v1/models lists object", "\"object\":\"list\"", modelsOk);

            String genAiModelsOk = sendRawHttp(port,
                    "GET /v1beta/models HTTP/1.1\r\nHost: 127.0.0.1:" + port
                            + "\r\nX-Agy-Gateway-Token: " + token + "\r\n\r\n");
            assertContains("200 on /v1beta/models with gateway header", "HTTP/1.1 200 OK", genAiModelsOk);
            assertContains("/v1beta/models lists models", "\"models\"", genAiModelsOk);

            String bearerModels = sendRawHttp(port,
                    "GET /v1/models HTTP/1.1\r\nHost: 127.0.0.1:" + port
                            + "\r\nAuthorization: Bearer " + token + "\r\n\r\n");
            assertContains("200 on /v1/models with bearer", "HTTP/1.1 200 OK", bearerModels);

            String googKeyModels = sendRawHttp(port,
                    "GET /v1beta/models HTTP/1.1\r\nHost: 127.0.0.1:" + port
                            + "\r\nx-goog-api-key: " + token + "\r\n\r\n");
            assertContains("200 on /v1beta/models with x-goog-api-key", "HTTP/1.1 200 OK", googKeyModels);

            String wrongGoogKeyHost = sendRawHttp(port,
                    "GET /v1beta/models HTTP/1.1\r\nHost: 127.0.0.1:" + port
                            + "\r\nx-goog-api-key: deadbeef\r\n\r\n");
            assertContains("401 on wrong x-goog-api-key", "HTTP/1.1 401 Unauthorized", wrongGoogKeyHost);

            String wrongBearerHost = sendRawHttp(port,
                    "GET /v1/models HTTP/1.1\r\nHost: 127.0.0.1:" + port
                            + "\r\nAuthorization: Bearer deadbeef\r\n\r\n");
            assertContains("401 on wrong bearer", "HTTP/1.1 401 Unauthorized", wrongBearerHost);

            // An empty token file must fail closed instead of authorizing everyone.
            SystemGatewayServer unreadable = new SystemGatewayServer(
                    new File(tmpDir, "no-such-dir"), null, null, 0);
            assertFalse("fail-closed when token is unpublished",
                    unreadable.isAuthorizedGatewayRequest(null, null, null));
            assertFalse("fail-closed rejects empty token",
                    unreadable.isAuthorizedGatewayRequest("", "", ""));

            // 2. Wrong token returns 401
            String badTokResp = sendRawHttp(port,
                    "GET /gateway/status HTTP/1.1\r\nHost: 127.0.0.1:" + port
                            + "\r\nX-Agy-Gateway-Token: deadbeef\r\n\r\n");
            assertContains("401 on wrong token", "HTTP/1.1 401 Unauthorized", badTokResp);

            // 3. Valid token succeeds on /gateway/status
            String okResp = sendRawHttp(port,
                    "GET /gateway/status HTTP/1.1\r\nHost: 127.0.0.1:" + port
                            + "\r\nX-Agy-Gateway-Token: " + token + "\r\n\r\n");
            assertContains("200 on valid token", "HTTP/1.1 200 OK", okResp);
            assertContains("status online", "\"status\":\"online\"", okResp);

            // 4. ANY non-empty Origin header returns 403 across /gateway, /v1/*, /cloudcode/*, and proxy
            String[] originReqs = {
                    "GET /gateway/status HTTP/1.1\r\nHost: 127.0.0.1:" + port
                            + "\r\nOrigin: https://evil.com\r\nX-Agy-Gateway-Token: " + token + "\r\n\r\n",
                    "POST /v1/chat/completions HTTP/1.1\r\nHost: 127.0.0.1:" + port
                            + "\r\nOrigin: https://evil.com\r\nContent-Length: 2\r\n\r\n{}",
                    "POST /cloudcode/s1 HTTP/1.1\r\nHost: 127.0.0.1:" + port
                            + "\r\nOrigin: null\r\nContent-Length: 2\r\n\r\n{}",
                    "CONNECT example.com:443 HTTP/1.1\r\nHost: example.com:443\r\nOrigin: https://evil.com\r\n\r\n",
                    // Duplicate Origin header (non-empty followed by empty) must still be blocked
                    "GET /gateway/status HTTP/1.1\r\nHost: 127.0.0.1:" + port
                            + "\r\nOrigin: https://evil.com\r\nOrigin: \r\nX-Agy-Gateway-Token: " + token + "\r\n\r\n"
            };
            for (int i = 0; i < originReqs.length; i++) {
                String resp = sendRawHttp(port, originReqs[i]);
                assertContains("403 on Origin req #" + i, "HTTP/1.1 403 Forbidden", resp);
            }
        } finally {
            server.stop();
            deleteRecursive(tmpDir);
        }
    }

    private static String sendRawHttp(int port, String rawReq) throws IOException {
        try (Socket s = new Socket(InetAddress.getByName("127.0.0.1"), port)) {
            s.setSoTimeout(3000);
            OutputStream out = s.getOutputStream();
            out.write(rawReq.getBytes(StandardCharsets.US_ASCII));
            out.flush();
            InputStream in = s.getInputStream();
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) != -1) {
                baos.write(buf, 0, n);
            }
            return new String(baos.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static File createTempDir(String prefix) throws IOException {
        String[] candidates = {
                System.getProperty("java.io.tmpdir"),
                System.getenv("TMPDIR"),
                "/data/user/0/com.agy/cache"
        };
        for (String dir : candidates) {
            if (dir != null && !dir.isEmpty()) {
                File f = new File(dir);
                if (f.isDirectory() && f.canWrite()) {
                    return Files.createTempDirectory(f.toPath(), prefix).toFile();
                }
            }
        }
        return Files.createTempDirectory(prefix).toFile();
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File child : children) deleteRecursive(child);
            }
        }
        f.delete();
    }

    private static void testBufferedInputStreamHygiene() throws Exception {
        String body = "{\"command\":\"system_info\",\"payload\":{}}";
        String trailing = "TRAILING_TUNNEL_BYTES_0123456789";
        String rawHttp = "POST /gateway HTTP/1.1\r\n"
                + "Host: 127.0.0.1:45160\r\n"
                + "User-Agent: AgyTestClient/1.0\r\n"
                + "Content-Type: application/json\r\n"
                + "Content-Length: " + body.length() + "\r\n"
                + "X-Agy-Gateway-Token: 0123456789abcdef\r\n"
                + "\r\n"
                + body
                + trailing;
        final byte[] wireBytes = rawHttp.getBytes(StandardCharsets.UTF_8);
        final int[] singleByteReads = new int[]{0};
        final int[] bulkReads = new int[]{0};

        InputStream countingRaw = new InputStream() {
            int pos = 0;

            @Override
            public int read() {
                singleByteReads[0]++;
                return pos < wireBytes.length ? (wireBytes[pos++] & 0xFF) : -1;
            }

            @Override
            public int read(byte[] b, int off, int len) {
                bulkReads[0]++;
                if (pos >= wireBytes.length) {
                    return -1;
                }
                int n = Math.min(len, wireBytes.length - pos);
                System.arraycopy(wireBytes, pos, b, off, n);
                pos += n;
                return n;
            }
        };

        BufferedInputStream buffered = SystemGatewayServer.wrapClientInput(countingRaw);
        assertTrue("wrapClientInput avoids double-wrapping",
                SystemGatewayServer.wrapClientInput(buffered) == buffered);

        String reqLine = SystemGatewayServer.readHeaderLine(buffered);
        assertEq("buffered reqLine", "POST /gateway HTTP/1.1", reqLine);
        int headerCount = 0;
        String line;
        while ((line = SystemGatewayServer.readHeaderLine(buffered)) != null && !line.isEmpty()) {
            headerCount++;
        }
        assertEq("parsed all 5 headers", 5, headerCount);

        byte[] decodedBody = SystemGatewayServer.readRequestBodyBytes(buffered, body.length(), false);
        assertEq("exact body via buffered stream", body, new String(decodedBody, StandardCharsets.UTF_8));

        // Verify trailing bytes buffered after headers/body remain intact on the same stream
        byte[] restBuf = new byte[trailing.length()];
        int got = 0;
        while (got < restBuf.length) {
            int r = buffered.read(restBuf, got, restBuf.length - got);
            if (r == -1) break;
            got += r;
        }
        assertEq("trailing bytes preserved on same buffered stream",
                trailing, new String(restBuf, 0, got, StandardCharsets.UTF_8));
        assertEq("zero single-byte syscalls on underlying socket stream", 0, singleByteReads[0]);
        assertTrue("bulk reads bounded (<=2, got " + bulkReads[0] + ")", bulkReads[0] >= 1 && bulkReads[0] <= 2);
    }

    public static void main(String[] args) throws Exception {
        testChunkedDecoderBounds();
        testOriginAndAuthHelpers();
        testBufferedInputStreamHygiene();
        testFallbackPortCandidatesAvoidRemoteRelay();
        testLiveGatewayAuthAndOriginBlocking();
        System.out.println("SystemGatewayServerTest: ALL " + passed + " ASSERTIONS PASSED");
    }
}
