package com.agy.browser;

import com.agy.remote.RelayWebSocket;
import com.agy.util.IoUtil;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Bidirectional CDP WebSocket bridge between an external Puppeteer client and
 * Android WebView's @webview_devtools_remote socket.
 *
 * <p>Synthesizes Chrome's Tab-Target hierarchy (browser -> virtual "tab" target
 * -> child "page" target) over Android WebView's flat page/webview targets,
 * normalizes "webview" target types to "page", and shims desktop Target/Browser
 * CDP methods omitted by Android WebView.
 */
public final class CdpWsInterceptor {

    public interface TabActions {
        String createTarget(String url) throws IOException;
        boolean closeTarget(String targetId);
        void activateTarget(String targetId);
        int[] getViewportSize();
        void resizeViewport(int width, int height);
    }

    private static final class TargetMeta {
        final String pageId;
        final String tabId;
        final String tabSessionId;
        volatile String title = "";
        volatile String url = "about:blank";
        volatile String pageSessionId;
        volatile boolean pageCreatedEmitted;
        volatile boolean tabAttachedEmitted;
        volatile boolean pageAttachedEmitted;
        volatile boolean destroyedEmitted;

        TargetMeta(String pageId) {
            this.pageId = pageId;
            this.tabId = "tab_" + pageId;
            this.tabSessionId = "tab_sess_" + pageId;
        }
    }

    private static final class FallbackEntry {
        final String method;
        final String sessionId;

        FallbackEntry(String method, String sessionId) {
            this.method = method;
            this.sessionId = sessionId;
        }
    }

    private static final class BridgeState {
        final OutputStream clientOut;
        final OutputStream upstreamOut;
        final TabActions tabs;
        final Object clientWriteLock = new Object();
        final Object upstreamWriteLock = new Object();
        final Map<String, TargetMeta> targetsByPageId = new ConcurrentHashMap<>();
        final Map<String, TargetMeta> targetsByTabSession = new ConcurrentHashMap<>();
        final Map<String, TargetMeta> targetsByPageSession = new ConcurrentHashMap<>();
        final AtomicBoolean browserAutoAttach = new AtomicBoolean(false);
        final AtomicInteger internalIdSeq = new AtomicInteger(900_000_000);
        final Map<Integer, CompletableFuture<String>> internalPending = new ConcurrentHashMap<>();
        final Map<Integer, FallbackEntry> pendingFallbacks = new ConcurrentHashMap<>();

        BridgeState(OutputStream clientOut, OutputStream upstreamOut, TabActions tabs) {
            this.clientOut = clientOut;
            this.upstreamOut = upstreamOut;
            this.tabs = tabs;
        }
    }

    private CdpWsInterceptor() {
    }

