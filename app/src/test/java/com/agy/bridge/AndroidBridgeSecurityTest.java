package com.agy.bridge;

import android.webkit.JavascriptInterface;

import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.Set;

/**
 * Pure-JVM unit tests verifying that all mutating UI methods on {@link AndroidBridge}
 * require the native bridge token with the exact canonical signature contract (#32),
 * while read-only getters remain 0-arg and native-only helpers are not exposed to JS.
 */
public final class AndroidBridgeSecurityTest {

    private static int passed = 0;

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

    private static void assertMethodContract(String name, Class<?> returnType, Class<?>... params)
            throws Exception {
        Method m = AndroidBridge.class.getMethod(name, params);
        assertTrue(name + " has @JavascriptInterface",
                m.isAnnotationPresent(JavascriptInterface.class));
        assertTrue(name + " return type matches " + returnType.getSimpleName(),
                returnType.equals(m.getReturnType()));
    }

    private static void assertMethodAbsent(String name, Class<?>... params) {
        boolean found = false;
        try {
            AndroidBridge.class.getMethod(name, params);
            found = true;
        } catch (NoSuchMethodException expected) {
        }
        assertFalse("legacy ungated signature absent for " + name, found);
    }

    private static void testCanonicalTokenGatedSignatures() throws Exception {
        // All mutating UI methods must have the exact canonical token-first signatures
        assertMethodContract("openDirectoryPicker", void.class, String.class);
        assertMethodContract("openAgentBrowser", boolean.class, String.class);
        assertMethodContract("setTheme", boolean.class, String.class, String.class);
        assertMethodContract("setThemeByUser", boolean.class, String.class, String.class);
        assertMethodContract("onVisualThemeChanged", void.class, String.class, String.class);
        assertMethodContract("setDesktopMode", void.class, String.class, boolean.class);
        assertMethodContract("performHapticFeedback", void.class, String.class, String.class);
        assertMethodContract("showToast", void.class, String.class, String.class);
        assertMethodContract("copyToClipboard", boolean.class, String.class, String.class);
        assertMethodContract("readClipboard", String.class, String.class);
        assertMethodContract("setTerminalContextActive", void.class, String.class, boolean.class);

        // Old ungated signatures must no longer exist
        assertMethodAbsent("openDirectoryPicker");
        assertMethodAbsent("openAgentBrowser");
        assertMethodAbsent("openAgentBrowser", String.class, String.class);
        assertMethodAbsent("setTheme", String.class);
        assertMethodAbsent("setThemeByUser", String.class);
        assertMethodAbsent("onVisualThemeChanged", String.class);
        assertMethodAbsent("setDesktopMode", boolean.class);
        assertMethodAbsent("performHapticFeedback", String.class);
        assertMethodAbsent("showToast", String.class);
        assertMethodAbsent("copyToClipboard", String.class);
        assertMethodAbsent("readClipboard");
        assertMethodAbsent("setTerminalContextActive", boolean.class);

        // Native-only helpers must NOT expose @JavascriptInterface
        Method isTermCtx = AndroidBridge.class.getMethod("isTerminalContextActive");
        assertFalse("isTerminalContextActive is not @JavascriptInterface",
                isTermCtx.isAnnotationPresent(JavascriptInterface.class));
        assertTrue("isTerminalContextActive returns boolean",
                boolean.class.equals(isTermCtx.getReturnType()));
        Method resetTermCtx = AndroidBridge.class.getMethod("resetTerminalContext");
        assertFalse("resetTerminalContext is not @JavascriptInterface",
                resetTermCtx.isAnnotationPresent(JavascriptInterface.class));

        // Read-only getters must remain 0-arg @JavascriptInterface
        assertMethodContract("getTheme", String.class);
        assertMethodContract("getSystemTheme", String.class);
        assertMethodContract("isDesktopMode", boolean.class);
        assertMethodContract("isVoiceRecognitionAvailable", boolean.class);

        // Local LLM bridge contracts (async JSON + no overloaded @JavascriptInterface names)
        assertMethodContract("startLocalLlmServer", String.class, String.class, String.class);
        assertMethodContract("startLocalLlmServerWithOptions", String.class,
                String.class, String.class, String.class, int.class);
        assertMethodContract("stopLocalLlmServer", String.class, String.class);
        assertMethodContract("deleteLocalLlmModel", String.class, String.class, String.class);
        assertMethodAbsent("startLocalLlmServer", String.class, String.class, String.class, int.class);

        // Verify ZERO overloaded @JavascriptInterface method names across the entire AndroidBridge class
        Set<String> seenJsMethodNames = new HashSet<>();
        for (Method m : AndroidBridge.class.getMethods()) {
            if (m.isAnnotationPresent(JavascriptInterface.class)) {
                assertTrue("no overloaded @JavascriptInterface method: " + m.getName(),
                        seenJsMethodNames.add(m.getName()));
            }
        }
    }

