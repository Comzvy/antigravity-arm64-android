package com.agy.oauth;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java multi-account Google OAuth pool model, cooldown calculator,
 * failover candidate selector, and OAuth prompt/log helpers.
 *
 * <p>Core logic methods avoid instantiating {@code org.json.*} so they can be
 * unit-tested directly on a standard JVM against {@code tools/android.jar} stubs.
 */
public final class GoogleAccountPool {

    public static final int SCHEMA_VERSION = 1;
    public static final int DEFAULT_COOLDOWN_SECONDS = 1800;
    public static final int MIN_COOLDOWN_SECONDS = 60;
    public static final int MAX_COOLDOWN_SECONDS = 86400;
    public static final int MAX_RESET_COOLDOWN_SECONDS = 7 * 86400;
    public static final long MIN_SWITCH_INTERVAL_MS = 15_000L;
    public static final int MAX_SWITCH_EVENTS = 15;

    public static final String STATUS_HEALTHY = "healthy";
    public static final String STATUS_EXHAUSTED = "exhausted";
    public static final String STATUS_AUTH_ERROR = "auth_error";

    private static final long MIN_COMPUTED_COOLDOWN_MS = 30_000L;
    private static final long RESET_BUFFER_MS = 10_000L;
    private static final Pattern ISO_TS_PATTERN = Pattern.compile(
            "(\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(?:\\.\\d+)?(?:Z|[+-]\\d{2}:?\\d{2}))");
    private static final Pattern THINKING_EFFORT_SUFFIX = Pattern.compile(
            "\\s*\\((?:xhigh|high|medium|low|thinking|minimal|fast|default)\\)\\s*$",
            Pattern.CASE_INSENSITIVE);

    private GoogleAccountPool() {
    }

    public static final class ModelQuota {
        public String label = "";
        public String family = "other";
        public int remainingPercent = -1;
        public long resetTimeMs = 0L;
        public boolean disabled = false;

        public ModelQuota() {
        }

        public ModelQuota(String label, String family, int remainingPercent, long resetTimeMs, boolean disabled) {
            this.label = nonNull(label).trim();
            this.family = (family != null && !family.trim().isEmpty())
                    ? family.trim().toLowerCase(Locale.US)
                    : detectModelFamily(this.label);
            this.remainingPercent = remainingPercent;
            this.resetTimeMs = resetTimeMs;
            this.disabled = disabled;
        }

        public ModelQuota copy() {
            return new ModelQuota(label, family, remainingPercent, resetTimeMs, disabled);
        }
    }

    public static final class AccountEntry {
        public String id = "";
        public String email = "";
        public String displayName = "";
        public String planName = "";
        public String quotaSummary = "";
        public String tokenJson = "";
        public boolean enabled = true;
        public int priority = 0;
        public String status = STATUS_HEALTHY;
        public long cooldownUntilMs = 0L;
        public String exhaustedModel = "";
        public String lastError = "";
        public long addedAtMs = 0L;
        public long lastUsedAtMs = 0L;
        public long quotaUpdatedAtMs = 0L;
        public final List<ModelQuota> quotaModels = new ArrayList<>();

        public AccountEntry copy() {
            AccountEntry c = new AccountEntry();
            c.id = id;
            c.email = email;
            c.displayName = displayName;
            c.planName = planName;
            c.quotaSummary = quotaSummary;
            c.tokenJson = tokenJson;
            c.enabled = enabled;
            c.priority = priority;
            c.status = status;
            c.cooldownUntilMs = cooldownUntilMs;
            c.exhaustedModel = exhaustedModel;
            c.lastError = lastError;
            c.addedAtMs = addedAtMs;
            c.lastUsedAtMs = lastUsedAtMs;
            c.quotaUpdatedAtMs = quotaUpdatedAtMs;
            for (ModelQuota m : quotaModels) {
                if (m != null) {
                    c.quotaModels.add(m.copy());
                }
            }
            return c;
        }
    }

    public static final class SwitchEvent {
        public long timestampMs;
        public String fromId = "";
        public String fromEmail = "";
        public String toId = "";
        public String toEmail = "";
        public String reason = "";
        public boolean automatic;

        public SwitchEvent() {
        }

        public SwitchEvent(long timestampMs, String fromId, String fromEmail,
                           String toId, String toEmail, String reason, boolean automatic) {
            this.timestampMs = timestampMs;
            this.fromId = nonNull(fromId);
            this.fromEmail = nonNull(fromEmail);
            this.toId = nonNull(toId);
            this.toEmail = nonNull(toEmail);
            this.reason = nonNull(reason);
            this.automatic = automatic;
        }
    }

    public static final class PoolState {
        public int schemaVersion = SCHEMA_VERSION;
        public boolean autoSwitchEnabled = true;
        public int defaultCooldownSeconds = DEFAULT_COOLDOWN_SECONDS;
        public String activeAccountId = "";
        public boolean pendingAddAccount = false;
        public String previousAccountId = "";
        public long lastAutoSwitchAtMs = 0L;
        public final List<AccountEntry> accounts = new ArrayList<>();
        public final LinkedList<SwitchEvent> recentSwitches = new LinkedList<>();
    }

