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
    }

    public static void main(String[] args) throws Exception {
        testByokModelKeys();
        testSchemaTypeNormalization();
        testAuthorizationHeaderPreservation();
        testProxyEpochAndProjectHelpers();
        System.out.println("HybridProxyTest: " + passed + " assertions passed.");
    }
}
