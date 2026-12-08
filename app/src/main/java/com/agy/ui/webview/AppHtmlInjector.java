package com.agy.ui.webview;

import android.util.Log;

import com.agy.BuildConfig;
import com.agy.bridge.AndroidBridge;
import com.agy.theme.ThemeManager;

import org.json.JSONObject;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Injects the boot config and the startup_ready script ahead of the app UI,
 * and appends a deterministic cache-busting {@code ?v=<token>} parameter to
 * local static {@code <script src="./...">} and {@code <link href="./...">}
 * HTML tags (skipping inline {@code <script>}/{@code <style>} bodies and
 * HTML comments).
 */
public final class AppHtmlInjector {

    private static final String TAG = "WebViewHost";

    /** Web layer generates the ready signal under generated/patches. */
    private static final String READY_SCRIPT = "./generated/patches/startup_ready.js";
    private static final String CSP = "default-src 'self' https: data: blob:; "
            + "script-src 'self' 'unsafe-inline' 'unsafe-eval' blob: data:; "
            + "style-src 'self' 'unsafe-inline' https:; "
            + "img-src 'self' https: data: blob:; font-src 'self' https: data:; "
            + "media-src 'self' https: data: blob:; "
            + "connect-src 'self' https: http://localhost:* http://127.0.0.1:* wss: ws:; "
            + "frame-src 'self' https: http://localhost:* http://127.0.0.1:* data: blob:; "
            + "worker-src 'self' blob: data:; object-src 'none'; base-uri 'self'";

    private static final Pattern LOCAL_ASSET_TAG_PATTERN = Pattern.compile(
            "(<(?:script|link)\\b[^>]*?\\b(?:src|href)\\s*=\\s*)([\"'])(\\./[^\"']+)\\2",
            Pattern.CASE_INSENSITIVE);

    private AppHtmlInjector() {
    }

    public static String inject(String html, AndroidBridge bridge, ThemeManager theme) {
        return inject(html, bridge, theme, null);
    }

    public static String inject(String html, AndroidBridge bridge, ThemeManager theme,
                                String assetVersion) {
        if (html == null) {
            return "";
        }
        String ver = LocalAssetServer.sanitizeVersionToken(assetVersion);
        if (ver == null) {
            ver = String.valueOf(BuildConfig.APP_VERSION_CODE);
        }
        String versionedHtml = appendAssetVersionToHtml(html, ver);
        String readyScriptUrl = appendVersionToUrl(READY_SCRIPT, ver);
        String boot;
        try {
            JSONObject config = new JSONObject(bridge.getConfig());
            JSONObject endpoints = new JSONObject();
            String base = bridge.getEngineBaseUrl();
            endpoints.put("core", base);
            endpoints.put("core_http", base);
            endpoints.put("enginePort", bridge.getEnginePort());
            boot = "<meta http-equiv=\"Content-Security-Policy\" content=\"" + CSP + "\">"
                    + "<script>(function(){"
                    + "window.__APP_CONFIG__=" + config.toString() + ";"
                    + "window.__AG_ENDPOINTS__=" + endpoints.toString() + ";"
                    + "window.__AG_CSRF__=" + JSONObject.quote(bridge.getCsrfToken()) + ";"
                    + "window.__AG_HOST_THEME__="
                    + JSONObject.quote(theme != null && theme.mode() == com.agy.theme.ThemeColors.MODE_DARK ? "dark"
                            : (theme != null && theme.mode() == com.agy.theme.ThemeColors.MODE_LIGHT ? "light" : "system")) + ";"
                    + "window.__AG_RESOLVED_THEME__="
                    + JSONObject.quote(theme != null ? theme.getTheme() : "light") + ";"
                    + "window.__AG_SYSTEM_THEME__="
                    + JSONObject.quote(theme != null ? theme.getSystemTheme() : "light") + ";"
                    + "window.__AG_NATIVE_BRIDGE_TOKEN__="
                    + JSONObject.quote(bridge.getBlobBridgeToken()) + ";"
                    + "window.AndroidBridge=window.Android;"
                    + "window.dialog={showOpenDialog:function(){return new Promise(function(resolve){window.__onDirectoryPicked=function(path){resolve(path);};if(window.Android&&typeof window.Android.openDirectoryPicker==='function'){window.Android.openDirectoryPicker(window.__AG_NATIVE_BRIDGE_TOKEN__||'');}else{resolve(null);}});}};"
                    + "})();</script>"
                    // Signals first paint back to native (AndroidBridge.onUiReady)
                    // so the splash is dismissed on real content, not a timer.
                    + "<script src=\"" + readyScriptUrl + "\"></script>";
        } catch (Exception e) {
            Log.w(TAG, "config injection failed", e);
            return versionedHtml;
        }
        int head = versionedHtml.indexOf("<head>");
        if (head >= 0) {
            int at = head + "<head>".length();
            return versionedHtml.substring(0, at) + "\n" + boot + versionedHtml.substring(at);
        }
        return boot + versionedHtml;
    }