    public static void bridgeBrowserWebSocket(
            InputStream clientIn,
            OutputStream clientOut,
            InputStream upstreamIn,
            OutputStream upstreamOut,
            TabActions tabs,
            ExecutorService executor) throws IOException {
        final BridgeState state = new BridgeState(clientOut, upstreamOut, tabs);

        Future<?> upstreamReader = executor.submit(() -> {
            try {
                while (true) {
                    RelayWebSocket.Frame frame = RelayWebSocket.readFrame(upstreamIn);
                    if (frame == null) {
                        break;
                    }
                    if (frame.opcode == RelayWebSocket.OP_PING) {
                        synchronized (state.upstreamWriteLock) {
                            RelayWebSocket.writeMaskedFrame(upstreamOut, RelayWebSocket.OP_PONG, frame.payload);
                        }
                    } else if (frame.opcode == RelayWebSocket.OP_CLOSE) {
                        sendClientCloseQuietly(state);
                        break;
                    } else if (frame.opcode == RelayWebSocket.OP_TEXT) {
                        handleUpstreamText(state, frame.text());
                    } else if (frame.opcode == RelayWebSocket.OP_BINARY) {
                        synchronized (state.clientWriteLock) {
                            RelayWebSocket.writeBinaryFrame(clientOut, frame.payload);
                        }
                    }
                }
            } catch (IOException ignored) {
            } finally {
                IOException closed = new IOException("Upstream WebSocket closed");
                for (CompletableFuture<String> fut : state.internalPending.values()) {
                    fut.completeExceptionally(closed);
                }
                state.internalPending.clear();
                IoUtil.closeQuietly(clientIn);
                IoUtil.closeQuietly(clientOut);
            }
        });

        try {
            while (true) {
                RelayWebSocket.Frame frame = RelayWebSocket.readFrame(clientIn);
                if (frame == null) {
                    break;
                }
                if (frame.opcode == RelayWebSocket.OP_PING) {
                    synchronized (state.clientWriteLock) {
                        RelayWebSocket.writePongFrame(clientOut, frame.payload);
                    }
                } else if (frame.opcode == RelayWebSocket.OP_PONG) {
                    // No-op keepalive reply.
                } else if (frame.opcode == RelayWebSocket.OP_CLOSE) {
                    synchronized (state.upstreamWriteLock) {
                        try {
                            RelayWebSocket.writeMaskedFrame(upstreamOut, RelayWebSocket.OP_CLOSE, frame.payload);
                        } catch (IOException ignored) {
                        }
                    }
                    sendClientCloseQuietly(state);
                    break;
                } else if (frame.opcode == RelayWebSocket.OP_BINARY) {
                    synchronized (state.upstreamWriteLock) {
                        RelayWebSocket.writeMaskedFrame(upstreamOut, RelayWebSocket.OP_BINARY, frame.payload);
                    }
                } else if (frame.opcode == RelayWebSocket.OP_TEXT) {
                    handleClientText(state, frame.text());
                }
            }
        } finally {
            IoUtil.closeQuietly(upstreamIn);
            IoUtil.closeQuietly(upstreamOut);
            upstreamReader.cancel(true);
        }
    }

