package com.agy.ai;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Thread-safe in-memory health, cooldown, and failover event tracker for BYOK API profiles.
 */
public final class AiProfileHealth {

    public static final String STATUS_HEALTHY = "healthy";
    public static final String STATUS_EXHAUSTED = "exhausted";
    public static final String STATUS_RATE_LIMITED = "rate_limited";
    public static final String STATUS_AUTH_ERROR = "auth_error";
    public static final String STATUS_SERVER_ERROR = "server_error";
    public static final String STATUS_MODEL_ERROR = "model_error";
    public static final String STATUS_NETWORK_ERROR = "network_error";
    public static final String STATUS_CLIENT_ERROR = "client_error";

    private static final int MAX_SWITCH_EVENTS = 10;
    private static final AiProfileHealth INSTANCE = new AiProfileHealth();

    public static final class FailureDecision {
        public final boolean shouldFailover;
        public final String category;
        public final long cooldownMs;
        public final String shortReason;
        public final int statusCode;

        public FailureDecision(boolean shouldFailover, String category, long cooldownMs,
                               String shortReason, int statusCode) {
            this.shouldFailover = shouldFailover;
            this.category = category;
            this.cooldownMs = cooldownMs;
            this.shortReason = shortReason;
            this.statusCode = statusCode;
        }
    }

    public static final class ProfileState {
        public String status = STATUS_HEALTHY;
        public String lastError = "";
        public int lastErrorCode = 0;
        public long failedAtMs = 0L;
        public long cooldownUntilMs = 0L;
        public long lastSuccessAtMs = 0L;
        public int consecutiveFailures = 0;

        public ProfileState copy() {
            ProfileState s = new ProfileState();
            s.status = this.status;
            s.lastError = this.lastError;
            s.lastErrorCode = this.lastErrorCode;
            s.failedAtMs = this.failedAtMs;
            s.cooldownUntilMs = this.cooldownUntilMs;
            s.lastSuccessAtMs = this.lastSuccessAtMs;
            s.consecutiveFailures = this.consecutiveFailures;
            return s;
        }
    }

    public static final class SwitchEvent {
        public final long timestampMs;
        public final String fromId;
        public final String fromName;
        public final String toId;
        public final String toName;
        public final String reason;
        public final String modelUsed;

        public SwitchEvent(long timestampMs, String fromId, String fromName,
                           String toId, String toName, String reason, String modelUsed) {
            this.timestampMs = timestampMs;
            this.fromId = fromId != null ? fromId : "";
            this.fromName = fromName != null ? fromName : "";
            this.toId = toId != null ? toId : "";
            this.toName = toName != null ? toName : "";
            this.reason = reason != null ? reason : "";
            this.modelUsed = modelUsed != null ? modelUsed : "";
        }
    }

    private final Map<String, ProfileState> states = new LinkedHashMap<>();
    private final LinkedList<SwitchEvent> recentSwitches = new LinkedList<>();

    public AiProfileHealth() {
    }

    public static AiProfileHealth getInstance() {
        return INSTANCE;
    }

