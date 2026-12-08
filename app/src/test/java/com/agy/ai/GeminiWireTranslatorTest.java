package com.agy.ai;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Pure-JVM unit tests for {@link GeminiWireTranslator}: explicit JSON {@code null}
 * handling, zero/empty usage fallback, base64 image prompt token estimation,
 * Anthropic cache token summation and SSE {@code error} abort, OpenAI EOF tool-call
 * flushing, and deterministic {@link java.util.TreeMap} tool-call ordering.
 */
public final class GeminiWireTranslatorTest {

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

    /** Extracts all parsed {@code response} objects from a chunked CloudCode SSE wire dump. */
    private static List<JSONObject> extractSseResponses(String wire) throws Exception {
        List<JSONObject> out = new ArrayList<>();
        for (String line : wire.split("\r?\n")) {
            if (line.startsWith("data: ")) {
                String json = line.substring(6).trim();
                if (!json.isEmpty()) {
                    JSONObject wrap = new JSONObject(json);
                    JSONObject resp = wrap.optJSONObject("response");
                    if (resp != null) {
                        out.add(resp);
                    }
                }
            }
        }
        return out;
    }

    private static void testExplicitJsonNullFieldsNeverEmitLiteralNull() throws Exception {
        // OpenAI SSE: DeepSeek / OpenRouter / tool-call chunks with explicit JSON null fields
        String sse = "data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"think1\",\"content\":null},\"finish_reason\":null}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{\"reasoning_content\":null,\"reasoning\":\"think2\",\"content\":null},\"finish_reason\":null}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{\"reasoning_content\":null,\"reasoning\":null,\"content\":\"hello\"},\"finish_reason\":null}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{\"content\":null,\"tool_calls\":[{\"index\":0,\"id\":null,\"function\":{\"name\":\"search\",\"arguments\":null}}]},\"finish_reason\":null}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_abc\",\"function\":{\"name\":null,\"arguments\":\"{\\\"q\\\":\\\"hi\\\"}\"}}]},\"finish_reason\":\"tool_calls\"}]}\n\n"
                + "data: [DONE]\n\n";

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        GeminiWireTranslator.streamOpenAiSseToCloudCode(
                new ByteArrayInputStream(sse.getBytes(StandardCharsets.UTF_8)), baos, null, 25);
        String wire = new String(baos.toByteArray(), StandardCharsets.UTF_8);
        assertFalse("OpenAI SSE never emits literal \"null\" text", wire.contains("\"text\":\"null\""));
        assertTrue("OpenAI SSE ends with chunk terminator", wire.endsWith("0\r\n\r\n"));

        List<JSONObject> events = extractSseResponses(wire);
        List<String> thoughts = new ArrayList<>();
        List<String> texts = new ArrayList<>();
        JSONObject toolCall = null;
        for (JSONObject ev : events) {
            JSONArray cands = ev.optJSONArray("candidates");
            if (cands == null || cands.length() == 0) continue;
            JSONArray parts = cands.getJSONObject(0).getJSONObject("content").getJSONArray("parts");
            for (int i = 0; i < parts.length(); i++) {
                JSONObject p = parts.getJSONObject(i);
                if (p.has("text")) {
                    if (p.optBoolean("thought", false)) {
                        thoughts.add(p.getString("text"));
                    } else {
                        texts.add(p.getString("text"));
                    }
                }
                if (p.has("functionCall")) {
                    toolCall = p.getJSONObject("functionCall");
                }
            }
        }
        assertEq("exact 2 thought chunks (no literal null)", 2, thoughts.size());
        assertEq("thought[0]", "think1", thoughts.get(0));
        assertEq("thought[1] fell back from null reasoning_content to reasoning", "think2", thoughts.get(1));
        assertEq("exact 1 text chunk (no literal null)", 1, texts.size());
        assertEq("text[0]", "hello", texts.get(0));
        assertTrue("toolCall present", toolCall != null);
        assertEq("toolCall id", "call_abc", toolCall.getString("id"));
        assertEq("toolCall name preserved over later null", "search", toolCall.getString("name"));
        assertEq("toolCall args parsed cleanly", "hi", toolCall.getJSONObject("args").getString("q"));

        // OpenAI JSON with explicit null fields
        JSONObject oaiJson = new JSONObject(
                "{\"choices\":[{\"finish_reason\":null,\"message\":{"
                        + "\"content\":null,\"reasoning_content\":null,\"reasoning\":null,"
                        + "\"tool_calls\":[{\"id\":null,\"function\":{\"name\":\"ping\",\"arguments\":null}}]}}]}");
        JSONObject ccJson = GeminiWireTranslator.convertOpenAiJsonToCloudCode(oaiJson, 30);
        String ccStr = ccJson.toString();
        assertFalse("OpenAI JSON never emits literal \"null\" text", ccStr.contains("\"text\":\"null\""));
        JSONArray jsonParts = ccJson.getJSONObject("response")
                .getJSONArray("candidates").getJSONObject(0)
                .getJSONObject("content").getJSONArray("parts");
        assertEq("only 1 functionCall part (no null text/thought parts)", 1, jsonParts.length());
        assertEq("fallback tool id used when id is null", "call_0",
                jsonParts.getJSONObject(0).getJSONObject("functionCall").getString("id"));

        // Anthropic SSE with explicit null fields
        String anthNullSse = "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"thinking_delta\",\"thinking\":null}}\n\n"
                + "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":null}}\n\n"
                + "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"ok\"}}\n\n"
                + "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":null},\"usage\":{\"output_tokens\":1}}\n\n"
                + "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":2}}\n\n";
        ByteArrayOutputStream anthOut = new ByteArrayOutputStream();
        GeminiWireTranslator.streamAnthropicSseToCloudCode(
                new ByteArrayInputStream(anthNullSse.getBytes(StandardCharsets.UTF_8)), anthOut, null, 15);
        String anthWire = new String(anthOut.toByteArray(), StandardCharsets.UTF_8);
        assertFalse("Anthropic SSE never emits literal \"null\" text", anthWire.contains("\"text\":\"null\""));
        assertTrue("Anthropic SSE kept valid text", anthWire.contains("\"text\":\"ok\""));
    }

    private static void testZeroUsageTriggersFallbackAndPositiveUsagePreserved() throws Exception {
        // 1. OpenAI SSE with placeholder usage: {} and all-zero usage must fall back to approxPromptTokens
        String zeroUsageSse = "data: {\"choices\":[{\"delta\":{\"content\":\"Hello world!\"},\"finish_reason\":null}],\"usage\":{}}\n\n"
                + "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":0,\"completion_tokens\":0,\"total_tokens\":0}}\n\n"
                + "data: [DONE]\n\n";
        ByteArrayOutputStream out1 = new ByteArrayOutputStream();
        GeminiWireTranslator.streamOpenAiSseToCloudCode(
                new ByteArrayInputStream(zeroUsageSse.getBytes(StandardCharsets.UTF_8)), out1, null, 120);
        List<JSONObject> ev1 = extractSseResponses(new String(out1.toByteArray(), StandardCharsets.UTF_8));
        JSONObject finalUsage = null;
        int usageCount = 0;
        for (JSONObject ev : ev1) {
            if (ev.has("usageMetadata")) {
                usageCount++;
                finalUsage = ev.getJSONObject("usageMetadata");
            }
        }
        assertEq("exactly 1 fallback usageMetadata emitted", 1, usageCount);
        assertEq("fallback promptTokenCount == 120", 120, finalUsage.getInt("promptTokenCount"));
        assertEq("fallback candidatesTokenCount == 3 for 12 chars", 3, finalUsage.getInt("candidatesTokenCount"));
        assertEq("fallback totalTokenCount == 123", 123, finalUsage.getInt("totalTokenCount"));

        // 2. OpenAI SSE with real positive usage + cached tokens suppresses fallback
        String realUsageSse = "data: {\"choices\":[{\"delta\":{\"content\":\"Hi\"},\"finish_reason\":\"stop\"}]}\n\n"
                + "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":80,\"completion_tokens\":12,\"total_tokens\":92,\"prompt_tokens_details\":{\"cached_tokens\":40}}}\n\n"
                + "data: [DONE]\n\n";
        ByteArrayOutputStream out2 = new ByteArrayOutputStream();
        GeminiWireTranslator.streamOpenAiSseToCloudCode(
                new ByteArrayInputStream(realUsageSse.getBytes(StandardCharsets.UTF_8)), out2, null, 999);
        List<JSONObject> ev2 = extractSseResponses(new String(out2.toByteArray(), StandardCharsets.UTF_8));
        JSONObject realUm = null;
        int realUsageCount = 0;
        for (JSONObject ev : ev2) {
            if (ev.has("usageMetadata")) {
                realUsageCount++;
                realUm = ev.getJSONObject("usageMetadata");
            }
        }
        assertEq("single real usageMetadata emitted", 1, realUsageCount);
        assertEq("real promptTokenCount", 80, realUm.getInt("promptTokenCount"));
        assertEq("real candidatesTokenCount", 12, realUm.getInt("candidatesTokenCount"));
        assertEq("real cachedContentTokenCount", 40, realUm.getInt("cachedContentTokenCount"));

        // 3. OpenAI non-streaming JSON with empty usage: {} falls back to approxPromptTokens
        JSONObject oaiZeroJson = new JSONObject(
                "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"content\":\"abcdefgh\"}}],"
                        + "\"usage\":{\"prompt_tokens\":0,\"completion_tokens\":0}}");
        JSONObject ccZero = GeminiWireTranslator.convertOpenAiJsonToCloudCode(oaiZeroJson, 64);
        JSONObject umZero = ccZero.getJSONObject("response").getJSONObject("usageMetadata");
        assertEq("JSON zero usage falls back promptTokenCount", 64, umZero.getInt("promptTokenCount"));
        assertEq("JSON zero usage falls back candidatesTokenCount", 2, umZero.getInt("candidatesTokenCount"));
    }

    private static void testEstimatePromptTokensExcludesBase64Images() throws Exception {
        StringBuilder b64 = new StringBuilder(200_000);
        for (int i = 0; i < 200_000; i++) {
            b64.append('A');
        }
        String bigBase64 = b64.toString();

        // 1. Gemini inlineData
        JSONObject geminiReq = new JSONObject();
        JSONArray gParts = new JSONArray();
        gParts.put(new JSONObject().put("text", "Describe this screenshot"));
        gParts.put(new JSONObject().put("inlineData",
                new JSONObject().put("mimeType", "image/png").put("data", bigBase64)));
        geminiReq.put("contents", new JSONArray().put(new JSONObject().put("role", "user").put("parts", gParts)));
        int geminiEst = GeminiWireTranslator.estimatePromptTokens(geminiReq);
        assertTrue("Gemini 200KB base64 image estimated near 258 + text (got " + geminiEst + ")",
                geminiEst >= GeminiWireTranslator.VISION_TOKENS_PER_IMAGE && geminiEst < 500);

        // 2. OpenAI image_url (translated from Gemini)
        JSONObject oaiReq = GeminiWireTranslator.geminiToOpenAiRequest(geminiReq, "gpt-4o", true);
        int oaiEst = GeminiWireTranslator.estimatePromptTokens(oaiReq);
        assertTrue("OpenAI 200KB base64 image estimated near 258 + text (got " + oaiEst + ")",
                oaiEst >= GeminiWireTranslator.VISION_TOKENS_PER_IMAGE && oaiEst < 500);

        // 3. Anthropic base64 source (translated from Gemini)
        JSONObject anthReq = GeminiWireTranslator.geminiToAnthropicRequest(geminiReq, "claude-sonnet-4", null, true);
        int anthEst = GeminiWireTranslator.estimatePromptTokens(anthReq);
        assertTrue("Anthropic 200KB base64 image estimated near 258 + text (got " + anthEst + ")",
                anthEst >= GeminiWireTranslator.VISION_TOKENS_PER_IMAGE && anthEst < 500);

        // 4. Two images charge ~2 * 258 vision tokens
        gParts.put(new JSONObject().put("inlineData",
                new JSONObject().put("mimeType", "image/jpeg").put("data", bigBase64)));
        int twoImgEst = GeminiWireTranslator.estimatePromptTokens(geminiReq);
        assertTrue("Two images charge ~2x vision tokens (got " + twoImgEst + ")",
                twoImgEst >= 2 * GeminiWireTranslator.VISION_TOKENS_PER_IMAGE && twoImgEst < 800);

        // 5. Text-only request scales with text length
        StringBuilder txt = new StringBuilder(800);
        for (int i = 0; i < 800; i++) txt.append('x');
        JSONObject textReq = new JSONObject().put("prompt", txt.toString());
        int textEst = GeminiWireTranslator.estimatePromptTokens(textReq);
        assertTrue("800-char text request ~200 tokens (got " + textEst + ")",
                textEst >= 190 && textEst <= 260);
    }

    private static void testAnthropicCacheTokensAndSseErrorAbort() throws Exception {
        // 1. Anthropic SSE sums base + cache_creation + cache_read into promptTokenCount
        String anthCacheSse = "data: {\"type\":\"message_start\",\"message\":{\"usage\":{"
                + "\"input_tokens\":10,\"cache_creation_input_tokens\":100,\"cache_read_input_tokens\":250}}}\n\n"
                + "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"cached reply\"}}\n\n"
                + "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":40}}\n\n";
        ByteArrayOutputStream okOut = new ByteArrayOutputStream();
        GeminiWireTranslator.streamAnthropicSseToCloudCode(
                new ByteArrayInputStream(anthCacheSse.getBytes(StandardCharsets.UTF_8)), okOut, null, 10);
        String okWire = new String(okOut.toByteArray(), StandardCharsets.UTF_8);
        assertTrue("clean Anthropic stream ends with 0 terminator", okWire.endsWith("0\r\n\r\n"));
        List<JSONObject> events = extractSseResponses(okWire);
        JSONObject um = null;
        for (JSONObject ev : events) {
            if (ev.has("usageMetadata")) {
                um = ev.getJSONObject("usageMetadata");
            }
        }
        assertTrue("Anthropic SSE emitted usageMetadata", um != null);
        assertEq("Anthropic SSE summed promptTokenCount", 360, um.getInt("promptTokenCount"));
        assertEq("Anthropic SSE candidatesTokenCount", 40, um.getInt("candidatesTokenCount"));
        assertEq("Anthropic SSE totalTokenCount", 400, um.getInt("totalTokenCount"));
        assertEq("Anthropic SSE cachedContentTokenCount", 250, um.getInt("cachedContentTokenCount"));

        // 2. Anthropic JSON sums cache tokens too
        JSONObject anthJson = new JSONObject(
                "{\"content\":[{\"type\":\"text\",\"text\":\"ok\"}],\"stop_reason\":\"end_turn\","
                        + "\"usage\":{\"input_tokens\":10,\"cache_creation_input_tokens\":50,"
                        + "\"cache_read_input_tokens\":90,\"output_tokens\":20}}");
        JSONObject ccAnth = GeminiWireTranslator.convertAnthropicJsonToCloudCode(anthJson, 5);
        JSONObject anthUm = ccAnth.getJSONObject("response").getJSONObject("usageMetadata");
        assertEq("Anthropic JSON summed promptTokenCount", 150, anthUm.getInt("promptTokenCount"));
        assertEq("Anthropic JSON cachedContentTokenCount", 90, anthUm.getInt("cachedContentTokenCount"));

        // 3. Anthropic SSE type:"error" MUST throw IOException and omit 0\r\n\r\n + synthetic usage
        String anthErrSse = "data: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":10}}}\n\n"
                + "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"partial\"}}\n\n"
                + "data: {\"type\":\"error\",\"error\":{\"type\":\"overloaded_error\",\"message\":\"Overloaded\"}}\n\n";
        ByteArrayOutputStream errOut = new ByteArrayOutputStream();
        IOException caught = null;
        try {
            GeminiWireTranslator.streamAnthropicSseToCloudCode(
                    new ByteArrayInputStream(anthErrSse.getBytes(StandardCharsets.UTF_8)), errOut, null, 50);
        } catch (IOException e) {
            caught = e;
        }
        assertTrue("Anthropic SSE error threw IOException", caught != null);
        assertTrue("error message includes upstream error type",
                caught.getMessage() != null && caught.getMessage().contains("overloaded_error"));
        String errWire = new String(errOut.toByteArray(), StandardCharsets.UTF_8);
        assertFalse("Anthropic SSE error omits 0 terminator", errWire.contains("0\r\n\r\n"));
        assertFalse("Anthropic SSE error omits synthetic usageMetadata", errWire.contains("usageMetadata"));
    }

    private static void testOpenAiEofToolFlushAndTreeMapOrdering() throws Exception {
        // Out-of-order tool call indices (2, 0, 1) ending with clean EOF (NO [DONE], NO finish_reason)
        String sse = "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":2,\"id\":\"c2\",\"function\":{\"name\":\"tool_two\",\"arguments\":\"{\\\"n\\\":2}\"}}]},\"finish_reason\":null}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c0\",\"function\":{\"name\":\"tool_zero\",\"arguments\":\"{\\\"n\\\":0}\"}}]},\"finish_reason\":null}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":1,\"id\":\"c1\",\"function\":{\"name\":\"tool_one\",\"arguments\":\"{\\\"n\\\":1}\"}}]},\"finish_reason\":null}]}\n\n";

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        GeminiWireTranslator.streamOpenAiSseToCloudCode(
                new ByteArrayInputStream(sse.getBytes(StandardCharsets.UTF_8)), out, null, 40);
        String wire = new String(out.toByteArray(), StandardCharsets.UTF_8);
        assertTrue("clean EOF emits chunk terminator", wire.endsWith("0\r\n\r\n"));

        List<JSONObject> events = extractSseResponses(wire);
        List<String> names = new ArrayList<>();
        for (JSONObject ev : events) {
            JSONArray cands = ev.optJSONArray("candidates");
            if (cands == null || cands.length() == 0) continue;
            JSONArray parts = cands.getJSONObject(0).getJSONObject("content").getJSONArray("parts");
            for (int i = 0; i < parts.length(); i++) {
                JSONObject fc = parts.getJSONObject(i).optJSONObject("functionCall");
                if (fc != null) {
                    names.add(fc.getString("name"));
                }
            }
        }
        assertEq("all 3 pending tool calls flushed on EOF without [DONE]", 3, names.size());
        assertEq("TreeMap order [0]", "tool_zero", names.get(0));
        assertEq("TreeMap order [1]", "tool_one", names.get(1));
        assertEq("TreeMap order [2]", "tool_two", names.get(2));
    }

    public static void main(String[] args) throws Exception {
        testExplicitJsonNullFieldsNeverEmitLiteralNull();
        testZeroUsageTriggersFallbackAndPositiveUsagePreserved();
        testEstimatePromptTokensExcludesBase64Images();
        testAnthropicCacheTokensAndSseErrorAbort();
        testOpenAiEofToolFlushAndTreeMapOrdering();
        System.out.println("GeminiWireTranslatorTest: ALL " + passed + " ASSERTIONS PASSED");
    }
}
