package com.agy.browser;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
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

    /**
     * Strict URL scheme allowlist for Agent Browser navigation:
     * permits ONLY {@code http://}, {@code https://}, and exact {@code about:blank}.
     * Rejects {@code file://}, {@code content://}, {@code javascript:}, {@code data:}, etc.
     */
    public static boolean isAllowedNavigationUrl(String rawUrl) {
        if (rawUrl == null) {
            return false;
        }
        for (int i = 0; i < rawUrl.length(); i++) {
            char c = rawUrl.charAt(i);
            if (c < 0x20 || c == 0x7f) {
                return false;
            }
        }
        String u = rawUrl.trim();
        if (u.isEmpty()) {
            return false;
        }
        if ("about:blank".equalsIgnoreCase(u)) {
            return true;
        }
        String rest;
        if (u.regionMatches(true, 0, "https://", 0, 8)) {
            rest = u.substring(8);
        } else if (u.regionMatches(true, 0, "http://", 0, 7)) {
            rest = u.substring(7);
        } else {
            return false;
        }
        if (rest.isEmpty()) {
            return false;
        }
        char first = rest.charAt(0);
        return first != '/' && first != '\\' && first != '?' && first != '#' && !Character.isWhitespace(first);
    }

    /**
     * Normalizes interactive address-bar input into an allowlisted URL, or returns
     * {@code null} if the user entered a disallowed scheme ({@code file:}, {@code content:},
     * {@code javascript:}, {@code data:}, etc.).
     */
    public static String normalizeUserNavigationUrl(String rawUrl) {
        if (rawUrl == null) {
            return null;
        }
        for (int i = 0; i < rawUrl.length(); i++) {
            char c = rawUrl.charAt(i);
            if (c < 0x20 || c == 0x7f) {
                return null;
            }
        }
        String trimmed = rawUrl.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        if ("about:blank".equalsIgnoreCase(trimmed)) {
            return "about:blank";
        }
        if (trimmed.regionMatches(true, 0, "http://", 0, 7)
                || trimmed.regionMatches(true, 0, "https://", 0, 8)) {
            return isAllowedNavigationUrl(trimmed) ? trimmed : null;
        }
        if (trimmed.contains("://")) {
            return null;
        }
        int colonIdx = trimmed.indexOf(':');
        if (colonIdx > 0) {
            int firstDelim = trimmed.length();
            for (int i = 0; i < trimmed.length(); i++) {
                char c = trimmed.charAt(i);
                if (c == '/' || c == '?' || c == '#') {
                    firstDelim = i;
                    break;
                }
            }
            if (colonIdx < firstDelim) {
                String afterColon = trimmed.substring(colonIdx + 1, firstDelim);
                boolean looksLikePort = !afterColon.isEmpty() && afterColon.length() <= 5;
                if (looksLikePort) {
                    for (int i = 0; i < afterColon.length(); i++) {
                        char c = afterColon.charAt(i);
                        if (c < '0' || c > '9') {
                            looksLikePort = false;
                            break;
                        }
                    }
                }
                if (!looksLikePort) {
                    // Explicit non-http(s) scheme such as javascript:, data:, file:, content:, about:*
                    return null;
                }
            }
        }
        String candidate = "https://" + trimmed;
        return isAllowedNavigationUrl(candidate) ? candidate : null;
    }

    /**
     * Validates an HTTP {@code Host} header strictly matches {@code 127.0.0.1[:port]}
     * or {@code localhost[:port]} to block DNS rebinding attacks.
     */
    public static boolean isAllowedLoopbackHostHeader(String hostHeader) {
        if (hostHeader == null) {
            return false;
        }
        String h = hostHeader.trim().toLowerCase(Locale.US);
        if (h.isEmpty()) {
            return false;
        }
        for (int i = 0; i < h.length(); i++) {
            char c = h.charAt(i);
            if (c <= 0x20 || c >= 0x7f) {
                return false;
            }
        }
        int colon = h.indexOf(':');
        if (colon < 0) {
            return "127.0.0.1".equals(h) || "localhost".equals(h);
        }
        if (h.indexOf(':', colon + 1) >= 0) {
            return false;
        }
        String host = h.substring(0, colon);
        String portStr = h.substring(colon + 1);
        if (!"127.0.0.1".equals(host) && !"localhost".equals(host)) {
            return false;
        }
        if (portStr.isEmpty() || portStr.length() > 5) {
            return false;
        }
        for (int i = 0; i < portStr.length(); i++) {
            char c = portStr.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        int port = Integer.parseInt(portStr);
        return port >= 1 && port <= 65535;
    }

    public static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null || a.length() != b.length()) {
            return false;
        }
        int diff = 0;
        for (int i = 0; i < a.length(); i++) {
            diff |= a.charAt(i) ^ b.charAt(i);
        }
        return diff == 0;
    }

    public static String generateHexToken(int byteCount) {
        byte[] bytes = new byte[byteCount];
        new SecureRandom().nextBytes(bytes);
        StringBuilder sb = new StringBuilder(byteCount * 2);
        for (byte b : bytes) {
            sb.append(String.format(Locale.US, "%02x", b & 0xFF));
        }
        return sb.toString();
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
