package com.agy.core;

import android.content.Context;
import android.net.wifi.WifiManager;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * Thread-safe, lease-based adaptive holder for Android's {@code PARTIAL_WAKE_LOCK}
 * and {@code WIFI_MODE_FULL_HIGH_PERF} lock.
 *
 * <p>Rather than holding CPU and high-performance Wi-Fi locks permanently while
 * the app is idle in the background, callers acquire bounded named leases
 * ({@link #acquireLease(String, long)} / {@link #pulseLease(String, long)}) for
 * active foreground usage, streaming/proxy requests, Voice Mode, Remote Desktop,
 * or autonomous daemon tasks, and release them as soon as work finishes. Every
 * lease carries a finite safety timeout so a leaked lease can never drain battery
 * indefinitely.
 */
public final class WakeLockHolder {

    private static final String TAG = "WakeLockHolder";

    public static final String LEASE_CORE_STARTUP = "core-startup";
    public static final String LEASE_FOREGROUND = "foreground";
    public static final String LEASE_AI_STREAM = "ai-stream";
    public static final String LEASE_TUNNEL_ACTIVITY = "tunnel-activity";
    public static final String LEASE_GATEWAY_REQUEST = "gateway-request";
    public static final String LEASE_DAEMON_TASK = "daemon-task";
    public static final String LEASE_VOICE = "voice";
    public static final String LEASE_VOICE_STT = "voice-stt";
    public static final String LEASE_VOICE_TTS = "voice-tts";
    public static final String LEASE_VOICE_TRANSCRIBE = "voice-transcribe";
    public static final String LEASE_REMOTE_DESKTOP = "remote-desktop";
    public static final String LEASE_SIDECAR_SSE = "sidecar-sse";

    public static final long MIN_LEASE_TIMEOUT_MS = 1_000L;
    public static final long DEFAULT_LEASE_TIMEOUT_MS = 10L * 60L * 1000L;
    public static final long MAX_LEASE_TIMEOUT_MS = 30L * 60L * 1000L;
    public static final long STARTUP_LEASE_TIMEOUT_MS = 90_000L;
    public static final long FOREGROUND_LEASE_TIMEOUT_MS = 15L * 60L * 1000L;
    public static final long STREAM_LEASE_TIMEOUT_MS = 10L * 60L * 1000L;
    public static final long TUNNEL_ACTIVITY_LEASE_TIMEOUT_MS = 90_000L;
    public static final long GATEWAY_REQUEST_LEASE_TIMEOUT_MS = 60_000L;
    public static final long VOICE_LEASE_TIMEOUT_MS = 5L * 60L * 1000L;
    public static final long REMOTE_DESKTOP_LEASE_TIMEOUT_MS = 15L * 60L * 1000L;

    private static final long EXPIRY_SWEEP_SLACK_MS = 50L;

    interface LockBackend {
        void acquire(long timeoutMs);
        void release();
        boolean isHeld();
    }

    interface Clock {
        long nowMs();
    }

    public interface BackgroundStreamingListener {
        void onStreamingBecameIdle();
    }

    private static final class LeaseEntry {
        int refCount;
        long expiresAtMs;

        LeaseEntry(int refCount, long expiresAtMs) {
            this.refCount = refCount;
            this.expiresAtMs = expiresAtMs;
        }
    }

    /**
     * Returns monotonic milliseconds via {@link SystemClock#elapsedRealtime()}, falling back
     * to {@link System#nanoTime()} for pure-JVM unit tests against {@code android.jar} stubs.
     */
    public static long monotonicNowMs() {
        try {
            return SystemClock.elapsedRealtime();
        } catch (Throwable ignored) {
            return System.nanoTime() / 1_000_000L;
        }
    }

    private static final Clock SYSTEM_CLOCK = new Clock() {
        @Override
        public long nowMs() {
            return monotonicNowMs();
        }
    };

    private final Clock clock;
    private final boolean autoScheduleExpiry;
    private final Map<String, LeaseEntry> leases = new HashMap<>();

    private LockBackend backend;
    private ScheduledExecutorService expiryExecutor;
    private ScheduledFuture<?> pendingExpiryTask;
    private long scheduledExpiryTargetMs = Long.MIN_VALUE;
    private long expiryScheduleSeq = 0L;
    private int scheduleCount = 0;
    private long acquiredUntilMs = Long.MIN_VALUE;
    private boolean streamingWasActive = false;
    private boolean shutdown = false;
    private volatile BackgroundStreamingListener streamingIdleListener;

    public WakeLockHolder() {
        this(null, SYSTEM_CLOCK, true);
    }

    /** Package-private constructor for deterministic pure-JVM unit tests. */
    WakeLockHolder(LockBackend backend, Clock clock, boolean autoScheduleExpiry) {
        this.backend = backend;
        this.clock = clock != null ? clock : SYSTEM_CLOCK;
        this.autoScheduleExpiry = autoScheduleExpiry;
    }

    public void setBackgroundStreamingListener(BackgroundStreamingListener listener) {
        this.streamingIdleListener = listener;
    }

    /** Binds the Android PowerManager/WifiManager backend without acquiring locks immediately. */
    public synchronized void bind(Context context) {
        if (shutdown || context == null) {
            return;
        }
        if (backend == null) {
            backend = new AndroidLockBackend(context.getApplicationContext());
        }
        syncBackendLocked(clock.nowMs());
    }

    /**
     * Backwards-compatible helper: binds the Android context and acquires a bounded
     * startup lease instead of an unbounded permanent lock.
     */
    public void acquire(Context context) {
        bind(context);
        acquireLease(LEASE_CORE_STARTUP, STARTUP_LEASE_TIMEOUT_MS);
    }

    /** Acquires a reference-counted lease with {@link #DEFAULT_LEASE_TIMEOUT_MS}. */
    public void acquireLease(String tag) {
        acquireLease(tag, DEFAULT_LEASE_TIMEOUT_MS);
    }

    /**
     * Acquires a reference-counted lease for {@code tag} bounded by {@code timeoutMs}.
     * Concurrent acquires for the same tag increment its reference count and extend
     * its deadline; the underlying hardware locks stay held until all leases are
     * released or expire.
     */
    public void acquireLease(String tag, long timeoutMs) {
        String key = normalizeTag(tag);
        long clamped = clampTimeout(timeoutMs);
        boolean notifyStreamingIdle = false;
        synchronized (this) {
            if (shutdown) {
                return;
            }
            long now = clock.nowMs();
            pruneExpiredLocked(now);
            long deadline = now + clamped;
            LeaseEntry existing = leases.get(key);
            if (existing == null) {
                leases.put(key, new LeaseEntry(1, deadline));
            } else {
                existing.refCount++;
                if (deadline > existing.expiresAtMs) {
                    existing.expiresAtMs = deadline;
                }
            }
            syncBackendLocked(now);
            notifyStreamingIdle = updateStreamingStateLocked();
        }
        if (notifyStreamingIdle) {
            notifyStreamingIdle();
        }
    }

    /**
     * Renews (or creates) a single rolling activity lease for {@code tag} without
     * growing its reference count. Used for active tunnel traffic where idle silence
     * naturally expires the lease after {@code timeoutMs}.
     */
    public void pulseLease(String tag, long timeoutMs) {
        String key = normalizeTag(tag);
        long clamped = clampTimeout(timeoutMs);
        boolean notifyStreamingIdle = false;
        synchronized (this) {
            if (shutdown) {
                return;
            }
            long now = clock.nowMs();
            pruneExpiredLocked(now);
            long deadline = now + clamped;
            LeaseEntry existing = leases.get(key);
            if (existing == null) {
                leases.put(key, new LeaseEntry(1, deadline));
            } else {
                if (existing.refCount < 1) {
                    existing.refCount = 1;
                }
                if (deadline > existing.expiresAtMs) {
                    existing.expiresAtMs = deadline;
                }
            }
            syncBackendLocked(now);
            notifyStreamingIdle = updateStreamingStateLocked();
        }
        if (notifyStreamingIdle) {
            notifyStreamingIdle();
        }
    }

    /**
     * Releases one reference of the named lease. When no active leases remain,
     * both {@code PARTIAL_WAKE_LOCK} and {@code WIFI_MODE_FULL_HIGH_PERF} are
     * released immediately.
     */
    public void releaseLease(String tag) {
        String key = normalizeTag(tag);
        boolean notifyStreamingIdle = false;
        synchronized (this) {
            long now = clock.nowMs();
            pruneExpiredLocked(now);
            LeaseEntry existing = leases.get(key);
            if (existing != null) {
                existing.refCount--;
                if (existing.refCount <= 0) {
                    leases.remove(key);
                }
            }
            syncBackendLocked(now);
            notifyStreamingIdle = updateStreamingStateLocked();
        }
        if (notifyStreamingIdle) {
            notifyStreamingIdle();
        }
    }

    /** Forces immediate release of all active leases and hardware locks. */
    public void releaseAll() {
        boolean notifyStreamingIdle = false;
        synchronized (this) {
            leases.clear();
            cancelExpiryTaskLocked();
            releaseBackendLocked();
            notifyStreamingIdle = updateStreamingStateLocked();
        }
        if (notifyStreamingIdle) {
            notifyStreamingIdle();
        }
    }

    /** Backwards-compatible alias for {@link #releaseAll()}. */
    public void release() {
        releaseAll();
    }

    /** Releases all locks and shuts down the background expiry timer thread. */
    public void shutdown() {
        ScheduledExecutorService toShutdown;
        synchronized (this) {
            shutdown = true;
            leases.clear();
            streamingWasActive = false;
            cancelExpiryTaskLocked();
            releaseBackendLocked();
            toShutdown = expiryExecutor;
            expiryExecutor = null;
        }
        if (toShutdown != null) {
            try {
                toShutdown.shutdownNow();
            } catch (Throwable ignored) {
            }
        }
    }

    /** Removes any leases whose deadlines have passed and updates hardware locks. */
    public void pruneExpired() {
        boolean notifyStreamingIdle = false;
        synchronized (this) {
            long now = clock.nowMs();
            pruneExpiredLocked(now);
            syncBackendLocked(now);
            notifyStreamingIdle = updateStreamingStateLocked();
        }
        if (notifyStreamingIdle) {
            notifyStreamingIdle();
        }
    }

    public boolean isHeld() {
        boolean held;
        boolean notifyStreamingIdle;
        synchronized (this) {
            long now = clock.nowMs();
            pruneExpiredLocked(now);
            syncBackendLocked(now);
            notifyStreamingIdle = updateStreamingStateLocked();
            held = !leases.isEmpty() && (backend == null || backend.isHeld());
        }
        if (notifyStreamingIdle) {
            notifyStreamingIdle();
        }
        return held;
    }

    public int getActiveLeaseCount() {
        int total = 0;
        boolean notifyStreamingIdle;
        synchronized (this) {
            long now = clock.nowMs();
            pruneExpiredLocked(now);
            syncBackendLocked(now);
            notifyStreamingIdle = updateStreamingStateLocked();
            for (LeaseEntry entry : leases.values()) {
                total += entry.refCount;
            }
        }
        if (notifyStreamingIdle) {
            notifyStreamingIdle();
        }
        return total;
    }

    public int getActiveTagCount() {
        int count;
        boolean notifyStreamingIdle;
        synchronized (this) {
            long now = clock.nowMs();
            pruneExpiredLocked(now);
            syncBackendLocked(now);
            notifyStreamingIdle = updateStreamingStateLocked();
            count = leases.size();
        }
        if (notifyStreamingIdle) {
            notifyStreamingIdle();
        }
        return count;
    }

    public boolean hasLease(String tag) {
        String key = normalizeTag(tag);
        boolean present;
        boolean notifyStreamingIdle;
        synchronized (this) {
            long now = clock.nowMs();
            pruneExpiredLocked(now);
            syncBackendLocked(now);
            notifyStreamingIdle = updateStreamingStateLocked();
            present = leases.containsKey(key);
        }
        if (notifyStreamingIdle) {
            notifyStreamingIdle();
        }
        return present;
    }

    /** Returns true if any active non-foreground lease is currently held. */
    public boolean hasActiveBackgroundWork() {
        boolean active = false;
        boolean notifyStreamingIdle;
        synchronized (this) {
            long now = clock.nowMs();
            pruneExpiredLocked(now);
            syncBackendLocked(now);
            notifyStreamingIdle = updateStreamingStateLocked();
            for (String tag : leases.keySet()) {
                if (!LEASE_FOREGROUND.equals(tag)) {
                    active = true;
                    break;
                }
            }
        }
        if (notifyStreamingIdle) {
            notifyStreamingIdle();
        }
        return active;
    }

    /** Returns true if an active AI/proxy/sidecar stream lease is currently held. */
    public boolean hasActiveStreamingWork() {
        boolean active;
        boolean notifyStreamingIdle;
        synchronized (this) {
            long now = clock.nowMs();
            pruneExpiredLocked(now);
            syncBackendLocked(now);
            active = hasActiveStreamingLeaseLocked();
            notifyStreamingIdle = updateStreamingStateLocked();
        }
        if (notifyStreamingIdle) {
            notifyStreamingIdle();
        }
        return active;
    }

    private boolean updateStreamingStateLocked() {
        boolean nowActive = hasActiveStreamingLeaseLocked();
        boolean becameIdle = streamingWasActive && !nowActive;
        streamingWasActive = nowActive;
        return becameIdle;
    }

    private boolean hasActiveStreamingLeaseLocked() {
        return leases.containsKey(LEASE_AI_STREAM)
                || leases.containsKey(LEASE_TUNNEL_ACTIVITY)
                || leases.containsKey(LEASE_SIDECAR_SSE)
                || leases.containsKey(LEASE_GATEWAY_REQUEST);
    }

    private void pruneExpiredLocked(long now) {
        if (leases.isEmpty()) {
            return;
        }
        Iterator<Map.Entry<String, LeaseEntry>> it = leases.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, LeaseEntry> entry = it.next();
            LeaseEntry lease = entry.getValue();
            if (lease == null || lease.refCount <= 0 || lease.expiresAtMs <= now) {
                it.remove();
            }
        }
    }

    private void syncBackendLocked(long now) {
        if (leases.isEmpty()) {
            cancelExpiryTaskLocked();
            releaseBackendLocked();
            return;
        }

        long earliestExpiry = Long.MAX_VALUE;
        long latestExpiry = now;
        for (LeaseEntry entry : leases.values()) {
            if (entry.expiresAtMs < earliestExpiry) {
                earliestExpiry = entry.expiresAtMs;
            }
            if (entry.expiresAtMs > latestExpiry) {
                latestExpiry = entry.expiresAtMs;
            }
        }

        long maxRemainingMs = Math.max(MIN_LEASE_TIMEOUT_MS, latestExpiry - now);
        if (backend != null && (!backend.isHeld() || latestExpiry > acquiredUntilMs)) {
            backend.acquire(maxRemainingMs);
            acquiredUntilMs = latestExpiry;
        }

        if (autoScheduleExpiry && !shutdown) {
            if (pendingExpiryTask == null || pendingExpiryTask.isDone() || earliestExpiry != scheduledExpiryTargetMs) {
                long delayMs = Math.max(1L, earliestExpiry - now) + EXPIRY_SWEEP_SLACK_MS;
                scheduleExpiryLocked(delayMs, earliestExpiry);
            }
        }
    }

    private void releaseBackendLocked() {
        acquiredUntilMs = Long.MIN_VALUE;
        if (backend != null) {
            backend.release();
        }
    }

    private void scheduleExpiryLocked(long delayMs, long targetMs) {
        cancelExpiryTaskLocked();
        if (expiryExecutor == null) {
            expiryExecutor = Executors.newSingleThreadScheduledExecutor(new ThreadFactory() {
                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "AgyWakeLeaseExpiry");
                    t.setDaemon(true);
                    return t;
                }
            });
        }
        try {
            final long gen = ++expiryScheduleSeq;
            pendingExpiryTask = expiryExecutor.schedule(new Runnable() {
                @Override
                public void run() {
                    synchronized (WakeLockHolder.this) {
                        if (expiryScheduleSeq == gen) {
                            pendingExpiryTask = null;
                            scheduledExpiryTargetMs = Long.MIN_VALUE;
                        }
                    }
                    pruneExpired();
                }
            }, delayMs, TimeUnit.MILLISECONDS);
            scheduledExpiryTargetMs = targetMs;
            scheduleCount++;
        } catch (Throwable ignored) {
            scheduledExpiryTargetMs = Long.MIN_VALUE;
        }
    }

    synchronized int getScheduleCount() {
        return scheduleCount;
    }

    private void cancelExpiryTaskLocked() {
        expiryScheduleSeq++;
        scheduledExpiryTargetMs = Long.MIN_VALUE;
        if (pendingExpiryTask != null) {
            try {
                pendingExpiryTask.cancel(false);
            } catch (Throwable ignored) {
            }
            pendingExpiryTask = null;
        }
    }

    private void notifyStreamingIdle() {
        BackgroundStreamingListener listener = streamingIdleListener;
        if (listener != null) {
            try {
                listener.onStreamingBecameIdle();
            } catch (Throwable ignored) {
            }
        }
    }

    static String normalizeTag(String tag) {
        if (tag == null) {
            return "default";
        }
        String trimmed = tag.trim();
        return trimmed.isEmpty() ? "default" : trimmed;
    }

    public static long clampTimeout(long timeoutMs) {
        if (timeoutMs <= 0L) {
            return DEFAULT_LEASE_TIMEOUT_MS;
        }
        if (timeoutMs < MIN_LEASE_TIMEOUT_MS) {
            return MIN_LEASE_TIMEOUT_MS;
        }
        if (timeoutMs > MAX_LEASE_TIMEOUT_MS) {
            return MAX_LEASE_TIMEOUT_MS;
        }
        return timeoutMs;
    }

    private static final class AndroidLockBackend implements LockBackend {
        private final Context appContext;
        private PowerManager.WakeLock wakeLock;
        private WifiManager.WifiLock wifiLock;

        AndroidLockBackend(Context appContext) {
            this.appContext = appContext;
        }

        private void ensureLocks() {
            if (wakeLock == null) {
                try {
                    PowerManager pm = (PowerManager) appContext.getSystemService(Context.POWER_SERVICE);
                    if (pm != null) {
                        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "agy::core");
                        wakeLock.setReferenceCounted(false);
                    }
                } catch (Throwable e) {
                    logWarn("wakelock creation failed: " + e.getMessage());
                }
            }
            if (wifiLock == null) {
                try {
                    WifiManager wm = (WifiManager) appContext.getSystemService(Context.WIFI_SERVICE);
                    if (wm != null) {
                        // FULL_HIGH_PERF keeps the radio awake during active background work
                        // (deprecated on 34+ but still honored for targetSdk 28).
                        @SuppressWarnings("deprecation")
                        int wifiMode = WifiManager.WIFI_MODE_FULL_HIGH_PERF;
                        wifiLock = wm.createWifiLock(wifiMode, "agy::core-wifi");
                        wifiLock.setReferenceCounted(false);
                    }
                } catch (Throwable e) {
                    logWarn("wifilock creation failed: " + e.getMessage());
                }
            }
        }

        @Override
        public void acquire(long timeoutMs) {
            ensureLocks();
            long boundedMs = Math.max(MIN_LEASE_TIMEOUT_MS, Math.min(timeoutMs, MAX_LEASE_TIMEOUT_MS));
            if (wakeLock != null) {
                try {
                    // Always pass a finite timeout so the kernel guarantees release on leak.
                    wakeLock.acquire(boundedMs);
                } catch (Throwable e) {
                    logWarn("wakelock acquire failed: " + e.getMessage());
                }
            }
            if (wifiLock != null) {
                try {
                    if (!wifiLock.isHeld()) {
                        wifiLock.acquire();
                    }
                } catch (Throwable e) {
                    logWarn("wifilock acquire failed: " + e.getMessage());
                }
            }
        }

        @Override
        public void release() {
            if (wakeLock != null) {
                try {
                    if (wakeLock.isHeld()) {
                        wakeLock.release();
                    }
                } catch (Throwable e) {
                    logWarn("wakelock release failed: " + e.getMessage());
                }
            }
            if (wifiLock != null) {
                try {
                    if (wifiLock.isHeld()) {
                        wifiLock.release();
                    }
                } catch (Throwable e) {
                    logWarn("wifilock release failed: " + e.getMessage());
                }
            }
        }

        @Override
        public boolean isHeld() {
            if (wakeLock == null && wifiLock == null) {
                return false;
            }
            boolean cpuHeld = false;
            boolean wifiHeld = false;
            try {
                cpuHeld = wakeLock != null && wakeLock.isHeld();
            } catch (Throwable ignored) {
            }
            try {
                wifiHeld = wifiLock != null && wifiLock.isHeld();
            } catch (Throwable ignored) {
            }
            return (wakeLock == null || cpuHeld) && (wifiLock == null || wifiHeld);
        }

        private static void logWarn(String msg) {
            try {
                Log.w(TAG, msg);
            } catch (Throwable ignored) {
            }
        }
    }
}
