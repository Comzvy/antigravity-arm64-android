package com.agy.core;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.Settings;
import android.service.notification.StatusBarNotification;
import android.util.Log;

import java.nio.charset.Charset;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Posts, updates, and cancels native Android desktop-style notifications when an
 * AI agent finishes a task or requests user action.
 *
 * <p>Uses dedicated channels ({@link #CHANNEL_ID} for audible heads-up alerts and
 * {@link #SILENT_CHANNEL_ID} when in-app chimes or Voice Mode suppress OS audio),
 * distinct from the silent persistent {@link ForegroundNotification#CHANNEL_ID}.
 * Notification IDs are deterministically hashed per tag into a reserved range
 * ({@code 300000..399999}) under the {@code "agy_agent:"} tag namespace so multiple
 * conversations stack cleanly without colliding with foreground or gateway
 * notifications, and tapping any notification routes directly back to its
 * conversation in {@link com.agy.ui.MainActivity}.
 */
public final class AgentNotificationManager {

    private static final String TAG = "AgentNotification";

    public static final String CHANNEL_ID = "agent_alerts_channel";
    public static final String SILENT_CHANNEL_ID = "agent_alerts_silent_channel";
    static final int CHANNEL_IMPORTANCE = NotificationManager.IMPORTANCE_HIGH;
    static final int SILENT_CHANNEL_IMPORTANCE = NotificationManager.IMPORTANCE_DEFAULT;
    static final int LOCKSCREEN_VISIBILITY = Notification.VISIBILITY_PRIVATE;

    public static final String NOTIFICATION_TAG_PREFIX = "agy_agent:";
    public static final int NOTIFICATION_ID_BASE = 300000;
    public static final int NOTIFICATION_ID_SPAN = 100000;

    public static final String PERMISSION_POST_NOTIFICATIONS =
            "android.permission.POST_NOTIFICATIONS";

    public static final String ACTION_OPEN_AGENT_NOTIFICATION =
            com.agy.BuildConfig.APPLICATION_ID + ".action.OPEN_AGENT_NOTIFICATION";
    public static final String EXTRA_AGENT_CASCADE_ID =
            "com.agy.extra.AGENT_CASCADE_ID";
    public static final String EXTRA_AGENT_NOTIFICATION_TAG =
            "com.agy.extra.AGENT_NOTIFICATION_TAG";
    public static final String EXTRA_AGENT_NOTIFICATION_AUTH_TOKEN =
            "com.agy.extra.AGENT_NOTIFICATION_AUTH_TOKEN";

    static final String TAP_URI_SCHEME = "agy-notif";
    static final Class<?> TAP_TARGET_ACTIVITY = AgentNotificationTrampolineActivity.class;

    static final int RATE_LIMIT_MAX_PER_WINDOW = 12;
    static final long RATE_LIMIT_WINDOW_MS = 10_000L;
    static final long PER_TAG_COOLDOWN_MS = 1_500L;
    static final int MAX_ACTIVE_NOTIFICATIONS = 24;
    private static final int MAX_TRACKED_TAGS = 256;

    public static final int MAX_TITLE_CHARS = 120;
    public static final int MAX_BODY_CHARS = 500;
    public static final int MAX_TAG_CHARS = 160;
    public static final int MAX_CASCADE_ID_CHARS = 128;

    private static final String DEFAULT_TITLE = "Antigravity";
    private static final String DEFAULT_TAG = "agent";
    private static final Charset UTF_8 = Charset.forName("UTF-8");

    private static final String NOTIFICATION_INTENT_TOKEN = createNotificationIntentToken();
    private static final Object RATE_LIMIT_LOCK = new Object();
    private static final ArrayDeque<Long> RECENT_POST_TIMES_MS = new ArrayDeque<>();
    private static final Map<String, Long> LAST_POST_BY_TAG_MS = new HashMap<>();

    /** Strategy for requesting notification permission given runtime SDK and targetSdkVersion. */
    public enum PermissionRequestStrategy {
        ALREADY_GRANTED,
        RUNTIME_PROMPT,
        OPEN_APP_SETTINGS,
        UNAVAILABLE
    }

    /** Lightweight record for pure-JVM active notification eviction tests. */
    static final class ActiveEntry {
        final String androidTag;
        final int id;
        final long postTimeMs;

        ActiveEntry(String androidTag, int id, long postTimeMs) {
            this.androidTag = androidTag;
            this.id = id;
            this.postTimeMs = postTimeMs;
        }
    }

    /** Immutable normalized payload produced by pure-Java sanitization for posting and unit tests. */
    static final class Payload {
        final String tag;
        final String androidTag;
        final int notificationId;
        final String title;
        final String body;
        final boolean silent;
        final String cascadeId;
        final String channelId;

        Payload(String tag, String androidTag, int notificationId, String title,
                String body, boolean silent, String cascadeId, String channelId) {
            this.tag = tag;
            this.androidTag = androidTag;
            this.notificationId = notificationId;
            this.title = title;
            this.body = body;
            this.silent = silent;
            this.cascadeId = cascadeId;
            this.channelId = channelId;
        }
    }

    private AgentNotificationManager() {
    }

    /**
     * Returns {@code true} when notifications are enabled for the app and, on
     * Android 13+ (API 33+), {@code POST_NOTIFICATIONS} is granted.
     * Never throws {@link SecurityException}.
     */
    public static boolean hasNotificationPermission(Context context) {
        if (context == null) {
            return false;
        }
        try {
            Context appCtx = context.getApplicationContext();
            if (appCtx == null) {
                appCtx = context;
            }
            NotificationManager manager =
                    (NotificationManager) appCtx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager == null) {
                return false;
            }
            boolean notificationsEnabled = manager.areNotificationsEnabled();
            boolean postNotifGranted = true;
            if (Build.VERSION.SDK_INT >= 33 /* Android 13 / TIRAMISU */) {
                int granted = appCtx.checkSelfPermission(PERMISSION_POST_NOTIFICATIONS);
                postNotifGranted = (granted == PackageManager.PERMISSION_GRANTED);
            }
            return resolveEffectivePermissionGranted(
                    notificationsEnabled, Build.VERSION.SDK_INT, postNotifGranted);
        } catch (Throwable t) {
            safeLogWarn("hasNotificationPermission check failed: " + t.getMessage());
            return false;
        }
    }

    /**
     * Pure-Java permission evaluation: {@code areNotificationsEnabled == false} ALWAYS
     * returns {@code false} and is never overridden by {@code POST_NOTIFICATIONS} grant state.
     */
    public static boolean resolveEffectivePermissionGranted(
            boolean areNotificationsEnabled, int sdkInt, boolean postNotificationsGranted) {
        if (!areNotificationsEnabled) {
            return false;
        }
        if (sdkInt >= 33 /* Android 13 / TIRAMISU */) {
            return postNotificationsGranted;
        }
        return true;
    }

    /**
     * Determines how to request notification permission. On API 33+ with
     * {@code targetSdkVersion < 33} (e.g. targetSdk 28 for W^X), programmatic
     * {@code requestPermissions(POST_NOTIFICATIONS)} is silently auto-denied by Android,
     * so we direct the user to App Notification Settings after ensuring channels exist.
     */
    public static PermissionRequestStrategy resolvePermissionRequestStrategy(
            int sdkInt, int targetSdkVersion, boolean currentlyGranted) {
        if (currentlyGranted) {
            return PermissionRequestStrategy.ALREADY_GRANTED;
        }
        if (sdkInt >= 33 /* Android 13 / TIRAMISU */) {
            return targetSdkVersion >= 33
                    ? PermissionRequestStrategy.RUNTIME_PROMPT
                    : PermissionRequestStrategy.OPEN_APP_SETTINGS;
        }
        if (sdkInt >= Build.VERSION_CODES.O) {
            return PermissionRequestStrategy.OPEN_APP_SETTINGS;
        }
        return PermissionRequestStrategy.UNAVAILABLE;
    }

    public static int resolveTargetSdkVersion(Context context) {
        if (context == null) {
            return 28;
        }
        try {
            Context appCtx = context.getApplicationContext();
            if (appCtx == null) {
                appCtx = context;
            }
            ApplicationInfo info = appCtx.getApplicationInfo();
            if (info != null && info.targetSdkVersion > 0) {
                return info.targetSdkVersion;
            }
        } catch (Throwable ignored) {
        }
        return 28;
    }

    public static Intent buildAppNotificationSettingsIntent(Context context) {
        String pkg = context != null ? context.getPackageName() : com.agy.BuildConfig.APPLICATION_ID;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent intent = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
            intent.putExtra(Settings.EXTRA_APP_PACKAGE, pkg);
            return intent;
        }
        return buildAppDetailsSettingsIntent(context);
    }

    public static Intent buildAppDetailsSettingsIntent(Context context) {
        String pkg = context != null ? context.getPackageName() : com.agy.BuildConfig.APPLICATION_ID;
        Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
        intent.setData(Uri.fromParts("package", pkg, null));
        return intent;
    }

    /** Per-process 256-bit random token used by {@link AgentNotificationTrampolineActivity}. */
    public static String getNotificationIntentToken() {
        return NOTIFICATION_INTENT_TOKEN;
    }

    /** Constant-time verification of the per-process notification trampoline token. */
    public static boolean matchesNotificationIntentToken(String candidate) {
        return matchesTokenConstantTime(NOTIFICATION_INTENT_TOKEN, candidate);
    }

    static boolean matchesTokenConstantTime(String expected, String candidate) {
        if (expected == null || expected.isEmpty() || candidate == null || candidate.isEmpty()) {
            return false;
        }
        try {
            return MessageDigest.isEqual(expected.getBytes(UTF_8), candidate.getBytes(UTF_8));
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Pure-Java gate verifying that an incoming notification click intent carries our
     * constant-time per-process trampoline token before MainActivity acts on it.
     */
    public static boolean isVerifiedNotificationIntent(
            String authToken, String action, String rawTag, String rawCascadeId) {
        boolean hasNotificationPayload = ACTION_OPEN_AGENT_NOTIFICATION.equals(action)
                || (rawCascadeId != null && !rawCascadeId.trim().isEmpty())
                || (rawTag != null && !rawTag.trim().isEmpty());
        if (!hasNotificationPayload) {
            return false;
        }
        return matchesNotificationIntentToken(authToken);
    }

    /**
     * Posts a native Android notification for an agent event (completion or
     * action required). Returns {@code true} if the notification was submitted.
     */
    public static boolean show(Context context, String tag, String title, String body,
                               boolean silent, String cascadeId) {
        if (context == null) {
            return false;
        }
        Context appCtx = context.getApplicationContext();
        if (appCtx == null) {
            appCtx = context;
        }
        if (!hasNotificationPermission(appCtx)) {
            return false;
        }
        try {
            NotificationManager manager =
                    (NotificationManager) appCtx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager == null) {
                return false;
            }
            ensureChannels(manager);
            Payload payload = buildPayload(tag, title, body, silent, cascadeId);
            if (!tryAcquirePostSlot(payload.tag, monotonicNowMs())) {
                safeLogWarn("Rate-limited agent notification for tag=" + payload.tag);
                return false;
            }
            enforceActiveNotificationCap(manager, payload);
            Notification notification = buildNotification(appCtx, payload);
            manager.notify(payload.androidTag, payload.notificationId, notification);
            return true;
        } catch (SecurityException se) {
            safeLogWarn("Notification permission rejected by system: " + se.getMessage());
            return false;
        } catch (Throwable t) {
            safeLogWarn("Failed to post agent notification: " + t.getMessage());
            return false;
        }
    }

    /** Cancels a specific agent notification previously posted with {@code tag}. */
    public static void cancel(Context context, String tag) {
        if (context == null || tag == null) {
            return;
        }
        String safeTag = sanitizeTagOrEmpty(tag);
        if (safeTag.isEmpty()) {
            return;
        }
        try {
            Context appCtx = context.getApplicationContext();
            if (appCtx == null) {
                appCtx = context;
            }
            NotificationManager manager =
                    (NotificationManager) appCtx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager != null) {
                manager.cancel(buildAndroidTag(safeTag), stableNotificationId(safeTag));
            }
        } catch (Throwable t) {
            Log.w(TAG, "Failed to cancel agent notification: " + t.getMessage());
        }
    }

    /**
     * Cancels all active agent notifications associated with {@code cascadeId},
     * including any posted before a WebView reload.
     */
    public static void cancelByCascadeId(Context context, String cascadeId) {
        if (context == null || cascadeId == null) {
            return;
        }
        String safeCascadeId = sanitizeCascadeId(cascadeId);
        if (safeCascadeId.isEmpty()) {
            return;
        }
        try {
            Context appCtx = context.getApplicationContext();
            if (appCtx == null) {
                appCtx = context;
            }
            NotificationManager manager =
                    (NotificationManager) appCtx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager == null) {
                return;
            }
            // Cancel direct fallback tag if posted with tag == cascadeId
            manager.cancel(buildAndroidTag(safeCascadeId), stableNotificationId(safeCascadeId));

            StatusBarNotification[] active = manager.getActiveNotifications();
            if (active == null) {
                return;
            }
            for (StatusBarNotification sbn : active) {
                if (sbn == null || !isAgentNotificationTag(sbn.getTag())) {
                    continue;
                }
                Notification n = sbn.getNotification();
                Bundle extras = n != null ? n.extras : null;
                String extraCascadeId = extras != null ? extras.getString(EXTRA_AGENT_CASCADE_ID) : null;
                if (safeCascadeId.equals(extraCascadeId)) {
                    manager.cancel(sbn.getTag(), sbn.getId());
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Failed to cancel notifications for conversation: " + t.getMessage());
        }
    }

    /** Ensures channels exist given a Context (safe no-op if context or manager is null). */
    public static void ensureChannelsForContext(Context context) {
        if (context == null) {
            return;
        }
        try {
            Context appCtx = context.getApplicationContext();
            if (appCtx == null) {
                appCtx = context;
            }
            NotificationManager manager =
                    (NotificationManager) appCtx.getSystemService(Context.NOTIFICATION_SERVICE);
            ensureChannels(manager);
        } catch (Throwable t) {
            safeLogWarn("ensureChannelsForContext failed: " + t.getMessage());
        }
    }

    /** Ensures both audible and silent agent notification channels exist on API 26+. */
    public static void ensureChannels(NotificationManager manager) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && manager != null) {
            NotificationChannel alerts = new NotificationChannel(
                    CHANNEL_ID, "Agent Notifications", CHANNEL_IMPORTANCE);
            alerts.setDescription("Alerts when an AI agent finishes a task or needs your attention");
            alerts.enableVibration(true);
            alerts.enableLights(true);
            alerts.setShowBadge(true);
            alerts.setLockscreenVisibility(LOCKSCREEN_VISIBILITY);
            manager.createNotificationChannel(alerts);

            NotificationChannel silent = new NotificationChannel(
                    SILENT_CHANNEL_ID, "Agent Notifications (Silent)", SILENT_CHANNEL_IMPORTANCE);
            silent.setDescription("Silent agent alerts while in-app sounds or Voice Mode are active");
            silent.setSound(null, null);
            silent.enableVibration(false);
            silent.enableLights(false);
            silent.setShowBadge(true);
            silent.setLockscreenVisibility(LOCKSCREEN_VISIBILITY);
            manager.createNotificationChannel(silent);
        }
    }

    static boolean tryAcquirePostSlot(String safeTag, long nowMs) {
        String key = (safeTag == null || safeTag.isEmpty()) ? DEFAULT_TAG : safeTag;
        synchronized (RATE_LIMIT_LOCK) {
            long cutoff = nowMs - RATE_LIMIT_WINDOW_MS;
            while (!RECENT_POST_TIMES_MS.isEmpty()) {
                long oldest = RECENT_POST_TIMES_MS.peekFirst();
                if (oldest <= cutoff || oldest > nowMs) {
                    RECENT_POST_TIMES_MS.pollFirst();
                } else {
                    break;
                }
            }
            Long lastTagPost = LAST_POST_BY_TAG_MS.get(key);
            if (lastTagPost != null && nowMs >= lastTagPost
                    && (nowMs - lastTagPost) < PER_TAG_COOLDOWN_MS) {
                return false;
            }
            if (RECENT_POST_TIMES_MS.size() >= RATE_LIMIT_MAX_PER_WINDOW) {
                return false;
            }
            RECENT_POST_TIMES_MS.addLast(nowMs);
            LAST_POST_BY_TAG_MS.put(key, nowMs);
            if (LAST_POST_BY_TAG_MS.size() > MAX_TRACKED_TAGS) {
                Iterator<Map.Entry<String, Long>> it = LAST_POST_BY_TAG_MS.entrySet().iterator();
                while (it.hasNext()) {
                    Map.Entry<String, Long> e = it.next();
                    if (!key.equals(e.getKey())
                            && (nowMs < e.getValue() || (nowMs - e.getValue()) >= PER_TAG_COOLDOWN_MS)) {
                        it.remove();
                    }
                }
            }
            return true;
        }
    }

    static void resetRateLimiterForTests() {
        synchronized (RATE_LIMIT_LOCK) {
            RECENT_POST_TIMES_MS.clear();
            LAST_POST_BY_TAG_MS.clear();
        }
    }

    static List<ActiveEntry> selectEvictionsForCap(
            List<ActiveEntry> activeAgentNotifs,
            String incomingAndroidTag,
            int incomingId,
            int maxActive) {
        if (activeAgentNotifs == null || activeAgentNotifs.isEmpty() || maxActive <= 0) {
            return Collections.emptyList();
        }
        List<ActiveEntry> others = new ArrayList<>();
        for (ActiveEntry entry : activeAgentNotifs) {
            if (entry == null || !isAgentNotificationTag(entry.androidTag)) {
                continue;
            }
            if (entry.id == incomingId && entry.androidTag.equals(incomingAndroidTag)) {
                continue;
            }
            others.add(entry);
        }
        if (others.size() < maxActive) {
            return Collections.emptyList();
        }
        Collections.sort(others, new Comparator<ActiveEntry>() {
            @Override
            public int compare(ActiveEntry a, ActiveEntry b) {
                return Long.compare(a.postTimeMs, b.postTimeMs);
            }
        });
        int evictCount = others.size() - maxActive + 1;
        return new ArrayList<>(others.subList(0, evictCount));
    }

    private static void enforceActiveNotificationCap(NotificationManager manager, Payload incoming) {
        if (manager == null || incoming == null) {
            return;
        }
        try {
            StatusBarNotification[] active = manager.getActiveNotifications();
            if (active == null || active.length == 0) {
                return;
            }
            List<ActiveEntry> entries = new ArrayList<>();
            for (StatusBarNotification sbn : active) {
                if (sbn != null && isAgentNotificationTag(sbn.getTag())) {
                    entries.add(new ActiveEntry(sbn.getTag(), sbn.getId(), sbn.getPostTime()));
                }
            }
            List<ActiveEntry> toEvict = selectEvictionsForCap(
                    entries, incoming.androidTag, incoming.notificationId, MAX_ACTIVE_NOTIFICATIONS);
            for (ActiveEntry evict : toEvict) {
                manager.cancel(evict.androidTag, evict.id);
            }
        } catch (Throwable t) {
            safeLogWarn("Failed enforcing active notification cap: " + t.getMessage());
        }
    }

    static String buildTapUriString(String safeTag) {
        String key = (safeTag == null || safeTag.isEmpty()) ? DEFAULT_TAG : safeTag;
        return TAP_URI_SCHEME + ":" + key;
    }

    private static long monotonicNowMs() {
        try {
            return SystemClock.elapsedRealtime();
        } catch (Throwable ignored) {
            return System.currentTimeMillis();
        }
    }

    private static String createNotificationIntentToken() {
        byte[] random = new byte[32];
        new SecureRandom().nextBytes(random);
        char[] hex = "0123456789abcdef".toCharArray();
        char[] encoded = new char[random.length * 2];
        for (int i = 0; i < random.length; i++) {
            int value = random[i] & 0xff;
            encoded[i * 2] = hex[value >>> 4];
            encoded[i * 2 + 1] = hex[value & 0x0f];
        }
        return new String(encoded);
    }

    private static void safeLogWarn(String message) {
        try {
            Log.w(TAG, message);
        } catch (Throwable ignored) {
            // Pure-JVM unit tests use android.jar stubs
        }
    }

    private static Notification buildNotification(Context appCtx, Payload payload) {
        // Resolve monochrome status bar icon dynamically via getIdentifier (without R.java)
        // so release (com.agy), dev (com.agy.dev), and pure-JVM unit tests all build cleanly.
        int icon = appCtx.getResources().getIdentifier(
                "ic_stat_antigravity", "drawable", appCtx.getPackageName());
        if (icon == 0) {
            icon = appCtx.getResources().getIdentifier(
                    "ic_notification", "drawable", appCtx.getPackageName());
        }
        if (icon == 0) {
            icon = android.R.drawable.stat_notify_chat;
        }

        Intent tapIntent = new Intent(appCtx, AgentNotificationTrampolineActivity.class);
        tapIntent.setAction(ACTION_OPEN_AGENT_NOTIFICATION);
        tapIntent.setData(Uri.fromParts(TAP_URI_SCHEME, payload.tag, null));
        tapIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        tapIntent.putExtra(EXTRA_AGENT_NOTIFICATION_TAG, payload.tag);
        if (!payload.cascadeId.isEmpty()) {
            tapIntent.putExtra(EXTRA_AGENT_CASCADE_ID, payload.cascadeId);
        }

        PendingIntent contentIntent = PendingIntent.getActivity(
                appCtx,
                payload.notificationId,
                tapIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(appCtx, payload.channelId)
                : new Notification.Builder(appCtx);

        builder.setContentTitle(payload.title)
                .setSmallIcon(icon)
                .setContentIntent(contentIntent)
                .setAutoCancel(true)
                .setShowWhen(true)
                .setWhen(System.currentTimeMillis())
                .setCategory(Notification.CATEGORY_STATUS)
                .setVisibility(LOCKSCREEN_VISIBILITY);

        if (!payload.body.isEmpty()) {
            builder.setContentText(payload.body);
            builder.setStyle(new Notification.BigTextStyle().bigText(payload.body));
        }

        Bundle extras = new Bundle();
        extras.putString(EXTRA_AGENT_NOTIFICATION_TAG, payload.tag);
        if (!payload.cascadeId.isEmpty()) {
            extras.putString(EXTRA_AGENT_CASCADE_ID, payload.cascadeId);
        }
        builder.addExtras(extras);

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            if (payload.silent) {
                builder.setPriority(Notification.PRIORITY_DEFAULT);
                builder.setDefaults(0);
                builder.setSound(null);
            } else {
                builder.setPriority(Notification.PRIORITY_HIGH);
                builder.setDefaults(Notification.DEFAULT_ALL);
            }
        }

        return builder.build();
    }

    /** Pure-Java payload builder used by {@link #show} and pure-JVM unit tests. */
    static Payload buildPayload(String rawTag, String rawTitle, String rawBody,
                                boolean silent, String rawCascadeId) {
        String safeCascadeId = sanitizeCascadeId(rawCascadeId);
        String safeTag = sanitizeTag(rawTag, safeCascadeId);
        String androidTag = buildAndroidTag(safeTag);
        int id = stableNotificationId(safeTag);
        String safeTitle = sanitizeTitle(rawTitle);
        String safeBody = sanitizeBody(rawBody);
        String channelId = resolveChannelId(silent);
        return new Payload(safeTag, androidTag, id, safeTitle, safeBody, silent, safeCascadeId, channelId);
    }

    static String resolveChannelId(boolean silent) {
        return silent ? SILENT_CHANNEL_ID : CHANNEL_ID;
    }

    static String buildAndroidTag(String safeTag) {
        return NOTIFICATION_TAG_PREFIX + safeTag;
    }

    static boolean isAgentNotificationTag(String androidTag) {
        return androidTag != null && androidTag.startsWith(NOTIFICATION_TAG_PREFIX);
    }

    /**
     * Deterministically hashes {@code key} into {@code [NOTIFICATION_ID_BASE,
     * NOTIFICATION_ID_BASE + NOTIFICATION_ID_SPAN)} using 32-bit FNV-1a.
     */
    public static int stableNotificationId(String key) {
        String input = (key == null || key.isEmpty()) ? DEFAULT_TAG : key;
        int hash = 0x811c9dc5;
        for (int i = 0; i < input.length(); i++) {
            hash ^= input.charAt(i);
            hash *= 0x01000193;
        }
        int positive = hash & 0x7fffffff;
        return NOTIFICATION_ID_BASE + (positive % NOTIFICATION_ID_SPAN);
    }

    /**
     * Sanitizes notification title: replaces control characters with spaces,
     * collapses whitespace, clamps to {@link #MAX_TITLE_CHARS}, and defaults
     * to {@code "Antigravity"} if blank.
     */
    public static String sanitizeTitle(String raw) {
        if (raw == null) {
            return DEFAULT_TITLE;
        }
        StringBuilder sb = new StringBuilder(Math.min(raw.length(), MAX_TITLE_CHARS));
        boolean lastWasSpace = true;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            boolean isCtrlOrWs = c <= 0x20 || c == 0x7f || (c >= 0x80 && c <= 0x9f);
            if (isCtrlOrWs) {
                if (!lastWasSpace) {
                    sb.append(' ');
                    lastWasSpace = true;
                }
            } else {
                sb.append(c);
                lastWasSpace = false;
            }
            if (sb.length() >= MAX_TITLE_CHARS) {
                break;
            }
        }
        String result = sb.toString().trim();
        return result.isEmpty() ? DEFAULT_TITLE : result;
    }

    /**
     * Sanitizes notification body: normalizes line endings, strips unsafe C0/C1
     * control characters (preserving newlines), trims, and clamps to
     * {@link #MAX_BODY_CHARS} with an ellipsis when truncated.
     */
    public static String sanitizeBody(String raw) {
        if (raw == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(Math.min(raw.length(), MAX_BODY_CHARS + 4));
        boolean prevCr = false;
        boolean truncated = false;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '\r') {
                prevCr = true;
                if (sb.length() < MAX_BODY_CHARS) {
                    sb.append('\n');
                } else {
                    truncated = true;
                    break;
                }
                continue;
            }
            if (c == '\n') {
                if (prevCr) {
                    prevCr = false;
                    continue;
                }
                if (sb.length() < MAX_BODY_CHARS) {
                    sb.append('\n');
                } else {
                    truncated = true;
                    break;
                }
                continue;
            }
            prevCr = false;
            if (c == '\t') {
                c = ' ';
            } else if (c < 0x20 || c == 0x7f || (c >= 0x80 && c <= 0x9f)) {
                continue;
            }
            if (sb.length() < MAX_BODY_CHARS) {
                sb.append(c);
            } else {
                truncated = true;
                break;
            }
        }
        String trimmed = sb.toString().trim();
        if (truncated && trimmed.length() >= 3) {
            int keep = Math.min(trimmed.length(), MAX_BODY_CHARS - 3);
            return trimmed.substring(0, keep).trim() + "...";
        }
        return trimmed;
    }

    /**
     * Sanitizes a notification tag, falling back to {@code fallbackCascadeId}
     * and finally {@code "agent"} when blank.
     */
    public static String sanitizeTag(String rawTag, String fallbackCascadeId) {
        String safe = sanitizeTagOrEmpty(rawTag);
        if (!safe.isEmpty()) {
            return safe;
        }
        String fallback = sanitizeTagOrEmpty(fallbackCascadeId);
        return fallback.isEmpty() ? DEFAULT_TAG : fallback;
    }

    private static String sanitizeTagOrEmpty(String raw) {
        if (raw == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(Math.min(raw.length(), MAX_TAG_CHARS));
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c <= 0x20 || c >= 0x7f) {
                continue;
            }
            sb.append(c);
            if (sb.length() >= MAX_TAG_CHARS) {
                break;
            }
        }
        return sb.toString();
    }

    /**
     * Validates and sanitizes a conversation {@code cascadeId} into a strict safe
     * identifier ({@code [a-zA-Z0-9._:-]}, up to {@link #MAX_CASCADE_ID_CHARS}
     * chars, rejecting {@code ..}). Returns {@code ""} if invalid or absent.
     */
    public static String sanitizeCascadeId(String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || trimmed.length() > MAX_CASCADE_ID_CHARS) {
            return "";
        }
        if (trimmed.contains("..")) {
            return "";
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9')
                    || c == '.' || c == '_' || c == '-' || c == ':';
            if (!ok) {
                return "";
            }
        }
        return trimmed;
    }
}
