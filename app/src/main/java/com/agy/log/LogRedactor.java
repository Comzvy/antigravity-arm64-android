package com.agy.log;

import java.util.regex.Pattern;

/**
 * Redacts tokens, keys, and authorization secrets from log lines and reports.
 * Delegates to native Rust {@code redact_log} when available and mirrors its
 * key, header, and boundary rules in the pure-Java fallback.
 */
public final class LogRedactor {

    private static final Pattern SENSITIVE_HEADER = Pattern.compile(
            "(?i)(?<![A-Za-z0-9])((?:authorization|cookie)[\"']?[ \\t]*[:=][ \\t]*+)[^ \\t,}\\r\\n][^,}\\r\\n]*");

    private static final Pattern BEARER = Pattern.compile(
            "(?i)(?<![A-Za-z0-9_-])(Bearer\\s+)[A-Za-z0-9._~+/=-]+");

    private static final Pattern SECRET_FIELD = Pattern.compile(
            "(?i)(?<![A-Za-z0-9])((?:access[_-]?token|refresh[_-]?token|id[_-]?token|"
                    + "csrf[_-]?token|auth[_-]?token|oauth[_-]?token|client[_-]?secret|"
                    + "device[_-]?code|code[_-]?verifier|session[_-]?state|password|passwd|"
                    + "api[_-]?key|secret)[\"']?\\s*[:=]\\s*[\"']?)([^\"'\\s,;&}]+)");

    private LogRedactor() {
    }

    public static String redact(String line) {
        if (line == null || line.isEmpty()) {
            return line;
        }
        if (com.agy.nativebridge.AgyNative.isAvailable()) {
            String out = com.agy.nativebridge.AgyNative.nativeLogRedact(line);
            if (out != null) {
                return out;
            }
        }
        return redactJava(line);
    }

    /** Pure-Java fallback aligned with {@code rust/libagy_native/src/redact.rs::redact_log}. */
    static String redactJava(String line) {
        if (line == null || line.isEmpty()) {
            return line;
        }
        String s = SENSITIVE_HEADER.matcher(line).replaceAll("$1<redacted>");
        s = BEARER.matcher(s).replaceAll("$1<redacted>");
        return SECRET_FIELD.matcher(s).replaceAll("$1<redacted>");
    }
}