    public static FailureDecision classifyHttpFailure(int statusCode, String responseBody,
                                                      String retryAfterHeader, long configuredCooldownMs) {
        long baseCd = clampCooldown(configuredCooldownMs);
        String bodyLower = responseBody != null ? responseBody.toLowerCase(Locale.US) : "";
        String preview = extractShortError(responseBody);

        if (statusCode == 401) {
            long cd = Math.max(baseCd, 1800_000L);
            return new FailureDecision(true, STATUS_AUTH_ERROR, cd,
                    formatReason(statusCode, "Invalid/expired API key", preview), statusCode);
        }
        if (statusCode == 402 || statusCode == 403) {
            long cd = Math.max(baseCd, 1800_000L);
            String label = statusCode == 402 ? "Credit/payment required" : "Quota/access denied";
            return new FailureDecision(true, STATUS_EXHAUSTED, cd,
                    formatReason(statusCode, label, preview), statusCode);
        }
        if (statusCode == 429) {
            if (containsAny(bodyLower,
                    "insufficient_quota", "quota", "credit", "balance", "billing",
                    "exceeded your current quota", "spend limit", "budget", "payment",
                    "resource_exhausted")) {
                long cd = Math.max(baseCd, 600_000L);
                return new FailureDecision(true, STATUS_EXHAUSTED, cd,
                        formatReason(statusCode, "Quota/credit exhausted", preview), statusCode);
            }
            long retryMs = parseRetryAfterMs(retryAfterHeader);
            long cd = retryMs > 0 ? retryMs : Math.min(baseCd, 60_000L);
            return new FailureDecision(true, STATUS_RATE_LIMITED, cd,
                    formatReason(statusCode, "Rate limited", preview), statusCode);
        }
        if (statusCode == 500 || statusCode == 502 || statusCode == 503 || statusCode == 504
                || (statusCode >= 520 && statusCode <= 529)) {
            long cd = Math.min(baseCd, 60_000L);
            return new FailureDecision(true, STATUS_SERVER_ERROR, cd,
                    formatReason(statusCode, "Upstream server error", preview), statusCode);
        }
        if (statusCode == 400 || statusCode == 404) {
            if (containsAny(bodyLower,
                    "credit balance", "insufficient", "quota", "billing", "balance",
                    "payment", "spend limit", "budget", "account suspended",
                    "out of credits", "no credits")) {
                long cd = Math.max(baseCd, 1800_000L);
                return new FailureDecision(true, STATUS_EXHAUSTED, cd,
                        formatReason(statusCode, "Credit/billing exhausted", preview), statusCode);
            }
            if (containsAny(bodyLower,
                    "api_key_invalid", "api key not valid", "invalid api key",
                    "invalid_api_key", "key expired", "unauthorized",
                    "permission denied", "authentication")) {
                long cd = Math.max(baseCd, 1800_000L);
                return new FailureDecision(true, STATUS_AUTH_ERROR, cd,
                        formatReason(statusCode, "Invalid/expired API key", preview), statusCode);
            }
            if (containsAny(bodyLower,
                    "model_not_found", "model not found", "not_found_error",
                    "does not exist", "not supported", "is not found for api version")) {
                return new FailureDecision(true, STATUS_MODEL_ERROR, 30_000L,
                        formatReason(statusCode, "Model unavailable", preview), statusCode);
            }
            return new FailureDecision(false, STATUS_CLIENT_ERROR, 0L,
                    formatReason(statusCode, "Bad request", preview), statusCode);
        }
        return new FailureDecision(false, STATUS_CLIENT_ERROR, 0L,
                formatReason(statusCode, "HTTP error", preview), statusCode);
    }

    public static FailureDecision classifyNetworkFailure(Throwable t, long configuredCooldownMs) {
        long baseCd = clampCooldown(configuredCooldownMs);
        long cd = Math.min(baseCd, 60_000L);
        String msg = (t != null && t.getMessage() != null && !t.getMessage().trim().isEmpty())
                ? t.getMessage().trim()
                : (t != null ? t.getClass().getSimpleName() : "Network error");
        if (msg.length() > 140) {
            msg = msg.substring(0, 140) + "...";
        }
        return new FailureDecision(true, STATUS_NETWORK_ERROR, cd, "Network error: " + msg, 0);
    }

    public synchronized void recordFailure(String profileId, FailureDecision decision, long nowMs) {
        if (profileId == null || profileId.trim().isEmpty() || decision == null) {
            return;
        }
        ProfileState st = states.get(profileId);
        if (st == null) {
            st = new ProfileState();
            states.put(profileId, st);
        }
        st.status = decision.category;
        st.lastError = decision.shortReason != null ? decision.shortReason : "";
        st.lastErrorCode = decision.statusCode;
        st.failedAtMs = nowMs;
        st.cooldownUntilMs = decision.cooldownMs > 0 ? (nowMs + decision.cooldownMs) : 0L;
        st.consecutiveFailures += 1;
    }

    public synchronized void recordSuccess(String profileId, long nowMs) {
        if (profileId == null || profileId.trim().isEmpty()) {
            return;
        }
        ProfileState st = states.get(profileId);
        if (st == null) {
            st = new ProfileState();
            states.put(profileId, st);
        }
        st.status = STATUS_HEALTHY;
        st.lastError = "";
        st.lastErrorCode = 0;
        st.cooldownUntilMs = 0L;
        st.lastSuccessAtMs = nowMs;
        st.consecutiveFailures = 0;
    }

    public synchronized void recordSwitchEvent(SwitchEvent ev) {
        if (ev == null) {
            return;
        }
        recentSwitches.addFirst(ev);
        while (recentSwitches.size() > MAX_SWITCH_EVENTS) {
            recentSwitches.removeLast();
        }
    }

    public synchronized boolean isInCooldown(String profileId, long nowMs) {
        if (profileId == null) {
            return false;
        }
        ProfileState st = states.get(profileId);
        if (st == null) {
            return false;
        }
        if (st.cooldownUntilMs <= 0L) {
            return false;
        }
        if (nowMs >= st.cooldownUntilMs) {
            st.status = STATUS_HEALTHY;
            st.cooldownUntilMs = 0L;
            return false;
        }
        return true;
    }

    public synchronized long getCooldownUntilMs(String profileId) {
        ProfileState st = states.get(profileId);
        return st != null ? st.cooldownUntilMs : 0L;
    }

    public synchronized ProfileState getState(String profileId) {
        ProfileState st = states.get(profileId);
        return st != null ? st.copy() : new ProfileState();
    }

    public synchronized List<SwitchEvent> getRecentSwitches() {
        return Collections.unmodifiableList(new ArrayList<>(recentSwitches));
    }