    /**
     * Returns true when {@code rawJson} is a non-empty JSON object containing a
     * non-null {@code "token"} object with a non-empty {@code "access_token"}
     * or {@code "refresh_token"}.
     */
    public static boolean isValidTokenJson(String rawJson) {
        if (rawJson == null) {
            return false;
        }
        String t = rawJson.trim();
        if (t.isEmpty() || !t.startsWith("{")) {
            return false;
        }
        int tokenKey = findJsonKey(t, "token", 0);
        if (tokenKey < 0) {
            return false;
        }
        int colon = t.indexOf(':', tokenKey + 7);
        if (colon < 0) {
            return false;
        }
        int valStart = skipWs(t, colon + 1);
        if (valStart >= t.length() || t.startsWith("null", valStart)) {
            return false;
        }
        if (t.charAt(valStart) != '{') {
            return false;
        }
        String accessToken = extractJsonStringField(t, "access_token", valStart);
        String refreshToken = extractJsonStringField(t, "refresh_token", valStart);
        return !accessToken.isEmpty() || !refreshToken.isEmpty();
    }

    /** Extracts {@code "id_token_email"} (or {@code "email"}) from a token JSON blob. */
    public static String extractEmailFromTokenJson(String rawJson) {
        if (rawJson == null || rawJson.trim().isEmpty()) {
            return "";
        }
        String email = extractJsonStringField(rawJson, "id_token_email", 0);
        if (email.isEmpty()) {
            email = extractJsonStringField(rawJson, "email", 0);
        }
        return email.trim();
    }

    /** Deterministic account ID derived from lowercased email (or fallback hash). */
    public static String makeAccountId(String email) {
        String norm = email != null ? email.trim().toLowerCase(Locale.US) : "";
        if (norm.isEmpty()) {
            norm = "unknown";
        }
        return "acct_" + sha256Hex(norm).substring(0, 12);
    }

    /**
     * Inserts or updates an account in {@code state} using {@code rawTokenJson}.
     * Deduplicates by case-insensitive email, preserves priority/enabled/metadata,
     * clears {@link #STATUS_AUTH_ERROR}, and re-numbers priorities {@code 0..N-1}.
     */
    public static AccountEntry upsertToken(PoolState state, String rawTokenJson,
                                           String fallbackEmail, long nowMs, boolean makeActive) {
        if (state == null || !isValidTokenJson(rawTokenJson)) {
            return null;
        }
        String email = extractEmailFromTokenJson(rawTokenJson);
        if (email.isEmpty() && fallbackEmail != null) {
            email = fallbackEmail.trim();
        }
        String id = !email.isEmpty()
                ? makeAccountId(email)
                : "acct_" + sha256Hex(rawTokenJson.trim()).substring(0, 12);

        AccountEntry target = null;
        for (AccountEntry entry : state.accounts) {
            if (entry == null) continue;
            if (!email.isEmpty() && email.equalsIgnoreCase(entry.email)) {
                target = entry;
                break;
            }
            if (id.equals(entry.id)) {
                target = entry;
                break;
            }
        }

        if (target == null) {
            target = new AccountEntry();
            target.id = id;
            target.email = email;
            target.enabled = true;
            target.priority = state.accounts.size();
            target.addedAtMs = nowMs;
            state.accounts.add(target);
        } else {
            if (!email.isEmpty()) {
                target.email = email;
            }
            if (target.addedAtMs <= 0L) {
                target.addedAtMs = nowMs;
            }
        }

        target.tokenJson = rawTokenJson;
        if (STATUS_AUTH_ERROR.equals(target.status)) {
            target.status = STATUS_HEALTHY;
            target.lastError = "";
            target.cooldownUntilMs = 0L;
        }
        if (makeActive || state.activeAccountId == null || state.activeAccountId.isEmpty()) {
            state.activeAccountId = target.id;
            target.lastUsedAtMs = nowMs;
        }
        renumberPriorities(state);
        return target;
    }

    public static void renumberPriorities(PoolState state) {
        if (state == null) return;
        Collections.sort(state.accounts, new Comparator<AccountEntry>() {
            @Override
            public int compare(AccountEntry a, AccountEntry b) {
                return Integer.compare(a.priority, b.priority);
            }
        });
        for (int i = 0; i < state.accounts.size(); i++) {
            state.accounts.get(i).priority = i;
        }
    }

    public static AccountEntry findById(PoolState state, String accountId) {
        if (state == null || accountId == null || accountId.trim().isEmpty()) {
            return null;
        }
        for (AccountEntry entry : state.accounts) {
            if (entry != null && accountId.equals(entry.id)) {
                return entry;
            }
        }
        return null;
    }

    /**
     * Resolves the active account for metadata/quota sync, rejecting stale updates
     * whose email belongs to a different account.
     */
    public static AccountEntry resolveActiveMetadataTarget(PoolState state, String email) {
        if (state == null) {
            return null;
        }
        AccountEntry active = findById(state, state.activeAccountId);
        if (active == null) {
            return null;
        }
        String trimmed = email == null ? "" : email.trim();
        if (!trimmed.isEmpty()) {
            if (!active.email.isEmpty()) {
                if (!trimmed.equalsIgnoreCase(active.email)) {
                    return null;
                }
            } else {
                for (AccountEntry entry : state.accounts) {
                    if (entry != null && entry != active && trimmed.equalsIgnoreCase(entry.email)) {
                        return null;
                    }
                }
            }
        }
        return active;
    }

