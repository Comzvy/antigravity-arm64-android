package com.agy.core;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Pure-JVM unit tests for {@link WakeLockHolder} reference-counted leasing,
 * rolling pulse leases, automatic safety timeout expiration, and shutdown cleanup.
 */
public final class WakeLockHolderTest {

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

    private static final class FakeBackend implements WakeLockHolder.LockBackend {
        boolean held = false;
        int acquireCalls = 0;
        int releaseCalls = 0;
        long lastTimeoutMs = 0L;

        @Override
        public void acquire(long timeoutMs) {
            held = true;
            acquireCalls++;
            lastTimeoutMs = timeoutMs;
        }

        @Override
        public void release() {
            if (held) {
                held = false;
                releaseCalls++;
            }
        }

        @Override
        public boolean isHeld() {
            return held;
        }
    }

    private static final class FakeClock implements WakeLockHolder.Clock {
        long now = 1_000_000L;

        @Override
        public long nowMs() {
            return now;
        }

        void advance(long deltaMs) {
            now += deltaMs;
        }
    }

    private static void testIdleByDefaultAndRefCountedLeases() {
        FakeBackend backend = new FakeBackend();
        FakeClock clock = new FakeClock();
        WakeLockHolder holder = new WakeLockHolder(backend, clock, false);
        final AtomicInteger streamIdleNotifications = new AtomicInteger(0);
        holder.setBackgroundStreamingListener(new WakeLockHolder.BackgroundStreamingListener() {
            @Override
            public void onStreamingBecameIdle() {
                streamIdleNotifications.incrementAndGet();
            }
        });

        // Never held when idle on startup
        assertFalse("idle initially", holder.isHeld());
        assertEq("0 active leases initially", 0, holder.getActiveLeaseCount());
        assertFalse("no background work initially", holder.hasActiveBackgroundWork());
        assertFalse("no streaming work initially", holder.hasActiveStreamingWork());

        // Overlapping same-tag acquires increment refCount and stay held until last release
        holder.acquireLease(WakeLockHolder.LEASE_AI_STREAM, 60_000L);
        assertTrue("held after 1st acquire", holder.isHeld());
        assertEq("backend acquired once", 1, backend.acquireCalls);
        assertEq("bounded timeout passed to backend", 60_000L, backend.lastTimeoutMs);
        assertTrue("background work active", holder.hasActiveBackgroundWork());
        assertTrue("streaming work active", holder.hasActiveStreamingWork());

        holder.acquireLease(WakeLockHolder.LEASE_AI_STREAM, 60_000L);
        assertEq("refCount == 2", 2, holder.getActiveLeaseCount());
        assertEq("single tag entry", 1, holder.getActiveTagCount());

        holder.releaseLease(WakeLockHolder.LEASE_AI_STREAM);
        assertTrue("still held while 2nd stream active", holder.isHeld());
        assertEq("refCount == 1", 1, holder.getActiveLeaseCount());
        assertEq("not idle yet", 0, streamIdleNotifications.get());

        holder.releaseLease(WakeLockHolder.LEASE_AI_STREAM);
        assertFalse("released when last stream ends", holder.isHeld());
        assertEq("backend released once", 1, backend.releaseCalls);
        assertEq("streaming idle listener fired", 1, streamIdleNotifications.get());
        assertFalse("streaming work false after release", holder.hasActiveStreamingWork());
    }

    private static void testForegroundVsBackgroundAndPulseLease() {
        FakeBackend backend = new FakeBackend();
        FakeClock clock = new FakeClock();
        WakeLockHolder holder = new WakeLockHolder(backend, clock, false);

        holder.pulseLease(WakeLockHolder.LEASE_FOREGROUND, 300_000L);
        holder.pulseLease(WakeLockHolder.LEASE_FOREGROUND, 300_000L);
        assertTrue("held in foreground", holder.isHeld());
        assertEq("pulseLease does not inflate refCount", 1, holder.getActiveLeaseCount());
        assertFalse("foreground alone is not background work", holder.hasActiveBackgroundWork());

        holder.pulseLease(WakeLockHolder.LEASE_TUNNEL_ACTIVITY, 20_000L);
        assertTrue("tunnel activity counts as background work", holder.hasActiveBackgroundWork());
        assertTrue("tunnel activity counts as streaming work", holder.hasActiveStreamingWork());

        // App moves to background: foreground released, tunnel activity still alive
        holder.releaseLease(WakeLockHolder.LEASE_FOREGROUND);
        assertTrue("still held for active tunnel", holder.isHeld());
        assertTrue("background work remains true", holder.hasActiveBackgroundWork());

        // Tunnel goes silent for 20s -> safety timeout expires and releases hardware lock!
        clock.advance(20_001L);
        holder.pruneExpired();
        assertFalse("released automatically after tunnel idle expiry", holder.isHeld());
        assertEq("0 active leases after expiry", 0, holder.getActiveLeaseCount());
        assertFalse("no background work after expiry", holder.hasActiveBackgroundWork());
    }

