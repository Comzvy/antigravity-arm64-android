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

    public static void main(String[] args) {
        testHostAndPortGuards();
        testContentTypeParsing();
        testCookieAndReasonHelpers();
        testSwipeBridgeHtmlInjection();
        System.out.println("SidecarAuthProxyTest: ALL " + passed + " ASSERTIONS PASSED");
    }
}
