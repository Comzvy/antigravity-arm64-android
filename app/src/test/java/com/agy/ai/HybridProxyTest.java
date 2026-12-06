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
            int androidSdk = 0;
            try {
                androidSdk = android.os.Build.VERSION.SDK_INT;
            } catch (Throwable ignored) {
            }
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
            } else {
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
        // 1. Restart fallback decision when Direct <-> Proxy transition fails
        assertEq("succeeded Direct->Proxy does not restart",
                Boolean.FALSE,
                CloudCodeHybridProxy.shouldRestartCoreAfterFailedTransition(true, true, false));
        assertEq("failed Direct->Proxy MUST restart core",
                Boolean.TRUE,
                CloudCodeHybridProxy.shouldRestartCoreAfterFailedTransition(false, true, false));
        assertEq("failed Proxy->Direct MUST restart core",
                Boolean.TRUE,
                CloudCodeHybridProxy.shouldRestartCoreAfterFailedTransition(false, false, true));
        assertEq("failed Proxy->Proxy (already proxied) does not force restart",
                Boolean.FALSE,
                CloudCodeHybridProxy.shouldRestartCoreAfterFailedTransition(false, true, true));
        assertEq("failed Direct->Direct does not restart",
                Boolean.FALSE,
                CloudCodeHybridProxy.shouldRestartCoreAfterFailedTransition(false, false, false));

        String prevUrl = com.agy.core.CoreRuntimeState.serverUrl;
        int prevGen = com.agy.core.CoreRuntimeState.readyGeneration;
        try {
            com.agy.core.CoreRuntimeState.serverUrl = "https://127.0.0.1:45157";
            com.agy.core.CoreRuntimeState.readyGeneration = 5;
            CloudCodeHybridProxy.clearSwitchedAccountOverride();

            // 2. Failed POST must leave coreRoutedThroughProxy=false
            boolean failOk = CloudCodeHybridProxy.applyRuntimeCloudCodeTransition(
                    true, 45160, 5, new CloudCodeHybridProxy.CloudCodeUrlPoster() {
                        @Override
                        public boolean post(String url) {
                            return false;
                        }
                    });
            assertEq("failed poster returns false", Boolean.FALSE, failOk);
            assertEq("failed POST keeps coreRoutedThroughProxy=false",
                    Boolean.FALSE, CloudCodeHybridProxy.isCoreRoutedThroughProxy());

            // 3. Stale POST completing after core restart (readyGeneration bumped) must NOT clobber state
            boolean staleOk = CloudCodeHybridProxy.applyRuntimeCloudCodeTransition(
                    true, 45160, 5, new CloudCodeHybridProxy.CloudCodeUrlPoster() {
                        @Override
                        public boolean post(String url) {
                            com.agy.core.CoreRuntimeState.readyGeneration = 6;
                            return true;
                        }
                    });
            assertEq("stale generation returns false", Boolean.FALSE, staleOk);
            assertEq("stale POST does not clobber coreRoutedThroughProxy",
                    Boolean.FALSE, CloudCodeHybridProxy.isCoreRoutedThroughProxy());

            // 4. Concurrent transitions execute strictly serially under CLOUD_CODE_URL_LOCK
            com.agy.core.CoreRuntimeState.readyGeneration = 7;
            final java.util.concurrent.atomic.AtomicInteger inFlight =
                    new java.util.concurrent.atomic.AtomicInteger(0);
            final java.util.concurrent.atomic.AtomicInteger maxConcurrent =
                    new java.util.concurrent.atomic.AtomicInteger(0);
            final java.util.concurrent.atomic.AtomicReference<String> lastPostedUrl =
                    new java.util.concurrent.atomic.AtomicReference<>("");
            final CloudCodeHybridProxy.CloudCodeUrlPoster slowPoster =
                    new CloudCodeHybridProxy.CloudCodeUrlPoster() {
                        @Override
                        public boolean post(String url) {
                            int cur = inFlight.incrementAndGet();
                            if (cur > maxConcurrent.get()) {
                                maxConcurrent.set(cur);
                            }
                            try {
                                Thread.sleep(40);
                            } catch (InterruptedException ignored) {
                            }
                            lastPostedUrl.set(url);
                            inFlight.decrementAndGet();
                            return true;
                        }
                    };
            Thread t1 = new Thread(new Runnable() {
                @Override
                public void run() {
                    CloudCodeHybridProxy.applyRuntimeCloudCodeTransition(true, 45160, 7, slowPoster);
                }
            });
            Thread t2 = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        Thread.sleep(10);
                    } catch (InterruptedException ignored) {
                    }
                    CloudCodeHybridProxy.applyRuntimeCloudCodeTransition(false, 45160, 7, slowPoster);
                }
            });
            t1.start();
            t2.start();
            t1.join(3000);
            t2.join(3000);
            assertEq("concurrent SetCloudCodeURL strictly serialized", 1, maxConcurrent.get());
            boolean lastWasProxy = lastPostedUrl.get().contains("/cloudcode/");
            assertEq("coreRoutedThroughProxy matches last posted endpoint",
                    lastWasProxy, CloudCodeHybridProxy.isCoreRoutedThroughProxy());
        } finally {
            com.agy.core.CoreRuntimeState.serverUrl = prevUrl;
            com.agy.core.CoreRuntimeState.readyGeneration = prevGen;
            CloudCodeHybridProxy.clearSwitchedAccountOverride();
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
        testPreHeaderRetryAndCancelWatcher();
        testDirectCloudCodeBypassGate();
        testRuntimeCloudCodeUrlTransitions();
        testSerializedTransitionAndRestartFallback();
        System.out.println("HybridProxyTest: " + passed + " assertions passed.");
    }
}
