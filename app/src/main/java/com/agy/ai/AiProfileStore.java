package com.agy.ai;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Multi-profile BYOK store, v1->v2 config migration, failover candidate ordering,
 * and cross-provider model mapping.
 */
public final class AiProfileStore {

    public static final int CURRENT_SCHEMA_VERSION = 2;
    public static final int DEFAULT_COOLDOWN_SECONDS = 300;
    public static final String BYOK_MODEL_PREFIX = "agy-byok::";
    public static final String AUTO_PROFILE_ID = "auto";
    public static final String BYOK_EFFORT_MARKER = "::effort=";
    public static final int BYOK_PLACEHOLDER_START = 1500;
    public static final int BYOK_PLACEHOLDER_MAX = 1650;
    public static final int BYOK_ORCHESTRATOR_SLOT = 1650;
    public static final int DEFAULT_MAX_LOCAL_TOOLS = 24;
    public static final int MIN_LOCAL_TOOLS = 4;
    public static final int MAX_LOCAL_TOOLS = 128;

    private static final String[] CANONICAL_EFFORT_ORDER = new String[]{
            "none", "minimal", "low", "medium", "high", "xhigh", "max"
    };

    private static final String[] PROVIDER_ORDER = new String[]{
            "gemini", "openrouter", "openai", "anthropic", "custom_anthropic",
            "deepseek", "groq", "xai", "mistral", "custom"
    };

    private AiProfileStore() {
    }

    public static final class ProfileSpec {
        public final String id;
        public final String name;
        public final String providerId;
        public final String apiKey;
        public final String baseUrl;
        public final String wireProtocol;
        public final boolean enabled;
        public final int priority;
        public final boolean hasCustomHeaders;
        public final List<String> enabledModelIds;
        public final List<String> allModelIds;
        public final List<String> thinkingModelIds;
        public final JSONObject rawJson;

        public ProfileSpec(String id, String name, String providerId, String apiKey,
                           String baseUrl, String wireProtocol, boolean enabled, int priority,
                           boolean hasCustomHeaders, List<String> enabledModelIds,
                           List<String> allModelIds, List<String> thinkingModelIds,
                           JSONObject rawJson) {
            this.id = id != null ? id : "";
            this.name = name != null ? name : "";
            this.providerId = providerId != null ? providerId : "custom";
            this.apiKey = apiKey != null ? apiKey.trim() : "";
            this.baseUrl = trimTrailingSlashes(baseUrl);
            this.wireProtocol = normalizeWireProtocol(wireProtocol, this.providerId);
            this.enabled = enabled;
            this.priority = priority;
            this.hasCustomHeaders = hasCustomHeaders;
            this.enabledModelIds = enabledModelIds != null ? enabledModelIds : Collections.<String>emptyList();
            this.allModelIds = allModelIds != null ? allModelIds : Collections.<String>emptyList();
            this.thinkingModelIds = thinkingModelIds != null ? thinkingModelIds : Collections.<String>emptyList();
            this.rawJson = rawJson;
        }
    }

    public static boolean isKeylessAllowed(String providerId) {
        return "custom".equals(providerId) || "custom_anthropic".equals(providerId);
    }

    public static String normalizeWireProtocol(String rawProtocol, String providerId) {
        String p = rawProtocol != null ? rawProtocol.trim().toLowerCase(Locale.US) : "";
        if ("genai".equals(p) || "gemini".equals(p)) {
            return "genai";
        }
        if ("anthropic".equals(p) || "messages".equals(p)) {
            return "anthropic";
        }
        if ("openai".equals(p)) {
            return "openai";
        }
        if ("gemini".equalsIgnoreCase(providerId)) {
            return "genai";
        }
        if ("anthropic".equalsIgnoreCase(providerId) || "custom_anthropic".equalsIgnoreCase(providerId)) {
            return "anthropic";
        }
        return "openai";
    }

    public static boolean isUsableProfile(ProfileSpec p) {
        if (p == null || !p.enabled) {
            return false;
        }
        if (!p.apiKey.isEmpty() || p.hasCustomHeaders) {
            return true;
        }
        return isKeylessAllowed(p.providerId) && !p.baseUrl.isEmpty();
    }

