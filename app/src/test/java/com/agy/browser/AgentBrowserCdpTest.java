package com.agy.browser;

import com.agy.remote.RelayCodec;
import com.agy.remote.RelayWebSocket;
import com.agy.util.IoUtil;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Pure-JVM unit & loopback socket test suite for {@link CdpConfigSeeder},
 * {@link CdpJsonUtil}, {@link CdpWsInterceptor}, and {@link CdpLoopbackProxyCore}.
 */
public final class AgentBrowserCdpTest {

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
            throw new AssertionError(label + ": expected to contain <" + needle + "> in <" + haystack + ">");
        }
        passed++;
    }

    private static void testConfigSeeder() throws Exception {
        File root = createTempDir("agy-cdp-seeder-");
        File filesDir = new File(root, "files");
        File cacheDir = new File(root, "cache");
        filesDir.mkdirs();
        cacheDir.mkdirs();

        try {
            CdpConfigSeeder.writeDevToolsActivePort(filesDir, 45170);
            String portA = readUtf8(new File(CdpConfigSeeder.getBrowserUserDataDir(filesDir), "DevToolsActivePort"));
            String portB = readUtf8(new File(CdpConfigSeeder.getChromeUserDataDir(filesDir), "DevToolsActivePort"));
            assertEq("agy-browser DevToolsActivePort", "45170\n/devtools/browser\n", portA);
            assertEq("google-chrome DevToolsActivePort", "45170\n/devtools/browser\n", portB);

            CdpConfigSeeder.ensureCd4aConfig(filesDir, cacheDir);
            File cfgFile = CdpConfigSeeder.getCd4aConfigFile(filesDir);
            String cfgText = readUtf8(cfgFile);
            String expectedUserDataDir = CdpConfigSeeder.getBrowserUserDataDir(filesDir).getAbsolutePath();
            assertEq("cd4a userDataDir", expectedUserDataDir, CdpJsonUtil.extractStringField(cfgText, "userDataDir"));
            assertContains("cd4a filesystemRoot filesDir", filesDir.getAbsolutePath(), cfgText);
            assertContains("cd4a filesystemRoot cacheDir", cacheDir.getAbsolutePath(), cfgText);
            assertContains("cd4a filesystemRoot sdcard", "/storage/emulated/0", cfgText);

            // Merge into partial user config
            writeUtf8(cfgFile, "{\"headless\": true}");
            CdpConfigSeeder.ensureCd4aConfig(filesDir, cacheDir);
            String merged = readUtf8(cfgFile);
            assertTrue("merged keeps headless", CdpJsonUtil.hasTopLevelKey(merged, "headless"));
            assertEq("merged adds userDataDir", expectedUserDataDir, CdpJsonUtil.extractStringField(merged, "userDataDir"));
            assertTrue("merged adds filesystemRoot", CdpJsonUtil.hasTopLevelKey(merged, "filesystemRoot"));

            // Preserve explicit user browserUrl override
            String explicit = "{\"browserUrl\": \"http://127.0.0.1:9333\"}";
            writeUtf8(cfgFile, explicit);
            CdpConfigSeeder.ensureCd4aConfig(filesDir, cacheDir);
            assertEq("preserves browserUrl override", explicit, readUtf8(cfgFile));

            // Preserve custom userDataDir override
            String customDir = "{\"userDataDir\": \"/data/local/tmp/my-chrome\"}";
            writeUtf8(cfgFile, customDir);
            CdpConfigSeeder.ensureCd4aConfig(filesDir, cacheDir);
            assertEq("preserves custom userDataDir", customDir, readUtf8(cfgFile));

            // External CDP port reading
            assertEq("default external port", 9222, CdpConfigSeeder.readExternalCdpPort(filesDir, 9222));
            File extPortFile = new File(CdpConfigSeeder.getBrowserUserDataDir(filesDir), "external_cdp_port");
            writeUtf8(extPortFile, " 9333 \n");
            assertEq("configured external port", 9333, CdpConfigSeeder.readExternalCdpPort(filesDir, 9222));
            writeUtf8(extPortFile, "not-a-port");
            assertEq("invalid external port fallback", 9222, CdpConfigSeeder.readExternalCdpPort(filesDir, 9222));

            CdpConfigSeeder.removeDevToolsActivePort(filesDir);
            assertFalse("removed agy-browser DevToolsActivePort",
                    new File(CdpConfigSeeder.getBrowserUserDataDir(filesDir), "DevToolsActivePort").exists());
            assertFalse("removed google-chrome DevToolsActivePort",
                    new File(CdpConfigSeeder.getChromeUserDataDir(filesDir), "DevToolsActivePort").exists());
        } finally {
            deleteRecursive(root);
        }
    }

    private static void testCdpJsonUtil() {
        String msg = "{\"id\":42,\"method\":\"Target.createTarget\",\"sessionId\":\"s-1\",\"params\":{\"url\":\"https://example.com/a?x=1&y=2\",\"bounds\":{\"width\":900,\"height\":600}}}";
        assertEq("id", Integer.valueOf(42), CdpJsonUtil.extractIntField(msg, "id"));
        assertEq("method", "Target.createTarget", CdpJsonUtil.extractStringField(msg, "method"));
        assertEq("sessionId", "s-1", CdpJsonUtil.extractStringField(msg, "sessionId"));
        String params = CdpJsonUtil.extractRawField(msg, "params");
        assertEq("params.url", "https://example.com/a?x=1&y=2", CdpJsonUtil.extractStringField(params, "url"));
        String bounds = CdpJsonUtil.extractRawField(params, "bounds");
        assertEq("bounds.width", Integer.valueOf(900), CdpJsonUtil.extractIntField(bounds, "width"));
        assertEq("bounds.height", Integer.valueOf(600), CdpJsonUtil.extractIntField(bounds, "height"));

        String version = "{\"Browser\":\"Chrome/149.0\",\"webSocketDebuggerUrl\":\"ws://localhost/devtools/browser/uuid-1\"}";
        assertEq("ws path", "/devtools/browser/uuid-1", CdpJsonUtil.extractWsPathFromVersionJson(version));
        String rewritten = CdpJsonUtil.rewriteWebSocketHost(version, "127.0.0.1:45170");
        assertContains("rewritten version ws", "ws://127.0.0.1:45170/devtools/browser/uuid-1", rewritten);

        String listJson = "[{\"id\":\"T1\",\"webSocketDebuggerUrl\":\"ws://127.0.0.1:9222/devtools/page/T1\"}]";
        assertContains("rewritten list ws", "ws://127.0.0.1:45170/devtools/page/T1",
                CdpJsonUtil.rewriteWebSocketHost(listJson, "127.0.0.1:45170"));

        String arr = "[{\"targetId\":\"P1\",\"type\":\"webview\"},{\"targetId\":\"P2\",\"type\":\"page\"}]";
        List<String> objs = CdpJsonUtil.splitTopLevelArrayObjects(arr);
        assertEq("split array count", 2, objs.size());
        assertEq("split obj 0 id", "P1", CdpJsonUtil.extractStringField(objs.get(0), "targetId"));
        assertEq("normalize webview type", "page",
                CdpJsonUtil.extractStringField(CdpJsonUtil.normalizeWebViewTypeInJson(objs.get(0)), "type"));
    }

    private static String readReplyForId(InputStream in, int expectedId, List<String> eventsOut) throws IOException {
        while (true) {
            RelayWebSocket.Frame f = RelayWebSocket.readFrame(in);
            if (f == null) {
                throw new IOException("EOF waiting for id=" + expectedId);
            }
            if (f.opcode != RelayWebSocket.OP_TEXT) {
                continue;
            }
            String text = f.text();
            Integer id = CdpJsonUtil.extractIntField(text, "id");
            if (id != null && id.intValue() == expectedId) {
                return text;
            }
            if (eventsOut != null) {
                eventsOut.add(text);
            }
        }
    }

    private static void testCdpWsInterceptor() throws Exception {
        ExecutorService exec = Executors.newCachedThreadPool();
        final List<String> upstreamReceived = new ArrayList<>();
        final List<String> createdUrls = new ArrayList<>();
        final List<String> activatedIds = new ArrayList<>();
        final List<String> closedIds = new ArrayList<>();
        final AtomicInteger vpWidth = new AtomicInteger(1280);
        final AtomicInteger vpHeight = new AtomicInteger(720);

        ServerSocket upstreamServer = new ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"));
        ServerSocket bridgeServer = new ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"));

        Future<?> upstreamTask = exec.submit(() -> {
            try (Socket s = upstreamServer.accept()) {
                InputStream in = s.getInputStream();
                OutputStream out = s.getOutputStream();
                Map<String, String> h = readHttpRequestHeaders(in);
                RelayWebSocket.performServerHandshake(out, h);
                while (true) {
                    RelayWebSocket.Frame f = RelayWebSocket.readFrame(in);
                    if (f == null || f.opcode == RelayWebSocket.OP_CLOSE) {
                        break;
                    }
                    if (f.opcode == RelayWebSocket.OP_TEXT) {
                        String text = f.text();
                        upstreamReceived.add(text);
                        Integer id = CdpJsonUtil.extractIntField(text, "id");
                        String method = CdpJsonUtil.extractStringField(text, "method");
                        String sessionId = CdpJsonUtil.extractStringField(text, "sessionId");
                        if ("Target.getBrowserContexts".equals(method)) {
                            RelayWebSocket.writeTextFrame(out,
                                    "{\"id\":" + id + ",\"error\":{\"code\":-32601,\"message\":\"unsupported\"}}");
                        } else if ("Target.setDiscoverTargets".equals(method)) {
                            RelayWebSocket.writeTextFrame(out, "{\"id\":" + id + ",\"result\":{}}");
                        } else if ("Target.getTargets".equals(method)) {
                            RelayWebSocket.writeTextFrame(out,
                                    "{\"id\":" + id + ",\"result\":{\"targetInfos\":[{\"targetId\":\"wv-0\",\"type\":\"webview\",\"title\":\"Init\",\"url\":\"about:blank\",\"attached\":false,\"canAccessOpener\":false}]}}");
                        } else if ("Target.attachToTarget".equals(method)) {
                            String params = CdpJsonUtil.extractRawField(text, "params");
                            String tid = params != null ? CdpJsonUtil.extractStringField(params, "targetId") : "wv-0";
                            RelayWebSocket.writeTextFrame(out,
                                    "{\"id\":" + id + ",\"result\":{\"sessionId\":\"real-sess-" + tid + "\"}}");
                        } else if ("Page.navigate".equals(method)) {
                            RelayWebSocket.writeTextFrame(out,
                                    "{\"id\":" + id + ",\"sessionId\":" + CdpJsonUtil.escapeString(sessionId)
                                            + ",\"result\":{\"frameId\":\"F1\"}}");
                        }
                    }
                }
            } catch (IOException ignored) {
            }
        });

        Future<?> bridgeTask = exec.submit(() -> {
            try (Socket client = bridgeServer.accept();
                 Socket upstream = new Socket(InetAddress.getByName("127.0.0.1"), upstreamServer.getLocalPort())) {
                InputStream cIn = client.getInputStream();
                OutputStream cOut = client.getOutputStream();
                Map<String, String> cHeaders = readHttpRequestHeaders(cIn);
                RelayWebSocket.performServerHandshake(cOut, cHeaders);

                OutputStream uOut = upstream.getOutputStream();
                InputStream uIn = upstream.getInputStream();
                performClientWsHandshake(uOut, uIn, "/devtools/browser", "127.0.0.1:" + upstreamServer.getLocalPort());

                CdpWsInterceptor.TabActions tabs = new CdpWsInterceptor.TabActions() {
                    @Override
                    public String createTarget(String url) {
                        createdUrls.add(url);
                        return "tab-" + createdUrls.size();
                    }

                    @Override
                    public boolean closeTarget(String targetId) {
                        closedIds.add(targetId);
                        return "tab-1".equals(targetId);
                    }

                    @Override
                    public void activateTarget(String targetId) {
                        activatedIds.add(targetId);
                    }

                    @Override
                    public int[] getViewportSize() {
                        return new int[]{vpWidth.get(), vpHeight.get()};
                    }

                    @Override
                    public void resizeViewport(int width, int height) {
                        vpWidth.set(width);
                        vpHeight.set(height);
                    }
                };
                CdpWsInterceptor.bridgeBrowserWebSocket(cIn, cOut, uIn, uOut, tabs, exec);
            } catch (IOException ignored) {
            }
        });

        try (Socket client = new Socket(InetAddress.getByName("127.0.0.1"), bridgeServer.getLocalPort())) {
            client.setSoTimeout(3000);
            OutputStream cOut = client.getOutputStream();
            InputStream cIn = client.getInputStream();
            performClientWsHandshake(cOut, cIn, "/devtools/browser", "127.0.0.1:" + bridgeServer.getLocalPort());

            List<String> events = new ArrayList<>();

            // 0. Virtual Tab-Target hierarchy synthesis (discover + setAutoAttach -> tab -> nested setAutoAttach -> page)
            RelayWebSocket.writeMaskedTextFrame(cOut,
                    "{\"id\":100,\"method\":\"Target.setDiscoverTargets\",\"params\":{\"discover\":true}}");
            String rDiscover = readReplyForId(cIn, 100, events);
            assertEq("setDiscoverTargets id", Integer.valueOf(100), CdpJsonUtil.extractIntField(rDiscover, "id"));
            assertTrue("webview normalized to page on targetCreated",
                    events.stream().anyMatch(ev -> ev.contains("Target.targetCreated") && ev.contains("\"type\":\"page\"") && ev.contains("wv-0")));

            events.clear();
            RelayWebSocket.writeMaskedTextFrame(cOut,
                    "{\"id\":101,\"method\":\"Target.setAutoAttach\",\"params\":{\"autoAttach\":true,\"waitForDebuggerOnStart\":true,\"flatten\":true,\"filter\":[{\"type\":\"page\",\"exclude\":true}]}}");
            String rAutoAttach = readReplyForId(cIn, 101, events);
            assertEq("setAutoAttach id", Integer.valueOf(101), CdpJsonUtil.extractIntField(rAutoAttach, "id"));
            String tabAttachEv = events.stream()
                    .filter(ev -> ev.contains("Target.attachedToTarget") && ev.contains("tab_sess_wv-0"))
                    .findFirst().orElse("");
            assertContains("virtual tab attached event", "\"type\":\"tab\"", tabAttachEv);

            events.clear();
            RelayWebSocket.writeMaskedTextFrame(cOut,
                    "{\"id\":102,\"sessionId\":\"tab_sess_wv-0\",\"method\":\"Target.setAutoAttach\",\"params\":{\"autoAttach\":true,\"waitForDebuggerOnStart\":true,\"flatten\":true}}");
            String rTabAutoAttach = readReplyForId(cIn, 102, events);
            assertEq("tab setAutoAttach sessionId", "tab_sess_wv-0", CdpJsonUtil.extractStringField(rTabAutoAttach, "sessionId"));
            String pageAttachEv = events.stream()
                    .filter(ev -> ev.contains("Target.attachedToTarget") && ev.contains("real-sess-wv-0"))
                    .findFirst().orElse("");
            assertEq("child page attach has parent tab sessionId",
                    "tab_sess_wv-0", CdpJsonUtil.extractStringField(pageAttachEv, "sessionId"));

            RelayWebSocket.writeMaskedTextFrame(cOut,
                    "{\"id\":103,\"sessionId\":\"tab_sess_wv-0\",\"method\":\"Target.getTargetInfo\"}");
            String rTabInfo = readReplyForId(cIn, 103, events);
            assertContains("tab getTargetInfo returns tabId", "\"targetId\":\"tab_wv-0\"", rTabInfo);

            // 1. Target.createTarget
            events.clear();
            RelayWebSocket.writeMaskedTextFrame(cOut,
                    "{\"id\":1,\"method\":\"Target.createTarget\",\"params\":{\"url\":\"https://example.com\"}}");
            String r1 = readReplyForId(cIn, 1, events);
            assertEq("createTarget id", Integer.valueOf(1), CdpJsonUtil.extractIntField(r1, "id"));
            assertEq("createTarget result", "tab-1",
                    CdpJsonUtil.extractStringField(CdpJsonUtil.extractRawField(r1, "result"), "targetId"));
            assertEq("createTarget url recorded", "https://example.com", createdUrls.get(0));
            assertTrue("createTarget emits virtual tab attach",
                    events.stream().anyMatch(ev -> ev.contains("Target.attachedToTarget") && ev.contains("tab_sess_tab-1")));

            // 2. Target.activateTarget
            RelayWebSocket.writeMaskedTextFrame(cOut,
                    "{\"id\":2,\"method\":\"Target.activateTarget\",\"params\":{\"targetId\":\"tab-1\"}}");
            String r2 = readReplyForId(cIn, 2, events);
            assertEq("activateTarget id", Integer.valueOf(2), CdpJsonUtil.extractIntField(r2, "id"));
            assertEq("activateTarget recorded", "tab-1", activatedIds.get(0));

            // 3. Browser.getWindowForTarget with sessionId
            RelayWebSocket.writeMaskedTextFrame(cOut,
                    "{\"id\":3,\"sessionId\":\"sess-99\",\"method\":\"Browser.getWindowForTarget\"}");
            String r3 = readReplyForId(cIn, 3, events);
            assertEq("getWindowForTarget sessionId", "sess-99", CdpJsonUtil.extractStringField(r3, "sessionId"));
            assertContains("getWindowForTarget 1280", "\"width\":1280", r3);

            // 4. Browser.setWindowBounds + Browser.getWindowBounds
            RelayWebSocket.writeMaskedTextFrame(cOut,
                    "{\"id\":4,\"sessionId\":\"sess-99\",\"method\":\"Browser.setWindowBounds\",\"params\":{\"windowId\":1,\"bounds\":{\"width\":800,\"height\":600}}}");
            String r4 = readReplyForId(cIn, 4, events);
            assertEq("setWindowBounds id", Integer.valueOf(4), CdpJsonUtil.extractIntField(r4, "id"));
            assertEq("resized width", 800, vpWidth.get());
            assertEq("resized height", 600, vpHeight.get());

            RelayWebSocket.writeMaskedTextFrame(cOut,
                    "{\"id\":5,\"method\":\"Browser.getWindowBounds\",\"params\":{\"windowId\":1}}");
            String r5 = readReplyForId(cIn, 5, events);
            assertContains("getWindowBounds 800", "\"width\":800", r5);

            // 5. Target.closeTarget
            events.clear();
            RelayWebSocket.writeMaskedTextFrame(cOut,
                    "{\"id\":6,\"method\":\"Target.closeTarget\",\"params\":{\"targetId\":\"tab-1\"}}");
            String r6 = readReplyForId(cIn, 6, events);
            assertContains("closeTarget success true", "\"success\":true", r6);
            assertEq("closeTarget recorded", "tab-1", closedIds.get(0));
            assertTrue("closeTarget emits detachedFromTarget",
                    events.stream().anyMatch(ev -> ev.contains("Target.detachedFromTarget") && ev.contains("tab_sess_tab-1")));

            // 6. Target.getBrowserContexts error fallback
            RelayWebSocket.writeMaskedTextFrame(cOut, "{\"id\":7,\"method\":\"Target.getBrowserContexts\"}");
            String r7 = readReplyForId(cIn, 7, events);
            assertEq("getBrowserContexts fallback", "{\"id\":7,\"result\":{\"browserContextIds\":[]}}", r7);

            // 7. Pass-through Page.navigate for allowed https:// URL
            RelayWebSocket.writeMaskedTextFrame(cOut,
                    "{\"id\":8,\"sessionId\":\"sess-99\",\"method\":\"Page.navigate\",\"params\":{\"url\":\"https://example.org\"}}");
            String r8 = readReplyForId(cIn, 8, events);
            assertContains("passthrough Page.navigate frameId", "\"frameId\":\"F1\"", r8);
            assertEq("passthrough sessionId", "sess-99", CdpJsonUtil.extractStringField(r8, "sessionId"));

            // 7b. Blocked disallowed schemes in Target.createTarget and Page.navigate
            int createdBefore = createdUrls.size();
            RelayWebSocket.writeMaskedTextFrame(cOut,
                    "{\"id\":81,\"method\":\"Target.createTarget\",\"params\":{\"url\":\"file:///etc/passwd\"}}");
            String r81 = readReplyForId(cIn, 81, events);
            assertContains("createTarget file:// blocked", "\"error\"", r81);
            assertEq("createTarget file:// never invoked tab creation", createdBefore, createdUrls.size());

            RelayWebSocket.writeMaskedTextFrame(cOut,
                    "{\"id\":82,\"sessionId\":\"sess-99\",\"method\":\"Page.navigate\",\"params\":{\"url\":\"file:///data/user/0/com.agy/files/logs/gateway.token\"}}");
            String r82 = readReplyForId(cIn, 82, events);
            assertContains("Page.navigate file:// blocked", "\"error\"", r82);

            RelayWebSocket.writeMaskedTextFrame(cOut,
                    "{\"id\":83,\"sessionId\":\"sess-99\",\"method\":\"Page.navigate\",\"params\":{\"url\":\"javascript:alert(1)\"}}");
            String r83 = readReplyForId(cIn, 83, events);
            assertContains("Page.navigate javascript: blocked", "\"error\"", r83);

            RelayWebSocket.writeMaskedTextFrame(cOut,
                    "{\"id\":84,\"sessionId\":\"sess-99\",\"method\":\"Page.navigate\",\"params\":{\"url\":\"content://com.agy.fileprovider/secret\"}}");
            String r84 = readReplyForId(cIn, 84, events);
            assertContains("Page.navigate content:// blocked", "\"error\"", r84);

            // 8. Browser.close
            RelayWebSocket.writeMaskedTextFrame(cOut, "{\"id\":9,\"method\":\"Browser.close\"}");
            String r9 = readReplyForId(cIn, 9, events);
            assertEq("Browser.close reply", "{\"id\":9,\"result\":{}}", r9);

            // 9. Ping/Pong
            RelayWebSocket.writeMaskedFrame(cOut, RelayWebSocket.OP_PING, "hi".getBytes(StandardCharsets.UTF_8));
            RelayWebSocket.Frame pong = RelayWebSocket.readFrame(cIn);
            assertEq("pong opcode", RelayWebSocket.OP_PONG, pong.opcode);
            assertEq("pong payload", "hi", pong.text());

            RelayWebSocket.writeMaskedFrame(cOut, RelayWebSocket.OP_CLOSE, new byte[0]);
            assertTrue("upstream never received raw browser setAutoAttach exclude:page",
                    upstreamReceived.stream().noneMatch(m -> m.contains("\"exclude\":true")));
        } finally {
            IoUtil.closeQuietly(upstreamServer);
            IoUtil.closeQuietly(bridgeServer);
            upstreamTask.cancel(true);
            bridgeTask.cancel(true);
            exec.shutdownNow();
        }
    }

    private static void testCdpLoopbackProxyCoreBuiltinAndExternal() throws Exception {
        File root = createTempDir("agy-cdp-router-");
        File filesDir = new File(root, "files");
        File cacheDir = new File(root, "cache");
        filesDir.mkdirs();
        cacheDir.mkdirs();

        ExecutorService exec = Executors.newCachedThreadPool();
        AtomicReference<String> externalSawWsPath = new AtomicReference<>();

        // Allocate a closed port for initial external_cdp_port so built-in backend wins first.
        int closedPort;
        try (ServerSocket tmp = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            closedPort = tmp.getLocalPort();
        }
        File extPortFile = new File(CdpConfigSeeder.getBrowserUserDataDir(filesDir), "external_cdp_port");
        writeUtf8(extPortFile, closedPort + "\n");

        ServerSocket builtinServer = startMockCdpServer(exec, "/devtools/browser", null);
        ServerSocket externalServer = null;
        CdpLoopbackProxyCore router = new CdpLoopbackProxyCore(
                filesDir, cacheDir, 0, builtinServer::getLocalPort);

        try {
            int routerPort = router.start();
            assertTrue("router bound ephemeral port", routerPort > 0);
            String activePortTxt = readUtf8(new File(CdpConfigSeeder.getBrowserUserDataDir(filesDir), "DevToolsActivePort"));
            String secretWsPath = router.getBrowserWsPath();
            assertTrue("secret ws path starts with /devtools/browser/",
                    secretWsPath.startsWith("/devtools/browser/") && secretWsPath.length() > "/devtools/browser/".length() + 16);
            assertEq("DevToolsActivePort updated with secret path", routerPort + "\n" + secretWsPath + "\n", activePortTxt);

            // 1. Built-in HTTP /json/version & /json/list rewrite (no secret leaked)
            String verResp = httpGet("127.0.0.1", routerPort, "/json/version");
            assertContains("builtin version ws host rewritten",
                    "ws://127.0.0.1:" + routerPort + "/devtools/browser", verResp);
            assertFalse("version response does not leak router secret", verResp.contains(router.getBrowserWsSecret()));
            assertEq("router mode builtin", "builtin", router.getActiveBackendMode());

            String listResp = httpGet("127.0.0.1", routerPort, "/json/list");
            assertContains("builtin list ws host rewritten",
                    "ws://127.0.0.1:" + routerPort + "/devtools/page/PAGE1", listResp);

            // 2. Built-in WebSocket echo via DevToolsActivePort secret path
            try (Socket ws = new Socket(InetAddress.getByName("127.0.0.1"), routerPort)) {
                ws.setSoTimeout(3000);
                performClientWsHandshake(ws.getOutputStream(), ws.getInputStream(),
                        secretWsPath, "127.0.0.1:" + routerPort);
                RelayWebSocket.writeMaskedTextFrame(ws.getOutputStream(), "ping-builtin");
                assertEq("builtin ws echo", "echo:ping-builtin", RelayWebSocket.readFrame(ws.getInputStream()).text());
            }

            // 2b. Security checks on router: Origin rejection, Host validation, secret path enforcement
            String originHttpResp = sendRawHttp(routerPort,
                    "GET /json/version HTTP/1.1\r\nHost: 127.0.0.1:" + routerPort
                            + "\r\nOrigin: https://evil.com\r\nConnection: close\r\n\r\n");
            assertContains("HTTP Origin header rejected 403", "HTTP/1.1 403 Forbidden", originHttpResp);

            String originWsResp = sendRawHttp(routerPort,
                    "GET " + secretWsPath + " HTTP/1.1\r\nHost: 127.0.0.1:" + routerPort
                            + "\r\nOrigin: https://evil.com\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                            + "Sec-WebSocket-Key: MTIzNDU2Nzg5MDEyMzQ1Ng==\r\nSec-WebSocket-Version: 13\r\n\r\n");
            assertContains("WS Origin header rejected 403", "HTTP/1.1 403 Forbidden", originWsResp);

            String badHostResp = sendRawHttp(routerPort,
                    "GET /json/version HTTP/1.1\r\nHost: attacker.com:" + routerPort
                            + "\r\nConnection: close\r\n\r\n");
            assertContains("DNS rebinding Host rejected 403", "HTTP/1.1 403 Forbidden", badHostResp);

            String badHostWsResp = sendRawHttp(routerPort,
                    "GET " + secretWsPath + " HTTP/1.1\r\nHost: 127.0.0.1.evil.com:" + routerPort
                            + "\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                            + "Sec-WebSocket-Key: MTIzNDU2Nzg5MDEyMzQ1Ng==\r\nSec-WebSocket-Version: 13\r\n\r\n");
            assertContains("WS DNS rebinding Host rejected 403", "HTTP/1.1 403 Forbidden", badHostWsResp);

            String bareWsResp = sendRawHttp(routerPort,
                    "GET /devtools/browser HTTP/1.1\r\nHost: 127.0.0.1:" + routerPort
                            + "\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                            + "Sec-WebSocket-Key: MTIzNDU2Nzg5MDEyMzQ1Ng==\r\nSec-WebSocket-Version: 13\r\n\r\n");
            assertContains("bare /devtools/browser WS rejected 403", "HTTP/1.1 403 Forbidden", bareWsResp);

            String wrongSecretWsResp = sendRawHttp(routerPort,
                    "GET /devtools/browser/wrong-secret HTTP/1.1\r\nHost: 127.0.0.1:" + routerPort
                            + "\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                            + "Sec-WebSocket-Key: MTIzNDU2Nzg5MDEyMzQ1Ng==\r\nSec-WebSocket-Version: 13\r\n\r\n");
            assertContains("wrong secret WS rejected 403", "HTTP/1.1 403 Forbidden", wrongSecretWsResp);

            String unauthPageWsResp = sendRawHttp(routerPort,
                    "GET /devtools/page/PAGE1 HTTP/1.1\r\nHost: 127.0.0.1:" + routerPort
                            + "\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                            + "Sec-WebSocket-Key: MTIzNDU2Nzg5MDEyMzQ1Ng==\r\nSec-WebSocket-Version: 13\r\n\r\n");
            assertContains("unauthenticated /devtools/page WS rejected 403", "HTTP/1.1 403 Forbidden", unauthPageWsResp);

            // 3. Spin up external Chrome CDP server with UUID browser path and point external_cdp_port at it
            externalServer = startMockCdpServer(exec, "/devtools/browser/ext-uuid-123", externalSawWsPath);
            writeUtf8(extPortFile, externalServer.getLocalPort() + "\n");

            String extVerResp = httpGet("127.0.0.1", routerPort, "/json/version");
            assertContains("external version ws path rewritten",
                    "ws://127.0.0.1:" + routerPort + "/devtools/browser/ext-uuid-123", extVerResp);
            assertEq("router mode external", "external", router.getActiveBackendMode());

            // 4. Client requesting DevToolsActivePort secret path gets routed to /devtools/browser/ext-uuid-123
            try (Socket ws = new Socket(InetAddress.getByName("127.0.0.1"), routerPort)) {
                ws.setSoTimeout(3000);
                performClientWsHandshake(ws.getOutputStream(), ws.getInputStream(),
                        secretWsPath, "127.0.0.1:" + routerPort);
                RelayWebSocket.writeMaskedTextFrame(ws.getOutputStream(), "ping-ext");
                assertEq("external ws echo", "echo:ping-ext", RelayWebSocket.readFrame(ws.getInputStream()).text());
                assertEq("external ws path rewritten", "/devtools/browser/ext-uuid-123", externalSawWsPath.get());
            }
        } finally {
            router.stop();
            IoUtil.closeQuietly(builtinServer);
            IoUtil.closeQuietly(externalServer);
            exec.shutdownNow();
            deleteRecursive(root);
        }
    }

    private static ServerSocket startMockCdpServer(
            ExecutorService exec, String browserWsPath, AtomicReference<String> seenWsPath) throws IOException {
        ServerSocket ss = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
        int p = ss.getLocalPort();
        exec.submit(() -> {
            while (!ss.isClosed()) {
                try (Socket s = ss.accept()) {
                    InputStream in = s.getInputStream();
                    OutputStream out = s.getOutputStream();
                    String reqLine = readAsciiLine(in);
                    if (reqLine == null) {
                        continue;
                    }
                    Map<String, String> headers = readRemainingHeaders(in);
                    String path = reqLine.split(" ")[1];
                    if ("websocket".equalsIgnoreCase(headerIgnoreCase(headers, "upgrade"))) {
                        if (seenWsPath != null) {
                            seenWsPath.set(path);
                        }
                        RelayWebSocket.performServerHandshake(out, headers);
                        while (true) {
                            RelayWebSocket.Frame f = RelayWebSocket.readFrame(in);
                            if (f == null || f.opcode == RelayWebSocket.OP_CLOSE) {
                                break;
                            }
                            if (f.opcode == RelayWebSocket.OP_TEXT) {
                                RelayWebSocket.writeTextFrame(out, "echo:" + f.text());
                            }
                        }
                    } else if ("/json/version".equals(path)) {
                        String body = "{\"Browser\":\"Chrome/149.0\",\"webSocketDebuggerUrl\":\"ws://127.0.0.1:"
                                + p + browserWsPath + "\"}";
                        writeHttpJson(out, body);
                    } else if ("/json/list".equals(path) || "/json".equals(path)) {
                        String body = "[{\"id\":\"PAGE1\",\"type\":\"page\",\"url\":\"about:blank\","
                                + "\"webSocketDebuggerUrl\":\"ws://127.0.0.1:" + p + "/devtools/page/PAGE1\"}]";
                        writeHttpJson(out, body);
                    }
                } catch (IOException ignored) {
                }
            }
        });
        return ss;
    }

    private static void writeHttpJson(OutputStream out, String json) throws IOException {
        byte[] b = json.getBytes(StandardCharsets.UTF_8);
        String head = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: "
                + b.length + "\r\nConnection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.US_ASCII));
        out.write(b);
        out.flush();
    }

    private static void testUrlSchemeAndHostSecurityPolicies() {
        // Allowed URLs
        assertTrue("http allowed", CdpJsonUtil.isAllowedNavigationUrl("http://example.com"));
        assertTrue("https allowed", CdpJsonUtil.isAllowedNavigationUrl("https://example.com/a?b=1"));
        assertTrue("HTTP uppercase allowed", CdpJsonUtil.isAllowedNavigationUrl("HTTP://127.0.0.1:8080/"));
        assertTrue("about:blank allowed", CdpJsonUtil.isAllowedNavigationUrl("about:blank"));
        assertTrue("ABOUT:BLANK allowed", CdpJsonUtil.isAllowedNavigationUrl("ABOUT:BLANK"));

        // Disallowed URLs
        String[] badUrls = {
                null,
                "",
                "   ",
                "file:///etc/passwd",
                "FILE:///data/user/0/com.agy/files/logs/gateway.token",
                "content://com.agy.fileprovider/root/secret",
                "javascript:alert(1)",
                "JavaScript:fetch('http://127.0.0.1:45160')",
                "data:text/html,<script>alert(1)</script>",
                "blob:https://example.com/uuid",
                "about:srcdoc",
                "chrome://settings",
                "intent://scan/#Intent;end",
                "http:///no-host",
                "https://\nexample.com"
        };
        for (String u : badUrls) {
            assertFalse("disallowed navigation URL <" + u + ">", CdpJsonUtil.isAllowedNavigationUrl(u));
        }

        // Interactive address bar normalization
        assertEq("bare host normalized to https", "https://example.com/docs",
                CdpJsonUtil.normalizeUserNavigationUrl("example.com/docs"));
        assertEq("host:port normalized to https", "https://localhost:3000/app",
                CdpJsonUtil.normalizeUserNavigationUrl("localhost:3000/app"));
        assertEq("about:blank preserved", "about:blank",
                CdpJsonUtil.normalizeUserNavigationUrl("about:blank"));
        assertEq("file:// rejected by normalize", null,
                CdpJsonUtil.normalizeUserNavigationUrl("file:///etc/passwd"));
        assertEq("javascript: rejected by normalize", null,
                CdpJsonUtil.normalizeUserNavigationUrl("javascript:alert(1)"));
        assertEq("data: rejected by normalize", null,
                CdpJsonUtil.normalizeUserNavigationUrl("data:text/html,hi"));
        assertEq("content:// rejected by normalize", null,
                CdpJsonUtil.normalizeUserNavigationUrl("content://settings/secure"));

        // Loopback Host header validation
        assertTrue("Host 127.0.0.1:45170", CdpJsonUtil.isAllowedLoopbackHostHeader("127.0.0.1:45170"));
        assertTrue("Host 127.0.0.1", CdpJsonUtil.isAllowedLoopbackHostHeader("127.0.0.1"));
        assertTrue("Host localhost:45170", CdpJsonUtil.isAllowedLoopbackHostHeader("localhost:45170"));
        assertTrue("Host LOCALHOST", CdpJsonUtil.isAllowedLoopbackHostHeader("LOCALHOST"));
        assertFalse("Host evil.com", CdpJsonUtil.isAllowedLoopbackHostHeader("evil.com"));
        assertFalse("Host evil.com:45170", CdpJsonUtil.isAllowedLoopbackHostHeader("evil.com:45170"));
        assertFalse("Host 127.0.0.1.evil.com:45170", CdpJsonUtil.isAllowedLoopbackHostHeader("127.0.0.1.evil.com:45170"));
        assertFalse("Host localhost.evil.com", CdpJsonUtil.isAllowedLoopbackHostHeader("localhost.evil.com"));
        assertFalse("Host empty", CdpJsonUtil.isAllowedLoopbackHostHeader(""));
        assertFalse("Host invalid port", CdpJsonUtil.isAllowedLoopbackHostHeader("127.0.0.1:70000"));
    }

    private static String sendRawHttp(int port, String rawReq) throws IOException {
        try (Socket s = new Socket(InetAddress.getByName("127.0.0.1"), port)) {
            s.setSoTimeout(3000);
            OutputStream out = s.getOutputStream();
            out.write(rawReq.getBytes(StandardCharsets.US_ASCII));
            out.flush();
            return new String(IoUtil.readAllBytes(s.getInputStream()), StandardCharsets.UTF_8);
        }
    }

    private static String httpGet(String host, int port, String path) throws IOException {
        try (Socket s = new Socket(InetAddress.getByName(host), port)) {
            s.setSoTimeout(3000);
            OutputStream out = s.getOutputStream();
            out.write(("GET " + path + " HTTP/1.1\r\nHost: " + host + ":" + port + "\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            out.flush();
            return new String(IoUtil.readAllBytes(s.getInputStream()), StandardCharsets.UTF_8);
        }
    }

    private static void performClientWsHandshake(
            OutputStream out, InputStream in, String path, String host) throws IOException {
        String key = RelayCodec.base64Encode("1234567890123456".getBytes(StandardCharsets.US_ASCII));
        String req = "GET " + path + " HTTP/1.1\r\n"
                + "Host: " + host + "\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Key: " + key + "\r\n"
                + "Sec-WebSocket-Version: 13\r\n\r\n";
        out.write(req.getBytes(StandardCharsets.US_ASCII));
        out.flush();
        String status = readAsciiLine(in);
        if (status == null || !status.contains(" 101")) {
            throw new IOException("Expected 101 Switching Protocols, got: " + status);
        }
        readRemainingHeaders(in);
    }

    private static Map<String, String> readHttpRequestHeaders(InputStream in) throws IOException {
        readAsciiLine(in);
        return readRemainingHeaders(in);
    }

    private static Map<String, String> readRemainingHeaders(InputStream in) throws IOException {
        Map<String, String> headers = new LinkedHashMap<>();
        String line;
        while ((line = readAsciiLine(in)) != null && !line.isEmpty()) {
            int idx = line.indexOf(':');
            if (idx > 0) {
                headers.put(line.substring(0, idx).trim(), line.substring(idx + 1).trim());
            }
        }
        return headers;
    }

    private static String headerIgnoreCase(Map<String, String> headers, String key) {
        for (Map.Entry<String, String> e : headers.entrySet()) {
            if (key.equalsIgnoreCase(e.getKey())) {
                return e.getValue();
            }
        }
        return null;
    }

    private static String readAsciiLine(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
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

    private static String readUtf8(File f) throws IOException {
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    private static void writeUtf8(File f, String s) throws IOException {
        File parent = f.getParentFile();
        if (parent != null) {
            parent.mkdirs();
        }
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(s.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) {
            return;
        }
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteRecursive(child);
                }
            }
        }
        f.delete();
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

    private static void testTabManagerSingletonRecreatesAfterDestroyAll() {
        AgentBrowserTabManager first = AgentBrowserTabManager.getOrCreateForTest();
        assertTrue("first instance created", first != null);
        assertFalse("first instance not destroyed", first.isDestroyed());
        assertTrue("peekInstance returns first", AgentBrowserTabManager.peekInstance() == first);

        first.destroyAll();
        assertTrue("first instance marked destroyed", first.isDestroyed());
        assertEq("peekInstance cleared after destroyAll", null, AgentBrowserTabManager.peekInstance());

        AgentBrowserTabManager second = AgentBrowserTabManager.getOrCreateForTest();
        assertTrue("second instance created after destroyAll", second != null);
        assertTrue("second instance is distinct from destroyed first", second != first);
        assertFalse("second instance is usable (not destroyed)", second.isDestroyed());
        assertTrue("peekInstance returns fresh second instance", AgentBrowserTabManager.peekInstance() == second);

        // Redundant destroyAll() on stale first instance must not clear active second singleton.
        first.destroyAll();
        assertTrue("stale destroyAll preserves active singleton", AgentBrowserTabManager.peekInstance() == second);
        assertFalse("active second instance remains usable", second.isDestroyed());

        second.destroyAll();
        assertEq("peekInstance cleared after final destroyAll", null, AgentBrowserTabManager.peekInstance());
    }

    public static void main(String[] args) throws Exception {
        testConfigSeeder();
        testCdpJsonUtil();
        testUrlSchemeAndHostSecurityPolicies();
        testCdpWsInterceptor();
        testCdpLoopbackProxyCoreBuiltinAndExternal();
        testTabManagerSingletonRecreatesAfterDestroyAll();
        System.out.println("AgentBrowserCdpTest: ALL " + passed + " ASSERTIONS PASSED");
    }
}
