package com.agy.ui.webview;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.util.Log;
import android.webkit.WebResourceResponse;

import com.agy.BuildConfig;
import com.agy.util.MimeTypes;
import com.agy.util.TrustedCoreOrigin;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Serves extracted web assets from {@code filesDir/web} for trusted loopback
 * requests via {@link android.webkit.WebViewClient#shouldInterceptRequest},
 * bypassing the core for static files while leaving RPC/streaming endpoints
 * untouched.
 *
 * <p>Scope note: responses synthesized by {@code shouldInterceptRequest} bypass
 * Chromium's {@code net::HttpCache} and V8 {@code CachedMetadataHandler} disk
 * bytecode cache on Android WebView, so files are streamed directly from local
 * storage without touching the network stack. Versioned static assets
 * ({@code ?v=<token>}) still carry {@code Cache-Control: public, max-age=31536000,
 * immutable} and matching {@code ETag} headers (while HTML/unversioned paths stay
 * {@code no-cache, no-store}) for deterministic cache busting across bundle/APK
 * updates, and {@code Access-Control-Allow-Origin} is pinned strictly to the
 * trusted loopback core origin rather than {@code *}.
 */
public final class LocalAssetServer {

    private static final String TAG = "WebViewHost";

    public static final String CACHE_CONTROL_IMMUTABLE = "public, max-age=31536000, immutable";
    public static final String CACHE_CONTROL_NO_STORE = "no-cache, no-store, must-revalidate";
    public static final String VERSION_QUERY_PARAM = "v";

    private static final String[] FINGERPRINT_FILES = new String[]{
            ".web_installed",
            "index.html",
            "jetbox.css",
            "compiled_tailwind.css",
            "prism_bundle.js",
            "generated/main.js",
            "generated/bridge.core.js"
    };

    private static final String[] FINGERPRINT_DIRS = new String[]{
            "generated",
            "generated/boot",
            "generated/patches",
            "i18n"
    };

    public WebResourceResponse intercept(Context context, Uri uri, String method, int enginePort) {
        if (uri == null || !"GET".equalsIgnoreCase(method)) {
            return null;
        }
        if (!TrustedCoreOrigin.matches(uri, enginePort)) {
            return null;
        }
        String path = uri.getPath();
        if (path == null || path.isEmpty() || "/".equals(path)) {
            return null;
        }
        // Do not intercept RPC or streaming API endpoints
        if (path.startsWith("/exa.") || path.startsWith("/jetski.") || path.contains("Service")
                || path.contains("connect-websocket")) {
            return null;
        }
        String relPath = path.startsWith("/") ? path.substring(1) : path;
        File webDir = new File(context.getFilesDir(), "web");
        File target = new File(webDir, relPath);
        try {
            String canonicalWeb = webDir.getCanonicalPath();
            String canonicalTarget = target.getCanonicalPath();
            if (!canonicalTarget.startsWith(canonicalWeb + File.separator)
                    && !canonicalTarget.equals(canonicalWeb)) {
                return null;
            }
        } catch (Exception e) {
            return null;
        }
        if (target.isFile() && target.canRead()) {
            try {
                String mime = MimeTypes.getMimeType(target.getName());
                String encoding = MimeTypes.isTextMime(mime) ? "UTF-8" : null;
                Map<String, String> headers = buildResponseHeaders(
                        path, uri.getQuery(), target.length(), enginePort);
                InputStream bis = new BufferedInputStream(new FileInputStream(target), 64 * 1024);
                return new WebResourceResponse(mime, encoding, 200, "OK", headers, bis);
            } catch (Exception e) {
                Log.w(TAG, "intercept failed for " + path, e);
            }
        }
        return null;
    }

    /**
     * Resolves the exact loopback {@code Access-Control-Allow-Origin} header value
     * for {@code enginePort}, or {@code null} when the port is unset/invalid.
     */
    static String resolveAllowedOrigin(int enginePort) {
        if (enginePort > 0 && enginePort <= 65535) {
            return "https://127.0.0.1:" + enginePort;
        }
        return null;
    }

    /** Builds HTTP response headers for an intercepted local web asset. */
    static Map<String, String> buildResponseHeaders(String path, String query, long contentLength, int enginePort) {
        Map<String, String> headers = new HashMap<>();
        String allowedOrigin = resolveAllowedOrigin(enginePort);
        if (allowedOrigin != null) {
            headers.put("Access-Control-Allow-Origin", allowedOrigin);
            headers.put("Vary", "Origin");
        }
        String cacheControl = resolveCacheControl(path, query);
        headers.put("Cache-Control", cacheControl);
        if (CACHE_CONTROL_IMMUTABLE.equals(cacheControl)) {
            String ver = extractVersionToken(query);
            if (ver != null) {
                headers.put("ETag", "\"" + ver + "\"");
            }
        }
        headers.put("Content-Length", String.valueOf(contentLength));
        return headers;
    }

    /**
     * Computes a deterministic, URL-safe asset version token from the APK
     * version code, APK install/update timestamp, and extracted {@code files/web}
     * bundle metadata (sizes + mtimes) so any rebuilt web bundle immediately
     * invalidates cached asset URLs.
     */
    public static String computeAssetVersion(Context context) {
        File webDir = null;
        long apkLastUpdateTime = 0L;
        if (context != null) {
            try {
                File filesDir = context.getFilesDir();
                if (filesDir != null) {
                    webDir = new File(filesDir, "web");
                }
            } catch (Throwable ignored) {
            }
            try {
                PackageInfo pi = context.getPackageManager()
                        .getPackageInfo(context.getPackageName(), 0);
                if (pi != null) {
                    apkLastUpdateTime = pi.lastUpdateTime;
                }
            } catch (Throwable ignored) {
            }
        }
        return computeAssetVersion(webDir, BuildConfig.APP_VERSION_CODE, apkLastUpdateTime);
    }

    /** Pure-Java deterministic asset version computation (unit-testable without Android runtime). */
    static String computeAssetVersion(File webDir, int appVersionCode, long apkLastUpdateTime) {
        StringBuilder fingerprint = new StringBuilder(256);
        fingerprint.append("vc=").append(appVersionCode)
                .append(";apk=").append(apkLastUpdateTime);
        if (webDir != null && webDir.isDirectory()) {
            for (String rel : FINGERPRINT_FILES) {
                appendFileStat(fingerprint, rel, new File(webDir, rel));
            }
            for (String relDir : FINGERPRINT_DIRS) {
                File dir = new File(webDir, relDir);
                if (!dir.isDirectory()) {
                    continue;
                }
                String[] names = dir.list();
                if (names == null || names.length == 0) {
                    continue;
                }
                Arrays.sort(names);
                for (String name : names) {
                    if (name == null) {
                        continue;
                    }
                    String lower = name.toLowerCase(Locale.US);
                    if (!lower.endsWith(".js") && !lower.endsWith(".mjs") && !lower.endsWith(".css")) {
                        continue;
                    }
                    File f = new File(dir, name);
                    if (f.isFile()) {
                        appendFileStat(fingerprint, relDir + "/" + name, f);
                    }
                }
            }
        }
        String digest = shortSha256Hex(fingerprint.toString());
        return appVersionCode + "-" + digest;
    }

    private static void appendFileStat(StringBuilder sb, String label, File f) {
        if (f != null && f.isFile()) {
            sb.append('|').append(label)
                    .append(':').append(f.length())
                    .append(':').append(f.lastModified());
        }
    }

    private static String shortSha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] bytes = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(12);
            for (int i = 0; i < 6 && i < bytes.length; i++) {
                hex.append(String.format(Locale.US, "%02x", bytes[i] & 0xFF));
            }
            return hex.toString();
        } catch (Exception e) {
            return Integer.toHexString(input.hashCode());
        }
    }

    /**
     * Resolves the {@code Cache-Control} header value for a local asset path and
     * query string.
     *
     * <ul>
     *   <li>HTML documents ({@code .html}/{@code .htm}) and root ({@code /}) always
     *       receive {@link #CACHE_CONTROL_NO_STORE} so injected tokens never go stale.</li>
     *   <li>Versioned static assets ({@code ?v=<token>} on {@code .js/.mjs/.css/.woff2/.woff/.ttf/.svg/.png/.jpg/.jpeg/.webp/.gif/.ico})
     *       receive {@link #CACHE_CONTROL_IMMUTABLE}.</li>
     *   <li>Unversioned scripts, stylesheets, JSON, and dynamic paths receive
     *       {@link #CACHE_CONTROL_NO_STORE}.</li>
     * </ul>
     */
    static String resolveCacheControl(String path, String query) {
        if (path == null || path.isEmpty() || "/".equals(path)) {
            return CACHE_CONTROL_NO_STORE;
        }
        String lower = path.toLowerCase(Locale.US);
        if (lower.endsWith(".html") || lower.endsWith(".htm")) {
            return CACHE_CONTROL_NO_STORE;
        }
        if (isCacheableStaticAsset(lower) && extractVersionToken(query) != null) {
            return CACHE_CONTROL_IMMUTABLE;
        }
        return CACHE_CONTROL_NO_STORE;
    }

    static boolean isCacheableStaticAsset(String path) {
        if (path == null || path.isEmpty()) {
            return false;
        }
        String lower = path.toLowerCase(Locale.US);
        return lower.endsWith(".js")
                || lower.endsWith(".mjs")
                || lower.endsWith(".css")
                || lower.endsWith(".woff2")
                || lower.endsWith(".woff")
                || lower.endsWith(".ttf")
                || lower.endsWith(".svg")
                || lower.endsWith(".png")
                || lower.endsWith(".jpg")
                || lower.endsWith(".jpeg")
                || lower.endsWith(".webp")
                || lower.endsWith(".gif")
                || lower.endsWith(".ico");
    }

    /** Extracts and validates a safe {@code v=<token>} query parameter, or {@code null}. */
    static String extractVersionToken(String query) {
        if (query == null || query.isEmpty()) {
            return null;
        }
        String[] parts = query.split("&");
        for (String part : parts) {
            int eq = part.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String key = part.substring(0, eq);
            if (VERSION_QUERY_PARAM.equals(key)) {
                return sanitizeVersionToken(part.substring(eq + 1));
            }
        }
        return null;
    }

    /** Accepts only non-empty URL- and ETag-safe tokens matching {@code [A-Za-z0-9._-]}. */
    static String sanitizeVersionToken(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || trimmed.length() > 64) {
            return null;
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9')
                    || c == '.' || c == '_' || c == '-';
            if (!ok) {
                return null;
            }
        }
        return trimmed;
    }
}
