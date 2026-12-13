package com.agy.oauth;

import android.content.Context;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;

/** Null-safe handle to the core's persisted OAuth token file. */
public final class OAuthTokenStore {

    /** Longest token snapshot we inspect; the real file is a small JSON blob. */
    private static final int MAX_SCAN = 8192;

    private OAuthTokenStore() {
    }

    public static File unifiedTokenFile(Context context) {
        return context == null ? null : tokenChild(context.getFilesDir(), OAuthConstants.TOKEN_NAME_UNIFIED);
    }

    public static File unifiedSessionFile(Context context) {
        return context == null ? null : tokenChild(context.getFilesDir(), OAuthConstants.TOKEN_NAME_UNIFIED_SESSION);
    }

    public static File legacyTokenFile(Context context) {
        return context == null ? null : tokenChild(context.getFilesDir(), OAuthConstants.TOKEN_NAME);
    }

    private static File tokenChild(File filesDir, String name) {
        return filesDir == null ? null : new File(new File(filesDir, OAuthConstants.TOKEN_DIR), name);
    }

    /**
     * Resolves the active OAuth token file, preferring the v2.40.0+ unified file
     * ({@code jetski-standalone-oauth-token-unified}) and falling back to the legacy
     * {@code jetski-standalone-oauth-token} when present.
     */
    public static File tokenFile(Context context) {
        return context == null ? null : resolveTokenFile(context.getFilesDir());
    }

    static File resolveTokenFile(File filesDir) {
        if (filesDir == null) {
            return null;
        }
        File unified = tokenChild(filesDir, OAuthConstants.TOKEN_NAME_UNIFIED);
        if (hasValidTokenFile(unified)) {
            return unified;
        }
        File legacy = tokenChild(filesDir, OAuthConstants.TOKEN_NAME);
        if (hasValidTokenFile(legacy)) {
            return legacy;
        }
        if (unified != null && unified.isFile()) {
            return unified;
        }
        if (legacy != null && legacy.isFile()) {
            return legacy;
        }
        return unified;
    }

    /**
     * True once the core has persisted a REAL token. The core first writes the
     * placeholder {@code {"token":null}} while the login is in flight and only
     * later overwrites it with the exchanged token, so a mere non-empty check
     * would report success too early and the UI would reload back to login.
     * Callers must poll this.
     */
    public static boolean hasToken(Context context) {
        return context != null && hasTokenInFilesDir(context.getFilesDir());
    }

    static boolean hasTokenInFilesDir(File filesDir) {
        if (filesDir == null) {
            return false;
        }
        return hasValidTokenFile(tokenChild(filesDir, OAuthConstants.TOKEN_NAME_UNIFIED))
                || hasValidTokenFile(tokenChild(filesDir, OAuthConstants.TOKEN_NAME));
    }

    /** Deletes both unified and legacy token files (and the unified session marker). */
    public static boolean deleteTokenFiles(Context context) {
        return context == null || deleteTokenFilesInFilesDir(context.getFilesDir());
    }

    static boolean deleteTokenFilesInFilesDir(File filesDir) {
        if (filesDir == null) {
            return true;
        }
        boolean allOk = true;
        for (String name : new String[]{
                OAuthConstants.TOKEN_NAME_UNIFIED,
                OAuthConstants.TOKEN_NAME,
                OAuthConstants.TOKEN_NAME_UNIFIED_SESSION
        }) {
            File f = tokenChild(filesDir, name);
            if (f != null && f.exists() && !f.delete()) {
                allOk = false;
            }
        }
        return allOk;
    }

    private static boolean hasValidTokenFile(File file) {
        if (file == null || !file.isFile() || file.length() == 0) {
            return false;
        }
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] buf = new byte[(int) Math.min(file.length(), MAX_SCAN)];
            int n = in.read(buf);
            if (n <= 0) {
                return false;
            }
            String text = new String(buf, 0, n, StandardCharsets.UTF_8);
            return !isNullOrBlankToken(text);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * True when {@code text} is missing a token or carries an explicit JSON
     * {@code null} for it (the core's not-logged-in placeholder).
     */
    private static boolean isNullOrBlankToken(String text) {
        if (text == null) {
            return true;
        }
        String t = text.trim();
        if (t.isEmpty()) {
            return true;
        }
        int at = t.indexOf("\"token\"");
        if (at < 0) {
            return false;
        }
        int colon = t.indexOf(':', at);
        if (colon < 0) {
            return false;
        }
        int i = colon + 1;
        while (i < t.length() && Character.isWhitespace(t.charAt(i))) {
            i++;
        }
        return t.startsWith("null", i);
    }
}
