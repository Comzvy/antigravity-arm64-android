package com.agy.core;

import android.app.NotificationManager;
import android.webkit.JavascriptInterface;

import com.agy.bridge.AndroidBridge;

import java.lang.reflect.Method;

/**
 * Pure-JVM unit tests for {@link AgentNotificationManager} channel isolation,
 * stable per-tag ID hashing, input sanitization bounds, null-context safety,
 * and {@link AndroidBridge} token-gated notification contracts.
 */
public final class AgentNotificationManagerTest {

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

    private static void testChannelConstantsAndIsolation() {
        assertEq("audible channel id", "agent_alerts_channel", AgentNotificationManager.CHANNEL_ID);
        assertEq("silent channel id", "agent_alerts_silent_channel", AgentNotificationManager.SILENT_CHANNEL_ID);
        assertTrue("audible and silent channels differ",
                !AgentNotificationManager.CHANNEL_ID.equals(AgentNotificationManager.SILENT_CHANNEL_ID));
        assertTrue("distinct from foreground status channel",
                !AgentNotificationManager.CHANNEL_ID.equals(ForegroundNotification.CHANNEL_ID));
        assertTrue("distinct from legacy foreground channel",
                !AgentNotificationManager.CHANNEL_ID.equals(ForegroundNotification.LEGACY_CHANNEL_ID));
        assertTrue("silent channel distinct from foreground status channel",
                !AgentNotificationManager.SILENT_CHANNEL_ID.equals(ForegroundNotification.CHANNEL_ID));

        assertEq("audible channel importance is IMPORTANCE_HIGH",
                NotificationManager.IMPORTANCE_HIGH,
                AgentNotificationManager.CHANNEL_IMPORTANCE);
        assertEq("silent channel importance is IMPORTANCE_DEFAULT",
                NotificationManager.IMPORTANCE_DEFAULT,
                AgentNotificationManager.SILENT_CHANNEL_IMPORTANCE);

        assertEq("resolveChannelId(false) -> audible",
                AgentNotificationManager.CHANNEL_ID,
                AgentNotificationManager.resolveChannelId(false));
        assertEq("resolveChannelId(true) -> silent",
                AgentNotificationManager.SILENT_CHANNEL_ID,
                AgentNotificationManager.resolveChannelId(true));
    }

    private static void testNotificationIdRangeAndDeterminism() {
        assertTrue("ID range base is well above foreground and gateway IDs",
                AgentNotificationManager.NOTIFICATION_ID_BASE >= 300000);
        assertTrue("ID range disjoint from ForegroundNotification.NOTIFICATION_ID",
                ForegroundNotification.NOTIFICATION_ID < AgentNotificationManager.NOTIFICATION_ID_BASE);

        String tagA = "agent-finished-93f0e7d0-c9ee-40ac-aa21-fcd0f643c603-5";
        String tagB = "agent-finished-11111111-2222-3333-4444-555555555555-1";
        String tagC = "7conv-action-required";

        int idA1 = AgentNotificationManager.stableNotificationId(tagA);
        int idA2 = AgentNotificationManager.stableNotificationId(tagA);
        int idB = AgentNotificationManager.stableNotificationId(tagB);
        int idC = AgentNotificationManager.stableNotificationId(tagC);
        int idNull = AgentNotificationManager.stableNotificationId(null);
        int idEmpty = AgentNotificationManager.stableNotificationId("");

        assertEq("stableNotificationId deterministic for same tag", idA1, idA2);
        assertEq("null and empty keys hash deterministically to default tag", idNull, idEmpty);
        assertTrue("different conversation tags produce distinct IDs (A vs B)", idA1 != idB);
        assertTrue("different conversation tags produce distinct IDs (A vs C)", idA1 != idC);
        assertTrue("different conversation tags produce distinct IDs (B vs C)", idB != idC);

        int[] allIds = new int[]{idA1, idB, idC, idNull, idEmpty};
        int maxExclusive = AgentNotificationManager.NOTIFICATION_ID_BASE
                + AgentNotificationManager.NOTIFICATION_ID_SPAN;
        for (int id : allIds) {
            assertTrue("id >= NOTIFICATION_ID_BASE (" + id + ")",
                    id >= AgentNotificationManager.NOTIFICATION_ID_BASE);
            assertTrue("id < base + span (" + id + ")", id < maxExclusive);
        }

        assertTrue("recognizes agy_agent: tag prefix",
                AgentNotificationManager.isAgentNotificationTag("agy_agent:agent-finished-1"));
        assertFalse("rejects unrelated gateway tag",
                AgentNotificationManager.isAgentNotificationTag("agy_task"));
        assertFalse("rejects null tag",
                AgentNotificationManager.isAgentNotificationTag(null));
    }

