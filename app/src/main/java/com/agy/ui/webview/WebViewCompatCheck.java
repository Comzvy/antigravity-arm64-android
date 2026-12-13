package com.agy.ui.webview;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.webkit.WebView;
import android.widget.Toast;

/**
 * Version floor for the WebView engine that renders the bundled web UI.
 *
 * <p>The shipped bundle (assets/web, built from web/) is plain ES2022 + modern CSS
 * with <b>no polyfills</b>, so the engine has to provide the features itself:
 * <ul>
 *   <li>Chromium &gt;= 99 — CSS {@code @layer}</li>
 *   <li>Chromium &gt;= 111 — {@code oklch()} colour syntax</li>
 *   <li>Chromium &gt;= 119 — {@code Promise.withResolvers}, used by the
 *       PostMessageTransport unary path (throws {@code TypeError} below that)</li>
 * </ul>
 * {@link #REQUIRED_WEBVIEW_MAJOR} is therefore 119 and is the single place to
 * change when the bundle's floor moves.
 *
 * <p>This check never throws, never blocks and never stops the app: an older
 * engine is reported once to the user (a toast, remembered in
 * {@code SharedPreferences}) and on every launch in logcat.
 */
public final class WebViewCompatCheck {

    /** Single source of truth: minimum Chromium major the bundled web UI needs. */
    public static final int REQUIRED_WEBVIEW_MAJOR = 119;

    private static final String TAG = "WebViewCompatCheck";
    private static final String PREFS = "agy_prefs";
    private static final String KEY_FLOOR_WARNED = "webview_floor_warned";

    private WebViewCompatCheck() {
    }

    /** Detected WebView provider. */
    public static final class Detected {
        public final String packageName;
        public final String versionName;
        /** Chromium major, or {@code 0} when the version string could not be parsed. */
        public final int major;

        Detected(String packageName, String versionName, int major) {
            this.packageName = packageName;
            this.versionName = versionName;
            this.major = major;
        }

        @Override
        public String toString() {
            return packageName + " " + versionName;
        }
    }

    /**
     * Reads the current WebView provider version. {@link WebView#getCurrentWebViewPackage()}
     * only exists from API 26, so on API 24-25 this returns {@code null} (unknown) instead of
     * guessing. Returns {@code null} rather than throwing on any provider failure.
     */
    public static Detected detect() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return null;
        }
        try {
            PackageInfo info = WebView.getCurrentWebViewPackage();
            if (info == null) {
                return null;
            }
            String pkg = info.packageName == null ? "unknown" : info.packageName;
            String ver = info.versionName == null ? "" : info.versionName;
            return new Detected(pkg, ver, parseMajor(ver));
        } catch (Throwable t) {
            Log.w(TAG, "Could not read the WebView package version: " + t);
            return null;
        }
    }

    /** Parses the leading integer of a WebView version name ("119.0.6045.193" -&gt; 119). */
    public static int parseMajor(String versionName) {
        if (versionName == null) {
            return 0;
        }
        String s = versionName.trim();
        int end = 0;
        while (end < s.length() && Character.isDigit(s.charAt(end))) {
            end++;
        }
        if (end == 0) {
            return 0;
        }
        try {
            return Integer.parseInt(s.substring(0, end));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** True only for a known major below the floor; an unparseable version is not a verdict. */
    public static boolean isBelowFloor(int major) {
        return major > 0 && major < REQUIRED_WEBVIEW_MAJOR;
    }

    /** User-facing, single-line explanation; also used verbatim for the log line. */
    public static String buildWarning(String packageName, String versionName) {
        return "WebView " + (versionName == null || versionName.isEmpty() ? "?" : versionName)
                + " (" + (packageName == null ? "unknown" : packageName) + ") is older than the "
                + REQUIRED_WEBVIEW_MAJOR + " required by this app's UI; pages may render or fail "
                + "to load. Update Android System WebView or Chrome from the Play Store.";
    }

    /**
     * Logs the detected engine on every launch and, if it is below
     * {@link #REQUIRED_WEBVIEW_MAJOR}, shows the warning to the user once per install.
     *
     * @return true when the detected engine is below the floor.
     */
    public static boolean checkAndWarnOnce(Context context) {
        Detected d = detect();
        if (d == null) {
            Log.w(TAG, "WebView version unknown (needs API 26+ to query the provider);"
                    + " assuming the required floor of " + REQUIRED_WEBVIEW_MAJOR);
            return false;
        }
        if (!isBelowFloor(d.major)) {
            Log.i(TAG, "WebView " + d.versionName + " (" + d.packageName + ") meets floor "
                    + REQUIRED_WEBVIEW_MAJOR);
            return false;
        }
        String warning = buildWarning(d.packageName, d.versionName);
        Log.e(TAG, warning);
        showOnce(context, warning);
        return true;
    }

    private static void showOnce(Context context, final String message) {
        if (context == null) {
            return;
        }
        try {
            Context app = context.getApplicationContext() != null
                    ? context.getApplicationContext() : context;
            SharedPreferences prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            if (prefs.getBoolean(KEY_FLOOR_WARNED, false)) {
                return;
            }
            prefs.edit().putBoolean(KEY_FLOOR_WARNED, true).apply();
            final Context toastContext = app;
            new Handler(Looper.getMainLooper()).post(new Runnable() {
                @Override
                public void run() {
                    try {
                        Toast.makeText(toastContext, message, Toast.LENGTH_LONG).show();
                    } catch (Throwable t) {
                        Log.w(TAG, "Could not show the WebView version warning: " + t);
                    }
                }
            });
        } catch (Throwable t) {
            // A warning must never be the reason the UI fails to start.
            Log.w(TAG, "Could not record the WebView version warning: " + t);
        }
    }
}