    /**
     * Rewrites relative local static {@code <script src="./...">} and
     * {@code <link href="./...">} tags to include {@code ?v=<assetVersion>}.
     * Inline {@code <script>}/{@code <style>} bodies, HTML comments, external
     * URLs, {@code data:} URIs, HTML files, and already-versioned URLs are left
     * untouched.
     */
    static String appendAssetVersionToHtml(String html, String assetVersion) {
        String safeVersion = LocalAssetServer.sanitizeVersionToken(assetVersion);
        if (html == null || html.isEmpty() || safeVersion == null) {
            return html;
        }
        int len = html.length();
        StringBuilder out = new StringBuilder(len + 256);
        int i = 0;
        while (i < len) {
            int lt = html.indexOf('<', i);
            if (lt < 0) {
                out.append(html, i, len);
                break;
            }
            out.append(html, i, lt);

            // Preserve HTML comments verbatim.
            if (html.startsWith("<!--", lt)) {
                int commentEnd = html.indexOf("-->", lt + 4);
                int next = commentEnd >= 0 ? commentEnd + 3 : len;
                out.append(html, lt, next);
                i = next;
                continue;
            }

            if (matchesTagStart(html, lt, "script")) {
                int gt = findTagEnd(html, lt);
                if (gt < 0) {
                    out.append(html, lt, len);
                    break;
                }
                String openTag = html.substring(lt, gt + 1);
                out.append(rewriteSingleTag(openTag, safeVersion));
                // Skip raw inline JS body verbatim up to closing </script> so JS string
                // literals containing "<script src='./...'>" are never mutated.
                int closeStart = findClosingTag(html, gt + 1, "script");
                if (closeStart < 0) {
                    out.append(html, gt + 1, len);
                    break;
                }
                int closeEnd = html.indexOf('>', closeStart);
                int next = closeEnd >= 0 ? closeEnd + 1 : len;
                out.append(html, gt + 1, next);
                i = next;
                continue;
            }

            if (matchesTagStart(html, lt, "style")) {
                int gt = findTagEnd(html, lt);
                if (gt < 0) {
                    out.append(html, lt, len);
                    break;
                }
                int closeStart = findClosingTag(html, gt + 1, "style");
                if (closeStart < 0) {
                    out.append(html, lt, len);
                    break;
                }
                int closeEnd = html.indexOf('>', closeStart);
                int next = closeEnd >= 0 ? closeEnd + 1 : len;
                out.append(html, lt, next);
                i = next;
                continue;
            }

            if (matchesTagStart(html, lt, "link")) {
                int gt = findTagEnd(html, lt);
                if (gt < 0) {
                    out.append(html, lt, len);
                    break;
                }
                String openTag = html.substring(lt, gt + 1);
                out.append(rewriteSingleTag(openTag, safeVersion));
                i = gt + 1;
                continue;
            }

            out.append('<');
            i = lt + 1;
        }
        return out.toString();
    }

    private static String rewriteSingleTag(String openTag, String safeVersion) {
        Matcher matcher = LOCAL_ASSET_TAG_PATTERN.matcher(openTag);
        if (!matcher.find()) {
            return openTag;
        }
        StringBuffer sb = new StringBuffer(openTag.length() + 32);
        do {
            String prefix = matcher.group(1);
            String quote = matcher.group(2);
            String rawUrl = matcher.group(3);
            String rewritten = appendVersionToUrl(rawUrl, safeVersion);
            String replacement = prefix + quote + rewritten + quote;
            matcher.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        } while (matcher.find());
        matcher.appendTail(sb);
        return sb.toString();
    }

    private static boolean matchesTagStart(String html, int lt, String tagName) {
        int nameStart = lt + 1;
        int nameLen = tagName.length();
        if (nameStart + nameLen > html.length()) {
            return false;
        }
        if (!html.regionMatches(true, nameStart, tagName, 0, nameLen)) {
            return false;
        }
        if (nameStart + nameLen == html.length()) {
            return true;
        }
        char next = html.charAt(nameStart + nameLen);
        return Character.isWhitespace(next) || next == '>' || next == '/';
    }

    private static int findTagEnd(String html, int start) {
        char quote = 0;
        for (int i = start + 1; i < html.length(); i++) {
            char c = html.charAt(i);
            if (quote != 0) {
                if (c == quote) {
                    quote = 0;
                }
            } else if (c == '"' || c == '\'') {
                quote = c;
            } else if (c == '>') {
                return i;
            }
        }
        return -1;
    }

    private static int findClosingTag(String html, int fromIndex, String tagName) {
        int len = html.length();
        int nameLen = tagName.length();
        int idx = fromIndex;
        while (idx < len) {
            int pos = html.indexOf("</", idx);
            if (pos < 0 || pos + 2 + nameLen > len) {
                return -1;
            }
            if (html.regionMatches(true, pos + 2, tagName, 0, nameLen)) {
                int after = pos + 2 + nameLen;
                if (after == len) {
                    return pos;
                }
                char c = html.charAt(after);
                if (Character.isWhitespace(c) || c == '>') {
                    return pos;
                }
            }
            idx = pos + 2;
        }
        return -1;
    }

    static String appendVersionToUrl(String url, String assetVersion) {
        String safeVersion = LocalAssetServer.sanitizeVersionToken(assetVersion);
        if (url == null || url.isEmpty() || safeVersion == null) {
            return url;
        }
        int hashIdx = url.indexOf('#');
        String withoutFragment = hashIdx >= 0 ? url.substring(0, hashIdx) : url;
        String fragment = hashIdx >= 0 ? url.substring(hashIdx) : "";

        int queryIdx = withoutFragment.indexOf('?');
        String pathPart = queryIdx >= 0 ? withoutFragment.substring(0, queryIdx) : withoutFragment;
        String queryPart = queryIdx >= 0 ? withoutFragment.substring(queryIdx + 1) : "";

        if (!LocalAssetServer.isCacheableStaticAsset(pathPart)) {
            return url;
        }
        if (LocalAssetServer.extractVersionToken(queryPart) != null) {
            return url;
        }
        String sep = queryPart.isEmpty() ? "?" : "&";
        return withoutFragment + sep + LocalAssetServer.VERSION_QUERY_PARAM + "=" + safeVersion + fragment;
    }
}