    private static void handleClientText(BridgeState state, String text) throws IOException {
        Integer idObj = CdpJsonUtil.extractIntField(text, "id");
        String method = CdpJsonUtil.extractStringField(text, "method");
        if (idObj == null || method == null) {
            sendUpstreamText(state, text);
            return;
        }

        int id = idObj.intValue();
        String sessionId = CdpJsonUtil.extractStringField(text, "sessionId");
        String paramsJson = CdpJsonUtil.extractRawField(text, "params");

        // 1. Virtual tab session commands (synthesized parent sessions for Puppeteer CdpPage)
        if (sessionId != null && state.targetsByTabSession.containsKey(sessionId)) {
            handleVirtualTabSessionCommand(state, id, sessionId, method);
            return;
        }

        // 2. Window bounds commands (can arrive on browser OR page sessions)
        if ("Browser.getWindowForTarget".equals(method)) {
            int[] vp = safeViewport(state.tabs);
            sendClientText(state, buildResultJson(id, sessionId,
                    "{\"windowId\":1,\"bounds\":" + boundsJson(vp[0], vp[1]) + "}"));
            return;
        }
        if ("Browser.getWindowBounds".equals(method)) {
            int[] vp = safeViewport(state.tabs);
            sendClientText(state, buildResultJson(id, sessionId,
                    "{\"bounds\":" + boundsJson(vp[0], vp[1]) + "}"));
            return;
        }
        if ("Browser.setWindowBounds".equals(method)) {
            if (paramsJson != null) {
                String boundsObj = CdpJsonUtil.extractRawField(paramsJson, "bounds");
                if (boundsObj != null) {
                    int[] vp = safeViewport(state.tabs);
                    Integer wObj = CdpJsonUtil.extractIntField(boundsObj, "width");
                    Integer hObj = CdpJsonUtil.extractIntField(boundsObj, "height");
                    int w = (wObj != null && wObj.intValue() > 0) ? wObj.intValue() : vp[0];
                    int h = (hObj != null && hObj.intValue() > 0) ? hObj.intValue() : vp[1];
                    state.tabs.resizeViewport(w, h);
                }
            }
            sendClientText(state, buildResultJson(id, sessionId, "{}"));
            return;
        }

        // 3. Browser-level commands (no sessionId)
        if (sessionId == null || sessionId.isEmpty()) {
            if ("Browser.close".equals(method)) {
                sendClientText(state, buildResultJson(id, null, "{}"));
                return;
            }
            if ("Target.setDiscoverTargets".equals(method)) {
                handleSetDiscoverTargets(state, id, paramsJson);
                return;
            }
            if ("Target.setAutoAttach".equals(method)) {
                handleBrowserSetAutoAttach(state, id, paramsJson);
                return;
            }
            if ("Target.createTarget".equals(method)) {
                handleCreateTarget(state, id, paramsJson);
                return;
            }
            if ("Target.closeTarget".equals(method)) {
                handleCloseTarget(state, id, paramsJson);
                return;
            }
            if ("Target.activateTarget".equals(method)) {
                String rawId = paramsJson != null ? CdpJsonUtil.extractStringField(paramsJson, "targetId") : null;
                TargetMeta meta = resolveTargetMeta(state, rawId);
                String targetPageId = meta != null ? meta.pageId : rawId;
                if (targetPageId != null && !targetPageId.isEmpty()) {
                    state.tabs.activateTarget(targetPageId);
                }
                sendClientText(state, buildResultJson(id, null, "{}"));
                return;
            }
            if ("Target.getBrowserContexts".equals(method)) {
                state.pendingFallbacks.put(idObj, new FallbackEntry("Target.getBrowserContexts", null));
                sendUpstreamText(state, text);
                return;
            }
            if ("Target.getTargets".equals(method)) {
                state.pendingFallbacks.put(idObj, new FallbackEntry("Target.getTargets", null));
                sendUpstreamText(state, "{\"id\":" + id + ",\"method\":\"Target.getTargets\",\"params\":{}}");
                return;
            }
            if ("Target.attachToTarget".equals(method) && paramsJson != null) {
                String rawId = CdpJsonUtil.extractStringField(paramsJson, "targetId");
                if (rawId != null && rawId.startsWith("tab_")) {
                    TargetMeta meta = resolveTargetMeta(state, rawId);
                    if (meta != null) {
                        emitTabAttachedIfNeeded(state, meta);
                        sendClientText(state, buildResultJson(id, null,
                                "{\"sessionId\":" + CdpJsonUtil.escapeString(meta.tabSessionId) + "}"));
                        return;
                    }
                }
            }
            sendUpstreamText(state, text);
            return;
        }

        // 4. Real page-session commands
        TargetMeta pageMeta = state.targetsByPageSession.get(sessionId);
        if ("Target.setAutoAttach".equals(method)) {
            state.pendingFallbacks.put(idObj, new FallbackEntry("Target.setAutoAttach", sessionId));
            String cleanReq = "{\"id\":" + id
                    + ",\"sessionId\":" + CdpJsonUtil.escapeString(sessionId)
                    + ",\"method\":\"Target.setAutoAttach\""
                    + ",\"params\":{\"autoAttach\":true,\"waitForDebuggerOnStart\":false,\"flatten\":true}}";
            sendUpstreamText(state, cleanReq);
            return;
        }
        if ("Page.bringToFront".equals(method) && pageMeta != null) {
            state.tabs.activateTarget(pageMeta.pageId);
            state.pendingFallbacks.put(idObj, new FallbackEntry("Page.bringToFront", sessionId));
            sendUpstreamText(state, text);
            return;
        }
        if ("Page.navigate".equals(method) && paramsJson != null) {
            String navUrl = CdpJsonUtil.extractStringField(paramsJson, "url");
            if (navUrl != null && !CdpJsonUtil.isAllowedNavigationUrl(navUrl)) {
                sendClientText(state, buildErrorJson(id, sessionId, -32000, "Disallowed URL scheme"));
                return;
            }
        }

        sendUpstreamText(state, text);
    }

