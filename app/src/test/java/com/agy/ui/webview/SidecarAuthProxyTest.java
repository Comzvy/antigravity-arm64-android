package com.agy.ui.webview;

/**
 * Pure-JVM unit tests for {@link SidecarAuthProxy} pure-Java routing,
 * MIME/charset splitting, cookie merging, and reason-phrase helpers.
 */
public final class SidecarAuthProxyTest {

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

    private static void testHostAndPortGuards() {
        assertTrue("localhost", SidecarAuthProxy.isLoopbackSidecarHost("localhost"));
        assertTrue("LOCALHOST case", SidecarAuthProxy.isLoopbackSidecarHost("LOCALHOST"));
        assertTrue("127.0.0.1", SidecarAuthProxy.isLoopbackSidecarHost("127.0.0.1"));
        assertFalse("example.com", SidecarAuthProxy.isLoopbackSidecarHost("example.com"));
        assertFalse("null host", SidecarAuthProxy.isLoopbackSidecarHost(null));

        assertTrue("valid sidecar port", SidecarAuthProxy.isAllowedSidecarPort(33573, 45157, 45160));
        assertFalse("reject core port", SidecarAuthProxy.isAllowedSidecarPort(45157, 45157, 45160));
        assertFalse("reject gateway port", SidecarAuthProxy.isAllowedSidecarPort(45160, 45157, 45160));
        assertFalse("reject -1 port", SidecarAuthProxy.isAllowedSidecarPort(-1, 45157, 45160));
        assertFalse("reject 0 port", SidecarAuthProxy.isAllowedSidecarPort(0, 45157, 45160));
        assertFalse("reject >65535 port", SidecarAuthProxy.isAllowedSidecarPort(70000, 45157, 45160));
    }

    private static void testContentTypeParsing() {
        String[] css = SidecarAuthProxy.parseContentTypeHeader("text/css; charset=utf-8", "/styles.css");
        assertEq("css mime", "text/css", css[0]);
        assertEq("css charset", "utf-8", css[1]);

        String[] js = SidecarAuthProxy.parseContentTypeHeader("application/javascript", "/app.js");
        assertEq("js mime", "application/javascript", js[0]);
        assertEq("js default charset", "UTF-8", js[1]);

        String[] fallbackCss = SidecarAuthProxy.parseContentTypeHeader("", "/hive.css");
        assertEq("fallback css mime", "text/css", fallbackCss[0]);
        assertEq("fallback css charset", "UTF-8", fallbackCss[1]);

        String[] png = SidecarAuthProxy.parseContentTypeHeader("image/png", "/frame.png");
        assertEq("png mime", "image/png", png[0]);
        assertEq("png binary charset null", null, png[1]);
    }

    private static void testCookieAndReasonHelpers() {
        assertEq("extract cookie nv",
                "agy_ui_session=abc123",
                SidecarAuthProxy.extractCookieNameValue("agy_ui_session=abc123; Path=/; HttpOnly; SameSite=Strict"));
        assertEq("empty cookie on invalid", "", SidecarAuthProxy.extractCookieNameValue("invalid_no_eq"));

        String merged = SidecarAuthProxy.mergeCookieHeader("foo=1; agy_ui_session=old", "agy_ui_session=new");
        assertEq("merge updates existing cookie", "foo=1; agy_ui_session=new", merged);

        assertEq("sanitize empty 200", "OK", SidecarAuthProxy.sanitizeReasonPhrase(200, ""));
        assertEq("sanitize null 302", "Redirect", SidecarAuthProxy.sanitizeReasonPhrase(302, null));
        assertEq("sanitize null 401", "Error", SidecarAuthProxy.sanitizeReasonPhrase(401, null));
        assertEq("preserve custom reason", "Unauthorized", SidecarAuthProxy.sanitizeReasonPhrase(401, "Unauthorized"));
    }

    private static void testSwipeBridgeHtmlInjection() {
        assertTrue("swipe bridge route matches",
                SidecarAuthProxy.isSwipeBridgePath(SidecarAuthProxy.SWIPE_BRIDGE_PATH));
        assertFalse("normal route rejected", SidecarAuthProxy.isSwipeBridgePath("/app.js"));
        assertFalse("null route rejected", SidecarAuthProxy.isSwipeBridgePath(null));

        byte[] sample = "<!DOCTYPE html><html><head><title>Swarm</title></head><body>ok</body></html>"
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] injected = SidecarAuthProxy.injectSwipeBridgeIntoHtml(sample, "UTF-8");
        String out = new String(injected, java.nio.charset.StandardCharsets.UTF_8);
        assertTrue("script tag inserted before </head>",
                out.contains("<title>Swarm</title>" + SidecarAuthProxy.SWIPE_BRIDGE_SCRIPT_TAG + "</head>"));

