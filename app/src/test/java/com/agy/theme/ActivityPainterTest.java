package com.agy.theme;

import android.os.Build;
import android.view.View;
import android.view.WindowInsetsController;

/**
 * Pure-JVM unit tests for {@link ActivityPainter} status/navigation bar light/dark
 * icon polarity flags across API 24-29 and API 30+.
 */
public final class ActivityPainterTest {

    private static int passed = 0;

    private static void assertEq(String label, int expected, int actual) {
        if (expected != actual) {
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

    @SuppressWarnings("deprecation")
    private static void testLegacySystemUiFlags() {
        int unrelated = View.SYSTEM_UI_FLAG_LAYOUT_STABLE;

        // API 24 light theme: sets LIGHT_STATUS_BAR only (LIGHT_NAVIGATION_BAR is API 26+)
        int api24Light = ActivityPainter.computeLegacySystemUiVisibility(
                unrelated, false, Build.VERSION_CODES.N);
        assertTrue("API 24 light sets LIGHT_STATUS_BAR",
                (api24Light & View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR) != 0);
        assertEq("API 24 light does not set LIGHT_NAVIGATION_BAR",
                0, api24Light & View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        assertTrue("preserves unrelated flag", (api24Light & unrelated) != 0);

        // API 28 light theme: sets both LIGHT_STATUS_BAR and LIGHT_NAVIGATION_BAR
        int api28Light = ActivityPainter.computeLegacySystemUiVisibility(
                unrelated, false, Build.VERSION_CODES.P);
        assertTrue("API 28 light sets LIGHT_STATUS_BAR",
                (api28Light & View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR) != 0);
        assertTrue("API 28 light sets LIGHT_NAVIGATION_BAR",
                (api28Light & View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR) != 0);

        // API 28 dark theme: clears both light bar flags so icons render white
        int api28Dark = ActivityPainter.computeLegacySystemUiVisibility(
                api28Light, true, Build.VERSION_CODES.P);
        assertEq("API 28 dark clears LIGHT_STATUS_BAR",
                0, api28Dark & View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
        assertEq("API 28 dark clears LIGHT_NAVIGATION_BAR",
                0, api28Dark & View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        assertTrue("dark preserves unrelated flag", (api28Dark & unrelated) != 0);
    }

    private static void testApi30InsetsAppearance() {
        int expectedLight = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
        assertEq("API 30+ light sets light status & nav bar appearance",
                expectedLight, ActivityPainter.computeInsetsAppearance(false));
        assertEq("API 30+ dark clears light bar appearance (white icons)",
                0, ActivityPainter.computeInsetsAppearance(true));
    }

    public static void main(String[] args) {
        testLegacySystemUiFlags();
        testApi30InsetsAppearance();
        System.out.println("ActivityPainterTest: ALL " + passed + " ASSERTIONS PASSED");
    }
}