    private static void handleVirtualTabSessionCommand(
            BridgeState state, int id, String tabSessionId, String method) throws IOException {
        TargetMeta meta = state.targetsByTabSession.get(tabSessionId);
        if (meta == null) {
            sendClientText(state, buildErrorJson(id, tabSessionId, -32000, "Tab session closed"));
            return;
        }
        if ("Target.setAutoAttach".equals(method)) {
            if (meta.pageSessionId == null || meta.pageSessionId.isEmpty()) {
                try {
                    String resp = sendInternalRequest(
                            state,
                            "Target.attachToTarget",
                            "{\"targetId\":" + CdpJsonUtil.escapeString(meta.pageId) + ",\"flatten\":true}",
                            null);
                    String resObj = CdpJsonUtil.extractRawField(resp, "result");
                    String pageSid = resObj != null ? CdpJsonUtil.extractStringField(resObj, "sessionId") : null;
                    if (pageSid == null || pageSid.isEmpty()) {
                        sendClientText(state, buildErrorJson(id, tabSessionId, -32000,
                                "Target.attachToTarget returned no sessionId"));
                        return;
                    }
                    meta.pageSessionId = pageSid;
                    state.targetsByPageSession.put(pageSid, meta);
                } catch (Exception e) {
                    sendClientText(state, buildErrorJson(id, tabSessionId, -32000,
                            e.getMessage() != null ? e.getMessage() : "attachToTarget failed"));
                    return;
                }
            }
            boolean emitPageAttach = false;
            synchronized (meta) {
                if (!meta.pageAttachedEmitted && meta.pageSessionId != null) {
                    meta.pageAttachedEmitted = true;
                    emitPageAttach = true;
                }
            }
            if (emitPageAttach) {
                String ev = "{\"method\":\"Target.attachedToTarget\""
                        + ",\"sessionId\":" + CdpJsonUtil.escapeString(meta.tabSessionId)
                        + ",\"params\":{\"sessionId\":" + CdpJsonUtil.escapeString(meta.pageSessionId)
                        + ",\"targetInfo\":" + pageTargetInfoJson(meta, true)
                        + ",\"waitingForDebugger\":false}}";
                sendClientText(state, ev);
            }
            sendClientText(state, buildResultJson(id, tabSessionId, "{}"));
            return;
        }
        if ("Target.getTargetInfo".equals(method)) {
            sendClientText(state, buildResultJson(id, tabSessionId,
                    "{\"targetInfo\":" + tabTargetInfoJson(meta, true) + "}"));
            return;
        }
        sendClientText(state, buildResultJson(id, tabSessionId, "{}"));
    }

    private static void handleSetDiscoverTargets(
            BridgeState state, int id, String paramsJson) throws IOException {
        boolean discover = true;
        if (paramsJson != null) {
            Boolean d = CdpJsonUtil.extractBooleanField(paramsJson, "discover");
            if (d != null) {
                discover = d.booleanValue();
            }
        }
        try {
            sendInternalRequest(state, "Target.setDiscoverTargets", "{\"discover\":" + discover + "}", null);
        } catch (IOException ignored) {
        }
        if (discover) {
            refreshTargetsFromUpstream(state);
            for (TargetMeta meta : state.targetsByPageId.values()) {
                emitPageTargetCreatedIfNeeded(state, meta);
            }
        }
        sendClientText(state, buildResultJson(id, null, "{}"));
    }

