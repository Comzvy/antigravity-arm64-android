package com.agy.core;

import android.app.NotificationManager;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Pure-JVM regression tests for {@link ForegroundNotification} channel migration,
 * non-silent importance configuration, null-safe channel creation, and
 * {@link CoreServerService#ensureNotificationVisible()} lifecycle guards.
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

    private static Object allocateWithoutConstructor(Class<?> cls) throws Exception {
        Class<?> unsafeCls = Class.forName("sun.misc.Unsafe");
        Field theUnsafe = unsafeCls.getDeclaredField("theUnsafe");
        theUnsafe.setAccessible(true);
        Object unsafe = theUnsafe.get(null);
        Method alloc = unsafeCls.getMethod("allocateInstance", Class.class);
        return alloc.invoke(unsafe, cls);
    }

    private static void testChannelMigrationAndImportance() throws Exception {
        assertEq("foreground notification id", 1001, ForegroundNotification.NOTIFICATION_ID);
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

        // ensureChannel(null) must be a safe no-op
        Method ensureChannel = ForegroundNotification.class.getDeclaredMethod(
                "ensureChannel", NotificationManager.class);
        ensureChannel.setAccessible(true);
        ensureChannel.invoke(null, new Object[]{null});
        passed++;
    }

    private static void testCoreServerEnsureNotificationVisibleGuards() throws Exception {
        // With no activeService, ensureNotificationVisible() is a safe no-op
        Field activeServiceField = CoreServerService.class.getDeclaredField("activeService");
        activeServiceField.setAccessible(true);
        Field destroyedField = CoreServerService.class.getDeclaredField("destroyed");
        destroyedField.setAccessible(true);
        Field stoppingField = CoreServerService.class.getDeclaredField("stoppingByUser");
        stoppingField.setAccessible(true);

        Object prevService = activeServiceField.get(null);
        try {
            activeServiceField.set(null, null);
            CoreServerService.ensureNotificationVisible();
            passed++;

            // Allocate CoreServerService with null mainHandler: if guards failed, it would NPE on mainHandler.post
            CoreServerService fakeSvc = (CoreServerService) allocateWithoutConstructor(CoreServerService.class);
            activeServiceField.set(null, fakeSvc);

            destroyedField.setBoolean(fakeSvc, true);
            stoppingField.setBoolean(fakeSvc, false);
            CoreServerService.ensureNotificationVisible();
            passed++;

            destroyedField.setBoolean(fakeSvc, false);
            stoppingField.setBoolean(fakeSvc, true);
            CoreServerService.ensureNotificationVisible();
            passed++;
        } finally {
            activeServiceField.set(null, prevService);
        }
    }

    public static void main(String[] args) throws Exception {
        testChannelMigrationAndImportance();
        testCoreServerEnsureNotificationVisibleGuards();
        System.out.println("ForegroundNotificationTest: " + passed + " assertions passed");
    }
}
