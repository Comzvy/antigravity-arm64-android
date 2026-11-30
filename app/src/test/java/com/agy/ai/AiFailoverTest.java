package com.agy.ai;

import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Pure-JVM unit test suite for multi-profile BYOK error classification,
 * failover candidate ordering, cooldown expiry, and cross-provider model mapping.
 */
public final class AiFailoverTest {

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

    private static AiProfileStore.ProfileSpec makeProfile(String id, String name, String providerId,
                                                          String apiKey, String wireProtocol,
                                                          boolean enabled, int priority,
                                                          List<String> enabledModels,
                                                          List<String> thinkingModels) {
        return new AiProfileStore.ProfileSpec(
                id, name, providerId, apiKey,
                "https://example.com/v1", wireProtocol, enabled, priority,
                false, enabledModels, enabledModels, thinkingModels, null);
    }

    private static void testErrorClassification() {
        long cd = 300_000L;

        AiProfileHealth.FailureDecision d401 = AiProfileHealth.classifyHttpFailure(
                401, "{\"error\":{\"message\":\"Invalid API key\"}}", null, cd);
        assertTrue("401 should failover", d401.shouldFailover);
        assertEq("401 category", AiProfileHealth.STATUS_AUTH_ERROR, d401.category);
        assertTrue("401 cooldown >= 30m", d401.cooldownMs >= 1800_000L);

        AiProfileHealth.FailureDecision d402 = AiProfileHealth.classifyHttpFailure(
                402, "{\"error\":{\"message\":\"Insufficient credit\"}}", null, cd);
        assertTrue("402 should failover", d402.shouldFailover);
        assertEq("402 category", AiProfileHealth.STATUS_EXHAUSTED, d402.category);

        AiProfileHealth.FailureDecision d403 = AiProfileHealth.classifyHttpFailure(
                403, "{\"error\":{\"message\":\"Quota exceeded\"}}", null, cd);
        assertTrue("403 should failover", d403.shouldFailover);
        assertEq("403 category", AiProfileHealth.STATUS_EXHAUSTED, d403.category);

        AiProfileHealth.FailureDecision d429Quota = AiProfileHealth.classifyHttpFailure(
                429, "{\"error\":{\"message\":\"You exceeded your current quota, please check your billing\"}}", null, cd);
        assertTrue("429 quota should failover", d429Quota.shouldFailover);
        assertEq("429 quota category", AiProfileHealth.STATUS_EXHAUSTED, d429Quota.category);
        assertTrue("429 quota cooldown >= 10m", d429Quota.cooldownMs >= 600_000L);

        AiProfileHealth.FailureDecision d429Rate = AiProfileHealth.classifyHttpFailure(
                429, "{\"error\":{\"message\":\"Rate limit reached, slow down\"}}", "45", cd);
        assertTrue("429 rate should failover", d429Rate.shouldFailover);
        assertEq("429 rate category", AiProfileHealth.STATUS_RATE_LIMITED, d429Rate.category);
        assertEq("429 Retry-After 45s", 45_000L, d429Rate.cooldownMs);

        AiProfileHealth.FailureDecision d400Credit = AiProfileHealth.classifyHttpFailure(
                400, "{\"error\":{\"type\":\"invalid_request_error\",\"message\":\"Your credit balance is too low to access the Anthropic API\"}}", null, cd);
        assertTrue("400 Anthropic credit balance should failover", d400Credit.shouldFailover);
        assertEq("400 Anthropic credit category", AiProfileHealth.STATUS_EXHAUSTED, d400Credit.category);

        AiProfileHealth.FailureDecision d400Key = AiProfileHealth.classifyHttpFailure(
                400, "{\"error\":{\"message\":\"API key not valid. Please pass a valid API key.\"}}", null, cd);
        assertTrue("400 Gemini invalid key should failover", d400Key.shouldFailover);
        assertEq("400 Gemini key category", AiProfileHealth.STATUS_AUTH_ERROR, d400Key.category);

        AiProfileHealth.FailureDecision d404Model = AiProfileHealth.classifyHttpFailure(
                404, "{\"error\":{\"message\":\"model_not_found: does not exist\"}}", null, cd);
        assertTrue("404 model not found should failover", d404Model.shouldFailover);
        assertEq("404 model category", AiProfileHealth.STATUS_MODEL_ERROR, d404Model.category);

        AiProfileHealth.FailureDecision d400Normal = AiProfileHealth.classifyHttpFailure(
                400, "{\"error\":{\"message\":\"temperature must be between 0 and 2\"}}", null, cd);
        assertFalse("400 normal param error should NOT failover", d400Normal.shouldFailover);

        AiProfileHealth.FailureDecision d503 = AiProfileHealth.classifyHttpFailure(
                503, "Service Unavailable", null, cd);
        assertTrue("503 should failover", d503.shouldFailover);
        assertEq("503 category", AiProfileHealth.STATUS_SERVER_ERROR, d503.category);

        AiProfileHealth.FailureDecision dNet = AiProfileHealth.classifyNetworkFailure(
                new IOException("Connection reset"), cd);
        assertTrue("IOException should failover", dNet.shouldFailover);
        assertEq("IOException category", AiProfileHealth.STATUS_NETWORK_ERROR, dNet.category);
    }