    private static void testSafetyTimeoutClampingAndLeakedLeaseExpiry() {
        assertEq("zero timeout -> default",
                WakeLockHolder.DEFAULT_LEASE_TIMEOUT_MS, WakeLockHolder.clampTimeout(0L));
        assertEq("negative timeout -> default",
                WakeLockHolder.DEFAULT_LEASE_TIMEOUT_MS, WakeLockHolder.clampTimeout(-500L));
        assertEq("tiny timeout -> min",
                WakeLockHolder.MIN_LEASE_TIMEOUT_MS, WakeLockHolder.clampTimeout(10L));
        assertEq("huge timeout -> max",
                WakeLockHolder.MAX_LEASE_TIMEOUT_MS, WakeLockHolder.clampTimeout(999_999_999L));

        FakeBackend backend = new FakeBackend();
        FakeClock clock = new FakeClock();
        WakeLockHolder holder = new WakeLockHolder(backend, clock, false);

        // Simulate a leaked lease that is never released explicitly
        holder.acquireLease("leaked-task", 5_000L);
        assertTrue("held before deadline", holder.isHeld());
        clock.advance(4_999L);
        assertTrue("still held 1ms before deadline", holder.isHeld());
        clock.advance(1L);
        assertFalse("expired at exact deadline without release", holder.isHeld());
        assertEq("backend released on expiry", 1, backend.releaseCalls);

        // Shutdown releases active locks and rejects subsequent acquires
        holder.acquireLease(WakeLockHolder.LEASE_VOICE, 30_000L);
        assertTrue("held before shutdown", holder.isHeld());
        holder.shutdown();
        assertFalse("released on shutdown", holder.isHeld());
        holder.acquireLease(WakeLockHolder.LEASE_AI_STREAM, 30_000L);
        assertFalse("acquire ignored after shutdown", holder.isHeld());
    }

    private static void testStreamingIdleCallbackAcrossAllMethods() {
        // Verify every pruning method fires onStreamingBecameIdle() exactly once when a
        // streaming lease expires before pendingExpiryTask runs.
        String[] triggers = {
                "isHeld",
                "getActiveLeaseCount",
                "getActiveTagCount",
                "hasLease",
                "hasActiveBackgroundWork",
                "hasActiveStreamingWork",
                "acquireLease",
                "pulseLease"
        };
        for (String trigger : triggers) {
            FakeBackend backend = new FakeBackend();
            FakeClock clock = new FakeClock();
            WakeLockHolder holder = new WakeLockHolder(backend, clock, false);
            final AtomicInteger idleCount = new AtomicInteger(0);
            holder.setBackgroundStreamingListener(new WakeLockHolder.BackgroundStreamingListener() {
                @Override
                public void onStreamingBecameIdle() {
                    idleCount.incrementAndGet();
                }
            });

            holder.pulseLease(WakeLockHolder.LEASE_TUNNEL_ACTIVITY, 10_000L);
            assertEq(trigger + ": streaming active initially", 0, idleCount.get());
            clock.advance(10_001L);

            if ("isHeld".equals(trigger)) {
                assertFalse("isHeld sees expiry", holder.isHeld());
            } else if ("getActiveLeaseCount".equals(trigger)) {
                assertEq("getActiveLeaseCount sees expiry", 0, holder.getActiveLeaseCount());
            } else if ("getActiveTagCount".equals(trigger)) {
                assertEq("getActiveTagCount sees expiry", 0, holder.getActiveTagCount());
            } else if ("hasLease".equals(trigger)) {
                assertFalse("hasLease sees expiry", holder.hasLease(WakeLockHolder.LEASE_TUNNEL_ACTIVITY));
            } else if ("hasActiveBackgroundWork".equals(trigger)) {
                assertFalse("hasActiveBackgroundWork sees expiry", holder.hasActiveBackgroundWork());
            } else if ("hasActiveStreamingWork".equals(trigger)) {
                assertFalse("hasActiveStreamingWork sees expiry", holder.hasActiveStreamingWork());
            } else if ("acquireLease".equals(trigger)) {
                holder.acquireLease(WakeLockHolder.LEASE_FOREGROUND, 30_000L);
            } else if ("pulseLease".equals(trigger)) {
                holder.pulseLease(WakeLockHolder.LEASE_FOREGROUND, 30_000L);
            }

            assertEq(trigger + ": onStreamingBecameIdle fired once", 1, idleCount.get());
            // Subsequent read calls must NOT double-fire the idle callback
            holder.isHeld();
            holder.hasActiveStreamingWork();
            holder.pruneExpired();
            assertEq(trigger + ": onStreamingBecameIdle not double-fired", 1, idleCount.get());
        }
    }