    private static void handleBrowserSetAutoAttach(
            BridgeState state, int id, String paramsJson) throws IOException {
        boolean autoAttach = true;
        if (paramsJson != null) {
            Boolean aa = CdpJsonUtil.extractBooleanField(paramsJson, "autoAttach");
            if (aa != null) {
                autoAttach = aa.booleanValue();
            }
        }
        state.browserAutoAttach.set(autoAttach);
        if (autoAttach) {
            refreshTargetsFromUpstream(state);
            for (TargetMeta meta : state.targetsByPageId.values()) {
                emitTabAttachedIfNeeded(state, meta);
            }
        }
        sendClientText(state, buildResultJson(id, null, "{}"));
    }

    private static void handleCreateTarget(
            BridgeState state, int id, String paramsJson) throws IOException {
        String url = paramsJson != null ? CdpJsonUtil.extractStringField(paramsJson, "url") : null;
        if (url == null || url.trim().isEmpty()) {
            url = "about:blank";
        } else {
            url = url.trim();
        }
        if (!CdpJsonUtil.isAllowedNavigationUrl(url)) {
            sendClientText(state, buildErrorJson(id, null, -32000, "Disallowed URL scheme"));
            return;
        }
        try {
            String pageId = state.tabs.createTarget(url);
            TargetMeta meta = ensureTargetMeta(state, pageId, "", url);
            emitPageTargetCreatedIfNeeded(state, meta);
            if (state.browserAutoAttach.get()) {
                emitTabAttachedIfNeeded(state, meta);
            }
            sendClientText(state, buildResultJson(id, null,
                    "{\"targetId\":" + CdpJsonUtil.escapeString(pageId) + "}"));
        } catch (Exception e) {
            sendClientText(state, buildErrorJson(id, null, -32000,
                    e.getMessage() != null ? e.getMessage() : "Target.createTarget failed"));
        }
    }

    private static void handleCloseTarget(
            BridgeState state, int id, String paramsJson) throws IOException {
        String rawId = paramsJson != null ? CdpJsonUtil.extractStringField(paramsJson, "targetId") : null;
        TargetMeta meta = resolveTargetMeta(state, rawId);
        String pageId = meta != null ? meta.pageId : rawId;
        boolean ok = pageId != null && !pageId.isEmpty() && state.tabs.closeTarget(pageId);
        if (ok && meta != null) {
            emitTargetDestroyedSequence(state, meta);
        }
        sendClientText(state, buildResultJson(id, null, "{\"success\":" + ok + "}"));
    }