    private static void testCandidateChainAndCooldown() {
        AiProfileHealth health = new AiProfileHealth();
        long t0 = 1_000_000L;

        AiProfileStore.ProfileSpec g1 = makeProfile("g1", "Gemini 1", "gemini", "k1", "genai",
                true, 0, Arrays.asList("gemini-2.5-pro", "gemini-2.5-flash"), Collections.singletonList("gemini-2.5-pro"));
        AiProfileStore.ProfileSpec g2 = makeProfile("g2", "Gemini 2", "gemini", "k2", "genai",
                true, 1, Arrays.asList("gemini-2.5-flash"), Collections.singletonList("gemini-2.5-flash"));
        AiProfileStore.ProfileSpec or1 = makeProfile("or1", "OpenRouter", "openrouter", "k3", "openai",
                true, 2, Arrays.asList("anthropic/claude-sonnet-4", "google/gemini-2.5-pro-preview"), Collections.singletonList("anthropic/claude-sonnet-4"));
        AiProfileStore.ProfileSpec disabled = makeProfile("dis", "Disabled", "openai", "k4", "openai",
                false, 3, Arrays.asList("gpt-4.1"), Collections.<String>emptyList());

        List<AiProfileStore.ProfileSpec> all = Arrays.asList(g1, g2, or1, disabled);

        // Healthy order: g1 -> g2 -> or1 (disabled excluded)
        List<AiProfileStore.ProfileSpec> c1 = AiProfileStore.buildCandidateChain(
                all, "g1", null, null, true, health, t0);
        assertEq("healthy chain size", 3, c1.size());
        assertEq("chain[0]", "g1", c1.get(0).id);
        assertEq("chain[1] same provider", "g2", c1.get(1).id);
        assertEq("chain[2] cross provider", "or1", c1.get(2).id);

        // Fail g1 with 1800s cooldown, fail g2 with 60s cooldown
        health.recordFailure("g1", new AiProfileHealth.FailureDecision(true, AiProfileHealth.STATUS_EXHAUSTED, 1800_000L, "exhausted", 402), t0);
        health.recordFailure("g2", new AiProfileHealth.FailureDecision(true, AiProfileHealth.STATUS_RATE_LIMITED, 60_000L, "429", 429), t0);

        // At t0+10s: or1 is healthy first, then g2 (earlier expiry), then g1 (later expiry)
        List<AiProfileStore.ProfileSpec> c2 = AiProfileStore.buildCandidateChain(
                all, "g1", null, null, true, health, t0 + 10_000L);
        assertEq("cooldown chain[0]", "or1", c2.get(0).id);
        assertEq("cooldown chain[1] earliest expiry", "g2", c2.get(1).id);
        assertEq("cooldown chain[2] latest expiry", "g1", c2.get(2).id);

        // At t0+70s: g2 cooldown expired -> healthy again!
        assertFalse("g2 cooldown expired", health.isInCooldown("g2", t0 + 70_000L));
        assertTrue("g1 still in cooldown", health.isInCooldown("g1", t0 + 70_000L));

        // Manual clearProfile recovers g1 immediately
        health.clearProfile("g1");
        assertFalse("g1 cleared", health.isInCooldown("g1", t0 + 70_000L));

        // autoFailover=false returns only 1 primary
        List<AiProfileStore.ProfileSpec> cOff = AiProfileStore.buildCandidateChain(
                all, "g1", null, null, false, health, t0);
        assertEq("autoFailover=false size", 1, cOff.size());
        assertEq("autoFailover=false item", "g1", cOff.get(0).id);
    }

