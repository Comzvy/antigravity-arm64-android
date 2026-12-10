package com.agy.core;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.service.notification.StatusBarNotification;
import android.util.Log;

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

    public static final int MAX_TITLE_CHARS = 120;
    public static final int MAX_BODY_CHARS = 500;
    public static final int MAX_TAG_CHARS = 160;
    public static final int MAX_CASCADE_ID_CHARS = 128;

    private static final String DEFAULT_TITLE = "Antigravity";
    private static final String DEFAULT_TAG = "agent";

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
            if (!manager.areNotificationsEnabled()) {
                return false;
            }
            if (Build.VERSION.SDK_INT >= 33 /* Android 13 / TIRAMISU */) {
                int granted = appCtx.checkSelfPermission(PERMISSION_POST_NOTIFICATIONS);
                return granted == PackageManager.PERMISSION_GRANTED;
            }
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "hasNotificationPermission check failed: " + t.getMessage());
            return false;
        }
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
            Notification notification = buildNotification(appCtx, payload);
            manager.notify(payload.androidTag, payload.notificationId, notification);
            return true;
        } catch (SecurityException se) {
            Log.w(TAG, "Notification permission rejected by system: " + se.getMessage());
            return false;
        } catch (Throwable t) {
            Log.w(TAG, "Failed to post agent notification: " + t.getMessage());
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

    /** Ensures both audible and silent agent notification channels exist on API 26+. */
    public static void ensureChannels(NotificationManager manager) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && manager != null) {
            NotificationChannel alerts = new NotificationChannel(
                    CHANNEL_ID, "Agent Notifications", CHANNEL_IMPORTANCE);
            alerts.setDescription("Alerts when an AI agent finishes a task or needs your attention");
            alerts.enableVibration(true);
            alerts.enableLights(true);
            alerts.setShowBadge(true);
            alerts.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
            manager.createNotificationChannel(alerts);

            NotificationChannel silent = new NotificationChannel(
                    SILENT_CHANNEL_ID, "Agent Notifications (Silent)", SILENT_CHANNEL_IMPORTANCE);
            silent.setDescription("Silent agent alerts while in-app sounds or Voice Mode are active");
            silent.setSound(null, null);
            silent.enableVibration(false);
            silent.enableLights(false);
            silent.setShowBadge(true);
            silent.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
            manager.createNotificationChannel(silent);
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

        Intent tapIntent = new Intent(appCtx, com.agy.ui.MainActivity.class);
        tapIntent.setAction(ACTION_OPEN_AGENT_NOTIFICATION);
        tapIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_SINGLE_TOP
                | Intent.FLAG_ACTIVITY_CLEAR_TOP);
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
                .setVisibility(Notification.VISIBILITY_PUBLIC);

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