    private static void handleUpstreamText(BridgeState state, String text) throws IOException {
        Integer idObj = CdpJsonUtil.extractIntField(text, "id");
        if (idObj != null) {
            CompletableFuture<String> internalFut = state.internalPending.remove(idObj);
            if (internalFut != null) {
                internalFut.complete(text);
                return;
            }
            FallbackEntry fb = state.pendingFallbacks.remove(idObj);
            if (fb != null) {
                if ("Target.getTargets".equals(fb.method)) {
                    sendClientText(state, CdpJsonUtil.normalizeWebViewTypeInJson(text));
                    return;
                }
                if (CdpJsonUtil.hasTopLevelKey(text, "error")) {
                    if ("Target.getBrowserContexts".equals(fb.method)) {
                        sendClientText(state, buildResultJson(idObj.intValue(), null, "{\"browserContextIds\":[]}"));
                        return;
                    }
                    sendClientText(state, buildResultJson(idObj.intValue(), fb.sessionId, "{}"));
                    return;
                }
            }
            sendClientText(state, CdpJsonUtil.normalizeWebViewTypeInJson(text));
            return;
        }

        String method = CdpJsonUtil.extractStringField(text, "method");
        String topSessionId = CdpJsonUtil.extractStringField(text, "sessionId");
        String paramsJson = CdpJsonUtil.extractRawField(text, "params");

        if ("Target.attachedToTarget".equals(method) && (topSessionId == null || topSessionId.isEmpty()) && paramsJson != null) {
            String targetInfo = CdpJsonUtil.extractRawField(paramsJson, "targetInfo");
            String rawType = targetInfo != null ? CdpJsonUtil.extractStringField(targetInfo, "type") : null;
            if (isPageLikeType(rawType)) {
                String pid = CdpJsonUtil.extractStringField(targetInfo, "targetId");
                String sid = CdpJsonUtil.extractStringField(paramsJson, "sessionId");
                if (pid != null && !pid.isEmpty() && sid != null && !sid.isEmpty()) {
                    TargetMeta meta = ensureTargetMeta(
                            state,
                            pid,
                            CdpJsonUtil.extractStringField(targetInfo, "title"),
                            CdpJsonUtil.extractStringField(targetInfo, "url"));
                    meta.pageSessionId = sid;
                    state.targetsByPageSession.put(sid, meta);
                }
                return;
            }
        }

        if (("Target.targetCreated".equals(method) || "Target.targetInfoChanged".equals(method)) && paramsJson != null) {
            String targetInfo = CdpJsonUtil.extractRawField(paramsJson, "targetInfo");
            if (targetInfo != null) {
                String rawType = CdpJsonUtil.extractStringField(targetInfo, "type");
                String pid = CdpJsonUtil.extractStringField(targetInfo, "targetId");
                if (isPageLikeType(rawType) && pid != null && !pid.isEmpty()) {
                    String title = CdpJsonUtil.extractStringField(targetInfo, "title");
                    String url = CdpJsonUtil.extractStringField(targetInfo, "url");
                    TargetMeta meta = ensureTargetMeta(state, pid, title, url);
                    if ("Target.targetCreated".equals(method)) {
                        emitPageTargetCreatedIfNeeded(state, meta);
                        if (state.browserAutoAttach.get()) {
                            emitTabAttachedIfNeeded(state, meta);
                        }
                        return;
                    }
                    String normalized = CdpJsonUtil.normalizeWebViewTypeInJson(text);
                    sendClientText(state, normalized);
                    return;
                }
            }
        }

        if ("Target.targetDestroyed".equals(method) && paramsJson != null) {
            String pid = CdpJsonUtil.extractStringField(paramsJson, "targetId");
            TargetMeta meta = pid != null ? state.targetsByPageId.get(pid) : null;
            if (meta != null) {
                emitTargetDestroyedSequence(state, meta);
                return;
            }
        }

        sendClientText(state, CdpJsonUtil.normalizeWebViewTypeInJson(text));
    }

    private static void refreshTargetsFromUpstream(BridgeState state) {
        try {
            String resp = sendInternalRequest(state, "Target.getTargets", "{}", null);
            String res = CdpJsonUtil.extractRawField(resp, "result");
            String arr = res != null ? CdpJsonUtil.extractRawField(res, "targetInfos") : null;
            List<String> objs = CdpJsonUtil.splitTopLevelArrayObjects(arr);
            for (String info : objs) {
                String rawType = CdpJsonUtil.extractStringField(info, "type");
                if (!isPageLikeType(rawType)) {
                    continue;
                }
                String pid = CdpJsonUtil.extractStringField(info, "targetId");
                if (pid == null || pid.isEmpty()) {
                    continue;
                }
                ensureTargetMeta(
                        state,
                        pid,
                        CdpJsonUtil.extractStringField(info, "title"),
                        CdpJsonUtil.extractStringField(info, "url"));
            }
        } catch (IOException ignored) {
        }
    }

