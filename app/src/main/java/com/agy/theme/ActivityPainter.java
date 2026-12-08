package com.agy.theme;

import android.app.Activity;
import android.graphics.drawable.ColorDrawable;
import android.os.Build;
import android.view.View;
import android.view.Window;
import android.view.WindowInsetsController;
import android.view.WindowManager;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Paints the activity window (status/navigation bar backgrounds and icon polarity)
 * across API 24-29 ({@code SYSTEM_UI_FLAG_LIGHT_*}) and API 30+
 * ({@link WindowInsetsController#APPEARANCE_LIGHT_STATUS_BARS}).
 */
public final class ActivityPainter {

    private static final AtomicInteger APPLY_SEQ = new AtomicInteger(0);

    private ActivityPainter() {
    }

    public static void apply(Activity activity, final boolean dark) {
        if (activity == null) {
            return;
        }
        int bg = dark ? ThemeColors.COLOR_DARK : ThemeColors.COLOR_LIGHT;
        final Window window = activity.getWindow();
        if (window == null) {
            return;
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
        window.setStatusBarColor(bg);
        window.setNavigationBarColor(bg);
        // Window background comes from a day/night resource (system-resolved);
        // override it so a forced in-app mode never flashes the other theme.
        window.setBackgroundDrawable(new ColorDrawable(bg));
        final View decorView = window.getDecorView();
        if (decorView == null) {
            return;
        }
        decorView.setBackgroundColor(bg);

        final int seq = APPLY_SEQ.incrementAndGet();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            boolean applied = Api30.applySystemBarsAppearance(window, dark);
            if (!applied) {
                // Early onCreate() before decor attachment can return a null controller;
                // apply legacy flags immediately and re-apply WindowInsetsController once attached.
                applyLegacySystemUiFlags(decorView, dark);
                decorView.post(new Runnable() {
                    @Override
                    public void run() {
                        if (APPLY_SEQ.get() == seq) {
                            Api30.applySystemBarsAppearance(window, dark);
                        }
                    }
                });
            }
        } else {
            applyLegacySystemUiFlags(decorView, dark);
        }
    }

    @SuppressWarnings("deprecation")
    private static void applyLegacySystemUiFlags(View decorView, boolean dark) {
        int current = decorView.getSystemUiVisibility();
        int updated = computeLegacySystemUiVisibility(current, dark, Build.VERSION.SDK_INT);
        if (updated != current) {
            decorView.setSystemUiVisibility(updated);
        }
    }

    /**
     * Pure-Java computation of legacy {@code View.SYSTEM_UI_FLAG_LIGHT_*} flags
     * for API 24-29 (and pre-attachment fallback).
     */
    @SuppressWarnings("deprecation")
    static int computeLegacySystemUiVisibility(int currentFlags, boolean dark, int sdkInt) {
        int flags = currentFlags;
        if (dark) {
            flags &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            if (sdkInt >= Build.VERSION_CODES.O) {
                flags &= ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            }
        } else {
            if (sdkInt >= Build.VERSION_CODES.M) {
                flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            }
            if (sdkInt >= Build.VERSION_CODES.O) {
                flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            }
        }
        return flags;
    }

    /**
     * Pure-Java computation of API 30+ {@code WindowInsetsController} appearance mask
     * ({@code APPEARANCE_LIGHT_STATUS_BARS | APPEARANCE_LIGHT_NAVIGATION_BARS} for light theme,
     * {@code 0} for dark theme).
     */
    static int computeInsetsAppearance(boolean dark) {
        return dark ? 0 : (WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
    }

    /** Isolated API 30+ helper so API 24-29 ART verification never resolves WindowInsetsController. */
    private static final class Api30 {
        private static final int LIGHT_BARS_MASK =
                WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;

        static boolean applySystemBarsAppearance(Window window, boolean dark) {
            try {
                WindowInsetsController controller = window.getInsetsController();
                if (controller == null) {
                    return false;
                }
                int appearance = computeInsetsAppearance(dark);
                controller.setSystemBarsAppearance(appearance, LIGHT_BARS_MASK);
                return true;
            } catch (Throwable ignored) {
                return false;
            }
        }
    }
}
