package com.agy.remote;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;

/**
 * Pure-Java codec utilities for Remote Desktop Cloud Relay traffic:
 * Base64 (API-level independent), SSE & incremental JSON-array stream parsing,
 * and Google API / ConnectRPC error code mapping.
 */
public final class RelayCodec {

    private static final char[] B64_ENC =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray();
    private static final int[] B64_DEC = new int[128];

    static {
        for (int i = 0; i < B64_DEC.length; i++) {
            B64_DEC[i] = -1;
        }
        for (int i = 0; i < B64_ENC.length; i++) {
            B64_DEC[B64_ENC[i]] = i;
        }
        B64_DEC['-'] = 62; // URL-safe tolerance
        B64_DEC['_'] = 63;
    }

    public interface ChunkHandler {
        void onJsonObject(String json) throws IOException;
    }

    private RelayCodec() {
    }

    public static String base64Encode(byte[] data) {
        if (data == null || data.length == 0) {
            return "";
        }
        int len = data.length;
        StringBuilder sb = new StringBuilder(((len + 2) / 3) * 4);
        int i = 0;
        while (i < len) {
            int b0 = data[i++] & 0xFF;
            boolean has1 = i < len;
            int b1 = has1 ? (data[i++] & 0xFF) : 0;
            boolean has2 = i < len;
            int b2 = has2 ? (data[i++] & 0xFF) : 0;

            sb.append(B64_ENC[b0 >>> 2]);
            sb.append(B64_ENC[((b0 & 0x03) << 4) | (b1 >>> 4)]);
            sb.append(has1 ? B64_ENC[((b1 & 0x0F) << 2) | (b2 >>> 6)] : '=');
            sb.append(has2 ? B64_ENC[b2 & 0x3F] : '=');
        }
        return sb.toString();
    }

    public static byte[] base64Decode(String input) {
        if (input == null || input.isEmpty()) {
            return new byte[0];
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream((input.length() * 3) / 4);
        int acc = 0;
        int bits = 0;
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (c == '=') {
                break;
            }
            if (c >= 128) {
                continue;
            }
            int v = B64_DEC[c];
            if (v < 0) {
                continue;
            }
            acc = (acc << 6) | v;
            bits += 6;
            if (bits >= 8) {
                bits -= 8;
                out.write((acc >>> bits) & 0xFF);
            }
        }
        return out.toByteArray();
    }