    public static boolean shouldUseNativeGenAiGateway(List<ProfileSpec> enabledUsable,
                                                     ProfileSpec active,
                                                     boolean autoFailover,
                                                     boolean multiProviderMode) {
        if (multiProviderMode || active == null || !"genai".equals(active.wireProtocol)) {
            return false;
        }
        if (!autoFailover) {
            return true;
        }
        if (enabledUsable == null || enabledUsable.isEmpty()) {
            return true;
        }
        for (ProfileSpec p : enabledUsable) {
            if (p != null && !"genai".equals(p.wireProtocol)) {
                return false;
            }
        }
        return true;
    }

    public static List<ProfileSpec> buildCandidateChain(List<ProfileSpec> allProfiles,
                                                        String activeProfileId,
                                                        String preferredProfileId,
                                                        String preferredProviderId,
                                                        boolean autoFailover,
                                                        final AiProfileHealth health,
                                                        long nowMs) {
        List<ProfileSpec> usable = new ArrayList<>();
        if (allProfiles != null) {
            for (ProfileSpec p : allProfiles) {
                if (isUsableProfile(p)) {
                    usable.add(p);
                }
            }
        }
        if (usable.isEmpty()) {
            return Collections.emptyList();
        }

        Collections.sort(usable, new Comparator<ProfileSpec>() {
            @Override
            public int compare(ProfileSpec a, ProfileSpec b) {
                return Integer.compare(a.priority, b.priority);
            }
        });

        String effPreferredId = AUTO_PROFILE_ID.equals(preferredProfileId) ? null : preferredProfileId;
        ProfileSpec primary = findById(usable, effPreferredId);
        if (primary == null && preferredProviderId != null && !preferredProviderId.isEmpty()) {
            primary = findFirstByProvider(usable, preferredProviderId);
        }
        if (primary == null) {
            primary = findById(usable, activeProfileId);
        }
        if (primary == null) {
            primary = usable.get(0);
        }

        if (!autoFailover) {
            if (health != null && health.isHardBlocked(primary.id, nowMs)) {
                return Collections.emptyList();
            }
            return Collections.singletonList(primary);
        }

        List<ProfileSpec> chain = new ArrayList<>();
        Set<String> addedIds = new LinkedHashSet<>();

        boolean primaryHardBlocked = health != null && health.isHardBlocked(primary.id, nowMs);
        boolean primaryInCooldown = health != null && health.isInCooldown(primary.id, nowMs);
        if (!primaryHardBlocked && !primaryInCooldown) {
            chain.add(primary);
            addedIds.add(primary.id);
        }

        // Same-provider healthy backups first (strictly excluding hard-blocked profiles)
        for (ProfileSpec p : usable) {
            if (addedIds.contains(p.id)) continue;
            if (p.providerId.equalsIgnoreCase(primary.providerId)
                    && (health == null || (!health.isHardBlocked(p.id, nowMs) && !health.isInCooldown(p.id, nowMs)))) {
                chain.add(p);
                addedIds.add(p.id);
            }
        }

        // Cross-provider healthy backups next (strictly excluding hard-blocked profiles)
        for (ProfileSpec p : usable) {
            if (addedIds.contains(p.id)) continue;
            if (health == null || (!health.isHardBlocked(p.id, nowMs) && !health.isInCooldown(p.id, nowMs))) {
                chain.add(p);
                addedIds.add(p.id);
            }
        }

        // Last-resort recovery: ONLY transient cooled-down profiles (NEVER hard-blocked exhausted/auth-error keys)
        List<ProfileSpec> transientCooled = new ArrayList<>();
        for (ProfileSpec p : usable) {
            if (addedIds.contains(p.id)) continue;
            if (health != null && health.isHardBlocked(p.id, nowMs)) {
                continue;
            }
            transientCooled.add(p);
        }
        Collections.sort(transientCooled, new Comparator<ProfileSpec>() {
            @Override
            public int compare(ProfileSpec a, ProfileSpec b) {
                long ca = health != null ? health.getCooldownUntilMs(a.id) : 0L;
                long cb = health != null ? health.getCooldownUntilMs(b.id) : 0L;
                int cmp = Long.compare(ca, cb);
                return cmp != 0 ? cmp : Integer.compare(a.priority, b.priority);
            }
        });
        for (ProfileSpec p : transientCooled) {
            chain.add(p);
            addedIds.add(p.id);
        }

        return chain;
    }

