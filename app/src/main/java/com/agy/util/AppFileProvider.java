package com.agy.util;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.webkit.MimeTypeMap;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;

/**
 * Lightweight, zero-dependency ContentProvider for sharing files securely
 * with external applications via content:// URIs.
 */
public class AppFileProvider extends ContentProvider {

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        File file = getFileForUri(uri);
        if (!file.exists()) {
            throw new FileNotFoundException("File not found: " + file.getAbsolutePath());
        }
        // Read-only provider: this is an export channel for the app's own files, so write and
        // create modes ("w"/"wt"/"rw"/"rwt") are never honoured for a granted content:// URI.
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public String getType(Uri uri) {
        File file = getFileForUri(uri);
        if (file.isDirectory()) {
            return "vnd.android.document/directory";
        }
        String name = file.getName();
        String lower = name.toLowerCase(java.util.Locale.US);
        if (lower.endsWith(".apk")) {
            return "application/vnd.android.package-archive";
        }
        int lastDot = name.lastIndexOf('.');
        if (lastDot >= 0) {
            String extension = name.substring(lastDot + 1).toLowerCase(java.util.Locale.US);
            String mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension);
            if (mime != null) {
                return mime;
            }
        }
        String fallback = MimeTypes.getMimeType(name);
        return fallback != null ? fallback : "application/octet-stream";
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        File file = getFileForUri(uri);
        if (projection == null) {
            projection = new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
        }
        MatrixCursor cursor = new MatrixCursor(projection, 1);
        MatrixCursor.RowBuilder row = cursor.newRow();
        for (String col : projection) {
            if (OpenableColumns.DISPLAY_NAME.equals(col)) {
                row.add(file.getName());
            } else if (OpenableColumns.SIZE.equals(col)) {
                row.add(file.length());
            } else {
                row.add(null);
            }
        }
        return cursor;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }

    public static Uri getUriForFile(Context context, File file) {
        String authority = context.getPackageName() + ".fileprovider";
        return new Uri.Builder()
                .scheme("content")
                .authority(authority)
                .path(file.getAbsolutePath())
                .build();
    }

    private File getFileForUri(Uri uri) {
        String path = uri.getPath();
        if (path == null) {
            throw new IllegalArgumentException("Invalid URI: " + uri);
        }
        Context context = getContext();
        if (context == null) {
            throw new SecurityException("Provider context unavailable");
        }
        File filesDir = context.getFilesDir();
        File cacheDir = context.getCacheDir();
        File appDataDir = context.getApplicationInfo() != null && context.getApplicationInfo().dataDir != null
                ? new File(context.getApplicationInfo().dataDir) : null;
        File extStorage = Environment.getExternalStorageDirectory();
        File extFiles = context.getExternalFilesDir(null);
        File extCache = context.getExternalCacheDir();
        try {
            return resolveAllowedFile(path, filesDir, cacheDir, appDataDir, extStorage, extFiles, extCache);
        } catch (IOException e) {
            throw new IllegalArgumentException("Failed to resolve canonical path: " + path, e);
        }
    }

    static File resolveAllowedFile(String rawPath, File filesDir, File cacheDir, File appDataDir,
                                   File extStorage, File extFiles, File extCache) throws IOException {
        if (rawPath == null || rawPath.isEmpty()) {
            throw new IllegalArgumentException("Invalid file path");
        }
        String canonical = new File(rawPath).getCanonicalPath();
        File[] allowedDirs = new File[] {
                filesDir,
                cacheDir,
                appDataDir,
                extStorage,
                extFiles,
                extCache
        };

        boolean isAllowed = false;
        for (File dir : allowedDirs) {
            if (dir != null && isSameOrInside(dir, canonical)) {
                isAllowed = true;
                break;
            }
        }
        if (!isAllowed) {
            throw new SecurityException("Path traversal attempt or unauthorized path: " + canonical);
        }
        if (isSensitivePath(canonical, filesDir, appDataDir)) {
            throw new SecurityException("Access denied to sensitive internal path: " + canonical);
        }
        return new File(canonical);
    }

    /**
     * Denylist for sensitive internal app state that must never be exported via {@code content://}
     * URIs or opened externally, evaluated on canonical paths so {@code ..} and symlink bypasses
     * cannot evade it.
     */
    public static boolean isSensitivePath(String canonicalPath, File filesDir, File appDataDir) throws IOException {
        if (canonicalPath == null || canonicalPath.isEmpty()) {
            return true;
        }
        String canonical = new File(canonicalPath).getCanonicalPath();
        File effectiveDataDir = appDataDir;
        if (effectiveDataDir == null && filesDir != null) {
            effectiveDataDir = filesDir.getParentFile();
        }
        if (effectiveDataDir != null) {
            if (isSameOrInside(new File(effectiveDataDir, "shared_prefs"), canonical)) {
                return true;
            }
            if (isSameOrInside(effectiveDataDir, canonical)
                    && hasPathSegment(canonical, effectiveDataDir.getCanonicalPath(), "shared_prefs")) {
                return true;
            }
        }
        if (filesDir != null) {
            if (isSameOrInside(new File(filesDir, "shared_prefs"), canonical)
                    || isSameOrInside(new File(filesDir, ".gemini/agy-google-accounts.json"), canonical)
                    || isSameOrInside(new File(filesDir, ".gemini/jetski-standalone-oauth-token"), canonical)
                    || isSameOrInside(new File(filesDir, ".gemini/jetski-standalone-oauth-token-unified"), canonical)
                    || isSameOrInside(new File(filesDir, ".gemini/jetski-standalone-oauth-token-unified-session"), canonical)
                    || isSameOrInside(new File(filesDir, "logs/gateway.token"), canonical)
                    || isSameOrInside(new File(filesDir, "logs/agent_browser.state"), canonical)) {
                return true;
            }
            // MCP server definitions carry API keys in "env"/"headers", local_llm_config.json
            // stores the Hugging Face token, agy-backups holds archived app state, .bash_history
            // may contain secrets, and antigravity-app holds conversation/credential data.
            if (isSameOrInside(new File(filesDir, ".gemini/config/mcp_config.json"), canonical)
                    || isSameOrInside(new File(filesDir, ".gemini/config/local_llm_config.json"), canonical)
                    || isSameOrInside(new File(filesDir, ".gemini/antigravity-app"), canonical)
                    || isSameOrInside(new File(filesDir, "agy-backups"), canonical)
                    || isSameOrInside(new File(filesDir, ".bash_history"), canonical)) {
                return true;
            }
        }
        if (isInsideLogFile(canonical, filesDir) || isInsideLogFile(canonical, appDataDir)) {
            return true;
        }

        String baseName = new File(canonical).getName();
        return matchesSensitiveFileName(baseName, "agy-google-accounts.json")
                || matchesSensitiveFileName(baseName, "jetski-standalone-oauth-token")
                || matchesSensitiveFileName(baseName, "jetski-standalone-oauth-token-unified")
                || matchesSensitiveFileName(baseName, "jetski-standalone-oauth-token-unified-session")
                || matchesSensitiveFileName(baseName, "mcp_config.json")
                || matchesSensitiveFileName(baseName, "local_llm_config.json")
                || matchesSensitiveFileName(baseName, ".bash_history")
                || matchesSensitiveFileName(baseName, "gateway.token")
                || matchesSensitiveFileName(baseName, "agent_browser.state")
                || matchesSensitiveFileName(baseName, "DevToolsActivePort");
    }

    /**
     * True for {@code <root>/logs/*.log}: core/daemon logs contain account ids, tool output and
     * redacted-but-still-sensitive operational detail, so they are never exported.
     */
    private static boolean isInsideLogFile(String canonical, File root) throws IOException {
        if (root == null) {
            return false;
        }
        if (!isSameOrInside(new File(root, "logs"), canonical)) {
            return false;
        }
        String lower = canonical.toLowerCase(java.util.Locale.US);
        return lower.endsWith(".log");
    }

    private static boolean matchesSensitiveFileName(String baseName, String target) {
        return target.equals(baseName) || baseName.startsWith(target + ".");
    }

    private static boolean isSameOrInside(File root, String canonicalTarget) throws IOException {
        String allowedDir = root.getCanonicalPath();
        return canonicalTarget.equals(allowedDir)
                || canonicalTarget.startsWith(allowedDir + File.separator);
    }

    private static boolean hasPathSegment(String canonicalTarget, String canonicalRoot, String segment) {
        String rel = canonicalTarget.equals(canonicalRoot)
                ? ""
                : canonicalTarget.substring(canonicalRoot.length());
        String[] parts = rel.split(java.util.regex.Pattern.quote(File.separator));
        for (String part : parts) {
            if (segment.equals(part)) {
                return true;
            }
        }
        return false;
    }
}