        // Idempotent: calling twice does not duplicate the script tag
        byte[] twice = SidecarAuthProxy.injectSwipeBridgeIntoHtml(injected, "UTF-8");
        String outTwice = new String(twice, java.nio.charset.StandardCharsets.UTF_8);
        assertEq("idempotent injection", out, outTwice);

        // Fallback when no </head> exists
        byte[] bodyOnly = "<html><body>hello</body></html>"
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String bodyOut = new String(SidecarAuthProxy.injectSwipeBridgeIntoHtml(bodyOnly, "UTF-8"),
                java.nio.charset.StandardCharsets.UTF_8);
        assertTrue("fallback before </body>",
                bodyOut.contains("hello" + SidecarAuthProxy.SWIPE_BRIDGE_SCRIPT_TAG + "</body>"));

        // Verify bridge script posts both toggle-aux-pane and __ag_sidecar_swipe messages
        assertTrue("bridge posts toggle-aux-pane",
                SidecarAuthProxy.SIDECAR_SWIPE_BRIDGE_JS.contains("toggle-aux-pane"));
        assertTrue("bridge posts __ag_sidecar_swipe",
                SidecarAuthProxy.SIDECAR_SWIPE_BRIDGE_JS.contains("__ag_sidecar_swipe"));
    }

    private static void testSseTimeoutDetectionAndConnectionConfig() throws Exception {
        assertTrue("connect timeout stays tight (<= 15s)",
                SidecarAuthProxy.CONNECT_TIMEOUT_MS > 0 && SidecarAuthProxy.CONNECT_TIMEOUT_MS <= 15_000);
        assertTrue("SSE read timeout exceeds 15s default",
                SidecarAuthProxy.SSE_READ_TIMEOUT_MS > SidecarAuthProxy.READ_TIMEOUT_MS);

        java.util.Map<String, String> jsonHdrs = new java.util.HashMap<>();
        jsonHdrs.put("Accept", "application/json");
        assertFalse("application/json is not SSE", SidecarAuthProxy.isSseRequest(jsonHdrs));
        assertEq("normal request gets 15s read timeout",
                SidecarAuthProxy.READ_TIMEOUT_MS,
                SidecarAuthProxy.resolveReadTimeoutMs(jsonHdrs, null));

        java.util.Map<String, String> sseAcceptHdrs = new java.util.HashMap<>();
        sseAcceptHdrs.put("accept", "text/event-stream, */*;q=0.1");
        assertTrue("Accept: text/event-stream detected as SSE", SidecarAuthProxy.isSseRequest(sseAcceptHdrs));
        assertEq("SSE Accept gets streaming read timeout",
                SidecarAuthProxy.SSE_READ_TIMEOUT_MS,
                SidecarAuthProxy.resolveReadTimeoutMs(sseAcceptHdrs, null));

        java.util.Map<String, String> lastEventHdrs = new java.util.HashMap<>();
        lastEventHdrs.put("Last-Event-ID", "evt-42");
        assertTrue("Last-Event-ID detected as SSE", SidecarAuthProxy.isSseRequest(lastEventHdrs));
        assertEq("Last-Event-ID gets streaming read timeout",
                SidecarAuthProxy.SSE_READ_TIMEOUT_MS,
                SidecarAuthProxy.resolveReadTimeoutMs(lastEventHdrs, null));

        assertEq("response text/event-stream upgrades timeout even without Accept header",
                SidecarAuthProxy.SSE_READ_TIMEOUT_MS,
                SidecarAuthProxy.resolveReadTimeoutMs(jsonHdrs, "text/event-stream"));

        // Verify actual HttpURLConnection timeout wiring via openSidecarConnection & applySseResponseTimeoutIfNeeded
        java.net.HttpURLConnection normalConn = SidecarAuthProxy.openSidecarConnection(
                "http://127.0.0.1:33573/api/state", "GET", jsonHdrs, "tok", null, "127.0.0.1", 33573, "/api/state");
        try {
            assertEq("normal conn connect timeout", SidecarAuthProxy.CONNECT_TIMEOUT_MS, normalConn.getConnectTimeout());
            assertEq("normal conn read timeout", SidecarAuthProxy.READ_TIMEOUT_MS, normalConn.getReadTimeout());
            SidecarAuthProxy.applySseResponseTimeoutIfNeeded(normalConn, "text/event-stream");
            assertEq("response-detected SSE upgrades conn read timeout",
                    SidecarAuthProxy.SSE_READ_TIMEOUT_MS, normalConn.getReadTimeout());
        } finally {
            normalConn.disconnect();
        }

        java.net.HttpURLConnection sseConn = SidecarAuthProxy.openSidecarConnection(
                "http://127.0.0.1:33573/events", "GET", sseAcceptHdrs, "tok", null, "127.0.0.1", 33573, "/events");
        try {
            assertEq("SSE conn keeps tight connect timeout", SidecarAuthProxy.CONNECT_TIMEOUT_MS, sseConn.getConnectTimeout());
            assertEq("SSE conn starts with streaming read timeout",
                    SidecarAuthProxy.SSE_READ_TIMEOUT_MS, sseConn.getReadTimeout());
        } finally {
            sseConn.disconnect();
        }
    }

    private static void testBoundedReadAllBytesAndSizeCap() throws Exception {
        assertEq("default response cap is 16 MiB", 16 * 1024 * 1024, SidecarAuthProxy.MAX_RESPONSE_BYTES);
        assertEq("oversized response status is 502", 502, SidecarAuthProxy.OVERSIZED_RESPONSE_STATUS);
        assertFalse("unknown Content-Length (-1) not oversized", SidecarAuthProxy.isContentLengthOversized(-1L));
        assertFalse("exact 16 MiB Content-Length allowed",
                SidecarAuthProxy.isContentLengthOversized(SidecarAuthProxy.MAX_RESPONSE_BYTES));
        assertTrue("16 MiB + 1 Content-Length rejected",
                SidecarAuthProxy.isContentLengthOversized((long) SidecarAuthProxy.MAX_RESPONSE_BYTES + 1L));

        assertEq("null stream yields empty bytes", 0, SidecarAuthProxy.readAllBytesBounded(null, 1024).length);

        byte[] exact = new byte[1024];
        java.util.Arrays.fill(exact, (byte) 'A');
        byte[] gotExact = SidecarAuthProxy.readAllBytesBounded(new java.io.ByteArrayInputStream(exact), 1024);
        assertEq("exact limit read succeeds", 1024, gotExact.length);

        byte[] overByOne = new byte[1025];
        boolean threwOver = false;
        try {
            SidecarAuthProxy.readAllBytesBounded(new java.io.ByteArrayInputStream(overByOne), 1024);
        } catch (SidecarAuthProxy.ResponseTooLargeException expected) {
            threwOver = true;
            assertEq("exception records limitBytes", 1024, expected.limitBytes);
        }
        assertTrue("limit + 1 throws ResponseTooLargeException", threwOver);

        // Infinite synthetic stream must abort quickly with ResponseTooLargeException without OOM
        final int[] readsPerformed = new int[]{0};
        java.io.InputStream infiniteStream = new java.io.InputStream() {
            @Override
            public int read() {
                readsPerformed[0]++;
                return 'X';
            }

            @Override
            public int read(byte[] b, int off, int len) {
                readsPerformed[0]++;
                java.util.Arrays.fill(b, off, off + len, (byte) 'X');
                return len;
            }
        };
        boolean threwInfinite = false;
        try {
            SidecarAuthProxy.readAllBytesBounded(infiniteStream, 32 * 1024);
        } catch (SidecarAuthProxy.ResponseTooLargeException expected) {
            threwInfinite = true;
        }
        assertTrue("infinite stream aborted by size cap", threwInfinite);
        assertTrue("stopped reading promptly within cap", readsPerformed[0] <= 6);
    }

    public static void main(String[] args) throws Exception {
        testHostAndPortGuards();
        testContentTypeParsing();
        testCookieAndReasonHelpers();
        testSwipeBridgeHtmlInjection();
        testSseTimeoutDetectionAndConnectionConfig();
        testBoundedReadAllBytesAndSizeCap();
        System.out.println("SidecarAuthProxyTest: ALL " + passed + " ASSERTIONS PASSED");
    }
}