    /**
     * Picks the active profile if usable and not hard-blocked, otherwise the highest-priority
     * healthy usable profile. Falls back to active/first usable only when all profiles are blocked.
     */
    public static ProfileSpec selectFirstHealthyProfile(List<ProfileSpec> usable,
                                                      String activeProfileId,
                                                      AiProfileHealth health,
                                                      long nowMs) {
        if (usable == null || usable.isEmpty()) {
            return null;
        }
        List<ProfileSpec> sorted = new ArrayList<>(usable);
        Collections.sort(sorted, new Comparator<ProfileSpec>() {
            @Override
            public int compare(ProfileSpec a, ProfileSpec b) {
                return Integer.compare(a.priority, b.priority);
            }
        });
        ProfileSpec active = findById(sorted, activeProfileId);
        if (active != null && (health == null || !health.isHardBlocked(active.id, nowMs))) {
            return active;
        }
        for (ProfileSpec p : sorted) {
            if (health == null || !health.isHardBlocked(p.id, nowMs)) {
                return p;
            }
        }
        return active != null ? active : sorted.get(0);
    }

    public static String resolveModelForProfile(ProfileSpec target,
                                                String requestedModelId,
                                                String originProviderId,
                                                boolean requestedIsReasoning) {
        if (target == null) {
            return requestedModelId != null ? requestedModelId : "";
        }
        String req = requestedModelId != null ? requestedModelId.trim() : "";

        // 1. Exact case-insensitive match in target's enabled models
        if (!req.isEmpty()) {
            for (String m : target.enabledModelIds) {
                if (m.equalsIgnoreCase(req)) {
                    return m;
                }
            }
            for (String m : target.allModelIds) {
                if (m.equalsIgnoreCase(req)) {
                    return m;
                }
            }
        }

        // 2. Normalized vendor/date-suffix match (e.g., google/gemini-2.5-pro-preview <-> gemini-2.5-pro)
        String reqNorm = normalizeModelKey(req);
        if (!reqNorm.isEmpty()) {
            for (String m : target.enabledModelIds) {
                String candNorm = normalizeModelKey(m);
                if (candNorm.equals(reqNorm) || candNorm.contains(reqNorm) || reqNorm.contains(candNorm)) {
                    return m;
                }
            }
            for (String m : target.allModelIds) {
                String candNorm = normalizeModelKey(m);
                if (candNorm.equals(reqNorm) || candNorm.contains(reqNorm) || reqNorm.contains(candNorm)) {
                    return m;
                }
            }
        }

        // 3. Same provider family passthrough
        if (!req.isEmpty() && originProviderId != null && originProviderId.equalsIgnoreCase(target.providerId)) {
            return req;
        }

        // 4. Cross-provider fallback: prefer reasoning model if requested was reasoning
        if (requestedIsReasoning && !target.thinkingModelIds.isEmpty()) {
            return target.thinkingModelIds.get(0);
        }
        if (!target.enabledModelIds.isEmpty()) {
            return target.enabledModelIds.get(0);
        }
        if (!target.allModelIds.isEmpty()) {
            return target.allModelIds.get(0);
        }
        return req;
    }

    public static boolean isReasoningModelId(String id) {
        if (id == null) return false;
        String lower = id.toLowerCase(Locale.US);
        return lower.contains("o1") || lower.contains("o3") || lower.contains("o4")
                || lower.contains("reasoner") || lower.contains("-r1") || lower.contains("/r1")
                || lower.contains("qwq") || lower.contains("thinking")
                || lower.contains("claude-3-7") || lower.contains("claude-sonnet-4")
                || lower.contains("claude-opus-4") || lower.contains("claude-4")
                || lower.contains("gemini-2.5") || lower.contains("gemini-3")
                || lower.contains("grok-3-mini");
    }

    public static String stripGenAiKeyQueryParam(String rawPath) {
        if (rawPath == null || rawPath.isEmpty()) {
            return "/";
        }
        int qIdx = rawPath.indexOf('?');
        if (qIdx < 0) {
            return rawPath;
        }
        String path = rawPath.substring(0, qIdx);
        String query = rawPath.substring(qIdx + 1);
        if (query.isEmpty()) {
            return path;
        }
        String[] parts = query.split("&");
        StringBuilder kept = new StringBuilder();
        for (String part : parts) {
            if (part.isEmpty()) continue;
            if (part.startsWith("key=") || "key".equals(part)) {
                continue;
            }
            if (kept.length() > 0) {
                kept.append('&');
            }
            kept.append(part);
        }
        return kept.length() > 0 ? (path + "?" + kept) : path;
    }

