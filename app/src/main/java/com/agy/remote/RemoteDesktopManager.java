package com.agy.remote;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.UUID;

/**
 * Persists saved Desktop Remote Control connections and last-used workspace
 * preferences in SharedPreferences ("agy_remote_desktop").
 */
public final class RemoteDesktopManager {

    private static final String PREFS_NAME = "agy_remote_desktop";
    private static final String KEY_DESKTOPS = "desktops_json";
    private static final String KEY_LAST_UUID = "last_remote_uuid";
    private static final int MAX_DESKTOPS = 20;

    private RemoteDesktopManager() {
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public static String normalizeRemoteUrl(String raw) {
        if (raw == null) return null;
        String current = raw.trim();
        if (current.isEmpty()) return null;
        if (com.agy.nativebridge.AgyNative.isAvailable()) {
            return com.agy.nativebridge.AgyNative.nativeNormalizeRemoteUrl(current);
        }

        // Recursively unwrap antigravity://?url=... and Google AccountChooser?Email=...&continue=...
        for (int depth = 0; depth < 4; depth++) {
            try {
                Uri u = Uri.parse(current);
                String scheme = u.getScheme();
                if ("antigravity".equalsIgnoreCase(scheme)) {
                    String inner = u.getQueryParameter("url");
                    if (inner != null && !inner.trim().isEmpty()) {
                        current = inner.trim();
                        continue;
                    }
                    break;
                }
                if ("https".equalsIgnoreCase(scheme) || "http".equalsIgnoreCase(scheme)) {
                    String cont = u.getQueryParameter("continue");
                    if (cont == null || cont.trim().isEmpty()) {
                        cont = u.getQueryParameter("url");
                    }
                    if (cont != null && !cont.trim().isEmpty()
                            && (cont.trim().startsWith("https://") || cont.trim().startsWith("http://"))) {
                        current = cont.trim();
                        continue;
                    }
                }
                break;
            } catch (Throwable ignored) {
                break;
            }
        }

        try {
            Uri uri = Uri.parse(current);
            String scheme = uri.getScheme();
            if (!"https".equalsIgnoreCase(scheme) && !"http".equalsIgnoreCase(scheme)) {
                return null;
            }
            if (uri.getHost() == null || uri.getHost().isEmpty()) {
                return null;
            }
            return uri.toString();
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static String extractInstanceId(String raw) {
        if (raw == null) return "";
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) return "";
        if (com.agy.nativebridge.AgyNative.isAvailable()) {
            String out = com.agy.nativebridge.AgyNative.nativeExtractInstanceId(trimmed);
            if (out != null) {
                return out;
            }
        }
        // Accept bare UUID / instance identifier directly
        if (!trimmed.contains("://") && !trimmed.contains("/") && !trimmed.contains(" ")
                && trimmed.length() >= 8) {
            return trimmed;
        }
        String url = normalizeRemoteUrl(trimmed);
        if (url == null) return "";
        try {
            Uri uri = Uri.parse(url);
            String path = uri.getPath();
            if (path != null) {
                int idx = path.indexOf("/r/");
                if (idx >= 0) {
                    String rest = path.substring(idx + 3);
                    int slash = rest.indexOf('/');
                    return slash >= 0 ? rest.substring(0, slash) : rest;
                }
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    public static String getLastRemoteUuid(Context ctx) {
        return prefs(ctx).getString(KEY_LAST_UUID, "");
    }

    public static void setLastRemoteUuid(Context ctx, String uuid) {
        prefs(ctx).edit().putString(KEY_LAST_UUID, uuid != null ? uuid.trim() : "").apply();
    }

    public static synchronized String getConfigJson(Context ctx) {
        try {
            SharedPreferences p = prefs(ctx);
            JSONArray list = new JSONArray(p.getString(KEY_DESKTOPS, "[]"));
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("openInApp", true);
            out.put("lastUuid", p.getString(KEY_LAST_UUID, ""));
            out.put("desktops", list);
            return out.toString();
        } catch (Throwable e) {
            return "{\"ok\":true,\"openInApp\":true,\"lastUuid\":\"\",\"desktops\":[]}";
        }
    }

    public static synchronized String saveOrTouchDesktop(Context ctx, String uuid, String name, String url) {
        try {
            JSONObject input = new JSONObject();
            if (uuid != null && !uuid.trim().isEmpty()) {
                input.put("instanceId", uuid.trim());
            }
            if (name != null && !name.trim().isEmpty()) {
                input.put("name", name.trim());
            }
            if (url != null && !url.trim().isEmpty()) {
                input.put("url", url.trim());
            }
            return saveDesktopJson(ctx, input.toString());
        } catch (Throwable e) {
            return getConfigJson(ctx);
        }
    }

    public static synchronized String saveDesktopJson(Context ctx, String jsonStr) {
        try {
            JSONObject input = new JSONObject(jsonStr != null ? jsonStr : "{}");
            String rawUrl = input.optString("url", "").trim();
            String url = rawUrl.isEmpty() ? null : normalizeRemoteUrl(rawUrl);
            String instanceId = input.optString("instanceId", "").trim();
            if (instanceId.isEmpty()) {
                instanceId = input.optString("uuid", "").trim();
            }
            if (instanceId.isEmpty() && url != null) {
                instanceId = extractInstanceId(url);
            }
            if (instanceId.isEmpty() && !rawUrl.isEmpty()) {
                instanceId = extractInstanceId(rawUrl);
            }
            if (instanceId.isEmpty()) {
                return "{\"ok\":false,\"error\":\"Invalid Remote Control URL or Desktop UUID\"}";
            }

            String reqId = input.optString("id", "").trim();
            String name = input.optString("name", "").trim();
            if (name.isEmpty()) {
                String shortId = instanceId.length() > 8 ? instanceId.substring(0, 8) : instanceId;
                name = "Desktop (" + shortId + ")";
            }

            SharedPreferences p = prefs(ctx);
            JSONArray oldList = new JSONArray(p.getString(KEY_DESKTOPS, "[]"));
            JSONArray nextList = new JSONArray();
            long now = System.currentTimeMillis();

            JSONObject entry = new JSONObject();
            entry.put("id", reqId.isEmpty() ? UUID.randomUUID().toString() : reqId);
            entry.put("name", name);
            entry.put("url", url != null ? url : ("https://antigravity.google/remote/r/" + instanceId));
            entry.put("instanceId", instanceId);
            entry.put("uuid", instanceId);
            entry.put("addedAt", now);
            entry.put("lastConnectedAt", input.optLong("lastConnectedAt", now));
            nextList.put(entry);

            for (int i = 0; i < oldList.length() && nextList.length() < MAX_DESKTOPS; i++) {
                JSONObject item = oldList.optJSONObject(i);
                if (item == null) continue;
                String itemId = item.optString("id", "");
                String itemInst = item.optString("instanceId", item.optString("uuid", ""));
                if ((!reqId.isEmpty() && reqId.equals(itemId))
                        || (!instanceId.isEmpty() && instanceId.equals(itemInst))) {
                    entry.put("addedAt", item.optLong("addedAt", now));
                    if (reqId.isEmpty() && !itemId.isEmpty()) {
                        entry.put("id", itemId);
                    }
                    continue;
                }
                nextList.put(item);
            }

            p.edit().putString(KEY_DESKTOPS, nextList.toString()).apply();
            return getConfigJson(ctx);
        } catch (Throwable e) {
            return "{\"ok\":false,\"error\":" + JSONObject.quote(String.valueOf(e.getMessage())) + "}";
        }
    }

    public static synchronized String deleteDesktop(Context ctx, String id) {
        try {
            SharedPreferences p = prefs(ctx);
            JSONArray oldList = new JSONArray(p.getString(KEY_DESKTOPS, "[]"));
            JSONArray nextList = new JSONArray();
            for (int i = 0; i < oldList.length(); i++) {
                JSONObject item = oldList.optJSONObject(i);
                if (item == null) continue;
                if (id != null && (id.equals(item.optString("id", ""))
                        || id.equals(item.optString("instanceId", ""))
                        || id.equals(item.optString("uuid", "")))) {
                    continue;
                }
                nextList.put(item);
            }
            p.edit().putString(KEY_DESKTOPS, nextList.toString()).apply();
            return getConfigJson(ctx);
        } catch (Throwable e) {
            return "{\"ok\":false,\"error\":" + JSONObject.quote(String.valueOf(e.getMessage())) + "}";
        }
    }

    public static synchronized String setPreferencesJson(Context ctx, String jsonStr) {
        // Native in-app mode is always enabled; keep endpoint backwards-compatible.
        return getConfigJson(ctx);
    }
}