    public synchronized void clearProfile(String profileId) {
        if (profileId != null) {
            states.remove(profileId);
        }
    }

    public synchronized void clearAll() {
        states.clear();
        recentSwitches.clear();
    }

    public synchronized JSONObject toStatusJson(long nowMs, String activeProfileId) {
        JSONObject root = new JSONObject();
        try {
            root.put("ok", true);
            root.put("nowMs", nowMs);
            root.put("activeProfileId", activeProfileId != null ? activeProfileId : "");

            JSONObject profilesObj = new JSONObject();
            for (Map.Entry<String, ProfileState> entry : states.entrySet()) {
                String pid = entry.getKey();
                ProfileState st = entry.getValue();
                boolean inCd = isInCooldown(pid, nowMs);
                long remainingMs = inCd ? Math.max(0L, st.cooldownUntilMs - nowMs) : 0L;

                JSONObject pObj = new JSONObject();
                pObj.put("status", inCd ? st.status : STATUS_HEALTHY);
                pObj.put("inCooldown", inCd);
                pObj.put("cooldownRemainingMs", remainingMs);
                pObj.put("cooldownUntilMs", inCd ? st.cooldownUntilMs : 0L);
                pObj.put("lastError", st.lastError != null ? st.lastError : "");
                pObj.put("lastErrorCode", st.lastErrorCode);
                pObj.put("failedAtMs", st.failedAtMs);
                pObj.put("lastSuccessAtMs", st.lastSuccessAtMs);
                pObj.put("consecutiveFailures", st.consecutiveFailures);
                profilesObj.put(pid, pObj);
            }
            root.put("profiles", profilesObj);

            JSONArray switchesArr = new JSONArray();
            for (SwitchEvent ev : recentSwitches) {
                JSONObject sObj = new JSONObject();
                sObj.put("timestampMs", ev.timestampMs);
                sObj.put("fromId", ev.fromId);
                sObj.put("fromName", ev.fromName);
                sObj.put("toId", ev.toId);
                sObj.put("toName", ev.toName);
                sObj.put("reason", ev.reason);
                sObj.put("modelUsed", ev.modelUsed);
                switchesArr.put(sObj);
            }
            root.put("recentSwitches", switchesArr);
        } catch (Exception ignored) {
        }
        return root;
    }

    private static long clampCooldown(long ms) {
        if (ms <= 0L) {
            return 300_000L;
        }
        if (ms < 30_000L) {
            return 30_000L;
        }
        return Math.min(ms, 86_400_000L);
    }

    private static long parseRetryAfterMs(String retryAfterHeader) {
        if (retryAfterHeader == null) {
            return 0L;
        }
        String trimmed = retryAfterHeader.trim();
        if (trimmed.isEmpty()) {
            return 0L;
        }
        try {
            long sec = Long.parseLong(trimmed);
            long ms = sec * 1000L;
            if (ms < 15_000L) return 15_000L;
            return Math.min(ms, 300_000L);
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }

    private static boolean containsAny(String haystack, String... needles) {
        if (haystack == null || haystack.isEmpty()) {
            return false;
        }
        for (String needle : needles) {
            if (needle != null && haystack.contains(needle)) {
                return true;
            }
        }
        return false;
    }

    private static String extractShortError(String body) {
        if (body == null) {
            return "";
        }
        String trimmed = body.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        // Lightweight JSON message extraction without requiring org.json in pure-JVM tests
        String extracted = extractJsonStringField(trimmed, "message");
        if (extracted.isEmpty()) {
            extracted = extractJsonStringField(trimmed, "detail");
        }
        String clean = (!extracted.isEmpty() ? extracted : trimmed).replaceAll("\\s+", " ");
        return clean.length() > 140 ? clean.substring(0, 140) + "..." : clean;
    }

    private static String extractJsonStringField(String json, String field) {
        String needle = "\"" + field + "\"";
        int idx = json.indexOf(needle);
        if (idx < 0) {
            return "";
        }
        int colon = json.indexOf(':', idx + needle.length());
        if (colon < 0) {
            return "";
        }
        int startQuote = json.indexOf('"', colon + 1);
        if (startQuote < 0) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        boolean escaped = false;
        for (int i = startQuote + 1; i < json.length(); i++) {
            char c = json.charAt(i);
            if (escaped) {
                sb.append(c);
                escaped = false;
            } else if (c == '\\') {
                escaped = true;
            } else if (c == '"') {
                break;
            } else {
                sb.append(c);
            }
        }
        return sb.toString().trim();
    }

    private static String formatReason(int statusCode, String label, String preview) {
        if (preview == null || preview.isEmpty()) {
            return "HTTP " + statusCode + " (" + label + ")";
        }
        return "HTTP " + statusCode + " (" + label + "): " + preview;
    }
}
