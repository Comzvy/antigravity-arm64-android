package com.agy.ai;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Date;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Thread-safe health, reset-time parsing, hard-block vs transient cooldown tracking,
 * and failover event recorder for BYOK API profiles.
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
    public static final String LOCAL_HUGGINGFACE_PROFILE_ID = "local-huggingface";
    public static final long MAX_LOCAL_TRANSIENT_COOLDOWN_MS = 5_000L;

    public static boolean isLocalManagedProfileId(String profileId) {
        if (profileId == null) {
            return false;
        }
        String id = profileId.trim().toLowerCase(Locale.US);
        return LOCAL_HUGGINGFACE_PROFILE_ID.equals(id) || id.startsWith("local-huggingface-");
    }

    private static final int MAX_SWITCH_EVENTS = 10;
    private static final long MAX_PARSED_RESET_MS = 7L * 86_400_000L;
    private static final AiProfileHealth INSTANCE = new AiProfileHealth();

    private static final Pattern RELATIVE_HMS_PATTERN = Pattern.compile(
            "\\bin\\s+(\\d+)\\s*h(?:ours?|rs?)?\\b(?:\\s*(?:,|and)?\\s*(\\d+)\\s*m(?:in(?:utes?|s)?)?\\b)?(?:\\s*(?:,|and)?\\s*(\\d+)\\s*s(?:ec(?:onds?|s)?)?\\b)?",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern RELATIVE_MS_PATTERN = Pattern.compile(
            "\\bin\\s+(\\d+)\\s*m(?:in(?:utes?|s)?)?\\b(?:\\s*(?:,|and)?\\s*(\\d+)\\s*s(?:ec(?:onds?|s)?)?\\b)?",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern RELATIVE_S_PATTERN = Pattern.compile(
            "(?:\\bin|retry(?:\\s+again)?\\s+in)\\s+(\\d+(?:\\.\\d+)?)\\s*(s(?:ec(?:onds?|s)?)?|m(?:in(?:utes?|s)?)?|h(?:ours?|rs?)?)\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern UTC_CLOCK_PATTERN = Pattern.compile(
            "resets?\\s+(?:at\\s+)?(\\d{1,2}):(\\d{2})(?::(\\d{2}))?\\s*UTC\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern ISO_UTC_PATTERN = Pattern.compile(
            "(\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2})(?:\\.\\d+)?Z");

    public static final class FailureDecision {
        public final boolean shouldFailover;
        public final String category;
        public final long cooldownMs;
        public final String shortReason;
        public final int statusCode;
        public final boolean permanent;

        public FailureDecision(boolean shouldFailover, String category, long cooldownMs,
                               String shortReason, int statusCode) {
            this(shouldFailover, category, cooldownMs, shortReason, statusCode, false);
        }

        public FailureDecision(boolean shouldFailover, String category, long cooldownMs,
                               String shortReason, int statusCode, boolean permanent) {
            this.shouldFailover = shouldFailover;
            this.category = category;
            this.cooldownMs = cooldownMs;
            this.shortReason = shortReason;
            this.statusCode = statusCode;
            this.permanent = permanent;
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
        public boolean permanent = false;

        public ProfileState copy() {
            ProfileState s = new ProfileState();
            s.status = this.status;
            s.lastError = this.lastError;
            s.lastErrorCode = this.lastErrorCode;
            s.failedAtMs = this.failedAtMs;
            s.cooldownUntilMs = this.cooldownUntilMs;
            s.lastSuccessAtMs = this.lastSuccessAtMs;
            s.consecutiveFailures = this.consecutiveFailures;
            s.permanent = this.permanent;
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
    private volatile Runnable persistCallback;

    public AiProfileHealth() {
    }

    public static AiProfileHealth getInstance() {
        return INSTANCE;
    }

    public void setPersistCallback(Runnable callback) {
        this.persistCallback = callback;
    }

    private void notifyChanged() {
        Runnable cb = this.persistCallback;
        if (cb != null) {
            try {
                cb.run();
            } catch (Throwable ignored) {
            }
        }
    }

    public static FailureDecision classifyHttpFailure(int statusCode, String responseBody,
                                                      String retryAfterHeader, long configuredCooldownMs) {
        return classifyHttpFailure(statusCode, responseBody, retryAfterHeader,
                configuredCooldownMs, System.currentTimeMillis());
    }

    public static FailureDecision classifyHttpFailure(int statusCode, String responseBody,
                                                      String retryAfterHeader, long configuredCooldownMs,
                                                      long nowMs) {
        long baseCd = clampCooldown(configuredCooldownMs);
        String bodyLower = responseBody != null ? responseBody.toLowerCase(Locale.US) : "";
        String preview = extractShortError(responseBody);

        if (statusCode == 401) {
            long cd = Math.max(baseCd, 86_400_000L);
            return new FailureDecision(true, STATUS_AUTH_ERROR, cd,
                    formatReason(statusCode, "Invalid/expired API key", preview), statusCode, true);
        }
        if (statusCode == 402) {
            long cd = Math.max(baseCd, 86_400_000L);
            return new FailureDecision(true, STATUS_EXHAUSTED, cd,
                    formatReason(statusCode, "Credit/payment required", preview), statusCode, true);
        }
        if (statusCode == 403) {
            boolean isQuotaOrBilling = containsAny(bodyLower,
                    "quota", "credit", "balance", "billing", "limit", "exhausted",
                    "budget", "suspended", "used up", "payment", "resource_exhausted");
            if (isQuotaOrBilling) {
                long resetMs = parseResetDurationMs(retryAfterHeader, responseBody, nowMs);
                if (resetMs > 0L) {
                    return new FailureDecision(true, STATUS_EXHAUSTED, resetMs,
                            formatReason(statusCode, "Quota/credit exhausted", preview), statusCode, false);
                }
                return new FailureDecision(true, STATUS_EXHAUSTED, Math.max(baseCd, 86_400_000L),
                        formatReason(statusCode, "Quota/access denied", preview), statusCode, true);
            }
            return new FailureDecision(true, STATUS_AUTH_ERROR, Math.max(baseCd, 86_400_000L),
                    formatReason(statusCode, "API key rejected", preview), statusCode, true);
        }
        if (statusCode == 429) {
            boolean explicitExhaustion = containsAny(bodyLower,
                    "insufficient_quota", "exceeded your current quota", "credit", "balance",
                    "billing", "spend limit", "budget", "payment", "used up",
                    "daily limit", "free usage", "monthly limit", "usage limit",
                    "out of credits", "perday", "per day", "rpd", "resets at");
            boolean isPerMinuteBurst = containsAny(bodyLower,
                    "per minute", "perminute", "rpm", "tpm",
                    "requests per minute", "tokens per minute", "too many requests per");
            boolean quotaHint = containsAny(bodyLower, "quota", "resource_exhausted");

            if (explicitExhaustion || (quotaHint && !isPerMinuteBurst)) {
                long resetMs = parseResetDurationMs(retryAfterHeader, responseBody, nowMs);
                if (resetMs > 0L) {
                    return new FailureDecision(true, STATUS_EXHAUSTED, resetMs,
                            formatReason(statusCode, "Quota/credit exhausted", preview), statusCode, false);
                }
                return new FailureDecision(true, STATUS_EXHAUSTED, Math.max(baseCd, 21_600_000L),
                        formatReason(statusCode, "Quota/credit exhausted", preview), statusCode, true);
            }

            long retryMs = parseResetDurationMs(retryAfterHeader, responseBody, nowMs);
            long cd = retryMs > 0L ? Math.min(retryMs, 1800_000L) : Math.min(baseCd, 60_000L);
            return new FailureDecision(true, STATUS_RATE_LIMITED, cd,
                    formatReason(statusCode, "Rate limited", preview), statusCode, false);
        }
        if (statusCode == 500 || statusCode == 502 || statusCode == 503 || statusCode == 504
                || (statusCode >= 520 && statusCode <= 529)) {
            long cd = Math.min(baseCd, 30_000L);
            return new FailureDecision(true, STATUS_SERVER_ERROR, cd,
                    formatReason(statusCode, "Upstream server error", preview), statusCode, false);
        }
        if (statusCode == 400 || statusCode == 404) {
            if (containsAny(bodyLower,
                    "exceed_context_size", "exceeds the available context", "context_length_exceeded",
                    "maximum context length", "context window", "json schema error")) {
                return new FailureDecision(false, STATUS_CLIENT_ERROR, 0L,
                        formatReason(statusCode, "Context/request error", preview), statusCode, false);
            }
            if (containsAny(bodyLower,
                    "credit balance", "insufficient", "quota", "billing", "balance",
                    "payment", "spend limit", "budget", "account suspended",
                    "out of credits", "no credits", "used up")) {
                return new FailureDecision(true, STATUS_EXHAUSTED, Math.max(baseCd, 86_400_000L),
                        formatReason(statusCode, "Credit/billing exhausted", preview), statusCode, true);
            }
            if (containsAny(bodyLower,
                    "api_key_invalid", "api key not valid", "invalid api key",
                    "invalid_api_key", "key expired", "unauthorized",
                    "permission denied", "authentication")) {
                return new FailureDecision(true, STATUS_AUTH_ERROR, Math.max(baseCd, 86_400_000L),
                        formatReason(statusCode, "Invalid/expired API key", preview), statusCode, true);
            }
            if (containsAny(bodyLower,
                    "model_not_found", "model not found", "not_found_error",
                    "does not exist", "not supported", "is not found for api version")) {
                return new FailureDecision(true, STATUS_MODEL_ERROR, 30_000L,
                        formatReason(statusCode, "Model unavailable", preview), statusCode, false);
            }
            return new FailureDecision(false, STATUS_CLIENT_ERROR, 0L,
                    formatReason(statusCode, "Bad request", preview), statusCode, false);
        }
        return new FailureDecision(false, STATUS_CLIENT_ERROR, 0L,
                formatReason(statusCode, "HTTP error", preview), statusCode, false);
    }

    /**
     * Profile-aware HTTP failure classification that guarantees managed local profiles
     * ({@code local-huggingface}) are never permanently exhausted or hijacked onto cloud failover
     * due to per-request HTTP 400 context/schema/unsupported errors.
     */
    public static FailureDecision classifyHttpFailureForProfile(String profileId,
                                                                int statusCode, String responseBody,
                                                                String retryAfterHeader, long configuredCooldownMs,
                                                                long nowMs) {
        FailureDecision base = classifyHttpFailure(
                statusCode, responseBody, retryAfterHeader, configuredCooldownMs, nowMs);
        if (!isLocalManagedProfileId(profileId)) {
            return base;
        }
        if (statusCode == 400 || statusCode == 404
                || STATUS_EXHAUSTED.equals(base.category)
                || STATUS_AUTH_ERROR.equals(base.category)
                || STATUS_MODEL_ERROR.equals(base.category)
                || STATUS_CLIENT_ERROR.equals(base.category)) {
            return new FailureDecision(false, STATUS_CLIENT_ERROR, 0L, base.shortReason, statusCode, false);
        }
        long cappedCd = Math.min(Math.max(0L, base.cooldownMs), MAX_LOCAL_TRANSIENT_COOLDOWN_MS);
        return new FailureDecision(false, base.category, cappedCd, base.shortReason, statusCode, false);
    }

    public static FailureDecision classifyNetworkFailure(Throwable t, long configuredCooldownMs) {
        long baseCd = clampCooldown(configuredCooldownMs);
        long cd = Math.min(baseCd, 30_000L);
        String msg = (t != null && t.getMessage() != null && !t.getMessage().trim().isEmpty())
                ? t.getMessage().trim()
                : (t != null ? t.getClass().getSimpleName() : "Network error");
        if (msg.length() > 140) {
            msg = msg.substring(0, 140) + "...";
        }
        return new FailureDecision(true, STATUS_NETWORK_ERROR, cd, "Network error: " + msg, 0, false);
    }

    public void recordFailure(String profileId, FailureDecision decision, long nowMs) {
        if (profileId == null || profileId.trim().isEmpty() || decision == null) {
            return;
        }
        synchronized (this) {
            ProfileState st = states.get(profileId);
            if (st == null) {
                st = new ProfileState();
                states.put(profileId, st);
            }
            int prevConsec = st.consecutiveFailures;
            boolean isLocal = isLocalManagedProfileId(profileId);
            boolean localClientLike = isLocal && (decision.statusCode == 400
                    || decision.statusCode == 404
                    || STATUS_EXHAUSTED.equals(decision.category)
                    || STATUS_AUTH_ERROR.equals(decision.category)
                    || STATUS_MODEL_ERROR.equals(decision.category)
                    || STATUS_CLIENT_ERROR.equals(decision.category));

            st.status = localClientLike ? STATUS_CLIENT_ERROR : decision.category;
            st.lastError = decision.shortReason != null ? decision.shortReason : "";
            st.lastErrorCode = decision.statusCode;
            st.failedAtMs = nowMs;
            st.permanent = !isLocal && decision.permanent;
            st.consecutiveFailures = prevConsec + 1;

            if (isLocal) {
                if (localClientLike || decision.cooldownMs <= 0L) {
                    st.cooldownUntilMs = 0L;
                } else {
                    long cappedCd = Math.min(decision.cooldownMs, MAX_LOCAL_TRANSIENT_COOLDOWN_MS);
                    st.cooldownUntilMs = nowMs + cappedCd;
                }
            } else if (decision.permanent) {
                st.cooldownUntilMs = Long.MAX_VALUE;
            } else if (decision.cooldownMs > 0L) {
                long effectiveCd = decision.cooldownMs;
                if (!STATUS_EXHAUSTED.equals(decision.category) && !STATUS_AUTH_ERROR.equals(decision.category)) {
                    long mult = 1L << Math.min(prevConsec, 3);
                    long scaled = decision.cooldownMs * mult;
                    long cap = Math.max(decision.cooldownMs, 300_000L);
                    effectiveCd = Math.min(scaled, cap);
                }
                st.cooldownUntilMs = nowMs + effectiveCd;
            } else {
                st.cooldownUntilMs = 0L;
            }
        }
        notifyChanged();
    }

    public void recordSuccess(String profileId, long nowMs) {
        if (profileId == null || profileId.trim().isEmpty()) {
            return;
        }
        synchronized (this) {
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
            st.permanent = false;
        }
        notifyChanged();
    }

    /**
     * Clears transient errors (rate-limit, server, network, model, or auth probe recovery)
     * WITHOUT clearing {@link #STATUS_EXHAUSTED}, so free {@code GET /v1/models} checks
     * never re-enable an exhausted key.
     */
    public void clearTransientIfNotExhausted(String profileId) {
        if (profileId == null || profileId.trim().isEmpty()) {
            return;
        }
        boolean changed = false;
        synchronized (this) {
            ProfileState st = states.get(profileId);
            if (st != null && !STATUS_EXHAUSTED.equals(st.status) && !STATUS_HEALTHY.equals(st.status)) {
                st.status = STATUS_HEALTHY;
                st.lastError = "";
                st.lastErrorCode = 0;
                st.cooldownUntilMs = 0L;
                st.consecutiveFailures = 0;
                st.permanent = false;
                changed = true;
            }
        }
        if (changed) {
            notifyChanged();
        }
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

    public synchronized boolean isHardBlocked(String profileId, long nowMs) {
        if (profileId == null) {
            return false;
        }
        ProfileState st = states.get(profileId);
        if (st == null) {
            return false;
        }
        boolean hardCategory = STATUS_EXHAUSTED.equals(st.status) || STATUS_AUTH_ERROR.equals(st.status);
        if (!hardCategory) {
            return false;
        }
        if (st.permanent) {
            return true;
        }
        if (st.cooldownUntilMs > 0L && nowMs < st.cooldownUntilMs) {
            return true;
        }
        st.status = STATUS_HEALTHY;
        st.cooldownUntilMs = 0L;
        st.permanent = false;
        return false;
    }

    public synchronized boolean isInCooldown(String profileId, long nowMs) {
        if (profileId == null) {
            return false;
        }
        ProfileState st = states.get(profileId);
        if (st == null) {
            return false;
        }
        if (st.permanent) {
            return true;
        }
        if (st.cooldownUntilMs <= 0L) {
            return false;
        }
        if (nowMs >= st.cooldownUntilMs) {
            st.status = STATUS_HEALTHY;
            st.cooldownUntilMs = 0L;
            st.permanent = false;
            return false;
        }
        return true;
    }

    public synchronized long getCooldownUntilMs(String profileId) {
        ProfileState st = states.get(profileId);
        return st != null ? st.cooldownUntilMs : 0L;
    }

    public synchronized long getEarliestHardBlockResetMs(List<String> profileIds, long nowMs) {
        if (profileIds == null) {
            return 0L;
        }
        long earliest = 0L;
        for (String id : profileIds) {
            if (!isHardBlocked(id, nowMs)) {
                continue;
            }
            ProfileState st = states.get(id);
            if (st != null && !st.permanent && st.cooldownUntilMs > nowMs) {
                long rem = st.cooldownUntilMs - nowMs;
                if (earliest == 0L || rem < earliest) {
                    earliest = rem;
                }
            }
        }
        return earliest;
    }

    public synchronized ProfileState getState(String profileId) {
        ProfileState st = states.get(profileId);
        return st != null ? st.copy() : new ProfileState();
    }

    public synchronized List<SwitchEvent> getRecentSwitches() {
        return Collections.unmodifiableList(new ArrayList<>(recentSwitches));
    }

    public void clearProfile(String profileId) {
        boolean removed;
        synchronized (this) {
            removed = profileId != null && states.remove(profileId) != null;
        }
        if (removed) {
            notifyChanged();
        }
    }

    public void clearAll() {
        synchronized (this) {
            states.clear();
            recentSwitches.clear();
        }
        notifyChanged();
    }

    public synchronized String toPersistJson(long nowMs) {
        JSONObject root = new JSONObject();
        try {
            JSONObject profilesObj = new JSONObject();
            for (Map.Entry<String, ProfileState> entry : states.entrySet()) {
                String pid = entry.getKey();
                ProfileState st = entry.getValue();
                if (!isInCooldown(pid, nowMs)) {
                    continue;
                }
                JSONObject pObj = new JSONObject();
                pObj.put("status", st.status);
                pObj.put("lastError", st.lastError != null ? st.lastError : "");
                pObj.put("lastErrorCode", st.lastErrorCode);
                pObj.put("failedAtMs", st.failedAtMs);
                pObj.put("cooldownUntilMs", st.permanent ? 0L : st.cooldownUntilMs);
                pObj.put("lastSuccessAtMs", st.lastSuccessAtMs);
                pObj.put("consecutiveFailures", st.consecutiveFailures);
                pObj.put("permanent", st.permanent);
                profilesObj.put(pid, pObj);
            }
            root.put("profiles", profilesObj);
        } catch (Exception ignored) {
        }
        return root.toString();
    }

    public synchronized void loadFromPersistJson(String rawJson, long nowMs) {
        if (rawJson == null || rawJson.trim().isEmpty()) {
            return;
        }
        try {
            JSONObject root = new JSONObject(rawJson);
            JSONObject profilesObj = root.optJSONObject("profiles");
            if (profilesObj == null) {
                return;
            }
            Iterator<String> keys = profilesObj.keys();
            while (keys.hasNext()) {
                String pid = keys.next();
                if (pid == null || pid.trim().isEmpty() || states.containsKey(pid) || isLocalManagedProfileId(pid)) {
                    continue;
                }
                JSONObject pObj = profilesObj.optJSONObject(pid);
                if (pObj == null) {
                    continue;
                }
                boolean perm = pObj.optBoolean("permanent", false);
                long until = pObj.optLong("cooldownUntilMs", 0L);
                if (!perm && until <= nowMs) {
                    continue;
                }
                ProfileState st = new ProfileState();
                st.status = pObj.optString("status", STATUS_EXHAUSTED);
                st.lastError = pObj.optString("lastError", "");
                st.lastErrorCode = pObj.optInt("lastErrorCode", 0);
                st.failedAtMs = pObj.optLong("failedAtMs", nowMs);
                st.cooldownUntilMs = perm ? Long.MAX_VALUE : until;
                st.lastSuccessAtMs = pObj.optLong("lastSuccessAtMs", 0L);
                st.consecutiveFailures = pObj.optInt("consecutiveFailures", 1);
                st.permanent = perm;
                states.put(pid, st);
            }
        } catch (Exception ignored) {
        }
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
                boolean hardBlocked = isHardBlocked(pid, nowMs);
                long remainingMs = (!inCd || st.permanent) ? 0L : Math.max(0L, st.cooldownUntilMs - nowMs);

                JSONObject pObj = new JSONObject();
                pObj.put("status", inCd ? st.status : STATUS_HEALTHY);
                pObj.put("inCooldown", inCd);
                pObj.put("permanent", inCd && st.permanent);
                pObj.put("hardBlocked", hardBlocked);
                pObj.put("cooldownRemainingMs", remainingMs);
                pObj.put("cooldownUntilMs", (inCd && !st.permanent) ? st.cooldownUntilMs : 0L);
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

    /**
     * Parses reset duration (in milliseconds) from {@code Retry-After} header or provider error body
     * (relative durations like {@code "in 7 h 23 min"}, UTC wall clock like {@code "resets at 00:00 UTC"},
     * or ISO-8601 timestamps). Returns {@code 0} when no reset time is specified.
     */
    static long parseResetDurationMs(String retryAfterHeader, String responseBody, long nowMs) {
        long hdrMs = parseRetryAfterMs(retryAfterHeader, nowMs);
        if (hdrMs > 0L) {
            return hdrMs;
        }
        if (responseBody == null || responseBody.trim().isEmpty()) {
            return 0L;
        }

        Matcher mHms = RELATIVE_HMS_PATTERN.matcher(responseBody);
        if (mHms.find()) {
            long h = parseLongSafe(mHms.group(1));
            long m = parseLongSafe(mHms.group(2));
            long s = parseLongSafe(mHms.group(3));
            long ms = ((h * 3600L) + (m * 60L) + s) * 1000L;
            if (ms > 0L) {
                return clampParsedReset(ms);
            }
        }

        Matcher mMs = RELATIVE_MS_PATTERN.matcher(responseBody);
        if (mMs.find()) {
            long m = parseLongSafe(mMs.group(1));
            long s = parseLongSafe(mMs.group(2));
            long ms = ((m * 60L) + s) * 1000L;
            if (ms > 0L) {
                return clampParsedReset(ms);
            }
        }

        Matcher mS = RELATIVE_S_PATTERN.matcher(responseBody);
        if (mS.find()) {
            try {
                double val = Double.parseDouble(mS.group(1));
                String unit = mS.group(2).toLowerCase(Locale.US);
                long mult = unit.startsWith("h") ? 3600_000L : (unit.startsWith("m") ? 60_000L : 1000L);
                long ms = Math.round(val * mult);
                if (ms > 0L) {
                    return clampParsedReset(ms);
                }
            } catch (NumberFormatException ignored) {
            }
        }

        Matcher mUtc = UTC_CLOCK_PATTERN.matcher(responseBody);
        if (mUtc.find()) {
            int hour = (int) parseLongSafe(mUtc.group(1));
            int min = (int) parseLongSafe(mUtc.group(2));
            int sec = (int) parseLongSafe(mUtc.group(3));
            if (hour >= 0 && hour <= 23 && min >= 0 && min <= 59 && sec >= 0 && sec <= 59) {
                Calendar cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
                cal.setTimeInMillis(nowMs);
                cal.set(Calendar.HOUR_OF_DAY, hour);
                cal.set(Calendar.MINUTE, min);
                cal.set(Calendar.SECOND, sec);
                cal.set(Calendar.MILLISECOND, 0);
                long target = cal.getTimeInMillis();
                if (target <= nowMs) {
                    target += 86_400_000L;
                }
                return clampParsedReset(target - nowMs);
            }
        }

        Matcher mIso = ISO_UTC_PATTERN.matcher(responseBody);
        if (mIso.find()) {
            try {
                SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US);
                fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
                Date d = fmt.parse(mIso.group(1));
                if (d != null) {
                    long delta = d.getTime() - nowMs;
                    if (delta > 0L) {
                        return clampParsedReset(delta);
                    }
                }
            } catch (Exception ignored) {
            }
        }

        return 0L;
    }

    private static long clampParsedReset(long ms) {
        if (ms < 15_000L) {
            return 15_000L;
        }
        return Math.min(ms, MAX_PARSED_RESET_MS);
    }

    private static long parseLongSafe(String s) {
        if (s == null || s.isEmpty()) {
            return 0L;
        }
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException ignored) {
            return 0L;
        }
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

    private static long parseRetryAfterMs(String retryAfterHeader, long nowMs) {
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
            return ms > 0L ? clampParsedReset(ms) : 0L;
        } catch (NumberFormatException ignored) {
        }
        try {
            SimpleDateFormat rfc = new SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss z", Locale.US);
            rfc.setTimeZone(TimeZone.getTimeZone("GMT"));
            Date parsed = rfc.parse(trimmed);
            if (parsed != null) {
                long delta = parsed.getTime() - nowMs;
                if (delta > 0L) {
                    return clampParsedReset(delta);
                }
            }
        } catch (Exception ignored) {
        }
        return 0L;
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