    /**
     * Parses ISO-8601 UTC timestamps or epoch milliseconds.
     * Returns {@code 0L} when invalid or not strictly after {@code nowMs}.
     */
    public static long parseResetTimestampMs(String ts, long nowMs) {
        if (ts == null) {
            return 0L;
        }
        String trimmed = ts.trim();
        if (trimmed.isEmpty()) {
            return 0L;
        }
        // Numeric epoch seconds or milliseconds
        boolean allDigits = true;
        for (int i = 0; i < trimmed.length(); i++) {
            if (!Character.isDigit(trimmed.charAt(i))) {
                allDigits = false;
                break;
            }
        }
        if (allDigits) {
            try {
                long num = Long.parseLong(trimmed);
                long ms = num < 10_000_000_000L ? num * 1000L : num;
                return ms > nowMs ? ms : 0L;
            } catch (NumberFormatException ignored) {
                return 0L;
            }
        }

        // Normalize fractional seconds to 3 digits and timezone offsets for Java 8 SimpleDateFormat
        String normalized = normalizeIsoTimestamp(trimmed);
        String[] patterns = new String[]{
                "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
                "yyyy-MM-dd'T'HH:mm:ss'Z'",
                "yyyy-MM-dd'T'HH:mm:ss.SSSZ",
                "yyyy-MM-dd'T'HH:mm:ssZ"
        };
        for (String pattern : patterns) {
            try {
                SimpleDateFormat sdf = new SimpleDateFormat(pattern, Locale.US);
                sdf.setLenient(false);
                sdf.setTimeZone(TimeZone.getTimeZone("UTC"));
                Date parsed = sdf.parse(normalized);
                if (parsed != null) {
                    long ms = parsed.getTime();
                    return ms > nowMs ? ms : 0L;
                }
            } catch (Exception ignored) {
            }
        }
        return 0L;
    }

    private static String normalizeIsoTimestamp(String ts) {
        String s = ts.trim();
        // Truncate nanoseconds/microseconds to milliseconds if present
        int dot = s.indexOf('.');
        if (dot >= 0) {
            int tzStart = dot + 1;
            while (tzStart < s.length() && Character.isDigit(s.charAt(tzStart))) {
                tzStart++;
            }
            String frac = s.substring(dot + 1, tzStart);
            if (frac.length() > 3) {
                frac = frac.substring(0, 3);
            } else {
                while (frac.length() < 3) {
                    frac = frac + "0";
                }
            }
            s = s.substring(0, dot + 1) + frac + s.substring(tzStart);
        }
        // Convert +07:00 or -05:00 to +0700 / -0500 for Java 8 'Z' pattern
        int len = s.length();
        if (len >= 6) {
            char sign = s.charAt(len - 6);
            if ((sign == '+' || sign == '-') && s.charAt(len - 3) == ':') {
                s = s.substring(0, len - 3) + s.substring(len - 2);
            }
        }
        return s;
    }

    public static int clampCooldownSeconds(int seconds) {
        if (seconds <= 0) {
            return DEFAULT_COOLDOWN_SECONDS;
        }
        if (seconds < MIN_COOLDOWN_SECONDS) {
            return MIN_COOLDOWN_SECONDS;
        }
        return Math.min(seconds, MAX_COOLDOWN_SECONDS);
    }

    /**
     * Computes cooldown expiry timestamp in ms using Google's resetTimestamp (+10s buffer)
     * when valid, otherwise {@code defaultCooldownSeconds}, clamped to [30s, 7d].
     */
    public static long computeCooldownUntilMs(String resetTimestamp, int defaultCooldownSeconds, long nowMs) {
        long parsedMs = parseResetTimestampMs(resetTimestamp, nowMs);
        long targetMs;
        if (parsedMs > nowMs) {
            targetMs = parsedMs + RESET_BUFFER_MS;
        } else {
            long fallbackSec = clampCooldownSeconds(defaultCooldownSeconds);
            targetMs = nowMs + (fallbackSec * 1000L);
        }
        long minUntil = nowMs + MIN_COMPUTED_COOLDOWN_MS;
        long maxUntil = nowMs + (MAX_RESET_COOLDOWN_SECONDS * 1000L);
        if (targetMs < minUntil) {
            return minUntil;
        }
        return Math.min(targetMs, maxUntil);
    }

    /**
     * Computes account cooldown synced to the nearest (earliest) future AI model
     * reset timestamp on {@code entry} (or {@code resetTimestamp}), falling back to
     * {@code defaultCooldownSeconds} only when no future model reset is known.
     */
    public static long computeNearestModelResetMs(AccountEntry entry, String resetTimestamp,
                                                  int defaultCooldownSeconds, long nowMs) {
        long earliestMs = parseResetTimestampMs(resetTimestamp, nowMs);
        if (entry != null) {
            for (ModelQuota m : entry.quotaModels) {
                if (m != null && m.resetTimeMs > nowMs) {
                    if (earliestMs <= 0L || m.resetTimeMs < earliestMs) {
                        earliestMs = m.resetTimeMs;
                    }
                }
            }
        }
        long targetMs;
        if (earliestMs > nowMs) {
            targetMs = earliestMs + RESET_BUFFER_MS;
        } else {
            targetMs = nowMs + (clampCooldownSeconds(defaultCooldownSeconds) * 1000L);
        }
        long minUntil = nowMs + MIN_COMPUTED_COOLDOWN_MS;
        long maxUntil = nowMs + (MAX_RESET_COOLDOWN_SECONDS * 1000L);
        if (targetMs < minUntil) {
            return minUntil;
        }
        return Math.min(targetMs, maxUntil);
    }