    public static String extractGenAiModelFromPath(String cleanPath) {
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
        int colonIdx = rest.indexOf(':');
        if (colonIdx >= 0) {
            rest = rest.substring(0, colonIdx);
        }
        int slashIdx = rest.indexOf('/');
        if (slashIdx >= 0) {
            rest = rest.substring(0, slashIdx);
        }
        return rest.trim();
    }

    public static String rewriteGenAiModelInPath(String cleanPath, String newModelId) {
        if (cleanPath == null || newModelId == null || newModelId.trim().isEmpty()) {
            return cleanPath;
        }
        int idx = cleanPath.indexOf("/models/");
        if (idx < 0) {
            return cleanPath;
        }
        int modelStart = idx + "/models/".length();
        int end = cleanPath.length();
        for (int i = modelStart; i < cleanPath.length(); i++) {
            char c = cleanPath.charAt(i);
            if (c == ':' || c == '?' || c == '/') {
                end = i;
                break;
            }
        }
        return cleanPath.substring(0, modelStart) + newModelId.trim() + cleanPath.substring(end);
    }

    public static String normalizeEffortValue(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.trim().toLowerCase(Locale.US);
        if (s.isEmpty()) {
            return "";
        }
        if ("off".equals(s) || "disabled".equals(s)) {
            return "none";
        }
        if ("extra_high".equals(s) || "extra high".equals(s) || "extra-high".equals(s)) {
            return "xhigh";
        }
        for (String c : CANONICAL_EFFORT_ORDER) {
            if (c.equals(s)) {
                return c;
            }
        }
        return "";
    }

    public static List<String> canonicalizeEfforts(List<String> rawEfforts) {
        if (rawEfforts == null || rawEfforts.isEmpty()) {
            return Collections.emptyList();
        }
        Set<String> present = new LinkedHashSet<>();
        for (String r : rawEfforts) {
            String norm = normalizeEffortValue(r);
            if (!norm.isEmpty()) {
                present.add(norm);
            }
        }
        if (present.isEmpty()) {
            return Collections.emptyList();
        }
        List<String> out = new ArrayList<>();
        for (String c : CANONICAL_EFFORT_ORDER) {
            if (present.contains(c)) {
                out.add(c);
            }
        }
        return out;
    }

    public static String pickDefaultEffort(List<String> canonicalEfforts, String apiDefault) {
        if (canonicalEfforts == null || canonicalEfforts.isEmpty()) {
            return "";
        }
        String normDef = normalizeEffortValue(apiDefault);
        if (!normDef.isEmpty() && canonicalEfforts.contains(normDef)) {
            return normDef;
        }
        if (canonicalEfforts.contains("medium")) {
            return "medium";
        }
        if (canonicalEfforts.contains("high")) {
            return "high";
        }
        for (String c : canonicalEfforts) {
            if (!"none".equals(c)) {
                return c;
            }
        }
        return canonicalEfforts.get(0);
    }

    public static String formatEffortDisplayName(String effort) {
        String norm = normalizeEffortValue(effort);
        if ("none".equals(norm)) return "Off";
        if ("minimal".equals(norm)) return "Minimal";
        if ("low".equals(norm)) return "Low";
        if ("medium".equals(norm)) return "Medium";
        if ("high".equals(norm)) return "High";
        if ("xhigh".equals(norm)) return "Extra High";
        if ("max".equals(norm)) return "Max";
        return "";
    }

    private static int canonicalEffortIndex(String normEffort) {
        for (int i = 0; i < CANONICAL_EFFORT_ORDER.length; i++) {
            if (CANONICAL_EFFORT_ORDER[i].equals(normEffort)) {
                return i;
            }
        }
        return -1;
    }

    public static String clampEffortForSupported(String requestedEffort, List<String> supportedEfforts) {
        String normReq = normalizeEffortValue(requestedEffort);
        if (normReq.isEmpty()) {
            return "";
        }
        if (supportedEfforts == null) {
            return normReq;
        }
        if (supportedEfforts.isEmpty()) {
            return "";
        }
        List<String> canonical = canonicalizeEfforts(supportedEfforts);
        if (canonical.isEmpty()) {
            return "";
        }
        if (canonical.contains(normReq)) {
            return normReq;
        }
        int reqIdx = canonicalEffortIndex(normReq);
        if (reqIdx < 0) {
            return pickDefaultEffort(canonical, null);
        }
        String best = canonical.get(0);
        int bestDist = Integer.MAX_VALUE;
        for (String cand : canonical) {
            int candIdx = canonicalEffortIndex(cand);
            int dist = Math.abs(candIdx - reqIdx);
            if (dist < bestDist) {
                bestDist = dist;
                best = cand;
            }
        }
        return best;
    }