    private static void testSanitizationBoundsAndControlChars() {
        // Title sanitization
        assertEq("null title defaults to Antigravity",
                "Antigravity", AgentNotificationManager.sanitizeTitle(null));
        assertEq("blank title defaults to Antigravity",
                "Antigravity", AgentNotificationManager.sanitizeTitle("   \r\n\t  "));
        assertEq("control chars in title collapsed cleanly",
                "Antigravity Alert",
                AgentNotificationManager.sanitizeTitle("Antigravity\u0000\u0007\n\tAlert"));

        StringBuilder longTitle = new StringBuilder();
        for (int i = 0; i < 200; i++) {
            longTitle.append('T');
        }
        String clampedTitle = AgentNotificationManager.sanitizeTitle(longTitle.toString());
        assertEq("oversized title clamped to MAX_TITLE_CHARS",
                AgentNotificationManager.MAX_TITLE_CHARS, clampedTitle.length());

        // Body sanitization
        assertEq("null body becomes empty", "", AgentNotificationManager.sanitizeBody(null));
        assertEq("desktop agent-finished body preserved verbatim",
                "Agent finished: Blender MCP Server Installation",
                AgentNotificationManager.sanitizeBody("Agent finished: Blender MCP Server Installation"));
        assertEq("CRLF normalized and unsafe control chars stripped",
                "Line 1\nLine 2 End",
                AgentNotificationManager.sanitizeBody("Line 1\r\nLine 2\u0000\u0007\tEnd"));

        StringBuilder longBody = new StringBuilder();
        for (int i = 0; i < 700; i++) {
            longBody.append('B');
        }
        String clampedBody = AgentNotificationManager.sanitizeBody(longBody.toString());
        assertTrue("oversized body clamped to MAX_BODY_CHARS",
                clampedBody.length() <= AgentNotificationManager.MAX_BODY_CHARS);
        assertTrue("oversized body ends with ellipsis", clampedBody.endsWith("..."));

        // Tag sanitization
        assertEq("blank tag falls back to cascadeId",
                "conv-42", AgentNotificationManager.sanitizeTag("  \n ", "conv-42"));
        assertEq("blank tag and cascadeId fall back to agent",
                "agent", AgentNotificationManager.sanitizeTag(null, ""));
        assertEq("tag strips spaces and control chars",
                "agent-finished-abc-3",
                AgentNotificationManager.sanitizeTag(" agent-finished-\u0000abc-3 \n", ""));

        StringBuilder longTag = new StringBuilder();
        for (int i = 0; i < 240; i++) {
            longTag.append('x');
        }
        assertEq("oversized tag clamped to MAX_TAG_CHARS",
                AgentNotificationManager.MAX_TAG_CHARS,
                AgentNotificationManager.sanitizeTag(longTag.toString(), "").length());

        // CascadeId sanitization
        String uuid = "93f0e7d0-c9ee-40ac-aa21-fcd0f643c603";
        assertEq("UUID cascadeId accepted", uuid, AgentNotificationManager.sanitizeCascadeId(uuid));
        assertEq("trimmed cascadeId accepted",
                "conv_123:sub.1", AgentNotificationManager.sanitizeCascadeId("  conv_123:sub.1  "));
        assertEq("null cascadeId -> empty", "", AgentNotificationManager.sanitizeCascadeId(null));
        assertEq("path traversal rejected", "", AgentNotificationManager.sanitizeCascadeId("../secret"));
        assertEq("slash rejected", "", AgentNotificationManager.sanitizeCascadeId("a/b"));
        assertEq("space rejected", "", AgentNotificationManager.sanitizeCascadeId("a b"));
        assertEq("quote/script injection rejected",
                "", AgentNotificationManager.sanitizeCascadeId("abc\");alert(1)//"));

        StringBuilder longCid = new StringBuilder();
        for (int i = 0; i < 150; i++) {
            longCid.append('a');
        }
        assertEq("oversized cascadeId rejected",
                "", AgentNotificationManager.sanitizeCascadeId(longCid.toString()));
    }

