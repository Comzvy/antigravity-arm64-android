package com.agy.voice;

import android.speech.tts.TextToSpeech;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Pure-JVM unit tests for {@link VoiceBridge} lifecycle teardown idempotency,
 * exception-resilient resource cleanup, TTS init generation race guarding, and
 * transcript preview helpers.
 */
public final class VoiceBridgeTest {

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

    private static void testNullSafeIdempotentShutdown() {
        // Calling shutdownInternal repeatedly with no active recognizer or TTS must be safe and idempotent.
        VoiceBridge.appendSegment("hello");
        assertEq("preview before shutdown", "hello", VoiceBridge.buildCombinedPreview(""));

        int genBefore = VoiceBridge.getTtsGenerationForTest();
        VoiceBridge.shutdownInternal();
        assertEq("transcript cleared by shutdown", "", VoiceBridge.buildCombinedPreview(""));
        assertFalse("ttsReady false after shutdown", VoiceBridge.isTtsReadyForTest());
        assertTrue("ttsGeneration advanced on shutdown", VoiceBridge.getTtsGenerationForTest() > genBefore);

        // Second shutdown is a clean no-op without throwing.
        VoiceBridge.shutdownInternal();
        assertFalse("ttsReady still false after second shutdown", VoiceBridge.isTtsReadyForTest());
    }

    private static void testReleaseQuietlyRunsSecondEvenIfFirstThrows() {
        final AtomicInteger firstCalls = new AtomicInteger(0);
        final AtomicInteger secondCalls = new AtomicInteger(0);

        VoiceBridge.releaseQuietly(new Runnable() {
            @Override
            public void run() {
                firstCalls.incrementAndGet();
                throw new RuntimeException("simulated stop/cancel failure");
            }
        }, new Runnable() {
            @Override
            public void run() {
                secondCalls.incrementAndGet();
            }
        });

        assertEq("first called once", 1, firstCalls.get());
        assertEq("second still called after first threw", 1, secondCalls.get());

        // Second throwing must also be swallowed cleanly.
        VoiceBridge.releaseQuietly(null, new Runnable() {
            @Override
            public void run() {
                secondCalls.incrementAndGet();
                throw new RuntimeException("simulated destroy/shutdown failure");
            }
        });
        assertEq("second exception swallowed", 2, secondCalls.get());
    }

    private static void testStaleTtsInitIgnoredAfterShutdown() {
        VoiceBridge.seedPendingTtsForTest("queued speech", "en-US");
        int staleGen = VoiceBridge.getTtsGenerationForTest();

        // Activity destroys before TTS onInit fires.
        VoiceBridge.shutdownInternal();

        // Late onInit callback with the stale generation must be rejected and leave ttsReady=false.
        boolean accepted = VoiceBridge.onTtsInitResult(staleGen, TextToSpeech.SUCCESS, null);
        assertFalse("stale onInit after shutdown rejected", accepted);
        assertFalse("ttsReady remains false after stale onInit", VoiceBridge.isTtsReadyForTest());

        // Failed onInit with current generation cleans up and returns false.
        VoiceBridge.seedPendingTtsForTest("queued speech", "en-US");
        int failingGen = VoiceBridge.getTtsGenerationForTest();
        boolean failedOk = VoiceBridge.onTtsInitResult(failingGen, TextToSpeech.ERROR, null);
        assertFalse("ERROR onInit rejected", failedOk);
        assertFalse("ttsReady false after ERROR onInit", VoiceBridge.isTtsReadyForTest());
        assertTrue("generation incremented on ERROR cleanup", VoiceBridge.getTtsGenerationForTest() > failingGen);
    }

    private static void testTranscriptPreviewHelpers() {
        VoiceBridge.shutdownInternal();
        VoiceBridge.appendSegment("  first ");
        VoiceBridge.appendSegment("second");
        VoiceBridge.appendSegment("");
        VoiceBridge.appendSegment(null);
        assertEq("combined preview with partial", "first second third",
                VoiceBridge.buildCombinedPreview(" third "));
        assertEq("combined preview empty partial", "first second",
                VoiceBridge.buildCombinedPreview(""));
        VoiceBridge.shutdownInternal();
        assertEq("preview with only partial", "solo", VoiceBridge.buildCombinedPreview(" solo "));
    }

    private static void testTtsUtteranceLeaseReleaseAndStaleUtteranceGuard() {
        final AtomicInteger sttEnded = new AtomicInteger(0);
        final AtomicInteger ttsEnded = new AtomicInteger(0);
        VoiceBridge.VoiceLeaseCallbacks prev = VoiceBridge.setLeaseCallbacksForTest(
                new VoiceBridge.VoiceLeaseCallbacks() {
                    @Override
                    public void onSttEnded(com.agy.ui.MainActivity activity) {
                        sttEnded.incrementAndGet();
                    }

                    @Override
                    public void onTtsEnded() {
                        ttsEnded.incrementAndGet();
                    }
                });
        try {
            VoiceBridge.seedActiveUtteranceForTest("agy-tts-2");
            // Flushed earlier utterance callback must NOT clear newer utterance's lease
            assertFalse("stale utterance ignored", VoiceBridge.onTtsUtteranceFinished("agy-tts-1"));
            assertEq("ttsEnded not fired for stale utterance", 0, ttsEnded.get());

            // Matching utterance fires onTtsEnded once; duplicate callback is a no-op
            assertTrue("active utterance completes", VoiceBridge.onTtsUtteranceFinished("agy-tts-2"));
            assertEq("ttsEnded fired once", 1, ttsEnded.get());
            assertFalse("duplicate utterance callback ignored", VoiceBridge.onTtsUtteranceFinished("agy-tts-2"));
            assertEq("ttsEnded still 1", 1, ttsEnded.get());

            // shutdownInternal notifies both TTS and STT ended cleanly
            VoiceBridge.shutdownInternal();
            assertEq("shutdown notified ttsEnded", 2, ttsEnded.get());
            assertEq("shutdown notified sttEnded", 1, sttEnded.get());
        } finally {
            VoiceBridge.setLeaseCallbacksForTest(prev);
        }
    }

    public static void main(String[] args) {
        testNullSafeIdempotentShutdown();
        testReleaseQuietlyRunsSecondEvenIfFirstThrows();
        testStaleTtsInitIgnoredAfterShutdown();
        testTranscriptPreviewHelpers();
        testTtsUtteranceLeaseReleaseAndStaleUtteranceGuard();
        System.out.println("VoiceBridgeTest: ALL " + passed + " ASSERTIONS PASSED");
    }
}
