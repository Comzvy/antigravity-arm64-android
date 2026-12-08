package com.agy.ui.webview;

import android.util.Log;
import android.webkit.WebView;

/**
 * WebView resume/pause/timer/memory lifecycle, kept out of the activity.
 *
 * <p>Pauses the WebView ({@link WebView#onPause()} + {@link WebView#pauseTimers()})
 * when the app moves to the background and is genuinely idle (no active Voice
 * Mode, AI/proxy streaming, Remote Desktop session, or pending runtime permission
 * prompt), and resumes cleanly ({@link WebView#resumeTimers()} +
 * {@link WebView#onResume()}) on return to the foreground.
 */
public final class WebViewLifecycle {

    private static final String TAG = "WebViewHost";

    private WebViewLifecycle() {
    }

    /**
     * Pure-Java decision predicate: returns {@code true} when it is safe to pause
     * WebView JS timers and rendering while the app is backgrounded.
     */
    public static boolean shouldPauseTimers(boolean hasActiveVoice,
                                            boolean hasActiveStream,
                                            boolean hasActiveRemoteDesktop,
                                            boolean hasPendingPermission) {
        return !hasActiveVoice
                && !hasActiveStream
                && !hasActiveRemoteDesktop
                && !hasPendingPermission;
    }

    /** Resume timers and WebView rendering and notify the page the host is back in front. */
    public static void resume(WebView webView) {
        if (webView == null) {
            return;
        }
        try {
            webView.resumeTimers();
            webView.onResume();
            webView.evaluateJavascript(
                    "(function(){ try { window.dispatchEvent(new CustomEvent('agy:host-resume')); } catch(e){} })();",
                    null);
        } catch (Exception e) {
            Log.w(TAG, "failed to resume webView", e);
        }
    }

    /** Resumes process-global WebView timers without calling {@code onResume()} on a hidden WebView. */
    public static void resumeTimersOnly(WebView webView) {
        if (webView == null) {
            return;
        }
        try {
            webView.resumeTimers();
        } catch (Exception e) {
            Log.w(TAG, "failed to resume webView timers", e);
        }
    }

    /**
     * Non-destructive pause notification (used on {@code onPause()} so transient
     * permission prompts or overlays never abort active getUserMedia/voice flows).
     */
    public static void pause(WebView webView) {
        pause(webView, false);
    }

    /**
     * Notifies the page of host pause, and when {@code pauseTimersAndView} is
     * {@code true}, suspends WebView rendering and JS timers to save background battery.
     */
    public static void pause(WebView webView, boolean pauseTimersAndView) {
        if (webView == null) {
            return;
        }
        try {
            webView.evaluateJavascript(
                    "(function(){ try { window.dispatchEvent(new CustomEvent('agy:host-pause')); } catch(e){} })();",
                    null);
        } catch (Exception e) {
            Log.w(TAG, "failed to notify webView pause", e);
        }
        if (pauseTimersAndView) {
            suspendIdle(webView);
        }
    }

    /**
     * Suspends WebView rendering and JS timers when backgrounded and idle
     * (without re-emitting {@code agy:host-pause}).
     */
    public static void suspendIdle(WebView webView) {
        if (webView == null) {
            return;
        }
        try {
            webView.onPause();
            webView.pauseTimers();
        } catch (Exception e) {
            Log.w(TAG, "failed to suspend idle webView", e);
        }
    }

    public static void freeMemory(WebView webView) {
        if (webView == null) {
            return;
        }
        try {
            webView.freeMemory();
        } catch (Exception e) {
            Log.w(TAG, "freeMemory failed", e);
        }
    }
}
