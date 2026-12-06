package com.agy.ui.webview;

/**
 * Pure-JVM unit tests for {@link AgyWebChromeClient} WebView camera/mic permission
 * origin validation helpers.
 */
public final class WebPermissionOriginTest {

    private static int passed = 0;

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

    private static void testTrustedLoopbackOriginsAllowed() {
        assertTrue("exact https 127.0.0.1:45157",
                AgyWebChromeClient.isTrustedPermissionOriginUrl("https://127.0.0.1:45157", 45157));
        assertTrue("exact https 127.0.0.1:45157 with slash",
                AgyWebChromeClient.isTrustedPermissionOriginUrl("https://127.0.0.1:45157/", 45157));
        assertTrue("case-insensitive HTTPS scheme",
                AgyWebChromeClient.isTrustedPermissionOriginUrl("HTTPS://127.0.0.1:45157/", 45157));
        assertTrue("dev port 45158 matches expected 45158",
                AgyWebChromeClient.isTrustedPermissionOriginUrl("https://127.0.0.1:45158/", 45158));
        assertTrue("origin parts exact match",
                AgyWebChromeClient.isTrustedOriginParts("https", "127.0.0.1", null, 45157, 45157));
    }

    private static void testUntrustedOriginsDenied() {
        // Null / empty / whitespace / control chars
        assertFalse("null origin url",
                AgyWebChromeClient.isTrustedPermissionOriginUrl(null, 45157));
        assertFalse("null android Uri",
                AgyWebChromeClient.isTrustedPermissionOrigin(null, 45157));
        assertFalse("empty origin url",
                AgyWebChromeClient.isTrustedPermissionOriginUrl("", 45157));
        assertFalse("leading space",
                AgyWebChromeClient.isTrustedPermissionOriginUrl(" https://127.0.0.1:45157/", 45157));
        assertFalse("trailing newline",
                AgyWebChromeClient.isTrustedPermissionOriginUrl("https://127.0.0.1:45157/\n", 45157));

        // Arbitrary HTTPS iframes and host spoofs
        assertFalse("https://evil.com",
                AgyWebChromeClient.isTrustedPermissionOriginUrl("https://evil.com", 45157));
        assertFalse("https://evil.com:45157",
                AgyWebChromeClient.isTrustedPermissionOriginUrl("https://evil.com:45157/", 45157));
        assertFalse("subdomain spoof 127.0.0.1.evil.com",
                AgyWebChromeClient.isTrustedPermissionOriginUrl("https://127.0.0.1.evil.com:45157/", 45157));
        assertFalse("localhost instead of 127.0.0.1",
                AgyWebChromeClient.isTrustedPermissionOriginUrl("https://localhost:45157/", 45157));
        assertFalse("ipv6 loopback instead of 127.0.0.1",
                AgyWebChromeClient.isTrustedPermissionOriginUrl("https://[::1]:45157/", 45157));

        // Wrong scheme or wrong port
        assertFalse("http://127.0.0.1:9999 wrong scheme & port",
                AgyWebChromeClient.isTrustedPermissionOriginUrl("http://127.0.0.1:9999", 45157));
        assertFalse("http://127.0.0.1:45157 cleartext http",
                AgyWebChromeClient.isTrustedPermissionOriginUrl("http://127.0.0.1:45157/", 45157));
        assertFalse("https://127.0.0.1:9999 wrong port",
                AgyWebChromeClient.isTrustedPermissionOriginUrl("https://127.0.0.1:9999/", 45157));
        assertFalse("https://127.0.0.1:45158 wrong port",
                AgyWebChromeClient.isTrustedPermissionOriginUrl("https://127.0.0.1:45158/", 45157));
        assertFalse("missing explicit port",
                AgyWebChromeClient.isTrustedPermissionOriginUrl("https://127.0.0.1/", 45157));

        // UserInfo / authority tricks
        assertFalse("userInfo present",
                AgyWebChromeClient.isTrustedPermissionOriginUrl("https://user@127.0.0.1:45157/", 45157));
        assertFalse("empty userInfo",
                AgyWebChromeClient.isTrustedPermissionOriginUrl("https://@127.0.0.1:45157/", 45157));
        assertFalse("authority spoof with @evil.com",
                AgyWebChromeClient.isTrustedPermissionOriginUrl("https://127.0.0.1:45157@evil.com/", 45157));

        // Special/opaque schemes
        assertFalse("file://",
                AgyWebChromeClient.isTrustedPermissionOriginUrl("file://", 45157));
        assertFalse("file:///etc/passwd",
                AgyWebChromeClient.isTrustedPermissionOriginUrl("file:///etc/passwd", 45157));
        assertFalse("file://127.0.0.1:45157/index.html",
                AgyWebChromeClient.isTrustedPermissionOriginUrl("file://127.0.0.1:45157/index.html", 45157));
        assertFalse("about:blank",
                AgyWebChromeClient.isTrustedPermissionOriginUrl("about:blank", 45157));
        assertFalse("javascript:alert(1)",
                AgyWebChromeClient.isTrustedPermissionOriginUrl("javascript:alert(1)", 45157));
        assertFalse("data:text/html,hi",
                AgyWebChromeClient.isTrustedPermissionOriginUrl("data:text/html,hi", 45157));
        assertFalse("malformed URI",
                AgyWebChromeClient.isTrustedPermissionOriginUrl("https://127.0.0.1:notaport/", 45157));

        // Invalid expectedPort must fail closed
        assertFalse("expectedPort 0",
                AgyWebChromeClient.isTrustedPermissionOriginUrl("https://127.0.0.1:45157/", 0));
        assertFalse("expectedPort -1",
                AgyWebChromeClient.isTrustedPermissionOriginUrl("https://127.0.0.1/", -1));
        assertFalse("expectedPort > 65535",
                AgyWebChromeClient.isTrustedPermissionOriginUrl("https://127.0.0.1:45157/", 70000));
        assertFalse("parts with non-null userInfo",
                AgyWebChromeClient.isTrustedOriginParts("https", "127.0.0.1", "u", 45157, 45157));
        assertFalse("parts with invalid expectedPort -1",
                AgyWebChromeClient.isTrustedOriginParts("https", "127.0.0.1", null, -1, -1));
    }