    private static void testConstantTimeTokenComparison() {
        String valid = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        assertTrue("exact token matches", AndroidBridge.matchesTokenConstantTime(valid, valid));
        assertFalse("null candidate rejected", AndroidBridge.matchesTokenConstantTime(valid, null));
        assertFalse("empty candidate rejected", AndroidBridge.matchesTokenConstantTime(valid, ""));
        assertFalse("wrong token rejected", AndroidBridge.matchesTokenConstantTime(valid, valid + "0"));
        assertFalse("single-char mismatch rejected",
                AndroidBridge.matchesTokenConstantTime(valid, "f" + valid.substring(1)));
        assertFalse("null expected rejected", AndroidBridge.matchesTokenConstantTime(null, valid));
    }

    private static void testRuntimeTokenRejectionBeforeSideEffects() {
        // Construct with null ThemeBridge so any call that slips past the token guard
        // throws NullPointerException, while rejected calls return safely.
        AndroidBridge bridge = new AndroidBridge(null);
        String validToken = bridge.getBlobBridgeToken();
        assertTrue("generated token is 64-char hex",
                validToken != null && validToken.matches("^[0-9a-f]{64}$"));
        assertTrue("valid token accepted", bridge.matchesNativeBridgeToken(validToken));
        assertFalse("bad token rejected", bridge.matchesNativeBridgeToken("wrong-token"));
        assertFalse("null token rejected", bridge.matchesNativeBridgeToken(null));

        String[] badTokens = {null, "", "wrong-token", validToken.substring(0, 63) + "X"};
        for (String bad : badTokens) {
            bridge.openDirectoryPicker(bad);
            assertFalse("openAgentBrowser rejected for bad token", bridge.openAgentBrowser(bad));
            assertFalse("setTheme rejected for bad token", bridge.setTheme(bad, "dark"));
            assertFalse("setThemeByUser rejected for bad token", bridge.setThemeByUser(bad, "dark"));
            bridge.onVisualThemeChanged(bad, "dark");
            bridge.setDesktopMode(bad, true);
            bridge.performHapticFeedback(bad, "tap");
            bridge.showToast(bad, "hi");
            assertFalse("copyToClipboard rejected for bad token", bridge.copyToClipboard(bad, "secret"));
            assertTrue("readClipboard rejected for bad token", "".equals(bridge.readClipboard(bad)));
            bridge.setTerminalContextActive(bad, true);
            assertFalse("setTerminalContextActive rejected for bad token", bridge.isTerminalContextActive());
            assertFalse("hasNotificationPermission rejected for bad token", bridge.hasNotificationPermission(bad));
            assertFalse("requestNotificationPermission rejected for bad token", bridge.requestNotificationPermission(bad));
            assertFalse("showAgentNotification rejected for bad token",
                    bridge.showAgentNotification(bad, "tag", "Title", "Body", false, "conv-1"));
            bridge.cancelAgentNotification(bad, "tag");
            bridge.cancelAgentNotificationsForConversation(bad, "conv-1");
            assertFalse("isAppInForeground rejected for bad token", bridge.isAppInForeground(bad));
            passed += 7;
        }

        // Confirm notification & browser bridge methods fail safely when appContext is null even with valid token
        assertFalse("openAgentBrowser safe with null appContext", bridge.openAgentBrowser(validToken));
        assertFalse("hasNotificationPermission safe with null appContext", bridge.hasNotificationPermission(validToken));
        assertFalse("requestNotificationPermission safe with null appContext", bridge.requestNotificationPermission(validToken));
        assertFalse("showAgentNotification safe with null appContext",
                bridge.showAgentNotification(validToken, "tag", "Title", "Body", false, "conv-1"));
        bridge.cancelAgentNotification(validToken, "tag");
        bridge.cancelAgentNotificationsForConversation(validToken, "conv-1");
        assertFalse("isAppInForeground returns false without active resumed activity",
                bridge.isAppInForeground(validToken));
        passed += 2;

        // Confirm valid token toggles terminalContextActive and native reset clears it
        assertFalse("terminalContextActive defaults false", bridge.isTerminalContextActive());
        bridge.setTerminalContextActive(validToken, true);
        assertTrue("valid token enables terminalContextActive", bridge.isTerminalContextActive());
        bridge.setTerminalContextActive("wrong-token", false);
        assertTrue("bad token cannot clear terminalContextActive", bridge.isTerminalContextActive());
        bridge.setTerminalContextActive(validToken, false);
        assertFalse("valid token disables terminalContextActive", bridge.isTerminalContextActive());
        bridge.setTerminalContextActive(validToken, true);
        bridge.resetTerminalContext();
        assertFalse("resetTerminalContext clears flag", bridge.isTerminalContextActive());

        // Confirm valid token actually passes the gate into themeBridge (null -> NPE)
        boolean reachedTheme = false;
        try {
            bridge.setTheme(validToken, "dark");
        } catch (NullPointerException expected) {
            reachedTheme = true;
        }
        assertTrue("valid token passes guard into themeBridge", reachedTheme);

        // Confirm setThemeByUser and onVisualThemeChanged also pass gate with valid token
        boolean reachedByUser = false;
        try {
            bridge.setThemeByUser(validToken, "light");
        } catch (NullPointerException expected) {
            reachedByUser = true;
        }
        assertTrue("valid token passes guard into setThemeByUser", reachedByUser);

        boolean reachedVisual = false;
        try {
            bridge.onVisualThemeChanged(validToken, "dark");
        } catch (NullPointerException expected) {
            reachedVisual = true;
        }
        assertTrue("valid token passes guard into onVisualThemeChanged", reachedVisual);
    }