    /** Returns true while {@code nowMs < entry.cooldownUntilMs}; auto-recovers expired cooldowns. */
    public static boolean isInCooldown(AccountEntry entry, long nowMs) {
        if (entry == null || entry.cooldownUntilMs <= 0L) {
            return false;
        }
        if (nowMs >= entry.cooldownUntilMs) {
            entry.cooldownUntilMs = 0L;
            entry.exhaustedModel = "";
            if (STATUS_EXHAUSTED.equals(entry.status)) {
                entry.status = STATUS_HEALTHY;
                entry.lastError = "";
            }
            return false;
        }
        return true;
    }

    /**
     * Records that the user entered local No-Login BYOK mode: remembers the previously
     * active account so returning to Google can resume it directly without a fresh login,
     * then clears the active account and any pending add-account flag.
     */
    public static void markLocalByokEntered(PoolState state) {
        if (state == null) {
            return;
        }
        String active = state.activeAccountId != null ? state.activeAccountId.trim() : "";
        if (!active.isEmpty()) {
            state.previousAccountId = active;
        }
        state.activeAccountId = "";
        state.pendingAddAccount = false;
    }

    /**
     * Selects the saved Google account to resume when switching back from BYOK mode:
     * prefers the active account, then the remembered previous account, then the most
     * recently used enabled account, then any healthy valid account.
     */
    public static AccountEntry selectRestoreAccount(PoolState state, long nowMs) {
        if (state == null) {
            return null;
        }
        AccountEntry active = findById(state, state.activeAccountId);
        if (active != null && isValidTokenJson(active.tokenJson)) {
            return active;
        }
        AccountEntry previous = findById(state, state.previousAccountId);
        if (previous != null && isValidTokenJson(previous.tokenJson)) {
            return previous;
        }
        AccountEntry mostRecent = null;
        for (AccountEntry entry : state.accounts) {
            if (entry == null || !entry.enabled || !isValidTokenJson(entry.tokenJson)) {
                continue;
            }
            if (mostRecent == null || entry.lastUsedAtMs > mostRecent.lastUsedAtMs) {
                mostRecent = entry;
            }
        }
        if (mostRecent != null) {
            return mostRecent;
        }
        AccountEntry healthy = selectNextHealthyAccount(state, "", nowMs);
        if (healthy != null) {
            return healthy;
        }
        for (AccountEntry entry : state.accounts) {
            if (entry != null && isValidTokenJson(entry.tokenJson)) {
                return entry;
            }
        }
        return null;
    }

    /**
     * Selects the highest-priority enabled account with a valid token that is not
     * {@code excludeAccountId} and not currently in cooldown. Returns {@code null} if none.
     */
    public static AccountEntry selectNextHealthyAccount(PoolState state, String excludeAccountId, long nowMs) {
        return selectBestAccountForModel(state, excludeAccountId, "", nowMs);
    }

    public static String detectModelFamily(String labelOrId) {
        if (labelOrId == null) {
            return "other";
        }
        String lower = labelOrId.toLowerCase(Locale.US);
        if (lower.contains("claude")) {
            return "claude";
        }
        if (lower.contains("gemini")) {
            return "gemini";
        }
        return "other";
    }

    public static boolean isModelAvailable(ModelQuota m, long nowMs) {
        if (m == null || m.disabled) {
            return false;
        }
        if (m.remainingPercent > 0) {
            return true;
        }
        return m.remainingPercent == 0 && m.resetTimeMs > 0L && m.resetTimeMs <= nowMs;
    }

    public static boolean hasRemainingClaudeQuota(AccountEntry entry, long nowMs) {
        if (entry == null || entry.quotaModels.isEmpty()) {
            return false;
        }
        for (ModelQuota m : entry.quotaModels) {
            if (m != null && "claude".equals(m.family) && isModelAvailable(m, nowMs)) {
                return true;
            }
        }
        return false;
    }

    public static int maxClaudeRemainingPercent(AccountEntry entry, long nowMs) {
        if (entry == null || entry.quotaModels.isEmpty()) {
            return -1;
        }
        int best = -1;
        boolean sawClaude = false;
        for (ModelQuota m : entry.quotaModels) {
            if (m != null && "claude".equals(m.family)) {
                sawClaude = true;
                int pct = m.remainingPercent;
                if (pct == 0 && m.resetTimeMs > 0L && m.resetTimeMs <= nowMs) {
                    pct = 100;
                }
                if (pct > best) {
                    best = pct;
                }
            }
        }
        return sawClaude ? best : -1;
    }

    public static boolean hasModelAvailable(AccountEntry entry, String preferredModelLabel, long nowMs) {
        if (entry == null || preferredModelLabel == null || preferredModelLabel.trim().isEmpty()) {
            return false;
        }
        String target = preferredModelLabel.trim().toLowerCase(Locale.US);
        boolean targetIsClaude = "claude".equals(detectModelFamily(preferredModelLabel));
        for (ModelQuota m : entry.quotaModels) {
            if (m == null || m.label.isEmpty()) continue;
            String lbl = m.label.toLowerCase(Locale.US);
            boolean matched = lbl.equals(target) || lbl.contains(target) || target.contains(lbl);
            if (!matched && targetIsClaude && "claude".equals(m.family)
                    && (lbl.contains("claude and gpt") || lbl.contains("claude & gpt") || lbl.equals("claude"))) {
                matched = true;
            }
            if (matched && isModelAvailable(m, nowMs)) {
                return true;
            }
        }
        return false;
    }