    private static String sendInternalRequest(
            BridgeState state, String method, String paramsJson, String sessionId) throws IOException {
        int reqId = state.internalIdSeq.incrementAndGet();
        CompletableFuture<String> fut = new CompletableFuture<>();
        state.internalPending.put(Integer.valueOf(reqId), fut);

        StringBuilder sb = new StringBuilder();
        sb.append("{\"id\":").append(reqId);
        if (sessionId != null && !sessionId.isEmpty()) {
            sb.append(",\"sessionId\":").append(CdpJsonUtil.escapeString(sessionId));
        }
        sb.append(",\"method\":").append(CdpJsonUtil.escapeString(method));
        sb.append(",\"params\":").append(paramsJson != null ? paramsJson : "{}").append('}');

        try {
            sendUpstreamText(state, sb.toString());
            return fut.get(3, TimeUnit.SECONDS);
        } catch (Exception e) {
            state.internalPending.remove(Integer.valueOf(reqId));
            throw new IOException("Internal CDP call failed for " + method, e);
        }
    }

    private static void emitPageTargetCreatedIfNeeded(BridgeState state, TargetMeta meta) throws IOException {
        boolean shouldEmit = false;
        synchronized (meta) {
            if (!meta.pageCreatedEmitted) {
                meta.pageCreatedEmitted = true;
                shouldEmit = true;
            }
        }
        if (shouldEmit) {
            sendClientText(state,
                    "{\"method\":\"Target.targetCreated\",\"params\":{\"targetInfo\":"
                            + pageTargetInfoJson(meta, meta.pageSessionId != null) + "}}");
        }
    }

    private static void emitTabAttachedIfNeeded(BridgeState state, TargetMeta meta) throws IOException {
        boolean shouldEmit = false;
        synchronized (meta) {
            if (!meta.tabAttachedEmitted) {
                meta.tabAttachedEmitted = true;
                shouldEmit = true;
            }
        }
        if (shouldEmit) {
            state.targetsByTabSession.put(meta.tabSessionId, meta);
            String ev = "{\"method\":\"Target.attachedToTarget\""
                    + ",\"params\":{\"sessionId\":" + CdpJsonUtil.escapeString(meta.tabSessionId)
                    + ",\"targetInfo\":" + tabTargetInfoJson(meta, true)
                    + ",\"waitingForDebugger\":false}}";
            sendClientText(state, ev);
        }
    }

    private static void emitTargetDestroyedSequence(BridgeState state, TargetMeta meta) throws IOException {
        boolean shouldEmit = false;
        synchronized (meta) {
            if (!meta.destroyedEmitted) {
                meta.destroyedEmitted = true;
                shouldEmit = true;
            }
        }
        if (!shouldEmit) {
            return;
        }
        state.targetsByPageId.remove(meta.pageId);
        state.targetsByTabSession.remove(meta.tabSessionId);
        if (meta.pageSessionId != null) {
            state.targetsByPageSession.remove(meta.pageSessionId);
        }

        if (meta.pageAttachedEmitted && meta.pageSessionId != null) {
            sendClientText(state, "{\"method\":\"Target.detachedFromTarget\""
                    + ",\"sessionId\":" + CdpJsonUtil.escapeString(meta.tabSessionId)
                    + ",\"params\":{\"sessionId\":" + CdpJsonUtil.escapeString(meta.pageSessionId)
                    + ",\"targetId\":" + CdpJsonUtil.escapeString(meta.pageId) + "}}");
        }
        if (meta.tabAttachedEmitted) {
            sendClientText(state, "{\"method\":\"Target.detachedFromTarget\""
                    + ",\"params\":{\"sessionId\":" + CdpJsonUtil.escapeString(meta.tabSessionId)
                    + ",\"targetId\":" + CdpJsonUtil.escapeString(meta.tabId) + "}}");
            sendClientText(state, "{\"method\":\"Target.targetDestroyed\""
                    + ",\"params\":{\"targetId\":" + CdpJsonUtil.escapeString(meta.tabId) + "}}");
        }
        sendClientText(state, "{\"method\":\"Target.targetDestroyed\""
                + ",\"params\":{\"targetId\":" + CdpJsonUtil.escapeString(meta.pageId) + "}}");
    }

