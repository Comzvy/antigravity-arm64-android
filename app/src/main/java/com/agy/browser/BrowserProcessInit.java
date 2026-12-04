package com.agy.browser;

import android.content.Context;
import android.os.Build;
import android.util.Log;
import android.webkit.WebView;

/**
 * Process-scoped initialization for the isolated :browser process.
 * Must run before any WebView instance is constructed so its data directory
 * is isolated from the main IDE WebView and CDP debugging is scoped strictly
 * to the :browser process.
 */
public final class BrowserProcessInit {

    private static final String TAG = "BrowserProcessInit";
    private static volatile boolean initialized = false;

    private BrowserProcessInit() {
    }

    public static synchronized void ensureInit(Context context) {
        if (initialized) {
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                WebView.setDataDirectorySuffix("agent_browser");
            } catch (Throwable t) {
                Log.w(TAG, "setDataDirectorySuffix skipped: " + t.getMessage());
            }
        }
        try {
            WebView.setWebContentsDebuggingEnabled(true);
        } catch (Throwable t) {
            Log.w(TAG, "setWebContentsDebuggingEnabled failed: " + t.getMessage());
        }
        initialized = true;
    }
}
