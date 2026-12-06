package com.agy.log;

/**
 * Pure-JVM unit tests for {@link LogRedactor} verifying parity with
 * {@code rust/libagy_native/src/redact.rs::redact_log}: {@code -}/{@code _}
 * prefixed keys/headers, quoted/JSON values, Bearer tokens, and preservation
 * of benign text.
 */
public final class LogRedactorTest {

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

    private static void testNullAndEmpty() {
        assertEq("null returns null", null, LogRedactor.redact(null));
        assertEq("empty returns empty", "", LogRedactor.redact(""));
        assertEq("redactJava null", null, LogRedactor.redactJava(null));
        assertEq("redactJava empty", "", LogRedactor.redactJava(""));
    }

    private static void testPrefixedHeadersAndSecretKeys() {
        String[][] cases = {
                {"X-API-Key: sk-live-98765", "sk-live-98765"},
                {"X-Auth-Token: auth_tok_abc123", "auth_tok_abc123"},
                {"X-CSRF-Token: csrf_val_456", "csrf_val_456"},
                {"Set-Cookie: sid=deadbeef; HttpOnly; Path=/", "deadbeef"},
                {"Cookie: session=cafe1234", "cafe1234"},
                {"Authorization: Bearer ya29.abc+123/456==", "ya29.abc+123/456=="},
                {"Proxy-Authorization: Basic dXNlcjpwYXNz", "dXNlcjpwYXNz"},
                {"using Bearer eyJhbGciOiJIUzI1NiJ9.a+b/c==", "eyJhbGciOiJIUzI1NiJ9.a+b/c=="},
                {"google_api_key=AIzaSyTestSecret999", "AIzaSyTestSecret999"},
                {"my_secret=super_secret_val", "super_secret_val"},
                {"my_secret='single_quoted_val'", "single_quoted_val"},
                {"db_password=\"hunter2\"", "hunter2"},
                {"oauth_client_secret: cs-xyz789", "cs-xyz789"},
                {"access_token=at_111 refresh-token=rt_222 id_token=it_333", "at_111"},
                {"device_code=dc_1 code_verifier=cv_2 session_state=ss_3 passwd=pw_4", "cv_2"},
        };

        for (String[] tc : cases) {
            String input = tc[0];
            String leaked = tc[1];
            String out = LogRedactor.redactJava(input);
            assertFalse("redactJava leaked " + leaked + " in " + out, out.contains(leaked));
            assertTrue("redactJava missing <redacted> in " + out, out.contains("<redacted>"));

            String viaPublic = LogRedactor.redact(input);
            assertFalse("redact leaked " + leaked + " in " + viaPublic, viaPublic.contains(leaked));
            assertTrue("redact missing <redacted> in " + viaPublic, viaPublic.contains("<redacted>"));
        }

        // Java fallback also redacts nested Bearer token under a non-Authorization secret header
        String nestedBearer = LogRedactor.redactJava("X-Auth-Token: Bearer tok_nested_999");
        assertFalse("redactJava nested Bearer redacted", nestedBearer.contains("tok_nested_999"));
        assertTrue("redactJava nested Bearer marker", nestedBearer.contains("<redacted>"));

        // Verify multi-secret line redacts every token
        String multi = LogRedactor.redactJava("access_token=at_111 refresh-token=rt_222 id_token=it_333");
        assertFalse("multi access_token redacted", multi.contains("at_111"));
        assertFalse("multi refresh-token redacted", multi.contains("rt_222"));
        assertFalse("multi id_token redacted", multi.contains("it_333"));

        // JSON payload parity with rust/libagy_native/src/redact.rs
        String jsonIn = "{\"X-API-Key\": \"sk-1\", \"google_api_key\": \"gk-2\", "
                + "\"my_secret\": \"ms-3\", \"Set-Cookie\": \"sid=4\", \"status\": \"ok\"}";
        String jsonOut = LogRedactor.redactJava(jsonIn);
        for (String leaked : new String[]{"sk-1", "gk-2", "ms-3", "sid=4"}) {
            assertFalse("json leaked " + leaked + " in " + jsonOut, jsonOut.contains(leaked));
        }
        assertTrue("json preserved status: ok in " + jsonOut, jsonOut.contains("\"status\": \"ok\""));
    }

    private static void testPreservesBenignText() {
        String benign = "status: ok, secretary: Alice, cookies_enabled=true, nonsecret: visible, "
                + "prompt_tokens: 4096, author: Bob, key: value, non-bearer item";
        assertEq("redactJava preserves benign text", benign, LogRedactor.redactJava(benign));
        assertEq("redact preserves benign text", benign, LogRedactor.redact(benign));

        // Whitespace-only header values stay unchanged (exact parity with Rust redact_log)
        String[] emptyHeaders = {
                "cookie:   \n",
                "Authorization:\t  ",
                "Set-Cookie: , status: ok",
                "{\"cookie\":   }",
        };
        for (String h : emptyHeaders) {
            assertEq("redactJava preserves empty header " + h, h, LogRedactor.redactJava(h));
            assertEq("redact preserves empty header " + h, h, LogRedactor.redact(h));
        }
    }

    public static void main(String[] args) {
        testNullAndEmpty();
        testPrefixedHeadersAndSecretKeys();
        testPreservesBenignText();
        System.out.println("LogRedactorTest: ALL " + passed + " ASSERTIONS PASSED");
    }
}
