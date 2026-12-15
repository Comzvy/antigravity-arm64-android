package com.agy.oauth;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.system.Os;
import android.util.Log;
import android.widget.Toast;

import com.agy.ai.AiModelManager;
import com.agy.ai.CloudCodeHybridProxy;
import com.agy.core.CoreRuntimeState;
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
        boolean byokEnabled = isByokEnabled(app);
        synchronized (LOCK) {
            GoogleAccountPool.PoolState state = loadStateLocked(app);
            syncActiveTokenLocked(app, state, System.currentTimeMillis());
            boolean hasDiskToken = OAuthTokenStore.hasToken(app);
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
            GoogleAccountPool.AccountEntry target = GoogleAccountPool.resolveActiveMetadataTarget(state, email);
            if (target == null) {
                if (email != null && !email.trim().isEmpty()) {
                    Log.w(TAG, "Ignoring stale metadata/quota sync for non-active email: " + email);
                }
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
        boolean byokEnabled = isByokEnabled(app);
        synchronized (LOCK) {
            GoogleAccountPool.PoolState state = loadStateLocked(app);
            state.autoSwitchEnabled = false;
            state.defaultCooldownSeconds = GoogleAccountPool.clampCooldownSeconds(defaultCooldownSeconds);
            saveStateLocked(app, state);
            return GoogleAccountPool.toSafePublicJson(
                    state, System.currentTimeMillis(),
                    OAuthTokenStore.hasToken(app), byokEnabled).toString();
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

            if (!state.activeAccountId.trim().isEmpty()) {
                state.previousAccountId = state.activeAccountId.trim();
            }
            state.pendingAddAccount = true;
            saveStateLocked(app, state);

            if (!OAuthTokenStore.deleteTokenFiles(app)) {
                Log.w(TAG, "Could not delete disk token file before adding account");
            }
            Log.i(TAG, "Starting add-account flow (previous=" + state.previousAccountId + ")");
        }
        CloudCodeHybridProxy.clearSwitchedAccountOverride();
        CoreServerService.restartCore(app);
        return getAccountsStatusJson(app);
    }

    /**
     * Switches back to the remembered/active saved Google account without a fresh OAuth
     * login, or starts the add-account flow when no valid saved account exists.
     */
    public static String resumeSavedAccountOrBeginAdd(Context context) {
        if (context == null) {
            return "{\"ok\":false,\"switched\":false,\"error\":\"null context\"}";
        }
        Context app = context.getApplicationContext();
        String targetId = null;
        synchronized (LOCK) {
            long now = System.currentTimeMillis();
            GoogleAccountPool.PoolState state = loadStateLocked(app);
            syncActiveTokenLocked(app, state, now);
            GoogleAccountPool.AccountEntry target = GoogleAccountPool.selectRestoreAccount(state, now);
            if (target != null && GoogleAccountPool.isValidTokenJson(target.tokenJson)) {
                targetId = target.id;
            }
        }
        if (targetId != null) {
            return switchToAccount(app, targetId, "Resumed saved Google account", false);
        }
        return beginAddAccount(app);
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
        boolean wasPending;
        synchronized (LOCK) {
            long now = System.currentTimeMillis();
            GoogleAccountPool.PoolState state = loadStateLocked(app);
            wasPending = state.pendingAddAccount;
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
        if (restored || wasPending) {
            CloudCodeHybridProxy.clearSwitchedAccountOverride();
            CoreServerService.restartCore(app);
        }
        return getAccountsStatusJson(app);
    }

    /** Clears a pending add-account flag without touching tokens (used when BYOK is saved from login). */
    public static void clearPendingAddAccount(Context context) {
        if (context == null) {
            return;
        }
        Context app = context.getApplicationContext();
        synchronized (LOCK) {
            GoogleAccountPool.PoolState state = loadStateLocked(app);
            if (state.pendingAddAccount) {
                state.pendingAddAccount = false;
                saveStateLocked(app, state);
            }
        }
    }

    /**
     * Disconnects the active Google login (keeping saved accounts in the vault) and restarts
     * {@code language_server} in local No-Login BYOK Gateway mode.
     */
    public static boolean enterLocalByokMode(Context context) {
        if (context == null) {
            return false;
        }
        Context app = context.getApplicationContext();
        synchronized (LOCK) {
            long now = System.currentTimeMillis();
            GoogleAccountPool.PoolState state = loadStateLocked(app);
            syncActiveTokenLocked(app, state, now);
            GoogleAccountPool.markLocalByokEntered(state);
            saveStateLocked(app, state);
            if (!OAuthTokenStore.deleteTokenFiles(app)) {
                Log.w(TAG, "Could not delete disk token file when entering BYOK mode");
            }
        }
        CloudCodeHybridProxy.clearSwitchedAccountOverride();
        CoreServerService.restartCore(app);
        return true;
    }

    /** Returns a defensive copy of the currently active Google account entry, or null. */
    public static GoogleAccountPool.AccountEntry getActiveAccountCopy(Context context) {
        if (context == null) {
            return null;
        }
        Context app = context.getApplicationContext();
        synchronized (LOCK) {
            GoogleAccountPool.PoolState state = loadStateLocked(app);
            syncActiveTokenLocked(app, state, System.currentTimeMillis());
            GoogleAccountPool.AccountEntry active = GoogleAccountPool.findById(state, state.activeAccountId);
            if (active != null) {
                return active.copy();
            }
            if (!state.accounts.isEmpty()) {
                return state.accounts.get(0).copy();
            }
            return null;
        }
    }

    /** Persists a refreshed OAuth token JSON back to the vault and disk file if still active. */
    public static void updateAccountTokenJson(Context context, String accountId, String updatedTokenJson) {
        if (context == null || accountId == null || !GoogleAccountPool.isValidTokenJson(updatedTokenJson)) {
            return;
        }
        Context app = context.getApplicationContext();
        synchronized (LOCK) {
            GoogleAccountPool.PoolState state = loadStateLocked(app);
            GoogleAccountPool.AccountEntry entry = GoogleAccountPool.findById(state, accountId.trim());
            if (entry != null) {
                entry.tokenJson = updatedTokenJson;
                if (accountId.trim().equals(state.activeAccountId)) {
                    writeDiskTokenLocked(app, updatedTokenJson);
                }
                saveStateLocked(app, state);
            }
        }
    }

    public static String switchToAccount(Context context, String accountId,
                                         String reason, boolean automatic) {
        if (context == null || accountId == null || accountId.trim().isEmpty()) {
            return "{\"ok\":false,\"switched\":false,\"error\":\"invalid accountId\"}";
        }
        Context app = context.getApplicationContext();
        String toastMsg = null;
        boolean switched = false;
        boolean seamless = false;
        String errorMsg = null;
        GoogleAccountPool.AccountEntry switchedTargetCopy = null;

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
                    switchedTargetCopy = target.copy();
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
            boolean canSeamless = (CoreRuntimeState.serverUrl != null) && !AiModelManager.isCoreRunningInGatewayMode();
            if (canSeamless && switchedTargetCopy != null) {
                CloudCodeHybridProxy.TransitionResult res =
                        CloudCodeHybridProxy.onActiveAccountSwitched(app, switchedTargetCopy);
                if (CloudCodeHybridProxy.shouldRestartCoreAfterFailedTransition(app, res)) {
                    Log.w(TAG, "Seamless Direct->Proxy switch failed; restarting core for account "
                            + switchedTargetCopy.id);
                    CoreServerService.restartCore(app);
                    seamless = false;
                } else if (res == CloudCodeHybridProxy.TransitionResult.SKIPPED_CORE_RESTARTING) {
                    Log.i(TAG, "Core already restarting during account switch to "
                            + switchedTargetCopy.id + "; skipping duplicate restart");
                    seamless = false;
                } else if (res == CloudCodeHybridProxy.TransitionResult.RPC_FAILED) {
                    boolean stillRunning = CoreRuntimeState.serverUrl != null && !CoreRuntimeState.restarting;
                    if (stillRunning && CloudCodeHybridProxy.isCoreRoutedThroughProxy()) {
                        Log.w(TAG, "Proxy->Proxy SetCloudCodeURL cache invalidation RPC failed for account "
                                + switchedTargetCopy.id
                                + "; local proxy token override remains active without core restart");
                        seamless = true;
                    } else {
                        Log.i(TAG, "Core restarting after SetCloudCodeURL RPC failure for account "
                                + switchedTargetCopy.id + "; skipping duplicate restart");
                        seamless = false;
                    }
                } else {
                    seamless = true;
                }
            } else {
                CoreServerService.restartCore(app);
            }
        }
        try {
            JSONObject res = new JSONObject(getAccountsStatusJson(app));
            res.put("switched", switched);
            res.put("seamless", seamless);
            if (switchedTargetCopy != null) {
                res.put("activeEmail", switchedTargetCopy.email);
                res.put("activeDisplayName", switchedTargetCopy.displayName);
            }
            if (errorMsg != null) {
                res.put("error", errorMsg);
                res.put("ok", false);
            }
            return res.toString();
        } catch (Exception e) {
            return "{\"ok\":" + switched + ",\"switched\":" + switched + ",\"seamless\":" + seamless + "}";
        }
    }

    /**
     * Auto-switch is disabled; returns status without switching accounts.
     */
    public static String reportQuotaExhausted(Context context, String modelLabel,
                                              String resetTimestamp, String reason) {
        if (context == null) {
            return "{\"ok\":false,\"switched\":false}";
        }
        Context app = context.getApplicationContext();
        boolean byokEnabled = isByokEnabled(app);
        synchronized (LOCK) {
            return buildExhaustedResponse(app, loadStateLocked(app),
                    System.currentTimeMillis(), false, "Auto-switch disabled",
                    false, byokEnabled);
        }
    }

    /**
     * Observes {@code language_server} stdout/stderr lines to detect login completion.
     */
    public static void observeCoreLogLine(Context context, String line) {
        if (context == null || line == null || line.isEmpty()) {
            return;
        }
        if (line.contains("Auth succeeded")) {
            syncActiveTokenFromDisk(context);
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
                        OAuthTokenStore.deleteTokenFiles(app);
                        needRestart = true;
                    }
                }
                saveStateLocked(app, state);
            }
        }
        if (needRestart) {
            CloudCodeHybridProxy.clearSwitchedAccountOverride();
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
                    cachedState.autoSwitchEnabled = false;
                    return cachedState;
                }
            } catch (Exception e) {
                Log.w(TAG, "Failed to load Google account vault: " + e.getMessage());
            }
        }
        cachedState = new GoogleAccountPool.PoolState();
        cachedState.autoSwitchEnabled = false;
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
        File file = OAuthTokenStore.activeTokenFile(app);
        if (file == null || !file.isFile() || file.length() == 0L) {
            return "";
        }
        try (FileInputStream in = new FileInputStream(file)) {
            String raw = IoUtil.readAll(in, "UTF-8");
            if (raw != null && GoogleAccountPool.isValidTokenJson(raw)) {
                return raw;
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    private static boolean writeDiskTokenLocked(Context app, String tokenJson) {
        if (!GoogleAccountPool.isValidTokenJson(tokenJson)) {
            return false;
        }
        if (!OAuthTokenStore.writeUnifiedToken(app, tokenJson)) {
            Log.w(TAG, "Failed to write disk OAuth token");
            return false;
        }
        File unified = OAuthTokenStore.unifiedTokenFile(app);
        if (unified != null && unified.isFile()) {
            applyPrivateMode(unified);
        }
        File session = OAuthTokenStore.unifiedSessionFile(app);
        if (session != null && session.isFile()) {
            applyPrivateMode(session);
        }
        try {
            // Keep legacy path consistent if it exists (or remove stale copy).
            File legacy = OAuthTokenStore.legacyTokenFile(app);
            if (legacy != null && legacy.exists() && !legacy.delete()) {
                AtomicFileWriter.writeText(legacy, tokenJson);
                applyPrivateMode(legacy);
            }
            return true;
        } catch (Exception e) {
            Log.w(TAG, "Failed to sync legacy disk OAuth token: " + e.getMessage());
            return true;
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

    private static boolean isByokEnabled(Context app) {
        try {
            return AiModelManager.getConfig(app).optBoolean("enabled", false);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static String buildExhaustedResponse(Context app, GoogleAccountPool.PoolState state,
                                                 long now, boolean switched, String detail,
                                                 boolean claudeHasQuota, boolean byokEnabled) {
        JSONObject res = GoogleAccountPool.toSafePublicJson(
                state, now, OAuthTokenStore.hasToken(app), byokEnabled);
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