    private static void testRemoteRelayOriginValidation() {
        // Exact remote relay HTTP loopback origins allowed for relay matcher
        assertTrue("exact remote relay http 127.0.0.1:45162",
                AgyWebChromeClient.isTrustedRemoteRelayOriginUrl("http://127.0.0.1:45162", 45162));
        assertTrue("exact remote relay http 127.0.0.1:45162 with slash",
                AgyWebChromeClient.isTrustedRemoteRelayOriginUrl("http://127.0.0.1:45162/", 45162));
        assertTrue("case-insensitive HTTP scheme for relay",
                AgyWebChromeClient.isTrustedRemoteRelayOriginUrl("HTTP://127.0.0.1:45162/", 45162));
        assertTrue("fallback remote relay port 45164",
                AgyWebChromeClient.isTrustedRemoteRelayOriginUrl("http://127.0.0.1:45164/", 45164));
        assertTrue("remote relay parts exact match",
                AgyWebChromeClient.isTrustedRemoteRelayOriginParts("http", "127.0.0.1", null, 45162, 45162));

        // Core HTTPS validator MUST still reject remote relay HTTP origin
        assertFalse("core HTTPS validator rejects http://127.0.0.1:45162/",
                AgyWebChromeClient.isTrustedPermissionOriginUrl("http://127.0.0.1:45162/", 45157));
        assertFalse("core HTTPS validator rejects http://127.0.0.1:45162/ even with port 45162",
                AgyWebChromeClient.isTrustedPermissionOriginUrl("http://127.0.0.1:45162/", 45162));

        // Remote relay validator MUST reject wrong scheme, wrong port, non-127.0.0.1, userInfo, opaque/null
        assertFalse("relay rejects null url",
                AgyWebChromeClient.isTrustedRemoteRelayOriginUrl(null, 45162));
        assertFalse("relay rejects null Uri",
                AgyWebChromeClient.isTrustedRemoteRelayOrigin(null, 45162));
        assertFalse("relay rejects https scheme",
                AgyWebChromeClient.isTrustedRemoteRelayOriginUrl("https://127.0.0.1:45162/", 45162));
        assertFalse("relay rejects core origin",
                AgyWebChromeClient.isTrustedRemoteRelayOriginUrl("https://127.0.0.1:45157/", 45162));
        assertFalse("relay rejects wrong port 45164 when active is 45162",
                AgyWebChromeClient.isTrustedRemoteRelayOriginUrl("http://127.0.0.1:45164/", 45162));
        assertFalse("relay rejects wrong port 9999",
                AgyWebChromeClient.isTrustedRemoteRelayOriginUrl("http://127.0.0.1:9999/", 45162));
        assertFalse("relay rejects localhost",
                AgyWebChromeClient.isTrustedRemoteRelayOriginUrl("http://localhost:45162/", 45162));
        assertFalse("relay rejects evil.com",
                AgyWebChromeClient.isTrustedRemoteRelayOriginUrl("http://evil.com:45162/", 45162));
        assertFalse("relay rejects userInfo",
                AgyWebChromeClient.isTrustedRemoteRelayOriginUrl("http://user@127.0.0.1:45162/", 45162));
        assertFalse("relay rejects empty userInfo",
                AgyWebChromeClient.isTrustedRemoteRelayOriginUrl("http://@127.0.0.1:45162/", 45162));
        assertFalse("relay rejects about:blank",
                AgyWebChromeClient.isTrustedRemoteRelayOriginUrl("about:blank", 45162));
        assertFalse("relay rejects file://",
                AgyWebChromeClient.isTrustedRemoteRelayOriginUrl("file:///etc/passwd", 45162));
        assertFalse("relay rejects inactive port -1",
                AgyWebChromeClient.isTrustedRemoteRelayOriginUrl("http://127.0.0.1:45162/", -1));
        assertFalse("relay rejects port 0",
                AgyWebChromeClient.isTrustedRemoteRelayOriginUrl("http://127.0.0.1:45162/", 0));

        // Combined MainActivity validator: relay origin only allowed while active
        assertTrue("app allows core when relay inactive",
                AgyWebChromeClient.isTrustedAppPermissionOriginUrl("https://127.0.0.1:45157/", 45157, -1));
        assertFalse("app denies relay when relay inactive (-1)",
                AgyWebChromeClient.isTrustedAppPermissionOriginUrl("http://127.0.0.1:45162/", 45157, -1));
        assertTrue("app allows core when relay active",
                AgyWebChromeClient.isTrustedAppPermissionOriginUrl("https://127.0.0.1:45157/", 45157, 45162));
        assertTrue("app allows exact active relay port",
                AgyWebChromeClient.isTrustedAppPermissionOriginUrl("http://127.0.0.1:45162/", 45157, 45162));
        assertFalse("app denies different relay port when relay active",
                AgyWebChromeClient.isTrustedAppPermissionOriginUrl("http://127.0.0.1:45164/", 45157, 45162));
        assertFalse("app denies evil.com even when relay active",
                AgyWebChromeClient.isTrustedAppPermissionOriginUrl("https://evil.com/", 45157, 45162));
        assertFalse("app denies null Uri",
                AgyWebChromeClient.isTrustedAppPermissionOrigin(null, 45157, 45162));
    }

    public static void main(String[] args) {
        testTrustedLoopbackOriginsAllowed();
        testUntrustedOriginsDenied();
        testRemoteRelayOriginValidation();
        System.out.println("WebPermissionOriginTest: ALL " + passed + " ASSERTIONS PASSED");
    }
}
