package com.agy.browser;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java JSON utilities for CDP messages and HTTP /json/* responses.
 * Deliberately avoids org.json so pure-JVM unit tests run without Android stubs.
 */
public final class CdpJsonUtil {

    private static final Pattern WS_URL_PATTERN = Pattern.compile(
            "(\"webSocketDebuggerUrl\"\\s*:\\s*\")wss?://[^/\"]+(/[^\"\\s]*)?(\")");
    private static final Pattern WEBVIEW_TYPE_PATTERN = Pattern.compile(
            "(\"type\"\\s*:\\s*\")webview(\")");

    private CdpJsonUtil() {
    }

    public static String escapeString(String s) {
        if (s == null) {
            return "null";
        }
        StringBuilder sb = new StringBuilder(s.length() + 8);
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"':
                    sb.append("\\\"");
                    break;
                case '\\':
                    sb.append("\\\\");
                    break;
                case '\b':
                    sb.append("\\b");
                    break;
                case '\f':
                    sb.append("\\f");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\r':
                    sb.append("\\r");
                    break;
                case '\t':
                    sb.append("\\t");
                    break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                    break;
            }
        }
        sb.append('"');
        return sb.toString();
    }

    public static boolean hasTopLevelKey(String json, String key) {
        return findTopLevelValueBounds(json, key) != null;
    }

    public static String extractRawField(String json, String key) {
        int[] bounds = findTopLevelValueBounds(json, key);
        if (bounds == null) {
            return null;
        }
        return json.substring(bounds[0], bounds[1]);
    }

    public static String extractStringField(String json, String key) {
        int[] bounds = findTopLevelValueBounds(json, key);
        if (bounds == null) {
            return null;
        }
        int start = bounds[0];
        int end = bounds[1];
        if (end - start < 2 || json.charAt(start) != '"' || json.charAt(end - 1) != '"') {
            return null;
        }
        return unescapeStringContent(json, start + 1, end - 1);
    }

    public static Integer extractIntField(String json, String key) {
        String raw = extractRawField(json, key);
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        if (raw.charAt(0) == '"') {
            return null;
        }
        try {
            return Integer.valueOf(Integer.parseInt(raw.trim()));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    public static String rewriteWebSocketHost(String json, String advertisedHost) {
        if (json == null || advertisedHost == null || advertisedHost.isEmpty()) {
            return json;
        }
        Matcher m = WS_URL_PATTERN.matcher(json);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String path = m.group(2);
            if (path == null) {
                path = "";
            }
            String replacement = m.group(1) + "ws://" + advertisedHost + path + m.group(3);
            m.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    public static String extractWsPathFromVersionJson(String versionJson) {
        String wsUrl = extractStringField(versionJson, "webSocketDebuggerUrl");
        if (wsUrl == null || wsUrl.isEmpty()) {
            return "/devtools/browser";
        }
        int schemeIdx = wsUrl.indexOf("://");
        int startSearch = schemeIdx >= 0 ? schemeIdx + 3 : 0;
        int slashIdx = wsUrl.indexOf('/', startSearch);
        if (slashIdx < 0) {
            return "/devtools/browser";
        }
        String path = wsUrl.substring(slashIdx).trim();
        return path.isEmpty() ? "/devtools/browser" : path;
    }

    public static Boolean extractBooleanField(String json, String key) {
        String raw = extractRawField(json, key);
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if ("true".equals(trimmed)) {
            return Boolean.TRUE;
        }
        if ("false".equals(trimmed)) {
            return Boolean.FALSE;
        }
        return null;
    }

    public static String normalizeTargetType(String type) {
        if (type == null || type.isEmpty() || "webview".equals(type)) {
            return "page";
        }
        return type;
    }

    public static String normalizeWebViewTypeInJson(String json) {
        if (json == null || !json.contains("webview")) {
            return json;
        }
        return WEBVIEW_TYPE_PATTERN.matcher(json).replaceAll("$1page$2");
    }

    public static List<String> splitTopLevelArrayObjects(String arrayJson) {
        List<String> result = new ArrayList<>();
        if (arrayJson == null) {
            return result;
        }
        int n = arrayJson.length();
        int i = skipWs(arrayJson, 0, n);
        if (i >= n || arrayJson.charAt(i) != '[') {
            return result;
        }
        i = skipWs(arrayJson, i + 1, n);
        while (i < n) {
            char c = arrayJson.charAt(i);
            if (c == ']') {
                break;
            }
            if (c == ',') {
                i = skipWs(arrayJson, i + 1, n);
                continue;
            }
            int end = skipJsonValue(arrayJson, i, n);
            if (end < 0) {
                break;
            }
            if (c == '{') {
                result.add(arrayJson.substring(i, end));
            }
            i = skipWs(arrayJson, end, n);
        }
        return result;
    }

    private static int[] findTopLevelValueBounds(String json, String targetKey) {
        if (json == null || targetKey == null) {
            return null;
        }
        int n = json.length();
        int i = skipWs(json, 0, n);
        if (i >= n || json.charAt(i) != '{') {
            return null;
        }
        i = skipWs(json, i + 1, n);
        while (i < n) {
            char c = json.charAt(i);
            if (c == '}') {
                return null;
            }
            if (c == ',') {
                i = skipWs(json, i + 1, n);
                continue;
            }
            if (c != '"') {
                return null;
            }
            int keyEndQuote = findClosingQuote(json, i + 1, n);
            if (keyEndQuote < 0) {
                return null;
            }
            String key = unescapeStringContent(json, i + 1, keyEndQuote);
            i = skipWs(json, keyEndQuote + 1, n);
            if (i >= n || json.charAt(i) != ':') {
                return null;
            }
            int valStart = skipWs(json, i + 1, n);
            if (valStart >= n) {
                return null;
            }
            int valEnd = skipJsonValue(json, valStart, n);
            if (valEnd < 0) {
                return null;
            }
            if (targetKey.equals(key)) {
                return new int[]{valStart, valEnd};
            }
            i = skipWs(json, valEnd, n);
        }
        return null;
    }

    private static int skipWs(String s, int i, int n) {
        while (i < n) {
            char c = s.charAt(i);
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
                i++;
            } else {
                break;
            }
        }
        return i;
    }

    private static int findClosingQuote(String s, int i, int n) {
        boolean escaped = false;
        while (i < n) {
            char c = s.charAt(i);
            if (escaped) {
                escaped = false;
            } else if (c == '\\') {
                escaped = true;
            } else if (c == '"') {
                return i;
            }
            i++;
        }
        return -1;
    }

    private static int skipJsonValue(String s, int start, int n) {
        char first = s.charAt(start);
        if (first == '"') {
            int endQuote = findClosingQuote(s, start + 1, n);
            return endQuote < 0 ? -1 : endQuote + 1;
        }
        if (first == '{' || first == '[') {
            int depth = 1;
            int i = start + 1;
            boolean inStr = false;
            boolean escaped = false;
            while (i < n && depth > 0) {
                char c = s.charAt(i);
                if (inStr) {
                    if (escaped) {
                        escaped = false;
                    } else if (c == '\\') {
                        escaped = true;
                    } else if (c == '"') {
                        inStr = false;
                    }
                } else {
                    if (c == '"') {
                        inStr = true;
                    } else if (c == '{' || c == '[') {
                        depth++;
                    } else if (c == '}' || c == ']') {
                        depth--;
                    }
                }
                i++;
            }
            return depth == 0 ? i : -1;
        }
        int i = start;
        while (i < n) {
            char c = s.charAt(i);
            if (c == ',' || c == '}' || c == ']' || c == ' ' || c == '\t' || c == '\n' || c == '\r') {
                break;
            }
            i++;
        }
        return i > start ? i : -1;
    }

    private static String unescapeStringContent(String s, int start, int end) {
        StringBuilder sb = new StringBuilder(end - start);
        for (int i = start; i < end; i++) {
            char c = s.charAt(i);
            if (c != '\\' || i + 1 >= end) {
                sb.append(c);
                continue;
            }
            char next = s.charAt(++i);
            switch (next) {
                case '"':
                case '\\':
                case '/':
                    sb.append(next);
                    break;
                case 'b':
                    sb.append('\b');
                    break;
                case 'f':
                    sb.append('\f');
                    break;
                case 'n':
                    sb.append('\n');
                    break;
                case 'r':
                    sb.append('\r');
                    break;
                case 't':
                    sb.append('\t');
                    break;
                case 'u':
                    if (i + 4 < end) {
                        try {
                            int code = Integer.parseInt(s.substring(i + 1, i + 5), 16);
                            sb.append((char) code);
                            i += 4;
                        } catch (NumberFormatException e) {
                            sb.append("\\u");
                        }
                    } else {
                        sb.append("\\u");
                    }
                    break;
                default:
                    sb.append(next);
                    break;
            }
        }
        return sb.toString();
    }
}
