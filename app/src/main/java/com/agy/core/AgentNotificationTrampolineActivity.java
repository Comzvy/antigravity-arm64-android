package com.agy.core;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.util.Log;

import com.agy.ui.MainActivity;

/**
 * Non-exported, translucent trampoline that receives agent notification taps,
 * attaches the per-process {@link AgentNotificationManager#EXTRA_AGENT_NOTIFICATION_AUTH_TOKEN},
 * and brings the active launcher activity ({@code LauncherDarkActivity} /
 * {@code LauncherLightActivity} / live {@link MainActivity}) to front without
 * spawning a duplicate {@link MainActivity} instance.
 *
 * <p>Because {@code android:exported="false"} is enforced by Android OS, third-party
 * apps cannot invoke this trampoline directly, while legitimate notification
 * {@link android.app.PendingIntent}s continue to work even across process restarts.
 */
public final class AgentNotificationTrampolineActivity extends Activity {

    private static final String TAG = "AgentNotifTrampoline";

    static final int FORWARD_FLAGS = Intent.FLAG_ACTIVITY_NEW_TASK
            | Intent.FLAG_ACTIVITY_SINGLE_TOP
            | Intent.FLAG_ACTIVITY_CLEAR_TOP
            | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            Intent forward = buildForwardIntent(this, getIntent());
            if (forward != null) {
                startActivity(forward);
            }
        } catch (Throwable t) {
            Log.w(TAG, "Failed forwarding agent notification tap: " + t.getMessage());
        } finally {
            finish();
            try {
                overridePendingTransition(0, 0);
            } catch (Throwable ignored) {
            }
        }
    }

    static Intent buildForwardIntent(Context context, Intent incoming) {
        if (context == null) {
            return null;
        }
        Intent forward = resolveTargetLaunchIntent(context);
        forward.setAction(AgentNotificationManager.ACTION_OPEN_AGENT_NOTIFICATION);
        forward.addFlags(FORWARD_FLAGS);

        String rawCascadeId = incoming != null
                ? incoming.getStringExtra(AgentNotificationManager.EXTRA_AGENT_CASCADE_ID)
                : null;
        String rawTag = incoming != null
                ? incoming.getStringExtra(AgentNotificationManager.EXTRA_AGENT_NOTIFICATION_TAG)
                : null;
        String safeCascadeId = AgentNotificationManager.sanitizeCascadeId(rawCascadeId);
        String safeTag = AgentNotificationManager.sanitizeTag(rawTag, safeCascadeId);

        forward.putExtra(AgentNotificationManager.EXTRA_AGENT_NOTIFICATION_TAG, safeTag);
        if (!safeCascadeId.isEmpty()) {
            forward.putExtra(AgentNotificationManager.EXTRA_AGENT_CASCADE_ID, safeCascadeId);
        }
        forward.putExtra(
                AgentNotificationManager.EXTRA_AGENT_NOTIFICATION_AUTH_TOKEN,
                AgentNotificationManager.getNotificationIntentToken());
        return forward;
    }

    static Intent resolveTargetLaunchIntent(Context context) {
        Class<?> liveClass = MainActivity.getActiveLauncherClass();
        if (liveClass != null) {
            return new Intent(context, liveClass);
        }
        try {
            PackageManager pm = context.getPackageManager();
            if (pm != null) {
                Intent launchIntent = pm.getLaunchIntentForPackage(context.getPackageName());
                if (launchIntent != null) {
                    ComponentName comp = launchIntent.getComponent();
                    if (comp != null) {
                        Intent explicit = new Intent();
                        explicit.setComponent(comp);
                        return explicit;
                    }
                    return new Intent(launchIntent);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "getLaunchIntentForPackage failed: " + t.getMessage());
        }
        return new Intent(context, MainActivity.class);
    }

    /** Pure-Java target resolver helper for unit tests without Android stubs. */
    static String resolveTargetActivityName(Class<?> liveActivityClass, String launcherComponentClassName) {
        if (liveActivityClass != null) {
            return liveActivityClass.getName();
        }
        if (launcherComponentClassName != null && !launcherComponentClassName.trim().isEmpty()) {
            return launcherComponentClassName.trim();
        }
        return MainActivity.class.getName();
    }
}
