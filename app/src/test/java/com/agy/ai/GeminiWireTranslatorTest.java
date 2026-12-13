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

    private static void testFifoSameNameToolCallsAndToolNameAndEmptyContent() throws Exception {
        JSONObject req = new JSONObject()
                .put("contents", new JSONArray()
                        .put(new JSONObject().put("role", "user").put("parts", new JSONArray()
                                .put(new JSONObject().put("text", "read both"))))
                        .put(new JSONObject().put("role", "model").put("parts", new JSONArray()
                                .put(new JSONObject().put("functionCall", new JSONObject()
                                        .put("name", "read_file").put("id", "call_first")
                                        .put("args", new JSONObject().put("path", "a.txt"))))
                                .put(new JSONObject().put("functionCall", new JSONObject()
                                        .put("name", "read_file").put("id", "call_second")
                                        .put("args", new JSONObject().put("path", "b.txt"))))))
                        .put(new JSONObject().put("role", "user").put("parts", new JSONArray()
                                .put(new JSONObject().put("functionResponse", new JSONObject()
                                        .put("name", "read_file")
                                        .put("response", new JSONObject().put("text", "A"))))
                                .put(new JSONObject().put("functionResponse", new JSONObject()
                                        .put("name", "read_file")
                                        .put("response", new JSONObject().put("text", "B")))))));
        JSONObject oai = GeminiWireTranslator.geminiToOpenAiRequest(req, "local-model", false, null, "custom");
        JSONArray msgs = oai.getJSONArray("messages");
        JSONObject asst = msgs.getJSONObject(1);
        assertEq("assistant tool-call content is empty string not null", "", asst.getString("content"));
        assertFalse("assistant tool-call content is not JSONObject.NULL", asst.isNull("content"));

        JSONObject t1 = msgs.getJSONObject(2);
        JSONObject t2 = msgs.getJSONObject(3);
        assertEq("FIFO first tool_call_id", "call_first", t1.getString("tool_call_id"));
        assertEq("FIFO first tool name", "read_file", t1.getString("name"));
        assertEq("FIFO second tool_call_id", "call_second", t2.getString("tool_call_id"));
        assertEq("FIFO second tool name", "read_file", t2.getString("name"));

        // Also check model-turn functionResponse gets name
        JSONObject modelFrReq = new JSONObject()
                .put("contents", new JSONArray()
                        .put(new JSONObject().put("role", "model").put("parts", new JSONArray()
                                .put(new JSONObject().put("functionCall", new JSONObject()
                                        .put("name", "grep").put("id", "g1")
                                        .put("args", new JSONObject())))
                                .put(new JSONObject().put("functionResponse", new JSONObject()
                                        .put("name", "grep")
                                        .put("response", new JSONObject().put("ok", true)))))));
        JSONArray mMsgs = GeminiWireTranslator.geminiToOpenAiRequest(modelFrReq, "m", false, null, "custom")
                .getJSONArray("messages");
        assertEq("model-turn tool_call_id matched FIFO", "g1", mMsgs.getJSONObject(1).getString("tool_call_id"));
        assertEq("model-turn tool msg includes name", "grep", mMsgs.getJSONObject(1).getString("name"));
    }

    private static void testStrictMalformedToolArgsSkippedInSseAndNonStream() throws Exception {
        assertTrue("null rawArgs -> empty JSONObject", GeminiWireTranslator.parseStrictToolArgs(null) != null);
        assertTrue("blank rawArgs -> empty JSONObject", GeminiWireTranslator.parseStrictToolArgs("   ") != null);
        assertTrue("malformed rawArgs -> null", GeminiWireTranslator.parseStrictToolArgs("{broken") == null);

        // Non-stream
        JSONObject resp = new JSONObject()
                .put("choices", new JSONArray().put(new JSONObject()
                        .put("finish_reason", "tool_calls")
                        .put("message", new JSONObject().put("tool_calls", new JSONArray()
                                .put(new JSONObject().put("id", "tc1").put("function", new JSONObject()
                                        .put("name", "bad_tool").put("arguments", "{not json")))))));
        JSONObject cc = GeminiWireTranslator.convertOpenAiJsonToCloudCode(resp);
        JSONArray parts = cc.getJSONObject("response").getJSONArray("candidates")
                .getJSONObject(0).getJSONObject("content").getJSONArray("parts");
        assertFalse("non-stream malformed args omits functionCall", parts.getJSONObject(0).has("functionCall"));
        assertEq("non-stream malformed args emits skip text",
                "[Tool call 'bad_tool' skipped: malformed JSON arguments from model]",
                parts.getJSONObject(0).getString("text"));

        // SSE
        String sse = "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"tc2\",\"function\":{\"name\":\"bad_sse\",\"arguments\":\"{bad\"}}]},\"finish_reason\":\"tool_calls\"}]}\n\n"
                + "data: [DONE]\n\n";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        GeminiWireTranslator.streamOpenAiSseToCloudCode(
                new ByteArrayInputStream(sse.getBytes(StandardCharsets.UTF_8)), out, null, 10);
        List<JSONObject> events = extractSseResponses(new String(out.toByteArray(), StandardCharsets.UTF_8));
        boolean foundSkip = false;
        boolean foundFc = false;
        for (JSONObject ev : events) {
            JSONArray cands = ev.optJSONArray("candidates");
            if (cands == null || cands.length() == 0) continue;
            JSONArray ep = cands.getJSONObject(0).getJSONObject("content").getJSONArray("parts");
            for (int i = 0; i < ep.length(); i++) {
                JSONObject p = ep.getJSONObject(i);
                if (p.has("functionCall")) foundFc = true;
                if ("[Tool call 'bad_sse' skipped: malformed JSON arguments from model]".equals(p.optString("text"))) {
                    foundSkip = true;
                }
            }
        }
        assertFalse("SSE malformed args omits functionCall", foundFc);
        assertTrue("SSE malformed args emits skip text", foundSkip);
    }

    private static void testToolConfigAndResponseSchemaForwarding() throws Exception {
        JSONObject base = new JSONObject().put("contents", new JSONArray()
                .put(new JSONObject().put("role", "user").put("parts", new JSONArray()
                        .put(new JSONObject().put("text", "hi")))));

        // NONE
        JSONObject noneReq = new JSONObject(base.toString()).put("toolConfig", new JSONObject()
                .put("functionCallingConfig", new JSONObject().put("mode", "NONE")));
        assertEq("toolConfig NONE -> none", "none",
                GeminiWireTranslator.geminiToOpenAiRequest(noneReq, "m", false, null, "custom").getString("tool_choice"));

        // AUTO
        JSONObject autoReq = new JSONObject(base.toString()).put("tool_config", new JSONObject()
                .put("function_calling_config", new JSONObject().put("mode", "AUTO")));
        assertEq("tool_config AUTO -> auto", "auto",
                GeminiWireTranslator.geminiToOpenAiRequest(autoReq, "m", false, null, "custom").getString("tool_choice"));

        // ANY with 1 allowed
        JSONObject anyOneReq = new JSONObject(base.toString()).put("toolConfig", new JSONObject()
                .put("functionCallingConfig", new JSONObject().put("mode", "ANY")
                        .put("allowedFunctionNames", new JSONArray().put("read_file"))));
        JSONObject choiceOne = GeminiWireTranslator.geminiToOpenAiRequest(anyOneReq, "m", false, null, "custom")
                .getJSONObject("tool_choice");
        assertEq("ANY(1) type", "function", choiceOne.getString("type"));
        assertEq("ANY(1) function name", "read_file", choiceOne.getJSONObject("function").getString("name"));

        // ANY with 2 allowed -> required
        JSONObject anyTwoReq = new JSONObject(base.toString()).put("toolConfig", new JSONObject()
                .put("functionCallingConfig", new JSONObject().put("mode", "ANY")
                        .put("allowedFunctionNames", new JSONArray().put("read_file").put("grep"))));
        assertEq("ANY(2) -> required", "required",
                GeminiWireTranslator.geminiToOpenAiRequest(anyTwoReq, "m", false, null, "custom").getString("tool_choice"));

        // responseMimeType without schema -> json_object
        JSONObject jsonObjReq = new JSONObject(base.toString()).put("generationConfig", new JSONObject()
                .put("responseMimeType", "application/json"));
        assertEq("json_object format", "json_object",
                GeminiWireTranslator.geminiToOpenAiRequest(jsonObjReq, "m", false, null, "custom")
                        .getJSONObject("response_format").getString("type"));

        // responseMimeType with responseSchema -> json_schema normalized
        JSONObject schemaReq = new JSONObject(base.toString()).put("generation_config", new JSONObject()
                .put("response_mime_type", "application/json")
                .put("response_schema", new JSONObject().put("type", "OBJECT")
                        .put("properties", new JSONObject()
                                .put("ans", new JSONObject().put("type", "STRING")))));
        JSONObject rf = GeminiWireTranslator.geminiToOpenAiRequest(schemaReq, "m", false, null, "custom")
                .getJSONObject("response_format");
        assertEq("json_schema format type", "json_schema", rf.getString("type"));
        assertEq("json_schema name", "response", rf.getJSONObject("json_schema").getString("name"));
        assertEq("normalized schema type", "object",
                rf.getJSONObject("json_schema").getJSONObject("schema").getString("type"));
        assertEq("normalized nested schema type", "string",
                rf.getJSONObject("json_schema").getJSONObject("schema")
                        .getJSONObject("properties").getJSONObject("ans").getString("type"));
    }

    private static void testSanitizeOpenAiMessages() throws Exception {
        JSONObject req = new JSONObject().put("messages", new JSONArray()
                .put(new JSONObject().put("role", "tool").put("tool_call_id", "orphan").put("content", "drop me"))
                .put(new JSONObject().put("role", "assistant").put("content", "")
                        .put("tool_calls", new JSONArray()
                                .put(new JSONObject().put("id", "c1").put("type", "function")
                                        .put("function", new JSONObject().put("name", "a").put("arguments", "{bad")))
                                .put(new JSONObject().put("id", "c2").put("type", "function")
                                        .put("function", new JSONObject().put("name", "b").put("arguments", "")))))
                .put(new JSONObject().put("role", "tool").put("tool_call_id", "c1").put("content", "")));
        GeminiWireTranslator.sanitizeOpenAiMessages(req);
        JSONArray msgs = req.getJSONArray("messages");
        assertEq("sanitized length (assistant + c1 + synthetic c2)", 3, msgs.length());
        JSONArray tcs = msgs.getJSONObject(0).getJSONArray("tool_calls");
        assertEq("malformed args repaired to {}", "{}", tcs.getJSONObject(0).getJSONObject("function").getString("arguments"));
        assertEq("blank args repaired to {}", "{}", tcs.getJSONObject(1).getJSONObject("function").getString("arguments"));
        assertEq("empty tool content filled", "(no output)", msgs.getJSONObject(1).getString("content"));
        assertEq("dangling tool_call gets synthetic output", "c2", msgs.getJSONObject(2).getString("tool_call_id"));
    }

    private static void testCompactOpenAiRequestForLocal() throws Exception {
        StringBuilder longDesc = new StringBuilder();
        for (int i = 0; i < 250; i++) longDesc.append('x');
        JSONArray tools = new JSONArray();
        // Add 25 filler tools first, then 5 priority tools at the end
        for (int i = 0; i < 25; i++) {
            tools.put(new JSONObject().put("type", "function").put("function", new JSONObject()
                    .put("name", "misc_tool_" + i)
                    .put("description", longDesc.toString())
                    .put("parameters", new JSONObject().put("type", "object")
                            .put("properties", new JSONObject().put("p", new JSONObject()
                                    .put("type", "string").put("description", longDesc.toString()))))));
        }
        String[] prio = new String[]{"read_file", "write_file", "edit_file", "run_command", "grep"};
        for (String name : prio) {
            tools.put(new JSONObject().put("type", "function").put("function", new JSONObject()
                    .put("name", name).put("description", longDesc.toString())));
        }
        JSONObject req = new JSONObject().put("tools", tools);
        GeminiWireTranslator.compactOpenAiRequestForLocal(req, 10);
        JSONArray outTools = req.getJSONArray("tools");
        assertEq("tools capped at 10", 10, outTools.length());
        assertEq("priority tool retained first", "read_file", outTools.getJSONObject(0).getJSONObject("function").getString("name"));
        assertEq("priority tool grep retained", "grep", outTools.getJSONObject(4).getJSONObject("function").getString("name"));
        int dLen = outTools.getJSONObject(0).getJSONObject("function").getString("description").length();
        assertTrue("tool description truncated <= 160", dLen <= 160);
        int nestedLen = outTools.getJSONObject(5).getJSONObject("function")
                .getJSONObject("parameters").getJSONObject("properties").getJSONObject("p")
                .getString("description").length();
        assertTrue("nested param description truncated <= 160", nestedLen <= 160);

        // Min cap of 8
        JSONObject reqMin = new JSONObject().put("tools", tools);
        GeminiWireTranslator.compactOpenAiRequestForLocal(reqMin, 3);
        assertEq("maxTools min clamped to 8", 8, reqMin.getJSONArray("tools").length());

        // Forced tool_choice function is preserved even when non-priority and past cap
        JSONArray toolsWithForced = new JSONArray();
        for (int i = 0; i < 15; i++) {
            toolsWithForced.put(new JSONObject().put("type", "function").put("function", new JSONObject()
                    .put("name", "read_file_" + i).put("description", "prio")));
        }
        toolsWithForced.put(new JSONObject().put("type", "function").put("function", new JSONObject()
                .put("name", "my_special_tool").put("description", "forced")));
        JSONObject reqForced = new JSONObject()
                .put("tools", toolsWithForced)
                .put("tool_choice", new JSONObject().put("type", "function")
                        .put("function", new JSONObject().put("name", "my_special_tool")));
        GeminiWireTranslator.compactOpenAiRequestForLocal(reqForced, 8);
        JSONArray outForced = reqForced.getJSONArray("tools");
        assertEq("forced tool_choice cap respected", 8, outForced.length());
        assertEq("forced tool_choice retained at index 0", "my_special_tool",
                outForced.getJSONObject(0).getJSONObject("function").getString("name"));
    }

    private static void testStrictToolArgsRejectsTrailingGarbageAndNonObjects() throws Exception {
        assertTrue("trailing garbage rejected",
                GeminiWireTranslator.parseStrictToolArgs("{\"a\":1} trailing") == null);
        assertTrue("concatenated objects rejected",
                GeminiWireTranslator.parseStrictToolArgs("{\"a\":1}{\"b\":2}") == null);
        assertTrue("json array rejected",
                GeminiWireTranslator.parseStrictToolArgs("[1,2,3]") == null);
        assertTrue("json string rejected",
                GeminiWireTranslator.parseStrictToolArgs("\"hello\"") == null);
        JSONObject ok = GeminiWireTranslator.parseStrictToolArgs("  {\"a\":1}  ");
        assertTrue("valid object with whitespace accepted", ok != null && ok.getInt("a") == 1);
    }

    private static void testExplicitFrIdDequeuesPendingAndNullResponseAndFileData() throws Exception {
        JSONObject req = new JSONObject()
                .put("contents", new JSONArray()
                        .put(new JSONObject().put("role", "model").put("parts", new JSONArray()
                                .put(new JSONObject().put("functionCall", new JSONObject()
                                        .put("name", "read_file").put("id", "call_1")
                                        .put("args", new JSONObject().put("path", "a"))))
                                .put(new JSONObject().put("functionCall", new JSONObject()
                                        .put("name", "read_file").put("id", "call_2")
                                        .put("args", new JSONObject().put("path", "b"))))))
                        .put(new JSONObject().put("role", "user").put("parts", new JSONArray()
                                .put(new JSONObject().put("functionResponse", new JSONObject()
                                        .put("name", "read_file").put("id", "call_1")
                                        .put("response", JSONObject.NULL)))
                                .put(new JSONObject().put("functionResponse", new JSONObject()
                                        .put("name", "read_file")
                                        .put("response", new JSONObject().put("ok", true))))
                                .put(new JSONObject().put("fileData", new JSONObject()
                                        .put("mimeType", "application/pdf")
                                        .put("fileUri", "gs://bucket/doc.pdf"))))));
        JSONObject oai = GeminiWireTranslator.geminiToOpenAiRequest(req, "m", false, null, "custom");
        JSONArray msgs = oai.getJSONArray("messages");
        assertEq("explicit call_1 matched", "call_1", msgs.getJSONObject(1).getString("tool_call_id"));
        assertEq("null response becomes {} not 'null'", "{}", msgs.getJSONObject(1).getString("content"));
        assertEq("id-less second response gets call_2 not duplicate call_1",
                "call_2", msgs.getJSONObject(2).getString("tool_call_id"));
        assertTrue("fileData emitted as text note",
                msgs.getJSONObject(3).getString("content").contains("application/pdf"));
    }

    private static void testStripUnsupportedMediaForTextOnlyModel() throws Exception {
        JSONObject req = new JSONObject().put("messages", new JSONArray()
                .put(new JSONObject().put("role", "user").put("content", new JSONArray()
                        .put(new JSONObject().put("type", "text").put("text", "Describe this"))
                        .put(new JSONObject().put("type", "image_url").put("image_url",
                                new JSONObject().put("url", "data:image/png;base64,AAAA")))))
                .put(new JSONObject().put("role", "user").put("content", new JSONArray()
                        .put(new JSONObject().put("type", "image_url").put("image_url",
                                new JSONObject().put("url", "data:image/jpeg;base64,BBBB")))))
                .put(new JSONObject().put("role", "user").put("content", "Plain text stays intact")));
        GeminiWireTranslator.stripUnsupportedMediaForTextOnlyModel(req);
        JSONArray msgs = req.getJSONArray("messages");
        assertTrue("mixed text+image collapsed to String", msgs.getJSONObject(0).get("content") instanceof String);
        String c0 = msgs.getJSONObject(0).getString("content");
        assertTrue("mixed message keeps text", c0.contains("Describe this"));
        assertTrue("mixed message notes omitted image", c0.contains("Image omitted"));
        assertFalse("mixed message strips base64 payload", c0.contains("AAAA"));
        assertTrue("image-only collapsed to non-empty String", msgs.getJSONObject(1).get("content") instanceof String);
        assertTrue("image-only has placeholder", msgs.getJSONObject(1).getString("content").contains("Image omitted"));
        assertEq("plain text unchanged", "Plain text stays intact", msgs.getJSONObject(2).getString("content"));
    }

    private static void testSanitizeOpenAiMessagesNullAndObjectArgsHardening() throws Exception {
        JSONObject req = new JSONObject().put("messages", new JSONArray()
                .put(new JSONObject().put("role", "assistant").put("content", JSONObject.NULL)
                        .put("tool_calls", new JSONArray()
                                .put(new JSONObject().put("id", JSONObject.NULL).put("type", "function")
                                        .put("function", new JSONObject().put("name", "f1")
                                                .put("arguments", new JSONObject().put("k", "v"))))
                                .put(new JSONObject().put("id", "c_bad").put("type", "function")
                                        .put("function", new JSONObject().put("name", "f2")
                                                .put("arguments", "{\"x\":1} garbage")))))
                .put(new JSONObject().put("role", "tool").put("tool_call_id", JSONObject.NULL).put("content", "drop")));
        GeminiWireTranslator.sanitizeOpenAiMessages(req);
        JSONArray msgs = req.getJSONArray("messages");
        JSONObject asst = msgs.getJSONObject(0);
        assertEq("assistant null content normalized to empty string", "", asst.getString("content"));
        JSONArray tcs = asst.getJSONArray("tool_calls");
        String genId = tcs.getJSONObject(0).getString("id");
        assertFalse("null tc id never becomes literal 'null'", "null".equals(genId) || genId.isEmpty());
        assertTrue("JSONObject args normalized to String", tcs.getJSONObject(0).getJSONObject("function").get("arguments") instanceof String);
        assertEq("trailing garbage args repaired to {}", "{}", tcs.getJSONObject(1).getJSONObject("function").getString("arguments"));
        // 1 assistant + 2 synthetic tool outputs (null tool_call_id orphan dropped)
        assertEq("orphan null tool dropped and 2 synthetics added", 3, msgs.length());
        assertEq("synthetic for generated id", genId, msgs.getJSONObject(1).getString("tool_call_id"));
        assertEq("synthetic for c_bad", "c_bad", msgs.getJSONObject(2).getString("tool_call_id"));
    }

    private static void testOpenAiSseErrorChunkedNameAndOverflowGuards() throws Exception {
        // 1. Mid-stream OpenAI SSE error throws IOException and does not emit clean chunk terminator
        String errSse = "data: {\"error\":{\"type\":\"exceed_context_size_error\",\"message\":\"context full\"}}\n\n";
        ByteArrayOutputStream errOut = new ByteArrayOutputStream();
        boolean threw = false;
        try {
            GeminiWireTranslator.streamOpenAiSseToCloudCode(
                    new ByteArrayInputStream(errSse.getBytes(StandardCharsets.UTF_8)), errOut, null, 10);
        } catch (java.io.IOException ioe) {
            threw = ioe.getMessage() != null && ioe.getMessage().contains("exceed_context_size_error");
        }
        assertTrue("OpenAI SSE error throws IOException with detail", threw);
        assertFalse("OpenAI SSE error omits clean 0-chunk terminator",
                new String(errOut.toByteArray(), StandardCharsets.UTF_8).endsWith("0\r\n\r\n"));

        // 2. UTF-8 BOM + chunked tool name + repeated tool name
        String chunkedSse = "\uFEFFdata: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"tc_1\",\"function\":{\"name\":\"read_\",\"arguments\":\"{\\\"p\\\":\"}},{\"index\":1,\"id\":\"tc_2\",\"function\":{\"name\":\"grep\",\"arguments\":\"{\\\"q\\\":\"}}]}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"name\":\"file\",\"arguments\":\"\\\"a\\\"}\"}},{\"index\":1,\"function\":{\"name\":\"grep\",\"arguments\":\"\\\"hi\\\"}\"}}]},\"finish_reason\":\"tool_calls\"}]}\n\n"
                + "data: [DONE]\n\n";
        ByteArrayOutputStream chunkOut = new ByteArrayOutputStream();
        GeminiWireTranslator.streamOpenAiSseToCloudCode(
                new ByteArrayInputStream(chunkedSse.getBytes(StandardCharsets.UTF_8)), chunkOut, null, 10);
        List<JSONObject> events = extractSseResponses(new String(chunkOut.toByteArray(), StandardCharsets.UTF_8));
        JSONArray parts = events.get(0).getJSONArray("candidates").getJSONObject(0)
                .getJSONObject("content").getJSONArray("parts");
        assertEq("chunked tool name concatenated", "read_file",
                parts.getJSONObject(0).getJSONObject("functionCall").getString("name"));
        assertEq("repeated tool name not duplicated", "grep",
                parts.getJSONObject(1).getJSONObject("functionCall").getString("name"));

        // 3. Tool-call arguments overflow (> MAX_TOOL_ARGS_CHARS) skipped cleanly without OOM
        StringBuilder hugeFrag = new StringBuilder();
        for (int i = 0; i < 65536; i++) hugeFrag.append('a');
        String fragJson = hugeFrag.toString();
        StringBuilder overflowSse = new StringBuilder();
        overflowSse.append("data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"tc_big\",\"function\":{\"name\":\"write_file\",\"arguments\":\"{\\\"s\\\":\\\"\"}}]}}]}\n\n");
        for (int k = 0; k < 18; k++) {
            overflowSse.append("data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"").append(fragJson).append("\"}}]}}]}\n\n");
        }
        overflowSse.append("data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\ndata: [DONE]\n\n");
        ByteArrayOutputStream ovOut = new ByteArrayOutputStream();
        GeminiWireTranslator.streamOpenAiSseToCloudCode(
                new ByteArrayInputStream(overflowSse.toString().getBytes(StandardCharsets.UTF_8)), ovOut, null, 10);
        List<JSONObject> ovEvents = extractSseResponses(new String(ovOut.toByteArray(), StandardCharsets.UTF_8));
        JSONObject ovPart = ovEvents.get(0).getJSONArray("candidates").getJSONObject(0)
                .getJSONObject("content").getJSONArray("parts").getJSONObject(0);
        assertFalse("overflowed tool call omits functionCall", ovPart.has("functionCall"));
        assertTrue("overflowed tool call emits size limit note",
                ovPart.getString("text").contains("exceeded size limit"));

        // 4. Non-stream skips empty-name tool call
        JSONObject emptyNameResp = new JSONObject().put("choices", new JSONArray().put(new JSONObject()
                .put("finish_reason", "tool_calls")
                .put("message", new JSONObject().put("tool_calls", new JSONArray()
                        .put(new JSONObject().put("id", "tc0").put("function",
                                new JSONObject().put("name", "   ").put("arguments", "{}")))))));
        JSONObject emptyCc = GeminiWireTranslator.convertOpenAiJsonToCloudCode(emptyNameResp);
        assertEq("empty-name tool call skipped in non-stream", 0,
                emptyCc.getJSONObject("response").getJSONArray("candidates").getJSONObject(0)
                        .getJSONObject("content").getJSONArray("parts").length());
    }

    private static void testNormalizeSchemaTypesCoercesProtoStringsAndPreservesProps() throws Exception {
        JSONObject raw = new JSONObject()
                .put("type", "OBJECT")
                .put("nullable", true)
                .put("propertyOrdering", new JSONArray().put("steps").put("createdAt"))
                .put("minProperties", "0")
                .put("maxProperties", "-5")
                .put("properties", new JSONObject()
                        .put("steps", new JSONObject()
                                .put("type", "ARRAY")
                                .put("maxItems", "12")
                                .put("minItems", "1")
                                .put("format", "enum")
                                .put("items", new JSONObject()
                                        .put("type", "STRING")
                                        .put("maxLength", "256")
                                        .put("minLength", "abc")))
                        .put("score", new JSONObject()
                                .put("type", "NUMBER")
                                .put("minimum", "0")
                                .put("maximum", "100")
                                .put("multipleOf", "0.5")
                                .put("format", "float"))
                        .put("badMult", new JSONObject()
                                .put("type", "INTEGER")
                                .put("format", "int32")
                                .put("multipleOf", "0"))
                        .put("createdAt", new JSONObject()
                                .put("type", "STRING")
                                .put("format", "date-time"))
                        .put("conflict", new JSONObject()
                                .put("type", "ARRAY")
                                .put("minItems", "5")
                                .put("maxItems", "2"))
                        // Tool properties literally named like schema keywords must be preserved
                        .put("nullable", new JSONObject().put("type", "BOOLEAN"))
                        .put("maxItems", new JSONObject().put("type", "INTEGER"))
                        .put("format", new JSONObject().put("type", "STRING")));

        JSONObject norm = (JSONObject) GeminiWireTranslator.normalizeSchemaTypes(raw);
        assertEq("root type lowercased", "object", norm.getString("type"));
        assertFalse("root nullable omitted", norm.has("nullable"));
        assertFalse("root propertyOrdering omitted", norm.has("propertyOrdering"));
        assertTrue("minProperties coerced to Number", norm.get("minProperties") instanceof Number);
        assertEq("minProperties value", 0L, ((Number) norm.get("minProperties")).longValue());
        assertFalse("negative maxProperties omitted", norm.has("maxProperties"));

        JSONObject props = norm.getJSONObject("properties");
        JSONObject steps = props.getJSONObject("steps");
        assertTrue("maxItems coerced to Number", steps.get("maxItems") instanceof Number);
        assertEq("maxItems value", 12L, ((Number) steps.get("maxItems")).longValue());
        assertTrue("minItems coerced to Number", steps.get("minItems") instanceof Number);
        assertEq("minItems value", 1L, ((Number) steps.get("minItems")).longValue());
        assertFalse("proto format=enum omitted", steps.has("format"));
        assertEq("nested maxLength coerced", 256L, ((Number) steps.getJSONObject("items").get("maxLength")).longValue());
        assertFalse("invalid minLength omitted", steps.getJSONObject("items").has("minLength"));

        JSONObject score = props.getJSONObject("score");
        assertEq("minimum coerced", 0L, ((Number) score.get("minimum")).longValue());
        assertEq("maximum coerced", 100L, ((Number) score.get("maximum")).longValue());
        assertEq("multipleOf coerced", 0.5, ((Number) score.get("multipleOf")).doubleValue());
        assertFalse("proto format=float omitted", score.has("format"));

        JSONObject badMult = props.getJSONObject("badMult");
        assertFalse("proto format=int32 omitted", badMult.has("format"));
        assertFalse("zero multipleOf omitted", badMult.has("multipleOf"));

        assertEq("standard format date-time preserved", "date-time", props.getJSONObject("createdAt").getString("format"));
        assertFalse("conflicting maxItems dropped", props.getJSONObject("conflict").has("maxItems"));
        assertEq("minItems kept on conflict", 5L, ((Number) props.getJSONObject("conflict").get("minItems")).longValue());

        assertTrue("property named nullable preserved", props.has("nullable"));
        assertTrue("property named maxItems preserved", props.has("maxItems"));
        assertTrue("property named format preserved", props.has("format"));
    }

    public static void main(String[] args) throws Exception {
        testExplicitJsonNullFieldsNeverEmitLiteralNull();
        testZeroUsageTriggersFallbackAndPositiveUsagePreserved();
        testEstimatePromptTokensExcludesBase64Images();
        testAnthropicCacheTokensAndSseErrorAbort();
        testOpenAiEofToolFlushAndTreeMapOrdering();
        testFifoSameNameToolCallsAndToolNameAndEmptyContent();
        testStrictMalformedToolArgsSkippedInSseAndNonStream();
        testToolConfigAndResponseSchemaForwarding();
        testSanitizeOpenAiMessages();
        testCompactOpenAiRequestForLocal();
        testStrictToolArgsRejectsTrailingGarbageAndNonObjects();
        testExplicitFrIdDequeuesPendingAndNullResponseAndFileData();
        testStripUnsupportedMediaForTextOnlyModel();
        testSanitizeOpenAiMessagesNullAndObjectArgsHardening();
        testOpenAiSseErrorChunkedNameAndOverflowGuards();
        testNormalizeSchemaTypesCoercesProtoStringsAndPreservesProps();
        testCompactOpenAiRequestForLocalTrimsSystemToolsAndHistoryToBudget();
        testStageCRoleAlternationUserRequestTailKvStabilityAndDefaultClamp();
        testNormalizeSchemaTypesDeepNestingNoStackOverflow();
        testOpenAiSseKeepaliveAndNonThinkingFallback();
        System.out.println("GeminiWireTranslatorTest: ALL " + passed + " ASSERTIONS PASSED");
    }

    private static void testCompactOpenAiRequestForLocalTrimsSystemToolsAndHistoryToBudget() throws Exception {
        StringBuilder filler = new StringBuilder();
        for (int i = 0; i < 400; i++) {
            filler.append("Skill entry ").append(i).append(": detailed description of capability.\n");
        }
        String sysText = "<identity>You are Antigravity.</identity>\n"
                + "<skills>\n" + filler + "</skills>\n"
                + "<featured_plugins>\n" + filler + "</featured_plugins>\n"
                + "<slash_commands>/compact /plan</slash_commands>\n"
                + "<mcp_servers>server-a server-b</mcp_servers>\n"
                + "<user_rules>Always follow user rules.</user_rules>\n"
                + "<guidelines>Keep answers concise.</guidelines>";

        JSONArray tools = new JSONArray();
        for (int i = 0; i < 20; i++) {
            JSONObject props = new JSONObject();
            props.put("arg" + i, new JSONObject().put("type", "string").put("description", "desc " + filler.substring(0, 220)));
            tools.put(new JSONObject()
                    .put("type", "function")
                    .put("function", new JSONObject()
                            .put("name", i == 0 ? "read_file" : "custom_tool_" + i)
                            .put("description", "Tool desc " + filler.substring(0, 220))
                            .put("parameters", new JSONObject().put("type", "object").put("properties", props))));
        }

        JSONArray messages = new JSONArray()
                .put(new JSONObject().put("role", "system").put("content", sysText))
                .put(new JSONObject().put("role", "user").put("content", "Old turn 1: " + filler.substring(0, 600)))
                .put(new JSONObject().put("role", "assistant").put("content", "Old reply 1: " + filler.substring(0, 600)))
                .put(new JSONObject().put("role", "user").put("content", "Latest user question"));

        JSONObject req = new JSONObject()
                .put("model", "qwen3-1.7b")
                .put("max_tokens", 4096)
                .put("tool_choice", "auto")
                .put("messages", messages)
                .put("tools", tools);

        GeminiWireTranslator.compactOpenAiRequestForLocal(req, 24, 8192);

        String compactedSys = req.getJSONArray("messages").getJSONObject(0).getString("content");
        assertTrue("identity preserved", compactedSys.contains("You are Antigravity."));
        assertTrue("guidelines preserved", compactedSys.contains("Keep answers concise."));
        assertTrue("skills stripped", !compactedSys.contains("<skills>"));
        assertTrue("featured_plugins stripped", !compactedSys.contains("<featured_plugins>"));
        assertTrue("slash_commands stripped", !compactedSys.contains("<slash_commands>"));
        assertTrue("mcp_servers stripped", !compactedSys.contains("<mcp_servers>"));

        int lastIdx = req.getJSONArray("messages").length() - 1;
        String latest = req.getJSONArray("messages").getJSONObject(lastIdx).getString("content");
        assertEq("latest user message retained", "Latest user question", latest);

        int approxTokens = (req.toString().length() + 2) / 3;
        assertTrue("compacted request fits under 8192 tokens: " + approxTokens, approxTokens < 8192);
        assertTrue("max_tokens stays positive and safe", req.getInt("max_tokens") >= 256 && req.getInt("max_tokens") < 8192);

        // Verify empty-tool cleanup removes auto/required tool_choice
        String hugeSys = "<identity>Hi</identity>\n" + filler + filler + filler + filler;
        JSONObject reqDropTools = new JSONObject()
                .put("max_tokens", 2048)
                .put("tool_choice", "auto")
                .put("messages", new JSONArray()
                        .put(new JSONObject().put("role", "system").put("content", hugeSys))
                        .put(new JSONObject().put("role", "user").put("content", "Hello")))
                .put("tools", new JSONArray().put(new JSONObject()
                        .put("type", "function")
                        .put("function", new JSONObject()
                                .put("name", "big_tool")
                                .put("description", filler.toString())
                                .put("parameters", new JSONObject().put("type", "object").put("properties", new JSONObject()
                                        .put("x", new JSONObject().put("type", "string").put("description", filler.toString())))))));
        GeminiWireTranslator.compactOpenAiRequestForLocal(reqDropTools, 24, 2048);
        JSONArray remainingTools = reqDropTools.optJSONArray("tools");
        if (remainingTools == null || remainingTools.length() == 0) {
            assertTrue("tool_choice removed when tools emptied", !reqDropTools.has("tool_choice"));
        }

        // Verify 2-arg overload keeps backward compatibility (strips XML blocks without budget drop)
        JSONObject req2Arg = new JSONObject()
                .put("messages", new JSONArray()
                        .put(new JSONObject().put("role", "system").put("content", "<identity>Keep</identity><skills>Drop</skills>"))
                        .put(new JSONObject().put("role", "user").put("content", "Ping")));
        GeminiWireTranslator.compactOpenAiRequestForLocal(req2Arg, 12);
        String sys2 = req2Arg.getJSONArray("messages").getJSONObject(0).getString("content");
        assertTrue("2-arg strips skills", !sys2.contains("<skills>") && sys2.contains("Keep"));
    }

    private static void testStageCRoleAlternationUserRequestTailKvStabilityAndDefaultClamp() throws Exception {
        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 300; i++) {
            big.append("filler context line ").append(i).append(" with json {\"k\":\"v\",\"idx\":").append(i).append("}\n");
        }

        // 1. Multi-turn with tool calls: dropping old turn drops COMPLETE turn group,
        //    never leaves system -> assistant or 0 non-system messages.
        JSONArray tc1 = new JSONArray().put(new JSONObject()
                .put("id", "call_old_1")
                .put("type", "function")
                .put("function", new JSONObject().put("name", "read_file").put("arguments", "{\"path\":\"a.txt\"}")));
        JSONArray tc2 = new JSONArray().put(new JSONObject()
                .put("id", "call_new_2")
                .put("type", "function")
                .put("function", new JSONObject().put("name", "read_file").put("arguments", "{\"path\":\"b.txt\"}")));
        JSONArray msgsMulti = new JSONArray()
                .put(new JSONObject().put("role", "system").put("content", "<identity>Sys</identity>"))
                .put(new JSONObject().put("role", "user").put("content", "Old user 1 " + big))
                .put(new JSONObject().put("role", "assistant").put("content", "").put("tool_calls", tc1))
                .put(new JSONObject().put("role", "tool").put("tool_call_id", "call_old_1").put("content", "old result " + big))
                .put(new JSONObject().put("role", "assistant").put("content", "old final reply " + big))
                .put(new JSONObject().put("role", "user").put("content", "Current user request"))
                .put(new JSONObject().put("role", "assistant").put("content", "").put("tool_calls", tc2))
                .put(new JSONObject().put("role", "tool").put("tool_call_id", "call_new_2").put("content", "fresh tool result"));
        JSONObject reqMulti = new JSONObject().put("model", "qwen3-1.7b").put("messages", msgsMulti);
        // Also omit max_tokens (requestedOut == 0) to verify C4 ALWAYS clamps/sets bounded max_tokens!
        GeminiWireTranslator.compactOpenAiRequestForLocal(reqMulti, 16, 4096);

        JSONArray outMulti = reqMulti.getJSONArray("messages");
        assertTrue("at least system + user remain", outMulti.length() >= 2);
        assertEq("first message is system", "system", outMulti.getJSONObject(0).getString("role"));
        assertEq("first non-system message is user (never system -> assistant)",
                "user", outMulti.getJSONObject(1).getString("role"));
        assertTrue("current user preserved", outMulti.getJSONObject(1).getString("content").contains("Current user request"));
        assertTrue("max_tokens set & bounded even when omitted",
                reqMulti.has("max_tokens") && reqMulti.getInt("max_tokens") >= 128 && reqMulti.getInt("max_tokens") < 4096);

        // 2. Single trailing tool exchange with huge payload: never leaves 0 non-system messages!
        JSONArray msgsSingleTool = new JSONArray()
                .put(new JSONObject().put("role", "system").put("content", "<identity>Sys</identity>"))
                .put(new JSONObject().put("role", "user").put("content", "Inspect file " + big))
                .put(new JSONObject().put("role", "assistant").put("content", "").put("tool_calls", tc2))
                .put(new JSONObject().put("role", "tool").put("tool_call_id", "call_new_2").put("content", "huge output " + big + big));
        JSONObject reqSingleTool = new JSONObject().put("model", "qwen3-1.7b").put("messages", msgsSingleTool);
        GeminiWireTranslator.compactOpenAiRequestForLocal(reqSingleTool, 16, 4096);
        JSONArray outSingle = reqSingleTool.getJSONArray("messages");
        assertTrue("single tool turn retains >= 2 msgs (never 0 non-system)", outSingle.length() >= 2);
        assertEq("first non-system is still user", "user", outSingle.getJSONObject(1).getString("role"));

        // 3. <USER_REQUEST> tail preservation when <ADDITIONAL_METADATA> is huge
        String wrappedUser = "<ADDITIONAL_METADATA>\n" + big + big + big
                + "</ADDITIONAL_METADATA>\n<CONTEXT_SUMMARY>\n" + big
                + "</CONTEXT_SUMMARY>\n<USER_REQUEST>\nFix the login timeout bug in AuthService.java please!\n</USER_REQUEST>";
        JSONObject reqWrapped = new JSONObject()
                .put("model", "qwen3-1.7b")
                .put("messages", new JSONArray()
                        .put(new JSONObject().put("role", "system").put("content", "<identity>Sys</identity>"))
                        .put(new JSONObject().put("role", "user").put("content", wrappedUser)));
        GeminiWireTranslator.compactOpenAiRequestForLocal(reqWrapped, 16, 4096);
        String keptUser = reqWrapped.getJSONArray("messages").getJSONObject(1).getString("content");
        assertTrue("<USER_REQUEST> tag preserved", keptUser.contains("<USER_REQUEST>"));
        assertTrue("actual user question preserved at tail",
                keptUser.contains("Fix the login timeout bug in AuthService.java please!"));
        assertTrue("huge metadata was truncated", keptUser.length() < wrappedUser.length());

        // 4. KV-cache prefix stability: Turn 1 (short) vs Turn 2 (long over budget) produce
        //    identical compacted system message + tool definitions for same (ctx=8192, maxTools=12).
        String sysShared = "<identity>Antigravity Local</identity>\n"
                + "<skills>" + big + "</skills>\n"
                + "<user_rules>" + big + "</user_rules>\n"
                + "<guidelines>Be concise and accurate.</guidelines>";
        JSONArray toolsTemplate = new JSONArray();
        for (int i = 0; i < 16; i++) {
            toolsTemplate.put(new JSONObject()
                    .put("type", "function")
                    .put("function", new JSONObject()
                            .put("name", i < 3 ? ("read_file_" + i) : ("extra_tool_" + i))
                            .put("description", "Long tool description " + big.substring(0, 300))
                            .put("parameters", new JSONObject().put("type", "object").put("properties",
                                    new JSONObject().put("p", new JSONObject()
                                            .put("type", "string")
                                            .put("description", "Param desc " + big.substring(0, 200)))))));
        }
        JSONObject turn1 = new JSONObject()
                .put("model", "qwen3-1.7b")
                .put("messages", new JSONArray()
                        .put(new JSONObject().put("role", "system").put("content", sysShared))
                        .put(new JSONObject().put("role", "user").put("content", "Hi")))
                .put("tools", new JSONArray(toolsTemplate.toString()));
        JSONObject turn2 = new JSONObject()
                .put("model", "qwen3-1.7b")
                .put("messages", new JSONArray()
                        .put(new JSONObject().put("role", "system").put("content", sysShared))
                        .put(new JSONObject().put("role", "user").put("content", "Hi"))
                        .put(new JSONObject().put("role", "assistant").put("content", "Hello! " + big))
                        .put(new JSONObject().put("role", "user").put("content", "Follow up " + big)))
                .put("tools", new JSONArray(toolsTemplate.toString()));
        GeminiWireTranslator.compactOpenAiRequestForLocal(turn1, 12, 8192);
        GeminiWireTranslator.compactOpenAiRequestForLocal(turn2, 12, 8192);
        assertEq("KV prefix stability: identical compacted system prompt across turns",
                turn1.getJSONArray("messages").getJSONObject(0).getString("content"),
                turn2.getJSONArray("messages").getJSONObject(0).getString("content"));
        assertEq("KV prefix stability: identical compacted tools across turns",
                turn1.optJSONArray("tools").toString(),
                turn2.optJSONArray("tools").toString());
    }

    private static void testNormalizeSchemaTypesDeepNestingNoStackOverflow() throws Exception {
        JSONObject root = new JSONObject().put("type", "OBJECT");
        JSONObject cur = root;
        for (int i = 0; i < 90; i++) {
            JSONObject child = new JSONObject().put("type", "OBJECT");
            cur.put("properties", new JSONObject().put("nested_" + i, child));
            cur = child;
        }
        Object normalized = GeminiWireTranslator.normalizeSchemaTypes(root);
        assertTrue("deeply nested schema returns JSONObject without StackOverflowError",
                normalized instanceof JSONObject);
        assertEq("root type normalized", "object", ((JSONObject) normalized).getString("type"));
    }

    private static void testOpenAiSseKeepaliveAndNonThinkingFallback() throws Exception {
        // 1. SSE keepalive emitted during slow prefill & long tool-call buffering
        long prevInterval = GeminiWireTranslator.sseKeepaliveIntervalMs;
        GeminiWireTranslator.sseKeepaliveIntervalMs = 50L;
        try {
            java.io.PipedOutputStream pos = new java.io.PipedOutputStream();
            java.io.PipedInputStream pis = new java.io.PipedInputStream(pos);
            Thread producer = new Thread(() -> {
                try {
                    Thread.sleep(160L); // simulate slow CPU prefill before first token
                    pos.write(("data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_ka\",\"function\":{\"name\":\"read_file\",\"arguments\":\"{\\\"path\\\":\"}}]},\"finish_reason\":null}]}\n\n")
                            .getBytes(StandardCharsets.UTF_8));
                    pos.flush();
                    Thread.sleep(140L); // simulate long tool-call argument streaming
                    pos.write(("data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"\\\"a.txt\\\"}\"}}]},\"finish_reason\":\"tool_calls\"}]}\n\n")
                            .getBytes(StandardCharsets.UTF_8));
                    pos.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
                    pos.close();
                } catch (Exception ignored) {
                }
            });
            producer.start();
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            GeminiWireTranslator.streamOpenAiSseToCloudCode(pis, baos, null, 20, true);
            producer.join(5000L);
            String wire = new String(baos.toByteArray(), StandardCharsets.UTF_8);
            assertTrue("SSE keepalive comment emitted during idle prefill/buffering",
                    wire.contains(": keepalive\n\n"));
            assertTrue("SSE stream still ends cleanly with terminator", wire.endsWith("0\r\n\r\n"));
            List<JSONObject> events = extractSseResponses(wire);
            boolean sawTool = false;
            for (JSONObject ev : events) {
                if (ev.toString().contains("\"functionCall\"") && ev.toString().contains("read_file")) {
                    sawTool = true;
                }
            }
            assertTrue("toolCall still flushed cleanly after keepalives", sawTool);
        } finally {
            GeminiWireTranslator.sseKeepaliveIntervalMs = prevInterval;
        }

        // 2. supportsThinking=false with ONLY reasoning_content falls back to visible text (no blank hang)
        String thinkOnlySse = "data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"Step 1: checking...\"},\"finish_reason\":null}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{\"reasoning_content\":\" answer is 42.\"},\"finish_reason\":\"length\"}]}\n\n"
                + "data: [DONE]\n\n";
        ByteArrayOutputStream thinkOnlyOut = new ByteArrayOutputStream();
        GeminiWireTranslator.streamOpenAiSseToCloudCode(
                new ByteArrayInputStream(thinkOnlySse.getBytes(StandardCharsets.UTF_8)),
                thinkOnlyOut, null, 15, false);
        String thinkOnlyWire = new String(thinkOnlyOut.toByteArray(), StandardCharsets.UTF_8);
        assertFalse("supportsThinking=false does not emit hidden thought:true",
                thinkOnlyWire.contains("\"thought\":true"));
        assertTrue("supportsThinking=false flushes fallback visible text when content empty",
                thinkOnlyWire.contains("Step 1: checking... answer is 42."));

        // 3. supportsThinking=false with reasoning_content + normal content emits normal content cleanly
        String thinkAndAnswerSse = "data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"secret thought\"},\"finish_reason\":null}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{\"content\":\"Final visible answer\"},\"finish_reason\":\"stop\"}]}\n\n"
                + "data: [DONE]\n\n";
        ByteArrayOutputStream answerOut = new ByteArrayOutputStream();
        GeminiWireTranslator.streamOpenAiSseToCloudCode(
                new ByteArrayInputStream(thinkAndAnswerSse.getBytes(StandardCharsets.UTF_8)),
                answerOut, null, 15, false);
        String answerWire = new String(answerOut.toByteArray(), StandardCharsets.UTF_8);
        assertFalse("supportsThinking=false suppresses hidden thought when answer arrives",
                answerWire.contains("secret thought"));
        assertTrue("visible answer emitted promptly", answerWire.contains("Final visible answer"));
    }
}