    public static String makeByokModelKey(String profileId, String rawModelId) {
        String pid = profileId != null ? profileId.trim() : "";
        String mid = rawModelId != null ? rawModelId.trim() : "";
        return BYOK_MODEL_PREFIX + pid + "::" + mid;
    }

    public static String makeByokModelKey(String profileId, String rawModelId, String effort) {
        String base = makeByokModelKey(profileId, rawModelId);
        String eff = normalizeEffortValue(effort);
        return eff.isEmpty() ? base : (base + BYOK_EFFORT_MARKER + eff);
    }

    public static String parseByokModelEffort(String key) {
        if (key == null || !key.startsWith(BYOK_MODEL_PREFIX)) {
            return "";
        }
        int markerIdx = key.lastIndexOf(BYOK_EFFORT_MARKER);
        if (markerIdx < 0) {
            return "";
        }
        String raw = key.substring(markerIdx + BYOK_EFFORT_MARKER.length());
        return normalizeEffortValue(raw);
    }

    /**
     * Parses a hybrid BYOK model key {@code agy-byok::<profileId>::<rawModelId>[::effort=<tier>]}.
     * Returns a 2-element array {@code [profileId, rawModelId]}, or {@code null} if invalid.
     */
    public static String[] parseByokModelKey(String key) {
        if (key == null || !key.startsWith(BYOK_MODEL_PREFIX)) {
            return null;
        }
        String trimmed = key;
        int markerIdx = trimmed.lastIndexOf(BYOK_EFFORT_MARKER);
        if (markerIdx >= 0) {
            trimmed = trimmed.substring(0, markerIdx);
        }
        String rest = trimmed.substring(BYOK_MODEL_PREFIX.length());
        int sep = rest.indexOf("::");
        if (sep <= 0 || sep + 2 >= rest.length()) {
            return null;
        }
        String pid = rest.substring(0, sep).trim();
        String mid = rest.substring(sep + 2).trim();
        if (pid.isEmpty() || mid.isEmpty()) {
            return null;
        }
        return new String[]{pid, mid};
    }

    // -------------------------------------------------------------------------
    // JSON Config Migration & Helpers (Android org.json)
    // -------------------------------------------------------------------------

