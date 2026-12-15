package com.agy.ai;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Pure-JVM tests for Pure BYOK gateway authentication environment wiring and
 * local model-list responses served by SystemGatewayServer.
 */
public final class GatewayAuthEnvTest {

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
            throw new AssertionError(label + ": expected <" + needle + "> in <" + haystack + ">");
        }
        passed++;
    }

    private static JSONObject makeModel(String modelId, boolean enabled,
                                        long maxTokens, long maxOutputTokens) throws Exception {
        JSONObject m = new JSONObject();
        m.put("modelId", modelId);
        m.put("displayName", modelId);
        m.put("enabled", enabled);
        m.put("maxTokens", maxTokens);
        m.put("maxOutputTokens", maxOutputTokens);
        m.put("supportsThinking", false);
        return m;
    }

    private static JSONObject makeProfile(String id, String providerId, String name,
                                          String apiKey, String baseUrl, String wireProtocol,
                                          boolean enabled, int priority,
                                          JSONObject... models) throws Exception {
        JSONObject p = new JSONObject();
        p.put("id", id);
        p.put("providerId", providerId);
        p.put("name", name);
        p.put("apiKey", apiKey);
        p.put("baseUrl", baseUrl);
        p.put("wireProtocol", wireProtocol);
        p.put("enabled", enabled);
        p.put("priority", priority);
        JSONArray mArr = new JSONArray();
        for (JSONObject m : models) {
            mArr.put(m);
        }
        p.put("models", mArr);
        return p;
    }

    private static JSONObject makeConfig(boolean enabled, boolean multiMode,
                                         boolean autoFailover, String activeProfileId,
                                         JSONObject... profiles) throws Exception {
        JSONObject cfg = new JSONObject();
        cfg.put("enabled", enabled);
        cfg.put("multiProviderMode", multiMode);
        cfg.put("autoFailover", autoFailover);
        cfg.put("activeProfileId", activeProfileId);
        cfg.put("activeProvider", multiMode ? "multi" : "custom");
        JSONArray pArr = new JSONArray();
        for (JSONObject p : profiles) {
            pArr.put(p);
        }
        cfg.put("profiles", pArr);
        return cfg;
    }

    private static void testReadPublishedGatewayToken() throws Exception {
        File tmp = Files.createTempDirectory("agy-gw-token-test-").toFile();
        try {
            assertEq("null filesDir -> null", null, AiModelManager.readPublishedGatewayToken(null));
            assertEq("missing token file -> null", null,
                    AiModelManager.readPublishedGatewayToken(tmp));

            File logs = new File(tmp, "logs");
            assertTrue("mkdir logs", logs.mkdirs());
            File tokenFile = new File(logs, "gateway.token");

            Files.write(tokenFile.toPath(), "  token-one-123 \n".getBytes(StandardCharsets.UTF_8));
            assertEq("trims token file", "token-one-123",
                    AiModelManager.readPublishedGatewayToken(tmp));

            // Fresh read on every call (gateway/core restart rotates the token).
            Files.write(tokenFile.toPath(), "token-two-456\n".getBytes(StandardCharsets.UTF_8));
            assertEq("reads fresh token after overwrite", "token-two-456",
                    AiModelManager.readPublishedGatewayToken(tmp));

            Files.write(tokenFile.toPath(), "   \n".getBytes(StandardCharsets.UTF_8));
            assertEq("whitespace-only token -> null", null,
                    AiModelManager.readPublishedGatewayToken(tmp));

            byte[] oversized = new byte[4097];
            for (int i = 0; i < oversized.length; i++) {
                oversized[i] = (byte) 'a';
            }
            Files.write(tokenFile.toPath(), oversized);
            assertEq("oversized token file -> null", null,
                    AiModelManager.readPublishedGatewayToken(tmp));
        } finally {
            deleteRecursive(tmp);
        }
    }

    private static void testGatewayAuthHeadersFormat() throws Exception {
        String token = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        String json = AiModelManager.buildGatewayAuthHeadersJson(token);
        assertTrue("header json built", json != null && !json.isEmpty());
        JSONObject parsed = new JSONObject(json);
        assertEq("single X-Agy-Gateway-Token header", 1, parsed.length());
        assertEq("token header value", token, parsed.optString("X-Agy-Gateway-Token", ""));
        assertFalse("header json has no Authorization", parsed.has("Authorization"));

        assertEq("null token -> null headers", null, AiModelManager.buildGatewayAuthHeadersJson(null));
        assertEq("empty token -> null headers", null, AiModelManager.buildGatewayAuthHeadersJson("   "));
        assertEq("CR token rejected", null, AiModelManager.buildGatewayAuthHeadersJson("abc\rdef"));
        assertEq("LF token rejected", null, AiModelManager.buildGatewayAuthHeadersJson("abc\ndef"));
        assertEq("space token rejected", null, AiModelManager.buildGatewayAuthHeadersJson("abc def"));

        Map<String, String> env = new LinkedHashMap<>();
        env.put("AGY_LLM_GATEWAY_HEADERS", "stale");
        AiModelManager.applyGatewayAuthHeaders(env, token);
        assertEq("headers set to auth json", json, env.get("AGY_LLM_GATEWAY_HEADERS"));

        // Missing/unreadable token must not leave stale headers in the child environment.
        AiModelManager.applyGatewayAuthHeaders(env, null);
        assertFalse("stale headers removed for null token", env.containsKey("AGY_LLM_GATEWAY_HEADERS"));

        env.put("AGY_LLM_GATEWAY_HEADERS", "stale");
        AiModelManager.applyGatewayAuthHeaders(env, "");
        assertFalse("stale headers removed for empty token", env.containsKey("AGY_LLM_GATEWAY_HEADERS"));
    }

    private static Map<String, String> envWithStaleGatewayVars() {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("AGY_LLM_GATEWAY_URL", "stale-url");
        env.put("AGY_LLM_GATEWAY_WIRE_PROTOCOL", "stale-proto");
        env.put("AGY_LLM_GATEWAY_API_KEY", "stale-key");
        env.put("AGY_LLM_GATEWAY_HEADERS", "stale-headers");
        env.put("AGY_LLM_GATEWAY_MODELS", "stale-models");
        env.put("AGY_LLM_GATEWAY_EXTRA_MODELS", "stale-extra-models");
        env.put("AGY_LLM_GATEWAY_TIER_PRO", "stale-tier-pro");
        env.put("AGY_LLM_GATEWAY_TIER_FLASH", "stale-tier-flash");
        env.put("AGY_LLM_GATEWAY_TIER_FLASH_LITE", "stale-tier-flash-lite");
        env.put("GEMINI_API_KEY", "stale-gemini");
        env.put("CLOUD_CODE_URL", "stale-cloudcode");
        return env;
    }

    private static void testPureByokEnvironmentBranches() throws Exception {
        String token = "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210";
        JSONObject expectedHeaders = new JSONObject();
        expectedHeaders.put("X-Agy-Gateway-Token", token);
        String expectedHeadersJson = expectedHeaders.toString();
        int port = 45678;

        JSONObject openAiProfile = makeProfile("p1", "openai", "OpenAI Test", "sk-test",
                "https://api.openai.com/v1", "openai", true, 0,
                makeModel("gpt-4.1", true, 128000L, 16384L));

        // 1. Pure BYOK setup branch (no usable profile yet).
        JSONObject setupCfg = makeConfig(false, false, true, "", openAiProfile);
        Map<String, String> setupEnv = envWithStaleGatewayVars();
        AiModelManager.applyEnvironmentState(setupCfg, false, port, token, false, setupEnv);
        assertEq("setup URL", "http://127.0.0.1:" + port + "/v1", setupEnv.get("AGY_LLM_GATEWAY_URL"));
        assertEq("setup wire protocol", "openai", setupEnv.get("AGY_LLM_GATEWAY_WIRE_PROTOCOL"));
        assertEq("setup API key", "agy-local-byok-setup", setupEnv.get("AGY_LLM_GATEWAY_API_KEY"));
        assertEq("setup gateway auth headers", expectedHeadersJson,
                setupEnv.get("AGY_LLM_GATEWAY_HEADERS"));
        assertFalse("setup removes GEMINI_API_KEY", setupEnv.containsKey("GEMINI_API_KEY"));
        assertFalse("setup removes CLOUD_CODE_URL", setupEnv.containsKey("CLOUD_CODE_URL"));
        assertFalse("setup removes stale gateway models", setupEnv.containsKey("AGY_LLM_GATEWAY_MODELS"));
        assertFalse("setup removes stale extra models", setupEnv.containsKey("AGY_LLM_GATEWAY_EXTRA_MODELS"));
        assertFalse("setup removes stale tier override", setupEnv.containsKey("AGY_LLM_GATEWAY_TIER_PRO"));

        // 1b. Enabled but only unusable profile -> setup branch.
        JSONObject unusableProfile = makeProfile("p-disabled", "openai", "Disabled",
                "sk-disabled", "https://api.openai.com/v1", "openai", false, 1,
                makeModel("gpt-4.1", true, 128000L, 16384L));
        JSONObject unusableCfg = makeConfig(true, false, true, "p-disabled", unusableProfile);
        Map<String, String> unusableEnv = new LinkedHashMap<>();
        AiModelManager.applyEnvironmentState(unusableCfg, false, port, token, false, unusableEnv);
        assertEq("unusable -> setup API key", "agy-local-byok-setup",
                unusableEnv.get("AGY_LLM_GATEWAY_API_KEY"));
        assertEq("unusable -> setup headers", expectedHeadersJson,
                unusableEnv.get("AGY_LLM_GATEWAY_HEADERS"));

        // 2. Pure BYOK single OpenAI branch.
        JSONObject singleCfg = makeConfig(true, false, true, "p1", openAiProfile);
        Map<String, String> singleEnv = envWithStaleGatewayVars();
        AiModelManager.applyEnvironmentState(singleCfg, false, port, token, false, singleEnv);
        assertEq("single URL", "http://127.0.0.1:" + port + "/v1", singleEnv.get("AGY_LLM_GATEWAY_URL"));
        assertEq("single wire protocol", "openai", singleEnv.get("AGY_LLM_GATEWAY_WIRE_PROTOCOL"));
        assertEq("single API key", "agy-local-router", singleEnv.get("AGY_LLM_GATEWAY_API_KEY"));
        assertEq("single gateway auth headers", expectedHeadersJson,
                singleEnv.get("AGY_LLM_GATEWAY_HEADERS"));
        assertFalse("single removes GEMINI_API_KEY", singleEnv.containsKey("GEMINI_API_KEY"));

        // 3. Pure BYOK multi OpenAI branch.
        JSONObject secondProfile = makeProfile("p2", "openrouter", "OpenRouter",
                "sk-or", "https://openrouter.ai/api/v1", "openai", true, 1,
                makeModel("anthropic/claude-sonnet-4", true, 200000L, 8192L));
        JSONObject multiCfg = makeConfig(true, true, true, "p1", openAiProfile, secondProfile);
        Map<String, String> multiEnv = envWithStaleGatewayVars();
        AiModelManager.applyEnvironmentState(multiCfg, false, port, token, false, multiEnv);
        assertEq("multi URL", "http://127.0.0.1:" + port + "/v1", multiEnv.get("AGY_LLM_GATEWAY_URL"));
        assertEq("multi wire protocol", "openai", multiEnv.get("AGY_LLM_GATEWAY_WIRE_PROTOCOL"));
        assertEq("multi API key", "agy-local-multi-router", multiEnv.get("AGY_LLM_GATEWAY_API_KEY"));
        assertEq("multi gateway auth headers", expectedHeadersJson,
                multiEnv.get("AGY_LLM_GATEWAY_HEADERS"));

        // 4. Native GenAI branch.
        JSONObject genAiProfile = makeProfile("g1", "gemini", "Gemini Test", "AIza-test",
                "https://generativelanguage.googleapis.com", "genai", true, 0,
                makeModel("gemini-2.5-pro", true, 1048576L, 65536L));
        JSONObject genAiCfg = makeConfig(true, false, true, "g1", genAiProfile);
        Map<String, String> genAiEnv = envWithStaleGatewayVars();
        AiModelManager.applyEnvironmentState(genAiCfg, false, port, token, false, genAiEnv);
        assertEq("genai URL (no /v1)", "http://127.0.0.1:" + port,
                genAiEnv.get("AGY_LLM_GATEWAY_URL"));
        assertEq("genai wire protocol", "genai", genAiEnv.get("AGY_LLM_GATEWAY_WIRE_PROTOCOL"));
        assertEq("genai API key", "agy-local-genai-router",
                genAiEnv.get("AGY_LLM_GATEWAY_API_KEY"));
        assertEq("genai gateway auth headers", expectedHeadersJson,
                genAiEnv.get("AGY_LLM_GATEWAY_HEADERS"));
        assertEq("genai sets GEMINI_API_KEY", "AIza-test", genAiEnv.get("GEMINI_API_KEY"));

        // 5. Missing/unreadable token removes stale headers in every Pure BYOK branch.
        Map<String, String> missingSetupEnv = envWithStaleGatewayVars();
        AiModelManager.applyEnvironmentState(setupCfg, false, port, null, false, missingSetupEnv);
        assertFalse("setup without token removes stale headers",
                missingSetupEnv.containsKey("AGY_LLM_GATEWAY_HEADERS"));

        Map<String, String> missingSingleEnv = envWithStaleGatewayVars();
        AiModelManager.applyEnvironmentState(singleCfg, false, port, null, false, missingSingleEnv);
        assertFalse("single without token removes stale headers",
                missingSingleEnv.containsKey("AGY_LLM_GATEWAY_HEADERS"));

        Map<String, String> missingMultiEnv = envWithStaleGatewayVars();
        AiModelManager.applyEnvironmentState(multiCfg, false, port, null, false, missingMultiEnv);
        assertFalse("multi without token removes stale headers",
                missingMultiEnv.containsKey("AGY_LLM_GATEWAY_HEADERS"));

        Map<String, String> missingGenAiEnv = envWithStaleGatewayVars();
        AiModelManager.applyEnvironmentState(genAiCfg, false, port, null, false, missingGenAiEnv);
        assertFalse("genai without token removes stale headers",
                missingGenAiEnv.containsKey("AGY_LLM_GATEWAY_HEADERS"));

        // 6. Hybrid branch strips every gateway auth env var, even when token exists.
        Map<String, String> hybridEnv = envWithStaleGatewayVars();
        AiModelManager.applyEnvironmentState(singleCfg, true, port, token, true, hybridEnv);
        assertEq("hybrid local proxy URL", "http://127.0.0.1:" + port + "/cloudcode",
                hybridEnv.get("CLOUD_CODE_URL"));
        assertFalse("hybrid removes gateway URL", hybridEnv.containsKey("AGY_LLM_GATEWAY_URL"));
        assertFalse("hybrid removes wire protocol",
                hybridEnv.containsKey("AGY_LLM_GATEWAY_WIRE_PROTOCOL"));
        assertFalse("hybrid removes API key", hybridEnv.containsKey("AGY_LLM_GATEWAY_API_KEY"));
        assertFalse("hybrid removes headers", hybridEnv.containsKey("AGY_LLM_GATEWAY_HEADERS"));
        assertFalse("hybrid removes models", hybridEnv.containsKey("AGY_LLM_GATEWAY_MODELS"));
        assertFalse("hybrid removes GEMINI_API_KEY", hybridEnv.containsKey("GEMINI_API_KEY"));

        Map<String, String> hybridDirectEnv = envWithStaleGatewayVars();
        AiModelManager.applyEnvironmentState(singleCfg, true, port, token, false, hybridDirectEnv);
        assertFalse("hybrid direct removes CLOUD_CODE_URL",
                hybridDirectEnv.containsKey("CLOUD_CODE_URL"));
        assertFalse("hybrid direct keeps headers removed",
                hybridDirectEnv.containsKey("AGY_LLM_GATEWAY_HEADERS"));

        // 7. Rotated token is reflected on the next call (no caching).
        String rotated = "00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff";
        JSONObject rotatedHeader = new JSONObject();
        rotatedHeader.put("X-Agy-Gateway-Token", rotated);
        Map<String, String> rotatedEnv = new LinkedHashMap<>();
        AiModelManager.applyEnvironmentState(singleCfg, false, port, rotated, false, rotatedEnv);
        assertEq("rotated headers use fresh token", rotatedHeader.toString(),
                rotatedEnv.get("AGY_LLM_GATEWAY_HEADERS"));
    }

    private static JSONObject findModelById(JSONArray data, String id) throws Exception {
        for (int i = 0; i < data.length(); i++) {
            JSONObject item = data.optJSONObject(i);
            if (item != null && id.equals(item.optString("id", ""))) {
                return item;
            }
        }
        return null;
    }

    private static JSONObject findGenAiModelByName(JSONArray models, String name) throws Exception {
        for (int i = 0; i < models.length(); i++) {
            JSONObject item = models.optJSONObject(i);
            if (item != null && name.equals(item.optString("name", ""))) {
                return item;
            }
        }
        return null;
    }

    private static void testLocalModelListResponses() throws Exception {
        JSONObject openAiProfile = makeProfile("p1", "openai", "OpenAI Test", "sk-test",
                "https://api.openai.com/v1", "openai", true, 0,
                makeModel("gpt-4.1", true, 128000L, 16384L),
                makeModel("gpt-4.1-mini", false, 128000L, 16384L));
        JSONObject secondProfile = makeProfile("p2", "openrouter", "OpenRouter",
                "sk-or", "https://openrouter.ai/api/v1", "openai", true, 1,
                makeModel("anthropic/claude-sonnet-4", true, 200000L, 8192L));

        // OpenAI single mode advertises active profile models only (enabled ones).
        JSONObject singleCfg = makeConfig(true, false, true, "p1", openAiProfile, secondProfile);
        JSONObject singleList = new JSONObject(AiModelManager.buildLocalModelsListJson(singleCfg));
        assertEq("openai list object", "list", singleList.optString("object", ""));
        JSONArray singleData = singleList.optJSONArray("data");
        assertTrue("openai list data present", singleData != null && singleData.length() > 0);
        JSONObject gpt = findModelById(singleData, "gpt-4.1");
        assertTrue("openai list has configured active model", gpt != null);
        assertEq("openai model owned_by", "openai", gpt.optString("owned_by", ""));
        assertEq("openai list excludes disabled model", null,
                findModelById(singleData, "gpt-4.1-mini"));
        assertEq("openai list excludes non-active profile model", null,
                findModelById(singleData, "anthropic/claude-sonnet-4"));
        assertTrue("openai list advertises byok orchestrator",
                findModelById(singleData, AiModelManager.BYOK_ORCHESTRATOR_MODEL_ID) != null);

        // Multi mode advertises spec.id::rawId for every usable profile.
        JSONObject multiCfg = makeConfig(true, true, true, "p1", openAiProfile, secondProfile);
        JSONObject multiList = new JSONObject(AiModelManager.buildLocalModelsListJson(multiCfg));
        JSONArray multiData = multiList.optJSONArray("data");
        assertTrue("multi list has prefixed p1 model", findModelById(multiData, "p1::gpt-4.1") != null);
        assertTrue("multi list has prefixed p2 model",
                findModelById(multiData, "p2::anthropic/claude-sonnet-4") != null);
        assertEq("multi list excludes disabled model", null,
                findModelById(multiData, "p1::gpt-4.1-mini"));

        // Disabled config advertises only setup model.
        JSONObject disabledCfg = makeConfig(false, false, true, "p1", openAiProfile);
        JSONObject disabledList = new JSONObject(AiModelManager.buildLocalModelsListJson(disabledCfg));
        JSONArray disabledData = disabledList.optJSONArray("data");
        assertEq("disabled list has setup model", 1, disabledData.length());
        assertTrue("disabled list setup model present",
                findModelById(disabledData, AiModelManager.BYOK_SETUP_MODEL_ID) != null);

        // Nonselected/disabled profile must not be reported when a usable profile exists.
        JSONObject disabledProfile = makeProfile("p-disabled", "openai", "Disabled", "sk-x",
                "https://api.openai.com/v1", "openai", false, 0,
                makeModel("should-not-list", true, 128000L, 16384L));
        JSONObject activeDisabledCfg = makeConfig(true, false, true, "p-disabled",
                disabledProfile, openAiProfile);
        JSONObject activeDisabledList = new JSONObject(
                AiModelManager.buildLocalModelsListJson(activeDisabledCfg));
        JSONArray activeDisabledData = activeDisabledList.optJSONArray("data");
        assertEq("disabled active profile not listed", null,
                findModelById(activeDisabledData, "should-not-list"));
        assertTrue("fallback usable profile listed",
                findModelById(activeDisabledData, "gpt-4.1") != null);

        // GenAI model list for active genai profile.
        JSONObject genAiProfile = makeProfile("g1", "gemini", "Gemini Test", "AIza-test",
                "https://generativelanguage.googleapis.com", "genai", true, 0,
                makeModel("gemini-2.5-pro", true, 1048576L, 65536L),
                makeModel("gemini-disabled", false, 1048576L, 65536L));
        JSONObject genAiCfg = makeConfig(true, false, true, "g1", genAiProfile);
        JSONObject genAiList = new JSONObject(AiModelManager.buildLocalGenAiModelsListJson(genAiCfg));
        JSONArray genAiModels = genAiList.optJSONArray("models");
        assertTrue("genai list models present", genAiModels != null && genAiModels.length() > 0);
        JSONObject genAiPro = findGenAiModelByName(genAiModels, "models/gemini-2.5-pro");
        assertTrue("genai list has configured model", genAiPro != null);
        assertEq("genai displayName", "gemini-2.5-pro", genAiPro.optString("displayName", ""));
        assertEq("genai inputTokenLimit", 1048576L, genAiPro.optLong("inputTokenLimit", 0L));
        assertEq("genai outputTokenLimit capped", 32768L, genAiPro.optLong("outputTokenLimit", 0L));
        assertEq("genai excludes disabled model", null,
                findGenAiModelByName(genAiModels, "models/gemini-disabled"));
        assertTrue("genai supports generateContent",
                genAiPro.optJSONArray("supportedGenerationMethods").toString().contains("generateContent"));
        assertTrue("genai list advertises byok orchestrator",
                findGenAiModelByName(genAiModels,
                        "models/" + AiModelManager.BYOK_ORCHESTRATOR_MODEL_ID) != null);

        // GenAI multi-mode parity: every usable GenAI profile is advertised with specId::rawId.
        JSONObject genAiSecond = makeProfile("g2", "gemini", "Gemini Two", "AIza-two",
                "https://generativelanguage.googleapis.com", "genai", true, 1,
                makeModel("gemini-2.5-flash", true, 1048576L, 65536L));
        JSONObject genAiMultiCfg = makeConfig(true, true, true, "g1", genAiProfile, genAiSecond);
        JSONObject genAiMultiList = new JSONObject(
                AiModelManager.buildLocalGenAiModelsListJson(genAiMultiCfg));
        JSONArray genAiMultiModels = genAiMultiList.optJSONArray("models");
        assertTrue("genai multi list has g1 prefixed model",
                findGenAiModelByName(genAiMultiModels, "models/g1::gemini-2.5-pro") != null);
        assertTrue("genai multi list has g2 prefixed model",
                findGenAiModelByName(genAiMultiModels, "models/g2::gemini-2.5-flash") != null);

        // Gateway GenAI path parsing/rewriting must preserve a specId:: prefix and action suffix.
        assertEq("gateway genai extract prefixed model", "g1::gemini-2.5-pro",
                AiModelManager.extractGatewayGenAiModelFromPath(
                        "/v1beta/models/g1::gemini-2.5-pro:streamGenerateContent?alt=sse"));
        assertEq("gateway genai rewrite replaces prefixed model only",
                "/v1beta/models/gemini-2.5-flash:generateContent",
                AiModelManager.rewriteGatewayGenAiModelInPath(
                        "/v1beta/models/g1::gemini-2.5-pro:generateContent",
                        "gemini-2.5-flash"));
        assertEq("gateway genai extract plain model", "gemini-2.5-pro",
                AiModelManager.extractGatewayGenAiModelFromPath(
                        "/v1beta/models/gemini-2.5-pro:generateContent"));
        assertEq("gateway genai rewrite plain model",
                "/v1beta/models/gemini-2.5-flash:generateContent",
                AiModelManager.rewriteGatewayGenAiModelInPath(
                        "/v1beta/models/gemini-2.5-pro:generateContent",
                        "gemini-2.5-flash"));

        // Orchestrator resolution falls back to another usable profile when active has no models.
        JSONObject emptyModelsProfile = makeProfile("g-empty", "gemini", "Empty", "AIza-empty",
                "https://generativelanguage.googleapis.com", "genai", true, 0);
        JSONObject orchCfg = makeConfig(true, false, true, "g-empty",
                emptyModelsProfile, genAiSecond);
        java.util.List<AiProfileStore.ProfileSpec> orchAll = AiProfileStore.extractSpecs(orchCfg);
        java.util.List<AiProfileStore.ProfileSpec> orchUsable =
                AiModelManager.filterUsableSpecs(orchAll);
        assertEq("orchestrator resolves usable profile with models", "gemini-2.5-flash",
                AiModelManager.resolveOrchestratorModelId(orchCfg, orchAll, orchUsable));

        // Disabled config must not leak stale GenAI models.
        JSONObject genAiDisabledCfg = makeConfig(false, false, true, "g1", genAiProfile);
        JSONObject genAiDisabledList = new JSONObject(
                AiModelManager.buildLocalGenAiModelsListJson(genAiDisabledCfg));
        assertEq("genai disabled list empty", 0,
                genAiDisabledList.optJSONArray("models").length());

        // Unusable genai profile must not be listed.
        JSONObject genAiUnusable = makeProfile("g2", "gemini", "No Key", "",
                "https://generativelanguage.googleapis.com", "genai", true, 0,
                makeModel("gemini-2.5-flash", true, 1048576L, 65536L));
        JSONObject genAiUnusableCfg = makeConfig(true, false, true, "g2", genAiUnusable);
        JSONObject genAiUnusableList = new JSONObject(
                AiModelManager.buildLocalGenAiModelsListJson(genAiUnusableCfg));
        assertEq("genai unusable list empty", 0,
                genAiUnusableList.optJSONArray("models").length());
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File child : children) deleteRecursive(child);
            }
        }
        f.delete();
    }

    public static void main(String[] args) throws Exception {
        testReadPublishedGatewayToken();
        testGatewayAuthHeadersFormat();
        testPureByokEnvironmentBranches();
        testLocalModelListResponses();
        System.out.println("GatewayAuthEnvTest: ALL " + passed + " ASSERTIONS PASSED");
    }
}
