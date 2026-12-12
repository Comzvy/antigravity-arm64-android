package com.agy.remote;

import com.agy.ai.CloudCodeHybridProxy;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Pure-JVM unit & integration test suite for Issue #2 (Remote Desktop Android BYOK):
 * <ul>
 *   <li>{@link RemoteByokLanServer}: isolated socket, constant-time path token, Origin/Sec-Fetch-Site/CORS
 *       rejection, stripped path delegation, chunked request body, LAN IP prioritization &amp; cellular
 *       exclusion, and host override validation.</li>
 *   <li>{@link RemoteDesktopManager}: Remote BYOK prefs parsing, normalization, and injection rejection.</li>
 *   <li>{@link RemoteWorkspaceBridge}: token-gating across all 4 BYOK methods and secret redaction.</li>
 *   <li>{@link RemoteByokCoordinator}: POSIX &amp; Windows {@code file://} URI builder, canonical reset URL
 *       constant ({@code https://daily-cloudcode-pa.googleapis.com}, NEVER {@code ""}), terminal command
 *       PTY-echo immunity, ConnectRPC 5-byte streaming framing, ConPTY ANSI parsing, Boq relay rejection
 *       detection, BYOK model counting, and diagnostic secret redaction.</li>
 *   <li>{@link CloudCodeHybridProxy}: {@code strictOAuthPassthrough} public authorization contract.</li>
 * </ul>
 */
public final class RemoteByokTest {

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

    private static void assertNull(String label, Object actual) {
        if (actual != null) {
            throw new AssertionError(label + ": expected null but got <" + actual + ">");
        }
        passed++;
    }

    private static String sendRawHttp(int port, String rawRequest) throws IOException {
        try (Socket sock = new Socket("127.0.0.1", port)) {
            sock.setSoTimeout(3000);
            OutputStream out = sock.getOutputStream();
            out.write(rawRequest.getBytes(StandardCharsets.UTF_8));
            out.flush();
            InputStream in = sock.getInputStream();
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) != -1) {
                baos.write(buf, 0, n);
            }
            return new String(baos.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static void testResetUrlConstantAndStrictOAuthPublicContract() {
        assertEq("DEFAULT_CLOUDCODE_RESET_URL must match canonical Google endpoint",
                "https://daily-cloudcode-pa.googleapis.com",
                RemoteByokCoordinator.DEFAULT_CLOUDCODE_RESET_URL);
        assertFalse("DEFAULT_CLOUDCODE_RESET_URL must NEVER be empty",
                RemoteByokCoordinator.DEFAULT_CLOUDCODE_RESET_URL.trim().isEmpty());
        assertEq("CloudCodeHybridProxy.DEFAULT_CLOUDCODE_URL matches",
                RemoteByokCoordinator.DEFAULT_CLOUDCODE_RESET_URL,
                CloudCodeHybridProxy.DEFAULT_CLOUDCODE_URL);

        // Strict OAuth passthrough preserves Desktop Bearer header even when Android override token exists
        assertEq("strict OAuth passthrough ignores Android override token",
                "Bearer desktop-ya29-token",
                CloudCodeHybridProxy.resolveEffectiveAuthorizationHeader(
                        "Bearer desktop-ya29-token", "android-override-ya29", true));
        assertEq("local mode applies Android override token when non-empty",
                "Bearer android-override-ya29",
                CloudCodeHybridProxy.resolveEffectiveAuthorizationHeader(
                        "Bearer desktop-ya29-token", "android-override-ya29", false));
    }

    private static void testLanServerHostValidationAndIpPrioritization() {
        // Host validation
        assertEq("empty host override", "", RemoteByokLanServer.sanitizeLanHostOverride(""));
        assertEq("whitespace host override", "", RemoteByokLanServer.sanitizeLanHostOverride("   "));
        assertEq("valid IPv4", "192.168.1.42", RemoteByokLanServer.sanitizeLanHostOverride("  192.168.1.42  "));
        assertEq("valid Tailscale CGNAT", "100.88.12.3", RemoteByokLanServer.sanitizeLanHostOverride("100.88.12.3"));
        assertEq("valid adb reverse loopback", "127.0.0.1", RemoteByokLanServer.sanitizeLanHostOverride("127.0.0.1"));
        assertEq("valid hostname", "pixel-9.tailnet.ts.net",
                RemoteByokLanServer.sanitizeLanHostOverride("pixel-9.tailnet.ts.net"));
        assertEq("valid IPv6 bare", "fd7a:115c:a1e0::1",
                RemoteByokLanServer.sanitizeLanHostOverride("fd7a:115c:a1e0::1"));
        assertEq("valid IPv6 bracketed unwrapped", "fd7a:115c:a1e0::1",
                RemoteByokLanServer.sanitizeLanHostOverride("[fd7a:115c:a1e0::1]"));

        // Injection / invalid hosts rejected
        assertNull("reject URL scheme", RemoteByokLanServer.sanitizeLanHostOverride("http://192.168.1.5"));
        assertNull("reject path injection", RemoteByokLanServer.sanitizeLanHostOverride("192.168.1.5/evil"));
        assertNull("reject userinfo injection", RemoteByokLanServer.sanitizeLanHostOverride("user@192.168.1.5"));
        assertNull("reject port suffix", RemoteByokLanServer.sanitizeLanHostOverride("192.168.1.5:8080"));
        assertNull("reject query injection", RemoteByokLanServer.sanitizeLanHostOverride("192.168.1.5?a=1"));
        assertNull("reject CRLF injection", RemoteByokLanServer.sanitizeLanHostOverride("192.168.1.5\r\nX: y"));
        assertNull("reject space", RemoteByokLanServer.sanitizeLanHostOverride("192.168.1.5 evil"));
        assertNull("reject out-of-range octet", RemoteByokLanServer.sanitizeLanHostOverride("192.168.1.256"));
        assertNull("reject leading dash hostname", RemoteByokLanServer.sanitizeLanHostOverride("-bad.local"));

        // URL formatting + token redaction
        assertEq("IPv4 actual URL",
                "http://192.168.1.5:45171/cloudcode/abc123",
                RemoteByokLanServer.buildActualCloudCodeUrl("192.168.1.5", 45171, "abc123"));
        assertEq("IPv4 redacted URL never contains token",
                "http://192.168.1.5:45171/cloudcode/<token>",
                RemoteByokLanServer.buildRedactedCloudCodeUrl("192.168.1.5", 45171));
        assertEq("IPv6 redacted URL brackets host",
                "http://[fd7a:115c:a1e0::1]:45171/cloudcode/<token>",
                RemoteByokLanServer.buildRedactedCloudCodeUrl("fd7a:115c:a1e0::1", 45171));

        // LAN IP prioritization & cellular carrier exclusion
        List<RemoteByokLanServer.InterfaceCandidate> cands = Arrays.asList(
                new RemoteByokLanServer.InterfaceCandidate("rmnet_data0", "100.70.1.5"),
                new RemoteByokLanServer.InterfaceCandidate("ccmni0", "10.20.30.40"),
                new RemoteByokLanServer.InterfaceCandidate("lo", "127.0.0.1"),
                new RemoteByokLanServer.InterfaceCandidate("wlan0", "169.254.1.2"),
                new RemoteByokLanServer.InterfaceCandidate("eth0", "172.16.0.9"),
                new RemoteByokLanServer.InterfaceCandidate("wlan0", "192.168.1.25"),
                new RemoteByokLanServer.InterfaceCandidate("tun0", "100.88.42.7"),
                new RemoteByokLanServer.InterfaceCandidate("ap0", "192.168.43.1")
        );
        List<String> ranked = RemoteByokLanServer.prioritizeLanCandidates(cands);
        assertEq("ranked count excludes cellular/loopback/link-local", 4, ranked.size());
        assertEq("rank 0 is Tailscale/CGNAT tun0", "100.88.42.7", ranked.get(0));
        assertEq("rank 1 is Wi-Fi/Hotspot RFC1918", "192.168.1.25", ranked.get(1));
        assertEq("rank 2 is Hotspot ap0 RFC1918", "192.168.43.1", ranked.get(2));
        assertEq("rank 3 is Ethernet RFC1918", "172.16.0.9", ranked.get(3));
    }

    private static void testLanServerLiveSecurityAndDelegation() throws Exception {
        final AtomicReference<String> lastPath = new AtomicReference<String>("");
        final AtomicReference<String> lastBody = new AtomicReference<String>("");
        final AtomicReference<String> lastAuth = new AtomicReference<String>("");
        final AtomicInteger delegateCalls = new AtomicInteger(0);

        RemoteByokLanServer server = new RemoteByokLanServer(
                InetAddress.getByName("127.0.0.1"),
                new RemoteByokLanServer.RequestDelegate() {
                    @Override
                    public void handle(String method, String strippedPath, Map<String, String> headers,
                                       byte[] bodyBytes, Socket clientSock, OutputStream clientOut) throws IOException {
                        delegateCalls.incrementAndGet();
                        lastPath.set(strippedPath);
                        lastBody.set(new String(bodyBytes, StandardCharsets.UTF_8));
                        lastAuth.set(headers.get("Authorization") != null ? headers.get("Authorization") : "");
                        byte[] ok = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
                        String wire = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: "
                                + ok.length + "\r\nConnection: close\r\n\r\n";
                        clientOut.write(wire.getBytes(StandardCharsets.US_ASCII));
                        clientOut.write(ok);
                        clientOut.flush();
                    }
                });

        try {
            int port = server.start();
            assertTrue("ephemeral port > 0", port > 0);
            String token = server.getActiveToken();
            assertEq("token length is 64 hex chars", 64, token.length());

            // 1. Unknown path -> 404
            String r404 = sendRawHttp(port, "GET /gateway/exec HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\n\r\n");
            assertTrue("non-/cloudcode returns 404", r404.startsWith("HTTP/1.1 404 "));
            assertEq("delegate not invoked on 404", 0, delegateCalls.get());

            // 2. Wrong token -> 403 (and never leaks real token)
            String wrongToken = token.substring(0, 63) + (token.endsWith("0") ? "1" : "0");
            String rBadTok = sendRawHttp(port,
                    "POST /cloudcode/" + wrongToken + "/v1internal:fetchAvailableModels HTTP/1.1\r\n"
                            + "Host: 127.0.0.1:" + port + "\r\nContent-Type: application/json\r\nContent-Length: 2\r\n\r\n{}");
            assertTrue("wrong token returns 403", rBadTok.startsWith("HTTP/1.1 403 "));
            assertFalse("error body never leaks real token", rBadTok.contains(token));
            assertEq("delegate not invoked on bad token", 0, delegateCalls.get());

            // 3. Browser Origin header -> 403 even with VALID token
            String rOrigin = sendRawHttp(port,
                    "POST /cloudcode/" + token + "/v1internal:fetchAvailableModels HTTP/1.1\r\n"
                            + "Host: 127.0.0.1:" + port + "\r\nOrigin: https://evil.example\r\n"
                            + "Content-Type: application/json\r\nContent-Length: 2\r\n\r\n{}");
            assertTrue("Origin header returns 403", rOrigin.startsWith("HTTP/1.1 403 "));
            assertEq("delegate not invoked with Origin", 0, delegateCalls.get());

            // 4. Browser Sec-Fetch-Site header -> 403 even with VALID token
            String rSfs = sendRawHttp(port,
                    "POST /cloudcode/" + token + "/v1internal:fetchAvailableModels HTTP/1.1\r\n"
                            + "Host: 127.0.0.1:" + port + "\r\nSec-Fetch-Site: same-site\r\n"
                            + "Content-Type: application/json\r\nContent-Length: 2\r\n\r\n{}");
            assertTrue("Sec-Fetch-Site header returns 403", rSfs.startsWith("HTTP/1.1 403 "));
            assertEq("delegate not invoked with Sec-Fetch-Site", 0, delegateCalls.get());

            // 5. CORS-safelisted text/plain on POST -> 415
            String rCt = sendRawHttp(port,
                    "POST /cloudcode/" + token + "/v1internal:generateContent HTTP/1.1\r\n"
                            + "Host: 127.0.0.1:" + port + "\r\nContent-Type: text/plain\r\nContent-Length: 2\r\n\r\n{}");
            assertTrue("text/plain POST returns 415", rCt.startsWith("HTTP/1.1 415 "));
            assertEq("delegate not invoked on 415", 0, delegateCalls.get());

            // 5b. Duplicate/empty Origin & Sec-Fetch-Site bypass attempts -> 403
            String rDupOrigin = sendRawHttp(port,
                    "POST /cloudcode/" + token + "/v1internal:fetchAvailableModels HTTP/1.1\r\n"
                            + "Host: 127.0.0.1:" + port + "\r\nOrigin: https://evil.com\r\nOrigin: \r\n"
                            + "Content-Type: application/json\r\nContent-Length: 2\r\n\r\n{}");
            assertTrue("duplicate Origin ending empty returns 403", rDupOrigin.startsWith("HTTP/1.1 403 "));
            String rEmptyOrigin = sendRawHttp(port,
                    "POST /cloudcode/" + token + "/v1internal:fetchAvailableModels HTTP/1.1\r\n"
                            + "Host: 127.0.0.1:" + port + "\r\nOrigin:\r\n"
                            + "Content-Type: application/json\r\nContent-Length: 2\r\n\r\n{}");
            assertTrue("single empty Origin returns 403", rEmptyOrigin.startsWith("HTTP/1.1 403 "));
            String rEmptySfs = sendRawHttp(port,
                    "POST /cloudcode/" + token + "/v1internal:fetchAvailableModels HTTP/1.1\r\n"
                            + "Host: 127.0.0.1:" + port + "\r\nSec-Fetch-Site: \r\n"
                            + "Content-Type: application/json\r\nContent-Length: 2\r\n\r\n{}");
            assertTrue("single empty Sec-Fetch-Site returns 403", rEmptySfs.startsWith("HTTP/1.1 403 "));
            String rDupCt = sendRawHttp(port,
                    "POST /cloudcode/" + token + "/v1internal:generateContent HTTP/1.1\r\n"
                            + "Host: 127.0.0.1:" + port + "\r\nContent-Type: text/plain\r\n"
                            + "Content-Type: application/json\r\nContent-Length: 2\r\n\r\n{}");
            assertTrue("duplicate Content-Type with text/plain returns 415", rDupCt.startsWith("HTTP/1.1 415 "));
            String rConflictCl = sendRawHttp(port,
                    "POST /cloudcode/" + token + "/v1internal:generateContent HTTP/1.1\r\n"
                            + "Host: 127.0.0.1:" + port + "\r\nContent-Type: application/json\r\n"
                            + "Content-Length: 2\r\nContent-Length: 5\r\n\r\n{}");
            assertTrue("conflicting Content-Length returns 400", rConflictCl.startsWith("HTTP/1.1 400 "));
            assertEq("delegate still not invoked after smuggling attempts", 0, delegateCalls.get());

            // 6. Valid token + JSON body -> stripped path + query preserved + Desktop Bearer intact
            String rOk = sendRawHttp(port,
                    "POST /cloudcode/" + token + "/v1internal:streamGenerateContent?alt=sse HTTP/1.1\r\n"
                            + "Host: 127.0.0.1:" + port + "\r\nAuthorization: Bearer desktop-oauth-xyz\r\n"
                            + "Content-Type: application/json\r\nContent-Length: 17\r\n\r\n{\"model\":\"m-123\"}");
            assertTrue("valid token returns 200", rOk.startsWith("HTTP/1.1 200 "));
            assertEq("delegate called once", 1, delegateCalls.get());
            assertEq("token stripped and query preserved",
                    "/cloudcode/v1internal:streamGenerateContent?alt=sse", lastPath.get());
            assertEq("request body preserved", "{\"model\":\"m-123\"}", lastBody.get());
            assertEq("Desktop Authorization header preserved", "Bearer desktop-oauth-xyz", lastAuth.get());

            // 7. Chunked request body support
            String rChunked = sendRawHttp(port,
                    "POST /cloudcode/" + token + "/v1internal:generateContent HTTP/1.1\r\n"
                            + "Host: 127.0.0.1:" + port + "\r\nContent-Type: application/json\r\n"
                            + "Transfer-Encoding: chunked\r\n\r\n7\r\n{\"a\":1}\r\n0\r\n\r\n");
            assertTrue("chunked body returns 200", rChunked.startsWith("HTTP/1.1 200 "));
            assertEq("chunked body decoded", "{\"a\":1}", lastBody.get());
        } finally {
            server.stop();
        }
        assertFalse("server stopped", server.isRunning());
        assertEq("token cleared on stop", "", server.getActiveToken());
    }

    private static void testRemoteDesktopManagerByokPrefs() {
        assertEq("default mode is loopback", "loopback", RemoteDesktopManager.normalizeByokMode(null));
        assertEq("unknown mode falls back to loopback", "loopback", RemoteDesktopManager.normalizeByokMode("bogus"));
        assertEq("lan mode normalized", "lan", RemoteDesktopManager.normalizeByokMode("  LAN "));

        RemoteDesktopManager.ByokPrefs base = new RemoteDesktopManager.ByokPrefs("loopback", false, "");
        RemoteDesktopManager.ByokPrefsUpdateResult r1 = RemoteDesktopManager.parseAndMergeByokPrefs(
                base, "{\"mode\":\"lan\",\"autoSync\":true,\"lanHostOverride\":\" 100.88.1.9 \"}");
        assertTrue("valid prefs update succeeds", r1.ok);
        assertEq("merged mode", "lan", r1.prefs.mode);
        assertTrue("merged autoSync", r1.prefs.autoSync);
        assertEq("merged trimmed lanHostOverride", "100.88.1.9", r1.prefs.lanHostOverride);

        // Partial update preserves unspecified fields
        RemoteDesktopManager.ByokPrefsUpdateResult r2 = RemoteDesktopManager.parseAndMergeByokPrefs(
                r1.prefs, "{\"autoSync\":false}");
        assertTrue("partial update succeeds", r2.ok);
        assertEq("mode preserved", "lan", r2.prefs.mode);
        assertFalse("autoSync updated", r2.prefs.autoSync);
        assertEq("lanHostOverride preserved", "100.88.1.9", r2.prefs.lanHostOverride);

        // Invalid host override rejected cleanly without mutating base prefs
        RemoteDesktopManager.ByokPrefsUpdateResult rBad = RemoteDesktopManager.parseAndMergeByokPrefs(
                r2.prefs, "{\"lanHostOverride\":\"192.168.1.1/evil?x=1\"}");
        assertFalse("URL injection in lanHostOverride rejected", rBad.ok);
        assertEq("previous host preserved on failure", "100.88.1.9", rBad.prefs.lanHostOverride);
    }

    private static void testRemoteWorkspaceBridgeTokenGatingAndSecretRedaction() throws Exception {
        final AtomicInteger enableCalls = new AtomicInteger(0);
        final AtomicInteger disableCalls = new AtomicInteger(0);
        final String fakeState = RemoteByokCoordinator.buildStateJson(
                true, true, true, false, "lan", true, "100.88.1.9",
                Collections.singletonList("192.168.1.5"),
                RemoteByokLanServer.buildRedactedCloudCodeUrl("100.88.1.9", 45171),
                4, true, "active", "Direct LAN bridge active", false);

        RemoteWorkspaceBridge bridge = new RemoteWorkspaceBridge(
                new RemoteWorkspaceBridge.ByokBridgeDelegate() {
                    @Override public String getRemoteByokStateJson() { return fakeState; }
                    @Override public String saveRemoteByokPrefsJson(String prefsJson) { return fakeState; }
                    @Override public void enableRemoteByokAsync(String optionsJson, String requestId) { enableCalls.incrementAndGet(); }
                    @Override public void disableRemoteByokAsync(String requestId) { disableCalls.incrementAndGet(); }
                },
                "secret-bridge-token-abcdef123456");

        // Unauthorized requests rejected across all 4 BYOK methods
        assertTrue("getRemoteByokState rejects null token",
                bridge.getRemoteByokState(null).contains("\"ok\":false"));
        assertTrue("getRemoteByokState rejects wrong token",
                bridge.getRemoteByokState("wrong-token").contains("\"ok\":false"));
        assertTrue("saveRemoteByokPrefs rejects wrong token",
                bridge.saveRemoteByokPrefs("wrong-token", "{}").contains("\"ok\":false"));
        bridge.enableRemoteByokAsync("wrong-token", "{}", "req-1");
        bridge.disableRemoteByokAsync("wrong-token", "req-2");
        assertEq("enable not called when unauthorized", 0, enableCalls.get());
        assertEq("disable not called when unauthorized", 0, disableCalls.get());

        // Authorized calls succeed and verify exact 14-key JSON schema with redacted activeUrl
        String stateOut = bridge.getRemoteByokState("secret-bridge-token-abcdef123456");
        JSONObject obj = new JSONObject(stateOut);
        assertTrue("state ok", obj.getBoolean("ok"));
        assertTrue("state enabled", obj.getBoolean("enabled"));
        assertTrue("state active", obj.getBoolean("active"));
        assertFalse("state busy", obj.getBoolean("busy"));
        assertEq("state mode", "lan", obj.getString("mode"));
        assertTrue("state autoSync", obj.getBoolean("autoSync"));
        assertEq("state lanHostOverride", "100.88.1.9", obj.getString("lanHostOverride"));
        assertEq("state detectedLanIps length", 1, obj.getJSONArray("detectedLanIps").length());
        assertEq("state activeUrl redacted", "http://100.88.1.9:45171/cloudcode/<token>", obj.getString("activeUrl"));
        assertEq("state modelCount", 4, obj.getInt("modelCount"));
        assertTrue("state hasAndroidProfiles", obj.getBoolean("hasAndroidProfiles"));
        assertEq("state status", "active", obj.getString("status"));
        assertFalse("state boqBlocked", obj.getBoolean("boqBlocked"));

        bridge.enableRemoteByokAsync("secret-bridge-token-abcdef123456", "{}", "req-3");
        bridge.disableRemoteByokAsync("secret-bridge-token-abcdef123456", "req-4");
        assertEq("enable called when authorized", 1, enableCalls.get());
        assertEq("disable called when authorized", 1, disableCalls.get());
    }

    private static void testUriBuilderTerminalHelpersAndBoqDetection() throws Exception {
        // Path detection & joining
        assertFalse("POSIX path", RemoteByokCoordinator.isWindowsPath("/Users/alice/.antigravity"));
        assertTrue("Windows backslash path", RemoteByokCoordinator.isWindowsPath("C:\\Users\\Alice\\.antigravity"));
        assertTrue("Windows forward-slash drive path", RemoteByokCoordinator.isWindowsPath("D:/Users/Alice/.antigravity"));
        assertTrue("Windows UNC path", RemoteByokCoordinator.isWindowsPath("\\\\server\\share\\agy"));

        String posixPath = RemoteByokCoordinator.joinTargetPath(
                "/Users/Alice Smith/.antigravity/", "agy-remote-byok", "proxy.mjs", false);
        assertEq("POSIX joined path", "/Users/Alice Smith/.antigravity/agy-remote-byok/proxy.mjs", posixPath);
        assertEq("POSIX file URI encodes spaces",
                "file:///Users/Alice%20Smith/.antigravity/agy-remote-byok/proxy.mjs",
                RemoteByokCoordinator.toFileUri(posixPath, false));

        String winPath = RemoteByokCoordinator.joinTargetPath(
                "C:\\Users\\Alice Smith\\.antigravity\\", "agy-remote-byok", "config.json", true);
        assertEq("Windows joined path", "C:\\Users\\Alice Smith\\.antigravity\\agy-remote-byok\\config.json", winPath);
        assertEq("Windows file URI keeps C: colon and encodes spaces",
                "file:///C:/Users/Alice%20Smith/.antigravity/agy-remote-byok/config.json",
                RemoteByokCoordinator.toFileUri(winPath, true));

        assertEq("Windows UNC file URI",
                "file://filesrv/my%20share/agy-remote-byok/proxy.mjs",
                RemoteByokCoordinator.toFileUri("\\\\filesrv\\my share\\agy-remote-byok\\proxy.mjs", true));

        // Terminal command PTY-echo immunity
        String nonce = "deadbeef12345678";
        String posixCmd = RemoteByokCoordinator.buildTerminalLaunchCommand(
                "/home/u/agy-remote-byok/config.json", "/home/u/agy-remote-byok/launcher.mjs", false, nonce);
        assertNull("echoed POSIX command line must NOT trigger NODE_MISSING",
                RemoteByokCoordinator.parseTerminalLaunchOutcome(posixCmd, nonce));

        // Executed POSIX output with ConPTY/xterm ANSI escapes parses cleanly
        RemoteByokCoordinator.TerminalLaunchOutcome ready = RemoteByokCoordinator.parseTerminalLaunchOutcome(
                posixCmd + "\u001b[32m__AGY_BYOK_READY__:" + nonce + ":{\"modelCount\":7,\"reused\":true}\u001b[0m\r\n",
                nonce);
        assertTrue("parsed READY outcome", ready != null && ready.ready);
        assertEq("parsed READY modelCount", 7, ready.reportedModelCount);

        RemoteByokCoordinator.TerminalLaunchOutcome missing = RemoteByokCoordinator.parseTerminalLaunchOutcome(
                posixCmd + "__AGY_BYOK_ERR__:" + nonce + ":NODE_MISSING\n", nonce);
        assertTrue("parsed NODE_MISSING", missing != null && !missing.ready && "NODE_MISSING".equals(missing.code));

        // Windows launcher icacls :(OI)(CI)(F) on dir + :(F) on config.json + USERDOMAIN\USERNAME + pid validation
        String launcherSrc = RemoteByokCoordinator.buildLauncherScript(45169, nonce);
        assertTrue("launcher grants :(OI)(CI)(F) on parent dir", launcherSrc.contains(":(OI)(CI)(F)"));
        assertTrue("launcher grants :(F) for NTFS atomic rename", launcherSrc.contains(":(F)"));
        assertFalse("launcher must NOT use :(R,W) without DELETE", launcherSrc.contains(":(R,W)"));
        assertTrue("launcher prefers USERDOMAIN + USERNAME", launcherSrc.contains("USERDOMAIN"));
        assertTrue("launcher supports --init-only pre-hardening", launcherSrc.contains("--init-only"));
        assertTrue("launcher validates existing.pid against proxy.pid and !== process.pid",
                launcherSrc.contains("pidFromFile === existing.pid") && launcherSrc.contains("existing.pid !== process.pid"));
        assertTrue("Windows rejects $ expansion char",
                RemoteByokCoordinator.containsUnsafePathChars("C:\\Users\\$(calc)\\.antigravity", true));
        assertTrue("Windows rejects backtick char",
                RemoteByokCoordinator.containsUnsafePathChars("C:\\Users\\a`b\\.antigravity", true));
        assertTrue("Windows rejects % expansion char",
                RemoteByokCoordinator.containsUnsafePathChars("C:\\Users\\%PATH%\\.antigravity", true));
        assertTrue("Windows rejects & metachar",
                RemoteByokCoordinator.containsUnsafePathChars("C:\\Users\\a&calc\\.antigravity", true));
        assertTrue("Windows rejects | metachar",
                RemoteByokCoordinator.containsUnsafePathChars("C:\\Users\\a|b\\.antigravity", true));
        assertTrue("Windows rejects < > ^ ; ( ) ' ! metachars",
                RemoteByokCoordinator.containsUnsafePathChars("C:\\Users\\a<b", true)
                        && RemoteByokCoordinator.containsUnsafePathChars("C:\\Users\\a>b", true)
                        && RemoteByokCoordinator.containsUnsafePathChars("C:\\Users\\a^b", true)
                        && RemoteByokCoordinator.containsUnsafePathChars("C:\\Users\\a;b", true)
                        && RemoteByokCoordinator.containsUnsafePathChars("C:\\Users\\a(b)", true)
                        && RemoteByokCoordinator.containsUnsafePathChars("C:\\Users\\a'b", true)
                        && RemoteByokCoordinator.containsUnsafePathChars("C:\\Users\\a!b", true));
        assertTrue("POSIX rejects ! and shell metachars",
                RemoteByokCoordinator.containsUnsafePathChars("/home/alice!/agy", false)
                        && RemoteByokCoordinator.containsUnsafePathChars("/home/a&b/agy", false)
                        && RemoteByokCoordinator.containsUnsafePathChars("/home/a'b/agy", false));
        assertFalse("Windows allows normal spaces",
                RemoteByokCoordinator.containsUnsafePathChars("C:\\Users\\Alice Smith\\.antigravity", true));
        assertFalse("POSIX allows normal spaces",
                RemoteByokCoordinator.containsUnsafePathChars("/Users/Alice Smith/.antigravity", false));

        // Pre-flight init command locks directory before config.json is ever pushed
        String winInitCmd = RemoteByokCoordinator.buildTerminalInitCommand(
                "C:\\u\\agy-remote-byok", "C:\\u\\agy-remote-byok\\launcher.mjs", true, nonce);
        assertTrue("Windows init command locks parent dir with quoted %USERNAME%:(OI)(CI)(F)",
                winInitCmd.contains("icacls \"C:\\u\\agy-remote-byok\" /inheritance:r /grant:r \"%USERNAME%:(OI)(CI)(F)\""));
        assertTrue("Windows init command invokes launcher --init-only",
                winInitCmd.contains("--init-only --nonce " + nonce));
        String posixInitCmd = RemoteByokCoordinator.buildTerminalInitCommand(
                "/home/u/agy-remote-byok", "/home/u/agy-remote-byok/launcher.mjs", false, nonce);
        assertTrue("POSIX init command chmods dir 700 and single-quotes args",
                posixInitCmd.contains("chmod 700") && posixInitCmd.contains("'/home/u/agy-remote-byok'"));

        // Windows missing node fallback detection + ConPTY 80-col line-wrap immunity
        String winCmd = RemoteByokCoordinator.buildTerminalLaunchCommand(
                "C:\\u\\config.json", "C:\\u\\launcher.mjs", true, nonce);
        assertTrue("Windows command locks config.json via quoted %USERNAME%:F icacls before node",
                winCmd.contains("icacls \"C:\\u\\config.json\" /inheritance:r /grant:r \"%USERNAME%:F\""));
        assertTrue("POSIX launch command single-quotes paths (immune to ! histexpand)",
                posixCmd.contains("'/home/u/agy-remote-byok/config.json' '/home/u/agy-remote-byok/launcher.mjs'"));
        assertTrue("Windows command escapes sentinel with ^ against ConPTY echo wrap",
                winCmd.contains("__AGY_BYOK_^END_" + nonce));
        assertNull("echoed Windows command line must NOT trigger outcome",
                RemoteByokCoordinator.parseTerminalLaunchOutcome(winCmd, nonce));
        assertNull("ConPTY-wrapped echoed sentinel line must NOT trigger outcome",
                RemoteByokCoordinator.parseTerminalLaunchOutcome(
                        "cmd /c echo\r\n__AGY_BYOK_^END_" + nonce + "\r\n", nonce));
        RemoteByokCoordinator.TerminalLaunchOutcome winMissing = RemoteByokCoordinator.parseTerminalLaunchOutcome(
                winCmd + "'node' is not recognized as an internal or external command.\r\n__AGY_BYOK_END_" + nonce + "\r\n",
                nonce);
        assertTrue("Windows NODE_MISSING detected",
                winMissing != null && !winMissing.ready && "NODE_MISSING".equals(winMissing.code));

        // ConnectRPC 5-byte streaming frame roundtrip (split across chunks) + EndStreamResponse error + header error
        JSONObject termMsg = new JSONObject();
        termMsg.put("output", RelayCodec.base64Encode("hello-terminal".getBytes(StandardCharsets.UTF_8)));
        byte[] framed = RemoteByokCoordinator.encodeConnectJsonFrame(
                termMsg.toString().getBytes(StandardCharsets.UTF_8));
        RemoteByokCoordinator.ConnectFrameAccumulator acc = new RemoteByokCoordinator.ConnectFrameAccumulator();
        assertEq("partial chunk emits 0 frames", 0, acc.feed(Arrays.copyOfRange(framed, 0, 7)).size());
        List<String> frames = acc.feed(Arrays.copyOfRange(framed, 7, framed.length));
        assertEq("completing chunk emits 1 frame", 1, frames.size());
        assertEq("extracted base64 terminal text",
                "hello-terminal", RemoteByokCoordinator.extractTerminalOutputText(frames.get(0)));

        byte[] endErrJson = "{\"error\":{\"code\":\"permission_denied\",\"message\":\"blocked by relay\"}}"
                .getBytes(StandardCharsets.UTF_8);
        byte[] endFrame = new byte[5 + endErrJson.length];
        endFrame[0] = 0x02;
        endFrame[1] = (byte) ((endErrJson.length >>> 24) & 0xFF);
        endFrame[2] = (byte) ((endErrJson.length >>> 16) & 0xFF);
        endFrame[3] = (byte) ((endErrJson.length >>> 8) & 0xFF);
        endFrame[4] = (byte) (endErrJson.length & 0xFF);
        System.arraycopy(endErrJson, 0, endFrame, 5, endErrJson.length);
        List<RemoteByokCoordinator.ConnectFrame> endDecoded = acc.feedFrames(endFrame);
        assertEq("EndStreamResponse frame emitted", 1, endDecoded.size());
        assertTrue("EndStreamResponse flagged", endDecoded.get(0).isEndStream());
        RemoteByokCoordinator.TerminalLaunchOutcome endErr =
                RemoteByokCoordinator.parseEndStreamErrorOutcome(endDecoded.get(0).json);
        assertTrue("EndStreamResponse error parsed with boqBlocked",
                endErr != null && !endErr.ready && endErr.boqBlocked);

        Map<String, String> errHdrs = new HashMap<String, String>();
        errHdrs.put("x-http-status", "403");
        RemoteByokCoordinator.TerminalLaunchOutcome hdrErr =
                RemoteByokCoordinator.parseStreamHeaderErrorOutcome(
                        errHdrs, "{\"code\":\"permission_denied\",\"message\":\"forbidden\"}".getBytes(StandardCharsets.UTF_8));
        assertTrue("Stream chunk header 403 error parsed with boqBlocked",
                hdrErr != null && !hdrErr.ready && hdrErr.boqBlocked);

        // Monotonic sessionGen invalidation on disconnect/switch
        final AtomicReference<String> connectedRef = new AtomicReference<String>("pc-A");
        RemoteByokCoordinator coord = new RemoteByokCoordinator(null, null,
                new RemoteByokCoordinator.StateCallback() {
                    @Override public String getConnectedDesktopUuid() { return connectedRef.get(); }
                    @Override public void onByokStateChanged(String stateJson, boolean refresh) {}
                    @Override public void onByokRequestResult(String reqId, String stateJson, boolean refresh) {}
                });
        try {
            long gen0 = coord.getSessionGenerationForTest();
            assertFalse("current gen & target valid", coord.isStaleGeneration(gen0, "pc-A"));
            connectedRef.set("pc-B");
            assertTrue("target mismatch is stale", coord.isStaleGeneration(gen0, "pc-A"));
            coord.resetOnDisconnectOrSwitch("pc-A");
            assertTrue("generation incremented on reset", coord.getSessionGenerationForTest() > gen0);
            assertTrue("old generation is stale even if same uuid", coord.isStaleGeneration(gen0, "pc-B"));
        } finally {
            coord.destroy("pc-B");
        }

        // Boq relay blocking detection
        assertTrue("403 detected as Boq blocked",
                RemoteByokCoordinator.isBoqBlockedResult(RemoteRelayClient.UnaryResult.error(403, 7, "PERMISSION_DENIED")));
        assertTrue("404 detected as Boq blocked",
                RemoteByokCoordinator.isBoqBlockedResult(RemoteRelayClient.UnaryResult.error(404, 5, "NOT_FOUND")));
        assertTrue("501 UNIMPLEMENTED detected as Boq blocked",
                RemoteByokCoordinator.isBoqBlockedResult(RemoteRelayClient.UnaryResult.error(501, 12, "UNIMPLEMENTED")));
        assertFalse("Desktop enterprise gateway pin is NOT Boq blocked",
                RemoteByokCoordinator.isBoqBlockedResult(RemoteRelayClient.UnaryResult.error(
                        403, 7, "the Cloud Code URL cannot be changed while an enterprise gateway is configured")));
        assertFalse("503 offline is NOT Boq blocked",
                RemoteByokCoordinator.isBoqBlockedResult(RemoteRelayClient.UnaryResult.error(503, 14, "UNAVAILABLE")));

        // Secret redaction in diagnostics
        String rawErr = "Failed http://192.168.1.5:45171/cloudcode/deadbeefsecret Authorization: Bearer ya29.abc1234567890 key=sk-secretkey12345678";
        String redacted = RemoteByokCoordinator.redactDiagnosticMessage(rawErr, "deadbeefsecret");
        assertFalse("LAN token redacted", redacted.contains("deadbeefsecret"));
        assertFalse("Bearer token redacted", redacted.contains("ya29.abc1234567890"));
        assertFalse("API key redacted", redacted.contains("sk-secretkey12345678"));

        // Model counting (including effort variants)
        JSONObject cfg = new JSONObject();
        cfg.put("schemaVersion", 2);
        cfg.put("enabled", true);
        cfg.put("multiProviderMode", false);
        cfg.put("activeProfileId", "p1");
        JSONArray profiles = new JSONArray();
        JSONObject p1 = new JSONObject();
        p1.put("id", "p1");
        p1.put("name", "OpenAI");
        p1.put("providerId", "openai");
        p1.put("wireProtocol", "openai");
        p1.put("apiKey", "sk-test-1234567890");
        p1.put("baseUrl", "https://api.openai.com/v1");
        p1.put("enabled", true);
        p1.put("priority", 1);
        JSONArray models = new JSONArray();
        JSONObject m1 = new JSONObject();
        m1.put("modelId", "o4-mini");
        m1.put("enabled", true);
        m1.put("supportedEfforts", new JSONArray().put("low").put("medium").put("high"));
        models.put(m1);
        JSONObject m2 = new JSONObject();
        m2.put("modelId", "gpt-4.1");
        m2.put("enabled", true);
        models.put(m2);
        p1.put("models", models);
        profiles.put(p1);
        cfg.put("profiles", profiles);
        assertEq("3 effort variants + 1 plain model = 4 active BYOK models",
                4, RemoteByokCoordinator.countActiveByokModelsFromConfig(cfg, null, System.currentTimeMillis()));
    }

    private static void testLanServerHardeningAndLimits() throws Exception {
        // Local interface bind address resolution
        InetAddress lo = RemoteByokLanServer.resolveLocalBindAddress("127.0.0.1");
        assertTrue("127.0.0.1 resolves to loopback InetAddress", lo != null && lo.isLoopbackAddress());
        InetAddress lh = RemoteByokLanServer.resolveLocalBindAddress("localhost");
        assertTrue("localhost resolves to loopback InetAddress", lh != null && lh.isLoopbackAddress());
        assertNull("non-local hostname falls back to null (0.0.0.0)",
                RemoteByokLanServer.resolveLocalBindAddress("pixel-9.tailnet.ts.net"));

        final AtomicInteger delegateCalls = new AtomicInteger(0);
        RemoteByokLanServer server = new RemoteByokLanServer(
                InetAddress.getByName("127.0.0.1"),
                new RemoteByokLanServer.RequestDelegate() {
                    @Override
                    public void handle(String method, String strippedPath, Map<String, String> headers,
                                       byte[] bodyBytes, Socket clientSock, OutputStream clientOut) throws IOException {
                        delegateCalls.incrementAndGet();
                        byte[] ok = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
                        String wire = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: "
                                + ok.length + "\r\nConnection: close\r\n\r\n";
                        clientOut.write(wire.getBytes(StandardCharsets.US_ASCII));
                        clientOut.write(ok);
                        clientOut.flush();
                    }
                });
        server.setPreAuthHeaderDeadlineMsForTest(350);

        try {
            int port = server.start();
            String token = server.getActiveToken();

            // 1. Fixed Content-Length > MAX_BODY_BYTES -> 413
            long overMax = (long) RemoteByokLanServer.MAX_BODY_BYTES + 1L;
            String rFixed413 = sendRawHttp(port,
                    "POST /cloudcode/" + token + "/v1internal:generateContent HTTP/1.1\r\n"
                            + "Host: 127.0.0.1:" + port + "\r\nContent-Type: application/json\r\n"
                            + "Content-Length: " + overMax + "\r\n\r\n");
            assertTrue("fixed Content-Length > MAX_BODY_BYTES returns 413", rFixed413.startsWith("HTTP/1.1 413 "));

            // 2. Chunked body > MAX_BODY_BYTES -> 413
            String rChunk413 = sendRawHttp(port,
                    "POST /cloudcode/" + token + "/v1internal:generateContent HTTP/1.1\r\n"
                            + "Host: 127.0.0.1:" + port + "\r\nContent-Type: application/json\r\n"
                            + "Transfer-Encoding: chunked\r\n\r\n4000001\r\n");
            assertTrue("chunked body > MAX_BODY_BYTES returns 413", rChunk413.startsWith("HTTP/1.1 413 "));

            // 3. Chunk-size 64-bit signed-long overflow (total=1 + 0x7fffffffffffffffL) -> 413 (not NegativeArraySizeException)
            String rChunkOverflow = sendRawHttp(port,
                    "POST /cloudcode/" + token + "/v1internal:generateContent HTTP/1.1\r\n"
                            + "Host: 127.0.0.1:" + port + "\r\nContent-Type: application/json\r\n"
                            + "Transfer-Encoding: chunked\r\n\r\n1\r\na\r\n7fffffffffffffff\r\n");
            assertTrue("chunk-size signed-long overflow returns 413", rChunkOverflow.startsWith("HTTP/1.1 413 "));

            // 4. Negative chunk size -> 400
            String rNegChunk = sendRawHttp(port,
                    "POST /cloudcode/" + token + "/v1internal:generateContent HTTP/1.1\r\n"
                            + "Host: 127.0.0.1:" + port + "\r\nContent-Type: application/json\r\n"
                            + "Transfer-Encoding: chunked\r\n\r\n-5\r\n");
            assertTrue("negative chunk size returns 400", rNegChunk.startsWith("HTTP/1.1 400 "));

            // 5. Unbounded chunked trailers (> MAX_HEADERS) -> 400
            StringBuilder trailerReq = new StringBuilder();
            trailerReq.append("POST /cloudcode/").append(token).append("/v1internal:generateContent HTTP/1.1\r\n")
                    .append("Host: 127.0.0.1:").append(port).append("\r\n")
                    .append("Content-Type: application/json\r\n")
                    .append("Transfer-Encoding: chunked\r\n\r\n")
                    .append("0\r\n");
            for (int i = 0; i < 135; i++) {
                trailerReq.append("X-Trailer-").append(i).append(": val\r\n");
            }
            trailerReq.append("\r\n");
            String rTrailers = sendRawHttp(port, trailerReq.toString());
            assertTrue("excessive chunked trailers return 400", rTrailers.startsWith("HTTP/1.1 400 "));

            // 6. Simultaneous Content-Length + Transfer-Encoding: chunked -> 400
            String rClTe = sendRawHttp(port,
                    "POST /cloudcode/" + token + "/v1internal:generateContent HTTP/1.1\r\n"
                            + "Host: 127.0.0.1:" + port + "\r\nContent-Type: application/json\r\n"
                            + "Content-Length: 2\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\n");
            assertTrue("simultaneous CL + TE returns 400", rClTe.startsWith("HTTP/1.1 400 "));

            // 7. Too many headers (> MAX_HEADERS) -> 431
            StringBuilder hdrReq = new StringBuilder();
            hdrReq.append("POST /cloudcode/").append(token).append("/v1internal:generateContent HTTP/1.1\r\n");
            for (int i = 0; i < 135; i++) {
                hdrReq.append("X-Hdr-").append(i).append(": v\r\n");
            }
            hdrReq.append("\r\n");
            String r431 = sendRawHttp(port, hdrReq.toString());
            assertTrue("too many headers returns 431", r431.startsWith("HTTP/1.1 431 "));
            assertEq("delegate never invoked on malformed/oversized requests", 0, delegateCalls.get());

            // 8. Slowloris total pre-auth header deadline drops dribbling client
            long t0 = System.nanoTime();
            try (Socket slow = new Socket("127.0.0.1", port)) {
                slow.setSoTimeout(2000);
                OutputStream os = slow.getOutputStream();
                InputStream is = slow.getInputStream();
                os.write("POST /cloudcode/".getBytes(StandardCharsets.US_ASCII));
                os.flush();
                boolean dropped = false;
                for (int i = 0; i < 15; i++) {
                    Thread.sleep(60L);
                    try {
                        os.write('a');
                        os.flush();
                    } catch (IOException writeClosed) {
                        dropped = true;
                        break;
                    }
                    if (is.available() > 0 && is.read() == -1) {
                        dropped = true;
                        break;
                    }
                }
                if (!dropped) {
                    // Wait for server EOF after deadline
                    int r = -1;
                    try {
                        r = is.read();
                    } catch (IOException ignored) {
                    }
                    dropped = (r == -1);
                }
                long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
                assertTrue("slowloris client dropped by absolute pre-auth deadline", dropped);
                assertTrue("slowloris dropped well within bounded window (<2500ms)", elapsedMs < 2500L);
            }

            // 9. Bounded concurrency pool & clean stop() under active sockets
            server.setPreAuthHeaderDeadlineMsForTest(5_000);
            java.util.List<Socket> held = new java.util.ArrayList<Socket>();
            try {
                for (int i = 0; i < RemoteByokLanServer.MAX_CONCURRENT_CONNECTIONS + 6; i++) {
                    Socket s = new Socket("127.0.0.1", port);
                    s.setSoTimeout(500);
                    held.add(s);
                }
                // Extra sockets beyond MAX_CONCURRENT_CONNECTIONS must be rejected/closed quickly
                Thread.sleep(120L);
                int closedByServer = 0;
                for (Socket s : held) {
                    try {
                        if (s.getInputStream().read() == -1) {
                            closedByServer++;
                        }
                    } catch (java.net.SocketTimeoutException stillOpen) {
                        // One of the <= MAX_CONCURRENT_CONNECTIONS active sockets
                    } catch (IOException resetByServer) {
                        closedByServer++;
                    }
                }
                assertTrue("saturation rejected excess connections (" + closedByServer + ")", closedByServer >= 1);

                // Calling stop() while sockets are active must terminate cleanly without hanging
                long stopStart = System.nanoTime();
                server.stop();
                long stopMs = (System.nanoTime() - stopStart) / 1_000_000L;
                assertFalse("server not running after stop()", server.isRunning());
                assertTrue("stop() completed promptly (<2000ms)", stopMs < 2000L);
            } finally {
                for (Socket s : held) {
                    try { s.close(); } catch (Throwable ignored) {}
                }
            }
        } finally {
            server.stop();
        }
    }

    private static void testCoordinatorLifecycleAndFailureCleanup() throws Exception {
        final AtomicReference<String> connectedRef = new AtomicReference<String>("pc-A");
        final AtomicReference<String> lastResult = new AtomicReference<String>("");
        RemoteByokLanServer injectedLan = new RemoteByokLanServer(
                InetAddress.getByName("127.0.0.1"),
                new RemoteByokLanServer.RequestDelegate() {
                    @Override
                    public void handle(String method, String strippedPath, Map<String, String> headers,
                                       byte[] bodyBytes, Socket clientSock, OutputStream clientOut) {
                    }
                });
        RemoteByokCoordinator coord = new RemoteByokCoordinator(
                null,
                null,
                new RemoteByokCoordinator.StateCallback() {
                    @Override public String getConnectedDesktopUuid() { return connectedRef.get(); }
                    @Override public void onByokStateChanged(String stateJson, boolean refresh) {}
                    @Override public void onByokRequestResult(String reqId, String stateJson, boolean refresh) {
                        lastResult.set(stateJson);
                    }
                },
                injectedLan);
        try {
            // 1. finishEnableFailure() must stop an already-started lanServer so no bridge leaks
            int port = injectedLan.start();
            assertTrue("lanServer started before failure", injectedLan.isRunning() && port > 0);
            String tok = injectedLan.getActiveToken();
            assertFalse("token non-empty while running", tok.isEmpty());
            long gen = coord.getSessionGenerationForTest();
            coord.finishEnableFailure("req-fail", "Simulated exception after start()", false, gen, 0L);
            assertFalse("finishEnableFailure stopped lanServer", injectedLan.isRunning());
            assertFalse("busy flag cleared after failure", coord.isBusyForTest());

            // 2. resetOnDisconnectOrSwitch() stops lanServer and clears busy state for Desktop B
            injectedLan.start();
            assertTrue("lanServer restarted", injectedLan.isRunning());
            connectedRef.set("pc-B");
            coord.resetOnDisconnectOrSwitch("pc-A");
            assertFalse("resetOnDisconnectOrSwitch stopped lanServer", injectedLan.isRunning());
            assertFalse("resetOnDisconnectOrSwitch cleared busy state", coord.isBusyForTest());
            assertTrue("sessionGen advanced on switch", coord.getSessionGenerationForTest() > gen);

            // 3. destroy() followed by enableAsync / disableAsync never throws or wedges busy state
            coord.destroy("pc-B");
            coord.enableAsync(null, "req-after-destroy");
            assertFalse("busy remains false after enableAsync on destroyed coordinator", coord.isBusyForTest());
            assertTrue("enableAsync after destroy reports closed session", lastResult.get().contains("\"ok\":false"));
            coord.disableAsync("req-dis-after-destroy");
            assertFalse("busy remains false after disableAsync on destroyed coordinator", coord.isBusyForTest());
        } finally {
            coord.destroy("pc-B");
        }
    }

    public static void main(String[] args) throws Exception {
        testResetUrlConstantAndStrictOAuthPublicContract();
        testLanServerHostValidationAndIpPrioritization();
        testLanServerLiveSecurityAndDelegation();
        testLanServerHardeningAndLimits();
        testRemoteDesktopManagerByokPrefs();
        testRemoteWorkspaceBridgeTokenGatingAndSecretRedaction();
        testUriBuilderTerminalHelpersAndBoqDetection();
        testCoordinatorLifecycleAndFailureCleanup();
        System.out.println("PASS: RemoteByokTest (" + passed + " assertions)");
    }
}
