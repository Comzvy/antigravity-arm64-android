package com.agy.ai;

/**
 * Pure-JVM unit tests for {@link AiProfileStore} hybrid BYOK key helpers
 * and {@link GeminiWireTranslator#normalizeJsonSchemaType(String)}.
 */
public final class HybridProxyTest {

    private static int passed = 0;

    private static void assertEq(String label, Object expected, Object actual) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(label + ": expected <" + expected + "> but got <" + actual + ">");
        }
        passed++;
    }

    private static void assertNull(String label, Object actual) {
        if (actual != null) {
            throw new AssertionError(label + ": expected null but got <" + actual + ">");
        }
        passed++;
    }

    private static void testByokModelKeys() {
        String key = AiProfileStore.makeByokModelKey("prof_123", "deepseek-chat");
        assertEq("makeByokModelKey", "agy-byok::prof_123::deepseek-chat", key);

        String[] parsed = AiProfileStore.parseByokModelKey(key);
        assertEq("parsed len", 2, parsed != null ? parsed.length : -1);
        assertEq("parsed profileId", "prof_123", parsed[0]);
        assertEq("parsed modelId", "deepseek-chat", parsed[1]);

        String[] openrouter = AiProfileStore.parseByokModelKey("agy-byok::p2::anthropic/claude-sonnet-4");
        assertEq("openrouter profileId", "p2", openrouter[0]);
        assertEq("openrouter modelId", "anthropic/claude-sonnet-4", openrouter[1]);

        assertNull("non-byok key", AiProfileStore.parseByokModelKey("gemini-2.5-pro"));
        assertNull("empty profileId", AiProfileStore.parseByokModelKey("agy-byok::::gpt-4.1"));
        assertNull("empty modelId", AiProfileStore.parseByokModelKey("agy-byok::p1::"));
    }

    private static void testSchemaTypeNormalization() {
        assertEq("OBJECT", "object", GeminiWireTranslator.normalizeJsonSchemaType("OBJECT"));
        assertEq("STRING", "string", GeminiWireTranslator.normalizeJsonSchemaType("STRING"));
        assertEq("INTEGER", "integer", GeminiWireTranslator.normalizeJsonSchemaType("INTEGER"));
        assertEq("NUMBER", "number", GeminiWireTranslator.normalizeJsonSchemaType("NUMBER"));
        assertEq("BOOLEAN", "boolean", GeminiWireTranslator.normalizeJsonSchemaType("BOOLEAN"));
        assertEq("ARRAY", "array", GeminiWireTranslator.normalizeJsonSchemaType("ARRAY"));
        assertEq("UNSPECIFIED", "string", GeminiWireTranslator.normalizeJsonSchemaType("TYPE_UNSPECIFIED"));
    }

    private static void testAuthorizationHeaderPreservation() {
        assertEq("preserve incoming when override null",
                "Bearer ya29.orig",
                CloudCodeHybridProxy.resolveEffectiveAuthorizationHeader("Bearer ya29.orig", null));
        assertEq("preserve incoming when override blank",
                "Bearer ya29.orig",
                CloudCodeHybridProxy.resolveEffectiveAuthorizationHeader("  Bearer ya29.orig  ", "   "));
        assertEq("override takes precedence when non-empty",
                "Bearer ya29.switched",
                CloudCodeHybridProxy.resolveEffectiveAuthorizationHeader("Bearer ya29.orig", "ya29.switched"));
        assertEq("empty when both empty",
                "",
                CloudCodeHybridProxy.resolveEffectiveAuthorizationHeader("", ""));
    }

    private static void testProxyEpochAndProjectHelpers() throws Exception {
        assertEq("strip epoch prefix with path",
                "/v1internal:fetchAvailableModels",
                CloudCodeHybridProxy.stripProxyEpochPrefix("/s3/v1internal:fetchAvailableModels"));
        assertEq("strip epoch prefix root",
                "/",
                CloudCodeHybridProxy.stripProxyEpochPrefix("/s12"));
        assertEq("preserve non-epoch path",
                "/v1internal:retrieveUserQuotaSummary",
                CloudCodeHybridProxy.stripProxyEpochPrefix("/v1internal:retrieveUserQuotaSummary"));
        assertEq("preserve /s-non-digit path",
                "/stream/foo",
                CloudCodeHybridProxy.stripProxyEpochPrefix("/stream/foo"));

        String rewrittenBare = CloudCodeHybridProxy.maybeRewriteProjectInJson(
                "{\"project\":\"proj-old\",\"model\":\"gemini-2.5-pro\"}",
                "proj-new",
                "/v1internal:generateContent");
        org.json.JSONObject rewrittenBareJson = new org.json.JSONObject(rewrittenBare);
        assertEq("rewrite bare project ID", "proj-new", rewrittenBareJson.getString("project"));
        assertEq("preserve model field on bare rewrite", "gemini-2.5-pro", rewrittenBareJson.getString("model"));
        String rewrittenPrefixed = CloudCodeHybridProxy.maybeRewriteProjectInJson(
                "{\"project\":\"projects/proj-old\"}",
                "proj-new",
                "/v1internal:generateContent");
        assertEq("preserve projects/ prefix",
                "projects/proj-new",
                new org.json.JSONObject(rewrittenPrefixed).getString("project"));
        assertEq("bypass loadCodeAssist",
                "{\"project\":\"proj-old\"}",
                CloudCodeHybridProxy.maybeRewriteProjectInJson(
                        "{\"project\":\"proj-old\"}",
                        "proj-new",
                        "/v1internal:loadCodeAssist"));

        org.json.JSONObject lcaStr = new org.json.JSONObject("{\"cloudaicompanionProject\":\"proj-str\"}");
        assertEq("extract string cloudaicompanionProject",
                "proj-str",
                CloudCodeHybridProxy.extractProjectIdFromLoadCodeAssist(lcaStr));
        org.json.JSONObject lcaObj = new org.json.JSONObject("{\"cloudaicompanionProject\":{\"id\":\"proj-obj\"}}");
        assertEq("extract object cloudaicompanionProject.id",
                "proj-obj",
                CloudCodeHybridProxy.extractProjectIdFromLoadCodeAssist(lcaObj));

        assertEq("reject missing override token when empty",
                Boolean.TRUE,
                CloudCodeHybridProxy.shouldRejectMissingOverrideToken(true, ""));
        assertEq("reject missing override token when null",
                Boolean.TRUE,
                CloudCodeHybridProxy.shouldRejectMissingOverrideToken(true, null));
        assertEq("accept valid override token",
                Boolean.FALSE,
                CloudCodeHybridProxy.shouldRejectMissingOverrideToken(true, "ya29.tok"));
        assertEq("do not reject when override inactive",
                Boolean.FALSE,
                CloudCodeHybridProxy.shouldRejectMissingOverrideToken(false, ""));

        assertEq("hybrid mode when token present",
                Boolean.TRUE,
                AiModelManager.shouldUseHybridGoogleMode(true, false));
        assertEq("hybrid mode when pendingAddAccount suppresses pure BYOK",
                Boolean.TRUE,
                AiModelManager.shouldUseHybridGoogleMode(false, true));
        assertEq("hybrid mode when both token and pendingAddAccount",
                Boolean.TRUE,
                AiModelManager.shouldUseHybridGoogleMode(true, true));
        assertEq("pure BYOK allowed when no token and not adding account",
                Boolean.FALSE,
                AiModelManager.shouldUseHybridGoogleMode(false, false));

        assertEq("local gateway mode when no token and not adding account",
                Boolean.TRUE,
                AiModelManager.shouldUseLocalGatewayMode(false, false));
        assertEq("no local gateway mode when token present",
                Boolean.FALSE,
                AiModelManager.shouldUseLocalGatewayMode(true, false));
        assertEq("no local gateway mode while adding account",
                Boolean.FALSE,
                AiModelManager.shouldUseLocalGatewayMode(false, true));
        assertEq("no local gateway mode when token present and adding account",
                Boolean.FALSE,
                AiModelManager.shouldUseLocalGatewayMode(true, true));

        assertEq("advertise BYOK orchestrator when enabled with profiles",
                Boolean.TRUE,
                AiModelManager.shouldAdvertiseByokOrchestrator(true, 2));
        assertEq("no BYOK orchestrator when BYOK disabled",
                Boolean.FALSE,
                AiModelManager.shouldAdvertiseByokOrchestrator(false, 2));
        assertEq("no BYOK orchestrator without usable profiles",
                Boolean.FALSE,
                AiModelManager.shouldAdvertiseByokOrchestrator(true, 0));
    }

    private static void testExtractedWebBundleCheck() throws Exception {
        java.nio.file.Path tmpBase = java.nio.file.Paths.get(
                System.getProperty("java.io.tmpdir", "/tmp"));
        boolean createdFallbackBase = false;
        if (!java.nio.file.Files.isDirectory(tmpBase) || !java.nio.file.Files.isWritable(tmpBase)) {
            tmpBase = java.nio.file.Paths.get(System.getProperty("user.dir", "."), ".tmp-test");
            createdFallbackBase = !java.nio.file.Files.exists(tmpBase);
            java.nio.file.Files.createDirectories(tmpBase);
        }
        java.nio.file.Path tmpDir = java.nio.file.Files.createTempDirectory(tmpBase, "agy-web-check");
        try {
            java.io.File webDir = tmpDir.toFile();
            assertEq("null webDir", Boolean.FALSE,
                    com.agy.runtime.CoreInstaller.hasExtractedWebBundle(null));
            assertEq("empty webDir", Boolean.FALSE,
                    com.agy.runtime.CoreInstaller.hasExtractedWebBundle(webDir));

            java.io.File marker = new java.io.File(webDir, ".web_installed");
            java.io.File legacyMain = new java.io.File(webDir, "main.js");
            java.nio.file.Files.writeString(marker.toPath(), "1\n");
            java.nio.file.Files.writeString(legacyMain.toPath(), "// legacy\n");
            assertEq("legacy root main.js alone is insufficient", Boolean.FALSE,
                    com.agy.runtime.CoreInstaller.hasExtractedWebBundle(webDir));

            java.io.File indexHtml = new java.io.File(webDir, "index.html");
            java.nio.file.Files.writeString(indexHtml.toPath(), "<html></html>");
            assertEq("missing generated/main.js", Boolean.FALSE,
                    com.agy.runtime.CoreInstaller.hasExtractedWebBundle(webDir));

            java.io.File generatedMain = new java.io.File(webDir, "generated/main.js");
            generatedMain.getParentFile().mkdirs();
            java.nio.file.Files.writeString(generatedMain.toPath(), "// main\n");
            assertEq("complete extracted web bundle", Boolean.TRUE,
                    com.agy.runtime.CoreInstaller.hasExtractedWebBundle(webDir));
        } finally {
            java.nio.file.Files.walk(tmpDir)
                    .sorted(java.util.Comparator.reverseOrder())
                    .forEach(p -> {
                        try {
                            java.nio.file.Files.deleteIfExists(p);
                        } catch (Exception ignored) {
                        }
                    });
            if (createdFallbackBase) {
                try {
                    java.nio.file.Files.deleteIfExists(tmpBase);
                } catch (Exception ignored) {
                }
            }
        }
    }

    private static void testOpenAiFunctionResponseUnderModelRole() throws Exception {
        org.json.JSONObject req = new org.json.JSONObject(
                "{\"contents\":["
                + "{\"role\":\"user\",\"parts\":[{\"text\":\"hi\"}]},"
                + "{\"role\":\"model\",\"parts\":[{\"functionCall\":{\"name\":\"run_command\",\"args\":{}}}]},"
                + "{\"role\":\"model\",\"parts\":[{\"functionResponse\":"
                + "{\"name\":\"run_command\",\"response\":{\"output\":\"ok\"}}}]}]}");
        org.json.JSONArray messages = GeminiWireTranslator
                .geminiToOpenAiRequest(req, "m", true)
                .getJSONArray("messages");
        org.json.JSONObject last = messages.getJSONObject(messages.length() - 1);
        assertEq("last role is tool", "tool", last.optString("role"));
        assertEq("tool content", "ok",
                new org.json.JSONObject(last.optString("content")).optString("output"));
        assertEq("tool_call_id linked", true, !last.optString("tool_call_id").isEmpty());
        assertEq("assistant turn keeps tool_calls", "run_command",
                messages.getJSONObject(messages.length() - 2)
                        .getJSONArray("tool_calls").getJSONObject(0)
                        .getJSONObject("function").optString("name"));
    }

    private static void testStreamingTimeoutAndKeepAliveHelpers() throws Exception {
        assertEq("streamGenerateContent is streaming",
                Boolean.TRUE,
                CloudCodeHybridProxy.isStreamingPath("/v1internal:streamGenerateContent?alt=sse"));
        assertEq("streamProxyCommand is streaming",
                Boolean.TRUE,
                CloudCodeHybridProxy.isStreamingPath("/v1internal:streamProxyCommand"));
        assertEq("loadCodeAssist is non-streaming",
                Boolean.FALSE,
                CloudCodeHybridProxy.isStreamingPath("/v1internal:loadCodeAssist"));

        assertEq("STREAM_READ_TIMEOUT_MS capped at 5 min",
                300_000,
                CloudCodeHybridProxy.STREAM_READ_TIMEOUT_MS);
        assertEq("TCP_KEEPIDLE_SEC is 30s",
                30,
                CloudCodeHybridProxy.TCP_KEEPIDLE_SEC);
        assertEq("TCP_KEEPINTVL_SEC is 10s",
                10,
                CloudCodeHybridProxy.TCP_KEEPINTVL_SEC);
        assertEq("TCP_KEEPCNT_PROBES is 3",
                3,
                CloudCodeHybridProxy.TCP_KEEPCNT_PROBES);
        assertEq("TCP_USER_TIMEOUT_MS is 60s",
                60_000,
                CloudCodeHybridProxy.TCP_USER_TIMEOUT_MS);

        assertEq("streamGenerateContent timeout",
                CloudCodeHybridProxy.STREAM_READ_TIMEOUT_MS,
                CloudCodeHybridProxy.resolveReadTimeoutMs("/v1internal:streamGenerateContent?alt=sse", false));
        assertEq("forceStream overrides path",
                CloudCodeHybridProxy.STREAM_READ_TIMEOUT_MS,
                CloudCodeHybridProxy.resolveReadTimeoutMs("/v1internal:generateContent", true));
        assertEq("non-streaming generateContent timeout",
                CloudCodeHybridProxy.GENERATE_READ_TIMEOUT_MS,
                CloudCodeHybridProxy.resolveReadTimeoutMs("/v1internal:generateContent", false));
        assertEq("metadata RPC timeout",
                CloudCodeHybridProxy.NON_STREAM_READ_TIMEOUT_MS,
                CloudCodeHybridProxy.resolveReadTimeoutMs("/v1internal:fetchAvailableModels", false));
        assertEq("loadCodeAssist timeout",
                CloudCodeHybridProxy.NON_STREAM_READ_TIMEOUT_MS,
                CloudCodeHybridProxy.resolveReadTimeoutMs("/v1internal:loadCodeAssist", false));

        final java.util.concurrent.atomic.AtomicBoolean keepAliveFlag =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        final java.net.Socket fakeSock = new java.net.Socket() {
            @Override
            public void setKeepAlive(boolean on) {
                keepAliveFlag.set(on);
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
        CloudCodeHybridProxy.KeepAliveSSLSocketFactory kaFactory =
                new CloudCodeHybridProxy.KeepAliveSSLSocketFactory(fakeDelegate);
        kaFactory.createSocket();
        assertEq("KeepAliveSSLSocketFactory sets SO_KEEPALIVE", Boolean.TRUE, keepAliveFlag.get());

        // Real TCP socket: verify kernel keepalive parameters are actually tuned and socket remains usable
        try (java.net.ServerSocket ss = new java.net.ServerSocket(0);
             java.net.Socket realSock = new java.net.Socket("127.0.0.1", ss.getLocalPort());
             java.net.Socket peerSock = ss.accept()) {
            kaFactory.createSocket(realSock, "127.0.0.1", ss.getLocalPort(), false);
            assertEq("real socket SO_KEEPALIVE enabled", Boolean.TRUE, realSock.getKeepAlive());
            int androidSdk = com.agy.net.TcpKeepAlive.getAndroidSdkInt();
            if (androidSdk >= 29) {
                try (android.os.ParcelFileDescriptor pfd =
                             android.os.ParcelFileDescriptor.fromSocket(realSock)) {
                    java.io.FileDescriptor fd = pfd.getFileDescriptor();
                    java.lang.reflect.Method getsockoptInt = android.system.Os.class.getMethod(
                            "getsockoptInt", java.io.FileDescriptor.class, int.class, int.class);
                    assertEq("real socket TCP_KEEPIDLE", 30, getsockoptInt.invoke(null, fd, 6, 4));
                    assertEq("real socket TCP_KEEPINTVL", 10, getsockoptInt.invoke(null, fd, 6, 5));
                    assertEq("real socket TCP_KEEPCNT", 3, getsockoptInt.invoke(null, fd, 6, 6));
                    assertEq("real socket TCP_USER_TIMEOUT", 60_000, getsockoptInt.invoke(null, fd, 6, 18));
                }
            } else if (androidSdk >= 24) {
                java.io.FileDescriptor fd = (java.io.FileDescriptor)
                        realSock.getClass().getMethod("getFileDescriptor$").invoke(realSock);
                java.lang.reflect.Method getsockoptInt = android.system.Os.class.getMethod(
                        "getsockoptInt", java.io.FileDescriptor.class, int.class, int.class);
                assertEq("real socket TCP_KEEPIDLE (API 24-28)", 30, getsockoptInt.invoke(null, fd, 6, 4));
                assertEq("real socket TCP_KEEPINTVL (API 24-28)", 10, getsockoptInt.invoke(null, fd, 6, 5));
                assertEq("real socket TCP_KEEPCNT (API 24-28)", 3, getsockoptInt.invoke(null, fd, 6, 6));
                assertEq("real socket TCP_USER_TIMEOUT (API 24-28)", 60_000, getsockoptInt.invoke(null, fd, 6, 18));
            } else if (androidSdk == 0) {
                Class<?> eso = Class.forName("jdk.net.ExtendedSocketOptions");
                @SuppressWarnings("unchecked")
                java.net.SocketOption<Integer> optIdle =
                        (java.net.SocketOption<Integer>) eso.getField("TCP_KEEPIDLE").get(null);
                @SuppressWarnings("unchecked")
                java.net.SocketOption<Integer> optIntvl =
                        (java.net.SocketOption<Integer>) eso.getField("TCP_KEEPINTERVAL").get(null);
                @SuppressWarnings("unchecked")
                java.net.SocketOption<Integer> optCnt =
                        (java.net.SocketOption<Integer>) eso.getField("TCP_KEEPCOUNT").get(null);
                assertEq("real socket TCP_KEEPIDLE", 30, realSock.getOption(optIdle));
                assertEq("real socket TCP_KEEPINTERVAL", 10, realSock.getOption(optIntvl));
                assertEq("real socket TCP_KEEPCOUNT", 3, realSock.getOption(optCnt));
            }
            realSock.getOutputStream().write(0x5A);
            realSock.getOutputStream().flush();
            assertEq("real socket stays open after tuning", 0x5A, peerSock.getInputStream().read());
        }

        // Verify Linux Os.setsockoptInt option tuple sequence (IPPROTO_TCP=6, IDLE=4, INTVL=5, CNT=6, USER_TIMEOUT=18)
        final java.util.List<String> sockOpts = new java.util.ArrayList<>();
        boolean linuxOk = CloudCodeHybridProxy.applyLinuxTcpKeepAliveOptions(
                new CloudCodeHybridProxy.IntSockOptSetter() {
                    @Override
                    public void set(int level, int option, int value) {
                        sockOpts.add(level + ":" + option + "=" + value);
                    }
                });
        assertEq("applyLinuxTcpKeepAliveOptions succeeded", Boolean.TRUE, linuxOk);
        assertEq("4 Linux TCP options applied", 4, sockOpts.size());
        assertEq("opt[0] TCP_KEEPIDLE", "6:4=30", sockOpts.get(0));
        assertEq("opt[1] TCP_KEEPINTVL", "6:5=10", sockOpts.get(1));
        assertEq("opt[2] TCP_KEEPCNT", "6:6=3", sockOpts.get(2));
        assertEq("opt[3] TCP_USER_TIMEOUT", "6:18=60000", sockOpts.get(3));

        // Failure on optional TCP_USER_TIMEOUT (18) must not fail core keepalive tuning
        boolean userTimeoutErrOk = CloudCodeHybridProxy.applyLinuxTcpKeepAliveOptions(
                new CloudCodeHybridProxy.IntSockOptSetter() {
                    @Override
                    public void set(int level, int option, int value) throws Exception {
                        if (option == 18) throw new java.io.IOException("ENOPROTOOPT");
                    }
                });
        assertEq("TCP_USER_TIMEOUT failure tolerated", Boolean.TRUE, userTimeoutErrOk);

        // Failure on required TCP_KEEPIDLE (4) reports false
        boolean idleErrOk = CloudCodeHybridProxy.applyLinuxTcpKeepAliveOptions(
                new CloudCodeHybridProxy.IntSockOptSetter() {
                    @Override
                    public void set(int level, int option, int value) throws Exception {
                        if (option == 4) throw new java.io.IOException("EPERM");
                    }
                });
        assertEq("TCP_KEEPIDLE failure returns false", Boolean.FALSE, idleErrOk);
    }

    private static void testChunkedStreamCleanAndMidStreamAbort() throws Exception {
        // 1. Clean EOF writes Transfer-Encoding: chunked, terminating 0\r\n\r\n, and tracks StreamMetrics
        java.io.ByteArrayOutputStream cleanRaw = new java.io.ByteArrayOutputStream();
        CloudCodeHybridProxy.CommitTrackingOutputStream cleanTracked =
                new CloudCodeHybridProxy.CommitTrackingOutputStream(cleanRaw);
        CloudCodeHybridProxy.StreamMetrics cleanMetrics = new CloudCodeHybridProxy.StreamMetrics();
        assertEq("not committed before write", Boolean.FALSE, cleanTracked.isCommitted());
        byte[] sseBody = "data: {\"ok\":true}\n\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        CloudCodeHybridProxy.writeChunkedStreamResponse(
                200, "text/event-stream", null,
                new java.io.ByteArrayInputStream(sseBody), cleanTracked, cleanMetrics);
        assertEq("committed after stream", Boolean.TRUE, cleanTracked.isCommitted());
        assertEq("clean metrics chunks", 1, cleanMetrics.getChunks());
        assertEq("clean metrics bytes", (long) sseBody.length, cleanMetrics.getBytes());
        String cleanSummary = cleanMetrics.formatSummary("/v1internal:streamGenerateContent?alt=sse");
        assertEq("clean summary has subPath", Boolean.TRUE,
                cleanSummary.contains("subPath=/v1internal:streamGenerateContent?alt=sse"));
        assertEq("clean summary has chunks=1", Boolean.TRUE, cleanSummary.contains("chunks=1"));
        assertEq("clean summary has bytes", Boolean.TRUE, cleanSummary.contains("bytes=" + sseBody.length));
        assertEq("clean summary has elapsedMs", Boolean.TRUE, cleanSummary.contains("elapsedMs="));
        assertEq("clean summary has idleMs", Boolean.TRUE, cleanSummary.contains("idleMs="));
        String cleanWire = new String(cleanRaw.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
        assertEq("chunked header present", Boolean.TRUE, cleanWire.contains("Transfer-Encoding: chunked\r\n"));
        String expectedChunk = Integer.toHexString(sseBody.length) + "\r\n"
                + "data: {\"ok\":true}\n\n\r\n0\r\n\r\n";
        assertEq("clean chunked payload + terminator", Boolean.TRUE, cleanWire.endsWith(expectedChunk));

        // 2. Mid-stream IOException omits 0\r\n\r\n, marks committed, and preserves partial StreamMetrics
        java.io.ByteArrayOutputStream abortRaw = new java.io.ByteArrayOutputStream();
        CloudCodeHybridProxy.CommitTrackingOutputStream abortTracked =
                new CloudCodeHybridProxy.CommitTrackingOutputStream(abortRaw);
        CloudCodeHybridProxy.StreamMetrics abortMetrics = new CloudCodeHybridProxy.StreamMetrics();
        java.io.InputStream failingIn = new java.io.InputStream() {
            private int calls = 0;
            @Override
            public int read() throws java.io.IOException {
                throw new java.io.IOException("timeout");
            }
            @Override
            public int read(byte[] b, int off, int len) throws java.io.IOException {
                if (calls++ == 0) {
                    byte[] first = "data: part1\n\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    System.arraycopy(first, 0, b, off, first.length);
                    return first.length;
                }
                throw new java.net.SocketTimeoutException("Read timed out");
            }
        };
        boolean threw = false;
        try {
            CloudCodeHybridProxy.writeChunkedStreamResponse(
                    200, "text/event-stream", "gzip", failingIn, abortTracked, abortMetrics);
        } catch (java.io.IOException expected) {
            threw = true;
        }
        assertEq("mid-stream failure propagated", Boolean.TRUE, threw);
        assertEq("committed before mid-stream failure", Boolean.TRUE, abortTracked.isCommitted());
        assertEq("abort metrics chunks", 1, abortMetrics.getChunks());
        assertEq("abort metrics bytes", 13L, abortMetrics.getBytes());
        String abortSummary = abortMetrics.formatSummary("/v1internal:streamGenerateContent?alt=sse");
        assertEq("abort summary has partial bytes=13", Boolean.TRUE, abortSummary.contains("bytes=13"));
        String abortWire = new String(abortRaw.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
        assertEq("preserves Content-Encoding", Boolean.TRUE, abortWire.contains("Content-Encoding: gzip\r\n"));
        assertEq("omits 0 terminator on mid-stream abort", Boolean.FALSE, abortWire.contains("0\r\n\r\n"));
        assertEq("no duplicate HTTP/1.1 502 injected", Boolean.FALSE, abortWire.contains("HTTP/1.1 502"));
    }

    private static void testPreHeaderRetryAndCancelWatcher() throws Exception {
        assertEq("Connection reset retryable", Boolean.TRUE,
                CloudCodeHybridProxy.isRetryablePreHeaderIoException(
                        new java.net.SocketException("Connection reset")));
        assertEq("EOFException retryable", Boolean.TRUE,
                CloudCodeHybridProxy.isRetryablePreHeaderIoException(
                        new java.io.EOFException("unexpected end of stream")));
        assertEq("SocketTimeoutException not retried", Boolean.FALSE,
                CloudCodeHybridProxy.isRetryablePreHeaderIoException(
                        new java.net.SocketTimeoutException("timeout")));

        final java.util.List<Boolean> freshFlags = new java.util.ArrayList<>();
        String ok = CloudCodeHybridProxy.openWithPreHeaderRetry(
                new CloudCodeHybridProxy.UpstreamAttemptOpener<String>() {
                    @Override
                    public String open(boolean forceFreshConnection) throws java.io.IOException {
                        freshFlags.add(forceFreshConnection);
                        if (!forceFreshConnection) {
                            throw new java.net.SocketException("Connection reset");
                        }
                        return "recovered";
                    }
                },
                new java.util.concurrent.atomic.AtomicBoolean(false));
        assertEq("recovered on fresh retry", "recovered", ok);
        assertEq("two attempts made", 2, freshFlags.size());
        assertEq("first attempt pooled", Boolean.FALSE, freshFlags.get(0));
        assertEq("second attempt Connection: close", Boolean.TRUE, freshFlags.get(1));

        // Do not retry when client already cancelled
        final java.util.concurrent.atomic.AtomicInteger cancelAttempts =
                new java.util.concurrent.atomic.AtomicInteger(0);
        boolean cancelThrew = false;
        try {
            CloudCodeHybridProxy.openWithPreHeaderRetry(
                    new CloudCodeHybridProxy.UpstreamAttemptOpener<String>() {
                        @Override
                        public String open(boolean forceFreshConnection) throws java.io.IOException {
                            cancelAttempts.incrementAndGet();
                            throw new java.net.SocketException("Connection reset");
                        }
                    },
                    new java.util.concurrent.atomic.AtomicBoolean(true));
        } catch (java.io.IOException expected) {
            cancelThrew = true;
        }
        assertEq("cancelled error propagated", Boolean.TRUE, cancelThrew);
        assertEq("no retry after cancel", 1, cancelAttempts.get());

        // ClientDisconnectWatcher fires upstream disconnect immediately when client closes socket
        java.io.PipedOutputStream peerWrite = new java.io.PipedOutputStream();
        java.io.PipedInputStream localRead = new java.io.PipedInputStream(peerWrite);
        final java.util.concurrent.CountDownLatch disconnectLatch = new java.util.concurrent.CountDownLatch(1);
        CloudCodeHybridProxy.ClientDisconnectWatcher watcher =
                new CloudCodeHybridProxy.ClientDisconnectWatcher(localRead, new Runnable() {
                    @Override
                    public void run() {
                        disconnectLatch.countDown();
                    }
                });
        peerWrite.close();
        boolean fired = disconnectLatch.await(2000, java.util.concurrent.TimeUnit.MILLISECONDS);
        assertEq("disconnect watcher triggered on peer EOF", Boolean.TRUE, fired);
        assertEq("watcher recorded disconnect", Boolean.TRUE, watcher.wasDisconnected());
        localRead.close();

        // Stopped watcher does not trigger onDisconnect after clean completion
        java.io.PipedOutputStream cleanPeerWrite = new java.io.PipedOutputStream();
        java.io.PipedInputStream cleanLocalRead = new java.io.PipedInputStream(cleanPeerWrite);
        final java.util.concurrent.atomic.AtomicBoolean cleanFired =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        CloudCodeHybridProxy.ClientDisconnectWatcher cleanWatcher =
                new CloudCodeHybridProxy.ClientDisconnectWatcher(cleanLocalRead, new Runnable() {
                    @Override
                    public void run() {
                        cleanFired.set(true);
                    }
                });
        cleanWatcher.stop();
        cleanPeerWrite.close();
        cleanLocalRead.close();
        Thread.sleep(50);
        assertEq("stopped watcher ignores close", Boolean.FALSE, cleanFired.get());
    }

    private static void testDirectCloudCodeBypassGate() {
        assertEq("google-only direct bypass (no BYOK, no switch)",
                Boolean.FALSE,
                AiModelManager.shouldUseLocalCloudCodeProxy(true, false, 0, false));
        assertEq("BYOK disabled with saved profiles still bypasses proxy",
                Boolean.FALSE,
                AiModelManager.shouldUseLocalCloudCodeProxy(true, false, 2, false));
        assertEq("BYOK enabled with 0 usable profiles still bypasses proxy",
                Boolean.FALSE,
                AiModelManager.shouldUseLocalCloudCodeProxy(true, true, 0, false));
        assertEq("BYOK enabled with usable profile uses local proxy",
                Boolean.TRUE,
                AiModelManager.shouldUseLocalCloudCodeProxy(true, true, 1, false));
        assertEq("seamless account switch override uses local proxy even with BYOK off",
                Boolean.TRUE,
                AiModelManager.shouldUseLocalCloudCodeProxy(true, false, 0, true));
        assertEq("BYOK + seamless account switch uses local proxy",
                Boolean.TRUE,
                AiModelManager.shouldUseLocalCloudCodeProxy(true, true, 1, true));
        assertEq("no-login BYOK gateway mode never uses CloudCode proxy",
                Boolean.FALSE,
                AiModelManager.shouldUseLocalCloudCodeProxy(false, false, 0, false));
        assertEq("non-hybrid mode ignores BYOK and account override for CloudCode proxy",
                Boolean.FALSE,
                AiModelManager.shouldUseLocalCloudCodeProxy(false, true, 2, true));
    }

    private static void testRuntimeCloudCodeUrlTransitions() {
        assertNull("direct -> direct is no-op (keeps unpinned default)",
                CloudCodeHybridProxy.resolveRuntimeCloudCodeUrl(false, false, 45160, 1));
        assertEq("direct -> proxy routes to /cloudcode/s1",
                "http://127.0.0.1:45160/cloudcode/s1",
                CloudCodeHybridProxy.resolveRuntimeCloudCodeUrl(true, false, 45160, 1));
        assertEq("proxy -> proxy increments epoch for cache invalidation",
                "http://127.0.0.1:45160/cloudcode/s2",
                CloudCodeHybridProxy.resolveRuntimeCloudCodeUrl(true, true, 45160, 2));
        assertEq("proxy -> direct switches back to https://daily-cloudcode-pa.googleapis.com",
                "https://daily-cloudcode-pa.googleapis.com",
                CloudCodeHybridProxy.resolveRuntimeCloudCodeUrl(false, true, 45160, 3));

        CloudCodeHybridProxy.setCoreRoutedThroughProxy(true);
        assertEq("coreRoutedThroughProxy reflects set(true)",
                Boolean.TRUE,
                CloudCodeHybridProxy.isCoreRoutedThroughProxy());
        CloudCodeHybridProxy.clearSwitchedAccountOverride();
        assertEq("clearSwitchedAccountOverride resets override flag",
                Boolean.FALSE,
                CloudCodeHybridProxy.hasSwitchedAccountOverride());
        assertEq("clearSwitchedAccountOverride resets routed flag",
                Boolean.FALSE,
                CloudCodeHybridProxy.isCoreRoutedThroughProxy());
    }

    private static void testSerializedTransitionAndRestartFallback() throws Exception {
        // 1. Restart fallback decision across all TransitionResult states (APPLIED, SKIPPED_CORE_RESTARTING, RPC_FAILED)
        assertEq("APPLIED Direct->Proxy does not restart",
                Boolean.FALSE,
                CloudCodeHybridProxy.shouldRestartCoreAfterFailedTransition(
                        CloudCodeHybridProxy.TransitionResult.APPLIED, true, false));
        assertEq("APPLIED Proxy->Direct does not restart",
                Boolean.FALSE,
                CloudCodeHybridProxy.shouldRestartCoreAfterFailedTransition(
                        CloudCodeHybridProxy.TransitionResult.APPLIED, false, true));
        assertEq("SKIPPED_CORE_RESTARTING Direct->Proxy NEVER triggers spurious double-restart",
                Boolean.FALSE,
                CloudCodeHybridProxy.shouldRestartCoreAfterFailedTransition(
                        CloudCodeHybridProxy.TransitionResult.SKIPPED_CORE_RESTARTING, true, false));
        assertEq("SKIPPED_CORE_RESTARTING Proxy->Direct NEVER triggers spurious double-restart",
                Boolean.FALSE,
                CloudCodeHybridProxy.shouldRestartCoreAfterFailedTransition(
                        CloudCodeHybridProxy.TransitionResult.SKIPPED_CORE_RESTARTING, false, true));
        assertEq("RPC_FAILED Direct->Proxy MUST restart core",
                Boolean.TRUE,
                CloudCodeHybridProxy.shouldRestartCoreAfterFailedTransition(
                        CloudCodeHybridProxy.TransitionResult.RPC_FAILED, true, false));
        assertEq("RPC_FAILED Proxy->Direct MUST restart core",
                Boolean.TRUE,
                CloudCodeHybridProxy.shouldRestartCoreAfterFailedTransition(
                        CloudCodeHybridProxy.TransitionResult.RPC_FAILED, false, true));
        assertEq("RPC_FAILED Proxy->Proxy (already proxied) does not force restart",
                Boolean.FALSE,
                CloudCodeHybridProxy.shouldRestartCoreAfterFailedTransition(
                        CloudCodeHybridProxy.TransitionResult.RPC_FAILED, true, true));
        assertEq("RPC_FAILED Direct->Direct does not restart",
                Boolean.FALSE,
                CloudCodeHybridProxy.shouldRestartCoreAfterFailedTransition(
                        CloudCodeHybridProxy.TransitionResult.RPC_FAILED, false, false));

        // Backward-compatible boolean overload matches APPLIED / RPC_FAILED behavior
        assertEq("boolean overload succeeded Direct->Proxy does not restart",
                Boolean.FALSE,
                CloudCodeHybridProxy.shouldRestartCoreAfterFailedTransition(true, true, false));
        assertEq("boolean overload failed Direct->Proxy restarts",
                Boolean.TRUE,
                CloudCodeHybridProxy.shouldRestartCoreAfterFailedTransition(false, true, false));

        String prevUrl = com.agy.core.CoreRuntimeState.serverUrl;
        int prevPort = com.agy.core.CoreRuntimeState.httpsPort;
        String prevCsrf = com.agy.core.CoreRuntimeState.csrfToken;
        boolean prevRestarting = com.agy.core.CoreRuntimeState.restarting;
        int prevGen = com.agy.core.CoreRuntimeState.readyGeneration;
        try {
            com.agy.core.CoreRuntimeState.serverUrl = "https://127.0.0.1:45157";
            com.agy.core.CoreRuntimeState.httpsPort = 45157;
            com.agy.core.CoreRuntimeState.csrfToken = "csrf-gen-5";
            com.agy.core.CoreRuntimeState.restarting = false;
            com.agy.core.CoreRuntimeState.readyGeneration = 5;
            CloudCodeHybridProxy.clearSwitchedAccountOverride();

            CloudCodeHybridProxy.RuntimeTransitionStateProvider alwaysProxy =
                    new CloudCodeHybridProxy.RuntimeTransitionStateProvider() {
                        @Override
                        public boolean shouldUseLocalProxy() {
                            return true;
                        }

                        @Override
                        public int resolveGatewayPort() {
                            return 45160;
                        }
                    };

            // 2. Failed POST on same live generation returns RPC_FAILED and leaves coreRoutedThroughProxy=false
            CloudCodeHybridProxy.TransitionResult failRes =
                    CloudCodeHybridProxy.applyRuntimeCloudCodeTransition(
                            alwaysProxy, new CloudCodeHybridProxy.CloudCodeUrlPoster() {
                                @Override
                                public boolean post(int port, String csrf, String url, boolean wantProxy) {
                                    assertEq("port passed from lock", 45157, port);
                                    assertEq("csrf passed from lock", "csrf-gen-5", csrf);
                                    return false;
                                }
                            });
            assertEq("failed poster returns RPC_FAILED",
                    CloudCodeHybridProxy.TransitionResult.RPC_FAILED, failRes);
            assertEq("failed POST keeps coreRoutedThroughProxy=false",
                    Boolean.FALSE, CloudCodeHybridProxy.isCoreRoutedThroughProxy());

            // 3. Stale POST completing after core restart (readyGeneration bumped) returns SKIPPED_CORE_RESTARTING
            CloudCodeHybridProxy.TransitionResult staleOkRes =
                    CloudCodeHybridProxy.applyRuntimeCloudCodeTransition(
                            alwaysProxy, new CloudCodeHybridProxy.CloudCodeUrlPoster() {
                                @Override
                                public boolean post(int port, String csrf, String url, boolean wantProxy) {
                                    com.agy.core.CoreRuntimeState.readyGeneration = 6;
                                    return true;
                                }
                            });
            assertEq("stale generation (post=true) returns SKIPPED_CORE_RESTARTING",
                    CloudCodeHybridProxy.TransitionResult.SKIPPED_CORE_RESTARTING, staleOkRes);
            assertEq("stale POST does not clobber coreRoutedThroughProxy",
                    Boolean.FALSE, CloudCodeHybridProxy.isCoreRoutedThroughProxy());

            // 4. Mid-RPC core kill (serverUrl cleared and post=false) returns SKIPPED_CORE_RESTARTING, NOT RPC_FAILED
            com.agy.core.CoreRuntimeState.readyGeneration = 7;
            CloudCodeHybridProxy.TransitionResult killedMidRpcRes =
                    CloudCodeHybridProxy.applyRuntimeCloudCodeTransition(
                            alwaysProxy, new CloudCodeHybridProxy.CloudCodeUrlPoster() {
                                @Override
                                public boolean post(int port, String csrf, String url, boolean wantProxy) {
                                    com.agy.core.CoreRuntimeState.serverUrl = null;
                                    com.agy.core.CoreRuntimeState.restarting = true;
                                    return false;
                                }
                            });
            assertEq("core killed mid-RPC returns SKIPPED_CORE_RESTARTING (not RPC_FAILED)",
                    CloudCodeHybridProxy.TransitionResult.SKIPPED_CORE_RESTARTING, killedMidRpcRes);

            // 5. Core already restarting before lock entry immediately returns SKIPPED_CORE_RESTARTING
            final java.util.concurrent.atomic.AtomicInteger skippedPosts =
                    new java.util.concurrent.atomic.AtomicInteger(0);
            CloudCodeHybridProxy.TransitionResult alreadyRestartingRes =
                    CloudCodeHybridProxy.applyRuntimeCloudCodeTransition(
                            alwaysProxy, new CloudCodeHybridProxy.CloudCodeUrlPoster() {
                                @Override
                                public boolean post(int port, String csrf, String url, boolean wantProxy) {
                                    skippedPosts.incrementAndGet();
                                    return true;
                                }
                            });
            assertEq("restarting core returns SKIPPED_CORE_RESTARTING",
                    CloudCodeHybridProxy.TransitionResult.SKIPPED_CORE_RESTARTING, alreadyRestartingRes);
            assertEq("restarting core skips POST entirely", 0, skippedPosts.get());

            // 6. Race #1 regression: concurrent toggles re-evaluate latest wantProxy INSIDE CLOUD_CODE_URL_LOCK,
            //    so a queued caller from an earlier toggle CANNOT overwrite newer Direct state with stale Proxy state.
            com.agy.core.CoreRuntimeState.serverUrl = "https://127.0.0.1:45157";
            com.agy.core.CoreRuntimeState.restarting = false;
            com.agy.core.CoreRuntimeState.readyGeneration = 8;
            CloudCodeHybridProxy.setCoreRoutedThroughProxy(true);

            final java.util.concurrent.atomic.AtomicBoolean latestDesiredProxy =
                    new java.util.concurrent.atomic.AtomicBoolean(false);
            final java.util.concurrent.CountDownLatch firstEnteredPost =
                    new java.util.concurrent.CountDownLatch(1);
            final java.util.concurrent.CountDownLatch releaseFirstPost =
                    new java.util.concurrent.CountDownLatch(1);
            final java.util.concurrent.atomic.AtomicInteger inFlight =
                    new java.util.concurrent.atomic.AtomicInteger(0);
            final java.util.concurrent.atomic.AtomicInteger maxConcurrent =
                    new java.util.concurrent.atomic.AtomicInteger(0);
            final java.util.List<String> postedUrls =
                    java.util.Collections.synchronizedList(new java.util.ArrayList<String>());

            final CloudCodeHybridProxy.RuntimeTransitionStateProvider dynamicState =
                    new CloudCodeHybridProxy.RuntimeTransitionStateProvider() {
                        @Override
                        public boolean shouldUseLocalProxy() {
                            return latestDesiredProxy.get();
                        }

                        @Override
                        public int resolveGatewayPort() {
                            return 45160;
                        }
                    };
            final CloudCodeHybridProxy.CloudCodeUrlPoster gatedPoster =
                    new CloudCodeHybridProxy.CloudCodeUrlPoster() {
                        @Override
                        public boolean post(int port, String csrf, String url, boolean wantProxy) {
                            int cur = inFlight.incrementAndGet();
                            if (cur > maxConcurrent.get()) {
                                maxConcurrent.set(cur);
                            }
                            postedUrls.add(url);
                            firstEnteredPost.countDown();
                            try {
                                releaseFirstPost.await(3, java.util.concurrent.TimeUnit.SECONDS);
                            } catch (InterruptedException ignored) {
                                Thread.currentThread().interrupt();
                            }
                            inFlight.decrementAndGet();
                            return true;
                        }
                    };

            final java.util.concurrent.atomic.AtomicReference<CloudCodeHybridProxy.TransitionResult> r1 =
                    new java.util.concurrent.atomic.AtomicReference<>();
            final java.util.concurrent.atomic.AtomicReference<CloudCodeHybridProxy.TransitionResult> r2 =
                    new java.util.concurrent.atomic.AtomicReference<>();
            Thread t1 = new Thread(new Runnable() {
                @Override
                public void run() {
                    r1.set(CloudCodeHybridProxy.applyRuntimeCloudCodeTransition(dynamicState, gatedPoster));
                }
            });
            Thread t2 = new Thread(new Runnable() {
                @Override
                public void run() {
                    r2.set(CloudCodeHybridProxy.applyRuntimeCloudCodeTransition(dynamicState, gatedPoster));
                }
            });
            // t1 enters lock with latestDesiredProxy=false (Proxy->Direct) and blocks inside poster
            t1.start();
            assertEq("t1 entered poster", Boolean.TRUE,
                    firstEnteredPost.await(3, java.util.concurrent.TimeUnit.SECONDS));
            // t2 starts and queues on CLOUD_CODE_URL_LOCK while latestDesiredProxy is still false
            t2.start();
            // Give t2 a moment to queue behind the lock, then release t1
            Thread.sleep(25);
            releaseFirstPost.countDown();
            t1.join(3000);
            t2.join(3000);
            assertEq("concurrent SetCloudCodeURL strictly serialized", 1, maxConcurrent.get());
            assertEq("t1 succeeded", CloudCodeHybridProxy.TransitionResult.APPLIED, r1.get());
            assertEq("t2 re-evaluated latest state inside lock and succeeded as Direct->Direct no-op",
                    CloudCodeHybridProxy.TransitionResult.APPLIED, r2.get());
            assertEq("only one Proxy->Direct POST sent (queued caller did not post stale Proxy URL)",
                    1, postedUrls.size());
            assertEq("posted URL is direct Google endpoint",
                    "https://daily-cloudcode-pa.googleapis.com", postedUrls.get(0));
            assertEq("final coreRoutedThroughProxy matches latest desired state (false)",
                    Boolean.FALSE, CloudCodeHybridProxy.isCoreRoutedThroughProxy());

            // 7. Race #1 second direction: while t1 applies Direct->Proxy, state flips back to Direct;
            //    queued t2 reads latest wantProxy=false inside the lock and restores Direct mode cleanly.
            latestDesiredProxy.set(true);
            final java.util.concurrent.CountDownLatch dir2Entered = new java.util.concurrent.CountDownLatch(1);
            final java.util.concurrent.CountDownLatch dir2Release = new java.util.concurrent.CountDownLatch(1);
            final java.util.List<String> dir2Urls =
                    java.util.Collections.synchronizedList(new java.util.ArrayList<String>());
            final CloudCodeHybridProxy.CloudCodeUrlPoster dir2Poster =
                    new CloudCodeHybridProxy.CloudCodeUrlPoster() {
                        @Override
                        public boolean post(int port, String csrf, String url, boolean wantProxy) {
                            dir2Urls.add(url);
                            if (dir2Urls.size() == 1) {
                                dir2Entered.countDown();
                                try {
                                    dir2Release.await(3, java.util.concurrent.TimeUnit.SECONDS);
                                } catch (InterruptedException ignored) {
                                    Thread.currentThread().interrupt();
                                }
                            }
                            return true;
                        }
                    };
            Thread t3 = new Thread(new Runnable() {
                @Override
                public void run() {
                    CloudCodeHybridProxy.applyRuntimeCloudCodeTransition(dynamicState, dir2Poster);
                }
            });
            Thread t4 = new Thread(new Runnable() {
                @Override
                public void run() {
                    CloudCodeHybridProxy.applyRuntimeCloudCodeTransition(dynamicState, dir2Poster);
                }
            });
            t3.start();
            assertEq("t3 entered poster", Boolean.TRUE,
                    dir2Entered.await(3, java.util.concurrent.TimeUnit.SECONDS));
            latestDesiredProxy.set(false);
            t4.start();
            Thread.sleep(25);
            dir2Release.countDown();
            t3.join(3000);
            t4.join(3000);
            assertEq("two serialized transitions applied (Proxy then Direct)", 2, dir2Urls.size());
            assertEq("first transition routed to local proxy", Boolean.TRUE,
                    dir2Urls.get(0).contains("/cloudcode/"));
            assertEq("second transition re-evaluated latest Direct target",
                    "https://daily-cloudcode-pa.googleapis.com", dir2Urls.get(1));
            assertEq("final coreRoutedThroughProxy is false after toggle on->off",
                    Boolean.FALSE, CloudCodeHybridProxy.isCoreRoutedThroughProxy());

            // 8. Race #2 helper: scoped launch proxy decision binds cleanly and restores on unwind
            assertNull("no launch override before scope", AiModelManager.getLaunchCloudCodeProxyModeOverride());
            AiModelManager.runWithLaunchCloudCodeProxyMode(true, new Runnable() {
                @Override
                public void run() {
                    assertEq("outer launch override true", Boolean.TRUE,
                            AiModelManager.getLaunchCloudCodeProxyModeOverride());
                    AiModelManager.runWithLaunchCloudCodeProxyMode(false, new Runnable() {
                        @Override
                        public void run() {
                            assertEq("nested launch override false", Boolean.FALSE,
                                    AiModelManager.getLaunchCloudCodeProxyModeOverride());
                        }
                    });
                    assertEq("restored outer launch override true", Boolean.TRUE,
                            AiModelManager.getLaunchCloudCodeProxyModeOverride());
                }
            });
            assertNull("launch override cleared after scope", AiModelManager.getLaunchCloudCodeProxyModeOverride());
            // 9. setSwitchedAccountOverrideIfCoreRunning rejects override when core is restarting
            com.agy.core.CoreRuntimeState.serverUrl = null;
            com.agy.core.CoreRuntimeState.restarting = true;
            CloudCodeHybridProxy.clearSwitchedAccountOverride();
            assertEq("override refused while core restarting", Boolean.FALSE,
                    CloudCodeHybridProxy.setSwitchedAccountOverrideIfCoreRunning("acct-stale"));
            assertEq("hasSwitchedAccountOverride stays false while restarting", Boolean.FALSE,
                    CloudCodeHybridProxy.hasSwitchedAccountOverride());

            com.agy.core.CoreRuntimeState.serverUrl = "https://127.0.0.1:45157";
            com.agy.core.CoreRuntimeState.restarting = false;
            assertEq("override accepted while core running", Boolean.TRUE,
                    CloudCodeHybridProxy.setSwitchedAccountOverrideIfCoreRunning("acct-live"));
            assertEq("hasSwitchedAccountOverride becomes true when running", Boolean.TRUE,
                    CloudCodeHybridProxy.hasSwitchedAccountOverride());
        } finally {
            com.agy.core.CoreRuntimeState.serverUrl = prevUrl;
            com.agy.core.CoreRuntimeState.httpsPort = prevPort;
            com.agy.core.CoreRuntimeState.csrfToken = prevCsrf;
            com.agy.core.CoreRuntimeState.restarting = prevRestarting;
            com.agy.core.CoreRuntimeState.readyGeneration = prevGen;
            CloudCodeHybridProxy.clearSwitchedAccountOverride();
        }
    }

    private static byte[] decodeBase64(String b64) {
        int[] table = new int[128];
        java.util.Arrays.fill(table, -1);
        for (int i = 0; i < 26; i++) table['A' + i] = i;
        for (int i = 0; i < 26; i++) table['a' + i] = 26 + i;
        for (int i = 0; i < 10; i++) table['0' + i] = 52 + i;
        table['+'] = 62;
        table['/'] = 63;
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        int buf = 0;
        int bits = 0;
        for (int i = 0; i < b64.length(); i++) {
            char c = b64.charAt(i);
            if (c == '=') break;
            if (c >= 128 || table[c] < 0) continue;
            buf = (buf << 6) | table[c];
            bits += 6;
            if (bits >= 8) {
                bits -= 8;
                out.write((buf >> bits) & 0xFF);
            }
        }
        return out.toByteArray();
    }

    // Ephemeral self-signed localhost test fixtures (SAN: DNS:localhost, IP:127.0.0.1, password: "testpass")
    private static final String TEST_PINNED_CERT_PEM_B64 =
            "LS0tLS1CRUdJTiBDRVJUSUZJQ0FURS0tLS0tCk1JSURMekNDQWhlZ0F3SUJBZ0lJRXVxaEVlc1kwU2d3RFFZSktvWklodmNOQVFFTEJRQXdOekVQTUEwR0ExVUUNCkN4TUdVR2x1Ym1Wa01SQXdEZ1lEVlFRS0V3ZEJaM2xVWlhOME1SSXdFQVlEVlFRREV3bHNiMk5oYkdodmMzUXcNCklCY05NakF3TVRBeE1UTTFPRE0zV2hnUE1qRXdNakF5TWpBeE16VTRNemRhTURjeER6QU5CZ05WQkFzVEJsQnANCmJtNWxaREVRTUE0R0ExVUVDaE1IUVdkNVZHVnpkREVTTUJBR0ExVUVBeE1KYkc5allXeG9iM04wTUlJQklqQU4NCkJna3Foa2lHOXcwQkFRRUZBQU9DQVE4QU1JSUJDZ0tDQVFFQXI3U3A3UUt5c2FMU1RlK04yZFY3TEhBU0pCQU8NCmJWZnlzdDNqYkpYMWFkYzNpT21taVJJdG1MSWpRNGY3ZGhvZithUUFCeEJ2UXVuS0kxQnNTMGtNSDRhMmQyRjANCktud1c4VXVuUGROdnRIYmxNejlMRlR2dzB4bDBRVjN1Z2NkYVdFTjB0WXZHbE80bXBjOXp5ZTZHQkVhaUhiMjgNCm4zcFRtUlRuOTcyYWlaZWM2cWZkcWZCVnFoM1FRVVdVTUYrckFVSDFkRlY3RE8vVERSaEU2L0g2RWVra21qc1ENCk9DMkdkQyttLzJ1cUtqZk41NEN0ejQ2S3d0MkZkRFI1OVhJT1Jab08vRXVvejNCOThmM2lCTFl3dFpNYndubWUNCnpLVHBrN3NnRTlqVFV5M0pjMFlBc00vUlpnNGhwZTNmRUNkZ0pTSDMwNHFZdG1EL0RMOFh6Wmhlb1FJREFRQUINCm96MHdPekFkQmdOVkhRNEVGZ1FVRkczTWZ2aU52anArNG8yeFBvZFlJMGJHTThzd0dnWURWUjBSQkJNd0VZSUoNCmJHOWpZV3hvYjNOMGh3Ui9BQUFCTUEwR0NTcUdTSWIzRFFFQkN3VUFBNElCQVFBUUJrbEZrUTRWZnNoOENYWm8NCmxZb3BDZ0ZXK1ZoWit1T1pkemJZZXhiUTZPTGFoVFo4RDF4NENiWVFRckZ1dVBHeUx2TXVDRUhiNUhUV1E1alYNCk5PVjFyRjE5c0Z2MEtUTTdSbnNJeGdGbkxtRDBiR2pKVXlNdHprRDVjMndVVmZWcUN5bmpzOVN0Z1VOT1dyVUYNClZNbUxDcm4wNmh0VGFIc2NwRmtwN01udDUvWWtEUkRyNGoxYVdjbmNlWmlYbG5zRVdaV0tLWXRKdDRWNlhzZU0NCmJwZlB1OE5Mc3o2VENuRUgyYkI4bE1MYnZWVm90dENZWjJLUXZRNjB4SEJicTNCeGZtV3BYbnYyMUNvRXhvSWUNCkwyZUZERnZYLzV3RnVITFRpTU9aRW8zR0FDbGIxTVRyNGMwMUMwbFRaUzVnZlBMMzVQTGt3ZURiR25PSlBHQUQNClpNMGUKLS0tLS1FTkQgQ0VSVElGSUNBVEUtLS0tLQo=";
    private static final String TEST_PINNED_P12_B64 =
            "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";
    private static final String TEST_UNTRUSTED_P12_B64 =
            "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";

    private static javax.net.ssl.SSLServerSocket openLoopbackTlsServer(String pkcs12B64) throws Exception {
        java.security.KeyStore ks = java.security.KeyStore.getInstance("PKCS12");
        char[] pass = "testpass".toCharArray();
        ks.load(new java.io.ByteArrayInputStream(decodeBase64(pkcs12B64)), pass);
        javax.net.ssl.KeyManagerFactory kmf = javax.net.ssl.KeyManagerFactory.getInstance(
                javax.net.ssl.KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, pass);
        javax.net.ssl.SSLContext sc = javax.net.ssl.SSLContext.getInstance("TLS");
        sc.init(kmf.getKeyManagers(), null, new java.security.SecureRandom());
        return (javax.net.ssl.SSLServerSocket) sc.getServerSocketFactory()
                .createServerSocket(0, 4, java.net.InetAddress.getByName("127.0.0.1"));
    }

    private static void testPureByokAndTranslatorChunkedFramingAndMetrics() throws Exception {
        // 1. Pure BYOK Anthropic->OpenAI SSE: clean completion ends with chunked data: [DONE] + 0\r\n\r\n
        String anthSse = "data: {\"type\":\"message_start\",\"message\":{\"id\":\"msg_1\",\"model\":\"claude\",\"usage\":{\"input_tokens\":5}}}\n\n"
                + "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"Hello\"}}\n\n"
                + "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":2}}\n\n";
        java.io.ByteArrayOutputStream anthCleanRaw = new java.io.ByteArrayOutputStream();
        AiModelManager.streamAnthropicSseToOpenAi(
                new java.io.ByteArrayInputStream(anthSse.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                "claude", anthCleanRaw);
        String anthCleanWire = new String(anthCleanRaw.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
        assertEq("Anthropic->OpenAI SSE uses chunked encoding", Boolean.TRUE,
                anthCleanWire.contains("Transfer-Encoding: chunked\r\n"));
        assertEq("Anthropic->OpenAI SSE contains translated text", Boolean.TRUE,
                anthCleanWire.contains("\"content\":\"Hello\""));
        assertEq("Anthropic->OpenAI SSE ends with framed [DONE] + 0 terminator", Boolean.TRUE,
                anthCleanWire.endsWith("e\r\ndata: [DONE]\n\n\r\n0\r\n\r\n"));

        // 2. Pure BYOK Anthropic->OpenAI SSE: mid-stream drop omits [DONE] and omits 0\r\n\r\n
        java.io.ByteArrayOutputStream anthAbortRaw = new java.io.ByteArrayOutputStream();
        CloudCodeHybridProxy.CommitTrackingOutputStream anthAbortTracked =
                new CloudCodeHybridProxy.CommitTrackingOutputStream(anthAbortRaw);
        java.io.InputStream failingAnthIn = new java.io.InputStream() {
            private final byte[] first =
                    ("data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"Part1\"}}\n\n")
                            .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            private int pos = 0;

            @Override
            public int read() throws java.io.IOException {
                if (pos < first.length) return first[pos++] & 0xFF;
                throw new java.net.SocketTimeoutException("upstream stalled");
            }

            @Override
            public int read(byte[] b, int off, int len) throws java.io.IOException {
                if (pos < first.length) {
                    int n = Math.min(len, first.length - pos);
                    System.arraycopy(first, pos, b, off, n);
                    pos += n;
                    return n;
                }
                throw new java.net.SocketTimeoutException("upstream stalled");
            }
        };
        boolean anthThrew = false;
        try {
            AiModelManager.streamAnthropicSseToOpenAi(failingAnthIn, "claude", anthAbortTracked);
        } catch (java.io.IOException expected) {
            anthThrew = true;
        }
        assertEq("Anthropic->OpenAI mid-stream IOException propagated", Boolean.TRUE, anthThrew);
        assertEq("Anthropic->OpenAI committed before drop", Boolean.TRUE, anthAbortTracked.isCommitted());
        String anthAbortWire = new String(anthAbortRaw.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
        assertEq("Anthropic->OpenAI abort has chunked header", Boolean.TRUE,
                anthAbortWire.contains("Transfer-Encoding: chunked\r\n"));
        assertEq("Anthropic->OpenAI abort omits [DONE]", Boolean.FALSE,
                anthAbortWire.contains("data: [DONE]"));
        assertEq("Anthropic->OpenAI abort omits 0 terminator", Boolean.FALSE,
                anthAbortWire.contains("0\r\n\r\n"));

        // 3. Pure BYOK OpenAI passthrough (attemptOpenAiChat) over real loopback server:
        //    clean stream emits 0\r\n\r\n; abrupt mid-stream drop omits 0\r\n\r\n and returns COMMITTED_ERROR.
        try (final java.net.ServerSocket ss = new java.net.ServerSocket(0, 4, java.net.InetAddress.getByName("127.0.0.1"))) {
            final int port = ss.getLocalPort();
            Thread server = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        // Request 1: clean chunked SSE stream
                        try (java.net.Socket s1 = ss.accept()) {
                            s1.setSoTimeout(3000);
                            s1.getInputStream().read(new byte[2048]);
                            java.io.OutputStream out = s1.getOutputStream();
                            String chunk = "data: {\"choices\":[{\"delta\":{\"content\":\"Hi\"}}]}\n\ndata: [DONE]\n\n";
                            String resp = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n"
                                    + "Transfer-Encoding: chunked\r\nConnection: close\r\n\r\n"
                                    + Integer.toHexString(chunk.length()) + "\r\n" + chunk + "\r\n0\r\n\r\n";
                            out.write(resp.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                            out.flush();
                        }
                        // Request 2: mid-stream drop (chunked upstream closes without 0\r\n\r\n)
                        try (java.net.Socket s2 = ss.accept()) {
                            s2.setSoTimeout(3000);
                            s2.getInputStream().read(new byte[2048]);
                            java.io.OutputStream out = s2.getOutputStream();
                            String partial = "data: {\"choices\":[{\"delta\":{\"content\":\"Cut\"}}]}\n\n";
                            String resp = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n"
                                    + "Transfer-Encoding: chunked\r\nConnection: close\r\n\r\n"
                                    + Integer.toHexString(partial.length()) + "\r\n" + partial + "\r\n";
                            out.write(resp.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                            out.flush();
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            server.start();

            AiProfileStore.ProfileSpec spec = new AiProfileStore.ProfileSpec(
                    "p1", "LocalMock", "custom", "sk-test",
                    "http://127.0.0.1:" + port + "/v1", "openai", true, 0, false,
                    java.util.Collections.singletonList("gpt-test"),
                    java.util.Collections.singletonList("gpt-test"),
                    java.util.Collections.<String>emptyList(), null);
            org.json.JSONObject req = new org.json.JSONObject("{\"model\":\"gpt-test\",\"stream\":true,\"messages\":[]}");

            java.io.ByteArrayOutputStream cleanOut = new java.io.ByteArrayOutputStream();
            AiModelManager.AttemptResult res1 = AiModelManager.attemptOpenAiChat(
                    spec, req, 60_000L, new CloudCodeHybridProxy.CommitTrackingOutputStream(cleanOut));
            assertEq("Pure BYOK clean OpenAI SSE succeeds", AiModelManager.AttemptOutcome.SUCCEEDED, res1.outcome);
            String wire1 = new String(cleanOut.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
            assertEq("Pure BYOK clean OpenAI SSE has chunked header", Boolean.TRUE,
                    wire1.contains("Transfer-Encoding: chunked\r\n"));
            assertEq("Pure BYOK clean OpenAI SSE ends with 0 terminator", Boolean.TRUE,
                    wire1.endsWith("0\r\n\r\n"));

            java.io.ByteArrayOutputStream dropOut = new java.io.ByteArrayOutputStream();
            CloudCodeHybridProxy.CommitTrackingOutputStream dropTracked =
                    new CloudCodeHybridProxy.CommitTrackingOutputStream(dropOut);
            AiModelManager.AttemptResult res2 = AiModelManager.attemptOpenAiChat(spec, req, 60_000L, dropTracked);
            assertEq("Pure BYOK mid-stream drop returns COMMITTED_ERROR",
                    AiModelManager.AttemptOutcome.COMMITTED_ERROR, res2.outcome);
            assertEq("Pure BYOK mid-stream drop marked committed", Boolean.TRUE, dropTracked.isCommitted());
            String wire2 = new String(dropOut.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
            assertEq("Pure BYOK mid-stream drop has chunked header", Boolean.TRUE,
                    wire2.contains("Transfer-Encoding: chunked\r\n"));
            assertEq("Pure BYOK mid-stream drop omits 0 terminator", Boolean.FALSE,
                    wire2.contains("0\r\n\r\n"));
            server.join(3000);
        }

        // 4. GeminiWireTranslator BYOK streams use chunked encoding + update StreamMetrics
        String oaiSse = "data: {\"choices\":[{\"delta\":{\"content\":\"Hi\"},\"finish_reason\":null}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n";
        java.io.ByteArrayOutputStream trClean = new java.io.ByteArrayOutputStream();
        CloudCodeHybridProxy.StreamMetrics trMetrics = new CloudCodeHybridProxy.StreamMetrics();
        GeminiWireTranslator.streamOpenAiSseToCloudCode(
                new java.io.ByteArrayInputStream(oaiSse.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                trClean, trMetrics);
        String trCleanWire = new String(trClean.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
        assertEq("GeminiWireTranslator OpenAI SSE chunked header", Boolean.TRUE,
                trCleanWire.contains("Transfer-Encoding: chunked\r\n"));
        assertEq("GeminiWireTranslator OpenAI SSE ends with 0 terminator", Boolean.TRUE,
                trCleanWire.endsWith("0\r\n\r\n"));
        assertEq("GeminiWireTranslator updates StreamMetrics chunks", Boolean.TRUE, trMetrics.getChunks() >= 2);
        assertEq("GeminiWireTranslator updates StreamMetrics bytes", Boolean.TRUE, trMetrics.getBytes() > 0L);

        // 5. GeminiWireTranslator mid-stream drop omits 0\r\n\r\n and retains partial StreamMetrics
        java.io.ByteArrayOutputStream trAbort = new java.io.ByteArrayOutputStream();
        CloudCodeHybridProxy.StreamMetrics trAbortMetrics = new CloudCodeHybridProxy.StreamMetrics();
        java.io.InputStream failingOaiIn = new java.io.InputStream() {
            private final byte[] first =
                    ("data: {\"choices\":[{\"delta\":{\"content\":\"Part\"},\"finish_reason\":null}]}\n\n")
                            .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            private int pos = 0;

            @Override
            public int read() throws java.io.IOException {
                if (pos < first.length) return first[pos++] & 0xFF;
                throw new java.io.IOException("connection reset");
            }

            @Override
            public int read(byte[] b, int off, int len) throws java.io.IOException {
                if (pos < first.length) {
                    int n = Math.min(len, first.length - pos);
                    System.arraycopy(first, pos, b, off, n);
                    pos += n;
                    return n;
                }
                throw new java.io.IOException("connection reset");
            }
        };
        boolean trThrew = false;
        try {
            GeminiWireTranslator.streamOpenAiSseToCloudCode(failingOaiIn, trAbort, trAbortMetrics);
        } catch (java.io.IOException expected) {
            trThrew = true;
        }
        assertEq("GeminiWireTranslator mid-stream failure propagated", Boolean.TRUE, trThrew);
        assertEq("GeminiWireTranslator abort preserves partial chunk count", 1, trAbortMetrics.getChunks());
        assertEq("GeminiWireTranslator abort preserves partial bytes", Boolean.TRUE, trAbortMetrics.getBytes() > 0L);
        String trAbortWire = new String(trAbort.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
        assertEq("GeminiWireTranslator abort omits 0 terminator", Boolean.FALSE, trAbortWire.contains("0\r\n\r\n"));
    }

    private static void testPostSetCloudCodeUrlCertificatePinning() throws Exception {
        byte[] pinnedCertPem = decodeBase64(TEST_PINNED_CERT_PEM_B64);
        javax.net.ssl.SSLSocketFactory pinnedFactory = CloudCodeHybridProxy.createPinnedSslSocketFactory(
                new java.io.ByteArrayInputStream(pinnedCertPem));

        // 1. Null SSLSocketFactory fails closed
        assertEq("null sslFactory fails closed", Boolean.FALSE,
                CloudCodeHybridProxy.postSetCloudCodeUrl(45157, "csrf", "http://127.0.0.1:45160/cloudcode/s1", true, null));

        // 2. Untrusted self-signed cert for 127.0.0.1 MUST be rejected by pinned factory
        final java.util.concurrent.atomic.AtomicInteger untrustedHttpRequests =
                new java.util.concurrent.atomic.AtomicInteger(0);
        try (final javax.net.ssl.SSLServerSocket untrustedServer = openLoopbackTlsServer(TEST_UNTRUSTED_P12_B64)) {
            int port = untrustedServer.getLocalPort();
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    try (java.net.Socket s = untrustedServer.accept()) {
                        s.setSoTimeout(3000);
                        int b = s.getInputStream().read();
                        if (b != -1) {
                            untrustedHttpRequests.incrementAndGet();
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            t.start();
            boolean rejected = CloudCodeHybridProxy.postSetCloudCodeUrl(
                    port, "csrf-pin", "http://127.0.0.1:45160/cloudcode/s1", true, pinnedFactory);
            assertEq("untrusted self-signed cert rejected", Boolean.FALSE, rejected);
            t.join(3000);
            assertEq("untrusted server never received HTTP payload", 0, untrustedHttpRequests.get());
        }

        // 3. Matching pinned cert with IP:127.0.0.1 SAN succeeds with default HostnameVerifier
        final java.util.concurrent.atomic.AtomicReference<String> receivedReq =
                new java.util.concurrent.atomic.AtomicReference<>("");
        try (final javax.net.ssl.SSLServerSocket pinnedServer = openLoopbackTlsServer(TEST_PINNED_P12_B64)) {
            int port = pinnedServer.getLocalPort();
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    try (java.net.Socket s = pinnedServer.accept()) {
                        s.setSoTimeout(3000);
                        java.io.InputStream in = s.getInputStream();
                        java.io.ByteArrayOutputStream acc = new java.io.ByteArrayOutputStream();
                        byte[] buf = new byte[2048];
                        while (true) {
                            int n = in.read(buf);
                            if (n <= 0) break;
                            acc.write(buf, 0, n);
                            String req = new String(acc.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
                            int hdrEnd = req.indexOf("\r\n\r\n");
                            if (hdrEnd >= 0) {
                                int cl = 0;
                                for (String line : req.substring(0, hdrEnd).split("\r\n")) {
                                    int c = line.indexOf(':');
                                    if (c > 0 && "content-length".equalsIgnoreCase(line.substring(0, c).trim())) {
                                        cl = Integer.parseInt(line.substring(c + 1).trim());
                                    }
                                }
                                if (acc.size() >= hdrEnd + 4 + cl) {
                                    receivedReq.set(req);
                                    break;
                                }
                            }
                        }
                        java.io.OutputStream out = s.getOutputStream();
                        out.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}"
                                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
                        out.flush();
                    } catch (Throwable ignored) {
                    }
                }
            });
            t.start();
            boolean accepted = CloudCodeHybridProxy.postSetCloudCodeUrl(
                    port, "csrf-pin", "http://127.0.0.1:45160/cloudcode/s9", true, pinnedFactory);
            assertEq("matching pinned cert accepted", Boolean.TRUE, accepted);
            t.join(3000);
            String req = receivedReq.get();
            assertEq("POST SetCloudCodeURL path sent", Boolean.TRUE,
                    req.contains("POST /exa.language_server_pb.LanguageServerService/SetCloudCodeURL"));
            assertEq("CSRF token header sent", Boolean.TRUE, req.contains("csrf-pin"));
            int bodySplit = req.indexOf("\r\n\r\n");
            assertEq("request has HTTP header/body separator", Boolean.TRUE, bodySplit > 0);
            org.json.JSONObject parsedBody = new org.json.JSONObject(req.substring(bodySplit + 4));
            assertEq("target cloudCodeUrl sent",
                    "http://127.0.0.1:45160/cloudcode/s9", parsedBody.getString("url"));
        }

        // 4. Real bundled agy_core_cert.pem (when present in workspace) parses and rejects untrusted cert
        java.io.File bundledCert = new java.io.File("app/src/main/res/raw/agy_core_cert.pem");
        if (bundledCert.isFile()) {
            javax.net.ssl.SSLSocketFactory realCorePin;
            try (java.io.InputStream certIn = new java.io.FileInputStream(bundledCert)) {
                realCorePin = CloudCodeHybridProxy.createPinnedSslSocketFactory(certIn);
            }
            try (final javax.net.ssl.SSLServerSocket untrustedServer = openLoopbackTlsServer(TEST_UNTRUSTED_P12_B64)) {
                int port = untrustedServer.getLocalPort();
                Thread t = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        try (java.net.Socket s = untrustedServer.accept()) {
                            s.setSoTimeout(3000);
                            s.getInputStream().read();
                        } catch (Throwable ignored) {
                        }
                    }
                });
                t.start();
                boolean rejectedByRealCert = CloudCodeHybridProxy.postSetCloudCodeUrl(
                        port, "csrf", "http://127.0.0.1:45160/cloudcode/s1", true, realCorePin);
                assertEq("real agy_core_cert.pem pin rejects untrusted self-signed cert",
                        Boolean.FALSE, rejectedByRealCert);
                t.join(3000);
            }
        }
    }

    private static void testStrictOAuthPassthroughContract() {
        assertEq("canonical default CloudCode reset URL",
                "https://daily-cloudcode-pa.googleapis.com",
                CloudCodeHybridProxy.DEFAULT_CLOUDCODE_URL);

        // When strictOAuthPassthrough == true: NEVER apply Android's switchedAccountOverrideId
        assertEq("strict passthrough disables switched account override",
                Boolean.FALSE,
                CloudCodeHybridProxy.shouldApplySwitchedAccountOverride(true, "acct-android-1"));
        assertEq("local mode honors switched account override",
                Boolean.TRUE,
                CloudCodeHybridProxy.shouldApplySwitchedAccountOverride(false, "acct-android-1"));
        assertEq("local mode ignores empty override",
                Boolean.FALSE,
                CloudCodeHybridProxy.shouldApplySwitchedAccountOverride(false, ""));

        // When strictOAuthPassthrough == true: NEVER overwrite Desktop's Authorization header
        assertEq("strict passthrough preserves Desktop Bearer token verbatim",
                "Bearer ya29.desktop-token",
                CloudCodeHybridProxy.resolveEffectiveAuthorizationHeader(
                        "Bearer ya29.desktop-token", "ya29.android-override", true));
        assertEq("local mode overrides incoming Bearer when override token present",
                "Bearer ya29.android-override",
                CloudCodeHybridProxy.resolveEffectiveAuthorizationHeader(
                        "Bearer ya29.desktop-token", "ya29.android-override", false));

        // When strictOAuthPassthrough == true: NEVER rewrite cloudaicompanionProject
        String desktopBody = "{\"project\":\"desktop-proj-123\",\"model\":\"gemini-2.5-pro\"}";
        assertEq("strict passthrough never rewrites project",
                desktopBody,
                CloudCodeHybridProxy.maybeRewriteProjectInJson(
                        desktopBody, "android-proj-999", "/v1internal:generateContent", true));
        String localRewritten = CloudCodeHybridProxy.maybeRewriteProjectInJson(
                desktopBody, "android-proj-999", "/v1internal:generateContent", false);
        assertEq("local mode still rewrites project",
                Boolean.TRUE,
                localRewritten.contains("android-proj-999"));

        // When strictOAuthPassthrough == true: NEVER mutate ACCOUNT_CACHE on loadCodeAssist
        assertEq("strict passthrough never caches loadCodeAssist project",
                Boolean.FALSE,
                CloudCodeHybridProxy.shouldCacheLoadCodeAssistProject(true, true, true));
        assertEq("local mode caches loadCodeAssist project when active account present",
                Boolean.TRUE,
                CloudCodeHybridProxy.shouldCacheLoadCodeAssistProject(false, true, true));
        assertEq("local mode skips cache when no active account",
                Boolean.FALSE,
                CloudCodeHybridProxy.shouldCacheLoadCodeAssistProject(false, true, false));
    }

    private static byte[] gzipBytes(byte[] plain) throws Exception {
        java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
        try (java.util.zip.GZIPOutputStream gos = new java.util.zip.GZIPOutputStream(baos)) {
            gos.write(plain);
        }
        return baos.toByteArray();
    }

    private static void testGunzipDecompressionBombCapAndHttp413() throws Exception {
        // 1. Small gzip payload within limit succeeds
        byte[] smallPlain = "{\"hello\":\"world\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] smallGz = gzipBytes(smallPlain);
        assertEq("gunzip within cap matches plaintext",
                "{\"hello\":\"world\"}",
                new String(CloudCodeHybridProxy.gunzip(smallGz, 1024), java.nio.charset.StandardCharsets.UTF_8));

        // 2. Compressed zeros exceeding cap throws DecompressedPayloadTooLargeException
        byte[] zeros16k = new byte[16 * 1024];
        byte[] gz16k = gzipBytes(zeros16k);
        boolean threwCap = false;
        try {
            CloudCodeHybridProxy.gunzip(gz16k, 4096);
        } catch (CloudCodeHybridProxy.DecompressedPayloadTooLargeException expected) {
            threwCap = true;
        }
        assertEq("gunzip exceeding maxBytes throws DecompressedPayloadTooLargeException", Boolean.TRUE, threwCap);

        // 3. End-to-end handle(..., strictOAuthPassthrough=true) maps > MAX_DECOMPRESSED_BYTES gzip bomb to HTTP 413
        java.io.ByteArrayOutputStream gzBombOut = new java.io.ByteArrayOutputStream();
        try (java.util.zip.GZIPOutputStream gos = new java.util.zip.GZIPOutputStream(gzBombOut)) {
            byte[] block = new byte[64 * 1024];
            int totalToWrite = CloudCodeHybridProxy.MAX_DECOMPRESSED_BYTES + 8192;
            int written = 0;
            while (written < totalToWrite) {
                int chunk = Math.min(block.length, totalToWrite - written);
                gos.write(block, 0, chunk);
                written += chunk;
            }
        }
        byte[] gzBomb = gzBombOut.toByteArray();
        assertEq("gzip bomb compressed size is tiny (<256 KiB)", Boolean.TRUE, gzBomb.length < 256 * 1024);

        java.util.Map<String, String> hdrs = new java.util.HashMap<String, String>();
        hdrs.put("Content-Type", "application/json");
        hdrs.put("Content-Encoding", "gzip");
        java.io.ByteArrayOutputStream httpResp = new java.io.ByteArrayOutputStream();
        CloudCodeHybridProxy.handle(null, "POST", "/v1internal:generateContent", hdrs, gzBomb, null, httpResp, true);
        String respStr = new String(httpResp.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
        assertEq("handle(..., true) returns HTTP 413 for gzip bomb",
                Boolean.TRUE,
                respStr.startsWith("HTTP/1.1 413 "));
        assertEq("413 body contains code 413", Boolean.TRUE, respStr.contains("\"code\":413"));
    }

    private static void testStrictOAuthOrchestratorStateIsolation() {
        // Save prior state and verify complete isolation between local (false) and strict LAN (true)
        CloudCodeHybridProxy.setOrchestratorStateForTest(false, false, "gemini-local-fallback");
        CloudCodeHybridProxy.setOrchestratorStateForTest(true, true, "gemini-strict-fallback");

        assertEq("local mode routes gemini-pro-orchestrator to local fallback when no native orchestrator",
                "gemini-local-fallback",
                CloudCodeHybridProxy.resolveEffectiveOrchestratorModel("gemini-pro-orchestrator", false));
        assertEq("strict LAN mode keeps native gemini-pro-orchestrator unaffected by local state",
                "gemini-pro-orchestrator",
                CloudCodeHybridProxy.resolveEffectiveOrchestratorModel("gemini-pro-orchestrator", true));
        assertEq("local mode routes hybrid orchestrator to local fallback",
                "gemini-local-fallback",
                CloudCodeHybridProxy.resolveEffectiveOrchestratorModel("gemini-pro-orchestrator-hybrid", false));
        assertEq("strict LAN mode routes hybrid orchestrator to strict fallback",
                "gemini-strict-fallback",
                CloudCodeHybridProxy.resolveEffectiveOrchestratorModel("gemini-pro-orchestrator-hybrid", true));

        // Mutating strict LAN state must never affect local state
        CloudCodeHybridProxy.setOrchestratorStateForTest(true, false, "agy-byok::lan::gpt-4.1");
        assertEq("local fallback unchanged after strict LAN mutation",
                "gemini-local-fallback",
                CloudCodeHybridProxy.getOrchestratorStateForTest(false).syntheticOrchestratorFallbackModel);
        assertEq("strict LAN fallback updated independently",
                "agy-byok::lan::gpt-4.1",
                CloudCodeHybridProxy.resolveEffectiveOrchestratorModel("gemini-pro-orchestrator", true));

        // Reset test state cleanly
        CloudCodeHybridProxy.setOrchestratorStateForTest(false, false, null);
        CloudCodeHybridProxy.setOrchestratorStateForTest(true, false, null);
    }

    private static void testCatalogExhaustedOrchestratorQuota() throws Exception {
        long now = 1800000000000L; // fixed reference time
        String futureIso = java.time.Instant.ofEpochMilli(now + 3600000L).toString();
        String pastIso = java.time.Instant.ofEpochMilli(now - 60000L).toString();

        org.json.JSONObject healthy = new org.json.JSONObject()
                .put("quotaInfo", new org.json.JSONObject()
                        .put("remainingFraction", 1.0)
                        .put("resetTime", futureIso));
        assertEq("healthy quota not exhausted", Boolean.FALSE,
                CloudCodeHybridProxy.isCatalogQuotaExhausted(healthy, now));

        org.json.JSONObject exhaustedFuture = new org.json.JSONObject()
                .put("quotaInfo", new org.json.JSONObject()
                        .put("remainingFraction", 0.0)
                        .put("resetTime", futureIso));
        assertEq("exhausted future reset is exhausted", Boolean.TRUE,
                CloudCodeHybridProxy.isCatalogQuotaExhausted(exhaustedFuture, now));

        org.json.JSONObject exhaustedPast = new org.json.JSONObject()
                .put("quotaInfo", new org.json.JSONObject()
                        .put("remainingFraction", 0.0)
                        .put("resetTime", pastIso));
        assertEq("exhausted past reset no longer exhausted", Boolean.FALSE,
                CloudCodeHybridProxy.isCatalogQuotaExhausted(exhaustedPast, now));

        org.json.JSONObject protoReset = new org.json.JSONObject()
                .put("quotaInfo", new org.json.JSONObject()
                        .put("remainingFraction", 0.0)
                        .put("resetTime", new org.json.JSONObject()
                                .put("seconds", (now + 3600000L) / 1000L)
                                .put("nanos", 0)));
        assertEq("proto timestamp future reset is exhausted", Boolean.TRUE,
                CloudCodeHybridProxy.isCatalogQuotaExhausted(protoReset, now));

        org.json.JSONObject numericReset = new org.json.JSONObject()
                .put("quotaInfo", new org.json.JSONObject()
                        .put("remainingFraction", 0.0)
                        .put("resetTime", (now + 3600000L) / 1000L));
        assertEq("numeric seconds future reset is exhausted", Boolean.TRUE,
                CloudCodeHybridProxy.isCatalogQuotaExhausted(numericReset, now));

        org.json.JSONObject noQuota = new org.json.JSONObject().put("displayName", "No quota");
        assertEq("missing quotaInfo not exhausted", Boolean.FALSE,
                CloudCodeHybridProxy.isCatalogQuotaExhausted(noQuota, now));
    }

    private static void testLocalModelCatalogEntryAndThinkingBudget() throws Exception {
        org.json.JSONObject localTextOnly = CloudCodeHybridProxy.buildCatalogModelEntry(
                "Qwen 2.5 Coder 7B", "MODEL_PLACEHOLDER_M200", true, false,
                8192L, 4096L, "Local", false);
        assertEq("local text-only supportsImages=false", Boolean.FALSE, localTextOnly.getBoolean("supportsImages"));
        assertEq("local tagTitle=Local", "Local", localTextOnly.getString("tagTitle"));
        assertEq("local real maxTokens preserved", 8192L, localTextOnly.getLong("maxTokens"));
        assertEq("8192 ctx thinkingBudget = 2048", 2048L, localTextOnly.getLong("thinkingBudget"));
        org.json.JSONObject mime = localTextOnly.getJSONObject("supportedMimeTypes");
        assertEq("text-only mime has only 1 entry", 1, mime.length());
        assertEq("text-only mime allows text/plain", Boolean.TRUE, mime.getBoolean("text/plain"));

        org.json.JSONObject tinyCtx = CloudCodeHybridProxy.buildCatalogModelEntry(
                "Tiny", "MODEL_PLACEHOLDER_M201", true, false,
                2048L, 1024L, "Local", false);
        assertEq("tiny ctx thinkingBudget floored at 1024", 1024L, tinyCtx.getLong("thinkingBudget"));

        org.json.JSONObject bigCtx = CloudCodeHybridProxy.buildCatalogModelEntry(
                "Big", "MODEL_PLACEHOLDER_M202", true, true,
                128000L, 16384L, "API Key", false);
        assertEq("big ctx thinkingBudget capped at 16384", 16384L, bigCtx.getLong("thinkingBudget"));
        assertEq("vision model supportsImages=true", Boolean.TRUE, bigCtx.getBoolean("supportsImages"));
        assertEq("vision model allows image/png", Boolean.TRUE,
                bigCtx.getJSONObject("supportedMimeTypes").getBoolean("image/png"));

        assertEq("compact local catalog maxTokens floored to 131072",
                131072L, CloudCodeHybridProxy.resolveCatalogMaxTokens(8192L, true, true));
        assertEq("compact local 32k catalog maxTokens floored to 131072",
                131072L, CloudCodeHybridProxy.resolveCatalogMaxTokens(32768L, true, true));
        assertEq("non-compact local catalog preserves real 8192",
                8192L, CloudCodeHybridProxy.resolveCatalogMaxTokens(8192L, true, false));
        assertEq("cloud catalog preserves 128000",
                128000L, CloudCodeHybridProxy.resolveCatalogMaxTokens(128000L, false, true));

        assertEq("placeholder M1520 parses to 1520", 1520, CloudCodeHybridProxy.parsePlaceholderSlot("MODEL_PLACEHOLDER_M1520"));
        assertEq("placeholder with models/ prefix", 1500, CloudCodeHybridProxy.parsePlaceholderSlot("models/MODEL_PLACEHOLDER_M1500"));
        assertEq("placeholder orchestrator slot", 1650, CloudCodeHybridProxy.parsePlaceholderSlot("model_placeholder_m1650"));
        assertEq("real google model is not placeholder", -1, CloudCodeHybridProxy.parsePlaceholderSlot("gemini-2.5-pro"));
        assertEq("low slot rejected", -1, CloudCodeHybridProxy.parsePlaceholderSlot("MODEL_PLACEHOLDER_M12"));
        assertEq("garbage rejected", -1, CloudCodeHybridProxy.parsePlaceholderSlot("MODEL_PLACEHOLDER_Mabc"));
        assertEq("null rejected", -1, CloudCodeHybridProxy.parsePlaceholderSlot(null));

        assertEq("normalizeByokModelKey strips models/ prefix",
                "agy-byok::auto::tokenplan/deepseek-v4.1",
                CloudCodeHybridProxy.normalizeByokModelKey("models/agy-byok::auto::tokenplan/deepseek-v4.1"));
        assertEq("normalizeByokModelKey strips resource path prefix",
                "agy-byok::p1::gpt-4.1",
                CloudCodeHybridProxy.normalizeByokModelKey("projects/x/locations/y/models/agy-byok::p1::gpt-4.1"));
        assertEq("normalizeByokModelKey keeps direct key unchanged",
                "agy-byok::auto::deepseek-chat",
                CloudCodeHybridProxy.normalizeByokModelKey("  agy-byok::auto::deepseek-chat  "));
        assertEq("normalizeByokModelKey leaves google model unchanged",
                "gemini-2.5-pro",
                CloudCodeHybridProxy.normalizeByokModelKey("gemini-2.5-pro"));

        CloudCodeHybridProxy.setOrchestratorStateForTest(true, false, null);
        java.io.ByteArrayOutputStream uninitOrchResp = new java.io.ByteArrayOutputStream();
        byte[] orchBody = "{\"model\":\"MODEL_PLACEHOLDER_M1650\",\"request\":{\"contents\":[]}}"
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        CloudCodeHybridProxy.handle(null, "POST", "/v1internal:generateContent",
                new java.util.HashMap<String, String>(), orchBody, null, uninitOrchResp, true);
        String uninitOrchStr = new String(uninitOrchResp.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
        assertEq("uninitialized synthetic orchestrator returns HTTP 400 (never upstream 404)",
                Boolean.TRUE, uninitOrchStr.startsWith("HTTP/1.1 400 "));
    }

    private static void testLoopbackContextDetectionAndModelParsing() throws Exception {
        assertEq("127.0.0.1 is loopback", Boolean.TRUE,
                AiModelManager.isLoopbackBaseUrl("http://127.0.0.1:8080/v1"));
        assertEq("localhost is loopback", Boolean.TRUE,
                AiModelManager.isLoopbackBaseUrl("http://localhost:11434/v1"));
        assertEq("[::1] is loopback", Boolean.TRUE,
                AiModelManager.isLoopbackBaseUrl("http://[::1]:8080/v1"));
        assertEq("cloud url is not loopback", Boolean.FALSE,
                AiModelManager.isLoopbackBaseUrl("https://api.openai.com/v1"));

        org.json.JSONArray arr = new org.json.JSONArray()
                .put(new org.json.JSONObject().put("id", "qwen2.5-coder-7b-instruct")
                        .put("meta", new org.json.JSONObject().put("n_ctx_train", 32768L)))
                .put(new org.json.JSONObject().put("id", "qwen2.5-vl-7b")
                        .put("n_ctx", 16384L))
                .put(new org.json.JSONObject().put("id", "custom-text")
                        .put("supportsImages", true));

        org.json.JSONArray discovered = new org.json.JSONArray();
        AiModelManager.parseOpenAiOrAnthropicModelArray(arr, discovered, false, true, 0L);
        assertEq("meta.n_ctx_train used when no liveServerCtx or n_ctx", 32768L,
                discovered.getJSONObject(0).getLong("maxTokens"));
        assertEq("non-vl loopback supportsImages=false", Boolean.FALSE,
                discovered.getJSONObject(0).getBoolean("supportsImages"));
        assertEq("item n_ctx used when no liveServerCtx", 16384L,
                discovered.getJSONObject(1).getLong("maxTokens"));
        assertEq("vl loopback supportsImages=true", Boolean.TRUE,
                discovered.getJSONObject(1).getBoolean("supportsImages"));
        assertEq("loopback fallback ctx=8192", 8192L,
                discovered.getJSONObject(2).getLong("maxTokens"));
        assertEq("explicit supportsImages honored", Boolean.TRUE,
                discovered.getJSONObject(2).getBoolean("supportsImages"));

        // liveServerCtx overrides item n_ctx & meta.n_ctx_train
        org.json.JSONArray discoveredLive = new org.json.JSONArray();
        AiModelManager.parseOpenAiOrAnthropicModelArray(arr, discoveredLive, false, true, 6144L);
        assertEq("liveServerCtx takes top priority", 6144L,
                discoveredLive.getJSONObject(0).getLong("maxTokens"));

        // OpenGateway-style non-loopback /v1/models: context_window (snake_case) & contextWindow (camelCase)
        org.json.JSONArray gwArr = new org.json.JSONArray()
                .put(new org.json.JSONObject().put("id", "deepseek/deepseek-v4.1-flash-eco")
                        .put("context_window", 1000000L)
                        .put("max_output_tokens", 65536L))
                .put(new org.json.JSONObject().put("id", "vendor/camel-ctx")
                        .put("contextWindow", 1048576L)
                        .put("max_output_tokens", 65536L))
                .put(new org.json.JSONObject().put("id", "vendor/legacy-ctx")
                        .put("context_length", 200000L))
                .put(new org.json.JSONObject().put("id", "vendor/no-ctx"));
        org.json.JSONArray gwDiscovered = new org.json.JSONArray();
        AiModelManager.parseOpenAiOrAnthropicModelArray(gwArr, gwDiscovered, false, false, 0L);
        assertEq("context_window parsed for non-loopback catalog", 1000000L,
                gwDiscovered.getJSONObject(0).getLong("maxTokens"));
        assertEq("context_window max_output_tokens capped at 32768", 32768L,
                gwDiscovered.getJSONObject(0).getLong("maxOutputTokens"));
        assertEq("contextWindow camelCase parsed", 1048576L,
                gwDiscovered.getJSONObject(1).getLong("maxTokens"));
        assertEq("contextWindow max_output_tokens capped at 32768", 32768L,
                gwDiscovered.getJSONObject(1).getLong("maxOutputTokens"));
        assertEq("legacy context_length still parsed", 200000L,
                gwDiscovered.getJSONObject(2).getLong("maxTokens"));
        assertEq("missing context fields fall back to 128000", 128000L,
                gwDiscovered.getJSONObject(3).getLong("maxTokens"));

        // liveServerCtx still wins over context_window on loopback
        org.json.JSONArray gwLive = new org.json.JSONArray();
        AiModelManager.parseOpenAiOrAnthropicModelArray(gwArr, gwLive, false, true, 6144L);
        assertEq("liveServerCtx overrides context_window", 6144L,
                gwLive.getJSONObject(0).getLong("maxTokens"));
    }

    private static void testLocalModelLoaderHook() {
        final String[] captured = new String[1];
        final int[] capturedTimeout = new int[1];
        CloudCodeHybridProxy.setLocalModelLoader(new CloudCodeHybridProxy.LocalModelLoader() {
            @Override
            public boolean ensureLoaded(android.content.Context context, String modelId, int timeoutMs) {
                captured[0] = modelId;
                capturedTimeout[0] = timeoutMs;
                return true;
            }
        });
        try {
            CloudCodeHybridProxy.LocalModelLoader loader = CloudCodeHybridProxy.getLocalModelLoader();
            assertEq("loader hook registered", Boolean.TRUE, loader != null);
            boolean ok = loader.ensureLoaded(null, "qwen2.5-coder", 90000);
            assertEq("loader hook returns true", Boolean.TRUE, ok);
            assertEq("loader hook modelId", "qwen2.5-coder", captured[0]);
            assertEq("loader hook timeout", 90000, capturedTimeout[0]);
        } finally {
            CloudCodeHybridProxy.setLocalModelLoader(null);
        }
        assertEq("loader hook cleared", Boolean.TRUE, CloudCodeHybridProxy.getLocalModelLoader() == null);
    }

    private static void testLocalModelLoaderRequestGuardAndErrorJsonEscaping() throws Exception {
        // 1. JSON escaping of hostile actualModelId (quotes, backslashes, newlines, braces)
        String hostileModelId = "qwen\"2.5\\bad\n{\"injected\":true}";
        String errJsonStr = CloudCodeHybridProxy.buildLoaderFailureErrorJson(hostileModelId);
        org.json.JSONObject parsedErr = new org.json.JSONObject(errJsonStr);
        assertEq("escaped loader error has exactly 1 key", 1, parsedErr.length());
        assertEq("escaped loader error preserves exact modelId",
                "Local model loader failed to load " + hostileModelId,
                parsedErr.getString("error"));

        // 2. End-to-end CloudCodeHybridProxy.executeByokAttempt request guards across
        //    non-stream success, SSE stream success, load failure, loader exception, and upstream 500
        final java.util.concurrent.atomic.AtomicInteger beginCount = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.atomic.AtomicInteger endCount = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.atomic.AtomicInteger inFlight = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.atomic.AtomicInteger inFlightDuringEnsure = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.atomic.AtomicInteger inFlightDuringUpstream = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.atomic.AtomicReference<String> lastCapturedReqBody = new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.atomic.AtomicInteger serverMode = new java.util.concurrent.atomic.AtomicInteger(0);
        // mode 0 = non-stream 200 JSON, 1 = stream 200 SSE, 2 = upstream HTTP 500

        try (java.net.ServerSocket ss = new java.net.ServerSocket(0, 16, java.net.InetAddress.getByName("127.0.0.1"))) {
            final int port = ss.getLocalPort();
            Thread serverThread = new Thread(() -> {
                for (int handled = 0; handled < 4; handled++) {
                    try (java.net.Socket s = ss.accept()) {
                        inFlightDuringUpstream.set(inFlight.get());
                        java.io.InputStream in = s.getInputStream();
                        java.io.ByteArrayOutputStream hdrBuf = new java.io.ByteArrayOutputStream();
                        int contentLen = 0;
                        int prev3 = 0, prev2 = 0, prev1 = 0, b;
                        while ((b = in.read()) != -1) {
                            hdrBuf.write(b);
                            if (prev3 == '\r' && prev2 == '\n' && prev1 == '\r' && b == '\n') break;
                            prev3 = prev2;
                            prev2 = prev1;
                            prev1 = b;
                        }
                        String hdrs = new String(hdrBuf.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
                        for (String line : hdrs.split("\r\n")) {
                            if (line.toLowerCase(java.util.Locale.US).startsWith("content-length:")) {
                                contentLen = Integer.parseInt(line.substring("content-length:".length()).trim());
                            }
                        }
                        byte[] reqBodyBytes = new byte[contentLen];
                        int read = 0;
                        while (read < contentLen) {
                            int n = in.read(reqBodyBytes, read, contentLen - read);
                            if (n < 0) break;
                            read += n;
                        }
                        lastCapturedReqBody.set(new String(reqBodyBytes, java.nio.charset.StandardCharsets.UTF_8));

                        java.io.OutputStream out = s.getOutputStream();
                        int mode = serverMode.get();
                        if (mode == 0) {
                            byte[] body = "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"role\":\"assistant\",\"content\":\"ok\"}}]}"
                                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
                            out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: "
                                    + body.length + "\r\nConnection: close\r\n\r\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
                            out.write(body);
                        } else if (mode == 1) {
                            byte[] body = ("data: {\"choices\":[{\"delta\":{\"content\":\"hi\"},\"finish_reason\":null}]}\n\n"
                                    + "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                                    + "data: [DONE]\n\n").getBytes(java.nio.charset.StandardCharsets.UTF_8);
                            out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nContent-Length: "
                                    + body.length + "\r\nConnection: close\r\n\r\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
                            out.write(body);
                        } else {
                            byte[] body = "{\"error\":\"upstream boom\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                            out.write(("HTTP/1.1 500 Internal Server Error\r\nContent-Type: application/json\r\nContent-Length: "
                                    + body.length + "\r\nConnection: close\r\n\r\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
                            out.write(body);
                        }
                        out.flush();
                    } catch (Exception ignored) {
                    }
                }
            });
            serverThread.setDaemon(true);
            serverThread.start();

            org.json.JSONObject rawProfile = new org.json.JSONObject()
                    .put("id", "local-test")
                    .put("name", "Local Test")
                    .put("provider", "custom")
                    .put("wireProtocol", "openai")
                    .put("baseUrl", "http://127.0.0.1:" + port + "/v1")
                    .put("apiKey", "")
                    .put("managedLocalLlm", true)
                    .put("models", new org.json.JSONArray().put(new org.json.JSONObject()
                            .put("modelId", "qwen-text-only")
                            .put("supportsImages", false)
                            .put("maxTokens", 4096L)
                            .put("maxOutputTokens", 2048L)));
            AiProfileStore.ProfileSpec localSpec = new AiProfileStore.ProfileSpec(
                    "local-test", "Local Test", "custom", "",
                    "http://127.0.0.1:" + port + "/v1", "openai", true, 0, false,
                    java.util.Collections.singletonList("qwen-text-only"),
                    java.util.Collections.singletonList("qwen-text-only"),
                    java.util.Collections.<String>emptyList(), rawProfile);

            final boolean[] shouldLoadSucceed = new boolean[]{true};
            final boolean[] shouldLoaderThrow = new boolean[]{false};
            CloudCodeHybridProxy.setLocalModelLoader(new CloudCodeHybridProxy.LocalModelLoader() {
                @Override
                public boolean ensureLoaded(android.content.Context context, String modelId, int timeoutMs) {
                    inFlightDuringEnsure.set(inFlight.get());
                    if (shouldLoaderThrow[0]) {
                        throw new RuntimeException("simulated loader crash");
                    }
                    return shouldLoadSucceed[0];
                }

                @Override
                public void beginRequest() {
                    beginCount.incrementAndGet();
                    inFlight.incrementAndGet();
                }

                @Override
                public void endRequest() {
                    endCount.incrementAndGet();
                    inFlight.decrementAndGet();
                }
            });

            try {
                // Case A: Non-stream success + text-only image stripping + max_tokens clamping
                org.json.JSONObject geminiReqWithImg = new org.json.JSONObject()
                        .put("contents", new org.json.JSONArray().put(new org.json.JSONObject()
                                .put("role", "user")
                                .put("parts", new org.json.JSONArray()
                                        .put(new org.json.JSONObject().put("text", "Analyze"))
                                        .put(new org.json.JSONObject().put("inlineData", new org.json.JSONObject()
                                                .put("mimeType", "image/png").put("data", "SECRET_BASE64"))))))
                        .put("generationConfig", new org.json.JSONObject().put("maxOutputTokens", 65536));
                serverMode.set(0);
                CloudCodeHybridProxy.ByokAttemptResult r1 = CloudCodeHybridProxy.executeByokAttempt(
                        null, localSpec, "qwen-text-only", "", geminiReqWithImg, false, 60_000L,
                        new CloudCodeHybridProxy.CommitTrackingOutputStream(new java.io.ByteArrayOutputStream()),
                        null, null, null);
                assertEq("non-stream local attempt succeeded", CloudCodeHybridProxy.AttemptOutcome.SUCCEEDED, r1.outcome);
                assertEq("inFlight=1 during ensureLoaded", 1, inFlightDuringEnsure.get());
                assertEq("inFlight=1 during upstream request", 1, inFlightDuringUpstream.get());
                assertEq("balanced begin/end after non-stream success", 1, beginCount.get());
                assertEq("endCount=1 after non-stream success", 1, endCount.get());
                assertEq("inFlight returns to 0", 0, inFlight.get());
                org.json.JSONObject sentReq = new org.json.JSONObject(lastCapturedReqBody.get());
                assertEq("local max_tokens clamped to 2048", 2048, sentReq.getInt("max_tokens"));
                String sentContent = sentReq.getJSONArray("messages").getJSONObject(0).getString("content");
                assertEq("text-only local strips base64 payload", Boolean.FALSE, sentContent.contains("SECRET_BASE64"));
                assertEq("text-only local keeps omitted-image note", Boolean.TRUE, sentContent.contains("Image omitted"));

                // Case B: Streaming SSE success
                serverMode.set(1);
                java.io.ByteArrayOutputStream sseClientOut = new java.io.ByteArrayOutputStream();
                CloudCodeHybridProxy.ByokAttemptResult r2 = CloudCodeHybridProxy.executeByokAttempt(
                        null, localSpec, "qwen-text-only", "", new org.json.JSONObject()
                                .put("contents", new org.json.JSONArray().put(new org.json.JSONObject()
                                        .put("role", "user").put("parts", new org.json.JSONArray()
                                                .put(new org.json.JSONObject().put("text", "hi"))))),
                        true, 60_000L,
                        new CloudCodeHybridProxy.CommitTrackingOutputStream(sseClientOut),
                        null, null, null);
                assertEq("stream local attempt succeeded", CloudCodeHybridProxy.AttemptOutcome.SUCCEEDED, r2.outcome);
                assertEq("inFlight=1 during SSE stream", 1, inFlightDuringUpstream.get());
                assertEq("beginCount=2 after stream success", 2, beginCount.get());
                assertEq("endCount=2 after stream success", 2, endCount.get());
                assertEq("inFlight=0 after stream success", 0, inFlight.get());

                // Case C: Load failure with hostile actualModelId (escapes JSON + balances guard)
                shouldLoadSucceed[0] = false;
                CloudCodeHybridProxy.ByokAttemptResult r3 = CloudCodeHybridProxy.executeByokAttempt(
                        null, localSpec, hostileModelId, "", new org.json.JSONObject(),
                        false, 60_000L,
                        new CloudCodeHybridProxy.CommitTrackingOutputStream(new java.io.ByteArrayOutputStream()),
                        null, null, null);
                assertEq("load failure returns 503", 503, r3.httpStatus);
                assertEq("load failure parses as valid JSON",
                        "Local model loader failed to load " + hostileModelId,
                        new org.json.JSONObject(r3.errorBody).getString("error"));
                assertEq("beginCount=3 after load failure", 3, beginCount.get());
                assertEq("endCount=3 after load failure", 3, endCount.get());
                assertEq("inFlight=0 after load failure", 0, inFlight.get());

                // Case D: Loader throws exception (still balances endRequest!)
                shouldLoaderThrow[0] = true;
                CloudCodeHybridProxy.ByokAttemptResult r4 = CloudCodeHybridProxy.executeByokAttempt(
                        null, localSpec, "qwen-text-only", "", new org.json.JSONObject(),
                        false, 60_000L,
                        new CloudCodeHybridProxy.CommitTrackingOutputStream(new java.io.ByteArrayOutputStream()),
                        null, null, null);
                assertEq("loader throw returns retryable", CloudCodeHybridProxy.AttemptOutcome.FAILOVER_RETRYABLE, r4.outcome);
                assertEq("beginCount=4 after loader throw", 4, beginCount.get());
                assertEq("endCount=4 after loader throw", 4, endCount.get());
                assertEq("inFlight=0 after loader throw", 0, inFlight.get());

                // Case E: Upstream HTTP 500 error (balances endRequest)
                shouldLoaderThrow[0] = false;
                shouldLoadSucceed[0] = true;
                serverMode.set(2);
                CloudCodeHybridProxy.ByokAttemptResult r5 = CloudCodeHybridProxy.executeByokAttempt(
                        null, localSpec, "qwen-text-only", "", new org.json.JSONObject()
                                .put("contents", new org.json.JSONArray().put(new org.json.JSONObject()
                                        .put("role", "user").put("parts", new org.json.JSONArray()
                                                .put(new org.json.JSONObject().put("text", "boom"))))),
                        false, 60_000L,
                        new CloudCodeHybridProxy.CommitTrackingOutputStream(new java.io.ByteArrayOutputStream()),
                        null, null, null);
                assertEq("upstream 500 status captured", 500, r5.httpStatus);
                assertEq("beginCount=5 after upstream 500", 5, beginCount.get());
                assertEq("endCount=5 after upstream 500", 5, endCount.get());
                assertEq("inFlight=0 after upstream 500", 0, inFlight.get());

                // Case F: AiModelManager.attemptOpenAiChat also guards managed local LLM requests
                serverMode.set(0);
                org.json.JSONObject oaiReq = new org.json.JSONObject()
                        .put("model", "qwen-text-only")
                        .put("messages", new org.json.JSONArray().put(new org.json.JSONObject()
                                .put("role", "user").put("content", "ping")));
                AiModelManager.AttemptResult r6 = AiModelManager.attemptOpenAiChat(
                        null, localSpec, oaiReq, 60_000L,
                        new CloudCodeHybridProxy.CommitTrackingOutputStream(new java.io.ByteArrayOutputStream()));
                assertEq("attemptOpenAiChat local succeeded", AiModelManager.AttemptOutcome.SUCCEEDED, r6.outcome);
                assertEq("beginCount=6 after attemptOpenAiChat", 6, beginCount.get());
                assertEq("endCount=6 after attemptOpenAiChat", 6, endCount.get());
                assertEq("inFlight=0 after attemptOpenAiChat", 0, inFlight.get());
            } finally {
                CloudCodeHybridProxy.setLocalModelLoader(null);
            }
        }
    }

    private static void testHardenedLoopbackUrlVisionAndContextClamping() throws Exception {
        assertEq("reject ftp://localhost", Boolean.FALSE,
                AiModelManager.isLoopbackBaseUrl("ftp://localhost/v1"));
        assertEq("reject invalid://localhost.evil.com", Boolean.FALSE,
                AiModelManager.isLoopbackBaseUrl("invalid://localhost.evil.com/v1"));
        assertEq("reject localhost.evil.com", Boolean.FALSE,
                AiModelManager.isLoopbackBaseUrl("http://localhost.evil.com/v1"));
        assertEq("reject crafted query loopback", Boolean.FALSE,
                AiModelManager.isLoopbackBaseUrl("foo://evil.com/://127.0.0.1"));
        assertEq("accept bare host:port loopback", Boolean.TRUE,
                AiModelManager.isLoopbackBaseUrl("127.0.0.1:8080/v1"));

        assertEq("vllm-llama-3-8b is not vision", Boolean.FALSE,
                AiModelManager.inferLoopbackVisionModel("vllm-llama-3-8b"));
        assertEq("gemma-3-1b-it is not vision", Boolean.FALSE,
                AiModelManager.inferLoopbackVisionModel("gemma-3-1b-it"));
        assertEq("gemma-3-4b-it is vision", Boolean.TRUE,
                AiModelManager.inferLoopbackVisionModel("gemma-3-4b-it"));
        assertEq("internvl2-8b is vision", Boolean.TRUE,
                AiModelManager.inferLoopbackVisionModel("internvl2-8b"));

        // Zero context_length falls through to max_context_length; loopback maxOutputTokens clamped <= maxTokens
        org.json.JSONArray arr = new org.json.JSONArray()
                .put(new org.json.JSONObject().put("id", "local-small").put("n_ctx", 4096L))
                .put(new org.json.JSONObject().put("id", "cloud-zero-ctx")
                        .put("context_length", 0L)
                        .put("max_context_length", 16384L)
                        .put("max_output_tokens", 32768L));
        org.json.JSONArray discoveredLocal = new org.json.JSONArray();
        AiModelManager.parseOpenAiOrAnthropicModelArray(arr, discoveredLocal, false, true, 0L);
        assertEq("loopback n_ctx=4096 maxTokens", 4096L, discoveredLocal.getJSONObject(0).getLong("maxTokens"));
        assertEq("loopback maxOutputTokens <= maxTokens", Boolean.TRUE,
                discoveredLocal.getJSONObject(0).getLong("maxOutputTokens") <= 4096L);
        assertEq("zero context_length falls through to max_context_length", 16384L,
                discoveredLocal.getJSONObject(1).getLong("maxTokens"));
        assertEq("maxOutputTokens clamped to effective maxTokens", 16384L,
                discoveredLocal.getJSONObject(1).getLong("maxOutputTokens"));

        org.json.JSONObject clampedCat = CloudCodeHybridProxy.buildCatalogModelEntry(
                "Small", "MODEL_PLACEHOLDER_M203", false, false, 4096L, 16384L, "Local", false);
        assertEq("catalog maxOutputTokens clamped <= maxTokens", 4096L, clampedCat.getLong("maxOutputTokens"));
    }

    /**
     * language_server computes MaxTokenLimit = contextWindow - 40000 and refuses to build the
     * cascade unless MaxTokenLimit <= contextWindow - MaxOutputTokens, i.e. the published
     * maxOutputTokens must stay <= 40000. A LiteLLM endpoint advertising 1048576/1048576 used to
     * produce the real failure:
     * "config.MaxTokenLimit (1008576) cannot exceed ... context window limit (1048576) minus ...
     *  MaxOutputTokens (1048576)".
     */
    private static void testCatalogMaxOutputTokensLanguageServerCap() throws Exception {
        // Case 1: pathological 1048576/1048576 (the real LiteLLM ai.appverse.id case).
        org.json.JSONObject huge = CloudCodeHybridProxy.buildCatalogModelEntry(
                "LiteLLM Huge", "MODEL_PLACEHOLDER_M210", true, true,
                1048576L, 1048576L, "API Key", false);
        assertEq("huge ctx maxTokens stays 1048576", 1048576L, huge.getLong("maxTokens"));
        assertEq("huge maxOutputTokens capped at 32768", 32768L, huge.getLong("maxOutputTokens"));
        assertEq("catalog apiProvider avoids 256k Gemini clamp",
                "API_PROVIDER_GOOGLE_EVERGREEN", huge.getString("apiProvider"));
        assertEq("catalog modelProvider stays Google",
                "MODEL_PROVIDER_GOOGLE", huge.getString("modelProvider"));
        assertEq("huge: MaxTokenLimit fits ctx - maxOutputTokens",
                Boolean.TRUE,
                1048576L - 40000L <= 1048576L - huge.getLong("maxOutputTokens"));

        // Case 2: sane values pass through untouched.
        org.json.JSONObject normal = CloudCodeHybridProxy.buildCatalogModelEntry(
                "Sane", "MODEL_PLACEHOLDER_M211", false, true, 8192L, 4096L, "API Key", false);
        assertEq("8192/4096 maxOutputTokens unchanged", 4096L, normal.getLong("maxOutputTokens"));
        assertEq("8192/4096 maxTokens unchanged", 8192L, normal.getLong("maxTokens"));
        assertEq("sane apiProvider is EVERGREEN",
                "API_PROVIDER_GOOGLE_EVERGREEN", normal.getString("apiProvider"));

        // Case 3: maxOutputTokens <= 0 falls back to 16384 (cap is a no-op at 16384).
        org.json.JSONObject zeroOut = CloudCodeHybridProxy.buildCatalogModelEntry(
                "ZeroOut", "MODEL_PLACEHOLDER_M212", false, true, 16384L, 0L, "API Key", false);
        assertEq("16384/0 falls back to 16384", 16384L, zeroOut.getLong("maxOutputTokens"));
        assertEq("16384/0 maxTokens unchanged", 16384L, zeroOut.getLong("maxTokens"));

        // Case 4: the synthetic Hybrid Orchestrator entry (maxTokens 1048576, maxOutputTokens 32768).
        org.json.JSONObject orch = CloudCodeHybridProxy.buildCatalogModelEntry(
                "Orchestrator",
                "MODEL_PLACEHOLDER_M" + AiProfileStore.BYOK_ORCHESTRATOR_SLOT,
                true, true, 1048576L, 32768L, "Hybrid", false);
        assertEq("orchestrator maxOutputTokens == 32768", 32768L, orch.getLong("maxOutputTokens"));
        assertEq("orchestrator maxTokens stays 1048576", 1048576L, orch.getLong("maxTokens"));
        assertEq("orchestrator apiProvider avoids 256k Gemini clamp",
                "API_PROVIDER_GOOGLE_EVERGREEN", orch.getString("apiProvider"));
        assertEq("orchestrator modelProvider stays Google",
                "MODEL_PROVIDER_GOOGLE", orch.getString("modelProvider"));

        // Case 4b: guard the production call site itself, so the 65536 regression cannot come back
        // even though the builder would clamp it anyway.
        java.nio.file.Path src = java.nio.file.Paths.get("app/src/main/java/com/agy/ai/CloudCodeHybridProxy.java");
        if (java.nio.file.Files.isRegularFile(src)) {
            String text = new String(java.nio.file.Files.readAllBytes(src), java.nio.charset.StandardCharsets.UTF_8);
            int idx = text.indexOf("gemini-pro-orchestrator-hybrid");
            String orchRegion = idx >= 0 ? text.substring(idx, Math.min(text.length(), idx + 700)) : "";
            assertEq("orchestrator call site publishes 32768L", Boolean.TRUE,
                    orchRegion.contains("32768L"));
        }

        // Case 5: discovered-profile path (AiModelManager.parseOpenAiOrAnthropicModelArray) must
        // publish the same cap so stored profiles never ask upstream for 1M output tokens.
        org.json.JSONArray arr = new org.json.JSONArray();
        arr.put(new org.json.JSONObject()
                .put("id", "litellm-1m")
                .put("max_input_tokens", 1048576L)
                .put("max_output_tokens", 1048576L));
        arr.put(new org.json.JSONObject()
                .put("id", "small-out")
                .put("context_length", 8192L)
                .put("max_output_tokens", 4096L));
        org.json.JSONArray discovered = new org.json.JSONArray();
        AiModelManager.parseOpenAiOrAnthropicModelArray(arr, discovered, false, false, 0L);
        assertEq("profile 1M maxTokens stays 1048576", 1048576L,
                discovered.getJSONObject(0).getLong("maxTokens"));
        assertEq("profile 1M maxOutputTokens capped at 32768", 32768L,
                discovered.getJSONObject(0).getLong("maxOutputTokens"));
        assertEq("profile 8192/4096 maxOutputTokens unchanged", 4096L,
                discovered.getJSONObject(1).getLong("maxOutputTokens"));
    }

    /**
     * Guards {@link AiModelManager#capPublishedMaxOutputTokens(long, long)}, the single helper now
     * used by every secondary publisher (gateway settings.json model list, Gemini /v1beta/models
     * discovery, buildLocalGenAiModelsListJson, built-in provider templates).
     */
    private static void testCapPublishedMaxOutputTokensHelper() throws Exception {
        assertEq("cap 1M/1M -> 32768", 32768L,
                AiModelManager.capPublishedMaxOutputTokens(1048576L, 1048576L));
        assertEq("cap 65536/1048576 -> 32768 (2.5 Pro outputTokenLimit)", 32768L,
                AiModelManager.capPublishedMaxOutputTokens(65536L, 1048576L));
        assertEq("cap 100000/200000 -> 32768 (o4-mini template)", 32768L,
                AiModelManager.capPublishedMaxOutputTokens(100000L, 200000L));
        assertEq("cap 100000/1048576 -> 32768", 32768L,
                AiModelManager.capPublishedMaxOutputTokens(100000L, 1048576L));
        assertEq("cap 0/8192 -> 8192 (16384 fallback clamped by maxTokens)", 8192L,
                AiModelManager.capPublishedMaxOutputTokens(0L, 8192L));
        assertEq("cap 4096/8192 unchanged", 4096L,
                AiModelManager.capPublishedMaxOutputTokens(4096L, 8192L));
        assertEq("cap 16384/16384 unchanged", 16384L,
                AiModelManager.capPublishedMaxOutputTokens(16384L, 16384L));
        assertEq("cap <=0 falls back to 16384", 16384L,
                AiModelManager.capPublishedMaxOutputTokens(0L, 1048576L));
        assertEq("cap never exceeds small maxTokens", 4096L,
                AiModelManager.capPublishedMaxOutputTokens(1048576L, 4096L));
        assertEq("cap <=0 maxTokens falls back to 128000 floor", 32768L,
                AiModelManager.capPublishedMaxOutputTokens(1048576L, 0L));

        // Every secondary publisher must route through the helper (settings.json / gateway model
        // list, Gemini discovery, buildLocalGenAiModelsListJson, built-in templates).
        java.nio.file.Path mmSrc = java.nio.file.Paths.get("app/src/main/java/com/agy/ai/AiModelManager.java");
        if (java.nio.file.Files.isRegularFile(mmSrc)) {
            String text = new String(java.nio.file.Files.readAllBytes(mmSrc), java.nio.charset.StandardCharsets.UTF_8);
            assertEq("helper defined", Boolean.TRUE, text.contains("capPublishedMaxOutputTokens(long maxOutputTokens, long maxTokens)"));
            assertEq("gateway entry uses helper", Boolean.TRUE,
                    text.contains("entry.put(\"maxOutputTokens\", capPublishedMaxOutputTokens("));
            assertEq("gemini discovery uses helper", Boolean.TRUE,
                    text.contains("mObj.put(\"maxOutputTokens\", capPublishedMaxOutputTokens("));
            assertEq("genai list uses helper", Boolean.TRUE,
                    text.contains("item.put(\"outputTokenLimit\", capPublishedMaxOutputTokens("));
            assertEq("makeModel template uses helper", Boolean.TRUE,
                    text.contains("m.put(\"maxOutputTokens\", capPublishedMaxOutputTokens("));
            assertEq("no raw outputTokenLimit publish left", Boolean.FALSE,
                    text.contains("mObj.put(\"maxOutputTokens\", item.optLong(\"outputTokenLimit\""));
        }
    }

    private static void testPostEnsureLoadedContextRefreshAndAdaptive400Retry() throws Exception {
        final java.util.concurrent.atomic.AtomicInteger liveCtx = new java.util.concurrent.atomic.AtomicInteger(0);
        final java.util.List<String> capturedBodies = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        final java.util.concurrent.atomic.AtomicInteger requestCounter = new java.util.concurrent.atomic.AtomicInteger(0);
        final java.util.concurrent.atomic.AtomicBoolean return400First = new java.util.concurrent.atomic.AtomicBoolean(false);

        try (java.net.ServerSocket ss = new java.net.ServerSocket(0, 16, java.net.InetAddress.getByName("127.0.0.1"))) {
            final int port = ss.getLocalPort();
            Thread server = new Thread(() -> {
                for (int handled = 0; handled < 5; handled++) {
                    try (java.net.Socket s = ss.accept()) {
                        s.setSoTimeout(3000);
                        java.io.BufferedInputStream in = new java.io.BufferedInputStream(s.getInputStream());
                        int contentLen = 0;
                        StringBuilder hdrs = new StringBuilder();
                        int prev = -1, b;
                        while ((b = in.read()) != -1) {
                            hdrs.append((char) b);
                            if (hdrs.length() >= 4 && hdrs.substring(hdrs.length() - 4).equals("\r\n\r\n")) {
                                break;
                            }
                            prev = b;
                        }
                        for (String line : hdrs.toString().split("\r\n")) {
                            if (line.toLowerCase(java.util.Locale.US).startsWith("content-length:")) {
                                contentLen = Integer.parseInt(line.substring(15).trim());
                            }
                        }
                        byte[] bodyBytes = new byte[contentLen];
                        int read = 0;
                        while (read < contentLen) {
                            int n = in.read(bodyBytes, read, contentLen - read);
                            if (n < 0) break;
                            read += n;
                        }
                        capturedBodies.add(new String(bodyBytes, java.nio.charset.StandardCharsets.UTF_8));
                        int reqNum = requestCounter.incrementAndGet();
                        java.io.OutputStream out = s.getOutputStream();
                        if (return400First.getAndSet(false)) {
                            String err = "{\"error\":{\"code\":400,\"type\":\"exceed_context_size_error\","
                                    + "\"message\":\"request (5400 tokens) exceeds the available context size (4096 tokens)\","
                                    + "\"n_prompt_tokens\":5400,\"n_ctx\":4096}}";
                            byte[] eb = err.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                            out.write(("HTTP/1.1 400 Bad Request\r\nContent-Type: application/json\r\nContent-Length: "
                                    + eb.length + "\r\nConnection: close\r\n\r\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
                            out.write(eb);
                        } else {
                            String ok = "{\"id\":\"chat-" + reqNum + "\",\"choices\":[{\"index\":0,"
                                    + "\"message\":{\"role\":\"assistant\",\"content\":\"ok-" + reqNum + "\"},"
                                    + "\"finish_reason\":\"stop\"}]}";
                            byte[] ob = ok.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                            out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: "
                                    + ob.length + "\r\nConnection: close\r\n\r\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
                            out.write(ob);
                        }
                        out.flush();
                    } catch (Exception ignored) {
                        break;
                    }
                }
            });
            server.setDaemon(true);
            server.start();

            CloudCodeHybridProxy.setLocalModelLoader(new CloudCodeHybridProxy.LocalModelLoader() {
                @Override
                public boolean ensureLoaded(android.content.Context context, String modelId, int timeoutMs) {
                    // Simulate ensureLoaded discovering actual llama-server /props n_ctx = 4096 (smaller than stale 16384)
                    liveCtx.set(4096);
                    return true;
                }

                @Override
                public int getEffectiveContextTokens(String modelId) {
                    return liveCtx.get();
                }
            });

            try {
                // Intentionally omit managedLocalLlm & compactLocalPrompt to verify defense-in-depth for local-huggingface!
                org.json.JSONObject staleRawProfile = new org.json.JSONObject()
                        .put("id", "local-huggingface")
                        .put("name", "Local HF")
                        .put("providerId", "custom")
                        .put("baseUrl", "http://127.0.0.1:" + port + "/v1")
                        .put("wireProtocol", "openai")
                        .put("enabled", true)
                        .put("models", new org.json.JSONArray().put(new org.json.JSONObject()
                                .put("modelId", "qwen3-1.7b")
                                .put("enabled", true)
                                .put("maxTokens", 16384L)));
                AiProfileStore.ProfileSpec staleSpec = new AiProfileStore.ProfileSpec(
                        "local-huggingface", "Local HF", "custom", "",
                        "http://127.0.0.1:" + port + "/v1", "openai", true, 0, false,
                        java.util.Collections.singletonList("qwen3-1.7b"),
                        java.util.Collections.singletonList("qwen3-1.7b"),
                        java.util.Collections.<String>emptyList(),
                        staleRawProfile);

                StringBuilder hugePrompt = new StringBuilder();
                for (int i = 0; i < 400; i++) {
                    hugePrompt.append("Large workspace context line ").append(i).append(" lorem ipsum dolor sit amet.\n");
                }
                org.json.JSONObject geminiReq = new org.json.JSONObject()
                        .put("systemInstruction", new org.json.JSONObject().put("parts", new org.json.JSONArray()
                                .put(new org.json.JSONObject().put("text", "<identity>Local</identity><skills>" + hugePrompt + "</skills>"))))
                        .put("generationConfig", new org.json.JSONObject().put("maxOutputTokens", 8192))
                        .put("contents", new org.json.JSONArray()
                                .put(new org.json.JSONObject().put("role", "user").put("parts", new org.json.JSONArray()
                                        .put(new org.json.JSONObject().put("text", "Old turn " + hugePrompt))))
                                .put(new org.json.JSONObject().put("role", "model").put("parts", new org.json.JSONArray()
                                        .put(new org.json.JSONObject().put("text", "Old reply " + hugePrompt))))
                                .put(new org.json.JSONObject().put("role", "user").put("parts", new org.json.JSONArray()
                                        .put(new org.json.JSONObject().put("text", "Latest local ping")))));

                // Case 1: Post-ensureLoaded live 4096 context used instead of stale 16384!
                java.io.ByteArrayOutputStream out1 = new java.io.ByteArrayOutputStream();
                CloudCodeHybridProxy.ByokAttemptResult r1 = CloudCodeHybridProxy.executeByokAttempt(
                        null, staleSpec, "qwen3-1.7b", "", geminiReq, false, 60_000L,
                        new CloudCodeHybridProxy.CommitTrackingOutputStream(out1), null, null, null);
                assertEq("post-ensureLoaded live ctx attempt succeeded",
                        CloudCodeHybridProxy.AttemptOutcome.SUCCEEDED, r1.outcome);
                org.json.JSONObject sent1 = new org.json.JSONObject(capturedBodies.get(0));
                assertEq("max_tokens clamped below live 4096 (not stale 16384)", Boolean.TRUE,
                        sent1.getInt("max_tokens") < 4096);
                assertEq("skills stripped by defense-in-depth local-huggingface compaction", Boolean.FALSE,
                        capturedBodies.get(0).contains("<skills>"));

                // Case 2: Adaptive single retry on HTTP 400 exceed_context_size_error
                return400First.set(true);
                int beforeCount = capturedBodies.size();
                java.io.ByteArrayOutputStream out2 = new java.io.ByteArrayOutputStream();
                CloudCodeHybridProxy.ByokAttemptResult r2 = CloudCodeHybridProxy.executeByokAttempt(
                        null, staleSpec, "qwen3-1.7b", "", geminiReq, false, 60_000L,
                        new CloudCodeHybridProxy.CommitTrackingOutputStream(out2), null, null, null);
                assertEq("adaptive retry after HTTP 400 context overflow succeeded",
                        CloudCodeHybridProxy.AttemptOutcome.SUCCEEDED, r2.outcome);
                assertEq("exactly 2 HTTP requests sent (1 failed 400 + 1 tighter retry)",
                        beforeCount + 2, capturedBodies.size());
                org.json.JSONObject retrySent = new org.json.JSONObject(capturedBodies.get(capturedBodies.size() - 1));
                assertEq("retry request compacted tighter than 4096 ctx", Boolean.TRUE,
                        retrySent.getInt("max_tokens") < 3200);

                // Case 3: Pure BYOK AiModelManager.attemptOpenAiChat runs 3-arg Stage C + adaptive HTTP 400 retry
                return400First.set(true);
                int beforePure = capturedBodies.size();
                org.json.JSONObject pureReq = new org.json.JSONObject()
                        .put("model", "qwen3-1.7b")
                        .put("max_tokens", 8192)
                        .put("messages", new org.json.JSONArray()
                                .put(new org.json.JSONObject().put("role", "system")
                                        .put("content", "<identity>Pure</identity><skills>" + hugePrompt + "</skills>"))
                                .put(new org.json.JSONObject().put("role", "user").put("content", "Old " + hugePrompt))
                                .put(new org.json.JSONObject().put("role", "assistant").put("content", "Reply " + hugePrompt))
                                .put(new org.json.JSONObject().put("role", "user").put("content", "Final pure ping")));
                AiModelManager.AttemptResult rPure = AiModelManager.attemptOpenAiChat(
                        null, staleSpec, pureReq, 60_000L,
                        new CloudCodeHybridProxy.CommitTrackingOutputStream(new java.io.ByteArrayOutputStream()));
                assertEq("Pure BYOK local-huggingface adaptive retry succeeded",
                        AiModelManager.AttemptOutcome.SUCCEEDED, rPure.outcome);
                assertEq("Pure BYOK sent 2 requests (400 + tightened retry)",
                        beforePure + 2, capturedBodies.size());
                assertEq("Pure BYOK ran Stage C compaction (stripped skills + trimmed old turn)",
                        Boolean.FALSE, capturedBodies.get(beforePure).contains("<skills>"));
            } finally {
                CloudCodeHybridProxy.setLocalModelLoader(null);
            }
        }
    }

    private static void testCountTokensBase64StripAndLocalCompactedScaling() throws Exception {
        StringBuilder b64 = new StringBuilder(220_000);
        for (int i = 0; i < 220_000; i++) {
            b64.append('A');
        }
        StringBuilder hugeSkills = new StringBuilder();
        for (int i = 0; i < 600; i++) {
            hugeSkills.append("Skill ").append(i).append(": detailed description text here.\n");
        }
        org.json.JSONObject req = new org.json.JSONObject()
                .put("model", "agy-byok::local-huggingface::qwen3-1.7b")
                .put("request", new org.json.JSONObject()
                        .put("systemInstruction", new org.json.JSONObject().put("parts", new org.json.JSONArray()
                                .put(new org.json.JSONObject().put("text", "<identity>Hi</identity><skills>" + hugeSkills + "</skills>"))))
                        .put("tools", new org.json.JSONArray().put(new org.json.JSONObject()
                                .put("functionDeclarations", new org.json.JSONArray()
                                        .put(new org.json.JSONObject().put("name", "big_tool").put("description", hugeSkills.toString())))))
                        .put("contents", new org.json.JSONArray().put(new org.json.JSONObject()
                                .put("role", "user")
                                .put("parts", new org.json.JSONArray()
                                        .put(new org.json.JSONObject().put("text", "Describe this screenshot"))
                                        .put(new org.json.JSONObject().put("inlineData", new org.json.JSONObject()
                                                .put("mimeType", "image/png")
                                                .put("data", b64.toString())))))));

        int localCount = CloudCodeHybridProxy.estimateByokCountTokens(
                null, "agy-byok::local-huggingface::qwen3-1.7b", req);
        assertEq("local countTokens strips base64 and scales compacted schemas (< 8192): " + localCount,
                Boolean.TRUE, localCount > 250 && localCount < 6000);

        int cloudCount = CloudCodeHybridProxy.estimateByokCountTokens(
                null, "agy-byok::cloud-1::gpt-4.1", req);
        assertEq("cloud countTokens ignores 220KB base64 (far below 55000): " + cloudCount,
                Boolean.TRUE, cloudCount > 250 && cloudCount < 25000);
    }

    private static void testPureByokCatalogFloorAndCapabilitiesSyncGuard() throws Exception {
        // 1. appendProfileModels applies 131072 catalog floor for local-huggingface even if flags stripped
        org.json.JSONObject rawProf = new org.json.JSONObject()
                .put("id", "local-huggingface")
                .put("name", "Local HF")
                .put("providerId", "custom")
                .put("baseUrl", "http://127.0.0.1:45172/v1")
                .put("wireProtocol", "openai")
                .put("enabled", true)
                .put("models", new org.json.JSONArray().put(new org.json.JSONObject()
                        .put("modelId", "qwen3-1.7b")
                        .put("displayName", "Qwen3 1.7B")
                        .put("enabled", true)
                        .put("maxTokens", 8192L)));
        AiProfileStore.ProfileSpec spec = new AiProfileStore.ProfileSpec(
                "local-huggingface", "Local HF", "custom", "",
                "http://127.0.0.1:45172/v1", "openai", true, 0, false,
                java.util.Collections.singletonList("qwen3-1.7b"),
                java.util.Collections.singletonList("qwen3-1.7b"),
                java.util.Collections.<String>emptyList(),
                rawProf);
        org.json.JSONArray modelList = new org.json.JSONArray();
        AiModelManager.appendProfileModels(modelList, spec, true);
        assertEq("appendProfileModels emitted 1 model", 1, modelList.length());
        assertEq("appendProfileModels floors local-huggingface maxTokens to 131072",
                131072L, modelList.getJSONObject(0).getLong("maxTokens"));

        // 2. applyCapabilitiesToModelsArray NEVER overwrites managed local maxTokens with n_ctx_train
        org.json.JSONArray profModels = new org.json.JSONArray().put(new org.json.JSONObject()
                .put("modelId", "qwen3-1.7b")
                .put("maxTokens", 8192L));
        org.json.JSONArray discoveredTrain = new org.json.JSONArray();
        AiModelManager.parseOpenAiOrAnthropicModelArray(
                new org.json.JSONArray().put(new org.json.JSONObject()
                        .put("id", "qwen3-1.7b")
                        .put("meta", new org.json.JSONObject().put("n_ctx_train", 32768L))),
                discoveredTrain, false, true, 0L);
        java.util.Map<String, org.json.JSONObject> byIdTrain = new java.util.HashMap<>();
        byIdTrain.put("qwen3-1.7b", discoveredTrain.getJSONObject(0));
        AiModelManager.applyCapabilitiesToModelsArray(profModels, byIdTrain, true);
        assertEq("managed local maxTokens NOT overwritten by meta.n_ctx_train",
                8192L, profModels.getJSONObject(0).getLong("maxTokens"));

        // 3. Live /props n_ctx IS trusted for managed local models
        org.json.JSONArray discoveredLive = new org.json.JSONArray();
        AiModelManager.parseOpenAiOrAnthropicModelArray(
                new org.json.JSONArray().put(new org.json.JSONObject()
                        .put("id", "qwen3-1.7b")
                        .put("meta", new org.json.JSONObject().put("n_ctx_train", 32768L))),
                discoveredLive, false, true, 6144L);
        java.util.Map<String, org.json.JSONObject> byIdLive = new java.util.HashMap<>();
        byIdLive.put("qwen3-1.7b", discoveredLive.getJSONObject(0));
        AiModelManager.applyCapabilitiesToModelsArray(profModels, byIdLive, true);
        assertEq("managed local maxTokens updated from live /props n_ctx",
                6144L, profModels.getJSONObject(0).getLong("maxTokens"));
    }

    private static void testBoundedGatewayExecutor() {
        java.util.concurrent.ThreadPoolExecutor pool = com.agy.gateway.SystemGatewayServer.createBoundedExecutor();
        try {
            assertEq("gateway executor maxPoolSize bounded <= 32", Boolean.TRUE, pool.getMaximumPoolSize() <= 32);
            assertEq("gateway executor corePoolSize >= 1", Boolean.TRUE, pool.getCorePoolSize() >= 1);
            assertEq("gateway executor queue bounded", Boolean.TRUE, pool.getQueue().remainingCapacity() <= 64);
        } finally {
            pool.shutdownNow();
        }
    }

    public static void main(String[] args) throws Exception {
        testByokModelKeys();
        testSchemaTypeNormalization();
        testAuthorizationHeaderPreservation();
        testProxyEpochAndProjectHelpers();
        testExtractedWebBundleCheck();
        testOpenAiFunctionResponseUnderModelRole();
        testStreamingTimeoutAndKeepAliveHelpers();
        testChunkedStreamCleanAndMidStreamAbort();
        testPureByokAndTranslatorChunkedFramingAndMetrics();
        testPostSetCloudCodeUrlCertificatePinning();
        testPreHeaderRetryAndCancelWatcher();
        testDirectCloudCodeBypassGate();
        testRuntimeCloudCodeUrlTransitions();
        testSerializedTransitionAndRestartFallback();
        testStrictOAuthPassthroughContract();
        testGunzipDecompressionBombCapAndHttp413();
        testStrictOAuthOrchestratorStateIsolation();
        testCatalogExhaustedOrchestratorQuota();
        testLocalModelCatalogEntryAndThinkingBudget();
        testLoopbackContextDetectionAndModelParsing();
        testLocalModelLoaderHook();
        testLocalModelLoaderRequestGuardAndErrorJsonEscaping();
        testHardenedLoopbackUrlVisionAndContextClamping();
        testPostEnsureLoadedContextRefreshAndAdaptive400Retry();
        testCountTokensBase64StripAndLocalCompactedScaling();
        testPureByokCatalogFloorAndCapabilitiesSyncGuard();
        testCatalogMaxOutputTokensLanguageServerCap();
        testCapPublishedMaxOutputTokensHelper();
        testBoundedGatewayExecutor();
        System.out.println("HybridProxyTest: " + passed + " assertions passed.");
    }
}