    public static boolean hasAnyModelAvailable(AccountEntry entry, long nowMs) {
        if (entry == null) {
            return false;
        }
        if (entry.quotaModels.isEmpty()) {
            return true;
        }
        for (ModelQuota m : entry.quotaModels) {
            if (isModelAvailable(m, nowMs)) {
                return true;
            }
        }
        return false;
    }

    public static String stripThinkingEffort(String label) {
        if (label == null) {
            return "";
        }
        String s = label.trim();
        if (s.toLowerCase(Locale.US).startsWith("orchestrator (")) {
            return "Orchestrator";
        }
        return THINKING_EFFORT_SUFFIX.matcher(s).replaceAll("").trim();
    }

    public static boolean isThirdPartyOrClaude(String modelLabel, String reason) {
        String lbl = modelLabel != null ? modelLabel.toLowerCase(Locale.US) : "";
        String rsn = reason != null ? reason.toLowerCase(Locale.US) : "";
        return lbl.contains("claude")
                || rsn.contains("claude")
                || rsn.contains("third-party")
                || rsn.contains("third_party")
                || lbl.contains("third-party")
                || lbl.contains("third_party");
    }

    public static void markModelExhausted(AccountEntry entry, String modelLabel, long cooldownUntilMs) {
        markModelExhausted(entry, modelLabel, "", cooldownUntilMs);
    }

    public static void markModelExhausted(AccountEntry entry, String modelLabel,
                                          String reason, long cooldownUntilMs) {
        if (entry == null) {
            return;
        }
        if (isThirdPartyOrClaude(modelLabel, reason)) {
            for (ModelQuota m : entry.quotaModels) {
                if (m != null && "claude".equals(m.family)) {
                    m.remainingPercent = 0;
                    m.resetTimeMs = cooldownUntilMs;
                }
            }
            return;
        }
        String baseTarget = stripThinkingEffort(modelLabel).toLowerCase(Locale.US);
        if (baseTarget.isEmpty()) {
            return;
        }
        for (ModelQuota m : entry.quotaModels) {
            if (m == null || m.label.isEmpty()) continue;
            String baseLbl = stripThinkingEffort(m.label).toLowerCase(Locale.US);
            if (baseLbl.equals(baseTarget) || baseLbl.contains(baseTarget) || baseTarget.contains(baseLbl)) {
                m.remainingPercent = 0;
                m.resetTimeMs = cooldownUntilMs;
            }
        }
    }

    /**
     * Selects the best healthy backup account, prioritizing one that still has
     * {@code preferredModelLabel} available, then any account with remaining model quota.
     */
    public static AccountEntry selectBestAccountForModel(PoolState state, String excludeAccountId,
                                                         String preferredModelLabel, long nowMs) {
        if (state == null || state.accounts.isEmpty()) {
            return null;
        }
        List<AccountEntry> sorted = new ArrayList<>(state.accounts);
        Collections.sort(sorted, new Comparator<AccountEntry>() {
            @Override
            public int compare(AccountEntry a, AccountEntry b) {
                return Integer.compare(a.priority, b.priority);
            }
        });

        List<AccountEntry> healthy = new ArrayList<>();
        for (AccountEntry candidate : sorted) {
            if (candidate == null || !candidate.enabled) continue;
            if (excludeAccountId != null && excludeAccountId.equals(candidate.id)) continue;
            if (!isValidTokenJson(candidate.tokenJson)) continue;
            if (isInCooldown(candidate, nowMs)) continue;
            if (!hasAnyModelAvailable(candidate, nowMs)) continue;
            healthy.add(candidate);
        }
        if (healthy.isEmpty()) {
            return null;
        }

        if (preferredModelLabel != null && !preferredModelLabel.trim().isEmpty()) {
            for (AccountEntry candidate : healthy) {
                if (hasModelAvailable(candidate, preferredModelLabel, nowMs)) {
                    return candidate;
                }
            }
        }
        for (AccountEntry candidate : healthy) {
            if (hasAnyModelAvailable(candidate, nowMs)) {
                return candidate;
            }
        }
        return healthy.get(0);
    }

    /** Returns the enabled account with the earliest future cooldown expiry, or null. */
    public static AccountEntry findEarliestCooldownAccount(PoolState state, long nowMs) {
        if (state == null) {
            return null;
        }
        AccountEntry best = null;
        for (AccountEntry entry : state.accounts) {
            if (entry == null || !entry.enabled || !isInCooldown(entry, nowMs)) {
                continue;
            }
            if (best == null || entry.cooldownUntilMs < best.cooldownUntilMs) {
                best = entry;
            }
        }
        return best;
    }

    public static void recordSwitchEvent(PoolState state, SwitchEvent ev) {
        if (state == null || ev == null) {
            return;
        }
        state.recentSwitches.addFirst(ev);
        while (state.recentSwitches.size() > MAX_SWITCH_EVENTS) {
            state.recentSwitches.removeLast();
        }
    }

