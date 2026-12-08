package com.agy.gateway.handlers;

import android.content.Context;
import android.util.Log;

import com.agy.core.CoreServerService;
import com.agy.core.WakeLockHolder;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Manages tagged adaptive WakeLock/WifiLock leases for long-running autonomous tasks.
 *
 * <p>All lease state is delegated cleanly to {@link WakeLockHolder} under a single monitor
 * lock so concurrent acquire/release/status/cleanup calls cannot race or leak orphaned
 * hardware locks.
 */
public final class PowerHandler {

    private static final String TAG = "PowerHandler";
    public static final int MAX_ACTIVE_TAGS = 64;
    public static final int MAX_TAG_LENGTH = 64;

    private final Context appContext;
    private final WakeLockHolder explicitHolder;
    private WakeLockHolder fallbackHolder;
    private final Set<String> activeTags = new LinkedHashSet<>();

    public PowerHandler(Context context) {
        this.appContext = context != null ? context.getApplicationContext() : null;
        this.explicitHolder = null;
    }

    /** Constructor for deterministic pure-JVM unit tests without an Android Context. */
    public PowerHandler(WakeLockHolder wakeLockHolder) {
        this.appContext = null;
        this.explicitHolder = wakeLockHolder;
    }

    public synchronized JSONObject handle(JSONObject payload) {
        JSONObject resp = new JSONObject();
        try {
            if (payload == null) {
                payload = new JSONObject();
            }
            String action = payload.isNull("action")
                    ? "acquire"
                    : payload.optString("action", "acquire").trim();
            if (!"acquire".equalsIgnoreCase(action)
                    && !"release".equalsIgnoreCase(action)
                    && !"status".equalsIgnoreCase(action)) {
                return errorResponse(400, "invalid action: " + action);
            }

            String rawTag = payload.isNull("tag")
                    ? "agy_task"
                    : payload.optString("tag", "agy_task");
            String tag = rawTag.trim();
            if (tag.isEmpty()) {
                tag = "agy_task";
            }
            if (tag.length() > MAX_TAG_LENGTH) {
                return errorResponse(400, "tag exceeds max length of " + MAX_TAG_LENGTH);
            }

            WakeLockHolder holder = resolveHolderLocked();
            if (holder == null) {
                return errorResponse(503, "WakeLockHolder unavailable");
            }

            cleanupUnheldLocked(holder);

            String leaseTag = leaseKey(tag);
            if ("release".equalsIgnoreCase(action)) {
                activeTags.remove(tag);
                holder.releaseLease(leaseTag);
                logDebug("Released wakelock lease: " + tag);
                resp.put("ok", true);
                resp.put("held", false);
                resp.put("tag", tag);
                return resp;
            }

            if ("status".equalsIgnoreCase(action)) {
                boolean held = holder.hasLease(leaseTag);
                if (!held) {
                    activeTags.remove(tag);
                }
                resp.put("ok", true);
                resp.put("held", held);
                resp.put("tag", tag);
                return resp;
            }

            if (!activeTags.contains(tag) && activeTags.size() >= MAX_ACTIVE_TAGS) {
                return errorResponse(400, "max active wakelock tags (" + MAX_ACTIVE_TAGS + ") reached");
            }

            long rawTimeoutMs = payload.optLong("timeout_ms", 0L);
            long effectiveTimeoutMs = WakeLockHolder.clampTimeout(rawTimeoutMs);

            holder.pulseLease(leaseTag, effectiveTimeoutMs);
            boolean held = holder.hasLease(leaseTag);
            if (held) {
                activeTags.add(tag);
            } else {
                activeTags.remove(tag);
            }
            logDebug("Acquired wakelock lease: " + tag + " timeout=" + effectiveTimeoutMs + "ms");

            resp.put("ok", true);
            resp.put("held", held);
            resp.put("tag", tag);
            resp.put("timeout_ms", effectiveTimeoutMs);
        } catch (Exception e) {
            logWarn("wakelock error: " + e.getMessage());
            try {
                resp.put("ok", false);
                resp.put("error", e.getMessage());
            } catch (Exception ignored) {
            }
        }
        return resp;
    }

    public synchronized void cleanupUnheld() {
        WakeLockHolder holder = resolveHolderLocked();
        if (holder != null) {
            cleanupUnheldLocked(holder);
        } else {
            activeTags.clear();
        }
    }

    private void cleanupUnheldLocked(WakeLockHolder holder) {
        Iterator<String> it = activeTags.iterator();
        while (it.hasNext()) {
            String tag = it.next();
            if (!holder.hasLease(leaseKey(tag))) {
                it.remove();
            }
        }
    }

    public synchronized void releaseAll() {
        WakeLockHolder holder = resolveHolderLocked();
        if (holder != null) {
            for (String tag : new ArrayList<>(activeTags)) {
                try {
                    holder.releaseLease(leaseKey(tag));
                } catch (Exception ignored) {
                }
            }
        }
        activeTags.clear();
        if (fallbackHolder != null) {
            fallbackHolder.releaseAll();
        }
    }

    public synchronized int getActiveTagCount() {
        WakeLockHolder holder = resolveHolderLocked();
        if (holder != null) {
            cleanupUnheldLocked(holder);
        }
        return activeTags.size();
    }

    private WakeLockHolder resolveHolderLocked() {
        if (explicitHolder != null) {
            return explicitHolder;
        }
        WakeLockHolder serviceHolder = CoreServerService.getWakeLockHolder();
        if (serviceHolder != null) {
            return serviceHolder;
        }
        if (fallbackHolder == null) {
            fallbackHolder = new WakeLockHolder();
            if (appContext != null) {
                fallbackHolder.bind(appContext);
            }
        }
        return fallbackHolder;
    }

    private static String leaseKey(String tag) {
        return WakeLockHolder.LEASE_DAEMON_TASK + ":" + tag;
    }

    private static JSONObject errorResponse(int status, String error) {
        JSONObject resp = new JSONObject();
        try {
            resp.put("ok", false);
            resp.put("status", status);
            resp.put("error", error);
        } catch (Exception ignored) {
        }
        return resp;
    }

    private static void logDebug(String msg) {
        try {
            Log.d(TAG, msg);
        } catch (Throwable ignored) {
        }
    }

    private static void logWarn(String msg) {
        try {
            Log.w(TAG, msg);
        } catch (Throwable ignored) {
        }
    }
}