    private static TargetMeta ensureTargetMeta(
            BridgeState state, String pageId, String title, String url) {
        TargetMeta meta = state.targetsByPageId.computeIfAbsent(pageId, TargetMeta::new);
        if (title != null) {
            meta.title = title;
        }
        if (url != null && !url.isEmpty()) {
            meta.url = url;
        } else if (meta.url == null || meta.url.isEmpty()) {
            meta.url = "about:blank";
        }
        return meta;
    }

    private static TargetMeta resolveTargetMeta(BridgeState state, String rawTargetId) {
        if (rawTargetId == null || rawTargetId.isEmpty()) {
            return null;
        }
        TargetMeta direct = state.targetsByPageId.get(rawTargetId);
        if (direct != null) {
            return direct;
        }
        if (rawTargetId.startsWith("tab_")) {
            return state.targetsByPageId.get(rawTargetId.substring("tab_".length()));
        }
        return null;
    }

    private static boolean isPageLikeType(String type) {
        return "page".equals(type) || "webview".equals(type);
    }

    private static String pageTargetInfoJson(TargetMeta meta, boolean attached) {
        return targetInfoJson(meta.pageId, "page", meta.title, meta.url, attached);
    }

    private static String tabTargetInfoJson(TargetMeta meta, boolean attached) {
        return targetInfoJson(meta.tabId, "tab", meta.title, meta.url, attached);
    }

    private static String targetInfoJson(
            String id, String type, String title, String url, boolean attached) {
        String safeUrl = (url == null || url.isEmpty()) ? "about:blank" : url;
        String safeTitle = title != null ? title : "";
        return "{\"targetId\":" + CdpJsonUtil.escapeString(id)
                + ",\"type\":" + CdpJsonUtil.escapeString(type)
                + ",\"title\":" + CdpJsonUtil.escapeString(safeTitle)
                + ",\"url\":" + CdpJsonUtil.escapeString(safeUrl)
                + ",\"attached\":" + attached
                + ",\"canAccessOpener\":false}";
    }

    private static void sendClientText(BridgeState state, String text) throws IOException {
        synchronized (state.clientWriteLock) {
            RelayWebSocket.writeTextFrame(state.clientOut, text);
        }
    }

    private static void sendUpstreamText(BridgeState state, String text) throws IOException {
        synchronized (state.upstreamWriteLock) {
            RelayWebSocket.writeMaskedTextFrame(state.upstreamOut, text);
        }
    }

    private static void sendClientCloseQuietly(BridgeState state) {
        synchronized (state.clientWriteLock) {
            try {
                RelayWebSocket.writeCloseFrame(state.clientOut, 1000, "");
            } catch (IOException ignored) {
            }
        }
    }

    private static int[] safeViewport(TabActions tabs) {
        int[] vp = tabs != null ? tabs.getViewportSize() : null;
        if (vp == null || vp.length < 2 || vp[0] <= 0 || vp[1] <= 0) {
            return new int[]{1280, 720};
        }
        return vp;
    }

    private static String boundsJson(int width, int height) {
        return "{\"left\":0,\"top\":0,\"width\":" + width + ",\"height\":" + height
                + ",\"windowState\":\"normal\"}";
    }

    private static String buildResultJson(int id, String sessionId, String resultJson) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"id\":").append(id);
        if (sessionId != null && !sessionId.isEmpty()) {
            sb.append(",\"sessionId\":").append(CdpJsonUtil.escapeString(sessionId));
        }
        sb.append(",\"result\":").append(resultJson).append('}');
        return sb.toString();
    }

    private static String buildErrorJson(int id, String sessionId, int code, String message) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"id\":").append(id);
        if (sessionId != null && !sessionId.isEmpty()) {
            sb.append(",\"sessionId\":").append(CdpJsonUtil.escapeString(sessionId));
        }
        sb.append(",\"error\":{\"code\":").append(code)
                .append(",\"message\":").append(CdpJsonUtil.escapeString(message)).append("}}");
        return sb.toString();
    }
}
