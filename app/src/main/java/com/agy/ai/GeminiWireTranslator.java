package com.agy.ai;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Translates between CloudCode / Gemini {@code GenerateContentRequest} / {@code GenerateContentResponse}
 * payloads and OpenAI {@code /v1/chat/completions}, Anthropic {@code /v1/messages}, and native GenAI.
 */
public final class GeminiWireTranslator {

    public static final int VISION_TOKENS_PER_IMAGE = 258;
    private static final int MAX_ESTIMATE_DEPTH = 64;
    private static final int MAX_SCHEMA_DEPTH = 64;
    static final int MAX_STREAM_TOOL_CALLS = 128;
    static final int MAX_TOOL_ARGS_CHARS = 1024 * 1024;
    private static final int MAX_FALLBACK_REASONING_CHARS = 64 * 1024;
    private static final byte[] SSE_KEEPALIVE_BYTES = ": keepalive\n\n".getBytes(StandardCharsets.UTF_8);
    /** Package-private for unit tests; default 12s SSE comment keepalive during slow CPU prefill / tool-call buffering. */
    static volatile long sseKeepaliveIntervalMs = 12_000L;
    private static final ScheduledExecutorService SSE_KEEPALIVE_SCHEDULER =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "AgySseKeepalive");
                t.setDaemon(true);
                return t;
            });
    private static final String OMITTED_MEDIA_NOTE =
            "[Image omitted: active model does not support image input]";

    private GeminiWireTranslator() {
    }

    /**
     * Reads a string property while treating explicit JSON {@code null} (and missing keys)
     * as empty string rather than Android {@code org.json}'s literal {@code "null"}.
     */
    private static String optNonNullString(JSONObject obj, String key) {
        return (obj == null || obj.isNull(key)) ? "" : obj.optString(key, "");
    }

    /**
     * Estimates prompt tokens for an outbound Gemini, OpenAI, or Anthropic request JSON,
     * excluding raw base64 image payloads ({@code inlineData}, {@code image_url}, Anthropic
     * base64 {@code source}) and charging a flat {@link #VISION_TOKENS_PER_IMAGE} per image.
     */
    public static int estimatePromptTokens(JSONObject payload) {
        if (payload == null) {
            return 0;
        }
        long[] stats = new long[2]; // [0] = textChars, [1] = imageCount
        accumulatePromptEstimate(payload, null, 0, stats);
        long textTokens = stats[0] > 0L ? Math.max(1L, (stats[0] + 3L) / 4L) : 0L;
        long total = textTokens + stats[1] * (long) VISION_TOKENS_PER_IMAGE;
        if (total <= 0L) {
            return 1;
        }
        return (int) Math.min(Integer.MAX_VALUE, total);
    }

    private static void accumulatePromptEstimate(Object node, String parentKey, int depth, long[] stats) {
        if (node == null || node == JSONObject.NULL || depth > MAX_ESTIMATE_DEPTH) {
            return;
        }
        if (node instanceof JSONObject) {
            JSONObject obj = (JSONObject) node;
            if ("inlineData".equals(parentKey) || "inline_data".equals(parentKey)) {
                if (!optNonNullString(obj, "data").isEmpty()) {
                    stats[1]++;
                }
                return;
            }
            if ("image_url".equals(parentKey)) {
                if (!optNonNullString(obj, "url").isEmpty()) {
                    stats[1]++;
                }
                return;
            }
            if ("base64".equalsIgnoreCase(optNonNullString(obj, "type"))
                    && !optNonNullString(obj, "data").isEmpty()) {
                stats[1]++;
                return;
            }
            Iterator<String> keys = obj.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                stats[0] += k.length() + 4L;
                accumulatePromptEstimate(obj.opt(k), k, depth + 1, stats);
            }
            return;
        }
        if (node instanceof JSONArray) {
            JSONArray arr = (JSONArray) node;
            for (int i = 0; i < arr.length(); i++) {
                accumulatePromptEstimate(arr.opt(i), null, depth + 1, stats);
            }
            return;
        }
        if (node instanceof String) {
            String s = (String) node;
            if ("image_url".equals(parentKey)) {
                if (!s.isEmpty()) {
                    stats[1]++;
                }
                return;
            }
            if (s.startsWith("data:") && s.contains(";base64,")) {
                stats[1]++;
                return;
            }
            stats[0] += s.length() + 2L;
            return;
        }
        stats[0] += node.toString().length();
    }

    private static boolean hasPositiveUsage(JSONObject usage) {
        if (usage == null) {
            return false;
        }
        int prompt = usage.optInt("prompt_tokens", usage.optInt("input_tokens", 0));
        int comp = usage.optInt("completion_tokens", usage.optInt("output_tokens", 0));
        return prompt > 0 || comp > 0;
    }

    /**
     * Pure-Java helper mapping Gemini protobuf SchemaType names (e.g. {@code "OBJECT"}, {@code "STRING"})
     * to standard lowercase JSON Schema types ({@code "object"}, {@code "string"}).
     */
    public static String normalizeJsonSchemaType(String rawType) {
        if (rawType == null) {
            return "";
        }
        String t = rawType.trim();
        if (t.isEmpty()) {
            return "";
        }
        String upper = t.toUpperCase(Locale.US);
        if ("OBJECT".equals(upper)) return "object";
        if ("STRING".equals(upper)) return "string";
        if ("NUMBER".equals(upper)) return "number";
        if ("INTEGER".equals(upper)) return "integer";
        if ("BOOLEAN".equals(upper)) return "boolean";
        if ("ARRAY".equals(upper)) return "array";
        if ("NULL".equals(upper)) return "null";
        if ("TYPE_UNSPECIFIED".equals(upper)) return "string";
        return t.toLowerCase(Locale.US);
    }

    /** Recursively normalizes Gemini protobuf JSON Schema nodes for strict OpenAI/llama.cpp validators. */
    public static Object normalizeSchemaTypes(Object node) {
        return normalizeSchemaTypes(node, false, 0);
    }

    private static Object normalizeSchemaTypes(Object node, boolean isPropertiesMap, int depth) {
        if (node == null || node == JSONObject.NULL || depth >= MAX_SCHEMA_DEPTH) {
            return node;
        }
        try {
            if (node instanceof JSONObject) {
                JSONObject src = (JSONObject) node;
                JSONObject dst = new JSONObject();
                Iterator<String> keys = src.keys();
                while (keys.hasNext()) {
                    String k = keys.next();
                    Object v = src.get(k);
                    if (isPropertiesMap) {
                        dst.put(k, normalizeSchemaTypes(v, false, depth + 1));
                        continue;
                    }
                    if ("type".equals(k) && v instanceof String) {
                        dst.put(k, normalizeJsonSchemaType((String) v));
                    } else if ("nullable".equals(k) || "propertyOrdering".equals(k)) {
                        // Omit Gemini-specific schema flags when forwarding to strict OpenAI/Anthropic/llama.cpp schemas
                        continue;
                    } else if ("format".equals(k) && v instanceof String) {
                        String fmtLower = ((String) v).trim().toLowerCase(Locale.US);
                        if ("enum".equals(fmtLower) || "int32".equals(fmtLower) || "int64".equals(fmtLower)
                                || "uint32".equals(fmtLower) || "uint64".equals(fmtLower)
                                || "float".equals(fmtLower) || "double".equals(fmtLower)) {
                            continue;
                        }
                        dst.put(k, v);
                    } else if ("maxItems".equals(k) || "minItems".equals(k)
                            || "maxLength".equals(k) || "minLength".equals(k)
                            || "maxProperties".equals(k) || "minProperties".equals(k)) {
                        Long parsedInt = parseNonNegativeInteger(v);
                        if (parsedInt != null) {
                            dst.put(k, parsedInt.longValue());
                        }
                    } else if ("minimum".equals(k) || "maximum".equals(k)
                            || "exclusiveMinimum".equals(k) || "exclusiveMaximum".equals(k)
                            || "multipleOf".equals(k)) {
                        Number parsedNum = parseFiniteNumber(v);
                        if (parsedNum != null && (!"multipleOf".equals(k) || parsedNum.doubleValue() > 0.0)) {
                            dst.put(k, parsedNum);
                        }
                    } else if (("properties".equals(k) || "$defs".equals(k) || "definitions".equals(k))
                            && v instanceof JSONObject) {
                        dst.put(k, normalizeSchemaTypes(v, true, depth + 1));
                    } else {
                        dst.put(k, normalizeSchemaTypes(v, false, depth + 1));
                    }
                }
                if (!isPropertiesMap) {
                    dropConflictingMaxBound(dst, "minItems", "maxItems");
                    dropConflictingMaxBound(dst, "minLength", "maxLength");
                    dropConflictingMaxBound(dst, "minProperties", "maxProperties");
                }
                return dst;
            }
            if (node instanceof JSONArray) {
                JSONArray src = (JSONArray) node;
                JSONArray dst = new JSONArray();
                for (int i = 0; i < src.length(); i++) {
                    dst.put(normalizeSchemaTypes(src.get(i), false, depth + 1));
                }
                return dst;
            }
        } catch (Exception ignored) {
        }
        return node;
    }

    private static void dropConflictingMaxBound(JSONObject obj, String minKey, String maxKey) {
        if (obj.has(minKey) && obj.has(maxKey)) {
            long minVal = obj.optLong(minKey, Long.MIN_VALUE);
            long maxVal = obj.optLong(maxKey, Long.MAX_VALUE);
            if (minVal > maxVal) {
                obj.remove(maxKey);
            }
        }
    }

    private static Long parseNonNegativeInteger(Object v) {
        if (v == null || v == JSONObject.NULL) return null;
        if (v instanceof Integer || v instanceof Long || v instanceof Short || v instanceof Byte) {
            long n = ((Number) v).longValue();
            return n >= 0L ? Long.valueOf(n) : null;
        }
        if (v instanceof Double || v instanceof Float) {
            double d = ((Number) v).doubleValue();
            if (!Double.isFinite(d) || d < 0.0 || Math.rint(d) != d || d > Long.MAX_VALUE) return null;
            return Long.valueOf((long) d);
        }
        if (v instanceof String) {
            String s = ((String) v).trim();
            if (s.isEmpty()) return null;
            try {
                long n = Long.parseLong(s);
                return n >= 0L ? Long.valueOf(n) : null;
            } catch (NumberFormatException ignored) {
                try {
                    double d = Double.parseDouble(s);
                    if (!Double.isFinite(d) || d < 0.0 || Math.rint(d) != d || d > Long.MAX_VALUE) return null;
                    return Long.valueOf((long) d);
                } catch (NumberFormatException ignored2) {
                    return null;
                }
            }
        }
        return null;
    }

    private static Number parseFiniteNumber(Object v) {
        if (v == null || v == JSONObject.NULL) return null;
        if (v instanceof Integer || v instanceof Long || v instanceof Short || v instanceof Byte) {
            return Long.valueOf(((Number) v).longValue());
        }
        if (v instanceof Double || v instanceof Float) {
            double d = ((Number) v).doubleValue();
            if (!Double.isFinite(d)) return null;
            if (Math.rint(d) == d && d >= Long.MIN_VALUE && d <= Long.MAX_VALUE) {
                return Long.valueOf((long) d);
            }
            return Double.valueOf(d);
        }
        if (v instanceof String) {
            String s = ((String) v).trim();
            if (s.isEmpty()) return null;
            try {
                return Long.valueOf(Long.parseLong(s));
            } catch (NumberFormatException ignored) {
                try {
                    double d = Double.parseDouble(s);
                    if (!Double.isFinite(d)) return null;
                    if (Math.rint(d) == d && d >= Long.MIN_VALUE && d <= Long.MAX_VALUE) {
                        return Long.valueOf((long) d);
                    }
                    return Double.valueOf(d);
                } catch (NumberFormatException ignored2) {
                    return null;
                }
            }
        }
        return null;
    }

    private static String extractPartsText(JSONArray parts) {
        if (parts == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length(); i++) {
            JSONObject p = parts.optJSONObject(i);
            if (p == null) continue;
            if (p.optBoolean("thought", false)) continue;
            String txt = optNonNullString(p, "text");
            if (!txt.isEmpty()) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(txt);
            }
        }
        return sb.toString();
    }

    private static String sanitizeToolCallId(String rawId, String fallbackPrefix, int seq) {
        String id = rawId != null ? rawId.trim() : "";
        if (id.isEmpty()) {
            return fallbackPrefix + "_" + seq;
        }
        String cleaned = id.replaceAll("[^a-zA-Z0-9_-]", "_");
        return cleaned.isEmpty() ? (fallbackPrefix + "_" + seq) : cleaned;
    }

    public static int mapEffortToAnthropicBudget(String effort, int maxTokens) {
        String norm = AiProfileStore.normalizeEffortValue(effort);
        if (norm.isEmpty() || "none".equals(norm)) {
            return 0;
        }
        int budget;
        if ("minimal".equals(norm)) budget = 1024;
        else if ("low".equals(norm)) budget = 2048;
        else if ("medium".equals(norm)) budget = 8192;
        else if ("high".equals(norm)) budget = 16384;
        else if ("xhigh".equals(norm)) budget = 24576;
        else if ("max".equals(norm)) budget = 32768;
        else return 0;

        if (maxTokens > 0) {
            int cap = Math.max(1024, maxTokens - 1024);
            if (budget > cap) {
                budget = cap;
            }
        }
        return budget;
    }

    public static String mapEffortToGeminiLevel(String effort) {
        String norm = AiProfileStore.normalizeEffortValue(effort);
        if ("minimal".equals(norm) || "low".equals(norm)) return "LOW";
        if ("medium".equals(norm)) return "MEDIUM";
        if ("high".equals(norm) || "xhigh".equals(norm) || "max".equals(norm)) return "HIGH";
        return "";
    }

    // -------------------------------------------------------------------------
    // Gemini -> OpenAI
    // -------------------------------------------------------------------------

    public static JSONObject geminiToOpenAiRequest(JSONObject geminiReq,
                                                   String actualModelId,
                                                   boolean stream) throws Exception {
        return geminiToOpenAiRequest(geminiReq, actualModelId, stream, "", "");
    }

    public static JSONObject geminiToOpenAiRequest(JSONObject geminiReq,
                                                   String actualModelId,
                                                   boolean stream,
                                                   String reasoningEffort,
                                                   String providerId) throws Exception {
        JSONObject out = new JSONObject();
        out.put("model", actualModelId);
        out.put("stream", stream);
        if (stream) {
            JSONObject streamOpts = new JSONObject();
            streamOpts.put("include_usage", true);
            out.put("stream_options", streamOpts);
        }
        String normEffort = AiProfileStore.normalizeEffortValue(reasoningEffort);
        if (!normEffort.isEmpty()) {
            if ("openrouter".equalsIgnoreCase(providerId)) {
                out.put("reasoning", new JSONObject().put("effort", normEffort));
            } else {
                out.put("reasoning_effort", normEffort);
            }
        }

        JSONArray messages = new JSONArray();
        JSONObject sysInst = geminiReq.optJSONObject("systemInstruction");
        if (sysInst == null) {
            sysInst = geminiReq.optJSONObject("system_instruction");
        }
        if (sysInst != null) {
            String sysText = extractPartsText(sysInst.optJSONArray("parts"));
            if (!sysText.isEmpty()) {
                JSONObject sysMsg = new JSONObject();
                sysMsg.put("role", "system");
                sysMsg.put("content", sysText);
                messages.put(sysMsg);
            }
        }

        JSONArray contents = geminiReq.optJSONArray("contents");
        Map<String, ArrayDeque<String>> pendingCallIdsByName = new HashMap<>();
        Map<String, String> lastSeenCallIdByName = new HashMap<>();
        int toolSeq = 0;

        if (contents != null) {
            for (int i = 0; i < contents.length(); i++) {
                JSONObject turn = contents.optJSONObject(i);
                if (turn == null) continue;
                String role = turn.optString("role", "user").trim().toLowerCase(Locale.US);
                JSONArray parts = turn.optJSONArray("parts");
                if (parts == null) continue;

                if ("model".equals(role) || "assistant".equals(role)) {
                    StringBuilder textBuf = new StringBuilder();
                    JSONArray toolCalls = new JSONArray();
                    JSONArray toolResponses = new JSONArray();
                    for (int j = 0; j < parts.length(); j++) {
                        JSONObject p = parts.optJSONObject(j);
                        if (p == null) continue;
                        if (p.optBoolean("thought", false)) continue;
                        if (p.has("text")) {
                            textBuf.append(optNonNullString(p, "text"));
                        }
                        // Some backends (e.g. CloudCode via GOOGLE_GEMINI provider) label the
                        // tool-result turn as "model"; keep it as role:"tool" or the upstream
                        // rejects the payload ("last message must have role=user").
                        JSONObject fr = p.optJSONObject("functionResponse");
                        if (fr == null) fr = p.optJSONObject("function_response");
                        if (fr != null) {
                            String frName = optNonNullString(fr, "name").trim();
                            String frCallId = optNonNullString(fr, "id").trim();
                            if (frCallId.isEmpty()) {
                                ArrayDeque<String> q = pendingCallIdsByName.get(frName);
                                frCallId = (q != null && !q.isEmpty()) ? q.pollFirst() : lastSeenCallIdByName.get(frName);
                                frCallId = sanitizeToolCallId(frCallId, "call_" + frName, ++toolSeq);
                            } else {
                                frCallId = sanitizeToolCallId(frCallId, "call_" + frName, ++toolSeq);
                                ArrayDeque<String> q = pendingCallIdsByName.get(frName);
                                if (q != null) q.remove(frCallId);
                            }
                            Object frResp = fr.opt("response");
                            JSONObject tm = new JSONObject();
                            tm.put("role", "tool");
                            tm.put("tool_call_id", frCallId);
                            if (!frName.isEmpty()) tm.put("name", frName);
                            tm.put("content", (frResp != null && frResp != JSONObject.NULL) ? frResp.toString() : "{}");
                            toolResponses.put(tm);
                            continue;
                        }
                        JSONObject fc = p.optJSONObject("functionCall");
                        if (fc == null) fc = p.optJSONObject("function_call");
                        if (fc != null) {
                            String name = optNonNullString(fc, "name").trim();
                            if (name.isEmpty()) continue;
                            String callId = sanitizeToolCallId(optNonNullString(fc, "id"), "call_" + name, ++toolSeq);
                            ArrayDeque<String> q = pendingCallIdsByName.get(name);
                            if (q == null) {
                                q = new ArrayDeque<>();
                                pendingCallIdsByName.put(name, q);
                            }
                            q.addLast(callId);
                            lastSeenCallIdByName.put(name, callId);
                            JSONObject argsObj = fc.optJSONObject("args");
                            if (argsObj == null && fc.opt("args") instanceof String) {
                                argsObj = parseStrictToolArgs((String) fc.opt("args"));
                            }
                            JSONObject tc = new JSONObject();
                            tc.put("id", callId);
                            tc.put("type", "function");
                            JSONObject fn = new JSONObject();
                            fn.put("name", name);
                            fn.put("arguments", argsObj != null ? argsObj.toString() : "{}");
                            tc.put("function", fn);
                            toolCalls.put(tc);
                        }
                    }
                    if (textBuf.length() > 0 || toolCalls.length() > 0) {
                        JSONObject asst = new JSONObject();
                        asst.put("role", "assistant");
                        if (textBuf.length() > 0) {
                            asst.put("content", textBuf.toString());
                        } else {
                            asst.put("content", "");
                        }
                        if (toolCalls.length() > 0) {
                            asst.put("tool_calls", toolCalls);
                        }
                        messages.put(asst);
                    }
                    for (int k = 0; k < toolResponses.length(); k++) {
                        messages.put(toolResponses.opt(k));
                    }
                } else {
                    JSONArray contentBlocks = new JSONArray();
                    JSONArray toolResponses = new JSONArray();
                    boolean hasMedia = false;
                    StringBuilder plainText = new StringBuilder();

                    for (int j = 0; j < parts.length(); j++) {
                        JSONObject p = parts.optJSONObject(j);
                        if (p == null) continue;
                        JSONObject fr = p.optJSONObject("functionResponse");
                        if (fr == null) fr = p.optJSONObject("function_response");
                        if (fr != null) {
                            String name = optNonNullString(fr, "name").trim();
                            String callId = optNonNullString(fr, "id").trim();
                            if (callId.isEmpty()) {
                                ArrayDeque<String> q = pendingCallIdsByName.get(name);
                                callId = (q != null && !q.isEmpty()) ? q.pollFirst() : lastSeenCallIdByName.get(name);
                                callId = sanitizeToolCallId(callId, "call_" + name, ++toolSeq);
                            } else {
                                callId = sanitizeToolCallId(callId, "call_" + name, ++toolSeq);
                                ArrayDeque<String> q = pendingCallIdsByName.get(name);
                                if (q != null) q.remove(callId);
                            }
                            Object respObj = fr.opt("response");
                            String respText = (respObj != null && respObj != JSONObject.NULL) ? respObj.toString() : "{}";
                            JSONObject tm = new JSONObject();
                            tm.put("role", "tool");
                            tm.put("tool_call_id", callId);
                            if (!name.isEmpty()) tm.put("name", name);
                            tm.put("content", respText);
                            toolResponses.put(tm);
                            continue;
                        }
                        JSONObject inline = p.optJSONObject("inlineData");
                        if (inline == null) inline = p.optJSONObject("inline_data");
                        if (inline != null) {
                            String mime = optNonNullString(inline, "mimeType");
                            if (mime.isEmpty()) mime = optNonNullString(inline, "mime_type");
                            if (mime.isEmpty()) mime = "image/png";
                            String data = optNonNullString(inline, "data");
                            if (!data.isEmpty()) {
                                hasMedia = true;
                                JSONObject imgPart = new JSONObject();
                                imgPart.put("type", "image_url");
                                JSONObject imgUrl = new JSONObject();
                                imgUrl.put("url", "data:" + mime + ";base64," + data);
                                imgPart.put("image_url", imgUrl);
                                contentBlocks.put(imgPart);
                            }
                            continue;
                        }
                        JSONObject fileData = p.optJSONObject("fileData");
                        if (fileData == null) fileData = p.optJSONObject("file_data");
                        if (fileData != null) {
                            String mime = optNonNullString(fileData, "mimeType");
                            if (mime.isEmpty()) mime = optNonNullString(fileData, "mime_type");
                            String fileUri = optNonNullString(fileData, "fileUri");
                            if (fileUri.isEmpty()) fileUri = optNonNullString(fileData, "file_uri");
                            if (mime.toLowerCase(Locale.US).startsWith("image/")
                                    && (fileUri.startsWith("http://") || fileUri.startsWith("https://")
                                    || fileUri.startsWith("data:"))) {
                                hasMedia = true;
                                JSONObject imgPart = new JSONObject();
                                imgPart.put("type", "image_url");
                                JSONObject imgUrl = new JSONObject();
                                imgUrl.put("url", fileUri);
                                imgPart.put("image_url", imgUrl);
                                contentBlocks.put(imgPart);
                            } else if (!fileUri.isEmpty() || !mime.isEmpty()) {
                                String note = "[Attached file"
                                        + (!mime.isEmpty() ? (" (" + mime + ")") : "")
                                        + (!fileUri.isEmpty() ? (": " + fileUri) : "")
                                        + "]";
                                if (plainText.length() > 0) plainText.append('\n');
                                plainText.append(note);
                                JSONObject txtPart = new JSONObject();
                                txtPart.put("type", "text");
                                txtPart.put("text", note);
                                contentBlocks.put(txtPart);
                            }
                            continue;
                        }
                        String txt = optNonNullString(p, "text");
                        if (!txt.isEmpty()) {
                            plainText.append(txt);
                            JSONObject txtPart = new JSONObject();
                            txtPart.put("type", "text");
                            txtPart.put("text", txt);
                            contentBlocks.put(txtPart);
                        }
                    }

                    for (int tr = 0; tr < toolResponses.length(); tr++) {
                        messages.put(toolResponses.getJSONObject(tr));
                    }
                    if (hasMedia) {
                        JSONObject um = new JSONObject();
                        um.put("role", "user");
                        um.put("content", contentBlocks);
                        messages.put(um);
                    } else if (plainText.length() > 0) {
                        JSONObject um = new JSONObject();
                        um.put("role", "user");
                        um.put("content", plainText.toString());
                        messages.put(um);
                    }
                }
            }
        }
        out.put("messages", messages);

        // Tools
        JSONArray gTools = geminiReq.optJSONArray("tools");
        if (gTools != null) {
            JSONArray openAiTools = new JSONArray();
            for (int i = 0; i < gTools.length(); i++) {
                JSONObject gt = gTools.optJSONObject(i);
                if (gt == null) continue;
                JSONArray decls = gt.optJSONArray("functionDeclarations");
                if (decls == null) decls = gt.optJSONArray("function_declarations");
                if (decls == null) continue;
                for (int j = 0; j < decls.length(); j++) {
                    JSONObject fd = decls.optJSONObject(j);
                    if (fd == null) continue;
                    String fnName = optNonNullString(fd, "name").trim();
                    if (fnName.isEmpty()) continue;
                    JSONObject fnObj = new JSONObject();
                    fnObj.put("name", fnName);
                    String desc = optNonNullString(fd, "description");
                    if (!desc.isEmpty()) fnObj.put("description", desc);
                    JSONObject params = fd.optJSONObject("parameters");
                    if (params == null) params = fd.optJSONObject("parametersJsonSchema");
                    if (params != null) {
                        fnObj.put("parameters", normalizeSchemaTypes(params));
                    } else {
                        JSONObject emptyParams = new JSONObject();
                        emptyParams.put("type", "object");
                        emptyParams.put("properties", new JSONObject());
                        fnObj.put("parameters", emptyParams);
                    }
                    JSONObject toolWrap = new JSONObject();
                    toolWrap.put("type", "function");
                    toolWrap.put("function", fnObj);
                    openAiTools.put(toolWrap);
                }
            }
            if (openAiTools.length() > 0) {
                out.put("tools", openAiTools);
            }
        }

        // ToolConfig -> tool_choice
        JSONObject toolCfg = geminiReq.optJSONObject("toolConfig");
        if (toolCfg == null) toolCfg = geminiReq.optJSONObject("tool_config");
        if (toolCfg != null) {
            JSONObject fcc = toolCfg.optJSONObject("functionCallingConfig");
            if (fcc == null) fcc = toolCfg.optJSONObject("function_calling_config");
            if (fcc != null) {
                String mode = optNonNullString(fcc, "mode").trim().toUpperCase(Locale.US);
                if ("NONE".equals(mode)) {
                    out.put("tool_choice", "none");
                } else if ("AUTO".equals(mode)) {
                    out.put("tool_choice", "auto");
                } else if ("ANY".equals(mode)) {
                    JSONArray allowed = fcc.optJSONArray("allowedFunctionNames");
                    if (allowed == null) allowed = fcc.optJSONArray("allowed_function_names");
                    if (allowed != null && allowed.length() == 1) {
                        String onlyFn = allowed.optString(0, "").trim();
                        if (!onlyFn.isEmpty()) {
                            JSONObject fnSpec = new JSONObject();
                            fnSpec.put("name", onlyFn);
                            JSONObject choice = new JSONObject();
                            choice.put("type", "function");
                            choice.put("function", fnSpec);
                            out.put("tool_choice", choice);
                        } else {
                            out.put("tool_choice", "required");
                        }
                    } else {
                        out.put("tool_choice", "required");
                    }
                }
            }
        }

        // GenerationConfig
        JSONObject genCfg = geminiReq.optJSONObject("generationConfig");
        if (genCfg == null) genCfg = geminiReq.optJSONObject("generation_config");
        if (genCfg != null) {
            if (genCfg.has("temperature")) out.put("temperature", genCfg.optDouble("temperature"));
            if (genCfg.has("topP")) out.put("top_p", genCfg.optDouble("topP"));
            if (genCfg.has("maxOutputTokens")) {
                int maxOut = genCfg.optInt("maxOutputTokens", 0);
                if (maxOut > 0) out.put("max_tokens", maxOut);
            }
            JSONArray stops = genCfg.optJSONArray("stopSequences");
            if (stops != null && stops.length() > 0) out.put("stop", stops);

            String respMime = optNonNullString(genCfg, "responseMimeType").trim();
            if (respMime.isEmpty()) {
                respMime = optNonNullString(genCfg, "response_mime_type").trim();
            }
            if ("application/json".equalsIgnoreCase(respMime)) {
                JSONObject respSchema = genCfg.optJSONObject("responseSchema");
                if (respSchema == null) respSchema = genCfg.optJSONObject("response_schema");
                JSONObject respFmt = new JSONObject();
                if (respSchema != null) {
                    respFmt.put("type", "json_schema");
                    JSONObject js = new JSONObject();
                    js.put("name", "response");
                    js.put("schema", normalizeSchemaTypes(respSchema));
                    respFmt.put("json_schema", js);
                } else {
                    respFmt.put("type", "json_object");
                }
                out.put("response_format", respFmt);
            }
        }

        return out;
    }

    static JSONObject parseStrictToolArgs(String rawArgs) {
        if (rawArgs == null || rawArgs.trim().isEmpty()) {
            return new JSONObject();
        }
        String trimmed = rawArgs.trim();
        try {
            JSONTokener tokener = new JSONTokener(trimmed);
            Object val = tokener.nextValue();
            if (!(val instanceof JSONObject)) {
                return null;
            }
            if (tokener.nextClean() != 0) {
                return null;
            }
            return (JSONObject) val;
        } catch (JSONException e) {
            return null;
        }
    }

    /**
     * Strips unsupported multimodal blocks ({@code image_url}, {@code input_audio}, binary files,
     * etc.) from an OpenAI {@code /v1/chat/completions} payload before sending it to a text-only
     * model (such as local {@code llama-server} without an mmproj). Collapses array {@code content}
     * back to a plain string and inserts a concise placeholder whenever stripping would otherwise
     * leave an empty message.
     */
    public static void stripUnsupportedMediaForTextOnlyModel(JSONObject oaiReq) {
        if (oaiReq == null) return;
        JSONArray messages = oaiReq.optJSONArray("messages");
        if (messages == null || messages.length() == 0) return;
        try {
            for (int i = 0; i < messages.length(); i++) {
                JSONObject msg = messages.optJSONObject(i);
                if (msg == null) continue;
                Object contentObj = msg.opt("content");
                if (contentObj instanceof JSONArray) {
                    JSONArray blocks = (JSONArray) contentObj;
                    StringBuilder textOut = new StringBuilder();
                    boolean strippedMedia = false;
                    for (int j = 0; j < blocks.length(); j++) {
                        JSONObject block = blocks.optJSONObject(j);
                        if (block == null) {
                            Object raw = blocks.opt(j);
                            if (raw instanceof String && !((String) raw).isEmpty()) {
                                if (textOut.length() > 0) textOut.append('\n');
                                textOut.append((String) raw);
                            }
                            continue;
                        }
                        String type = optNonNullString(block, "type").trim().toLowerCase(Locale.US);
                        if ("text".equals(type) || (type.isEmpty() && block.has("text"))) {
                            String txt = optNonNullString(block, "text");
                            if (!txt.isEmpty()) {
                                if (textOut.length() > 0) textOut.append('\n');
                                textOut.append(txt);
                            }
                        } else if ("image_url".equals(type)
                                || "input_image".equals(type)
                                || "input_audio".equals(type)
                                || "image".equals(type)
                                || "file".equals(type)
                                || block.has("image_url")
                                || block.has("inlineData")
                                || block.has("inline_data")
                                || block.has("fileData")
                                || block.has("file_data")) {
                            strippedMedia = true;
                        }
                    }
                    if (strippedMedia) {
                        if (textOut.length() > 0) {
                            textOut.append('\n').append(OMITTED_MEDIA_NOTE);
                        } else {
                            textOut.append(OMITTED_MEDIA_NOTE);
                        }
                    }
                    msg.put("content", textOut.length() > 0 ? textOut.toString() : (strippedMedia ? OMITTED_MEDIA_NOTE : ""));
                }
            }
        } catch (Exception ignored) {
        }
    }

    /**
     * Repairs OpenAI chat/completions {@code messages} arrays: removes orphan {@code role:"tool"}
     * entries, fills synthetic outputs for dangling {@code tool_calls}, guarantees non-empty tool
     * content, and normalizes malformed tool-call {@code arguments} to valid JSON objects.
     */
    public static void sanitizeOpenAiMessages(JSONObject reqJson) {
        if (reqJson == null) return;
        try {
            JSONArray messages = reqJson.optJSONArray("messages");
            if (messages == null || messages.length() == 0) {
                return;
            }
            JSONArray sanitized = new JSONArray();
            LinkedHashSet<String> pendingCallIds = new LinkedHashSet<>();

            for (int i = 0; i < messages.length(); i++) {
                JSONObject msg = messages.optJSONObject(i);
                if (msg == null) continue;
                String role = optNonNullString(msg, "role").trim();

                if ("tool".equals(role)) {
                    String tcId = optNonNullString(msg, "tool_call_id").trim();
                    if (tcId.isEmpty() || !pendingCallIds.contains(tcId)) {
                        continue;
                    }
                    pendingCallIds.remove(tcId);
                    if (!msg.has("content") || msg.isNull("content") || optNonNullString(msg, "content").isEmpty()) {
                        msg.put("content", "(no output)");
                    }
                    sanitized.put(msg);
                    continue;
                }

                if (!pendingCallIds.isEmpty()) {
                    for (String missingId : pendingCallIds) {
                        JSONObject synthetic = new JSONObject();
                        synthetic.put("role", "tool");
                        synthetic.put("tool_call_id", missingId);
                        synthetic.put("content", "Tool execution did not return output (interrupted or failed).");
                        sanitized.put(synthetic);
                    }
                    pendingCallIds.clear();
                }

                if ("assistant".equals(role) && msg.has("tool_calls")) {
                    JSONArray tcs = msg.optJSONArray("tool_calls");
                    if (tcs == null || tcs.length() == 0) {
                        msg.remove("tool_calls");
                    } else {
                        if (!msg.has("content") || msg.isNull("content")) {
                            msg.put("content", "");
                        }
                        JSONArray cleanedTcs = new JSONArray();
                        for (int j = 0; j < tcs.length(); j++) {
                            JSONObject tc = tcs.optJSONObject(j);
                            if (tc == null) continue;
                            String id = optNonNullString(tc, "id").trim();
                            if (id.isEmpty()) {
                                id = "call_sanitized_" + i + "_" + j;
                                tc.put("id", id);
                            }
                            pendingCallIds.add(id);
                            JSONObject fn = tc.optJSONObject("function");
                            if (fn != null) {
                                Object rawObj = fn.opt("arguments");
                                if (rawObj instanceof JSONObject) {
                                    fn.put("arguments", rawObj.toString());
                                } else {
                                    String rawArgs = optNonNullString(fn, "arguments");
                                    if (parseStrictToolArgs(rawArgs) == null || rawArgs.trim().isEmpty()) {
                                        fn.put("arguments", "{}");
                                    }
                                }
                            }
                            cleanedTcs.put(tc);
                        }
                        if (cleanedTcs.length() == 0) {
                            msg.remove("tool_calls");
                        } else if (cleanedTcs.length() != tcs.length()) {
                            msg.put("tool_calls", cleanedTcs);
                        }
                    }
                }
                sanitized.put(msg);
            }

            if (!pendingCallIds.isEmpty()) {
                for (String missingId : pendingCallIds) {
                    JSONObject synthetic = new JSONObject();
                    synthetic.put("role", "tool");
                    synthetic.put("tool_call_id", missingId);
                    synthetic.put("content", "Tool execution did not return output (interrupted or failed).");
                    sanitized.put(synthetic);
                }
                pendingCallIds.clear();
            }

            reqJson.put("messages", sanitized);
        } catch (Exception ignored) {
        }
    }

    private static final String[] LOCAL_PRIORITY_TOOL_KEYS = new String[]{
            "read_file", "write_file", "edit_file", "run_command",
            "grep", "search", "find", "list", "view", "replace", "command"
    };

    private static boolean isPriorityLocalTool(String toolName) {
        if (toolName == null || toolName.isEmpty()) return false;
        String lower = toolName.toLowerCase(Locale.US);
        for (String key : LOCAL_PRIORITY_TOOL_KEYS) {
            if (lower.equals(key) || lower.contains(key)) {
                return true;
            }
        }
        return false;
    }

    private static void truncateSchemaDescriptions(Object node, int maxLen) {
        truncateSchemaDescriptions(node, maxLen, 0);
    }

    private static void truncateSchemaDescriptions(Object node, int maxLen, int depth) {
        if (node == null || node == JSONObject.NULL || maxLen < 4 || depth > MAX_ESTIMATE_DEPTH) {
            return;
        }
        if (node instanceof JSONObject) {
            JSONObject obj = (JSONObject) node;
            if (obj.has("description") && obj.opt("description") instanceof String) {
                String d = obj.optString("description", "");
                if (d.length() > maxLen) {
                    try {
                        obj.put("description", d.substring(0, maxLen - 3) + "...");
                    } catch (Exception ignored) {
                    }
                }
            }
            Iterator<String> keys = obj.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                if (!"description".equals(k)) {
                    truncateSchemaDescriptions(obj.opt(k), maxLen, depth + 1);
                }
            }
        } else if (node instanceof JSONArray) {
            JSONArray arr = (JSONArray) node;
            for (int i = 0; i < arr.length(); i++) {
                truncateSchemaDescriptions(arr.opt(i), maxLen, depth + 1);
            }
        }
    }

    private static final String[] LOCAL_COMPACT_STRIP_TAGS = {
            "skills",
            "featured_plugins",
            "slash_commands",
            "artifacts",
            "conversation_transcript",
            "subagents",
            "messaging",
            "mcp_servers"
    };

    private static final String LOCAL_TRUNCATION_MARKER = "\n[... truncated for local context ...]";

    /**
     * Removes {@code <tag>...</tag>} or {@code <tag ...>...</tag>} blocks using plain {@code indexOf}
     * scans (no regex backtracking) and collapses excess blank lines.
     */
    private static String stripXmlBlock(String text, String tag) {
        if (text == null || text.isEmpty() || tag == null || tag.isEmpty()) {
            return text == null ? "" : text;
        }
        String openPrefix = "<" + tag;
        String closeTag = "</" + tag + ">";
        StringBuilder sb = null;
        int pos = 0;
        int len = text.length();
        while (pos < len) {
            int start = text.indexOf(openPrefix, pos);
            if (start < 0) {
                break;
            }
            int afterName = start + openPrefix.length();
            if (afterName >= len) {
                break;
            }
            char next = text.charAt(afterName);
            if (next != '>' && next != ' ' && next != '\t' && next != '\n' && next != '\r') {
                if (sb == null) {
                    sb = new StringBuilder(len);
                }
                sb.append(text, pos, afterName);
                pos = afterName;
                continue;
            }
            int openEnd = text.indexOf('>', afterName);
            if (openEnd < 0) {
                break;
            }
            int closeIdx = text.indexOf(closeTag, openEnd + 1);
            if (closeIdx < 0) {
                break;
            }
            if (sb == null) {
                sb = new StringBuilder(len);
            }
            sb.append(text, pos, start);
            pos = closeIdx + closeTag.length();
        }
        if (sb == null) {
            return text;
        }
        sb.append(text, pos, len);
        String out = sb.toString();
        while (out.contains("\n\n\n")) {
            out = out.replace("\n\n\n", "\n\n");
        }
        return out.trim();
    }

    private static boolean isSystemOrDeveloperRole(String role) {
        return "system".equals(role) || "developer".equals(role);
    }

    private static String applySystemTagStrip(String text, String[] tags) {
        String cur = text;
        for (String tag : tags) {
            cur = stripXmlBlock(cur, tag);
        }
        return cur;
    }

    private static void stripXmlTagsFromSystemMessages(JSONArray messages, String[] tags) {
        if (messages == null) return;
        for (int i = 0; i < messages.length(); i++) {
            JSONObject msg = messages.optJSONObject(i);
            if (msg == null || !isSystemOrDeveloperRole(optNonNullString(msg, "role"))) {
                continue;
            }
            Object content = msg.opt("content");
            try {
                if (content instanceof String) {
                    String updated = applySystemTagStrip((String) content, tags);
                    if (!updated.equals(content)) {
                        msg.put("content", updated);
                    }
                } else if (content instanceof JSONArray) {
                    JSONArray parts = (JSONArray) content;
                    for (int p = 0; p < parts.length(); p++) {
                        JSONObject part = parts.optJSONObject(p);
                        if (part != null && part.opt("text") instanceof String) {
                            String orig = part.optString("text", "");
                            String updated = applySystemTagStrip(orig, tags);
                            if (!updated.equals(orig)) {
                                part.put("text", updated);
                            }
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        }
    }

    private static final int LOCAL_BASE_TEMPLATE_TOKENS = 48;
    private static final int LOCAL_PER_MESSAGE_OVERHEAD_TOKENS = 12;
    private static final int LOCAL_PER_TOOL_OVERHEAD_TOKENS = 28;
    private static final String LOCAL_TAIL_TRUNCATION_MARKER =
            "\n[... earlier context truncated for local context ...]\n";

    /**
     * Estimates tokens for a Gemini/CloudCode {@code countTokens} payload targeting a compacted
     * local model: strips base64 payloads and caps system/tool schema contribution to match what
     * Stage A/B/C compaction will actually transmit to {@code llama-server}.
     */
    static int estimateCompactedLocalGeminiTokens(JSONObject reqJson, int localCtx) {
        if (reqJson == null) return 1;
        JSONObject inner = reqJson.optJSONObject("request");
        if (inner == null) inner = reqJson;
        int ctx = localCtx > 0 ? localCtx : 8192;
        int sysCap = Math.max(256, ctx * 30 / 100);
        int toolsCap = Math.max(256, ctx * 35 / 100);

        int sysTokens = 0;
        Object sysNode = inner.has("systemInstruction")
                ? inner.opt("systemInstruction")
                : inner.opt("system_instruction");
        if (sysNode != null) {
            long sysChars = estimateStrippedSystemChars(sysNode, 0);
            sysTokens = sysChars > 0L ? (int) Math.min(sysCap, Math.max(1L, (sysChars + 3L) / 4L)) : 0;
        }

        int toolTokens = 0;
        Object toolsNode = inner.opt("tools");
        if (toolsNode != null) {
            long[] toolStats = new long[2];
            accumulatePromptEstimate(toolsNode, "tools", 0, toolStats);
            long rawToolToks = toolStats[0] > 0L ? Math.max(1L, (toolStats[0] + 3L) / 4L) : 0L;
            toolTokens = (int) Math.min(toolsCap, rawToolToks);
        }

        long[] contentStats = new long[2];
        Object contentsNode = inner.opt("contents");
        if (contentsNode != null) {
            accumulatePromptEstimate(contentsNode, "contents", 0, contentStats);
        } else if (sysNode == null && toolsNode == null) {
            accumulatePromptEstimate(inner, null, 0, contentStats);
        }
        long contentToks = (contentStats[0] > 0L ? Math.max(1L, (contentStats[0] + 3L) / 4L) : 0L)
                + contentStats[1] * (long) VISION_TOKENS_PER_IMAGE;

        long total = (long) sysTokens + (long) toolTokens + contentToks;
        if (total <= 0L) return 1;
        return (int) Math.min(Integer.MAX_VALUE, total);
    }

    private static long estimateStrippedSystemChars(Object node, int depth) {
        if (node == null || node == JSONObject.NULL || depth > MAX_ESTIMATE_DEPTH) return 0L;
        if (node instanceof String) {
            return applySystemTagStrip((String) node, LOCAL_COMPACT_STRIP_TAGS).length();
        }
        if (node instanceof JSONObject) {
            long sum = 0L;
            JSONObject obj = (JSONObject) node;
            Iterator<String> keys = obj.keys();
            while (keys.hasNext()) {
                sum += estimateStrippedSystemChars(obj.opt(keys.next()), depth + 1);
            }
            return sum;
        }
        if (node instanceof JSONArray) {
            long sum = 0L;
            JSONArray arr = (JSONArray) node;
            for (int i = 0; i < arr.length(); i++) {
                sum += estimateStrippedSystemChars(arr.opt(i), depth + 1);
            }
            return sum;
        }
        return 0L;
    }

    private static int estimateJsonSerializedChars(Object node, int depth) {
        if (node == null || node == JSONObject.NULL || depth > MAX_ESTIMATE_DEPTH) {
            return 4;
        }
        if (node instanceof String) {
            return ((String) node).length() + 2;
        }
        if (node instanceof JSONObject) {
            JSONObject obj = (JSONObject) node;
            int sum = 2;
            Iterator<String> keys = obj.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                sum += k.length() + 4 + estimateJsonSerializedChars(obj.opt(k), depth + 1);
            }
            return sum;
        }
        if (node instanceof JSONArray) {
            JSONArray arr = (JSONArray) node;
            int sum = 2;
            for (int i = 0; i < arr.length(); i++) {
                sum += 1 + estimateJsonSerializedChars(arr.opt(i), depth + 1);
            }
            return sum;
        }
        return 6;
    }

    private static int charsToLocalTokens(int chars) {
        if (chars <= 0) return 0;
        // Conservative ~2.5 chars/token for dense code/JSON/Indonesian + --jinja chat formatting.
        return (chars * 2 + 4) / 5;
    }

    private static int estimateSingleMessageTokens(JSONObject msg) {
        if (msg == null) return 0;
        return LOCAL_PER_MESSAGE_OVERHEAD_TOKENS + charsToLocalTokens(estimateJsonSerializedChars(msg, 0));
    }

    private static int estimateSingleToolTokens(JSONObject tool) {
        if (tool == null) return 0;
        return LOCAL_PER_TOOL_OVERHEAD_TOKENS + charsToLocalTokens(estimateJsonSerializedChars(tool, 0));
    }

    private static int estimateOpenAiPromptTokens(JSONObject oaiReq) {
        if (oaiReq == null) return 0;
        int tokens = LOCAL_BASE_TEMPLATE_TOKENS;
        JSONArray messages = oaiReq.optJSONArray("messages");
        if (messages != null) {
            for (int i = 0; i < messages.length(); i++) {
                tokens += estimateSingleMessageTokens(messages.optJSONObject(i));
            }
        }
        JSONArray tools = oaiReq.optJSONArray("tools");
        if (tools != null) {
            for (int i = 0; i < tools.length(); i++) {
                tokens += estimateSingleToolTokens(tools.optJSONObject(i));
            }
        }
        return tokens;
    }

    private static String truncateWithMarker(String text, int maxChars) {
        if (text == null || maxChars <= 0 || text.length() <= maxChars) {
            return text == null ? "" : text;
        }
        if (maxChars <= LOCAL_TRUNCATION_MARKER.length()) {
            return text.substring(0, maxChars);
        }
        return text.substring(0, maxChars - LOCAL_TRUNCATION_MARKER.length()) + LOCAL_TRUNCATION_MARKER;
    }

    /**
     * Truncates a user message while preserving the trailing {@code <USER_REQUEST>} block
     * (and discarding leading Antigravity metadata/context wrappers first).
     */
    static String truncateUserTextPreservingRequest(String text, int maxChars) {
        if (text == null || maxChars <= 0 || text.length() <= maxChars) {
            return text == null ? "" : text;
        }
        int reqIdx = text.lastIndexOf("<USER_REQUEST>");
        if (reqIdx < 0) {
            reqIdx = text.toLowerCase(Locale.US).lastIndexOf("<user_request>");
        }
        if (reqIdx < 0) {
            return truncateWithMarker(text, maxChars);
        }
        String tail = text.substring(reqIdx);
        if (tail.length() + LOCAL_TAIL_TRUNCATION_MARKER.length() <= maxChars) {
            int headBudget = maxChars - tail.length() - LOCAL_TAIL_TRUNCATION_MARKER.length();
            if (headBudget >= 48) {
                return text.substring(0, headBudget) + LOCAL_TAIL_TRUNCATION_MARKER + tail;
            }
            return LOCAL_TAIL_TRUNCATION_MARKER.trim() + "\n" + tail;
        }
        if (tail.length() <= maxChars) {
            return tail;
        }
        // Even <USER_REQUEST> itself exceeds maxChars: preserve opening tag + tail end (actual question)
        String tagPrefix = "<USER_REQUEST>\n[... truncated ...]\n";
        if (maxChars <= tagPrefix.length() + 16) {
            return tail.substring(tail.length() - maxChars);
        }
        int keepTail = maxChars - tagPrefix.length();
        return tagPrefix + tail.substring(tail.length() - keepTail);
    }

    private static int countSystemMessageChars(JSONArray messages) {
        if (messages == null) return 0;
        int total = 0;
        for (int i = 0; i < messages.length(); i++) {
            JSONObject msg = messages.optJSONObject(i);
            if (msg == null || !isSystemOrDeveloperRole(optNonNullString(msg, "role"))) continue;
            Object content = msg.opt("content");
            if (content instanceof String) {
                total += ((String) content).length();
            } else if (content instanceof JSONArray) {
                JSONArray parts = (JSONArray) content;
                for (int p = 0; p < parts.length(); p++) {
                    JSONObject part = parts.optJSONObject(p);
                    if (part != null && part.opt("text") instanceof String) {
                        total += part.optString("text", "").length();
                    }
                }
            }
        }
        return total;
    }

    private static void truncateSystemMessages(JSONArray messages, int maxTotalChars) {
        if (messages == null || maxTotalChars <= 0) return;
        int remaining = maxTotalChars;
        for (int i = 0; i < messages.length(); i++) {
            JSONObject msg = messages.optJSONObject(i);
            if (msg == null || !isSystemOrDeveloperRole(optNonNullString(msg, "role"))) {
                continue;
            }
            Object content = msg.opt("content");
            try {
                if (content instanceof String) {
                    String s = (String) content;
                    if (s.length() > remaining) {
                        msg.put("content", truncateWithMarker(s, remaining));
                        remaining = 0;
                    } else {
                        remaining -= s.length();
                    }
                } else if (content instanceof JSONArray) {
                    JSONArray parts = (JSONArray) content;
                    for (int p = 0; p < parts.length(); p++) {
                        JSONObject part = parts.optJSONObject(p);
                        if (part != null && part.opt("text") instanceof String) {
                            String s = part.optString("text", "");
                            if (s.length() > remaining) {
                                part.put("text", truncateWithMarker(s, remaining));
                                remaining = 0;
                            } else {
                                remaining -= s.length();
                            }
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        }
    }

    private static void truncateSingleMessageContent(JSONObject msg, int maxChars, boolean preserveUserRequest) {
        if (msg == null || maxChars <= 0) return;
        Object content = msg.opt("content");
        try {
            if (content instanceof String) {
                String s = (String) content;
                if (s.length() > maxChars) {
                    msg.put("content", preserveUserRequest
                            ? truncateUserTextPreservingRequest(s, maxChars)
                            : truncateWithMarker(s, maxChars));
                }
            } else if (content instanceof JSONArray) {
                JSONArray parts = (JSONArray) content;
                // Find last text part containing <USER_REQUEST> when preserving user request
                int reqPartIdx = -1;
                if (preserveUserRequest) {
                    for (int p = parts.length() - 1; p >= 0; p--) {
                        JSONObject part = parts.optJSONObject(p);
                        if (part != null && part.opt("text") instanceof String) {
                            String s = part.optString("text", "");
                            if (s.contains("<USER_REQUEST>") || s.toLowerCase(Locale.US).contains("<user_request>")) {
                                reqPartIdx = p;
                                break;
                            }
                        }
                    }
                }
                if (reqPartIdx >= 0) {
                    for (int p = 0; p < parts.length(); p++) {
                        JSONObject part = parts.optJSONObject(p);
                        if (part != null && part.opt("text") instanceof String) {
                            if (p == reqPartIdx) {
                                String s = part.optString("text", "");
                                if (s.length() > maxChars) {
                                    part.put("text", truncateUserTextPreservingRequest(s, maxChars));
                                }
                            } else {
                                part.put("text", "");
                            }
                        }
                    }
                    return;
                }
                int remaining = maxChars;
                for (int p = 0; p < parts.length(); p++) {
                    JSONObject part = parts.optJSONObject(p);
                    if (part != null && part.opt("text") instanceof String) {
                        String s = part.optString("text", "");
                        if (s.length() > remaining) {
                            part.put("text", truncateWithMarker(s, remaining));
                            remaining = 0;
                        } else {
                            remaining -= s.length();
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }

    private static void removeLastTool(JSONArray tools) {
        if (tools == null || tools.length() == 0) return;
        tools.remove(tools.length() - 1);
    }

    private static void cleanupToolChoiceAfterEmptyTools(JSONObject oaiReq) {
        oaiReq.remove("tools");
        Object tc = oaiReq.opt("tool_choice");
        if (tc instanceof String) {
            String s = (String) tc;
            if ("auto".equals(s) || "required".equals(s)) {
                oaiReq.remove("tool_choice");
            }
        } else if (tc instanceof JSONObject) {
            oaiReq.remove("tool_choice");
        }
    }

    private static boolean isSingleForcedTool(JSONArray tools, String forcedToolName) {
        if (tools == null || tools.length() != 1 || forcedToolName == null || forcedToolName.isEmpty()) {
            return false;
        }
        JSONObject only = tools.optJSONObject(0);
        JSONObject onlyFn = only != null ? only.optJSONObject("function") : null;
        String onlyName = onlyFn != null
                ? optNonNullString(onlyFn, "name").trim()
                : (only != null ? optNonNullString(only, "name").trim() : "");
        return forcedToolName.equals(onlyName);
    }

    /**
     * Compacts an OpenAI chat request for small-context local models by truncating verbose
     * tool/parameter descriptions and capping tool definitions (keeping any forced
     * {@code tool_choice} function and core coding tools first).
     */
    public static void compactOpenAiRequestForLocal(JSONObject oaiReq, int maxTools) {
        compactOpenAiRequestForLocal(oaiReq, maxTools, 0);
    }

    /**
     * Compacts an OpenAI chat request for small-context local models: strips heavy non-essential
     * XML catalog blocks from system/developer messages, trims/caps tool schemas deterministically
     * for KV-cache prefix stability, trims oldest complete conversation turn groups while
     * preserving role alternation and {@code <USER_REQUEST>}, and clamps {@code max_tokens}.
     */
    public static void compactOpenAiRequestForLocal(JSONObject oaiReq, int maxTools, int contextWindowTokens) {
        if (oaiReq == null) return;

        JSONArray messages = oaiReq.optJSONArray("messages");
        // Stage A: strip heavy XML catalog blocks while preserving identity/guidelines/rules.
        if (messages != null && messages.length() > 0) {
            stripXmlTagsFromSystemMessages(messages, LOCAL_COMPACT_STRIP_TAGS);
        }

        // Compute deterministic Stage C budgets strictly from contextWindowTokens so that
        // system prompt + tool definitions remain byte-identical across turns (KV-cache prefix reuse).
        int promptBudget = 0;
        if (contextWindowTokens > 0) {
            int stableOutputReserve = Math.min(2048, Math.max(512, contextWindowTokens / 4));
            int safetyMargin = Math.max(384, contextWindowTokens / 8);
            promptBudget = Math.max(512, contextWindowTokens - stableOutputReserve - safetyMargin);
        }

        // Stage A2 (deterministic system cap for KV-cache stability when contextWindowTokens > 0)
        if (contextWindowTokens > 0 && messages != null && messages.length() > 0) {
            int stableSysMaxChars = Math.max(900, (int) ((promptBudget * 30L / 100L) * 5L / 2L));
            if (countSystemMessageChars(messages) > stableSysMaxChars) {
                stripXmlTagsFromSystemMessages(messages, new String[]{"user_rules"});
                if (countSystemMessageChars(messages) > stableSysMaxChars) {
                    truncateSystemMessages(messages, stableSysMaxChars);
                }
            }
        }

        // Stage B: compact and cap tool definitions deterministically.
        String forcedToolName = "";
        JSONObject tcObj = oaiReq.optJSONObject("tool_choice");
        if (tcObj != null) {
            JSONObject tcFn = tcObj.optJSONObject("function");
            if (tcFn != null) {
                forcedToolName = optNonNullString(tcFn, "name").trim();
            }
        }

        JSONArray tools = oaiReq.optJSONArray("tools");
        List<Integer> toolTokenCache = new ArrayList<>();
        int totalToolTokens = 0;
        if (tools != null && tools.length() > 0) {
            int descLimit = (contextWindowTokens > 0 && contextWindowTokens <= 8192)
                    ? 64
                    : ((contextWindowTokens > 0 && contextWindowTokens <= 16384) ? 96 : 160);
            int limit = Math.max(8, maxTools <= 0 ? 24 : maxTools);

            List<JSONObject> forced = new ArrayList<>();
            List<JSONObject> prioritized = new ArrayList<>();
            List<JSONObject> others = new ArrayList<>();
            boolean hadNullEntries = false;

            for (int i = 0; i < tools.length(); i++) {
                JSONObject t = tools.optJSONObject(i);
                if (t == null) {
                    hadNullEntries = true;
                    continue;
                }
                JSONObject fn = t.optJSONObject("function");
                truncateSchemaDescriptions(fn != null ? fn : t, descLimit);
                String name = fn != null ? optNonNullString(fn, "name").trim() : optNonNullString(t, "name").trim();
                if (!forcedToolName.isEmpty() && forcedToolName.equals(name)) {
                    forced.add(t);
                } else if (isPriorityLocalTool(name)) {
                    prioritized.add(t);
                } else {
                    others.add(t);
                }
            }

            int totalValid = forced.size() + prioritized.size() + others.size();
            if (totalValid > limit || hadNullEntries) {
                JSONArray trimmed = new JSONArray();
                for (JSONObject t : forced) {
                    if (trimmed.length() >= limit) break;
                    trimmed.put(t);
                }
                for (JSONObject t : prioritized) {
                    if (trimmed.length() >= limit) break;
                    trimmed.put(t);
                }
                for (JSONObject t : others) {
                    if (trimmed.length() >= limit) break;
                    trimmed.put(t);
                }
                try {
                    oaiReq.put("tools", trimmed);
                    tools = trimmed;
                } catch (Exception ignored) {
                }
            }

            if (contextWindowTokens > 0) {
                int stableToolsBudget = Math.max(256, promptBudget * 35 / 100);
                for (int i = 0; i < tools.length(); i++) {
                    int tok = estimateSingleToolTokens(tools.optJSONObject(i));
                    toolTokenCache.add(tok);
                    totalToolTokens += tok;
                }
                if (totalToolTokens > stableToolsBudget) {
                    toolTokenCache.clear();
                    totalToolTokens = 0;
                    for (int i = 0; i < tools.length(); i++) {
                        JSONObject t = tools.optJSONObject(i);
                        if (t != null) {
                            JSONObject fn = t.optJSONObject("function");
                            truncateSchemaDescriptions(fn != null ? fn : t, 48);
                        }
                        int tok = estimateSingleToolTokens(t);
                        toolTokenCache.add(tok);
                        totalToolTokens += tok;
                    }
                    while (totalToolTokens > stableToolsBudget && tools.length() > 0) {
                        if (isSingleForcedTool(tools, forcedToolName)
                                && totalToolTokens <= promptBudget * 55 / 100) {
                            break;
                        }
                        int lastIdx = tools.length() - 1;
                        removeLastTool(tools);
                        totalToolTokens -= toolTokenCache.remove(lastIdx);
                    }
                    if (tools.length() == 0) {
                        cleanupToolChoiceAfterEmptyTools(oaiReq);
                        tools = null;
                        totalToolTokens = 0;
                    }
                }
            }
        }

        // Stage C: enforce context-window budget when caller supplies real n_ctx.
        if (contextWindowTokens <= 0) {
            return;
        }

        // Split messages into leading system/developer prefix and conversation turns.
        messages = oaiReq.optJSONArray("messages");
        List<JSONObject> sysMsgs = new ArrayList<>();
        List<JSONObject> convMsgs = new ArrayList<>();
        int totalSysTokens = 0;
        int totalConvTokens = 0;
        JSONObject lastUserSnapshot = null;
        if (messages != null && messages.length() > 0) {
            boolean seenConv = false;
            for (int i = 0; i < messages.length(); i++) {
                JSONObject m = messages.optJSONObject(i);
                if (m == null) continue;
                String role = optNonNullString(m, "role").trim();
                if (!seenConv && isSystemOrDeveloperRole(role)) {
                    sysMsgs.add(m);
                    totalSysTokens += estimateSingleMessageTokens(m);
                } else {
                    seenConv = true;
                    convMsgs.add(m);
                    totalConvTokens += estimateSingleMessageTokens(m);
                    if ("user".equals(role)) {
                        lastUserSnapshot = m;
                    }
                }
            }
        }

        boolean hadConvOriginally = !convMsgs.isEmpty();
        int totalPromptTokens = LOCAL_BASE_TEMPLATE_TOKENS + totalSysTokens + totalToolTokens + totalConvTokens;

        // C3: drop oldest COMPLETE turn groups (starting at each "user" message) to preserve
        // strict role alternation and valid assistant(tool_calls)->tool pairs in O(N) time.
        if (totalPromptTokens > promptBudget && !convMsgs.isEmpty()) {
            List<List<JSONObject>> turnGroups = new ArrayList<>();
            List<Integer> groupTokens = new ArrayList<>();
            List<JSONObject> curGroup = null;
            int curTok = 0;
            for (JSONObject m : convMsgs) {
                String role = optNonNullString(m, "role").trim();
                if ("user".equals(role) || curGroup == null) {
                    if (curGroup != null && !curGroup.isEmpty()) {
                        turnGroups.add(curGroup);
                        groupTokens.add(curTok);
                    }
                    curGroup = new ArrayList<>();
                    curTok = 0;
                }
                curGroup.add(m);
                curTok += estimateSingleMessageTokens(m);
            }
            if (curGroup != null && !curGroup.isEmpty()) {
                turnGroups.add(curGroup);
                groupTokens.add(curTok);
            }

            while (totalPromptTokens > promptBudget && turnGroups.size() > 1) {
                turnGroups.remove(0);
                int dropped = groupTokens.remove(0);
                totalConvTokens -= dropped;
                totalPromptTokens -= dropped;
            }

            // If still over budget within the final turn group, trim oldest internal
            // assistant(+tool) rounds after the group's user message, then truncate bulky
            // tool outputs, then truncate the user message while preserving <USER_REQUEST>.
            if (totalPromptTokens > promptBudget && turnGroups.size() == 1) {
                List<JSONObject> lastGroup = turnGroups.get(0);
                // 1) Drop oldest internal assistant(+tool) sub-rounds while keeping index 0 (user)
                //    and keeping the latest trailing assistant(+tool) exchange if present.
                while (totalPromptTokens > promptBudget && lastGroup.size() > 3) {
                    int dropStart = "user".equals(optNonNullString(lastGroup.get(0), "role").trim()) ? 1 : 0;
                    if (dropStart >= lastGroup.size() - 1) break;
                    int dropEnd = dropStart + 1;
                    while (dropEnd < lastGroup.size()
                            && "tool".equals(optNonNullString(lastGroup.get(dropEnd), "role").trim())) {
                        dropEnd++;
                    }
                    // Preserve at least the final assistant+tool exchange if removing would empty everything after user
                    if (dropEnd >= lastGroup.size()) break;
                    int droppedToks = 0;
                    for (int k = dropEnd - 1; k >= dropStart; k--) {
                        droppedToks += estimateSingleMessageTokens(lastGroup.remove(k));
                    }
                    totalConvTokens -= droppedToks;
                    totalPromptTokens -= droppedToks;
                }

                // 2) Truncate large tool outputs inside the remaining turn group.
                if (totalPromptTokens > promptBudget) {
                    for (JSONObject m : lastGroup) {
                        if (totalPromptTokens <= promptBudget) break;
                        if ("tool".equals(optNonNullString(m, "role").trim())) {
                            int before = estimateSingleMessageTokens(m);
                            int excessToks = totalPromptTokens - promptBudget;
                            int targetToks = Math.max(96, before - excessToks);
                            int maxChars = Math.max(200, (targetToks - LOCAL_PER_MESSAGE_OVERHEAD_TOKENS) * 5 / 2);
                            truncateSingleMessageContent(m, maxChars, false);
                            int after = estimateSingleMessageTokens(m);
                            totalConvTokens -= (before - after);
                            totalPromptTokens -= (before - after);
                        }
                    }
                }

                // 3) Truncate the remaining user message preserving <USER_REQUEST> tail.
                if (totalPromptTokens > promptBudget) {
                    for (int k = lastGroup.size() - 1; k >= 0; k--) {
                        if (totalPromptTokens <= promptBudget) break;
                        JSONObject m = lastGroup.get(k);
                        if ("user".equals(optNonNullString(m, "role").trim())) {
                            int before = estimateSingleMessageTokens(m);
                            int otherToks = Math.max(0, totalPromptTokens - before);
                            int availToks = Math.max(128, promptBudget - otherToks);
                            int maxChars = Math.max(128, (availToks - LOCAL_PER_MESSAGE_OVERHEAD_TOKENS - 24) * 5 / 2);
                            truncateSingleMessageContent(m, maxChars, true);
                            int after = estimateSingleMessageTokens(m);
                            totalConvTokens -= (before - after);
                            totalPromptTokens -= (before - after);
                        }
                    }
                }
            }

            // Rebuild convMsgs from surviving turnGroups
            convMsgs.clear();
            for (List<JSONObject> g : turnGroups) {
                convMsgs.addAll(g);
            }

            // Emergency fallback: ONLY drop tools if system + tools alone leave < 256 tokens
            // of conversation room (never mutate stable KV-cache tool prefix on normal long turns).
            if (totalPromptTokens > promptBudget
                    && (LOCAL_BASE_TEMPLATE_TOKENS + totalSysTokens + totalToolTokens + 256 > promptBudget)
                    && tools != null && tools.length() > 0) {
                while (totalPromptTokens > promptBudget && tools.length() > 0) {
                    int lastIdx = tools.length() - 1;
                    removeLastTool(tools);
                    int popped = lastIdx < toolTokenCache.size() ? toolTokenCache.remove(lastIdx) : 0;
                    totalToolTokens -= popped;
                    totalPromptTokens -= popped;
                }
                if (tools.length() == 0) {
                    cleanupToolChoiceAfterEmptyTools(oaiReq);
                    tools = null;
                }
            }
        }

        // Ensure valid role alternation (never system -> assistant) and >= 1 non-system message.
        if (hadConvOriginally) {
            while (convMsgs.size() > 1 && !"user".equals(optNonNullString(convMsgs.get(0), "role").trim())) {
                convMsgs.remove(0);
            }
            if (convMsgs.isEmpty()) {
                if (lastUserSnapshot != null) {
                    convMsgs.add(lastUserSnapshot);
                } else {
                    try {
                        convMsgs.add(new JSONObject().put("role", "user").put("content", "Continue."));
                    } catch (Exception ignored) {
                    }
                }
            } else if (!"user".equals(optNonNullString(convMsgs.get(0), "role").trim())) {
                try {
                    convMsgs.add(0, new JSONObject().put("role", "user").put("content", "Continue."));
                } catch (Exception ignored) {
                }
            }
        }

        if (messages != null) {
            JSONArray rebuilt = new JSONArray();
            for (JSONObject m : sysMsgs) rebuilt.put(m);
            for (JSONObject m : convMsgs) rebuilt.put(m);
            try {
                oaiReq.put("messages", rebuilt);
            } catch (Exception ignored) {
            }
            sanitizeOpenAiMessages(oaiReq);
            // Post-sanitize guard: guarantee >= 1 non-system message starting with user
            if (hadConvOriginally) {
                JSONArray afterSan = oaiReq.optJSONArray("messages");
                int nonSysCount = 0;
                int firstNonSysIdx = -1;
                if (afterSan != null) {
                    for (int i = 0; i < afterSan.length(); i++) {
                        JSONObject m = afterSan.optJSONObject(i);
                        if (m != null && !isSystemOrDeveloperRole(optNonNullString(m, "role").trim())) {
                            if (firstNonSysIdx < 0) firstNonSysIdx = i;
                            nonSysCount++;
                        }
                    }
                }
                if (nonSysCount == 0 && afterSan != null) {
                    try {
                        afterSan.put(lastUserSnapshot != null
                                ? lastUserSnapshot
                                : new JSONObject().put("role", "user").put("content", "Continue."));
                    } catch (Exception ignored) {
                    }
                } else if (firstNonSysIdx >= 0 && afterSan != null) {
                    JSONObject firstNonSys = afterSan.optJSONObject(firstNonSysIdx);
                    if (firstNonSys != null && !"user".equals(optNonNullString(firstNonSys, "role").trim())) {
                        JSONArray fixed = new JSONArray();
                        for (int i = 0; i < firstNonSysIdx; i++) fixed.put(afterSan.opt(i));
                        try {
                            fixed.put(new JSONObject().put("role", "user").put("content", "Continue."));
                        } catch (Exception ignored) {
                        }
                        for (int i = firstNonSysIdx; i < afterSan.length(); i++) fixed.put(afterSan.opt(i));
                        try {
                            oaiReq.put("messages", fixed);
                        } catch (Exception ignored) {
                        }
                    }
                }
            }
        }

        // C4: ALWAYS clamp max_tokens (even when requestedOut == 0 / omitted) so llama-server
        // reserves output budget cleanly without overflowing n_ctx or OOMing.
        int requestedOut = oaiReq.optInt("max_tokens", 0);
        int finalEst = estimateOpenAiPromptTokens(oaiReq);
        int remainingCtx = Math.max(128, contextWindowTokens - finalEst - 128);
        int defaultOutCap = Math.min(4096, Math.max(256, contextWindowTokens / 4));
        try {
            if (requestedOut > 0) {
                int maxSafeOut = Math.min(requestedOut, remainingCtx);
                if (maxSafeOut < requestedOut) {
                    oaiReq.put("max_tokens", maxSafeOut);
                }
            } else {
                oaiReq.put("max_tokens", Math.min(defaultOutCap, remainingCtx));
            }
        } catch (Exception ignored) {
        }
    }

    public static void streamOpenAiSseToCloudCode(InputStream upstream, OutputStream clientOut) throws Exception {
        streamOpenAiSseToCloudCode(upstream, clientOut, null, 0);
    }

    static void streamOpenAiSseToCloudCode(InputStream upstream,
                                           OutputStream clientOut,
                                           CloudCodeHybridProxy.StreamMetrics metrics) throws Exception {
        streamOpenAiSseToCloudCode(upstream, clientOut, metrics, 0);
    }

    static void streamOpenAiSseToCloudCode(InputStream upstream,
                                           OutputStream clientOut,
                                           CloudCodeHybridProxy.StreamMetrics metrics,
                                           int approxPromptTokens) throws Exception {
        streamOpenAiSseToCloudCode(upstream, clientOut, metrics, approxPromptTokens, true);
    }

    static void streamOpenAiSseToCloudCode(InputStream upstream,
                                           OutputStream clientOut,
                                           CloudCodeHybridProxy.StreamMetrics metrics,
                                           int approxPromptTokens,
                                           boolean supportsThinking) throws Exception {
        final Object writeLock = new Object();
        final AtomicLong lastWireWriteMs = new AtomicLong(System.currentTimeMillis());
        final AtomicBoolean streamFinished = new AtomicBoolean(false);
        synchronized (writeLock) {
            writeSseHeaders(clientOut, metrics);
            lastWireWriteMs.set(System.currentTimeMillis());
        }

        final long keepaliveMs = sseKeepaliveIntervalMs;
        ScheduledFuture<?> keepaliveFuture = null;
        if (keepaliveMs > 0L) {
            long pollDelay = Math.max(50L, Math.min(keepaliveMs, 2000L));
            keepaliveFuture = SSE_KEEPALIVE_SCHEDULER.scheduleWithFixedDelay(() -> {
                if (streamFinished.get()) return;
                long now = System.currentTimeMillis();
                if (now - lastWireWriteMs.get() < keepaliveMs) return;
                synchronized (writeLock) {
                    if (streamFinished.get()) return;
                    if (System.currentTimeMillis() - lastWireWriteMs.get() < keepaliveMs) return;
                    try {
                        CloudCodeHybridProxy.writeHttpChunk(clientOut, SSE_KEEPALIVE_BYTES);
                        lastWireWriteMs.set(System.currentTimeMillis());
                        if (metrics != null) {
                            metrics.markActivity();
                        }
                    } catch (IOException ignored) {
                        // Main reader/writer loop surfaces broken pipe cleanly.
                    }
                }
            }, pollDelay, pollDelay, TimeUnit.MILLISECONDS);
        }

        Map<Integer, String> tcIds = new HashMap<>();
        Map<Integer, String> tcNames = new TreeMap<>();
        Map<Integer, StringBuilder> tcArgs = new HashMap<>();
        Set<Integer> tcOverflowed = new HashSet<>();
        boolean toolCallsFlushed = false;
        boolean emittedUsage = false;
        boolean emittedVisibleContent = false;
        StringBuilder fallbackReasoning = supportsThinking ? null : new StringBuilder();
        int approxOutputChars = 0;

        try {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(upstream, StandardCharsets.UTF_8))) {
                String line;
                boolean firstLine = true;
                while ((line = reader.readLine()) != null) {
                    if (firstLine) {
                        firstLine = false;
                        if (!line.isEmpty() && line.charAt(0) == '\uFEFF') {
                            line = line.substring(1);
                        }
                    }
                    if (!line.startsWith("data:")) continue;
                    String data = line.substring(5).trim();
                    if (data.isEmpty()) continue;
                    if ("[DONE]".equals(data)) {
                        if (!toolCallsFlushed && !tcNames.isEmpty()) {
                            synchronized (writeLock) {
                                flushPendingOpenAiToolCalls(tcIds, tcNames, tcArgs, tcOverflowed, "STOP", null, clientOut, metrics);
                                lastWireWriteMs.set(System.currentTimeMillis());
                            }
                            toolCallsFlushed = true;
                            emittedVisibleContent = true;
                        }
                        break;
                    }
                    JSONObject chunk;
                    try {
                        chunk = new JSONObject(data);
                    } catch (Exception ignored) {
                        continue;
                    }

                    JSONObject usage = chunk.optJSONObject("usage");
                    if (!hasPositiveUsage(usage)) {
                        usage = null;
                    }
                    JSONArray choices = chunk.optJSONArray("choices");
                    if (choices == null || choices.length() == 0) {
                        if (chunk.has("error") && !chunk.isNull("error")) {
                            Object errVal = chunk.opt("error");
                            String detail;
                            if (errVal instanceof JSONObject) {
                                JSONObject errObj = (JSONObject) errVal;
                                String errType = optNonNullString(errObj, "type");
                                String errMsg = optNonNullString(errObj, "message");
                                detail = !errMsg.isEmpty()
                                        ? (errType.isEmpty() ? errMsg : (errType + ": " + errMsg))
                                        : (!errType.isEmpty() ? errType : errObj.toString());
                            } else {
                                detail = String.valueOf(errVal);
                            }
                            throw new IOException("OpenAI SSE error: " + detail);
                        }
                        if (usage != null) {
                            JSONObject resp = new JSONObject();
                            resp.put("usageMetadata", openAiUsageToGemini(usage));
                            synchronized (writeLock) {
                                writeCloudCodeSseEvent(clientOut, resp, metrics);
                                lastWireWriteMs.set(System.currentTimeMillis());
                            }
                            emittedUsage = true;
                        }
                        continue;
                    }
                    JSONObject ch = choices.optJSONObject(0);
                    if (ch == null) continue;
                    JSONObject delta = ch.optJSONObject("delta");
                    String finishReason = optNonNullString(ch, "finish_reason");

                    if (delta != null) {
                        String reasoning = optNonNullString(delta, "reasoning_content");
                        if (reasoning.isEmpty()) {
                            reasoning = optNonNullString(delta, "reasoning");
                        }
                        if (!reasoning.isEmpty()) {
                            approxOutputChars += reasoning.length();
                            if (supportsThinking) {
                                JSONObject p = new JSONObject();
                                p.put("text", reasoning);
                                p.put("thought", true);
                                synchronized (writeLock) {
                                    writeCloudCodePartsEvent(clientOut, new JSONArray().put(p), null, usage, metrics);
                                    lastWireWriteMs.set(System.currentTimeMillis());
                                }
                                if (usage != null) {
                                    emittedUsage = true;
                                    usage = null;
                                }
                            } else if (fallbackReasoning != null
                                    && fallbackReasoning.length() < MAX_FALLBACK_REASONING_CHARS) {
                                int room = MAX_FALLBACK_REASONING_CHARS - fallbackReasoning.length();
                                fallbackReasoning.append(reasoning.length() <= room
                                        ? reasoning : reasoning.substring(0, room));
                            }
                        }
                        String text = optNonNullString(delta, "content");
                        if (!text.isEmpty()) {
                            approxOutputChars += text.length();
                            emittedVisibleContent = true;
                            JSONObject p = new JSONObject();
                            p.put("text", text);
                            synchronized (writeLock) {
                                writeCloudCodePartsEvent(clientOut, new JSONArray().put(p), null, usage, metrics);
                                lastWireWriteMs.set(System.currentTimeMillis());
                            }
                            if (usage != null) {
                                emittedUsage = true;
                                usage = null;
                            }
                        }
                        JSONArray tcs = delta.optJSONArray("tool_calls");
                        if (tcs != null) {
                            for (int i = 0; i < tcs.length(); i++) {
                                JSONObject tc = tcs.optJSONObject(i);
                                if (tc == null) continue;
                                int idx = tc.optInt("index", i);
                                if (idx < 0) idx = i;
                                if (!tcNames.containsKey(idx) && !tcIds.containsKey(idx)
                                        && tcNames.size() >= MAX_STREAM_TOOL_CALLS) {
                                    continue;
                                }
                                String id = optNonNullString(tc, "id").trim();
                                if (!id.isEmpty()) tcIds.put(idx, id);
                                JSONObject fn = tc.optJSONObject("function");
                                if (fn != null) {
                                    String name = optNonNullString(fn, "name");
                                    if (!name.isEmpty()) {
                                        String existingName = tcNames.get(idx);
                                        if (existingName == null || existingName.isEmpty()) {
                                            tcNames.put(idx, name);
                                        } else if (!existingName.equals(name)
                                                && existingName.length() + name.length() <= 256) {
                                            tcNames.put(idx, existingName + name);
                                        }
                                    }
                                    String argFrag = optNonNullString(fn, "arguments");
                                    if (!argFrag.isEmpty() && !tcOverflowed.contains(idx)) {
                                        approxOutputChars += argFrag.length();
                                        StringBuilder sb = tcArgs.get(idx);
                                        if (sb == null) {
                                            sb = new StringBuilder();
                                            tcArgs.put(idx, sb);
                                        }
                                        if (sb.length() + argFrag.length() > MAX_TOOL_ARGS_CHARS) {
                                            tcOverflowed.add(idx);
                                            sb.setLength(0);
                                        } else {
                                            sb.append(argFrag);
                                        }
                                    }
                                }
                            }
                        }
                    }

                    if (!finishReason.isEmpty() && !"null".equals(finishReason)) {
                        String gFinish = mapOpenAiFinishReason(finishReason);
                        if (!tcNames.isEmpty() && !toolCallsFlushed) {
                            synchronized (writeLock) {
                                flushPendingOpenAiToolCalls(tcIds, tcNames, tcArgs, tcOverflowed, gFinish, usage, clientOut, metrics);
                                lastWireWriteMs.set(System.currentTimeMillis());
                            }
                            toolCallsFlushed = true;
                            emittedVisibleContent = true;
                            if (usage != null) {
                                emittedUsage = true;
                            }
                        } else {
                            JSONArray finalParts = new JSONArray();
                            if (!emittedVisibleContent && fallbackReasoning != null && fallbackReasoning.length() > 0) {
                                finalParts.put(new JSONObject().put("text", fallbackReasoning.toString()));
                                fallbackReasoning.setLength(0);
                                emittedVisibleContent = true;
                            }
                            synchronized (writeLock) {
                                writeCloudCodePartsEvent(clientOut, finalParts, gFinish, usage, metrics);
                                lastWireWriteMs.set(System.currentTimeMillis());
                            }
                            if (usage != null) {
                                emittedUsage = true;
                            }
                        }
                    } else if (usage != null) {
                        JSONObject resp = new JSONObject();
                        resp.put("usageMetadata", openAiUsageToGemini(usage));
                        synchronized (writeLock) {
                            writeCloudCodeSseEvent(clientOut, resp, metrics);
                            lastWireWriteMs.set(System.currentTimeMillis());
                        }
                        emittedUsage = true;
                    }
                }
            }
            if (!toolCallsFlushed && !tcNames.isEmpty()) {
                synchronized (writeLock) {
                    flushPendingOpenAiToolCalls(tcIds, tcNames, tcArgs, tcOverflowed, "STOP", null, clientOut, metrics);
                    lastWireWriteMs.set(System.currentTimeMillis());
                }
                toolCallsFlushed = true;
                emittedVisibleContent = true;
            }
            if (!emittedVisibleContent && fallbackReasoning != null && fallbackReasoning.length() > 0) {
                JSONArray fallbackParts = new JSONArray()
                        .put(new JSONObject().put("text", fallbackReasoning.toString()));
                fallbackReasoning.setLength(0);
                emittedVisibleContent = true;
                synchronized (writeLock) {
                    writeCloudCodePartsEvent(clientOut, fallbackParts, "STOP", null, metrics);
                    lastWireWriteMs.set(System.currentTimeMillis());
                }
            }
            if (!emittedUsage && approxPromptTokens > 0) {
                int estComp = approxOutputChars > 0 ? Math.max(1, (approxOutputChars + 3) / 4) : 0;
                JSONObject fallbackUsage = new JSONObject();
                fallbackUsage.put("prompt_tokens", approxPromptTokens);
                fallbackUsage.put("completion_tokens", estComp);
                fallbackUsage.put("total_tokens", approxPromptTokens + estComp);
                JSONObject resp = new JSONObject();
                resp.put("usageMetadata", openAiUsageToGemini(fallbackUsage));
                synchronized (writeLock) {
                    writeCloudCodeSseEvent(clientOut, resp, metrics);
                    lastWireWriteMs.set(System.currentTimeMillis());
                }
            }
            // Emit terminating chunk strictly on clean EOF under writeLock after disabling keepalive
            // so a keepalive comment can never race after 0\r\n\r\n.
            synchronized (writeLock) {
                streamFinished.set(true);
                CloudCodeHybridProxy.writeHttpChunkTerminator(clientOut);
            }
        } finally {
            streamFinished.set(true);
            if (keepaliveFuture != null) {
                keepaliveFuture.cancel(false);
            }
        }
    }

    private static void flushPendingOpenAiToolCalls(Map<Integer, String> tcIds,
                                                    Map<Integer, String> tcNames,
                                                    Map<Integer, StringBuilder> tcArgs,
                                                    Set<Integer> tcOverflowed,
                                                    String finishReason,
                                                    JSONObject openAiUsage,
                                                    OutputStream clientOut,
                                                    CloudCodeHybridProxy.StreamMetrics metrics) throws Exception {
        JSONArray parts = new JSONArray();
        for (Map.Entry<Integer, String> e : tcNames.entrySet()) {
            int idx = e.getKey();
            String name = e.getValue() != null ? e.getValue().trim() : "";
            if (name.isEmpty()) continue;
            String id = tcIds.containsKey(idx) ? tcIds.get(idx) : ("call_" + idx);
            if (id == null || id.trim().isEmpty()) {
                id = "call_" + idx;
            }
            JSONObject part = new JSONObject();
            if (tcOverflowed != null && tcOverflowed.contains(idx)) {
                part.put("text", "[Tool call '" + name + "' skipped: arguments exceeded size limit]");
            } else {
                String rawArgs = tcArgs.containsKey(idx) ? tcArgs.get(idx).toString() : "{}";
                JSONObject argsObj = parseStrictToolArgs(rawArgs);
                if (argsObj == null) {
                    part.put("text", "[Tool call '" + name + "' skipped: malformed JSON arguments from model]");
                } else {
                    JSONObject fc = new JSONObject();
                    fc.put("id", id);
                    fc.put("name", name);
                    fc.put("args", argsObj);
                    part.put("functionCall", fc);
                }
            }
            parts.put(part);
        }
        writeCloudCodePartsEvent(clientOut, parts, finishReason, openAiUsage, metrics);
    }

    public static JSONObject convertOpenAiJsonToCloudCode(JSONObject openAiResp) throws Exception {
        return convertOpenAiJsonToCloudCode(openAiResp, 0);
    }

    static JSONObject convertOpenAiJsonToCloudCode(JSONObject openAiResp, int approxPromptTokens) throws Exception {
        return convertOpenAiJsonToCloudCode(openAiResp, approxPromptTokens, true);
    }

    static JSONObject convertOpenAiJsonToCloudCode(JSONObject openAiResp,
                                                   int approxPromptTokens,
                                                   boolean supportsThinking) throws Exception {
        JSONArray parts = new JSONArray();
        String finishReason = "STOP";
        int approxOutputChars = 0;
        JSONArray choices = openAiResp.optJSONArray("choices");
        if (choices != null && choices.length() > 0) {
            JSONObject ch = choices.optJSONObject(0);
            if (ch != null) {
                String rawFinish = optNonNullString(ch, "finish_reason");
                finishReason = mapOpenAiFinishReason(rawFinish.isEmpty() ? "stop" : rawFinish);
                JSONObject msg = ch.optJSONObject("message");
                if (msg != null) {
                    String reasoning = optNonNullString(msg, "reasoning_content");
                    if (reasoning.isEmpty()) {
                        reasoning = optNonNullString(msg, "reasoning");
                    }
                    String content = optNonNullString(msg, "content");
                    JSONArray tcs = msg.optJSONArray("tool_calls");
                    boolean hasToolCalls = tcs != null && tcs.length() > 0;
                    if (!reasoning.isEmpty()) {
                        approxOutputChars += reasoning.length();
                        if (supportsThinking) {
                            JSONObject tp = new JSONObject();
                            tp.put("text", reasoning);
                            tp.put("thought", true);
                            parts.put(tp);
                        } else if (content.isEmpty() && !hasToolCalls) {
                            JSONObject tp = new JSONObject();
                            tp.put("text", reasoning);
                            parts.put(tp);
                        }
                    }
                    if (!content.isEmpty()) {
                        approxOutputChars += content.length();
                        JSONObject p = new JSONObject();
                        p.put("text", content);
                        parts.put(p);
                    }
                    if (tcs != null) {
                        for (int i = 0; i < tcs.length(); i++) {
                            JSONObject tc = tcs.optJSONObject(i);
                            if (tc == null) continue;
                            JSONObject fn = tc.optJSONObject("function");
                            if (fn == null) continue;
                            String name = optNonNullString(fn, "name").trim();
                            if (name.isEmpty()) continue;
                            String rawArgs = optNonNullString(fn, "arguments");
                            approxOutputChars += rawArgs.length();
                            JSONObject argsObj = parseStrictToolArgs(rawArgs);
                            JSONObject p = new JSONObject();
                            if (argsObj == null) {
                                p.put("text", "[Tool call '" + name + "' skipped: malformed JSON arguments from model]");
                            } else {
                                JSONObject fc = new JSONObject();
                                String tcId = optNonNullString(tc, "id").trim();
                                fc.put("id", tcId.isEmpty() ? ("call_" + i) : tcId);
                                fc.put("name", name);
                                fc.put("args", argsObj);
                                p.put("functionCall", fc);
                            }
                            parts.put(p);
                        }
                    }
                }
            }
        }
        JSONObject usage = openAiResp.optJSONObject("usage");
        if (!hasPositiveUsage(usage)) {
            usage = null;
        }
        if (usage == null && approxPromptTokens > 0) {
            int estComp = approxOutputChars > 0 ? Math.max(1, (approxOutputChars + 3) / 4) : 0;
            usage = new JSONObject();
            usage.put("prompt_tokens", approxPromptTokens);
            usage.put("completion_tokens", estComp);
            usage.put("total_tokens", approxPromptTokens + estComp);
        }
        JSONObject inner = buildCloudCodeResponseObject(parts, finishReason, usage, false);
        JSONObject wrapper = new JSONObject();
        wrapper.put("response", inner);
        return wrapper;
    }

    // -------------------------------------------------------------------------
    // Gemini -> Anthropic
    // -------------------------------------------------------------------------

    public static JSONObject geminiToAnthropicRequest(JSONObject geminiReq,
                                                      String actualModelId,
                                                      JSONObject profileJson,
                                                      boolean stream) throws Exception {
        return geminiToAnthropicRequest(geminiReq, actualModelId, profileJson, stream, "");
    }

    public static JSONObject geminiToAnthropicRequest(JSONObject geminiReq,
                                                      String actualModelId,
                                                      JSONObject profileJson,
                                                      boolean stream,
                                                      String reasoningEffort) throws Exception {
        JSONObject out = new JSONObject();
        out.put("model", actualModelId);
        out.put("stream", stream);

        int maxTokens = 0;
        JSONObject genCfg = geminiReq.optJSONObject("generationConfig");
        if (genCfg == null) genCfg = geminiReq.optJSONObject("generation_config");
        if (genCfg != null) {
            maxTokens = genCfg.optInt("maxOutputTokens", 0);
            if (genCfg.has("temperature")) out.put("temperature", genCfg.optDouble("temperature"));
            if (genCfg.has("topP")) out.put("top_p", genCfg.optDouble("topP"));
            JSONArray stops = genCfg.optJSONArray("stopSequences");
            if (stops != null && stops.length() > 0) out.put("stop_sequences", stops);
        }
        if (maxTokens <= 0 && profileJson != null) {
            JSONArray mArr = profileJson.optJSONArray("models");
            if (mArr != null) {
                for (int i = 0; i < mArr.length(); i++) {
                    JSONObject m = mArr.optJSONObject(i);
                    if (m != null && actualModelId.equals(m.optString("modelId"))) {
                        maxTokens = (int) m.optLong("maxOutputTokens", 16384L);
                        break;
                    }
                }
            }
        }
        if (maxTokens <= 0) maxTokens = 16384;
        String normEffort = AiProfileStore.normalizeEffortValue(reasoningEffort);
        if (!normEffort.isEmpty() && !"none".equals(normEffort)) {
            int budget = mapEffortToAnthropicBudget(normEffort, maxTokens);
            if (budget > 0) {
                if (maxTokens <= budget) {
                    maxTokens = budget + 4096;
                }
                JSONObject thinking = new JSONObject();
                thinking.put("type", "enabled");
                thinking.put("budget_tokens", budget);
                out.put("thinking", thinking);
                out.remove("temperature");
            }
        }
        out.put("max_tokens", maxTokens);

        JSONObject sysInst = geminiReq.optJSONObject("systemInstruction");
        if (sysInst == null) sysInst = geminiReq.optJSONObject("system_instruction");
        if (sysInst != null) {
            String sysText = extractPartsText(sysInst.optJSONArray("parts"));
            if (!sysText.isEmpty()) {
                out.put("system", sysText);
            }
        }

        JSONArray contents = geminiReq.optJSONArray("contents");
        JSONArray anthMessages = new JSONArray();
        Map<String, String> lastCallIdByName = new HashMap<>();
        int toolSeq = 0;

        if (contents != null) {
            for (int i = 0; i < contents.length(); i++) {
                JSONObject turn = contents.optJSONObject(i);
                if (turn == null) continue;
                String rawRole = turn.optString("role", "user").trim().toLowerCase(Locale.US);
                String anthRole = ("model".equals(rawRole) || "assistant".equals(rawRole)) ? "assistant" : "user";
                JSONArray parts = turn.optJSONArray("parts");
                if (parts == null) continue;

                JSONArray blocks = new JSONArray();
                for (int j = 0; j < parts.length(); j++) {
                    JSONObject p = parts.optJSONObject(j);
                    if (p == null) continue;
                    if (p.optBoolean("thought", false)) continue;
                    JSONObject fc = p.optJSONObject("functionCall");
                    if (fc == null) fc = p.optJSONObject("function_call");
                    if (fc != null) {
                        String name = optNonNullString(fc, "name").trim();
                        if (name.isEmpty()) continue;
                        String callId = sanitizeToolCallId(optNonNullString(fc, "id"), "toolu_" + name, ++toolSeq);
                        lastCallIdByName.put(name, callId);
                        JSONObject tu = new JSONObject();
                        tu.put("type", "tool_use");
                        tu.put("id", callId);
                        tu.put("name", name);
                        tu.put("input", fc.optJSONObject("args") != null ? fc.optJSONObject("args") : new JSONObject());
                        blocks.put(tu);
                        continue;
                    }
                    JSONObject fr = p.optJSONObject("functionResponse");
                    if (fr == null) fr = p.optJSONObject("function_response");
                    if (fr != null) {
                        String name = optNonNullString(fr, "name").trim();
                        String callId = optNonNullString(fr, "id").trim();
                        if (callId.isEmpty()) callId = lastCallIdByName.get(name);
                        callId = sanitizeToolCallId(callId, "toolu_" + name, ++toolSeq);
                        Object respObj = fr.opt("response");
                        JSONObject tr = new JSONObject();
                        tr.put("type", "tool_result");
                        tr.put("tool_use_id", callId);
                        tr.put("content", respObj != null ? respObj.toString() : "{}");
                        blocks.put(tr);
                        anthRole = "user";
                        continue;
                    }
                    JSONObject inline = p.optJSONObject("inlineData");
                    if (inline == null) inline = p.optJSONObject("inline_data");
                    if (inline != null) {
                        String mime = optNonNullString(inline, "mimeType");
                        if (mime.isEmpty()) mime = optNonNullString(inline, "mime_type");
                        if (mime.isEmpty()) mime = "image/png";
                        String data = optNonNullString(inline, "data");
                        if (!data.isEmpty()) {
                            JSONObject img = new JSONObject();
                            img.put("type", "image");
                            JSONObject src = new JSONObject();
                            src.put("type", "base64");
                            src.put("media_type", mime);
                            src.put("data", data);
                            img.put("source", src);
                            blocks.put(img);
                        }
                        continue;
                    }
                    String txt = optNonNullString(p, "text");
                    if (!txt.isEmpty()) {
                        JSONObject tb = new JSONObject();
                        tb.put("type", "text");
                        tb.put("text", txt);
                        blocks.put(tb);
                    }
                }
                if (blocks.length() > 0) {
                    appendAnthropicMessage(anthMessages, anthRole, blocks);
                }
            }
        }
        out.put("messages", anthMessages);

        // Tools
        JSONArray gTools = geminiReq.optJSONArray("tools");
        if (gTools != null) {
            JSONArray anthTools = new JSONArray();
            for (int i = 0; i < gTools.length(); i++) {
                JSONObject gt = gTools.optJSONObject(i);
                if (gt == null) continue;
                JSONArray decls = gt.optJSONArray("functionDeclarations");
                if (decls == null) decls = gt.optJSONArray("function_declarations");
                if (decls == null) continue;
                for (int j = 0; j < decls.length(); j++) {
                    JSONObject fd = decls.optJSONObject(j);
                    if (fd == null) continue;
                    String fnName = optNonNullString(fd, "name").trim();
                    if (fnName.isEmpty()) continue;
                    JSONObject toolObj = new JSONObject();
                    toolObj.put("name", fnName);
                    String desc = optNonNullString(fd, "description");
                    if (!desc.isEmpty()) toolObj.put("description", desc);
                    JSONObject params = fd.optJSONObject("parameters");
                    if (params == null) params = fd.optJSONObject("parametersJsonSchema");
                    if (params != null) {
                        toolObj.put("input_schema", normalizeSchemaTypes(params));
                    } else {
                        JSONObject emptySchema = new JSONObject();
                        emptySchema.put("type", "object");
                        emptySchema.put("properties", new JSONObject());
                        toolObj.put("input_schema", emptySchema);
                    }
                    anthTools.put(toolObj);
                }
            }
            if (anthTools.length() > 0) {
                out.put("tools", anthTools);
            }
        }

        return out;
    }

    private static void appendAnthropicMessage(JSONArray messages, String role, JSONArray newBlocks) throws Exception {
        if (messages.length() > 0) {
            JSONObject prev = messages.optJSONObject(messages.length() - 1);
            if (prev != null && role.equals(prev.optString("role"))) {
                JSONArray prevContent = prev.optJSONArray("content");
                if (prevContent != null) {
                    for (int i = 0; i < newBlocks.length(); i++) {
                        prevContent.put(newBlocks.get(i));
                    }
                    return;
                }
            }
        }
        JSONObject msg = new JSONObject();
        msg.put("role", role);
        msg.put("content", newBlocks);
        messages.put(msg);
    }

    public static void streamAnthropicSseToCloudCode(InputStream upstream, OutputStream clientOut) throws Exception {
        streamAnthropicSseToCloudCode(upstream, clientOut, null, 0);
    }

    static void streamAnthropicSseToCloudCode(InputStream upstream,
                                              OutputStream clientOut,
                                              CloudCodeHybridProxy.StreamMetrics metrics) throws Exception {
        streamAnthropicSseToCloudCode(upstream, clientOut, metrics, 0);
    }

    static void streamAnthropicSseToCloudCode(InputStream upstream,
                                              OutputStream clientOut,
                                              CloudCodeHybridProxy.StreamMetrics metrics,
                                              int approxPromptTokens) throws Exception {
        writeSseHeaders(clientOut, metrics);
        Map<Integer, String> toolIds = new HashMap<>();
        Map<Integer, String> toolNames = new TreeMap<>();
        Map<Integer, StringBuilder> toolInputJson = new HashMap<>();
        int inputTokens = 0;
        int cacheReadTokens = 0;
        int outputTokens = 0;
        int approxOutputChars = 0;
        boolean emittedUsage = false;

        try (BufferedReader reader = new BufferedReader(new InputStreamReader(upstream, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.startsWith("data:")) continue;
                String data = line.substring(5).trim();
                if (data.isEmpty() || "[DONE]".equals(data)) continue;

                JSONObject ev;
                try {
                    ev = new JSONObject(data);
                } catch (Exception ignored) {
                    continue;
                }
                String type = optNonNullString(ev, "type");
                if ("error".equals(type)) {
                    JSONObject errObj = ev.optJSONObject("error");
                    String errType = optNonNullString(errObj, "type");
                    String errMsg = optNonNullString(errObj, "message");
                    String detail = !errMsg.isEmpty()
                            ? (errType.isEmpty() ? errMsg : (errType + ": " + errMsg))
                            : (!errType.isEmpty() ? errType : "upstream stream error");
                    throw new IOException("Anthropic SSE error: " + detail);
                } else if ("message_start".equals(type)) {
                    JSONObject msg = ev.optJSONObject("message");
                    if (msg != null && msg.optJSONObject("usage") != null) {
                        JSONObject u = msg.optJSONObject("usage");
                        int baseIn = u.optInt("input_tokens", 0);
                        int cacheCreate = u.optInt("cache_creation_input_tokens", 0);
                        int cacheRead = u.optInt("cache_read_input_tokens", 0);
                        inputTokens = baseIn + cacheCreate + cacheRead;
                        cacheReadTokens = cacheRead;
                    }
                } else if ("content_block_start".equals(type)) {
                    int idx = ev.optInt("index", 0);
                    JSONObject cb = ev.optJSONObject("content_block");
                    if (cb != null && "tool_use".equals(optNonNullString(cb, "type"))) {
                        String cbId = optNonNullString(cb, "id");
                        toolIds.put(idx, cbId.isEmpty() ? ("toolu_" + idx) : cbId);
                        toolNames.put(idx, optNonNullString(cb, "name"));
                        toolInputJson.put(idx, new StringBuilder());
                    }
                } else if ("content_block_delta".equals(type)) {
                    int idx = ev.optInt("index", 0);
                    JSONObject delta = ev.optJSONObject("delta");
                    if (delta == null) continue;
                    String dt = optNonNullString(delta, "type");
                    if ("thinking_delta".equals(dt)) {
                        String th = optNonNullString(delta, "thinking");
                        if (!th.isEmpty()) {
                            approxOutputChars += th.length();
                            JSONObject p = new JSONObject();
                            p.put("text", th);
                            p.put("thought", true);
                            writeCloudCodePartsEvent(clientOut, new JSONArray().put(p), null, null, metrics);
                        }
                    } else if ("text_delta".equals(dt)) {
                        String txt = optNonNullString(delta, "text");
                        if (!txt.isEmpty()) {
                            approxOutputChars += txt.length();
                            JSONObject p = new JSONObject();
                            p.put("text", txt);
                            writeCloudCodePartsEvent(clientOut, new JSONArray().put(p), null, null, metrics);
                        }
                    } else if ("input_json_delta".equals(dt)) {
                        String frag = optNonNullString(delta, "partial_json");
                        StringBuilder sb = toolInputJson.get(idx);
                        if (sb != null && !frag.isEmpty()) {
                            approxOutputChars += frag.length();
                            if (sb.length() + frag.length() <= MAX_TOOL_ARGS_CHARS) {
                                sb.append(frag);
                            }
                        }
                    }
                } else if ("content_block_stop".equals(type)) {
                    int idx = ev.optInt("index", 0);
                    if (toolNames.containsKey(idx)) {
                        String name = toolNames.remove(idx);
                        String id = toolIds.remove(idx);
                        StringBuilder sb = toolInputJson.remove(idx);
                        String rawJson = sb != null ? sb.toString() : "{}";
                        JSONObject argsObj;
                        try {
                            argsObj = rawJson.trim().isEmpty() ? new JSONObject() : new JSONObject(rawJson);
                        } catch (Exception ex) {
                            argsObj = new JSONObject();
                        }
                        JSONObject fc = new JSONObject();
                        fc.put("id", id);
                        fc.put("name", name);
                        fc.put("args", argsObj);
                        JSONObject p = new JSONObject();
                        p.put("functionCall", fc);
                        writeCloudCodePartsEvent(clientOut, new JSONArray().put(p), null, null, metrics);
                    }
                } else if ("message_delta".equals(type)) {
                    JSONObject delta = ev.optJSONObject("delta");
                    JSONObject usage = ev.optJSONObject("usage");
                    if (usage != null) {
                        if (usage.has("input_tokens")
                                || usage.has("cache_creation_input_tokens")
                                || usage.has("cache_read_input_tokens")) {
                            int deltaIn = usage.optInt("input_tokens", 0)
                                    + usage.optInt("cache_creation_input_tokens", 0)
                                    + usage.optInt("cache_read_input_tokens", 0);
                            if (deltaIn > inputTokens) {
                                inputTokens = deltaIn;
                            }
                            int deltaCacheRead = usage.optInt("cache_read_input_tokens", 0);
                            if (deltaCacheRead > cacheReadTokens) {
                                cacheReadTokens = deltaCacheRead;
                            }
                        }
                        outputTokens = usage.optInt("output_tokens", outputTokens);
                    }
                    String stopReason = delta != null ? optNonNullString(delta, "stop_reason") : "";
                    if (!stopReason.isEmpty() && !"null".equals(stopReason)) {
                        int effIn = inputTokens > 0 ? inputTokens : approxPromptTokens;
                        int effOut = outputTokens > 0
                                ? outputTokens
                                : (approxOutputChars > 0 ? Math.max(1, (approxOutputChars + 3) / 4) : 0);
                        JSONObject uObj = null;
                        if (effIn > 0 || effOut > 0) {
                            uObj = new JSONObject();
                            uObj.put("prompt_tokens", effIn);
                            uObj.put("completion_tokens", effOut);
                            uObj.put("total_tokens", effIn + effOut);
                            if (cacheReadTokens > 0) {
                                uObj.put("cached_content_tokens", cacheReadTokens);
                            }
                            emittedUsage = true;
                        }
                        writeCloudCodePartsEvent(clientOut, new JSONArray(), mapAnthropicStopReason(stopReason), uObj, metrics);
                    }
                }
            }
        }
        if (!toolNames.isEmpty()) {
            for (Map.Entry<Integer, String> entry : toolNames.entrySet()) {
                int idx = entry.getKey();
                String name = entry.getValue();
                String id = toolIds.containsKey(idx) ? toolIds.get(idx) : ("toolu_" + idx);
                StringBuilder sb = toolInputJson.get(idx);
                String rawJson = sb != null ? sb.toString() : "{}";
                JSONObject argsObj;
                try {
                    argsObj = rawJson.trim().isEmpty() ? new JSONObject() : new JSONObject(rawJson);
                } catch (Exception ex) {
                    argsObj = new JSONObject();
                }
                JSONObject fc = new JSONObject();
                fc.put("id", id);
                fc.put("name", name);
                fc.put("args", argsObj);
                JSONObject p = new JSONObject();
                p.put("functionCall", fc);
                writeCloudCodePartsEvent(clientOut, new JSONArray().put(p), null, null, metrics);
            }
        }
        if (!emittedUsage && (inputTokens > 0 || outputTokens > 0 || approxPromptTokens > 0)) {
            int effIn = inputTokens > 0 ? inputTokens : approxPromptTokens;
            int effOut = outputTokens > 0
                    ? outputTokens
                    : (approxOutputChars > 0 ? Math.max(1, (approxOutputChars + 3) / 4) : 0);
            JSONObject uObj = new JSONObject();
            uObj.put("prompt_tokens", effIn);
            uObj.put("completion_tokens", effOut);
            uObj.put("total_tokens", effIn + effOut);
            if (cacheReadTokens > 0) {
                uObj.put("cached_content_tokens", cacheReadTokens);
            }
            JSONObject resp = new JSONObject();
            resp.put("usageMetadata", openAiUsageToGemini(uObj));
            writeCloudCodeSseEvent(clientOut, resp, metrics);
        }
        CloudCodeHybridProxy.writeHttpChunkTerminator(clientOut);
    }

    public static JSONObject convertAnthropicJsonToCloudCode(JSONObject anthResp) throws Exception {
        return convertAnthropicJsonToCloudCode(anthResp, 0);
    }

    static JSONObject convertAnthropicJsonToCloudCode(JSONObject anthResp, int approxPromptTokens) throws Exception {
        JSONArray parts = new JSONArray();
        int approxOutputChars = 0;
        JSONArray content = anthResp.optJSONArray("content");
        if (content != null) {
            for (int i = 0; i < content.length(); i++) {
                JSONObject b = content.optJSONObject(i);
                if (b == null) continue;
                String t = optNonNullString(b, "type");
                if ("thinking".equals(t)) {
                    String th = optNonNullString(b, "thinking");
                    if (!th.isEmpty()) {
                        approxOutputChars += th.length();
                        JSONObject p = new JSONObject();
                        p.put("text", th);
                        p.put("thought", true);
                        parts.put(p);
                    }
                } else if ("text".equals(t)) {
                    String txt = optNonNullString(b, "text");
                    if (!txt.isEmpty()) {
                        approxOutputChars += txt.length();
                        JSONObject p = new JSONObject();
                        p.put("text", txt);
                        parts.put(p);
                    }
                } else if ("tool_use".equals(t)) {
                    JSONObject inputObj = b.optJSONObject("input") != null ? b.optJSONObject("input") : new JSONObject();
                    approxOutputChars += inputObj.toString().length();
                    JSONObject fc = new JSONObject();
                    String id = optNonNullString(b, "id");
                    fc.put("id", id.isEmpty() ? ("toolu_" + i) : id);
                    fc.put("name", optNonNullString(b, "name"));
                    fc.put("args", inputObj);
                    JSONObject p = new JSONObject();
                    p.put("functionCall", fc);
                    parts.put(p);
                }
            }
        }
        JSONObject usage = anthResp.optJSONObject("usage");
        JSONObject normUsage = null;
        if (usage != null) {
            int baseIn = usage.optInt("input_tokens", 0);
            int cacheCreate = usage.optInt("cache_creation_input_tokens", 0);
            int cacheRead = usage.optInt("cache_read_input_tokens", 0);
            int inTok = baseIn + cacheCreate + cacheRead;
            int outTok = usage.optInt("output_tokens", 0);
            if (inTok <= 0 && outTok <= 0) {
                if (approxPromptTokens > 0) {
                    inTok = approxPromptTokens;
                    outTok = approxOutputChars > 0 ? Math.max(1, (approxOutputChars + 3) / 4) : 0;
                }
            } else if (inTok <= 0 && approxPromptTokens > 0) {
                inTok = approxPromptTokens;
            }
            if (inTok > 0 || outTok > 0) {
                normUsage = new JSONObject();
                normUsage.put("prompt_tokens", inTok);
                normUsage.put("completion_tokens", outTok);
                normUsage.put("total_tokens", inTok + outTok);
                if (cacheRead > 0) {
                    normUsage.put("cached_content_tokens", cacheRead);
                }
            }
        } else if (approxPromptTokens > 0) {
            int estOut = approxOutputChars > 0 ? Math.max(1, (approxOutputChars + 3) / 4) : 0;
            normUsage = new JSONObject();
            normUsage.put("prompt_tokens", approxPromptTokens);
            normUsage.put("completion_tokens", estOut);
            normUsage.put("total_tokens", approxPromptTokens + estOut);
        }
        String rawStop = optNonNullString(anthResp, "stop_reason");
        String finish = mapAnthropicStopReason(rawStop.isEmpty() ? "end_turn" : rawStop);
        JSONObject inner = buildCloudCodeResponseObject(parts, finish, normUsage, false);
        JSONObject wrapper = new JSONObject();
        wrapper.put("response", inner);
        return wrapper;
    }

    // -------------------------------------------------------------------------
    // Native GenAI SSE -> CloudCode SSE
    // -------------------------------------------------------------------------

    public static void wrapGenAiSseToCloudCode(InputStream upstream, OutputStream clientOut) throws Exception {
        wrapGenAiSseToCloudCode(upstream, clientOut, null);
    }

    static void wrapGenAiSseToCloudCode(InputStream upstream,
                                        OutputStream clientOut,
                                        CloudCodeHybridProxy.StreamMetrics metrics) throws Exception {
        writeSseHeaders(clientOut, metrics);
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(upstream, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.startsWith("data:")) continue;
                String data = line.substring(5).trim();
                if (data.isEmpty() || "[DONE]".equals(data)) continue;
                JSONObject genResp;
                try {
                    genResp = new JSONObject(data);
                } catch (Exception ignored) {
                    continue;
                }
                writeCloudCodeSseEvent(clientOut, genResp, metrics);
            }
        }
        CloudCodeHybridProxy.writeHttpChunkTerminator(clientOut);
    }

    // -------------------------------------------------------------------------
    // Shared CloudCode Response Builders
    // -------------------------------------------------------------------------

    private static void writeSseHeaders(OutputStream clientOut,
                                        CloudCodeHybridProxy.StreamMetrics metrics) throws Exception {
        String hdr = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: text/event-stream; charset=utf-8\r\n"
                + "Transfer-Encoding: chunked\r\n"
                + "Cache-Control: no-cache\r\n"
                + "Connection: close\r\n\r\n";
        clientOut.write(hdr.getBytes(StandardCharsets.UTF_8));
        clientOut.flush();
        if (metrics != null) {
            metrics.markActivity();
        }
    }

    private static void writeCloudCodePartsEvent(OutputStream clientOut,
                                                 JSONArray parts,
                                                 String finishReason,
                                                 JSONObject openAiUsage,
                                                 CloudCodeHybridProxy.StreamMetrics metrics) throws Exception {
        JSONObject inner = buildCloudCodeResponseObject(parts, finishReason, openAiUsage, true);
        writeCloudCodeSseEvent(clientOut, inner, metrics);
    }

    private static void writeCloudCodeSseEvent(OutputStream clientOut,
                                               JSONObject innerResponse,
                                               CloudCodeHybridProxy.StreamMetrics metrics) throws Exception {
        JSONObject wrapper = new JSONObject();
        wrapper.put("response", innerResponse);
        byte[] bytes = ("data: " + wrapper.toString() + "\n\n").getBytes(StandardCharsets.UTF_8);
        CloudCodeHybridProxy.writeHttpChunk(clientOut, bytes);
        if (metrics != null) {
            metrics.recordChunk(bytes.length);
        }
    }

    private static JSONObject buildCloudCodeResponseObject(JSONArray parts,
                                                           String finishReason,
                                                           JSONObject usage,
                                                           boolean isSse) throws Exception {
        JSONObject resp = new JSONObject();
        JSONArray cands = new JSONArray();
        JSONObject cand = new JSONObject();
        cand.put("index", 0);
        JSONObject content = new JSONObject();
        content.put("role", "model");
        content.put("parts", parts != null ? parts : new JSONArray());
        cand.put("content", content);
        if (finishReason != null && !finishReason.isEmpty()) {
            cand.put("finishReason", finishReason);
        }
        cands.put(cand);
        resp.put("candidates", cands);
        if (usage != null) {
            resp.put("usageMetadata", openAiUsageToGemini(usage));
        }
        return resp;
    }

    private static JSONObject openAiUsageToGemini(JSONObject usage) throws Exception {
        JSONObject um = new JSONObject();
        int prompt = usage.optInt("prompt_tokens", usage.optInt("input_tokens", 0));
        int comp = usage.optInt("completion_tokens", usage.optInt("output_tokens", 0));
        int total = usage.optInt("total_tokens", prompt + comp);
        um.put("promptTokenCount", prompt);
        um.put("candidatesTokenCount", comp);
        um.put("totalTokenCount", total);
        int cached = usage.optInt("cached_content_tokens", 0);
        if (cached <= 0) {
            JSONObject details = usage.optJSONObject("prompt_tokens_details");
            if (details != null) {
                cached = details.optInt("cached_tokens", 0);
            }
        }
        if (cached > 0) {
            um.put("cachedContentTokenCount", cached);
        }
        return um;
    }

    private static String mapOpenAiFinishReason(String reason) {
        if ("length".equals(reason)) return "MAX_TOKENS";
        if ("content_filter".equals(reason)) return "SAFETY";
        return "STOP";
    }

    private static String mapAnthropicStopReason(String reason) {
        if ("max_tokens".equals(reason)) return "MAX_TOKENS";
        return "STOP";
    }
}