    private static void testClipboardBoundsAndPlainText() {
        final String[] stored = new String[1];
        final int[] writeCalls = new int[1];
        final CharSequence[] readReturn = new CharSequence[1];

        AndroidBridge bridge = new AndroidBridge(null, new AndroidBridge.ClipboardOps() {
            @Override
            public boolean writePlainText(String text) {
                writeCalls[0]++;
                stored[0] = text;
                return true;
            }

            @Override
            public CharSequence readPlainText() {
                return readReturn[0];
            }
        });
        String validToken = bridge.getBlobBridgeToken();

        // 1. Valid token writes plain text
        assertTrue("copyToClipboard writes normal text", bridge.copyToClipboard(validToken, "hello clipboard"));
        assertTrue("stored text matches", "hello clipboard".equals(stored[0]));
        assertTrue("writeCalls == 1", writeCalls[0] == 1);

        // 2. Exact MAX_CLIPBOARD_CHARS boundary succeeds
        StringBuilder maxSb = new StringBuilder(AndroidBridge.MAX_CLIPBOARD_CHARS);
        for (int i = 0; i < AndroidBridge.MAX_CLIPBOARD_CHARS; i++) {
            maxSb.append('a');
        }
        String exactMax = maxSb.toString();
        assertTrue("copyToClipboard at exact MAX_CLIPBOARD_CHARS succeeds",
                bridge.copyToClipboard(validToken, exactMax));
        assertTrue("stored exact MAX_CLIPBOARD_CHARS",
                stored[0] != null && stored[0].length() == AndroidBridge.MAX_CLIPBOARD_CHARS);

        // 3. Oversized write (MAX_CLIPBOARD_CHARS + 1) is rejected BEFORE calling backend
        int beforeOversized = writeCalls[0];
        String oversizedWrite = exactMax + "x";
        assertFalse("copyToClipboard rejects oversized payload",
                bridge.copyToClipboard(validToken, oversizedWrite));
        assertTrue("oversized write did not invoke backend", writeCalls[0] == beforeOversized);

        // 4. readClipboard returns plain text and returns "" when getText() is null (e.g. content:// URI item)
        readReturn[0] = "plain text item";
        assertTrue("readClipboard reads plain text", "plain text item".equals(bridge.readClipboard(validToken)));

        readReturn[0] = null;
        assertTrue("readClipboard returns empty string for non-text clip item",
                "".equals(bridge.readClipboard(validToken)));

        // 5. readClipboard enforces MAX_CLIPBOARD_CHARS cap
        StringBuilder oversizedRead = new StringBuilder(AndroidBridge.MAX_CLIPBOARD_CHARS + 5000);
        for (int i = 0; i < AndroidBridge.MAX_CLIPBOARD_CHARS + 5000; i++) {
            oversizedRead.append('z');
        }
        readReturn[0] = oversizedRead.toString();
        String clipped = bridge.readClipboard(validToken);
        assertTrue("readClipboard caps oversized text to MAX_CLIPBOARD_CHARS",
                clipped != null && clipped.length() == AndroidBridge.MAX_CLIPBOARD_CHARS);

        // 6. clampClipboardText handles null/empty/over-limit
        assertTrue("clamp null -> empty", "".equals(AndroidBridge.clampClipboardText(null)));
        assertTrue("clamp empty -> empty", "".equals(AndroidBridge.clampClipboardText("")));
        assertTrue("clamp oversized -> exact limit",
                AndroidBridge.clampClipboardText(oversizedRead).length() == AndroidBridge.MAX_CLIPBOARD_CHARS);

        // 7. Bad token still rejected even when ClipboardOps is present
        assertFalse("copyToClipboard rejects bad token with backend", bridge.copyToClipboard("bad", "x"));
        readReturn[0] = "secret";
        assertTrue("readClipboard rejects bad token with backend", "".equals(bridge.readClipboard("bad")));
    }

    public static void main(String[] args) throws Exception {
        testCanonicalTokenGatedSignatures();
        testConstantTimeTokenComparison();
        testRuntimeTokenRejectionBeforeSideEffects();
        testClipboardBoundsAndPlainText();
        System.out.println("AndroidBridgeSecurityTest: ALL " + passed + " ASSERTIONS PASSED");
    }
}