    public static JSONObject migrateAndNormalizeConfig(JSONObject defaults, JSONObject saved) {
        if (saved == null) {
            saved = new JSONObject();
        }
        try {
            if (saved.has("enabled")) {
                defaults.put("enabled", saved.optBoolean("enabled", false));
            }
            String savedActiveProvider = saved.optString("activeProvider",
                    defaults.optString("activeProvider", "gemini"));
            if (!savedActiveProvider.isEmpty()) {
                defaults.put("activeProvider", savedActiveProvider);
            }

            boolean multiMode = saved.has("multiProviderMode")
                    ? saved.optBoolean("multiProviderMode", false)
                    : "multi".equals(savedActiveProvider);
            defaults.put("multiProviderMode", multiMode);

            boolean autoFailover = saved.has("autoFailover")
                    ? saved.optBoolean("autoFailover", true)
                    : true;
            defaults.put("autoFailover", autoFailover);

            int cooldownSec = saved.optInt("failoverCooldownSeconds", DEFAULT_COOLDOWN_SECONDS);
            if (cooldownSec < 30) cooldownSec = 30;
            if (cooldownSec > 86400) cooldownSec = 86400;
            defaults.put("failoverCooldownSeconds", cooldownSec);

            // Merge saved.providers into defaults.providers first (so defaults are preserved)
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
                        defProviders.put(k, new JSONObject(sProv.toString()));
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

            JSONArray savedProfiles = saved.optJSONArray("profiles");
            JSONArray normalizedProfiles = new JSONArray();
            if (savedProfiles != null && savedProfiles.length() > 0) {
                for (int i = 0; i < savedProfiles.length(); i++) {
                    JSONObject sp = savedProfiles.optJSONObject(i);
                    if (sp == null) continue;
                    JSONObject np = normalizeProfileJson(sp, defProviders, i);
                    normalizedProfiles.put(np);
                }
            } else if (defProviders != null) {
                // Auto-migrate legacy v1 providers into v2 profiles
                boolean isEnabled = defaults.optBoolean("enabled", false);
                List<String> orderedPids = new ArrayList<>();
                if (!"multi".equals(savedActiveProvider) && defProviders.has(savedActiveProvider)) {
                    orderedPids.add(savedActiveProvider);
                }
                for (String pid : PROVIDER_ORDER) {
                    if (!orderedPids.contains(pid)) {
                        orderedPids.add(pid);
                    }
                }
                int prio = 0;
                for (String pid : orderedPids) {
                    JSONObject prov = defProviders.optJSONObject(pid);
                    if (prov == null) continue;
                    String key = prov.optString("apiKey", "").trim();
                    JSONObject ch = prov.optJSONObject("customHeaders");
                    boolean hasCh = ch != null && ch.length() > 0;
                    boolean isActiveCustom = isEnabled
                            && pid.equals(savedActiveProvider)
                            && isKeylessAllowed(pid)
                            && !prov.optString("baseUrl", "").trim().isEmpty();
                    if (key.isEmpty() && !hasCh && !isActiveCustom) {
                        continue;
                    }
                    JSONObject migrated = new JSONObject();
                    migrated.put("id", "migrated_" + pid);
                    migrated.put("name", prov.optString("name", pid));
                    migrated.put("providerId", pid);
                    migrated.put("apiKey", key);
                    migrated.put("baseUrl", prov.optString("baseUrl", ""));
                    migrated.put("wireProtocol", normalizeWireProtocol(
                            prov.optString("wireProtocol", "openai"), pid));
                    migrated.put("customHeaders", ch != null ? new JSONObject(ch.toString()) : new JSONObject());
                    JSONArray mArr = prov.optJSONArray("models");
                    migrated.put("models", mArr != null ? new JSONArray(mArr.toString()) : new JSONArray());
                    migrated.put("enabled", true);
                    migrated.put("priority", prio++);
                    normalizedProfiles.put(migrated);
                }
            }

            // Re-number priorities cleanly 0..N-1
            for (int i = 0; i < normalizedProfiles.length(); i++) {
                JSONObject p = normalizedProfiles.optJSONObject(i);
                if (p != null) {
                    p.put("priority", i);
                }
            }

            String activeProfileId = saved.optString("activeProfileId", "").trim();
            if (activeProfileId.isEmpty() || findProfileJsonInArray(normalizedProfiles, activeProfileId) == null) {
                activeProfileId = pickFirstEnabledProfileId(normalizedProfiles);
            }
            defaults.put("schemaVersion", CURRENT_SCHEMA_VERSION);
            defaults.put("profiles", normalizedProfiles);
            defaults.put("activeProfileId", activeProfileId);

            syncLegacyProvidersFromProfiles(defaults);
        } catch (Exception ignored) {
        }
        return defaults;
    }