    private static void testModelResolutionAndGatewayRouting() {
        AiProfileStore.ProfileSpec or1 = makeProfile("or1", "OpenRouter", "openrouter", "k", "openai",
                true, 0,
                Arrays.asList("google/gemini-2.5-pro-preview", "anthropic/claude-sonnet-4"),
                Arrays.asList("anthropic/claude-sonnet-4"));
        AiProfileStore.ProfileSpec oai = makeProfile("oai", "OpenAI", "openai", "k2", "openai",
                true, 1,
                Arrays.asList("gpt-4.1", "o4-mini"),
                Arrays.asList("o4-mini"));
        AiProfileStore.ProfileSpec g1 = makeProfile("g1", "Gemini 1", "gemini", "k3", "genai",
                true, 0, Arrays.asList("gemini-2.5-pro"), Arrays.asList("gemini-2.5-pro"));
        AiProfileStore.ProfileSpec g2 = makeProfile("g2", "Gemini 2", "gemini", "k4", "genai",
                true, 1, Arrays.asList("gemini-2.5-flash"), Arrays.asList("gemini-2.5-flash"));

        assertEq("normalized match gemini -> openrouter",
                "google/gemini-2.5-pro-preview",
                AiProfileStore.resolveModelForProfile(or1, "gemini-2.5-pro", "gemini", true));
        assertEq("reasoning fallback -> o4-mini",
                "o4-mini",
                AiProfileStore.resolveModelForProfile(oai, "claude-sonnet-4", "anthropic", true));
        assertEq("same-provider passthrough -> gpt-4o-mini",
                "gpt-4o-mini",
                AiProfileStore.resolveModelForProfile(oai, "gpt-4o-mini", "openai", false));
        assertEq("cross-provider non-reasoning fallback -> gpt-4.1",
                "gpt-4.1",
                AiProfileStore.resolveModelForProfile(oai, "gemini-2.0-flash", "gemini", false));

        assertTrue("all genai -> native genai gateway",
                AiProfileStore.shouldUseNativeGenAiGateway(Arrays.asList(g1, g2), g1, true, false));
        assertFalse("mixed genai + openai -> openAi gateway",
                AiProfileStore.shouldUseNativeGenAiGateway(Arrays.asList(g1, oai), g1, true, false));
        assertFalse("multiProviderMode -> openAi gateway",
                AiProfileStore.shouldUseNativeGenAiGateway(Arrays.asList(g1, g2), g1, true, true));

        assertEq("strip key param",
                "/v1beta/models/gemini-2.5-pro:streamGenerateContent?alt=sse",
                AiProfileStore.stripGenAiKeyQueryParam(
                        "/v1beta/models/gemini-2.5-pro:streamGenerateContent?key=AIza123&alt=sse"));
        assertEq("rewrite genai model",
                "/v1beta/models/gemini-2.5-flash:streamGenerateContent?alt=sse",
                AiProfileStore.rewriteGenAiModelInPath(
                        "/v1beta/models/gemini-2.5-pro:streamGenerateContent?alt=sse",
                        "gemini-2.5-flash"));
    }

    public static void main(String[] args) {
        testErrorClassification();
        testCandidateChainAndCooldown();
        testModelResolutionAndGatewayRouting();
        System.out.println("AiFailoverTest: ALL " + passed + " ASSERTIONS PASSED");
    }
}