    /**
     * Ensures Google OAuth URLs include {@code prompt=select_account} so adding a
     * second account always shows Google's account picker in Chrome Custom Tabs.
     */
    public static String ensureSelectAccountPrompt(String url) {
        if (url == null || url.trim().isEmpty()) {
            return url;
        }
        String trimmed = url.trim();
        String lower = trimmed.toLowerCase(Locale.US);
        if (!lower.startsWith("https://accounts.google.com/")
                && !lower.startsWith("http://accounts.google.com/")
                && !lower.contains("accounts.google.com/o/oauth2")) {
            return trimmed;
        }
        if (lower.contains("select_account")) {
            return trimmed;
        }

        int hashIdx = trimmed.indexOf('#');
        String base = hashIdx >= 0 ? trimmed.substring(0, hashIdx) : trimmed;
        String fragment = hashIdx >= 0 ? trimmed.substring(hashIdx) : "";

        int qIdx = base.indexOf('?');
        if (qIdx < 0) {
            return base + "?prompt=select_account" + fragment;
        }
        String path = base.substring(0, qIdx);
        String query = base.substring(qIdx + 1);
        if (query.isEmpty()) {
            return path + "?prompt=select_account" + fragment;
        }

        String[] parts = query.split("&");
        StringBuilder sb = new StringBuilder();
        boolean replacedPrompt = false;
        for (String part : parts) {
            if (part.isEmpty()) continue;
            if (sb.length() > 0) {
                sb.append('&');
            }
            if (part.startsWith("prompt=")) {
                String val = part.substring("prompt=".length());
                if (val.isEmpty()) {
                    sb.append("prompt=select_account");
                } else {
                    sb.append("prompt=select_account%20").append(val);
                }
                replacedPrompt = true;
            } else {
                sb.append(part);
            }
        }
        if (!replacedPrompt) {
            if (sb.length() > 0) {
                sb.append('&');
            }
            sb.append("prompt=select_account");
        }
        return path + "?" + sb + fragment;
    }

    /**
     * Detects genuine quota-exhaustion lines in {@code language_server} stdout/stderr
     * while ignoring internal monitor/diagnostic lines.
     */
    public static boolean isCoreLogQuotaExhaustedLine(String line) {
        if (line == null || line.isEmpty()) {
            return false;
        }
        if (line.contains("Monitor ") || line.contains("triggered=")
                || line.contains("sir_flash") || line.contains("runner.go")) {
            return false;
        }
        if (line.contains("QUOTA_EXHAUSTED") || line.contains("MODEL_QUOTA_LIMIT_EXCEEDED")) {
            return true;
        }
        String lower = line.toLowerCase(Locale.US);
        if (lower.contains("third-party quota") || lower.contains("third_party_quota")
                || lower.contains("quota reached")) {
            return true;
        }
        if (line.contains("RESOURCE_EXHAUSTED")) {
            return lower.contains("quota") || lower.contains("credit") || lower.contains("limit");
        }
        return false;
    }

    public static String extractModelHintFromLogLine(String line) {
        if (line == null || line.isEmpty()) {
            return "";
        }
        String lower = line.toLowerCase(Locale.US);
        if (lower.contains("third-party") || lower.contains("third_party") || lower.contains("claude")) {
            return "Claude";
        }
        return "";
    }

    public static String extractResetTimestampFromLogLine(String line) {
        if (line == null || line.isEmpty()) {
            return "";
        }
        Matcher m = ISO_TS_PATTERN.matcher(line);
        if (m.find()) {
            return m.group(1);
        }
        return "";
    }

    public static String formatCooldownRemaining(long remainingMs) {
        if (remainingMs <= 0L) {
            return "now";
        }
        long totalMin = Math.max(1L, (remainingMs + 59_999L) / 60_000L);
        long days = totalMin / 1440L;
        long hours = (totalMin % 1440L) / 60L;
        long mins = totalMin % 60L;
        if (days > 0L) {
            return hours > 0L ? (days + "d " + hours + "h") : (days + "d");
        }
        if (hours > 0L) {
            return mins > 0L ? (hours + "h " + mins + "m") : (hours + "h");
        }
        return mins + "m";
    }

    // -------------------------------------------------------------------------
    // JSON Serialization (Android org.json — vault & safe public projection)
    // -------------------------------------------------------------------------

    public static JSONObject toVaultJson(PoolState state) {
        JSONObject root = new JSONObject();
        try {
            root.put("schemaVersion", SCHEMA_VERSION);
            root.put("autoSwitchEnabled", state.autoSwitchEnabled);
            root.put("defaultCooldownSeconds", clampCooldownSeconds(state.defaultCooldownSeconds));
            root.put("activeAccountId", nonNull(state.activeAccountId));
            root.put("pendingAddAccount", state.pendingAddAccount);
            root.put("previousAccountId", nonNull(state.previousAccountId));
            root.put("lastAutoSwitchAtMs", state.lastAutoSwitchAtMs);

            JSONArray arr = new JSONArray();
            for (AccountEntry e : state.accounts) {
                if (e == null) continue;
                JSONObject o = new JSONObject();
                o.put("id", nonNull(e.id));
                o.put("email", nonNull(e.email));
                o.put("displayName", nonNull(e.displayName));
                o.put("planName", nonNull(e.planName));
                o.put("quotaSummary", nonNull(e.quotaSummary));
                o.put("tokenJson", nonNull(e.tokenJson));
                o.put("enabled", e.enabled);
                o.put("priority", e.priority);
                o.put("status", nonNull(e.status).isEmpty() ? STATUS_HEALTHY : e.status);
                o.put("cooldownUntilMs", e.cooldownUntilMs);
                o.put("exhaustedModel", nonNull(e.exhaustedModel));
                o.put("lastError", nonNull(e.lastError));
                o.put("addedAtMs", e.addedAtMs);
                o.put("lastUsedAtMs", e.lastUsedAtMs);
                o.put("quotaUpdatedAtMs", e.quotaUpdatedAtMs);
                JSONArray qmArr = new JSONArray();
                for (ModelQuota m : e.quotaModels) {
                    if (m == null) continue;
                    JSONObject mo = new JSONObject();
                    mo.put("label", nonNull(m.label));
                    mo.put("family", nonNull(m.family));
                    mo.put("remainingPercent", m.remainingPercent);
                    mo.put("resetTimeMs", m.resetTimeMs);
                    mo.put("disabled", m.disabled);
                    qmArr.put(mo);
                }
                o.put("quotaModels", qmArr);
                arr.put(o);
            }
            root.put("accounts", arr);

            JSONArray swArr = new JSONArray();
            for (SwitchEvent ev : state.recentSwitches) {
                if (ev == null) continue;
                JSONObject s = new JSONObject();
                s.put("timestampMs", ev.timestampMs);
                s.put("fromId", nonNull(ev.fromId));
                s.put("fromEmail", nonNull(ev.fromEmail));
                s.put("toId", nonNull(ev.toId));
                s.put("toEmail", nonNull(ev.toEmail));
                s.put("reason", nonNull(ev.reason));
                s.put("automatic", ev.automatic);
                swArr.put(s);
            }
            root.put("recentSwitches", swArr);
        } catch (Exception ignored) {
        }
        return root;
    }