    public static void syncLegacyProvidersFromProfiles(JSONObject cfg) {
        try {
            JSONArray profiles = cfg.optJSONArray("profiles");
            JSONObject providers = cfg.optJSONObject("providers");
            if (providers == null) {
                providers = new JSONObject();
                cfg.put("providers", providers);
            }
            String activeProfileId = cfg.optString("activeProfileId", "");
            boolean multiMode = cfg.optBoolean("multiProviderMode", false);

            JSONObject activeProf = findProfileJsonInArray(profiles, activeProfileId);
            if (activeProf == null && profiles != null && profiles.length() > 0) {
                activeProf = profiles.optJSONObject(0);
            }
            if (multiMode) {
                cfg.put("activeProvider", "multi");
            } else if (activeProf != null) {
                cfg.put("activeProvider", activeProf.optString("providerId", "gemini"));
            }

            if (profiles == null) return;
            // Sync each provider's mirror with either the active profile (if matching) or first enabled profile
            for (int i = 0; i < profiles.length(); i++) {
                JSONObject p = profiles.optJSONObject(i);
                if (p == null) continue;
                String pid = p.optString("providerId", "");
                if (pid.isEmpty()) continue;
                boolean isActive = p == activeProf;
                JSONObject target = providers.optJSONObject(pid);
                if (target == null) {
                    target = new JSONObject();
                    providers.put(pid, target);
                }
                if (isActive || target.optString("apiKey", "").trim().isEmpty()) {
                    target.put("apiKey", p.optString("apiKey", ""));
                    target.put("baseUrl", p.optString("baseUrl", ""));
                    target.put("wireProtocol", p.optString("wireProtocol", "openai"));
                    JSONObject ch = p.optJSONObject("customHeaders");
                    target.put("customHeaders", ch != null ? new JSONObject(ch.toString()) : new JSONObject());
                    JSONArray mArr = p.optJSONArray("models");
                    if (mArr != null && mArr.length() > 0) {
                        target.put("models", new JSONArray(mArr.toString()));
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }

    public static List<ProfileSpec> extractSpecs(JSONObject cfg) {
        List<ProfileSpec> out = new ArrayList<>();
        if (cfg == null) {
            return out;
        }
        JSONArray profiles = cfg.optJSONArray("profiles");
        if (profiles != null) {
            for (int i = 0; i < profiles.length(); i++) {
                JSONObject p = profiles.optJSONObject(i);
                if (p == null) continue;
                String id = p.optString("id", "prof_" + i).trim();
                String providerId = p.optString("providerId", "custom").trim();
                String name = p.optString("name", providerId).trim();
                String apiKey = p.optString("apiKey", "").trim();
                String baseUrl = p.optString("baseUrl", "").trim();
                String wireProto = normalizeWireProtocol(p.optString("wireProtocol", "openai"), providerId);
                boolean enabled = p.optBoolean("enabled", true);
                int priority = p.optInt("priority", i);
                JSONObject ch = p.optJSONObject("customHeaders");
                boolean hasCh = ch != null && ch.length() > 0;

                List<String> enabledModels = new ArrayList<>();
                List<String> allModels = new ArrayList<>();
                List<String> thinkingModels = new ArrayList<>();
                JSONArray mArr = p.optJSONArray("models");
                if (mArr != null) {
                    for (int mIdx = 0; mIdx < mArr.length(); mIdx++) {
                        JSONObject m = mArr.optJSONObject(mIdx);
                        if (m == null) continue;
                        String mid = m.optString("modelId", "").trim();
                        if (mid.isEmpty()) continue;
                        allModels.add(mid);
                        if (m.optBoolean("enabled", true)) {
                            enabledModels.add(mid);
                            if (m.optBoolean("supportsThinking", false) || isReasoningModelId(mid)) {
                                thinkingModels.add(mid);
                            }
                        }
                    }
                }
                JSONObject effectiveRaw = p;
                if ("local-huggingface".equals(id)) {
                    boolean missingManaged = !p.has("managedLocalLlm") || !p.optBoolean("managedLocalLlm", false);
                    boolean missingCompact = !p.has("compactLocalPrompt");
                    boolean missingMaxTools = !p.has("maxLocalTools") || p.optInt("maxLocalTools", 0) <= 0;
                    if (missingManaged || missingCompact || missingMaxTools) {
                        try {
                            JSONObject patched = new JSONObject(p.toString());
                            if (missingManaged) {
                                patched.put("managedLocalLlm", true);
                            }
                            if (missingCompact) {
                                patched.put("compactLocalPrompt", true);
                            }
                            if (missingMaxTools) {
                                patched.put("maxLocalTools", DEFAULT_MAX_LOCAL_TOOLS);
                            }
                            effectiveRaw = patched;
                        } catch (Exception ignored) {
                        }
                    }
                }
                out.add(new ProfileSpec(
                        id, name, providerId, apiKey, baseUrl, wireProto,
                        enabled, priority, hasCh, enabledModels, allModels, thinkingModels, effectiveRaw));
            }
        }
        return out;
    }

    public static JSONObject findProfileJsonById(JSONObject cfg, String profileId) {
        if (cfg == null || profileId == null || profileId.isEmpty()) {
            return null;
        }
        return findProfileJsonInArray(cfg.optJSONArray("profiles"), profileId);
    }

    public static JSONObject normalizeProfileJson(JSONObject src, JSONObject defProviders, int index) throws Exception {
        JSONObject out = new JSONObject();
        String providerId = src.optString("providerId", "custom").trim();
        if (providerId.isEmpty() || "multi".equals(providerId)) {
            providerId = "custom";
        }
        JSONObject defProv = defProviders != null ? defProviders.optJSONObject(providerId) : null;

        String id = src.optString("id", "").trim();
        if (id.isEmpty()) {
            id = "prof_" + index + "_" + providerId;
        }
        String defName = defProv != null ? defProv.optString("name", providerId) : providerId;
        String name = src.optString("name", "").trim();
        if (name.isEmpty()) {
            name = defName;
        }
        String baseUrl = src.optString("baseUrl", "").trim();
        if (baseUrl.isEmpty() && defProv != null) {
            baseUrl = defProv.optString("baseUrl", "");
        }
        String rawProto = src.optString("wireProtocol",
                defProv != null ? defProv.optString("wireProtocol", "openai") : "openai");
        String wireProto = normalizeWireProtocol(rawProto, providerId);

        JSONObject ch = src.optJSONObject("customHeaders");
        JSONArray models = src.optJSONArray("models");
        if ((models == null || models.length() == 0) && defProv != null && defProv.optJSONArray("models") != null) {
            models = new JSONArray(defProv.optJSONArray("models").toString());
        } else if (models != null) {
            models = new JSONArray(models.toString());
        }

        out.put("id", id);
        out.put("name", name);
        out.put("providerId", providerId);
        out.put("apiKey", src.optString("apiKey", "").trim());
        out.put("baseUrl", baseUrl);
        out.put("wireProtocol", wireProto);
        out.put("customHeaders", ch != null ? new JSONObject(ch.toString()) : new JSONObject());
        out.put("models", models != null ? models : new JSONArray());
        out.put("enabled", src.optBoolean("enabled", true));
        out.put("priority", src.optInt("priority", index));
        boolean isManagedLocalId = "local-huggingface".equals(id);
        if (src.has("managedLocalLlm") || isManagedLocalId) {
            out.put("managedLocalLlm", isManagedLocalId || src.optBoolean("managedLocalLlm", false));
        }
        if (src.has("compactLocalPrompt") || isManagedLocalId) {
            out.put("compactLocalPrompt", src.has("compactLocalPrompt")
                    ? src.optBoolean("compactLocalPrompt", true)
                    : true);
        }
        if (src.has("maxLocalTools") || isManagedLocalId) {
            int maxLocalTools = src.optInt("maxLocalTools", DEFAULT_MAX_LOCAL_TOOLS);
            if (maxLocalTools <= 0) {
                maxLocalTools = DEFAULT_MAX_LOCAL_TOOLS;
            }
            if (maxLocalTools < MIN_LOCAL_TOOLS) {
                maxLocalTools = MIN_LOCAL_TOOLS;
            }
            if (maxLocalTools > MAX_LOCAL_TOOLS) {
                maxLocalTools = MAX_LOCAL_TOOLS;
            }
            out.put("maxLocalTools", maxLocalTools);
        }
        return out;
    }

    private static JSONObject findProfileJsonInArray(JSONArray arr, String profileId) {
        if (arr == null || profileId == null || profileId.isEmpty()) {
            return null;
        }
        for (int i = 0; i < arr.length(); i++) {
            JSONObject p = arr.optJSONObject(i);
            if (p != null && profileId.equals(p.optString("id", ""))) {
                return p;
            }
        }
        return null;
    }

    private static String pickFirstEnabledProfileId(JSONArray arr) {
        if (arr == null || arr.length() == 0) {
            return "";
        }
        for (int i = 0; i < arr.length(); i++) {
            JSONObject p = arr.optJSONObject(i);
            if (p != null && p.optBoolean("enabled", true)) {
                return p.optString("id", "");
            }
        }
        JSONObject first = arr.optJSONObject(0);
        return first != null ? first.optString("id", "") : "";
    }

    private static ProfileSpec findById(List<ProfileSpec> list, String id) {
        if (id == null || id.isEmpty()) {
            return null;
        }
        for (ProfileSpec p : list) {
            if (id.equals(p.id)) {
                return p;
            }
        }
        return null;
    }

    private static ProfileSpec findFirstByProvider(List<ProfileSpec> list, String providerId) {
        if (providerId == null || providerId.isEmpty()) {
            return null;
        }
        for (ProfileSpec p : list) {
            if (providerId.equalsIgnoreCase(p.providerId)) {
                return p;
            }
        }
        return null;
    }

    private static String normalizeModelKey(String modelId) {
        if (modelId == null) {
            return "";
        }
        String s = modelId.trim().toLowerCase(Locale.US);
        int slash = s.lastIndexOf('/');
        if (slash >= 0 && slash + 1 < s.length()) {
            s = s.substring(slash + 1);
        }
        s = s.replace("-latest", "").replace("-preview", "").replace("-beta", "");
        s = s.replaceAll("-20\\d{6}$", "");
        return s;
    }

    private static String trimTrailingSlashes(String url) {
        String s = url != null ? url.trim() : "";
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }
}
