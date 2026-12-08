package com.agy.gateway.handlers;

import com.agy.core.WakeLockHolder;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Pure-JVM unit tests for {@link PowerHandler}: action validation (400 on unknown action),
 * tag length & cardinality caps, timeout clamping via {@link WakeLockHolder#clampTimeout(long)},
 * and concurrency safety with zero leaked leases.
 */
public final class PowerHandlerTest {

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

    private static void testInvalidActionsAndTagLengthValidation() throws Exception {
        WakeLockHolder holder = new WakeLockHolder();
        try {
            PowerHandler handler = new PowerHandler(holder);

            // Unknown actions MUST be rejected with 400 and NEVER acquire a lease
            String[] badActions = {"unknown", "drop", "", "   ", "acquire_forever"};
            for (String bad : badActions) {
                JSONObject req = new JSONObject();
                req.put("action", bad);
                req.put("tag", "t1");
                JSONObject resp = handler.handle(req);
                assertFalse("bad action '" + bad + "' ok=false", resp.getBoolean("ok"));
                assertEq("bad action '" + bad + "' status=400", 400, resp.getInt("status"));
                assertFalse("bad action did not acquire lease", holder.isHeld());
            }

            // Oversized tag (> MAX_TAG_LENGTH) rejected with 400
            StringBuilder longTag = new StringBuilder();
            for (int i = 0; i < PowerHandler.MAX_TAG_LENGTH + 1; i++) {
                longTag.append('a');
            }
            JSONObject tooLongReq = new JSONObject();
            tooLongReq.put("action", "acquire");
            tooLongReq.put("tag", longTag.toString());
            JSONObject tooLongResp = handler.handle(tooLongReq);
            assertFalse("oversized tag rejected", tooLongResp.getBoolean("ok"));
            assertEq("oversized tag status=400", 400, tooLongResp.getInt("status"));
            assertFalse("oversized tag did not acquire lease", holder.isHeld());

            // Exact MAX_TAG_LENGTH succeeds
            String exactMaxTag = longTag.substring(0, PowerHandler.MAX_TAG_LENGTH);
            JSONObject exactReq = new JSONObject();
            exactReq.put("action", "acquire");
            exactReq.put("tag", exactMaxTag);
            exactReq.put("timeout_ms", 10L); // below MIN -> clamped to MIN_LEASE_TIMEOUT_MS
            JSONObject exactResp = handler.handle(exactReq);
            assertTrue("exact max tag length accepted", exactResp.getBoolean("ok"));
            assertTrue("exact max tag held", exactResp.getBoolean("held"));
            assertEq("tiny timeout clamped to MIN_LEASE_TIMEOUT_MS",
                    WakeLockHolder.MIN_LEASE_TIMEOUT_MS, exactResp.getLong("timeout_ms"));

            // Huge timeout clamped to MAX_LEASE_TIMEOUT_MS
            JSONObject hugeReq = new JSONObject();
            hugeReq.put("action", "acquire");
            hugeReq.put("tag", exactMaxTag);
            hugeReq.put("timeout_ms", 999_999_999L);
            JSONObject hugeResp = handler.handle(hugeReq);
            assertTrue("huge timeout accepted", hugeResp.getBoolean("ok"));
            assertEq("huge timeout clamped to MAX_LEASE_TIMEOUT_MS",
                    WakeLockHolder.MAX_LEASE_TIMEOUT_MS, hugeResp.getLong("timeout_ms"));

            // Status & release
            JSONObject statusResp = handler.handle(new JSONObject().put("action", "status").put("tag", exactMaxTag));
            assertTrue("status ok", statusResp.getBoolean("ok"));
            assertTrue("status held=true", statusResp.getBoolean("held"));

            JSONObject relResp = handler.handle(new JSONObject().put("action", "release").put("tag", exactMaxTag));
            assertTrue("release ok", relResp.getBoolean("ok"));
            assertFalse("release held=false", relResp.getBoolean("held"));
            assertFalse("holder released cleanly", holder.isHeld());
        } finally {
            holder.shutdown();
        }
    }

    private static void testTagCardinalityCap() throws Exception {
        WakeLockHolder holder = new WakeLockHolder();
        try {
            PowerHandler handler = new PowerHandler(holder);

            for (int i = 0; i < PowerHandler.MAX_ACTIVE_TAGS; i++) {
                JSONObject r = handler.handle(new JSONObject()
                        .put("action", "acquire")
                        .put("tag", "tag-" + i)
                        .put("timeout_ms", 60_000L));
                assertTrue("acquire tag-" + i + " ok", r.getBoolean("ok"));
                assertTrue("acquire tag-" + i + " held", r.getBoolean("held"));
            }
            assertEq("active tag count == MAX_ACTIVE_TAGS", PowerHandler.MAX_ACTIVE_TAGS, handler.getActiveTagCount());

            // Renewing an existing tag while at cap MUST succeed
            JSONObject renewResp = handler.handle(new JSONObject()
                    .put("action", "acquire")
                    .put("tag", "tag-0")
                    .put("timeout_ms", 60_000L));
            assertTrue("renew existing tag at cap succeeds", renewResp.getBoolean("ok"));

            // Adding a 65th distinct tag MUST be rejected with 400
            JSONObject overflowResp = handler.handle(new JSONObject()
                    .put("action", "acquire")
                    .put("tag", "tag-overflow")
                    .put("timeout_ms", 60_000L));
            assertFalse("65th tag rejected", overflowResp.getBoolean("ok"));
            assertEq("65th tag status=400", 400, overflowResp.getInt("status"));
            assertFalse("overflow tag not leased", holder.hasLease(WakeLockHolder.LEASE_DAEMON_TASK + ":tag-overflow"));

            // Releasing one tag frees a slot for a new tag
            handler.handle(new JSONObject().put("action", "release").put("tag", "tag-0"));
            JSONObject retryResp = handler.handle(new JSONObject()
                    .put("action", "acquire")
                    .put("tag", "tag-overflow")
                    .put("timeout_ms", 60_000L));
            assertTrue("new tag accepted after releasing 1 slot", retryResp.getBoolean("ok"));
            assertTrue("new tag held", retryResp.getBoolean("held"));

            handler.releaseAll();
            assertEq("0 active tags after releaseAll", 0, handler.getActiveTagCount());
            assertFalse("holder completely released after releaseAll", holder.isHeld());
        } finally {
            holder.shutdown();
        }
    }

    private static void testConcurrencySafety() throws Exception {
        WakeLockHolder holder = new WakeLockHolder();
        try {
            final PowerHandler handler = new PowerHandler(holder);
            final int threadCount = 8;
            final int iterations = 100;
            final CountDownLatch startGate = new CountDownLatch(1);
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            List<Thread> threads = new ArrayList<>();

            for (int t = 0; t < threadCount; t++) {
                final int tid = t;
                Thread worker = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            startGate.await(5, TimeUnit.SECONDS);
                            for (int i = 0; i < iterations; i++) {
                                String tag = "conc-" + ((tid + i) % 12);
                                handler.handle(new JSONObject()
                                        .put("action", "acquire")
                                        .put("tag", tag)
                                        .put("timeout_ms", 5_000L));
                                handler.handle(new JSONObject()
                                        .put("action", "status")
                                        .put("tag", tag));
                                if ((i & 3) == 0) {
                                    handler.cleanupUnheld();
                                }
                                handler.handle(new JSONObject()
                                        .put("action", "release")
                                        .put("tag", tag));
                            }
                        } catch (Throwable err) {
                            failure.compareAndSet(null, err);
                        }
                    }
                }, "PowerHandlerConc-" + tid);
                threads.add(worker);
                worker.start();
            }

            startGate.countDown();
            for (Thread worker : threads) {
                worker.join(10_000);
                assertFalse("worker finished", worker.isAlive());
            }
            if (failure.get() != null) {
                throw new AssertionError("Concurrent PowerHandler failure", failure.get());
            }
            handler.releaseAll();
            assertEq("0 active tags after concurrent stress + releaseAll", 0, handler.getActiveTagCount());
            assertEq("0 active leases in holder after releaseAll", 0, holder.getActiveLeaseCount());
            assertFalse("holder not held after releaseAll", holder.isHeld());
        } finally {
            holder.shutdown();
        }
    }

    public static void main(String[] args) throws Exception {
        testInvalidActionsAndTagLengthValidation();
        testTagCardinalityCap();
        testConcurrencySafety();
        System.out.println("PowerHandlerTest: ALL " + passed + " ASSERTIONS PASSED");
    }
}