    private static void testPayloadBuilding() {
        AgentNotificationManager.Payload finished = AgentNotificationManager.buildPayload(
                "agent-finished-93f0e7d0-c9ee-40ac-aa21-fcd0f643c603-14",
                "Antigravity",
                "Agent finished: Blender MCP Server Installation",
                false,
                "93f0e7d0-c9ee-40ac-aa21-fcd0f643c603");
        assertEq("finished title", "Antigravity", finished.title);
        assertEq("finished body", "Agent finished: Blender MCP Server Installation", finished.body);
        assertEq("finished channel", AgentNotificationManager.CHANNEL_ID, finished.channelId);
        assertEq("finished cascadeId", "93f0e7d0-c9ee-40ac-aa21-fcd0f643c603", finished.cascadeId);
        assertEq("finished androidTag",
                "agy_agent:agent-finished-93f0e7d0-c9ee-40ac-aa21-fcd0f643c603-14",
                finished.androidTag);
        assertFalse("finished silent=false", finished.silent);

        AgentNotificationManager.Payload silentFinished = AgentNotificationManager.buildPayload(
                "agent-finished-conv-b-2",
                "",
                "Agent finished",
                true,
                "conv-b");
        assertEq("default title when empty", "Antigravity", silentFinished.title);
        assertEq("fallback body", "Agent finished", silentFinished.body);
        assertEq("silent channel selected", AgentNotificationManager.SILENT_CHANNEL_ID, silentFinished.channelId);
        assertTrue("silent=true preserved", silentFinished.silent);
        assertTrue("distinct IDs for stacked conversations",
                finished.notificationId != silentFinished.notificationId);

        AgentNotificationManager.Payload actionReq = AgentNotificationManager.buildPayload(
                "5conv-c",
                "Requesting your permission in Terminal:",
                "Command: npm test",
                false,
                "conv-c");
        assertEq("action-required title", "Requesting your permission in Terminal:", actionReq.title);
        assertEq("action-required body", "Command: npm test", actionReq.body);
        assertEq("action-required cascadeId", "conv-c", actionReq.cascadeId);
    }

    private static void testNullContextSafety() {
        assertFalse("hasNotificationPermission(null) returns false",
                AgentNotificationManager.hasNotificationPermission(null));
        assertFalse("show(null, ...) returns false safely",
                AgentNotificationManager.show(null, "t", "Antigravity", "Agent finished", false, "c1"));
        AgentNotificationManager.cancel(null, "t");
        AgentNotificationManager.cancel(null, null);
        AgentNotificationManager.cancelByCascadeId(null, "c1");
        AgentNotificationManager.cancelByCascadeId(null, null);
        AgentNotificationManager.ensureChannels(null);
        passed += 5;
    }

    private static void assertBridgeMethod(String name, Class<?> returnType, Class<?>... params)
            throws Exception {
        Method m = AndroidBridge.class.getMethod(name, params);
        assertTrue("AndroidBridge." + name + " has @JavascriptInterface",
                m.isAnnotationPresent(JavascriptInterface.class));
        assertTrue("AndroidBridge." + name + " returns " + returnType.getSimpleName(),
                returnType.equals(m.getReturnType()));
    }

    private static void assertBridgeMethodAbsent(String name, Class<?>... params) {
        boolean found = false;
        try {
            AndroidBridge.class.getMethod(name, params);
            found = true;
        } catch (NoSuchMethodException expected) {
        }
        assertFalse("ungated AndroidBridge." + name + " must not exist", found);
    }

    private static void testAndroidBridgeNotificationContracts() throws Exception {
        assertBridgeMethod("hasNotificationPermission", boolean.class, String.class);
        assertBridgeMethod("requestNotificationPermission", boolean.class, String.class);
        assertBridgeMethod("showAgentNotification", boolean.class,
                String.class, String.class, String.class, String.class, boolean.class, String.class);
        assertBridgeMethod("cancelAgentNotification", void.class, String.class, String.class);
        assertBridgeMethod("cancelAgentNotificationsForConversation", void.class, String.class, String.class);
        assertBridgeMethod("isAppInForeground", boolean.class, String.class);

        // Confirm ungated signatures are absent
        assertBridgeMethodAbsent("hasNotificationPermission");
        assertBridgeMethodAbsent("requestNotificationPermission");
        assertBridgeMethodAbsent("showAgentNotification",
                String.class, String.class, String.class, boolean.class, String.class);
        assertBridgeMethodAbsent("cancelAgentNotification", String.class);
        assertBridgeMethodAbsent("cancelAgentNotificationsForConversation", String.class);
        assertBridgeMethodAbsent("isAppInForeground");
    }

    public static void main(String[] args) throws Exception {
        testChannelConstantsAndIsolation();
        testNotificationIdRangeAndDeterminism();
        testSanitizationBoundsAndControlChars();
        testPayloadBuilding();
        testNullContextSafety();
        testAndroidBridgeNotificationContracts();
        System.out.println("AgentNotificationManagerTest: ALL " + passed + " ASSERTIONS PASSED");
    }
}
