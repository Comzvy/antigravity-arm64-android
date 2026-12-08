package com.agy.gateway.handlers;

import android.content.Context;
import android.os.PowerManager;
import android.util.Log;

import com.agy.core.CoreServerService;
import com.agy.core.WakeLockHolder;

import org.json.JSONObject;

import java.util.concurrent.ConcurrentHashMap;

/**
 * Manages tagged Android Partial WakeLocks for long-running autonomous tasks.
 */
public final class PowerHandler {

    private static final String TAG = "PowerHandler";
    private final Context context;
    private final PowerManager powerManager;
    private final ConcurrentHashMap<String, PowerManager.WakeLock> locks = new ConcurrentHashMap<>();

    public PowerHandler(Context context) {
        this.context = context.getApplicationContext();
        this.powerManager = (PowerManager) this.context.getSystemService(Context.POWER_SERVICE);
    }

    public JSONObject handle(JSONObject payload) {
        JSONObject resp = new JSONObject();
        try {
            String action = payload.optString("action", "acquire");
            String tag = payload.optString("tag", "agy_task");
            long timeoutMs = payload.optLong("timeout_ms", 0);

            if (powerManager == null) {
                resp.put("ok", false);
                resp.put("error", "PowerManager unavailable");
                return resp;
            }

            cleanupUnheld();

            if ("release".equalsIgnoreCase(action)) {
                PowerManager.WakeLock lock = locks.remove(tag);
                if (lock != null && lock.isHeld()) {
                    lock.release();
                    Log.d(TAG, "Released wakelock: " + tag);
                }
                CoreServerService.releaseWakeLease(WakeLockHolder.LEASE_DAEMON_TASK + ":" + tag);
                resp.put("ok", true);
                resp.put("held", false);
                return resp;
            }

            if ("status".equalsIgnoreCase(action)) {
                PowerManager.WakeLock lock = locks.get(tag);
                boolean held = lock != null && lock.isHeld();
                if (lock != null && !held) {
                    locks.remove(tag, lock);
                }
                resp.put("ok", true);
                resp.put("held", held);
                resp.put("tag", tag);
                return resp;
            }

            long effectiveTimeoutMs = timeoutMs > 0
                    ? Math.min(timeoutMs, WakeLockHolder.MAX_LEASE_TIMEOUT_MS)
                    : WakeLockHolder.DEFAULT_LEASE_TIMEOUT_MS;

            // Acquire (always bounded with a safety timeout so a leaked daemon tag never drains forever)
            PowerManager.WakeLock lock = locks.compute(tag, (k, existing) -> {
                if (existing != null && existing.isHeld()) {
                    return existing;
                }
                PowerManager.WakeLock wl = powerManager.newWakeLock(
                        PowerManager.PARTIAL_WAKE_LOCK, "com.agy:wakelock:" + k);
                wl.setReferenceCounted(false);
                return wl;
            });

            lock.acquire(effectiveTimeoutMs);
            CoreServerService.pulseWakeLease(
                    WakeLockHolder.LEASE_DAEMON_TASK + ":" + tag, effectiveTimeoutMs);
            Log.d(TAG, "Acquired wakelock: " + tag + " timeout=" + effectiveTimeoutMs + "ms");

            boolean isHeld = lock.isHeld();
            if (!isHeld) {
                locks.remove(tag, lock);
            }

            resp.put("ok", true);
            resp.put("held", isHeld);
            resp.put("tag", tag);
        } catch (Exception e) {
            Log.w(TAG, "wakelock error: " + e.getMessage());
            try {
                resp.put("ok", false);
                resp.put("error", e.getMessage());
            } catch (Exception ignored) {}
        }
        return resp;
    }

    private void cleanupUnheld() {
        for (java.util.Iterator<java.util.Map.Entry<String, PowerManager.WakeLock>> it = locks.entrySet().iterator(); it.hasNext(); ) {
            java.util.Map.Entry<String, PowerManager.WakeLock> entry = it.next();
            PowerManager.WakeLock lock = entry.getValue();
            if (lock == null || !lock.isHeld()) {
                it.remove();
            }
        }
    }

    public void releaseAll() {
        for (String tag : locks.keySet()) {
            PowerManager.WakeLock lock = locks.remove(tag);
            if (lock != null && lock.isHeld()) {
                try {
                    lock.release();
                } catch (Exception ignored) {}
            }
            CoreServerService.releaseWakeLease(WakeLockHolder.LEASE_DAEMON_TASK + ":" + tag);
        }
        locks.clear();
    }
}
