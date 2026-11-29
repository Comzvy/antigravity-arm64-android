package com.agy.remote;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.UUID;

/**
 * Persists saved Desktop Remote Control connections and preferences
 * in SharedPreferences ("agy_remote_desktop").
 */
public final class RemoteDesktopManager {

    private static final String PREFS_NAME = "agy_remote_desktop";
    private static final String KEY_DESKTOPS = "desktops_json";
    private static final String KEY_OPEN_IN_APP = "open_in_app";
    private static final int MAX_DESKTOPS = 20;

    private RemoteDesktopManager() {
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public static String normalizeRemoteUrl(String raw) {
        if (raw == null) return null;
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) return null;
        if (trimmed.startsWith("antigravity://")) {
            Uri u = Uri.parse(trimmed);
            String target = u.getQueryParameter("url");
            if (target != null && !target.trim().isEmpty()) {
                trimmed = target.trim();
            }
        }
        try {
            Uri uri = Uri.parse(trimmed);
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

    public static String extractInstanceId(String url) {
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

    public static boolean isOpenInApp(Context ctx) {
        return prefs(ctx).getBoolean(KEY_OPEN_IN_APP, true);
    }

    public static synchronized String getConfigJson(Context ctx) {
        try {
            SharedPreferences p = prefs(ctx);
            JSONArray list = new JSONArray(p.getString(KEY_DESKTOPS, "[]"));
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("openInApp", p.getBoolean(KEY_OPEN_IN_APP, true));
            out.put("desktops", list);
            return out.toString();
        } catch (Throwable e) {
            return "{\"ok\":true,\"openInApp\":true,\"desktops\":[]}";
        }
    }

    public static synchronized String saveDesktopJson(Context ctx, String jsonStr) {
        try {
            JSONObject input = new JSONObject(jsonStr != null ? jsonStr : "{}");
            String url = normalizeRemoteUrl(input.optString("url", ""));
            if (url == null) {
                return "{\"ok\":false,\"error\":\"Invalid remote URL\"}";
            }
            String reqId = input.optString("id", "").trim();
            String name = input.optString("name", "").trim();
            String instanceId = input.optString("instanceId", "").trim();
            if (instanceId.isEmpty()) {
                instanceId = extractInstanceId(url);
            }
            if (name.isEmpty()) {
                if (!instanceId.isEmpty()) {
                    String shortId = instanceId.length() > 8 ? instanceId.substring(0, 8) : instanceId;
                    name = "Desktop (" + shortId + ")";
                } else {
                    Uri u = Uri.parse(url);
                    name = u.getHost() != null ? u.getHost() : "Desktop";
                }
            }

            SharedPreferences p = prefs(ctx);
            JSONArray oldList = new JSONArray(p.getString(KEY_DESKTOPS, "[]"));
            JSONArray nextList = new JSONArray();
            long now = System.currentTimeMillis();

            JSONObject entry = new JSONObject();
            entry.put("id", reqId.isEmpty() ? UUID.randomUUID().toString() : reqId);
            entry.put("name", name);
            entry.put("url", url);
            entry.put("instanceId", instanceId);
            entry.put("addedAt", now);
            entry.put("lastConnectedAt", input.optLong("lastConnectedAt", now));
            nextList.put(entry);

            for (int i = 0; i < oldList.length() && nextList.length() < MAX_DESKTOPS; i++) {
                JSONObject item = oldList.optJSONObject(i);
                if (item == null) continue;
                String itemId = item.optString("id", "");
                String itemUrl = item.optString("url", "");
                if ((!reqId.isEmpty() && reqId.equals(itemId)) || url.equals(itemUrl)) {
                    entry.put("addedAt", item.optLong("addedAt", now));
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
                if (id != null && id.equals(item.optString("id", ""))) {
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
        try {
            JSONObject input = new JSONObject(jsonStr != null ? jsonStr : "{}");
            SharedPreferences.Editor ed = prefs(ctx).edit();
            if (input.has("openInApp")) {
                ed.putBoolean(KEY_OPEN_IN_APP, input.optBoolean("openInApp", true));
            }
            ed.apply();
            return getConfigJson(ctx);
        } catch (Throwable e) {
            return "{\"ok\":false,\"error\":" + JSONObject.quote(String.valueOf(e.getMessage())) + "}";
        }
    }
}
