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

        assertEq("rewrite bare project ID",
                "{\"project\":\"proj-new\",\"model\":\"gemini-2.5-pro\"}",
                CloudCodeHybridProxy.maybeRewriteProjectInJson(
                        "{\"project\":\"proj-old\",\"model\":\"gemini-2.5-pro\"}",
                        "proj-new",
                        "/v1internal:generateContent"));
        assertEq("preserve projects/ prefix",
                "{\"project\":\"projects/proj-new\"}",
                CloudCodeHybridProxy.maybeRewriteProjectInJson(
                        "{\"project\":\"projects/proj-old\"}",
                        "proj-new",
                        "/v1internal:generateContent"));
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

    public static void main(String[] args) throws Exception {
        testByokModelKeys();
        testSchemaTypeNormalization();
        testAuthorizationHeaderPreservation();
        testProxyEpochAndProjectHelpers();
        testExtractedWebBundleCheck();
        testOpenAiFunctionResponseUnderModelRole();
        System.out.println("HybridProxyTest: " + passed + " assertions passed.");
    }
}
