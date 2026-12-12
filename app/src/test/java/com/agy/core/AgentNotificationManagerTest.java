package com.agy.core;

import android.app.Notification;
import android.app.NotificationManager;
import android.webkit.JavascriptInterface;

import com.agy.bridge.AndroidBridge;
import com.agy.ui.MainActivity;
import com.agy.ui.launcher.LauncherDarkActivity;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;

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
        AgentNotificationManager.ensureChannelsForContext(null);
        passed += 6;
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

    private static void testPrivacyTrampolineAndAntiSpoofing() throws Exception {
        // Lockscreen privacy: channels and notifications use VISIBILITY_PRIVATE
        assertEq("lockscreen visibility is VISIBILITY_PRIVATE",
                Notification.VISIBILITY_PRIVATE,
                AgentNotificationManager.LOCKSCREEN_VISIBILITY);

        // Tap target uses non-exported trampoline, never hardcoded MainActivity
        assertEq("tap target is AgentNotificationTrampolineActivity",
                AgentNotificationTrampolineActivity.class,
                AgentNotificationManager.TAP_TARGET_ACTIVITY);

        // Active launcher resolution prefers live activity, falls back to launcher, then MainActivity
        assertEq("resolve prefers live LauncherDarkActivity",
                LauncherDarkActivity.class.getName(),
                AgentNotificationTrampolineActivity.resolveTargetActivityName(
                        LauncherDarkActivity.class, "com.agy.ui.launcher.LauncherLightActivity"));
        assertEq("resolve falls back to manifest launcher when no live activity",
                "com.agy.ui.launcher.LauncherLightActivity",
                AgentNotificationTrampolineActivity.resolveTargetActivityName(
                        null, "com.agy.ui.launcher.LauncherLightActivity"));
        assertEq("resolve falls back to MainActivity when neither present",
                MainActivity.class.getName(),
                AgentNotificationTrampolineActivity.resolveTargetActivityName(null, null));

        // Unique data URI per tag prevents FNV-1a PendingIntent bucket collisions
        String uriA = AgentNotificationManager.buildTapUriString("tag-alpha");
        String uriB = AgentNotificationManager.buildTapUriString("tag-beta");
        assertTrue("tap URI uses agy-notif scheme", uriA.startsWith("agy-notif:"));
        assertTrue("distinct tags produce distinct tap URIs", !uriA.equals(uriB));

        // Constant-time per-process trampoline token prevents external spoofing
        String token = AgentNotificationManager.getNotificationIntentToken();
        assertTrue("trampoline token is 64-char hex", token != null && token.matches("^[0-9a-f]{64}$"));
        assertTrue("valid trampoline token matches",
                AgentNotificationManager.matchesNotificationIntentToken(token));
        assertFalse("null trampoline token rejected",
                AgentNotificationManager.matchesNotificationIntentToken(null));
        assertFalse("empty trampoline token rejected",
                AgentNotificationManager.matchesNotificationIntentToken(""));
        String forged = (token.charAt(0) == 'f' ? "0" : "f") + token.substring(1);
        assertFalse("forged trampoline token rejected",
                AgentNotificationManager.matchesNotificationIntentToken(forged));

        // Spoofed external intent without valid token is rejected even with valid action/extras
        assertFalse("spoofed intent without token rejected",
                AgentNotificationManager.isVerifiedNotificationIntent(
                        null,
                        AgentNotificationManager.ACTION_OPEN_AGENT_NOTIFICATION,
                        "tag-1",
                        "conv-1"));
        assertFalse("spoofed intent with wrong token rejected",
                AgentNotificationManager.isVerifiedNotificationIntent(
                        "0000000000000000000000000000000000000000000000000000000000000000",
                        AgentNotificationManager.ACTION_OPEN_AGENT_NOTIFICATION,
                        "tag-1",
                        "conv-1"));
        assertTrue("verified trampoline intent accepted",
                AgentNotificationManager.isVerifiedNotificationIntent(
                        token,
                        AgentNotificationManager.ACTION_OPEN_AGENT_NOTIFICATION,
                        "tag-1",
                        "conv-1"));
        assertFalse("verified token with no notification payload ignored",
                AgentNotificationManager.isVerifiedNotificationIntent(token, "android.intent.action.MAIN", "", ""));
    }

    private static void testApi33PermissionStrategyAndNoOverride() {
        // Under targetSdk 28 on API 33+, programmatic requestPermissions auto-denies -> OPEN_APP_SETTINGS
        assertEq("API 33 targetSdk 28 uses OPEN_APP_SETTINGS",
                AgentNotificationManager.PermissionRequestStrategy.OPEN_APP_SETTINGS,
                AgentNotificationManager.resolvePermissionRequestStrategy(33, 28, false));
        assertEq("API 35 targetSdk 28 uses OPEN_APP_SETTINGS",
                AgentNotificationManager.PermissionRequestStrategy.OPEN_APP_SETTINGS,
                AgentNotificationManager.resolvePermissionRequestStrategy(35, 28, false));
        assertEq("API 33 targetSdk 33 uses RUNTIME_PROMPT",
                AgentNotificationManager.PermissionRequestStrategy.RUNTIME_PROMPT,
                AgentNotificationManager.resolvePermissionRequestStrategy(33, 33, false));
        assertEq("already granted returns ALREADY_GRANTED",
                AgentNotificationManager.PermissionRequestStrategy.ALREADY_GRANTED,
                AgentNotificationManager.resolvePermissionRequestStrategy(33, 28, true));
        assertEq("API 31 disabled uses OPEN_APP_SETTINGS",
                AgentNotificationManager.PermissionRequestStrategy.OPEN_APP_SETTINGS,
                AgentNotificationManager.resolvePermissionRequestStrategy(31, 28, false));
        assertEq("API 25 disabled returns UNAVAILABLE",
                AgentNotificationManager.PermissionRequestStrategy.UNAVAILABLE,
                AgentNotificationManager.resolvePermissionRequestStrategy(25, 28, false));

        // areNotificationsEnabled == false must NEVER be overridden to true
        assertFalse("areNotificationsEnabled=false never overridden on API 33",
                AgentNotificationManager.resolveEffectivePermissionGranted(false, 33, true));
        assertFalse("areNotificationsEnabled=false never overridden on API 28",
                AgentNotificationManager.resolveEffectivePermissionGranted(false, 28, true));
        assertFalse("POST_NOTIFICATIONS denied on API 33 returns false",
                AgentNotificationManager.resolveEffectivePermissionGranted(true, 33, false));
        assertTrue("both enabled and granted on API 33 returns true",
                AgentNotificationManager.resolveEffectivePermissionGranted(true, 33, true));
        assertTrue("enabled on API 32 returns true",
                AgentNotificationManager.resolveEffectivePermissionGranted(true, 32, false));
    }

    private static void testRateLimitingAndActiveCapEviction() {
        AgentNotificationManager.resetRateLimiterForTests();
        try {
            long t0 = 100_000L;
            // Per-tag cooldown blocks immediate duplicate bursts
            assertTrue("first post for tag-a allowed",
                    AgentNotificationManager.tryAcquirePostSlot("tag-a", t0));
            assertFalse("rapid duplicate for tag-a blocked by cooldown",
                    AgentNotificationManager.tryAcquirePostSlot("tag-a", t0 + 500L));
            assertTrue("tag-a allowed again after cooldown",
                    AgentNotificationManager.tryAcquirePostSlot("tag-a", t0 + AgentNotificationManager.PER_TAG_COOLDOWN_MS));

            // Sliding-window cap blocks bursts exceeding RATE_LIMIT_MAX_PER_WINDOW
            AgentNotificationManager.resetRateLimiterForTests();
            for (int i = 0; i < AgentNotificationManager.RATE_LIMIT_MAX_PER_WINDOW; i++) {
                assertTrue("window slot " + i + " allowed",
                        AgentNotificationManager.tryAcquirePostSlot("burst-" + i, t0 + i * 10L));
            }
            assertFalse("exceeding sliding window blocked",
                    AgentNotificationManager.tryAcquirePostSlot("burst-overflow", t0 + 500L));
            assertTrue("allowed once sliding window expires",
                    AgentNotificationManager.tryAcquirePostSlot(
                            "burst-after", t0 + AgentNotificationManager.RATE_LIMIT_WINDOW_MS + 1L));
        } finally {
            AgentNotificationManager.resetRateLimiterForTests();
        }

        // Active notification cap selects oldest entries for eviction and ignores same-tag updates
        List<AgentNotificationManager.ActiveEntry> active = new ArrayList<>();
        for (int i = 0; i < AgentNotificationManager.MAX_ACTIVE_NOTIFICATIONS; i++) {
            String t = "agy_agent:conv-" + i;
            active.add(new AgentNotificationManager.ActiveEntry(t, 300000 + i, 1000L + i * 100L));
        }
        // Updating an already-active notification does not evict anything
        List<AgentNotificationManager.ActiveEntry> sameUpdate =
                AgentNotificationManager.selectEvictionsForCap(
                        active, "agy_agent:conv-5", 300005, AgentNotificationManager.MAX_ACTIVE_NOTIFICATIONS);
        assertEq("updating existing active tag evicts 0", 0, sameUpdate.size());

        // Adding a 25th distinct notification evicts the single oldest entry (conv-0)
        List<AgentNotificationManager.ActiveEntry> newEvict =
                AgentNotificationManager.selectEvictionsForCap(
                        active, "agy_agent:conv-new", 300999, AgentNotificationManager.MAX_ACTIVE_NOTIFICATIONS);
        assertEq("inserting at cap evicts 1 oldest", 1, newEvict.size());
        assertEq("oldest entry evicted first", "agy_agent:conv-0", newEvict.get(0).androidTag);

        // Over-cap list evicts oldest entries in chronological order
        active.add(new AgentNotificationManager.ActiveEntry("agy_agent:conv-extra", 300500, 500L));
        List<AgentNotificationManager.ActiveEntry> multiEvict =
                AgentNotificationManager.selectEvictionsForCap(
                        active, "agy_agent:conv-new2", 300998, AgentNotificationManager.MAX_ACTIVE_NOTIFICATIONS);
        assertEq("over-cap evicts 2 oldest", 2, multiEvict.size());
        assertEq("earliest postTimeMs evicted first", "agy_agent:conv-extra", multiEvict.get(0).androidTag);
        assertEq("second earliest evicted next", "agy_agent:conv-0", multiEvict.get(1).androidTag);
    }

    private static void testMainActivityPendingTtlAndVolatileFields() throws Exception {
        long t0 = 50_000L;
        assertFalse("fresh pending click not expired",
                MainActivity.isPendingNotificationExpired(t0, t0, 0));
        assertFalse("within TTL and below max attempts not expired",
                MainActivity.isPendingNotificationExpired(
                        t0, t0 + MainActivity.PENDING_NOTIFICATION_TTL_MS,
                        MainActivity.PENDING_NOTIFICATION_MAX_ATTEMPTS - 1));
        assertTrue("exceeding TTL expires pending click",
                MainActivity.isPendingNotificationExpired(
                        t0, t0 + MainActivity.PENDING_NOTIFICATION_TTL_MS + 1L, 0));
        assertTrue("reaching max attempts expires pending click",
                MainActivity.isPendingNotificationExpired(
                        t0, t0 + 100L, MainActivity.PENDING_NOTIFICATION_MAX_ATTEMPTS));
        assertTrue("zero capturedAt expires",
                MainActivity.isPendingNotificationExpired(0L, t0, 0));

        Field hostField = MainActivity.class.getDeclaredField("remoteSessionHost");
        assertTrue("MainActivity.remoteSessionHost is volatile",
                Modifier.isVolatile(hostField.getModifiers()));
        Field showingField = MainActivity.class.getDeclaredField("remoteDesktopShowing");
        assertTrue("MainActivity.remoteDesktopShowing is volatile",
                Modifier.isVolatile(showingField.getModifiers()));
    }

    public static void main(String[] args) throws Exception {
        testChannelConstantsAndIsolation();
        testNotificationIdRangeAndDeterminism();
        testSanitizationBoundsAndControlChars();
        testPayloadBuilding();
        testNullContextSafety();
        testAndroidBridgeNotificationContracts();
        testPrivacyTrampolineAndAntiSpoofing();
        testApi33PermissionStrategyAndNoOverride();
        testRateLimitingAndActiveCapEviction();
        testMainActivityPendingTtlAndVolatileFields();
        System.out.println("AgentNotificationManagerTest: ALL " + passed + " ASSERTIONS PASSED");
    }
}