    /**
     * Parses Server-Sent Events (text/event-stream) where each event carries
     * one or more "data:" lines forming a JSON object, delimited by blank lines.
     */
    public static void parseSseStream(InputStream in, ChunkHandler handler) throws IOException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8), 8192);
        StringBuilder dataBuf = new StringBuilder();
        String line;
        while ((line = reader.readLine()) != null) {
            if (line.isEmpty()) {
                if (dataBuf.length() > 0) {
                    String payload = dataBuf.toString().trim();
                    dataBuf.setLength(0);
                    if (!payload.isEmpty() && !"[DONE]".equals(payload)) {
                        handler.onJsonObject(payload);
                    }
                }
                continue;
            }
            if (line.startsWith(":")) {
                continue; // SSE comment / keepalive
            }
            if (line.startsWith("data:")) {
                String part = line.substring(5);
                if (part.startsWith(" ")) {
                    part = part.substring(1);
                }
                if (dataBuf.length() > 0) {
                    dataBuf.append('\n');
                }
                dataBuf.append(part);
            }
        }
        if (dataBuf.length() > 0) {
            String payload = dataBuf.toString().trim();
            if (!payload.isEmpty() && !"[DONE]".equals(payload)) {
                handler.onJsonObject(payload);
            }
        }
    }

    /**
     * Incrementally extracts top-level JSON objects from a chunked JSON array
     * stream (e.g. `[{...}, {...}]`) or newline-delimited JSON objects, emitting
     * each object immediately upon its closing brace without buffering the stream.
     */
    public static void parseJsonArrayStream(InputStream in, ChunkHandler handler) throws IOException {
        InputStreamReader reader = new InputStreamReader(in, StandardCharsets.UTF_8);
        StringBuilder obj = new StringBuilder();
        int depth = 0;
        boolean inString = false;
        boolean escaped = false;
        int ch;
        while ((ch = reader.read()) != -1) {
            char c = (char) ch;
            if (depth == 0) {
                if (c == '{') {
                    depth = 1;
                    obj.setLength(0);
                    obj.append(c);
                    inString = false;
                    escaped = false;
                }
                continue;
            }
            obj.append(c);
            if (inString) {
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    inString = false;
                }
            } else {
                if (c == '"') {
                    inString = true;
                } else if (c == '{') {
                    depth++;
                } else if (c == '}') {
                    depth--;
                    if (depth == 0) {
                        handler.onJsonObject(obj.toString());
                        obj.setLength(0);
                    }
                }
            }
        }
    }

    /** Maps Google canonical RPC status string or HTTP status to gRPC code 1..16. */
    public static int mapGoogleStatusToCanonical(String statusName, int httpStatus) {
        if (statusName != null && !statusName.trim().isEmpty()) {
            String s = statusName.trim().toUpperCase(Locale.US);
            if ("CANCELLED".equals(s) || "CANCELED".equals(s)) return 1;
            if ("UNKNOWN".equals(s)) return 2;
            if ("INVALID_ARGUMENT".equals(s)) return 3;
            if ("DEADLINE_EXCEEDED".equals(s)) return 4;
            if ("NOT_FOUND".equals(s)) return 5;
            if ("ALREADY_EXISTS".equals(s)) return 6;
            if ("PERMISSION_DENIED".equals(s)) return 7;
            if ("RESOURCE_EXHAUSTED".equals(s)) return 8;
            if ("FAILED_PRECONDITION".equals(s)) return 9;
            if ("ABORTED".equals(s)) return 10;
            if ("OUT_OF_RANGE".equals(s)) return 11;
            if ("UNIMPLEMENTED".equals(s)) return 12;
            if ("INTERNAL".equals(s)) return 13;
            if ("UNAVAILABLE".equals(s)) return 14;
            if ("DATA_LOSS".equals(s)) return 15;
            if ("UNAUTHENTICATED".equals(s)) return 16;
        }
        return mapHttpStatusToCanonical(httpStatus);
    }

    /** Maps ConnectRPC JSON error code string (snake_case) to gRPC code 1..16, or 0 if unknown. */
    public static int mapConnectCodeToCanonical(String connectCode) {
        if (connectCode == null || connectCode.trim().isEmpty()) {
            return 0;
        }
        String c = connectCode.trim().toLowerCase(Locale.US);
        if ("canceled".equals(c) || "cancelled".equals(c)) return 1;
        if ("unknown".equals(c)) return 2;
        if ("invalid_argument".equals(c)) return 3;
        if ("deadline_exceeded".equals(c)) return 4;
        if ("not_found".equals(c)) return 5;
        if ("already_exists".equals(c)) return 6;
        if ("permission_denied".equals(c)) return 7;
        if ("resource_exhausted".equals(c)) return 8;
        if ("failed_precondition".equals(c)) return 9;
        if ("aborted".equals(c)) return 10;
        if ("out_of_range".equals(c)) return 11;
        if ("unimplemented".equals(c)) return 12;
        if ("internal".equals(c)) return 13;
        if ("unavailable".equals(c)) return 14;
        if ("data_loss".equals(c)) return 15;
        if ("unauthenticated".equals(c)) return 16;
        return 0;
    }

    public static int mapHttpStatusToCanonical(int httpStatus) {
        switch (httpStatus) {
            case 400: return 3;  // INVALID_ARGUMENT
            case 401: return 16; // UNAUTHENTICATED
            case 403: return 7;  // PERMISSION_DENIED
            case 404: return 5;  // NOT_FOUND
            case 408: return 4;  // DEADLINE_EXCEEDED
            case 409: return 10; // ABORTED
            case 429: return 8;  // RESOURCE_EXHAUSTED
            case 499: return 1;  // CANCELLED
            case 501: return 12; // UNIMPLEMENTED
            case 502:
            case 503: return 14; // UNAVAILABLE
            case 504: return 4;  // DEADLINE_EXCEEDED
            default: return httpStatus >= 500 ? 13 : 2;
        }
    }

    /**
     * Checks proxy response headers for an embedded non-2xx upstream status code
     * (e.g. x-http-status, x-proxy-status, :status, status). Returns null if 2xx or absent.
     */
    public static String extractUpstreamErrorStatus(Map<String, String> headers) {
        if (headers == null || headers.isEmpty()) {
            return null;
        }
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null) continue;
            String k = entry.getKey().toLowerCase(Locale.US);
            if ("x-http-status".equals(k) || "x-proxy-status".equals(k)
                    || "x-upstream-status".equals(k) || ":status".equals(k) || "status".equals(k)) {
                String v = entry.getValue().trim();
                try {
                    int code = Integer.parseInt(v);
                    if (code < 200 || code >= 300) {
                        return v;
                    }
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return null;
    }
}