    public static PoolState fromVaultJson(JSONObject root) {
        PoolState state = new PoolState();
        if (root == null) {
            return state;
        }
        state.schemaVersion = root.optInt("schemaVersion", SCHEMA_VERSION);
        state.autoSwitchEnabled = root.optBoolean("autoSwitchEnabled", true);
        state.defaultCooldownSeconds = clampCooldownSeconds(
                root.optInt("defaultCooldownSeconds", DEFAULT_COOLDOWN_SECONDS));
        state.activeAccountId = root.optString("activeAccountId", "").trim();
        state.pendingAddAccount = root.optBoolean("pendingAddAccount", false);
        state.previousAccountId = root.optString("previousAccountId", "").trim();
        state.lastAutoSwitchAtMs = root.optLong("lastAutoSwitchAtMs", 0L);

        JSONArray arr = root.optJSONArray("accounts");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                AccountEntry e = new AccountEntry();
                e.id = o.optString("id", "").trim();
                e.email = o.optString("email", "").trim();
                e.displayName = o.optString("displayName", "").trim();
                e.planName = o.optString("planName", "").trim();
                e.quotaSummary = o.optString("quotaSummary", "").trim();
                e.tokenJson = o.optString("tokenJson", "");
                e.enabled = o.optBoolean("enabled", true);
                e.priority = o.optInt("priority", i);
                e.status = o.optString("status", STATUS_HEALTHY).trim();
                if (e.status.isEmpty()) e.status = STATUS_HEALTHY;
                e.cooldownUntilMs = o.optLong("cooldownUntilMs", 0L);
                e.exhaustedModel = o.optString("exhaustedModel", "").trim();
                e.lastError = o.optString("lastError", "").trim();
                e.addedAtMs = o.optLong("addedAtMs", 0L);
                e.lastUsedAtMs = o.optLong("lastUsedAtMs", 0L);
                e.quotaUpdatedAtMs = o.optLong("quotaUpdatedAtMs", 0L);
                JSONArray qmArr = o.optJSONArray("quotaModels");
                if (qmArr != null) {
                    for (int mIdx = 0; mIdx < qmArr.length(); mIdx++) {
                        JSONObject mo = qmArr.optJSONObject(mIdx);
                        if (mo == null) continue;
                        String lbl = mo.optString("label", "").trim();
                        if (lbl.isEmpty()) continue;
                        e.quotaModels.add(new ModelQuota(
                                lbl,
                                mo.optString("family", ""),
                                mo.optInt("remainingPercent", -1),
                                mo.optLong("resetTimeMs", 0L),
                                mo.optBoolean("disabled", false)
                        ));
                    }
                }
                if (!e.id.isEmpty() && isValidTokenJson(e.tokenJson)) {
                    state.accounts.add(e);
                }
            }
        }
        renumberPriorities(state);

        JSONArray swArr = root.optJSONArray("recentSwitches");
        if (swArr != null) {
            for (int i = 0; i < swArr.length() && i < MAX_SWITCH_EVENTS; i++) {
                JSONObject s = swArr.optJSONObject(i);
                if (s == null) continue;
                state.recentSwitches.addLast(new SwitchEvent(
                        s.optLong("timestampMs", 0L),
                        s.optString("fromId", ""),
                        s.optString("fromEmail", ""),
                        s.optString("toId", ""),
                        s.optString("toEmail", ""),
                        s.optString("reason", ""),
                        s.optBoolean("automatic", false)
                ));
            }
        }
        return state;
    }

    /**
     * Builds the safe status JSON exposed over {@code AndroidBridge} to the WebView.
     * Raw OAuth tokens ({@code tokenJson}) are NEVER included.
     */
    public static JSONObject toSafePublicJson(PoolState state, long nowMs,
                                              boolean hasDiskToken, boolean byokEnabled) {
        JSONObject root = new JSONObject();
        try {
            root.put("ok", true);
            root.put("nowMs", nowMs);
            root.put("hasDiskToken", hasDiskToken);
            root.put("byokEnabled", byokEnabled);
            root.put("autoSwitchEnabled", state.autoSwitchEnabled);
            root.put("defaultCooldownSeconds", clampCooldownSeconds(state.defaultCooldownSeconds));
            root.put("activeAccountId", nonNull(state.activeAccountId));
            root.put("pendingAddAccount", state.pendingAddAccount);
            root.put("previousAccountId", nonNull(state.previousAccountId));

            JSONArray arr = new JSONArray();
            for (AccountEntry e : state.accounts) {
                if (e == null) continue;
                boolean inCd = isInCooldown(e, nowMs);
                boolean allExhausted = !e.quotaModels.isEmpty() && !hasAnyModelAvailable(e, nowMs);
                long remMs = inCd ? Math.max(0L, e.cooldownUntilMs - nowMs) : 0L;
                JSONObject o = new JSONObject();
                o.put("id", nonNull(e.id));
                o.put("email", nonNull(e.email));
                o.put("displayName", nonNull(e.displayName));
                o.put("planName", nonNull(e.planName));
                o.put("quotaSummary", nonNull(e.quotaSummary));
                o.put("enabled", e.enabled);
                o.put("priority", e.priority);
                o.put("active", e.id.equals(state.activeAccountId));
                o.put("allModelsExhausted", allExhausted);
                o.put("status", (inCd || allExhausted)
                        ? STATUS_EXHAUSTED
                        : (STATUS_AUTH_ERROR.equals(e.status) ? STATUS_AUTH_ERROR : STATUS_HEALTHY));
                o.put("inCooldown", inCd);
                o.put("cooldownUntilMs", inCd ? e.cooldownUntilMs : 0L);
                o.put("cooldownRemainingMs", remMs);
                o.put("exhaustedModel", inCd ? nonNull(e.exhaustedModel) : "");
                o.put("lastError", nonNull(e.lastError));
                o.put("addedAtMs", e.addedAtMs);
                o.put("lastUsedAtMs", e.lastUsedAtMs);
                o.put("quotaUpdatedAtMs", e.quotaUpdatedAtMs);
                o.put("claudeHasQuota", hasRemainingClaudeQuota(e, nowMs));
                o.put("claudeMaxPercent", maxClaudeRemainingPercent(e, nowMs));
                JSONArray qmArr = new JSONArray();
                for (ModelQuota m : e.quotaModels) {
                    if (m == null) continue;
                    int pct = m.remainingPercent;
                    long resetMs = m.resetTimeMs;
                    if (pct == 0 && resetMs > 0L && resetMs <= nowMs) {
                        pct = 100;
                        resetMs = 0L;
                    }
                    JSONObject mo = new JSONObject();
                    mo.put("label", nonNull(m.label));
                    mo.put("family", nonNull(m.family));
                    mo.put("remainingPercent", pct);
                    mo.put("resetTimeMs", resetMs);
                    mo.put("resetRemainingMs", resetMs > nowMs ? (resetMs - nowMs) : 0L);
                    mo.put("disabled", m.disabled);
                    qmArr.put(mo);
                }
                o.put("quotaModels", qmArr);
                arr.put(o);
            }
            root.put("accounts", arr);

            JSONArray swArr = new JSONArray();
            for (SwitchEvent ev : state.recentSwitches) {
                if (ev == null) continue;
                JSONObject s = new JSONObject();
                s.put("timestampMs", ev.timestampMs);
                s.put("fromId", nonNull(ev.fromId));
                s.put("fromEmail", nonNull(ev.fromEmail));
                s.put("toId", nonNull(ev.toId));
                s.put("toEmail", nonNull(ev.toEmail));
                s.put("reason", nonNull(ev.reason));
                s.put("automatic", ev.automatic);
                swArr.put(s);
            }
            root.put("recentSwitches", swArr);
        } catch (Exception ignored) {
        }
        return root;
    }

    // -------------------------------------------------------------------------
    // Lightweight JSON & Hashing Helpers (no org.json dependency)
    // -------------------------------------------------------------------------

    private static int findJsonKey(String json, String key, int fromIndex) {
        String needle = "\"" + key + "\"";
        int idx = json.indexOf(needle, fromIndex);
        while (idx >= 0) {
            int after = skipWs(json, idx + needle.length());
            if (after < json.length() && json.charAt(after) == ':') {
                return idx;
            }
            idx = json.indexOf(needle, idx + needle.length());
        }
        return -1;
    }

    private static String extractJsonStringField(String json, String field, int fromIndex) {
        int keyIdx = findJsonKey(json, field, fromIndex);
        if (keyIdx < 0) {
            return "";
        }
        int colon = json.indexOf(':', keyIdx + field.length() + 2);
        if (colon < 0) {
            return "";
        }
        int valStart = skipWs(json, colon + 1);
        if (valStart >= json.length() || json.charAt(valStart) != '"') {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        boolean escaped = false;
        for (int i = valStart + 1; i < json.length(); i++) {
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

    private static int skipWs(String s, int i) {
        while (i < s.length() && Character.isWhitespace(s.charAt(i))) {
            i++;
        }
        return i;
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            char[] hex = "0123456789abcdef".toCharArray();
            char[] out = new char[digest.length * 2];
            for (int i = 0; i < digest.length; i++) {
                int v = digest[i] & 0xff;
                out[i * 2] = hex[v >>> 4];
                out[i * 2 + 1] = hex[v & 0x0f];
            }
            return new String(out);
        } catch (Exception e) {
            return Integer.toHexString(input.hashCode()) + "000000000000";
        }
    }

    private static String nonNull(String s) {
        return s != null ? s : "";
    }
}
