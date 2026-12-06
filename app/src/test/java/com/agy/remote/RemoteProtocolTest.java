package com.agy.remote;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Pure-JVM unit & integration test suite for the Native Remote Desktop protocol layer.
 * Run with: javac + java com.agy.remote.RemoteProtocolTest
 */
public final class RemoteProtocolTest {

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

    private static void assertBytesEq(String label, byte[] expected, byte[] actual) {
        if (!Arrays.equals(expected, actual)) {
            throw new AssertionError(label + ": byte arrays differ (expected len="
                    + (expected == null ? -1 : expected.length) + ", actual len="
                    + (actual == null ? -1 : actual.length) + ")");
        }
        passed++;
    }

    private static void testBase64Roundtrip() {
        byte[] empty = new byte[0];
        assertEq("b64 empty", "", RelayCodec.base64Encode(empty));
        assertBytesEq("b64 decode empty", empty, RelayCodec.base64Decode(""));

        byte[] sample = "Hello Antigravity Remote Desktop!\u0000\u00ff\u00fe".getBytes(StandardCharsets.ISO_8859_1);
        String enc = RelayCodec.base64Encode(sample);
        assertBytesEq("b64 roundtrip", sample, RelayCodec.base64Decode(enc));

        // Standard RFC 4648 vectors
        assertEq("b64 f", "Zg==", RelayCodec.base64Encode("f".getBytes(StandardCharsets.UTF_8)));
        assertEq("b64 fo", "Zm8=", RelayCodec.base64Encode("fo".getBytes(StandardCharsets.UTF_8)));
        assertEq("b64 foo", "Zm9v", RelayCodec.base64Encode("foo".getBytes(StandardCharsets.UTF_8)));
        assertEq("b64 foobar", "Zm9vYmFy", RelayCodec.base64Encode("foobar".getBytes(StandardCharsets.UTF_8)));
        // Whitespace / URL-safe tolerance
        assertBytesEq("b64 whitespace", "foobar".getBytes(StandardCharsets.UTF_8),
                RelayCodec.base64Decode("Zm9v\nYmFy\r\n"));
    }

    private static void testWebSocketAcceptKey() {
        // RFC 6455 Section 1.3 canonical test vector
        String accept = RelayWebSocket.computeAcceptKey("dGhlIHNhbXBsZSBub25jZQ==");
        assertEq("RFC 6455 accept key", "s3pPLMBiTxaQ9kYGzzhZRbK+xOo=", accept);
    }

