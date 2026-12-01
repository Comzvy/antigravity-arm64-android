package com.agy.oauth;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.system.Os;
import android.util.Log;
import android.widget.Toast;

import com.agy.ai.AiModelManager;
import com.agy.core.CoreServerService;
import com.agy.util.AtomicFileWriter;
import com.agy.util.IoUtil;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;

/**
 * Thread-safe persistent multi-account Google OAuth vault and automatic quota
 * failover coordinator.
 *
 * <p>Persists account snapshots in {@code <filesDir>/.gemini/agy-google-accounts.json}
 * with {@code 0600} permissions and swaps {@code jetski-standalone-oauth-token}
 * atomically without calling {@code authLogout} (preserving refresh tokens).
 */
public final class GoogleAccountManager {

    private static final String TAG = "GoogleAccountManager";
    private static final String VAULT_FILE_NAME = "agy-google-accounts.json";
    private static final long EXHAUSTED_TOAST_THROTTLE_MS = 30_000L;

    private static final Object LOCK = new Object();
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static GoogleAccountPool.PoolState cachedState;
    private static long lastExhaustedToastMs = 0L;

    private GoogleAccountManager() {
    }

    public static File vaultFile(Context context) {
        if (context == null) {
            return null;
        }
        return new File(new File(context.getApplicationContext().getFilesDir(),
                OAuthConstants.TOKEN_DIR), VAULT_FILE_NAME);
    }

    public static boolean isPendingAddAccount(Context context) {
        if (context == null) {
            return false;
        }
        synchronized (LOCK) {
            GoogleAccountPool.PoolState state = loadStateLocked(context.getApplicationContext());
            return state.pendingAddAccount;
        }
    }

    /**
     * Imports or refreshes the active {@code jetski-standalone-oauth-token} into
     * the vault. Completes any pending "Add Google Account" flow if a valid token
     * is now on disk.
     */
    public static void syncActiveTokenFromDisk(Context context) {
        if (context == null) {
            return;
        }
        Context app = context.getApplicationContext();
        String newEmailToast = null;
        synchronized (LOCK) {
            GoogleAccountPool.PoolState state = loadStateLocked(app);
            String diskToken = readDiskTokenLocked(app);
            if (!GoogleAccountPool.isValidTokenJson(diskToken)) {
                return;
            }
            long now = System.currentTimeMillis();
            boolean wasPending = state.pendingAddAccount;
            String prevActiveId = state.activeAccountId;

            GoogleAccountPool.AccountEntry entry = GoogleAccountPool.upsertToken(
                    state, diskToken, "", now, true);
            if (entry != null) {
                if (wasPending) {
                    state.pendingAddAccount = false;
                    state.previousAccountId = "";
                    newEmailToast = !entry.email.isEmpty()
                            ? ("Added Google account: " + entry.email)
                            : "Added new Google account";
                } else if (!entry.id.equals(prevActiveId)) {
                    Log.i(TAG, "Active Google account synced: " + entry.id);
                }
                saveStateLocked(app, state);
            }
        }
        if (newEmailToast != null) {
            showToast(app, newEmailToast);
        }
    }

    public static String getAccountsStatusJson(Context context) {
        if (context == null) {
            return "{\"ok\":false,\"error\":\"null context\"}";
        }
        Context app = context.getApplicationContext();
        synchronized (LOCK) {
            GoogleAccountPool.PoolState state = loadStateLocked(app);
            syncActiveTokenLocked(app, state, System.currentTimeMillis());
            boolean hasDiskToken = OAuthTokenStore.hasToken(app);
            boolean byokEnabled = isByokEnabled(app);
            return GoogleAccountPool.toSafePublicJson(
                    state, System.currentTimeMillis(), hasDiskToken, byokEnabled).toString();
        }
    }

    public static void updateUserMetadata(Context context, String email, String displayName,
                                          String planName, String quotaSummary) {
        updateUserMetadata(context, email, displayName, planName, quotaSummary, "");
    }

