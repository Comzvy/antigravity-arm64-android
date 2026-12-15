package com.agy.oauth;

import android.content.Context;

import com.agy.util.AtomicFileWriter;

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

    /** True when the core's unified-session companion flag file exists on disk. */
    public static boolean hasUnifiedSessionFlag(Context context) {
        return context != null && hasUnifiedSessionFlagInFilesDir(context.getFilesDir());
    }

    static boolean hasUnifiedSessionFlagInFilesDir(File filesDir) {
        if (filesDir == null) {
            return false;
        }
        File flag = tokenChild(filesDir, OAuthConstants.TOKEN_NAME_UNIFIED_SESSION);
        return flag != null && flag.isFile();
    }

    /**
     * Creates the empty companion session flag file required by the v2.40.0+ core
     * {@code slottedTokenStorage.active()} check before it will load the unified token.
     */
    public static boolean ensureUnifiedSessionFlag(Context context) {
        return context != null && ensureUnifiedSessionFlagInFilesDir(context.getFilesDir());
    }

    static boolean ensureUnifiedSessionFlagInFilesDir(File filesDir) {
        if (filesDir == null) {
            return false;
        }
        File flag = tokenChild(filesDir, OAuthConstants.TOKEN_NAME_UNIFIED_SESSION);
        if (flag == null) {
            return false;
        }
        try {
            if (flag.isFile()) {
                return true;
            }
            File parent = flag.getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs()) {
                return false;
            }
            AtomicFileWriter.writeText(flag, "");
            return flag.isFile();
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Writes the v2.40.0+ unified token JSON and marks the unified session active via
     * its {@code -unified-session} companion file. Without that flag file the core
     * treats the unified token as inactive and forces a fresh Google login on restart.
     */
    public static boolean writeUnifiedToken(Context context, String tokenJson) {
        return context != null && writeUnifiedTokenInFilesDir(context.getFilesDir(), tokenJson);
    }

    static boolean writeUnifiedTokenInFilesDir(File filesDir, String tokenJson) {
        if (filesDir == null || tokenJson == null || tokenJson.trim().isEmpty()) {
            return false;
        }
        File unified = tokenChild(filesDir, OAuthConstants.TOKEN_NAME_UNIFIED);
        if (unified == null) {
            return false;
        }
        try {
            File parent = unified.getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs()) {
                return false;
            }
            AtomicFileWriter.writeText(unified, tokenJson);
            byte[] expected = tokenJson.getBytes(StandardCharsets.UTF_8);
            if (!unified.isFile() || unified.length() != expected.length) {
                return false;
            }
            if (!ensureUnifiedSessionFlagInFilesDir(filesDir)) {
                unified.delete();
                return false;
            }
            return true;
        } catch (Exception e) {
            return false;
        }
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
        File valid = validTokenFileInFilesDir(filesDir);
        if (valid != null) {
            return valid;
        }
        File unified = tokenChild(filesDir, OAuthConstants.TOKEN_NAME_UNIFIED);
        if (unified != null && unified.isFile()) {
            return unified;
        }
        File legacy = tokenChild(filesDir, OAuthConstants.TOKEN_NAME);
        if (legacy != null && legacy.isFile()) {
            return legacy;
        }
        return unified;
    }

    /**
     * Returns the token file the core will actually consider active: the unified
     * token only when its {@code -unified-session} companion flag exists, otherwise
     * the legacy token file when valid. Returns {@code null} when no active token exists.
     */
    static File validTokenFileInFilesDir(File filesDir) {
        if (filesDir == null) {
            return null;
        }
        File unified = tokenChild(filesDir, OAuthConstants.TOKEN_NAME_UNIFIED);
        if (hasValidTokenFile(unified) && hasUnifiedSessionFlagInFilesDir(filesDir)) {
            return unified;
        }
        File legacy = tokenChild(filesDir, OAuthConstants.TOKEN_NAME);
        if (hasValidTokenFile(legacy)) {
            return legacy;
        }
        return null;
    }

    public static File activeTokenFile(Context context) {
        return context == null ? null : validTokenFileInFilesDir(context.getFilesDir());
    }

    static File activeTokenFileInFilesDir(File filesDir) {
        return validTokenFileInFilesDir(filesDir);
    }

    /**
     * True once the core has persisted a REAL token. The core first writes the
     * placeholder {@code {"token":null}} while the login is in flight and only
     * later overwrites it with the exchanged token, so a mere non-empty check
     * would report success too early and the UI would reload back to login.
     * Callers must poll this.
     *
     * <p>When the unified token file is valid, it only counts as active if the
     * core's {@code -unified-session} companion flag file is present too; otherwise
     * {@code slottedTokenStorage.active()} hides the unified token and the core
     * boots logged out.
     */
    public static boolean hasToken(Context context) {
        return context != null && hasTokenInFilesDir(context.getFilesDir());
    }

    static boolean hasTokenInFilesDir(File filesDir) {
        return validTokenFileInFilesDir(filesDir) != null;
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