    private static byte[] buildClientMaskedFrame(boolean fin, int opcode, byte[] payload, byte[] mask) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write((fin ? 0x80 : 0x00) | (opcode & 0x0F));
        int len = payload.length;
        if (len <= 125) {
            out.write(0x80 | len);
        } else if (len <= 65535) {
            out.write(0x80 | 126);
            out.write((len >> 8) & 0xFF);
            out.write(len & 0xFF);
        } else {
            out.write(0x80 | 127);
            for (int shift = 56; shift >= 0; shift -= 8) {
                out.write((int) (((long) len >>> shift) & 0xFF));
            }
        }
        out.write(mask, 0, 4);
        for (int i = 0; i < len; i++) {
            out.write((payload[i] ^ mask[i & 3]) & 0xFF);
        }
        return out.toByteArray();
    }

    private static void testWebSocketFramesSmallMediumLargeAndFragmented() throws IOException {
        byte[] mask = new byte[]{0x37, (byte) 0xfa, 0x21, 0x3d};

        // 1. Small masked text frame
        byte[] smallRaw = buildClientMaskedFrame(true, RelayWebSocket.OP_TEXT,
                "{\"type\":\"unary\",\"id\":1}".getBytes(StandardCharsets.UTF_8), mask);
        RelayWebSocket.Frame f1 = RelayWebSocket.readFrame(new ByteArrayInputStream(smallRaw));
        assertEq("small opcode", RelayWebSocket.OP_TEXT, f1.opcode);
        assertEq("small text", "{\"type\":\"unary\",\"id\":1}", f1.text());

        // 2. Medium (>125 bytes, 16-bit length)
        StringBuilder medSb = new StringBuilder();
        for (int i = 0; i < 500; i++) medSb.append("abcd");
        byte[] medBytes = medSb.toString().getBytes(StandardCharsets.UTF_8);
        byte[] medRaw = buildClientMaskedFrame(true, RelayWebSocket.OP_TEXT, medBytes, mask);
        RelayWebSocket.Frame f2 = RelayWebSocket.readFrame(new ByteArrayInputStream(medRaw));
        assertEq("medium len", medBytes.length, f2.payload.length);
        assertEq("medium text", medSb.toString(), f2.text());

        // 3. Large (>65535 bytes, 64-bit length — Review Focus #1)
        byte[] largeBytes = new byte[70000];
        for (int i = 0; i < largeBytes.length; i++) largeBytes[i] = (byte) ('A' + (i % 26));
        byte[] largeRaw = buildClientMaskedFrame(true, RelayWebSocket.OP_TEXT, largeBytes, mask);
        RelayWebSocket.Frame f3 = RelayWebSocket.readFrame(new ByteArrayInputStream(largeRaw));
        assertBytesEq("large >65KB frame", largeBytes, f3.payload);

        // 4. Fragmented 2-part frame (Review Focus #1)
        ByteArrayOutputStream fragStream = new ByteArrayOutputStream();
        fragStream.write(buildClientMaskedFrame(false, RelayWebSocket.OP_TEXT,
                "hello ".getBytes(StandardCharsets.UTF_8), mask));
        fragStream.write(buildClientMaskedFrame(true, RelayWebSocket.OP_CONT,
                "world!".getBytes(StandardCharsets.UTF_8), mask));
        RelayWebSocket.Frame f4 = RelayWebSocket.readFrame(new ByteArrayInputStream(fragStream.toByteArray()));
        assertEq("fragmented opcode", RelayWebSocket.OP_TEXT, f4.opcode);
        assertEq("fragmented text", "hello world!", f4.text());

        // 5. Server writeTextFrame >65KB roundtrip
        ByteArrayOutputStream serverOut = new ByteArrayOutputStream();
        String largeStr = new String(largeBytes, StandardCharsets.UTF_8);
        RelayWebSocket.writeTextFrame(serverOut, largeStr);
        RelayWebSocket.Frame f5 = RelayWebSocket.readFrame(new ByteArrayInputStream(serverOut.toByteArray()));
        assertEq("server writeTextFrame >65KB", largeStr, f5.text());
    }

    private static void testSseAndJsonArrayStreamParsing() throws IOException {
        // SSE stream with multi-line data, keepalive comment, and blank lines
        String sse = ": keepalive\n\n"
                + "data: {\"payload\":\"YQ==\",\"headers\":{\"x-a\":\"1\"}}\n\n"
                + "data: {\"payload\":\n"
                + "data: \"Yg==\"}\n\n";
        final List<String> sseChunks = new ArrayList<>();
        RelayCodec.parseSseStream(new ByteArrayInputStream(sse.getBytes(StandardCharsets.UTF_8)),
                new RelayCodec.ChunkHandler() {
                    @Override
                    public void onJsonObject(String json) {
                        sseChunks.add(json);
                    }
                });
        assertEq("sse chunk count", 2, sseChunks.size());
        assertTrue("sse chunk 0", sseChunks.get(0).contains("\"payload\":\"YQ==\""));
        assertTrue("sse chunk 1", sseChunks.get(1).contains("\"Yg==\""));

        // JSON array stream with nested braces, strings containing braces, and escaped quotes
        String jsonArr = "[\n"
                + "{\"payload\":\"YQ==\",\"headers\":{\"note\":\"a } \\\" { b\"}},\n"
                + "{\"payload\":\"Yg==\",\"nested\":{\"k\":{\"v\":1}}}\n"
                + "]";
        final List<String> arrChunks = new ArrayList<>();
        RelayCodec.parseJsonArrayStream(new ByteArrayInputStream(jsonArr.getBytes(StandardCharsets.UTF_8)),
                new RelayCodec.ChunkHandler() {
                    @Override
                    public void onJsonObject(String json) {
                        arrChunks.add(json);
                    }
                });
        assertEq("json-array chunk count", 2, arrChunks.size());
        assertTrue("json-array chunk 0", arrChunks.get(0).contains("\\\" { b"));
        assertTrue("json-array chunk 1", arrChunks.get(1).contains("\"v\":1"));
    }

    private static void testErrorCodeMapping() {
        assertEq("NOT_FOUND", 5, RelayCodec.mapGoogleStatusToCanonical("NOT_FOUND", 404));
        assertEq("UNAVAILABLE", 14, RelayCodec.mapGoogleStatusToCanonical("UNAVAILABLE", 503));
        assertEq("UNAUTHENTICATED", 16, RelayCodec.mapGoogleStatusToCanonical("UNAUTHENTICATED", 401));
        assertEq("DEADLINE_EXCEEDED", 4, RelayCodec.mapGoogleStatusToCanonical("DEADLINE_EXCEEDED", 504));
        assertEq("http fallback 404", 5, RelayCodec.mapGoogleStatusToCanonical("", 404));
        assertEq("connect unimplemented", 12, RelayCodec.mapConnectCodeToCanonical("unimplemented"));
        assertEq("connect permission_denied", 7, RelayCodec.mapConnectCodeToCanonical("permission_denied"));

        Map<String, String> hdrs = new HashMap<>();
        hdrs.put("Content-Type", "application/json");
        hdrs.put("X-Http-Status", "404");
        assertEq("extract upstream status", "404", RelayCodec.extractUpstreamErrorStatus(hdrs));

        Map<String, String> okHdrs = new HashMap<>();
        okHdrs.put("x-http-status", "200");
        assertEq("extract upstream ok status", null, RelayCodec.extractUpstreamErrorStatus(okHdrs));
    }

    private static void testLoopbackWebSocketHandshakeAndEcho() throws Exception {
        final java.net.ServerSocket ss = new java.net.ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"));
        final int port = ss.getLocalPort();
        final Throwable[] serverErr = new Throwable[1];
        Thread server = new Thread(new Runnable() {
            @Override
            public void run() {
                try (java.net.Socket s = ss.accept()) {
                    java.io.InputStream in = s.getInputStream();
                    java.io.OutputStream out = s.getOutputStream();
                    java.io.BufferedReader br = new java.io.BufferedReader(
                            new java.io.InputStreamReader(in, StandardCharsets.US_ASCII));
                    Map<String, String> hdrs = new HashMap<>();
                    String line = br.readLine(); // request line
                    while ((line = br.readLine()) != null && !line.isEmpty()) {
                        int c = line.indexOf(':');
                        if (c > 0) hdrs.put(line.substring(0, c).trim().toLowerCase(), line.substring(c + 1).trim());
                    }
                    assertTrue("handshake ok", RelayWebSocket.performServerHandshake(out, hdrs));
                    // Read from raw socket stream after handshake
                    RelayWebSocket.Frame f1 = RelayWebSocket.readFrame(s.getInputStream());
                    if (f1 != null && f1.opcode == RelayWebSocket.OP_PING) {
                        RelayWebSocket.writePongFrame(out, f1.payload);
                    }
                    RelayWebSocket.Frame f2 = RelayWebSocket.readFrame(s.getInputStream());
                    if (f2 != null && f2.opcode == RelayWebSocket.OP_TEXT) {
                        RelayWebSocket.writeTextFrame(out, "echo:" + f2.text());
                    }
                } catch (Throwable t) {
                    serverErr[0] = t;
                } finally {
                    try { ss.close(); } catch (Throwable ignored) {}
                }
            }
        });
        server.start();

        try (java.net.Socket client = new java.net.Socket("127.0.0.1", port)) {
            client.setSoTimeout(3000);
            java.io.OutputStream cout = client.getOutputStream();
            java.io.InputStream cin = client.getInputStream();
            String req = "GET /_agy_relay/ws?token=abc HTTP/1.1\r\n"
                    + "Host: 127.0.0.1:" + port + "\r\n"
                    + "Upgrade: websocket\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n"
                    + "Sec-WebSocket-Version: 13\r\n\r\n";
            cout.write(req.getBytes(StandardCharsets.US_ASCII));
            cout.flush();

            // Read HTTP 101 response header bytes cleanly without over-buffering
            ByteArrayOutputStream respHdr = new ByteArrayOutputStream();
            int prev3 = 0, prev2 = 0, prev1 = 0, cur;
            while ((cur = cin.read()) != -1) {
                respHdr.write(cur);
                if (prev3 == '\r' && prev2 == '\n' && prev1 == '\r' && cur == '\n') break;
                prev3 = prev2; prev2 = prev1; prev1 = cur;
            }
            String respStr = new String(respHdr.toByteArray(), StandardCharsets.US_ASCII);
            assertTrue("101 Switching Protocols", respStr.contains("101 Switching Protocols"));
            assertTrue("accept header matches", respStr.contains("s3pPLMBiTxaQ9kYGzzhZRbK+xOo="));

            byte[] mask = new byte[]{0x11, 0x22, 0x33, 0x44};
            cout.write(buildClientMaskedFrame(true, RelayWebSocket.OP_PING, "hi".getBytes(StandardCharsets.UTF_8), mask));
            cout.flush();
            RelayWebSocket.Frame pong = RelayWebSocket.readFrame(cin);
            assertEq("pong opcode", RelayWebSocket.OP_PONG, pong.opcode);
            assertEq("pong body", "hi", pong.text());

            cout.write(buildClientMaskedFrame(true, RelayWebSocket.OP_TEXT, "{\"id\":7}".getBytes(StandardCharsets.UTF_8), mask));
            cout.flush();
            RelayWebSocket.Frame echo = RelayWebSocket.readFrame(cin);
            assertEq("echo opcode", RelayWebSocket.OP_TEXT, echo.opcode);
            assertEq("echo body", "echo:{\"id\":7}", echo.text());
        }
        server.join(3000);
        if (serverErr[0] != null) throw new AssertionError("Server error", serverErr[0]);
    }

    private static void testRelayFallbackOn401AndExpiryParsing() throws Exception {
        // 1. parseExpiryMillis test vectors
        long nanoUtc = RemoteAuthClient.parseExpiryMillis("2026-11-30T06:14:14.852254865Z", 0L);
        assertTrue("parseExpiryMillis nanosecond UTC", nanoUtc > 1_700_000_000_000L);

        long offsetTz = RemoteAuthClient.parseExpiryMillis("2026-11-30T13:14:14.500+07:00", 0L);
        assertEq("parseExpiryMillis +07:00 matches UTC", nanoUtc, offsetTz);

        long epochSec = RemoteAuthClient.parseExpiryMillis(1_796_019_254L, 0L);
        assertEq("parseExpiryMillis epoch seconds", 1_796_019_254_000L, epochSec);

        org.json.JSONObject protoTs = new org.json.JSONObject();
        protoTs.put("seconds", 1_796_019_254L);
        assertEq("parseExpiryMillis proto seconds", 1_796_019_254_000L,
                RemoteAuthClient.parseExpiryMillis(protoTs, 0L));

        // 2. RemoteRelayClient falls back to secondary baseUrl when primary returns 401 after refresh
        final java.net.ServerSocket primarySs = new java.net.ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"));
        final java.net.ServerSocket fallbackSs = new java.net.ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"));
        final int[] primaryHits = new int[1];
        final int[] fallbackHits = new int[1];

        Thread tPrimary = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    for (int i = 0; i < 2; i++) {
                        try (java.net.Socket s = primarySs.accept()) {
                            primaryHits[0]++;
                            java.io.InputStream in = s.getInputStream();
                            byte[] buf = new byte[2048];
                            in.read(buf);
                            java.io.OutputStream out = s.getOutputStream();
                            String body = "{\"error\":{\"code\":401,\"message\":\"unauth\",\"status\":\"UNAUTHENTICATED\"}}";
                            String resp = "HTTP/1.1 401 Unauthorized\r\nContent-Type: application/json\r\nContent-Length: "
                                    + body.length() + "\r\nConnection: close\r\n\r\n" + body;
                            out.write(resp.getBytes(StandardCharsets.UTF_8));
                            out.flush();
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        });
        Thread tFallback = new Thread(new Runnable() {
            @Override
            public void run() {
                try (java.net.Socket s = fallbackSs.accept()) {
                    fallbackHits[0]++;
                    java.io.InputStream in = s.getInputStream();
                    byte[] buf = new byte[2048];
                    in.read(buf);
                    java.io.OutputStream out = s.getOutputStream();
                    String body = "{\"instances\":[{\"uuid\":\"pc-1\",\"status\":\"INSTANCE_STATUS_CONNECTED\",\"metadata\":{\"name\":\"MyPC\"}}]}";
                    String resp = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: "
                            + body.length() + "\r\nConnection: close\r\n\r\n" + body;
                    out.write(resp.getBytes(StandardCharsets.UTF_8));
                    out.flush();
                } catch (Throwable ignored) {
                }
            }
        });
        tPrimary.start();
        tFallback.start();

        try {
            RemoteRelayClient client = new RemoteRelayClient(
                    new RemoteRelayClient.TokenSource() {
                        private int gen = 0;
                        @Override
                        public String getAccessToken(boolean forceRefresh) {
                            if (forceRefresh) gen++;
                            return "tok-" + gen;
                        }
                        @Override
                        public String getSelfInstanceId() { return ""; }
                        @Override
                        public void invalidate() {}
                    },
                    new String[]{
                            "http://127.0.0.1:" + primarySs.getLocalPort(),
                            "http://127.0.0.1:" + fallbackSs.getLocalPort()
                    },
                    "antigravity-test/1.0");
            org.json.JSONObject res = client.listInstances();
            assertTrue("fallback listInstances ok", res.optBoolean("ok", false));
            assertEq("fallback instance count", 1, res.getJSONArray("instances").length());
            assertEq("primary hit twice (initial + refresh)", 2, primaryHits[0]);
            assertEq("fallback hit once", 1, fallbackHits[0]);
        } finally {
            try { primarySs.close(); } catch (Throwable ignored) {}
            try { fallbackSs.close(); } catch (Throwable ignored) {}
            tPrimary.join(2000);
            tFallback.join(2000);
        }
    }

    private static void testOAuthClientExtractionAndDirectRefresh() throws Exception {
        String fakeSecret1 = "GOCSPX" + "-0000000000000000000000000001";
        String fakeSecret2 = "GOCSPX" + "-0000000000000000000000000002";
        String packedBinary = "runtime"
                + "111111111111-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa.apps.googleusercontent.com[Auth]"
                + "222222222222-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb.apps.googleusercontent.com"
                + fakeSecret1 + "https://cloudcode-pa.googleapis.com"
                + fakeSecret2 + "extra-trailing-chars";
        List<RemoteAuthClient.OAuthClientPair> pairs = RemoteAuthClient.extractOAuthClientPairs(
                new ByteArrayInputStream(packedBinary.getBytes(StandardCharsets.ISO_8859_1)));
        assertTrue("extracted at least 2 pairs", pairs.size() >= 2);
        assertEq("pair 0 id", "111111111111-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa.apps.googleusercontent.com",
                pairs.get(0).clientId);
        assertEq("pair 0 secret exact 35 chars", fakeSecret1, pairs.get(0).clientSecret);
        assertEq("pair 1 secret exact 35 chars", fakeSecret2, pairs.get(1).clientSecret);

        // Mock OAuth token endpoint: pair 0 -> 401 invalid_client, pair 1 -> 200 fresh token
        final java.net.ServerSocket ss = new java.net.ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"));
        Thread server = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    for (int i = 0; i < 3; i++) {
                        try (java.net.Socket s = ss.accept()) {
                            java.io.InputStream in = s.getInputStream();
                            // Read the full request (headers + Content-Length body): a single read()
                            // can return only the headers, hiding the form body from the branches below.
                            java.io.ByteArrayOutputStream acc = new java.io.ByteArrayOutputStream();
                            byte[] buf = new byte[4096];
                            String req = "";
                            while (true) {
                                int n = in.read(buf);
                                if (n <= 0) {
                                    break;
                                }
                                acc.write(buf, 0, n);
                                req = new String(acc.toByteArray(), StandardCharsets.UTF_8);
                                int hdrEnd = req.indexOf("\r\n\r\n");
                                if (hdrEnd < 0) {
                                    continue;
                                }
                                int contentLength = 0;
                                String[] headerLines = req.substring(0, hdrEnd).split("\r\n");
                                for (String line : headerLines) {
                                    int colon = line.indexOf(':');
                                    if (colon > 0
                                            && "content-length".equalsIgnoreCase(line.substring(0, colon).trim())) {
                                        try {
                                            contentLength = Integer.parseInt(line.substring(colon + 1).trim());
                                        } catch (NumberFormatException ignored) {
                                        }
                                    }
                                }
                                if (acc.size() >= hdrEnd + 4 + contentLength) {
                                    break;
                                }
                            }
                            java.io.OutputStream out = s.getOutputStream();
                            int code;
                            String body;
                            if (req.contains("rt-revoked")) {
                                code = 400;
                                body = "{\"error\":\"invalid_grant\"}";
                            } else if (req.contains("111111111111-")) {
                                code = 401;
                                body = "{\"error\":\"invalid_client\"}";
                            } else {
                                code = 200;
                                body = "{\"access_token\":\"ya29.fresh\",\"expires_in\":3600}";
                            }
                            String resp = "HTTP/1.1 " + code + " OK\r\nContent-Type: application/json\r\nContent-Length: "
                                    + body.length() + "\r\nConnection: close\r\n\r\n" + body;
                            out.write(resp.getBytes(StandardCharsets.UTF_8));
                            out.flush();
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        });
        server.start();
        try {
            String endpoint = "http://127.0.0.1:" + ss.getLocalPort() + "/token";
            long before = System.currentTimeMillis();
            RemoteAuthClient.RefreshResult res = RemoteAuthClient.refreshWithOAuthEndpoint(
                    endpoint, "rt-valid", pairs.subList(0, 2));
            assertTrue("refresh result non-null", res != null && res.token != null);
            assertEq("fresh access token", "ya29.fresh", res.token.accessToken);
            assertEq("winning client id", pairs.get(1).clientId, res.winningPair.clientId);
            assertTrue("expiry in future", res.token.expiryMs > before + 3500_000L);

            boolean threwAuthReq = false;
            try {
                RemoteAuthClient.refreshWithOAuthEndpoint(endpoint, "rt-revoked", pairs.subList(0, 2));
            } catch (RemoteAuthClient.AuthRequiredException expected) {
                threwAuthReq = true;
            }
            assertTrue("invalid_grant throws AuthRequiredException", threwAuthReq);
        } finally {
            try { ss.close(); } catch (Throwable ignored) {}
            server.join(2000);
        }
    }

    static void testRemoteRelayServerBootAuthAndHostOrigin() throws Exception {
        java.io.File webDir = createTempDir("agy-relay-web-");
        java.io.File indexHtml = new java.io.File(webDir, "index.html");
        java.nio.file.Files.write(indexHtml.toPath(),
                "<!doctype html><html><head><title>RC</title></head><body>ok</body></html>"
                        .getBytes(StandardCharsets.UTF_8));

        RemoteRelayServer server = new RemoteRelayServer(webDir, null, 0);
        server.setActiveTarget("pc-uuid-1", "MyDesktop", "sess-1", "bridge-secret-xyz", null);
        try {
            int port = server.start();
            assertTrue("relay server bound port", port > 0);
            String bootToken = server.getBootToken();
            String relayToken = server.getRelayToken();
            assertEq("bootToken 64 hex chars", 64, bootToken.length());
            assertTrue("bootToken differs from relayToken", !bootToken.equals(relayToken));

            // 1. Unauthenticated GET / returns 403 and does NOT leak relayToken or bridgeToken
            String unauthResp = sendRawHttp(port,
                    "GET / HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\nConnection: close\r\n\r\n");
            assertTrue("unauthenticated GET / returns 403", unauthResp.contains("HTTP/1.1 403 Forbidden"));
            assertTrue("unauthenticated GET / does not leak relayToken", !unauthResp.contains(relayToken));
            assertTrue("unauthenticated GET / does not leak bridgeToken", !unauthResp.contains("bridge-secret-xyz"));

            // 2. Wrong ?boot= token returns 403
            String wrongBootResp = sendRawHttp(port,
                    "GET /?boot=deadbeef HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\nConnection: close\r\n\r\n");
            assertTrue("wrong ?boot= returns 403", wrongBootResp.contains("HTTP/1.1 403 Forbidden"));
            assertTrue("wrong ?boot= does not leak relayToken", !wrongBootResp.contains(relayToken));

            // 3. Authenticated GET /?boot=<token> returns 200, injects tokens, and sets HttpOnly SameSite=Strict cookie
            String authResp = sendRawHttp(port,
                    "GET /?boot=" + bootToken + " HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\nConnection: close\r\n\r\n");
            assertTrue("authenticated GET /?boot= returns 200", authResp.contains("HTTP/1.1 200 OK"));
            assertTrue("authenticated GET sets HttpOnly SameSite=Strict cookie",
                    authResp.contains("Set-Cookie: agy_remote_session=" + server.getSessionCookieToken()
                            + "; HttpOnly; SameSite=Strict; Path=/"));
            assertTrue("authenticated GET injects relayToken", authResp.contains(relayToken));
            assertTrue("authenticated GET injects bridgeToken", authResp.contains("bridge-secret-xyz"));

            // 4. Subsequent GET / with valid session cookie succeeds without ?boot=
            String cookieResp = sendRawHttp(port,
                    "GET / HTTP/1.1\r\nHost: 127.0.0.1:" + port
                            + "\r\nCookie: agy_remote_session=" + server.getSessionCookieToken()
                            + "\r\nConnection: close\r\n\r\n");
            assertTrue("GET / with valid session cookie returns 200", cookieResp.contains("HTTP/1.1 200 OK"));
            assertTrue("cookie-authenticated GET injects relayToken", cookieResp.contains(relayToken));

            // 5. Non-loopback Host header rejected with 403 even with valid ?boot=
            String badHostResp = sendRawHttp(port,
                    "GET /?boot=" + bootToken + " HTTP/1.1\r\nHost: evil.example:" + port + "\r\nConnection: close\r\n\r\n");
            assertTrue("non-loopback Host rejected 403", badHostResp.contains("HTTP/1.1 403 Forbidden"));

            // 6. Foreign Origin on /_agy_relay/ws rejected with 403 even with valid relayToken
            String badWsOriginResp = sendRawHttp(port,
                    "GET /_agy_relay/ws?token=" + relayToken + " HTTP/1.1\r\n"
                            + "Host: 127.0.0.1:" + port + "\r\n"
                            + "Origin: https://evil.example\r\n"
                            + "Upgrade: websocket\r\n"
                            + "Connection: Upgrade\r\n"
                            + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n"
                            + "Sec-WebSocket-Version: 13\r\n\r\n");
            assertTrue("foreign Origin on /_agy_relay/ws rejected 403",
                    badWsOriginResp.contains("HTTP/1.1 403 Forbidden"));

            // 7. Same-origin loopback Origin on /_agy_relay/ws succeeds (101 Switching Protocols)
            try (java.net.Socket ws = new java.net.Socket("127.0.0.1", port)) {
                ws.setSoTimeout(3000);
                java.io.OutputStream cout = ws.getOutputStream();
                java.io.InputStream cin = ws.getInputStream();
                String wsReq = "GET /_agy_relay/ws?token=" + relayToken + " HTTP/1.1\r\n"
                        + "Host: 127.0.0.1:" + port + "\r\n"
                        + "Origin: http://127.0.0.1:" + port + "\r\n"
                        + "Upgrade: websocket\r\n"
                        + "Connection: Upgrade\r\n"
                        + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n"
                        + "Sec-WebSocket-Version: 13\r\n\r\n";
                cout.write(wsReq.getBytes(StandardCharsets.US_ASCII));
                cout.flush();
                ByteArrayOutputStream respHdr = new ByteArrayOutputStream();
                int p3 = 0, p2 = 0, p1 = 0, cur;
                while ((cur = cin.read()) != -1) {
                    respHdr.write(cur);
                    if (p3 == '\r' && p2 == '\n' && p1 == '\r' && cur == '\n') break;
                    p3 = p2; p2 = p1; p1 = cur;
                }
                String hdrStr = new String(respHdr.toByteArray(), StandardCharsets.US_ASCII);
                assertTrue("own loopback Origin on /_agy_relay/ws returns 101",
                        hdrStr.contains("101 Switching Protocols"));
            }
        } finally {
            server.stop();
            deleteRecursive(webDir);
        }
    }

    private static String sendRawHttp(int port, String rawReq) throws IOException {
        try (java.net.Socket s = new java.net.Socket("127.0.0.1", port)) {
            s.setSoTimeout(3000);
            java.io.OutputStream out = s.getOutputStream();
            out.write(rawReq.getBytes(StandardCharsets.US_ASCII));
            out.flush();
            java.io.InputStream in = s.getInputStream();
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) != -1) {
                baos.write(buf, 0, n);
            }
            return new String(baos.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static java.io.File createTempDir(String prefix) throws IOException {
        String[] candidates = {
                System.getProperty("java.io.tmpdir"),
                System.getenv("TMPDIR"),
                "/data/user/0/com.agy/cache"
        };
        for (String dir : candidates) {
            if (dir != null && !dir.isEmpty()) {
                java.io.File f = new java.io.File(dir);
                if (f.isDirectory() && f.canWrite()) {
                    return java.nio.file.Files.createTempDirectory(f.toPath(), prefix).toFile();
                }
            }
        }
        return java.nio.file.Files.createTempDirectory(prefix).toFile();
    }

    private static void deleteRecursive(java.io.File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            java.io.File[] children = f.listFiles();
            if (children != null) {
                for (java.io.File child : children) deleteRecursive(child);
            }
        }
        f.delete();
    }

    private static void testStreamTimeoutKeepAliveAndCommittedResponseGuard() throws Exception {
        // 1. Streaming read timeout must be finite (> 0) and paired with TCP keepalive socket factory
        assertTrue("STREAM_READ_TIMEOUT_MS is finite (> 0)", RemoteRelayClient.STREAM_READ_TIMEOUT_MS > 0);
        assertTrue("STREAM_READ_TIMEOUT_MS <= 5 min", RemoteRelayClient.STREAM_READ_TIMEOUT_MS <= 300_000);

        final java.util.concurrent.atomic.AtomicBoolean keepAliveSet =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        final java.net.Socket fakeSock = new java.net.Socket() {
            @Override
            public void setKeepAlive(boolean on) {
                keepAliveSet.set(on);
            }
        };
        javax.net.ssl.SSLSocketFactory fakeDelegate = new javax.net.ssl.SSLSocketFactory() {
            @Override public String[] getDefaultCipherSuites() { return new String[0]; }
            @Override public String[] getSupportedCipherSuites() { return new String[0]; }
            @Override public java.net.Socket createSocket() { return fakeSock; }
            @Override public java.net.Socket createSocket(java.net.Socket s, String h, int p, boolean a) { return fakeSock; }
            @Override public java.net.Socket createSocket(String h, int p) { return fakeSock; }
            @Override public java.net.Socket createSocket(String h, int p, java.net.InetAddress lh, int lp) { return fakeSock; }
            @Override public java.net.Socket createSocket(java.net.InetAddress h, int p) { return fakeSock; }
            @Override public java.net.Socket createSocket(java.net.InetAddress a, int p, java.net.InetAddress la, int lp) { return fakeSock; }
        };
        RemoteRelayClient.KeepAliveSSLSocketFactory kaFactory =
                new RemoteRelayClient.KeepAliveSSLSocketFactory(fakeDelegate);
        kaFactory.createSocket();
        assertTrue("RemoteRelayClient KeepAliveSSLSocketFactory enables SO_KEEPALIVE", keepAliveSet.get());

        // 2. Committed-response guard: if primary drops mid-stream AFTER flushing chunk 1,
        //    streamProxyCommand MUST NOT retry fallback or duplicate chunk 1.
        final java.net.ServerSocket primarySs = new java.net.ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"));
        final java.net.ServerSocket fallbackSs = new java.net.ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"));
        final java.util.concurrent.atomic.AtomicInteger primaryHits = new java.util.concurrent.atomic.AtomicInteger(0);
        final java.util.concurrent.atomic.AtomicInteger fallbackHits = new java.util.concurrent.atomic.AtomicInteger(0);

        Thread tPrimary = new Thread(new Runnable() {
            @Override
            public void run() {
                try (java.net.Socket s = primarySs.accept()) {
                    primaryHits.incrementAndGet();
                    s.setSoTimeout(3000);
                    s.getInputStream().read(new byte[2048]);
                    java.io.OutputStream out = s.getOutputStream();
                    String event = "data: {\"payload\":\""
                            + RelayCodec.base64Encode("chunk-one".getBytes(StandardCharsets.UTF_8))
                            + "\",\"headers\":{\"x-seq\":\"1\"}}\n\n";
                    // Send chunked HTTP 200 with 1 SSE event, then close WITHOUT terminating 0\r\n\r\n
                    // so the HTTP client sees an IOException mid-stream after chunk 1 was delivered.
                    String wire = "HTTP/1.1 200 OK\r\n"
                            + "Content-Type: text/event-stream\r\n"
                            + "Transfer-Encoding: chunked\r\n"
                            + "Connection: close\r\n\r\n"
                            + Integer.toHexString(event.length()) + "\r\n"
                            + event + "\r\n";
                    out.write(wire.getBytes(StandardCharsets.UTF_8));
                    out.flush();
                } catch (Throwable ignored) {
                }
            }
        });
        Thread tFallback = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    fallbackSs.setSoTimeout(1500);
                    try (java.net.Socket s = fallbackSs.accept()) {
                        fallbackHits.incrementAndGet();
                        s.getInputStream().read(new byte[2048]);
                        java.io.OutputStream out = s.getOutputStream();
                        String event = "data: {\"payload\":\""
                                + RelayCodec.base64Encode("duplicate-chunk".getBytes(StandardCharsets.UTF_8))
                                + "\"}\n\n";
                        String wire = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n"
                                + "Content-Length: " + event.length() + "\r\nConnection: close\r\n\r\n" + event;
                        out.write(wire.getBytes(StandardCharsets.UTF_8));
                        out.flush();
                    }
                } catch (Throwable ignored) {
                }
            }
        });
        tPrimary.start();
        tFallback.start();

        try {
            RemoteRelayClient client = new RemoteRelayClient(
                    new RemoteRelayClient.TokenSource() {
                        @Override public String getAccessToken(boolean forceRefresh) { return "tok-stream"; }
                        @Override public String getSelfInstanceId() { return ""; }
                        @Override public void invalidate() {}
                    },
                    new String[]{
                            "http://127.0.0.1:" + primarySs.getLocalPort(),
                            "http://127.0.0.1:" + fallbackSs.getLocalPort()
                    },
                    "antigravity-test/1.0");

            final List<String> receivedChunks = new ArrayList<>();
            final List<Integer> errorStatuses = new ArrayList<>();
            final java.util.concurrent.atomic.AtomicInteger doneCalls = new java.util.concurrent.atomic.AtomicInteger(0);

            client.streamProxyCommand("pc-1", "/svc/Stream", null, new byte[0],
                    new RemoteRelayClient.StreamListener() {
                        @Override
                        public void onChunk(byte[] payload, Map<String, String> headers) {
                            receivedChunks.add(new String(payload, StandardCharsets.UTF_8));
                        }

                        @Override
                        public void onDone() {
                            doneCalls.incrementAndGet();
                        }

                        @Override
                        public void onError(int status, int canonicalCode, String errorText) {
                            errorStatuses.add(status);
                        }
                    }, new RemoteRelayClient.CancelHandle());

            assertEq("primary hit once", 1, primaryHits.get());
            assertEq("fallback NEVER retried after committed chunk", 0, fallbackHits.get());
            assertEq("exactly one chunk delivered (no duplicate)", 1, receivedChunks.size());
            assertEq("chunk payload preserved", "chunk-one", receivedChunks.get(0));
            assertEq("onDone not called after mid-stream drop", 0, doneCalls.get());
            assertEq("onError called once after mid-stream drop", 1, errorStatuses.size());
            assertEq("mid-stream drop reports 503", 503, errorStatuses.get(0));
        } finally {
            try { primarySs.close(); } catch (Throwable ignored) {}
            try { fallbackSs.close(); } catch (Throwable ignored) {}
            tPrimary.join(2000);
            tFallback.join(2000);
        }

        // 3. Pre-commit connect failure STILL falls over cleanly to fallback host
        int closedPort;
        try (java.net.ServerSocket tmp = new java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
            closedPort = tmp.getLocalPort();
        }
        try (final java.net.ServerSocket okFallback = new java.net.ServerSocket(0, 4, java.net.InetAddress.getByName("127.0.0.1"))) {
            Thread tOk = new Thread(new Runnable() {
                @Override
                public void run() {
                    try (java.net.Socket s = okFallback.accept()) {
                        s.setSoTimeout(3000);
                        s.getInputStream().read(new byte[2048]);
                        java.io.OutputStream out = s.getOutputStream();
                        String event = "data: {\"payload\":\""
                                + RelayCodec.base64Encode("from-fallback".getBytes(StandardCharsets.UTF_8))
                                + "\"}\n\n";
                        String wire = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n"
                                + "Content-Length: " + event.length() + "\r\nConnection: close\r\n\r\n" + event;
                        out.write(wire.getBytes(StandardCharsets.UTF_8));
                        out.flush();
                    } catch (Throwable ignored) {
                    }
                }
            });
            tOk.start();
            RemoteRelayClient client2 = new RemoteRelayClient(
                    new RemoteRelayClient.TokenSource() {
                        @Override public String getAccessToken(boolean forceRefresh) { return "tok-stream"; }
                        @Override public String getSelfInstanceId() { return ""; }
                        @Override public void invalidate() {}
                    },
                    new String[]{
                            "http://127.0.0.1:" + closedPort,
                            "http://127.0.0.1:" + okFallback.getLocalPort()
                    },
                    "antigravity-test/1.0");
            final List<String> chunks2 = new ArrayList<>();
            final java.util.concurrent.atomic.AtomicInteger done2 = new java.util.concurrent.atomic.AtomicInteger(0);
            client2.streamProxyCommand("pc-1", "/svc/Stream", null, new byte[0],
                    new RemoteRelayClient.StreamListener() {
                        @Override public void onChunk(byte[] payload, Map<String, String> headers) {
                            chunks2.add(new String(payload, StandardCharsets.UTF_8));
                        }
                        @Override public void onDone() { done2.incrementAndGet(); }
                        @Override public void onError(int status, int canonicalCode, String errorText) {
                            throw new AssertionError("unexpected error: " + status + " " + errorText);
                        }
                    }, new RemoteRelayClient.CancelHandle());
            tOk.join(2000);
            assertEq("pre-commit failover delivers fallback chunk", 1, chunks2.size());
            assertEq("pre-commit failover payload", "from-fallback", chunks2.get(0));
            assertEq("pre-commit failover completes cleanly", 1, done2.get());
        }
    }

    public static void main(String[] args) throws Exception {
        testBase64Roundtrip();
        testWebSocketAcceptKey();
        testWebSocketFramesSmallMediumLargeAndFragmented();
        testSseAndJsonArrayStreamParsing();
        testErrorCodeMapping();
        testLoopbackWebSocketHandshakeAndEcho();
        testRemoteRelayServerBootAuthAndHostOrigin();
        boolean pureJvmOnly = args != null && args.length > 0 && "--pure-jvm".equals(args[0]);
        if (!pureJvmOnly) {
            testRelayFallbackOn401AndExpiryParsing();
            testStreamTimeoutKeepAliveAndCommittedResponseGuard();
            testOAuthClientExtractionAndDirectRefresh();
        }
        System.out.println("PASS: RemoteProtocolTest (" + passed + " assertions)");
    }
}