    public static void updateUserMetadata(Context context, String email, String displayName,
                                          String planName, String quotaSummary,
                                          String quotaModelsJson) {
        if (context == null) {
            return;
        }
        Context app = context.getApplicationContext();
        synchronized (LOCK) {
            long now = System.currentTimeMillis();
            GoogleAccountPool.PoolState state = loadStateLocked(app);
            GoogleAccountPool.AccountEntry target = findTargetForMetadata(state, email);
            if (target == null) {
                return;
            }
            boolean changed = false;
            if (email != null && !email.trim().isEmpty() && target.email.isEmpty()) {
                target.email = email.trim();
                changed = true;
            }
            if (displayName != null && !displayName.trim().isEmpty()
                    && !displayName.trim().equals(target.displayName)) {
                target.displayName = displayName.trim();
                changed = true;
            }
            if (planName != null && !planName.trim().isEmpty()
                    && !planName.trim().equals(target.planName)) {
                target.planName = planName.trim();
                changed = true;
            }
            if (quotaSummary != null && !quotaSummary.trim().isEmpty()
                    && !quotaSummary.trim().equals(target.quotaSummary)) {
                target.quotaSummary = quotaSummary.trim();
                changed = true;
            }
            if (quotaModelsJson != null && !quotaModelsJson.trim().isEmpty()) {
                try {
                    JSONArray arr = new JSONArray(quotaModelsJson);
                    target.quotaModels.clear();
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject mo = arr.optJSONObject(i);
                        if (mo == null) continue;
                        String lbl = mo.optString("label", "").trim();
                        if (lbl.isEmpty()) continue;
                        target.quotaModels.add(new GoogleAccountPool.ModelQuota(
                                lbl,
                                mo.optString("family", ""),
                                mo.optInt("remainingPercent", -1),
                                mo.optLong("resetTimeMs", 0L),
                                mo.optBoolean("disabled", false)
                        ));
                    }
                    target.quotaUpdatedAtMs = now;
                    if (GoogleAccountPool.STATUS_EXHAUSTED.equals(target.status)
                            && (GoogleAccountPool.hasRemainingClaudeQuota(target, now)
                            || GoogleAccountPool.hasAnyModelAvailable(target, now))) {
                        target.status = GoogleAccountPool.STATUS_HEALTHY;
                        target.cooldownUntilMs = 0L;
                        target.exhaustedModel = "";
                        target.lastError = "";
                    }
                    changed = true;
                } catch (Exception e) {
                    Log.w(TAG, "Failed to parse quotaModelsJson: " + e.getMessage());
                }
            }
            if (changed) {
                saveStateLocked(app, state);
            }
        }
    }

    public static String updateSettings(Context context, boolean autoSwitchEnabled,
                                        int defaultCooldownSeconds) {
        if (context == null) {
            return "{\"ok\":false,\"error\":\"null context\"}";
        }
        Context app = context.getApplicationContext();
        synchronized (LOCK) {
            GoogleAccountPool.PoolState state = loadStateLocked(app);
            state.autoSwitchEnabled = autoSwitchEnabled;
            state.defaultCooldownSeconds = GoogleAccountPool.clampCooldownSeconds(defaultCooldownSeconds);
            saveStateLocked(app, state);
            return GoogleAccountPool.toSafePublicJson(
                    state, System.currentTimeMillis(),
                    OAuthTokenStore.hasToken(app), isByokEnabled(app)).toString();
        }
    }

    /**
     * Snapshots the current active account, removes only the local disk token file
     * (never calling {@code authLogout}), and restarts {@code language_server}
     * so the user can sign into an additional Google account.
     */
    public static String beginAddAccount(Context context) {
        if (context == null) {
            return "{\"ok\":false,\"error\":\"null context\"}";
        }
        Context app = context.getApplicationContext();
        synchronized (LOCK) {
            long now = System.currentTimeMillis();
            GoogleAccountPool.PoolState state = loadStateLocked(app);
            syncActiveTokenLocked(app, state, now);

            state.previousAccountId = state.activeAccountId;
            state.pendingAddAccount = true;
            saveStateLocked(app, state);

            File tokenFile = OAuthTokenStore.tokenFile(app);
            if (tokenFile != null && tokenFile.exists() && !tokenFile.delete()) {
                Log.w(TAG, "Could not delete disk token file before adding account");
            }
            Log.i(TAG, "Starting add-account flow (previous=" + state.previousAccountId + ")");
        }
        CoreServerService.restartCore(app);
        return getAccountsStatusJson(app);
    }

    /**
     * Cancels an in-flight add-account flow and restores the previous (or first
     * available) Google account token back to disk.
     */
    public static String cancelAddAccount(Context context) {
        if (context == null) {
            return "{\"ok\":false,\"error\":\"null context\"}";
        }
        Context app = context.getApplicationContext();
        boolean restored = false;
        synchronized (LOCK) {
            long now = System.currentTimeMillis();
            GoogleAccountPool.PoolState state = loadStateLocked(app);
            state.pendingAddAccount = false;

            GoogleAccountPool.AccountEntry target = GoogleAccountPool.findById(state, state.previousAccountId);
            if (target == null || !GoogleAccountPool.isValidTokenJson(target.tokenJson)) {
                target = GoogleAccountPool.findById(state, state.activeAccountId);
            }
            if ((target == null || !GoogleAccountPool.isValidTokenJson(target.tokenJson))
                    && !state.accounts.isEmpty()) {
                target = state.accounts.get(0);
            }
            state.previousAccountId = "";

            if (target != null && GoogleAccountPool.isValidTokenJson(target.tokenJson)) {
                if (writeDiskTokenLocked(app, target.tokenJson)) {
                    state.activeAccountId = target.id;
                    target.lastUsedAtMs = now;
                    restored = true;
                }
            }
            saveStateLocked(app, state);
        }
        if (restored) {
            CoreServerService.restartCore(app);
        }
        return getAccountsStatusJson(app);
    }

    public static String switchToAccount(Context context, String accountId,
                                         String reason, boolean automatic) {
        if (context == null || accountId == null || accountId.trim().isEmpty()) {
            return "{\"ok\":false,\"switched\":false,\"error\":\"invalid accountId\"}";
        }
        Context app = context.getApplicationContext();
        String toastMsg = null;
        boolean switched = false;
        String errorMsg = null;

        synchronized (LOCK) {
            long now = System.currentTimeMillis();
            GoogleAccountPool.PoolState state = loadStateLocked(app);
            syncActiveTokenLocked(app, state, now);

            GoogleAccountPool.AccountEntry target = GoogleAccountPool.findById(state, accountId.trim());
            if (target == null || !GoogleAccountPool.isValidTokenJson(target.tokenJson)) {
                errorMsg = "Target Google account not found or missing token";
            } else {
                GoogleAccountPool.AccountEntry current = GoogleAccountPool.findById(state, state.activeAccountId);
                if (writeDiskTokenLocked(app, target.tokenJson)) {
                    String fromId = current != null ? current.id : "";
                    String fromEmail = current != null ? current.email : "";
                    state.activeAccountId = target.id;
                    state.pendingAddAccount = false;
                    state.previousAccountId = "";
                    target.lastUsedAtMs = now;
                    if (automatic) {
                        state.lastAutoSwitchAtMs = now;
                    }
                    GoogleAccountPool.recordSwitchEvent(state, new GoogleAccountPool.SwitchEvent(
                            now, fromId, fromEmail, target.id, target.email,
                            reason != null ? reason : (automatic ? "Quota exhausted" : "Manual switch"),
                            automatic
                    ));
                    saveStateLocked(app, state);
                    switched = true;
                    String label = !target.email.isEmpty() ? target.email : target.id;
                    toastMsg = automatic
                            ? ("Quota limit reached — switched to " + label)
                            : ("Switched Google account to " + label);
                    Log.i(TAG, "Switched active account -> " + target.id + " (auto=" + automatic + ")");
                } else {
                    errorMsg = "Failed to write OAuth token file";
                }
            }
        }

        if (switched) {
            showToast(app, toastMsg);
            CoreServerService.restartCore(app);
        }
        try {
            JSONObject res = new JSONObject(getAccountsStatusJson(app));
            res.put("switched", switched);
            if (errorMsg != null) {
                res.put("error", errorMsg);
                res.put("ok", false);
            }
            return res.toString();
        } catch (Exception e) {
            return "{\"ok\":" + switched + ",\"switched\":" + switched + "}";
        }
    }

    /**
     * Marks the active Google account as quota-exhausted and automatically switches
     * to the next healthy enabled account when auto-switch is enabled and safe.
     */
    public static String reportQuotaExhausted(Context context, String modelLabel,
                                              String resetTimestamp, String reason) {
        if (context == null) {
            return "{\"ok\":false,\"switched\":false}";
        }
        Context app = context.getApplicationContext();
        String nextAccountId = null;
        String switchReason = reason != null && !reason.trim().isEmpty()
                ? reason.trim() : "Quota exhausted";
        String allExhaustedToast = null;

        synchronized (LOCK) {
            long now = System.currentTimeMillis();
            if (isByokEnabled(app)) {
                return buildExhaustedResponse(app, loadStateLocked(app), now, false, "BYOK mode active");
            }

            GoogleAccountPool.PoolState state = loadStateLocked(app);
            syncActiveTokenLocked(app, state, now);

            if (state.pendingAddAccount) {
                return buildExhaustedResponse(app, state, now, false, "Add account in progress");
            }

            GoogleAccountPool.AccountEntry active = GoogleAccountPool.findById(state, state.activeAccountId);
            long errUntil = GoogleAccountPool.computeCooldownUntilMs(
                    resetTimestamp, state.defaultCooldownSeconds, now);
            if (active != null) {
                GoogleAccountPool.markModelExhausted(active, modelLabel, switchReason, errUntil);
                saveStateLocked(app, state);
            }

            if (active != null
                    && GoogleAccountPool.hasRemainingClaudeQuota(active, now)
                    && !GoogleAccountPool.isThirdPartyOrClaude(modelLabel, switchReason)) {
                return buildExhaustedResponse(app, state, now, false, "claude_quota_available", true);
            }

            if (active != null) {
                long cdUntil = GoogleAccountPool.computeNearestModelResetMs(
                        active, resetTimestamp, state.defaultCooldownSeconds, now);
                active.status = GoogleAccountPool.STATUS_EXHAUSTED;
                active.cooldownUntilMs = cdUntil;
                active.exhaustedModel = modelLabel != null ? modelLabel.trim() : "";
                active.lastError = switchReason;
                saveStateLocked(app, state);
            }

            if (!state.autoSwitchEnabled) {
                return buildExhaustedResponse(app, state, now, false, "Auto-switch disabled");
            }

            if (state.lastAutoSwitchAtMs > 0L
                    && (now - state.lastAutoSwitchAtMs) < GoogleAccountPool.MIN_SWITCH_INTERVAL_MS) {
                return buildExhaustedResponse(app, state, now, false, "Switch debounce active");
            }

            String excludeId = active != null ? active.id : "";
            GoogleAccountPool.AccountEntry next = GoogleAccountPool.selectBestAccountForModel(
                    state, excludeId, modelLabel, now);
            if (next != null) {
                nextAccountId = next.id;
            } else if (state.accounts.size() > 1
                    && (now - lastExhaustedToastMs) >= EXHAUSTED_TOAST_THROTTLE_MS) {
                lastExhaustedToastMs = now;
                GoogleAccountPool.AccountEntry earliest =
                        GoogleAccountPool.findEarliestCooldownAccount(state, now);
                if (earliest != null) {
                    long rem = Math.max(0L, earliest.cooldownUntilMs - now);
                    allExhaustedToast = "All Google accounts exhausted (next reset in "
                            + GoogleAccountPool.formatCooldownRemaining(rem) + ")";
                } else {
                    allExhaustedToast = "All Google accounts are currently exhausted";
                }
            }
        }

        if (nextAccountId != null) {
            return switchToAccount(app, nextAccountId, switchReason, true);
        }
        if (allExhaustedToast != null) {
            showToast(app, allExhaustedToast);
        }
        synchronized (LOCK) {
            return buildExhaustedResponse(app, loadStateLocked(app),
                    System.currentTimeMillis(), false, "No healthy backup Google account available");
        }
    }

    /**
     * Observes {@code language_server} stdout/stderr lines to detect login
     * completion or quota exhaustion even when the WebView is backgrounded.
     */
    public static void observeCoreLogLine(Context context, String line) {
        if (context == null || line == null || line.isEmpty()) {
            return;
        }
        if (line.contains("Auth succeeded")) {
            syncActiveTokenFromDisk(context);
            return;
        }
        if (GoogleAccountPool.isCoreLogQuotaExhaustedLine(line)) {
            String resetTs = GoogleAccountPool.extractResetTimestampFromLogLine(line);
            String modelHint = GoogleAccountPool.extractModelHintFromLogLine(line);
            reportQuotaExhausted(context, modelHint, resetTs, "Core quota exhaustion: " + modelHint);
        }
    }

    public static String setAccountEnabled(Context context, String accountId, boolean enabled) {
        if (context == null || accountId == null) {
            return "{\"ok\":false}";
        }
        Context app = context.getApplicationContext();
        synchronized (LOCK) {
            GoogleAccountPool.PoolState state = loadStateLocked(app);
            GoogleAccountPool.AccountEntry entry = GoogleAccountPool.findById(state, accountId.trim());
            if (entry != null) {
                entry.enabled = enabled;
                saveStateLocked(app, state);
            }
        }
        return getAccountsStatusJson(app);
    }

    public static String moveAccountPriority(Context context, String accountId, int delta) {
        if (context == null || accountId == null || delta == 0) {
            return getAccountsStatusJson(context);
        }
        Context app = context.getApplicationContext();
        synchronized (LOCK) {
            GoogleAccountPool.PoolState state = loadStateLocked(app);
            GoogleAccountPool.renumberPriorities(state);
            int idx = -1;
            for (int i = 0; i < state.accounts.size(); i++) {
                if (accountId.trim().equals(state.accounts.get(i).id)) {
                    idx = i;
                    break;
                }
            }
            if (idx >= 0) {
                int targetIdx = idx + (delta < 0 ? -1 : 1);
                if (targetIdx >= 0 && targetIdx < state.accounts.size()) {
                    GoogleAccountPool.AccountEntry a = state.accounts.get(idx);
                    GoogleAccountPool.AccountEntry b = state.accounts.get(targetIdx);
                    int tmp = a.priority;
                    a.priority = b.priority;
                    b.priority = tmp;
                    GoogleAccountPool.renumberPriorities(state);
                    saveStateLocked(app, state);
                }
            }
        }
        return getAccountsStatusJson(app);
    }

    public static String resetAccountCooldown(Context context, String accountId) {
        if (context == null) {
            return "{\"ok\":false}";
        }
        Context app = context.getApplicationContext();
        synchronized (LOCK) {
            GoogleAccountPool.PoolState state = loadStateLocked(app);
            String targetId = accountId != null ? accountId.trim() : "";
            for (GoogleAccountPool.AccountEntry entry : state.accounts) {
                if (entry == null) continue;
                if (targetId.isEmpty() || targetId.equals(entry.id)) {
                    entry.status = GoogleAccountPool.STATUS_HEALTHY;
                    entry.cooldownUntilMs = 0L;
                    entry.exhaustedModel = "";
                    entry.lastError = "";
                }
            }
            saveStateLocked(app, state);
        }
        return getAccountsStatusJson(app);
    }

    public static String removeAccount(Context context, String accountId) {
        if (context == null || accountId == null || accountId.trim().isEmpty()) {
            return "{\"ok\":false}";
        }
        Context app = context.getApplicationContext();
        boolean needRestart = false;
        synchronized (LOCK) {
            long now = System.currentTimeMillis();
            GoogleAccountPool.PoolState state = loadStateLocked(app);
            String id = accountId.trim();
            boolean wasActive = id.equals(state.activeAccountId);

            GoogleAccountPool.AccountEntry removed = null;
            for (int i = 0; i < state.accounts.size(); i++) {
                if (id.equals(state.accounts.get(i).id)) {
                    removed = state.accounts.remove(i);
                    break;
                }
            }
            if (removed != null) {
                GoogleAccountPool.renumberPriorities(state);
                if (wasActive) {
                    state.activeAccountId = "";
                    GoogleAccountPool.AccountEntry replacement =
                            GoogleAccountPool.selectNextHealthyAccount(state, "", now);
                    if (replacement == null && !state.accounts.isEmpty()) {
                        replacement = state.accounts.get(0);
                    }
                    if (replacement != null && writeDiskTokenLocked(app, replacement.tokenJson)) {
                        state.activeAccountId = replacement.id;
                        replacement.lastUsedAtMs = now;
                        needRestart = true;
                    } else {
                        File tf = OAuthTokenStore.tokenFile(app);
                        if (tf != null && tf.exists()) {
                            tf.delete();
                        }
                        needRestart = true;
                    }
                }
                saveStateLocked(app, state);
            }
        }
        if (needRestart) {
            CoreServerService.restartCore(app);
        }
        return getAccountsStatusJson(app);
    }

    // -------------------------------------------------------------------------
    // Internal Helpers (called under LOCK)
    // -------------------------------------------------------------------------

    private static GoogleAccountPool.PoolState loadStateLocked(Context app) {
        if (cachedState != null) {
            return cachedState;
        }
        File f = vaultFile(app);
        if (f != null && f.isFile() && f.length() > 0L) {
            try (FileInputStream in = new FileInputStream(f)) {
                String raw = IoUtil.readAll(in, "UTF-8");
                if (raw != null && !raw.trim().isEmpty()) {
                    cachedState = GoogleAccountPool.fromVaultJson(new JSONObject(raw));
                    return cachedState;
                }
            } catch (Exception e) {
                Log.w(TAG, "Failed to load Google account vault: " + e.getMessage());
            }
        }
        cachedState = new GoogleAccountPool.PoolState();
        return cachedState;
    }

    private static void saveStateLocked(Context app, GoogleAccountPool.PoolState state) {
        cachedState = state;
        File f = vaultFile(app);
        if (f == null) {
            return;
        }
        try {
            File parent = f.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            AtomicFileWriter.writeText(f, GoogleAccountPool.toVaultJson(state).toString(2) + "\n");
            applyPrivateMode(f);
        } catch (Exception e) {
            Log.w(TAG, "Failed to save Google account vault: " + e.getMessage());
        }
    }

    private static void syncActiveTokenLocked(Context app, GoogleAccountPool.PoolState state, long now) {
        String diskToken = readDiskTokenLocked(app);
        if (!GoogleAccountPool.isValidTokenJson(diskToken)) {
            return;
        }
        boolean wasPending = state.pendingAddAccount;
        GoogleAccountPool.AccountEntry entry = GoogleAccountPool.upsertToken(
                state, diskToken, "", now, true);
        if (entry != null) {
            if (wasPending) {
                state.pendingAddAccount = false;
                state.previousAccountId = "";
            }
            saveStateLocked(app, state);
        }
    }

    private static String readDiskTokenLocked(Context app) {
        File file = OAuthTokenStore.tokenFile(app);
        if (file == null || !file.isFile() || file.length() == 0L) {
            return "";
        }
        try (FileInputStream in = new FileInputStream(file)) {
            String raw = IoUtil.readAll(in, "UTF-8");
            return raw != null ? raw : "";
        } catch (Exception e) {
            return "";
        }
    }

    private static boolean writeDiskTokenLocked(Context app, String tokenJson) {
        if (!GoogleAccountPool.isValidTokenJson(tokenJson)) {
            return false;
        }
        File file = OAuthTokenStore.tokenFile(app);
        if (file == null) {
            return false;
        }
        try {
            File parent = file.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            AtomicFileWriter.writeText(file, tokenJson);
            applyPrivateMode(file);
            return true;
        } catch (Exception e) {
            Log.w(TAG, "Failed to write disk OAuth token: " + e.getMessage());
            return false;
        }
    }

    private static void applyPrivateMode(File f) {
        if (f == null || !f.exists()) {
            return;
        }
        try {
            Os.chmod(f.getAbsolutePath(), 0600);
        } catch (Throwable ignored) {
        }
        try {
            f.setReadable(false, false);
            f.setReadable(true, true);
            f.setWritable(false, false);
            f.setWritable(true, true);
        } catch (Throwable ignored) {
        }
    }

    private static GoogleAccountPool.AccountEntry findTargetForMetadata(
            GoogleAccountPool.PoolState state, String email) {
        if (email != null && !email.trim().isEmpty()) {
            String trimmed = email.trim();
            for (GoogleAccountPool.AccountEntry entry : state.accounts) {
                if (entry != null && trimmed.equalsIgnoreCase(entry.email)) {
                    return entry;
                }
            }
        }
        return GoogleAccountPool.findById(state, state.activeAccountId);
    }

    private static boolean isByokEnabled(Context app) {
        try {
            return AiModelManager.getConfig(app).optBoolean("enabled", false);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static String buildExhaustedResponse(Context app, GoogleAccountPool.PoolState state,
                                                 long now, boolean switched, String detail) {
        return buildExhaustedResponse(app, state, now, switched, detail, false);
    }

    private static String buildExhaustedResponse(Context app, GoogleAccountPool.PoolState state,
                                                 long now, boolean switched, String detail,
                                                 boolean claudeHasQuota) {
        JSONObject res = GoogleAccountPool.toSafePublicJson(
                state, now, OAuthTokenStore.hasToken(app), isByokEnabled(app));
        try {
            res.put("switched", switched);
            res.put("claudeHasQuota", claudeHasQuota);
            if (detail != null && !detail.isEmpty()) {
                res.put("reason", detail);
            }
        } catch (Exception ignored) {
        }
        return res.toString();
    }

    private static void showToast(final Context app, final String msg) {
        if (msg == null || msg.trim().isEmpty()) {
            return;
        }
        MAIN_HANDLER.post(new Runnable() {
            @Override
            public void run() {
                try {
                    Toast.makeText(app, msg, Toast.LENGTH_LONG).show();
                } catch (Throwable ignored) {
                }
            }
        });
    }
}