    private static void testMonotonicClockTunnelTimeoutAndUnconditionalRelease() {
        assertEq("TUNNEL_ACTIVITY_LEASE_TIMEOUT_MS raised to 90s",
                90_000L, WakeLockHolder.TUNNEL_ACTIVITY_LEASE_TIMEOUT_MS);

        long t1 = WakeLockHolder.monotonicNowMs();
        long t2 = WakeLockHolder.monotonicNowMs();
        assertTrue("monotonicNowMs is non-decreasing", t2 >= t1);

        // Verify unconditional backend.release() even if backend.isHeld() returns false
        // (e.g. CPU WakeLock timed out while WifiLock is still held).
        final AtomicInteger rawReleaseCalls = new AtomicInteger(0);
        WakeLockHolder.LockBackend splitBackend = new WakeLockHolder.LockBackend() {
            boolean cpuHeld = false;
            boolean wifiHeld = false;

            @Override
            public void acquire(long timeoutMs) {
                cpuHeld = true;
                wifiHeld = true;
            }

            @Override
            public void release() {
                rawReleaseCalls.incrementAndGet();
                cpuHeld = false;
                wifiHeld = false;
            }

            @Override
            public boolean isHeld() {
                // Simulates CPU wakeLock expired while wifiLock stayed held
                return cpuHeld && wifiHeld;
            }
        };
        FakeClock clock = new FakeClock();
        WakeLockHolder holder = new WakeLockHolder(splitBackend, clock, false);
        holder.acquireLease("split-test", 5_000L);
        // Force releaseAll when backend might report isHeld()==false
        holder.releaseAll();
        assertEq("backend.release called unconditionally", 1, rawReleaseCalls.get());

        // Verify expiry scheduler skips redundant rescheduling when earliestExpiry is unchanged
        FakeBackend schedBackend = new FakeBackend();
        WakeLockHolder autoHolder = new WakeLockHolder(schedBackend, clock, true);
        try {
            autoHolder.acquireLease("sched-a", 60_000L);
            int afterAcquire = autoHolder.getScheduleCount();
            assertEq("scheduled once on acquire", 1, afterAcquire);
            autoHolder.isHeld();
            autoHolder.getActiveLeaseCount();
            autoHolder.getActiveTagCount();
            autoHolder.hasActiveBackgroundWork();
            autoHolder.hasActiveStreamingWork();
            assertEq("read queries do not reschedule expiry task", afterAcquire, autoHolder.getScheduleCount());

            // Adding a shorter lease changes earliestExpiry -> reschedules once
            autoHolder.acquireLease("sched-b", 10_000L);
            assertEq("shorter lease triggers single reschedule", 2, autoHolder.getScheduleCount());
        } finally {
            autoHolder.shutdown();
        }
    }

    public static void main(String[] args) {
        testIdleByDefaultAndRefCountedLeases();
        testForegroundVsBackgroundAndPulseLease();
        testSafetyTimeoutClampingAndLeakedLeaseExpiry();
        testStreamingIdleCallbackAcrossAllMethods();
        testMonotonicClockTunnelTimeoutAndUnconditionalRelease();
        System.out.println("WakeLockHolderTest: ALL " + passed + " ASSERTIONS PASSED");
    }
}
