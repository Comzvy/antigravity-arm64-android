package com.agy.core;

import android.app.NotificationManager;

/**
 * Pure-JVM regression tests for {@link ForegroundNotification} channel migration
 * and non-silent importance configuration so Android SystemUI displays the
 * monochrome Antigravity status bar icon while active.
 */
public final class ForegroundNotificationTest {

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

    private static void testChannelMigrationAndImportance() {
        assertEq("migrated channel id", "core_status_channel", ForegroundNotification.CHANNEL_ID);
        assertEq("legacy channel id", "core_channel", ForegroundNotification.LEGACY_CHANNEL_ID);
        assertTrue("channel id changed from legacy silent channel",
                !ForegroundNotification.CHANNEL_ID.equals(ForegroundNotification.LEGACY_CHANNEL_ID));
        assertEq("channel importance is IMPORTANCE_DEFAULT",
                NotificationManager.IMPORTANCE_DEFAULT,
                ForegroundNotification.CHANNEL_IMPORTANCE);
        assertTrue("null service isNotificationPosted returns false safely",
                !ForegroundNotification.isNotificationPosted(null));
        ForegroundNotification.ensureVisible(null);
        passed++;
    }

    public static void main(String[] args) {
        testChannelMigrationAndImportance();
        System.out.println("ForegroundNotificationTest: " + passed + " assertions passed");
    }
}
