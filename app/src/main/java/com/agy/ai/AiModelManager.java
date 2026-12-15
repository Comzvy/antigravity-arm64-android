package com.agy.ai;

import android.content.Context;
import android.content.SharedPreferences;
import android.text.TextUtils;
import android.util.Log;
import android.widget.Toast;

import com.agy.BuildConfig;
import com.agy.ui.MainActivity;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Manages AI Provider configurations, multi-profile API Keys, automatic failover,
 * and custom model catalogs. Injects AGY_LLM_GATEWAY_* / GEMINI_API_KEY environment
 * variables into language_server (the only channel language_server reads its gateway
 * configuration from; it has no settings file of its own).
 */
public final class AiModelManager {

    private static final String TAG = "AiModelManager";
    private static final String PREFS_NAME = "agy_ai_models_prefs";
    private static final String KEY_CONFIG_JSON = "config_json_v1";
    private static final String KEY_HEALTH_JSON = "profile_health_v1";
    private static final String KEY_SLOT_MAP_JSON = "byok_slot_map_v1";
    static final String BYOK_SETUP_MODEL_ID = "byok-setup-required";
    static final String BYOK_ORCHESTRATOR_MODEL_ID = "gemini-pro-orchestrator-hybrid";
    static final String GATEWAY_TOKEN_HEADER = "X-Agy-Gateway-Token";
    private static final int MAX_GATEWAY_TOKEN_FILE_BYTES = 4096;
    static final String BYOK_SETUP_ERROR = "No API key configured yet. Open Settings -> Account -> "
            + "AI Models & API Keys to add your API key (BYOK), or sign in with Google.";
    private static volatile boolean coreRunningInGatewayMode = false;
    private static final ThreadLocal<Boolean> LAUNCH_USE_LOCAL_PROXY_OVERRIDE = new ThreadLocal<>();
    private static final Object HEALTH_PREFS_LOCK = new Object();
    private static final Object SLOT_MAP_LOCK = new Object();
    private static volatile boolean healthLoaded = false;
    private static volatile long lastSwitchToastMs = 0L;
    private static final java.util.Set<String> CAPABILITY_SYNCED_PROFILES =
            java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<String, Boolean>());
    private static final Map<String, Map<String, JSONObject>> CACHED_MODEL_CAPABILITIES =
            new java.util.concurrent.ConcurrentHashMap<>();

    private AiModelManager() {
    }

    public static synchronized JSONObject getConfig(Context context) {
        SharedPreferences prefs = context.getApplicationContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        String raw = prefs.getString(KEY_CONFIG_JSON, null);
        JSONObject defaults = buildDefaultConfig();
        if (TextUtils.isEmpty(raw)) {
            return AiProfileStore.migrateAndNormalizeConfig(defaults, new JSONObject());
        }
        try {
            JSONObject saved = new JSONObject(raw);
            return AiProfileStore.migrateAndNormalizeConfig(defaults, saved);
        } catch (Exception e) {
            Log.w(TAG, "Failed to parse saved AI config, using defaults: " + e.getMessage());
            return AiProfileStore.migrateAndNormalizeConfig(defaults, new JSONObject());
        }
    }

    public static synchronized String getConfigJson(Context context) {
        return getConfig(context).toString();
    }

    public static boolean saveConfigJson(Context context, String jsonStr) {
        if (TextUtils.isEmpty(jsonStr)) {
            return false;
        }
        try {
            Context appContext = context.getApplicationContext();
            ensureHealthLoaded(appContext);
            synchronized (AiModelManager.class) {
                JSONObject oldCfg = getConfig(appContext);
                Map<String, AiProfileStore.ProfileSpec> oldById = new HashMap<>();
                for (AiProfileStore.ProfileSpec s : AiProfileStore.extractSpecs(oldCfg)) {
                    oldById.put(s.id, s);
                }

                JSONObject incoming = new JSONObject(jsonStr);
                JSONObject merged = AiProfileStore.migrateAndNormalizeConfig(buildDefaultConfig(), incoming);

                AiProfileHealth health = AiProfileHealth.getInstance();
                List<AiProfileStore.ProfileSpec> newSpecs = AiProfileStore.extractSpecs(merged);
                Map<String, AiProfileStore.ProfileSpec> newById = new HashMap<>();
                for (AiProfileStore.ProfileSpec n : newSpecs) {
                    newById.put(n.id, n);
                    AiProfileStore.ProfileSpec prev = oldById.get(n.id);
                    if (prev == null
                            || !prev.apiKey.equals(n.apiKey)
                            || !prev.baseUrl.equals(n.baseUrl)
                            || !prev.wireProtocol.equals(n.wireProtocol)
                            || prev.enabled != n.enabled) {
                        health.clearProfile(n.id);
                    }
                }
                for (String oldId : oldById.keySet()) {
                    if (!newById.containsKey(oldId)) {
                        health.clearProfile(oldId);
                    }
                }

                SharedPreferences prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
                prefs.edit().putString(KEY_CONFIG_JSON, merged.toString()).commit();
                return true;
            }
        } catch (Exception e) {
            Log.e(TAG, "Failed to save AI config: " + e.getMessage());
            return false;
        }
    }

    public static void ensureHealthLoaded(Context context) {
        if (context == null || healthLoaded) {
            return;
        }
        final Context app = context.getApplicationContext();
        synchronized (HEALTH_PREFS_LOCK) {
            if (healthLoaded) {
                return;
            }
            try {
                SharedPreferences prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
                String raw = prefs.getString(KEY_HEALTH_JSON, null);
                AiProfileHealth health = AiProfileHealth.getInstance();
                if (!TextUtils.isEmpty(raw)) {
                    health.loadFromPersistJson(raw, System.currentTimeMillis());
                }
                health.setPersistCallback(new Runnable() {
                    @Override
                    public void run() {
                        persistHealthSnapshot(app);
                    }
                });
            } catch (Exception e) {
                Log.w(TAG, "Failed to load persisted profile health: " + e.getMessage());
            }
            healthLoaded = true;
        }
    }

    private static void persistHealthSnapshot(Context app) {
        if (app == null) {
            return;
        }
        synchronized (HEALTH_PREFS_LOCK) {
            try {
                String json = AiProfileHealth.getInstance().toPersistJson(System.currentTimeMillis());
                app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                        .edit()
                        .putString(KEY_HEALTH_JSON, json)
                        .apply();
            } catch (Exception ignored) {
            }
        }
    }

    public static String getProfileHealthJson(Context context) {
        ensureHealthLoaded(context);
        JSONObject cfg = getConfig(context);
        String activeId = cfg.optString("activeProfileId", "");
        return AiProfileHealth.getInstance()
                .toStatusJson(System.currentTimeMillis(), activeId)
                .toString();
    }

    public static void resetProfileHealth(Context context, String profileId) {
        ensureHealthLoaded(context);
        if (profileId == null || profileId.trim().isEmpty()) {
            AiProfileHealth.getInstance().clearAll();
        } else {
            AiProfileHealth.getInstance().clearProfile(profileId.trim());
        }
    }

    /**
     * Tests an API profile and updates {@link AiProfileHealth} accurately:
     * free {@code GET /v1/models} clears only transient errors (preserving {@code STATUS_EXHAUSTED}),
     * whereas live probes clear all errors and HTTP failures record typed cooldown/exhaustion.
     */
    public static String testProfileAndFetchModels(Context context, String profileId,
                                                   String providerId, String baseUrl,
                                                   String apiKey, String wireProtocol) {
        if (context != null) {
            ensureHealthLoaded(context);
        }
        String raw = fetchModelsFromProvider(providerId, baseUrl, apiKey, wireProtocol);
        if (context == null || TextUtils.isEmpty(profileId)) {
            return raw;
        }
        try {
            JSONObject res = new JSONObject(raw);
            AiProfileHealth health = AiProfileHealth.getInstance();
            long now = System.currentTimeMillis();
            String pid = profileId.trim();
            if (res.optBoolean("ok", false)) {
                if (res.optBoolean("verifiedViaProbe", false)) {
                    health.recordSuccess(pid, now);
                } else {
                    health.clearTransientIfNotExhausted(pid);
                }
            } else {
                int status = res.optInt("status", 0);
                if (status > 0) {
                    JSONObject cfg = getConfig(context);
                    long cdMs = Math.max(30L, cfg.optLong("failoverCooldownSeconds",
                            AiProfileStore.DEFAULT_COOLDOWN_SECONDS)) * 1000L;
                    String err = res.optString("error", "");
                    AiProfileHealth.FailureDecision decision = AiProfileHealth.classifyHttpFailure(
                            status, err, null, cdMs, now);
                    if (decision.shouldFailover) {
                        health.recordFailure(pid, decision, now);
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return raw;
    }

    private static String normalizeBaseUrlKey(String rawBaseUrl) {
        String s = rawBaseUrl != null ? rawBaseUrl.trim().toLowerCase(java.util.Locale.US) : "";
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        if (s.endsWith("/chat/completions")) {
            s = s.substring(0, s.length() - "/chat/completions".length());
        } else if (s.endsWith("/messages")) {
            s = s.substring(0, s.length() - "/messages".length());
        } else if (s.endsWith("/models")) {
            s = s.substring(0, s.length() - "/models".length());
        }
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    static boolean applyCapabilitiesToModelsArray(JSONArray profModels, Map<String, JSONObject> byId)
            throws Exception {
        return applyCapabilitiesToModelsArray(profModels, byId, false);
    }

    static boolean applyCapabilitiesToModelsArray(JSONArray profModels,
                                                  Map<String, JSONObject> byId,
                                                  boolean isManagedLocal)
            throws Exception {
        if (profModels == null || byId == null) {
            return false;
        }
        boolean changed = false;
        for (int i = 0; i < profModels.length(); i++) {
            JSONObject pm = profModels.optJSONObject(i);
            if (pm == null) continue;
            String rawId = pm.optString("modelId", "").trim();
            JSONObject fm = byId.get(rawId.toLowerCase(java.util.Locale.US));
            if (fm != null) {
                JSONArray fe = fm.optJSONArray("supportedEfforts");
                if (fe != null) {
                    pm.put("supportedEfforts", new JSONArray(fe.toString()));
                    changed = true;
                } else if (!pm.has("supportedEfforts")) {
                    pm.put("supportedEfforts", new JSONArray());
                    changed = true;
                }
                String defEf = fm.optString("defaultEffort", "");
                if (!defEf.isEmpty()) {
                    pm.put("defaultEffort", defEf);
                }
                if (fm.has("supportsThinking")) {
                    pm.put("supportsThinking", fm.optBoolean("supportsThinking", false));
                }
                // For managedLocalLlm / local-huggingface profiles, NEVER overwrite configured
                // maxTokens with meta.n_ctx_train from /v1/models; only trust live /props n_ctx.
                boolean canUpdateCtx = !isManagedLocal || fm.optBoolean("liveServerCtx", false);
                if (canUpdateCtx) {
                    if (fm.optLong("maxTokens", 0L) > 0L) {
                        pm.put("maxTokens", fm.optLong("maxTokens"));
                    }
                    if (fm.optLong("maxOutputTokens", 0L) > 0L) {
                        pm.put("maxOutputTokens", fm.optLong("maxOutputTokens"));
                    }
                }
            } else if (!pm.has("supportedEfforts")) {
                pm.put("supportedEfforts", new JSONArray());
                changed = true;
            }
        }
        return changed;
    }

    /**
     * Synchronously ensures {@code supportedEfforts}/{@code defaultEffort} are populated from the
     * provider's {@code /models} endpoint once per normalized baseUrl/protocol per process when any
     * enabled model lacks effort metadata. Updates {@code spec.rawJson} in place and persists across
     * all profiles sharing the same normalized baseUrl so the very first catalog load emits efforts.
     */
    public static boolean ensureCapabilitiesSynced(Context context, AiProfileStore.ProfileSpec spec) {
        if (context == null || spec == null || spec.rawJson == null || TextUtils.isEmpty(spec.id)) {
            return false;
        }
        JSONArray mArr = spec.rawJson.optJSONArray("models");
        if (mArr == null || mArr.length() == 0) {
            return false;
        }
        boolean missingMetadata = false;
        for (int i = 0; i < mArr.length(); i++) {
            JSONObject m = mArr.optJSONObject(i);
            if (m != null && m.optBoolean("enabled", true) && !m.has("supportedEfforts")) {
                missingMetadata = true;
                break;
            }
        }
        if (!missingMetadata) {
            CAPABILITY_SYNCED_PROFILES.add(spec.id);
            return false;
        }

        String normUrl = normalizeBaseUrlKey(spec.baseUrl);
        String proto = normalizeWireProtocol(spec.wireProtocol, spec.providerId);
        String syncKey = normUrl.isEmpty() ? spec.id : (normUrl + "|" + proto);

        try {
            Map<String, JSONObject> byId = CACHED_MODEL_CAPABILITIES.get(syncKey);
            if (byId == null) {
                if (!CAPABILITY_SYNCED_PROFILES.add(syncKey)) {
                    return false;
                }
                String raw = fetchModelsFromProviderInternal(
                        spec.providerId, spec.baseUrl, spec.apiKey, spec.wireProtocol, 4000, 5000);
                JSONObject res = new JSONObject(raw);
                if (!res.optBoolean("ok", false)) {
                    return false;
                }
                JSONArray fetched = res.optJSONArray("models");
                if (fetched == null || fetched.length() == 0) {
                    return false;
                }
                Map<String, JSONObject> built = new HashMap<>();
                for (int i = 0; i < fetched.length(); i++) {
                    JSONObject fm = fetched.optJSONObject(i);
                    if (fm == null) continue;
                    String fid = fm.optString("modelId", "").trim();
                    if (!fid.isEmpty()) {
                        built.put(fid.toLowerCase(java.util.Locale.US), fm);
                    }
                }
                if (built.isEmpty()) {
                    return false;
                }
                CACHED_MODEL_CAPABILITIES.put(syncKey, built);
                byId = built;
            }

            boolean specManagedLocal = CloudCodeHybridProxy.isManagedLocalProfile(spec);
            boolean inPlaceUpdated = applyCapabilitiesToModelsArray(mArr, byId, specManagedLocal);

            final Context appContext = context.getApplicationContext();
            boolean configChanged = false;
            synchronized (AiModelManager.class) {
                JSONObject cfg = getConfig(appContext);
                JSONArray profiles = cfg.optJSONArray("profiles");
                if (profiles != null) {
                    for (int i = 0; i < profiles.length(); i++) {
                        JSONObject p = profiles.optJSONObject(i);
                        if (p == null) continue;
                        String pid = p.optString("id", "");
                        String pNorm = normalizeBaseUrlKey(p.optString("baseUrl", ""));
                        if (spec.id.equals(pid) || (!normUrl.isEmpty() && normUrl.equals(pNorm))) {
                            CAPABILITY_SYNCED_PROFILES.add(pid);
                            JSONArray pmArr = p.optJSONArray("models");
                            boolean pManagedLocal = CloudCodeHybridProxy.isManagedLocalProfileJson(p);
                            if (applyCapabilitiesToModelsArray(pmArr, byId, pManagedLocal)) {
                                configChanged = true;
                            }
                        }
                    }
                }
                if (configChanged) {
                    SharedPreferences prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
                    prefs.edit().putString(KEY_CONFIG_JSON, cfg.toString()).commit();
                }
            }
            CAPABILITY_SYNCED_PROFILES.add(spec.id);
            return inPlaceUpdated;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Allocates a deterministic placeholder slot in [{@link AiProfileStore#BYOK_PLACEHOLDER_START},
     * {@link AiProfileStore#BYOK_PLACEHOLDER_MAX}) for a given BYOK model key, persisting across
     * catalog refreshes so active conversations and Orchestrator prefs never shift slots.
     */
    public static int allocateStableByokSlot(Context context, String modelKey, java.util.Set<String> activeKeys) {
        if (context == null || TextUtils.isEmpty(modelKey)) {
            return AiProfileStore.BYOK_PLACEHOLDER_START;
        }
        Context app = context.getApplicationContext();
        synchronized (SLOT_MAP_LOCK) {
            try {
                SharedPreferences prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
                String raw = prefs.getString(KEY_SLOT_MAP_JSON, "{}");
                JSONObject map = TextUtils.isEmpty(raw) ? new JSONObject() : new JSONObject(raw);
                int existing = map.optInt(modelKey, -1);
                if (existing >= AiProfileStore.BYOK_PLACEHOLDER_START
                        && existing < AiProfileStore.BYOK_PLACEHOLDER_MAX) {
                    return existing;
                }

                java.util.Set<Integer> used = new java.util.HashSet<>();
                Iterator<String> keys = map.keys();
                while (keys.hasNext()) {
                    String k = keys.next();
                    int slot = map.optInt(k, -1);
                    if (slot >= AiProfileStore.BYOK_PLACEHOLDER_START
                            && slot < AiProfileStore.BYOK_PLACEHOLDER_MAX) {
                        used.add(slot);
                    }
                }

                int chosen = -1;
                for (int s = AiProfileStore.BYOK_PLACEHOLDER_START; s < AiProfileStore.BYOK_PLACEHOLDER_MAX; s++) {
                    if (!used.contains(s)) {
                        chosen = s;
                        break;
                    }
                }

                // If all 150 slots were previously used, evict an inactive key first.
                if (chosen < 0) {
                    String victimKey = null;
                    int victimSlot = -1;
                    Iterator<String> it = map.keys();
                    while (it.hasNext()) {
                        String k = it.next();
                        if (activeKeys == null || !activeKeys.contains(k)) {
                            int s = map.optInt(k, -1);
                            if (s >= AiProfileStore.BYOK_PLACEHOLDER_START
                                    && s < AiProfileStore.BYOK_PLACEHOLDER_MAX) {
                                victimKey = k;
                                victimSlot = s;
                                break;
                            }
                        }
                    }
                    if (victimKey != null) {
                        map.remove(victimKey);
                        chosen = victimSlot;
                    } else {
                        chosen = AiProfileStore.BYOK_PLACEHOLDER_START;
                    }
                }

                map.put(modelKey, chosen);
                prefs.edit().putString(KEY_SLOT_MAP_JSON, map.toString()).apply();
                return chosen;
            } catch (Exception e) {
                return AiProfileStore.BYOK_PLACEHOLDER_START;
            }
        }
    }

    /**
     * Reverse lookup of {@link #allocateStableByokSlot}: maps a catalog placeholder enum such as
     * {@code MODEL_PLACEHOLDER_M1520} back to its {@code agy-byok::} model key, or {@code null}.
     */
    public static String resolveByokModelKeyForSlot(Context context, int slot) {
        if (context == null || slot <= 0) {
            return null;
        }
        Context app = context.getApplicationContext();
        synchronized (SLOT_MAP_LOCK) {
            try {
                SharedPreferences prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
                String raw = prefs.getString(KEY_SLOT_MAP_JSON, "{}");
                if (TextUtils.isEmpty(raw)) {
                    return null;
                }
                JSONObject map = new JSONObject(raw);
                Iterator<String> keys = map.keys();
                while (keys.hasNext()) {
                    String k = keys.next();
                    if (map.optInt(k, -1) == slot) {
                        return k;
                    }
                }
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    /**
     * Pure helper determining whether {@code language_server} should run in Google OAuth / Hybrid
     * mode rather than Pure BYOK mode. Keeps Pure BYOK gateway injection suppressed both while a
     * Google OAuth token is present and while an in-flight {@code + Add Account} sign-in is pending.
     */
    static boolean shouldUseHybridGoogleMode(boolean hasOAuthToken, boolean pendingAddAccount) {
        return hasOAuthToken || pendingAddAccount;
    }

    /** True when {@code language_server} must boot in local Gateway mode (no Google login needed). */
    static boolean shouldUseLocalGatewayMode(boolean hasOAuthToken, boolean pendingAddAccount) {
        return !shouldUseHybridGoogleMode(hasOAuthToken, pendingAddAccount);
    }

    /** True when the running core was launched in local Gateway (No-Login BYOK) mode. */
    public static boolean isCoreRunningInGatewayMode() {
        return coreRunningInGatewayMode;
    }

    /**
     * True when the local gateway should advertise the synthetic Hybrid Orchestrator so a
     * BYOK-only (no Google account) setup can still pair models across API keys.
     */
    static boolean shouldAdvertiseByokOrchestrator(boolean byokEnabled, int usableProfileCount) {
        return byokEnabled && usableProfileCount > 0;
    }

    /**
     * True when {@code language_server} must route CloudCode traffic through the local
     * {@link CloudCodeHybridProxy} (Hybrid BYOK with at least one usable profile, or an active
     * seamless Google account-switch override). Returning {@code false} in Google-only mode lets
     * {@code language_server} talk directly to Google over Go's native HTTP/2 stack.
     */
    public static boolean shouldUseLocalCloudCodeProxy(boolean hybridMode,
                                                       boolean byokEnabled,
                                                       int usableByokProfileCount,
                                                       boolean hasSwitchedAccountOverride) {
        return hybridMode && ((byokEnabled && usableByokProfileCount > 0) || hasSwitchedAccountOverride);
    }

    /** Context-backed check for {@link #shouldUseLocalCloudCodeProxy(boolean, boolean, int, boolean)}. */
    public static boolean shouldUseLocalCloudCodeProxy(Context context,
                                                       boolean hasSwitchedAccountOverride) {
        if (context == null) {
            return false;
        }
        Context app = context.getApplicationContext();
        boolean hybridMode = isHybridModeActive(app);
        if (!hybridMode) {
            return false;
        }
        if (hasSwitchedAccountOverride) {
            return true;
        }
        JSONObject cfg = getConfig(app);
        if (!cfg.optBoolean("enabled", false)) {
            return false;
        }
        List<AiProfileStore.ProfileSpec> usable = filterUsableSpecs(AiProfileStore.extractSpecs(cfg));
        return shouldUseLocalCloudCodeProxy(true, true, usable.size(), false);
    }

    /**
     * Returns true when a Google OAuth token is present on disk (or an {@code + Add Account}
     * sign-in is pending), so {@code language_server} runs in Google OAuth mode through our
     * local {@link CloudCodeHybridProxy} instead of Pure BYOK mode.
     */
    public static boolean isHybridModeActive(Context context) {
        if (context == null) {
            return false;
        }
        Context app = context.getApplicationContext();
        return shouldUseHybridGoogleMode(
                com.agy.oauth.OAuthTokenStore.hasToken(app),
                com.agy.oauth.GoogleAccountManager.isPendingAddAccount(app));
    }

    /**
     * Returns true when no Google OAuth token is present and Custom API Key (BYOK) mode
     * is enabled as the sole standalone provider.
     */
    public static boolean isPureByokMode(Context context) {
        return !isHybridModeActive(context) && getConfig(context).optBoolean("enabled", false);
    }

    /** Returns true when multi-profile "Combine All" catalog mode is enabled. */
    public static boolean isMultiProviderMode(Context context) {
        JSONObject cfg = getConfig(context);
        return cfg.optBoolean("multiProviderMode", false)
                || "multi".equals(cfg.optString("activeProvider", ""));
    }

    /**
     * Returns enabled, usable BYOK profiles for hybrid CloudCode model injection and routing.
     * In single/pool mode ({@code multiProviderMode == false}), returns only the first healthy
     * active profile so the Model Picker stays uncluttered while failover runs invisibly.
     */
    public static List<AiProfileStore.ProfileSpec> getUsableProfilesForHybrid(Context context) {
        ensureHealthLoaded(context);
        JSONObject cfg = getConfig(context);
        List<AiProfileStore.ProfileSpec> allSpecs = AiProfileStore.extractSpecs(cfg);
        List<AiProfileStore.ProfileSpec> usable = filterUsableSpecs(allSpecs);
        if (usable.isEmpty()) {
            return usable;
        }
        String activeId = cfg.optString("activeProfileId", "");
        boolean multiMode = cfg.optBoolean("multiProviderMode", false)
                || "multi".equals(cfg.optString("activeProvider", ""));
        if (!multiMode) {
            AiProfileStore.ProfileSpec picked = AiProfileStore.selectFirstHealthyProfile(
                    usable, activeId, AiProfileHealth.getInstance(), System.currentTimeMillis());
            return picked != null
                    ? java.util.Collections.singletonList(picked)
                    : java.util.Collections.<AiProfileStore.ProfileSpec>emptyList();
        }
        AiProfileStore.ProfileSpec active = resolveActiveSpec(usable, allSpecs, activeId);
        List<AiProfileStore.ProfileSpec> out = new ArrayList<>();
        if (active != null) {
            out.add(active);
        }
        for (AiProfileStore.ProfileSpec s : usable) {
            if (active == null || !active.id.equals(s.id)) {
                out.add(s);
            }
        }
        return out;
    }

    /**
     * Executes {@code action} with a pre-resolved local CloudCode proxy routing decision bound to
     * the current thread so {@link #applyEnvironment(Context, Map)} uses the exact same boolean as
     * {@code RuntimeManager.coreCommand(boolean)} during a core launch.
     */
    public static void runWithLaunchCloudCodeProxyMode(boolean useLocalCloudCodeProxy, Runnable action) {
        if (action == null) {
            return;
        }
        Boolean prev = LAUNCH_USE_LOCAL_PROXY_OVERRIDE.get();
        LAUNCH_USE_LOCAL_PROXY_OVERRIDE.set(Boolean.valueOf(useLocalCloudCodeProxy));
        try {
            action.run();
        } finally {
            if (prev == null) {
                LAUNCH_USE_LOCAL_PROXY_OVERRIDE.remove();
            } else {
                LAUNCH_USE_LOCAL_PROXY_OVERRIDE.set(prev);
            }
        }
    }

    static Boolean getLaunchCloudCodeProxyModeOverride() {
        return LAUNCH_USE_LOCAL_PROXY_OVERRIDE.get();
    }

    /**
     * Reads the per-boot gateway token published by SystemGatewayServer to
     * {@code <filesDir>/logs/gateway.token}. Mirrors SystemGatewayServer.readPublishedToken
     * fail-safe semantics: returns {@code null} when missing, empty, oversized or unreadable.
     * The file is read on every call so gateway/core restarts pick up the new token.
     */
    static String readPublishedGatewayToken(File filesDir) {
        if (filesDir == null) {
            return null;
        }
        File tokenFile = new File(new File(filesDir, "logs"), "gateway.token");
        if (!tokenFile.isFile()) {
            return null;
        }
        try (java.io.FileInputStream in = new java.io.FileInputStream(tokenFile)) {
            ByteArrayOutputStream baos = new ByteArrayOutputStream(128);
            byte[] buf = new byte[128];
            int n;
            while ((n = in.read(buf)) != -1) {
                baos.write(buf, 0, n);
                if (baos.size() > MAX_GATEWAY_TOKEN_FILE_BYTES) {
                    return null;
                }
            }
            String token = new String(baos.toByteArray(), StandardCharsets.UTF_8).trim();
            return token.isEmpty() ? null : token;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Builds the JSON object accepted by AGY_LLM_GATEWAY_HEADERS for the gateway token. */
    static String buildGatewayAuthHeadersJson(String token) {
        if (token == null) {
            return null;
        }
        String trimmed = token.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c <= 0x20 || c == 0x7f) {
                return null;
            }
        }
        try {
            JSONObject headers = new JSONObject();
            headers.put(GATEWAY_TOKEN_HEADER, trimmed);
            return headers.toString();
        } catch (Exception ignored) {
            return null;
        }
    }

    /** Sets or removes AGY_LLM_GATEWAY_HEADERS depending on whether a safe token is available. */
    static void applyGatewayAuthHeaders(Map<String, String> env, String gatewayToken) {
        if (env == null) {
            return;
        }
        String headers = buildGatewayAuthHeadersJson(gatewayToken);
        if (headers != null && !headers.isEmpty()) {
            env.put("AGY_LLM_GATEWAY_HEADERS", headers);
        } else {
            env.remove("AGY_LLM_GATEWAY_HEADERS");
        }
    }

    /**
     * Pure JVM-testable environment injection shared by every core launch branch.
     * Returns the log message previously emitted inside the synchronized block.
     */
    static String applyEnvironmentState(JSONObject cfg,
                                        boolean hybridMode,
                                        int gwPort,
                                        String gatewayToken,
                                        boolean useLocalProxy,
                                        Map<String, String> env) {
        if (env == null) {
            return "";
        }
        // These optional gateway overrides are never populated by the app; clear any stale values
        // from a reused environment map before choosing the active wire branch.
        env.remove("AGY_LLM_GATEWAY_MODELS");
        env.remove("AGY_LLM_GATEWAY_EXTRA_MODELS");
        env.remove("AGY_LLM_GATEWAY_TIER_PRO");
        env.remove("AGY_LLM_GATEWAY_TIER_FLASH");
        env.remove("AGY_LLM_GATEWAY_TIER_FLASH_LITE");
        if (useLocalProxy) {
            env.put("CLOUD_CODE_URL", "http://127.0.0.1:" + gwPort + "/cloudcode");
        } else {
            env.remove("CLOUD_CODE_URL");
        }
        boolean enabled = cfg != null && cfg.optBoolean("enabled", false);
        List<AiProfileStore.ProfileSpec> allSpecs = AiProfileStore.extractSpecs(cfg);
        List<AiProfileStore.ProfileSpec> usable = filterUsableSpecs(allSpecs);
        if (hybridMode) {
            env.remove("AGY_LLM_GATEWAY_URL");
            env.remove("AGY_LLM_GATEWAY_WIRE_PROTOCOL");
            env.remove("AGY_LLM_GATEWAY_API_KEY");
            env.remove("AGY_LLM_GATEWAY_HEADERS");
            env.remove("GEMINI_API_KEY");
            if (useLocalProxy) {
                return "Configured Hybrid CloudCode Proxy at http://127.0.0.1:" + gwPort
                        + "/cloudcode (BYOK coexistence=" + enabled + ", usableProfiles=" + usable.size() + ")";
            }
            return "Configured Direct Google HTTP/2 mode (bypassing local CloudCode proxy)";
        } else if (!enabled || usable.isEmpty()) {
            // No Google token and no usable key yet: still boot in Gateway mode so the
            // app is reachable without Google login (user adds a BYOK key afterwards).
            String setupUrl = "http://127.0.0.1:" + gwPort + "/v1";
            env.put("AGY_LLM_GATEWAY_URL", setupUrl);
            env.put("AGY_LLM_GATEWAY_WIRE_PROTOCOL", "openai");
            env.put("AGY_LLM_GATEWAY_API_KEY", "agy-local-byok-setup");
            applyGatewayAuthHeaders(env, gatewayToken);
            env.remove("GEMINI_API_KEY");
            return "Configured No-Login BYOK Setup Gateway at " + setupUrl
                    + " (enabled=" + enabled + ", usableProfiles=" + usable.size() + ")";
        } else {
            AiProfileStore.ProfileSpec activeSpec = resolveActiveSpec(
                    usable, allSpecs, cfg.optString("activeProfileId", ""));
            boolean autoFailover = cfg.optBoolean("autoFailover", true);
            boolean multiMode = cfg.optBoolean("multiProviderMode", false)
                    || "multi".equals(cfg.optString("activeProvider", ""));

            if (AiProfileStore.shouldUseNativeGenAiGateway(usable, activeSpec, autoFailover, multiMode)) {
                String localGenAiUrl = "http://127.0.0.1:" + gwPort;
                env.put("AGY_LLM_GATEWAY_URL", localGenAiUrl);
                env.put("AGY_LLM_GATEWAY_WIRE_PROTOCOL", "genai");
                env.put("AGY_LLM_GATEWAY_API_KEY", "agy-local-genai-router");
                applyGatewayAuthHeaders(env, gatewayToken);
                if (activeSpec != null && !activeSpec.apiKey.isEmpty()) {
                    env.put("GEMINI_API_KEY", activeSpec.apiKey);
                } else {
                    env.remove("GEMINI_API_KEY");
                }
                return "Configured Native GenAI Gateway at " + localGenAiUrl
                        + " (active profile: " + (activeSpec != null ? activeSpec.name : "none") + ")";
            } else {
                String localOpenAiUrl = "http://127.0.0.1:" + gwPort + "/v1";
                env.put("AGY_LLM_GATEWAY_URL", localOpenAiUrl);
                env.put("AGY_LLM_GATEWAY_WIRE_PROTOCOL", "openai");
                env.put("AGY_LLM_GATEWAY_API_KEY", multiMode ? "agy-local-multi-router" : "agy-local-router");
                applyGatewayAuthHeaders(env, gatewayToken);
                env.remove("GEMINI_API_KEY");
                return "Configured Local AI Failover Gateway at " + localOpenAiUrl
                        + " (profiles=" + usable.size() + ", multi=" + multiMode + ")";
            }
        }
    }

    /**
     * Injects AGY_LLM_GATEWAY_* / GEMINI_API_KEY environment variables before
     * language_server starts.
     */
    public static void applyEnvironment(Context context, Map<String, String> env) {
        applyEnvironment(context, env, LAUNCH_USE_LOCAL_PROXY_OVERRIDE.get());
    }

    /**
     * Injects environment variables using a pre-resolved CloudCode proxy routing
     * decision from {@code CoreLauncher.launch()}.
     */
    public static void applyEnvironment(Context context, Map<String, String> env, boolean useLocalCloudCodeProxy) {
        applyEnvironment(context, env, Boolean.valueOf(useLocalCloudCodeProxy));
    }

    private static void applyEnvironment(Context context, Map<String, String> env, Boolean forcedUseLocalProxy) {
        try {
            Context appContext = context.getApplicationContext();
            ensureHealthLoaded(appContext);
            boolean hybridMode = isHybridModeActive(appContext);
            coreRunningInGatewayMode = !hybridMode;
            Boolean resolvedUseLocalProxy = null;
            synchronized (AiModelManager.class) {
                JSONObject cfg = getConfig(appContext);

                int gwPort = resolveGatewayPort(appContext);
                boolean enabled = cfg.optBoolean("enabled", false);
                List<AiProfileStore.ProfileSpec> allSpecs = AiProfileStore.extractSpecs(cfg);
                List<AiProfileStore.ProfileSpec> usable = filterUsableSpecs(allSpecs);
                boolean useLocalProxy = forcedUseLocalProxy != null
                        ? forcedUseLocalProxy.booleanValue()
                        : shouldUseLocalCloudCodeProxy(
                                hybridMode, enabled, usable.size(),
                                CloudCodeHybridProxy.hasSwitchedAccountOverride());
                resolvedUseLocalProxy = Boolean.valueOf(useLocalProxy);
                File filesDir = null;
                try {
                    filesDir = appContext != null ? appContext.getFilesDir() : null;
                } catch (Throwable ignored) {
                }
                String gatewayToken = readPublishedGatewayToken(filesDir);
                String logMessage = applyEnvironmentState(
                        cfg, hybridMode, gwPort, gatewayToken, useLocalProxy, env);
                if (logMessage != null && !logMessage.isEmpty()) {
                    Log.i(TAG, logMessage);
                }
            }
            // Record outside synchronized (AiModelManager.class) to preserve global lock order
            // (CLOUD_CODE_URL_LOCK -> AiModelManager.class) and avoid any AB-BA deadlock.
            if (resolvedUseLocalProxy != null) {
                CloudCodeHybridProxy.setCoreRoutedThroughProxy(resolvedUseLocalProxy.booleanValue());
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to apply AI environment: " + e.getMessage());
        }
    }

    public static List<AiProfileStore.ProfileSpec> filterUsableSpecs(List<AiProfileStore.ProfileSpec> allSpecs) {
        List<AiProfileStore.ProfileSpec> out = new ArrayList<>();
        if (allSpecs != null) {
            for (AiProfileStore.ProfileSpec s : allSpecs) {
                if (AiProfileStore.isUsableProfile(s)) {
                    out.add(s);
                }
            }
        }
        return out;
    }

    private static AiProfileStore.ProfileSpec resolveActiveSpec(List<AiProfileStore.ProfileSpec> usable,
                                                                List<AiProfileStore.ProfileSpec> allSpecs,
                                                                String activeProfileId) {
        if (usable != null && !usable.isEmpty()) {
            if (activeProfileId != null && !activeProfileId.isEmpty()) {
                for (AiProfileStore.ProfileSpec s : usable) {
                    if (activeProfileId.equals(s.id)) return s;
                }
            }
            return usable.get(0);
        }
        if (activeProfileId != null && !activeProfileId.isEmpty() && allSpecs != null) {
            for (AiProfileStore.ProfileSpec s : allSpecs) {
                if (activeProfileId.equals(s.id) && s.enabled) return s;
            }
        }
        return (allSpecs != null && !allSpecs.isEmpty()) ? allSpecs.get(0) : null;
    }

    /**
     * Resolves the synthetic orchestrator model to a real configured model ID. Prefers the
     * active usable profile when it has enabled models, otherwise scans usable profiles so an
     * empty active profile does not mask other configured keys.
     */
    static String resolveOrchestratorModelId(JSONObject cfg,
                                             List<AiProfileStore.ProfileSpec> allSpecs,
                                             List<AiProfileStore.ProfileSpec> usable) {
        String activeId = cfg != null ? cfg.optString("activeProfileId", "") : "";
        AiProfileStore.ProfileSpec active = resolveActiveSpec(usable, allSpecs, activeId);
        if (active != null && !active.enabledModelIds.isEmpty()) {
            return active.enabledModelIds.get(0);
        }
        if (usable != null) {
            for (AiProfileStore.ProfileSpec s : usable) {
                if (s != null && !s.enabledModelIds.isEmpty()) {
                    return s.enabledModelIds.get(0);
                }
            }
        }
        return null;
    }

    /** Extracts the model segment (including any {@code profileId::} prefix) from a GenAI path. */
    static String extractGatewayGenAiModelFromPath(String cleanPath) {
        if (cleanPath == null) {
            return "";
        }
        int idx = cleanPath.indexOf("/models/");
        if (idx < 0) {
            return "";
        }
        String rest = cleanPath.substring(idx + "/models/".length());
        int qIdx = rest.indexOf('?');
        if (qIdx >= 0) {
            rest = rest.substring(0, qIdx);
        }
        int slashIdx = rest.indexOf('/');
        if (slashIdx >= 0) {
            rest = rest.substring(0, slashIdx);
        }
        int actionColon = findGenAiActionColon(rest);
        if (actionColon >= 0) {
            rest = rest.substring(0, actionColon);
        }
        return rest.trim();
    }

    /** Rewrites the model segment in a GenAI path, preserving {@code :action} and query string. */
    static String rewriteGatewayGenAiModelInPath(String cleanPath, String newModelId) {
        if (cleanPath == null || newModelId == null || newModelId.trim().isEmpty()) {
            return cleanPath;
        }
        int idx = cleanPath.indexOf("/models/");
        if (idx < 0) {
            return cleanPath;
        }
        int modelStart = idx + "/models/".length();
        int qIdx = cleanPath.indexOf('?', modelStart);
        int slashIdx = cleanPath.indexOf('/', modelStart);
        int segmentEnd = cleanPath.length();
        if (qIdx >= 0 && qIdx < segmentEnd) segmentEnd = qIdx;
        if (slashIdx >= 0 && slashIdx < segmentEnd) segmentEnd = slashIdx;
        String segment = cleanPath.substring(modelStart, segmentEnd);
        int actionColon = findGenAiActionColon(segment);
        int modelEnd = actionColon >= 0 ? modelStart + actionColon : segmentEnd;
        return cleanPath.substring(0, modelStart) + newModelId.trim() + cleanPath.substring(modelEnd);
    }

    private static int findGenAiActionColon(String segment) {
        if (segment == null || segment.isEmpty()) {
            return -1;
        }
        int lastColon = segment.lastIndexOf(':');
        if (lastColon <= 0) {
            return -1;
        }
        // A trailing ':' belonging to the '::' profile separator is not an action delimiter.
        if (segment.charAt(lastColon - 1) == ':') {
            return -1;
        }
        return lastColon;
    }

    private static String normalizeWireProtocol(String rawProtocol, String providerId) {
        return AiProfileStore.normalizeWireProtocol(rawProtocol, providerId);
    }

    private static boolean isKeylessAllowedProvider(String pid) {
        return AiProfileStore.isKeylessAllowed(pid);
    }

    static void appendProfileModels(JSONArray modelList,
                                    AiProfileStore.ProfileSpec spec,
                                    boolean prefixWithProfileId) throws Exception {
        if (spec == null || spec.rawJson == null) return;
        JSONArray mArr = spec.rawJson.optJSONArray("models");
        if (mArr == null) return;
        boolean isLocalProfile = CloudCodeHybridProxy.isLocalProfile(spec);
        boolean compactLocal = CloudCodeHybridProxy.shouldCompactLocalPrompt(spec);
        for (int i = 0; i < mArr.length(); i++) {
            JSONObject m = mArr.optJSONObject(i);
            if (m == null || !m.optBoolean("enabled", true)) continue;
            String rawId = m.optString("modelId", "").trim();
            if (rawId.isEmpty()) continue;
            String disp = m.optString("displayName", rawId).trim();
            String finalId = prefixWithProfileId ? (spec.id + "::" + rawId) : rawId;
            String finalDisp = prefixWithProfileId ? (disp + " [" + spec.name + "]") : disp;
            long realMaxTokens = m.optLong("maxTokens", isLocalProfile ? 8192L : 128000L);
            long catalogMaxTokens = CloudCodeHybridProxy.resolveCatalogMaxTokens(
                    realMaxTokens, isLocalProfile, compactLocal);
            long defaultMaxOut = isLocalProfile
                    ? Math.min(4096L, Math.max(512L, realMaxTokens / 2L))
                    : 16384L;
            modelList.put(buildGatewayModelEntry(
                    finalId,
                    finalDisp,
                    m.optBoolean("supportsThinking", false),
                    catalogMaxTokens,
                    capPublishedMaxOutputTokens(m.optLong("maxOutputTokens", defaultMaxOut), catalogMaxTokens)
            ));
        }
    }

    /**
     * language_server computes MaxTokenLimit = contextWindow - 40000 and requires
     * MaxTokenLimit <= contextWindow - maxOutputTokens, i.e. maxOutputTokens <= 40000.
     * Every published/stored maxOutputTokens is therefore hard-capped at 32768 and never
     * above the model's maxTokens; <= 0 falls back to 16384.
     */
    static long capPublishedMaxOutputTokens(long maxOutputTokens, long maxTokens) {
        long effectiveMaxTokens = maxTokens > 0L ? maxTokens : 128000L;
        long desired = maxOutputTokens > 0L ? maxOutputTokens : 16384L;
        return Math.min(Math.min(desired, effectiveMaxTokens), 32768L);
    }

    private static JSONObject buildGatewayModelEntry(String modelId, String displayName,
                                                     boolean supportsThinking,
                                                     long maxTokens, long maxOutputTokens) throws Exception {
        JSONObject entry = new JSONObject();
        entry.put("modelId", modelId);
        entry.put("displayName", displayName.isEmpty() ? modelId : displayName);
        entry.put("supportsThinking", supportsThinking);
        entry.put("maxTokens", maxTokens > 0 ? maxTokens : 128000L);
        entry.put("maxOutputTokens", capPublishedMaxOutputTokens(maxOutputTokens, maxTokens));
        if (supportsThinking) {
            entry.put("thinkingBudget", 16384L);
        }
        JSONObject mime = new JSONObject();
        mime.put("text/plain", true);
        mime.put("image/png", true);
        mime.put("image/jpeg", true);
        mime.put("image/webp", true);
        mime.put("application/pdf", true);
        entry.put("supportedMimeTypes", mime);
        return entry;
    }

    public static int resolveGatewayPort(Context context) {
        try {
            File pFile = new File(context.getFilesDir(), "logs/gateway.port");
            if (pFile.isFile()) {
                try (java.io.FileInputStream fis = new java.io.FileInputStream(pFile)) {
                    byte[] buf = new byte[32];
                    int n = fis.read(buf);
                    if (n > 0) {
                        int parsed = Integer.parseInt(new String(buf, 0, n, StandardCharsets.UTF_8).trim());
                        if (parsed > 0) return parsed;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return BuildConfig.GATEWAY_PORT;
    }

    /**
     * Resolves the /models discovery endpoint URL for any baseUrl and wireProtocol.
     */
    public static String resolveModelsEndpointUrl(String rawBaseUrl, String wireProtocol, String providerId) {
        String cleanUrl = rawBaseUrl != null ? rawBaseUrl.trim() : "";
        while (cleanUrl.endsWith("/")) {
            cleanUrl = cleanUrl.substring(0, cleanUrl.length() - 1);
        }
        if (cleanUrl.endsWith("/chat/completions")) {
            cleanUrl = cleanUrl.substring(0, cleanUrl.length() - "/chat/completions".length());
        } else if (cleanUrl.endsWith("/messages")) {
            cleanUrl = cleanUrl.substring(0, cleanUrl.length() - "/messages".length());
        }
        while (cleanUrl.endsWith("/")) {
            cleanUrl = cleanUrl.substring(0, cleanUrl.length() - 1);
        }
        if (cleanUrl.endsWith("/models")) {
            return cleanUrl;
        }
        String proto = normalizeWireProtocol(wireProtocol, providerId);
        if ("genai".equals(proto) && !cleanUrl.endsWith("/openai")) {
            if (cleanUrl.endsWith("/v1beta")) {
                return cleanUrl + "/models?pageSize=100";
            }
            return cleanUrl + "/v1beta/models?pageSize=100";
        }
        if (cleanUrl.endsWith("/v1") || cleanUrl.endsWith("/openai")
                || cleanUrl.endsWith("/v1beta") || cleanUrl.endsWith("/anthropic")) {
            return cleanUrl + "/models";
        }
        return cleanUrl + "/v1/models";
    }

    /**
     * Resolves the OpenAI /v1/chat/completions endpoint URL for a given baseUrl.
     */
    public static String resolveOpenAiChatUrl(String rawBaseUrl, String providerId, String wireProtocol) {
        String baseUrl = rawBaseUrl != null ? rawBaseUrl.trim() : "";
        while (baseUrl.endsWith("/")) {
            baseUrl = baseUrl.substring(0, baseUrl.length() - 1);
        }
        if (baseUrl.endsWith("/chat/completions")) {
            return baseUrl;
        }
        if (baseUrl.endsWith("/messages")) {
            baseUrl = baseUrl.substring(0, baseUrl.length() - "/messages".length());
        }
        if (("gemini".equals(providerId) || "genai".equals(wireProtocol)) && !baseUrl.contains("/openai")) {
            if (baseUrl.endsWith("/v1beta")) {
                return baseUrl + "/openai/chat/completions";
            }
            return baseUrl + "/v1beta/openai/chat/completions";
        }
        if (baseUrl.endsWith("/v1") || baseUrl.endsWith("/openai") || baseUrl.endsWith("/v1beta")) {
            return baseUrl + "/chat/completions";
        }
        return baseUrl + "/v1/chat/completions";
    }

    /**
     * Resolves the Anthropic /v1/messages endpoint URL for a given baseUrl.
     */
    public static String resolveAnthropicMessagesUrl(String rawBaseUrl) {
        String baseUrl = rawBaseUrl != null ? rawBaseUrl.trim() : "";
        while (baseUrl.endsWith("/")) {
            baseUrl = baseUrl.substring(0, baseUrl.length() - 1);
        }
        if (baseUrl.endsWith("/messages")) {
            return baseUrl;
        }
        if (baseUrl.endsWith("/chat/completions")) {
            baseUrl = baseUrl.substring(0, baseUrl.length() - "/chat/completions".length());
        }
        if (baseUrl.endsWith("/v1") || baseUrl.endsWith("/v1beta") || baseUrl.endsWith("/anthropic")) {
            return baseUrl + "/messages";
        }
        return baseUrl + "/v1/messages";
    }

    /**
     * Tests an API Key and fetches available models from the provider's endpoint.
     * Supports fallback live message probes for custom Anthropic/OpenAI endpoints that do not expose GET /v1/models.
     */
    public static String fetchModelsFromProvider(String providerId, String baseUrl,
                                                 String apiKey, String wireProtocol) {
        return fetchModelsFromProviderInternal(providerId, baseUrl, apiKey, wireProtocol, 10000, 15000);
    }

    private static String fetchModelsFromProviderInternal(String providerId, String baseUrl,
                                                          String apiKey, String wireProtocol,
                                                          int connectTimeoutMs, int readTimeoutMs) {
        JSONObject result = new JSONObject();
        HttpURLConnection conn = null;
        try {
            String cleanUrl = baseUrl != null ? baseUrl.trim() : "";
            while (cleanUrl.endsWith("/")) {
                cleanUrl = cleanUrl.substring(0, cleanUrl.length() - 1);
            }
            if (cleanUrl.isEmpty()) {
                result.put("ok", false);
                result.put("error", "Base URL cannot be empty");
                return result.toString();
            }

            String proto = normalizeWireProtocol(wireProtocol, providerId);
            boolean isGenAi = "genai".equals(proto) && !cleanUrl.endsWith("/openai");
            boolean isAnthropic = "anthropic".equals(proto)
                    || "anthropic".equalsIgnoreCase(providerId)
                    || "custom_anthropic".equalsIgnoreCase(providerId);
            String targetUrl = resolveModelsEndpointUrl(cleanUrl, proto, providerId);

            conn = (HttpURLConnection) new URL(targetUrl).openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(connectTimeoutMs);
            conn.setReadTimeout(readTimeoutMs);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("User-Agent", "Antigravity-Android/2.0");

            String key = apiKey != null ? apiKey.trim() : "";
            if (isGenAi) {
                if (!key.isEmpty()) {
                    conn.setRequestProperty("x-goog-api-key", key);
                }
            } else if (isAnthropic) {
                conn.setRequestProperty("anthropic-version", "2023-06-01");
                if (!key.isEmpty()) {
                    conn.setRequestProperty("x-api-key", key);
                    conn.setRequestProperty("Authorization", "Bearer " + key);
                }
            } else if (!key.isEmpty()) {
                conn.setRequestProperty("Authorization", "Bearer " + key);
            }

            int status = conn.getResponseCode();
            InputStream in = (status >= 200 && status < 300) ? conn.getInputStream() : conn.getErrorStream();
            String body = readStreamToString(in);

            if (status < 200 || status >= 300) {
                // Many custom Anthropic/OpenAI proxies only expose POST /v1/messages or /v1/chat/completions
                // and return 404/405/400/501 on GET /v1/models. Try a live endpoint probe in that case.
                if (status != 401 && status != 403) {
                    if (isAnthropic) {
                        JSONObject probe = probeAnthropicEndpoint(cleanUrl, key);
                        if (probe.optBoolean("ok", false)) {
                            return probe.toString();
                        }
                    } else if (!isGenAi && ("custom".equalsIgnoreCase(providerId) || status == 404 || status == 405)) {
                        JSONObject probe = probeOpenAiEndpoint(cleanUrl, key, providerId, proto);
                        if (probe.optBoolean("ok", false)) {
                            return probe.toString();
                        }
                    }
                }
                result.put("ok", false);
                result.put("status", status);
                result.put("error", "HTTP " + status + ": " + formatHttpErrorPreview(body));
                return result.toString();
            }

            JSONArray discovered = new JSONArray();
            boolean isLoopback = isLoopbackBaseUrl(cleanUrl);
            long liveServerCtx = (!isGenAi && !isAnthropic && isLoopback)
                    ? fetchLlamaServerPropsContext(cleanUrl, key) : 0L;
            String trimmedBody = body != null ? body.trim() : "";
            if (trimmedBody.startsWith("[")) {
                JSONArray rawArr = new JSONArray(trimmedBody);
                parseOpenAiOrAnthropicModelArray(rawArr, discovered, isAnthropic, isLoopback, liveServerCtx);
            } else {
                JSONObject json = new JSONObject(trimmedBody.isEmpty() ? "{}" : trimmedBody);
                if (json.has("models") && json.optJSONArray("models") != null) {
                    // Gemini /v1beta/models format
                    JSONArray arr = json.optJSONArray("models");
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject item = arr.optJSONObject(i);
                        if (item == null) continue;
                        String name = item.optString("name", item.optString("id", ""));
                        if (name.startsWith("models/")) {
                            name = name.substring("models/".length());
                        }
                        if (name.isEmpty() || isNonChatModel(name)) continue;
                        JSONArray methods = item.optJSONArray("supportedGenerationMethods");
                        if (methods != null) {
                            boolean supportsGen = false;
                            for (int m = 0; m < methods.length(); m++) {
                                String method = methods.optString(m, "");
                                if ("generateContent".equals(method) || "streamGenerateContent".equals(method)) {
                                    supportsGen = true;
                                    break;
                                }
                            }
                            if (!supportsGen) continue;
                        }
                        String disp = item.optString("displayName", item.optString("display_name", name));
                        boolean thinking = item.optBoolean("thinking", false)
                                || isReasoningModelId(name);
                        JSONObject mObj = new JSONObject();
                        mObj.put("modelId", name);
                        mObj.put("displayName", disp);
                        mObj.put("supportsThinking", thinking);
                        mObj.put("enabled", true);
                        long gInputLimit = item.optLong("inputTokenLimit", 1048576L);
                        mObj.put("maxTokens", gInputLimit);
                        mObj.put("maxOutputTokens", capPublishedMaxOutputTokens(
                                item.optLong("outputTokenLimit", 65536L), gInputLimit));
                        JSONArray gEfforts = new JSONArray();
                        if (thinking) {
                            String nLower = name.toLowerCase(java.util.Locale.US);
                            if (nLower.contains("2.5") || nLower.contains("3") || nLower.contains("flash")) {
                                gEfforts.put("none");
                            }
                            gEfforts.put("low");
                            gEfforts.put("medium");
                            gEfforts.put("high");
                            mObj.put("defaultEffort", "medium");
                        }
                        mObj.put("supportedEfforts", gEfforts);
                        discovered.put(mObj);
                    }
                } else if (json.has("data") && json.optJSONArray("data") != null) {
                    // OpenAI & Anthropic /v1/models format
                    parseOpenAiOrAnthropicModelArray(json.optJSONArray("data"), discovered, isAnthropic, isLoopback, liveServerCtx);
                }
            }

            result.put("ok", true);
            result.put("models", discovered);
            return result.toString();
        } catch (Exception e) {
            try {
                result.put("ok", false);
                result.put("error", e.getMessage() != null ? e.getMessage() : e.toString());
            } catch (Exception ignored) {
            }
            return result.toString();
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    private static List<String> extractEffortsFromModelJson(JSONObject item) {
        if (item == null) {
            return java.util.Collections.emptyList();
        }
        JSONObject caps = item.optJSONObject("capabilities");
        JSONObject reasoningObj = item.optJSONObject("reasoning");
        JSONArray src = null;
        if (caps != null) {
            src = caps.optJSONArray("efforts");
            if (src == null) src = caps.optJSONArray("supported_efforts");
        }
        if (src == null && reasoningObj != null) {
            src = reasoningObj.optJSONArray("supported_efforts");
            if (src == null) src = reasoningObj.optJSONArray("efforts");
        }
        if (src == null) src = item.optJSONArray("supported_efforts");
        if (src == null) src = item.optJSONArray("efforts");
        if (src == null) src = item.optJSONArray("reasoning_efforts");
        if (src == null || src.length() == 0) {
            return java.util.Collections.emptyList();
        }
        List<String> raw = new ArrayList<>();
        for (int i = 0; i < src.length(); i++) {
            String val = src.optString(i, "").trim();
            if (!val.isEmpty()) {
                raw.add(val);
            }
        }
        return AiProfileStore.canonicalizeEfforts(raw);
    }

    private static boolean containsStringInJsonArray(JSONArray arr, String targetLower) {
        if (arr == null || targetLower == null) {
            return false;
        }
        for (int i = 0; i < arr.length(); i++) {
            String s = arr.optString(i, "").trim().toLowerCase(java.util.Locale.US);
            if (targetLower.equals(s)) {
                return true;
            }
        }
        return false;
    }

    static boolean isLoopbackBaseUrl(String baseUrl) {
        if (baseUrl == null) return false;
        String trimmed = baseUrl.trim();
        if (trimmed.isEmpty()) return false;
        String candidate = trimmed.contains("://") ? trimmed : ("http://" + trimmed);
        try {
            URL u = new URL(candidate);
            String proto = u.getProtocol();
            if (!"http".equalsIgnoreCase(proto) && !"https".equalsIgnoreCase(proto)) {
                return false;
            }
            String host = u.getHost();
            if (host != null) {
                String h = host.trim().toLowerCase(java.util.Locale.US);
                return "127.0.0.1".equals(h) || "localhost".equals(h) || "[::1]".equals(h) || "::1".equals(h);
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private static String extractOriginUrl(String baseUrl) {
        try {
            URL u = new URL(baseUrl.trim());
            int port = u.getPort();
            return u.getProtocol() + "://" + u.getHost() + (port >= 0 ? (":" + port) : "");
        } catch (Exception ignored) {
            return baseUrl != null ? baseUrl.trim() : "";
        }
    }

    static boolean inferLoopbackVisionModel(String modelId) {
        if (modelId == null || modelId.isEmpty()) return false;
        String lower = modelId.toLowerCase(java.util.Locale.US);
        // Tiny Gemma 3 variants (270M/1B) are text-only.
        if (lower.contains("gemma-3-1b") || lower.contains("gemma-3-270m")) {
            return false;
        }
        boolean hasVlToken = lower.equals("vl")
                || lower.contains("-vl")
                || lower.contains("_vl")
                || lower.contains("/vl")
                || lower.startsWith("vl-")
                || lower.startsWith("vl_")
                || lower.contains("internvl")
                || lower.contains("glm-4v");
        return hasVlToken
                || lower.contains("vision")
                || lower.contains("llava")
                || lower.contains("minicpm-v")
                || lower.contains("pixtral")
                || lower.contains("gemma-3")
                || lower.contains("gemma-4");
    }

    static long fetchLlamaServerPropsContext(String baseUrl) {
        return fetchLlamaServerPropsContext(baseUrl, null);
    }

    static long fetchLlamaServerPropsContext(String baseUrl, String apiKey) {
        if (!isLoopbackBaseUrl(baseUrl)) return 0L;
        HttpURLConnection conn = null;
        try {
            String propsUrl = extractOriginUrl(baseUrl) + "/props";
            conn = (HttpURLConnection) new URL(propsUrl).openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(2000);
            conn.setReadTimeout(3000);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("User-Agent", "Antigravity-Android/2.0");
            if (apiKey != null && !apiKey.trim().isEmpty()) {
                conn.setRequestProperty("Authorization", "Bearer " + apiKey.trim());
            }
            int status = conn.getResponseCode();
            if (status < 200 || status >= 300) return 0L;
            String body = readStreamToString(conn.getInputStream(), 1024 * 1024);
            if (body == null || body.trim().isEmpty()) return 0L;
            JSONObject obj = new JSONObject(body);
            JSONObject dgs = obj.optJSONObject("default_generation_settings");
            long ctx = dgs != null ? dgs.optLong("n_ctx", 0L) : 0L;
            if (ctx <= 0L) ctx = obj.optLong("n_ctx", 0L);
            return ctx > 0L ? ctx : 0L;
        } catch (Exception ignored) {
            return 0L;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static long firstPositiveLong(JSONObject obj, String... keys) {
        if (obj == null || keys == null) return 0L;
        for (String k : keys) {
            long v = obj.optLong(k, 0L);
            if (v > 0L) return v;
        }
        return 0L;
    }

    private static void parseOpenAiOrAnthropicModelArray(JSONArray arr, JSONArray discovered,
                                                         boolean isAnthropic) throws Exception {
        parseOpenAiOrAnthropicModelArray(arr, discovered, isAnthropic, false, 0L);
    }

    static void parseOpenAiOrAnthropicModelArray(JSONArray arr, JSONArray discovered,
                                                 boolean isAnthropic, boolean isLoopback,
                                                 long liveServerCtx) throws Exception {
        if (arr == null) return;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject item = arr.optJSONObject(i);
            if (item == null) continue;
            String id = item.optString("id", item.optString("modelId", "")).trim();
            if (id.isEmpty() || isNonChatModel(id)) continue;
            String disp = item.optString("display_name",
                    item.optString("name", item.optString("displayName", id))).trim();
            if (disp.isEmpty()) disp = id;

            List<String> efforts = extractEffortsFromModelJson(item);
            JSONObject caps = item.optJSONObject("capabilities");
            JSONObject reasoningObj = item.optJSONObject("reasoning");
            JSONArray supportedParams = item.optJSONArray("supported_parameters");

            String apiDefault = "";
            if (caps != null) apiDefault = caps.optString("default_effort", "");
            if (apiDefault.isEmpty() && reasoningObj != null) apiDefault = reasoningObj.optString("default_effort", "");
            if (apiDefault.isEmpty()) apiDefault = item.optString("default_effort", "");
            String defEffort = AiProfileStore.pickDefaultEffort(efforts, apiDefault);

            boolean hasNonNoneEffort = false;
            for (String e : efforts) {
                if (!"none".equals(e)) {
                    hasNonNoneEffort = true;
                    break;
                }
            }
            boolean explicitCapNoReasoning = caps != null
                    && caps.has("reasoning_text")
                    && !caps.optBoolean("reasoning_text", false)
                    && efforts.isEmpty();
            boolean apiSupportsReasoning = hasNonNoneEffort
                    || (caps != null && (caps.optBoolean("reasoning_text", false) || caps.optBoolean("reasoning", false)))
                    || (reasoningObj != null && reasoningObj.optBoolean("mandatory", false))
                    || containsStringInJsonArray(supportedParams, "reasoning")
                    || containsStringInJsonArray(supportedParams, "reasoning_effort");
            boolean thinking = apiSupportsReasoning || (!explicitCapNoReasoning && isReasoningModelId(id));

            long defaultCtx = isLoopback ? 8192L : ((isAnthropic || id.contains("claude")) ? 200000L : 128000L);
            long defaultOut = 16384L;
            if (id.contains("claude-sonnet-4") || id.contains("claude-3-7") || id.contains("claude-haiku-4")) {
                defaultOut = 64000L;
            } else if (id.contains("claude-opus-4")) {
                defaultOut = 32000L;
            } else if (id.contains("claude-3-5")) {
                defaultOut = 8192L;
            }
            JSONObject meta = item.optJSONObject("meta");
            long maxTokens = 0L;
            if (liveServerCtx > 0L) {
                maxTokens = liveServerCtx;
            } else if (item.optLong("n_ctx", 0L) > 0L) {
                maxTokens = item.optLong("n_ctx", 0L);
            } else if (meta != null && meta.optLong("n_ctx_train", 0L) > 0L) {
                maxTokens = meta.optLong("n_ctx_train", 0L);
            } else {
                maxTokens = firstPositiveLong(item,
                        "context_window", "contextWindow", "max_context_window",
                        "context_length", "max_context_length", "max_input_tokens", "maxTokens");
            }
            long effectiveMaxTokens = maxTokens > 0L ? maxTokens : defaultCtx;
            long loopbackDefaultOut = Math.min(4096L, Math.max(512L, effectiveMaxTokens / 2L));
            long fallbackOut = isLoopback ? loopbackDefaultOut : defaultOut;
            long rawMaxOut = firstPositiveLong(item,
                    "max_output_tokens", "max_completion_tokens", "maxOutputTokens");
            // language_server requires maxOutputTokens <= 40000 (MaxTokenLimit = ctx - 40000 must fit), so hard-cap at 32768.
            long effectiveMaxOut = Math.min(Math.min(rawMaxOut > 0L ? rawMaxOut : fallbackOut, effectiveMaxTokens), 32768L);

            boolean supportsImages;
            if (item.has("supportsImages")) {
                supportsImages = item.optBoolean("supportsImages", false);
            } else if (caps != null && caps.has("vision")) {
                supportsImages = caps.optBoolean("vision", false);
            } else if (caps != null && caps.has("images")) {
                supportsImages = caps.optBoolean("images", false);
            } else if (isLoopback) {
                supportsImages = inferLoopbackVisionModel(id);
            } else {
                supportsImages = true;
            }

            JSONObject mObj = new JSONObject();
            mObj.put("modelId", id);
            mObj.put("displayName", disp);
            mObj.put("supportsThinking", thinking);
            mObj.put("supportsImages", supportsImages);
            mObj.put("enabled", i < 15); // enable first 15 by default so catalog isn't flooded
            mObj.put("maxTokens", effectiveMaxTokens);
            mObj.put("maxOutputTokens", effectiveMaxOut);
            if (liveServerCtx > 0L) {
                mObj.put("liveServerCtx", true);
            }
            JSONArray effortsArr = new JSONArray();
            for (String ef : efforts) {
                effortsArr.put(ef);
            }
            mObj.put("supportedEfforts", effortsArr);
            if (!defEffort.isEmpty()) {
                mObj.put("defaultEffort", defEffort);
            }
            discovered.put(mObj);
        }
    }

    private static boolean isReasoningModelId(String id) {
        if (id == null) return false;
        String lower = id.toLowerCase();
        return lower.contains("o1") || lower.contains("o3") || lower.contains("o4")
                || lower.contains("reasoner") || lower.contains("-r1") || lower.contains("/r1")
                || lower.contains("qwq") || lower.contains("thinking")
                || lower.contains("claude-3-7") || lower.contains("claude-sonnet-4")
                || lower.contains("claude-opus-4") || lower.contains("claude-4")
                || lower.contains("gemini-2.5") || lower.contains("gemini-3")
                || lower.contains("grok-3-mini");
    }

    /**
     * Fallback live probe for custom Anthropic endpoints that only implement POST /v1/messages
     * and do not expose GET /v1/models.
     */
    private static JSONObject probeAnthropicEndpoint(String baseUrl, String apiKey) {
        JSONObject res = new JSONObject();
        HttpURLConnection conn = null;
        try {
            String messagesUrl = resolveAnthropicMessagesUrl(baseUrl);
            JSONObject payload = new JSONObject();
            payload.put("model", "claude-sonnet-4-20250514");
            payload.put("max_tokens", 1);
            JSONArray msgs = new JSONArray();
            JSONObject u = new JSONObject();
            u.put("role", "user");
            u.put("content", "ping");
            msgs.put(u);
            payload.put("messages", msgs);

            byte[] bytes = payload.toString().getBytes(StandardCharsets.UTF_8);
            conn = (HttpURLConnection) new URL(messagesUrl).openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(15000);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("User-Agent", "Antigravity-Android/2.0");
            conn.setRequestProperty("anthropic-version", "2023-06-01");
            if (apiKey != null && !apiKey.isEmpty()) {
                conn.setRequestProperty("x-api-key", apiKey);
                conn.setRequestProperty("Authorization", "Bearer " + apiKey);
            }
            try (OutputStream os = conn.getOutputStream()) {
                os.write(bytes);
                os.flush();
            }

            int status = conn.getResponseCode();
            InputStream in = (status >= 200 && status < 300) ? conn.getInputStream() : conn.getErrorStream();
            String body = readStreamToString(in);

            // HTTP 200 means full success; HTTP 400 with "model" / "not_found_error" on custom proxy
            // (where the proxy maps its own model IDs) also proves the endpoint & auth succeeded!
            boolean authOk = (status >= 200 && status < 300)
                    || (status == 400 && (body.contains("model") || body.contains("invalid_request_error") || body.contains("not_found")));
            if (authOk) {
                res.put("ok", true);
                res.put("verifiedViaProbe", true);
                res.put("models", buildDefaultAnthropicModelsArray());
                return res;
            }
        } catch (Exception ignored) {
        } finally {
            if (conn != null) conn.disconnect();
        }
        return res;
    }

    /**
     * Fallback live probe for custom OpenAI-compatible endpoints that do not implement GET /v1/models.
     */
    private static JSONObject probeOpenAiEndpoint(String baseUrl, String apiKey,
                                                  String providerId, String wireProtocol) {
        return probeOpenAiEndpoint(baseUrl, apiKey, providerId, wireProtocol, null);
    }

    static JSONObject probeOpenAiEndpoint(String baseUrl, String apiKey,
                                          String providerId, String wireProtocol,
                                          String preferredModelId) {
        JSONObject res = new JSONObject();
        boolean isLoopback = isLoopbackBaseUrl(baseUrl);
        if (isLoopback) {
            String origin = extractOriginUrl(baseUrl);
            String[] healthPaths = new String[]{"/health", "/props"};
            for (String path : healthPaths) {
                HttpURLConnection hConn = null;
                try {
                    hConn = (HttpURLConnection) new URL(origin + path).openConnection();
                    hConn.setRequestMethod("GET");
                    hConn.setConnectTimeout(5000);
                    hConn.setReadTimeout(5000);
                    hConn.setRequestProperty("Accept", "application/json");
                    hConn.setRequestProperty("User-Agent", "Antigravity-Android/2.0");
                    if (apiKey != null && !apiKey.trim().isEmpty()) {
                        hConn.setRequestProperty("Authorization", "Bearer " + apiKey.trim());
                    }
                    if (hConn.getResponseCode() == 200) {
                        try (InputStream ignoredIn = hConn.getInputStream()) {
                            // Drain/close cleanly for keep-alive hygiene.
                        } catch (Exception ignored) {
                        }
                        res.put("ok", true);
                        res.put("verifiedViaProbe", true);
                        res.put("models", new JSONArray());
                        return res;
                    }
                } catch (Exception ignored) {
                } finally {
                    if (hConn != null) hConn.disconnect();
                }
            }
        }
        HttpURLConnection conn = null;
        try {
            String chatUrl = resolveOpenAiChatUrl(baseUrl, providerId, wireProtocol);
            String probeModel = (preferredModelId != null && !preferredModelId.trim().isEmpty())
                    ? preferredModelId.trim() : "gpt-4o-mini";
            JSONObject payload = new JSONObject();
            payload.put("model", probeModel);
            payload.put("max_tokens", 1);
            JSONArray msgs = new JSONArray();
            JSONObject u = new JSONObject();
            u.put("role", "user");
            u.put("content", "ping");
            msgs.put(u);
            payload.put("messages", msgs);

            byte[] bytes = payload.toString().getBytes(StandardCharsets.UTF_8);
            conn = (HttpURLConnection) new URL(chatUrl).openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(isLoopback ? 30000 : 15000);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("User-Agent", "Antigravity-Android/2.0");
            if (apiKey != null && !apiKey.isEmpty()) {
                conn.setRequestProperty("Authorization", "Bearer " + apiKey);
            }
            try (OutputStream os = conn.getOutputStream()) {
                os.write(bytes);
                os.flush();
            }

            int status = conn.getResponseCode();
            InputStream in = (status >= 200 && status < 300) ? conn.getInputStream() : conn.getErrorStream();
            String body = readStreamToString(in);

            boolean authOk = (status >= 200 && status < 300)
                    || (status == 400 && (body.contains("model") || body.contains("error")))
                    || (status == 404 && body.contains("model"));
            if (authOk) {
                res.put("ok", true);
                res.put("verifiedViaProbe", true);
                res.put("models", new JSONArray());
                return res;
            }
        } catch (Exception ignored) {
        } finally {
            if (conn != null) conn.disconnect();
        }
        return res;
    }

    private static String formatHttpErrorPreview(String body) {
        if (body == null || body.trim().isEmpty()) {
            return "(empty error response)";
        }
        try {
            JSONObject errJson = new JSONObject(body);
            JSONObject errObj = errJson.optJSONObject("error");
            if (errObj != null) {
                String msg = errObj.optString("message", "");
                String type = errObj.optString("type", "");
                if (!msg.isEmpty()) {
                    return !type.isEmpty() ? (type + ": " + msg) : msg;
                }
            }
            String topMsg = errJson.optString("message", errJson.optString("detail", ""));
            if (!topMsg.isEmpty()) {
                return topMsg;
            }
        } catch (Exception ignored) {
        }
        String clean = body.trim().replaceAll("\\s+", " ");
        return clean.length() > 420 ? clean.substring(0, 420) + "..." : clean;
    }

    /**
     * Builds a concise user-facing error message when no usable profile remains eligible in the
     * failover chain (either none configured or all enabled keys are exhausted/invalid).
     */
    public static String buildExhaustedPoolErrorMessage(List<AiProfileStore.ProfileSpec> usable,
                                                        AiProfileHealth health,
                                                        long nowMs) {
        if (usable == null || usable.isEmpty()) {
            return BYOK_SETUP_ERROR;
        }
        List<String> ids = new ArrayList<>(usable.size());
        for (AiProfileStore.ProfileSpec s : usable) {
            if (s != null) {
                ids.add(s.id);
            }
        }
        long earliestResetMs = health != null ? health.getEarliestHardBlockResetMs(ids, nowMs) : 0L;
        if (earliestResetMs > 0L) {
            return "All " + usable.size() + " enabled API key profile(s) are exhausted or invalid "
                    + "(next reset in " + formatDurationHuman(earliestResetMs)
                    + "). Add a new key or reset status in AI Models & API Keys.";
        }
        return "All " + usable.size() + " enabled API key profile(s) are exhausted or invalid. "
                + "Add a new key or reset status in AI Models & API Keys.";
    }

    public static String formatDurationHuman(long ms) {
        if (ms <= 0L) {
            return "now";
        }
        long totalSec = Math.max(1L, (ms + 999L) / 1000L);
        long hours = totalSec / 3600L;
        long mins = (totalSec % 3600L) / 60L;
        long secs = totalSec % 60L;
        if (hours > 0L) {
            return mins > 0L ? (hours + "h " + mins + "m") : (hours + "h");
        }
        if (mins > 0L) {
            return secs > 0L ? (mins + "m " + secs + "s") : (mins + "m");
        }
        return secs + "s";
    }

    enum AttemptOutcome {
        SUCCEEDED,
        FAILOVER_RETRYABLE,
        TERMINAL_ERROR,
        COMMITTED_ERROR
    }

    static final class AttemptResult {
        final AttemptOutcome outcome;
        final AiProfileHealth.FailureDecision decision;
        final int httpStatus;
        final String contentType;
        final String errorBody;

        AttemptResult(AttemptOutcome outcome, AiProfileHealth.FailureDecision decision,
                      int httpStatus, String contentType, String errorBody) {
            this.outcome = outcome;
            this.decision = decision;
            this.httpStatus = httpStatus;
            this.contentType = contentType;
            this.errorBody = errorBody;
        }

        static AttemptResult success() {
            return new AttemptResult(AttemptOutcome.SUCCEEDED, null, 200, "", "");
        }

        static AttemptResult retryable(AiProfileHealth.FailureDecision d, int status, String body) {
            return new AttemptResult(AttemptOutcome.FAILOVER_RETRYABLE, d, status, "application/json", body);
        }

        static AttemptResult terminal(int status, String contentType, String body) {
            return new AttemptResult(AttemptOutcome.TERMINAL_ERROR, null, status, contentType, body);
        }

        static AttemptResult committedError() {
            return new AttemptResult(AttemptOutcome.COMMITTED_ERROR, null, 0, "", "");
        }
    }

    /**
     * Multi-Provider & Multi-Profile local router for /v1/chat/completions in SystemGatewayServer.
     * Supports automatic failover across enabled profiles when credit/quota is exhausted or
     * transient/auth errors occur, and transparently translates OpenAI <-> Anthropic /v1/messages.
     */
    public static void proxyChatCompletions(Context context, String requestBody, OutputStream clientOut) {
        CloudCodeHybridProxy.CommitTrackingOutputStream trackedOut =
                new CloudCodeHybridProxy.CommitTrackingOutputStream(clientOut);
        try {
            ensureHealthLoaded(context);
            JSONObject baseReq = new JSONObject(requestBody);
            String requestedModel = baseReq.optString("model", "");
            JSONObject cfg = getConfig(context);

            List<AiProfileStore.ProfileSpec> allSpecs = AiProfileStore.extractSpecs(cfg);
            if (!cfg.optBoolean("enabled", false) || BYOK_SETUP_MODEL_ID.equals(requestedModel)
                    || allSpecs.isEmpty()) {
                writeHttpJsonError(trackedOut, 400, BYOK_SETUP_ERROR);
                return;
            }

            String preferredProfileId = null;
            String preferredProviderId = null;
            String baseModelId = requestedModel;

            // BYOK-only Hybrid Orchestrator: route the synthetic orchestrator model to a real key.
            if (BYOK_ORCHESTRATOR_MODEL_ID.equals(baseModelId)) {
                String orchModelId = resolveOrchestratorModelId(
                        cfg, allSpecs, filterUsableSpecs(allSpecs));
                if (orchModelId != null && !orchModelId.isEmpty()) {
                    baseModelId = orchModelId;
                } else {
                    writeHttpJsonError(trackedOut, 400, BYOK_SETUP_ERROR);
                    return;
                }
            }

            if (requestedModel.contains("::")) {
                int idx = requestedModel.indexOf("::");
                String prefix = requestedModel.substring(0, idx);
                baseModelId = requestedModel.substring(idx + 2);
                if (findSpecById(allSpecs, prefix) != null) {
                    preferredProfileId = prefix;
                } else {
                    preferredProviderId = prefix;
                }
            }

            String activeProfileId = cfg.optString("activeProfileId", "");
            boolean autoFailover = cfg.optBoolean("autoFailover", true);
            long cooldownMs = Math.max(30L, cfg.optLong("failoverCooldownSeconds",
                    AiProfileStore.DEFAULT_COOLDOWN_SECONDS)) * 1000L;

            AiProfileHealth health = AiProfileHealth.getInstance();
            long nowMs = System.currentTimeMillis();
            boolean explicitLocalHf = CloudCodeHybridProxy.LOCAL_HF_PROFILE_ID.equals(preferredProfileId);
            List<AiProfileStore.ProfileSpec> usable = filterUsableSpecs(allSpecs);
            List<AiProfileStore.ProfileSpec> chain;
            if (explicitLocalHf) {
                AiProfileStore.ProfileSpec localSpec = findSpecById(allSpecs, CloudCodeHybridProxy.LOCAL_HF_PROFILE_ID);
                chain = (localSpec != null && localSpec.enabled)
                        ? java.util.Collections.singletonList(localSpec)
                        : java.util.Collections.emptyList();
            } else {
                chain = AiProfileStore.buildCandidateChain(
                        allSpecs, activeProfileId, preferredProfileId, preferredProviderId,
                        autoFailover, health, nowMs);
            }

            if (chain.isEmpty()) {
                int errStatus = usable.isEmpty() ? 400 : 429;
                writeHttpJsonError(trackedOut, errStatus,
                        buildExhaustedPoolErrorMessage(usable, health, nowMs));
                return;
            }

            sanitizeOpenAiMessages(baseReq);
            AiProfileStore.ProfileSpec primary = chain.get(0);
            AiProfileStore.ProfileSpec configuredActive = findSpecById(allSpecs, activeProfileId);
            String originProviderId = preferredProviderId != null ? preferredProviderId : primary.providerId;
            boolean requestedIsReasoning = AiProfileStore.isReasoningModelId(baseModelId);

            StringBuilder failureSummary = new StringBuilder();
            String lastReason = "";
            int lastStatus = 502;

            for (int i = 0; i < chain.size(); i++) {
                AiProfileStore.ProfileSpec cand = chain.get(i);
                JSONObject attemptReq = new JSONObject(baseReq.toString());
                String actualModelId = AiProfileStore.resolveModelForProfile(
                        cand, baseModelId, originProviderId, requestedIsReasoning);
                attemptReq.put("model", actualModelId);

                AttemptResult res;
                if ("anthropic".equals(cand.wireProtocol)) {
                    res = attemptAnthropicChatViaOpenAi(cand, actualModelId, attemptReq, cooldownMs, trackedOut);
                } else {
                    res = attemptOpenAiChat(context, cand, attemptReq, cooldownMs, trackedOut);
                }

                if (res.outcome == AttemptOutcome.SUCCEEDED) {
                    health.recordSuccess(cand.id, System.currentTimeMillis());
                    if (!explicitLocalHf && (i > 0 || !cand.id.equals(activeProfileId))) {
                        AiProfileStore.ProfileSpec fromSpec = i > 0 ? primary : configuredActive;
                        String reason = !lastReason.isEmpty()
                                ? lastReason
                                : "Previous active profile exhausted/blocked";
                        promoteActiveProfileOnFailover(context, fromSpec, cand, reason, actualModelId);
                    }
                    return;
                }
                if (res.outcome == AttemptOutcome.COMMITTED_ERROR) {
                    return;
                }
                if (res.outcome == AttemptOutcome.TERMINAL_ERROR) {
                    if (!trackedOut.isCommitted()) {
                        writeRawHttpResponse(trackedOut, res.httpStatus, res.contentType, res.errorBody);
                    }
                    return;
                }

                // FAILOVER_RETRYABLE
                if (res.decision != null) {
                    health.recordFailure(cand.id, res.decision, System.currentTimeMillis());
                    lastReason = res.decision.shortReason;
                } else {
                    lastReason = "HTTP " + res.httpStatus;
                }
                if (res.httpStatus > 0) {
                    lastStatus = res.httpStatus;
                }
                if (failureSummary.length() > 0) {
                    failureSummary.append("; ");
                }
                failureSummary.append(cand.name).append(": ").append(lastReason);
                Log.w(TAG, "BYOK profile '" + cand.name + "' failed (" + lastReason + "), trying next...");
            }

            if (!trackedOut.isCommitted()) {
                writeHttpJsonError(trackedOut, lastStatus,
                        "All " + chain.size() + " BYOK profile(s) failed: " + failureSummary);
            }
        } catch (Exception e) {
            Log.w(TAG, "proxyChatCompletions error: " + e.getMessage());
            if (!trackedOut.isCommitted()) {
                try {
                    writeHttpJsonError(trackedOut, 502, "Gateway proxy error: " + e.getMessage());
                } catch (Exception ignored) {
                }
            }
        }
    }

    private static void logWarnSafe(String msg) {
        try {
            Log.w(TAG, msg);
        } catch (Throwable ignored) {
        }
    }

    static AttemptResult attemptOpenAiChat(AiProfileStore.ProfileSpec cand,
                                           JSONObject reqJson,
                                           long cooldownMs,
                                           CloudCodeHybridProxy.CommitTrackingOutputStream clientOut) {
        return attemptOpenAiChat(null, cand, reqJson, cooldownMs, clientOut);
    }

    static AttemptResult attemptOpenAiChat(Context app,
                                           AiProfileStore.ProfileSpec cand,
                                           JSONObject reqJson,
                                           long cooldownMs,
                                           CloudCodeHybridProxy.CommitTrackingOutputStream clientOut) {
        HttpURLConnection conn = null;
        boolean isManagedLocal = CloudCodeHybridProxy.isManagedLocalProfile(cand);
        boolean isLocalProfile = CloudCodeHybridProxy.isLocalProfile(cand);
        boolean compactLocal = CloudCodeHybridProxy.shouldCompactLocalPrompt(cand);
        CloudCodeHybridProxy.LocalModelLoader activeLoader = isManagedLocal
                ? CloudCodeHybridProxy.getLocalModelLoader() : null;
        boolean requestGuardActive = false;
        try {
            String actualModelId = reqJson.optString("model", "");
            if (activeLoader != null) {
                activeLoader.beginRequest();
                requestGuardActive = true;
                if (!activeLoader.ensureLoaded(app, actualModelId, 90000)) {
                    String errBody = CloudCodeHybridProxy.buildLoaderFailureErrorJson(actualModelId);
                    return AttemptResult.retryable(
                            AiProfileHealth.classifyHttpFailure(503, errBody, null, cooldownMs),
                            503,
                            errBody);
                }
            }
            if (!CloudCodeHybridProxy.resolveModelSupportsImages(cand, actualModelId)) {
                GeminiWireTranslator.stripUnsupportedMediaForTextOnlyModel(reqJson);
            }
            int liveLocalCtx = isLocalProfile
                    ? CloudCodeHybridProxy.resolveLiveLocalContextTokens(app, cand, actualModelId, activeLoader)
                    : 0;
            CloudCodeHybridProxy.clampLocalMaxTokens(reqJson, cand, actualModelId, liveLocalCtx);
            if (compactLocal) {
                GeminiWireTranslator.compactOpenAiRequestForLocal(
                        reqJson,
                        CloudCodeHybridProxy.resolveMaxLocalTools(cand),
                        liveLocalCtx > 0 ? liveLocalCtx : 8192);
            }
            String targetEndpoint = resolveOpenAiChatUrl(cand.baseUrl, cand.providerId, cand.wireProtocol);
            boolean isStream = reqJson.optBoolean("stream", false);

            int maxAttempts = isLocalProfile ? 2 : 1;
            int currentCtxBudget = liveLocalCtx > 0 ? liveLocalCtx : 8192;
            int finalStatus = 200;
            String finalContentType = "application/json; charset=utf-8";
            for (int localAttempt = 0; localAttempt < maxAttempts; localAttempt++) {
                byte[] outBytes = reqJson.toString().getBytes(StandardCharsets.UTF_8);

                conn = (HttpURLConnection) new URL(targetEndpoint).openConnection();
                CloudCodeHybridProxy.applyKeepAliveSslFactory(conn);
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setFixedLengthStreamingMode(outBytes.length);
                conn.setConnectTimeout(CloudCodeHybridProxy.CONNECT_TIMEOUT_MS);
                conn.setReadTimeout(isStream
                        ? CloudCodeHybridProxy.STREAM_READ_TIMEOUT_MS
                        : CloudCodeHybridProxy.GENERATE_READ_TIMEOUT_MS);
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                conn.setRequestProperty("User-Agent", "Antigravity-Android/2.0");
                conn.setRequestProperty("Accept", isStream ? "text/event-stream" : "application/json");

                if (!cand.apiKey.isEmpty()) {
                    if ("anthropic".equals(cand.providerId) || "custom_anthropic".equals(cand.providerId)) {
                        conn.setRequestProperty("x-api-key", cand.apiKey);
                        conn.setRequestProperty("anthropic-version", "2023-06-01");
                        conn.setRequestProperty("Authorization", "Bearer " + cand.apiKey);
                    } else if ("openrouter".equals(cand.providerId)) {
                        conn.setRequestProperty("Authorization", "Bearer " + cand.apiKey);
                        conn.setRequestProperty("HTTP-Referer", "https://antigravity.google");
                        conn.setRequestProperty("X-Title", "Antigravity Android");
                    } else {
                        conn.setRequestProperty("Authorization", "Bearer " + cand.apiKey);
                    }
                }

                if (cand.rawJson != null) {
                    applyCustomHeaders(conn, cand.rawJson.optJSONObject("customHeaders"));
                }

                try (OutputStream os = conn.getOutputStream()) {
                    os.write(outBytes);
                    os.flush();
                }

                int status = conn.getResponseCode();
                String contentType = conn.getContentType();
                if (contentType == null || contentType.isEmpty()) {
                    contentType = "application/json; charset=utf-8";
                }
                if (status < 200 || status >= 300) {
                    String errBody = readStreamToString(conn.getErrorStream(), 65536);
                    if (status == 400 && isLocalProfile && localAttempt == 0) {
                        CloudCodeHybridProxy.ContextOverflowInfo overflow =
                                CloudCodeHybridProxy.parseContextOverflowError(status, errBody);
                        if (overflow != null) {
                            conn.disconnect();
                            conn = null;
                            int retryCtx = CloudCodeHybridProxy.computeTighterRetryContextBudget(
                                    overflow, currentCtxBudget);
                            currentCtxBudget = retryCtx;
                            logWarnSafe("Local OpenAI chat context overflow (n_ctx=" + overflow.nCtx
                                    + ", n_prompt=" + overflow.nPromptTokens
                                    + "); retrying once with tightened budget=" + retryCtx);
                            CloudCodeHybridProxy.clampLocalMaxTokens(reqJson, cand, actualModelId, retryCtx);
                            GeminiWireTranslator.compactOpenAiRequestForLocal(
                                    reqJson,
                                    CloudCodeHybridProxy.resolveMaxLocalTools(cand),
                                    retryCtx);
                            continue;
                        }
                    }
                    String retryAfter = conn.getHeaderField("Retry-After");
                    AiProfileHealth.FailureDecision decision = AiProfileHealth.classifyHttpFailure(
                            status, errBody, retryAfter, cooldownMs);
                    if (decision.shouldFailover && !isManagedLocal) {
                        return AttemptResult.retryable(decision, status, errBody);
                    }
                    return AttemptResult.terminal(status, contentType, errBody);
                }
                finalStatus = status;
                finalContentType = contentType;
                break;
            }

            try (InputStream in = conn.getInputStream()) {
                CloudCodeHybridProxy.writeChunkedStreamResponse(
                        finalStatus, finalContentType, conn.getContentEncoding(), in, clientOut);
            }
            return AttemptResult.success();
        } catch (OutOfMemoryError | StackOverflowError err) {
            logWarnSafe("attemptOpenAiChat critical error: " + err.getClass().getSimpleName() + ": " + err.getMessage());
            if (clientOut.isCommitted()) {
                return AttemptResult.committedError();
            }
            return AttemptResult.terminal(503, "application/json; charset=utf-8",
                    "{\"error\":{\"message\":\"Gateway resource limit exceeded ("
                            + err.getClass().getSimpleName() + ")\",\"code\":503}}");
        } catch (Exception e) {
            if (clientOut.isCommitted()) {
                return AttemptResult.committedError();
            }
            AiProfileHealth.FailureDecision decision = AiProfileHealth.classifyNetworkFailure(e, cooldownMs);
            return AttemptResult.retryable(decision, 502, "");
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
            if (requestGuardActive) {
                try {
                    activeLoader.endRequest();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /**
     * Direct passthrough proxy for native POST /v1/messages requests arriving at SystemGatewayServer,
     * with automatic failover across enabled Anthropic-protocol profiles.
     */
    public static void proxyNativeAnthropicMessages(Context context, String requestBody, OutputStream clientOut) {
        CloudCodeHybridProxy.CommitTrackingOutputStream trackedOut =
                new CloudCodeHybridProxy.CommitTrackingOutputStream(clientOut);
        try {
            ensureHealthLoaded(context);
            JSONObject baseReq = new JSONObject(requestBody);
            JSONObject cfg = getConfig(context);
            if (!cfg.optBoolean("enabled", false)) {
                writeHttpJsonError(trackedOut, 400, BYOK_SETUP_ERROR);
                return;
            }
            List<AiProfileStore.ProfileSpec> allSpecs = AiProfileStore.extractSpecs(cfg);
            List<AiProfileStore.ProfileSpec> anthSpecs = new ArrayList<>();
            for (AiProfileStore.ProfileSpec s : allSpecs) {
                if ("anthropic".equals(s.wireProtocol)) {
                    anthSpecs.add(s);
                }
            }
            String activeProfileId = cfg.optString("activeProfileId", "");
            boolean autoFailover = cfg.optBoolean("autoFailover", true);
            long cooldownMs = Math.max(30L, cfg.optLong("failoverCooldownSeconds",
                    AiProfileStore.DEFAULT_COOLDOWN_SECONDS)) * 1000L;

            String requestedModel = baseReq.optString("model", "");
            String baseModelId = requestedModel;
            String preferredProfileId = null;
            String preferredProviderId = null;
            if (BYOK_ORCHESTRATOR_MODEL_ID.equals(baseModelId)) {
                String orchModelId = resolveOrchestratorModelId(
                        cfg, allSpecs, filterUsableSpecs(anthSpecs));
                if (orchModelId != null && !orchModelId.isEmpty()) {
                    baseModelId = orchModelId;
                } else {
                    writeHttpJsonError(trackedOut, 400, BYOK_SETUP_ERROR);
                    return;
                }
            }
            if (requestedModel.contains("::")) {
                int idx = requestedModel.indexOf("::");
                String prefix = requestedModel.substring(0, idx);
                baseModelId = requestedModel.substring(idx + 2);
                if (findSpecById(allSpecs, prefix) != null) {
                    preferredProfileId = prefix;
                } else {
                    preferredProviderId = prefix;
                }
            }

            AiProfileHealth health = AiProfileHealth.getInstance();
            long nowMs = System.currentTimeMillis();
            List<AiProfileStore.ProfileSpec> anthUsable = filterUsableSpecs(anthSpecs);
            List<AiProfileStore.ProfileSpec> chain = AiProfileStore.buildCandidateChain(
                    anthSpecs, activeProfileId, preferredProfileId,
                    preferredProviderId != null ? preferredProviderId : "anthropic",
                    autoFailover, health, nowMs);

            if (chain.isEmpty()) {
                int errStatus = anthUsable.isEmpty() ? 400 : 429;
                writeHttpJsonError(trackedOut, errStatus,
                        anthUsable.isEmpty()
                                ? "No Anthropic profile configured"
                                : buildExhaustedPoolErrorMessage(anthUsable, health, nowMs));
                return;
            }

            AiProfileStore.ProfileSpec primary = chain.get(0);
            AiProfileStore.ProfileSpec configuredActive = findSpecById(anthSpecs, activeProfileId);
            String originProviderId = preferredProviderId != null ? preferredProviderId : primary.providerId;
            boolean isReasoning = AiProfileStore.isReasoningModelId(baseModelId);
            StringBuilder failureSummary = new StringBuilder();
            String lastReason = "";
            int lastStatus = 502;

            for (int i = 0; i < chain.size(); i++) {
                AiProfileStore.ProfileSpec cand = chain.get(i);
                JSONObject attemptReq = new JSONObject(baseReq.toString());
                String targetModel = AiProfileStore.resolveModelForProfile(
                        cand, baseModelId, originProviderId, isReasoning);
                if (!targetModel.isEmpty()) {
                    attemptReq.put("model", targetModel);
                }

                AttemptResult res = attemptNativeAnthropic(cand, attemptReq, cooldownMs, trackedOut);
                if (res.outcome == AttemptOutcome.SUCCEEDED) {
                    health.recordSuccess(cand.id, System.currentTimeMillis());
                    if (i > 0 || !cand.id.equals(activeProfileId)) {
                        AiProfileStore.ProfileSpec fromSpec = i > 0 ? primary : configuredActive;
                        String reason = !lastReason.isEmpty()
                                ? lastReason
                                : "Previous active profile exhausted/blocked";
                        promoteActiveProfileOnFailover(context, fromSpec, cand, reason, targetModel);
                    }
                    return;
                }
                if (res.outcome == AttemptOutcome.COMMITTED_ERROR) {
                    return;
                }
                if (res.outcome == AttemptOutcome.TERMINAL_ERROR) {
                    if (!trackedOut.isCommitted()) {
                        writeRawHttpResponse(trackedOut, res.httpStatus, res.contentType, res.errorBody);
                    }
                    return;
                }
                if (res.decision != null) {
                    health.recordFailure(cand.id, res.decision, System.currentTimeMillis());
                    lastReason = res.decision.shortReason;
                } else {
                    lastReason = "HTTP " + res.httpStatus;
                }
                if (res.httpStatus > 0) lastStatus = res.httpStatus;
                if (failureSummary.length() > 0) failureSummary.append("; ");
                failureSummary.append(cand.name).append(": ").append(lastReason);
            }

            if (!trackedOut.isCommitted()) {
                writeHttpJsonError(trackedOut, lastStatus,
                        "All Anthropic profile(s) failed: " + failureSummary);
            }
        } catch (Exception e) {
            if (!trackedOut.isCommitted()) {
                try {
                    writeHttpJsonError(trackedOut, 502, "Anthropic proxy error: " + e.getMessage());
                } catch (Exception ignored) {
                }
            }
        }
    }

    private static AttemptResult attemptNativeAnthropic(AiProfileStore.ProfileSpec cand,
                                                        JSONObject reqJson,
                                                        long cooldownMs,
                                                        CloudCodeHybridProxy.CommitTrackingOutputStream clientOut) {
        HttpURLConnection conn = null;
        try {
            String baseUrl = cand.baseUrl.isEmpty() ? "https://api.anthropic.com/v1" : cand.baseUrl;
            String targetEndpoint = resolveAnthropicMessagesUrl(baseUrl);
            byte[] outBytes = reqJson.toString().getBytes(StandardCharsets.UTF_8);
            boolean isStream = reqJson.optBoolean("stream", false);

            conn = (HttpURLConnection) new URL(targetEndpoint).openConnection();
            CloudCodeHybridProxy.applyKeepAliveSslFactory(conn);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(CloudCodeHybridProxy.CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(isStream
                    ? CloudCodeHybridProxy.STREAM_READ_TIMEOUT_MS
                    : CloudCodeHybridProxy.GENERATE_READ_TIMEOUT_MS);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setRequestProperty("User-Agent", "Antigravity-Android/2.0");
            conn.setRequestProperty("anthropic-version", "2023-06-01");
            conn.setRequestProperty("Accept", isStream ? "text/event-stream" : "application/json");
            if (!cand.apiKey.isEmpty()) {
                conn.setRequestProperty("x-api-key", cand.apiKey);
                conn.setRequestProperty("Authorization", "Bearer " + cand.apiKey);
            }
            if (cand.rawJson != null) {
                applyCustomHeaders(conn, cand.rawJson.optJSONObject("customHeaders"));
            }

            try (OutputStream os = conn.getOutputStream()) {
                os.write(outBytes);
                os.flush();
            }
            int status = conn.getResponseCode();
            String contentType = conn.getContentType();
            if (contentType == null || contentType.isEmpty()) {
                contentType = "application/json; charset=utf-8";
            }

            if (status < 200 || status >= 300) {
                String errBody = readStreamToString(conn.getErrorStream());
                String retryAfter = conn.getHeaderField("Retry-After");
                AiProfileHealth.FailureDecision decision = AiProfileHealth.classifyHttpFailure(
                        status, errBody, retryAfter, cooldownMs);
                if (decision.shouldFailover) {
                    return AttemptResult.retryable(decision, status, errBody);
                }
                return AttemptResult.terminal(status, contentType, errBody);
            }

            try (InputStream in = conn.getInputStream()) {
                CloudCodeHybridProxy.writeChunkedStreamResponse(
                        status, contentType, conn.getContentEncoding(), in, clientOut);
            }
            return AttemptResult.success();
        } catch (Exception e) {
            if (clientOut.isCommitted()) {
                return AttemptResult.committedError();
            }
            AiProfileHealth.FailureDecision decision = AiProfileHealth.classifyNetworkFailure(e, cooldownMs);
            return AttemptResult.retryable(decision, 502, "");
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /**
     * Native Gemini /v1beta/* proxy with automatic failover across enabled GenAI profiles.
     */
    public static void proxyNativeGenAi(Context context, String requestPath,
                                        String requestBody, OutputStream clientOut) {
        CloudCodeHybridProxy.CommitTrackingOutputStream trackedOut =
                new CloudCodeHybridProxy.CommitTrackingOutputStream(clientOut);
        try {
            ensureHealthLoaded(context);
            JSONObject cfg = getConfig(context);
            if (!cfg.optBoolean("enabled", false)) {
                writeHttpJsonError(trackedOut, 400, BYOK_SETUP_ERROR);
                return;
            }
            List<AiProfileStore.ProfileSpec> allSpecs = AiProfileStore.extractSpecs(cfg);
            List<AiProfileStore.ProfileSpec> genAiSpecs = new ArrayList<>();
            for (AiProfileStore.ProfileSpec s : allSpecs) {
                if ("genai".equals(s.wireProtocol)) {
                    genAiSpecs.add(s);
                }
            }

            String activeProfileId = cfg.optString("activeProfileId", "");
            boolean autoFailover = cfg.optBoolean("autoFailover", true);
            long cooldownMs = Math.max(30L, cfg.optLong("failoverCooldownSeconds",
                    AiProfileStore.DEFAULT_COOLDOWN_SECONDS)) * 1000L;

            String cleanPath = AiProfileStore.stripGenAiKeyQueryParam(requestPath);
            String rawRequestedModel = extractGatewayGenAiModelFromPath(cleanPath);
            String requestedModel = rawRequestedModel;
            String preferredProfileId = null;
            String preferredProviderId = null;
            if (rawRequestedModel.contains("::")) {
                int idx = rawRequestedModel.indexOf("::");
                String prefix = rawRequestedModel.substring(0, idx);
                requestedModel = rawRequestedModel.substring(idx + 2);
                if (findSpecById(genAiSpecs, prefix) != null
                        || findSpecById(allSpecs, prefix) != null) {
                    preferredProfileId = prefix;
                } else {
                    preferredProviderId = prefix;
                }
            }
            if (BYOK_ORCHESTRATOR_MODEL_ID.equals(requestedModel)) {
                String orchModelId = resolveOrchestratorModelId(
                        cfg, allSpecs, filterUsableSpecs(genAiSpecs));
                if (orchModelId != null && !orchModelId.isEmpty()) {
                    requestedModel = orchModelId;
                } else {
                    writeHttpJsonError(trackedOut, 400, BYOK_SETUP_ERROR);
                    return;
                }
            }

            AiProfileHealth health = AiProfileHealth.getInstance();
            long nowMs = System.currentTimeMillis();
            List<AiProfileStore.ProfileSpec> genAiUsable = filterUsableSpecs(genAiSpecs);
            List<AiProfileStore.ProfileSpec> chain = AiProfileStore.buildCandidateChain(
                    genAiSpecs, activeProfileId, preferredProfileId, preferredProviderId,
                    autoFailover, health, nowMs);

            if (chain.isEmpty()) {
                int errStatus = genAiUsable.isEmpty() ? 400 : 429;
                writeHttpJsonError(trackedOut, errStatus,
                        genAiUsable.isEmpty()
                                ? "No Gemini (GenAI) profile configured"
                                : buildExhaustedPoolErrorMessage(genAiUsable, health, nowMs));
                return;
            }

            boolean isReasoning = AiProfileStore.isReasoningModelId(requestedModel);
            AiProfileStore.ProfileSpec primary = chain.get(0);
            AiProfileStore.ProfileSpec configuredActive = findSpecById(genAiSpecs, activeProfileId);

            StringBuilder failureSummary = new StringBuilder();
            String lastReason = "";
            int lastStatus = 502;

            for (int i = 0; i < chain.size(); i++) {
                AiProfileStore.ProfileSpec cand = chain.get(i);
                String targetModel = requestedModel;
                String candPath = cleanPath;
                if (!requestedModel.isEmpty()) {
                    targetModel = AiProfileStore.resolveModelForProfile(
                            cand, requestedModel, primary.providerId, isReasoning);
                    candPath = rewriteGatewayGenAiModelInPath(cleanPath, targetModel);
                }

                AttemptResult res = attemptNativeGenAi(cand, candPath, requestBody, cooldownMs, trackedOut);
                if (res.outcome == AttemptOutcome.SUCCEEDED) {
                    health.recordSuccess(cand.id, System.currentTimeMillis());
                    if (i > 0 || !cand.id.equals(activeProfileId)) {
                        AiProfileStore.ProfileSpec fromSpec = i > 0 ? primary : configuredActive;
                        String reason = !lastReason.isEmpty()
                                ? lastReason
                                : "Previous active profile exhausted/blocked";
                        promoteActiveProfileOnFailover(context, fromSpec, cand, reason, targetModel);
                    }
                    return;
                }
                if (res.outcome == AttemptOutcome.COMMITTED_ERROR) {
                    return;
                }
                if (res.outcome == AttemptOutcome.TERMINAL_ERROR) {
                    if (!trackedOut.isCommitted()) {
                        writeRawHttpResponse(trackedOut, res.httpStatus, res.contentType, res.errorBody);
                    }
                    return;
                }
                if (res.decision != null) {
                    health.recordFailure(cand.id, res.decision, System.currentTimeMillis());
                    lastReason = res.decision.shortReason;
                } else {
                    lastReason = "HTTP " + res.httpStatus;
                }
                if (res.httpStatus > 0) lastStatus = res.httpStatus;
                if (failureSummary.length() > 0) failureSummary.append("; ");
                failureSummary.append(cand.name).append(": ").append(lastReason);
                Log.w(TAG, "GenAI profile '" + cand.name + "' failed (" + lastReason + "), trying next...");
            }

            if (!trackedOut.isCommitted()) {
                writeHttpJsonError(trackedOut, lastStatus,
                        "All Gemini profile(s) failed: " + failureSummary);
            }
        } catch (Exception e) {
            if (!trackedOut.isCommitted()) {
                try {
                    writeHttpJsonError(trackedOut, 502, "GenAI proxy error: " + e.getMessage());
                } catch (Exception ignored) {
                }
            }
        }
    }

    private static AttemptResult attemptNativeGenAi(AiProfileStore.ProfileSpec cand,
                                                    String cleanPath,
                                                    String requestBody,
                                                    long cooldownMs,
                                                    CloudCodeHybridProxy.CommitTrackingOutputStream clientOut) {
        HttpURLConnection conn = null;
        try {
            String baseUrl = cand.baseUrl.isEmpty()
                    ? "https://generativelanguage.googleapis.com"
                    : cand.baseUrl;
            if (baseUrl.endsWith("/v1beta") && cleanPath.startsWith("/v1beta")) {
                baseUrl = baseUrl.substring(0, baseUrl.length() - "/v1beta".length());
            }
            String targetUrl = baseUrl + (cleanPath.startsWith("/") ? cleanPath : "/" + cleanPath);
            byte[] outBytes = (requestBody != null ? requestBody : "").getBytes(StandardCharsets.UTF_8);

            conn = (HttpURLConnection) new URL(targetUrl).openConnection();
            CloudCodeHybridProxy.applyKeepAliveSslFactory(conn);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(CloudCodeHybridProxy.CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(CloudCodeHybridProxy.resolveReadTimeoutMs(cleanPath, false));
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setRequestProperty("User-Agent", "Antigravity-Android/2.0");
            if (!cand.apiKey.isEmpty()) {
                conn.setRequestProperty("x-goog-api-key", cand.apiKey);
            }
            if (cand.rawJson != null) {
                applyCustomHeaders(conn, cand.rawJson.optJSONObject("customHeaders"));
            }

            try (OutputStream os = conn.getOutputStream()) {
                os.write(outBytes);
                os.flush();
            }

            int status = conn.getResponseCode();
            String contentType = conn.getContentType();
            if (contentType == null || contentType.isEmpty()) {
                contentType = "application/json; charset=utf-8";
            }

            if (status < 200 || status >= 300) {
                String errBody = readStreamToString(conn.getErrorStream());
                String retryAfter = conn.getHeaderField("Retry-After");
                AiProfileHealth.FailureDecision decision = AiProfileHealth.classifyHttpFailure(
                        status, errBody, retryAfter, cooldownMs);
                if (decision.shouldFailover) {
                    return AttemptResult.retryable(decision, status, errBody);
                }
                return AttemptResult.terminal(status, contentType, errBody);
            }

            try (InputStream in = conn.getInputStream()) {
                CloudCodeHybridProxy.writeChunkedStreamResponse(
                        status, contentType, conn.getContentEncoding(), in, clientOut);
            }
            return AttemptResult.success();
        } catch (Exception e) {
            if (clientOut.isCommitted()) {
                return AttemptResult.committedError();
            }
            AiProfileHealth.FailureDecision decision = AiProfileHealth.classifyNetworkFailure(e, cooldownMs);
            return AttemptResult.retryable(decision, 502, "");
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /**
     * Translates an OpenAI /v1/chat/completions request into a native Anthropic /v1/messages
     * request, sends it to the configured Anthropic endpoint (official or custom), and translates
     * both SSE streaming and non-streaming responses back into OpenAI format.
     */
    private static AttemptResult attemptAnthropicChatViaOpenAi(AiProfileStore.ProfileSpec cand,
                                                               String actualModelId,
                                                               JSONObject openAiReq,
                                                               long cooldownMs,
                                                               CloudCodeHybridProxy.CommitTrackingOutputStream clientOut) {
        HttpURLConnection conn = null;
        try {
            boolean isStream = openAiReq.optBoolean("stream", false);
            JSONObject anthropicReq = convertOpenAiToAnthropicRequest(openAiReq, actualModelId, cand.rawJson);

            String baseUrl = cand.baseUrl.isEmpty() ? "https://api.anthropic.com/v1" : cand.baseUrl;
            String targetEndpoint = resolveAnthropicMessagesUrl(baseUrl);

            byte[] outBytes = anthropicReq.toString().getBytes(StandardCharsets.UTF_8);
            conn = (HttpURLConnection) new URL(targetEndpoint).openConnection();
            CloudCodeHybridProxy.applyKeepAliveSslFactory(conn);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(CloudCodeHybridProxy.CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(isStream
                    ? CloudCodeHybridProxy.STREAM_READ_TIMEOUT_MS
                    : CloudCodeHybridProxy.GENERATE_READ_TIMEOUT_MS);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setRequestProperty("User-Agent", "Antigravity-Android/2.0");
            conn.setRequestProperty("anthropic-version", "2023-06-01");
            conn.setRequestProperty("Accept", isStream ? "text/event-stream" : "application/json");

            if (!cand.apiKey.isEmpty()) {
                conn.setRequestProperty("x-api-key", cand.apiKey);
                if (!targetEndpoint.contains("api.anthropic.com")) {
                    conn.setRequestProperty("Authorization", "Bearer " + cand.apiKey);
                }
            }

            if (cand.rawJson != null) {
                applyCustomHeaders(conn, cand.rawJson.optJSONObject("customHeaders"));
            }

            try (OutputStream os = conn.getOutputStream()) {
                os.write(outBytes);
                os.flush();
            }

            int status = conn.getResponseCode();
            if (status < 200 || status >= 300) {
                String errBody = readStreamToString(conn.getErrorStream());
                String retryAfter = conn.getHeaderField("Retry-After");
                AiProfileHealth.FailureDecision decision = AiProfileHealth.classifyHttpFailure(
                        status, errBody, retryAfter, cooldownMs);
                if (decision.shouldFailover) {
                    return AttemptResult.retryable(decision, status, errBody);
                }
                JSONObject errJson = new JSONObject();
                JSONObject inner = new JSONObject();
                inner.put("message", "Anthropic endpoint error (" + status + "): " + formatHttpErrorPreview(errBody));
                inner.put("type", "gateway_error");
                errJson.put("error", inner);
                return AttemptResult.terminal(status, "application/json; charset=utf-8", errJson.toString());
            }

            String contentType = conn.getContentType();
            boolean upstreamIsSse = contentType != null && contentType.toLowerCase().contains("text/event-stream");

            if (isStream && upstreamIsSse) {
                streamAnthropicSseToOpenAi(conn.getInputStream(), actualModelId, clientOut);
            } else if (isStream) {
                String jsonBody = readStreamToString(conn.getInputStream());
                writeAnthropicJsonAsOpenAiSse(jsonBody, actualModelId, clientOut);
            } else {
                String jsonBody = readStreamToString(conn.getInputStream());
                JSONObject openAiResp = convertAnthropicToOpenAiResponse(new JSONObject(jsonBody), actualModelId);
                byte[] respBytes = openAiResp.toString().getBytes(StandardCharsets.UTF_8);
                String header = "HTTP/1.1 200 OK\r\n"
                        + "Content-Type: application/json; charset=utf-8\r\n"
                        + "Content-Length: " + respBytes.length + "\r\n"
                        + "Cache-Control: no-cache\r\n"
                        + "Connection: close\r\n\r\n";
                clientOut.write(header.getBytes(StandardCharsets.UTF_8));
                clientOut.write(respBytes);
                clientOut.flush();
            }
            return AttemptResult.success();
        } catch (Exception e) {
            Log.w(TAG, "attemptAnthropicChatViaOpenAi error (" + cand.providerId + "): " + e.getMessage());
            if (clientOut.isCommitted()) {
                return AttemptResult.committedError();
            }
            AiProfileHealth.FailureDecision decision = AiProfileHealth.classifyNetworkFailure(e, cooldownMs);
            return AttemptResult.retryable(decision, 502, "");
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    static void promoteActiveProfileOnFailover(Context context,
                                                 AiProfileStore.ProfileSpec from,
                                                 AiProfileStore.ProfileSpec to,
                                                 String reason,
                                                 String modelUsed) {
        if (to == null) return;
        try {
            Context appContext = context.getApplicationContext();
            ensureHealthLoaded(appContext);
            final JSONObject ev = new JSONObject();
            synchronized (AiModelManager.class) {
                JSONObject cfg = getConfig(appContext);
                cfg.put("activeProfileId", to.id);
                if (!cfg.optBoolean("multiProviderMode", false)) {
                    cfg.put("activeProvider", to.providerId);
                }
                AiProfileStore.syncLegacyProvidersFromProfiles(cfg);

                SharedPreferences prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
                prefs.edit().putString(KEY_CONFIG_JSON, cfg.toString()).commit();
            }

            long nowMs = System.currentTimeMillis();
            AiProfileHealth.getInstance().recordSwitchEvent(new AiProfileHealth.SwitchEvent(
                    nowMs,
                    from != null ? from.id : "",
                    from != null ? from.name : "",
                    to.id,
                    to.name,
                    reason,
                    modelUsed
            ));

            ev.put("timestampMs", nowMs);
            ev.put("fromId", from != null ? from.id : "");
            ev.put("fromName", from != null ? from.name : "");
            ev.put("toId", to.id);
            ev.put("toName", to.name);
            ev.put("reason", reason != null ? reason : "");
            ev.put("modelUsed", modelUsed != null ? modelUsed : "");

            final MainActivity act = MainActivity.activeActivity;
            if (act != null) {
                final boolean showToast = (nowMs - lastSwitchToastMs) > 5000L;
                if (showToast) {
                    lastSwitchToastMs = nowMs;
                }
                final String toastText = "Switched API profile: " + to.name;
                act.runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            if (showToast) {
                                Toast.makeText(act, toastText, Toast.LENGTH_SHORT).show();
                            }
                            android.webkit.WebView wv = act.getWebView();
                            if (wv != null) {
                                wv.evaluateJavascript(
                                        "window.__onAgAiProfileSwitched && window.__onAgAiProfileSwitched("
                                                + ev.toString() + ");",
                                        null);
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                });
            }
            Log.i(TAG, "Auto-failover switched active profile: "
                    + (from != null ? from.name : "?") + " -> " + to.name + " (" + reason + ")");
        } catch (Exception e) {
            Log.w(TAG, "promoteActiveProfileOnFailover error: " + e.getMessage());
        }
    }

    private static AiProfileStore.ProfileSpec findSpecById(List<AiProfileStore.ProfileSpec> list, String id) {
        if (list == null || id == null || id.isEmpty()) return null;
        for (AiProfileStore.ProfileSpec s : list) {
            if (id.equals(s.id)) return s;
        }
        return null;
    }

    private static void writeRawHttpResponse(OutputStream out, int status, String contentType,
                                             String body) throws Exception {
        String ct = (contentType == null || contentType.isEmpty())
                ? "application/json; charset=utf-8" : contentType;
        byte[] bytes = (body != null ? body : "").getBytes(StandardCharsets.UTF_8);
        String header = "HTTP/1.1 " + status + " " + (status >= 200 && status < 300 ? "OK" : "Error") + "\r\n"
                + "Content-Type: " + ct + "\r\n"
                + "Content-Length: " + bytes.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(header.getBytes(StandardCharsets.UTF_8));
        out.write(bytes);
        out.flush();
    }

    private static void applyCustomHeaders(HttpURLConnection conn, JSONObject extraHeaders) {
        if (conn == null || extraHeaders == null) return;
        Iterator<String> hKeys = extraHeaders.keys();
        while (hKeys.hasNext()) {
            String k = hKeys.next();
            String v = extraHeaders.optString(k, "").trim();
            if (!k.trim().isEmpty() && !v.isEmpty()) {
                conn.setRequestProperty(k.trim(), v);
            }
        }
    }

    private static String sanitizeAnthropicToolId(String rawId) {
        if (rawId == null || rawId.trim().isEmpty()) {
            return "toolu_" + System.currentTimeMillis();
        }
        String cleaned = rawId.trim().replaceAll("[^a-zA-Z0-9_-]", "_");
        return cleaned.isEmpty() ? "toolu_0" : cleaned;
    }

    /**
     * Converts an OpenAI Chat Completions payload into an Anthropic /v1/messages payload.
     */
    public static JSONObject convertOpenAiToAnthropicRequest(JSONObject openAiReq,
                                                             String actualModelId,
                                                             JSONObject prov) throws Exception {
        JSONObject out = new JSONObject();
        String model = (actualModelId != null && !actualModelId.isEmpty())
                ? actualModelId
                : openAiReq.optString("model", "claude-sonnet-4-20250514");
        out.put("model", model);
        out.put("stream", openAiReq.optBoolean("stream", false));

        // Resolve max_tokens (mandatory in Anthropic /v1/messages)
        int maxTokens = openAiReq.optInt("max_completion_tokens",
                openAiReq.optInt("max_tokens", 0));
        if (maxTokens <= 0 && prov != null) {
            JSONArray mArr = prov.optJSONArray("models");
            if (mArr != null) {
                for (int i = 0; i < mArr.length(); i++) {
                    JSONObject m = mArr.optJSONObject(i);
                    if (m != null && model.equals(m.optString("modelId"))) {
                        maxTokens = (int) m.optLong("maxOutputTokens", 16384L);
                        break;
                    }
                }
            }
        }
        if (maxTokens <= 0) {
            maxTokens = 16384;
        }
        out.put("max_tokens", maxTokens);

        // Extract system prompt and convert conversation messages
        StringBuilder systemBuilder = new StringBuilder();
        JSONArray rawMessages = openAiReq.optJSONArray("messages");
        JSONArray anthropicMessages = new JSONArray();

        if (rawMessages != null) {
            for (int i = 0; i < rawMessages.length(); i++) {
                JSONObject msg = rawMessages.optJSONObject(i);
                if (msg == null) continue;
                String role = msg.optString("role", "user");

                if ("system".equals(role) || "developer".equals(role)) {
                    String sysText = extractOpenAiTextContent(msg.opt("content"));
                    if (!sysText.isEmpty()) {
                        if (systemBuilder.length() > 0) {
                            systemBuilder.append("\n\n");
                        }
                        systemBuilder.append(sysText);
                    }
                    continue;
                }

                if ("tool".equals(role)) {
                    String toolCallId = sanitizeAnthropicToolId(msg.optString("tool_call_id", "call_0"));
                    String toolContent = extractOpenAiTextContent(msg.opt("content"));
                    if (toolContent.isEmpty()) {
                        toolContent = "(no output)";
                    }
                    JSONObject toolResultBlock = new JSONObject();
                    toolResultBlock.put("type", "tool_result");
                    toolResultBlock.put("tool_use_id", toolCallId);
                    toolResultBlock.put("content", toolContent);

                    JSONArray blocks = new JSONArray();
                    blocks.put(toolResultBlock);
                    appendOrMergeAnthropicMessage(anthropicMessages, "user", blocks);
                    continue;
                }

                if ("assistant".equals(role)) {
                    JSONArray blocks = new JSONArray();
                    String text = extractOpenAiTextContent(msg.opt("content"));
                    if (!text.isEmpty()) {
                        JSONObject tb = new JSONObject();
                        tb.put("type", "text");
                        tb.put("text", text);
                        blocks.put(tb);
                    }
                    JSONArray toolCalls = msg.optJSONArray("tool_calls");
                    if (toolCalls != null) {
                        for (int t = 0; t < toolCalls.length(); t++) {
                            JSONObject tc = toolCalls.optJSONObject(t);
                            if (tc == null) continue;
                            JSONObject fn = tc.optJSONObject("function");
                            if (fn == null) continue;
                            String fnName = fn.optString("name", "").trim();
                            if (fnName.isEmpty()) continue;
                            String tcId = sanitizeAnthropicToolId(tc.optString("id", "toolu_" + i + "_" + t));
                            String rawArgs = fn.optString("arguments", "{}");
                            JSONObject inputObj;
                            try {
                                inputObj = new JSONObject(rawArgs);
                            } catch (Exception e) {
                                inputObj = new JSONObject();
                            }
                            JSONObject toolUseBlock = new JSONObject();
                            toolUseBlock.put("type", "tool_use");
                            toolUseBlock.put("id", tcId);
                            toolUseBlock.put("name", fnName);
                            toolUseBlock.put("input", inputObj);
                            blocks.put(toolUseBlock);
                        }
                    }
                    if (blocks.length() > 0) {
                        appendOrMergeAnthropicMessage(anthropicMessages, "assistant", blocks);
                    }
                    continue;
                }

                // Default: user message (supports text + base64/URL images)
                JSONArray userBlocks = convertOpenAiUserContentToAnthropicBlocks(msg.opt("content"));
                if (userBlocks.length() > 0) {
                    appendOrMergeAnthropicMessage(anthropicMessages, "user", userBlocks);
                }
            }
        }

        // Anthropic requires at least one message and the first message must have role="user"
        if (anthropicMessages.length() == 0) {
            JSONObject fallbackUser = new JSONObject();
            fallbackUser.put("role", "user");
            JSONArray blocks = new JSONArray();
            JSONObject tb = new JSONObject();
            tb.put("type", "text");
            tb.put("text", "Hello");
            blocks.put(tb);
            fallbackUser.put("content", blocks);
            anthropicMessages.put(fallbackUser);
        } else if (!"user".equals(anthropicMessages.optJSONObject(0).optString("role"))) {
            JSONArray shifted = new JSONArray();
            JSONObject firstUser = new JSONObject();
            firstUser.put("role", "user");
            JSONArray blocks = new JSONArray();
            JSONObject tb = new JSONObject();
            tb.put("type", "text");
            tb.put("text", "Continue.");
            blocks.put(tb);
            firstUser.put("content", blocks);
            shifted.put(firstUser);
            for (int i = 0; i < anthropicMessages.length(); i++) {
                shifted.put(anthropicMessages.get(i));
            }
            anthropicMessages = shifted;
        }

        if (systemBuilder.length() > 0) {
            out.put("system", systemBuilder.toString());
        }
        out.put("messages", anthropicMessages);

        // Convert OpenAI tools -> Anthropic tools
        JSONArray openAiTools = openAiReq.optJSONArray("tools");
        if (openAiTools != null && openAiTools.length() > 0) {
            JSONArray anthropicTools = new JSONArray();
            for (int i = 0; i < openAiTools.length(); i++) {
                JSONObject t = openAiTools.optJSONObject(i);
                if (t == null) continue;
                JSONObject fn = t.optJSONObject("function");
                if (fn == null) continue;
                String name = fn.optString("name", "").trim();
                if (name.isEmpty()) continue;

                JSONObject at = new JSONObject();
                at.put("name", name);
                String desc = fn.optString("description", "");
                if (!desc.isEmpty()) {
                    at.put("description", desc);
                }
                JSONObject params = fn.optJSONObject("parameters");
                if (params != null) {
                    JSONObject schema = new JSONObject(params.toString());
                    if (!schema.has("type")) {
                        schema.put("type", "object");
                    }
                    at.put("input_schema", schema);
                } else {
                    JSONObject emptySchema = new JSONObject();
                    emptySchema.put("type", "object");
                    emptySchema.put("properties", new JSONObject());
                    at.put("input_schema", emptySchema);
                }
                anthropicTools.put(at);
            }
            if (anthropicTools.length() > 0) {
                out.put("tools", anthropicTools);

                Object tcObj = openAiReq.opt("tool_choice");
                if (tcObj instanceof String) {
                    String tcStr = (String) tcObj;
                    if ("auto".equalsIgnoreCase(tcStr)) {
                        JSONObject tc = new JSONObject();
                        tc.put("type", "auto");
                        out.put("tool_choice", tc);
                    } else if ("required".equalsIgnoreCase(tcStr)) {
                        JSONObject tc = new JSONObject();
                        tc.put("type", "any");
                        out.put("tool_choice", tc);
                    } else if ("none".equalsIgnoreCase(tcStr)) {
                        out.remove("tools");
                    }
                } else if (tcObj instanceof JSONObject) {
                    JSONObject tcJson = (JSONObject) tcObj;
                    JSONObject fn = tcJson.optJSONObject("function");
                    if (fn != null && !fn.optString("name", "").isEmpty()) {
                        JSONObject tc = new JSONObject();
                        tc.put("type", "tool");
                        tc.put("name", fn.optString("name"));
                        out.put("tool_choice", tc);
                    }
                }
            }
        }

        if (openAiReq.has("temperature") && !openAiReq.isNull("temperature")) {
            out.put("temperature", openAiReq.optDouble("temperature", 1.0));
        }
        if (openAiReq.has("top_p") && !openAiReq.isNull("top_p")) {
            out.put("top_p", openAiReq.optDouble("top_p", 1.0));
        }

        return out;
    }

    private static void appendOrMergeAnthropicMessage(JSONArray messages, String role, JSONArray newBlocks) throws Exception {
        if (newBlocks == null || newBlocks.length() == 0) return;
        if (messages.length() > 0) {
            JSONObject last = messages.optJSONObject(messages.length() - 1);
            if (last != null && role.equals(last.optString("role"))) {
                JSONArray existing = last.optJSONArray("content");
                if (existing == null) {
                    existing = new JSONArray();
                }
                // Anthropic requires tool_result blocks in a user message to precede text blocks
                if ("user".equals(role)) {
                    JSONArray toolResults = new JSONArray();
                    JSONArray others = new JSONArray();
                    for (int i = 0; i < existing.length(); i++) {
                        JSONObject b = existing.optJSONObject(i);
                        if (b != null && "tool_result".equals(b.optString("type"))) {
                            toolResults.put(b);
                        } else if (b != null) {
                            others.put(b);
                        }
                    }
                    for (int i = 0; i < newBlocks.length(); i++) {
                        JSONObject b = newBlocks.optJSONObject(i);
                        if (b != null && "tool_result".equals(b.optString("type"))) {
                            toolResults.put(b);
                        } else if (b != null) {
                            others.put(b);
                        }
                    }
                    JSONArray combined = new JSONArray();
                    for (int i = 0; i < toolResults.length(); i++) combined.put(toolResults.get(i));
                    for (int i = 0; i < others.length(); i++) combined.put(others.get(i));
                    last.put("content", combined);
                } else {
                    for (int i = 0; i < newBlocks.length(); i++) {
                        existing.put(newBlocks.get(i));
                    }
                    last.put("content", existing);
                }
                return;
            }
        }
        JSONObject msg = new JSONObject();
        msg.put("role", role);
        msg.put("content", newBlocks);
        messages.put(msg);
    }

    private static String extractOpenAiTextContent(Object contentObj) {
        if (contentObj == null || contentObj == JSONObject.NULL) {
            return "";
        }
        if (contentObj instanceof String) {
            return (String) contentObj;
        }
        if (contentObj instanceof JSONArray) {
            JSONArray arr = (JSONArray) contentObj;
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < arr.length(); i++) {
                Object elem = arr.opt(i);
                if (elem instanceof String) {
                    sb.append((String) elem);
                } else if (elem instanceof JSONObject) {
                    JSONObject part = (JSONObject) elem;
                    String type = part.optString("type", "text");
                    if ("text".equals(type) || part.has("text")) {
                        sb.append(part.optString("text", ""));
                    }
                }
            }
            return sb.toString();
        }
        return String.valueOf(contentObj);
    }

    private static JSONArray convertOpenAiUserContentToAnthropicBlocks(Object contentObj) throws Exception {
        JSONArray blocks = new JSONArray();
        if (contentObj == null || contentObj == JSONObject.NULL) {
            JSONObject tb = new JSONObject();
            tb.put("type", "text");
            tb.put("text", " ");
            blocks.put(tb);
            return blocks;
        }
        if (contentObj instanceof String) {
            String text = (String) contentObj;
            JSONObject tb = new JSONObject();
            tb.put("type", "text");
            tb.put("text", text.isEmpty() ? " " : text);
            blocks.put(tb);
            return blocks;
        }
        if (contentObj instanceof JSONArray) {
            JSONArray arr = (JSONArray) contentObj;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject part = arr.optJSONObject(i);
                if (part == null) continue;
                String type = part.optString("type", "text");
                if ("text".equals(type)) {
                    String text = part.optString("text", "");
                    if (!text.isEmpty()) {
                        JSONObject tb = new JSONObject();
                        tb.put("type", "text");
                        tb.put("text", text);
                        blocks.put(tb);
                    }
                } else if ("image_url".equals(type)) {
                    JSONObject imgUrlObj = part.optJSONObject("image_url");
                    String url = imgUrlObj != null
                            ? imgUrlObj.optString("url", "")
                            : part.optString("image_url", "");
                    if (url.startsWith("data:")) {
                        int commaIdx = url.indexOf(',');
                        if (commaIdx > 5) {
                            String meta = url.substring(5, commaIdx);
                            String data = url.substring(commaIdx + 1);
                            String mediaType = meta.split(";")[0].trim();
                            if (mediaType.isEmpty()) mediaType = "image/png";
                            JSONObject imgBlock = new JSONObject();
                            imgBlock.put("type", "image");
                            JSONObject src = new JSONObject();
                            src.put("type", "base64");
                            src.put("media_type", mediaType);
                            src.put("data", data);
                            imgBlock.put("source", src);
                            blocks.put(imgBlock);
                        }
                    } else if (url.startsWith("http://") || url.startsWith("https://")) {
                        JSONObject imgBlock = new JSONObject();
                        imgBlock.put("type", "image");
                        JSONObject src = new JSONObject();
                        src.put("type", "url");
                        src.put("url", url);
                        imgBlock.put("source", src);
                        blocks.put(imgBlock);
                    }
                }
            }
        }
        if (blocks.length() == 0) {
            JSONObject tb = new JSONObject();
            tb.put("type", "text");
            tb.put("text", " ");
            blocks.put(tb);
        }
        return blocks;
    }

    /**
     * Converts a non-streaming Anthropic /v1/messages JSON response into an OpenAI chat.completion JSON response.
     */
    public static JSONObject convertAnthropicToOpenAiResponse(JSONObject anthResp, String fallbackModel) throws Exception {
        JSONObject out = new JSONObject();
        out.put("id", anthResp.optString("id", "chatcmpl-" + System.currentTimeMillis()));
        out.put("object", "chat.completion");
        out.put("created", System.currentTimeMillis() / 1000L);
        out.put("model", anthResp.optString("model", fallbackModel));

        StringBuilder textContent = new StringBuilder();
        StringBuilder reasoningContent = new StringBuilder();
        JSONArray toolCalls = new JSONArray();

        JSONArray contentArr = anthResp.optJSONArray("content");
        if (contentArr != null) {
            for (int i = 0; i < contentArr.length(); i++) {
                JSONObject block = contentArr.optJSONObject(i);
                if (block == null) continue;
                String bType = block.optString("type", "");
                if ("text".equals(bType)) {
                    textContent.append(block.optString("text", ""));
                } else if ("thinking".equals(bType)) {
                    reasoningContent.append(block.optString("thinking", ""));
                } else if ("tool_use".equals(bType)) {
                    JSONObject tc = new JSONObject();
                    tc.put("id", block.optString("id", "call_" + i));
                    tc.put("type", "function");
                    JSONObject fn = new JSONObject();
                    fn.put("name", block.optString("name", ""));
                    JSONObject input = block.optJSONObject("input");
                    fn.put("arguments", input != null ? input.toString() : "{}");
                    tc.put("function", fn);
                    toolCalls.put(tc);
                }
            }
        }

        JSONObject message = new JSONObject();
        message.put("role", "assistant");
        if (textContent.length() > 0 || toolCalls.length() == 0) {
            message.put("content", textContent.toString());
        } else {
            message.put("content", JSONObject.NULL);
        }
        if (reasoningContent.length() > 0) {
            message.put("reasoning_content", reasoningContent.toString());
        }
        if (toolCalls.length() > 0) {
            message.put("tool_calls", toolCalls);
        }

        String stopReason = anthResp.optString("stop_reason", "end_turn");
        String finishReason = "stop";
        if ("tool_use".equals(stopReason) || toolCalls.length() > 0) {
            finishReason = "tool_calls";
        } else if ("max_tokens".equals(stopReason)) {
            finishReason = "length";
        }

        JSONObject choice = new JSONObject();
        choice.put("index", 0);
        choice.put("message", message);
        choice.put("finish_reason", finishReason);
        JSONArray choices = new JSONArray();
        choices.put(choice);
        out.put("choices", choices);

        JSONObject usage = anthResp.optJSONObject("usage");
        JSONObject oaiUsage = new JSONObject();
        int inTok = usage != null ? usage.optInt("input_tokens", 0) : 0;
        int outTok = usage != null ? usage.optInt("output_tokens", 0) : 0;
        oaiUsage.put("prompt_tokens", inTok);
        oaiUsage.put("completion_tokens", outTok);
        oaiUsage.put("total_tokens", inTok + outTok);
        out.put("usage", oaiUsage);

        return out;
    }

    /**
     * Streams an Anthropic /v1/messages SSE stream and translates each event into OpenAI
     * chat.completion.chunk SSE events in real time.
     */
    static void streamAnthropicSseToOpenAi(InputStream anthropicStream,
                                           String fallbackModel,
                                           OutputStream clientOut) throws Exception {
        String statusHeaders = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: text/event-stream; charset=utf-8\r\n"
                + "Transfer-Encoding: chunked\r\n"
                + "Cache-Control: no-cache\r\n"
                + "Connection: close\r\n\r\n";
        clientOut.write(statusHeaders.getBytes(StandardCharsets.UTF_8));
        clientOut.flush();

        if (anthropicStream == null) {
            CloudCodeHybridProxy.writeHttpChunk(clientOut, "data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
            CloudCodeHybridProxy.writeHttpChunkTerminator(clientOut);
            return;
        }

        String msgId = "chatcmpl-" + System.currentTimeMillis();
        String modelName = fallbackModel;
        long created = System.currentTimeMillis() / 1000L;
        int currentToolCallIndex = -1;
        int inputTokens = 0;
        int outputTokens = 0;
        boolean sentRoleChunk = false;

        try (java.io.BufferedReader reader = new java.io.BufferedReader(
                new java.io.InputStreamReader(anthropicStream, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                String trimmed = line.trim();
                if (!trimmed.startsWith("data:")) {
                    continue;
                }
                String dataStr = trimmed.substring(5).trim();
                if (dataStr.isEmpty() || "[DONE]".equals(dataStr)) {
                    continue;
                }
                JSONObject ev;
                try {
                    ev = new JSONObject(dataStr);
                } catch (Exception ignored) {
                    continue;
                }
                String type = ev.optString("type", "");

                if ("message_start".equals(type)) {
                    JSONObject msg = ev.optJSONObject("message");
                    if (msg != null) {
                        msgId = msg.optString("id", msgId);
                        modelName = msg.optString("model", modelName);
                        JSONObject usage = msg.optJSONObject("usage");
                        if (usage != null) {
                            inputTokens = usage.optInt("input_tokens", 0);
                        }
                    }
                    if (!sentRoleChunk) {
                        sentRoleChunk = true;
                        JSONObject delta = new JSONObject();
                        delta.put("role", "assistant");
                        delta.put("content", "");
                        writeOpenAiSseChunk(clientOut, msgId, created, modelName, delta, null, null);
                    }
                } else if ("content_block_start".equals(type)) {
                    JSONObject block = ev.optJSONObject("content_block");
                    if (block != null && "tool_use".equals(block.optString("type"))) {
                        currentToolCallIndex++;
                        JSONObject tc = new JSONObject();
                        tc.put("index", currentToolCallIndex);
                        tc.put("id", block.optString("id", "call_" + currentToolCallIndex));
                        tc.put("type", "function");
                        JSONObject fn = new JSONObject();
                        fn.put("name", block.optString("name", ""));
                        fn.put("arguments", "");
                        tc.put("function", fn);
                        JSONArray tcArr = new JSONArray();
                        tcArr.put(tc);
                        JSONObject delta = new JSONObject();
                        if (!sentRoleChunk) {
                            sentRoleChunk = true;
                            delta.put("role", "assistant");
                        }
                        delta.put("tool_calls", tcArr);
                        writeOpenAiSseChunk(clientOut, msgId, created, modelName, delta, null, null);
                    }
                } else if ("content_block_delta".equals(type)) {
                    JSONObject d = ev.optJSONObject("delta");
                    if (d == null) continue;
                    String dType = d.optString("type", "");
                    if ("text_delta".equals(dType)) {
                        String text = d.optString("text", "");
                        if (!text.isEmpty()) {
                            JSONObject delta = new JSONObject();
                            if (!sentRoleChunk) {
                                sentRoleChunk = true;
                                delta.put("role", "assistant");
                            }
                            delta.put("content", text);
                            writeOpenAiSseChunk(clientOut, msgId, created, modelName, delta, null, null);
                        }
                    } else if ("thinking_delta".equals(dType)) {
                        String thinking = d.optString("thinking", "");
                        if (!thinking.isEmpty()) {
                            JSONObject delta = new JSONObject();
                            if (!sentRoleChunk) {
                                sentRoleChunk = true;
                                delta.put("role", "assistant");
                            }
                            delta.put("reasoning_content", thinking);
                            writeOpenAiSseChunk(clientOut, msgId, created, modelName, delta, null, null);
                        }
                    } else if ("input_json_delta".equals(dType)) {
                        String partialJson = d.optString("partial_json", "");
                        if (!partialJson.isEmpty()) {
                            JSONObject tc = new JSONObject();
                            tc.put("index", Math.max(0, currentToolCallIndex));
                            JSONObject fn = new JSONObject();
                            fn.put("arguments", partialJson);
                            tc.put("function", fn);
                            JSONArray tcArr = new JSONArray();
                            tcArr.put(tc);
                            JSONObject delta = new JSONObject();
                            delta.put("tool_calls", tcArr);
                            writeOpenAiSseChunk(clientOut, msgId, created, modelName, delta, null, null);
                        }
                    }
                } else if ("message_delta".equals(type)) {
                    JSONObject d = ev.optJSONObject("delta");
                    JSONObject u = ev.optJSONObject("usage");
                    if (u != null) {
                        outputTokens = u.optInt("output_tokens", outputTokens);
                    }
                    String stopReason = d != null ? d.optString("stop_reason", "end_turn") : "end_turn";
                    String finishReason = "stop";
                    if ("tool_use".equals(stopReason) || currentToolCallIndex >= 0) {
                        finishReason = "tool_calls";
                    } else if ("max_tokens".equals(stopReason)) {
                        finishReason = "length";
                    }
                    JSONObject usageObj = new JSONObject();
                    usageObj.put("prompt_tokens", inputTokens);
                    usageObj.put("completion_tokens", outputTokens);
                    usageObj.put("total_tokens", inputTokens + outputTokens);
                    writeOpenAiSseChunk(clientOut, msgId, created, modelName, new JSONObject(), finishReason, usageObj);
                } else if ("error".equals(type)) {
                    JSONObject errObj = ev.optJSONObject("error");
                    String errMsg = errObj != null ? errObj.optString("message", "Anthropic stream error") : "Anthropic stream error";
                    JSONObject delta = new JSONObject();
                    delta.put("content", "\n\n[Anthropic Error: " + errMsg + "]");
                    writeOpenAiSseChunk(clientOut, msgId, created, modelName, delta, "stop", null);
                }
            }
        }

        CloudCodeHybridProxy.writeHttpChunk(clientOut, "data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
        CloudCodeHybridProxy.writeHttpChunkTerminator(clientOut);
    }

    static void writeAnthropicJsonAsOpenAiSse(String jsonBody, String fallbackModel,
                                              OutputStream clientOut) throws Exception {
        JSONObject anthResp = new JSONObject(jsonBody);
        JSONObject oaiResp = convertAnthropicToOpenAiResponse(anthResp, fallbackModel);
        String statusHeaders = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: text/event-stream; charset=utf-8\r\n"
                + "Transfer-Encoding: chunked\r\n"
                + "Cache-Control: no-cache\r\n"
                + "Connection: close\r\n\r\n";
        clientOut.write(statusHeaders.getBytes(StandardCharsets.UTF_8));
        clientOut.flush();
        String msgId = oaiResp.optString("id", "chatcmpl-" + System.currentTimeMillis());
        long created = oaiResp.optLong("created", System.currentTimeMillis() / 1000L);
        String model = oaiResp.optString("model", fallbackModel);

        JSONArray choices = oaiResp.optJSONArray("choices");
        if (choices != null && choices.length() > 0) {
            JSONObject c0 = choices.optJSONObject(0);
            JSONObject msg = c0 != null ? c0.optJSONObject("message") : null;
            String finishReason = c0 != null ? c0.optString("finish_reason", "stop") : "stop";
            if (msg != null) {
                JSONObject delta = new JSONObject();
                delta.put("role", "assistant");
                if (!msg.isNull("content")) {
                    delta.put("content", msg.optString("content", ""));
                }
                if (msg.has("tool_calls")) {
                    JSONArray tcs = msg.optJSONArray("tool_calls");
                    if (tcs != null) {
                        for (int i = 0; i < tcs.length(); i++) {
                            JSONObject tc = tcs.optJSONObject(i);
                            if (tc != null) tc.put("index", i);
                        }
                        delta.put("tool_calls", tcs);
                    }
                }
                writeOpenAiSseChunk(clientOut, msgId, created, model, delta, null, null);
                writeOpenAiSseChunk(clientOut, msgId, created, model, new JSONObject(),
                        finishReason, oaiResp.optJSONObject("usage"));
            }
        }
        CloudCodeHybridProxy.writeHttpChunk(clientOut, "data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
        CloudCodeHybridProxy.writeHttpChunkTerminator(clientOut);
    }

    private static void writeOpenAiSseChunk(OutputStream clientOut, String id, long created,
                                            String model, JSONObject delta, String finishReason,
                                            JSONObject usage) throws Exception {
        JSONObject chunk = new JSONObject();
        chunk.put("id", id);
        chunk.put("object", "chat.completion.chunk");
        chunk.put("created", created);
        chunk.put("model", model);

        JSONObject choice = new JSONObject();
        choice.put("index", 0);
        choice.put("delta", delta != null ? delta : new JSONObject());
        choice.put("finish_reason", finishReason != null ? finishReason : JSONObject.NULL);
        JSONArray choices = new JSONArray();
        choices.put(choice);
        chunk.put("choices", choices);
        if (usage != null) {
            chunk.put("usage", usage);
        }

        String line = "data: " + chunk.toString() + "\n\n";
        CloudCodeHybridProxy.writeHttpChunk(clientOut, line.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Repairs OpenAI chat/completions `messages` arrays where an assistant `tool_calls` entry
     * lacks a matching `role: "tool"` output (e.g. after interrupted/errored tool execution),
     * preventing HTTP 400 "No tool output found for function call ..." errors.
     */
    private static void sanitizeOpenAiMessages(JSONObject reqJson) {
        GeminiWireTranslator.sanitizeOpenAiMessages(reqJson);
    }

    /** Builds an OpenAI-compatible /v1/models list from configured local profiles. */
    public static String buildLocalModelsListJson(Context context) {
        JSONObject root = new JSONObject();
        JSONArray data = new JSONArray();
        try {
            root.put("object", "list");
            root.put("data", data);
            JSONObject cfg = getConfig(context);
            fillLocalModelsListJson(cfg, data);
        } catch (Exception ignored) {
        }
        return root.toString();
    }

    static String buildLocalModelsListJson(JSONObject cfg) {
        JSONObject root = new JSONObject();
        JSONArray data = new JSONArray();
        try {
            root.put("object", "list");
            root.put("data", data);
            fillLocalModelsListJson(cfg, data);
        } catch (Exception ignored) {
        }
        return root.toString();
    }

    private static void fillLocalModelsListJson(JSONObject cfg, JSONArray data) throws Exception {
        if (cfg == null) {
            return;
        }
        boolean enabled = cfg.optBoolean("enabled", false);
        List<AiProfileStore.ProfileSpec> allSpecs = AiProfileStore.extractSpecs(cfg);
        List<AiProfileStore.ProfileSpec> usable = filterUsableSpecs(allSpecs);
        boolean multiMode = cfg.optBoolean("multiProviderMode", false)
                || "multi".equals(cfg.optString("activeProvider", ""));
        if (!enabled) {
            usable = new ArrayList<>();
        }
        if (shouldAdvertiseByokOrchestrator(enabled, usable.size())) {
            JSONObject orch = new JSONObject();
            orch.put("id", BYOK_ORCHESTRATOR_MODEL_ID);
            orch.put("object", "model");
            orch.put("owned_by", "orchestrator");
            data.put(orch);
        }

        if (multiMode) {
            for (AiProfileStore.ProfileSpec spec : usable) {
                for (String rawId : spec.enabledModelIds) {
                    JSONObject item = new JSONObject();
                    item.put("id", spec.id + "::" + rawId);
                    item.put("object", "model");
                    item.put("owned_by", spec.providerId);
                    data.put(item);
                }
            }
        } else if (!usable.isEmpty()) {
            AiProfileStore.ProfileSpec activeSpec = resolveActiveSpec(
                    usable, allSpecs, cfg.optString("activeProfileId", ""));
            if (activeSpec != null) {
                for (String rawId : activeSpec.enabledModelIds) {
                    JSONObject item = new JSONObject();
                    item.put("id", rawId);
                    item.put("object", "model");
                    item.put("owned_by", activeSpec.providerId);
                    data.put(item);
                }
            }
        }
        if (data.length() == 0) {
            JSONObject setup = new JSONObject();
            setup.put("id", BYOK_SETUP_MODEL_ID);
            setup.put("object", "model");
            setup.put("owned_by", "byok");
            data.put(setup);
        }
    }

    /** Builds a Gemini-compatible /v1beta/models list from the active usable profile. */
    public static String buildLocalGenAiModelsListJson(Context context) {
        JSONObject root = new JSONObject();
        JSONArray models = new JSONArray();
        try {
            root.put("models", models);
            JSONObject cfg = getConfig(context);
            fillLocalGenAiModelsListJson(cfg, models);
        } catch (Exception ignored) {
        }
        return root.toString();
    }

    static String buildLocalGenAiModelsListJson(JSONObject cfg) {
        JSONObject root = new JSONObject();
        JSONArray models = new JSONArray();
        try {
            root.put("models", models);
            fillLocalGenAiModelsListJson(cfg, models);
        } catch (Exception ignored) {
        }
        return root.toString();
    }

    private static void fillLocalGenAiModelsListJson(JSONObject cfg, JSONArray models) throws Exception {
        if (cfg == null || !cfg.optBoolean("enabled", false)) {
            return;
        }
        List<AiProfileStore.ProfileSpec> allSpecs = AiProfileStore.extractSpecs(cfg);
        List<AiProfileStore.ProfileSpec> usable = filterUsableSpecs(allSpecs);
        List<AiProfileStore.ProfileSpec> genAiUsable = new ArrayList<>();
        for (AiProfileStore.ProfileSpec s : usable) {
            if ("genai".equals(s.wireProtocol)) {
                genAiUsable.add(s);
            }
        }
        if (genAiUsable.isEmpty()) {
            return;
        }
        boolean multiMode = cfg.optBoolean("multiProviderMode", false)
                || "multi".equals(cfg.optString("activeProvider", ""));
        if (shouldAdvertiseByokOrchestrator(true, genAiUsable.size())) {
            JSONObject orch = new JSONObject();
            orch.put("name", "models/" + BYOK_ORCHESTRATOR_MODEL_ID);
            orch.put("displayName", "Hybrid Orchestrator");
            orch.put("inputTokenLimit", 1048576L);
            orch.put("outputTokenLimit", 32768L);
            JSONArray methods = new JSONArray();
            methods.put("generateContent");
            methods.put("streamGenerateContent");
            orch.put("supportedGenerationMethods", methods);
            models.put(orch);
        }
        String activeProfileId = cfg.optString("activeProfileId", "");
        AiProfileStore.ProfileSpec activeSpec = resolveActiveSpec(
                genAiUsable, allSpecs, activeProfileId);
        if (activeSpec == null || !"genai".equals(activeSpec.wireProtocol)) {
            activeSpec = genAiUsable.get(0);
        }
        if (multiMode) {
            for (AiProfileStore.ProfileSpec spec : genAiUsable) {
                appendGenAiProfileModels(models, spec, spec.id + "::");
            }
        } else if (activeSpec != null) {
            appendGenAiProfileModels(models, activeSpec, "");
        }
    }

    private static void appendGenAiProfileModels(JSONArray models,
                                                 AiProfileStore.ProfileSpec spec,
                                                 String prefix) throws Exception {
        if (spec == null || spec.rawJson == null) return;
        JSONArray mArr = spec.rawJson.optJSONArray("models");
        if (mArr == null) return;
        for (int i = 0; i < mArr.length(); i++) {
            JSONObject m = mArr.optJSONObject(i);
            if (m == null || !m.optBoolean("enabled", true)) continue;
            String rawId = m.optString("modelId", "").trim();
            if (rawId.isEmpty()) continue;
            if (rawId.startsWith("models/")) {
                rawId = rawId.substring("models/".length());
            }
            if (rawId.isEmpty()) continue;
            JSONObject item = new JSONObject();
            item.put("name", "models/" + prefix + rawId);
            item.put("displayName", m.optString("displayName", rawId));
            long pInputLimit = m.optLong("maxTokens", 1048576L);
            item.put("inputTokenLimit", pInputLimit);
            item.put("outputTokenLimit", capPublishedMaxOutputTokens(
                    m.optLong("maxOutputTokens", 65536L), pInputLimit));
            JSONArray methods = new JSONArray();
            methods.put("generateContent");
            methods.put("streamGenerateContent");
            item.put("supportedGenerationMethods", methods);
            models.put(item);
        }
    }

    /**
     * Transcribes base64-encoded audio using configured AI provider API keys
     * across enabled profiles (Gemini, Groq Whisper, or OpenAI Whisper).
     */
    public static String transcribeAudio(Context context, String base64Audio, String mimeType) {
        JSONObject res = new JSONObject();
        try {
            if (TextUtils.isEmpty(base64Audio)) {
                res.put("ok", false);
                res.put("error", "Empty audio data");
                return res.toString();
            }
            JSONObject cfg = getConfig(context);
            List<AiProfileStore.ProfileSpec> allSpecs = AiProfileStore.extractSpecs(cfg);
            AiProfileHealth health = AiProfileHealth.getInstance();
            long nowMs = System.currentTimeMillis();
            String resolvedMime = TextUtils.isEmpty(mimeType) ? "audio/wav" : mimeType;

            // 1. Try enabled healthy Gemini profiles first (then cooled-down if needed)
            List<AiProfileStore.ProfileSpec> geminiChain = AiProfileStore.buildCandidateChain(
                    filterByProvider(allSpecs, "gemini"),
                    cfg.optString("activeProfileId", ""), null, "gemini", true, health, nowMs);
            for (AiProfileStore.ProfileSpec p : geminiChain) {
                if (p.apiKey.isEmpty()) continue;
                String base = p.baseUrl.isEmpty() ? "https://generativelanguage.googleapis.com" : p.baseUrl;
                String text = transcribeViaGemini(base, p.apiKey, base64Audio, resolvedMime);
                if (text != null) {
                    res.put("ok", true);
                    res.put("text", text);
                    return res.toString();
                }
            }

            // 2. Try enabled Groq profiles
            List<AiProfileStore.ProfileSpec> groqChain = AiProfileStore.buildCandidateChain(
                    filterByProvider(allSpecs, "groq"),
                    cfg.optString("activeProfileId", ""), null, "groq", true, health, nowMs);
            for (AiProfileStore.ProfileSpec p : groqChain) {
                if (p.apiKey.isEmpty()) continue;
                String base = p.baseUrl.isEmpty() ? "https://api.groq.com/openai/v1" : p.baseUrl;
                String text = transcribeViaWhisper(base + "/audio/transcriptions",
                        p.apiKey, "whisper-large-v3-turbo", base64Audio, mimeType);
                if (text != null) {
                    res.put("ok", true);
                    res.put("text", text);
                    return res.toString();
                }
            }

            // 3. Try enabled OpenAI profiles
            List<AiProfileStore.ProfileSpec> openaiChain = AiProfileStore.buildCandidateChain(
                    filterByProvider(allSpecs, "openai"),
                    cfg.optString("activeProfileId", ""), null, "openai", true, health, nowMs);
            for (AiProfileStore.ProfileSpec p : openaiChain) {
                if (p.apiKey.isEmpty()) continue;
                String base = p.baseUrl.isEmpty() ? "https://api.openai.com/v1" : p.baseUrl;
                String text = transcribeViaWhisper(base + "/audio/transcriptions",
                        p.apiKey, "whisper-1", base64Audio, mimeType);
                if (text != null) {
                    res.put("ok", true);
                    res.put("text", text);
                    return res.toString();
                }
            }

            res.put("ok", false);
            res.put("error", "Device speech recognition is unavailable and no Gemini/Groq/OpenAI API key is configured.");
        } catch (Exception e) {
            try {
                res.put("ok", false);
                res.put("error", e.getMessage() != null ? e.getMessage() : "Failed to transcribe audio");
            } catch (Exception ignored) {
            }
        }
        return res.toString();
    }

    private static List<AiProfileStore.ProfileSpec> filterByProvider(List<AiProfileStore.ProfileSpec> allSpecs,
                                                                     String providerId) {
        List<AiProfileStore.ProfileSpec> out = new ArrayList<>();
        if (allSpecs == null) return out;
        for (AiProfileStore.ProfileSpec s : allSpecs) {
            if (providerId.equalsIgnoreCase(s.providerId)) {
                out.add(s);
            }
        }
        return out;
    }

    private static String transcribeViaGemini(String baseUrl, String apiKey,
                                              String base64Audio, String mimeType) {
        HttpURLConnection conn = null;
        try {
            String endpoint = baseUrl.endsWith("/v1beta")
                    ? baseUrl + "/models/gemini-2.5-flash:generateContent"
                    : baseUrl + "/v1beta/models/gemini-2.5-flash:generateContent";
            JSONObject payload = new JSONObject();
            JSONArray contents = new JSONArray();
            JSONObject userTurn = new JSONObject();
            JSONArray parts = new JSONArray();

            JSONObject inlinePart = new JSONObject();
            JSONObject inlineData = new JSONObject();
            inlineData.put("mimeType", mimeType.split(";")[0].trim());
            inlineData.put("data", base64Audio);
            inlinePart.put("inlineData", inlineData);
            parts.put(inlinePart);

            JSONObject promptPart = new JSONObject();
            promptPart.put("text", "Transcribe the spoken words in this audio accurately. Output ONLY the raw transcribed text with no extra commentary, no markdown, and no quotes. If there is no speech, output an empty string.");
            parts.put(promptPart);

            userTurn.put("parts", parts);
            contents.put(userTurn);
            payload.put("contents", contents);

            byte[] body = payload.toString().getBytes(StandardCharsets.UTF_8);
            conn = (HttpURLConnection) new URL(endpoint).openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(30000);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setRequestProperty("x-goog-api-key", apiKey);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body);
                os.flush();
            }
            int code = conn.getResponseCode();
            if (code >= 200 && code < 300) {
                String resp = readStreamToString(conn.getInputStream());
                JSONObject json = new JSONObject(resp);
                JSONArray cands = json.optJSONArray("candidates");
                if (cands != null && cands.length() > 0) {
                    JSONObject content = cands.optJSONObject(0).optJSONObject("content");
                    if (content != null) {
                        JSONArray rParts = content.optJSONArray("parts");
                        if (rParts != null && rParts.length() > 0) {
                            return rParts.optJSONObject(0).optString("text", "").trim();
                        }
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "transcribeViaGemini failed: " + e.getMessage());
        } finally {
            if (conn != null) conn.disconnect();
        }
        return null;
    }

    private static String transcribeViaWhisper(String urlStr, String apiKey, String model,
                                               String base64Audio, String mimeType) {
        HttpURLConnection conn = null;
        try {
            byte[] audioBytes = android.util.Base64.decode(base64Audio, android.util.Base64.DEFAULT);
            String boundary = "----AgyVoiceBoundary" + System.currentTimeMillis();
            String ext = (mimeType != null && mimeType.contains("webm")) ? "webm" : "wav";
            String cleanMime = (mimeType != null && !mimeType.isEmpty()) ? mimeType.split(";")[0].trim() : "audio/wav";

            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            String part1 = "--" + boundary + "\r\n"
                    + "Content-Disposition: form-data; name=\"file\"; filename=\"speech." + ext + "\"\r\n"
                    + "Content-Type: " + cleanMime + "\r\n\r\n";
            baos.write(part1.getBytes(StandardCharsets.UTF_8));
            baos.write(audioBytes);
            String part2 = "\r\n--" + boundary + "\r\n"
                    + "Content-Disposition: form-data; name=\"model\"\r\n\r\n"
                    + model + "\r\n"
                    + "--" + boundary + "--\r\n";
            baos.write(part2.getBytes(StandardCharsets.UTF_8));

            byte[] body = baos.toByteArray();
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(30000);
            conn.setDoOutput(true);
            conn.setRequestProperty("Authorization", "Bearer " + apiKey);
            conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body);
                os.flush();
            }
            int code = conn.getResponseCode();
            if (code >= 200 && code < 300) {
                String resp = readStreamToString(conn.getInputStream());
                JSONObject json = new JSONObject(resp);
                return json.optString("text", "").trim();
            }
        } catch (Exception e) {
            Log.w(TAG, "transcribeViaWhisper failed: " + e.getMessage());
        } finally {
            if (conn != null) conn.disconnect();
        }
        return null;
    }

    private static void writeHttpJsonError(OutputStream out, int status, String msg) throws Exception {
        JSONObject err = new JSONObject();
        JSONObject inner = new JSONObject();
        inner.put("message", msg);
        inner.put("type", "gateway_error");
        err.put("error", inner);
        byte[] bytes = err.toString().getBytes(StandardCharsets.UTF_8);
        String header = "HTTP/1.1 " + status + " Error\r\n"
                + "Content-Type: application/json; charset=utf-8\r\n"
                + "Content-Length: " + bytes.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(header.getBytes(StandardCharsets.UTF_8));
        out.write(bytes);
        out.flush();
    }

    private static boolean isNonChatModel(String id) {
        String lower = id.toLowerCase();
        return lower.contains("embedding") || lower.contains("whisper")
                || lower.contains("tts") || lower.contains("moderation")
                || lower.contains("dall-e") || lower.contains("imagen")
                || lower.contains("text-embedding") || lower.contains("aqa");
    }

    private static final int MAX_STREAM_READ_BYTES = 16 * 1024 * 1024;

    private static String readStreamToString(InputStream in) throws Exception {
        return readStreamToString(in, MAX_STREAM_READ_BYTES);
    }

    private static String readStreamToString(InputStream in, int maxBytes) throws Exception {
        if (in == null) return "";
        int limit = maxBytes > 0 ? maxBytes : MAX_STREAM_READ_BYTES;
        try (InputStream is = in; ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int total = 0;
            int n;
            while ((n = is.read(buf)) != -1) {
                if (n > limit - total) {
                    throw new java.io.IOException("Response body exceeds maximum size (" + limit + " bytes)");
                }
                baos.write(buf, 0, n);
                total += n;
            }
            return baos.toString("UTF-8");
        }
    }

    private static JSONObject mergeWithDefaults(JSONObject defaults, JSONObject saved) {
        try {
            if (saved.has("enabled")) {
                defaults.put("enabled", saved.optBoolean("enabled", false));
            }
            if (saved.has("activeProvider")) {
                defaults.put("activeProvider", saved.optString("activeProvider", "gemini"));
            }
            JSONObject defProviders = defaults.optJSONObject("providers");
            JSONObject savedProviders = saved.optJSONObject("providers");
            if (defProviders != null && savedProviders != null) {
                Iterator<String> keys = savedProviders.keys();
                while (keys.hasNext()) {
                    String k = keys.next();
                    JSONObject sProv = savedProviders.optJSONObject(k);
                    if (sProv == null) continue;
                    JSONObject dProv = defProviders.optJSONObject(k);
                    if (dProv == null) {
                        defProviders.put(k, sProv);
                        continue;
                    }
                    if (sProv.has("apiKey")) {
                        dProv.put("apiKey", sProv.optString("apiKey", ""));
                    }
                    if (sProv.has("baseUrl") && !sProv.optString("baseUrl", "").trim().isEmpty()) {
                        dProv.put("baseUrl", sProv.optString("baseUrl", "").trim());
                    }
                    if (sProv.has("wireProtocol") && !sProv.optString("wireProtocol", "").trim().isEmpty()) {
                        String savedProto = sProv.optString("wireProtocol", "").trim();
                        // Upgrade legacy default 'openai' on anthropic provider to native 'anthropic'
                        if ("anthropic".equals(k) && "openai".equals(savedProto)
                                && dProv.optString("baseUrl", "").contains("api.anthropic.com")) {
                            savedProto = "anthropic";
                        }
                        dProv.put("wireProtocol", savedProto);
                    }
                    if (sProv.has("customHeaders") && sProv.optJSONObject("customHeaders") != null) {
                        dProv.put("customHeaders", sProv.optJSONObject("customHeaders"));
                    }
                    if (sProv.has("models") && sProv.optJSONArray("models") != null
                            && sProv.optJSONArray("models").length() > 0) {
                        dProv.put("models", sProv.optJSONArray("models"));
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "mergeWithDefaults error: " + e.getMessage());
        }
        return defaults;
    }

    private static JSONArray buildDefaultAnthropicModelsArray() throws Exception {
        JSONArray arr = new JSONArray();
        arr.put(makeModel("claude-sonnet-4-5-20250929", "Claude 4.5 Sonnet", true, true, 200000L, 64000L));
        arr.put(makeModel("claude-sonnet-4-20250514", "Claude 4 Sonnet", true, true, 200000L, 64000L));
        arr.put(makeModel("claude-opus-4-20250514", "Claude 4 Opus", true, true, 200000L, 32000L));
        arr.put(makeModel("claude-3-7-sonnet-latest", "Claude 3.7 Sonnet", true, true, 200000L, 64000L));
        arr.put(makeModel("claude-3-5-haiku-latest", "Claude 3.5 Haiku", false, true, 200000L, 8192L));
        return arr;
    }

    private static JSONObject buildDefaultConfig() {
        JSONObject root = new JSONObject();
        try {
            root.put("enabled", false);
            root.put("activeProvider", "gemini");

            JSONObject providers = new JSONObject();

            // 1. Google Gemini API
            providers.put("gemini", makeProvider(
                    "Google Gemini API",
                    "Use an API Key from Google AI Studio (aistudio.google.com)",
                    "https://generativelanguage.googleapis.com",
                    "genai",
                    new JSONObject[]{
                            makeModel("gemini-2.5-pro", "Gemini 2.5 Pro", true, true, 1048576L, 65536L),
                            makeModel("gemini-2.5-flash", "Gemini 2.5 Flash", true, true, 1048576L, 65536L),
                            makeModel("gemini-2.5-flash-lite-preview-06-17", "Gemini 2.5 Flash-Lite", true, true, 1048576L, 65536L),
                            makeModel("gemini-2.0-flash", "Gemini 2.0 Flash", false, true, 1048576L, 8192L)
                    }
            ));

            // 2. OpenAI
            providers.put("openai", makeProvider(
                    "OpenAI",
                    "GPT-4.1, GPT-4o, o3, and o4-mini using your OpenAI API Key",
                    "https://api.openai.com/v1",
                    "openai",
                    new JSONObject[]{
                            makeModel("gpt-4.1", "GPT-4.1", false, true, 1047576L, 32768L),
                            makeModel("gpt-4.1-mini", "GPT-4.1 Mini", false, true, 1047576L, 32768L),
                            makeModel("gpt-4o", "GPT-4o", false, true, 128000L, 16384L),
                            makeModel("o4-mini", "OpenAI o4-mini (Reasoning)", true, true, 200000L, 100000L),
                            makeModel("o3", "OpenAI o3 (Reasoning)", true, true, 200000L, 100000L)
                    }
            ));

            // 3. Anthropic Claude (Native /v1/messages protocol)
            providers.put("anthropic", makeProvider(
                    "Anthropic Claude",
                    "Claude 4.5 / 4 Sonnet, Opus 4 & Claude 3.7 via Anthropic Messages API (/v1/messages)",
                    "https://api.anthropic.com/v1",
                    "anthropic",
                    new JSONObject[]{
                            makeModel("claude-sonnet-4-5-20250929", "Claude 4.5 Sonnet", true, true, 200000L, 64000L),
                            makeModel("claude-sonnet-4-20250514", "Claude 4 Sonnet", true, true, 200000L, 64000L),
                            makeModel("claude-opus-4-20250514", "Claude 4 Opus", true, true, 200000L, 32000L),
                            makeModel("claude-3-7-sonnet-latest", "Claude 3.7 Sonnet", true, true, 200000L, 64000L),
                            makeModel("claude-3-5-haiku-latest", "Claude 3.5 Haiku", false, true, 200000L, 8192L)
                    }
            ));

            // 4. Custom Anthropic Endpoint (Any Anthropic /v1/messages compatible proxy or provider)
            providers.put("custom_anthropic", makeProvider(
                    "Custom Anthropic Endpoint",
                    "Any Anthropic Messages API (/v1/messages) compatible endpoint, proxy, or relay (Claude Proxy, LiteLLM, Bedrock Gateway, Zhipu GLM, MiniMax, etc.)",
                    "https://api.anthropic.com/v1",
                    "anthropic",
                    new JSONObject[]{
                            makeModel("claude-sonnet-4-5-20250929", "Claude 4.5 Sonnet (Custom)", true, true, 200000L, 64000L),
                            makeModel("claude-sonnet-4-20250514", "Claude 4 Sonnet (Custom)", true, true, 200000L, 64000L),
                            makeModel("claude-opus-4-20250514", "Claude 4 Opus (Custom)", true, true, 200000L, 32000L),
                            makeModel("claude-3-7-sonnet-latest", "Claude 3.7 Sonnet (Custom)", true, true, 200000L, 64000L)
                    }
            ));

            // 5. OpenRouter
            providers.put("openrouter", makeProvider(
                    "OpenRouter (All AI Models)",
                    "Access hundreds of AI models (Claude, Gemini, GPT, DeepSeek, Llama, Qwen) with a single API Key",
                    "https://openrouter.ai/api/v1",
                    "openai",
                    new JSONObject[]{
                            makeModel("anthropic/claude-sonnet-4", "Claude 4 Sonnet (OpenRouter)", true, true, 200000L, 64000L),
                            makeModel("anthropic/claude-3.7-sonnet", "Claude 3.7 Sonnet (OpenRouter)", true, true, 200000L, 64000L),
                            makeModel("google/gemini-2.5-pro-preview", "Gemini 2.5 Pro (OpenRouter)", true, true, 1048576L, 65536L),
                            makeModel("google/gemini-2.5-flash-preview", "Gemini 2.5 Flash (OpenRouter)", true, true, 1048576L, 65536L),
                            makeModel("openai/gpt-4.1", "GPT-4.1 (OpenRouter)", false, true, 1047576L, 32768L),
                            makeModel("deepseek/deepseek-r1", "DeepSeek R1 (OpenRouter)", true, true, 128000L, 32768L),
                            makeModel("deepseek/deepseek-chat-v3-0324", "DeepSeek V3 (OpenRouter)", false, true, 128000L, 16384L),
                            makeModel("qwen/qwq-32b", "Qwen QwQ 32B (OpenRouter)", true, true, 128000L, 16384L)
                    }
            ));

            // 6. DeepSeek
            providers.put("deepseek", makeProvider(
                    "DeepSeek",
                    "Official DeepSeek V3 (Chat) & DeepSeek R1 (Reasoner) API",
                    "https://api.deepseek.com/v1",
                    "openai",
                    new JSONObject[]{
                            makeModel("deepseek-chat", "DeepSeek V3 (Chat)", false, true, 64000L, 8192L),
                            makeModel("deepseek-reasoner", "DeepSeek R1 (Reasoner)", true, true, 64000L, 8192L)
                    }
            ));

            // 7. Groq Cloud
            providers.put("groq", makeProvider(
                    "Groq Cloud",
                    "Ultra-fast LPU inference for Llama 3.3, DeepSeek R1 Distill, and Qwen QwQ",
                    "https://api.groq.com/openai/v1",
                    "openai",
                    new JSONObject[]{
                            makeModel("llama-3.3-70b-versatile", "Llama 3.3 70B Versatile", false, true, 128000L, 32768L),
                            makeModel("deepseek-r1-distill-llama-70b", "DeepSeek R1 Distill Llama 70B", true, true, 128000L, 16384L),
                            makeModel("qwen-qwq-32b", "Qwen QwQ 32B", true, true, 128000L, 16384L),
                            makeModel("llama-3.1-8b-instant", "Llama 3.1 8B Instant", false, true, 128000L, 8192L)
                    }
            ));

            // 8. xAI Grok
            providers.put("xai", makeProvider(
                    "xAI (Grok)",
                    "Grok 3 & Grok 3 Mini using your xAI API Key",
                    "https://api.x.ai/v1",
                    "openai",
                    new JSONObject[]{
                            makeModel("grok-3-beta", "Grok 3", false, true, 131072L, 16384L),
                            makeModel("grok-3-mini-beta", "Grok 3 Mini (Reasoning)", true, true, 131072L, 16384L)
                    }
            ));

            // 9. Mistral AI
            providers.put("mistral", makeProvider(
                    "Mistral AI / Codestral",
                    "Codestral & Mistral Large using your Mistral API Key",
                    "https://api.mistral.ai/v1",
                    "openai",
                    new JSONObject[]{
                            makeModel("codestral-latest", "Codestral (Coding)", false, true, 256000L, 16384L),
                            makeModel("mistral-large-latest", "Mistral Large", false, true, 128000L, 16384L)
                    }
            ));

            // 10. Custom OpenAI / Anthropic / Gemini Compatible Endpoint
            providers.put("custom", makeProvider(
                    "Custom Endpoint / Local LLM",
                    "Any OpenAI-, Anthropic-, or Gemini-compatible endpoint (Ollama, vLLM, LiteLLM, Together, Fireworks, etc.)",
                    "http://127.0.0.1:11434/v1",
                    "openai",
                    new JSONObject[]{
                            makeModel("qwen2.5-coder:7b", "Qwen 2.5 Coder 7B (Local)", false, true, 128000L, 8192L)
                    }
            ));

            root.put("providers", providers);
        } catch (Exception ignored) {
        }
        return root;
    }

    private static JSONObject makeProvider(String name, String description,
                                           String baseUrl, String wireProtocol,
                                           JSONObject[] defaultModels) throws Exception {
        JSONObject p = new JSONObject();
        p.put("name", name);
        p.put("description", description);
        p.put("apiKey", "");
        p.put("baseUrl", baseUrl);
        p.put("wireProtocol", wireProtocol);
        p.put("customHeaders", new JSONObject());
        JSONArray arr = new JSONArray();
        for (JSONObject m : defaultModels) {
            arr.put(m);
        }
        p.put("models", arr);
        return p;
    }

    private static JSONObject makeModel(String modelId, String displayName,
                                        boolean supportsThinking, boolean enabled,
                                        long maxTokens, long maxOutputTokens) throws Exception {
        JSONObject m = new JSONObject();
        m.put("modelId", modelId);
        m.put("displayName", displayName);
        m.put("supportsThinking", supportsThinking);
        m.put("enabled", enabled);
        m.put("maxTokens", maxTokens);
        m.put("maxOutputTokens", capPublishedMaxOutputTokens(maxOutputTokens, maxTokens));
        return m;
    }
}
